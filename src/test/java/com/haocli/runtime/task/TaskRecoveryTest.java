package com.haocli.runtime.task;

import com.haocli.agent.RunLimits;
import com.haocli.headless.HeadlessOptions;
import com.haocli.headless.UnattendedPermissions;
import com.haocli.headless.UnattendedTaskRunner;
import com.haocli.llm.LlmClient;
import com.haocli.testing.ScriptedLlmClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.EOFException;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.time.Duration;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.haocli.runtime.task.TaskExecution.Phase;
import static com.haocli.testing.ScriptedLlmClient.*;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(20)
class TaskRecoveryTest {
    private static final String PROMPT = "写入 x.txt，然后告诉我结果";
    private static final String WRITE = "{\"path\":\"x.txt\",\"content\":\"first write\"}";
    private static final UnattendedPermissions EDIT =
            new UnattendedPermissions(HeadlessOptions.PermissionMode.EDIT, List.of());

    @TempDir Path temp;

    @Test
    void restartRestoresToolResultsAndSuppressesTheSameWrite() throws Exception {
        String id = crash("ready");
        Path output = temp.resolve("x.txt");
        assertEquals("first write", Files.readString(output));
        Files.writeString(output, "later user edit");
        var script = ScriptedLlmClient.of(
                toolCalls(call("duplicate", "write_file", "{\"content\":\"first write\",\"path\":\"./x.txt\"}")),
                answer("finished"));

        try (var next = open(runner(temp, script))) {
            next.start();
            DurableTask task = await(next, id);
            assertEquals(TaskStatus.COMPLETED, task.status(), task.error());
            assertEquals("finished", task.result());
            assertEquals("later user edit", Files.readString(output));
            var history = script.request(1);
            assertEquals(1, history.stream().filter(m -> "user".equals(m.role()) && PROMPT.equals(m.content())).count());
            assertTrue(history.stream().anyMatch(m -> "original".equals(m.toolCallId()) && m.content().contains("x.txt")));
            assertTrue(history.stream().filter(m -> m.toolCalls() != null).flatMap(m -> m.toolCalls().stream())
                    .anyMatch(call -> "original".equals(call.id())));
            assertTrue(next.attemptLog(id).stream().anyMatch(event -> "process_restarted".equals(event.reason())
                    && event.delayMs() > 0));
            assertTrue(next.attemptLog(id).stream().anyMatch(event -> "CONTEXT".equals(event.kind())
                    && "restored".equals(event.state())));
            assertTrue(next.attemptLog(id).stream().anyMatch(event -> "write_file:TOOL_ALREADY_COMPLETED".equals(event.reason())));
        }
    }

    @Test
    void restartDoesNotReplayAWriteWhoseOutcomeWasNotCommitted() throws Exception {
        String id = crash("pending");
        assertEquals("first write", Files.readString(temp.resolve("x.txt")));
        var script = ScriptedLlmClient.of(answer("unexpected"));
        try (var next = open(runner(temp, script))) {
            next.start();
            DurableTask task = await(next, id);
            assertEquals(TaskStatus.FAILED, task.status());
            assertTrue(task.error().contains("/audit pending"));
            assertTrue(script.requests().isEmpty());
            assertTrue(next.attemptLog(id).stream().anyMatch(event -> "requested".equals(event.state())
                    && "write_file".equals(event.reason())));
        }
    }

    @Test
    void restartPublishesAnAnswerAlreadyCommittedBeforeExit() throws Exception {
        String id = crash("done");
        var script = ScriptedLlmClient.of(answer("unexpected"));
        try (var next = open(runner(temp, script))) {
            DurableTask task = await(next, id);
            assertEquals(TaskStatus.COMPLETED, task.status());
            assertEquals("finished", task.result());
            assertTrue(script.requests().isEmpty());
            assertTrue(next.attemptLog(id).stream().anyMatch(event -> "recovered_answer".equals(event.reason())));
        }
    }

    @Test
    void restartCanRepeatAnInterruptedReadOnlyBatch() throws Exception {
        Files.writeString(temp.resolve("x.txt"), "first read");
        String id = crash("readonly");
        var script = ScriptedLlmClient.of(toolCalls(call("retried", "read_file", "{\"path\":\"x.txt\"}")),
                answer("finished"));
        var runner = new UnattendedTaskRunner(() -> script, temp, UnattendedPermissions.READ_ONLY, null);
        try (var next = open(runner)) {
            next.start();
            assertEquals(TaskStatus.COMPLETED, await(next, id).status());
            assertEquals(2, script.requests().size());
            assertTrue(script.request(1).stream().noneMatch(message -> "tool".equals(message.role())));
            assertTrue(script.request(2).stream().anyMatch(message -> "retried".equals(message.toolCallId())
                    && message.content().contains("first read")));
            assertTrue(next.attemptLog(id).stream().anyMatch(event -> "process_restarted".equals(event.reason())));
        }
    }

    @Test
    void auditLogDistinguishesTransientFailuresAndEnforcesBackoffAndAttemptLimit() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        var runner = runner(temp, failingModel(requests, new EOFException("provider disconnected")));
        try (var manager = open(runner)) {
            manager.start();
            String id = manager.enqueue(PROMPT).id();
            assertEquals(TaskStatus.FAILED, await(manager, id).status());
            assertEquals(3, requests.get());
            var log = manager.attemptLog(id);
            assertEquals(3, log.stream().filter(event -> "LLM".equals(event.kind())
                    && "llm_transient".equals(event.reason())).count());
            assertEquals(List.of(500L, 1_000L),
                    log.stream().filter(event -> "retry_scheduled".equals(event.state()))
                            .map(DurableTaskManager.AttemptEvent::delayMs).toList());
            assertTrue(TaskCommandFormatter.handle(manager, "log " + id).contains("retry_limit:llm_transient"));
        }
    }

    @Test
    void unknownModelFailureIsTerminalAndRecoveryDoesNotResetModelBudget() throws Exception {
        AtomicInteger unknownRequests = new AtomicInteger();
        var unknown = runner(temp, failingModel(unknownRequests, new IOException("unknown")));
        try (var manager = open(unknown)) {
            manager.start();
            assertEquals(TaskStatus.FAILED, await(manager, manager.enqueue(PROMPT).id()).status());
            assertEquals(1, unknownRequests.get());
        }

        AtomicInteger requests = new AtomicInteger();
        var limited = new UnattendedTaskRunner(() -> failingModel(requests, new EOFException("disconnect")),
                temp, EDIT, null, new RunLimits(1, 1_000, Duration.ofMinutes(1)));
        try (var manager = open(limited)) {
            manager.start();
            String id = manager.enqueue(PROMPT).id();
            assertEquals(TaskStatus.FAILED, await(manager, id).status());
            assertEquals(1, requests.get());
            assertTrue(manager.attemptLog(id).stream().anyMatch(event -> "task_budget_exhausted".equals(event.reason())));
        }
    }

    @Test
    void failureToCommitBeforeDispatchPreventsTheWrite() throws Exception {
        var script = ScriptedLlmClient.of(toolCalls(call("original", "write_file", WRITE)));
        try (var manager = open(runner(temp, script))) {
            try (var db = DriverManager.getConnection("jdbc:sqlite:" + manager.dbPath());
                 var statement = db.createStatement()) {
                statement.execute("""
                        CREATE TRIGGER fail_save BEFORE UPDATE OF checkpoint ON runtime_task_state
                        WHEN json_extract(NEW.checkpoint, '$.phase') = 'TOOLS_PENDING'
                        BEGIN SELECT RAISE(ABORT, 'simulated checkpoint failure'); END
                        """);
            }
            manager.start();
            DurableTask task = await(manager, manager.enqueue(PROMPT).id());
            assertEquals(TaskStatus.FAILED, task.status());
            assertTrue(task.error().contains("检查点写入失败"));
            assertFalse(Files.exists(temp.resolve("x.txt")));
        }
    }

    @Test
    void liveOwnerAndOtherProjectsCannotClaimTheSameTask() throws Exception {
        var otherProject = Files.createDirectory(temp.resolve("other"));
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var script = ScriptedLlmClient.of(answer("finished")).onRequest((number, history) -> {
            entered.countDown();
            try {
                assertTrue(release.await(10, TimeUnit.SECONDS));
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
        });
        var duplicate = ScriptedLlmClient.of(answer("unexpected"));
        var other = ScriptedLlmClient.of(answer("unexpected"));
        try (var original = open(runner(temp, script)); var differentScope = open(runner(otherProject, other))) {
            differentScope.start();
            String id = original.enqueue(PROMPT).id();
            Thread.sleep(400);
            assertEquals(TaskStatus.ENQUEUED, original.find(id).orElseThrow().status());
            original.start();
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            try (var second = open(runner(temp, duplicate))) {
                second.start();
                assertEquals(TaskStatus.RUNNING, second.find(id).orElseThrow().status());
                assertFalse(second.cancel(id));
                release.countDown();
                assertEquals(TaskStatus.COMPLETED, await(second, id).status());
                assertEquals(1, second.attemptLog(id).stream().filter(e -> "running".equals(e.state())).count());
            } finally {
                release.countDown();
            }
        }
        assertTrue(duplicate.requests().isEmpty());
        assertTrue(other.requests().isEmpty());
    }

    private String crash(String phase) throws Exception {
        Path log = temp.resolve("child.log");
        var process = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Dhaocli.audit.dir=" + temp.resolve("audit"), "-cp", System.getProperty("java.class.path"),
                CrashFixture.class.getName(), temp.toString(), phase)
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(process.waitFor(10, TimeUnit.SECONDS), () -> "child did not exit: " + read(log));
            assertEquals(31, process.exitValue(), () -> read(log));
            return Files.readString(temp.resolve("task-id"));
        } finally {
            if (process.isAlive()) process.destroyForcibly();
        }
    }

    private static String read(Path path) {
        try {
            return Files.readString(path);
        } catch (IOException e) {
            return e.toString();
        }
    }

    private DurableTaskManager open(TaskRunner runner) throws Exception {
        return new DurableTaskManager(temp.resolve("tasks.db"), runner, 1);
    }

    private static UnattendedTaskRunner runner(Path root, LlmClient model) {
        return new UnattendedTaskRunner(() -> model, root, EDIT, null);
    }

    private static DurableTask await(DurableTaskManager manager, String id) throws InterruptedException {
        for (int poll = 0; poll < 250; poll++) {
            DurableTask task = manager.find(id).orElseThrow();
            if (task.terminal()) return task;
            Thread.sleep(20);
        }
        throw new AssertionError("task did not reach terminal state: " + manager.find(id));
    }

    private static LlmClient failingModel(AtomicInteger requests, IOException failure) {
        return new LlmClient() {
            @Override public ChatResponse chat(List<Message> messages, List<Tool> tools) throws IOException {
                requests.incrementAndGet();
                throw failure;
            }
            @Override public ChatResponse chat(List<Message> messages, List<Tool> tools, StreamListener listener)
                    throws IOException {
                return chat(messages, tools);
            }
            @Override public String getModelName() { return "offline"; }
            @Override public String getProviderName() { return "offline"; }
        };
    }

    public static class CrashFixture {
        public static void main(String[] args) throws Exception {
            Path root = Path.of(args[0]);
            String phase = args[1];
            boolean readOnly = "readonly".equals(phase);
            var tool = readOnly ? call("original", "read_file", "{\"path\":\"x.txt\"}")
                    : call("original", "write_file", WRITE);
            var script = ScriptedLlmClient.of(toolCalls(tool), answer("finished"));
            var runner = new UnattendedTaskRunner(() -> script, root, readOnly ? UnattendedPermissions.READ_ONLY : EDIT, null);
            TaskRunner crashable = new TaskRunner() {
                @Override public String recoveryScope() { return runner.recoveryScope(); }
                @Override public String run(String prompt) { throw new AssertionError("checkpointed entry point required"); }
                @Override public String run(DurableTask task, TaskExecution execution) {
                    return runner.run(task, new TaskExecution() {
                        @Override public Checkpoint checkpoint() { return execution.checkpoint(); }
                        @Override public void save(Checkpoint next, List<Event> events) {
                            boolean settled = execution.checkpoint().phase() == Phase.TOOLS_PENDING && next.phase() == Phase.READY;
                            if (settled && "pending".equals(phase)) Runtime.getRuntime().halt(31);
                            if (readOnly && events.stream().anyMatch(event -> "batch_started".equals(event.state()))) {
                                execution.save(next, events);
                                Runtime.getRuntime().halt(31);
                            }
                            execution.save(next, events);
                            if ((settled && "ready".equals(phase)) || (next.phase() == Phase.DONE && "done".equals(phase))) {
                                Runtime.getRuntime().halt(31);
                            }
                        }
                    });
                }
            };
            try (var manager = new DurableTaskManager(root.resolve("tasks.db"), crashable, 1)) {
                Files.writeString(root.resolve("task-id"), manager.enqueue(PROMPT).id());
                manager.start();
                Thread.sleep(12_000);
            }
            throw new AssertionError("fixture did not reach " + phase);
        }
    }
}
