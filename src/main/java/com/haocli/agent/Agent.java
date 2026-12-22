package com.haocli.agent;

import com.haocli.llm.LlmClient;
import com.haocli.context.TokenUsageFormatter;
import com.haocli.history.ConversationLedger;
import com.haocli.memory.AutoCompactionManager;
import com.haocli.memory.ContextRecovery;
import com.haocli.memory.ExplicitMemoryHints;
import com.haocli.memory.InternalUserMessages;
import com.haocli.memory.MemoryManager;
import com.haocli.prompt.PromptAssembler;
import com.haocli.prompt.PromptContext;
import com.haocli.prompt.PromptMode;
import com.haocli.prompt.ProjectMemoryLoader;
import com.haocli.render.PlainRenderer;
import com.haocli.render.Renderer;
import com.haocli.render.StatusInfo;
import com.haocli.runtime.input.TurnInputManager;
import com.haocli.skill.SkillIndexFormatter;
import com.haocli.skill.SkillRegistry;
import com.haocli.util.AnsiStyle;
import com.haocli.tool.ToolRegistry;
import com.haocli.tool.TurnToolPolicy;
import com.haocli.image.ImageReferenceParser;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Objects;
import java.util.function.Consumer;
import java.util.function.Supplier;

/**
 * ReAct 执行方式（默认）的对外入口。
 *
 * <p>循环本身在 {@link AgentLoop}，对话和会话记录在 {@link ConversationContext}。这个类负责组装依赖、
 * 每轮开始前的准备（本轮工具策略、写入用户输入、把相关长期记忆附在它后面）和对外方法
 * （清空、恢复、手动压缩、状态显示）。
 */
public class Agent {
    private static final Logger log = LoggerFactory.getLogger(Agent.class);
    private LlmClient llmClient;
    private final ToolRegistry toolRegistry;
    private final MemoryManager memoryManager;
    private final AutoCompactionManager autoCompactionManager;
    private final ConversationContext conversation;
    private final AgentLoop loop;
    private final HarnessFeatures harness;
    private Supplier<String> externalContextSupplier = () -> "";
    private SkillRegistry skillRegistry;
    private Renderer renderer;
    private Supplier<Boolean> hitlEnabledSupplier = () -> false;
    private Supplier<String> sessionModeSupplier = () -> null;
    private boolean returnFinalResponseWhenStreamed;
    private com.haocli.agent.event.AgentEventListener eventListener = com.haocli.agent.event.AgentEventListener.NONE;
    /** 每轮的硬上限；交互命令行不限，无人值守入口由调用方设置。 */
    private RunLimits runLimits = RunLimits.UNLIMITED;
    // Phase 3A: opt-in only for the gated interactive inline ReAct path; Main
    // installs one safe point per Turn and clears it only after the worker stops.
    private ReActSteeringSafePoint steeringSafePoint;
    private final PromptAssembler promptAssembler = PromptAssembler.createDefault();
    private volatile List<com.haocli.prompt.ContextBlock> lastPromptBlocks = List.of();

    public Agent(LlmClient llmClient) {
        this(llmClient, new ToolRegistry());
    }

    public Agent(LlmClient llmClient, ToolRegistry toolRegistry) {
        this.llmClient = llmClient;
        this.toolRegistry = toolRegistry;
        this.memoryManager = new MemoryManager(llmClient);
        this.autoCompactionManager = new AutoCompactionManager(llmClient,
                new ContextRecovery.Scope(() -> Path.of(toolRegistry.getProjectPath()), null,
                        () -> toolRegistry.agentRegistry().describeForRecovery(6)));
        this.conversation = new ConversationContext("react", "agent", autoCompactionManager,
                this::estimateToolsSchemaTokens);
        this.harness = HarnessFeatures.fromSystem();
        this.toolRegistry.setContextOffloadEnabled(harness.contextOffload());
        this.toolRegistry.setCoordinatorMode(coordinatorFromSystem());
        this.loop = new AgentLoop(toolRegistry, conversation, DefaultTurnHooks.supplier(harness, toolRegistry));
        this.toolRegistry.setContextProfile(memoryManager.getContextProfile());
        this.toolRegistry.setCurrentModel(llmClient.getProviderName(), llmClient.getModelName());
        this.memoryManager.setProjectPath(this.toolRegistry.getProjectPath());
        this.memoryManager.setExternalContextTracker(this.toolRegistry.getExternalContextTracker());
        this.toolRegistry.setMemoryWriter((fact, scope, replaceId, keepBoth) ->
                memoryManager.storeFact(fact, scope, replaceId, keepBoth).describe());
        conversation.append(LlmClient.Message.system(buildSystemPrompt()), "system_prompt");
    }

    /**
     * Attaches the append-only session ledger used by the CLI entry point. Existing
     * in-memory history is not replayed except for the current system prompt, because
     * callers attach the ledger immediately after constructing the Agent.
     */
    public void setConversationLedger(ConversationLedger conversationLedger) {
        conversation.attachLedger(conversationLedger);
    }

    public void setLlmClient(LlmClient llmClient) {
        this.llmClient = llmClient;
        this.memoryManager.setLlmClient(llmClient);
        this.autoCompactionManager.setLlmClient(llmClient);
        this.toolRegistry.setContextProfile(memoryManager.getContextProfile());
        this.toolRegistry.setCurrentModel(llmClient.getProviderName(), llmClient.getModelName());
    }

    /**
     * Phase 3 opt-in: the CLI owns the turn lifecycle and enables this only for an
     * interactive inline ReAct run after the unified terminal input path is ready.
     */
    public void configureSteeringSafePoint(TurnInputManager manager, String turnId) {
        this.steeringSafePoint = new ReActSteeringSafePoint(manager, turnId);
    }

    /** Clear the per-turn hook so a later legacy/Plan/Team run cannot reuse it. */
    public void clearSteeringSafePoint() {
        this.steeringSafePoint = null;
    }

    public void setExternalContextSupplier(Supplier<String> externalContextSupplier) {
        this.externalContextSupplier = externalContextSupplier == null ? () -> "" : externalContextSupplier;
    }

    /** /skill use：把 Skill 正文作为内部消息放进当前对话。返回空串表示成功，否则是不能加载的原因。 */
    public String loadSkillForUser(com.haocli.skill.Skill skill) {
        com.haocli.tool.LoadedSkillMessages.UserLoad load =
                com.haocli.tool.LoadedSkillMessages.forUser(skill, skillRegistry, conversation.messages());
        if (load.message().isEmpty()) {
            return load.reason();
        }
        conversation.append(LlmClient.Message.user(load.message()), "skill_injection");
        return "";
    }

    public void setSkillRegistry(SkillRegistry skillRegistry) {
        this.skillRegistry = skillRegistry;
    }

    public void setRenderer(Renderer renderer) {
        this.renderer = renderer;
    }

    public void setReturnFinalResponseWhenStreamed(boolean returnFinalResponseWhenStreamed) {
        this.returnFinalResponseWhenStreamed = returnFinalResponseWhenStreamed;
    }

    /** 订阅每轮执行的结构化事件（无界面模式、Runtime API 等用）；传 null 取消订阅。 */
    public void setEventListener(com.haocli.agent.event.AgentEventListener listener) {
        this.eventListener = listener == null ? com.haocli.agent.event.AgentEventListener.NONE : listener;
    }

    /** 每轮的硬上限（模型请求次数、总 Token、时间）；传 null 表示不限。 */
    public void setRunLimits(RunLimits limits) {
        this.runLimits = limits == null ? RunLimits.UNLIMITED : limits;
    }

    RunLimits runLimits() {
        return runLimits;
    }

    /**
     * 注入 HITL 启用状态的快照源，用于状态栏 / StatusInfo 显示。
     * Main 启动后用 {@code reactAgent.setHitlEnabledSupplier(hitlHandler::isEnabled)} 接进来。
     */
    public void setHitlEnabledSupplier(Supplier<Boolean> supplier) {
        this.hitlEnabledSupplier = supplier == null ? () -> false : supplier;
    }

    /** 状态栏左侧的会话模式文案（auto / plan / yolo / ask），由 CLI 的模式切换提供。 */
    public void setSessionModeSupplier(Supplier<String> supplier) {
        this.sessionModeSupplier = supplier == null ? () -> null : supplier;
    }

    /**
     * 获取渲染器；首次调用时如果未设置，懒加载一个 {@link PlainRenderer} 兜底，
     * 保证旧调用方（构造 Agent 后没有 setRenderer 的代码、单测等）行为不变。
     */
    private Renderer renderer() {
        if (renderer == null) {
            renderer = new PlainRenderer();
        }
        return renderer;
    }

    /**
     * 运行 Agent 循环
     */
    public String run(String userInput) {
        return run(userInput, userInput);
    }

    /**
     * Runs with expanded delivery content while deriving tool authority only from
     * the text the user actually submitted.
     */
    public String run(String userInput, String submittedUserInput) {
        return runInternal(userInput, submittedUserInput, false, false, AgentLoop.Checkpoints.NONE);
    }

    /**
     * Runs an input that a trusted caller has already classified as an explicit task envelope.
     * URL provenance and no-web rules still come from {@code submittedUserInput}; only the
     * bare-title actionability heuristic is bypassed.
     */
    public String runExplicitTask(String userInput, String submittedUserInput) {
        return runInternal(userInput, submittedUserInput, true, false, AgentLoop.Checkpoints.NONE);
    }

    public enum CheckpointPoint { BEFORE_MODEL, BEFORE_FINALIZATION, BEFORE_TOOLS, AFTER_TOOLS }

    /**
     * Background tasks may restore an already delivered prompt and require a committed
     * checkpoint before advancing. A persistence exception stops the turn.
     */
    public String runCheckpointed(String prompt, String taskId, List<LlmClient.Message> restored,
                                  Consumer<CheckpointPoint> checkpoint) {
        Objects.requireNonNull(checkpoint, "checkpoint");
        boolean continuing = !restored.isEmpty();
        if (continuing) resumeConversation(taskId, restored);
        AgentLoop.Checkpoints checkpoints = new AgentLoop.Checkpoints(
                () -> checkpoint.accept(CheckpointPoint.BEFORE_MODEL),
                () -> checkpoint.accept(CheckpointPoint.BEFORE_FINALIZATION),
                () -> checkpoint.accept(CheckpointPoint.BEFORE_TOOLS),
                () -> checkpoint.accept(CheckpointPoint.AFTER_TOOLS));
        return runInternal(prompt, prompt, false, continuing, checkpoints);
    }

    private String runInternal(String userInput, String submittedUserInput, boolean explicitTaskEnvelope,
                               boolean continuing, AgentLoop.Checkpoints checkpoints) {
        log.info("ReAct run started: inputLength={}", userInput == null ? 0 : userInput.length());
        TurnToolPolicy turnToolPolicy = explicitTaskEnvelope
                ? TurnToolPolicy.forExplicitTask(
                        submittedUserInput,
                        toolRegistry.isSharedBrowserSession(),
                        toolRegistry.hasAgentOwnedCurrentBrowserPage())
                : TurnToolPolicy.fromUserInput(
                        submittedUserInput,
                        toolRegistry.isSharedBrowserSession(),
                        toolRegistry.hasAgentOwnedCurrentBrowserPage());
        if (turnToolPolicy.headlineOnly()) {
            renderer().stream().println(AnsiStyle.subtle(
                    "  ℹ 这句输入看起来是标题或摘录，本轮未开放联网工具；需要搜索或抓取时请说明要做什么"));
        }
        conversation.pruneHistoricalImages("before_next_turn");
        if (!continuing) {
            recordExpandedMcpResources(userInput, submittedUserInput);
            storeExplicitBrowserMemoryHint(userInput);
        }

        refreshSystemPrompt(userInput);

        if (!continuing) {
            conversation.append(ImageReferenceParser.userMessage(
                    userInput, Path.of(toolRegistry.getProjectPath())), "user_input");
            String memory = memoryManager.buildTurnMemoryMessage(userInput, conversation.messages());
            if (!memory.isEmpty()) {
                conversation.append(LlmClient.Message.user(memory), "memory_context");
            }
        }

        // 终端和外部订阅者（无界面模式、Runtime API）看的是同一串事件；终端先画，订阅者后收。
        TerminalEventRenderer terminal = new TerminalEventRenderer(renderer(), this::pushStatus);
        com.haocli.agent.event.AgentEventListener external = eventListener;
        com.haocli.agent.event.AgentEventListener events = event -> {
            deliver(terminal, event);
            deliver(external, event);
        };
        AgentLoop.Turn turn = new AgentLoop.Turn(
                llmClient,
                turnToolPolicy,
                steeringSafePoint,
                new ReActHost(submittedUserInput, terminal),
                () -> memoryManager.getContextProfile().compressionTriggerTokens(),
                events,
                runLimits, true, checkpoints);
        // 主 Agent 这一轮可以通过 agent 工具派子 Agent。带检查点的后台任务不开放：子 Agent 的中间步骤没有检查点。
        SubAgentRunner subAgents = harness.subAgents() && checkpoints == AgentLoop.Checkpoints.NONE
                ? new SubAgentRunner(llmClient, toolRegistry, turnToolPolicy, conversation.ledger(), harness,
                        () -> memoryManager.getContextProfile().compressionTriggerTokens(),
                        this::subAgentSystemPrompt, events)
                : null;
        ToolRegistry.SubAgentLauncher outerLauncher = toolRegistry.bindSubAgentLauncher(subAgents);
        try {
            return loop.run(turn).text();
        } finally {
            toolRegistry.bindSubAgentLauncher(outerLauncher);
            if (subAgents != null) subAgents.close();
        }
    }

    /** 一个订阅者出错不能影响另一个，也不能打断任务。 */
    private static void deliver(com.haocli.agent.event.AgentEventListener listener,
                                com.haocli.agent.event.AgentEvent event) {
        try {
            listener.onEvent(event);
        } catch (RuntimeException e) {
            log.warn("Agent event listener failed on {}", event.getClass().getSimpleName(), e);
        }
    }

    /**
     * 清空对话历史并重建基础系统提示，不影响长期记忆条目
     */
    public void clearHistory() {
        memoryManager.getExternalContextTracker().reset();
        conversation.clearHistory("slash_clear");
        taskHint = "";
        conversation.replaceSystemPrompt(LlmClient.Message.system(buildSystemPrompt()), "history_reset");
    }

    /**
     * /resume：用以前某个会话的对话替换当前对话。system prompt 按当前项目重新生成，
     * 恢复后的对话会作为检查点写进本次会话记录，所以本次会话之后也能再被恢复。
     */
    public void resumeConversation(String fromSessionId, List<LlmClient.Message> messages) {
        resumeConversation(fromSessionId, messages, 0L);
    }

    public void resumeConversation(String fromSessionId, List<LlmClient.Message> messages, long lastModelRequestMillis) {
        memoryManager.getExternalContextTracker().reset();
        taskHint = "";
        conversation.restoreHistory(LlmClient.Message.system(buildSystemPrompt()), messages, fromSessionId,
                lastModelRequestMillis);
        recordRestoredExternalContext(conversation.messages());
    }

    /** 恢复的对话里读过网页、浏览器、MCP 或 curl 结果时，照样暂停自动写记忆。 */
    private void recordRestoredExternalContext(List<LlmClient.Message> messages) {
        com.haocli.memory.ExternalContextTracker tracker = memoryManager.getExternalContextTracker();
        for (LlmClient.Message message : messages) {
            if ("user".equals(message.role())
                    && message.content() != null
                    && message.content().contains("<resource server=\"")) {
                tracker.record("mcp_resource_mention");
            }
            if (message.toolCalls() == null) {
                continue;
            }
            for (LlmClient.ToolCall toolCall : message.toolCalls()) {
                if (toolCall == null || toolCall.function() == null) {
                    continue;
                }
                String name = toolCall.function().name();
                if (!tracker.recordToolResult(name)
                        && com.haocli.memory.ExternalContextTracker.isRecordedWebCommand(
                                name, toolCall.function().arguments())) {
                    tracker.record("execute_command(curl/wget)");
                }
            }
        }
    }

    /**
     * 手动压缩当前 ReAct 对话历史，不等待上下文窗口阈值触发。
     */
    public CompactionResult compactHistoryNow() {
        long beforeTokens = estimateCurrentContextTokens();
        try {
            // 压缩记录和检查点由 ConversationContext 写。
            AutoCompactionManager.Result result = conversation.compactNow();
            return new CompactionResult(result.compacted(), beforeTokens, estimateCurrentContextTokens(), null);
        } catch (Exception e) {
            log.warn("manual conversationHistory compaction failed", e);
            return new CompactionResult(false, beforeTokens, estimateCurrentContextTokens(), e.getMessage());
        }
    }

    public record CompactionResult(boolean compacted, long beforeTokens, long afterTokens, String error) {
    }

    /** 当前状态栏快照：ctx 表示下一轮请求仍会携带的上下文估算，不含累计 in/out 用量。 */
    public StatusInfo currentStatus(String phase) {
        String normalizedPhase = phase == null || phase.isBlank() ? "idle" : phase;
        String model = llmClient == null ? "—" : com.haocli.llm.ModelCatalog.statusName(llmClient.getProviderName(), llmClient.getModelName());
        long contextWindow = llmClient == null ? 0L : llmClient.maxContextWindow();
        boolean hitl = Boolean.TRUE.equals(hitlEnabledSupplier.get());
        long contextTokens = estimateCurrentContextTokens();
        if ("idle".equals(normalizedPhase)) {
            return StatusInfo.idle(model, contextWindow, contextTokens, hitl).withSessionMode(sessionModeSupplier.get());
        }
        return StatusInfo.active(model, contextWindow, contextTokens, hitl, normalizedPhase)
                .withSessionMode(sessionModeSupplier.get());
    }

    /**
     * 每轮开始时重新组装 system prompt，内容真的变了（改了 HAO.md、启停了 Skill、跨天）才替换。
     * 它排在请求最前面，改一次后面整段对话的提示缓存就失效，所以随用户每句话变化的内容不放进来。
     */
    private void refreshSystemPrompt(String userInput) {
        if (taskHint.isEmpty() && userInput != null) {
            taskHint = userInput;
        }
        String prompt = buildSystemPrompt();
        if (!prompt.equals(conversation.messages().get(0).content())) {
            conversation.replaceSystemPrompt(LlmClient.Message.system(prompt), "system_prompt_refresh");
        }
    }

    /** 子 Agent 的系统提示词：同样的项目规则和 Skill 索引，不带主对话的长期记忆；不改 /context 显示的组成。 */
    private String subAgentSystemPrompt() {
        List<com.haocli.prompt.ContextBlock> shown = lastPromptBlocks;
        try {
            return buildBaseSystemPrompt();
        } finally {
            lastPromptBlocks = shown;
        }
    }

    /** 系统属性 haocli.coordinator=on 时启动就是协调者模式。 */
    public static final String COORDINATOR_PROPERTY = "haocli.coordinator";

    private static boolean coordinatorFromSystem() {
        String value = System.getProperty(COORDINATOR_PROPERTY);
        return value != null && java.util.Set.of("on", "true", "1", "yes").contains(value.trim().toLowerCase());
    }

    public boolean coordinatorMode() {
        return toolRegistry.coordinatorMode();
    }

    /** 切换协调者模式并重建系统提示词（会让提示缓存前缀失效一次）。 */
    public void setCoordinatorMode(boolean on) {
        if (toolRegistry.coordinatorMode() == on) return;
        toolRegistry.setCoordinatorMode(on);
        conversation.replaceSystemPrompt(LlmClient.Message.system(buildSystemPrompt()), "coordinator_mode");
    }

    private String buildSystemPrompt() {
        return buildBaseSystemPrompt() + (toolRegistry.coordinatorMode() ? CoordinatorPrompt.TEXT : "");
    }

    private String buildBaseSystemPrompt() {
        List<com.haocli.prompt.ContextBlock> blocks = promptAssembler.assembleBlocks(PromptMode.AGENT,
                PromptContext.builder()
                        .projectMemoryContext(buildProjectMemoryContext())
                        .externalContext(buildExternalContext())
                        .skillIndex(buildSkillIndex())
                        .toolsEnabled(llmClient == null || llmClient.supportsTools())
                        .build());
        // 系统提示词最多占模型窗口的四分之一；超出时按优先级省略非固定块（固定的内置规则不动）
        int window = llmClient == null ? 0 : llmClient.maxContextWindow();
        blocks = PromptAssembler.fitToBudget(blocks, window > 0 ? window / 4 : 0);
        lastPromptBlocks = blocks;
        return PromptAssembler.render(blocks);
    }

    /** 最近一次装配的系统提示词块（/context 按块显示占用）。 */
    public List<com.haocli.prompt.ContextBlock> lastPromptBlocks() {
        return lastPromptBlocks;
    }

    private void reportAutomaticallySavedFacts(String submittedUserInput) {
        List<com.haocli.memory.MemoryEntry> saved = memoryManager.extractFactsFromUserTurn(submittedUserInput);
        if (!saved.isEmpty()) {
            renderer().stream().println("💾 自动提取并保存 " + saved.size()
                    + " 条项目事实（待核实；可用 /memory list 查看和删除）。");
        }
    }

    /**
     * 会话的第一句输入：Skill 索引和 HAO.md 目录放不下时，按它把相关的排在前面；还没输入时为空。
     * 整段会话不再换，换了 system prompt 就会跟着变；/clear 和 /resume 之后重新取。
     */
    private String taskHint = "";

    private boolean skillExposureRecorded;

    private String buildSkillIndex() {
        if (skillRegistry == null) return "";
        try {
            String index = SkillIndexFormatter.format(skillRegistry.enabledSkills(), taskHint);
            if (!skillExposureRecorded && skillRegistry.stateStore() != null) {
                skillExposureRecorded = true;
                skillRegistry.stateStore().recordExposure(skillRegistry.enabledSkills().stream()
                        .map(com.haocli.skill.Skill::name).filter(index::contains).toList());
            }
            return index;
        } catch (Exception e) {
            log.warn("Failed to build skill index", e);
            return "";
        }
    }

    private String buildExternalContext() {
        if (!memoryManager.getContextProfile().mcpResourceIndexEnabled()) {
            return "";
        }
        try {
            String context = externalContextSupplier.get();
            return context == null ? "" : context.trim();
        } catch (Exception e) {
            log.warn("Failed to build external context", e);
            return "";
        }
    }

    private String buildProjectMemoryContext() {
        try {
            return ProjectMemoryLoader.createDefault(Path.of(toolRegistry.getProjectPath())).loadForPrompt(taskHint);
        } catch (Exception e) {
            log.warn("Failed to load HAO.md project memory", e);
            return "";
        }
    }

    /**
     * 获取对话历史（用于调试）
     */
    public List<LlmClient.Message> getConversationHistory() {
        return new ArrayList<>(conversation.messages());
    }

    public ConversationLedger getConversationLedger() {
        return conversation.ledger();
    }

    /**
     * 获取记忆管理器
     */
    public MemoryManager getMemoryManager() {
        return memoryManager;
    }

    /** 用户输入里展开的 MCP resource 正文同样是外部内容，按会话记一次来源。 */
    private void recordExpandedMcpResources(String userInput, String submittedUserInput) {
        if (userInput == null || userInput.equals(submittedUserInput)) {
            return;
        }
        if (userInput.contains("<resource server=\"")) {
            memoryManager.getExternalContextTracker().record("mcp_resource_mention");
        }
    }

    /**
     * 自动写记忆路径：用户说“记住 + 复用已登录 Chrome”时直接保存一条登录态偏好。站点域名取自
     * 最近上下文，可能来自网页或 MCP 结果，所以会话接触过外部内容时跳过，交给模型按用户原文
     * 调用 save_memory（显式保存会在 metadata 里记录外部上下文来源）。
     */
    private void storeExplicitBrowserMemoryHint(String userInput) {
        if (memoryManager.blocksAutomaticMemory()) {
            log.info("Skip automatic browser-login memory hint: session has external context {}",
                    memoryManager.getExternalContextTracker().sources());
            return;
        }
        List<String> recentTexts = conversation.messages().stream()
                .map(LlmClient.Message::content)
                .filter(content -> content != null && !content.isBlank())
                .toList();
        String fact = ExplicitMemoryHints.browserLoginFact(userInput, recentTexts);
        if (fact != null && !fact.isBlank()) {
            memoryManager.storeFact(fact, "global");
        }
    }

    static java.util.Map<com.haocli.prompt.ContextBlock.Source, Integer> promptBlockTokens(
            List<com.haocli.prompt.ContextBlock> blocks) {
        java.util.Map<com.haocli.prompt.ContextBlock.Source, Integer> bySource =
                new java.util.EnumMap<>(com.haocli.prompt.ContextBlock.Source.class);
        for (com.haocli.prompt.ContextBlock block : blocks) {
            bySource.merge(block.source(), block.estimatedTokens(), Integer::sum);
        }
        return bySource;
    }

    public String getContextStatus() {
        com.haocli.context.ContextProfile profile = memoryManager.getContextProfile();
        int window = profile.maxContextWindow();
        int triggerTokens = profile.compressionTriggerTokens();

        // 分类估算 token 占用
        int systemTokens = 0, userTokens = 0, assistantTokens = 0, toolTokens = 0, memoryTokens = 0;
        int systemCount = 0, userCount = 0, assistantCount = 0, toolCount = 0;
        for (LlmClient.Message msg : conversation.messages()) {
            int t = com.haocli.memory.TokenBudget.estimateMessagesTokens(java.util.List.of(msg));
            if (InternalUserMessages.isMemoryContext(msg)) memoryTokens += t;
            switch (msg.role()) {
                case "system" -> { systemTokens += t; systemCount++; }
                case "user" -> { userTokens += t; userCount++; }
                case "assistant" -> { assistantTokens += t; assistantCount++; }
                case "tool" -> { toolTokens += t; toolCount++; }
            }
        }
        int messagesTokens = userTokens + assistantTokens + toolTokens;
        int toolsSchemaTokens = estimateToolsSchemaTokens();
        int total = systemTokens + messagesTokens + toolsSchemaTokens;
        double ratio = window > 0 ? (double) total / window : 0;
        int triggerRemaining = Math.max(0, triggerTokens - total);

        StringBuilder sb = new StringBuilder();
        sb.append(String.format("📊 Context Usage   %s   window: %s%n",
                modelLabel(), formatTokens(window)));
        sb.append("\n  ").append(progressBar(ratio, 30))
                .append(String.format("  %d%%  (%s / %s)%n",
                        (int) Math.round(ratio * 100), formatTokens(total), formatTokens(window)));
        sb.append("\n  当前占用细分:\n");
        sb.append(formatLine("System prompt",      systemTokens,    window, systemCount));
        for (java.util.Map.Entry<com.haocli.prompt.ContextBlock.Source, Integer> entry
                : promptBlockTokens(lastPromptBlocks).entrySet()) {
            sb.append(String.format("      · %-20s %8s%n", entry.getKey().label(), formatTokens(entry.getValue())));
        }
        sb.append(formatLine("Tools schema",       toolsSchemaTokens, window, -1));
        sb.append(formatLine("Conversation",       messagesTokens, window,
                userCount + assistantCount + toolCount));
        if (memoryTokens > 0) {
            sb.append(String.format("      · %-20s %8s%n", "长期记忆", formatTokens(memoryTokens)));
        }
        sb.append("    ─────────────────────────────────\n");
        sb.append(String.format("    合计:              %8s  (%4.1f%%)%n",
                formatTokens(total), ratio * 100));
        sb.append(String.format("%n  压缩阈值: %s (%d%%)   距压缩还有: %s%n",
                formatTokens(triggerTokens),
                (int) (profile.compressionTriggerRatio() * 100),
                formatTokens(triggerRemaining)));
        sb.append("  Micro-Compact（空闲清理）  ")
                .append(harness.contextFold() ? "距上次调用超过 60 分钟，保留最近 5 条可重新获取的结果" : "关闭")
                .append("\n");
        sb.append("  Context Collapse（请求投影）  ")
                .append(harness.contextClearing() && autoCompactionManager.toolResultClearingConfig().enabled()
                        ? formatTokens((int) Math.ceil(triggerTokens * 0.90)) + " 触发，"
                          + formatTokens((int) Math.ceil(triggerTokens * 0.95)) + " 升级"
                        : "关闭")
                .append("\n");
        sb.append("  自动压缩: ")
                .append(autoCompactionManager.isSessionMemoryEnabled()
                        ? "Session Memory 优先，完整摘要回退"
                        : "完整摘要（Session Memory 实验开关关闭）")
                .append("\n");
        if (conversation.summaryFailures() > 0) {
            sb.append("  自动摘要熔断: 连续失败 ").append(conversation.summaryFailures()).append("/")
                    .append(ConversationContext.SUMMARY_FAILURE_LIMIT)
                    .append(conversation.summaryBreakerOpen() ? "，已暂停自动摘要（/compact 手动压缩成功后恢复）" : "")
                    .append("\n");
        }
        sb.append("  MCP resources 自动索引: ")
                .append(profile.mcpResourceIndexEnabled() ? "开启" : "关闭（window 不足 32k）")
                .append("\n");
        sb.append("  prompt cache: ").append(profile.promptCacheMode()).append("\n");
        sb.append("  协调者模式: ").append(toolRegistry.coordinatorMode()
                ? "开（主 Agent 只派活和只读，/coordinator off 关闭）" : "关（/coordinator on 开启）").append("\n");
        sb.append("  子 Agent: 同一轮最多并行 ").append(SubAgentRunner.maxParallel()).append(" 个只读子 Agent，自定义类型 ")
                .append(toolRegistry.agentDefinitions().all().size()).append(" 个，后台运行中 ")
                .append(toolRegistry.agentRegistry().activeBackground()).append(" 个（/agents 查看）\n");
        long injectedRules = com.haocli.prompt.NestedProjectMemory.loadedPaths(conversation.messages()).stream()
                .filter(path -> path.startsWith(com.haocli.prompt.ProjectRules.DIR + "/")).count();
        sb.append("  路径规则: ").append(com.haocli.prompt.ProjectRules.count(Path.of(toolRegistry.getProjectPath())))
                .append(" 个（").append(com.haocli.prompt.ProjectRules.DIR)
                .append("/，读写匹配的文件时注入一次），本会话上下文里已有 ").append(injectedRules).append(" 个\n");
        List<String> ruleWarnings = com.haocli.prompt.ProjectRules.warnings(Path.of(toolRegistry.getProjectPath()));
        if (!ruleWarnings.isEmpty()) {
            sb.append("  规则提示: ").append(ruleWarnings.size()).append(" 条（只提示，不影响加载）\n");
            ruleWarnings.stream().limit(3).forEach(w -> sb.append("    - ").append(w).append("\n"));
        }
        com.haocli.tool.DeferredToolConfig deferred = com.haocli.tool.DeferredToolConfig.fromSystem();
        sb.append("  MCP 工具延迟加载: ").append(deferred.enabled()
                ? "开启（工具定义超过输入预算 " + deferred.enablePercent() + "% 时生效，生效后用 tool_search 加载）"
                : "关闭（-Dhaocli.tools.defer=on 开启）").append("\n");
        sb.append("\n");
        sb.append(memoryManager.getSystemStatus());
        return sb.toString();
    }

    private String modelLabel() {
        if (llmClient == null) return "(no model)";
        return llmClient.getModelName() + " (" + llmClient.getProviderName() + ")";
    }

    private int estimateToolsSchemaTokens() {
        try {
            return com.haocli.memory.MemoryEntry.estimateTokens(
                    new ObjectMapper().writeValueAsString(toolRegistry.getToolDefinitions()));
        } catch (Exception e) {
            return 0;
        }
    }

    private long estimateCurrentContextTokens() {
        return conversation.estimateRequestTokens();
    }


    private static String formatLine(String label, int tokens, int window, int count) {
        double pct = window > 0 ? (double) tokens / window * 100 : 0;
        String countLabel = count >= 0 ? String.format("  [%d 条]", count) : "";
        return String.format("    %-18s %8s  (%4.1f%%)%s%n",
                label + ":", formatTokens(tokens), pct, countLabel);
    }

    private static String progressBar(double ratio, int width) {
        ratio = Math.max(0, Math.min(1, ratio));
        int filled = (int) Math.round(ratio * width);
        StringBuilder bar = new StringBuilder("[");
        for (int i = 0; i < width; i++) {
            bar.append(i < filled ? '█' : '░');
        }
        bar.append("]");
        return bar.toString();
    }

    private static String formatTokens(int tokens) {
        if (tokens >= 1_000_000) return String.format("%.1fM", tokens / 1_000_000.0);
        if (tokens >= 1_000)     return String.format("%.1fk", tokens / 1_000.0);
        return String.valueOf(tokens);
    }

    /**
     * 获取工具注册表（用于同步项目路径等配置）
     */
    public ToolRegistry getToolRegistry() {
        return toolRegistry;
    }

    /** 把本轮累计 Token、耗时、HITL 状态推送给 renderer 状态栏（数字来自 Agent 事件）。 */
    private void pushStatus(long inputTokens, long outputTokens, long cachedInputTokens, long elapsedMs,
                            String phase) {
        try {
            String model = llmClient == null ? "—" : com.haocli.llm.ModelCatalog.statusName(llmClient.getProviderName(), llmClient.getModelName());
            long contextWindow = llmClient == null ? 0L : llmClient.maxContextWindow();
            boolean hitl = Boolean.TRUE.equals(hitlEnabledSupplier.get());
            String cost = TokenUsageFormatter.estimatedCostCny(
                    llmClient, (int) inputTokens, (int) outputTokens, (int) cachedInputTokens);
            renderer().updateStatus(StatusInfo.tokens(
                    model,
                    contextWindow,
                    estimateCurrentContextTokens(),
                    inputTokens,
                    outputTokens,
                    cachedInputTokens,
                    cost,
                    hitl,
                    elapsedMs,
                    phase == null || phase.isBlank()
                            ? (inputTokens + outputTokens > 0 || elapsedMs > 0 ? "running" : "idle")
                            : phase).withSessionMode(sessionModeSupplier.get()));
        } catch (Exception e) {
            log.debug("status push failed", e);
        }
    }

    private String formatUserFacingResponse(String reasoningContent, String answer) {
        String normalizedReasoning = reasoningContent == null ? "" : reasoningContent.trim();
        String normalizedAnswer = answer == null ? "" : answer.trim();

        if (!renderer().rendersReasoning() || normalizedReasoning.isEmpty()) {
            return normalizedAnswer;
        }
        if (normalizedAnswer.isEmpty()) {
            return "🧠 思考过程:\n" + normalizedReasoning;
        }
        return "🧠 思考过程:\n" + normalizedReasoning + "\n\n▪ " + normalizedAnswer;
    }

    /** 内核需要的收尾动作（显示走事件，由 {@link TerminalEventRenderer} 负责）。 */
    private final class ReActHost implements AgentLoop.Host {
        private final String submittedUserInput;
        private final TerminalEventRenderer terminal;

        private ReActHost(String submittedUserInput, TerminalEventRenderer terminal) {
            this.submittedUserInput = submittedUserInput;
            this.terminal = terminal;
        }

        @Override
        public boolean answerStreamed() {
            return terminal.hasStreamedOutput();
        }

        @Override
        public String formatAnswer(String reasoningTranscript, String answer) {
            return formatUserFacingResponse(reasoningTranscript, answer);
        }

        @Override
        public boolean returnFinalResponseWhenStreamed() {
            return returnFinalResponseWhenStreamed;
        }

        @Override
        public void recordTokenUsage(AgentBudget budget) {
            memoryManager.recordTokenUsage(
                    budget.totalInputTokens(), budget.totalOutputTokens(), budget.totalCachedInputTokens());
        }

        @Override
        public void afterFinalAnswer() {
            reportAutomaticallySavedFacts(submittedUserInput);
        }
    }
}
