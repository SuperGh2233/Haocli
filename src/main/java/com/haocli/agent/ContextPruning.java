package com.haocli.agent;

import com.haocli.llm.LlmClient.Message;
import com.haocli.llm.LlmClient.ToolCall;
import com.haocli.memory.ToolResultClearer;
import com.haocli.tool.ToolResultBoundary;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.BitSet;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;

/** Identifies complete tool batches before editing a conversation or projecting a request. */
final class ContextPruning {
    static final Set<String> READ_RESULTS = Set.of("read_file", "grep_code", "glob_files",
            "list_dir", "web_search", "web_fetch");
    static final Set<String> RECOVERABLE_RESULTS = Set.of("read_file", "grep_code", "glob_files",
            "web_search", "execute_command", "edit_file", "write_file");

    record Batch(int start, List<ToolCall> calls, List<Message> messages) {
    }

    record Reduction(List<Message> messages, int count) {
    }

    private ContextPruning() {
    }

    /** Clear old result bodies while preserving every assistant call and its matching response. */
    static Reduction clearResults(List<Message> history, int keepRecent, Set<String> excludedTools) {
        return clearResults(history, keepRecent, excludedTools, false);
    }

    static Reduction clearIdleResults(List<Message> history, int keepRecent, Set<String> excludedTools) {
        return clearResults(history, keepRecent, excludedTools, true);
    }

    private static Reduction clearResults(List<Message> history, int keepRecent,
                                          Set<String> excludedTools, boolean clearShortBodies) {
        List<String> ids = clearableResultIds(history, excludedTools);
        Set<String> older = new HashSet<>(ids.subList(0, Math.max(0, ids.size() - keepRecent)));
        return clear(history, older, excludedTools, clearShortBodies);
    }

    /** 能在请求里缩短的工具结果，按调用 ID 从旧到新排列。 */
    static List<String> clearableResultIds(List<Message> history, Set<String> excludedTools) {
        List<String> ids = new ArrayList<>();
        for (Batch batch : batches(history)) {
            for (ToolCall call : batch.calls()) {
                String name = call.function().name();
                if (RECOVERABLE_RESULTS.contains(name) && !excludedTools.contains(name)) ids.add(call.id());
            }
        }
        return ids;
    }

    /** 只缩短指定调用 ID 的结果。同一组 ID 每次得到相同的消息，请求前缀因此保持不变。 */
    static Reduction clearResultIds(List<Message> history, Set<String> ids, Set<String> excludedTools) {
        return clear(history, ids, excludedTools, false);
    }

    private static Reduction clear(List<Message> history, Set<String> selected,
                                   Set<String> excludedTools, boolean clearShortBodies) {
        if (selected.isEmpty()) return new Reduction(history, 0);
        List<Message> copy = new ArrayList<>(history);
        int cleared = 0;
        for (Batch batch : batches(history)) {
            for (int n = 0; n < batch.calls().size(); n++) {
                ToolCall call = batch.calls().get(n);
                String name = call.function().name();
                if (!RECOVERABLE_RESULTS.contains(name) || excludedTools.contains(name)
                        || !selected.contains(call.id())) continue;
                int index = batch.start() + n + 1;
                Message message = history.get(index);
                String content = message.content();
                if (content == null || content.contains(ToolResultClearer.PLACEHOLDER_PREFIX)) continue;
                String placeholder = ToolResultBoundary.wrap(name, ToolResultClearer.placeholder(name, content));
                if (placeholder.length() >= content.length()) {
                    if (!clearShortBodies) continue;
                    if (ToolResultClearer.offloadFile(content) == null) {
                        placeholder = ToolResultBoundary.wrap(name, ToolResultClearer.PLACEHOLDER_PREFIX);
                    }
                }
                copy.set(index, Message.tool(message.toolCallId(), placeholder));
                cleared++;
            }
        }
        return new Reduction(cleared > 0 ? List.copyOf(copy) : history, cleared);
    }

    static List<Batch> snipCandidates(List<Message> history, int keepRecent) {
        List<Batch> batches = batches(history);
        List<Batch> candidates = new ArrayList<>();
        int seen = 0;
        for (int b = batches.size() - 1; b >= 0; b--) {
            Batch batch = batches.get(b);
            Message assistant = batch.messages().get(0);
            boolean textless = assistant.content() == null || assistant.content().isBlank();
            if (seen >= keepRecent && textless && !assistant.hasContentParts()
                    && batch.calls().stream().allMatch(call -> READ_RESULTS.contains(call.function().name()))) {
                candidates.add(batch);
            }
            seen += batch.calls().size();
        }
        Collections.reverse(candidates);
        return candidates;
    }

    /** 跨请求稳定的目录 ID：由批次第一个调用的 ID 决定，前面的消息被移除也不变。 */
    static String snipId(Batch batch) {
        return "m-" + batch.calls().get(0).id();
    }

    /**
     * 只调用了 {@code snip_context}、没有正文的旧批次。它们只是选择记录，下次 Snip 时顺带移除，
     * 否则会一直留在上下文里。最后一个完整批次（通常是刚执行的这一批）不算。
     */
    static List<Batch> staleSnipBatches(List<Message> history, String snipTool) {
        List<Batch> batches = batches(history);
        List<Batch> stale = new ArrayList<>();
        for (int b = 0; b < batches.size() - 1; b++) {
            Batch batch = batches.get(b);
            Message assistant = batch.messages().get(0);
            boolean textless = (assistant.content() == null || assistant.content().isBlank())
                    && !assistant.hasContentParts();
            if (textless && batch.calls().stream().allMatch(call -> snipTool.equals(call.function().name()))) {
                stale.add(batch);
            }
        }
        return stale;
    }

    static int removeBatches(List<Message> history, List<Batch> selected) {
        BitSet remove = new BitSet(history.size());
        for (Batch batch : selected) {
            int start = batch.start();
            if (start + batch.messages().size() <= history.size()
                    && sameMessages(history, start, batch.messages())) {
                remove.set(start, start + batch.messages().size());
            }
        }
        for (int index = remove.length() - 1; index >= 0; index = remove.previousSetBit(index - 1)) {
            history.remove(index);
        }
        return remove.cardinality();
    }

    private static boolean sameMessages(List<Message> history, int start, List<Message> batch) {
        for (int i = 0; i < batch.size(); i++) {
            if (history.get(start + i) != batch.get(i)) return false;
        }
        return true;
    }

    private static List<Batch> batches(List<Message> history) {
        List<Batch> batches = new ArrayList<>();
        for (int i = 0; i < history.size(); i++) {
            Message assistant = history.get(i);
            List<ToolCall> calls = assistant.toolCalls();
            if (!"assistant".equals(assistant.role()) || calls == null || calls.isEmpty()
                    || calls.size() >= history.size() - i) continue;
            Map<String, ToolCall> byId = new HashMap<>();
            for (ToolCall call : calls) {
                if (call != null && call.id() != null && call.function() != null && call.function().name() != null) {
                    byId.put(call.id(), call);
                }
            }
            if (byId.size() != calls.size()) continue;
            List<ToolCall> ordered = new ArrayList<>();
            for (int j = i + 1; j <= i + calls.size(); j++) {
                Message result = history.get(j);
                ToolCall call = byId.remove(result.toolCallId());
                if (!"tool".equals(result.role()) || call == null) break;
                ordered.add(call);
            }
            if (ordered.size() == calls.size()) {
                int end = i + 1 + calls.size();
                batches.add(new Batch(i, List.copyOf(ordered), List.copyOf(history.subList(i, end))));
                i = end - 1;
            }
        }
        return batches;
    }
}
