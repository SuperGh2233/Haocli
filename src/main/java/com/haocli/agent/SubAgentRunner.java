package com.haocli.agent;

import com.haocli.agent.event.AgentEvent;
import com.haocli.agent.event.AgentEventListener;
import com.haocli.history.ConversationLedger;
import com.haocli.llm.LlmClient;
import com.haocli.memory.AutoCompactionManager;
import com.haocli.memory.ContextRecovery;
import com.haocli.runtime.CancellationContext;
import com.haocli.runtime.LinkedCancellationToken;
import com.haocli.tool.AgentDefinitions;
import com.haocli.tool.AgentRegistry;
import com.haocli.tool.ToolOutput;
import com.haocli.tool.ToolRegistry;
import com.haocli.tool.TurnToolPolicy;

import java.nio.file.Path;
import java.time.Duration;
import java.util.concurrent.Callable;
import java.util.concurrent.Semaphore;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.IntSupplier;
import java.util.function.Supplier;

/**
 * 主 Agent 的 {@code agent} 工具背后的执行者：派一个子 Agent，用全新上下文独立完成一项任务，
 * 只把结论作为工具结果交回。
 *
 * <ul>
 *   <li>同一个内核：子 Agent 也跑 {@link AgentLoop} 和默认模块（压缩、Skill、提醒），工具调用经过
 *       同一个 {@link ToolRegistry} 安全管道，交互模式下修改仍要人工确认</li>
 *   <li>看不到主对话：只有系统提示词和主 Agent 写的任务说明；结论回到主对话，中间过程不回</li>
 *   <li>权限只收不放：工具策略从父 Agent 这一轮分叉（网址来源等限制继承）；{@code explore} 再限定为只读工具</li>
 *   <li>不能再派子 Agent：执行期间解除绑定，子 Agent 的工具列表里没有 {@code agent}，硬调也会失败</li>
 *   <li>预算共用：子 Agent 在同一线程上运行，{@link AgentBudget} 自动挂到父 Agent 的预算上，请求次数、
 *       Token 和时间都计入父 Agent 的上限；单个子 Agent 另有轮数上限 {@link #MAX_TURNS_PROPERTY}</li>
 *   <li>会话记录：子 Agent 的消息写进同一份会话记录，执行者名字是 {@code subagent-N}，可以审计</li>
 * </ul>
 *
 * <p>一个实例只服务父 Agent 的一轮。同一轮里的多个只读子 Agent（explore 或只读的自定义类型）由
 * {@code ToolRegistry} 放进工具线程池并行跑；可写的 {@code general} 仍然串行。并行时每个子 Agent 在池线程上运行，
 * {@link #propagate} 把父线程的启动器绑定和外层 {@link AgentBudget} 带过去，所以用量仍然计入父预算；
 * 并发数受 {@link #MAX_PARALLEL_PROPERTY} 限制，超出的排队。</p>
 *
 * <p>每个子 Agent 都登记在 {@link AgentRegistry}（父 Agent、深度、类型、状态、用量）。{@code background=true}
 * 的只读子 Agent 在会话级的守护线程池里运行，立即返回；它**不挂**父预算（父预算属于父 Agent 的一轮，
 * 后台任务可能比这一轮活得更久），改用自己的轮数、Token 和时间上限
 * （{@link #BACKGROUND_MAX_TOKENS_PROPERTY}、{@link #BACKGROUND_TIMEOUT_PROPERTY}），完成后把通知放进登记表的队列。</p>
 */
final class SubAgentRunner implements ToolRegistry.SubAgentLauncher {
    static final String MAX_TURNS_PROPERTY = "haocli.subagent.max.turns";
    static final int DEFAULT_MAX_TURNS = 30;
    static final String MAX_RESUME_PROPERTY = "haocli.subagent.max.resume";
    static final int DEFAULT_MAX_RESUME = 3;
    static final String MAX_PARALLEL_PROPERTY = "haocli.subagent.max.parallel";
    static final int DEFAULT_MAX_PARALLEL = 3;
    static final String BACKGROUND_MAX_TOKENS_PROPERTY = "haocli.subagent.background.max.tokens";
    static final int DEFAULT_BACKGROUND_MAX_TOKENS = 200_000;
    static final String BACKGROUND_TIMEOUT_PROPERTY = "haocli.subagent.background.timeout.minutes";
    static final int DEFAULT_BACKGROUND_TIMEOUT_MINUTES = 10;
    private static final int PROMPT_PREVIEW = 200;
    private static final AtomicInteger SEQUENCE = new AtomicInteger();
    private static final int PROGRESS_ARGS_PREVIEW = 80;

    static final String INSTRUCTIONS = """

            ## 子 Agent

            你是主 Agent 派出的子 Agent，独立完成下面这一项任务后把结果交回主 Agent。
            - 你看不到主 Agent 和用户之间的对话，也不能向他们提问；信息不足时按最合理的假设推进，并在结果里写明假设
            - 你不能再派子 Agent
            - 完成后只输出交回给主 Agent 的内容：结论、关键证据（文件路径和行号、命令和结果）、做过的修改、没解决的问题。不要寒暄，不要复述任务
            """;
    static final String EXPLORE_INSTRUCTIONS = """
            - 这是只读探索任务：只能读文件、搜索和查资料，不能修改任何东西
            """;

    private final LlmClient llm;
    private final ToolRegistry registry;
    private final TurnToolPolicy parentPolicy;
    private final ConversationLedger ledger;
    private final HarnessFeatures features;
    private final IntSupplier compressionTriggerTokens;
    private final Supplier<String> basePrompt;
    private final AgentEventListener parentEvents;
    private final AgentRegistry agents;
    private final Semaphore slots = new Semaphore(maxParallel(), true);
    private final Object noticeLock = new Object();

    SubAgentRunner(LlmClient llm, ToolRegistry registry, TurnToolPolicy parentPolicy, ConversationLedger ledger,
                   HarnessFeatures features, IntSupplier compressionTriggerTokens, Supplier<String> basePrompt,
                   AgentEventListener parentEvents) {
        this.llm = llm;
        this.registry = registry;
        this.parentPolicy = parentPolicy;
        this.ledger = ledger == null ? ConversationLedger.disabled() : ledger;
        this.features = features;
        this.compressionTriggerTokens = compressionTriggerTokens;
        this.basePrompt = basePrompt;
        this.parentEvents = parentEvents == null ? event -> { } : parentEvents;
        this.agents = registry.agentRegistry();
        // 后台子 Agent 完成时在终端提示一行；父 Agent 这一轮结束后由 close() 撤掉
        this.agents.setNoticeSink(this::notice);
    }

    /** 父 Agent 这一轮结束：撤掉终端提示出口（轮结束后别往输入提示符中间写字）。 */
    void close() {
        agents.setNoticeSink(null);
    }

    @Override
    public ToolOutput launch(String description, String prompt, boolean explore) {
        return launch(description, prompt, explore ? AgentDefinitions.EXPLORE : AgentDefinitions.GENERAL);
    }

    @Override
    public <T> Callable<T> propagate(Callable<T> task) {
        AgentBudget budget = AgentBudget.current();
        return () -> {
            ToolRegistry.SubAgentLauncher previousLauncher = registry.bindSubAgentLauncher(this);
            AgentBudget previousBudget = AgentBudget.bindCurrent(budget);
            try {
                return task.call();
            } finally {
                AgentBudget.bindCurrent(previousBudget);
                registry.bindSubAgentLauncher(previousLauncher);
            }
        };
    }

    @Override
    public ToolOutput launch(String description, String prompt, String type) {
        try {
            slots.acquire();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ToolOutput.cancelled("子 Agent 在排队时被取消");
        }
        try {
            return runForeground(description, prompt, type);
        } finally {
            slots.release();
        }
    }

    /** 一个子 Agent 开跑前准备好的一切：类型、工具策略、对话。 */
    private record Prepared(String name, String label, String type, String shownType,
                            AgentDefinitions.Definition definition, boolean explore, boolean readOnly,
                            TurnToolPolicy policy, ConversationContext conversation, int maxTurns) {
    }

    /** 类型有问题时返回说明，否则 null。{@code needReadOnly} 为 true 时可写类型也算有问题（后台）。 */
    private String typeProblem(String type, boolean needReadOnly) {
        if (AgentDefinitions.EXPLORE.equals(type)) {
            return null;
        }
        if (AgentDefinitions.GENERAL.equals(type)) {
            return needReadOnly ? "后台只允许只读类型（explore 或只读的自定义类型）：后台没有人能回答审批，"
                    + "可写的 general 请在前台运行。" : null;
        }
        AgentDefinitions.Definition definition = registry.agentDefinitions().get(type);
        if (definition == null) {
            return "没有名为「" + type + "」的子 Agent 类型。";
        }
        if (needReadOnly && !definition.readOnly()) {
            return "后台只允许只读类型：「" + type + "」带有写入或 MCP 工具，请在前台运行。";
        }
        return null;
    }

    private Prepared prepare(String description, String prompt, String type) {
        AgentDefinitions.Definition definition = AgentDefinitions.EXPLORE.equals(type)
                || AgentDefinitions.GENERAL.equals(type) ? null : registry.agentDefinitions().get(type);
        boolean explore = AgentDefinitions.EXPLORE.equals(type);
        boolean readOnly = explore || (definition != null && definition.readOnly());
        String name = "subagent-" + SEQUENCE.incrementAndGet();
        String label = description == null || description.isBlank() ? name : description.trim();
        TurnToolPolicy policy = policyFor(explore, definition);
        AutoCompactionManager compaction = new AutoCompactionManager(llm,
                new ContextRecovery.Scope(() -> Path.of(registry.getProjectPath()), null));
        ConversationContext conversation = new ConversationContext("subagent", name, compaction, () -> 0L);
        conversation.attachLedger(ledger);
        conversation.append(LlmClient.Message.system(basePrompt.get() + INSTRUCTIONS
                + (readOnly ? EXPLORE_INSTRUCTIONS : "")
                + (definition == null || definition.prompt().isBlank() ? ""
                        : "\n## 角色：" + definition.name() + "\n" + definition.prompt() + "\n")), "system_prompt");
        conversation.append(LlmClient.Message.user(prompt), "task_input");
        int maxTurns = definition != null && definition.maxTurns() > 0 ? definition.maxTurns() : maxTurns();
        return new Prepared(name, label, type, definition != null ? definition.name() : explore ? "只读探索" : "通用",
                definition, explore, readOnly, policy, conversation, maxTurns);
    }

    private static String preview(String prompt) {
        String one = prompt == null ? "" : prompt.replaceAll("\\s+", " ").strip();
        return one.length() <= PROMPT_PREVIEW ? one : one.substring(0, PROMPT_PREVIEW) + "…";
    }

    /** 内核结果换成登记表的终态。达到上限前停止算完成（结果不完整，note 说明）。 */
    private static AgentRegistry.Status statusOf(AgentLoop.Result result) {
        return switch (result.status()) {
            case COMPLETED, PARTIAL -> AgentRegistry.Status.COMPLETED;
            case CANCELLED -> AgentRegistry.Status.KILLED;
            case FAILED -> AgentRegistry.Status.FAILED;
        };
    }

    private static String noteOf(AgentLoop.Result result) {
        return switch (result.status()) {
            case COMPLETED -> null;
            case PARTIAL -> "达到上限前停止" + (result.reason() == null ? "" : "（" + result.reason() + "）") + "，结果可能不完整";
            case CANCELLED -> "已取消";
            case FAILED -> result.reason();
        };
    }

    private ToolOutput runForeground(String description, String prompt, String type) {
        String problem = typeProblem(type, false);
        if (problem != null) {
            return ToolOutput.failure(problem);
        }
        Prepared p = prepare(description, prompt, type);
        AgentRegistry.Handle handle = agents.register(p.name(), "main", 1, p.type(), p.label(), preview(prompt),
                false, null);
        handle.markRunning();
        return executeForeground(p, handle);
    }

    /** 在调用线程上跑一个已登记、已处于 RUNNING 的子 Agent（新派的和恢复的共用）。 */
    private ToolOutput executeForeground(Prepared p, AgentRegistry.Handle handle) {
        Progress progress = new Progress(p.label(), true);
        notice("  ↳ 子 Agent「" + p.label() + "」开始（" + p.shownType() + "）");
        AgentLoop loop = new AgentLoop(registry, p.conversation(), hooksFor(handle));
        AgentLoop.Turn turn = new AgentLoop.Turn(llm, p.policy(), null, AgentLoop.Host.STREAMED,
                compressionTriggerTokens, progress, new RunLimits(p.maxTurns(), Integer.MAX_VALUE, null), true);
        ToolRegistry.SubAgentLauncher outer = registry.bindSubAgentLauncher(null);
        AgentLoop.Result result;
        try {
            result = loop.run(turn);
        } catch (RuntimeException e) {
            handle.finish(AgentRegistry.Status.FAILED, null, String.valueOf(e.getMessage()),
                    progress.modelRequests, progress.toolCalls, progress.inputTokens, progress.outputTokens);
            throw e;
        } finally {
            registry.bindSubAgentLauncher(outer);
            p.policy().releaseBrowserLease();
        }
        String answer = result.answer() == null ? "" : result.answer().trim();
        handle.saveTranscript(p.conversation().messages());
        handle.finish(statusOf(result), answer, noteOf(result),
                progress.modelRequests, progress.toolCalls, progress.inputTokens, progress.outputTokens);
        String summary = "子 Agent「" + p.label() + "」";
        String usage = "（" + progress.modelRequests + " 次模型请求，" + progress.toolCalls + " 次工具调用）";
        return switch (result.status()) {
            case COMPLETED -> {
                notice("  ↳ " + summary + "完成" + usage);
                yield ToolOutput.text(summary + "完成" + usage + "\n\n" + answer);
            }
            case PARTIAL -> {
                notice("  ↳ " + summary + "在达到上限前停止" + usage);
                yield ToolOutput.failure(summary + "在达到上限前停止（" + result.reason() + "）" + usage
                        + "，以下是已有结果，可能不完整：\n\n" + answer);
            }
            case CANCELLED -> ToolOutput.cancelled(summary + "已取消");
            case FAILED -> {
                notice("  ↳ " + summary + "失败");
                yield ToolOutput.failure(summary + "失败: " + answer);
            }
        };
    }

    /** 子 Agent 的默认模块，前面加上自己的收件箱。 */
    private java.util.function.Supplier<java.util.List<TurnHook>> hooksFor(AgentRegistry.Handle handle) {
        return DefaultTurnHooks.withLeading(() -> java.util.List.of(new PendingMessagesHook(handle)),
                features, registry);
    }

    // ---- 恢复 ----

    @Override
    public ToolOutput resume(String id, String message) {
        AgentRegistry.Snapshot before = agents.get(id);
        if (before == null) {
            return ToolOutput.failure("没有这个子 Agent：" + id);
        }
        String problem = typeProblem(before.type(), false);
        if (problem != null) {
            return ToolOutput.failure("不能恢复 " + id + "：" + problem);
        }
        try {
            slots.acquire();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            return ToolOutput.cancelled("子 Agent 在排队时被取消");
        }
        try {
            AgentRegistry.ResumeStart start = agents.beginResume(id, maxResume());
            if (start.error() != null) {
                return ToolOutput.failure(start.error());
            }
            Prepared p = prepareResume(before, start, message);
            return executeForeground(p, start.handle());
        } finally {
            slots.release();
        }
    }

    private Prepared prepareResume(AgentRegistry.Snapshot snapshot, AgentRegistry.ResumeStart start, String message) {
        String type = snapshot.type();
        AgentDefinitions.Definition definition = AgentDefinitions.EXPLORE.equals(type)
                || AgentDefinitions.GENERAL.equals(type) ? null : registry.agentDefinitions().get(type);
        boolean explore = AgentDefinitions.EXPLORE.equals(type);
        boolean readOnly = explore || (definition != null && definition.readOnly());
        TurnToolPolicy policy = policyFor(explore, definition);
        AutoCompactionManager compaction = new AutoCompactionManager(llm,
                new ContextRecovery.Scope(() -> Path.of(registry.getProjectPath()), null));
        ConversationContext conversation = new ConversationContext("subagent", snapshot.id(), compaction, () -> 0L);
        conversation.attachLedger(ledger);
        java.util.List<LlmClient.Message> transcript = start.transcript();
        conversation.restoreHistory(transcript.get(0), transcript.subList(1, transcript.size()), snapshot.id(), 0L);
        java.util.List<String> all = new java.util.ArrayList<>(start.pendingMessages());
        all.add(message.strip());
        conversation.append(LlmClient.Message.user(PendingMessagesHook.PREFIX + String.join("\n---\n", all)),
                "resume_input");
        int maxTurns = definition != null && definition.maxTurns() > 0 ? definition.maxTurns() : maxTurns();
        return new Prepared(snapshot.id(), snapshot.label(), type,
                definition != null ? definition.name() : explore ? "只读探索" : "通用",
                definition, explore, readOnly, policy, conversation, maxTurns);
    }

    private TurnToolPolicy policyFor(boolean explore, AgentDefinitions.Definition definition) {
        return explore
                ? parentPolicy.forkRestrictedTo(ToolRegistry.readOnlyBuiltinTools())
                : definition != null
                        ? parentPolicy.forkRestrictedTo(definition.tools())
                        : parentPolicy.fork();
    }

    // ---- 后台 ----

    @Override
    public ToolOutput launchBackground(String description, String prompt, String type) {
        String problem = typeProblem(type, true);
        if (problem != null) {
            return ToolOutput.failure(problem);
        }
        Prepared p = prepare(description, prompt, type);
        AgentRegistry.Handle handle = agents.register(p.name(), "main", 1, p.type(), p.label(), preview(prompt),
                true, new LinkedCancellationToken(CancellationContext.current()));
        boolean accepted = agents.submitBackground(() -> runBackground(p, handle), maxParallel());
        if (!accepted) {
            agents.stop(handle.id(), false);
            return ToolOutput.failure("后台子 Agent 太多（排队已满），等一些完成后再启动。");
        }
        return ToolOutput.text("已在后台启动子 Agent " + handle.id() + "「" + p.label() + "」（" + p.shownType()
                + "）。完成后结果会作为一条通知出现在对话里，不用轮询；需要停止用 stop_agent。"
                + "上限：" + p.maxTurns() + " 轮、" + backgroundMaxTokens() + " Token、"
                + backgroundTimeoutMinutes() + " 分钟。");
    }

    private void runBackground(Prepared p, AgentRegistry.Handle handle) {
        if (!handle.markRunning()) {
            return;
        }
        CancellationContext.startIsolatedRun(handle.token());
        Progress progress = new Progress(p.label(), false);
        AgentLoop.Result result = null;
        String failure = null;
        try {
            AgentLoop loop = new AgentLoop(registry, p.conversation(), hooksFor(handle));
            AgentLoop.Turn turn = new AgentLoop.Turn(llm, p.policy(), null, AgentLoop.Host.STREAMED,
                    compressionTriggerTokens, progress,
                    new RunLimits(p.maxTurns(), backgroundMaxTokens(), Duration.ofMinutes(backgroundTimeoutMinutes())),
                    true);
            result = loop.run(turn);
        } catch (RuntimeException e) {
            failure = String.valueOf(e.getMessage());
        } finally {
            CancellationContext.clear(handle.token());
            p.policy().releaseBrowserLease();
        }
        AgentRegistry.Status status;
        handle.saveTranscript(p.conversation().messages());
        if (result != null) {
            String answer = result.answer() == null ? "" : result.answer().trim();
            status = statusOf(result);
            handle.finish(status, answer, noteOf(result),
                    progress.modelRequests, progress.toolCalls, progress.inputTokens, progress.outputTokens);
        } else {
            status = AgentRegistry.Status.FAILED;
            handle.finish(status, null, failure,
                    progress.modelRequests, progress.toolCalls, progress.inputTokens, progress.outputTokens);
        }
        AgentRegistry.Snapshot done = agents.get(handle.id());
        agents.notice("  ↳ 后台子 Agent「" + p.label() + "」" + (done == null ? status : done.status()).name()
                .toLowerCase(java.util.Locale.ROOT) + "（" + progress.modelRequests + " 次模型请求）");
    }

    private void notice(String text) {
        // 并行的子 Agent 共用父 Agent 的事件监听器：串行化输出，避免一行写到一半被另一个打断
        synchronized (noticeLock) {
            try {
                parentEvents.onEvent(new AgentEvent.Notice(text, text, false));
            } catch (RuntimeException ignored) {
                // 显示失败不影响子 Agent
            }
        }
    }

    static int maxParallel() {
        return positiveInt(MAX_PARALLEL_PROPERTY, DEFAULT_MAX_PARALLEL);
    }

    /** 每个子 Agent 最多恢复几次。 */
    static int maxResume() {
        return positiveInt(MAX_RESUME_PROPERTY, DEFAULT_MAX_RESUME);
    }

    static int maxTurns() {
        return positiveInt(MAX_TURNS_PROPERTY, DEFAULT_MAX_TURNS);
    }

    /** 后台子 Agent 的 Token 上限（保守值；它不受父预算约束，所以必须自己有上限）。 */
    static int backgroundMaxTokens() {
        return positiveInt(BACKGROUND_MAX_TOKENS_PROPERTY, DEFAULT_BACKGROUND_MAX_TOKENS);
    }

    static int backgroundTimeoutMinutes() {
        return positiveInt(BACKGROUND_TIMEOUT_PROPERTY, DEFAULT_BACKGROUND_TIMEOUT_MINUTES);
    }

    private static int positiveInt(String property, int fallback) {
        String raw = System.getProperty(property);
        if (raw == null || raw.isBlank()) return fallback;
        try {
            int value = Integer.parseInt(raw.trim());
            return value > 0 ? value : fallback;
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    /** 子 Agent 的事件不进父 Agent 的事件流（避免重复计数）；前台把工具调用摘要作为提示转给父 Agent，并统计用量。 */
    private final class Progress implements AgentEventListener {
        private final String label;
        private final boolean showToolCalls;
        private volatile int modelRequests;
        private volatile int toolCalls;
        private volatile long inputTokens;
        private volatile long outputTokens;

        private Progress(String label, boolean showToolCalls) {
            this.label = label;
            this.showToolCalls = showToolCalls;
        }

        @Override
        public void onEvent(AgentEvent event) {
            if (event instanceof AgentEvent.ToolCallStarted started) {
                toolCalls++;
                if (showToolCalls) {
                    String args = started.argumentsJson() == null ? "" : started.argumentsJson().replaceAll("\\s+", " ");
                    if (args.length() > PROGRESS_ARGS_PREVIEW) args = args.substring(0, PROGRESS_ARGS_PREVIEW) + "…";
                    notice("    · [" + label + "] " + started.name() + " " + args);
                }
            } else if (event instanceof AgentEvent.TurnFinished finished) {
                modelRequests = finished.modelRequests();
                inputTokens = finished.inputTokens();
                outputTokens = finished.outputTokens();
            }
        }
    }
}
