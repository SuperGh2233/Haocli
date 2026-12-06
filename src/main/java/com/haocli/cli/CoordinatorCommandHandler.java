package com.haocli.cli;

import com.haocli.agent.Agent;

/** /coordinator：查看或切换协调者模式（主 Agent 只派活和只读，写文件、执行命令交给子 Agent）。 */
final class CoordinatorCommandHandler {
    private static final String DETAIL = "\n   开启后主 Agent 只能派子 Agent（agent / send_message / stop_agent）和用只读工具，"
            + "写文件、执行命令、MCP 等由子 Agent 去做；/team 和 /plan 不受影响。"
            + "\n   /coordinator on|off 切换；也可以用 -Dhaocli.coordinator=on 启动。";

    private CoordinatorCommandHandler() {
    }

    static String handle(Agent agent, String argument) {
        String arg = argument == null ? "" : argument.trim();
        switch (arg) {
            case "" -> {
                return status(agent.coordinatorMode());
            }
            case "on" -> {
                agent.setCoordinatorMode(true);
                return "🧭 已开启协调者模式。" + DETAIL;
            }
            case "off" -> {
                agent.setCoordinatorMode(false);
                return "🧭 已关闭协调者模式，主 Agent 恢复全部工具。";
            }
            default -> {
                return "❌ 用法：/coordinator [on|off]";
            }
        }
    }

    private static String status(boolean on) {
        return "🧭 协调者模式：" + (on ? "开" : "关") + DETAIL;
    }
}
