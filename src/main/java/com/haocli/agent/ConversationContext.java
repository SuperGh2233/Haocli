package com.haocli.agent;

import com.haocli.history.ConversationLedger;
import com.haocli.llm.LlmClient;
import com.haocli.memory.AutoCompactionManager;
import com.haocli.memory.TokenBudget;

import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.LongSupplier;

/**
 * 一个 Agent 实际发给模型的对话（短期上下文）和它的会话记录。
 *
 * <p>读取方共享一份只读视图。追加消息同时写入会话记录，压缩、恢复和移除历史图片则记录新的视图位置，
 * 便于 /resume 重建模型看到的消息。清空视图也只追加事件，原始会话记录可继续查看。
 */
final class ConversationContext {

    private final List<LlmClient.Message> messages = new ArrayList<>();
    private final List<LlmClient.Message> view = Collections.unmodifiableList(messages);
    private final String mode;
    private final String actor;
    private final AutoCompactionManager compaction;
    private final LongSupplier extraRequestTokens;
    private long lastModelRequestMillis;
    /**
     * Context Collapse 已决定在请求里缩短的工具结果（调用 ID）。只增不减，跨轮次保留：
     * 两次扩大之间请求只在末尾追加，前缀不变，提示缓存才能命中；每轮重新挑选会让前缀反复变化。
     */
    private final Set<String> collapsedToolResults = new LinkedHashSet<>();
    /** 已经列给模型的浏览器 MCP 工具名，按加入顺序。同样只增不减，工具列表才只在末尾增加。 */
    private final Set<String> listedOnDemandTools = new LinkedHashSet<>();
    private ConversationLedger ledger = ConversationLedger.disabled();

    /**
     * @param mode               会话记录里的执行方式标记，比如 react
     * @param actor              会话记录里的角色标记，比如 agent
     * @param compaction         压缩协调器
     * @param extraRequestTokens 每次请求除消息外还要占的 Token（工具定义），用于估算上下文大小
     */
    ConversationContext(String mode, String actor, AutoCompactionManager compaction, LongSupplier extraRequestTokens) {
        this.mode = mode;
        this.actor = actor;
        this.compaction = compaction;
        this.extraRequestTokens = extraRequestTokens;
    }

    /** 实际发给模型的消息列表的只读视图。 */
    List<LlmClient.Message> messages() {
        return view;
    }

    ConversationLedger ledger() {
        return ledger;
    }

    AutoCompactionManager compaction() {
        return compaction;
    }

    /**
     * 换会话记录。已有的 system prompt 会补记一条，之前的其他消息不重放
     * （调用方在构造 Agent 后立刻挂上记录）。
     */
    void attachLedger(ConversationLedger next) {
        ConversationLedger target = next == null ? ConversationLedger.disabled() : next;
        if (ledger == target) {
            return;
        }
        ledger = target;
        if (!messages.isEmpty()) {
            ledger.appendMessage(mode, actor, "session_attach", messages.get(0));
        }
    }

    void append(LlmClient.Message message, String source) {
        messages.add(message);
        ledger.appendMessage(mode, actor, source, message);
    }

    /**
     * 对话里放精简版，会话记录里存完整版。用于最终回复：不要求回传思考内容的供应商不需要它，
     * 但会话记录要保留完整的模型输出。
     */
    void appendWithFullRecord(LlmClient.Message inConversation, LlmClient.Message fullRecord, String source) {
        messages.add(inConversation);
        ledger.appendMessage(mode, actor, source, fullRecord);
    }

    void replaceSystemPrompt(LlmClient.Message systemMessage, String source) {
        messages.set(0, systemMessage);
        ledger.appendMessage(mode, actor, source, systemMessage);
    }

    void clearHistory(String source) {
        lastModelRequestMillis = 0L;
        collapsedToolResults.clear();
        listedOnDemandTools.clear();
        compaction.clear(messages);
        int retained = Math.min(1, messages.size());
        ledger.appendEvent(ConversationLedger.HISTORY_CLEAR_EVENT, mode, actor, source,
                Map.of("discardedViewMessages", messages.size() - retained));
        messages.subList(retained, messages.size()).clear();
    }

    void restoreHistory(LlmClient.Message systemMessage, List<LlmClient.Message> history,
                        String fromSessionId, long lastRequestMillis) {
        lastModelRequestMillis = lastRequestMillis;
        collapsedToolResults.clear();
        listedOnDemandTools.clear();
        List<LlmClient.Message> restored = history == null ? List.of() : history.stream()
                .filter(message -> message != null && !"system".equals(message.role()))
                .toList();
        compaction.clear(messages);
        messages.clear();
        append(systemMessage, "history_reset");
        messages.addAll(restored);
        recordViewCheckpoint("resume", Map.of("resumedFrom", fromSessionId == null ? "" : fromSessionId,
                "lastModelRequestMillis", lastModelRequestMillis));
    }

    /** 可修改的集合，只由 {@link ContextCompactionHook} 使用。 */
    Set<String> collapsedToolResults() {
        return collapsedToolResults;
    }

    /** 可修改的集合，由 {@code TurnToolPolicy.listTools} 往里加。 */
    Set<String> listedOnDemandTools() {
        return listedOnDemandTools;
    }

    long lastModelRequestMillis() {
        return lastModelRequestMillis;
    }

    void recordModelRequest() {
        lastModelRequestMillis = System.currentTimeMillis();
        ledger.appendEvent(ConversationLedger.MODEL_REQUEST_EVENT, mode, actor, "model",
                Map.of("startedAtMillis", lastModelRequestMillis));
    }

    void recordContextChange(String source, int previousSize, long previousTokens) {
        recordCompaction(source, previousSize, previousTokens);
        recordViewCheckpoint(source, Map.of());
    }

    void pruneHistoricalImages(String source) {
        int changed = 0;
        int images = 0;
        for (int i = 0; i < messages.size(); i++) {
            LlmClient.Message message = messages.get(i);
            int count = message.imagePartCount();
            if (count > 0) {
                messages.set(i, message.withoutImageContent());
                changed++;
                images += count;
            }
        }
        if (changed > 0) {
            ledger.appendEvent("view_image_prune", mode, actor, source, Map.of("messages", changed, "images", images));
            recordViewCheckpoint("historical_image_prune", Map.of());
        }
    }

    /** 下一次请求大约要占多少 Token：消息 + 工具定义。 */
    long estimateRequestTokens() {
        long messageTokens = TokenBudget.estimateMessagesTokens(messages);
        return Math.max(0L, messageTokens + extraRequestTokens.getAsLong());
    }

    /**
     * 把原地改写后的完整对话记一份。图片在下一轮本来就会被省略，这里不保存图片数据。
     */
    private void recordViewCheckpoint(String source, Map<String, Object> extra) {
        if (!ledger.isEnabled()) {
            return;
        }
        List<LlmClient.Message> snapshot = messages.stream()
                .skip(1)
                .map(LlmClient.Message::withoutImageContent)
                .toList();
        Map<String, Object> metadata = new LinkedHashMap<>(extra);
        metadata.put("messages", snapshot);
        ledger.appendEvent(ConversationLedger.VIEW_CHECKPOINT_EVENT, mode, actor, source, metadata);
    }

    int snip(List<ContextPruning.Batch> selections) {
        int beforeMessages = messages.size();
        long beforeTokens = estimateRequestTokens();
        int removed = ContextPruning.removeBatches(messages, selections);
        if (removed > 0) recordContextChange("automatic:snip", beforeMessages, beforeTokens);
        return removed;
    }

    int microCompact(java.util.Set<String> excludedTools) {
        long beforeTokens = estimateRequestTokens();
        ContextPruning.Reduction reduction = ContextPruning.clearIdleResults(messages, 5, excludedTools);
        if (reduction.count() > 0) {
            messages.clear();
            messages.addAll(reduction.messages());
            recordContextChange("automatic:micro_compact", messages.size(), beforeTokens);
        }
        return reduction.count();
    }

    void prepareSessionSummary(int remainingInputBudget) {
        compaction.prepareSessionSummary(messages, remainingInputBudget);
    }

    /** 自动摘要连续失败这么多次就停止自动尝试，避免每次请求都白花一次模型调用。 */
    static final int SUMMARY_FAILURE_LIMIT = 3;
    private int summaryFailures;
    private boolean summarizing;

    /** 自动摘要已熔断：连续失败达到上限。手动 /compact 成功或任何一次摘要成功后恢复。 */
    boolean summaryBreakerOpen() {
        return summaryFailures >= SUMMARY_FAILURE_LIMIT;
    }

    int summaryFailures() {
        return summaryFailures;
    }

    /**
     * 为本次请求做摘要。同一会话里不会嵌套进行；自动触发（{@code force=false}）在熔断后直接返回 false，
     * 上下文溢出后的紧急摘要（{@code force=true}）不受熔断限制，因为不摘要就发不出请求。
     */
    boolean summarizeForRequest(int remainingInputBudget, boolean force) {
        if (summarizing || (!force && summaryBreakerOpen())) {
            return false;
        }
        int beforeMessages = messages.size();
        long beforeTokens = estimateRequestTokens();
        summarizing = true;
        boolean compacted;
        try {
            compacted = compaction.summarizeForRequest(messages, remainingInputBudget, force);
        } catch (RuntimeException e) {
            if (!force) summaryFailures++;
            throw e;
        } finally {
            summarizing = false;
        }
        if (!compacted) {
            if (!force) summaryFailures++;
            return false;
        }
        summaryFailures = 0;
        recordContextChange(force ? "emergency:full_summary" : "automatic:full_summary",
                beforeMessages, beforeTokens);
        return true;
    }

    /** 用户手动 /compact，不等触发线。 */
    AutoCompactionManager.Result compactNow() {
        int beforeMessages = messages.size();
        long beforeTokens = estimateRequestTokens();
        AutoCompactionManager.Result result = compaction.compactNow(messages);
        if (result.compacted()) {
            summaryFailures = 0;
            recordCompaction("manual", beforeMessages, beforeTokens);
            recordViewCheckpoint("manual_compaction", Map.of());
        }
        return result;
    }

    private void recordCompaction(String source, int beforeMessages, long beforeTokens) {
        ledger.appendEvent(
                "compaction",
                mode,
                actor,
                source,
                Map.of(
                        "beforeMessages", beforeMessages,
                        "afterMessages", messages.size(),
                        "beforeTokens", beforeTokens,
                        "afterTokens", estimateRequestTokens()));
    }
}
