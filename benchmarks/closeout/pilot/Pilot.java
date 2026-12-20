package com.haocli.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.haocli.agent.event.AgentEvent;
import com.haocli.headless.PilotRegistry;
import com.haocli.llm.MagpieClient;
import com.haocli.llm.LlmClient.Message;
import com.haocli.memory.AutoCompactionManager;
import com.haocli.tool.TurnToolPolicy;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;

/** Fixed pilot only. No provider fallback, retries or generated shell commands. */
public class Pilot extends MagpieClient {
    static final String MODEL="workbuddy/deepseek-v4.1-flash";
    static final String OFF="context.offload,context.snip,context.micro_compact,context.collapse,context.summary";
    static final ObjectMapper JSON = new ObjectMapper();
    final Path events=Path.of("events.jsonl");
    final long budget;
    final String target;
    final String originalLine;
    final int line;
    final boolean simulate;
    final int firstEstimate;
    int attempts;
    long total;
    boolean stopped;

    Pilot(String[] args) throws IOException {
        super("local",MODEL,"http://127.0.0.1:3425/v1");
        target=args[1];
        line=Integer.parseInt(args[2]);
        originalLine=Files.readAllLines(Path.of("project").resolve(target)).get(line-1);
        simulate="dry".equals(args[3]);
        budget=Long.parseLong(args[4]);
        firstEstimate=Integer.parseInt(args[5]);
        Files.createFile(events);
    }

    void log(String type,Object fields) {
        try {
            var row = JSON.createObjectNode().put("event",type).put("time",System.currentTimeMillis());
            row.set("data",JSON.valueToTree(fields));
            Files.writeString(events,row+"\n",StandardOpenOption.APPEND);
        } catch(IOException e) { throw new UncheckedIOException(e); }
    }

    @Override protected boolean shouldSendReasoningContentInRequestHistory() { return true; }

    @Override protected void customizeRequestBody(ObjectNode body) {
        body.put("max_tokens",8192);
        body.putObject("stream_options").put("include_usage",true);
        // Give every request room for the entire advertised output (even if max_tokens is ignored),
        // the serialized input at one token per byte, and additional template overhead.
        long reserve=body.toString().getBytes(java.nio.charset.StandardCharsets.UTF_8).length+128000L+65536L;
        if (total+reserve>budget) {
            stopped=true;
            log("reserve_stop",Map.of("used",total,"reserve",reserve));
            throw new IllegalStateException("No remaining pilot reserve");
        }
    }

    @Override public ChatResponse chat(List<Message> messages,List<Tool> tools,StreamListener listener) throws IOException {
        if (stopped || attempts>=20 || total>=600000 || total>=budget) throw new IOException("Pilot stopped");
        List<Tool> defs=tools==null?List.of():tools;
        int size=OldestFirst.estimate(messages,defs);
        if (attempts==0 && firstEstimate>=0 && size!=firstEstimate) throw new IOException("Frozen first request mismatch: "+size+" vs "+firstEstimate);
        boolean visible=messages.stream().filter(m -> "tool".equals(m.role()) && m.content()!=null)
                .anyMatch(m -> m.content().contains(originalLine));
        boolean initial=messages.stream().anyMatch(m -> ("read"+((line-1)/60)).equals(m.toolCallId())
                && m.content()!=null && m.content().contains(originalLine));
        int n=++attempts;
        log("request",Map.of("n",n,"estimate",size,"originalReadVisible",initial,"lineInTools",visible,
                "tools",defs.size(),"kind",tools==null?"auxiliary":defs.isEmpty()?"no-tools":"turn"));
        long start=System.nanoTime();
        ChatResponse r;
        try {
            if (simulate) {
                List<ToolCall> calls=n==1?List.of(new ToolCall("verify-read",
                        new ToolCall.Function("read_file","{\"path\":\""+target+"\"}"))):null;
                r=new ChatResponse("assistant",n==1?"":"done",null,calls,100,10,50,MODEL,true);
            } else {
                r=super.chat(messages,tools,listener);
            }
        } catch(IOException | RuntimeException e) {
            stopped=true;
            log("unresolved",Map.of("n",n,"type",e.getClass().getSimpleName()));
            throw e;
        }
        if (!r.usagePresent() || r.inputTokens()<=0 || r.cachedInputTokens()>r.inputTokens()) {
            stopped=true;
            log("missing_usage",Map.of("n",n));
            throw new IOException("No reliable usage");
        }
        total+=(long)r.inputTokens()+r.outputTokens();
        log("usage",Map.of("n",n,"input",r.inputTokens(),"output",r.outputTokens(),"cached",r.cachedInputTokens(),
                "model",String.valueOf(r.resolvedModel()),"ms",(System.nanoTime()-start)/1_000_000));
        if (total>budget) throw new IOException("Pilot limit exceeded");
        return r;
    }

    void event(AgentEvent e) {
        if (e instanceof AgentEvent.ToolCallStarted s) {
            try {
                var args=JSON.readTree(s.argumentsJson());
                String path=args.path("path").asText();
                log("tool",Map.of("at",attempts,"id",s.id(),"name",s.name(),"target",target.equals(path)
                        || ("./"+target).equals(path),"offset",args.path("offset").asInt(0),"limit",args.path("limit").asInt(0)));
            } catch(IOException ex) { log("invalid",Map.of("at",attempts)); }
        } else if (e instanceof AgentEvent.ToolCallFinished f) {
            log("result",Map.of("id",f.id(),"name",f.name(),"success",f.success(),"status",f.status().name(),
                    "containsOriginal",f.output()!=null && f.output().contains(originalLine)));
        } else if (e instanceof AgentEvent.ContextCompacted cc) log("context",cc);
    }

    public static void main(String[] args) throws Exception {
        if (args.length!=6 || !List.of("A","B","C").contains(args[0])
                || !List.of("dry","pilot").contains(args[3])) throw new IllegalArgumentException();
        execute(new Pilot(args),args);
    }

    List<Message> prepare(List<Message> prefix, com.haocli.tool.ToolRegistry registry) throws IOException {
        return prefix;
    }

    TurnHook truncate() { return new OldestFirst(); }

    static void execute(Pilot client,String[] args) throws Exception {
        var f=HarnessFeatures.parse("subagent,lsp"+("C".equals(args[0])?"":","+OFF));
        var registry=PilotRegistry.create(Path.of("project").toRealPath(),client.target,f.contextTrim());
        registry.setContextOffloadEnabled(f.contextOffload());
        var c=new ConversationContext("react","agent",new AutoCompactionManager(client),()->0);
        var prefix=List.of(JSON.readValue(Path.of("prefix.json").toFile(),Message[].class));
        c.restoreHistory(prefix.get(0),client.prepare(prefix,registry),"fixed-prefix",0L);
        var loop=new AgentLoop(registry,c,()->{
            var hooks=new ArrayList<>(DefaultTurnHooks.create(f,registry));
            if ("B".equals(args[0])) hooks.add(client.truncate());
            return hooks;
        });
        var result=loop.run(new AgentLoop.Turn(client,TurnToolPolicy.fromUserInput(prefix.get(prefix.size()-1).content()),
                null,AgentLoop.Host.STREAMED,()->20000,client::event,new RunLimits(20,600000,Duration.ofMinutes(15))));
        client.log("done",Map.of("status",result.status(),"reason",String.valueOf(result.reason()),
                "requests",client.attempts,"total",client.total,"answer",result.answer()==null?"":result.answer()));
        if (client.stopped || result.status()==AgentLoop.Status.FAILED) System.exit(1);
    }
}
