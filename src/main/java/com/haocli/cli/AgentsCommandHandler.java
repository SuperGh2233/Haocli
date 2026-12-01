package com.haocli.cli;

import com.haocli.tool.AgentDefinitions;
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
        return out.toString().stripTrailing();
    }
}
