package com.haocli.render.inline;

import com.haocli.llm.LlmClient;
import com.haocli.render.ToolCallSummary;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertTrue;

class ToolCallRendererTest {

    @Test
    void singleGroupCollapsedHeaderUsesToolLabel() {
        var grouped = ToolCallSummary.group(List.of(
                tc("read_file", "{\"path\":\"a.md\"}"),
                tc("read_file", "{\"path\":\"b.md\"}")));
        String header = ToolCallRenderer.collapsedHeader(grouped);
        assertTrue(header.contains("⏵"), header);
        assertTrue(header.contains("读取 2 个文件"), header);
        assertTrue(header.contains("ctrl+o"), header);
    }

    @Test
    void singleWebSearchCollapsedHeaderShowsQuery() {
        var grouped = ToolCallSummary.group(List.of(
                tc("web_search", "{\"query\":\"沉默王二 程序员 博主\"}")));

        String header = ToolCallRenderer.collapsedHeader(grouped);

        assertTrue(header.contains("WebSearch"), header);
        assertTrue(header.contains("沉默王二 程序员 博主"), header);
    }

    @Test
    void singleWebFetchCollapsedHeaderShowsUrl() {
        var grouped = ToolCallSummary.group(List.of(
                tc("web_fetch", "{\"url\":\"https://www.itwanger.com/about\"}")));

        String header = ToolCallRenderer.collapsedHeader(grouped);

        assertTrue(header.contains("WebFetch"), header);
        assertTrue(header.contains("www.itwanger.com/about"), header);
    }

    @Test
    void multipleGroupsCollapsedShowsTotalCount() {
        var grouped = ToolCallSummary.group(List.of(
                tc("read_file", "{}"),
                tc("write_file", "{}")));
        String header = ToolCallRenderer.collapsedHeader(grouped);
        assertTrue(header.contains("2 组工具调用"), header);
        assertTrue(header.contains("2 次"), header);
    }

    @Test
    void expandedLinesIncludeToolLabelAndPaths() {
        var grouped = ToolCallSummary.group(List.of(
                tc("read_file", "{\"path\":\"README.md\"}")));
        List<String> lines = ToolCallSummary.lines(grouped);
        assertTrue(lines.stream().anyMatch(l -> l.contains("📖 读取 1 个文件")), lines.toString());
        assertTrue(lines.stream().anyMatch(l -> l.contains("README.md")), lines.toString());
    }

    private static LlmClient.ToolCall tc(String name, String args) {
        return new LlmClient.ToolCall(name + "-id", new LlmClient.ToolCall.Function(name, args));
    }
}
