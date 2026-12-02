package com.haocli.memory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.haocli.llm.LlmClient;
import com.haocli.tool.DeferredTools;
import com.haocli.tool.ToolResultBoundary;
import com.haocli.tool.ToolResultOffloader;

import java.io.File;
import java.io.IOException;
import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Supplier;
import java.util.regex.Pattern;

/** Small, deterministic references that survive a lossy summary. No source is loaded here. */
public final class ContextRecovery {
    static final String MARKER = "\n\n[HAOCLI_CONTEXT_RECOVERY]\n";
    static final String FULL_SUMMARY = "[已压缩的历史对话摘要]";
    static final String SESSION_SUMMARY = "[会话记忆摘要]";
    static final int MAX_JSON_CHARS = 1400;
    private static final int MAX_REFERENCE_CHARS = 180;
    private static final int MAX_REFS_PER_KIND = 5;
    private static final int MAX_TOOL_ARGUMENT_CHARS = 128 * 1024;
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<String> FILE_TOOLS = Set.of("read_file", "write_file", "edit_file");
    private static final Pattern CHECKBOX = Pattern.compile("^\\h*[-*+]\\h+\\[([ xX])\\]\\h+(.+)$");
    private static final Pattern OFFLOAD_PATH = Pattern.compile(
            "\\.haocli/tool-outputs/session-[a-zA-Z0-9-]+/[a-zA-Z0-9_.-]+\\.txt");
    private static final String BOUNDARY = "<tool_result tool=\"context_recovery\" trust=\"untrusted-data\">\n";
    private static final String END_BOUNDARY = "\n</tool_result>";

    /** Supplied by the active Plan or Team execution at the moment a summary is applied. */
    public record Plan(String currentTask, List<String> pendingTasks) { }

    /** {@code subAgents} 可以为 null：每条是一行子 Agent 状态说明，由主 Agent 在压缩时现取，不依赖模型回忆。 */
    public record Scope(Supplier<Path> projectRoot, Supplier<Plan> activePlan,
                        Supplier<List<String>> subAgents) {
        static final Scope EMPTY = new Scope(() -> null, () -> null);

        public Scope(Supplier<Path> projectRoot, Supplier<Plan> activePlan) {
            this(projectRoot, activePlan, null);
        }
    }

    private ContextRecovery() { }

    static String appendix(List<LlmClient.Message> history, int start, int split, Scope scope) {
        Set<String> files = new LinkedHashSet<>();
        Set<String> skills = new LinkedHashSet<>();
        Set<String> tools = new LinkedHashSet<>();
        Set<String> memories = new LinkedHashSet<>();
        Set<String> searchCalls = new java.util.HashSet<>();
        Set<String> unfinished = new LinkedHashSet<>();
        Map<String, String> fileCalls = new HashMap<>();
        Path root = scope.projectRoot() == null ? null : scope.projectRoot().get();
        if (root != null) root = root.toAbsolutePath().normalize();
        Path projectRoot = root;
        for (int i = start; i < history.size(); i++) {
            LlmClient.Message message = history.get(i);
            boolean removed = i < split;
            if (isSummary(message.content()) && "user".equals(message.role())) {
                if (removed) {
                    JsonNode previous = previousReferences(message.content());
                    carry(previous.path("files"), files, path -> projectPath(path, projectRoot));
                    carry(previous.path("skills"), skills, ContextRecovery::skillName);
                    carry(previous.path("tools"), tools, ContextRecovery::toolName);
                    carry(previous.path("memories"), memories, ContextRecovery::memoryPath);
                    carry(previous.path("unchecked"), unfinished, ContextRecovery::shortText);
                }
                continue;
            }
            if (InternalUserMessages.isSkillInjection(message)) {
                InternalUserMessages.skillNames(message).stream().map(ContextRecovery::skillName)
                        .forEach(name -> update(skills, name, removed));
            } else if (InternalUserMessages.isNestedMemory(message)) {
                InternalUserMessages.nestedMemoryPaths(message).stream().map(ContextRecovery::memoryPath)
                        .forEach(path -> update(memories, path, removed));
            } else if ("user".equals(message.role()) && !InternalUserMessages.isInternal(message)) {
                collectCheckboxes(message.content(), unfinished, removed);
            }
            if (message.toolCalls() != null) {
                for (LlmClient.ToolCall call : message.toolCalls()) {
                    String callName = call.function() == null ? null : call.function().name();
                    if (DeferredTools.isDeferrable(callName)) update(tools, toolName(callName), removed);
                    if (DeferredTools.TOOL_SEARCH.equals(callName) && call.id() != null) searchCalls.add(call.id());
                    String path = filePath(call, projectRoot);
                    if (path != null && call.id() != null) {
                        fileCalls.put(call.id(), path);
                    }
                }
            }
            if ("tool".equals(message.role())) {
                if (searchCalls.contains(message.toolCallId()) && message.content() != null) {
                    for (String line : message.content().split("\\R")) {
                        String trimmed = line.trim();
                        if (trimmed.startsWith(DeferredTools.LOADED_MARKER)) {
                            update(tools, toolName(trimmed.substring(DeferredTools.LOADED_MARKER.length()).trim()), removed);
                        }
                    }
                }
                update(files, fileCalls.remove(message.toolCallId()), removed);
                update(files, offloadedPath(message.content()), removed);
            }
        }

        ObjectNode data = JSON.createObjectNode();
        Plan plan = scope.activePlan() == null ? null : scope.activePlan().get();
        if (plan != null) {
            String current = shortText(plan.currentTask());
            if (current != null) {
                data.put("currentTask", current);
            }
            if (plan.pendingTasks() != null) {
                add(data, "queuedPlanSteps", plan.pendingTasks().stream().map(ContextRecovery::shortText)
                        .filter(java.util.Objects::nonNull).limit(3).toList());
            }
        }
        List<String> agents = scope.subAgents() == null ? List.of() : scope.subAgents().get();
        add(data, "subAgents", agents.stream().map(ContextRecovery::shortText)
                .filter(java.util.Objects::nonNull).limit(MAX_REFS_PER_KIND + 1).toList());
        add(data, "files", recent(files));
        add(data, "skills", recent(skills));
        add(data, "tools", recent(tools));
        add(data, "memories", recent(memories));
        add(data, "unchecked", recent(unfinished));
        return data.isEmpty() ? "" : MARKER + ToolResultBoundary.wrap("context_recovery", json(data));
    }

    /** Keep the generated index out of model-written summaries. */
    static String stripAppendix(String text) {
        int marker = text == null ? -1 : text.indexOf(MARKER);
        return marker < 0 ? text : text.substring(0, marker);
    }

    static boolean isSummary(String content) {
        return content != null && (content.startsWith(FULL_SUMMARY) || content.startsWith(SESSION_SUMMARY));
    }

    private static JsonNode previousReferences(String text) {
        int marker = text.lastIndexOf(MARKER);
        if (marker < 0) return JSON.createObjectNode();
        String suffix = text.substring(marker + MARKER.length());
        if (!suffix.startsWith(BOUNDARY) || !suffix.endsWith(END_BOUNDARY)) {
            return JSON.createObjectNode();
        }
        String json = suffix.substring(BOUNDARY.length(), suffix.length() - END_BOUNDARY.length());
        if (json.length() > MAX_JSON_CHARS) return JSON.createObjectNode();
        try {
            JsonNode node = JSON.readTree(json);
            return node != null && node.isObject() ? node : JSON.createObjectNode();
        } catch (IOException e) {
            return JSON.createObjectNode();
        }
    }

    private static void carry(JsonNode values, Set<String> target, java.util.function.UnaryOperator<String> validate) {
        if (!values.isArray()) return;
        for (int i = values.size() - 1; i >= 0; i--) {
            JsonNode value = values.get(i);
            if (value.isTextual()) {
                update(target, validate.apply(value.textValue()), true);
            }
        }
    }

    private static void add(ObjectNode data, String key, List<String> values) {
        if (values.isEmpty()) return;
        ArrayNode entries = data.putArray(key);
        for (String value : values) {
            entries.add(value);
            if (json(data).length() > MAX_JSON_CHARS) {
                entries.remove(entries.size() - 1);
            }
        }
        if (entries.isEmpty()) data.remove(key);
    }

    private static String json(ObjectNode data) {
        return data.toString().replace("<", "\\u003c");
    }

    private static List<String> recent(Set<String> values) {
        List<String> ordered = new ArrayList<>(values);
        java.util.Collections.reverse(ordered);
        return ordered.subList(0, Math.min(MAX_REFS_PER_KIND, ordered.size()));
    }

    private static void update(Set<String> values, String value, boolean retain) {
        if (value == null) return;
        values.remove(value);
        if (retain) values.add(value);
    }

    private static void collectCheckboxes(String content, Set<String> unfinished, boolean removed) {
        if (content == null) return;
        boolean fenced = false;
        for (String line : content.split("\\R")) {
            String left = line.stripLeading();
            if (left.startsWith("```") || left.startsWith("~~~")) {
                fenced = !fenced;
            } else if (!fenced) {
                var item = CHECKBOX.matcher(line);
                if (item.matches()) {
                    update(unfinished, shortText(item.group(2)), removed && " ".equals(item.group(1)));
                }
            }
        }
    }

    private static String filePath(LlmClient.ToolCall call, Path root) {
        if (call == null || call.function() == null || call.function().name() == null
                || !FILE_TOOLS.contains(call.function().name())) return null;
        String arguments = call.function().arguments();
        if (arguments == null || arguments.length() > MAX_TOOL_ARGUMENT_CHARS) return null;
        try {
            JsonNode parsed = JSON.readTree(arguments);
            return parsed == null ? null : projectPath(parsed.path("path").textValue(), root);
        } catch (IOException e) {
            return null;
        }
    }

    private static String projectPath(String input, Path root) {
        if (input == null || input.isBlank() || input.chars().anyMatch(Character::isISOControl)) return null;
        try {
            Path path = Path.of(input).normalize();
            if (path.isAbsolute()) {
                if (root == null || !path.startsWith(root)) return null;
                path = root.relativize(path);
            }
            String relative = path.toString().replace(File.separatorChar, '/');
            return relative.isEmpty() || relative.length() > MAX_REFERENCE_CHARS || path.startsWith("..")
                    ? null : relative;
        } catch (InvalidPathException e) {
            return null;
        }
    }

    private static String offloadedPath(String content) {
        if (content == null) return null;
        String body = content.startsWith("<tool_result ") ? content.substring(content.indexOf('\n') + 1) : content;
        String path;
        if (body.startsWith(ToolResultOffloader.OFFLOAD_MARKER)) {
            path = ToolResultClearer.offloadFile(body);
        } else if (body.startsWith(ToolResultClearer.PLACEHOLDER_PREFIX)) {
            int start = body.indexOf("完整输出仍保存在 ");
            int end = body.indexOf("，可用 read_file", start);
            path = start < 0 || end < 0 ? null : body.substring(start + "完整输出仍保存在 ".length(), end);
        } else {
            return null;
        }
        return path != null && path.length() <= MAX_REFERENCE_CHARS && OFFLOAD_PATH.matcher(path).matches()
                ? path : null;
    }

    private static String skillName(String name) {
        return name != null && name.matches("[a-z0-9][a-z0-9-]{0,63}") ? name : null;
    }

    /** 被摘要移出的已加载 MCP 工具名：只认 mcp__ 开头的安全字符，防止历史里的文字混进索引。 */
    private static String toolName(String name) {
        return name != null && name.length() <= MAX_REFERENCE_CHARS && name.matches("mcp__[A-Za-z0-9_.-]+") ? name : null;
    }

    /** 被摘要移出的子目录规则文件：相对项目根、以 HAO.md 结尾，不含 .. 和控制字符。 */
    private static String memoryPath(String path) {
        return path != null && path.length() <= MAX_REFERENCE_CHARS
                && (path.endsWith("HAO.md") || path.startsWith(".haocli/rules/") && path.endsWith(".md"))
                && !path.startsWith("/") && !path.contains("..") && path.chars().noneMatch(Character::isISOControl)
                ? path : null;
    }

    private static String shortText(String text) {
        if (text == null || text.isBlank()) return null;
        String line = text.replaceAll("[\\p{Cntrl}\\s]+", " ").trim();
        return line.isEmpty() ? null : line.length() <= MAX_REFERENCE_CHARS
                ? line : line.substring(0, MAX_REFERENCE_CHARS);
    }
}
