package com.haocli.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.haocli.llm.LlmClient;
import com.haocli.mcp.protocol.McpToolDescriptor;
import com.haocli.memory.AutoCompactionManager;
import com.haocli.testing.ScriptedLlmClient;
import com.haocli.tool.DeferredToolConfig;
import com.haocli.tool.DeferredTools;
import com.haocli.tool.ToolOutput;
import com.haocli.tool.ToolRegistry;
import com.haocli.tool.TurnToolPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static com.haocli.testing.ScriptedLlmClient.answer;
import static com.haocli.testing.ScriptedLlmClient.call;
import static com.haocli.testing.ScriptedLlmClient.toolCalls;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** MCP 工具延迟加载：启用阈值与回差、工具列表的顺序、加载后可用、关闭时和现在完全一致。 */
class DeferredToolsHookTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String GITHUB_ISSUE = "mcp__github__create_issue";
    private static final String JIRA_BOARDS = "mcp__jira__list_boards";

    @TempDir Path directory;

    private ToolRegistry registry() {
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(directory.toString());
        register(registry, "github", "create_issue", "Create an issue in a GitHub repository " + "x".repeat(900));
        register(registry, "jira", "list_boards", "List Jira boards " + "y".repeat(900));
        return registry;
    }

    private static void register(ToolRegistry registry, String server, String name, String description) {
        registry.registerMcpToolOutput(new McpToolDescriptor(server, name, McpToolDescriptor.namespaced(server, name),
                description, JSON.createObjectNode().put("type", "object")), args -> ToolOutput.text("called " + name));
    }

    private static ConversationContext conversation(LlmClient llm) {
        var conversation = new ConversationContext("react", "agent", new AutoCompactionManager(llm), () -> 0);
        conversation.append(LlmClient.Message.system("System"), "system_prompt");
        conversation.append(LlmClient.Message.user("Current task"), "user_input");
        return conversation;
    }

    private static TurnHook.Context context(ConversationContext conversation, int budget, List<String> notices) {
        return new TurnHook.Context() {
            public ConversationContext conversation() { return conversation; }
            public int compressionTriggerTokens() { return budget; }
            public void notice(String text) { notices.add(text); }
        };
    }

    private static List<String> names(List<LlmClient.Tool> tools) {
        return tools.stream().map(LlmClient.Tool::name).toList();
    }

    @Test
    void searchToolIsNeverListedByDefaultButIsAvailableToTheHook() {
        var registry = registry();
        assertFalse(names(registry.getToolDefinitions()).contains(DeferredTools.TOOL_SEARCH));
        assertTrue(names(registry.getToolDefinitions()).contains(GITHUB_ISSUE));
        assertEquals(DeferredTools.TOOL_SEARCH, registry.toolSearchDefinition().name());
    }

    @Test
    void searchToolRunsThroughThePipelineAndLoadsByKeyword() {
        var registry = registry();
        String result = registry.executeTool(DeferredTools.TOOL_SEARCH, "{\"query\":\"issue\"}");
        assertTrue(result.contains(DeferredTools.LOADED_MARKER + " " + GITHUB_ISSUE), result);
        assertFalse(result.contains(JIRA_BOARDS));
    }

    @Test
    void disabledConfigChangesNothing() {
        var registry = registry();
        var conversation = conversation(ScriptedLlmClient.of());
        var hook = new DeferredToolsHook(registry, DeferredToolConfig.OFF);
        var tools = registry.getToolDefinitions();
        var request = new TurnHook.Request(conversation.messages(), tools, true);
        assertEquals(tools, hook.prepareRequest(request, context(conversation, 1_000, new ArrayList<>())).tools());
    }

    @Test
    void smallToolSetsAreLeftAlone() {
        var registry = registry();
        var conversation = conversation(ScriptedLlmClient.of());
        var hook = new DeferredToolsHook(registry, new DeferredToolConfig(true, 10, 10));
        var tools = registry.getToolDefinitions();
        var request = new TurnHook.Request(conversation.messages(), tools, true);
        var result = hook.prepareRequest(request, context(conversation, 10_000_000, new ArrayList<>()));
        assertEquals(tools, result.tools());
    }

    @Test
    void largeToolSetsAreDeferredAndAnnouncedOnce() {
        var registry = registry();
        var conversation = conversation(ScriptedLlmClient.of());
        var hook = new DeferredToolsHook(registry, new DeferredToolConfig(true, 10, 10));
        var notices = new ArrayList<String>();
        var request = new TurnHook.Request(conversation.messages(), registry.getToolDefinitions(), true);
        var first = hook.prepareRequest(request, context(conversation, 3_000, notices));
        assertFalse(names(first.tools()).contains(GITHUB_ISSUE));
        assertFalse(names(first.tools()).contains(JIRA_BOARDS));
        assertTrue(names(first.tools()).contains(DeferredTools.TOOL_SEARCH));
        assertTrue(names(first.tools()).contains("read_file"), "内置工具照常发送");
        var searchTool = first.tools().stream().filter(t -> DeferredTools.TOOL_SEARCH.equals(t.name())).findFirst().orElseThrow();
        assertTrue(searchTool.description().contains("github (1): create_issue"));
        hook.prepareRequest(request, context(conversation, 3_000, notices));
        assertEquals(1, notices.size());
    }

    @Test
    void hysteresisKeepsDeferringUntilTheShareDropsBelowHalfTheThreshold() {
        var registry = registry();
        var conversation = conversation(ScriptedLlmClient.of());
        var hook = new DeferredToolsHook(registry, new DeferredToolConfig(true, 10, 10));
        var request = new TurnHook.Request(conversation.messages(), registry.getToolDefinitions(), true);
        // 预算按 MCP 工具定义的真实估算值倒推，不靠猜：启用线 10%，释放线 5%
        int tokens = com.haocli.memory.MemoryEntry.estimateTokens(JSON.valueToTree(
                DeferredTools.deferrableIn(registry.getToolDefinitions())).toString());
        // 约占 20%：启用
        assertFalse(names(hook.prepareRequest(request, context(conversation, tokens * 5, new ArrayList<>())).tools()).contains(GITHUB_ISSUE));
        // 约占 7%（低于启用线 10%，高于释放线 5%）：保持延迟，不来回切换
        assertFalse(names(hook.prepareRequest(request, context(conversation, tokens * 14, new ArrayList<>())).tools()).contains(GITHUB_ISSUE));
        // 约占 2%：释放，恢复全量
        assertTrue(names(hook.prepareRequest(request, context(conversation, tokens * 50, new ArrayList<>())).tools()).contains(GITHUB_ISSUE));
    }

    @Test
    void anEventReportsTheSavingsOnlyWhenTheLoadedCountChanges() {
        var registry = registry();
        var conversation = conversation(ScriptedLlmClient.of());
        var hook = new DeferredToolsHook(registry, new DeferredToolConfig(true, 10, 10));
        var events = new ArrayList<com.haocli.agent.event.AgentEvent>();
        TurnHook.Context context = new TurnHook.Context() {
            public ConversationContext conversation() { return conversation; }
            public int compressionTriggerTokens() { return 3_000; }
            public void notice(String text) { }
            public void emit(com.haocli.agent.event.AgentEvent event) { events.add(event); }
        };
        var request = new TurnHook.Request(conversation.messages(), registry.getToolDefinitions(), true);
        hook.prepareRequest(request, context);
        hook.prepareRequest(request, context);
        assertEquals(1, events.size(), "加载数没变就不重复发");
        var event = (com.haocli.agent.event.AgentEvent.ToolsDeferred) events.get(0);
        assertEquals(2, event.deferred());
        assertEquals(0, event.loaded());
        assertTrue(event.savedTokens() > 0, "延迟后发送的工具定义应该更小");
    }

    @Test
    void theTotalLoadedCapDropsTheOldestLoadedTool() {
        var registry = registry();
        var conversation = conversation(ScriptedLlmClient.of());
        conversation.append(LlmClient.Message.assistant("", List.of(call("c1", JIRA_BOARDS, "{}"))), "llm_response");
        conversation.append(LlmClient.Message.tool("c1", "ok"), "tool_execution");
        conversation.append(LlmClient.Message.assistant("", List.of(call("c2", GITHUB_ISSUE, "{}"))), "llm_response");
        conversation.append(LlmClient.Message.tool("c2", "ok"), "tool_execution");
        var hook = new DeferredToolsHook(registry, new DeferredToolConfig(true, 10, 10, 1));
        var request = new TurnHook.Request(conversation.messages(), registry.getToolDefinitions(), true);
        var tools = names(hook.prepareRequest(request, context(conversation, 3_000, new ArrayList<>())).tools());
        assertTrue(tools.contains(GITHUB_ISSUE), "最近加载的保留");
        assertFalse(tools.contains(JIRA_BOARDS), "最早加载的被丢掉");
    }

    @Test
    void aLoadedToolShowsUpFromTheNextRequestAndStaysThere() throws Exception {
        var registry = registry();
        var llm = ScriptedLlmClient.of(
                toolCalls(call("s1", DeferredTools.TOOL_SEARCH, "{\"query\":\"issue\"}")),
                answer("done"));
        var conversation = conversation(llm);
        var layers = new AutoCompactionManager.Layers(true, false, false, false);
        var loop = new AgentLoop(registry, conversation, () -> List.of(
                new DeferredToolsHook(registry, new DeferredToolConfig(true, 10, 10)),
                new ContextCompactionHook(layers, registry)));

        var result = loop.run(new AgentLoop.Turn(llm, TurnToolPolicy.fromUserInput("open an issue"), null,
                AgentLoop.Host.STREAMED, () -> 3_000, event -> { }));

        assertEquals(AgentLoop.Status.COMPLETED, result.status());
        var first = names(llm.toolRequests().get(0));
        assertFalse(first.contains(GITHUB_ISSUE));
        assertTrue(first.contains(DeferredTools.TOOL_SEARCH));
        var second = names(llm.toolRequests().get(1));
        assertTrue(second.contains(GITHUB_ISSUE), "加载后下一次请求就能看到");
        assertFalse(second.contains(JIRA_BOARDS), "没加载的仍然延迟");
        assertEquals(first.indexOf("read_file"), second.indexOf("read_file"), "已有前缀不变");
    }
}
