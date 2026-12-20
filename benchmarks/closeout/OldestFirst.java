package com.haocli.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.haocli.llm.LlmClient.Message;
import com.haocli.llm.LlmClient.Tool;
import com.haocli.memory.MemoryEntry;
import com.haocli.memory.TokenBudget;
import com.haocli.tool.ToolResultBoundary;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;

/** Experiment B. A temporary request only. Never alter the session, assistant calls or write results. */
final class OldestFirst implements TurnHook {
    private static final ObjectMapper JSON = new ObjectMapper();

    static int estimate(List<Message> messages, List<Tool> tools) {
        int defs = tools.isEmpty() ? 0 : MemoryEntry.estimateTokens(JSON.valueToTree(tools).toString());
        return defs + TokenBudget.estimateMessagesTokens(messages)
                + messages.stream().mapToInt(m -> MemoryEntry.estimateTokens(m.reasoningContent())).sum();
    }

    @Override
    public Request prepareRequest(Request request, Context context) {
        long threshold = 90L * context.compressionTriggerTokens();
        if (threshold <= 0 || 100L * estimate(request.messages(), request.tools()) < threshold) return request;
        var messages = new ArrayList<>(request.messages());
        var pending = new HashMap<String,String>();
        long remaining = messages.stream().filter(m -> "tool".equals(m.role())).count();
        for (int i = 0; i < messages.size(); i++) {
            Message m = messages.get(i);
            if (m.toolCalls() != null) m.toolCalls().forEach(call -> pending.put(call.id(), call.function().name()));
            if (!"tool".equals(m.role())) continue;
            if (remaining-- <= 2) break;
            String tool = pending.remove(m.toolCallId());
            if (tool == null || !ContextPruning.READ_RESULTS.contains(tool)
                    || !ContextPruning.RECOVERABLE_RESULTS.contains(tool) || m.hasContentParts()) continue;
            String stub = ToolResultBoundary.wrap(tool, "[旧结果已省略，可按原参数重读]");
            if (m.content() == null || m.content().length() <= stub.length()) continue;
            messages.set(i, Message.tool(m.toolCallId(), stub));
            if (100L * estimate(messages, request.tools()) < threshold) break;
        }
        return new Request(List.copyOf(messages), request.tools(), request.toolsEnabled(), request.finalization());
    }
}
