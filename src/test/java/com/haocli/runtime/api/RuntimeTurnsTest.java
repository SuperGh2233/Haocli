package com.haocli.runtime.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.haocli.agent.event.AgentEvent;
import com.haocli.agent.event.AgentEventListener;
import com.haocli.headless.HeadlessOptions;
import com.haocli.headless.UnattendedPermissions;
import com.haocli.headless.UnattendedTaskRunner;
import com.haocli.runtime.api.RuntimeThreadStore.TurnOutcome;
import com.haocli.runtime.task.TaskRunner;
import com.haocli.testing.ScriptedLlmClient;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.DriverManager;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.haocli.testing.ScriptedLlmClient.answer;
import static com.haocli.testing.ScriptedLlmClient.call;
import static com.haocli.testing.ScriptedLlmClient.toolCalls;
import static org.junit.jupiter.api.Assertions.*;

/** The actual submission and execution path, using SQLite without binding a socket. */
@Timeout(20)
class RuntimeTurnsTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PROMPT = "写入 x.txt 并告知结果";

    @TempDir Path temp;

    @Test
    void concurrentRequestsThroughTwoConnectionsQueueTheSameOperationOnce() throws Exception {
        var queue = new ConcurrentLinkedQueue<Runnable>();
        AtomicInteger executions = new AtomicInteger();
        TaskRunner runner = prompt -> {
            executions.incrementAndGet();
            Files.writeString(temp.resolve("effect.txt"), prompt);
            return "done";
        };
        var callers = Executors.newFixedThreadPool(2);
        try (var first = open(); var second = open()) {
            String thread = first.createThread();
            var left = new RuntimeTurns(first, runner, queue::add);
            var right = new RuntimeTurns(second, runner, queue::add);
            var go = new CountDownLatch(1);
            var a = callers.submit(() -> { go.await(); return left.submit(thread, "write", "client-1"); });
            var b = callers.submit(() -> { go.await(); return right.submit(thread, "write", "client-1"); });
            go.countDown();
            var accepted = a.get(5, TimeUnit.SECONDS);
            assertEquals(accepted, b.get(5, TimeUnit.SECONDS));
            assertEquals("running", accepted.status());
            assertEquals(1, queue.size());
            queue.remove().run();

            Files.writeString(temp.resolve("effect.txt"), "user edit");
            var replay = right.submit(thread, "write", "client-1");
            assertEquals(accepted.id(), replay.id());
            assertEquals("completed", replay.status());
            assertEquals(1, executions.get());
            assertEquals("user edit", Files.readString(temp.resolve("effect.txt")));
            assertTrue(queue.isEmpty());
            assertEquals(List.of("thread.created", "turn.started", "message.delta", "turn.completed"),
                    eventTypes(first, thread));
            assertThrows(RuntimeThreadStore.IdempotencyConflict.class, () -> right.submit(thread, "changed", "client-1"));
        } finally {
            callers.shutdownNow();
        }
    }

    @Test
    void keysAreScopedToAThreadAndUnkeyedRequestsRemainIndependent() throws Exception {
        try (var store = open()) {
            String one = store.createThread();
            String two = store.createThread();
            var turns = new RuntimeTurns(store, prompt -> "done", Runnable::run);
            assertNotEquals(turns.submit(one, "hello", "key").id(), turns.submit(two, "hello", "key").id());
            assertNotEquals(turns.submit(one, "hello", null).id(), turns.submit(one, "hello", null).id());
            assertThrows(IllegalArgumentException.class, () -> turns.submit(two, "hello", "bad key"));
            assertThrows(IllegalArgumentException.class, () -> turns.submit(two, "hello", "x".repeat(129)));
            assertEquals(List.of("thread.created", "turn.started", "message.delta", "turn.completed"),
                    eventTypes(store, two));
        }
    }

    @Test
    void recoveryDoesNotEndATurnThatStillHasALiveOwner() throws Exception {
        try (var first = open()) {
            String thread = first.createThread();
            var pending = first.acceptTurn(thread, "hello", "key");
            try (var second = open()) {
                var replay = second.acceptTurn(thread, "hello", "key");
                assertFalse(replay.created());
                assertEquals(pending.turn(), replay.turn());
                assertEquals(List.of("thread.created", "turn.started"), eventTypes(second, thread));
            }
        }
    }

    @Test
    void acceptedTurnAndItsStartEventCommitTogether() throws Exception {
        try (var store = open()) {
            String thread = store.createThread();
            failEvent("turn.started");
            assertThrows(IllegalStateException.class, () -> store.acceptTurn(thread, "hello", "key"));
            assertEquals(List.of("thread.created"), eventTypes(store, thread));
            allowEvents();
            assertTrue(store.acceptTurn(thread, "hello", "key").created());
        }
    }

    @Test
    void terminalStatusAndAnswerCommitTogetherAndOnlyOnce() throws Exception {
        try (var store = open()) {
            String thread = store.createThread();
            String turn = store.acceptTurn(thread, "hello", "key").turn().id();
            var partial = new TurnOutcome(AgentEvent.TurnStatus.PARTIAL, "partial answer", "token_budget_exceeded");
            failEvent("turn.completed");
            assertThrows(IllegalStateException.class, () -> store.finishTurn(thread, turn, partial));
            assertEquals("running", store.acceptTurn(thread, "hello", "key").turn().status());
            assertEquals(List.of("thread.created", "turn.started"), eventTypes(store, thread));
            allowEvents();

            store.finishTurn(thread, turn, partial);
            store.finishTurn(thread, turn, partial);
            assertEquals(List.of("thread.created", "turn.started", "message.delta", "turn.completed"),
                    eventTypes(store, thread));
            var event = store.events(thread, 0).get(3);
            assertEquals("partial", JSON.readTree(event.data()).path("agent_status").asText());
            assertEquals("token_budget_exceeded", JSON.readTree(event.data()).path("reason").asText());
        }
    }

    @Test
    void aRejectedWorkerLeavesATerminalEventAndTheSameKeyDoesNotRetry() throws Exception {
        try (var store = open()) {
            String thread = store.createThread();
            var turns = new RuntimeTurns(store, prompt -> "unexpected", command -> { throw new RejectedExecutionException(); });
            var rejected = turns.submit(thread, "hello", "key");
            assertEquals("failed", rejected.status());
            assertEquals(rejected, turns.submit(thread, "hello", "key"));
            assertEquals(List.of("thread.created", "turn.started", "turn.failed"), eventTypes(store, thread));
            assertTrue(store.events(thread, 0).get(2).data().contains("execution_unavailable"));
        }
    }

    @Test
    void processExitPublishesAnExistingAnswerAndDoesNotReplayUncertainTurns() throws Exception {
        Path log = temp.resolve("child.log");
        var child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Dhaocli.audit.dir=" + temp.resolve("audit"), "-cp", System.getProperty("java.class.path"),
                CrashFixture.class.getName(), temp.toString())
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(child.waitFor(12, TimeUnit.SECONDS), "child did not exit");
            assertEquals(33, child.exitValue(), () -> read(log));
        } finally {
            if (child.isAlive()) child.destroyForcibly();
        }
        String thread = Files.readString(temp.resolve("thread"));
        assertEquals("first write", Files.readString(temp.resolve("x.txt")));
        Files.writeString(temp.resolve("x.txt"), "user edit");
        try (var restarted = open(); var reopened = open()) {
            var turns = new RuntimeTurns(restarted, prompt -> { throw new AssertionError("must not replay"); }, Runnable::run);
            var interrupted = turns.submit(thread, "pending", "pending-key");
            var completed = turns.submit(thread, PROMPT, "completed-key");
            assertEquals("failed", interrupted.status());
            assertEquals("completed", completed.status());
            var events = reopened.events(thread, 0);
            var failed = events.stream().filter(event -> "turn.failed".equals(event.type())).toList();
            var finished = events.stream().filter(event -> "turn.completed".equals(event.type())).toList();
            var answers = events.stream().filter(event -> "message.delta".equals(event.type())).toList();
            assertEquals(1, failed.size());
            assertEquals(1, finished.size());
            assertEquals(1, answers.size());
            assertEquals(interrupted.id(), JSON.readTree(failed.get(0).data()).path("turn_id").asText());
            assertEquals("process_interrupted", JSON.readTree(failed.get(0).data()).path("reason").asText());
            assertEquals(completed.id(), JSON.readTree(finished.get(0).data()).path("turn_id").asText());
            assertEquals("written", JSON.readTree(answers.get(0).data()).path("content").asText());
            assertEquals("user edit", Files.readString(temp.resolve("x.txt")));
        }
    }

    private RuntimeThreadStore open() throws Exception {
        return new RuntimeThreadStore(temp.resolve("runtime.db"));
    }

    private static List<String> eventTypes(RuntimeThreadStore store, String thread) {
        return store.events(thread, 0).stream().map(RuntimeEvent::type).toList();
    }

    private void failEvent(String event) throws Exception {
        executeSql("""
                CREATE TRIGGER fail_event BEFORE INSERT ON runtime_events
                WHEN NEW.type = '%s' BEGIN SELECT RAISE(ABORT, 'simulated failure'); END
                """.formatted(event));
    }

    private void allowEvents() throws Exception {
        executeSql("DROP TRIGGER fail_event");
    }

    private void executeSql(String sql) throws Exception {
        try (var conn = DriverManager.getConnection("jdbc:sqlite:" + temp.resolve("runtime.db"));
             var statement = conn.createStatement()) {
            statement.execute(sql);
        }
    }

    private static String read(Path path) {
        try {
            return Files.readString(path);
        } catch (Exception e) {
            return e.toString();
        }
    }

    public static final class CrashFixture {
        public static void main(String[] args) throws Exception {
            Path root = Path.of(args[0]);
            try (var store = new RuntimeThreadStore(root.resolve("runtime.db"))) {
                String thread = store.createThread();
                Files.writeString(root.resolve("thread"), thread);
                store.acceptTurn(thread, "pending", "pending-key");
                var model = ScriptedLlmClient.of(
                        toolCalls(call("write", "write_file", "{\"path\":\"x.txt\",\"content\":\"first write\"}")),
                        answer("written"));
                var permissions = new UnattendedPermissions(HeadlessOptions.PermissionMode.EDIT, List.of());
                var runner = new UnattendedTaskRunner(() -> model, root, permissions, null);
                var crashable = new TaskRunner() {
                    @Override public String run(String prompt) { throw new AssertionError("event entry point required"); }
                    @Override public String run(String prompt, AgentEventListener events) {
                        return runner.run(prompt, event -> {
                            events.onEvent(event);
                            if (event instanceof AgentEvent.TurnFinished) Runtime.getRuntime().halt(33);
                        });
                    }
                };
                new RuntimeTurns(store, crashable, Runnable::run).submit(thread, PROMPT, "completed-key");
            }
            throw new AssertionError("fixture did not persist the final event");
        }
    }
}
