package com.haocli.cli;

import com.haocli.tool.AgentDefinitions;
import com.haocli.tool.AgentRegistry;
import com.haocli.tool.ToolRegistry;

import java.util.stream.Collectors;

/** {@code /agents}：列出子 Agent 类型、自定义定义的来源和生效的工具集，以及被忽略的内容。 */
final class AgentsCommandHandler {
    private AgentsCommandHandler() {
    }

    static String list(ToolRegistry registry) {
        AgentDefinitions defs = registry.agentDefinitions();
        StringBuilder out = new StringBuilder("🤖 子 Agent 类型\n");
        out.append("  explore  只读探索（默认），可并行\n");
        out.append("  general  通用，可以修改（仍需审批），一次只跑一个\n");
        if (!AgentDefinitions.enabled()) {
            out.append("  自定义类型已关闭（-Dhaocli.subagent.definitions=off）\n");
        }
        for (AgentDefinitions.Definition def : defs.all()) {
            out.append("  ").append(def.name()).append("  ").append(def.description())
                    .append(def.readOnly() ? "（只读，可并行）" : "（带写入或 MCP 工具，串行）").append('\n');
            out.append("    工具: ").append(def.tools().stream().sorted().collect(Collectors.joining(", "))).append('\n');
            if (def.maxTurns() > 0) out.append("    轮数上限: ").append(def.maxTurns()).append('\n');
            out.append("    来源: ").append(def.source()).append('\n');
            for (String ignored : def.ignored()) {
                out.append("    ⚠ 已忽略: ").append(ignored).append('\n');
            }
        }
        if (defs.all().isEmpty() && AgentDefinitions.enabled()) {
            out.append("  （没有自定义类型：在 .haocli/agents/*.md 里定义，格式见设计文档）\n");
        }
        for (String problem : defs.problems()) {
            out.append("  ⚠ ").append(problem).append('\n');
        }
        java.util.List<AgentRegistry.Snapshot> runs = registry.agentRegistry().snapshot();
        if (!runs.isEmpty()) {
            out.append("\n子 Agent 运行记录（最近 ").append(runs.size()).append(" 条）\n");
            for (AgentRegistry.Snapshot run : runs) {
                out.append("  ").append(run.id()).append("  ").append(run.status().name().toLowerCase(java.util.Locale.ROOT))
                        .append(run.background() ? "  后台" : "  前台")
                        .append("  ").append(run.type())
                        .append("  ").append(run.modelRequests()).append(" 次请求")
                        .append(run.resumeCount() > 0 ? "  恢复 " + run.resumeCount() + " 次" : "")
                        .append(run.unreadMessages() > 0 ? "  未读消息 " + run.unreadMessages() + " 条" : "")
                        .append("  ").append(run.durationMillis() / 1000).append("s")
                        .append("  「").append(run.label()).append("」\n");
                if (run.note() != null && !run.note().isBlank()) {
                    out.append("    ").append(run.note()).append('\n');
                }
            }
            out.append("  停止后台子 Agent：/agents stop <id|all>\n");
        }
        return out.toString().stripTrailing();
    }

    /** {@code /agents stop <id|all>}：用户主动停止后台子 Agent，完成后父 Agent 会收到一条通知。 */
    static String stop(ToolRegistry registry, String payload) {
        String target = payload == null ? "" : payload.trim();
        if (target.isEmpty()) {
            return "用法：/agents stop <id|all>";
        }
        if ("all".equalsIgnoreCase(target)) {
            int count = registry.agentRegistry().stopAll(true);
            return count == 0 ? "没有需要停止的后台子 Agent。" : "已请求停止 " + count + " 个后台子 Agent。";
        }
        return registry.agentRegistry().stop(target, true).message();
    }
}
