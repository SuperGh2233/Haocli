package com.haocli.render;

import com.haocli.llm.LlmClient;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ToolCallSummaryTest {

    @Test
    void toolLabelRendersBuiltinTools() {
        assertEquals("📖 读取 1 个文件", ToolCallSummary.label("read_file", 1));
        assertEquals("✏️ 写入 2 个文件", ToolCallSummary.label("write_file", 2));
        assertEquals("⚡ 执行 1 条命令", ToolCallSummary.label("execute_command", 1));
    }

    @Test
    void toolLabelRendersMcpTool() {
        assertEquals("🔌 调用 MCP 工具 chrome-devtools.click",
                ToolCallSummary.label("mcp__chrome-devtools__click", 1));
    }

    @Test
    void keyParamPullsOutPath() {
        assertEquals("README.md",
                ToolCallSummary.keyParam("read_file", "{\"path\":\"README.md\"}"));
    }

    @Test
    void keyParamReturnsEmptyForNullArgs() {
        assertEquals("", ToolCallSummary.keyParam("read_file", null));
    }

    @Test
    void keyParamFallsBackToTruncatedRawArgumentsForUnknownToolsAndBadJson() {
        assertEquals("{\"x\":1}", ToolCallSummary.keyParam("custom_tool", "{\"x\":1}"));
        assertEquals("not json", ToolCallSummary.keyParam("read_file", "not json"));
        String longCommand = "echo " + "a".repeat(100);
        String detail = ToolCallSummary.keyParam("execute_command", "{\"command\":\"" + longCommand + "\"}");
        assertEquals(80, detail.length());
        assertTrue(detail.endsWith("..."), detail);
    }

    @Test
    void grepCodeShowsItsPattern() {
        assertEquals("🔍 搜索代码 1 次", ToolCallSummary.label("grep_code", 1));
        assertEquals("UserService", ToolCallSummary.keyParam("grep_code", "{\"pattern\":\"UserService\"}"));
    }

    @Test
    void linesGroupCallsByToolInFirstSeenOrder() {
        List<String> lines = ToolCallSummary.lines(List.of(
                tc("read_file", "{\"path\":\"a.md\"}"),
                tc("execute_command", "{\"command\":\"ls\"}"),
                tc("read_file", "{\"path\":\"b.md\"}")));

        assertEquals(5, lines.size(), lines.toString());
        assertTrue(lines.get(0).contains("📖 读取 2 个文件"), lines.toString());
        assertTrue(lines.get(1).contains("└ a.md"), lines.toString());
        assertTrue(lines.get(2).contains("└ b.md"), lines.toString());
        assertTrue(lines.get(3).contains("⚡ 执行 1 条命令"), lines.toString());
        assertTrue(lines.get(4).contains("└ ls"), lines.toString());
    }

    private static LlmClient.ToolCall tc(String name, String args) {
        return new LlmClient.ToolCall(name + "-id", new LlmClient.ToolCall.Function(name, args));
    }
}
