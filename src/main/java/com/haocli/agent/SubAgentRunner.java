package com.haocli.agent;

import com.haocli.agent.event.AgentEvent;
import com.haocli.agent.event.AgentEventListener;
import com.haocli.history.ConversationLedger;
import com.haocli.llm.LlmClient;
import com.haocli.memory.AutoCompactionManager;
import com.haocli.memory.ContextRecovery;
import com.haocli.tool.AgentDefinitions;
import com.haocli.tool.ToolOutput;
import com.haocli.tool.ToolRegistry;
import com.haocli.tool.TurnToolPolicy;

import java.nio.file.Path;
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
 */
final class SubAgentRunner implements ToolRegistry.SubAgentLauncher {
    static final String MAX_TURNS_PROPERTY = "haocli.subagent.max.turns";
    static final int DEFAULT_MAX_TURNS = 30;
    static final String MAX_PARALLEL_PROPERTY = "haocli.subagent.max.parallel";
    static final int DEFAULT_MAX_PARALLEL = 3;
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
            return run(description, prompt, type);
        } finally {
            slots.release();
        }
    }

    private ToolOutput run(String description, String prompt, String type) {
        AgentDefinitions.Definition definition = AgentDefinitions.EXPLORE.equals(type)
                || AgentDefinitions.GENERAL.equals(type) ? null : registry.agentDefinitions().get(type);
        if (!AgentDefinitions.EXPLORE.equals(type) && !AgentDefinitions.GENERAL.equals(type) && definition == null) {
            return ToolOutput.failure("没有名为「" + type + "」的子 Agent 类型。");
        }
        boolean explore = AgentDefinitions.EXPLORE.equals(type);
        boolean readOnly = explore || (definition != null && definition.readOnly());
        String name = "subagent-" + SEQUENCE.incrementAndGet();
        String label = description == null || description.isBlank() ? name : description.trim();
        TurnToolPolicy policy = explore
                ? parentPolicy.forkRestrictedTo(ToolRegistry.readOnlyBuiltinTools())
                : definition != null
                        ? parentPolicy.forkRestrictedTo(definition.tools())
                        : parentPolicy.fork();
        AutoCompactionManager compaction = new AutoCompactionManager(llm,
                new ContextRecovery.Scope(() -> Path.of(registry.getProjectPath()), null));
        ConversationContext conversation = new ConversationContext("subagent", name, compaction, () -> 0L);
        conversation.attachLedger(ledger);
        conversation.append(LlmClient.Message.system(basePrompt.get() + INSTRUCTIONS
                + (readOnly ? EXPLORE_INSTRUCTIONS : "")
                + (definition == null || definition.prompt().isBlank() ? ""
                        : "\n## 角色：" + definition.name() + "\n" + definition.prompt() + "\n")), "system_prompt");
        conversation.append(LlmClient.Message.user(prompt), "task_input");

        Progress progress = new Progress(label);
        notice("  ↳ 子 Agent「" + label + "」开始（"
                + (definition != null ? definition.name() : explore ? "只读探索" : "通用") + "）");
        AgentLoop loop = new AgentLoop(registry, conversation, DefaultTurnHooks.supplier(features, registry));
        AgentLoop.Turn turn = new AgentLoop.Turn(llm, policy, null, AgentLoop.Host.STREAMED,
                compressionTriggerTokens, progress, new RunLimits(definition != null && definition.maxTurns() > 0 ? definition.maxTurns() : maxTurns(),
                        Integer.MAX_VALUE, null), true);
        ToolRegistry.SubAgentLauncher outer = registry.bindSubAgentLauncher(null);
        AgentLoop.Result result;
        try {
            result = loop.run(turn);
        } finally {
            registry.bindSubAgentLauncher(outer);
            policy.releaseBrowserLease();
        }
        String answer = result.answer() == null ? "" : result.answer().trim();
        String summary = "子 Agent「" + label + "」";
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
        String raw = System.getProperty(MAX_PARALLEL_PROPERTY);
        if (raw == null || raw.isBlank()) return DEFAULT_MAX_PARALLEL;
        try {
            int value = Integer.parseInt(raw.trim());
            return value > 0 ? value : DEFAULT_MAX_PARALLEL;
        } catch (NumberFormatException e) {
            return DEFAULT_MAX_PARALLEL;
        }
    }

    static int maxTurns() {
        String raw = System.getProperty(MAX_TURNS_PROPERTY);
        if (raw == null || raw.isBlank()) return DEFAULT_MAX_TURNS;
        try {
            int value = Integer.parseInt(raw.trim());
            return value > 0 ? value : DEFAULT_MAX_TURNS;
        } catch (NumberFormatException e) {
            return DEFAULT_MAX_TURNS;
        }
    }

    /** 子 Agent 的事件不进父 Agent 的事件流（避免重复计数），只把工具调用摘要作为提示转给父 Agent。 */
    private final class Progress implements AgentEventListener {
        private final String label;
        private int modelRequests;
        private int toolCalls;

        private Progress(String label) {
            this.label = label;
        }

        @Override
        public void onEvent(AgentEvent event) {
            if (event instanceof AgentEvent.ToolCallStarted started) {
                toolCalls++;
                String args = started.argumentsJson() == null ? "" : started.argumentsJson().replaceAll("\\s+", " ");
                if (args.length() > PROGRESS_ARGS_PREVIEW) args = args.substring(0, PROGRESS_ARGS_PREVIEW) + "…";
                notice("    · [" + label + "] " + started.name() + " " + args);
            } else if (event instanceof AgentEvent.TurnFinished finished) {
                modelRequests = finished.modelRequests();
            }
        }
    }
}
