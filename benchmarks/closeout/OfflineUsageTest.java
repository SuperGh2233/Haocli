package com.haocli.agent;

import com.haocli.llm.LlmClient;
import com.haocli.llm.LlmClient.ChatResponse;
import com.haocli.llm.LlmClient.Message;
import com.haocli.memory.AutoCompactionManager;
import com.haocli.testing.ScriptedLlmClient;
import com.haocli.tool.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static com.haocli.testing.ScriptedLlmClient.call;
import static org.junit.jupiter.api.Assertions.*;

class OfflineUsageTest {
    record Usage(int request, Integer input, Integer output, Integer cached) {}
    record Totals(int requests, long input, long output, long cached, int unknown) {
        Long total() { return unknown==0 ? input+output : null; }
    }

    /** Counts the actual local chat invocations, including non-streaming summary calls.
     * A missing usage block or an interrupted call leaves a gap, never a synthetic zero. */
    private static final class Meter implements LlmClient {
        final List<Usage> records = new ArrayList<>();
        final ScriptedLlmClient scripted;
        int timeoutAt;
        Meter(ScriptedLlmClient scripted) { this.scripted = scripted; }
        public String getModelName() { return scripted.getModelName(); }
        public String getProviderName() { return scripted.getProviderName(); }
        public ChatResponse chat(List<Message> messages,List<Tool> tools) throws IOException {
            return chat(messages,tools,StreamListener.NO_OP);
        }
        public ChatResponse chat(List<Message> messages,List<Tool> tools,StreamListener listener) throws IOException {
            int index = records.size();
            records.add(new Usage(index+1,null,null,null));
            if (index+1 == timeoutAt) throw new java.net.SocketTimeoutException("offline fixture");
            ChatResponse r = scripted.chat(messages,tools,listener);
            if (r.usagePresent() && r.inputTokens()>=r.cachedInputTokens() && r.cachedInputTokens()>=0
                    && r.outputTokens()>=0) {
                records.set(index,new Usage(index+1,r.inputTokens(),r.outputTokens(),r.cachedInputTokens()));
            }
            return r;
        }
        Totals totals() {
            long in=0, out=0, hit=0;
            int unknown=0;
            for (var u : records) {
                if (u.input()==null) unknown++;
                else { in+=u.input(); out+=u.output(); hit+=u.cached(); }
            }
            return new Totals(records.size(),in,out,hit,unknown);
        }
    }

    private static ChatResponse answer(String text, int in, int out, int cached) {
        return new ChatResponse("assistant",text,null,null,in,out,cached,"fixture",true);
    }

    @Test void extraSummaryAndFinalizationCountOnce(@TempDir Path dir) {
        String summary = "## 当前目标与成功条件\n目标\n## 用户要求与已确认决定\n约束\n"
                +"## 已完成工作及证据\n证据\n## 未解决问题与下一步\n收尾";
        var meter = new Meter(ScriptedLlmClient.of(answer(summary,200,30,90),
                new ChatResponse("assistant","",null,List.of(call("r","read_file",
                        "{\"path\":\"missing.txt\"}")),100,12,20,"fixture",true),
                answer("未找到文件",110,6,60)));
        var c = new ConversationContext("react","agent",new AutoCompactionManager(meter),() -> 0);
        c.append(Message.system("rules"),"system_prompt");
        c.append(Message.user("history".repeat(900)),"user_input");
        c.append(Message.assistant("previous"),"llm_response");
        c.append(Message.user("next"),"user_input");
        assertTrue(c.summarizeForRequest(1000,true));
        var registry = new ToolRegistry();
        registry.setProjectPath(dir.toString());
        var agent = new Agent(meter,registry);
        agent.setRunLimits(new RunLimits(1,100000,null));
        assertTrue(agent.run("查看 missing.txt").contains("部分完成"));
        assertTrue(meter.scripted.request(3).stream().anyMatch(m -> "r".equals(m.toolCallId())
                && m.content().contains("失败")));
        assertTrue(meter.scripted.toolRequests().get(2).isEmpty());
        assertEquals(List.of(new Usage(1,200,30,90),new Usage(2,100,12,20),new Usage(3,110,6,60)),meter.records);
        assertEquals(new Totals(3,410,48,170,0),meter.totals());
        assertEquals(458L,meter.totals().total());
    }

    @Test void missingUsageAndTimeoutAreNotFree() throws IOException {
        var meter = new Meter(ScriptedLlmClient.of(answer("ok",120,8,80),
                ScriptedLlmClient.answer("missing usage"),answer("invalid cached",7,1,9)));
        for (int i=0;i<3;i++) meter.chat(List.of(),List.of());
        meter.timeoutAt=4;
        assertThrows(java.net.SocketTimeoutException.class,() -> meter.chat(List.of(),List.of()));
        assertEquals(new Totals(4,120,8,80,3),meter.totals());
        assertNull(meter.totals().total());
    }
}
