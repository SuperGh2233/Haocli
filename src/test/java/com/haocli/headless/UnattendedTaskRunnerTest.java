package com.haocli.headless;

import com.haocli.agent.Agent;
import com.haocli.agent.event.AgentEvent;
import com.haocli.llm.LlmClient.Message;
import com.haocli.runtime.task.TaskExecution;
import com.haocli.testing.ScriptedLlmClient;
import com.haocli.tool.ToolRegistry;
import com.haocli.tool.ToolStatus;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

import static com.haocli.testing.ScriptedLlmClient.answer;
import static com.haocli.testing.ScriptedLlmClient.call;
import static com.haocli.testing.ScriptedLlmClient.toolCalls;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** Runtime API / 后台任务执行器：白名单生效，流式回答也能拿到。 */
@Timeout(20)
class UnattendedTaskRunnerTest {

    private static UnattendedTaskRunner runner(ScriptedLlmClient llm, Path projectDir, UnattendedPermissions permissions) {
        return new UnattendedTaskRunner(() -> llm, projectDir, permissions, null);
    }

    @Test
    void streamedAnswerIsReturnedToTheCaller(@TempDir Path projectDir) {
        ScriptedLlmClient llm = ScriptedLlmClient.of(answer("42")).streamingContent();

        assertEquals("42", runner(llm, projectDir, UnattendedPermissions.READ_ONLY).run("答案是多少"));
    }

    @Test
    void oldBareAgentPathReturnedEmptyForStreamedAnswers(@TempDir Path projectDir) {
        // 记录修复前的问题：原 Main.runHeadlessTask 直接返回 agent.run()，流式输出时是空串。
        ScriptedLlmClient llm = ScriptedLlmClient.of(answer("42")).streamingContent();
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(projectDir.toString());

        assertEquals("", new Agent(llm, registry).run("答案是多少"));
    }

    @Test
    void defaultPermissionsRefuseCommandsAndWrites(@TempDir Path projectDir) {
        ScriptedLlmClient llm = ScriptedLlmClient.of(
                toolCalls(call("call_cmd", "execute_command", "{\"command\":\"touch pwned.txt\"}")),
                toolCalls(call("call_w", "write_file", "{\"path\":\"x.txt\",\"content\":\"x\"}")),
                answer("都没成功"));

        String result = runner(llm, projectDir, UnattendedPermissions.READ_ONLY).run("执行命令并写文件");

        assertEquals("都没成功", result);
        assertFalse(Files.exists(projectDir.resolve("pwned.txt")), "默认不能执行命令");
        assertFalse(Files.exists(projectDir.resolve("x.txt")), "默认不能写文件");
        assertTrue(llm.toolRequests().get(0).stream().noneMatch(tool -> "execute_command".equals(tool.name())));
    }

    @Test
    void editModeCanWriteFiles(@TempDir Path projectDir) throws Exception {
        ScriptedLlmClient llm = ScriptedLlmClient.of(
                toolCalls(call("call_w", "write_file", "{\"path\":\"x.txt\",\"content\":\"hello\"}")),
                answer("写好了"));

        runner(llm, projectDir, new UnattendedPermissions(HeadlessOptions.PermissionMode.EDIT, List.of()))
                .run("写 x.txt");

        assertEquals("hello", Files.readString(projectDir.resolve("x.txt")));
    }

    @Test
    void permissionsAreParsedFromServeArguments() {
        UnattendedPermissions parsed = UnattendedPermissions.fromArgs(new String[]{
                "serve", "--http", "--port", "9000", "--permission-mode", "edit",
                "--allow-command", "git status", "--allow-command", " mvn -q test "});

        assertEquals(HeadlessOptions.PermissionMode.EDIT, parsed.mode());
        assertEquals(List.of("git status", "mvn -q test"), parsed.allowedCommands());
        assertEquals(UnattendedPermissions.READ_ONLY,
                UnattendedPermissions.fromArgs(new String[]{"serve", "--http"}), "不给参数时默认只读、不执行命令");
        assertThrows(IllegalArgumentException.class,
                () -> UnattendedPermissions.fromArgs(new String[]{"serve", "--http", "--permission-mode", "all"}));
        assertThrows(IllegalArgumentException.class,
                () -> UnattendedPermissions.fromArgs(new String[]{"serve", "--allow-command"}));
    }

    @Test
    void taskModeComesFromConfigValue() {
        assertEquals(UnattendedPermissions.READ_ONLY, UnattendedPermissions.fromModeValue(null));
        assertEquals(UnattendedPermissions.READ_ONLY, UnattendedPermissions.fromModeValue("read-only"));
        assertEquals(HeadlessOptions.PermissionMode.EDIT, UnattendedPermissions.fromModeValue(" edit ").mode());
        assertThrows(IllegalArgumentException.class, () -> UnattendedPermissions.fromModeValue("yolo"));
    }

    @Test
    void onlyAnEntirelyReadOnlyTaskCanRequeueFromAToolTimeout() {
        for (boolean readOnly : List.of(true, false)) {
            var mode = readOnly ? HeadlessOptions.PermissionMode.READ_ONLY : HeadlessOptions.PermissionMode.EDIT;
            var registry = new HeadlessToolRegistry(mode, List.of());
            var agent = new Agent(ScriptedLlmClient.of(), registry);
            var history = List.of(Message.user("列出文件"));
            agent.resumeConversation("original", history);
            var execution = new TaskExecution() {
                Checkpoint saved = new Checkpoint(Phase.READY, history, Set.of(), 1, 0, null);
                List<Event> log = List.of();
                @Override public Checkpoint checkpoint() { return saved; }
                @Override public void save(Checkpoint checkpoint, List<Event> events) {
                    saved = checkpoint;
                    log = events;
                }
            };
            var attempt = new UnattendedTaskRunner.Attempt(execution, execution.checkpoint(), agent, registry, readOnly);
            attempt.checkpoint(Agent.CheckpointPoint.BEFORE_TOOLS);
            attempt.observe(new AgentEvent.ToolCallFinished("call-1", "list_dir", false, "", ToolStatus.TIMEOUT));
            if (readOnly) {
                assertThrows(TaskExecution.Failure.class, () -> attempt.checkpoint(Agent.CheckpointPoint.AFTER_TOOLS));
            } else {
                attempt.checkpoint(Agent.CheckpointPoint.AFTER_TOOLS);
            }
            assertEquals(history, execution.checkpoint().messages());
            assertEquals(TaskExecution.Phase.READY, execution.checkpoint().phase());
            assertTrue(execution.log.stream().anyMatch(e -> e.kind() == TaskExecution.Kind.TOOL && "timeout".equals(e.state())));
        }
    }
}
