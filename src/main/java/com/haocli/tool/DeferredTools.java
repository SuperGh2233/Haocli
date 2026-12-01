package com.haocli.tool;

import com.haocli.llm.LlmClient;
import com.haocli.prompt.TaskRelevance;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * MCP 工具延迟加载的纯逻辑：哪些工具可以延迟、哪些已经加载、怎么搜索、怎么列名单。
 * 不持有任何状态：已加载的集合每次都从消息历史推出来（和 {@link LoadedSkillMessages} 同一个做法），
 * ReAct 会话、每个 Plan 节点和每个 Team Worker 各看各的历史，互不影响。
 *
 * <p>只延迟名字以 {@code mcp__} 开头的工具；内置工具和 SDK 注册的工具每次都发。</p>
 */
public final class DeferredTools {

    public static final String TOOL_SEARCH = "tool_search";
    /** tool_search 结果里每个已加载工具占一行：标记 + 完整工具名。历史里靠它还原已加载集合。 */
    public static final String LOADED_MARKER = "[HAOCLI_TOOL_LOADED]";
    public static final int INDEX_MAX_CHARS = 4096;

    static final String SELECT_PREFIX = "select:";
    static final int KEYWORD_LIMIT = 5;
    static final int DESCRIPTION_PREVIEW_CHARS = 160;
    private static final String MCP_PREFIX = "mcp__";

    private DeferredTools() {
    }

    public static boolean isDeferrable(String toolName) {
        return toolName != null && toolName.startsWith(MCP_PREFIX);
    }

    public static List<LlmClient.Tool> deferrableIn(List<LlmClient.Tool> definitions) {
        List<LlmClient.Tool> deferrable = new ArrayList<>();
        for (LlmClient.Tool tool : definitions) {
            if (isDeferrable(tool.name())) deferrable.add(tool);
        }
        return deferrable;
    }

    /**
     * 历史里已加载的延迟工具，按首次出现的顺序：成功的 tool_search 结果里列出的，加上历史里已经调用过的。
     * 只认 tool_search 自己的结果（按调用 ID 对应），别的工具结果里伪造的标记不算。
     */
    public static List<String> loadedFromHistory(List<LlmClient.Message> history) {
        Set<String> loaded = new LinkedHashSet<>();
        if (history == null) return List.of();
        Map<String, String> callNames = new HashMap<>();
        for (LlmClient.Message message : history) {
            if ("assistant".equals(message.role()) && message.toolCalls() != null) {
                for (LlmClient.ToolCall call : message.toolCalls()) {
                    String name = call.function().name();
                    if (call.id() != null) callNames.put(call.id(), name);
                    if (isDeferrable(name)) loaded.add(name);
                }
            } else if ("tool".equals(message.role()) && message.content() != null
                    && TOOL_SEARCH.equals(callNames.get(message.toolCallId()))) {
                for (String line : message.content().split("\\R")) {
                    String trimmed = line.trim();
                    if (!trimmed.startsWith(LOADED_MARKER)) continue;
                    String name = trimmed.substring(LOADED_MARKER.length()).trim();
                    if (isDeferrable(name)) loaded.add(name);
                }
            }
        }
        return List.copyOf(loaded);
    }

    /**
     * 要发给模型的工具列表：非延迟工具保持原顺序，后面按加载先后追加已加载的延迟工具。
     * 只追加不重排，已有前缀不变，提示缓存只在每次加载时失效一次。
     */
    public static List<LlmClient.Tool> apply(List<LlmClient.Tool> definitions, List<String> loaded) {
        return apply(definitions, loaded, Integer.MAX_VALUE);
    }

    /** 同上，但最多保留最近加载的 maxLoaded 个；超过时丢掉最早加载的。 */
    public static List<LlmClient.Tool> apply(List<LlmClient.Tool> definitions, List<String> loaded, int maxLoaded) {
        if (maxLoaded > 0 && loaded.size() > maxLoaded) {
            loaded = loaded.subList(loaded.size() - maxLoaded, loaded.size());
        }
        List<LlmClient.Tool> result = new ArrayList<>();
        Map<String, LlmClient.Tool> deferred = new LinkedHashMap<>();
        for (LlmClient.Tool tool : definitions) {
            if (isDeferrable(tool.name())) deferred.put(tool.name(), tool);
            else result.add(tool);
        }
        for (String name : loaded) {
            LlmClient.Tool tool = deferred.remove(name);
            if (tool != null) result.add(tool);
        }
        return result;
    }

    /**
     * 搜索要加载的工具。{@code select:名字1,名字2} 精确加载（可写完整名字，或唯一的工具短名）；
     * 其余按关键词在名字和说明里打分，名字命中权重更高。最多返回 maxLoad 个（关键词查询最多 5 个）。
     */
    public static List<LlmClient.Tool> search(String query, List<LlmClient.Tool> deferred, int maxLoad) {
        if (query == null || query.isBlank() || deferred.isEmpty() || maxLoad <= 0) return List.of();
        String q = query.trim();
        if (q.regionMatches(true, 0, SELECT_PREFIX, 0, SELECT_PREFIX.length())) {
            List<LlmClient.Tool> selected = new ArrayList<>();
            for (String wanted : q.substring(SELECT_PREFIX.length()).split("[,\\s]+")) {
                if (wanted.isBlank()) continue;
                LlmClient.Tool tool = findByName(deferred, wanted.trim());
                if (tool != null && !selected.contains(tool)) selected.add(tool);
                if (selected.size() >= maxLoad) break;
            }
            return selected;
        }
        Set<String> keywords = TaskRelevance.keywords(q);
        if (keywords.isEmpty()) keywords = Set.of(q.toLowerCase(Locale.ROOT));
        record Scored(LlmClient.Tool tool, int score) {
        }
        List<Scored> scored = new ArrayList<>();
        for (LlmClient.Tool tool : deferred) {
            int score = TaskRelevance.score(tool.name(), keywords) * 2
                    + TaskRelevance.score(tool.description(), keywords);
            if (score > 0) scored.add(new Scored(tool, score));
        }
        scored.sort(Comparator.comparingInt((Scored s) -> -s.score()).thenComparing(s -> s.tool().name()));
        List<LlmClient.Tool> matches = new ArrayList<>();
        for (Scored s : scored) {
            if (matches.size() >= Math.min(KEYWORD_LIMIT, maxLoad)) break;
            matches.add(s.tool());
        }
        return matches;
    }

    private static LlmClient.Tool findByName(List<LlmClient.Tool> deferred, String wanted) {
        for (LlmClient.Tool tool : deferred) {
            if (tool.name().equals(wanted)) return tool;
        }
        LlmClient.Tool unique = null;
        for (LlmClient.Tool tool : deferred) {
            if (tool.name().endsWith("__" + wanted)) {
                if (unique != null) return null;
                unique = tool;
            }
        }
        return unique;
    }

    /** tool_search 给模型的结果：每个已加载工具一行标记，后面跟一行说明。 */
    public static String report(String query, List<LlmClient.Tool> deferred, int maxLoad) {
        List<LlmClient.Tool> matches = search(query, deferred, maxLoad);
        StringBuilder out = new StringBuilder();
        if (matches.isEmpty()) {
            out.append("没有找到匹配的延迟工具。换个关键词，或用 select:工具名 精确加载。\n可加载的工具:\n")
                    .append(index(deferred, 1500));
            return out.toString().trim();
        }
        out.append("已加载 ").append(matches.size()).append(" 个工具，下一次请求起可以直接调用:\n");
        for (LlmClient.Tool tool : matches) {
            out.append(LOADED_MARKER).append(' ').append(tool.name()).append('\n')
                    .append("  ").append(preview(tool.description())).append('\n');
        }
        return out.toString().trim();
    }

    /** 按服务器分组的工具名单，总长不超过 maxChars；放不下的只报数量。 */
    public static String index(List<LlmClient.Tool> deferred, int maxChars) {
        Map<String, List<String>> byServer = new TreeMap<>();
        for (LlmClient.Tool tool : deferred) {
            String[] parts = tool.name().split("__", 3);
            String server = parts.length >= 3 ? parts[1] : "mcp";
            String shortName = parts.length >= 3 ? parts[2] : tool.name();
            byServer.computeIfAbsent(server, key -> new ArrayList<>()).add(shortName);
        }
        StringBuilder out = new StringBuilder();
        int listed = 0;
        for (Map.Entry<String, List<String>> entry : byServer.entrySet()) {
            List<String> names = entry.getValue();
            names.sort(String::compareTo);
            String line = "- " + entry.getKey() + " (" + names.size() + "): " + String.join(", ", names) + "\n";
            if (out.length() + line.length() > maxChars) {
                break;
            }
            out.append(line);
            listed += names.size();
        }
        if (listed < deferred.size()) {
            out.append("…另有 ").append(deferred.size() - listed).append(" 个工具未列出，用关键词搜索。\n");
        }
        return out.toString();
    }

    static String preview(String description) {
        String text = description == null ? "" : description.replaceAll("\\s+", " ").trim();
        return text.length() <= DESCRIPTION_PREVIEW_CHARS ? text : text.substring(0, DESCRIPTION_PREVIEW_CHARS) + "...";
    }
}
