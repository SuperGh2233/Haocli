package com.haocli.runtime.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.haocli.agent.event.AgentEvent;
import com.haocli.agent.event.AgentEventListener;
import com.haocli.headless.HeadlessOptions;
import com.haocli.headless.UnattendedPermissions;
import com.haocli.headless.UnattendedTaskRunner;
import com.haocli.runtime.task.DurableTask;
import com.haocli.runtime.task.TaskExecution;
import com.haocli.runtime.task.TaskRunner;
import com.haocli.testing.ScriptedLlmClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.List;
import java.util.concurrent.TimeUnit;

import static com.haocli.runtime.task.TaskExecution.Phase;
import static com.haocli.testing.ScriptedLlmClient.*;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(25)
class RuntimeTurnRecoveryTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String KEY = "stable-key";
    private static final String INPUT = "写入 x.txt 后告诉我结果";
    private static final String WRITE = "{\"path\":\"x.txt\",\"content\":\"first write\"}";
    private static final UnattendedPermissions EDIT =
            new UnattendedPermissions(HeadlessOptions.PermissionMode.EDIT, List.of());

    @TempDir Path temp;

    @Test
    void restartingTheSameScopeResumesTheTurnAndSkipsTheCompletedWrite() throws Exception {
        String thread = crash("ready");
        Path output = temp.resolve("x.txt");
        assertEquals("first write", Files.readString(output));
        Files.writeString(output, "user edit");

        var otherModel = ScriptedLlmClient.of(answer("unexpected"));
        var script = ScriptedLlmClient.of(toolCalls(call("retry", "write_file",
                "{\"content\":\"first write\",\"path\":\"./x.txt\"}")), answer("finished"));
        try (var store = open()) {
            var readonly = new UnattendedTaskRunner(() -> otherModel, temp, UnattendedPermissions.READ_ONLY, null);
            var otherScope = new RuntimeTurns(store, readonly, Runnable::run);
            otherScope.resumeInterrupted();
            var original = otherScope.submit(thread, INPUT, KEY);
            assertEquals("running", original.status());
            assertTrue(otherModel.requests().isEmpty());

            var turns = new RuntimeTurns(store, runner(temp, script), Runnable::run);
            turns.resumeInterrupted();
            turns.resumeInterrupted();
            var completed = turns.submit(thread, INPUT, KEY);
            assertEquals(original.id(), completed.id());
            assertEquals("completed", completed.status());
            assertEquals(2, script.requests().size());
            assertTrue(script.request(1).stream().anyMatch(m -> "original".equals(m.toolCallId())));
            assertEquals(1, script.request(1).stream().filter(m -> INPUT.equals(m.content())).count());
            assertEquals("user edit", Files.readString(output));
            assertEquals(1, events(store, thread, "turn.started").size());
            assertEquals(1, events(store, thread, "turn.completed").size());
            String resumed = events(store, thread, "turn.resumed").get(0).data();
            assertEquals(original.id(), JSON.readTree(resumed).path("turn_id").asText());
            assertEquals(2, JSON.readTree(resumed).path("attempt").asInt());
            assertTrue(events(store, thread, "agent.tool_call_finished").stream()
                    .anyMatch(event -> event.data().contains("TOOL_ALREADY_COMPLETED")
                            || event.data().contains("tool_already_completed")));
        }
    }

    @Test
    void aProcessExitAfterWritingButBeforeSavingResultsNeedsReview() throws Exception {
        String thread = crash("pending");
        assertEquals("first write", Files.readString(temp.resolve("x.txt")));
        var model = ScriptedLlmClient.of(answer("unexpected"));
        try (var store = open()) {
            var turns = new RuntimeTurns(store, runner(temp, model), Runnable::run);
            turns.resumeInterrupted();
            assertEquals("failed", turns.submit(thread, INPUT, KEY).status());
            assertTrue(model.requests().isEmpty());
            assertTrue(events(store, thread, "turn.resumed").isEmpty());
            assertEquals("process_interrupted",
                    JSON.readTree(events(store, thread, "turn.failed").get(0).data()).path("reason").asText());
        }
    }

    @Test
    void alreadyRecordedAgentAnswerIsReusedBeforeAnyModelRequest() throws Exception {
        String thread = crash("finished");
        var model = ScriptedLlmClient.of(answer("unexpected"));
        try (var store = open()) {
            var turns = new RuntimeTurns(store, runner(temp, model), Runnable::run);
            turns.resumeInterrupted();
            turns.resumeInterrupted();
            assertEquals("completed", turns.submit(thread, INPUT, KEY).status());
            assertTrue(model.requests().isEmpty());
            assertTrue(events(store, thread, "turn.resumed").isEmpty());
            assertEquals(1, events(store, thread, "turn.completed").size());
            assertEquals("finished",
                    JSON.readTree(events(store, thread, "message.delta").get(0).data()).path("content").asText());
        }
    }

    @Test
    void aCheckpointWriteFailurePreventsTheToolAndRecordsFailure() throws Exception {
        var model = ScriptedLlmClient.of(toolCalls(call("original", "write_file", WRITE)));
        try (var store = open()) {
            String thread = store.createThread();
            sql("""
                    CREATE TRIGGER fail_checkpoint BEFORE UPDATE OF checkpoint ON runtime_turn_checkpoints
                    WHEN json_extract(NEW.checkpoint, '$.phase') = 'TOOLS_PENDING'
                    BEGIN SELECT RAISE(ABORT, 'simulated checkpoint failure'); END
                    """);
            var turns = new RuntimeTurns(store, runner(temp, model), Runnable::run);
            turns.submit(thread, INPUT, KEY);
            assertEquals("failed", turns.submit(thread, INPUT, KEY).status());
            assertFalse(Files.exists(temp.resolve("x.txt")));
            assertTrue(events(store, thread, "turn.failed").get(0).data().contains("无法保存 Runtime API 检查点"));
        }
    }

    @Test
    void aLiveOwnerKeepsItsClaimAndAnAbandonedTurnStopsAtTheAttemptLimit() throws Exception {
        var model = ScriptedLlmClient.of(answer("unexpected"));
        var runner = runner(temp, model);
        try (var first = open(); var second = open()) {
            String thread = first.createThread();
            first.acceptTurn(thread, INPUT, KEY, runner.recoveryScope());
            var turns = new RuntimeTurns(second, runner, Runnable::run);
            turns.resumeInterrupted();
            assertEquals("running", turns.submit(thread, INPUT, KEY).status());
            assertTrue(model.requests().isEmpty());

            sql("UPDATE runtime_turns SET owner_pid = 0");
            sql("UPDATE runtime_turn_checkpoints SET attempt = " + TaskExecution.MAX_ATTEMPTS);
            turns.resumeInterrupted();
            assertEquals("failed", turns.submit(thread, INPUT, KEY).status());
            assertTrue(model.requests().isEmpty());
            assertEquals("recovery_limit",
                    JSON.readTree(events(second, thread, "turn.failed").get(0).data()).path("reason").asText());
        }
    }

    private String crash(String phase) throws Exception {
        Path log = temp.resolve("child.log");
        var child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Dhaocli.audit.dir=" + temp.resolve("audit"), "-cp", System.getProperty("java.class.path"),
                CrashFixture.class.getName(), temp.toString(), phase)
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(child.waitFor(12, TimeUnit.SECONDS), "child did not exit");
            assertEquals(35, child.exitValue(), Files.readString(log));
        } finally {
            if (child.isAlive()) child.destroyForcibly();
        }
        return Files.readString(temp.resolve("thread"));
    }

    private RuntimeThreadStore open() throws Exception {
        return new RuntimeThreadStore(temp.resolve("runtime.db"));
    }

    private void sql(String sql) throws Exception {
        try (var connection = DriverManager.getConnection("jdbc:sqlite:" + temp.resolve("runtime.db"));
             var statement = connection.createStatement()) {
            statement.execute(sql);
        }
    }

    private static UnattendedTaskRunner runner(Path root, ScriptedLlmClient script) {
        return new UnattendedTaskRunner(() -> script, root, EDIT, null);
    }

    private static List<RuntimeEvent> events(RuntimeThreadStore store, String thread, String type) {
        return store.events(thread, 0).stream().filter(event -> event.type().equals(type)).toList();
    }

    public static final class CrashFixture {
        public static void main(String[] args) throws Exception {
            Path root = Path.of(args[0]);
            String crashAt = args[1];
            var actual = runner(root,
                    ScriptedLlmClient.of(toolCalls(call("original", "write_file", WRITE)), answer("finished")));
            TaskRunner crashable = new TaskRunner() {
                @Override public String recoveryScope() { return actual.recoveryScope(); }
                @Override public String run(String prompt) { throw new AssertionError("checkpointed runner required"); }
                @Override public String run(DurableTask task, TaskExecution execution, AgentEventListener events) {
                    return actual.run(task, new TaskExecution() {
                        @Override public Checkpoint checkpoint() { return execution.checkpoint(); }
                        @Override public void save(Checkpoint next, List<Event> events) {
                            boolean settled = execution.checkpoint().phase() == Phase.TOOLS_PENDING && next.phase() == Phase.READY;
                            if (settled && "pending".equals(crashAt)) Runtime.getRuntime().halt(35);
                            execution.save(next, events);
                            if (settled && "ready".equals(crashAt)) Runtime.getRuntime().halt(35);
                        }
                    }, event -> {
                        events.onEvent(event);
                        if ("finished".equals(crashAt) && event instanceof AgentEvent.TurnFinished) {
                            Runtime.getRuntime().halt(35);
                        }
                    });
                }
            };
            try (var store = new RuntimeThreadStore(root.resolve("runtime.db"))) {
                String thread = store.createThread();
                Files.writeString(root.resolve("thread"), thread);
                new RuntimeTurns(store, crashable, Runnable::run).submit(thread, INPUT, KEY);
            }
            throw new AssertionError("fixture did not reach " + crashAt);
        }
    }
}
