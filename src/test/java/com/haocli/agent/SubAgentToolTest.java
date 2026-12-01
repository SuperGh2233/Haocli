package com.haocli.agent;

import com.haocli.llm.LlmClient.Message;
import com.haocli.llm.LlmClient.Tool;
import com.haocli.testing.ScriptedLlmClient;
import com.haocli.tool.ToolOutput;
import com.haocli.tool.ToolRegistry;
import com.haocli.tool.ToolStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static com.haocli.testing.ScriptedLlmClient.answer;
import static com.haocli.testing.ScriptedLlmClient.call;
import static com.haocli.testing.ScriptedLlmClient.toolCalls;
import static com.haocli.testing.ToolProtocolAssertions.assertToolCallsPaired;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 主 Agent 通过 agent 工具派子 Agent：隔离上下文、权限只收不放、不能嵌套、预算共用。 */
class SubAgentToolTest {
    @TempDir Path directory;

    @Test
    void mainAgentDelegatesAndOnlyTheConclusionComesBack() throws Exception {
        Files.writeString(directory.resolve("Main.java"), "class Main { SECRET_BODY_TOKEN }");
        var llm = ScriptedLlmClient.of(
                toolCalls(call("a1", ToolRegistry.SUB_AGENT_TOOL,
                        "{\"description\":\"找入口\",\"prompt\":\"找出 main 方法在哪个文件\",\"type\":\"explore\"}")),
                toolCalls(call("c1", "read_file", "{\"path\":\"Main.java\"}")),
                answer("入口在 Main.java"),
                answer("done"));
        var agent = new Agent(llm, registry());

        String output = agent.run("帮我找程序入口");

        assertTrue(output.contains("done"), output);
        assertEquals(4, llm.requests().size());
        assertTrue(names(llm.toolRequests().get(0)).contains(ToolRegistry.SUB_AGENT_TOOL), "主 Agent 能看到 agent 工具");
        List<String> childTools = names(llm.toolRequests().get(1));
        assertFalse(childTools.contains(ToolRegistry.SUB_AGENT_TOOL), "子 Agent 不能再派子 Agent");
        assertTrue(childTools.contains("read_file"));
        assertFalse(childTools.contains("write_file"), "explore 只给只读工具");

        List<Message> childFirst = llm.request(2);
        assertTrue(childFirst.get(0).content().contains("## 子 Agent"));
        assertTrue(childFirst.stream().anyMatch(m -> "找出 main 方法在哪个文件".equals(m.content())));
        assertFalse(childFirst.stream().anyMatch(m -> "帮我找程序入口".equals(m.content())), "子 Agent 看不到主对话");

        List<Message> parentSecond = llm.request(4);
        assertTrue(parentSecond.stream().anyMatch(m -> "tool".equals(m.role())
                && m.content().contains("入口在 Main.java")), "结论作为工具结果交回");
        assertFalse(parentSecond.stream().anyMatch(m -> m.content() != null
                && m.content().contains("SECRET_BODY_TOKEN")), "子 Agent 读到的内容不进主对话");
        assertToolCallsPaired(parentSecond);
    }

    @Test
    void exploreChildCannotWriteEvenIfItTries() throws Exception {
        var llm = ScriptedLlmClient.of(
                toolCalls(call("a1", ToolRegistry.SUB_AGENT_TOOL,
                        "{\"description\":\"看看\",\"prompt\":\"检查项目\",\"type\":\"explore\"}")),
                toolCalls(call("w1", "write_file", "{\"path\":\"x.txt\",\"content\":\"hi\"}")),
                answer("看完了"),
                answer("done"));
        var agent = new Agent(llm, registry());

        agent.run("看看项目");

        assertFalse(Files.exists(directory.resolve("x.txt")), "只读子 Agent 硬调写文件也被拒绝");
        assertTrue(llm.request(3).stream().anyMatch(m -> "tool".equals(m.role()) && m.content().contains("只读")));
    }

    @Test
    void generalChildCannotDelegateFurther() throws Exception {
        var llm = ScriptedLlmClient.of(
                toolCalls(call("a1", ToolRegistry.SUB_AGENT_TOOL,
                        "{\"description\":\"修改\",\"prompt\":\"做点事\",\"type\":\"general\"}")),
                toolCalls(call("a2", ToolRegistry.SUB_AGENT_TOOL,
                        "{\"description\":\"再派\",\"prompt\":\"嵌套\",\"type\":\"explore\"}")),
                answer("子任务完成"),
                answer("done"));
        var agent = new Agent(llm, registry());

        agent.run("改一下");

        assertEquals(4, llm.requests().size(), "没有孙 Agent 的请求");
        assertFalse(names(llm.toolRequests().get(1)).contains(ToolRegistry.SUB_AGENT_TOOL));
        assertTrue(names(llm.toolRequests().get(1)).contains("write_file"), "general 子 Agent 有和主 Agent 一样的工具");
        assertFalse(llm.request(3).stream().anyMatch(m -> "tool".equals(m.role())
                && m.content().contains("子 Agent「再派」完成")));
    }

    @Test
    void childUsageCountsAgainstTheParentLimits() throws Exception {
        Files.writeString(directory.resolve("a.txt"), "a");
        var llm = ScriptedLlmClient.of(
                toolCalls(call("a1", ToolRegistry.SUB_AGENT_TOOL,
                        "{\"description\":\"长任务\",\"prompt\":\"一直读\",\"type\":\"explore\"}")),
                toolCalls(call("r1", "read_file", "{\"path\":\"a.txt\"}")),
                toolCalls(call("r2", "read_file", "{\"path\":\"a.txt\",\"offset\":1}")),
                answer("子 Agent 的部分结论"),
                answer("主 Agent 的部分结论"),
                answer("unused"), answer("unused"), answer("unused"));
        var agent = new Agent(llm, registry());
        agent.setRunLimits(new RunLimits(3, Integer.MAX_VALUE, null));

        agent.run("做个长任务");

        assertEquals(5, llm.requests().size(), "父 Agent 3 次上限包括子 Agent 的请求，各收尾一次");
        assertTrue(llm.request(5).stream().anyMatch(m -> "tool".equals(m.role())
                && m.content().contains("达到上限前停止")));
    }

    @Test
    void toolOnlyExistsWhileAMainTurnIsBound() {
        var registry = registry();
        assertFalse(names(registry.getToolDefinitions()).contains(ToolRegistry.SUB_AGENT_TOOL));
        ToolOutput unbound = registry.executeToolOutput(ToolRegistry.SUB_AGENT_TOOL,
                "{\"description\":\"x\",\"prompt\":\"y\"}");
        assertEquals(ToolStatus.FAILED, unbound.status(), unbound.text());

        ToolRegistry.SubAgentLauncher previous = registry.bindSubAgentLauncher(
                (description, prompt, explore) -> ToolOutput.text("ok " + explore));
        try {
            assertTrue(names(registry.getToolDefinitions()).contains(ToolRegistry.SUB_AGENT_TOOL));
            assertEquals("ok true", registry.executeToolOutput(ToolRegistry.SUB_AGENT_TOOL,
                    "{\"description\":\"x\",\"prompt\":\"y\"}").text(), "默认只读探索");
            assertEquals(ToolStatus.FAILED, registry.executeToolOutput(ToolRegistry.SUB_AGENT_TOOL,
                    "{\"description\":\"x\",\"prompt\":\"y\",\"type\":\"root\"}").status());
        } finally {
            registry.bindSubAgentLauncher(previous);
        }
        assertFalse(names(registry.getToolDefinitions()).contains(ToolRegistry.SUB_AGENT_TOOL));
    }

    @Test
    void harnessSwitchTurnsTheToolOff() throws Exception {
        String old = System.getProperty(HarnessFeatures.PROPERTY);
        System.setProperty(HarnessFeatures.PROPERTY, "subagent");
        try {
            var llm = ScriptedLlmClient.of(answer("done"));
            new Agent(llm, registry()).run("你好");
            assertFalse(names(llm.toolRequests().get(0)).contains(ToolRegistry.SUB_AGENT_TOOL));
        } finally {
            if (old == null) System.clearProperty(HarnessFeatures.PROPERTY);
            else System.setProperty(HarnessFeatures.PROPERTY, old);
        }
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
