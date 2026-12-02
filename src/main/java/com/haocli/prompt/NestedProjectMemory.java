package com.haocli.prompt;

import com.haocli.llm.LlmClient;
import com.haocli.memory.InternalUserMessages;

import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * 子目录里的 HAO.md 惰性加载：根目录的 HAO.md 启动时放进系统提示词，子目录的规则只在模型读写那个目录里的文件时
 * 才注入一次（作为一条内部 user 消息，做法和 Skill 正文注入一样）。这样 monorepo 里各子项目的约定不必全塞进根文件。
 *
 * <p>已加载的集合从消息历史推出，不持有共享状态；压缩把注入消息移出上下文后，再读那个目录的文件会重新注入。
 * 子目录规则和根 HAO.md 同等对待：它们都来自项目仓库，克隆来路不明的仓库时，二者风险相同。</p>
 */
public final class NestedProjectMemory {

    /** 系统属性；写 off / false / 0 关闭，默认开启。 */
    public static final String PROPERTY = "haocli.memory.nested";
    public static final String MARKER = InternalUserMessages.NESTED_MEMORY_MARKER;
    public static final String SECTION_PREFIX = InternalUserMessages.NESTED_SECTION_PREFIX;

    static final String FILE_NAME = "HAO.md";
    static final int MAX_FILE_CHARS = 6_000;
    static final int MAX_TOTAL_CHARS = 16_000;
    private static final Set<String> SKIPPED_DIRS = Set.of(".git", "node_modules", "target", "build", "vendor", "dist");

    private NestedProjectMemory() {
    }

    public static boolean enabled() {
        String value = System.getProperty(PROPERTY);
        if (value == null) return true;
        return switch (value.trim().toLowerCase(Locale.ROOT)) {
            case "off", "false", "0", "no" -> false;
            default -> true;
        };
    }

    /**
     * touchedFile 所在目录往上、直到项目根（不含根）每一层的 HAO.md，从外到内。
     * 路径在项目根之外、经过 .git / node_modules / target 等目录、或者 HAO.md 是符号链接时都不算。
     */
    public static List<Path> candidates(Path projectRoot, Path touchedFile) {
        Path root = projectRoot.toAbsolutePath().normalize();
        Path file = touchedFile.toAbsolutePath().normalize();
        if (!file.startsWith(root) || file.getParent() == null) return List.of();
        List<Path> dirs = new ArrayList<>();
        for (Path dir = file.getParent(); dir != null && !dir.equals(root) && dir.startsWith(root); dir = dir.getParent()) {
            dirs.add(dir);
        }
        if (dirs.isEmpty()) return List.of();
        for (Path segment : root.relativize(dirs.get(0))) {
            if (SKIPPED_DIRS.contains(segment.toString())) return List.of();
        }
        Collections.reverse(dirs);
        List<Path> found = new ArrayList<>();
        for (Path dir : dirs) {
            Path memory = dir.resolve(FILE_NAME);
            if (Files.isRegularFile(memory, LinkOption.NOFOLLOW_LINKS)) found.add(memory);
        }
        return found;
    }

    /** 历史里已经注入过的规则文件（相对项目根的路径）。 */
    public static Set<String> loadedPaths(List<LlmClient.Message> history) {
        Set<String> paths = new LinkedHashSet<>();
        if (history == null) return paths;
        for (LlmClient.Message message : history) {
            if (!InternalUserMessages.isNestedMemory(message)) continue;
            for (String line : message.content().split("\\R")) {
                if (line.startsWith(SECTION_PREFIX)) paths.add(line.substring(SECTION_PREFIX.length()).trim());
            }
        }
        return paths;
    }

    /**
     * 要注入的消息；没有新的规则要注入时返回空串。已经在历史里的不重复注入，
     * 历史里已注入的子目录规则总量超过上限后不再加。
     */
    public static String message(Path projectRoot, List<Path> candidates, List<LlmClient.Message> history) {
        Path root = projectRoot.toAbsolutePath().normalize();
        Set<String> loaded = loadedPaths(history);
        int used = injectedChars(history);
        StringBuilder sections = new StringBuilder();
        for (Path memory : candidates) {
            String relative = root.relativize(memory.toAbsolutePath().normalize()).toString().replace('\\', '/');
            if (loaded.contains(relative)) continue;
            String content = read(root, memory);
            if (content.isEmpty()) continue;
            String section = SECTION_PREFIX + relative + "\n\n" + content + "\n\n";
            if (used + section.length() > MAX_TOTAL_CHARS) continue;
            used += section.length();
            loaded.add(relative);
            sections.append(section);
        }
        if (sections.length() == 0) return "";
        return MARKER + "\n你刚访问的文件适用下面这些项目规则（子目录 HAO.md 或 .haocli/rules/），处理它们时要遵守：\n\n"
                + sections.toString().stripTrailing();
    }

    /** 读规则文件并展开 @import（深度、循环、越界的限制和根 HAO.md 一样，导入必须在项目根之内）。 */
    static String read(Path root, Path memory) {
        try {
            String content = new ProjectMemoryLoader(null, root)
                    .readWithImports(memory, root, new java.util.HashSet<>(), 0).trim();
            if (memory.getParent() != null && memory.getParent().endsWith(ProjectRules.DIR)) {
                content = ProjectRules.stripFrontmatter(content).trim();
            }
            if (content.length() <= MAX_FILE_CHARS) return content;
            int cut = content.lastIndexOf('\n', MAX_FILE_CHARS);
            String shown = cut > 0 ? content.substring(0, cut) : content.substring(0, MAX_FILE_CHARS);
            return shown.stripTrailing() + "\n…（规则文件过长已截断，完整内容用 read_file 读取）";
        } catch (RuntimeException e) {
            return "";
        }
    }

    private static int injectedChars(List<LlmClient.Message> history) {
        if (history == null) return 0;
        return history.stream().filter(InternalUserMessages::isNestedMemory)
                .mapToInt(message -> message.content().length()).sum();
    }
}
