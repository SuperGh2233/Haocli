package com.haocli.headless;

import com.fasterxml.jackson.databind.node.JsonNodeFactory;
import com.haocli.tool.ToolOutput;
import com.haocli.tool.ToolRegistry;
import com.haocli.tool.TurnToolPolicy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.util.List;
import java.util.function.BooleanSupplier;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** sandbox 权限模式：只在容器里能启用；启用后允许写文件和任意命令，其余模式不变。 */
class HeadlessSandboxModeTest {

    private final BooleanSupplier original = HeadlessOptions.containerCheck;

    @AfterEach
    void restore() {
        HeadlessOptions.containerCheck = original;
    }

    @Test
    void sandboxModeIsRefusedOutsideAContainer() {
        HeadlessOptions.containerCheck = () -> false;

        IllegalArgumentException error = assertThrows(IllegalArgumentException.class,
                () -> HeadlessOptions.parse(new String[]{"-p", "task", "--permission-mode", "sandbox"}));
        assertTrue(error.getMessage().contains(HeadlessOptions.ALLOW_SANDBOX_ENV), error.getMessage());
        assertThrows(IllegalArgumentException.class,
                () -> UnattendedPermissions.fromArgs(new String[]{"--permission-mode", "sandbox"}));
    }

    @Test
    void sandboxModeInsideAContainerAllowsAnyCommandAndEdits() {
        HeadlessOptions.containerCheck = () -> true;

        HeadlessOptions options = HeadlessOptions.parse(new String[]{"-p", "task", "--permission-mode", "sandbox"});
        assertEquals(HeadlessOptions.PermissionMode.SANDBOX, options.permissionMode());

        HeadlessToolRegistry registry = new HeadlessToolRegistry(HeadlessOptions.PermissionMode.SANDBOX, List.of());
        assertNull(registry.denialReason("execute_command", "{\"command\":\"apt-get install -y jq && make test\"}"));
        assertNull(registry.denialReason("write_file", "{}"));
        assertTrue(registry.getToolDefinitions().stream().anyMatch(t -> t.name().equals("execute_command")));
        assertNotNull(registry.denialReason("save_memory", "{}"), "tools outside the lists stay denied");
    }

    /** 能跑哪些命令，用户启动时已经定好；命令里的网址不再另外拦，抓网页和“不要联网”照旧。 */
    @Test
    void commandsDecidedAtLaunchMayNameAnyUrl(@TempDir Path project) {
        String listed = "echo https://unknown.example/a";
        String unlisted = "echo https://unknown.example/b";
        HeadlessToolRegistry edit = new HeadlessToolRegistry(HeadlessOptions.PermissionMode.EDIT, List.of(listed));
        edit.setProjectPath(project.toString());
        assertTrue(run(edit, "看看接口", "execute_command", "command", listed).successful());
        assertEquals(ToolOutput.FailureCode.DENY_UNATTENDED,
                run(edit, "看看接口", "execute_command", "command", unlisted).failureCode(), "没列出的由白名单拒绝");

        HeadlessToolRegistry sandbox = new HeadlessToolRegistry(HeadlessOptions.PermissionMode.SANDBOX, List.of());
        sandbox.setProjectPath(project.toString());
        assertTrue(run(sandbox, "看看接口", "execute_command", "command", unlisted).successful());

        for (HeadlessToolRegistry registry : List.of(edit, sandbox)) {
            assertTrue(run(registry, "不要联网，看看接口", "execute_command", "command", listed)
                    .result().contains("[WEB_FORBIDDEN]"));
            assertTrue(run(registry, "看看接口", "web_fetch", "url", "https://unknown.example/a")
                    .result().contains("[UNGROUNDED_URL]"));
        }
    }

    private static ToolRegistry.ToolExecutionResult run(HeadlessToolRegistry registry, String userInput,
                                                        String tool, String argument, String value) {
        TurnToolPolicy policy = TurnToolPolicy.fromUserInput(userInput);
        return policy.execute(registry, List.of(new ToolRegistry.ToolInvocation("call", tool,
                JsonNodeFactory.instance.objectNode().put(argument, value).toString())),
                policy.expose(registry.getToolDefinitions())).get(0);
    }

    @Test
    void otherModesAreUnchanged() {
        HeadlessToolRegistry readOnly = new HeadlessToolRegistry(HeadlessOptions.PermissionMode.READ_ONLY, List.of());
        assertNotNull(readOnly.denialReason("execute_command", "{\"command\":\"ls\"}"));
        assertNotNull(readOnly.denialReason("write_file", "{}"));
        assertTrue(readOnly.getToolDefinitions().stream().noneMatch(t -> t.name().equals("execute_command")));

        HeadlessToolRegistry edit = new HeadlessToolRegistry(HeadlessOptions.PermissionMode.EDIT, List.of("mvn -q compile"));
        assertNull(edit.denialReason("write_file", "{}"));
        assertNull(edit.denialReason("execute_command", "{\"command\":\"mvn -q compile\"}"));
        assertNotNull(edit.denialReason("execute_command", "{\"command\":\"rm -rf build\"}"));
    }
}
