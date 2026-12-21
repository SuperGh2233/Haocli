package com.haocli.agent;

import com.haocli.llm.LlmClient;
import com.haocli.llm.LlmClient.Message;
import com.haocli.memory.AutoCompactionManager;
import com.haocli.memory.TokenBudget;
import com.haocli.testing.ScriptedLlmClient;
import com.haocli.tool.ToolRegistry;
import com.haocli.tool.ToolResultOffloader;
import com.haocli.tool.TurnToolPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static com.haocli.testing.ScriptedLlmClient.answer;
import static com.haocli.testing.ScriptedLlmClient.call;
import static com.haocli.testing.ScriptedLlmClient.toolCalls;
import static com.haocli.testing.ToolProtocolAssertions.assertToolCallsPaired;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 一批并行读取的中文文件，每个都不到单条落盘阈值（32,000 字符），合计却远超 32K 预算。
 * 第 4 层保护最近的结果，单靠它收不住；打开整批上限后，下一次请求回到预算以内。
 */
class ContextBatchOverloadTest {
    private static final int BUDGET = 32_000;
    private static final int FILES = 8;

    @TempDir Path directory;

    @Test
    void oneBatchOfMediumCjkResultsOverflowsWithoutTheBatchLimitAndFitsWithIt() throws Exception {
        for (int i = 0; i < FILES; i++) {
            StringBuilder text = new StringBuilder();
            for (int line = 0; line < 280; line++) text.append("说明".repeat(50)).append('\n');
            Files.writeString(directory.resolve("Doc" + i + ".md"), text.toString());
        }

        int withoutLimit = secondRequestTokens(0);
        int withLimit = secondRequestTokens(16_000);

        assertTrue(withoutLimit > BUDGET, "复现：默认设置下第二次请求仍超预算 " + withoutLimit);
        assertTrue(withLimit <= BUDGET, "整批上限打开后回到预算以内 " + withLimit);
    }

    private int secondRequestTokens(int batchMaxTokens) {
        List<LlmClient.ToolCall> reads = new ArrayList<>();
        for (int i = 0; i < FILES; i++) reads.add(call("r" + i, "read_file", "{\"path\":\"Doc" + i + ".md\"}"));
        var llm = ScriptedLlmClient.of(toolCalls(reads.toArray(LlmClient.ToolCall[]::new)), answer("done"));
        var registry = new ToolRegistry();
        registry.setProjectPath(directory.toString());
        registry.setToolResultOffloader(new ToolResultOffloader(directory, true, 32_000, batchMaxTokens));
        var conversation = new ConversationContext("react", "agent", new AutoCompactionManager(llm), () -> 0);
        conversation.append(Message.system("System"), "system_prompt");
        conversation.append(Message.user("读一下这些文档"), "user_input");
        var layers = new AutoCompactionManager.Layers(false, false, true, false);
        var loop = new AgentLoop(registry, conversation, () -> List.of(new ContextCompactionHook(layers, registry)));

        var result = loop.run(new AgentLoop.Turn(llm, TurnToolPolicy.fromUserInput("读一下这些文档"), null,
                AgentLoop.Host.STREAMED, () -> BUDGET, event -> { }));

        assertEquals(AgentLoop.Status.COMPLETED, result.status());
        assertEquals(2, llm.requests().size());
        List<Message> second = llm.request(2);
        assertEquals(FILES, second.stream().filter(m -> "tool".equals(m.role())).count(), "8 条结果都在，顺序不变");
        for (int i = 0; i < FILES; i++) {
            String id = "r" + i;
            assertTrue(second.stream().anyMatch(m -> id.equals(m.toolCallId())), id);
        }
        assertToolCallsPaired(second);
        return TokenBudget.estimateMessagesTokens(second);
    }
}
