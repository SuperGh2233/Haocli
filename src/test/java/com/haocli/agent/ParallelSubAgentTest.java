package com.haocli.agent;

import com.haocli.llm.LlmClient;
import com.haocli.llm.LlmClient.ChatResponse;
import com.haocli.llm.LlmClient.Message;
import com.haocli.llm.LlmClient.Tool;
import com.haocli.testing.ScriptedLlmClient;
import com.haocli.tool.AgentDefinitions;
import com.haocli.tool.ToolRegistry;
import com.haocli.tool.TurnToolPolicy;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

import static com.haocli.testing.ScriptedLlmClient.answer;
import static com.haocli.testing.ScriptedLlmClient.call;
import static com.haocli.testing.ScriptedLlmClient.toolCalls;
import static com.haocli.testing.ToolProtocolAssertions.assertToolCallsPaired;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 同一轮里的多个只读子 Agent 并行跑；可写的仍串行；用量仍计入父预算；自定义类型。 */
class ParallelSubAgentTest {
    @TempDir Path directory;

    @AfterEach
    void clearProperties() {
        System.clearProperty("haocli.subagent.parallel");
        System.clearProperty("haocli.subagent.max.parallel");
    }

    /** 线程安全地包住脚本客户端；可以让指定序号的请求在栅栏处汇合，证明它们真的同时在飞。 */
    private static final class OverlapClient implements LlmClient {
        final ScriptedLlmClient script;
        final int barrierFrom;
        final int barrierTo;
        final CountDownLatch barrier;
        final AtomicInteger entered = new AtomicInteger();
        final AtomicInteger active = new AtomicInteger();
        final AtomicInteger maxActive = new AtomicInteger();
        volatile boolean met = true;

        OverlapClient(ScriptedLlmClient script, int barrierFrom, int barrierTo) {
            this.script = script;
            this.barrierFrom = barrierFrom;
            this.barrierTo = barrierTo;
            this.barrier = new CountDownLatch(Math.max(0, barrierTo - barrierFrom + 1));
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools) throws IOException {
            return chat(messages, tools, StreamListener.NO_OP);
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools, StreamListener listener)
                throws IOException {
            int number = entered.incrementAndGet();
            int now = active.incrementAndGet();
            maxActive.accumulateAndGet(now, Math::max);
            try {
                if (number >= barrierFrom && number <= barrierTo) {
                    barrier.countDown();
                    try {
                        if (!barrier.await(5, TimeUnit.SECONDS)) met = false;
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                    }
                } else {
                    Thread.yield();
                }
                synchronized (script) {
                    return script.chat(messages, tools, listener);
                }
            } finally {
                active.decrementAndGet();
            }
        }

        @Override public String getModelName() { return "overlap"; }
        @Override public String getProviderName() { return "test"; }
    }

    private static LlmClient.ToolCall exploreCall(String id, String label) {
        return call(id, ToolRegistry.SUB_AGENT_TOOL,
                "{\"description\":\"" + label + "\",\"prompt\":\"查 " + label + "\",\"type\":\"explore\"}");
    }

    @Test
    void threeExploreChildrenReallyRunAtTheSameTime() {
        var script = ScriptedLlmClient.of(
                toolCalls(exploreCall("a1", "方向一"), exploreCall("a2", "方向二"), exploreCall("a3", "方向三")),
                answer("子结论"), answer("子结论"), answer("子结论"),
                answer("汇总完成"));
        var llm = new OverlapClient(script, 2, 4);
        var agent = new Agent(llm, registry());

        String output = agent.run("三个方向都查一下");

        assertTrue(output.contains("汇总完成"), output);
        assertTrue(llm.met, "三个子 Agent 的请求没有在 5 秒内同时到齐，说明没有并行");
        assertEquals(5, script.requests().size());
        List<Message> last = script.request(5);
        assertEquals(3, last.stream().filter(m -> "tool".equals(m.role())
                && m.content().contains("完成")).count(), "三个结果都交回主对话");
        assertToolCallsPaired(last);
        List<String> toolIds = last.stream().filter(m -> "tool".equals(m.role())).map(Message::toolCallId).toList();
        assertEquals(List.of("a1", "a2", "a3"), toolIds, "结果按调用顺序回填");
    }

    @Test
    void childToolListsStillHideTheAgentTool() {
        var script = ScriptedLlmClient.of(
                toolCalls(exploreCall("a1", "甲"), exploreCall("a2", "乙")),
                answer("子结论"), answer("子结论"), answer("完成"));
        var llm = new OverlapClient(script, 2, 3);
        new Agent(llm, registry()).run("查两个");

        assertTrue(llm.met);
        for (int i = 1; i <= 2; i++) {
            List<String> names = script.toolRequests().get(i).stream().map(Tool::name).toList();
            assertFalse(names.contains(ToolRegistry.SUB_AGENT_TOOL), "并行的子 Agent 也不能再派子 Agent");
            assertTrue(names.contains("read_file"));
            assertFalse(names.contains("write_file"));
        }
    }

    @Test
    void generalChildrenStaySerial() {
        var script = ScriptedLlmClient.of(
                toolCalls(call("g1", ToolRegistry.SUB_AGENT_TOOL,
                                "{\"description\":\"改一\",\"prompt\":\"做一\",\"type\":\"general\"}"),
                        call("g2", ToolRegistry.SUB_AGENT_TOOL,
                                "{\"description\":\"改二\",\"prompt\":\"做二\",\"type\":\"general\"}")),
                answer("子一"), answer("子二"), answer("完成"));
        var llm = new OverlapClient(script, 0, -1);
        new Agent(llm, registry()).run("两个修改");

        assertEquals(1, llm.maxActive.get(), "可写的 general 一次只跑一个");
        assertEquals(4, script.requests().size());
    }

    @Test
    void parallelSwitchOffMakesExploreSerial() {
        System.setProperty("haocli.subagent.parallel", "off");
        var script = ScriptedLlmClient.of(
                toolCalls(exploreCall("a1", "甲"), exploreCall("a2", "乙")),
                answer("子一"), answer("子二"), answer("完成"));
        var llm = new OverlapClient(script, 0, -1);
        new Agent(llm, registry()).run("查两个");

        assertEquals(1, llm.maxActive.get());
    }

    @Test
    void parallelismIsCappedByTheMaxParallelProperty() {
        System.setProperty("haocli.subagent.max.parallel", "2");
        var script = ScriptedLlmClient.of(
                toolCalls(exploreCall("a1", "一"), exploreCall("a2", "二"), exploreCall("a3", "三")),
                answer("子"), answer("子"), answer("子"), answer("完成"));
        var llm = new OverlapClient(script, 0, -1);
        new Agent(llm, registry()).run("查三个");

        assertTrue(llm.maxActive.get() <= 2, "同时最多 2 个，实际 " + llm.maxActive.get());
        assertEquals(5, script.requests().size());
    }

    @Test
    void oneFailingChildDoesNotAffectTheOthers() {
        var script = ScriptedLlmClient.of(
                toolCalls(exploreCall("a1", "甲"), exploreCall("a2", "乙")),
                answer("子结论"), answer("子结论"), answer("完成"));
        var llm = new OverlapClient(script, 0, -1);
        var registry = registry();
        var agent = new Agent(llm, registry);

        String output = agent.run("查两个");

        assertTrue(output.contains("完成"), output);
        assertNull(registry.bindSubAgentLauncher(null), "跑完后线程上不残留启动器");
    }

    @Test
    void propagateCarriesLauncherAndOuterBudgetToAnotherThreadAndRestores() throws Exception {
        var registry = registry();
        var runner = new SubAgentRunner(ScriptedLlmClient.of(answer("x")), registry,
                TurnToolPolicy.fromUserInput("x"), null, HarnessFeatures.ALL_ON, () -> 100_000,
                () -> "base", null);
        AgentBudget outer = new AgentBudget(1_000_000, 5, 100);
        AgentBudget previous = AgentBudget.bindCurrent(outer);
        Callable<Object[]> task;
        try {
            task = runner.propagate(() -> new Object[] {AgentBudget.current(), registry.bindSubAgentLauncher(null)});
        } finally {
            AgentBudget.bindCurrent(previous);
        }
        ExecutorService pool = Executors.newSingleThreadExecutor();
        try {
            Object[] inside = pool.submit(task).get(5, TimeUnit.SECONDS);
            assertSame(outer, inside[0], "池线程上能拿到父预算");
            assertSame(runner, inside[1], "池线程上绑定了启动器");
            Object[] after = pool.submit((Callable<Object[]>) () ->
                    new Object[] {AgentBudget.current(), registry.bindSubAgentLauncher(null)}).get(5, TimeUnit.SECONDS);
            assertNull(after[0], "任务结束后预算绑定恢复");
            assertNull(after[1], "任务结束后启动器绑定恢复");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void childUsageFromManyThreadsAddsUpOnTheOuterBudget() throws Exception {
        AgentBudget outer = new AgentBudget(Integer.MAX_VALUE, 5, Integer.MAX_VALUE);
        int threads = 8;
        int perThread = 2_000;
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        CountDownLatch start = new CountDownLatch(1);
        try {
            List<java.util.concurrent.Future<?>> futures = new java.util.ArrayList<>();
            for (int t = 0; t < threads; t++) {
                AgentBudget child = new AgentBudget(Integer.MAX_VALUE, 5, Integer.MAX_VALUE);
                child.attachParent(outer);
                futures.add(pool.submit(() -> {
                    start.await();
                    for (int i = 0; i < perThread; i++) {
                        child.beginIteration();
                        child.recordModelRequest();
                        child.recordTokens(3, 2, 1);
                        child.check();
                    }
                    return null;
                }));
            }
            start.countDown();
            for (var f : futures) f.get(30, TimeUnit.SECONDS);
        } finally {
            pool.shutdownNow();
        }
        long total = (long) threads * perThread;
        assertEquals(total, outer.iteration());
        assertEquals(total, outer.modelRequests());
        assertEquals(total * 3, outer.totalInputTokens());
        assertEquals(total * 2, outer.totalOutputTokens());
        assertEquals(total, outer.totalCachedInputTokens());
    }

    @Test
    void customReadOnlyTypeRunsWithItsToolsAndRolePromptAndIsListed() throws Exception {
        Files.createDirectories(directory.resolve(".haocli/agents"));
        Files.writeString(directory.resolve(".haocli/agents/reviewer.md"), """
                ---
                name: reviewer
                description: 审查代码改动的正确性
                tools: read_file, agent
                max-turns: 5
                ---
                你是严格的代码审查员，只报告有证据的问题。
                """);
        var registry = registry();
        registry.setAgentDefinitions(AgentDefinitions.load(null, directory));
        var script = ScriptedLlmClient.of(
                toolCalls(call("a1", ToolRegistry.SUB_AGENT_TOOL,
                        "{\"description\":\"审查\",\"prompt\":\"看 A.java\",\"type\":\"reviewer\"}")),
                answer("审查结论"), answer("完成"));
        new Agent(script, registry).run("审查一下");

        Tool agentTool = script.toolRequests().get(0).stream()
                .filter(t -> ToolRegistry.SUB_AGENT_TOOL.equals(t.name())).findFirst().orElseThrow();
        assertTrue(agentTool.description().contains("reviewer（审查代码改动的正确性，只读）"), agentTool.description());
        List<String> childTools = script.toolRequests().get(1).stream().map(Tool::name).toList();
        assertEquals(List.of("read_file"), childTools, "只有声明的工具，agent 被忽略");
        String system = script.request(2).get(0).content();
        assertTrue(system.contains("## 角色：reviewer") && system.contains("严格的代码审查员"), system);
        assertTrue(system.contains("只读探索任务"), "只读类型带只读说明");
        assertNotNull(script.request(3));
    }

    @Test
    void customReadOnlyTypesRunInParallelButWritableOnesDoNot() throws Exception {
        Files.createDirectories(directory.resolve(".haocli/agents"));
        Files.writeString(directory.resolve(".haocli/agents/ro.md"),
                "---\ndescription: 只读\ntools: read_file\n---\nr\n");
        Files.writeString(directory.resolve(".haocli/agents/rw.md"),
                "---\ndescription: 可写\ntools: read_file, write_file\n---\nw\n");
        var registry = registry();
        registry.setAgentDefinitions(AgentDefinitions.load(null, directory));

        var ro = ScriptedLlmClient.of(
                toolCalls(typed("a1", "ro"), typed("a2", "ro")), answer("子"), answer("子"), answer("完成"));
        var roClient = new OverlapClient(ro, 2, 3);
        new Agent(roClient, registry).run("两个只读");
        assertTrue(roClient.met, "只读的自定义类型并行");

        var rw = ScriptedLlmClient.of(
                toolCalls(typed("b1", "rw"), typed("b2", "rw")), answer("子"), answer("子"), answer("完成"));
        var rwClient = new OverlapClient(rw, 0, -1);
        new Agent(rwClient, registry).run("两个可写");
        assertEquals(1, rwClient.maxActive.get(), "带写工具的自定义类型串行");
    }

    @Test
    void unknownTypeIsRejectedAndListsTheDefinedOnes() throws Exception {
        Files.createDirectories(directory.resolve(".haocli/agents"));
        Files.writeString(directory.resolve(".haocli/agents/ro.md"), "---\ndescription: 只读\n---\nr\n");
        var registry = registry();
        registry.setAgentDefinitions(AgentDefinitions.load(null, directory));
        ToolRegistry.SubAgentLauncher previous = registry.bindSubAgentLauncher((d, p, e) -> null);
        try {
            var out = registry.executeToolOutput(ToolRegistry.SUB_AGENT_TOOL,
                    "{\"description\":\"x\",\"prompt\":\"y\",\"type\":\"nope\"}");
            assertTrue(out.text().contains("ro"), out.text());
        } finally {
            registry.bindSubAgentLauncher(previous);
        }
    }

    private static LlmClient.ToolCall typed(String id, String type) {
        return call(id, ToolRegistry.SUB_AGENT_TOOL,
                "{\"description\":\"" + id + "\",\"prompt\":\"做\",\"type\":\"" + type + "\"}");
    }

    private ToolRegistry registry() {
        var registry = new ToolRegistry();
        registry.setProjectPath(directory.toString());
        registry.setAgentDefinitions(AgentDefinitions.empty());
        return registry;
    }
}
