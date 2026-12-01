package com.haocli.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.haocli.agent.event.AgentEvent;
import com.haocli.llm.LlmClient;
import com.haocli.memory.MemoryEntry;
import com.haocli.tool.DeferredToolConfig;
import com.haocli.tool.DeferredTools;
import com.haocli.tool.ToolRegistry;

import java.util.ArrayList;
import java.util.List;

/**
 * MCP 工具延迟加载：工具定义占输入预算的比例够大时，请求里不带 MCP 工具的完整定义，
 * 只带一个 {@code tool_search}（说明里列出可加载的工具名）。模型用它加载后，被加载的工具追加到工具列表末尾。
 *
 * <p>必须排在 {@link ContextCompactionHook} 前面：压缩要按延迟之后的工具定义算预算，
 * {@code snip_context} 也要继续追加在列表最后。已加载集合从历史推出（见 {@link DeferredTools#loadedFromHistory}），
 * 每次运行新建实例，只保存"是否正在延迟"这一个状态用来做回差。</p>
 *
 * <p>延迟不是授权：被加载的工具仍然走 {@code executeTools()} 的检查链、审批和 MCP 权限绑定。</p>
 */
final class DeferredToolsHook implements TurnHook {
    private static final ObjectMapper JSON = new ObjectMapper();

    private final ToolRegistry registry;
    private final DeferredToolConfig config;
    private boolean active;
    private boolean announced;
    private int reportedLoaded = -1;

    DeferredToolsHook(ToolRegistry registry, DeferredToolConfig config) {
        this.registry = registry;
        this.config = config;
    }

    @Override
    public Request prepareRequest(Request request, Context context) {
        if (!config.enabled() || !request.toolsEnabled()) return request;
        List<LlmClient.Tool> deferrable = DeferredTools.deferrableIn(request.tools());
        if (deferrable.isEmpty()) {
            active = false;
            return request;
        }
        int budget = context.compressionTriggerTokens();
        if (budget <= 0) return request;
        int percent = (int) (100L * toolTokens(deferrable) / budget);
        if (!active && percent >= config.enablePercent()) {
            active = true;
        } else if (active && percent < config.releasePercent()) {
            active = false;
        }
        if (!active) return request;

        LlmClient.Tool base = registry.toolSearchDefinition();
        if (base == null) return request;
        List<String> loaded = DeferredTools.loadedFromHistory(request.messages());
        List<LlmClient.Tool> tools = new ArrayList<>(DeferredTools.apply(request.tools(), loaded, config.maxLoaded()));
        int loadedCount = DeferredTools.deferrableIn(tools).size();
        tools.add(searchTool(base, deferrable));
        if (loadedCount != reportedLoaded) {
            reportedLoaded = loadedCount;
            context.emit(new AgentEvent.ToolsDeferred(deferrable.size(), loadedCount,
                    toolTokens(request.tools()), toolTokens(tools)));
        }
        if (!announced) {
            announced = true;
            context.notice("🔌 MCP 工具定义约占输入预算的 " + percent + "%，已改为按需加载（共 "
                    + deferrable.size() + " 个，模型用 tool_search 加载）。");
        }
        return new Request(request.messages(), List.copyOf(tools), request.toolsEnabled(), request.finalization());
    }

    /** 名单放在 tool_search 的说明里：MCP 工具集合变化时工具列表本来就会变，不会比现在更差。 */
    private static LlmClient.Tool searchTool(LlmClient.Tool base, List<LlmClient.Tool> deferrable) {
        String description = base.description()
                + "\n\nDeferred tools you can load (full name is mcp__<server>__<tool>):\n"
                + DeferredTools.index(deferrable, DeferredTools.INDEX_MAX_CHARS);
        return new LlmClient.Tool(base.name(), description, base.parameters());
    }

    private static int toolTokens(List<LlmClient.Tool> tools) {
        return MemoryEntry.estimateTokens(JSON.valueToTree(tools).toString());
    }
}
