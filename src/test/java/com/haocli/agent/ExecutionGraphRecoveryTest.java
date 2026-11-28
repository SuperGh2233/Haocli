package com.haocli.agent;

import com.haocli.memory.MemoryManager;
import com.haocli.plan.PlanExecutionObserver;
import com.haocli.runtime.graph.GraphRunStore;
import com.haocli.runtime.graph.GraphRunStore.Definition;
import com.haocli.runtime.graph.GraphRunStore.Mode;
import com.haocli.runtime.graph.GraphRunStore.Node;
import com.haocli.runtime.graph.GraphRunStore.Status;
import com.haocli.testing.ScriptedLlmClient;
import com.haocli.tool.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;

import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.haocli.testing.ScriptedLlmClient.answer;
import static com.haocli.testing.ScriptedLlmClient.call;
import static com.haocli.testing.ScriptedLlmClient.toolCalls;
import static org.junit.jupiter.api.Assertions.*;

@Timeout(25)
class ExecutionGraphRecoveryTest {
    private static final String GOAL = "写入 x.txt，之后根据第一步的结果汇报";
    private static final String UPSTREAM = "upstream-result-241";
    private static final String APPROVED = "{\"approved\":true,\"summary\":\"approved\",\"issues\":[]}";
    private static final String GRAPH = """
            {"summary":"two nodes","tasks":[
              {"id":"first","description":"写入 x.txt","type":"FILE_WRITE","dependencies":[]},
              {"id":"second","description":"汇报第一节点的结果","type":"ANALYSIS","dependencies":["first"]}
            ]}
            """;

    @TempDir Path temp;

    @ParameterizedTest
    @EnumSource(Mode.class)
    void resumesTheActualSchedulerAfterProcessExitWithTheSavedDependency(Mode mode) throws Exception {
        crash(mode, false);
        Path output = temp.resolve("x.txt");
        assertEquals("first write", Files.readString(output));
        Files.writeString(output, "later user edit");

        var store = store(temp);
        var checkpoint = store.unfinished().get(0);
        assertEquals(List.of(Status.COMPLETED, Status.PENDING),
                checkpoint.definition().nodes().stream().map(Node::status).toList());
        var model = modelFinishingOneNode(mode);
        String result;
        try (var run = store.resume(checkpoint.id())) {
            result = resume(mode, temp, store, model, run);
            assertTrue(result.contains("final report"), result);
        }
        assertEquals("later user edit", Files.readString(output));
        assertEquals(mode == Mode.PLAN ? 1 : 2, model.requests().size());
        assertTrue(firstRequestContains(model, UPSTREAM), () -> model.requests().toString());
        assertTrue(store.unfinished().isEmpty());
        var unused = ScriptedLlmClient.of();
        try (var completed = store.resume(checkpoint.id())) {
            assertEquals(result, resume(mode, temp, store, unused, completed));
        }
        assertTrue(unused.requests().isEmpty());
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void doesNotRepeatAWriteWhoseNodeWasStillRunningWhenTheProcessExited(Mode mode) throws Exception {
        crash(mode, true);
        assertEquals("first write", Files.readString(temp.resolve("x.txt")));
        var store = store(temp);
        var checkpoint = store.unfinished().get(0);
        assertEquals(Status.RUNNING, checkpoint.definition().nodes().get(0).status());
        var model = ScriptedLlmClient.of();
        try (var run = store.resume(checkpoint.id())) {
            assertEquals(Status.INTERRUPTED, run.snapshot().definition().nodes().get(0).status());
            String result = resume(mode, temp, store, model, run);
            assertTrue(result.contains("上次执行结果待核实"), result);
            assertEquals(Status.SKIPPED, run.snapshot().definition().nodes().get(1).status());
        }
        assertTrue(model.requests().isEmpty());
        assertEquals("first write", Files.readString(temp.resolve("x.txt")));
    }

    @ParameterizedTest
    @EnumSource(Mode.class)
    void anUncertainNodeDoesNotBlockAnIndependentBranch(Mode mode) {
        var store = store(temp);
        String id;
        var definition = new Definition("fixture", GOAL, null, GOAL, "", false, 0, List.of(
                node("first", "Uncertain", List.of()),
                node("second", "Blocked", List.of("first")),
                node("third", "Independent branch", List.of())));
        try (var run = store.create(mode, definition)) {
            id = run.snapshot().id();
            run.startNode("first");
            assertThrows(GraphRunStore.Failure.class, () -> store.resume(id));
        }
        var model = modelFinishingOneNode(mode);
        try (var run = store.resume(id)) {
            String result = resume(mode, temp, store, model, run);
            assertTrue(result.contains("上次执行结果待核实"), result);
            assertEquals(List.of(Status.INTERRUPTED, Status.SKIPPED, Status.COMPLETED),
                    run.snapshot().definition().nodes().stream().map(Node::status).toList());
        }
        assertTrue(firstRequestContains(model, "Independent branch"));
        assertFalse(firstRequestContains(model, "Blocked"));
    }

    @Test
    void inaccessibleCheckpointDirectoryPreventsTheFirstToolFromRunning() throws Exception {
        Path blocked = Files.writeString(temp.resolve("blocked"), "not a directory");
        var store = new GraphRunStore(blocked.resolve("graphs"));
        var model = modelStartingGraph();
        String result = plan(temp, store, model).run(GOAL);
        assertTrue(result.contains("无法锁定执行图"), result);
        assertEquals(1, model.requests().size());
        assertFalse(Files.exists(temp.resolve("x.txt")));
    }

    @Test
    void parallelWorkersCanDurablySettleDifferentNodes() throws Exception {
        var store = store(temp);
        var definition = new Definition("parallel", GOAL, null, GOAL, "", false, 0,
                List.of(node("left", "Left branch", List.of()), node("right", "Right branch", List.of())));
        var executor = Executors.newFixedThreadPool(2);
        try (var run = store.create(Mode.PLAN, definition)) {
            var left = executor.submit(() -> {
                run.startNode("left");
                run.settleNode("left", Status.COMPLETED, "left result");
            });
            var right = executor.submit(() -> {
                run.startNode("right");
                run.settleNode("right", Status.COMPLETED, "right result");
            });
            left.get(5, TimeUnit.SECONDS);
            right.get(5, TimeUnit.SECONDS);
            var restored = store.unfinished().get(0).definition().nodes();
            assertEquals(List.of(Status.COMPLETED, Status.COMPLETED), restored.stream().map(Node::status).toList());
            assertEquals(List.of("left result", "right result"), restored.stream().map(Node::result).toList());
        } finally {
            executor.shutdownNow();
        }
    }

    private static Node node(String id, String description, List<String> deps) {
        return new Node(id, description, "ANALYSIS", deps, Status.PENDING, null);
    }

    private static boolean firstRequestContains(ScriptedLlmClient model, String value) {
        return model.request(1).stream().anyMatch(message -> message.content() != null && message.content().contains(value));
    }

    private static ScriptedLlmClient modelFinishingOneNode(Mode mode) {
        return mode == Mode.PLAN ? ScriptedLlmClient.of(answer("final report"))
                : ScriptedLlmClient.of(answer("final report"), answer(APPROVED));
    }

    private static ScriptedLlmClient modelStartingGraph() {
        return ScriptedLlmClient.of(answer(GRAPH), toolCalls(call("write", "write_file",
                "{\"path\":\"x.txt\",\"content\":\"first write\"}")), answer(UPSTREAM), answer(APPROVED));
    }

    private void crash(Mode mode, boolean incompleteNode) throws Exception {
        Path log = temp.resolve("child.log");
        var child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-Dhaocli.audit.dir=" + temp.resolve("audit"), "-cp", System.getProperty("java.class.path"),
                CrashFixture.class.getName(), temp.toString(), mode.name(), Boolean.toString(incompleteNode))
                .redirectErrorStream(true).redirectOutput(log.toFile()).start();
        try {
            assertTrue(child.waitFor(12, TimeUnit.SECONDS), "child did not exit");
            assertEquals(37, child.exitValue(), Files.readString(log));
        } finally {
            if (child.isAlive()) child.destroyForcibly();
        }
    }

    private static String resume(Mode mode, Path root, GraphRunStore store, ScriptedLlmClient model, GraphRunStore.Run run) {
        return mode == Mode.PLAN ? plan(root, store, model).resumeGraph(run) : team(root, store, model).resumeGraph(run);
    }

    private static GraphRunStore store(Path root) {
        return new GraphRunStore(root.resolve("graphs"));
    }

    private static PlanExecuteAgent plan(Path root, GraphRunStore store, ScriptedLlmClient model) {
        var agent = new PlanExecuteAgent(model, registry(root), new MemoryManager(model),
                (goal, plan) -> PlanExecuteAgent.PlanReviewDecision.execute(), quiet());
        agent.setGraphRunStore(store);
        return agent;
    }

    private static AgentOrchestrator team(Path root, GraphRunStore store, ScriptedLlmClient model) {
        var agent = new AgentOrchestrator(model, registry(root), new MemoryManager(model), quiet());
        agent.setGraphRunStore(store);
        return agent;
    }

    private static PrintStream quiet() {
        return new PrintStream(OutputStream.nullOutputStream());
    }

    private static ToolRegistry registry(Path root) {
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(root.toString());
        return registry;
    }

    public static final class CrashFixture {
        public static void main(String[] args) {
            Path root = Path.of(args[0]);
            Mode mode = Mode.valueOf(args[1]);
            boolean incompleteNode = Boolean.parseBoolean(args[2]);
            var script = modelStartingGraph();
            if (incompleteNode) {
                script.onRequest((number, messages) -> {
                    if (number == 3) Runtime.getRuntime().halt(37);
                });
            }
            if (mode == Mode.PLAN) {
                var plan = plan(root, store(root), script);
                plan.setExecutionObserver(event -> {
                    if (!incompleteNode && event instanceof PlanExecutionObserver.TaskExited exited
                            && exited.kind() == PlanExecutionObserver.ExitKind.RETURNED) Runtime.getRuntime().halt(37);
                });
                plan.run(GOAL);
            } else {
                var team = team(root, store(root), script);
                team.setExecutionObserver(event -> {
                    if (!incompleteNode && event instanceof TeamExecutionObserver.StepExited exited
                            && "step_1".equals(exited.stepId())) Runtime.getRuntime().halt(37);
                });
                team.run(GOAL);
            }
            throw new AssertionError("fixture did not reach the requested checkpoint");
        }
    }
}
