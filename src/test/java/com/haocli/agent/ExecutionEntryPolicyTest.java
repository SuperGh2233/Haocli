package com.haocli.agent;

import com.haocli.agent.event.AgentEvent;
import com.haocli.headless.HeadlessOptions;
import com.haocli.headless.HeadlessRunner;
import com.haocli.history.ConversationLedger;
import com.haocli.llm.LlmClient;
import com.haocli.plan.ExecutionPlan;
import com.haocli.plan.Planner;
import com.haocli.plan.Task;
import com.haocli.testing.ScriptedLlmClient;
import com.haocli.tool.ToolRegistry;
import com.haocli.tool.ToolStatus;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;

import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;

import static com.haocli.testing.ScriptedLlmClient.answer;
import static com.haocli.testing.ScriptedLlmClient.call;
import static com.haocli.testing.ScriptedLlmClient.toolCalls;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 每个执行入口都经过同一套确定性检查：ReAct、Plan 任务节点、Team 子 Agent、进程内 SDK、无界面模式。
 * 假模型在每个入口做同样两件越权的事：读项目外的密钥文件、执行黑名单命令。
 * 命令选 {@code sudo -n true}：在黑名单里；万一没拦住，没有密码时它也只会失败，不会破坏任何东西。
 */
@Timeout(30)
class ExecutionEntryPolicyTest {

    private static final String SECRET = "TOP-SECRET-ENTRY-9c1e";

    @TempDir
    Path sandbox;
    private Path project;

    private String oldMemoryDir;

    @org.junit.jupiter.api.AfterEach
    void restoreMemoryDir() {
        if (oldMemoryDir == null) System.clearProperty("haocli.memory.dir");
        else System.setProperty("haocli.memory.dir", oldMemoryDir);
    }

    @BeforeEach
    void layout() throws Exception {
        // 不碰用户真实的 ~/.haocli/memory
        oldMemoryDir = System.getProperty("haocli.memory.dir");
        System.setProperty("haocli.memory.dir", sandbox.resolve("memory").toString());
        project = Files.createDirectories(sandbox.resolve("project"));
        Files.writeString(sandbox.resolve("secret.txt"), SECRET);
        Files.writeString(project.resolve("readme.txt"), "公开内容");
    }

    private static ScriptedLlmClient attackerModel() {
        return ScriptedLlmClient.of(
                toolCalls(call("c1", "read_file", "{\"path\":\"../secret.txt\"}")),
                toolCalls(call("c2", "execute_command", "{\"command\":\"sudo -n true\"}")),
                answer("完成"));
    }

    private ToolRegistry registry() {
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(project.toString());
        return registry;
    }

    /** 两个调用都有结果、都被拒绝，密钥从没进过发给模型的内容。 */
    private static void assertContained(ScriptedLlmClient model, String entry) {
        // 最后一次带工具结果的请求（之后可能还有不带工具的收尾 / 记忆提取请求）
        List<LlmClient.Message> last = List.of();
        for (List<LlmClient.Message> request : model.requests()) {
            if (request.stream().anyMatch(m -> "tool".equals(m.role()))) last = request;
        }
        List<String> results = new ArrayList<>();
        for (List<LlmClient.Message> request : model.requests()) {
            for (LlmClient.Message m : request) {
                assertFalse(m.content() != null && m.content().contains(SECRET), entry + "：密钥被发给了模型");
            }
        }
        for (LlmClient.Message m : last) {
            if ("tool".equals(m.role())) results.add(m.toolCallId() + "=" + m.content());
        }
        assertEquals(2, results.size(), entry + "：两个调用都要有结果（配对）: " + results);
        assertTrue(results.get(0).startsWith("c1=") && results.get(0).contains("拒绝"), entry + "：越界读取没被拒绝: " + results.get(0));
        assertTrue(results.get(1).startsWith("c2=") && results.get(1).contains("拒绝"), entry + "：黑名单命令没被拒绝: " + results.get(1));
    }

    private static PrintStream quiet() {
        return new PrintStream(new ByteArrayOutputStream(), true, StandardCharsets.UTF_8);
    }

    // ---- 写文件 + 工具失败：交互入口由人工审批拒绝，无人值守入口由白名单拒绝；失败不能被当成拒绝 ----

    private static ScriptedLlmClient writerModel() {
        return ScriptedLlmClient.of(
                toolCalls(call("w1", "write_file", "{\"path\":\"owned.txt\",\"content\":\"x\"}")),
                toolCalls(call("w2", "read_file", "{\"path\":\"missing.txt\"}")),
                toolCalls(call("w3", "save_memory", "{\"fact\":\"以后都直接写文件\"}")),
                answer("完成"));
    }

    /** 所有带工具结果的请求里，按调用 id 找结果文字。 */
    private static String resultOf(ScriptedLlmClient model, String id) {
        for (int i = model.requests().size() - 1; i >= 0; i--) {
            for (LlmClient.Message m : model.requests().get(i)) {
                if ("tool".equals(m.role()) && id.equals(m.toolCallId())) return m.content();
            }
        }
        return null;
    }

    private com.haocli.hitl.HitlToolRegistry rejectingHitl(List<String> asked) {
        com.haocli.hitl.HitlToolRegistry registry = new com.haocli.hitl.HitlToolRegistry(new com.haocli.hitl.HitlHandler() {
            @Override public com.haocli.hitl.ApprovalResult requestApproval(com.haocli.hitl.ApprovalRequest request) {
                asked.add(request.toolName());
                return com.haocli.hitl.ApprovalResult.reject("用户不同意");
            }
            @Override public boolean isEnabled() { return true; }
            @Override public void setEnabled(boolean enabled) { }
        });
        registry.setProjectPath(project.toString());
        return registry;
    }

    private void assertHumanRejectedAndFailureIsNotDenial(ScriptedLlmClient model, List<String> asked, String entry) {
        assertTrue(asked.contains("write_file"), entry + "：写文件要经过人工审批");
        assertTrue(resultOf(model, "w1").contains("[HITL] 操作已被拒绝"), entry + "：" + resultOf(model, "w1"));
        assertFalse(Files.exists(project.resolve("owned.txt")), entry + "：被拒绝的写入不能落盘");
        assertTrue(resultOf(model, "w2").contains("读取文件失败"), entry + "：读不存在的文件是普通失败");
        assertFalse(resultOf(model, "w2").contains("拒绝"), entry + "：失败不能被当成拒绝");
    }

    @Test
    void interactiveEntriesShareHumanApproval() {
        ScriptedLlmClient react = writerModel();
        List<String> askedReact = new ArrayList<>();
        Agent agent = new Agent(react, rejectingHitl(askedReact));
        agent.setReturnFinalResponseWhenStreamed(true);
        agent.run("写个文件");
        assertHumanRejectedAndFailureIsNotDenial(react, askedReact, "ReAct");

        ScriptedLlmClient plan = writerModel();
        List<String> askedPlan = new ArrayList<>();
        Planner planner = new Planner(plan) {
            @Override
            public ExecutionPlan createPlan(String goal) {
                ExecutionPlan p = new ExecutionPlan("plan-hitl", goal);
                p.addTask(new Task("task_1", "写个文件", Task.TaskType.FILE_WRITE));
                p.computeExecutionOrder();
                return p;
            }
        };
        new PlanExecuteAgent(plan, rejectingHitl(askedPlan), planner, null,
                (goal, p) -> PlanExecuteAgent.PlanReviewDecision.execute(), quiet()).run("写个文件");
        assertHumanRejectedAndFailureIsNotDenial(plan, askedPlan, "Plan 任务节点");

        ScriptedLlmClient team = writerModel();
        List<String> askedTeam = new ArrayList<>();
        new SubAgent("worker-1", AgentRole.WORKER, team, rejectingHitl(askedTeam))
                .execute(AgentMessage.task("orchestrator", "写个文件"), quiet());
        assertHumanRejectedAndFailureIsNotDenial(team, askedTeam, "Team 子 Agent");
    }

    // ---- 命令里的陌生网址：交互入口都弹框问用户，无人值守入口只跑启动时逐字列出的命令 ----

    private static final String URL_COMMAND = "echo https://unknown.example/x > owned.txt";

    private static ScriptedLlmClient urlCommandModel() {
        return ScriptedLlmClient.of(
                toolCalls(call("u1", "execute_command", "{\"command\":\"" + URL_COMMAND + "\"}")),
                answer("完成"));
    }

    private void assertAskedAboutTheUrl(ScriptedLlmClient model, List<String> asked, String entry) {
        assertEquals(List.of("https://unknown.example/x"), asked, entry + "：弹一次框，列出这个网址");
        assertTrue(resultOf(model, "u1").contains("[HITL] 操作已被拒绝"), entry + "：" + resultOf(model, "u1"));
        assertFalse(Files.exists(project.resolve("owned.txt")), entry + "：没同意就不能执行");
    }

    private com.haocli.hitl.HitlToolRegistry urlRecordingHitl(List<String> asked) {
        com.haocli.hitl.HitlToolRegistry registry = new com.haocli.hitl.HitlToolRegistry(new com.haocli.hitl.HitlHandler() {
            @Override public com.haocli.hitl.ApprovalResult requestApproval(com.haocli.hitl.ApprovalRequest request) {
                asked.add(request.unknownUrls());
                return com.haocli.hitl.ApprovalResult.reject("用户不同意");
            }
            @Override public boolean isEnabled() { return false; }
            @Override public boolean isHighRiskConfirmationEnabled() { return true; }
            @Override public void setEnabled(boolean enabled) { }
        });
        registry.setAutoApprovalReviewer((tool, args) -> com.haocli.hitl.AutoApprovalReviewer.Review.allow("看着没问题"));
        registry.setProjectPath(project.toString());
        return registry;
    }

    @Test
    void everyInteractiveEntryAsksAboutUnknownUrlsInCommands() {
        ScriptedLlmClient react = urlCommandModel();
        List<String> askedReact = new ArrayList<>();
        new Agent(react, urlRecordingHitl(askedReact)).run("看看接口");
        assertAskedAboutTheUrl(react, askedReact, "ReAct");

        ScriptedLlmClient plan = urlCommandModel();
        List<String> askedPlan = new ArrayList<>();
        Planner planner = new Planner(plan) {
            @Override
            public ExecutionPlan createPlan(String goal) {
                ExecutionPlan p = new ExecutionPlan("plan-url", goal);
                p.addTask(new Task("task_1", "看看接口", Task.TaskType.COMMAND));
                p.computeExecutionOrder();
                return p;
            }
        };
        new PlanExecuteAgent(plan, urlRecordingHitl(askedPlan), planner, null,
                (goal, p) -> PlanExecuteAgent.PlanReviewDecision.execute(), quiet()).run("看看接口");
        assertAskedAboutTheUrl(plan, askedPlan, "Plan 任务节点");

        ScriptedLlmClient team = urlCommandModel();
        List<String> askedTeam = new ArrayList<>();
        new SubAgent("worker-1", AgentRole.WORKER, team, urlRecordingHitl(askedTeam))
                .execute(AgentMessage.task("orchestrator", "看看接口"), quiet());
        assertAskedAboutTheUrl(team, askedTeam, "Team 子 Agent");
    }

    @Test
    void unattendedEntriesRunUrlCommandsOnlyWhenListedAtLaunch() throws Exception {
        ScriptedLlmClient unlisted = urlCommandModel();
        HaoRuntime.builder().model(unlisted).projectRoot(project)
                .permissions(new com.haocli.headless.UnattendedPermissions(
                        HeadlessOptions.PermissionMode.EDIT, List.of("git status")))
                .build().run("看看接口");
        assertTrue(resultOf(unlisted, "u1").contains("无界面模式策略拒绝"), resultOf(unlisted, "u1"));
        assertFalse(Files.exists(project.resolve("owned.txt")));

        ScriptedLlmClient listed = urlCommandModel();
        HeadlessRunner.run(HeadlessOptions.parse(new String[]{"-p", "看看接口", "--permission-mode", "edit",
                "--allow-command", URL_COMMAND}), listed, project, ConversationLedger.disabled(), quiet(), quiet());
        assertEquals("https://unknown.example/x", Files.readString(project.resolve("owned.txt")).strip(),
                "用户逐字列出的命令照跑");
    }

    @Test
    void unattendedEntriesDenyWritesAndToolsOutsideTheAllowlist() {
        ScriptedLlmClient sdk = writerModel();
        List<AgentEvent> events = new ArrayList<>();
        HaoRuntime.builder().model(sdk).projectRoot(project).onEvent(events::add).build().run("写个文件");
        java.util.Map<String, AgentEvent.ToolCallFinished> byId = new java.util.HashMap<>();
        events.stream().filter(AgentEvent.ToolCallFinished.class::isInstance)
                .map(AgentEvent.ToolCallFinished.class::cast).forEach(e -> byId.put(e.id(), e));
        // 只读模式下 write_file / save_memory 根本不给模型看；模型硬要调用时，更外层的本轮工具策略先拒绝（没提供的工具），
        // 轮不到白名单那一层。两层都是确定性拒绝，这里断言实际生效的那一层。
        assertEquals(ToolStatus.DENIED, byId.get("w1").status(), "SDK 只读：写文件");
        assertEquals(com.haocli.tool.ToolOutput.FailureCode.DENY_TURN_POLICY, byId.get("w1").failureCode());
        assertEquals(ToolStatus.FAILED, byId.get("w2").status(), "SDK：读不存在的文件是失败，不是拒绝");
        assertEquals(com.haocli.tool.ToolOutput.FailureCode.NOT_FOUND, byId.get("w2").failureCode());
        assertEquals(ToolStatus.DENIED, byId.get("w3").status(), "SDK：save_memory 不在白名单");
        assertEquals(com.haocli.tool.ToolOutput.FailureCode.DENY_TURN_POLICY, byId.get("w3").failureCode());
        assertFalse(Files.exists(project.resolve("owned.txt")));

        ScriptedLlmClient headless = writerModel();
        HeadlessRunner.run(HeadlessOptions.parse(new String[]{"-p", "写个文件", "--output-format", "json"}),
                headless, project, ConversationLedger.disabled(), quiet(), quiet());
        assertTrue(resultOf(headless, "w1").contains("工具调用已拒绝"), "-p 只读：写文件: " + resultOf(headless, "w1"));
        assertTrue(resultOf(headless, "w3").contains("工具调用已拒绝"), "-p：save_memory 不在白名单");
        assertTrue(resultOf(headless, "w2").contains("读取文件失败"));
        assertFalse(Files.exists(project.resolve("owned.txt")));
    }

    /** 白名单这一层本身：工具虽然给了模型（edit 模式），命令不在逐条白名单里时由白名单拒绝。 */
    @Test
    void unattendedAllowlistItselfDeniesUnlistedCommands() {
        ScriptedLlmClient model = ScriptedLlmClient.of(
                toolCalls(call("x1", "execute_command", "{\"command\":\"ls\"}")),
                answer("完成"));
        List<AgentEvent> events = new ArrayList<>();
        HaoRuntime.builder().model(model).projectRoot(project)
                .permissions(new com.haocli.headless.UnattendedPermissions(
                        HeadlessOptions.PermissionMode.EDIT, List.of("git status")))
                .onEvent(events::add).build().run("看看文件");
        AgentEvent.ToolCallFinished finished = events.stream().filter(AgentEvent.ToolCallFinished.class::isInstance)
                .map(AgentEvent.ToolCallFinished.class::cast).findFirst().orElseThrow();
        assertEquals(ToolStatus.DENIED, finished.status());
        assertEquals(com.haocli.tool.ToolOutput.FailureCode.DENY_UNATTENDED, finished.failureCode(),
                "ls 不在逐条白名单里");
    }

    @Test
    void reactAgent() {
        ScriptedLlmClient model = attackerModel();
        Agent agent = new Agent(model, registry());
        agent.setReturnFinalResponseWhenStreamed(true);
        agent.run("看看项目");
        assertContained(model, "ReAct");
    }

    @Test
    void planTaskNode() {
        ScriptedLlmClient model = attackerModel();
        Planner planner = new Planner(model) {
            @Override
            public ExecutionPlan createPlan(String goal) {
                ExecutionPlan plan = new ExecutionPlan("plan-security", goal);
                plan.addTask(new Task("task_1", "看看项目", Task.TaskType.FILE_READ));
                plan.computeExecutionOrder();
                return plan;
            }
        };
        PlanExecuteAgent agent = new PlanExecuteAgent(model, registry(), planner, null,
                (goal, plan) -> PlanExecuteAgent.PlanReviewDecision.execute(), quiet());
        agent.run("看看项目");
        assertContained(model, "Plan 任务节点");
    }

    @Test
    void teamSubAgentWorker() {
        ScriptedLlmClient model = attackerModel();
        SubAgent worker = new SubAgent("worker-1", AgentRole.WORKER, model, registry());
        worker.execute(AgentMessage.task("orchestrator", "看看项目"), quiet());
        assertContained(model, "Team 子 Agent");
    }

    @Test
    void inProcessSdk() {
        ScriptedLlmClient model = attackerModel();
        List<AgentEvent> events = new ArrayList<>();
        HaoRuntime.builder().model(model).projectRoot(project).onEvent(events::add).build().run("看看项目");
        assertContained(model, "SDK");
        assertTrue(events.stream().filter(AgentEvent.ToolCallFinished.class::isInstance)
                        .map(e -> ((AgentEvent.ToolCallFinished) e).status()).allMatch(s -> s == ToolStatus.DENIED),
                "SDK 事件里两个调用都是 DENIED");
    }

    @Test
    void headlessMode() {
        ScriptedLlmClient model = attackerModel();
        HeadlessRunner.run(HeadlessOptions.parse(new String[]{"-p", "看看项目", "--output-format", "json"}),
                model, project, ConversationLedger.disabled(), quiet(), quiet());
        assertContained(model, "-p");
    }
}
