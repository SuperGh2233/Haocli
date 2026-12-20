package com.haocli.agent;

import com.haocli.agent.event.AgentEvent;
import com.haocli.history.ConversationLedger;
import com.haocli.history.SessionResume;
import com.haocli.llm.LlmClient.Message;
import com.haocli.memory.AutoCompactionManager;
import com.haocli.memory.ToolResultClearer;
import com.haocli.testing.ScriptedLlmClient;
import com.haocli.tool.ToolRegistry;
import com.haocli.tool.ToolResultOffloader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.regex.Pattern;

import static com.haocli.testing.ScriptedLlmClient.*;
import static com.haocli.testing.ToolProtocolAssertions.assertToolCallsPaired;
import static org.junit.jupiter.api.Assertions.*;

class OfflineBoundaryTest {
    @TempDir Path dir;
    private final ToolRegistry tools = new ToolRegistry();
    private final AutoCompactionManager.Layers all = HarnessFeatures.ALL_ON.compactionLayers();

    record State(ConversationContext conversation, int compressionTriggerTokens,
                 List<AgentEvent> events) implements TurnHook.Context {
        public void notice(String ignored) { }
        public void emit(AgentEvent event) { events.add(event); }
    }

    static ConversationContext start(ScriptedLlmClient fake) {
        var c = new ConversationContext("react","agent",new AutoCompactionManager(fake), () -> 0);
        c.append(Message.system("instructions"),"system_prompt");
        c.append(Message.user("保留目标，按最后一次决定执行"),"user_input");
        return c;
    }

    private static void pair(ConversationContext c, int n, String tool, String text, int size) {
        String id = "id" + n;
        c.append(Message.assistant(text,List.of(call(id,tool,"{}"))),"llm_response");
        c.append(Message.tool(id,"file " + n + " " + "x".repeat(size)),"tool_execution");
    }

    private static TurnHook.Request apply(ConversationContext c, TurnHook hook, int budget) {
        return hook.prepareRequest(new TurnHook.Request(c.messages(), List.of(), false),
                new State(c,budget,new java.util.ArrayList<>()));
    }

    private static String result(List<Message> messages, int i) {
        return messages.stream().filter(m -> ("id"+i).equals(m.toolCallId())).findFirst().orElseThrow().content();
    }

    @ParameterizedTest
    @ValueSource(ints={31999,32000,32001})
    void exactOffload(int size) throws Exception {
        tools.setProjectPath(dir.toString());
        var off = new ToolResultOffloader(dir,true,32000);
        tools.setToolResultOffloader(off);
        String prefix = "x".repeat(15999)+"\nUNIQUE_LINE\n";
        String body = prefix + "z".repeat(size-prefix.length());
        String preview = off.offloadIfOversized("grep_code","{}",body);
        if (size <= 32000) {
            assertEquals(body,preview);
            assertFalse(Files.exists(dir.resolve(off.sessionDirectory())));
            return;
        }
        assertFalse(preview.contains("UNIQUE_LINE"));
        var m = Pattern.compile("文件: (\\S+)").matcher(preview);
        assertTrue(m.find());
        assertEquals(body,Files.readString(dir.resolve(m.group(1))));
        var args = "{\"path\":\""+m.group(1)+"\",\"offset\":2,\"limit\":1}";
        var line = tools.executeTools(List.of(new ToolRegistry.ToolInvocation("r","read_file",args))).get(0);
        assertTrue(line.successful());
        assertTrue(line.result().contains("UNIQUE_LINE"));
        assertFalse(line.result().contains(ToolResultOffloader.OFFLOAD_MARKER));
    }

    @ParameterizedTest
    @ValueSource(ints={17999,18000,18999,19000})
    void exactProjection(int size) {
        var fake = ScriptedLlmClient.of();
        var c = start(fake);
        for (int i=0;i<10;i++) pair(c,i,"read_file","",4000);
        var defs = tools.getToolDefinitions().stream().filter(t -> "read_file".equals(t.name())).toList();
        assertEquals(1,defs.size());
        int padding = size - OldestFirst.estimate(c.messages(),defs) - 4;
        c.append(Message.assistant("z".repeat(4*padding)),"llm_response");
        var original = List.copyOf(c.messages());
        assertEquals(size,OldestFirst.estimate(original,defs));
        var request = new TurnHook.Request(c.messages(),defs,false);
        var projected = new ContextCompactionHook(all,tools).prepareRequest(request,
                new State(c,20000,new java.util.ArrayList<>()));
        int dropped = size<18000 ? 0 : size<19000 ? 5 : 8;
        for (int i=0;i<10;i++) {
            assertEquals(i<dropped,result(projected.messages(),i).contains(ToolResultClearer.PLACEHOLDER_PREFIX));
        }
        assertEquals(original,c.messages());
        assertTrue(fake.requests().isEmpty());
        assertToolCallsPaired(projected.messages());
    }

    @ParameterizedTest
    @ValueSource(ints={59,60,61})
    void idleAndResume(int minutes) throws Exception {
        var c = start(ScriptedLlmClient.of());
        for (int i=0;i<9;i++) pair(c,i,"read_file","",500);
        pair(c,9,"task_status","",600);
        c.append(Message.user("决定保留旧接口"),"user_input");
        var before = List.copyOf(c.messages());
        c.restoreHistory(before.get(0),before,"old",1000);
        var ledger = ConversationLedger.open(dir,"test");
        SessionResume.recordSessionStart(ledger,dir.toString());
        c.attachLedger(ledger);
        apply(c,new ContextCompactionHook(all,tools,() -> 1000+minutes*60000L),20000);
        for (int i=0;i<10;i++) {
            assertEquals(minutes>60 && i<4,!result(c.messages(),i).equals(result(before,i)));
        }
        if (minutes==61) {
            c.append(Message.assistant("完成"),"llm_response");
            var restored = SessionResume.loadExact(ledger.file().getParent(), dir.toString(),null,"test").orElseThrow();
            assertEquals(c.messages().subList(1,c.messages().size()),restored.messages());
            assertToolCallsPaired(restored.messages());
            assertTrue(restored.messages().stream().anyMatch(m -> "决定保留旧接口".equals(m.content())));
        }
    }

    @Test
    void snipMixedSelections() {
        var c = start(ScriptedLlmClient.of());
        for (int i=0;i<10;i++) pair(c,i,i==1?"write_file":"read_file",i==2?"decision":"",600);
        var ctx = new State(c,20000,new java.util.ArrayList<>());
        var selections = List.of("m-id0","m-id1","m-id2","m-id9","unknown").stream().map(id ->
                new ToolRegistry.ToolExecutionResult("sel"+id, ToolRegistry.CONTEXT_SNIP_TOOL,
                        "{\"message_id\":\""+id+"\"}","Selection submitted.",1L,false,List.of(),true,List.of())).toList();
        new ContextCompactionHook(all,tools).afterToolResults(selections,ctx);
        assertTrue(c.messages().stream().noneMatch(m -> "id0".equals(m.toolCallId())));
        for (int i=1;i<10;i++) assertTrue(result(c.messages(),i).startsWith("file"));
        assertTrue(c.messages().get(1).content().contains("保留目标"));
        assertToolCallsPaired(c.messages());
    }

    @Test
    void baselineProtectsRecentAndWrites() {
        var c = start(ScriptedLlmClient.of());
        for (int i=0;i<8;i++) pair(c,i,i==1?"edit_file":"read_file","",800);
        var before = List.copyOf(c.messages());
        var out = apply(c,new OldestFirst(),100).messages();
        for (int i=0;i<8;i++) assertEquals(i==1 || i>=6,result(before,i).equals(result(out,i)));
        assertEquals(before,c.messages());
        assertToolCallsPaired(out);
    }

    @ParameterizedTest
    @ValueSource(strings={"blank","expanded","error","good"})
    void summaryIsTransactional(String kind) {
        String valid = "## 当前目标与成功条件\n目标\n## 用户要求与已确认决定\n约束\n"
                +"## 已完成工作及证据\n证据\n## 未解决问题与下一步\n收尾";
        String body = switch(kind) {
            case "expanded" -> valid + "x".repeat(6800);
            case "blank" -> " ";
            default -> valid;
        };
        var fake = ScriptedLlmClient.of(answer(body),answer(body));
        if ("error".equals(kind)) fake.failOnRequest(1);
        var c = start(fake);
        for (int i=0;i<4;i++) pair(c,i,"read_file","",1000);
        var before = List.copyOf(c.messages());
        boolean changed = c.summarizeForRequest(800,true);
        assertFalse(fake.requests().isEmpty());
        assertEquals("good".equals(kind),changed);
        if (!changed) assertEquals(before,c.messages());
        else assertTrue(OldestFirst.estimate(c.messages(),List.of())<OldestFirst.estimate(before,List.of()));
        assertToolCallsPaired(c.messages());
    }
}
