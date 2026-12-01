package com.haocli.tool;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentDefinitionsTest {
    @TempDir Path home;
    @TempDir Path project;

    private void write(Path root, String file, String text) throws IOException {
        Path dir = root.resolve(".haocli/agents");
        Files.createDirectories(dir);
        Files.writeString(dir.resolve(file), text);
    }

    @Test
    void parsesFrontmatterBodyAndStripsTrailingComments() throws IOException {
        write(project, "reviewer.md", """
                ---
                name: reviewer
                description: "审查改动"
                tools: read_file, grep_code   # 白名单
                max-turns: 12
                ---
                角色正文
                """);
        var defs = AgentDefinitions.load(home, project);

        var def = defs.get("reviewer");
        assertEquals("审查改动", def.description());
        assertEquals(Set.of("read_file", "grep_code"), def.tools());
        assertEquals(12, def.maxTurns());
        assertEquals("角色正文", def.prompt());
        assertTrue(def.readOnly());
        assertTrue(defs.problems().isEmpty(), defs.problems().toString());
    }

    @Test
    void toolsDefaultToTheReadOnlyBuiltinSetAndAgentToolIsIgnored() throws IOException {
        write(project, "a.md", "---\ndescription: 默认\n---\nx\n");
        write(project, "b.md", "---\ndescription: 带 agent\ntools: read_file, agent\n---\nx\n");
        var defs = AgentDefinitions.load(null, project);

        assertEquals(ToolRegistry.readOnlyBuiltinTools(), defs.get("a").tools());
        assertEquals(Set.of("read_file"), defs.get("b").tools());
        assertEquals(1, defs.get("b").ignored().size());
        assertFalse(defs.get("b").tools().contains(ToolRegistry.SUB_AGENT_TOOL));
    }

    @Test
    void typeWithAnyNonReadOnlyToolIsNotReadOnly() throws IOException {
        write(project, "w.md", "---\ndescription: 可写\ntools: read_file, write_file\n---\nx\n");
        write(project, "m.md", "---\ndescription: mcp\ntools: mcp__s__t\n---\nx\n");
        var defs = AgentDefinitions.load(null, project);

        assertFalse(defs.get("w").readOnly());
        assertFalse(defs.get("m").readOnly());
    }

    @Test
    void projectOverridesUserWithTheSameName() throws IOException {
        write(home, "x.md", "---\ndescription: 用户级\n---\nu\n");
        write(project, "x.md", "---\ndescription: 项目级\n---\np\n");
        write(home, "only-user.md", "---\ndescription: 仅用户\n---\nu\n");
        var defs = AgentDefinitions.load(home, project);

        assertEquals("项目级", defs.get("x").description());
        assertEquals("仅用户", defs.get("only-user").description());
        assertEquals(2, defs.all().size());
    }

    @Test
    void badFilesAreSkippedWithAReason() throws IOException {
        write(project, "noheader.md", "没有 frontmatter\n");
        write(project, "nodesc.md", "---\nname: nodesc\n---\nx\n");
        write(project, "explore.md", "---\ndescription: 抢名\n---\nx\n");
        write(project, "agent.md", "---\ndescription: 抢名\n---\nx\n");
        write(project, "Bad Name.md", "---\ndescription: 名字不合法\n---\nx\n");
        write(project, "ok.md", "---\ndescription: 正常\n---\nx\n");
        var defs = AgentDefinitions.load(null, project);

        assertEquals(1, defs.all().size());
        assertEquals(5, defs.problems().size(), defs.problems().toString());
        assertNull(defs.get("explore"));
        assertNull(defs.get("general"));
    }

    @Test
    void symlinkedFilesAndOversizedFilesAreNotRead() throws IOException {
        Path real = home.resolve("real.md");
        Files.writeString(real, "---\ndescription: 外部\n---\nx\n");
        Files.createDirectories(project.resolve(".haocli/agents"));
        try {
            Files.createSymbolicLink(project.resolve(".haocli/agents/link.md"), real);
        } catch (UnsupportedOperationException | IOException e) {
            return;
        }
        write(project, "big.md", "---\ndescription: 大\n---\n" + "x".repeat(AgentDefinitions.MAX_FILE_BYTES));
        var defs = AgentDefinitions.load(null, project);

        assertTrue(defs.isEmpty());
        assertEquals(2, defs.problems().size(), defs.problems().toString());
    }

    @Test
    void longPromptIsTruncated() throws IOException {
        write(project, "long.md", "---\ndescription: 长\n---\n" + "字".repeat(AgentDefinitions.MAX_PROMPT_CHARS + 50));
        var def = AgentDefinitions.load(null, project).get("long");

        assertEquals(AgentDefinitions.MAX_PROMPT_CHARS, def.prompt().length());
        assertEquals(1, def.ignored().size());
    }

    @Test
    void indexListsNamesAndDescriptionsOnlyAndIsCapped() throws IOException {
        write(project, "ro.md", "---\ndescription: 只读的\ntools: read_file\n---\nSECRET_BODY\n");
        var defs = AgentDefinitions.load(null, project);
        assertTrue(defs.index().contains("ro（只读的，只读）"));
        assertFalse(defs.index().contains("SECRET_BODY"), "正文不进索引");
        assertEquals("", AgentDefinitions.empty().index());

        for (int i = 0; i < 20; i++) {
            write(project, "t" + i + ".md", "---\ndescription: " + "说明".repeat(30) + "\n---\nx\n");
        }
        String index = AgentDefinitions.load(null, project).index();
        assertTrue(index.length() <= AgentDefinitions.MAX_INDEX_CHARS + 60, "长度 " + index.length());
        assertTrue(index.contains("用 /agents 查看"));
    }

    @Test
    void definitionCountIsCapped() throws IOException {
        for (int i = 0; i < AgentDefinitions.MAX_DEFINITIONS + 3; i++) {
            write(project, String.format("t%02d.md", i), "---\ndescription: d\n---\nx\n");
        }
        var defs = AgentDefinitions.load(null, project);

        assertEquals(AgentDefinitions.MAX_DEFINITIONS, defs.all().size());
        assertEquals(3, defs.problems().size());
    }
}
