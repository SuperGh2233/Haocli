package com.haocli.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.haocli.llm.LlmClient;
import com.haocli.prompt.NestedProjectMemory;
import com.haocli.prompt.ProjectRules;
import com.haocli.tool.ToolRegistry;
import com.haocli.tool.ToolRegistry.ToolExecutionResult;

import java.nio.file.InvalidPathException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

/**
 * 模型读写某个子目录里的文件之后，把这个目录（以及它和项目根之间各层）的 HAO.md 注入一次。
 * 注入的是内部 user 消息，紧跟在本批工具结果之后，和 {@link SkillInjectionHook} 同一个位置。
 */
final class NestedMemoryHook implements TurnHook {
    private static final Set<String> FILE_TOOLS = Set.of("read_file", "edit_file", "write_file");
    private static final ObjectMapper JSON = new ObjectMapper();

    private final ToolRegistry registry;

    NestedMemoryHook(ToolRegistry registry) {
        this.registry = registry;
    }

    @Override
    public void afterToolResults(List<ToolExecutionResult> results, Context context) {
        Path root = Path.of(registry.getProjectPath()).toAbsolutePath().normalize();
        List<Path> candidates = new ArrayList<>();
        for (ToolExecutionResult result : results) {
            if (!result.successful() || !FILE_TOOLS.contains(result.name())) continue;
            Path touched = touchedFile(root, result.argumentsJson());
            if (touched == null) continue;
            List<Path> found = new ArrayList<>(NestedProjectMemory.candidates(root, touched));
            found.addAll(ProjectRules.matching(root, touched));
            for (Path memory : found) {
                if (!candidates.contains(memory)) candidates.add(memory);
            }
        }
        if (candidates.isEmpty()) return;
        String message = NestedProjectMemory.message(root, candidates, context.conversation().messages());
        if (!message.isEmpty()) {
            context.conversation().append(LlmClient.Message.user(message), "nested_memory");
        }
    }

    private static Path touchedFile(Path root, String argumentsJson) {
        try {
            JsonNode path = argumentsJson == null ? null : JSON.readTree(argumentsJson).get("path");
            if (path == null || !path.isTextual() || path.asText().isBlank()) return null;
            Path file = Path.of(path.asText().trim());
            return file.isAbsolute() ? file : root.resolve(file);
        } catch (java.io.IOException | InvalidPathException e) {
            return null;
        }
    }
}
