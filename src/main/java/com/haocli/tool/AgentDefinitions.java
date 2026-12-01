package com.haocli.tool;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;
import java.util.stream.Stream;

/**
 * 用户自定义的子 Agent 类型：{@code .haocli/agents/*.md}（项目）和 {@code ~/.haocli/agents/*.md}（用户），
 * 项目里的同名定义覆盖用户级。
 *
 * <pre>
 * ---
 * name: reviewer
 * description: 审查代码改动的正确性，只读
 * tools: read_file, grep_code, glob_files
 * max-turns: 20
 * ---
 * 正文是追加给子 Agent 的角色提示词
 * </pre>
 *
 * <p>权限只收不放：{@code tools} 省略时取只读内置工具；声明的工具最终仍会和父 Agent 这一轮的工具策略取交集；
 * {@code agent} 工具会被忽略，子 Agent 不能再派子 Agent。全部是只读内置工具的类型可以并行，带其他工具的按
 * {@code general} 处理（串行）。</p>
 */
public final class AgentDefinitions {
    private static final Logger log = LoggerFactory.getLogger(AgentDefinitions.class);

    public static final String EXPLORE = "explore";
    public static final String GENERAL = "general";
    static final int MAX_DEFINITIONS = 20;
    static final int MAX_PROMPT_CHARS = 6_000;
    static final int MAX_FILE_BYTES = 32_000;
    static final int MAX_INDEX_CHARS = 1_200;
    private static final Pattern NAME = Pattern.compile("[a-z][a-z0-9_-]{0,30}");

    /** 一个自定义类型。{@code tools} 是生效的工具集（已去掉 agent）；{@code maxTurns} 为 0 表示沿用默认。 */
    public record Definition(String name, String description, Set<String> tools, int maxTurns,
                             String prompt, String source, List<String> ignored) {
        public Definition {
            tools = Set.copyOf(tools);
            ignored = List.copyOf(ignored);
        }

        /** 生效的工具全部是可并行的只读内置工具。 */
        public boolean readOnly() {
            return ToolRegistry.readOnlyBuiltinTools().containsAll(tools);
        }
    }

    private static final AgentDefinitions EMPTY = new AgentDefinitions(Map.of(), List.of());

    private final Map<String, Definition> byName;
    private final List<String> problems;

    private AgentDefinitions(Map<String, Definition> byName, List<String> problems) {
        this.byName = byName;
        this.problems = List.copyOf(problems);
    }

    public static AgentDefinitions empty() {
        return EMPTY;
    }

    public static boolean enabled() {
        return !"off".equalsIgnoreCase(System.getProperty("haocli.subagent.definitions", "on").trim());
    }

    /** 读取用户级和项目级定义；{@code userHome} 或 {@code project} 为 null 时跳过对应目录。 */
    public static AgentDefinitions load(Path userHome, Path project) {
        Map<String, Definition> found = new LinkedHashMap<>();
        List<String> problems = new ArrayList<>();
        if (userHome != null) {
            scan(userHome.resolve(".haocli").resolve("agents"), found, problems);
        }
        if (project != null) {
            scan(project.resolve(".haocli").resolve("agents"), found, problems);
        }
        if (found.isEmpty() && problems.isEmpty()) {
            return EMPTY;
        }
        return new AgentDefinitions(found, problems);
    }

    private static void scan(Path dir, Map<String, Definition> found, List<String> problems) {
        if (!Files.isDirectory(dir)) {
            return;
        }
        List<Path> files;
        try (Stream<Path> stream = Files.list(dir)) {
            files = stream.filter(p -> p.getFileName().toString().endsWith(".md"))
                    .sorted(Comparator.comparing(p -> p.getFileName().toString()))
                    .toList();
        } catch (IOException | RuntimeException e) {
            problems.add(dir + "：无法读取目录（" + e.getMessage() + "）");
            return;
        }
        for (Path file : files) {
            if (found.size() >= MAX_DEFINITIONS && !found.containsKey(stem(file))) {
                problems.add(file + "：超过 " + MAX_DEFINITIONS + " 个上限，已忽略");
                continue;
            }
            try {
                parse(file).ifPresent(def -> found.put(def.name(), def));
            } catch (ParseProblem p) {
                problems.add(file + "：" + p.getMessage());
            }
        }
    }

    private static final class ParseProblem extends Exception {
        ParseProblem(String message) {
            super(message);
        }
    }

    private static String stem(Path file) {
        String name = file.getFileName().toString();
        return name.substring(0, name.length() - 3);
    }

    private static java.util.Optional<Definition> parse(Path file) throws ParseProblem {
        String text;
        try {
            if (Files.isSymbolicLink(file) || !Files.isRegularFile(file)) {
                throw new ParseProblem("不是普通文件（符号链接不读取）");
            }
            if (Files.size(file) > MAX_FILE_BYTES) {
                throw new ParseProblem("文件超过 " + MAX_FILE_BYTES + " 字节");
            }
            text = Files.readString(file, StandardCharsets.UTF_8);
        } catch (IOException | RuntimeException e) {
            throw new ParseProblem("读取失败（" + e.getMessage() + "）");
        }
        text = text.replace("\r\n", "\n");
        if (!text.startsWith("---\n")) {
            throw new ParseProblem("缺少 frontmatter（文件需以 --- 开头）");
        }
        int end = text.indexOf("\n---", 4);
        if (end < 0) {
            throw new ParseProblem("frontmatter 没有结束的 ---");
        }
        Map<String, String> meta = new LinkedHashMap<>();
        for (String line : text.substring(4, end).split("\n")) {
            int colon = line.indexOf(':');
            if (colon <= 0 || line.isBlank() || line.trim().startsWith("#")) continue;
            String value = line.substring(colon + 1);
            int comment = value.indexOf(" #");
            if (comment >= 0) value = value.substring(0, comment);
            meta.put(line.substring(0, colon).trim().toLowerCase(java.util.Locale.ROOT), unquote(value.trim()));
        }
        String name = meta.getOrDefault("name", stem(file)).toLowerCase(java.util.Locale.ROOT);
        if (!NAME.matcher(name).matches()) {
            throw new ParseProblem("name「" + name + "」只能是小写字母、数字、- 和 _，以字母开头");
        }
        if (EXPLORE.equals(name) || GENERAL.equals(name) || ToolRegistry.SUB_AGENT_TOOL.equals(name)) {
            throw new ParseProblem("name「" + name + "」是保留名");
        }
        String description = meta.getOrDefault("description", "");
        if (description.isBlank()) {
            throw new ParseProblem("缺少 description");
        }
        List<String> ignored = new ArrayList<>();
        Set<String> tools = new LinkedHashSet<>();
        String declared = meta.get("tools");
        if (declared == null || declared.isBlank()) {
            tools.addAll(ToolRegistry.readOnlyBuiltinTools());
        } else {
            for (String raw : declared.split(",")) {
                String tool = raw.trim();
                if (tool.isEmpty()) continue;
                if (ToolRegistry.SUB_AGENT_TOOL.equals(tool)) {
                    ignored.add("tools 里的 agent（子 Agent 不能再派子 Agent）");
                } else {
                    tools.add(tool);
                }
            }
            if (tools.isEmpty()) {
                throw new ParseProblem("tools 里没有可用的工具");
            }
        }
        int maxTurns = 0;
        String rawTurns = meta.get("max-turns");
        if (rawTurns != null && !rawTurns.isBlank()) {
            try {
                maxTurns = Math.max(0, Integer.parseInt(rawTurns.trim()));
            } catch (NumberFormatException e) {
                ignored.add("max-turns「" + rawTurns + "」不是整数");
            }
        }
        String body = text.substring(Math.min(text.length(), end + 4)).strip();
        if (body.length() > MAX_PROMPT_CHARS) {
            body = body.substring(0, MAX_PROMPT_CHARS);
            ignored.add("正文超过 " + MAX_PROMPT_CHARS + " 字符，已截断");
        }
        log.debug("Loaded agent definition {} from {}", name, file);
        return java.util.Optional.of(new Definition(name, description.strip(), tools, maxTurns, body,
                file.toString(), ignored));
    }

    private static String unquote(String value) {
        if (value.length() >= 2 && (value.startsWith("\"") && value.endsWith("\"")
                || value.startsWith("'") && value.endsWith("'"))) {
            return value.substring(1, value.length() - 1);
        }
        return value;
    }

    public boolean isEmpty() {
        return byName.isEmpty();
    }

    public Definition get(String name) {
        return name == null ? null : byName.get(name.toLowerCase(java.util.Locale.ROOT));
    }

    public List<Definition> all() {
        return List.copyOf(byName.values());
    }

    public List<String> problems() {
        return problems;
    }

    /** 放进 {@code agent} 工具说明的类型索引：只有名字和一句话描述，超过上限只写数量。空时返回空串。 */
    public String index() {
        if (byName.isEmpty()) {
            return "";
        }
        StringBuilder out = new StringBuilder("自定义类型（type 填名字）：");
        int shown = 0;
        for (Definition def : byName.values()) {
            String entry = def.name() + "（" + def.description() + (def.readOnly() ? "，只读" : "") + "）";
            if (out.length() + entry.length() > MAX_INDEX_CHARS) {
                out.append("；另有 ").append(byName.size() - shown).append(" 个，用 /agents 查看");
                return out.toString();
            }
            out.append(shown == 0 ? "" : "；").append(entry);
            shown++;
        }
        return out.toString();
    }
}
