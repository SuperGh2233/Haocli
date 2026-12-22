package com.haocli.agent;

import com.haocli.llm.LlmClient;
import com.haocli.memory.InternalUserMessages;

import java.time.Duration;
import java.util.ArrayDeque;
import java.util.Deque;
import java.util.List;
import java.util.Locale;
import java.util.function.LongSupplier;

/**
 * Agent 循环的退出预算。
 *
 * 设计目标是把"是否继续下一轮"的主导权交给 LLM 自己——只要它返回 content 不再调用工具，
 * 循环就退出。本类只承担三种"保险阀"职责，避免模型在异常情况下无限重复同一动作：
 *
 * 1. Token 预算：累计 input + output token 超过阈值后强制收尾（**默认无限**，仅显式配置时生效）
 * 2. 停滞检测：连续 N 次工具调用使用完全相同的工具名 + 参数，判定为死循环
 * 3. 可选硬轮数兜底：只有显式配置 hardMaxIterations 时才限制迭代轮数
 * 4. 可选时间上限：只有传入 {@link RunLimits#timeout()} 时才生效（无人值守入口默认 30 分钟）
 *
 * 线程安全：并行的只读子 Agent 在各自线程上同时把用量计入同一个外层预算，所以更新和检查都加锁。
 * 锁的顺序固定为 子预算 → 外层预算（外层从不回头调用子预算），不会死锁。
 *
 * 这几个条件按"先到先触发"判定。命中后调用方关闭工具，再请求一次模型做部分完成收尾。
 * 停滞检测是兜底：重复达到 {@link RunawayGuard} 的提醒阈值时会先提醒模型换思路，
 * 默认窗口比提醒阈值大，提醒之后仍原样重复才会触发这里。
 *
 * 配置读取顺序（以 {@link #fromSystemProperties()} 为准）：
 * 1. 系统属性：{@code haocli.react.token.budget} / {@code haocli.react.stagnation.window} /
 *    {@code haocli.react.hard.max.iterations}
 * 2. 默认值：token 预算 = Integer.MAX_VALUE（实质不限）/ 连续 5 次相同工具调用 / 不限制轮数
 *
 * 设计取舍：长上下文模型（GLM-5.1 200k / DeepSeek V4 1M）配合套餐用户的"无限 token"诉求，
 * 默认不再以 80% × window 为硬限——让 LLM 自然停在它该停的地方。需要严格成本控制的
 * 场景（CI / 自动化批跑）通过 {@code -Dhaocli.react.token.budget=N} 显式启用。
 * 默认死循环防护交给 stagnation 检测；无人值守、CI 或严格成本控制场景可显式配置
 * hardMaxIterations。显式预算命中后，调用方应禁用工具并执行一次最佳努力收尾，
 * 而不是丢弃已经完成的工作。
 */
public class AgentBudget {

    public enum ExitReason {
        WITHIN_BUDGET,
        TOKEN_BUDGET_EXCEEDED,
        STAGNATION_DETECTED,
        HARD_ITERATION_LIMIT,
        TIME_LIMIT_EXCEEDED
    }

    static final int DEFAULT_STAGNATION_WINDOW = 5;
    public static final int UNLIMITED_ITERATIONS = Integer.MAX_VALUE;
    private static final int DEFAULT_HARD_MAX_ITERATIONS = UNLIMITED_ITERATIONS;

    private final int tokenBudget;
    private final int stagnationWindow;
    private final int hardMaxIterations;
    /** null 表示不限时间。 */
    private final Duration timeout;
    private final LongSupplier nanoClock;
    private final long startNanos;

    private final Deque<String> recentToolSignatures = new ArrayDeque<>();
    private static final ThreadLocal<AgentBudget> CURRENT = new ThreadLocal<>();
    /** 外层预算：主 Agent 派出的子 Agent 的用量同时计入外层，外层的上限也约束子 Agent。 */
    private AgentBudget parent;
    private int iteration;
    private int modelRequests;
    private int totalInputTokens;
    private int totalOutputTokens;
    private int totalCachedInputTokens;
    private boolean stagnant;

    public AgentBudget(int tokenBudget, int stagnationWindow, int hardMaxIterations) {
        this(tokenBudget, stagnationWindow, hardMaxIterations, null, System::nanoTime);
    }

    public AgentBudget(int tokenBudget, int stagnationWindow, int hardMaxIterations, Duration timeout) {
        this(tokenBudget, stagnationWindow, hardMaxIterations, timeout, System::nanoTime);
    }

    /** 测试用：可以换掉时钟。计时从构造时开始。 */
    AgentBudget(int tokenBudget, int stagnationWindow, int hardMaxIterations, Duration timeout,
                LongSupplier nanoClock) {
        if (tokenBudget <= 0) {
            throw new IllegalArgumentException("tokenBudget must be positive");
        }
        if (stagnationWindow < 2) {
            throw new IllegalArgumentException("stagnationWindow must be >= 2");
        }
        if (hardMaxIterations <= 0) {
            throw new IllegalArgumentException("hardMaxIterations must be positive");
        }
        this.tokenBudget = tokenBudget;
        this.stagnationWindow = stagnationWindow;
        this.hardMaxIterations = hardMaxIterations;
        if (timeout != null && (timeout.isZero() || timeout.isNegative())) {
            throw new IllegalArgumentException("timeout must be positive");
        }
        this.timeout = timeout;
        this.nanoClock = nanoClock;
        this.startNanos = nanoClock.getAsLong();
    }

    /**
     * 系统属性和 {@link RunLimits} 取更严的那个：两边都配了 Token 或轮数上限时用较小值；时间上限只来自 RunLimits。
     */
    public static AgentBudget fromSystemProperties(RunLimits limits) {
        RunLimits effective = limits == null ? RunLimits.UNLIMITED : limits;
        return new AgentBudget(
                Math.min(readIntProperty("haocli.react.token.budget", Integer.MAX_VALUE), effective.maxTotalTokens()),
                readIntProperty("haocli.react.stagnation.window", DEFAULT_STAGNATION_WINDOW),
                Math.min(readIntProperty("haocli.react.hard.max.iterations", DEFAULT_HARD_MAX_ITERATIONS),
                        effective.maxModelRequests()),
                effective.timeout());
    }

    public static AgentBudget fromSystemProperties() {
        // 默认不限制 token 和轮数，避免长上下文 + 套餐用户被固定轮数墙卡住。
        // 显式 -Dhaocli.react.token.budget=N / -Dhaocli.react.hard.max.iterations=N
        // 仍可为无人值守或成本敏感场景启用硬预算。
        return new AgentBudget(
                readIntProperty("haocli.react.token.budget", Integer.MAX_VALUE),
                readIntProperty("haocli.react.stagnation.window", DEFAULT_STAGNATION_WINDOW),
                readIntProperty("haocli.react.hard.max.iterations", DEFAULT_HARD_MAX_ITERATIONS)
        );
    }

    /**
     * {@link AgentLoop} 运行期间登记当前预算，返回之前登记的，调用方在 finally 里恢复。同一线程上嵌套运行的
     * AgentLoop（主 Agent 通过 {@code agent} 工具派出的子 Agent）据此把自己的预算挂到外层预算上。
     */
    static AgentBudget bindCurrent(AgentBudget budget) {
        AgentBudget previous = CURRENT.get();
        if (budget == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(budget);
        }
        return previous;
    }

    static AgentBudget current() {
        return CURRENT.get();
    }

    void attachParent(AgentBudget outer) {
        this.parent = outer == this ? null : outer;
    }

    /** 进入新一轮迭代，返回当前轮次（从 1 开始）。 */
    public synchronized int beginIteration() {
        if (parent != null) {
            parent.beginIteration();
        }
        return ++iteration;
    }

    /** 只计实际发出的请求，包括无工具的收尾请求。 */
    synchronized void recordModelRequest() {
        if (parent != null) {
            parent.recordModelRequest();
        }
        modelRequests++;
    }

    synchronized int modelRequests() {
        return modelRequests;
    }

    public void recordTokens(int inputTokens, int outputTokens) {
        recordTokens(inputTokens, outputTokens, 0);
    }

    public synchronized void recordTokens(int inputTokens, int outputTokens, int cachedInputTokens) {
        if (parent != null) {
            parent.recordTokens(inputTokens, outputTokens, cachedInputTokens);
        }
        this.totalInputTokens += Math.max(0, inputTokens);
        this.totalOutputTokens += Math.max(0, outputTokens);
        this.totalCachedInputTokens += Math.max(0, cachedInputTokens);
    }

    /**
     * 记录本轮工具调用签名并判断是否进入停滞。
     *
     * 停滞条件：最近 stagnationWindow 轮的"工具名 + 参数"完全相同；
     * 一旦判定为停滞，状态会保持，后续 {@link #check()} 会返回 STAGNATION_DETECTED。
     */
    public synchronized void recordToolCalls(List<LlmClient.ToolCall> toolCalls) {
        if (toolCalls == null || toolCalls.isEmpty()) {
            recentToolSignatures.clear();
            return;
        }
        String signature = signatureOf(toolCalls);
        recentToolSignatures.addLast(signature);
        while (recentToolSignatures.size() > stagnationWindow) {
            recentToolSignatures.removeFirst();
        }
        if (recentToolSignatures.size() == stagnationWindow) {
            String first = recentToolSignatures.peekFirst();
            stagnant = recentToolSignatures.stream().allMatch(sig -> sig.equals(first));
        }
    }

    public synchronized ExitReason check() {
        if (stagnant) {
            return ExitReason.STAGNATION_DETECTED;
        }
        return checkLimits();
    }

    /** Token、轮数、时间上限，包括外层预算的（外层的停滞检测不传给子 Agent）。 */
    private synchronized ExitReason checkLimits() {
        if (totalInputTokens + totalOutputTokens >= tokenBudget) {
            return ExitReason.TOKEN_BUDGET_EXCEEDED;
        }
        if (hasHardIterationLimit() && iteration >= hardMaxIterations) {
            return ExitReason.HARD_ITERATION_LIMIT;
        }
        if (timeout != null && nanoClock.getAsLong() - startNanos >= timeout.toNanos()) {
            return ExitReason.TIME_LIMIT_EXCEEDED;
        }
        if (parent != null) {
            return parent.checkLimits();
        }
        return ExitReason.WITHIN_BUDGET;
    }

    public synchronized int iteration() {
        return iteration;
    }

    public synchronized int totalInputTokens() {
        return totalInputTokens;
    }

    public synchronized int totalOutputTokens() {
        return totalOutputTokens;
    }

    public synchronized int totalCachedInputTokens() {
        return totalCachedInputTokens;
    }

    public int tokenBudget() {
        return tokenBudget;
    }

    public int hardMaxIterations() {
        return hardMaxIterations;
    }

    public boolean hasHardIterationLimit() {
        return hardMaxIterations != UNLIMITED_ITERATIONS;
    }

    public int stagnationWindow() {
        return stagnationWindow;
    }

    /** null 表示不限时间。 */
    public Duration timeout() {
        return timeout;
    }

    public String describeExit(ExitReason reason) {
        return switch (reason) {
            case WITHIN_BUDGET -> "未触发兜底条件";
            case TOKEN_BUDGET_EXCEEDED -> String.format(Locale.ROOT,
                    "Token 预算已用尽（%d / %d），将停止工具执行并收尾",
                    totalInputTokens + totalOutputTokens, tokenBudget);
            case STAGNATION_DETECTED -> String.format(Locale.ROOT,
                    "检测到连续 %d 轮重复的工具调用，疑似死循环，将停止工具执行并收尾",
                    stagnationWindow);
            case HARD_ITERATION_LIMIT -> String.format(Locale.ROOT,
                    "达到显式硬轮数上限（%d），将停止工具执行并收尾", hardMaxIterations);
            case TIME_LIMIT_EXCEEDED -> String.format(Locale.ROOT,
                    "运行时间达到上限（%d 秒），将停止工具执行并收尾", timeout == null ? 0 : timeout.toSeconds());
        };
    }

    /**
     * 构造预算命中后的单次无工具收尾指令。调用方必须在这次请求中传入空工具列表，
     * 防止模型再次进入工具循环。
     */
    public String finalizationInstruction(ExitReason reason) {
        return InternalUserMessages.BUDGET_FINALIZATION_PREFIX + describeExit(reason) + "。\n"
                + "不要再调用任何工具。请只基于当前会话和已有工具结果，给出最佳努力的部分完成结果。\n"
                + "必须明确说明：1. 已完成；2. 已验证；3. 未完成或阻塞；4. 建议下一步。\n"
                + "不得声称任务已经全部完成。";
    }

    private static String signatureOf(List<LlmClient.ToolCall> toolCalls) {
        StringBuilder sb = new StringBuilder();
        for (LlmClient.ToolCall tc : toolCalls) {
            sb.append(tc.function().name()).append('|').append(tc.function().arguments()).append(';');
        }
        return sb.toString();
    }

    private static int readIntProperty(String key, int defaultValue) {
        String raw = System.getProperty(key);
        if (raw == null || raw.isBlank()) {
            return defaultValue;
        }
        try {
            int parsed = Integer.parseInt(raw.trim());
            return parsed > 0 ? parsed : defaultValue;
        } catch (NumberFormatException e) {
            return defaultValue;
        }
    }
}
