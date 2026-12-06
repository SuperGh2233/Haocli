package com.haocli.agent;

import com.haocli.llm.LlmClient.Tool;
import com.haocli.testing.ScriptedLlmClient;
import com.haocli.tool.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static com.haocli.testing.ScriptedLlmClient.answer;
import static com.haocli.testing.ScriptedLlmClient.call;
import static com.haocli.testing.ScriptedLlmClient.toolCalls;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 协调者模式：主 Agent 只有派活和只读工具，写入交给子 Agent；工具限制是硬的，提示词只是补充。 */
class CoordinatorModeTest {
    @TempDir Path directory;

    private ToolRegistry registry() {
        var registry = new ToolRegistry();
        registry.setProjectPath(directory.toString());
        return registry;
    }

    private static List<String> names(List<Tool> tools) {
        return tools.stream().map(Tool::name).toList();
    }

    @Test
    void coordinatorCannotWriteButItsWorkerCan() throws Exception {
        var llm = ScriptedLlmClient.of(
                toolCalls(call("w0", "write_file", "{\"path\":\"x.txt\",\"content\":\"by coordinator\"}")),
                toolCalls(call("a1", ToolRegistry.SUB_AGENT_TOOL,
                        "{\"description\":\"写文件\",\"prompt\":\"创建 y.txt\",\"type\":\"general\"}")),
                toolCalls(call("c1", "write_file", "{\"path\":\"y.txt\",\"content\":\"by worker\"}")),
                answer("写好了"),
                answer("done"));
        var registry = registry();
        var agent = new Agent(llm, registry);
        agent.setCoordinatorMode(true);

        String output = agent.run("创建 y.txt");

        assertTrue(output.contains("done"), output);
        List<String> parentTools = names(llm.toolRequests().get(0));
        assertTrue(parentTools.contains(ToolRegistry.SUB_AGENT_TOOL) && parentTools.contains("read_file"));
        for (String hidden : List.of("write_file", "edit_file", "execute_command", "create_project", "save_memory")) {
            assertFalse(parentTools.contains(hidden), hidden);
        }
        assertFalse(Files.exists(directory.resolve("x.txt")), "协调者自己的写入被拒绝");
        assertTrue(llm.request(2).stream().anyMatch(m -> "tool".equals(m.role())
                && m.content().contains("TOOL_NOT_ADVERTISED")), "没开放的工具调用被框架拒绝");
        assertEquals("by worker", Files.readString(directory.resolve("y.txt")), "子 Agent 的写入不受限");
        assertTrue(names(llm.toolRequests().get(2)).contains("write_file"), "worker 保留自己的工具");
        assertTrue(llm.request(1).get(0).content().contains(CoordinatorPrompt.MARKER), "协调者提示词在主 Agent 上");
        assertFalse(llm.request(3).get(0).content().contains(CoordinatorPrompt.MARKER), "子 Agent 提示词不带它");
    }

    @Test
    void togglingRestoresToolsAndRewritesTheSystemPrompt() {
        var llm = ScriptedLlmClient.of();
        var registry = registry();
        var agent = new Agent(llm, registry);
        assertFalse(agent.coordinatorMode());
        assertFalse(agent.getConversationHistory().get(0).content().contains(CoordinatorPrompt.MARKER));

        agent.setCoordinatorMode(true);
        assertTrue(agent.getConversationHistory().get(0).content().contains(CoordinatorPrompt.MARKER));

        agent.setCoordinatorMode(false);
        assertFalse(agent.getConversationHistory().get(0).content().contains(CoordinatorPrompt.MARKER));
        assertTrue(names(registry.getToolDefinitions()).contains("write_file"));
    }

    @Test
    void restrictionOnlyAppliesToThreadsThatCanDelegate() {
        var registry = registry();
        registry.setCoordinatorMode(true);
        // 没有绑定子 Agent 启动器的线程（Plan 节点、Team 成员、SDK）派不了活，限制它们只会让它们什么都做不了
        assertTrue(names(registry.getToolDefinitions()).contains("write_file"));
        var previous = registry.bindSubAgentLauncher((description, prompt, explore) ->
                com.haocli.tool.ToolOutput.text("ok"));
        try {
            List<String> restricted = names(registry.getToolDefinitions());
            assertFalse(restricted.contains("write_file"));
            assertTrue(ToolRegistry.coordinatorTools().containsAll(restricted));
        } finally {
            registry.bindSubAgentLauncher(previous);
        }
    }
}
