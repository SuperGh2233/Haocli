package com.haocli.cli;

import com.haocli.runtime.graph.GraphRunStore;

import java.util.Locale;

/** Shared command parsing and display for the terminal and TUI. */
public final class GraphResumeCommand {
    private GraphResumeCommand() {}

    /** Null denotes the existing conversation-resume command. Empty denotes listing execution graphs. */
    public static String graphId(String payload) {
        if (payload == null) return null;
        String[] parts = payload.strip().split("\\s+", 2);
        if (!"graph".equalsIgnoreCase(parts[0])) return null;
        return parts.length == 1 ? "" : parts[1];
    }

    public static String list(GraphRunStore store) {
        var runs = store.unfinished();
        if (runs.isEmpty()) return "当前项目没有待恢复的 Plan 或 Team 执行图。";
        var text = new StringBuilder("可恢复的执行图\n");
        for (var run : runs) {
            var nodes = run.definition().nodes();
            long completed = nodes.stream().filter(node -> node.status() == GraphRunStore.Status.COMPLETED).count();
            text.append(run.id()).append("  ").append(run.mode().name().toLowerCase(Locale.ROOT))
                    .append("  ").append(completed).append('/').append(nodes.size()).append(" 已完成  ")
                    .append(run.definition().goal().lines().findFirst().orElse("")).append('\n');
        }
        return text.append("使用 /resume graph <ID> 继续。").toString();
    }
}
