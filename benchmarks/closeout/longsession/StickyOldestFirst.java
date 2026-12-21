package com.haocli.agent;

import com.haocli.llm.LlmClient.Message;
import com.haocli.tool.ToolResultBoundary;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Consumer;

/**
 * Experiment D: the same oldest-first truncation as {@link OldestFirst}, with the trigger of the fixed
 * Context Collapse. Replaced results are remembered and reused; the set only grows when a request reaches
 * 90% of the budget, and then it grows until the request is below 60%. One instance serves the whole
 * session, so the set survives across user turns. Only the request copy changes, never the session.
 */
final class StickyOldestFirst implements TurnHook {
    static final String STUB = "[旧结果已省略，可按原参数重读]";
    private final Set<String> replaced = new HashSet<>();
    private final Consumer<Map<String, Object>> log;

    StickyOldestFirst(Consumer<Map<String, Object>> log) {
        this.log = log;
    }

    /** Results that may be replaced, oldest first. The last two tool results are always kept. */
    private static List<Integer> candidates(List<Message> messages) {
        var names = new HashMap<String, String>();
        var tools = new ArrayList<Integer>();
        for (int i = 0; i < messages.size(); i++) {
            Message m = messages.get(i);
            if (m.toolCalls() != null) m.toolCalls().forEach(call -> names.put(call.id(), call.function().name()));
            if ("tool".equals(m.role())) tools.add(i);
        }
        var out = new ArrayList<Integer>();
        for (int i : tools.subList(0, Math.max(0, tools.size() - 2))) {
            Message m = messages.get(i);
            String tool = names.get(m.toolCallId());
            if (tool == null || !ContextPruning.READ_RESULTS.contains(tool)
                    || !ContextPruning.RECOVERABLE_RESULTS.contains(tool) || m.hasContentParts()) continue;
            if (m.content() == null || m.content().length() <= ToolResultBoundary.wrap(tool, STUB).length()) continue;
            out.add(i);
        }
        return out;
    }

    private static Message stub(List<Message> messages, int i) {
        Message m = messages.get(i);
        String tool = null;
        for (int j = i - 1; j >= 0 && tool == null; j--) {
            var calls = messages.get(j).toolCalls();
            if (calls != null) for (var call : calls) if (call.id().equals(m.toolCallId())) tool = call.function().name();
        }
        return Message.tool(m.toolCallId(), ToolResultBoundary.wrap(tool, STUB));
    }

    @Override
    public Request prepareRequest(Request request, Context context) {
        long budget = context.compressionTriggerTokens();
        var messages = new ArrayList<>(request.messages());
        List<Integer> eligible = candidates(messages);
        for (int i : eligible) {
            if (replaced.contains(messages.get(i).toolCallId())) messages.set(i, stub(messages, i));
        }
        int before = OldestFirst.estimate(messages, request.tools());
        if (budget <= 0 || 100L * before < 90L * budget) {
            return new Request(List.copyOf(messages), request.tools(), request.toolsEnabled(), request.finalization());
        }
        int added = 0;
        int after = before;
        for (int i : eligible) {
            if (100L * after < 60L * budget) break;
            if (!replaced.add(messages.get(i).toolCallId())) continue;
            messages.set(i, stub(messages, i));
            added++;
            after = OldestFirst.estimate(messages, request.tools());
        }
        log.accept(Map.of("before", before, "after", after, "added", added, "total", replaced.size()));
        return new Request(List.copyOf(messages), request.tools(), request.toolsEnabled(), request.finalization());
    }
}
