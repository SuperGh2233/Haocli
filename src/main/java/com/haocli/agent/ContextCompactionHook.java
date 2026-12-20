package com.haocli.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.haocli.agent.event.AgentEvent;
import com.haocli.llm.LlmClient;
import com.haocli.memory.AutoCompactionManager;
import com.haocli.memory.MemoryEntry;
import com.haocli.memory.TokenBudget;
import com.haocli.tool.ToolRegistry;
import com.haocli.tool.ToolRegistry.ToolExecutionResult;
import com.haocli.tool.ToolResultBoundary;

import java.io.IOException;
import java.time.Duration;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.function.LongSupplier;

/**
 * Model-selected snip, idle cleanup, request projection, and the final summary.
 *
 * <p>Snip 的投放方式按提示缓存设计：{@code snip_context} 只要这一层开着就一直在工具列表里
 * （工具定义在缓存前缀最前面，列表一变整段对话的缓存都失效）；候选目录只在上下文达到预算的
 * {@link #SNIP_CATALOG_AT}% 时才附上，而且附在这次请求最后一条消息的末尾，不单独插一条 user 消息
 * （新的 user 消息对思考模型意味着新一轮，可能丢掉工具循环中途的推理）。目录 ID 由批次第一个调用的
 * ID 决定，跨请求稳定；执行时按当前对话重新计算候选，只有仍然是候选的批次会被移除。</p>
 */
final class ContextCompactionHook implements TurnHook {
    /** 默认空闲阈值；可用 {@link #IDLE_MINUTES_PROPERTY} / {@link #IDLE_MINUTES_ENV} 按供应商的缓存有效期调整。 */
    static final long CACHE_IDLE_MILLIS = Duration.ofMinutes(60).toMillis();
    static final String IDLE_MINUTES_PROPERTY = "haocli.context.micro_compact.idle.minutes";
    static final String IDLE_MINUTES_ENV = "HAOCLI_CONTEXT_MICRO_COMPACT_IDLE_MINUTES";
    static final String SNIP_MARKER = "[HAOCLI_CONTEXT_SNIP]";
    static final int SNIP_CATALOG_AT = 70;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int COLLAPSE_AT = 90;
    private static final int STRONG_COLLAPSE_AT = 95;
    /** 触发后一次清到预算的这个比例以下，留出余量让后面的请求只在末尾追加。 */
    private static final int COLLAPSE_TARGET = 60;
    private static final int MAX_SNIP_CANDIDATES = 12;
    private static final int KEEP_RECENT_RESULTS = 5;
    private static final int STRONG_KEEP_RECENT_RESULTS = 2;
    private static final int EMERGENCY_KEEP_RECENT_RESULTS = 1;

    private final AutoCompactionManager.Layers layers;
    private final ToolRegistry registry;
    private final LongSupplier clock;
    private final long idleMillis;
    private int lastSummaryAttemptTokens;
    private int lastToolTokens;
    private int lastCollapseKeep = Integer.MAX_VALUE;
    private boolean forceCollapse;
    private boolean collapseGrew;

    ContextCompactionHook(AutoCompactionManager.Layers layers, ToolRegistry registry) {
        this(layers, registry, System::currentTimeMillis);
    }

    ContextCompactionHook(AutoCompactionManager.Layers layers, ToolRegistry registry, LongSupplier clock) {
        this.layers = layers;
        this.registry = registry;
        this.clock = clock;
        this.idleMillis = configuredIdleMillis();
    }

    @Override
    public Request prepareRequest(Request request, Context context) {
        ConversationContext conversation = context.conversation();
        List<LlmClient.Message> source = request.messages();
        long lastRequest = conversation.lastModelRequestMillis();
        if (layers.microCompact() && source == conversation.messages() && lastRequest > 0
                && clock.getAsLong() - lastRequest > idleMillis) {
            int before = estimate(source);
            int cleared = conversation.microCompact(excludedTools(conversation));
            if (cleared > 0) {
                emit(context, "micro_compact", 0, cleared, 0, false, before, estimate(source));
            }
        }
        int budget = context.compressionTriggerTokens();
        if (budget <= 0) return request;
        lastToolTokens = toolTokens(request.tools());
        boolean emergencyProjection = forceCollapse;
        forceCollapse = false;
        ContextPruning.Reduction projection = collapse(source, context, budget, emergencyProjection);
        int projectedTokens = estimate(projection.messages()) + lastToolTokens;
        if (layers.summary() && !request.finalization()) {
            int messageBudget = Math.max(1, budget - lastToolTokens);
            conversation.prepareSessionSummary(messageBudget);
            int retryGrowth = Math.max(512, budget / 20);
            if (projectedTokens >= budget && (lastSummaryAttemptTokens == 0
                    || projectedTokens - lastSummaryAttemptTokens >= retryGrowth)) {
                lastSummaryAttemptTokens = projectedTokens;
                if (conversation.summarizeForRequest(messageBudget, false)) {
                    lastSummaryAttemptTokens = 0;
                    emit(context, "automatic", 0, 0, 0, true, projectedTokens,
                            estimate(conversation.messages()) + lastToolTokens);
                    context.notice("📦 已摘要早期对话，保留当前任务和最近工具调用。");
                    source = conversation.messages();
                    projection = collapse(source, context, budget, emergencyProjection);
                } else if (conversation.summaryFailures() == ConversationContext.SUMMARY_FAILURE_LIMIT) {
                    context.notice("⚠️ 自动摘要连续失败 " + ConversationContext.SUMMARY_FAILURE_LIMIT
                            + " 次，已暂停自动摘要；可用 /compact 手动压缩（成功后恢复）。");
                }
            }
        }
        if (projection.count() > 0 && (collapseGrew || emergencyProjection)) {
            emit(context, emergencyProjection ? "emergency" : "context_collapse", 0, 0, projection.count(), false,
                    estimate(source) + lastToolTokens, estimate(projection.messages()) + lastToolTokens);
        }
        return offerSnip(context, request, source, projection.messages(), budget);
    }

    /**
     * 请求投影。缩短过的结果记在会话里，只增不减：没到 {@link #COLLAPSE_AT}% 时原样沿用，前缀不变；
     * 到了就从最旧的结果起一次清到 {@link #COLLAPSE_TARGET}% 以下，至少保留最近
     * {@link #KEEP_RECENT_RESULTS} 个，仍超过 {@link #STRONG_COLLAPSE_AT}% 才降到
     * {@link #STRONG_KEEP_RECENT_RESULTS} 个。
     *
     * <p>不要改回“每次请求只保留最近 N 个”：原始历史一直在涨，那样每次都会触发，刚重读的文件两轮后
     * 就被清掉，模型反复重读（2026-12-20 正式对照里 C 组多挂 3 题就是这个原因）。</p>
     */
    private ContextPruning.Reduction collapse(List<LlmClient.Message> source, Context context,
                                               int budget, boolean forced) {
        lastCollapseKeep = Integer.MAX_VALUE;
        collapseGrew = false;
        var config = context.conversation().compaction().toolResultClearingConfig();
        if (!layers.collapse() || !config.enabled()) {
            return new ContextPruning.Reduction(source, 0);
        }
        Set<String> excluded = config.excludedTools();
        List<String> ids = ContextPruning.clearableResultIds(source, excluded);
        Set<String> collapsed = context.conversation().collapsedToolResults();
        collapsed.retainAll(new HashSet<>(ids));
        if (forced) {
            lastCollapseKeep = EMERGENCY_KEEP_RECENT_RESULTS;
            collapseGrew = collapsed.addAll(ids.subList(0, Math.max(0, ids.size() - lastCollapseKeep)));
            return ContextPruning.clearResultIds(source, collapsed, excluded);
        }
        ContextPruning.Reduction projection = ContextPruning.clearResultIds(source, collapsed, excluded);
        int tokens = estimate(projection.messages()) + lastToolTokens;
        if (tokens * 100L < (long) COLLAPSE_AT * budget) {
            return projection;
        }
        for (int keep : new int[] {KEEP_RECENT_RESULTS, STRONG_KEEP_RECENT_RESULTS}) {
            List<String> pending = ids.stream().filter(id -> !collapsed.contains(id)).toList();
            for (int i = 0; i < pending.size() - keep && tokens * 100L >= (long) COLLAPSE_TARGET * budget; i++) {
                collapsed.add(pending.get(i));
                collapseGrew = true;
                projection = ContextPruning.clearResultIds(source, collapsed, excluded);
                tokens = estimate(projection.messages()) + lastToolTokens;
            }
            lastCollapseKeep = keep;
            if (tokens * 100L < (long) STRONG_COLLAPSE_AT * budget) break;
        }
        return projection;
    }

    private Request offerSnip(Context context, Request request, List<LlmClient.Message> source,
                              List<LlmClient.Message> projection, int budget) {
        Request projected = new Request(projection, request.tools(), request.toolsEnabled(), request.finalization());
        if (!layers.snip() || !request.toolsEnabled()) return projected;
        LlmClient.Tool tool = registry.contextSnipDefinition();
        if (tool == null) return projected;
        List<LlmClient.Tool> tools = new ArrayList<>(request.tools());
        tools.add(tool);
        int toolTokens = lastToolTokens + toolTokens(List.of(tool));
        List<LlmClient.Message> messages = projection;
        if (source == context.conversation().messages()
                && (estimate(projection) + toolTokens) * 100L >= (long) SNIP_CATALOG_AT * budget) {
            String catalog = catalog(source);
            List<LlmClient.Message> withCatalog = catalog.isEmpty() ? null : appendToLast(projection, catalog);
            if (withCatalog != null && estimate(withCatalog) + toolTokens < budget) {
                messages = withCatalog;
            }
        }
        return new Request(messages, List.copyOf(tools), true, request.finalization());
    }

    private static String catalog(List<LlmClient.Message> source) {
        List<ContextPruning.Batch> candidates = ContextPruning.snipCandidates(source, KEEP_RECENT_RESULTS);
        StringBuilder catalog = new StringBuilder();
        for (int i = 0; i < Math.min(candidates.size(), MAX_SNIP_CANDIDATES); i++) {
            ContextPruning.Batch candidate = candidates.get(i);
            catalog.append(ContextPruning.snipId(candidate));
            for (LlmClient.ToolCall call : candidate.calls()) {
                String args = call.function().arguments();
                String preview = args == null ? "" : args.substring(0, Math.min(args.length(), 100));
                catalog.append(" | ").append(call.function().name()).append(' ')
                        .append(preview.replace('\n', ' ').replace('\r', ' '));
            }
            catalog.append('\n');
        }
        return catalog.toString();
    }

    /** 目录附在最后一条用户输入或工具结果的末尾，只进这次请求；带图片等多段内容的消息不改。 */
    private static List<LlmClient.Message> appendToLast(List<LlmClient.Message> projection, String catalog) {
        if (projection.isEmpty()) return null;
        LlmClient.Message last = projection.get(projection.size() - 1);
        if (last.hasContentParts() || last.content() == null) return null;
        String note = "\n\n" + SNIP_MARKER + " Context is getting long. Optional old context candidates; "
                + "continue the task normally and call snip_context only for evidence you no longer need.\n"
                + ToolResultBoundary.wrap("context_snip_catalog", catalog);
        LlmClient.Message annotated = switch (last.role()) {
            case "tool" -> LlmClient.Message.tool(last.toolCallId(), last.content() + note);
            case "user" -> LlmClient.Message.user(last.content() + note);
            default -> null;
        };
        if (annotated == null) return null;
        List<LlmClient.Message> messages = new ArrayList<>(projection);
        messages.set(messages.size() - 1, annotated);
        return List.copyOf(messages);
    }

    @Override
    public void afterToolResults(List<ToolExecutionResult> results, Context context) {
        if (!layers.snip()) return;
        Set<String> requested = new LinkedHashSet<>();
        for (ToolExecutionResult result : results) {
            if (!ToolRegistry.CONTEXT_SNIP_TOOL.equals(result.name()) || !result.successful()) continue;
            try {
                var args = JSON.readTree(result.argumentsJson());
                var requestedId = args == null ? null : args.get("message_id");
                if (requestedId != null && requestedId.isTextual()) requested.add(requestedId.textValue());
            } catch (IOException ignored) {
                // Malformed requests cannot select any messages.
            }
        }
        if (requested.isEmpty()) return;
        ConversationContext conversation = context.conversation();
        List<LlmClient.Message> history = conversation.messages();
        // 按当前对话重新算候选：ID 稳定，且只有仍是“旧的、纯只读、无正文”的批次能被移除
        List<ContextPruning.Batch> selected = new ArrayList<>();
        for (ContextPruning.Batch candidate : ContextPruning.snipCandidates(history, KEEP_RECENT_RESULTS)) {
            if (requested.contains(ContextPruning.snipId(candidate))) selected.add(candidate);
        }
        if (selected.isEmpty()) return;
        // 以前的 snip_context 调用只是选择记录，顺带移除（不含刚执行的这一批）
        selected.addAll(ContextPruning.staleSnipBatches(history, ToolRegistry.CONTEXT_SNIP_TOOL));
        int before = estimate(history);
        int removed = conversation.snip(List.copyOf(selected));
        if (removed > 0) {
            emit(context, "snip", removed, 0, 0, false, before, estimate(conversation.messages()));
        }
    }

    @Override
    public boolean onContextOverflow(Context context) {
        ConversationContext conversation = context.conversation();
        var config = conversation.compaction().toolResultClearingConfig();
        if (layers.collapse() && config.enabled() && lastCollapseKeep > EMERGENCY_KEEP_RECENT_RESULTS
                && ContextPruning.clearResults(conversation.messages(), EMERGENCY_KEEP_RECENT_RESULTS,
                        config.excludedTools()).count() > 0) {
            forceCollapse = true;
            return true;
        }
        if (!layers.summary()) return false;
        int before = estimate(conversation.messages()) + lastToolTokens;
        int budget = Math.max(1, context.compressionTriggerTokens() - lastToolTokens);
        if (!conversation.summarizeForRequest(budget, true)) return false;
        emit(context, "emergency", 0, 0, 0, true, before, estimate(conversation.messages()) + lastToolTokens);
        return true;
    }

    /** 空闲多久算提示缓存已过期；默认 60 分钟，非法值回到默认。 */
    static long configuredIdleMillis() {
        String raw = System.getProperty(IDLE_MINUTES_PROPERTY);
        if (raw == null || raw.isBlank()) raw = System.getenv(IDLE_MINUTES_ENV);
        if (raw == null || raw.isBlank()) return CACHE_IDLE_MILLIS;
        try {
            long minutes = Long.parseLong(raw.trim());
            return minutes > 0 ? Duration.ofMinutes(minutes).toMillis() : CACHE_IDLE_MILLIS;
        } catch (NumberFormatException e) {
            return CACHE_IDLE_MILLIS;
        }
    }

    private static Set<String> excludedTools(ConversationContext conversation) {
        return conversation.compaction().toolResultClearingConfig().excludedTools();
    }

    private static int estimate(List<LlmClient.Message> messages) {
        return TokenBudget.estimateMessagesTokens(messages) + messages.stream()
                .mapToInt(message -> MemoryEntry.estimateTokens(message.reasoningContent())).sum();
    }

    private static int toolTokens(List<LlmClient.Tool> tools) {
        if (tools.isEmpty()) return 0;
        return MemoryEntry.estimateTokens(JSON.valueToTree(tools).toString());
    }

    private static void emit(Context context, String trigger, int snipped, int microCompacted,
                             int collapsed, boolean summarized, long before, long after) {
        context.emit(new AgentEvent.ContextCompacted(trigger, snipped, microCompacted,
                collapsed, summarized, before, after));
    }
}
