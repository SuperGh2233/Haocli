package com.haocli.agent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.haocli.llm.LlmClient;
import com.haocli.memory.InternalUserMessages;
import com.haocli.tool.ToolRegistry.ToolExecutionResult;

import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;

/**
 * 工具选择提示：模型用 {@code execute_command} 做了一件有专用工具的简单读操作（{@code cat}、{@code grep}、
 * {@code find}、{@code ls} 单独一条命令），就提醒它下次用专用工具。专用工具有路径围栏、不用确认、结果压缩时能被清理，
 * 通用命令都没有。每种提示一个会话只给一次（已在历史里就不再给），带管道、重定向、拼接的命令不算（那是在做组合处理）。
 * 只提醒，不拦截，也不改工具结果。
 *
 * <p>系统属性 {@code haocli.tool.routing} 写 off / false / 0 关闭，默认开启。</p>
 */
final class ToolRoutingHook implements TurnHook {
    static final String PROPERTY = "haocli.tool.routing";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Pattern SHELL_SYNTAX = Pattern.compile("[|<>&;`$\\n(){}]");
    private static final Map<String, String> PREFERRED = Map.of(
            "cat", "read_file", "head", "read_file", "tail", "read_file",
            "grep", "grep_code", "rg", "grep_code",
            "find", "glob_files", "ls", "list_dir");

    static boolean enabled() {
        String value = System.getProperty(PROPERTY);
        if (value == null) return true;
        return switch (value.trim().toLowerCase(Locale.ROOT)) {
            case "off", "false", "0", "no" -> false;
            default -> true;
        };
    }

    /** 这条命令该用哪个专用工具；不是简单读操作时返回 null。 */
    static String preferredTool(String command) {
        if (command == null) return null;
        String text = command.strip();
        if (text.isEmpty() || SHELL_SYNTAX.matcher(text).find()) return null;
        String first = text.split("\\s+", 2)[0];
        return PREFERRED.get(first);
    }

    @Override
    public void afterToolResults(List<ToolExecutionResult> results, Context context) {
        for (ToolExecutionResult result : results) {
            if (!result.successful() || !"execute_command".equals(result.name())) continue;
            String tool = preferredTool(command(result.argumentsJson()));
            if (tool == null || alreadyHinted(context.conversation().messages(), tool)) continue;
            context.conversation().append(LlmClient.Message.user(InternalUserMessages.TOOL_ROUTING_MARKER
                    + "\n刚才用 execute_command 做了一个简单的读操作。这类操作优先用 " + tool
                    + "：它有路径围栏、不用确认，结果在上下文紧张时也能被清理；execute_command 留给需要组合或副作用的命令。"),
                    "tool_routing");
        }
    }

    private static String command(String argumentsJson) {
        try {
            var node = argumentsJson == null ? null : JSON.readTree(argumentsJson).get("command");
            return node != null && node.isTextual() ? node.asText() : null;
        } catch (java.io.IOException e) {
            return null;
        }
    }

    private static boolean alreadyHinted(List<LlmClient.Message> history, String tool) {
        String needle = "优先用 " + tool + "：";
        return history.stream().anyMatch(m -> InternalUserMessages.isToolRouting(m) && m.content().contains(needle));
    }
}
