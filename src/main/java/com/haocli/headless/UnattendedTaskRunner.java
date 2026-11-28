package com.haocli.headless;

import com.haocli.agent.Agent;
import com.haocli.agent.RunLimits;
import com.haocli.agent.event.AgentEvent;
import com.haocli.agent.event.AgentEventListener;
import com.haocli.history.ConversationLedger;
import com.haocli.llm.LlmClient;
import com.haocli.runtime.CancellationContext;
import com.haocli.runtime.task.DurableTask;
import com.haocli.runtime.task.TaskExecution;
import com.haocli.runtime.task.TaskRunner;
import com.haocli.tool.CommandSandboxMode;
import com.haocli.tool.CommandSandboxStatus;
import com.haocli.tool.ToolOutput;
import com.haocli.tool.ToolStatus;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Supplier;

import static com.haocli.runtime.task.TaskExecution.*;

/**
 * Runtime API（{@code serve --http}）和后台任务的执行器：每个任务一个新 Agent，
 * 工具按 {@link UnattendedPermissions} 白名单放行，渲染器静默，结果取本轮事件里的原始回答。
 *
 * <p>取代原来 {@code Main.runHeadlessTask} 里的裸 {@code ToolRegistry}（没有审批也没有白名单）。
 * 结果改从 {@link AgentEvent.TurnFinished} 取：原来直接用 {@code agent.run()} 的返回值，
 * 真实模型流式输出时返回值是空串，调用方拿不到回答。
 */
public final class UnattendedTaskRunner implements TaskRunner {

    private final Supplier<LlmClient> llm;
    private final Path projectDir;
    private final UnattendedPermissions permissions;
    private final Path historyHome;
    private final RunLimits limits;
    private final CommandSandboxMode sandboxMode;

    /**
     * 上限用无人值守默认值（50 次请求、200 万 Token、30 分钟），环境变量 {@code HAOCLI_UNATTENDED_*} 可改。
     *
     * @param llm         每个任务开始时取当前模型（交互会话里切换模型后，新任务跟着变）
     * @param historyHome 会话记录所在的用户目录；null 表示不记录
     */
    public UnattendedTaskRunner(Supplier<LlmClient> llm, Path projectDir, UnattendedPermissions permissions,
                                Path historyHome) {
        this(llm, projectDir, permissions, historyHome, RunLimits.unattendedFromEnvironment());
    }

    /** @param limits 每个任务的上限；null 时用无人值守默认值 */
    public UnattendedTaskRunner(Supplier<LlmClient> llm, Path projectDir, UnattendedPermissions permissions,
                                Path historyHome, RunLimits limits) {
        this.llm = Objects.requireNonNull(llm, "llm");
        this.projectDir = realPath(projectDir);
        this.permissions = permissions == null ? UnattendedPermissions.READ_ONLY : permissions;
        this.historyHome = historyHome;
        this.limits = limits == null ? RunLimits.unattendedFromEnvironment() : limits;
        this.sandboxMode = CommandSandboxMode.fromConfiguration();
    }

    public UnattendedPermissions permissions() {
        return permissions;
    }

    public RunLimits limits() {
        return limits;
    }

    @Override
    public String run(String prompt) {
        return run(prompt, AgentEventListener.NONE);
    }

    /** 和 {@link #run(String)} 一样，另外把本轮每个事件转给 {@code events}（Runtime API 写进事件流）。 */
    @Override
    public String run(String prompt, AgentEventListener events) {
        AgentEventListener forward = events == null ? AgentEventListener.NONE : events;
        Agent agent = newAgent(newRegistry(CommandSandboxMode.fromConfiguration()), limits);
        AtomicReference<AgentEvent.TurnFinished> finished = new AtomicReference<>();
        agent.setEventListener(event -> {
            if (event instanceof AgentEvent.TurnFinished turnFinished) {
                finished.set(turnFinished);
            }
            forward.onEvent(event);
        });
        String returned = agent.run(prompt);
        AgentEvent.TurnFinished result = finished.get();
        if (result == null || result.answer() == null) {
            return returned == null ? "" : returned;
        }
        return result.answer();
    }

    @Override
    public String recoveryScope() {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            for (String part : List.of(projectDir.toString(), permissions.mode().name(), sandboxMode.name())) {
                digest.update(part.getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
            }
            permissions.allowedCommands().stream().sorted().distinct().forEach(command -> {
                digest.update(command.getBytes(StandardCharsets.UTF_8));
                digest.update((byte) 0);
            });
            return HexFormat.of().formatHex(digest.digest());
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    @Override
    public String run(DurableTask task, TaskExecution execution) {
        return run(task, execution, AgentEventListener.NONE);
    }

    @Override
    public String run(DurableTask task, TaskExecution execution, AgentEventListener events) {
        Checkpoint saved = execution.checkpoint();
        RunLimits remaining = remainingLimits(saved, task.startedAt());
        HeadlessToolRegistry registry = newRegistry(sandboxMode);
        registry.trackTaskEffects(saved.completedEffects());
        Agent agent = newAgent(registry, remaining);
        boolean readOnly = permissions.mode() == HeadlessOptions.PermissionMode.READ_ONLY
                && permissions.allowedCommands().isEmpty();
        Attempt attempt = new Attempt(execution, saved, agent, registry, readOnly);
        AgentEventListener forward = events == null ? AgentEventListener.NONE : events;
        agent.setEventListener(event -> {
            attempt.observe(event);
            forward.onEvent(event);
        });
        var cancellation = CancellationContext.startIsolatedRun();
        try {
            agent.runCheckpointed(task.prompt(), task.id(), saved.messages(), attempt::checkpoint);
            return attempt.finish();
        } finally {
            CancellationContext.clear(cancellation);
        }
    }

    private RunLimits remainingLimits(Checkpoint checkpoint, Instant startedAt) {
        int requests = limits.maxModelRequests() - checkpoint.modelRequests();
        long tokens = limits.maxTotalTokens() - checkpoint.tokens();
        Duration time = limits.timeout() == null ? null : limits.timeout().minus(Duration.between(startedAt, Instant.now()));
        if (requests <= 0 || tokens <= 0 || (time != null && (time.isZero() || time.isNegative()))) {
            throw new Failure("task_budget_exhausted", "恢复时后台任务已用尽执行预算。", false);
        }
        return new RunLimits(requests, (int) tokens, time);
    }

    static final class Attempt {
        private final TaskExecution execution;
        private final Agent agent;
        private final HeadlessToolRegistry registry;
        private final boolean readOnly;
        private final List<Event> events = new ArrayList<>();
        private Checkpoint saved;
        private int requests;
        private long tokens;
        private boolean unconfirmedTool;
        private boolean toolTimedOut;
        private AgentEvent.TurnFinished result;

        Attempt(TaskExecution execution, Checkpoint saved, Agent agent, HeadlessToolRegistry registry, boolean readOnly) {
            this.execution = execution;
            this.saved = saved;
            this.agent = agent;
            this.registry = registry;
            this.readOnly = readOnly;
            requests = saved.modelRequests();
            tokens = saved.tokens();
            if (!saved.messages().isEmpty()) events.add(new Event(Kind.CONTEXT, "restored", null));
        }

        void observe(AgentEvent event) {
            if (event instanceof AgentEvent.Usage usage) {
                tokens += (long) Math.max(0, usage.inputTokens()) + Math.max(0, usage.outputTokens());
                events.add(new Event(Kind.LLM, "responded", null));
            } else if (event instanceof AgentEvent.ToolCallStarted tool) {
                events.add(new Event(Kind.TOOL, "requested", tool.name()));
            } else if (event instanceof AgentEvent.ToolCallFinished tool) {
                unconfirmedTool |= tool.status() == ToolStatus.UNKNOWN
                        || tool.failureCode() == ToolOutput.FailureCode.TOOL_EFFECT_UNCONFIRMED;
                toolTimedOut |= tool.status() == ToolStatus.TIMEOUT;
                events.add(new Event(Kind.TOOL, tool.status().name().toLowerCase(java.util.Locale.ROOT),
                        tool.name() + ":" + tool.failureCode().name()));
            } else if (event instanceof AgentEvent.ToolCallSkipped tool) {
                events.add(new Event(Kind.TOOL, "skipped", tool.name() + ":" + tool.reason()));
            } else if (event instanceof AgentEvent.ContextCompacted context) {
                events.add(new Event(Kind.CONTEXT, "compacted", context.trigger()));
                if ("emergency".equals(context.trigger())) {
                    events.add(new Event(Kind.CONTEXT, "retry_ready", "context_overflow"));
                }
            } else if (event instanceof AgentEvent.TurnFinished finished) {
                result = finished;
            }
        }

        void checkpoint(Agent.CheckpointPoint point) {
            if (Thread.currentThread().isInterrupted()) {
                throw new Failure("worker_interrupted", "任务执行被中断。", false);
            }
            switch (point) {
                case BEFORE_MODEL, BEFORE_FINALIZATION -> {
                    requests++;
                    boolean finalizing = point == Agent.CheckpointPoint.BEFORE_FINALIZATION;
                    events.add(new Event(Kind.LLM, "requesting", finalizing ? "finalization" : null));
                    save(finalizing ? Phase.FINALIZING : Phase.READY, finalizing ? saved.messages() : messages(), null);
                }
                case BEFORE_TOOLS -> {
                    events.add(new Event(Kind.TOOL, "batch_started", null));
                    toolTimedOut = false;
                    save(readOnly ? Phase.READY : Phase.TOOLS_PENDING, saved.messages(), null);
                }
                case AFTER_TOOLS -> {
                    if (unconfirmedTool) {
                        save(Phase.TOOLS_PENDING, saved.messages(), null);
                        throw new Failure("tool_effect_unconfirmed", "工具副作用待核实。", false);
                    }
                    if (readOnly && toolTimedOut) {
                        save(Phase.READY, saved.messages(), null);
                        throw new Failure("read_only_tool_timeout", "只读工具超时。", true);
                    }
                    save(Phase.READY, messages(), null);
                }
            }
        }

        String finish() {
            if (result == null || result.status() == AgentEvent.TurnStatus.CANCELLED) {
                throw new Failure("turn_interrupted", "后台任务执行被中断。", false);
            }
            if (result.status() == AgentEvent.TurnStatus.FAILED) {
                String reason = result.reason();
                events.add(new Event(Kind.LLM, "failed", reason));
                save(saved.phase(), saved.messages(), null);
                throw new Failure(reason, result.answer(), "llm_transient".equals(reason));
            }
            if (result.status() == AgentEvent.TurnStatus.PARTIAL) {
                Kind kind = "context_overflow".equals(result.reason()) ? Kind.CONTEXT : Kind.TASK;
                events.add(new Event(kind, "partial", result.reason()));
            }
            save(Phase.DONE, List.of(), result.answer());
            return result.answer();
        }

        private List<LlmClient.Message> messages() {
            return agent.getConversationHistory().stream().filter(message -> !"system".equals(message.role()))
                    .map(LlmClient.Message::withoutImageContent).toList();
        }

        private void save(Phase phase, List<LlmClient.Message> messages, String answer) {
            Checkpoint next = new Checkpoint(phase, messages, registry.completedTaskEffects(), requests, tokens, answer);
            execution.save(next, List.copyOf(events));
            saved = next;
            events.clear();
        }
    }

    private HeadlessToolRegistry newRegistry(CommandSandboxMode mode) {
        HeadlessToolRegistry registry = new HeadlessToolRegistry(permissions.mode(), permissions.allowedCommands());
        registry.setProjectPath(projectDir.toString());
        CommandSandboxStatus sandbox = registry.configureCommandSandbox(mode, projectDir);
        if (sandbox != null && sandbox.message() != null && !sandbox.message().isBlank()) {
            System.err.println(sandbox.message());
        }
        return registry;
    }

    private Agent newAgent(HeadlessToolRegistry registry, RunLimits runLimits) {
        Agent agent = new Agent(llm.get(), registry);
        agent.setRenderer(new SilentRenderer());
        agent.setConversationLedger(openLedger());
        agent.setRunLimits(runLimits);
        return agent;
    }

    private static Path realPath(Path path) {
        try {
            return path.toRealPath();
        } catch (IOException e) {
            return path.toAbsolutePath().normalize();
        }
    }

    private ConversationLedger openLedger() {
        if (historyHome == null) {
            return ConversationLedger.disabled();
        }
        try {
            return ConversationLedger.openDefault(historyHome);
        } catch (IOException e) {
            // 记录目录暂时不可用时任务照常执行。
            return ConversationLedger.disabled();
        }
    }
}
