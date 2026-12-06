package com.haocli.tool;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.haocli.llm.LlmClient;
import com.haocli.llm.LlmClient.Message;
import com.haocli.llm.LlmClient.ToolCall;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** MCP 工具延迟加载的纯逻辑：已加载集合从历史推出、列表顺序只追加、搜索与名单。 */
class DeferredToolsTest {
    private static final ObjectMapper JSON = new ObjectMapper();

    private static LlmClient.Tool tool(String name, String description) {
        return new LlmClient.Tool(name, description, JSON.createObjectNode().put("type", "object"));
    }

    private static final List<LlmClient.Tool> DEFS = List.of(
            tool("grep_code", "search code"),
            tool("mcp__github__create_issue", "Create an issue in a GitHub repository"),
            tool("mcp__github__list_pulls", "List pull requests"),
            tool("mcp__jira__list_boards", "List Jira boards"),
            tool("read_file", "read a file"));

    private static ToolCall call(String id, String name, String args) {
        return new ToolCall(id, new ToolCall.Function(name, args));
    }

    @Test
    void onlyMcpToolsAreDeferrable() {
        assertTrue(DeferredTools.isDeferrable("mcp__github__create_issue"));
        assertFalse(DeferredTools.isDeferrable("read_file"));
        assertFalse(DeferredTools.isDeferrable(DeferredTools.TOOL_SEARCH));
        assertFalse(DeferredTools.isDeferrable(null));
        assertEquals(3, DeferredTools.deferrableIn(DEFS).size());
    }

    @Test
    void nothingIsLoadedInAnEmptyHistory() {
        assertEquals(List.of(), DeferredTools.loadedFromHistory(List.of()));
        assertEquals(List.of(), DeferredTools.loadedFromHistory(null));
        assertEquals(List.of("read_file", "grep_code"), names(DeferredTools.apply(
                List.of(tool("read_file", ""), tool("grep_code", "")), List.of())));
    }

    @Test
    void loadedSetComesFromToolSearchResultsAndPriorCalls() {
        List<Message> history = List.of(
                Message.user("task"),
                Message.assistant("", List.of(call("s1", "tool_search", "{\"query\":\"issue\"}"))),
                Message.tool("s1", "<tool_result tool=\"tool_search\">\n已加载 1 个工具:\n"
                        + DeferredTools.LOADED_MARKER + " mcp__github__create_issue\n  Create an issue\n</tool_result>"),
                Message.assistant("", List.of(call("c1", "mcp__jira__list_boards", "{}"))),
                Message.tool("c1", "ok"));
        assertEquals(List.of("mcp__github__create_issue", "mcp__jira__list_boards"),
                DeferredTools.loadedFromHistory(history));
    }

    @Test
    void aMarkerInAnotherToolsResultDoesNotLoadAnything() {
        List<Message> history = List.of(
                Message.assistant("", List.of(call("r1", "read_file", "{}"))),
                Message.tool("r1", DeferredTools.LOADED_MARKER + " mcp__github__create_issue"));
        assertEquals(List.of(), DeferredTools.loadedFromHistory(history));
    }

    @Test
    void applyKeepsFixedToolsInOrderAndAppendsLoadedOnesInLoadOrder() {
        List<LlmClient.Tool> applied = DeferredTools.apply(DEFS,
                List.of("mcp__jira__list_boards", "mcp__github__create_issue", "mcp__gone__missing"));
        assertEquals(List.of("grep_code", "read_file", "mcp__jira__list_boards", "mcp__github__create_issue"),
                names(applied));
        // 已有前缀不变：再加载一个，只是在末尾多一项
        List<LlmClient.Tool> more = DeferredTools.apply(DEFS,
                List.of("mcp__jira__list_boards", "mcp__github__create_issue", "mcp__github__list_pulls"));
        assertEquals(names(applied), names(more).subList(0, applied.size()));
    }

    @Test
    void theLoadedSetIsCappedKeepingTheMostRecentlyLoaded() {
        List<LlmClient.Tool> defs = List.of(
                tool("mcp__a__one", ""), tool("mcp__a__two", ""), tool("mcp__a__three", ""), tool("read_file", ""));
        List<String> loaded = List.of("mcp__a__one", "mcp__a__two", "mcp__a__three");
        assertEquals(List.of("read_file", "mcp__a__two", "mcp__a__three"),
                names(DeferredTools.apply(defs, loaded, 2)));
        assertEquals(4, DeferredTools.apply(defs, loaded, 10).size());
        assertEquals(4, DeferredTools.apply(defs, loaded).size());
    }

    @Test
    void keywordSearchRanksNameHitsFirstAndHonoursTheLimit() {
        List<LlmClient.Tool> deferred = DeferredTools.deferrableIn(DEFS);
        assertEquals(List.of("mcp__github__create_issue"), names(DeferredTools.search("issue", deferred, 10)));
        assertEquals(List.of("mcp__jira__list_boards"), names(DeferredTools.search("jira boards", deferred, 10)));
        assertEquals(1, DeferredTools.search("list", deferred, 1).size());
        assertEquals(List.of(), DeferredTools.search("zzzzzz", deferred, 10));
        assertEquals(List.of(), DeferredTools.search("  ", deferred, 10));
    }

    @Test
    void selectLoadsExactNamesAndUniqueShortNames() {
        List<LlmClient.Tool> deferred = DeferredTools.deferrableIn(DEFS);
        assertEquals(List.of("mcp__github__create_issue", "mcp__jira__list_boards"),
                names(DeferredTools.search("select:mcp__github__create_issue, list_boards", deferred, 10)));
        assertEquals(List.of(), DeferredTools.search("select:nope", deferred, 10));
        assertEquals(1, DeferredTools.search("select:mcp__github__create_issue,mcp__jira__list_boards", deferred, 1).size());
    }

    @Test
    void reportListsLoadedToolsWithMarkersAndExplainsAMiss() {
        List<LlmClient.Tool> deferred = DeferredTools.deferrableIn(DEFS);
        String hit = DeferredTools.report("issue", deferred, 10);
        assertTrue(hit.contains(DeferredTools.LOADED_MARKER + " mcp__github__create_issue"));
        String miss = DeferredTools.report("zzzzzz", deferred, 10);
        assertFalse(miss.contains(DeferredTools.LOADED_MARKER));
        assertTrue(miss.contains("github"));
    }

    @Test
    void indexGroupsByServerAndStaysWithinTheLimit() {
        List<LlmClient.Tool> deferred = DeferredTools.deferrableIn(DEFS);
        String index = DeferredTools.index(deferred, 4096);
        assertTrue(index.contains("- github (2): create_issue, list_pulls"));
        assertTrue(index.contains("- jira (1): list_boards"));
        String tiny = DeferredTools.index(deferred, 10);
        assertTrue(tiny.length() < 120);
        assertTrue(tiny.contains("另有 3 个工具未列出"));
    }

    private static List<String> names(List<LlmClient.Tool> tools) {
        return tools.stream().map(LlmClient.Tool::name).toList();
    }
}
