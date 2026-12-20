package com.haocli.headless;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.haocli.tool.ToolOutput;
import com.haocli.tool.ToolRegistry;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;
import java.util.function.Supplier;

/** Long-session experiment: read the project, edit only the current task's file. */
public final class ChainRegistry {
    private ChainRegistry() {}

    public static ToolRegistry create(Path project, Supplier<String> allowed, boolean snip) {
        var tools = new HeadlessToolRegistry(HeadlessOptions.PermissionMode.EDIT, List.of());
        tools.setProjectPath(project.toString());
        tools.addGate(new ToolRegistry.ToolGate() {
            private final ObjectMapper json = new ObjectMapper();
            public boolean exposes(String tool) {
                return Set.of("read_file", "list_dir", "glob_files", "grep_code", "edit_file").contains(tool)
                        || (snip && ToolRegistry.CONTEXT_SNIP_TOOL.equals(tool));
            }
            public ToolOutput check(String tool, String args) {
                if (exposes(tool)) {
                    if (!"edit_file".equals(tool)) return null;
                    try {
                        String file = json.readTree(args).path("path").asText();
                        if (project.resolve(file).normalize().equals(project.resolve(allowed.get()))) return null;
                    } catch (java.io.IOException | IllegalArgumentException ignored) {
                        // Refuse an invalid target.
                    }
                }
                return ToolOutput.denied(ToolOutput.FailureCode.DENY_UNATTENDED, "仅可读取项目、编辑当前题目指定的文件");
            }
        });
        return tools;
    }
}
