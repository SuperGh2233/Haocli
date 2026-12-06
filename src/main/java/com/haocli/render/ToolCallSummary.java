package com.haocli.render;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.haocli.llm.LlmClient;
import com.haocli.util.AnsiStyle;

import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * 工具调用的终端摘要：按工具名分组，每组一行中文标签（如 {@code 📖 读取 2 个文件}），
 * 每次调用再缩进一行关键参数（路径、命令、查询词等）。
 *
 * <p>PlainRenderer、inline 界面的折叠块、Plan 任务和子 Agent 的输出共用这一份，
 * 新增内置工具时只改这里。
 */
public final class ToolCallSummary {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final int MAX_DETAIL_CHARS = 80;

    private ToolCallSummary() {
    }

    /** 按工具名分组，保持首次出现的顺序。 */
    public static Map<String, List<LlmClient.ToolCall>> group(List<LlmClient.ToolCall> toolCalls) {
        Map<String, List<LlmClient.ToolCall>> grouped = new LinkedHashMap<>();
        for (LlmClient.ToolCall tc : toolCalls) {
            grouped.computeIfAbsent(tc.function().name(), k -> new ArrayList<>()).add(tc);
        }
        return grouped;
    }

    /** 分组后的摘要行（已套上 subtle 样式），可以直接逐行输出。 */
    public static List<String> lines(List<LlmClient.ToolCall> toolCalls) {
        return lines(group(toolCalls));
    }

    public static List<String> lines(Map<String, List<LlmClient.ToolCall>> grouped) {
        List<String> lines = new ArrayList<>();
        for (var group : grouped.entrySet()) {
            String toolName = group.getKey();
            List<LlmClient.ToolCall> calls = group.getValue();
            lines.add(AnsiStyle.subtle("  " + label(toolName, calls.size())));
            for (LlmClient.ToolCall tc : calls) {
                String detail = keyParam(toolName, tc.function().arguments());
                if (!detail.isEmpty()) {
                    lines.add(AnsiStyle.subtle("    └ " + detail));
                }
            }
        }
        return lines;
    }

    /** 一组同名工具调用的标签；不认识的工具显示原名和次数。 */
    public static String label(String toolName, int count) {
        return switch (toolName) {
            case "read_file" -> "📖 读取 " + count + " 个文件";
            case "write_file" -> "✏️ 写入 " + count + " 个文件";
            case "edit_file" -> "✏️ 编辑 " + count + " 个文件";
            case "list_dir" -> "📂 列出 " + count + " 个目录";
            case "execute_command" -> "⚡ 执行 " + count + " 条命令";
            case "create_project" -> "🏗️ 创建 " + count + " 个项目";
            case "grep_code" -> "🔍 搜索代码 " + count + " 次";
            case "web_search" -> "🌐 联网搜索 " + count + " 次";
            case "web_fetch" -> "📰 抓取 " + count + " 个网页";
            case "save_memory" -> "💾 保存长期记忆 " + count + " 条";
            default -> toolName != null && toolName.startsWith("mcp__")
                    ? mcpLabel(toolName, count)
                    : "🔧 " + toolName + " × " + count;
        };
    }

    /**
     * 一次调用里最能说明意图的参数值，超过 80 字符截断；参数不是 JSON 或工具不认识时，
     * 退回截断后的原始参数文本；参数为 null 时返回空串。
     */
    public static String keyParam(String toolName, String argsJson) {
        if (argsJson == null) {
            return "";
        }
        String key = switch (toolName) {
            case "read_file", "write_file", "edit_file", "list_dir" -> "path";
            case "execute_command" -> "command";
            case "create_project" -> "name";
            case "grep_code" -> "pattern";
            case "web_search" -> "query";
            case "web_fetch" -> "url";
            case "save_memory" -> "fact";
            default -> null;
        };
        if (key == null) {
            return truncate(argsJson);
        }
        try {
            JsonNode node = JSON.readTree(argsJson);
            return truncate(node.path(key).asText(""));
        } catch (Exception e) {
            return truncate(argsJson);
        }
    }

    private static String mcpLabel(String toolName, int count) {
        String[] parts = toolName.split("__", 3);
        String display = parts.length == 3 ? parts[1] + "." + parts[2] : toolName;
        return count == 1
                ? "🔌 调用 MCP 工具 " + display
                : "🔌 调用 MCP 工具 " + display + " × " + count;
    }

    private static String truncate(String value) {
        return value.length() > MAX_DETAIL_CHARS ? value.substring(0, MAX_DETAIL_CHARS - 3) + "..." : value;
    }
}
