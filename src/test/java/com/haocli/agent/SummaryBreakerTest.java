package com.haocli.agent;

import com.haocli.llm.LlmClient.Message;
import com.haocli.memory.AutoCompactionManager;
import com.haocli.testing.ScriptedLlmClient;
import org.junit.jupiter.api.Test;

import java.util.List;

import static com.haocli.testing.ScriptedLlmClient.answer;
import static com.haocli.testing.ScriptedLlmClient.call;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 自动摘要连续失败后熔断；紧急摘要不受限；摘要期间不嵌套。 */
class SummaryBreakerTest {
    private static final String GOOD = """
            ## 当前目标与成功条件
            Current task
            ## 用户要求与已确认决定
            Preserve constraints
            ## 已完成工作及证据
            Read earlier files
            ## 未解决问题与下一步
            Finish
            """;

    private static ConversationContext conversation(ScriptedLlmClient llm) {
        var c = new ConversationContext("react", "agent", new AutoCompactionManager(llm), () -> 0);
        c.append(Message.system("System"), "system_prompt");
        c.append(Message.user("Current task"), "user_input");
        for (int i = 0; i < 4; i++) {
            String id = "result-" + i;
            c.append(Message.assistant("", List.of(call(id, "read_file", "{\"path\":\"f" + i + "\"}"))), "llm_response");
            c.append(Message.tool(id, "output " + "a".repeat(12_000)), "tool_execution");
        }
        return c;
    }

    @Test
    void breakerOpensAfterThreeFailuresAndSkipsTheModelCall() {
        var llm = ScriptedLlmClient.of();
        var c = conversation(llm);
        for (int i = 0; i < ConversationContext.SUMMARY_FAILURE_LIMIT; i++) {
            assertFalse(c.summarizeForRequest(10_000, false));
        }
        assertTrue(c.summaryBreakerOpen());
        int calls = llm.requests().size();
        assertFalse(c.summarizeForRequest(10_000, false));
        assertEquals(calls, llm.requests().size(), "熔断后不再请求模型");
        assertEquals(ConversationContext.SUMMARY_FAILURE_LIMIT, c.summaryFailures());
    }

    @Test
    void emergencySummaryIgnoresBreakerAndSuccessResetsCounter() {
        var llm = ScriptedLlmClient.of(answer(GOOD)).onRequest((number, messages) -> {
            if (number <= ConversationContext.SUMMARY_FAILURE_LIMIT) throw new IllegalStateException("boom");
        });
        var c = conversation(llm);
        for (int i = 0; i < ConversationContext.SUMMARY_FAILURE_LIMIT; i++) {
            assertThrows(IllegalStateException.class, () -> c.summarizeForRequest(10_000, false));
        }
        assertTrue(c.summaryBreakerOpen(), "异常也计入连续失败");
        assertFalse(c.summarizeForRequest(10_000, false), "自动触发被熔断挡住");
        assertTrue(c.summarizeForRequest(10_000, true), "紧急摘要照常尝试并成功");
        assertFalse(c.summaryBreakerOpen());
        assertEquals(0, c.summaryFailures());
    }

    @Test
    void summarizingDoesNotNestInsideItself() {
        var holder = new java.util.concurrent.atomic.AtomicReference<ConversationContext>();
        var nested = new java.util.concurrent.atomic.AtomicReference<Boolean>();
        var llm = ScriptedLlmClient.of(answer(GOOD)).onRequest((number, messages) -> {
            if (nested.get() == null) nested.set(holder.get().summarizeForRequest(10_000, true));
        });
        var c = conversation(llm);
        holder.set(c);
        assertTrue(c.summarizeForRequest(10_000, false));
        assertEquals(Boolean.FALSE, nested.get(), "摘要请求期间再次触发摘要会被挡住");
    }
}
