package com.haocli.agent;

import com.haocli.agent.event.AgentEvent;
import com.haocli.tool.ToolRegistry;
import com.haocli.tool.ToolResultBoundary;
import java.io.IOException;
import java.nio.file.Path;
import java.util.*;

/** Fixed paired runs. The line marker is for observation only, never sent as a hint. */
public final class Formal extends Pilot {
    private final String marker;
    private final String originalId;
    private final Set<String> reads=new HashSet<>();
    private final Set<String> searches=new HashSet<>();

    private Formal(String[] args) throws IOException {
        super(args);
        marker=String.format("%5d | %s",line,originalLine);
        originalId="read"+((line-1)/60);
        reads.add(originalId);
    }

    @Override List<Message> prepare(List<Message> prefix,ToolRegistry registry) throws IOException {
        var out=new ArrayList<>(prefix);
        for(int i=2;i<prefix.size()-2;i+=2) {
            var call=prefix.get(i).toolCalls().get(0);
            var args=call.function().arguments();
            if (JSON.readTree(args).has("limit")) continue;
            // Reconstruct unbounded reads so the product can spill large results to its real directory.
            var batch=List.of(new ToolRegistry.ToolInvocation(call.id(),"read_file",args));
            var raw=registry.executeTools(batch).get(0);
            if (!raw.successful() || !ToolResultBoundary.wrap(raw).equals(prefix.get(i+1).content()))
                throw new IOException("Frozen read mismatch");
            var value=ToolResultBoundary.wrap(registry.offloadForContext(raw));
            if (!value.equals(prefix.get(i+1).content())) log("offload",Map.of("id",call.id()));
            out.set(i+1,Message.tool(call.id(),value));
        }
        return List.copyOf(out);
    }

    @Override TurnHook truncate() {
        return new TurnHook() {
            private final OldestFirst strategy=new OldestFirst();
            @Override public Request prepareRequest(Request req,Context ctx) {
                var out=strategy.prepareRequest(req,ctx);
                int replaced=0;
                for(int i=0;i<out.messages().size();i++)
                    if(req.messages().get(i)!=out.messages().get(i)) replaced++;
                log("truncate",Map.of("count",replaced,"before",OldestFirst.estimate(req.messages(),req.tools()),
                        "after",OldestFirst.estimate(out.messages(),out.tools())));
                return out;
            }
        };
    }

    private boolean contains(String id,String text) {
        if (text==null) return false;
        if (reads.contains(id)) {
            String full="文件内容:\n";
            int at=text.indexOf(full);
            if (at>=0) return text.substring(at+full.length()).lines().skip(line-1L)
                    .findFirst().filter(originalLine::equals).isPresent();
            return text.lines().anyMatch(marker::equals);
        }
        if (!searches.contains(id)) return false;
        boolean inTarget=false;
        for(String s:text.split("\n")) {
            if (s.matches("[0-9]+\\. .*:[0-9]+")) inTarget=s.contains(target+":");
            if (inTarget && s.endsWith(marker)) return true;
        }
        return false;
    }

    @Override void event(AgentEvent e) {
        if (e instanceof AgentEvent.ToolCallStarted s) {
            try {
                var args=JSON.readTree(s.argumentsJson());
                if ("grep_code".equals(s.name())) searches.add(s.id());
                if ("read_file".equals(s.name()) && Path.of("project").resolve(args.path("path").asText())
                        .toAbsolutePath().normalize().equals(Path.of("project",target).toAbsolutePath()))
                    reads.add(s.id());
            } catch(IOException | RuntimeException ignored) { log("bad_args",Map.of("n",attempts)); }
        }
        if (e instanceof AgentEvent.ToolCallFinished f)
            log("evidence",Map.of("id",f.id(),"hit",contains(f.id(),f.output()),"targetRead",reads.contains(f.id())));
        super.event(e);
    }

    @Override public ChatResponse chat(List<Message> messages,List<Tool> tools,StreamListener listener) throws IOException {
        if (attempts<20 && total<600000 && !stopped) {
            var hits=messages.stream().filter(m -> "tool".equals(m.role()) && contains(m.toolCallId(),m.content()))
                    .map(Message::toolCallId).toList();
            log("visible",Map.of("n",attempts+1,"original",hits.contains(originalId),"hits",hits));
        }
        return super.chat(messages,tools,listener);
    }

    public static void main(String[] args) throws Exception {
        if (args.length!=6 || !List.of("A","B","C").contains(args[0])
                || !List.of("dry","pilot").contains(args[3])) throw new IllegalArgumentException();
        execute(new Formal(args),args);
    }
}
