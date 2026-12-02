package com.haocli.agent;

import com.haocli.llm.LlmClient;
import com.haocli.memory.ToolResultClearer;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 子 Agent 的结果读不回来，投影清理和 Snip 都不能动它。 */
class ContextPruningSubAgentTest {
    private static List<LlmClient.Message> history(String tool, int rounds) {
        List<LlmClient.Message> history = new ArrayList<>();
        history.add(LlmClient.Message.system("s"));
        history.add(LlmClient.Message.user("task"));
        for (int i = 0; i < rounds; i++) {
            String id = "c" + i;
            history.add(LlmClient.Message.assistant(null, "", List.of(
                    new LlmClient.ToolCall(id, new LlmClient.ToolCall.Function(tool, "{}")))));
            history.add(LlmClient.Message.tool(id, "结论 " + i + " " + "x".repeat(2_000)));
        }
        return history;
    }

    @Test
    void clearResultsAndSnipSkipSubAgentTools() {
        for (String tool : List.of("agent", "send_message", "stop_agent")) {
            var h = history(tool, 8);
            assertEquals(0, ContextPruning.clearResults(h, 1, Set.of()).count(), tool);
            assertEquals(0, ContextPruning.clearIdleResults(h, 1, Set.of()).count(), tool);
            assertTrue(ContextPruning.snipCandidates(h, 1).isEmpty(), tool);
        }
    }

    @Test
    void controlCaseReadFileIsStillCleared() {
        var h = history("read_file", 8);
        assertTrue(ContextPruning.clearResults(h, 1, Set.of()).count() > 0);
        assertTrue(ToolResultClearer.PLACEHOLDER_PREFIX.length() > 0);
    }
}
