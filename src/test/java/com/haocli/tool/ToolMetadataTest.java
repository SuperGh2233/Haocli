package com.haocli.tool;

import com.haocli.llm.LlmClient.Tool;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.HashSet;
import java.util.Set;
import java.util.stream.Collectors;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 工具性质表和三份各自维护的工具名单要互相一致；新增内置工具忘了登记会在这里失败。 */
class ToolMetadataTest {
    @TempDir Path dir;

    private ToolRegistry registry() {
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(dir.toString());
        return registry;
    }

    @Test
    void everyBuiltinToolIsDescribed() {
        ToolRegistry registry = registry();
        Set<String> exposed = new HashSet<>();
        var previous = registry.bindSubAgentLauncher((d, p, explore) -> ToolOutput.text("ok"));
        try {
            registry.getToolDefinitions().stream().map(Tool::name).forEach(exposed::add);
        } finally {
            registry.bindSubAgentLauncher(previous);
        }
        exposed.add(ToolRegistry.CONTEXT_SNIP_TOOL);
        exposed.add(ToolRegistry.TOOL_SEARCH_TOOL);
        for (String name : exposed) {
            if (name.startsWith("mcp__")) continue;
            assertTrue(ToolMetadata.of(name).isPresent(), "内置工具 " + name + " 没在 ToolMetadata 里登记");
        }
        assertTrue(ToolMetadata.builtinNames().containsAll(Set.of("agent", "send_message", "stop_agent")));
    }

    @Test
    void readOnlyFlagMatchesTheParallelSafeList() {
        Set<String> readOnly = ToolMetadata.builtinNames().stream()
                .filter(name -> ToolMetadata.of(name).orElseThrow().readOnly()).collect(Collectors.toSet());
        assertEquals(ToolRegistry.readOnlyBuiltinTools(), readOnly);
    }

    @Test
    void coordinatorToolsAreReadOnlyPlusDelegation() {
        Set<String> expected = ToolMetadata.builtinNames().stream()
                .map(name -> ToolMetadata.of(name).orElseThrow())
                .filter(m -> m.readOnly() || m.effect() == ToolMetadata.Effect.DELEGATE)
                .map(ToolMetadata::name).collect(Collectors.toSet());
        assertEquals(expected, ToolRegistry.coordinatorTools());
    }

    @Test
    void mcpToolsGetTheConservativeDescription() {
        ToolMetadata mcp = ToolMetadata.of("mcp__github__create_issue").orElseThrow();
        assertFalse(mcp.readOnly());
        assertEquals(ToolMetadata.Recoverability.NON_REPRODUCIBLE, mcp.recoverability());
        assertTrue(ToolMetadata.of("no_such_tool").isEmpty());
    }
}
