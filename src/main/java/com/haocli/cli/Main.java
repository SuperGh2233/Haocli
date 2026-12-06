package com.haocli.cli;

import com.haocli.agent.Agent;
import com.haocli.agent.AgentOrchestrator;
import com.haocli.agent.PlanExecuteAgent;
import com.haocli.browser.BrowserAuditMetadata;
import com.haocli.browser.BrowserConnectivityCheck;
import com.haocli.browser.BrowserGuard;
import com.haocli.browser.BrowserSession;
import com.haocli.browser.SensitivePagePolicy;
import com.haocli.config.DotEnv;
import com.haocli.config.HaoCliConfig;
import com.haocli.hitl.HitlToolRegistry;
import com.haocli.hitl.SwitchableHitlHandler;
import com.haocli.hitl.RendererHitlHandler;
import com.haocli.hitl.PermissionRule;
import com.haocli.hitl.PermissionRuleStore;
import com.haocli.hitl.TerminalHitlHandler;
import com.haocli.history.ConversationLedger;
import com.haocli.harness.BetterHarnessOptions;
import com.haocli.harness.BetterHarnessRunner;
import com.haocli.llm.LlmClient;
import com.haocli.llm.ModelCatalog;
import com.haocli.llm.LlmClientFactory;
import com.haocli.memory.LongTermMemory;
import com.haocli.memory.MemoryCommandArgs;
import com.haocli.memory.ExperienceMemory;
import com.haocli.memory.MemoryEntry;
import com.haocli.memory.ExternalContextTracker;
import com.haocli.memory.MemoryManager;
import com.haocli.memory.MemoryWriteResult;
import com.haocli.render.Renderer;
import com.haocli.render.RendererFactory;
import com.haocli.render.StatusInfo;
import com.haocli.render.inline.InlineRenderer;
import com.haocli.image.ClipboardImage;
import com.haocli.mcp.McpServer;
import com.haocli.mcp.McpServerManager;
import com.haocli.mcp.McpServerStatus;
import com.haocli.mcp.mention.AtMentionExpander;
import com.haocli.plan.ExecutionPlan;
import com.haocli.hitl.ApprovalPolicy;
import com.haocli.policy.AuditLog;
import com.haocli.runtime.CancellationContext;
import com.haocli.runtime.CancellationToken;
import com.haocli.runtime.graph.GraphRunStore;
import com.haocli.runtime.input.TurnInputManager;
import com.haocli.runtime.api.RuntimeApiServer;
import com.haocli.runtime.api.RuntimeThreadStore;
import com.haocli.runtime.task.DurableTaskManager;
import com.haocli.runtime.task.TaskCommandFormatter;
import com.haocli.snapshot.RestoreResult;
import com.haocli.snapshot.SnapshotService;
import com.haocli.snapshot.TurnSnapshot;
import com.haocli.skill.SkillRegistry;
import com.haocli.util.AnsiStyle;
import com.haocli.util.TerminalInputLock;
import com.haocli.util.TerminalMarkdownRenderer;
import org.jline.terminal.Terminal;
import org.jline.terminal.TerminalBuilder;
import org.jline.terminal.Attributes;
import org.jline.reader.LineReader;
import org.jline.reader.LineReaderBuilder;
import org.jline.reader.MaskingCallback;
import org.jline.reader.EndOfFileException;
import org.jline.reader.UserInterruptException;
import org.jline.reader.Reference;
import org.jline.widget.AutosuggestionWidgets;
import org.jline.widget.AutopairWidgets;
import org.jline.keymap.KeyMap;

import java.io.File;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;

/**
 * Hao CLI v16.1.0 - Terminal-First Agent IDE
 * 支持 ReAct、Plan-and-Execute、Memory、Multi-Agent、HITL、并行工具调用、多模型切换、MCP、CDP 会话复用
 * 第 15 期新增：Skill 系统（三层加载 + load_skill 工具 + 同轮正文注入）、内置 web-access skill
 * 第 16 期新增：TUI 界面（Lanterna 3）、文件树浏览、代码高亮、对话历史可视化、配置管理面板
 * 第 16.1 期形态修正：抽出 Renderer 接口 + 三个实现（inline/lanterna/plain），默认形态切换为 inline 流式 TUI（Claude Code 风格）
 *   - inline 流式：prompt 下方 inline 状态区、行内可折叠工具块、行内 git diff、单字符 HITL 提示、命令 palette
 *   - lanterna：保留 phase-16 全屏窗口（向后兼容 HAOCLI_TUI=true）
 *   - plain：纯 println 兜底
 * HITL 增强：路径围栏（PathGuard）、命令快速拒绝（CommandGuard）、操作审计链（AuditLog）—— 见 com.haocli.policy
 */
public class Main {
    public static final String VERSION = "16.1.0";
    private static final String LOG_DIR_PROPERTY = "haocli.log.dir";
    private static final String LOG_LEVEL_PROPERTY = "haocli.log.level";
    private static final String LOG_MAX_HISTORY_PROPERTY = "haocli.log.maxHistory";
    private static final String LOG_MAX_FILE_SIZE_PROPERTY = "haocli.log.maxFileSize";
    private static final String LOG_TOTAL_SIZE_CAP_PROPERTY = "haocli.log.totalSizeCap";
    private static final Pattern SENSITIVE_FLAG_VALUE = Pattern.compile(
            "(?i)(--?(?:api[_-]?key|authorization|password|passwd|secret|token)\\s+)(\\S+)");
    private static final Pattern SENSITIVE_ASSIGNMENT = Pattern.compile(
            "(?i)((?:api[_-]?key|authorization|password|passwd|secret|token)\\s*[=:]\\s*)(\\S+)");
    private static final int CTRL_O = 15;
    static String handleMcpOAuthCommand(CliCommandParser.ParsedCommand command,
                                       McpServerManager manager, java.util.function.Consumer<String> output) {
        if (command.payload() == null || command.payload().isBlank() || command.payload().matches(".*\\s.*"))
            return "❌ 用法：/mcp login <name> 或 /mcp logout <name>";
        return command.type() == CliCommandParser.CommandType.MCP_LOGIN
                ? manager.login(command.payload(), output) : manager.logout(command.payload());
    }

    static String handlePermissionsCommand(PermissionRuleStore store, String payload, Path projectPath) {
        if (store == null) {
            return "❌ 永久权限规则未启用：存储路径未通过安全检查。";
        }
        final String projectRoot;
        try {
            projectRoot = projectPath.toRealPath().toString();
            store.requireOutsideProject(projectPath);
        } catch (IOException | RuntimeException error) {
            return "❌ 当前项目路径或权限规则存储不安全：" + error.getMessage();
        }

        String command = payload == null || payload.isBlank() ? "list" : payload.trim();
        String[] parts = command.split(" +");
        try {
            if (parts.length == 1 && parts[0].equalsIgnoreCase("list")) {
                List<PermissionRule> rules = store.load().stream()
                        .filter(rule -> rule.projectRoot().equals(projectRoot)).toList();
                if (rules.isEmpty()) return "当前项目没有永久授权规则。\n使用 /permissions 查看规则管理帮助。";
                StringBuilder out = new StringBuilder("当前项目永久授权规则（").append(rules.size()).append(" 条）：\n");
                for (PermissionRule rule : rules) {
                    out.append("- ").append(rule.id()).append(" | ").append(rule.effect())
                            .append(" | ").append(com.haocli.hitl.ApprovalRequest.encodeForDisplay(
                                    com.haocli.hitl.ApprovalRequest.scopeDescription(rule)));
                    String binding = com.haocli.hitl.ApprovalRequest.bindingDescription(rule);
                    if (binding != null) out.append(" | ").append(binding);
                    out.append("\n");
                }
                out.append("\n/permissions revoke <rule-id> - 撤销一条规则\n")
                        .append("/permissions clear --confirm - 清除当前项目全部规则");
                return out.toString();
            }
            if (parts.length == 2 && parts[0].equalsIgnoreCase("revoke")) {
                boolean removed = store.remove(parts[1], projectRoot);
                return removed ? "✅ 已撤销当前项目规则：" + parts[1]
                        : "⚠️ 未找到属于当前项目的规则：" + parts[1];
            }
            if (parts.length == 1 && parts[0].equalsIgnoreCase("clear")) {
                return "⚠️ 此操作会清除当前项目的全部永久授权规则。\n如确认，请执行：/permissions clear --confirm";
            }
            if (parts.length == 2 && parts[0].equalsIgnoreCase("clear")
                    && parts[1].equalsIgnoreCase("--confirm")) {
                int removed = store.clearProject(projectRoot);
                return "✅ 已清除当前项目的 " + removed + " 条永久授权规则；其他项目规则保持不变。";
            }
            return "用法：\n/permissions 或 /permissions list\n/permissions revoke <rule-id>\n/permissions clear --confirm";
        } catch (IOException | IllegalArgumentException error) {
            return "❌ 权限规则操作失败（fail closed）：" + error.getMessage();
        }
    }

    private static final String DEFAULT_CHROME_DEVTOOLS_MCP_JSON = """
            {
              "mcpServers": {
                "chrome-devtools": {
                  "command": "npx",
                  "args": ["-y", "chrome-devtools-mcp@latest", "--isolated=true"]
                }
              }
            }
            """;

    private record PromptInput(String text, boolean canceled) {
        static PromptInput submitted(String text) {
            return new PromptInput(text, false);
        }

        static PromptInput canceledInput() {
            return new PromptInput("", true);
        }
    }

    public static void main(String[] args) {
        configureAwtForCli();
        if (isRuntimeServeCommand(args)) {
            configureLogging();
            startRuntimeApiAndBlock(args);
            return;
        }
        if (com.haocli.headless.HeadlessCommand.isHeadless(args)) {
            // 无界面模式：日志只写文件，标准输出只放约定格式的结果。
            configureLogging();
            // 标准输出是给程序读的 JSON / 文字，固定 UTF-8，不跟随容器的 POSIX 区域设置（否则中文变成 ?）。
            System.exit(com.haocli.headless.HeadlessCommand.run(args, System.in,
                    new PrintStream(new java.io.FileOutputStream(java.io.FileDescriptor.out), true,
                            java.nio.charset.StandardCharsets.UTF_8),
                    new PrintStream(new java.io.FileOutputStream(java.io.FileDescriptor.err), true,
                            java.nio.charset.StandardCharsets.UTF_8)));
        }

        configureLogging();

        CliStartupOptions startupOptions;
        try {
            startupOptions = CliStartupOptions.parse(args);
        } catch (IllegalArgumentException e) {
            System.err.println("❌ " + e.getMessage());
            return;
        }

        HaoCliConfig config = HaoCliConfig.load();
        LlmClient llmClient = LlmClientFactory.createFromConfig(config);
        if (llmClient == null) {
            System.err.println("❌ 错误: 未找到可用的 API Key");
            System.err.println("请在 .env 文件中添加 DEEPSEEK_API_KEY、GLM_API_KEY、HUNYUAN_API_KEY、STEP_API_KEY、KIMI_API_KEY、FREELLMAPI_API_KEY、XFYUN_MAAS_API_KEY 或 AGNES_API_KEY");
            System.exit(1);
        }
        AtomicReference<LlmClient> llmClientRef = new AtomicReference<>(llmClient);

        try (Terminal terminal = TerminalBuilder.builder().system(true).dumb(true).build()) {
            boolean useTui = startupOptions.requested()
                    && com.haocli.tui.TuiBootstrap.shouldUseTui(terminal);
            try {
                startupOptions.requireCli(useTui);
            } catch (IllegalArgumentException e) {
                System.err.println("❌ " + e.getMessage());
                return;
            }
            refreshTerminalColumns(terminal);
            TerminalHitlHandler terminalHitlHandler = new TerminalHitlHandler(false);
            SwitchableHitlHandler hitlHandler = new SwitchableHitlHandler(terminalHitlHandler);
            // 交互式 CLI 默认确认高危操作（执行命令、回滚快照、MCP 工具），/hitl off 可全部关闭
            hitlHandler.setHighRiskConfirmationEnabled(true);
            SessionModeController sessionModes = new SessionModeController(hitlHandler);
            HitlToolRegistry hitlToolRegistry = new HitlToolRegistry(hitlHandler);
            PermissionRuleStore permissionRuleStore;
            try {
                PermissionRuleStore store = PermissionRuleStore.defaultStore();
                Path projectRoot = Path.of(hitlToolRegistry.getProjectPath()).toRealPath();
                store.requireOutsideProject(projectRoot);
                hitlToolRegistry.setPermissionRuleStore(store);
                permissionRuleStore = store;
            } catch (IOException | IllegalArgumentException error) {
                permissionRuleStore = null;
                System.err.println("⚠️ 永久权限规则未启用（安全检查失败）：" + error.getMessage());
            }
            // auto 模式的 Shell 命令审查：跟随当前会话的供应商，关闭思考的轻量请求；切换模型后自动重建
            com.haocli.hitl.LlmApprovalClassifier approvalClassifier = new com.haocli.hitl.LlmApprovalClassifier(
                    approvalClassifierClient(llmClientRef, config));
            hitlToolRegistry.setAutoApprovalReviewer(approvalClassifier);
            BrowserSession browserSession = new BrowserSession();
            BrowserConnectivityCheck browserConnectivityCheck = new BrowserConnectivityCheck();
            hitlToolRegistry.setBrowserGuard(new BrowserGuard(browserSession, new SensitivePagePolicy()));
            McpServerManager mcpServerManager = new McpServerManager(hitlToolRegistry, Path.of("."));
            hitlToolRegistry.setMcpPermissionBindingProvider(mcpServerManager::permissionBinding);
            // MCP elicitation 走独立的用户输入通道；切换 Plain/Inline/Lanterna renderer 时自动跟随 delegate。
            if (System.console() != null) mcpServerManager.setElicitationHandler(hitlHandler);
            AtomicReference<SkillRegistry> skillRegistryRef = new AtomicReference<>();
            hitlToolRegistry.setBrowserConnector(new com.haocli.browser.BrowserConnector() {
                @Override
                public String status() {
                    return BrowserCommand.handleBrowserCommand("status", browserSession, browserConnectivityCheck,
                            mcpServerManager, hitlToolRegistry, hitlHandler);
                }

                @Override
                public String connectDefault() {
                    return BrowserCommand.handleBrowserCommand("connect", browserSession, browserConnectivityCheck,
                            mcpServerManager, hitlToolRegistry, hitlHandler);
                }

                @Override
                public String disconnect() {
                    return BrowserCommand.handleBrowserCommand("disconnect", browserSession, browserConnectivityCheck,
                            mcpServerManager, hitlToolRegistry, hitlHandler);
                }
            });

            HaoCliHistory inputHistory = new HaoCliHistory();
            HaoCliCompleter inputCompleter = new HaoCliCompleter(mcpServerManager::resourceCandidates,
                    () -> skillRegistryRef.get() == null ? List.of() : skillRegistryRef.get().allSkills(), () -> config,
                    () -> mcpServerManager.servers().stream().map(com.haocli.mcp.McpServer::name).toList());
            HaoCliHighlighter inputHighlighter = new HaoCliHighlighter();
            Renderer renderer = RendererFactory.create(RendererFactory.resolveMode(), terminal);
            boolean wakeableInputRequested = Boolean.parseBoolean(
                    System.getProperty(TurnInputManager.ENABLED_PROPERTY, "false"));
            boolean wakeableTerminal = wakeableInputRequested && renderer instanceof InlineRenderer
                    && terminal != null && System.console() != null && terminal.getType() != null
                    && !"dumb".equalsIgnoreCase(terminal.getType());
            LineReader lineReader;
            if (wakeableTerminal) {
                WakeableLineReader wakeable = new WakeableLineReader(terminal, "haocli");
                wakeable.setHistory(inputHistory);
                wakeable.setCompleter(inputCompleter);
                wakeable.setHighlighter(inputHighlighter);
                lineReader = wakeable;
            } else {
                lineReader = LineReaderBuilder.builder()
                        .terminal(terminal)
                        .history(inputHistory)
                        .completer(inputCompleter)
                        .highlighter(inputHighlighter)
                        .build();
            }
            lineReader.option(LineReader.Option.BRACKETED_PASTE, true);
            lineReader.option(LineReader.Option.AUTO_LIST, true);
            lineReader.option(LineReader.Option.AUTO_MENU, true);
            InputHistory.configureHistory(lineReader, Path.of(System.getProperty("user.home")));
            SlashCommands.configureSlashCommandHint(lineReader);
            configureJLineInteractiveWidgets(lineReader);

            // JLine-first：启动输出、命令输出、Agent 流式内容都走同一条 Renderer.stream() 通道。
            // inline 首屏要挂到 LineReader 首次初始化回调里，避免在 readLine 接管屏幕前用裸输出抢光标。
            String steeringSessionId = UUID.randomUUID().toString();
            TurnInputManager steeringManager = new TurnInputManager(steeringSessionId);
            boolean steeringInteractive = renderer instanceof InlineRenderer
                    && lineReader instanceof WakeableLineReader
                    && terminal != null && System.console() != null;
            InputCoordinator steeringCoordinator = new InputCoordinator(
                    steeringSessionId, steeringManager, steeringInteractive);
            boolean steeringEnabled = steeringCoordinator.enabled();
            if (wakeableInputRequested && !steeringEnabled) {
                renderer.stream().println("⚠️ Steering 未启用：需要交互式 inline 终端；当前会话继续使用原输入路径。");
            }
            RendererHitlHandler rendererHitl = new RendererHitlHandler(renderer, hitlHandler.isEnabled());
            hitlHandler.setDelegate(rendererHitl);
            if (renderer instanceof InlineRenderer inline) {
                inline.bindLineReader(lineReader);
            }
            PrintStream ui = renderer.stream();
            renderer.start();
            renderer.updateStatus(statusInfo(llmClient, hitlHandler, "idle", mcpServerManager, null)
                    .withSessionMode(sessionModes.current().statusLabel()));

            String startupNote = "";
            try {
                McpConfigBootstrapResult bootstrapResult = ensureDefaultMcpConfig(Path.of(System.getProperty("user.home")));
                if (!bootstrapResult.message().isBlank()) {
                    startupNote = bootstrapResult.message();
                }
                mcpServerManager.loadConfiguredServers();
                mcpServerManager.startAll(ui, mcpStartupWait());
                startupNote = appendStartupNote(startupNote, mcpServerManager.untrustedStartupNote());
                Runtime.getRuntime().addShutdownHook(new Thread(mcpServerManager::close, "haocli-mcp-shutdown"));
            } catch (Exception e) {
                startupNote = "MCP 初始化失败: " + e.getMessage();
            }
            AtMentionExpander mentionExpander = new AtMentionExpander(mcpServerManager);
            LocalPathMentionExpander localPathMentionExpander = new LocalPathMentionExpander(Path.of("."));

            // === Skill 系统初始化 ===
            Path home = Path.of(System.getProperty("user.home"));
            Path skillsCacheDir = home.resolve(".haocli/skills-cache");
            Path userSkillsDir = home.resolve(".haocli/skills");
            Path projectSkillsDir = Path.of(".haocli/skills").toAbsolutePath();
            try {
                new com.haocli.skill.SkillBuiltinExtractor(skillsCacheDir).extractAll();
            } catch (Exception e) {
                startupNote = appendStartupNote(startupNote, "内置 skill 解压失败: " + e.getMessage());
            }
            com.haocli.skill.SkillStateStore skillStateStore = new com.haocli.skill.SkillStateStore(home.resolve(".haocli/skills.json"));
            com.haocli.skill.SkillRegistry skillRegistry = new com.haocli.skill.SkillRegistry(
                    skillsCacheDir, userSkillsDir, projectSkillsDir, skillStateStore);
            skillRegistry.reload();
            skillRegistryRef.set(skillRegistry);
            hitlToolRegistry.setSkillRegistry(skillRegistry);

            ConversationLedger conversationLedger;
            try {
                conversationLedger = ConversationLedger.openDefault(home);
            } catch (IOException e) {
                conversationLedger = ConversationLedger.disabled();
                startupNote = appendStartupNote(
                        startupNote,
                        "会话记录文件初始化失败（本次会话不会被保存，/resume 也找不回）: " + e.getMessage());
            }

            // execute_command 沙箱：默认 OFF 与旧行为一致；auto/required 时探测 Seatbelt / bubblewrap 并提示结果。
            com.haocli.tool.CommandSandboxStatus sandboxStatus = hitlToolRegistry.configureCommandSandbox(
                    com.haocli.tool.CommandSandboxMode.fromConfiguration(),
                    Path.of(hitlToolRegistry.getProjectPath()));
            startupNote = appendStartupNote(startupNote, sandboxStatus.message());

            Agent reactAgent = new Agent(llmClient, hitlToolRegistry);
            reactAgent.getMemoryManager().setAutoFactExtractionEnabled(
                    com.haocli.memory.AutoFactExtractor.enabledByConfiguration());
            reactAgent.setConversationLedger(conversationLedger);
            com.haocli.history.SessionResume.recordSessionStart(
                    conversationLedger, reactAgent.getToolRegistry().getProjectPath());
            reactAgent.setExternalContextSupplier(mcpServerManager::resourceIndexForPrompt);
            reactAgent.setSkillRegistry(skillRegistry);
            if (startupOptions.requested()) {
                ResumeCommandHandler.Result result =
                        ResumeCommandHandler.handleStartup(reactAgent, startupOptions, hitlHandler);
                ui.print(result.output());
                renderer.updateStatus(statusInfo(reactAgent, mcpServerManager, skillRegistry, "idle"));
                if (!result.restored()) {
                    mcpServerManager.close();
                    renderer.close();
                    return;
                }
            }
            DurableTaskManager taskManager = openTaskManager(llmClientRef);
            taskManager.start();
            Runtime.getRuntime().addShutdownHook(new Thread(taskManager::close, "haocli-task-shutdown"));
            StartupScreen.StartupScreenInfo startupScreenInfo = startupScreenInfo(llmClient, mcpServerManager, skillRegistry, startupNote);
            if (renderer instanceof InlineRenderer inline) {
                inline.installStartupScreen(StartupScreen.startupScreenLines(startupScreenInfo));
            } else {
                StartupScreen.printStartupScreen(ui, startupScreenInfo);
            }
            boolean nextTaskUsePlanMode = false;
            boolean nextTaskUseTeamMode = false;
            String nextPromptSeed = null;
            int nextPromptCursor = 0;

            // === TUI / CLI 分支判断 ===
            // 旧 HAOCLI_TUI=true 路径仍走 Lanterna 全屏 TUI（Day 5 后由 LanternaRenderer 接管）。
            if (startupOptions.requested() ? useTui : com.haocli.tui.TuiBootstrap.shouldUseTui(terminal)) {
                try {
                    com.haocli.tui.TuiBootstrap.launch(config, llmClient, reactAgent, hitlHandler);
                    return;  // TUI 启动成功，不进入 CLI 循环
                } catch (Exception e) {
                    // TUI 启动失败后仍回到当前 CLI renderer；保留它的审批和 MCP elicitation 界面。
                    hitlHandler.setDelegate(rendererHitl);
                    System.err.println("❌ TUI 启动失败，降级到 CLI: " + e.getMessage());
                    e.printStackTrace();
                    // 降级到 CLI 继续执行
                }
            }

            reactAgent.setRenderer(renderer);
            reactAgent.setHitlEnabledSupplier(hitlHandler::isConfirmationActive);
            reactAgent.setSessionModeSupplier(() -> sessionModes.current().statusLabel());
            renderer.updateStatus(statusInfo(reactAgent, mcpServerManager, skillRegistry, "idle"));
            bindSessionModeCycle(lineReader, () -> {
                SessionMode mode = sessionModes.cycle();
                renderer.updateStatus(statusInfo(reactAgent, mcpServerManager, skillRegistryRef.get(), "idle"));
                if (!(renderer instanceof InlineRenderer inline && inline.hasStatusBar())) {
                    // 没有底部状态栏时，在提示符上方打印一行，否则切换没有任何可见反馈
                    lineReader.printAbove("模式：" + SessionModeController.describe(mode));
                }
            });
            reactAgent.getToolRegistry().setWriteFileObserver(
                    (path, ba) -> renderer.appendDiff(path, ba[0], ba[1]));

            // Day 3：inline 模式绑 Ctrl+O 到 BlockRegistry.toggleLast 实现折叠块展开/收起
            boolean spaciousPrompt = false;
            if (renderer instanceof InlineRenderer inline) {
                bindCtrlOToFoldableBlocks(lineReader, inline);
            }
            spaciousPrompt = defaultSpaciousPrompt(spaciousPrompt);
            bindCtrlVToClipboardImage(lineReader);
            bindEscToClearInput(lineReader);

            while (true) {
                refreshTerminalColumns(terminal);
                List<String> mcpNotices = mcpServerManager.drainNotices();
                if (!mcpNotices.isEmpty()) {
                    mcpNotices.forEach(ui::println);
                    ui.println();
                    renderer.updateStatus(statusInfo(reactAgent, mcpServerManager, skillRegistryRef.get(), "idle"));
                }
                PromptInput promptInput;
                try {
                    promptInput = readPromptInput(terminal, lineReader, renderer,
                            nextTaskUsePlanMode || nextTaskUseTeamMode, spaciousPrompt,
                            nextPromptSeed, nextPromptCursor);
                    nextPromptSeed = null;
                    nextPromptCursor = 0;
                } catch (UserInterruptException e) {
                    continue;  // Ctrl+C 跳过
                } catch (EndOfFileException e) {
                    break;  // Ctrl+D 退出
                }
                if (renderer instanceof InlineRenderer inline) {
                    inline.clearAcceptedInput(promptInput.text());
                }

                if (promptInput.canceled()) {
                    if (nextTaskUsePlanMode) {
                        nextTaskUsePlanMode = false;
                        ui.println("↩️ 已取消待执行的 Plan-and-Execute，" + returnModeHint(sessionModes, "回到") + "。\n");
                    }
                    if (nextTaskUseTeamMode) {
                        nextTaskUseTeamMode = false;
                        ui.println("↩️ 已取消待执行的 Multi-Agent，" + returnModeHint(sessionModes, "回到") + "。\n");
                    }
                    continue;
                }

                String input = promptInput.text().trim();

                if (input.isEmpty()) {
                    continue;
                }

                CliCommandParser.ParsedCommand command = CliCommandParser.parse(input);
                boolean submittedInputRendered = false;
                if (command.type() != CliCommandParser.CommandType.NONE) {
                    renderer.beginTurn();
                    printSubmittedInput(renderer, ui, input);
                    submittedInputRendered = true;
                }
                switch (command.type()) {
                    case UNKNOWN_COMMAND -> {
                        ui.println("❌ 未知命令: " + command.payload());
                        SlashCommands.printSlashCommandHelp(ui);
                        continue;
                    }
                    case EXIT -> {
                        ui.println("\n👋 再见!");
                        renderer.close();
                        return;
                    }
                    case CANCEL -> {
                        ui.println("当前没有正在运行的任务。\n");
                        continue;
                    }
                    case CLEAR -> {
                        reactAgent.clearHistory();
                        hitlHandler.clearApprovedAll();
                        renderer.updateStatus(statusInfo(reactAgent, mcpServerManager, skillRegistry, "idle"));
                        ui.println("🗑️ 当前对话历史已清空，长期记忆保持不变\n");
                        continue;
                    }
                    case COMPACT -> {
                        renderer.updateStatus(statusInfo(reactAgent, mcpServerManager, skillRegistry, "compacting"));
                        boolean activityPanel = renderer.supportsActivityPanel();
                        if (activityPanel) {
                            renderer.beginActivity("Compacting conversation", "正在整理早期对话并生成摘要");
                        } else {
                            ui.println("⏳ 压缩中，等一下下哦...\n");
                        }
                        Agent.CompactionResult result;
                        try {
                            result = reactAgent.compactHistoryNow();
                        } finally {
                            if (activityPanel) {
                                renderer.endActivity();
                            }
                            renderer.updateStatus(statusInfo(reactAgent, mcpServerManager, skillRegistry, "idle"));
                        }
                        if (result.error() != null && !result.error().isBlank()) {
                            ui.println("❌ 手动压缩失败: " + result.error() + "\n");
                        } else if (result.compacted()) {
                            ui.printf("📦 已手动压缩历史上下文: %,d -> %,d tokens%n%n",
                                    result.beforeTokens(), result.afterTokens());
                        } else {
                            ui.println("📭 当前没有需要压缩的历史上下文\n");
                        }
                        continue;
                    }
                    case HISTORY_CLEAR -> {
                        InputHistory.clearLineReaderHistory(lineReader);
                        ui.println("🧹 输入历史已清空\n");
                        continue;
                    }
                    case INIT_PROJECT_MEMORY -> {
                        String payload = command.payload();
                        boolean force = payload != null && payload.trim().equalsIgnoreCase("--force");
                        if (payload != null && !payload.isBlank() && !force) {
                            ui.println("❌ 未知 /init 参数: " + payload);
                            ui.println("   用法: /init 或 /init --force\n");
                            continue;
                        }
                        try {
                            ProjectMemoryInitializer.InitResult result = ProjectMemoryInitializer.initialize(
                                    Path.of(reactAgent.getToolRegistry().getProjectPath()), force);
                            if (result.written()) {
                                ui.println("✅ " + result.message());
                                ui.println("   路径: " + result.path());
                                ui.println("   这份 HAO.md 会在后续 system prompt 的 Project Context 中注入。\n");
                            } else {
                                ui.println("ℹ️ " + result.message());
                                ui.println("   路径: " + result.path() + "\n");
                            }
                        } catch (IOException e) {
                            ui.println("❌ 生成 HAO.md 失败: " + e.getMessage() + "\n");
                        }
                        continue;
                    }
                    case CONTEXT_STATUS -> {
                        ui.println("📋 上下文状态：");
                        ui.println(reactAgent.getContextStatus());
                        ui.println();
                        continue;
                    }
                    case MEMORY_STATUS -> {
                        ui.println("📋 记忆系统状态：");
                        ui.println(reactAgent.getMemoryManager().getSystemStatus());
                        ui.println("   当前项目作用域: " + reactAgent.getMemoryManager().getCurrentProject());
                        ui.println("   /memory list - 查看长期记忆");
                        ui.println("   /memory search <关键词> - 搜索当前项目可见长期记忆");
                        ui.println("   /memory delete <id> - 删除单条长期记忆");
                        ui.println("   /memory verify <id> - 确认记忆仍然成立，刷新最后核实时间");
                        ui.println("   /memory replace <id> <新事实> - 用新内容替换冲突/过时的记忆");
                        ui.println("   /memory consolidate [N] - 从过去的会话提炼经验（最多尝试 N 个历史会话，默认 10）");
                        ui.println("   /memory clear - 清空长期记忆");
                        ui.println("   /save <事实> - 保存项目级长期记忆；/save --global <事实> 保存全局记忆");
                        ui.println("   /save --force <事实> - 与已有记忆冲突时仍保留两条");
                        ui.println();
                        continue;
                    }
                    case MEMORY_LIST -> {
                        List<MemoryEntry> entries = reactAgent.getMemoryManager().listLongTerm();
                        ui.println(formatMemoryEntries("📋 长期记忆列表", entries, reactAgent.getMemoryManager()));
                        ui.println();
                        continue;
                    }
                    case MEMORY_SEARCH -> {
                        String query = command.payload();
                        if (query == null || query.isBlank()) {
                            ui.println("❌ 请提供搜索关键词，例如 /memory search Chrome 登录态\n");
                        } else {
                            List<MemoryEntry> entries = reactAgent.getMemoryManager().searchLongTerm(query, 20);
                            ui.println(formatMemoryEntries("🔎 长期记忆搜索: " + query, entries,
                                    reactAgent.getMemoryManager()));
                            ui.println();
                        }
                        continue;
                    }
                    case MEMORY_DELETE -> {
                        String id = command.payload();
                        if (id == null || id.isBlank()) {
                            ui.println("❌ 请提供要删除的记忆 id，例如 /memory delete fact-abcd1234\n");
                        } else if (reactAgent.getMemoryManager().deleteLongTerm(id)) {
                            ui.println("🗑️ 已删除长期记忆: " + id + "\n");
                        } else {
                            ui.println("📭 未找到长期记忆: " + id + "\n");
                        }
                        continue;
                    }
                    case MEMORY_CLEAR -> {
                        reactAgent.getMemoryManager().clearLongTerm();
                        ui.println("🧹 长期记忆已清空\n");
                        ui.println();
                        continue;
                    }
                    case MEMORY_SAVE -> {
                        MemoryCommandArgs.SaveRequest saveRequest = MemoryCommandArgs.parseSave(command.payload());
                        if (saveRequest.fact().isEmpty()) {
                            ui.println("❌ 请提供要保存的内容，例如 /save 这个项目使用Java 17，或 /save --global 默认用中文回答\n");
                        } else {
                            MemoryWriteResult result = reactAgent.getMemoryManager().storeFact(
                                    saveRequest.fact(), saveRequest.scope(), null, saveRequest.force());
                            ui.println(result.describe() + "\n");
                        }
                        continue;
                    }
                    case MEMORY_VERIFY -> {
                        String id = command.payload();
                        if (id == null || id.isBlank()) {
                            ui.println("❌ 请提供要核实的记忆 id，例如 /memory verify fact-abcd1234\n");
                        } else {
                            ui.println(reactAgent.getMemoryManager().verifyLongTerm(id)
                                    .map(entry -> "✅ 已刷新核实时间: " + entry.getId() + " " + entry.getContent())
                                    .orElse("📭 未找到长期记忆: " + id) + "\n");
                        }
                        continue;
                    }
                    case MEMORY_CONSOLIDATE -> {
                        Integer limit = MemoryCommandArgs.parseConsolidateLimit(command.payload());
                        if (limit == null) {
                            ui.println("❌ 用法: /memory consolidate [最多尝试的历史会话数，1-100]\n");
                        } else {
                            ui.println("🧠 正在整理过去的会话（每个待提炼会话提交一次模型请求）…");
                            try {
                                ui.println(reactAgent.getMemoryManager().consolidateExperience(
                                        ExperienceMemory.sessionDirectory(reactAgent.getConversationLedger()),
                                        reactAgent.getToolRegistry().getProjectPath(),
                                        reactAgent.getConversationLedger().sessionId(),
                                        limit).describe() + "\n");
                            } catch (java.io.UncheckedIOException e) {
                                ui.println("❌ 经验整合中断，读写记录失败。请检查记忆和会话目录后重试。\n");
                            }
                        }
                        continue;
                    }
                    case MEMORY_REPLACE -> {
                        MemoryCommandArgs.ReplaceRequest replaceRequest = MemoryCommandArgs.parseReplace(command.payload());
                        if (!replaceRequest.valid()) {
                            ui.println("❌ 用法: /memory replace <旧记忆 id> <新事实>，例如 /memory replace fact-abcd1234 项目使用 Java 21\n");
                        } else {
                            ui.println(reactAgent.getMemoryManager()
                                    .replaceFact(replaceRequest.id(), replaceRequest.fact()).describe() + "\n");
                        }
                        continue;
                    }
                    case SWITCH_PLAN -> {
                        if (command.payload() == null || command.payload().isEmpty()) {
                            if (sessionModes.planMode()) {
                                ui.println("📋 当前已是 plan 模式，每条任务都会先规划再执行；Shift+Tab 或 /mode 可切换。\n");
                                continue;
                            }
                            nextTaskUsePlanMode = true;
                            nextTaskUseTeamMode = false;
                            ui.println("📋 下一条任务将使用 Plan-and-Execute 模式，输入任务前按 ESC 可取消，"
                                    + returnModeHint(sessionModes, "执行完成后回到") + "。\n");
                            continue;
                        }
                        input = command.payload();
                    }
                    case SWITCH_TEAM -> {
                        if (command.payload() == null || command.payload().isEmpty()) {
                            nextTaskUseTeamMode = true;
                            nextTaskUsePlanMode = false;
                            ui.println("👥 下一条任务将使用 Multi-Agent 协作模式（规划者 + 执行者 + 检查者），输入任务前按 ESC 可取消，"
                                    + returnModeHint(sessionModes, "执行完成后回到") + "。\n");
                            continue;
                        }
                        input = command.payload();
                    }
                    case MODEL_MANAGE -> {
                        try {
                            ui.println(ModelCommands.handle(command.payload(), config, llmClient));
                        } catch (IOException | IllegalArgumentException e) {
                            ui.println("❌ " + e.getMessage());
                        }
                        continue;
                    }
                    case SWITCH_MODEL -> {
                        String selection = command.payload();
                        if (selection == null || selection.isEmpty()) {
                            ui.println("🤖 当前模型: " + ModelCatalog.displayName(llmClient.getProviderName(), llmClient.getModelName()) + " (" + llmClient.getProviderName() + ")");
                            ui.println("   管理模型: /model list / /model info / /model refresh <provider> / /model add");
                            ui.println("   明确模型：");
                            ui.println("   /model deepseek-flash - 切换到 DeepSeek V4.1 Flash（默认，支持图片）");
                            ui.println("   /model glm-5.3-flash - 切换到 GLM-5.3-Flash");
                            ui.println("   /model glm-5.1       - 切换到 GLM-5.1");
                            ui.println("   /model glm-5v-turbo  - 切换到 GLM-5V-Turbo 多模态");
                            ui.println("   其它 provider 使用你配置里的具体模型：");
                            ui.println("   /model deepseek      - 切换到 DeepSeek（读取配置模型）");
                            ui.println("   /model hunyuan       - 切换到混元（读取配置模型）");
                            ui.println("   /model hy4-preview   - 切换到混元 Hy4 preview");
                            ui.println("   /model step          - 切换到 StepFun（读取配置模型）");
                            ui.println("   /model kimi          - 切换到 Kimi（读取配置模型）");
                            ui.println("   /model freellmapi    - 切换到本地 FreeLLMAPI（读取配置模型）");
                            ui.println("   /model xfyun         - 切换到讯飞星辰 MaaS（读取配置模型）");
                            ui.println("   /model agnes         - 切换到 Agnes 2.0 Flash（读取配置模型）\n");
                        } else {
                            try {
                                ModelSelection target = resolveModelSelection(selection, config);
                                LlmClient newClient = ModelCommands.switchModel(config, target);
                                llmClient = newClient;
                                llmClientRef.set(newClient);
                                reactAgent.setLlmClient(llmClient);
                                ui.println(ModelCommands.switchSummary(llmClient));
                                ui.println();
                                renderer.updateStatus(statusInfo(reactAgent, mcpServerManager, skillRegistry, "idle"));
                            } catch (IOException | IllegalArgumentException e) {
                                ui.println("❌ 切换失败: " + e.getMessage());
                            }
                        }
                        continue;
                    }
                    case SESSION_MODE -> {
                        ui.println("🧭 " + sessionModes.handleCommand(command.payload()) + "\n");
                        renderer.updateStatus(statusInfo(reactAgent, mcpServerManager, skillRegistry, "idle"));
                        continue;
                    }
                    case SWITCH_HITL -> {
                        String payload = command.payload();
                        ui.println("🔒 " + hitlHandler.switchConfirmationMode(payload == null ? "" : payload) + "\n");
                        renderer.updateStatus(statusInfo(reactAgent, mcpServerManager, skillRegistry, "idle"));
                        continue;
                    }
                    case POLICY_STATUS -> {
                        printPolicyStatus(ui, reactAgent);
                        continue;
                    }
                    case PERMISSIONS -> {
                        ui.println(handlePermissionsCommand(permissionRuleStore, command.payload(),
                                Path.of(reactAgent.getToolRegistry().getProjectPath())));
                        ui.println();
                        continue;
                    }
                    case CONFIG -> {
                        if (command.payload() == null || command.payload().isBlank()) {
                            ConfigCommand.handleConfigPalette(renderer, config, llmClient, hitlHandler, skillRegistry);
                        } else {
                            ui.println(ConfigCommand.handleConfigCommand(config, command.payload()));
                            renderer.updateStatus(statusInfo(reactAgent, mcpServerManager, skillRegistry, "idle"));
                        }
                        continue;
                    }
                    case AUDIT_TAIL -> {
                        printAuditTail(ui, reactAgent, command.payload());
                        continue;
                    }
                    case SNAPSHOT -> {
                        printSnapshotCommand(ui, reactAgent.getToolRegistry().getSnapshotService(), command.payload());
                        continue;
                    }
                    case RESTORE_SNAPSHOT -> {
                        printRestoreCommand(ui, reactAgent.getToolRegistry().getSnapshotService(), command.payload());
                        continue;
                    }
                    case MCP_LOGIN, MCP_LOGOUT -> {
                        printMcpCommandResult(ui, handleMcpOAuthCommand(command, mcpServerManager, ui::println));
                        renderer.updateStatus(statusInfo(reactAgent, mcpServerManager, skillRegistry, "idle"));
                        continue;
                    }
                    case MCP_LIST -> {
                        ui.println(mcpServerManager.formatStatus());
                        ui.println();
                        continue;
                    }
                    case MCP_RESTART -> {
                        printMcpCommandResult(ui, mcpServerManager.restart(command.payload()));
                        renderer.updateStatus(statusInfo(reactAgent, mcpServerManager, skillRegistry, "idle"));
                        continue;
                    }
                    case MCP_LOGS -> {
                        printMcpCommandResult(ui, mcpServerManager.logs(command.payload()));
                        continue;
                    }
                    case MCP_DISABLE -> {
                        printMcpCommandResult(ui, mcpServerManager.disable(command.payload()));
                        renderer.updateStatus(statusInfo(reactAgent, mcpServerManager, skillRegistry, "idle"));
                        continue;
                    }
                    case MCP_ENABLE -> {
                        printMcpCommandResult(ui, mcpServerManager.enable(command.payload()));
                        renderer.updateStatus(statusInfo(reactAgent, mcpServerManager, skillRegistry, "idle"));
                        continue;
                    }
                    case MCP_TRUST -> {
                        printMcpCommandResult(ui, mcpServerManager.trust(command.payload()));
                        renderer.updateStatus(statusInfo(reactAgent, mcpServerManager, skillRegistry, "idle"));
                        continue;
                    }
                    case MCP_UNTRUST -> {
                        printMcpCommandResult(ui, mcpServerManager.untrust(command.payload()));
                        renderer.updateStatus(statusInfo(reactAgent, mcpServerManager, skillRegistry, "idle"));
                        continue;
                    }
                    case MCP_RESOURCES -> {
                        printMcpCommandResult(ui, mcpServerManager.resources(command.payload()));
                        continue;
                    }
                    case MCP_PROMPTS -> {
                        printMcpCommandResult(ui, mcpServerManager.prompts(command.payload()));
                        continue;
                    }
                    case BROWSER -> {
                        printMcpCommandResult(ui, BrowserCommand.handleBrowserCommand(
                                command.payload(),
                                browserSession,
                                browserConnectivityCheck,
                                mcpServerManager,
                                hitlToolRegistry,
                                hitlHandler));
                        continue;
                    }
                    case TASK -> {
                        printMcpCommandResult(ui, TaskCommandFormatter.handle(taskManager, command.payload()));
                        continue;
                    }
                    case AGENTS_STOP -> {
                        ui.println(AgentsCommandHandler.stop(reactAgent.getToolRegistry(), command.payload()));
                        continue;
                    }
                    case COORDINATOR -> {
                        ui.println(CoordinatorCommandHandler.handle(reactAgent, command.payload()));
                        continue;
                    }
                    case AGENTS_LIST -> {
                        ui.println(AgentsCommandHandler.list(reactAgent.getToolRegistry()));
                        continue;
                    }
                    case SKILL_LIST -> {
                        ui.println(SkillCommandHandler.list(skillRegistry));
                        continue;
                    }
                    case SKILL_SHOW -> {
                        ui.println(SkillCommandHandler.show(skillRegistry, command.payload()));
                        continue;
                    }
                    case SKILL_CONFIG -> {
                        ui.println(SkillCommandHandler.config(skillRegistry, command.payload()));
                        continue;
                    }
                    case SKILL_USE -> {
                        ui.println(SkillCommandHandler.use(skillRegistry, reactAgent::loadSkillForUser, command.payload()));
                        continue;
                    }
                    case SKILL_ON -> {
                        ui.println(SkillCommandHandler.enable(skillRegistry, skillStateStore, command.payload()));
                        renderer.updateStatus(statusInfo(reactAgent, mcpServerManager, skillRegistry, "idle"));
                        continue;
                    }
                    case SKILL_OFF -> {
                        ui.println(SkillCommandHandler.disable(skillRegistry, skillStateStore, command.payload()));
                        renderer.updateStatus(statusInfo(reactAgent, mcpServerManager, skillRegistry, "idle"));
                        continue;
                    }
                    case SKILL_TRUST -> {
                        ui.println(SkillCommandHandler.trust(skillRegistry, command.payload()));
                        continue;
                    }
                    case SKILL_RELOAD -> {
                        skillRegistry.reload();
                        ui.println("🔄 已重新扫描 skill 目录");
                        ui.println(SkillCommandHandler.startupSummary(skillRegistry));
                        ui.println("✅ 下一轮 LLM 调用生效");
                        renderer.updateStatus(statusInfo(reactAgent, mcpServerManager, skillRegistry, "idle"));
                        continue;
                    }
                    case BETTER_HARNESS -> {
                        BetterHarnessOptions.ParseResult parsed =
                                BetterHarnessOptions.parse(command.payload());
                        if (!parsed.valid()) {
                            ui.println("❌ " + parsed.error() + "\n");
                            continue;
                        }
                        ui.println("🔎 Better Harness 开始审查当前项目\n");
                        renderer.updateStatus(
                                statusInfo(reactAgent, mcpServerManager, skillRegistry, "harness"));
                        boolean activityPanel = renderer.supportsActivityPanel();
                        if (activityPanel) {
                            renderer.beginActivity(
                                    "Better Harness",
                                    "正在准备审计 · 按 ESC 可取消",
                                    true);
                        } else {
                            ui.println("⏳ 0/5 · 正在准备审计 · 按 ESC 可取消");
                        }
                        AtomicReference<BetterHarnessRunner.RunResult> resultRef =
                                new AtomicReference<>();
                        String runStatus;
                        try {
                            BetterHarnessRunner runner = new BetterHarnessRunner(
                                    llmClient,
                                    Path.of(reactAgent.getToolRegistry().getProjectPath()),
                                    reactAgent.getConversationLedger(),
                                    skillRegistry);
                            runStatus = runWithCancelSupport(
                                    terminal,
                                    ui,
                                    () -> {
                                        resultRef.set(runner.run(
                                                parsed.options(),
                                                event -> {
                                                    String progress =
                                                            formatBetterHarnessProgress(event);
                                                    if (activityPanel) {
                                                        renderer.updateActivity(
                                                                event.message(),
                                                                event.completed(),
                                                                event.total());
                                                    } else {
                                                        ui.println("⏳ " + progress);
                                                    }
                                                }));
                                        return "";
                                    });
                        } finally {
                            if (activityPanel) {
                                renderer.endActivity();
                            }
                            renderer.updateStatus(
                                    statusInfo(reactAgent, mcpServerManager, skillRegistry, "idle"));
                        }
                        BetterHarnessRunner.RunResult result = resultRef.get();
                        if (result == null) {
                            ui.println(runStatus == null || runStatus.isBlank()
                                    ? "❌ Better Harness 未生成报告\n"
                                    : runStatus + "\n");
                            continue;
                        }
                        ui.print(renderBetterHarnessMarkdown(
                                result.reportMarkdown(),
                                renderer.terminalColumns()));
                        ui.println();
                        if (result.durable()) {
                            ui.println("✅ " + result.findingCount() + " 个 findings");
                            ui.println("   Markdown: " + result.reportMarkdownPath());
                            ui.println("   HTML: " + result.reportHtmlPath());
                            ui.println("   JSON: " + result.findingsJsonPath());
                            ui.println();
                        }
                        continue;
                    }
                    case EXPORT -> {
                        ConversationExport.handleExportCommand(ui, reactAgent);
                        continue;
                    }
                    case RESUME -> {
                        String graphId = GraphResumeCommand.graphId(command.payload());
                        if (graphId != null) {
                            try {
                                var store = GraphRunStore.forProject(reactAgent.getToolRegistry().getProjectPath());
                                if (graphId.isEmpty()) {
                                    ui.println(GraphResumeCommand.list(store));
                                } else {
                                    try (var graph = store.resume(graphId)) {
                                        var saved = graph.snapshot();
                                        String mode = saved.mode().name().toLowerCase(java.util.Locale.ROOT);
                                        hitlHandler.clearApprovedAll();
                                        approvalClassifier.setCurrentUserRequest(saved.definition().submittedInput());
                                        hitlToolRegistry.startAutoReviewTurn();
                                        renderer.updateStatus(statusInfo(reactAgent, mcpServerManager, skillRegistry, mode));
                                        LlmClient activeClient = llmClient;
                                        String result = runWithCancelSupport(terminal, ui, () ->
                                                reactAgent.getToolRegistry().getSnapshotService().runTurn(
                                                        mode, saved.definition().goal(), () -> {
                                                    if (saved.mode() == GraphRunStore.Mode.PLAN) {
                                                        var agent = createPlanAgent(activeClient, reactAgent, terminal, lineReader, ui);
                                                        agent.setExternalContextSupplier(mcpServerManager::resourceIndexForPrompt);
                                                        agent.setSkillRegistry(skillRegistry);
                                                        return agent.resumeGraph(graph);
                                                    }
                                                    var agent = createTeamAgent(activeClient, reactAgent, ui);
                                                    agent.setExternalContextSupplier(mcpServerManager::resourceIndexForPrompt);
                                                    agent.setSkillSystem(skillRegistry);
                                                    return agent.resumeGraph(graph);
                                                }));
                                        if (result != null && !result.isBlank()) ui.println(result);
                                    }
                                }
                            } catch (GraphRunStore.Failure e) {
                                ui.println("❌ " + e.getMessage());
                            } finally {
                                renderer.updateStatus(statusInfo(reactAgent, mcpServerManager, skillRegistry, "idle"));
                            }
                            continue;
                        }
                        ResumeCommandHandler.Result result =
                                ResumeCommandHandler.handle(reactAgent, command.payload());
                        ui.println(result.output());
                        if (result.restored()) {
                            hitlHandler.clearApprovedAll();
                        }
                        renderer.updateStatus(statusInfo(reactAgent, mcpServerManager, skillRegistry, "idle"));
                        continue;
                    }
                    case NONE -> {
                    }
                }

                // 运行 Agent
                String submittedInput = input;
                input = mentionExpander.expand(input);
                input = localPathMentionExpander.expand(input);
                if (!(renderer instanceof InlineRenderer)) {
                    ui.println();
                }
                if (!submittedInputRendered) {
                    renderer.beginTurn();
                    printSubmittedInput(renderer, ui, submittedInput);
                }
                final String taskInput = input;
                approvalClassifier.setCurrentUserRequest(submittedInput);
                hitlToolRegistry.startAutoReviewTurn();
                Callable<String> runTask;
                String snapshotMode;
                String runMode = resolveRunMode(command.type(), nextTaskUsePlanMode, nextTaskUseTeamMode,
                        sessionModes.planMode());
                if ("plan".equals(runMode)) {
                    snapshotMode = "plan";
                    LlmClient activeClient = llmClient;
                    runTask = () -> {
                        PlanExecuteAgent planAgent = createPlanAgent(activeClient, reactAgent, terminal, lineReader, ui);
                        planAgent.setExternalContextSupplier(mcpServerManager::resourceIndexForPrompt);
                        planAgent.setSkillRegistry(skillRegistry);
                        return planAgent.run(taskInput, submittedInput);
                    };
                } else if ("team".equals(runMode)) {
                    snapshotMode = "team";
                    LlmClient activeClient = llmClient;
                    runTask = () -> {
                        AgentOrchestrator orchestrator = createTeamAgent(activeClient, reactAgent, ui);
                        orchestrator.setExternalContextSupplier(mcpServerManager::resourceIndexForPrompt);
                        orchestrator.setSkillSystem(skillRegistry);
                        return orchestrator.run(taskInput, submittedInput);
                    };
                } else {
                    snapshotMode = "react";
                    runTask = () -> reactAgent.run(taskInput, submittedInput);
                }
                SnapshotService snapshotService = reactAgent.getToolRegistry().getSnapshotService();
                renderer.updateStatus(statusInfo(reactAgent, mcpServerManager, skillRegistry, snapshotMode));
                String response;
                if (steeringEnabled && "react".equals(snapshotMode)
                        && renderer instanceof InlineRenderer inline
                        && lineReader instanceof WakeableLineReader wakeable) {
                    String turnId = UUID.randomUUID().toString();
                    reactAgent.configureSteeringSafePoint(steeringManager, turnId);
                    SteeringRunLoop.RunResult steeringResult;
                    boolean steeringWorkerStopped = false;
                    try {
                        steeringResult = SteeringRunLoop.run(
                                wakeable, inline, steeringManager, steeringCoordinator, turnId,
                                () -> snapshotService.runTurn(snapshotMode, taskInput, runTask::call));
                        steeringWorkerStopped = steeringResult.workerStopped();
                    } finally {
                        if (steeringWorkerStopped) {
                            reactAgent.clearSteeringSafePoint();
                        }
                    }
                    response = steeringResult.response();
                    nextPromptSeed = steeringResult.promptSeed();
                    nextPromptCursor = steeringResult.promptCursor();
                    if (!steeringWorkerStopped) {
                        ui.println("❌ 后台执行线程未确认停止，为避免并发修改 Agent 状态，本会话将退出，不再启动下一任务。");
                        break;
                    }
                } else {
                    response = runWithCancelSupport(terminal,
                            ui,
                            () -> snapshotService.runTurn(snapshotMode, taskInput, runTask::call));
                }
                if (!"react".equals(snapshotMode)) {
                    renderer.updateStatus(statusInfo(reactAgent, mcpServerManager, skillRegistry, "idle"));
                }
                nextTaskUsePlanMode = false;
                nextTaskUseTeamMode = false;
                if (response != null && !response.isBlank()) {
                    ui.println(response);
                    ui.println();
                }
            }
            ui.println("\n👋 再见!");
            renderer.close();

        } catch (IOException e) {
            System.err.println("❌ 终端初始化失败: " + e.getMessage());
            System.exit(1);
        }
    }

    private static boolean isRuntimeServeCommand(String[] args) {
        return args != null
                && args.length >= 1
                && "serve".equalsIgnoreCase(args[0])
                && java.util.Arrays.stream(args).anyMatch("--http"::equalsIgnoreCase);
    }

    private static void startRuntimeApiAndBlock(String[] args) {
        HaoCliConfig config = HaoCliConfig.load();
        LlmClient client = LlmClientFactory.createFromConfig(config);
        if (client == null) {
            System.err.println("❌ 错误: 未找到可用的 API Key");
            System.exit(1);
        }
        int port = parseServePort(args, 8080);
        com.haocli.headless.UnattendedPermissions permissions;
        try {
            // 无人值守：和 -p 同一套白名单，默认只读；--permission-mode edit / --allow-command 显式放宽。
            permissions = com.haocli.headless.UnattendedPermissions.fromArgs(args);
        } catch (IllegalArgumentException e) {
            System.err.println("❌ " + e.getMessage());
            System.exit(2);
            return;
        }
        try {
            RuntimeThreadStore store = new RuntimeThreadStore(RuntimeThreadStore.defaultDbPath());
            RuntimeApiServer server = new RuntimeApiServer(
                    store,
                    new com.haocli.headless.UnattendedTaskRunner(() -> client, Path.of("."), permissions,
                            Path.of(System.getProperty("user.home"))),
                    port,
                    RuntimeApiServer.configuredApiKey());
            Runtime.getRuntime().addShutdownHook(new Thread(() -> {
                server.close();
                store.close();
            }, "haocli-runtime-api-shutdown"));
            server.start();
            System.out.println("✅ Hao CLI Runtime API 已启动: http://127.0.0.1:" + server.port());
            System.out.println("   认证: Authorization: Bearer <HAOCLI_RUNTIME_API_KEY>");
            System.out.println("   " + permissions.describe());
            new CountDownLatch(1).await();
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
        } catch (Exception e) {
            System.err.println("❌ Runtime API 启动失败: " + e.getMessage());
            System.exit(1);
        }
    }

    private static int parseServePort(String[] args, int defaultPort) {
        if (args == null) {
            return defaultPort;
        }
        for (int i = 0; i < args.length - 1; i++) {
            if ("--port".equalsIgnoreCase(args[i])) {
                try {
                    return Integer.parseInt(args[i + 1]);
                } catch (NumberFormatException ignored) {
                    return defaultPort;
                }
            }
        }
        return defaultPort;
    }

    private static DurableTaskManager openTaskManager(AtomicReference<LlmClient> llmClientRef) {
        try {
            // 后台任务没人确认：默认只读，HAOCLI_TASK_PERMISSION_MODE=edit 才能写文件；不执行命令。
            com.haocli.headless.UnattendedPermissions permissions = com.haocli.headless.UnattendedPermissions
                    .fromModeValue(loadConfigValue("HAOCLI_TASK_PERMISSION_MODE", "read-only"));
            return DurableTaskManager.openDefault(new com.haocli.headless.UnattendedTaskRunner(
                    llmClientRef::get, Path.of("."), permissions, Path.of(System.getProperty("user.home"))));
        } catch (Exception e) {
            throw new IllegalStateException("后台任务管理器初始化失败: " + e.getMessage(), e);
        }
    }

    static PlanExecuteAgent createPlanAgent(LlmClient llmClient, Agent reactAgent,
                                            PlanExecuteAgent.PlanReviewHandler reviewHandler) {
        PlanExecuteAgent planAgent = new PlanExecuteAgent(
                llmClient,
                reactAgent.getToolRegistry(),
                reactAgent.getMemoryManager(),
                reviewHandler,
                System.out
        );
        planAgent.setConversationLedger(reactAgent.getConversationLedger());
        return planAgent;
    }

    private static PlanExecuteAgent createPlanAgent(LlmClient llmClient, Agent reactAgent,
                                                    Terminal terminal, LineReader lineReader, PrintStream out) {
        out.println("📋 使用 Plan-and-Execute 模式\n");
        PlanExecuteAgent planAgent = new PlanExecuteAgent(
                llmClient,
                reactAgent.getToolRegistry(),
                reactAgent.getMemoryManager(),
                createPlanReviewHandler(terminal, lineReader, out),
                out
        );
        planAgent.setConversationLedger(reactAgent.getConversationLedger());
        planAgent.setGraphRunStore(GraphRunStore.forProject(reactAgent.getToolRegistry().getProjectPath()));
        return planAgent;
    }

    private static AgentOrchestrator createTeamAgent(LlmClient llmClient, Agent reactAgent, PrintStream out) {
        out.println("👥 使用 Multi-Agent 协作模式\n");
        AgentOrchestrator orchestrator =
                new AgentOrchestrator(llmClient, reactAgent.getToolRegistry(), reactAgent.getMemoryManager(), out);
        orchestrator.setConversationLedger(reactAgent.getConversationLedger());
        orchestrator.setGraphRunStore(GraphRunStore.forProject(reactAgent.getToolRegistry().getProjectPath()));
        return orchestrator;
    }

    static String formatBetterHarnessProgress(BetterHarnessRunner.ProgressEvent event) {
        if (event == null) {
            return "0/0 · 等待进度";
        }
        return event.completed() + "/" + event.total() + " · " + event.message();
    }

    static String renderBetterHarnessMarkdown(String markdown, int terminalColumns) {
        if (markdown == null || markdown.isBlank()) {
            return "";
        }
        return TerminalMarkdownRenderer.render(markdown, terminalColumns);
    }

    private static String runWithCancelSupport(Terminal terminal, PrintStream out, Callable<String> task) {
        CancellationToken token = CancellationContext.startRun();
        ExecutorService executor = Executors.newSingleThreadExecutor(r -> {
            Thread thread = new Thread(r, "haocli-agent-runner");
            thread.setDaemon(true);
            return thread;
        });
        Future<String> future = executor.submit(task);
        // 进入 raw mode 监听 ESC：raw mode 关 ICANON / ECHO / IEXTEN 但保留 ISIG，所以 Ctrl+C 仍能终止 Hao CLI。
        Attributes original = null;
        try {
            if (terminal != null) {
                try {
                    original = terminal.enterRawMode();
                } catch (Exception ignored) {
                    // raw mode 进入失败（非交互终端等），降级为不监听 ESC，靠 Ctrl+C 退出。
                }
            }
            while (!future.isDone()) {
                if (original != null && TerminalKeyInput.pollEscCancel(terminal)) {
                    token.cancel();
                    future.cancel(true);
                    executor.shutdownNow();
                    return "⏹️ 已请求取消当前任务。";
                }
                try {
                    return future.get(150, TimeUnit.MILLISECONDS);
                } catch (java.util.concurrent.TimeoutException ignored) {
                    // 继续监听 ESC
                }
            }
            return future.get();
        } catch (CancellationException e) {
            return "⏹️ 已取消当前任务。";
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            token.cancel();
            future.cancel(true);
            return "⏹️ 已取消当前任务。";
        } catch (ExecutionException e) {
            Throwable cause = e.getCause();
            String message = cause == null || cause.getMessage() == null ? "未知错误" : cause.getMessage();
            return "❌ 执行失败: " + message;
        } finally {
            if (terminal != null && original != null) {
                try {
                    terminal.setAttributes(original);
                } catch (Exception ignored) {
                }
            }
            CancellationContext.clear(token);
            executor.shutdownNow();
        }
    }

    private static PromptInput readPromptInput(Terminal terminal,
                                               LineReader lineReader,
                                               Renderer renderer,
                                               boolean allowEscCancel,
                                               boolean spaciousPrompt,
                                               String seed,
                                               int seedCursor)
            throws UserInterruptException, EndOfFileException {
        if (spaciousPrompt) {
            renderer.stream().println();
        }
        renderer.beforeInput();
        try {
            String prompt = renderer.inputPrompt();
            String rightPrompt = renderer.inputRightPrompt();
            if (!allowEscCancel) {
                if (seed != null && lineReader instanceof WakeableLineReader wakeable) {
                    wakeable.restoreCursorOnNextInit(seedCursor);
                }
                return PromptInput.submitted(lineReader.readLine(
                        prompt, rightPrompt, (MaskingCallback) null, seed));
            }

            if (terminal != null && terminal.writer() != null) {
                terminal.writer().print(prompt);
                terminal.writer().flush();
            } else {
                renderer.stream().print(prompt);
                renderer.stream().flush();
            }

            TerminalKeyInput.PrefillResult prefill = TerminalKeyInput.readPrefillInputFromTerminal(terminal, lineReader);
            if (prefill == null) {
                return PromptInput.submitted(lineReader.readLine("", rightPrompt, (MaskingCallback) null, null));
            }

            if (prefill.canceled()) {
                return PromptInput.canceledInput();
            }

            if (prefill.submitted()) {
                return PromptInput.submitted("");
            }

            return PromptInput.submitted(lineReader.readLine("", rightPrompt, (MaskingCallback) null, prefill.seedBuffer()));
        } finally {
            renderer.afterInput();
        }
    }

    static boolean defaultSpaciousPrompt(boolean statusBarAvailable) {
        return false;
    }

    static void printSubmittedPrompt(PrintStream out, String input) {
        String visible = input == null ? "" : input.strip();
        if (visible.isEmpty()) {
            return;
        }
        out.println(AnsiStyle.userMessageBlock(visible, terminalColumns()));
    }

    static void printSubmittedInput(Renderer renderer, PrintStream out, String input) {
        String visible = redactSensitiveInput(input);
        if (renderer instanceof InlineRenderer inline) {
            inline.printSubmittedPrompt(visible);
        } else {
            printSubmittedPrompt(out, visible);
        }
    }

    static String redactSensitiveInput(String input) {
        if (input == null || input.isBlank()) {
            return input;
        }
        String redacted = SENSITIVE_FLAG_VALUE.matcher(input).replaceAll("$1***");
        return SENSITIVE_ASSIGNMENT.matcher(redacted).replaceAll("$1***");
    }

    static int terminalColumns() {
        String configured = System.getProperty("haocli.render.columns");
        if (configured != null && !configured.isBlank()) {
            try {
                return Math.max(20, Integer.parseInt(configured.trim()));
            } catch (NumberFormatException ignored) {
            }
        }
        String columns = System.getenv("COLUMNS");
        if (columns != null && !columns.isBlank()) {
            try {
                return Math.max(20, Integer.parseInt(columns.trim()));
            } catch (NumberFormatException ignored) {
            }
        }
        return 120;
    }

    private static void refreshTerminalColumns(Terminal terminal) {
        if (terminal == null || terminal.getSize() == null || terminal.getSize().getColumns() <= 0) {
            return;
        }
        System.setProperty("haocli.render.columns", String.valueOf(Math.max(20, terminal.getSize().getColumns())));
    }

    static void configureAwtForCli() {
        if (!isMacOs()) {
            return;
        }
        System.setProperty("java.awt.headless", "true");
    }

    static boolean isMacOs() {
        return System.getProperty("os.name", "").toLowerCase(Locale.ROOT).contains("mac");
    }

    private static PlanExecuteAgent.PlanReviewHandler createPlanReviewHandler(Terminal terminal,
                                                                              LineReader lineReader,
                                                                              PrintStream out) {
        // 审阅在任务线程里读终端，期间主线程的 ESC 监听必须让出输入，否则按键会被抢走
        return (String goal, ExecutionPlan plan) -> TerminalInputLock.exclusive(
                () -> reviewPlan(terminal, lineReader, out, plan));
    }

    private static PlanExecuteAgent.PlanReviewDecision reviewPlan(Terminal terminal,
                                                                  LineReader lineReader,
                                                                  PrintStream out,
                                                                  ExecutionPlan plan) {
        boolean expanded = false;
        out.println(plan.summarize());
        out.println("📝 计划已生成。");
        out.println("   - 回车：按当前计划执行");
        out.println("   - Ctrl+O：展开完整计划");
        out.println("   - ESC：折叠或取消本次计划");
        out.println("   - I：输入补充要求，在当前计划上修改\n");

        while (true) {
            TerminalKeyInput.KeyReadResult keyReadResult = TerminalKeyInput.readSingleKeyFromTerminal(terminal);
            if (keyReadResult.ignoredControlSequence()) {
                continue;
            }

            // 审阅时粘贴的内容按补充要求处理：预填进“补充>”，用户确认后回车再提交
            if (keyReadResult.pastedText() != null) {
                out.println();
                String supplementInput = lineReader.readLine(
                        "补充> ", null, (MaskingCallback) null, keyReadResult.pastedText()).trim();
                return mapReviewDecision(PlanReviewInputParser.parse(supplementInput));
            }

            Integer key = keyReadResult.key();
            if (key != null) {
                // Enter
                if (key == '\n' || key == '\r') {
                    out.println();
                    return PlanExecuteAgent.PlanReviewDecision.execute();
                }

                // ESC (27)
                if (key == 27) {
                    out.println();
                    if (expanded) {
                        expanded = false;
                        out.println(plan.summarize());
                        out.println("📁 已退出完整计划视图，继续按 Enter / Ctrl+O / ESC / I。\n");
                        continue;
                    }
                    return PlanExecuteAgent.PlanReviewDecision.cancel();
                }

                // I 或 i
                if (key == 'i' || key == 'I') {
                    out.println();
                    String supplementInput = lineReader.readLine("补充> ").trim();
                    PlanReviewInputParser.Decision supplementDecision =
                            PlanReviewInputParser.parse(supplementInput);
                    return mapReviewDecision(supplementDecision);
                }

                // Ctrl+O
                if (key == CTRL_O) {
                    out.println();
                    out.println(plan.visualize());
                    expanded = true;
                    out.println("👆 已展开完整计划，继续按 Enter / Ctrl+O / ESC / I。\n");
                    continue;
                }

                out.println();
                out.println("未识别按键，请按 Enter / Ctrl+O / ESC / I。\n");
                continue;
            }

            // 如果无法读取单键，回退到行输入模式
            String decisionInput = lineReader.readLine("操作/补充> ").trim();
            if (decisionInput.equalsIgnoreCase("/view")) {
                out.println();
                out.println(plan.visualize());
                expanded = true;
                out.println("👆 已展开完整计划，继续输入 Enter / /cancel / 补充要求。\n");
                continue;
            }
            PlanReviewInputParser.Decision decision = PlanReviewInputParser.parse(decisionInput);
            return mapReviewDecision(decision);
        }
    }

    static void configureJLineInteractiveWidgets(LineReader lineReader) {
        if (lineReader == null) {
            return;
        }
        new AutosuggestionWidgets(lineReader).enable();
        new AutopairWidgets(lineReader).enable();
        // JLine TailTipWidgets 会通过 Status 预留多行底部区域；如果在首屏前 enable，
        // banner 前会出现大段空白，输入行下方也会长期空出一块。命令说明后续用
        // 不预留布局的方式展示，避免破坏 Claude Code / Qoder 风格的 inline 体验。
    }

    /**
     * 审批分类器的模型：默认沿用当前会话的供应商与模型（请求时关闭思考），
     * 可用 HAOCLI_AUTO_CLASSIFIER_MODEL 指定同一供应商下更便宜的模型 ID。按供应商 + 模型缓存。
     */
    static java.util.function.Supplier<LlmClient> approvalClassifierClient(AtomicReference<LlmClient> current,
                                                                         HaoCliConfig config) {
        AtomicReference<String> cachedKey = new AtomicReference<>();
        AtomicReference<LlmClient> cachedClient = new AtomicReference<>();
        return () -> {
            LlmClient session = current.get();
            if (session == null) {
                return null;
            }
            String override = loadConfigValue("HAOCLI_AUTO_CLASSIFIER_MODEL", null);
            String model = override == null || override.isBlank() ? session.getModelName() : override.trim();
            String key = session.getProviderName() + "/" + model;
            if (!key.equals(cachedKey.get())) {
                cachedClient.set(LlmClientFactory.createApprovalClassifier(session.getProviderName(), model, config));
                cachedKey.set(key);
            }
            return cachedClient.get();
        };
    }

    /** Shift+Tab 在终端里发送 ESC [ Z，绑定成循环切换会话模式。 */
    static final String SHIFT_TAB = "\033[Z";

    /**
     * 决定这条输入走哪条执行路径：本条输入里显式写的 /plan、/team 优先，
     * 其次是上一条 /plan、/team 留下的一次性标记，最后才是 plan 会话模式。
     */
    static String resolveRunMode(CliCommandParser.CommandType commandType,
                                 boolean pendingPlan,
                                 boolean pendingTeam,
                                 boolean planSessionMode) {
        if (commandType == CliCommandParser.CommandType.SWITCH_PLAN) {
            return "plan";
        }
        if (commandType == CliCommandParser.CommandType.SWITCH_TEAM) {
            return "team";
        }
        if (pendingPlan) {
            return "plan";
        }
        if (pendingTeam) {
            return "team";
        }
        return planSessionMode ? "plan" : "react";
    }

    private static String returnModeHint(SessionModeController sessionModes, String verb) {
        return verb + (sessionModes.planMode() ? " plan 模式" : "默认 ReAct");
    }

    static void bindSessionModeCycle(LineReader lineReader, Runnable onCycle) {
        if (lineReader == null) {
            return;
        }
        lineReader.getWidgets().put("haocli-cycle-session-mode", () -> {
            onCycle.run();
            if (lineReader.isReading()) {
                lineReader.callWidget(LineReader.REDISPLAY);
            }
            return true;
        });
        Reference cycle = new Reference("haocli-cycle-session-mode");
        for (String keyMapName : List.of(LineReader.MAIN, LineReader.EMACS, LineReader.VIINS)) {
            KeyMap<org.jline.reader.Binding> keyMap = lineReader.getKeyMaps().get(keyMapName);
            if (keyMap != null) {
                keyMap.bind(cycle, SHIFT_TAB);
            }
        }
    }

    static void bindCtrlOToFoldableBlocks(LineReader lineReader, InlineRenderer inline) {
        if (lineReader == null || inline == null) {
            return;
        }
        lineReader.getWidgets().put("haocli-toggle-foldable", () -> {
            inline.toggleLastBlock();
            lineReader.callWidget(LineReader.REDISPLAY);
            return true;
        });
        Reference ref = new Reference("haocli-toggle-foldable");
        String ctrlO = String.valueOf((char) 15);  // Ctrl+O
        for (String mapName : new String[]{LineReader.MAIN, LineReader.EMACS, LineReader.VIINS}) {
            KeyMap<org.jline.reader.Binding> map = lineReader.getKeyMaps().get(mapName);
            if (map != null) {
                map.bind(ref, ctrlO);
            }
        }
    }

    // Ctrl+V 抓系统剪贴板里的图片到 ~/.haocli/cache/ 并把 @image:<path> 注入当前输入行。
    // 失败（无图 / headless / IO 错误）时只打提示，不破坏现有 buffer，覆盖掉 JLine 默认的
    // quoted-insert 没有交互价值。注意 macOS Cmd+V 通常被终端劫持成本地粘贴文本，所以这里
    // 绑的是 Ctrl+V（ASCII 22 / SYN），iTerm / Terminal.app 默认不会拦截。
    //
    // 输入层不按模型名拦截图片：与 Claude Code 类似，先把图片读成附件收进
    // prompt；模型是否接受 image block 由 provider API 自己处理。
    static void bindCtrlVToClipboardImage(LineReader lineReader) {
        if (lineReader == null) {
            return;
        }
        lineReader.getWidgets().put("haocli-paste-clipboard-image", () -> {
            ClipboardImage.GrabResult grab = ClipboardImage.grab();
            if (!grab.ok()) {
                lineReader.printAbove("⚠️ Ctrl+V 抓图失败: " + grab.error());
                lineReader.callWidget(LineReader.REDISPLAY);
                return true;
            }
            String token = "@image:<" + grab.path().toAbsolutePath() + "> ";
            lineReader.getBuffer().write(token);
            lineReader.callWidget(LineReader.REDISPLAY);
            return true;
        });
        Reference ref = new Reference("haocli-paste-clipboard-image");
        String ctrlV = String.valueOf((char) 22);  // Ctrl+V (SYN)
        for (String mapName : new String[]{LineReader.MAIN, LineReader.EMACS, LineReader.VIINS}) {
            KeyMap<org.jline.reader.Binding> map = lineReader.getKeyMaps().get(mapName);
            if (map != null) {
                map.bind(ref, ctrlV);
            }
        }
    }

    static void bindEscToClearInput(LineReader lineReader) {
        if (lineReader == null) {
            return;
        }
        lineReader.getWidgets().put("haocli-clear-input", () -> {
            clearInputBuffer(lineReader);
            lineReader.callWidget(LineReader.REDISPLAY);
            return true;
        });
        Reference clearInput = new Reference("haocli-clear-input");
        String esc = KeyMap.esc();
        for (String mapName : new String[]{LineReader.MAIN, LineReader.EMACS, LineReader.VIINS}) {
            KeyMap<org.jline.reader.Binding> map = lineReader.getKeyMaps().get(mapName);
            if (map != null) {
                map.bind(clearInput, esc);
            }
        }
    }

    static void clearInputBuffer(LineReader lineReader) {
        if (lineReader == null || lineReader.getBuffer() == null) {
            return;
        }
        lineReader.getBuffer().clear();
    }

    private static void printPolicyStatus(PrintStream out, Agent reactAgent) {
        out.println("🛡️ 安全策略状态：");
        out.println("   项目根: " + reactAgent.getToolRegistry().getProjectPath());
        out.println("   危险工具: " + String.join(", ", ApprovalPolicy.getDangerousTools()) + "，以及所有 mcp__ 前缀工具");
        out.println("   路径围栏: 强制限定在项目根之内（read_file / write_file / edit_file / list_dir / create_project）");
        out.println("   命令黑名单: sudo / rm -rf 全盘 / mkfs / dd of=/dev / fork bomb / curl|sh / find / / chmod 777 / / shutdown");
        out.println("   写入文件上限: 5MB");
        out.println("   命令执行上限: 60 秒，输出 8KB（截断）");
        out.println("   审计目录: " + reactAgent.getToolRegistry().getAuditLog().getAuditDir());
        out.println();
    }

    private static void printMcpCommandResult(PrintStream out, String result) {
        out.println(result);
        out.println();
    }

    private static void printAuditTail(PrintStream out, Agent reactAgent, String payload) {
        if (payload != null && payload.matches("(?i)(pending|resolve)(\\s+.*)?")) {
            out.println(reactAgent.getToolRegistry().toolRecoveryCommand(payload));
            out.println();
            return;
        }
        int requested = parseAuditCount(payload, 10);
        List<AuditLog.AuditEntry> entries = reactAgent.getToolRegistry().getAuditLog().readRecent(requested);
        if (entries.isEmpty()) {
            out.println("📭 今日尚无审计记录\n");
            return;
        }
        out.println("📋 最近 " + entries.size() + " 条危险工具审计：");
        for (AuditLog.AuditEntry entry : entries) {
            out.printf("   [%s] %s %s (%dms, approver=%s)%n",
                    entry.outcome().toUpperCase(),
                    entry.timestamp(),
                    entry.tool(),
                    entry.durationMs(),
                    entry.approver());
            if (entry.reason() != null && !entry.reason().isBlank()) {
                out.println("        原因: " + entry.reason());
            }
            BrowserAuditMetadata metadata = entry.metadata();
            if (metadata != null) {
                out.println("        浏览器: mode=" + metadata.browserMode()
                        + ", sensitive=" + metadata.sensitive()
                        + (metadata.targetUrl() == null ? "" : ", url=" + metadata.targetUrl()));
            }
        }
        out.println();
    }

    private static void printSnapshotCommand(PrintStream out, SnapshotService snapshotService, String payload) {
        String normalized = payload == null || payload.isBlank() ? "list" : payload.trim().toLowerCase();
        if ("status".equals(normalized)) {
            out.println(snapshotService.status());
            out.println();
            return;
        }
        if ("clean".equals(normalized)) {
            out.println(snapshotService.clean());
            out.println();
            return;
        }
        if (!"list".equals(normalized)) {
            out.println("""
                    ❌ 未知 /snapshot 子命令: %s
                    可用命令：
                      /snapshot
                      /snapshot status
                      /snapshot clean
                      /restore <N>
                    """.formatted(payload).trim());
            out.println();
            return;
        }
        try {
            List<TurnSnapshot> snapshots = snapshotService.listSnapshots(20);
            if (snapshots.isEmpty()) {
                out.println("📭 暂无 Side-Git 快照\n");
                return;
            }
            out.println("📸 最近 " + snapshots.size() + " 条 Side-Git 快照：");
            int preTurnIndex = 0;
            for (TurnSnapshot snapshot : snapshots) {
                String restoreHint = "";
                if ("pre-turn".equals(snapshot.phase().label())) {
                    preTurnIndex++;
                    restoreHint = "  /restore " + preTurnIndex;
                }
                out.printf("   %s %-11s %-18s %s%s%n",
                        snapshot.shortCommitId(),
                        snapshot.phase().label(),
                        snapshot.turnId(),
                        snapshot.createdAt(),
                        restoreHint);
            }
            out.println();
        } catch (Exception e) {
            out.println("❌ 读取快照失败: " + e.getMessage() + "\n");
        }
    }

    private static void printRestoreCommand(PrintStream out, SnapshotService snapshotService, String payload) {
        int offset = parseAuditCount(payload, 1);
        try {
            RestoreResult result = snapshotService.restorePreTurn(offset);
            out.println(result.formatForCli());
            out.println();
        } catch (Exception e) {
            out.println("❌ 恢复快照失败: " + e.getMessage() + "\n");
        }
    }

    private static int parseAuditCount(String payload, int defaultN) {
        if (payload == null || payload.isBlank()) return defaultN;
        try {
            int n = Integer.parseInt(payload.trim());
            return Math.max(1, Math.min(n, 100));
        } catch (NumberFormatException e) {
            return defaultN;
        }
    }

    private static StartupScreen.StartupScreenInfo startupScreenInfo(LlmClient llmClient,
                                                       McpServerManager mcpServerManager,
                                                       SkillRegistry skillRegistry,
                                                       String note) {
        long ready = mcpServerManager.servers().stream()
                .filter(server -> server.status() == McpServerStatus.READY)
                .count();
        int total = mcpServerManager.servers().size();
        int tools = mcpServerManager.servers().stream()
                .mapToInt(server -> server.tools().size())
                .sum();
        int skillTotal = skillRegistry.allSkills().size();
        int skillEnabled = skillRegistry.enabledSkills().size();
        return new StartupScreen.StartupScreenInfo(
                ModelCatalog.statusName(llmClient.getProviderName(), llmClient.getModelName()),
                llmClient.getProviderName(),
                ready,
                total,
                tools,
                skillEnabled,
                skillTotal,
                (note == null ? "" : note.trim())
                        + ModelCommands.aliasHint(llmClient.getProviderName(), llmClient.getModelName())
        );
    }

    private static StatusInfo statusInfo(LlmClient llmClient,
                                         SwitchableHitlHandler hitlHandler,
                                         String phase,
                                         McpServerManager mcpServerManager,
                                         SkillRegistry skillRegistry) {
        String normalizedPhase = phase == null || phase.isBlank() ? "idle" : phase;
        StatusInfo base = "idle".equals(normalizedPhase)
                ? StatusInfo.idle(ModelCatalog.statusName(llmClient.getProviderName(), llmClient.getModelName()), llmClient.maxContextWindow(), hitlHandler.isConfirmationActive())
                : StatusInfo.active(ModelCatalog.statusName(llmClient.getProviderName(), llmClient.getModelName()), llmClient.maxContextWindow(),
                hitlHandler.isConfirmationActive(), normalizedPhase);
        return base.withEnvironment(mcpStatusSummary(mcpServerManager), skillStatusSummary(skillRegistry));
    }

    private static StatusInfo statusInfo(Agent reactAgent,
                                         McpServerManager mcpServerManager,
                                         SkillRegistry skillRegistry,
                                         String phase) {
        StatusInfo base = reactAgent.currentStatus(phase);
        return base.withEnvironment(mcpStatusSummary(mcpServerManager), skillStatusSummary(skillRegistry));
    }

    private static String mcpStatusSummary(McpServerManager mcpServerManager) {
        if (mcpServerManager == null || mcpServerManager.servers().isEmpty()) {
            return "MCP 0";
        }
        long ready = mcpServerManager.servers().stream()
                .filter(server -> server.status() == McpServerStatus.READY)
                .count();
        return "MCP " + ready + "/" + mcpServerManager.servers().size();
    }

    private static String skillStatusSummary(SkillRegistry skillRegistry) {
        if (skillRegistry == null || skillRegistry.allSkills().isEmpty()) {
            return "Skill 0";
        }
        return "Skill " + skillRegistry.enabledSkills().size() + "/" + skillRegistry.allSkills().size();
    }

    private static String appendStartupNote(String current, String next) {
        if (next == null || next.isBlank()) {
            return current == null ? "" : current;
        }
        if (current == null || current.isBlank()) {
            return next;
        }
        return current + "\n" + next;
    }

    static Duration mcpStartupWait() {
        String configured = System.getProperty("haocli.mcp.startup.wait.seconds");
        if (configured == null || configured.isBlank()) {
            configured = System.getenv("HAOCLI_MCP_STARTUP_WAIT_SECONDS");
        }
        if (configured == null || configured.isBlank()) {
            return Duration.ofSeconds(8);
        }
        try {
            long seconds = Long.parseLong(configured.trim());
            return seconds > 0 ? Duration.ofSeconds(seconds) : Duration.ofSeconds(8);
        } catch (NumberFormatException ignored) {
            return Duration.ofSeconds(8);
        }
    }

    static String firstNonBlank(String first, String second) {
        if (first != null && !first.isBlank()) {
            return first;
        }
        if (second != null && !second.isBlank()) {
            return second;
        }
        return null;
    }

    private static PlanExecuteAgent.PlanReviewDecision mapReviewDecision(PlanReviewInputParser.Decision decision) {
        return switch (decision.type()) {
            case EXECUTE -> PlanExecuteAgent.PlanReviewDecision.execute();
            case CANCEL -> PlanExecuteAgent.PlanReviewDecision.cancel();
            case SUPPLEMENT -> PlanExecuteAgent.PlanReviewDecision.supplement(decision.feedback());
        };
    }

    private static void configureLogging() {
        configureLogProperty(LOG_DIR_PROPERTY, "HAOCLI_LOG_DIR",
                Path.of(System.getProperty("user.home"), ".haocli", "logs").toString());
        configureLogProperty(LOG_LEVEL_PROPERTY, "HAOCLI_LOG_LEVEL", "INFO");
        configureLogProperty(LOG_MAX_HISTORY_PROPERTY, "HAOCLI_LOG_MAX_HISTORY", "7");
        configureLogProperty(LOG_MAX_FILE_SIZE_PROPERTY, "HAOCLI_LOG_MAX_FILE_SIZE", "10MB");
        configureLogProperty(LOG_TOTAL_SIZE_CAP_PROPERTY, "HAOCLI_LOG_TOTAL_SIZE_CAP", "100MB");

        try {
            Files.createDirectories(Path.of(System.getProperty(LOG_DIR_PROPERTY)));
        } catch (IOException e) {
            System.err.println("⚠️ 创建日志目录失败: " + e.getMessage());
        }
    }

    private static void configureLogProperty(String propertyName, String envKey, String defaultValue) {
        String configuredValue = System.getProperty(propertyName);
        if (configuredValue == null || configuredValue.isBlank()) {
            configuredValue = loadConfigValue(envKey, defaultValue);
        }
        if (configuredValue != null && !configuredValue.isBlank()) {
            if (LOG_DIR_PROPERTY.equals(propertyName)) {
                configuredValue = expandHome(configuredValue.trim());
            }
            System.setProperty(propertyName, configuredValue.trim());
        }
    }

    private static String expandHome(String value) {
        if (value == null || value.isBlank()) {
            return value;
        }
        if (value.equals("~")) {
            return System.getProperty("user.home");
        }
        if (value.startsWith("~/")) {
            return Path.of(System.getProperty("user.home"), value.substring(2)).toString();
        }
        return value;
    }

    private static String loadConfigValue(String key, String defaultValue) {
        String sysValue = System.getProperty(key);
        if (sysValue != null && !sysValue.isBlank()) {
            return sysValue.trim();
        }

        String envValue = System.getenv(key);
        if (envValue != null && !envValue.isBlank()) {
            return envValue.trim();
        }

        String dotEnvValue = DotEnv.lookupNonBlank(key);
        if (dotEnvValue != null) {
            return dotEnvValue.trim();
        }

        return defaultValue;
    }

    static ModelSelection resolveModelSelection(String raw, HaoCliConfig config) {
        String value = raw == null ? "" : raw.trim();
        int slash = value.indexOf('/');
        if (slash > 0 && com.haocli.llm.ModelCatalog.BUILTINS.containsKey(value.substring(0, slash))) {
            String model = value.substring(slash + 1);
            if (!com.haocli.llm.ModelCatalog.validModelId(model)) throw new IllegalArgumentException("模型 ID 无效");
            return new ModelSelection(value.substring(0, slash), model, true);
        }
        if (!com.haocli.llm.ModelCatalog.BUILTINS.containsKey(value)) {
            List<String> matches = new ArrayList<>();
            for (String provider : com.haocli.llm.ModelCatalog.BUILTINS.keySet()) {
                if (com.haocli.llm.ModelCatalog.entries(config, provider).containsKey(value)) matches.add(provider);
            }
            if (matches.size() > 1) throw new IllegalArgumentException("模型 ID 属于多个供应商，请使用 /model <provider>/<模型ID>");
            if (matches.size() == 1) return new ModelSelection(matches.get(0), value, true);
        }
        return resolveModelSelection(raw);
    }

    static ModelSelection resolveModelSelection(String raw) {
        String value = raw == null ? "" : raw.trim();
        String normalized = value.toLowerCase(Locale.ROOT);
        return switch (normalized) {
            case "glm" -> new ModelSelection("glm", "glm-5.1", true);
            case "deepseek" -> new ModelSelection("deepseek", null, false);
            case "hunyuan", "hy4", "tokenhub", "tencent-hunyuan", "tencent_hunyuan" ->
                    new ModelSelection("hunyuan", null, false);
            case "hy4-preview" -> new ModelSelection("hunyuan", value, true);
            case "step", "stepfun", "step-fun" -> new ModelSelection("step", null, false);
            case "kimi", "moonshot", "moonshotai", "moonshot-ai" -> new ModelSelection("kimi", null, false);
            case "freellmapi", "free-llm-api", "free_llm_api", "freellm", "free-llm" ->
                    new ModelSelection("freellmapi", null, false);
            case "xfyun", "xfyun-maas", "xfyun_maas", "iflytek", "iflytek-maas", "iflytek_maas", "maas" ->
                    new ModelSelection("xfyun", null, false);
            case "agnes", "agnes-ai", "agnes_ai", "sapiens", "sapiens-ai", "sapiens_ai" ->
                    new ModelSelection("agnes", null, false);
            case "magpie" -> new ModelSelection("magpie", null, false);
            default -> {
                if (normalized.startsWith("workbuddy/")) {
                    yield new ModelSelection("magpie", value, true);
                }
                if (normalized.startsWith("glm-")) {
                    yield new ModelSelection("glm", value, true);
                }
                if (normalized.startsWith("deepseek")) {
                    yield new ModelSelection("deepseek", value, true);
                }
                if (normalized.startsWith("hy4-") || normalized.startsWith("hunyuan-")) {
                    yield new ModelSelection("hunyuan", value, true);
                }
                if (normalized.startsWith("step")) {
                    yield new ModelSelection("step", value, true);
                }
                if (normalized.startsWith("kimi-") || normalized.startsWith("moonshot-")) {
                    yield new ModelSelection("kimi", value, true);
                }
                if (normalized.startsWith("agnes-")) {
                    yield new ModelSelection("agnes", value, true);
                }
                yield new ModelSelection(normalized, null, false);
            }
        };
    }

    static HaoCliConfig.ProviderConfig ensureProviderConfig(HaoCliConfig config, String provider) {
        if (config.getProviders() == null) {
            config.setProviders(new LinkedHashMap<>());
        }
        return config.getProviders().computeIfAbsent(provider, ignored -> new HaoCliConfig.ProviderConfig());
    }

    static McpConfigBootstrapResult ensureDefaultMcpConfig(Path userHome) throws IOException {
        Path configFile = userHome.resolve(".haocli").resolve("mcp.json");
        if (Files.notExists(configFile)) {
            Files.createDirectories(configFile.getParent());
            Files.writeString(configFile, DEFAULT_CHROME_DEVTOOLS_MCP_JSON);
            return new McpConfigBootstrapResult(true,
                    "✅ 已创建默认 MCP 配置: " + configFile
                            + "\n   默认启用 chrome-devtools（isolated 模式）。");
        }
        String content = Files.readString(configFile);
        if (!content.contains("\"chrome-devtools\"")) {
            return new McpConfigBootstrapResult(false,
                    "ℹ️ 检测到 ~/.haocli/mcp.json 未配置 chrome-devtools，建议参考 README 添加浏览器 MCP server。");
        }
        return new McpConfigBootstrapResult(false, "");
    }

    private static String formatMemoryEntries(String title, List<MemoryEntry> entries, MemoryManager memoryManager) {
        StringBuilder sb = new StringBuilder(title).append("：\n");
        if (entries == null || entries.isEmpty()) {
            return sb.append("📭 没有匹配的长期记忆。").toString();
        }
        for (MemoryEntry entry : entries) {
            String scope = LongTermMemory.scopeOf(entry);
            String project = entry.getMetadata().get("project");
            sb.append("- ")
                    .append(entry.getId())
                    .append(" [").append(scope).append("]");
            if ("project".equals(scope) && project != null && !project.isBlank()) {
                sb.append(" ").append(shortenPath(project));
            }
            sb.append(" · 写入 ").append(entry.getTimestamp());
            if ("true".equals(entry.getMetadata().get("verification_pending"))) {
                sb.append(" · 尚未经用户核实");
            } else {
                sb.append(" · 最后核实 ").append(entry.getLastVerifiedAt());
            }
            if (memoryManager.isStale(entry)) {
                sb.append(" · ⚠️ 可能已过时");
            }
            if ("true".equals(entry.getMetadata().get("verification_pending"))) {
                sb.append(" · 🔎 自动提取，待核实");
            }
            if ("true".equals(entry.getMetadata().get(ExternalContextTracker.METADATA_FLAG))) {
                sb.append(" · 🌐 写入时会话含外部内容(")
                        .append(entry.getMetadata().getOrDefault(ExternalContextTracker.METADATA_SOURCES, ""))
                        .append(")");
            }
            sb.append("\n").append("  ").append(entry.getContent()).append("\n");
        }
        return sb.toString().trim();
    }

    private static String shortenPath(String path) {
        if (path == null || path.isBlank()) {
            return "";
        }
        try {
            Path p = Path.of(path);
            int count = p.getNameCount();
            if (count <= 3) {
                return path;
            }
            return "..." + File.separator + p.subpath(count - 3, count);
        } catch (Exception e) {
            return path;
        }
    }

    record McpConfigBootstrapResult(boolean created, String message) {
    }

    record ModelSelection(String provider, String model, boolean explicitModel) {
    }

}
