package com.haocli.prompt;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileSystems;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.PathMatcher;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Stream;

/**
 * 路径规则：项目里 {@code .haocli/rules/*.md}，开头可以用 frontmatter 写 {@code paths} 限定适用的文件，
 * 比如只在改测试文件时才需要的约定。模型读写的文件匹配到某条规则时，规则作为一条内部消息注入一次
 * （和子目录 HAO.md 同一套机制，见 {@link NestedProjectMemory}）；没写 {@code paths} 的规则对任何文件都适用，
 * 第一次读写文件时注入。
 *
 * <p>规则和根 HAO.md 一样来自项目仓库，信任程度相同。符号链接、超过 {@value #MAX_RULE_BYTES} 字节的文件、
 * 第 {@value #MAX_RULES} 个之后的文件都会被忽略。</p>
 */
public final class ProjectRules {
    public static final String DIR = ".haocli/rules";
    static final int MAX_RULES = 30;
    static final int MAX_WARNINGS = 5;
    static final int MAX_RULE_BYTES = 64 * 1024;

    private ProjectRules() {
    }

    record Rule(Path file, List<String> patterns) {
    }

    /** touched 匹配到的规则文件，按文件名排序。touched 在项目根之外时没有规则。 */
    public static List<Path> matching(Path projectRoot, Path touched) {
        Path root = projectRoot.toAbsolutePath().normalize();
        Path file = touched.toAbsolutePath().normalize();
        if (!file.startsWith(root)) return List.of();
        String relative = root.relativize(file).toString().replace('\\', '/');
        List<Path> matched = new ArrayList<>();
        for (Rule rule : load(root)) {
            if (rule.patterns().isEmpty() || rule.patterns().stream().anyMatch(p -> matches(p, relative))) {
                matched.add(rule.file());
            }
        }
        return matched;
    }

    /**
     * 规则文件之间的重复和可能矛盾，只提示不拦截：不同文件里意思相同的条目算重复，相近但不一致
     * （比如只差一个数字）的条目算可能矛盾。同一个文件内部不比较；最多返回 {@value #MAX_WARNINGS} 条。
     */
    public static List<String> warnings(Path projectRoot) {
        List<Rule> rules = load(projectRoot.toAbsolutePath().normalize());
        List<String> out = new ArrayList<>();
        for (int i = 0; i < rules.size(); i++) {
            for (int j = i + 1; j < rules.size(); j++) {
                Rule left = rules.get(i);
                Rule right = rules.get(j);
                List<String> a = items(left.file());
                List<String> b = items(right.file());
                for (String x : a) {
                    for (String y : b) {
                        var kind = com.haocli.memory.TextRelation.compare(x, y);
                        if (kind == com.haocli.memory.TextRelation.Kind.NONE) continue;
                        String names = left.file().getFileName() + " 和 " + right.file().getFileName();
                        out.add((kind == com.haocli.memory.TextRelation.Kind.SAME ? "重复：" : "可能矛盾：")
                                + names + " —「" + shorten(x) + "」/「" + shorten(y) + "」");
                        if (out.size() >= MAX_WARNINGS) return out;
                    }
                }
            }
        }
        return out;
    }

    private static List<String> items(Path file) {
        try {
            String body = stripFrontmatter(Files.readString(file, StandardCharsets.UTF_8));
            List<String> items = new ArrayList<>();
            for (String line : body.split("\\R")) {
                String text = line.strip().replaceFirst("^([-*+]|\\d+[.)])\\s+", "");
                if (text.length() >= 8 && !text.startsWith("#") && items.size() < 200) items.add(text);
            }
            return items;
        } catch (IOException | RuntimeException e) {
            return List.of();
        }
    }

    private static String shorten(String text) {
        return text.length() <= 40 ? text : text.substring(0, 40) + "…";
    }

    /** 项目里有效的规则文件数量（给 /context 显示）。 */
    public static int count(Path projectRoot) {
        return load(projectRoot.toAbsolutePath().normalize()).size();
    }

    /** 去掉开头的 frontmatter（--- 到 --- 之间）；没有 frontmatter 时原样返回。 */
    public static String stripFrontmatter(String content) {
        int end = frontmatterEnd(content);
        return end < 0 ? content : content.substring(end).stripLeading();
    }

    static List<String> parsePaths(String content) {
        int end = frontmatterEnd(content);
        if (end < 0) return List.of();
        List<String> patterns = new ArrayList<>();
        boolean inList = false;
        for (String line : content.substring(0, end).split("\\R")) {
            String text = line.strip();
            if (text.startsWith("paths:")) {
                inList = true;
                String value = text.substring("paths:".length()).strip();
                if (value.startsWith("[") && value.endsWith("]")) value = value.substring(1, value.length() - 1);
                for (String item : value.split(",")) add(patterns, item);
                continue;
            }
            if (inList && text.startsWith("- ")) {
                add(patterns, text.substring(2));
            } else if (!text.isEmpty() && !text.equals("---")) {
                inList = false;
            }
        }
        return patterns;
    }

    private static void add(List<String> patterns, String raw) {
        String value = raw.strip();
        if (value.length() >= 2 && (value.startsWith("\"") && value.endsWith("\"")
                || value.startsWith("'") && value.endsWith("'"))) {
            value = value.substring(1, value.length() - 1).strip();
        }
        if (!value.isEmpty() && value.length() <= 200 && patterns.size() < 20) patterns.add(value);
    }

    /** frontmatter 结束后正文的起点；没有合法 frontmatter 返回 -1。 */
    private static int frontmatterEnd(String content) {
        if (content == null || !content.startsWith("---")) return -1;
        int firstLineEnd = content.indexOf('\n');
        if (firstLineEnd < 0 || !content.substring(0, firstLineEnd).strip().equals("---")) return -1;
        int offset = firstLineEnd + 1;
        while (offset < content.length()) {
            int next = content.indexOf('\n', offset);
            int lineEnd = next < 0 ? content.length() : next;
            if (content.substring(offset, lineEnd).strip().equals("---")) {
                return next < 0 ? content.length() : next + 1;
            }
            if (next < 0) break;
            offset = next + 1;
        }
        return -1;
    }

    static boolean matches(String pattern, String relativePath) {
        String glob = pattern.startsWith("/") ? pattern.substring(1) : pattern;
        if (!glob.contains("/")) glob = "**/" + glob;
        List<String> candidates = new ArrayList<>(List.of(glob));
        if (glob.startsWith("**/")) candidates.add(glob.substring(3));
        for (String candidate : candidates) {
            try {
                PathMatcher matcher = FileSystems.getDefault().getPathMatcher("glob:" + candidate);
                if (matcher.matches(Path.of(relativePath))) return true;
            } catch (RuntimeException e) {
                // 写错的 glob 当作不匹配
            }
        }
        return false;
    }

    private static List<Rule> load(Path root) {
        Path dir = root.resolve(DIR);
        if (!Files.isDirectory(dir, LinkOption.NOFOLLOW_LINKS)) return List.of();
        List<Path> files;
        try (Stream<Path> stream = Files.list(dir)) {
            files = stream.filter(p -> p.getFileName().toString().endsWith(".md"))
                    .filter(p -> Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS))
                    .sorted().limit(MAX_RULES).toList();
        } catch (IOException e) {
            return List.of();
        }
        List<Rule> rules = new ArrayList<>();
        for (Path file : files) {
            try {
                if (Files.size(file) > MAX_RULE_BYTES) continue;
                rules.add(new Rule(file, parsePaths(Files.readString(file, StandardCharsets.UTF_8))));
            } catch (IOException | RuntimeException e) {
                // 读不了的规则文件跳过
            }
        }
        return rules;
    }
}
