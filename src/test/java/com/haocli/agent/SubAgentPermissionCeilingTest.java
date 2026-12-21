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

/**
 * 父 Agent 的权限是子 Agent 的上限：只读子 Agent 不能借 Shell 或 MCP 间接写入，
 * 父 Agent 这一轮被收掉的工具，子 Agent 也拿不到。
 */
class SubAgentPermissionCeilingTest {
    @TempDir Path directory;

    @Test
    void readOnlyChildCannotWriteThroughTheShellAndOnlySeesReadOnlyBuiltins() throws Exception {
        var llm = ScriptedLlmClient.of(
                toolCalls(call("a1", ToolRegistry.SUB_AGENT_TOOL,
                        "{\"description\":\"看看\",\"prompt\":\"检查项目\",\"type\":\"explore\"}")),
                toolCalls(call("s1", "execute_command", "{\"command\":\"echo hi > shell.txt\"}")),
                answer("看完了"),
                answer("done"));
        var agent = new Agent(llm, registry());

        agent.run("看看项目");

        assertEquals(4, llm.requests().size(), "子 Agent 确实跑了");
        assertFalse(Files.exists(directory.resolve("shell.txt")), "只读子 Agent 硬调 Shell 也写不进文件");
        List<String> childTools = names(llm.toolRequests().get(1));
        assertFalse(childTools.isEmpty());
        assertTrue(ToolRegistry.readOnlyBuiltinTools().containsAll(childTools),
                "只读子 Agent 只拿到只读内置工具（不含 Shell、不含任何 mcp__ 工具）: " + childTools);
        assertTrue(llm.request(3).stream().anyMatch(m -> "tool".equals(m.role()) && "s1".equals(m.toolCallId())
                && !m.content().contains("hi")), "拒绝结果回给子 Agent");
    }

    @Test
    void toolsTheParentTurnDoesNotHaveAreNotHandedToTheChild() throws Exception {
        var llm = ScriptedLlmClient.of(
                toolCalls(call("a1", ToolRegistry.SUB_AGENT_TOOL,
                        "{\"description\":\"整理\",\"prompt\":\"整理这个标题相关的本地笔记\",\"type\":\"general\"}")),
                toolCalls(call("f1", "web_fetch", "{\"url\":\"https://example.invalid/notes\"}")),
                answer("整理完了"),
                answer("done"));
        var agent = new Agent(llm, registry());

        // 输入像一个标题时，这一轮关掉联网工具（AGENTS.md 的规则）；可写的 general 子 Agent 也不能多拿。
        agent.run("《Agent 工程实践》");

        List<String> parentTools = names(llm.toolRequests().get(0));
        assertTrue(parentTools.contains(ToolRegistry.SUB_AGENT_TOOL), parentTools.toString());
        assertFalse(parentTools.contains("web_fetch"));
        assertEquals(4, llm.requests().size(), "子 Agent 确实跑了");
        List<String> childTools = names(llm.toolRequests().get(1));
        assertTrue(childTools.contains("write_file"), "general 子 Agent 仍有写工具");
        assertFalse(childTools.contains("web_fetch"), "父 Agent 这一轮没有的联网工具，子 Agent 也没有: " + childTools);
        assertFalse(childTools.contains("web_search"), childTools.toString());
        assertTrue(llm.request(3).stream().anyMatch(m -> "tool".equals(m.role()) && "f1".equals(m.toolCallId())),
                "硬调被拒，结果仍和调用配对");
    }

    private ToolRegistry registry() {
        var registry = new ToolRegistry();
        registry.setProjectPath(directory.toString());
        return registry;
    }

    private static List<String> names(List<Tool> tools) {
        return tools.stream().map(Tool::name).toList();
    }
}
