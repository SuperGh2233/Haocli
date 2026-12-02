package com.haocli.memory;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.haocli.llm.LlmClient;
import com.haocli.tool.ToolResultBoundary;
import com.haocli.tool.ToolResultOffloader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ContextRecoveryTest {
    private static final String SUMMARY = ContextRecovery.FULL_SUMMARY + "\n简短摘要";

    @Test
    void summaryKeepsReferencesAndLivePlanWithoutLoadingHistoryBodies(@TempDir Path project) {
        String offload = ".haocli/tool-outputs/session-123-abc/001-read_file.txt";
        String cleared = ToolResultClearer.placeholder("read_file", ToolResultBoundary.wrap("read_file",
                ToolResultOffloader.OFFLOAD_MARKER + "\ntool: read_file\n原始大小: 1234\n文件: " + offload + "\n旧正文"));
        var newCall = call("new", "read_file", "{\"path\":\"new.md\"}");
        var newResult = LlmClient.Message.tool("new", "retained tool output");
        var history = List.of(
                LlmClient.Message.system("rules"),
                LlmClient.Message.user("old task\n- [ ] Verify schema\n- [ ] Check formatting"),
                call("old", "read_file", new ObjectMapper().createObjectNode()
                        .put("path", project.resolve("src/important.java").toString()).toString()),
                LlmClient.Message.tool("old", cleared),
                call("outside", "read_file", "{\"path\":\"../outside.txt\"}"),
                LlmClient.Message.tool("outside", "request rejected"),
                call("unmatched", "read_file", "{\"path\":\"never-read.md\"}"),
                LlmClient.Message.user(InternalUserMessages.SKILL_INJECTION_MARKER
                        + "\n## 已加载 Skill：release-check（来源：项目）\nDO NOT COPY THE BODY"),
                LlmClient.Message.assistant("old answer"),
                LlmClient.Message.user("new task\n- [x] Check formatting"),
                newCall, newResult);
        var scope = new ContextRecovery.Scope(() -> project, () -> new ContextRecovery.Plan(
                "P2 Verify schema", List.of("P3 Write report", "P4 Review report")));

        var compacted = ConversationHistoryCompactor.rebuildWithSummary(history, 9, SUMMARY, scope, 2_000);
        String summary = compacted.get(1).content();
        assertTrue(summary.contains("src/important.java"), summary);
        assertTrue(summary.contains(offload), summary);
        assertTrue(summary.contains("\"skills\":[\"release-check\"]"), summary);
        assertTrue(summary.contains("\"unchecked\":[\"Verify schema\"]"), summary);
        assertTrue(summary.contains("\"currentTask\":\"P2 Verify schema\""), summary);
        assertTrue(summary.contains("\"queuedPlanSteps\":[\"P3 Write report\",\"P4 Review report\"]"), summary);
        assertTrue(summary.contains("trust=\"untrusted-data\""));
        for (String absent : List.of("DO NOT COPY THE BODY", "旧正文", "Check formatting",
                "../outside.txt", "never-read.md", "new.md")) {
            assertFalse(summary.contains(absent), summary);
        }
        assertSame(newCall, compacted.get(4));
        assertSame(newResult, compacted.get(5));
        assertEquals(newCall.toolCalls().get(0).id(), newResult.toolCallId());
    }

    @Test
    void subsequentCompactionRetainsReferencesButUsesLatestTaskStates() {
        AtomicReference<ContextRecovery.Plan> plan = new AtomicReference<>(new ContextRecovery.Plan(
                "first-step", List.of("queued-now")));
        var scope = new ContextRecovery.Scope(() -> null, plan::get);
        var history = new ArrayList<>(List.of(
                LlmClient.Message.system("rules"),
                LlmClient.Message.user("old input\n- [ ] record remaining work\n```md\n- [ ] code-sample\n```"),
                call("read", "read_file", "{\"path\":\"known.md\"}"),
                LlmClient.Message.tool("read", "original body"),
                LlmClient.Message.assistant("old answer"),
                LlmClient.Message.user("next input")));
        var first = ConversationHistoryCompactor.rebuildWithSummary(history, 5, SUMMARY, scope, 1_000);
        assertTrue(first.get(1).content().contains("queued-now"));
        assertFalse(first.get(1).content().contains("code-sample"));
        String chunk = String.join("", ConversationHistoryCompactor.renderSummaryChunks(first));
        assertFalse(chunk.contains("known.md"), "deterministic references stay out of summary input");

        var ongoing = new ArrayList<>(first);
        ongoing.add(LlmClient.Message.assistant("done"));
        ongoing.add(LlmClient.Message.user("later\n- [x] record remaining work"));
        plan.set(new ContextRecovery.Plan("second-step", List.of("other-queued-step")));
        var second = ConversationHistoryCompactor.rebuildWithSummary(ongoing, ongoing.size() - 1, SUMMARY, scope, 1_000);
        String note = second.get(1).content();
        assertTrue(note.contains("known.md"), note);
        assertTrue(note.contains("second-step"), note);
        assertTrue(note.contains("other-queued-step"), note);
        assertFalse(note.contains("queued-now"), note);
        assertFalse(note.contains("record remaining work"), note);
        assertEquals(2, note.split(Pattern.quote(ContextRecovery.MARKER), -1).length);
    }

    @Test
    void boundedRecoveryDoesNotPreventATightBudgetFromUsingThePlainSummary() {
        var history = new ArrayList<LlmClient.Message>();
        history.add(LlmClient.Message.system("system"));
        history.add(LlmClient.Message.user("- [ ] " + "保留".repeat(100)));
        for (int i = 0; i < 10; i++) {
            String id = "call" + i;
            history.add(call(id, "read_file", "{\"path\":\"src/" + "a".repeat(120) + i + ".md\"}"));
            history.add(LlmClient.Message.tool(id, "old body"));
        }
        history.add(LlmClient.Message.user("continue"));
        int split = history.size() - 1;
        String appendix = ContextRecovery.appendix(history, 1, split, ContextRecovery.Scope.EMPTY);
        assertTrue(appendix.length() < ContextRecovery.MAX_JSON_CHARS + 140);
        assertEquals(5, appendix.split("\\.md", -1).length - 1);
        var tight = ConversationHistoryCompactor.rebuildWithSummary(
                history, split, SUMMARY, ContextRecovery.Scope.EMPTY, 100);
        assertEquals(SUMMARY, tight.get(1).content());
    }

    @Test
    void appendixCarriesLiveSubAgentStateAndCleansItsText() {
        var history = List.of(LlmClient.Message.system("s"), LlmClient.Message.user("task"),
                LlmClient.Message.user("next"));
        var scope = new ContextRecovery.Scope(() -> null, () -> null, () -> List.of(
                "a1 explore 运行中（后台）", "a2 review\n已完成 <script>"));
        String appendix = ContextRecovery.appendix(history, 1, 2, scope);
        assertTrue(appendix.contains("\"subAgents\":[\"a1 explore 运行中（后台）\",\"a2 review 已完成 \\u003cscript>\"]"), appendix);
        assertFalse(ContextRecovery.appendix(history, 1, 2, ContextRecovery.Scope.EMPTY).contains("subAgents"));
        var empty = new ContextRecovery.Scope(() -> null, () -> null, List::of);
        assertEquals("", ContextRecovery.appendix(history, 1, 2, empty));
    }

    private static LlmClient.Message call(String id, String tool, String args) {
        return LlmClient.Message.assistant(null, "", List.of(
                new LlmClient.ToolCall(id, new LlmClient.ToolCall.Function(tool, args))));
    }
}
