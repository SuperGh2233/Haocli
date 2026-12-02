package com.haocli.prompt;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ProjectRulesTest {
    @TempDir Path root;

    private void rule(String name, String content) throws IOException {
        Path file = root.resolve(".haocli/rules").resolve(name);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }

    @Test
    void parsesInlineAndDashListsAndQuotes() {
        assertEquals(List.of("src/test/**", "*.sql"), ProjectRules.parsePaths(
                "---\npaths: [\"src/test/**\", '*.sql']\n---\nbody"));
        assertEquals(List.of("a/**", "b.md"), ProjectRules.parsePaths(
                "---\ndescription: x\npaths:\n  - a/**\n  - b.md\nother: y\n---\nbody"));
        assertEquals(List.of(), ProjectRules.parsePaths("no frontmatter"));
        assertEquals(List.of(), ProjectRules.parsePaths("---\npaths: [a]\nbody never closed"));
    }

    @Test
    void stripsFrontmatterOnlyWhenWellFormed() {
        assertEquals("body", ProjectRules.stripFrontmatter("---\npaths: [a]\n---\nbody"));
        assertEquals("plain", ProjectRules.stripFrontmatter("plain"));
        assertEquals("---\nx", ProjectRules.stripFrontmatter("---\nx"));
    }

    @Test
    void globsMatchRelativeProjectPaths() {
        assertTrue(ProjectRules.matches("src/test/**", "src/test/java/AFoo.java"));
        assertTrue(ProjectRules.matches("*.sql", "db/migrate/1.sql"));
        assertTrue(ProjectRules.matches("*.sql", "1.sql"));
        assertTrue(ProjectRules.matches("**/*.md", "README.md"));
        assertFalse(ProjectRules.matches("src/test/**", "src/main/java/A.java"));
        assertFalse(ProjectRules.matches("[", "x"), "写错的 glob 当作不匹配");
    }

    @Test
    void matchingReturnsOnlyRulesForTheTouchedFile() throws IOException {
        rule("tests.md", "---\npaths: [src/test/**]\n---\nuse JUnit 5");
        rule("sql.md", "---\npaths:\n  - \"*.sql\"\n---\nno select *");
        rule("always.md", "applies to everything");
        List<Path> forTest = ProjectRules.matching(root, root.resolve("src/test/java/A.java"));
        assertEquals(List.of("always.md", "tests.md"), forTest.stream().map(p -> p.getFileName().toString()).toList());
        List<Path> forSql = ProjectRules.matching(root, root.resolve("db/x.sql"));
        assertEquals(List.of("always.md", "sql.md"), forSql.stream().map(p -> p.getFileName().toString()).toList());
        assertTrue(ProjectRules.matching(root, root.getParent().resolve("outside.sql")).isEmpty());
        assertEquals(3, ProjectRules.count(root));
    }

    @Test
    void ignoresOversizedFilesSymlinksAndNonMarkdown() throws IOException {
        rule("big.md", "x".repeat(ProjectRules.MAX_RULE_BYTES + 1));
        rule("notes.txt", "not a rule");
        Path target = root.resolve("outside.md");
        Files.writeString(target, "secret");
        try {
            Files.createSymbolicLink(root.resolve(".haocli/rules/link.md"), target);
        } catch (UnsupportedOperationException | IOException e) {
            // 平台不支持符号链接时跳过这一项
        }
        assertEquals(0, ProjectRules.count(root));
    }

    @Test
    void noRulesDirectoryMeansNoRules() {
        assertTrue(ProjectRules.matching(root, root.resolve("a.txt")).isEmpty());
    }

    @Test
    void warnsAboutDuplicateAndNearlyContradictoryRulesAcrossFiles() throws IOException {
        rule("a.md", "---\npaths: [src/**]\n---\n# 规范\n- 提交代码前必须运行 mvn test 回归\n- 接口超时时间是 30 秒\n- 只在 a 里出现的一条规则");
        rule("b.md", "- 提交代码前必须运行 mvn test 回归\n- 接口超时时间是 60 秒\n- 完全无关的另一件事情说明");
        List<String> warnings = ProjectRules.warnings(root);
        assertTrue(warnings.stream().anyMatch(w -> w.startsWith("重复：a.md 和 b.md") && w.contains("mvn test")), warnings.toString());
        assertTrue(warnings.stream().anyMatch(w -> w.startsWith("可能矛盾：") && w.contains("30 秒")), warnings.toString());
        assertEquals(2, warnings.size(), warnings.toString());
    }

    @Test
    void noWarningsForASingleFileOrUnrelatedRules() throws IOException {
        rule("a.md", "- 提交代码前必须运行 mvn test 回归\n- 提交代码前必须运行 mvn test 回归");
        assertTrue(ProjectRules.warnings(root).isEmpty(), "同一个文件内部不比较");
        rule("b.md", "- 变量命名使用驼峰风格并保持一致");
        assertTrue(ProjectRules.warnings(root).isEmpty());
    }
}
