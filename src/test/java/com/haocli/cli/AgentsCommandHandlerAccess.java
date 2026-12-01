package com.haocli.cli;

import com.haocli.tool.ToolRegistry;

/** 测试用：包外访问包内的 /agents 处理器。 */
public final class AgentsCommandHandlerAccess {
    private AgentsCommandHandlerAccess() {
    }

    public static String stop(ToolRegistry registry, String payload) {
        return AgentsCommandHandler.stop(registry, payload);
    }
}
