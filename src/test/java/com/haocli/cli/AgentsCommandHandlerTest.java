package com.haocli.cli;

import com.haocli.tool.AgentDefinitions;
import com.haocli.tool.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentsCommandHandlerTest {
    @TempDir Path project;

    @Test
    void listsBuiltinTypesCustomTypesIgnoredFieldsAndProblems() throws Exception {
        Files.createDirectories(project.resolve(".haocli/agents"));
        Files.writeString(project.resolve(".haocli/agents/rv.md"),
                "---\ndescription: 审查\ntools: read_file, agent\n---\nx\n");
        Files.writeString(project.resolve(".haocli/agents/bad.md"), "没有 frontmatter");
        var registry = new ToolRegistry();
        registry.setAgentDefinitions(AgentDefinitions.load(null, project));

        String text = AgentsCommandHandler.list(registry);

        assertTrue(text.contains("explore") && text.contains("general"), text);
        assertTrue(text.contains("rv  审查（只读，可并行）"), text);
        assertTrue(text.contains("工具: read_file"), text);
        assertTrue(text.contains("已忽略") && text.contains("bad.md"), text);
    }

    @Test
    void parserRecognizesTheCommand() {
        assertEquals(CliCommandParser.CommandType.AGENTS_LIST, CliCommandParser.parse("/agents").type());
    }
}
