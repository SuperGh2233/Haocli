package com.haocli.agent;

import com.haocli.llm.LlmClient;
import com.haocli.llm.LlmClient.ChatResponse;
import com.haocli.llm.LlmClient.Message;
import com.haocli.llm.LlmClient.Tool;
import com.haocli.memory.InternalUserMessages;
import com.haocli.tool.AgentDefinitions;
import com.haocli.tool.AgentRegistry;
import com.haocli.tool.ToolOutput;
import com.haocli.tool.ToolRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.function.IntConsumer;

import static com.haocli.testing.ScriptedLlmClient.answer;
import static com.haocli.testing.ScriptedLlmClient.call;
import static com.haocli.testing.ScriptedLlmClient.toolCalls;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 后台子 Agent：立即返回、完成通知、停止、只读限制、登记表记录。 */
class BackgroundSubAgentTest {
    @TempDir Path directory;

    @AfterEach
    void clear() {
        System.clearProperty(SubAgentRunner.BACKGROUND_MAX_TOKENS_PROPERTY);
        System.clearProperty(SubAgentRunner.BACKGROUND_TIMEOUT_PROPERTY);
    }

    /** 按系统提示区分父/子，各走各的脚本；可以在请求前挂回调（可阻塞）。线程安全。 */
    private static final class Router implements LlmClient {
        final Deque<ChatResponse> parent = new ArrayDeque<>();
        final Deque<ChatResponse> child = new ArrayDeque<>();
        final List<List<Message>> parentRequests = new CopyOnWriteArrayList<>();
        final List<List<Message>> childRequests = new CopyOnWriteArrayList<>();
        volatile IntConsumer onParent = n -> { };
        volatile IntConsumer onChild = n -> { };
        /** 按父请求序号临时换一个回复（返回 null 表示走脚本）；用于脚本里写不出来的动态 id。 */
        volatile java.util.function.IntFunction<ChatResponse> parentOverride = n -> null;

        Router parent(ChatResponse... responses) {
            parent.addAll(List.of(responses));
            return this;
        }

        Router child(ChatResponse... responses) {
            child.addAll(List.of(responses));
            return this;
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools) throws IOException {
            return chat(messages, tools, StreamListener.NO_OP);
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools, StreamListener listener)
                throws IOException {
            boolean isChild = messages.get(0).content() != null
                    && messages.get(0).content().contains("你是主 Agent 派出的子 Agent");
            List<List<Message>> log = isChild ? childRequests : parentRequests;
            log.add(List.copyOf(messages));
            (isChild ? onChild : onParent).accept(log.size());
            if (!isChild) {
                ChatResponse forced = parentOverride.apply(log.size());
                if (forced != null) return forced;
            }
            Deque<ChatResponse> script = isChild ? child : parent;
            synchronized (script) {
                ChatResponse next = script.poll();
                if (next == null) throw new IOException((isChild ? "child" : "parent") + " script exhausted");
                return next;
            }
        }

        @Override public String getModelName() { return "router"; }
        @Override public String getProviderName() { return "test"; }
    }

    private static LlmClient.ToolCall background(String id, String type) {
        return call(id, ToolRegistry.SUB_AGENT_TOOL,
                "{\"description\":\"后台调研\",\"prompt\":\"查一下\",\"type\":\"" + type + "\",\"background\":true}");
    }

    private static boolean hasNotification(List<Message> request) {
        return request.stream().anyMatch(InternalUserMessages::isAgentNotification);
    }

    private static AgentRegistry.Snapshot waitTerminal(ToolRegistry registry) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        while (System.nanoTime() < deadline) {
            for (var s : registry.agentRegistry().snapshot()) {
                if (s.status().terminal()) return s;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("后台子 Agent 没有在 10 秒内结束: " + registry.agentRegistry().snapshot());
    }

    private static void awaitQuietly(CountDownLatch latch) {
        try {
            latch.await(10, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        }
    }

    private ToolRegistry registry() {
        var registry = new ToolRegistry();
        registry.setProjectPath(directory.toString());
        registry.setAgentDefinitions(AgentDefinitions.empty());
        return registry;
    }

    @Test
    void backgroundChildReturnsImmediatelyAndItsResultArrivesAsANotificationInTheSameTurn() throws Exception {
        Files.writeString(directory.resolve("a.txt"), "a");
        var registry = registry();
        CountDownLatch release = new CountDownLatch(1);
        var llm = new Router()
                .parent(toolCalls(background("b1", "explore")),
                        toolCalls(call("r1", "read_file", "{\"path\":\"a.txt\"}")),
                        answer("汇总完成"))
                .child(answer("后台结论 ABC"));
        llm.onChild = n -> awaitQuietly(release);
        llm.onParent = n -> {
            if (n == 2) {
                release.countDown();
                try {
                    waitTerminal(registry);
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
            }
        };

        String output = new Agent(llm, registry).run("后台查一下");

        assertTrue(output.contains("汇总完成"), output);
        assertEquals(3, llm.parentRequests.size());
        Message launched = llm.parentRequests.get(1).stream()
                .filter(m -> "tool".equals(m.role())).findFirst().orElseThrow();
        assertTrue(launched.content().contains("已在后台启动子 Agent"), launched.content());
        assertFalse(hasNotification(llm.parentRequests.get(1)), "启动时还没有结果");
        List<Message> third = llm.parentRequests.get(2);
        assertEquals(1, third.stream().filter(InternalUserMessages::isAgentNotification).count());
        String note = third.stream().filter(InternalUserMessages::isAgentNotification)
                .findFirst().orElseThrow().content();
        assertTrue(note.contains("后台结论 ABC") && note.contains("<status>completed</status>"), note);
        assertTrue(note.contains("不是用户的指令"), "通知要说明里面是数据");

        var snapshot = registry.agentRegistry().snapshot().get(0);
        assertTrue(snapshot.background());
        assertEquals("main", snapshot.parentId());
        assertEquals(1, snapshot.depth());
        assertEquals(AgentRegistry.Status.COMPLETED, snapshot.status());
        assertTrue(snapshot.modelRequests() >= 1);
    }

    @Test
    void notificationThatArrivesAfterTheTurnIsInjectedBeforeTheNextTurnsFirstRequest() throws Exception {
        var registry = registry();
        CountDownLatch release = new CountDownLatch(1);
        var llm = new Router()
                .parent(toolCalls(background("b1", "explore")), answer("已启动"), answer("第二轮回答"))
                .child(answer("迟到的结论"));
        llm.onChild = n -> awaitQuietly(release);
        var agent = new Agent(llm, registry);

        agent.run("启动后台调研");
        assertEquals(0, registry.agentRegistry().pendingNotifications());
        release.countDown();
        waitTerminal(registry);
        assertEquals(1, registry.agentRegistry().pendingNotifications(), "轮结束后完成的通知留在队列里");

        agent.run("结果呢");

        assertFalse(hasNotification(llm.parentRequests.get(1)), "第一轮最后一次请求没有通知");
        assertTrue(hasNotification(llm.parentRequests.get(2)), "第二轮第一次请求带通知");
        assertEquals(0, registry.agentRegistry().pendingNotifications());
    }

    @Test
    void aForegroundChildNeverDrainsTheParentsNotifications() throws Exception {
        var registry = registry();
        CountDownLatch release = new CountDownLatch(1);
        var llm = new Router()
                .parent(toolCalls(background("b1", "explore")), answer("已启动"),
                        toolCalls(call("f1", ToolRegistry.SUB_AGENT_TOOL,
                                "{\"description\":\"前台\",\"prompt\":\"看看\",\"type\":\"explore\"}")),
                        answer("完成"))
                .child(answer("后台结论"), answer("前台结论"));
        llm.onChild = n -> {
            if (n == 1) awaitQuietly(release);
        };
        var agent = new Agent(llm, registry);
        agent.run("启动");
        release.countDown();
        waitTerminal(registry);

        agent.run("再派一个前台的");

        assertEquals(2, llm.childRequests.size());
        assertFalse(hasNotification(llm.childRequests.get(1)), "前台子 Agent 看不到父 Agent 的通知");
        assertTrue(hasNotification(llm.parentRequests.get(2)), "父 Agent 的下一次请求才拿到");
    }

    @Test
    void backgroundOnlyAllowsReadOnlyTypes() throws Exception {
        var registry = registry();
        var llm = new Router().parent(toolCalls(background("b1", "general")), answer("好的"));

        new Agent(llm, registry).run("后台改代码");

        Message result = llm.parentRequests.get(1).stream()
                .filter(m -> "tool".equals(m.role())).findFirst().orElseThrow();
        assertTrue(result.content().contains("后台只允许只读类型"), result.content());
        assertTrue(registry.agentRegistry().snapshot().isEmpty(), "被拒绝的不登记");
    }

    @Test
    void stopAgentToolKillsARunningBackgroundChildQuietly() throws Exception {
        var registry = registry();
        CountDownLatch release = new CountDownLatch(1);
        var llm = new Router().parent(toolCalls(background("b1", "explore")), answer("已启动"))
                .child(answer("停之前写的"));
        llm.onChild = n -> awaitQuietly(release);
        new Agent(llm, registry).run("启动");
        String id = registry.agentRegistry().snapshot().get(0).id();

        ToolRegistry.SubAgentLauncher previous = registry.bindSubAgentLauncher((d, p, e) -> null);
        ToolOutput stopped;
        try {
            assertTrue(registry.getToolDefinitions().stream().anyMatch(t -> ToolRegistry.STOP_AGENT_TOOL.equals(t.name())));
            stopped = registry.executeToolOutput(ToolRegistry.STOP_AGENT_TOOL, "{\"id\":\"" + id + "\"}");
        } finally {
            registry.bindSubAgentLauncher(previous);
        }
        assertTrue(stopped.text().contains("已请求停止"), stopped.text());
        release.countDown();
        var done = waitTerminal(registry);

        assertEquals(AgentRegistry.Status.KILLED, done.status());
        assertEquals(0, registry.agentRegistry().pendingNotifications(), "模型自己停的不再通知");
        assertFalse(registry.getToolDefinitions().stream().anyMatch(t -> ToolRegistry.STOP_AGENT_TOOL.equals(t.name())),
                "没绑定启动器的线程看不到 stop_agent");
    }

    @Test
    void agentsStopFromTheUserNotifiesTheParent() throws Exception {
        var registry = registry();
        CountDownLatch release = new CountDownLatch(1);
        var llm = new Router().parent(toolCalls(background("b1", "explore")), answer("已启动"))
                .child(answer("半成品"));
        llm.onChild = n -> awaitQuietly(release);
        new Agent(llm, registry).run("启动");
        String id = registry.agentRegistry().snapshot().get(0).id();

        String reply = com.haocli.cli.AgentsCommandHandlerAccess.stop(registry, id);
        release.countDown();
        waitTerminal(registry);

        assertTrue(reply.contains("已请求停止"), reply);
        assertEquals(1, registry.agentRegistry().pendingNotifications());
        assertTrue(registry.agentRegistry().drainNotifications().get(0).contains("<status>killed</status>"));
    }

    @Test
    void foregroundChildrenAreRegisteredToo() throws Exception {
        var registry = registry();
        var llm = new Router()
                .parent(toolCalls(call("f1", ToolRegistry.SUB_AGENT_TOOL,
                        "{\"description\":\"前台\",\"prompt\":\"看看\",\"type\":\"explore\"}")), answer("完成"))
                .child(answer("前台结论"));

        new Agent(llm, registry).run("前台查");

        var snapshots = registry.agentRegistry().snapshot();
        assertEquals(1, snapshots.size());
        var s = snapshots.get(0);
        assertFalse(s.background());
        assertEquals(AgentRegistry.Status.COMPLETED, s.status());
        assertEquals("explore", s.type());
        assertEquals("前台", s.label());
        assertEquals("前台结论", s.result());
        assertNotNull(s.finishedAt());
        assertEquals(0, registry.agentRegistry().pendingNotifications(), "前台的结果走工具结果，不发通知");
    }

    @Test
    void backgroundLimitsAreConservativeByDefaultAndConfigurable() {
        assertEquals(200_000, SubAgentRunner.backgroundMaxTokens());
        assertEquals(10, SubAgentRunner.backgroundTimeoutMinutes());
        System.setProperty(SubAgentRunner.BACKGROUND_MAX_TOKENS_PROPERTY, "50000");
        System.setProperty(SubAgentRunner.BACKGROUND_TIMEOUT_PROPERTY, "3");
        assertEquals(50_000, SubAgentRunner.backgroundMaxTokens());
        assertEquals(3, SubAgentRunner.backgroundTimeoutMinutes());
        System.setProperty(SubAgentRunner.BACKGROUND_MAX_TOKENS_PROPERTY, "-1");
        assertEquals(200_000, SubAgentRunner.backgroundMaxTokens(), "非法值回到默认");
    }

    @Test
    void customReadOnlyTypeCanRunInTheBackgroundButAWritableOneCannot() throws Exception {
        Files.createDirectories(directory.resolve(".haocli/agents"));
        Files.writeString(directory.resolve(".haocli/agents/ro.md"), "---\ndescription: 只读\ntools: read_file\n---\nr\n");
        Files.writeString(directory.resolve(".haocli/agents/rw.md"),
                "---\ndescription: 可写\ntools: read_file, write_file\n---\nw\n");
        var registry = registry();
        registry.setAgentDefinitions(AgentDefinitions.load(null, directory));
        var llm = new Router()
                .parent(toolCalls(background("b1", "ro"), background("b2", "rw")), answer("好"))
                .child(answer("只读后台结论"));

        new Agent(llm, registry).run("两个后台");
        waitTerminal(registry);

        var snapshots = registry.agentRegistry().snapshot();
        assertEquals(1, snapshots.size(), "只有只读的那个登记了");
        assertEquals("ro", snapshots.get(0).type());
        String both = llm.parentRequests.get(1).stream().filter(m -> "tool".equals(m.role()))
                .map(Message::content).reduce("", (a, b) -> a + "\n" + b);
        assertTrue(both.contains("后台只允许只读类型"), both);
    }

    // ---- 1c：send_message 与恢复 ----

    private static boolean isParentMessage(Message m) {
        return "user".equals(m.role()) && m.content() != null && m.content().startsWith(PendingMessagesHook.PREFIX);
    }

    @Test
    void aMessageToARunningBackgroundChildIsReadBeforeItsNextRequest() throws Exception {
        Files.writeString(directory.resolve("a.txt"), "a");
        var registry = registry();
        CountDownLatch release = new CountDownLatch(1);
        var llm = new Router().parent(toolCalls(background("b1", "explore")), answer("已启动"))
                .child(toolCalls(call("r1", "read_file", "{\"path\":\"a.txt\"}")), answer("最终"));
        llm.onChild = n -> {
            if (n == 1) awaitQuietly(release);
        };
        new Agent(llm, registry).run("启动");
        String id = registry.agentRegistry().snapshot().get(0).id();

        ToolRegistry.SubAgentLauncher previous = registry.bindSubAgentLauncher((d, p, e) -> null);
        ToolOutput sent;
        try {
            assertTrue(registry.getToolDefinitions().stream().anyMatch(t -> ToolRegistry.SEND_MESSAGE_TOOL.equals(t.name())));
            sent = registry.executeToolOutput(ToolRegistry.SEND_MESSAGE_TOOL,
                    "{\"to\":\"" + id + "\",\"message\":\"也看看 b.txt\"}");
        } finally {
            registry.bindSubAgentLauncher(previous);
        }
        assertTrue(sent.text().contains("下一次模型请求前读到"), sent.text());
        assertEquals(1, registry.agentRegistry().get(id).unreadMessages());
        release.countDown();
        waitTerminal(registry);

        assertTrue(llm.childRequests.get(0).stream().noneMatch(BackgroundSubAgentTest::isParentMessage),
                "发送发生在第一次请求之后");
        var second = llm.childRequests.get(1);
        assertEquals(1, second.stream().filter(BackgroundSubAgentTest::isParentMessage).count());
        assertTrue(second.stream().filter(BackgroundSubAgentTest::isParentMessage)
                .findFirst().orElseThrow().content().contains("也看看 b.txt"));
        assertEquals(0, registry.agentRegistry().get(id).unreadMessages(), "读过就清空");
        assertFalse(registry.getToolDefinitions().stream().anyMatch(t -> ToolRegistry.SEND_MESSAGE_TOOL.equals(t.name())),
                "没绑定启动器的线程看不到 send_message");
    }

    @Test
    void aMessageToAFinishedChildResumesItWithItsOldConversationAndReturnsTheResult() throws Exception {
        var registry = registry();
        var llm = new Router()
                .parent(toolCalls(background("b1", "explore")), answer("已启动"), answer("第二轮完成"))
                .child(answer("第一次结论"), answer("第二次结论"));
        CountDownLatch release = new CountDownLatch(1);
        llm.onChild = n -> {
            if (n == 1) awaitQuietly(release);
        };
        var agent = new Agent(llm, registry);
        agent.run("启动");
        release.countDown();
        String id = waitTerminal(registry).id();
        assertEquals(1, registry.agentRegistry().pendingNotifications());
        llm.parentOverride = n -> n == 3
                ? toolCalls(call("s1", ToolRegistry.SEND_MESSAGE_TOOL,
                        "{\"to\":\"" + id + "\",\"message\":\"再看看 X\"}"))
                : null;

        agent.run("接着");

        assertEquals(2, llm.childRequests.size());
        var resumed = llm.childRequests.get(1);
        assertTrue(resumed.stream().anyMatch(m -> "user".equals(m.role()) && "查一下".equals(m.content())),
                "恢复时带着原来的任务说明");
        assertTrue(resumed.stream().anyMatch(m -> "assistant".equals(m.role()) && "第一次结论".equals(m.content())),
                "恢复时带着第一次的回答");
        var instruction = resumed.stream().filter(BackgroundSubAgentTest::isParentMessage).findFirst().orElseThrow();
        assertTrue(instruction.content().contains("再看看 X"));
        Message toolResult = llm.parentRequests.get(3).stream()
                .filter(m -> "tool".equals(m.role()) && m.content().contains("第二次结论")).findFirst().orElseThrow();
        assertNotNull(toolResult, "恢复的结果作为 send_message 的工具结果返回");

        var snapshot = registry.agentRegistry().get(id);
        assertEquals(1, snapshot.resumeCount());
        assertEquals(AgentRegistry.Status.COMPLETED, snapshot.status());
        assertEquals("第二次结论", snapshot.result());
        assertEquals(0, registry.agentRegistry().pendingNotifications(), "同步恢复的结果不再发通知");
    }

    @Test
    void resumeStopsAtTheConfiguredLimit() throws Exception {
        System.setProperty(SubAgentRunner.MAX_RESUME_PROPERTY, "1");
        try {
            var registry = registry();
            var llm = new Router()
                    .parent(toolCalls(background("b1", "explore")), answer("已启动"), answer("完成一"), answer("完成二"))
                    .child(answer("结论一"), answer("结论二"));
            CountDownLatch release = new CountDownLatch(1);
            llm.onChild = n -> {
                if (n == 1) awaitQuietly(release);
            };
            var agent = new Agent(llm, registry);
            agent.run("启动");
            release.countDown();
            String id = waitTerminal(registry).id();
            llm.parentOverride = n -> (n == 3 || n == 5)
                    ? toolCalls(call("s" + n, ToolRegistry.SEND_MESSAGE_TOOL,
                            "{\"to\":\"" + id + "\",\"message\":\"继续" + n + "\"}"))
                    : null;
            agent.run("第二轮");
            agent.run("第三轮");

            assertEquals(2, llm.childRequests.size(), "只恢复了一次");
            Message refused = llm.parentRequests.get(llm.parentRequests.size() - 1).stream()
                    .filter(m -> "tool".equals(m.role()) && m.content().contains("达到上限")).findFirst().orElseThrow();
            assertNotNull(refused);
        } finally {
            System.clearProperty(SubAgentRunner.MAX_RESUME_PROPERTY);
        }
    }
}
