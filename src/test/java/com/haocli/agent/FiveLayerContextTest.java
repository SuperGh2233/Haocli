package com.haocli.agent;

import com.haocli.agent.event.AgentEvent;
import com.haocli.history.ConversationLedger;
import com.haocli.llm.LlmClient;
import com.haocli.llm.LlmClient.Message;
import com.haocli.memory.AutoCompactionManager;
import com.haocli.memory.TokenBudget;
import com.haocli.memory.ToolResultClearer;
import com.haocli.testing.ScriptedLlmClient;
import com.haocli.tool.ToolRegistry;
import com.haocli.tool.TurnToolPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

import static com.haocli.testing.ScriptedLlmClient.answer;
import static com.haocli.testing.ScriptedLlmClient.call;
import static com.haocli.testing.ScriptedLlmClient.toolCalls;
import static com.haocli.testing.ToolProtocolAssertions.assertToolCallsPaired;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class FiveLayerContextTest {
    @TempDir Path directory;

    @Test
    void snipUsesTheOrdinaryToolPipelineAndPreservesOriginalRecords() throws Exception {
        var llm = ScriptedLlmClient.of(
                toolCalls(call("snip1", ToolRegistry.CONTEXT_SNIP_TOOL, "{\"message_id\":\"m-result-0\"}"),
                        call("recent", ToolRegistry.CONTEXT_SNIP_TOOL, "{\"message_id\":\"m-result-7\"}"),
                        call("invalid", ToolRegistry.CONTEXT_SNIP_TOOL, "{\"message_id\":\"m1-1\"}")),
                answer("done"));
        var registry = registry();
        var conversation = conversation(llm);
        var ledger = ConversationLedger.open(directory, "snip");
        conversation.attachLedger(ledger);
        for (int i = 0; i < 8; i++) appendBatch(conversation, "read_file", i, 800);
        var events = new ArrayList<AgentEvent>();
        var layers = new AutoCompactionManager.Layers(true, false, false, false);
        var loop = new AgentLoop(registry, conversation, () -> List.of(new ContextCompactionHook(layers, registry)));

        var result = loop.run(new AgentLoop.Turn(llm, TurnToolPolicy.fromUserInput("inspect code"), null,
                AgentLoop.Host.STREAMED, () -> 95_000, events::add));

        assertEquals(AgentLoop.Status.COMPLETED, result.status());
        assertEquals(2, llm.requests().size());
        assertTrue(llm.toolRequests().get(0).stream().anyMatch(t -> ToolRegistry.CONTEXT_SNIP_TOOL.equals(t.name())));
        assertFalse(hasResult(llm.request(2), "result-0"));
        assertTrue(hasResult(llm.request(2), "result-1"));
        assertTrue(llm.request(2).stream().anyMatch(m -> "Current task".equals(m.content())));
        assertToolCallsPaired(conversation.messages());
        assertTrue(ledger.readAll().stream().anyMatch(entry -> entry.message() != null
                && "result-0".equals(entry.message().toolCallId())));
        assertEquals(2, events.stream().filter(AgentEvent.ContextCompacted.class::isInstance)
                .map(AgentEvent.ContextCompacted.class::cast).mapToInt(AgentEvent.ContextCompacted::trimmed).sum());
    }

    @Test
    void snipToolStaysListedAndTheCatalogRidesOnTheLastMessageOnlyUnderPressure() {
        var conversation = conversation(ScriptedLlmClient.of());
        for (int i = 0; i < 8; i++) appendBatch(conversation, "read_file", i, 800);
        var original = List.copyOf(conversation.messages());
        var registry = registry();
        var hook = new ContextCompactionHook(new AutoCompactionManager.Layers(true, false, false, false), registry);
        var snipTool = registry.contextSnipDefinition();
        int tokens = TokenBudget.estimateMessagesTokens(original)
                + com.haocli.memory.MemoryEntry.estimateTokens(
                        new com.fasterxml.jackson.databind.ObjectMapper().valueToTree(List.of(snipTool)).toString());

        var relaxed = hook.prepareRequest(new TurnHook.Request(conversation.messages(), List.of(), true),
                context(conversation, tokens * 2));
        assertTrue(relaxed.tools().stream().anyMatch(t -> ToolRegistry.CONTEXT_SNIP_TOOL.equals(t.name())),
                "工具列表不随候选和压力变化，提示缓存才稳定");
        assertEquals(original, relaxed.messages());

        var pressured = hook.prepareRequest(new TurnHook.Request(conversation.messages(), List.of(), true),
                context(conversation, (int) (tokens / 0.75)));
        assertTrue(pressured.tools().stream().anyMatch(t -> ToolRegistry.CONTEXT_SNIP_TOOL.equals(t.name())));
        assertEquals(original.size(), pressured.messages().size(), "不另插 user 消息");
        Message last = pressured.messages().get(pressured.messages().size() - 1);
        assertEquals("tool", last.role());
        assertTrue(last.content().contains(ContextCompactionHook.SNIP_MARKER), last.content());
        assertTrue(last.content().contains("m-result-0"), last.content());
        assertFalse(last.content().contains("m-result-7"), "最近 5 条结果不在目录里");
        assertEquals(original, conversation.messages(), "目录只进这次请求");
    }

    @Test
    void earlierSnipSelectionsAreRemovedWithTheNextSnip() {
        var conversation = conversation(ScriptedLlmClient.of());
        for (int i = 0; i < 8; i++) appendBatch(conversation, "read_file", i, 800);
        conversation.append(Message.assistant("", List.of(call("old-snip", ToolRegistry.CONTEXT_SNIP_TOOL,
                "{\"message_id\":\"m-gone\"}"))), "llm_response");
        conversation.append(Message.tool("old-snip", "Selection submitted."), "tool_execution");
        conversation.append(Message.assistant("", List.of(call("new-snip", ToolRegistry.CONTEXT_SNIP_TOOL,
                "{\"message_id\":\"m-result-0\"}"))), "llm_response");
        conversation.append(Message.tool("new-snip", "Selection submitted."), "tool_execution");
        var hook = new ContextCompactionHook(new AutoCompactionManager.Layers(true, false, false, false), registry());

        hook.afterToolResults(List.of(new ToolRegistry.ToolExecutionResult("new-snip",
                ToolRegistry.CONTEXT_SNIP_TOOL, "{\"message_id\":\"m-result-0\"}",
                "Selection submitted.", 1L, false, List.of(), true, List.of())), context(conversation, 95_000));

        assertFalse(hasResult(conversation.messages(), "result-0"));
        assertFalse(hasResult(conversation.messages(), "old-snip"));
        assertTrue(hasResult(conversation.messages(), "new-snip"), "刚执行的这一批保留");
        assertToolCallsPaired(conversation.messages());
    }

    @Test
    void microCompactAfterOneHourKeepsNewestFiveRecoverableResultsAndAllTaskOutputs() throws Exception {
        var llm = ScriptedLlmClient.of();
        var conversation = conversation(llm);
        String[] tools = {"read_file", "execute_command", "grep_code", "glob_files", "web_search",
                "edit_file", "write_file", "read_file", "read_file", "grep_code", "edit_file", "write_file",
                "agent_output", "task_status"};
        for (int i = 0; i < tools.length; i++) appendBatch(conversation, tools[i], i, i == 0 ? 1 : 1_000);
        var unmodified = List.copyOf(conversation.messages());
        long last = 10_000L;
        conversation.restoreHistory(unmodified.get(0), unmodified, "previous", last);
        var ledger = ConversationLedger.open(directory, "micro");
        conversation.attachLedger(ledger);
        var clock = new AtomicLong(last + ContextCompactionHook.CACHE_IDLE_MILLIS);
        var hook = new ContextCompactionHook(new AutoCompactionManager.Layers(false, true, false, false),
                registry(), clock::get);
        var context = context(conversation, 95_000);

        hook.prepareRequest(request(conversation), context);
        assertEquals(unmodified, conversation.messages());
        clock.incrementAndGet();
        hook.prepareRequest(request(conversation), context);

        for (int i = 0; i < 7; i++) assertTrue(result(conversation.messages(), i)
                .contains(ToolResultClearer.PLACEHOLDER_PREFIX), tools[i]);
        for (int i = 7; i < tools.length; i++) assertEquals(result(unmodified, i), result(conversation.messages(), i));
        assertToolCallsPaired(conversation.messages());
        assertEquals(1, ledger.readAll().stream()
                .filter(entry -> ConversationLedger.VIEW_CHECKPOINT_EVENT.equals(entry.event())).count());
        assertTrue(llm.requests().isEmpty());
    }

    @Test
    void collapseClearsOldestResultsOnceAndLaterRequestsOnlyAppend() throws Exception {
        var conversation = conversation(ScriptedLlmClient.of());
        for (int i = 0; i < 10; i++) appendBatch(conversation, "read_file", i, 4_000);
        appendBatch(conversation, "task_status", 10, 1_000);
        var original = List.copyOf(conversation.messages());
        var ledger = ConversationLedger.open(directory, "projection");
        conversation.attachLedger(ledger);
        var layers = new AutoCompactionManager.Layers(false, false, true, false);
        int tokens = TokenBudget.estimateMessagesTokens(original);
        var below = new ContextCompactionHook(layers, registry())
                .prepareRequest(request(conversation), context(conversation, (int) Math.ceil(tokens / 0.89)));
        assertEquals(original, below.messages());
        assertTrue(conversation.collapsedToolResults().isEmpty());

        int budget = (int) (tokens / 0.92);
        var events = new AtomicInteger();
        var first = new ContextCompactionHook(layers, registry())
                .prepareRequest(request(conversation), context(conversation, budget, events));
        assertTrue(TokenBudget.estimateMessagesTokens(first.messages()) * 100L < 60L * budget);
        assertTrue(cleared(first.messages()) >= 1 && cleared(first.messages()) <= 5);
        for (int i = 5; i <= 10; i++) assertEquals(result(original, i), result(first.messages(), i));
        assertEquals(1, events.get());

        // 每轮都会新建 hook；重读的结果只在末尾追加，清过的集合不变，前缀逐字相同。
        List<Message> previous = first.messages();
        for (int i = 11; i < 14; i++) {
            appendBatch(conversation, "read_file", i, 1_000);
            var next = new ContextCompactionHook(layers, registry())
                    .prepareRequest(request(conversation), context(conversation, budget, events));
            assertEquals(previous, next.messages().subList(0, previous.size()));
            previous = next.messages();
        }
        for (int i = 11; i < 14; i++) assertEquals(result(conversation.messages(), i), result(previous, i));
        assertEquals(1, events.get(), "清过的集合没变时不算再次触发");
        assertToolCallsPaired(previous);
        assertEquals(original, conversation.messages().subList(0, original.size()));
        assertTrue(ledger.readAll().stream().noneMatch(entry ->
                ConversationLedger.VIEW_CHECKPOINT_EVENT.equals(entry.event())));
    }

    @Test
    void collapseKeepsOnlyTwoRecentResultsWhenFiveStillExceedNinetyFivePercent() {
        var conversation = conversation(ScriptedLlmClient.of());
        for (int i = 0; i < 10; i++) appendBatch(conversation, "read_file", i, 4_000);
        var original = List.copyOf(conversation.messages());
        var hook = new ContextCompactionHook(new AutoCompactionManager.Layers(false, false, true, false), registry());
        int tokens = TokenBudget.estimateMessagesTokens(original);

        var strong = hook.prepareRequest(request(conversation), context(conversation, (int) (tokens / 1.94)));

        assertEquals(8, cleared(strong.messages()));
        for (int i = 8; i < 10; i++) assertEquals(result(original, i), result(strong.messages(), i));
        assertEquals(original, conversation.messages());
    }

    @Test
    void clearingHistoryForgetsWhichResultsWereCollapsed() {
        var conversation = conversation(ScriptedLlmClient.of());
        for (int i = 0; i < 10; i++) appendBatch(conversation, "read_file", i, 4_000);
        int tokens = TokenBudget.estimateMessagesTokens(conversation.messages());
        new ContextCompactionHook(new AutoCompactionManager.Layers(false, false, true, false), registry())
                .prepareRequest(request(conversation), context(conversation, (int) (tokens / 0.92)));
        assertFalse(conversation.collapsedToolResults().isEmpty());

        conversation.clearHistory("test");

        assertTrue(conversation.collapsedToolResults().isEmpty());
    }

    @Test
    void projectionCanBringTheRequestBelowTheSummaryThresholdWithoutAnExtraApiCall() {
        var llm = ScriptedLlmClient.of();
        var conversation = conversation(llm);
        for (int i = 0; i < 9; i++) appendBatch(conversation, "read_file", i, 5_000);
        var original = List.copyOf(conversation.messages());
        var hook = new ContextCompactionHook(new AutoCompactionManager.Layers(false, false, true, true), registry());

        var projected = hook.prepareRequest(request(conversation), context(conversation, 10_000));

        assertTrue(TokenBudget.estimateMessagesTokens(original) > 10_000);
        assertTrue(TokenBudget.estimateMessagesTokens(projected.messages()) < 10_000);
        assertEquals(original, conversation.messages());
        assertTrue(llm.requests().isEmpty());
    }

    @Test
    void automaticSummaryCanRewriteOneLongUserTurnAndKeepsCurrentInputAndLatestToolPair() {
        var llm = ScriptedLlmClient.of(answer("""
                ## 当前目标与成功条件
                Current task
                ## 用户要求与已确认决定
                Preserve constraints
                ## 已完成工作及证据
                Read earlier files
                ## 未解决问题与下一步
                Finish
                """)).onRequest((number, messages) -> assertTrue(messages.get(1).content().contains("result-3")));
        var conversation = conversation(llm);
        for (int i = 0; i < 4; i++) appendBatch(conversation, "read_file", i, 12_000);
        int before = TokenBudget.estimateMessagesTokens(conversation.messages());
        var hook = new ContextCompactionHook(new AutoCompactionManager.Layers(false, false, false, true), registry());
        var events = new AtomicInteger();
        var result = hook.prepareRequest(request(conversation), new TurnHook.Context() {
            public ConversationContext conversation() { return conversation; }
            public int compressionTriggerTokens() { return 10_000; }
            public void notice(String text) { }
            public void emit(AgentEvent event) { events.incrementAndGet(); }
        });

        assertEquals(1, events.get());
        assertEquals(1, llm.requests().size());
        assertTrue(TokenBudget.estimateMessagesTokens(result.messages()) < before);
        assertTrue(result.messages().stream().anyMatch(message -> "Current task".equals(message.content())));
        assertTrue(hasResult(result.messages(), "result-3"));
        assertFalse(hasResult(result.messages(), "result-0"));
        assertToolCallsPaired(result.messages());
    }

    private ToolRegistry registry() {
        var registry = new ToolRegistry();
        registry.setProjectPath(directory.toString());
        return registry;
    }

    private static ConversationContext conversation(LlmClient llm) {
        var conversation = new ConversationContext("react", "agent", new AutoCompactionManager(llm), () -> 0);
        conversation.append(Message.system("System"), "system_prompt");
        conversation.append(Message.user("Current task"), "user_input");
        return conversation;
    }

    private static TurnHook.Context context(ConversationContext conversation, int budget) {
        return new TurnHook.Context() {
            public ConversationContext conversation() { return conversation; }
            public int compressionTriggerTokens() { return budget; }
            public void notice(String text) { }
        };
    }

    private static TurnHook.Context context(ConversationContext conversation, int budget, AtomicInteger events) {
        return new TurnHook.Context() {
            public ConversationContext conversation() { return conversation; }
            public int compressionTriggerTokens() { return budget; }
            public void notice(String text) { }
            public void emit(AgentEvent event) {
                if (event instanceof AgentEvent.ContextCompacted c && "context_collapse".equals(c.trigger())) {
                    events.incrementAndGet();
                }
            }
        };
    }

    private static TurnHook.Request request(ConversationContext conversation) {
        return new TurnHook.Request(conversation.messages(), List.of(), false);
    }

    private static void appendBatch(ConversationContext conversation, String name, int index, int size) {
        String id = "result-" + index;
        conversation.append(Message.assistant("", List.of(call(id, name, "{\"path\":\"file" + index + "\"}"))),
                "llm_response");
        conversation.append(Message.tool(id, "output-" + index + " " + "a".repeat(size)), "tool_execution");
    }

    private static boolean hasResult(List<Message> messages, String id) {
        return messages.stream().anyMatch(message -> id.equals(message.toolCallId()));
    }

    private static String result(List<Message> messages, int index) {
        return messages.stream().filter(message -> ("result-" + index).equals(message.toolCallId()))
                .findFirst().orElseThrow().content();
    }

    private static long cleared(List<Message> messages) {
        return messages.stream().filter(message -> message.content() != null
                && message.content().contains(ToolResultClearer.PLACEHOLDER_PREFIX)).count();
    }
}
