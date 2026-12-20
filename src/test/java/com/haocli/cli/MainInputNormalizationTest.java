package com.haocli.cli;

import com.haocli.harness.BetterHarnessRunner;
import com.haocli.llm.LlmClient;
import com.haocli.util.TerminalTable;
import org.jline.reader.History;
import org.jline.reader.LineReader;
import org.jline.reader.LineReaderBuilder;
import org.jline.reader.impl.history.DefaultHistory;
import org.jline.terminal.Terminal;
import org.jline.terminal.TerminalBuilder;
import org.junit.jupiter.api.Test;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.time.LocalDateTime;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class MainInputNormalizationTest {

    @Test
    void keepsMultilinePasteStructure() {
        String normalized = TerminalKeyInput.prepareSeedBuffer("请把任务拆成可并行的 DAG:\n1. 读 pom.xml\r\n2. 列出 src/main/java");

        assertEquals("请把任务拆成可并行的 DAG:\n1. 读 pom.xml\n2. 列出 src/main/java", normalized);
    }

    @Test
    void keepsSingleLineInputUntouched() {
        String normalized = TerminalKeyInput.prepareSeedBuffer("帮我读取 pom.xml");

        assertEquals("帮我读取 pom.xml", normalized);
    }

    @Test
    void normalizesLegacyCarriageReturnsWithoutChangingTextLayout() {
        String normalized = TerminalKeyInput.prepareSeedBuffer("第一行\r第二行\r\n第三行");

        assertEquals("第一行\n第二行\n第三行", normalized);
    }

    @Test
    void startupHintsKeepSlashCommandDetailsOutOfInitialScreen() {
        List<String> hints = StartupScreen.startupHints();

        assertTrue(hints.stream().anyMatch(hint -> hint.contains("输入 '/' 后按 Tab 补全命令")));
        assertTrue(hints.stream().noneMatch(hint -> hint.contains("/model")));
        assertTrue(hints.stream().noneMatch(hint -> hint.contains("/index [路径]")));
        assertTrue(hints.stream().noneMatch(hint -> hint.contains("/skill list")));
    }

    @Test
    void startupBannerUsesOpenLayoutWithoutRightBorder() throws Exception {
        String oldColumns = System.getProperty("haocli.render.columns");
        try {
            System.setProperty("haocli.render.columns", "120");
            List<String> lines = StartupScreen.startupBannerLines();
            var version = Main.class.getDeclaredField("VERSION");
            version.setAccessible(true);
            String expectedVersion = "v" + version.get(null);

            assertTrue(lines.stream().anyMatch(line -> line.contains("███████ ███████")), "wide terminals show the HAO logo");
            assertTrue(lines.stream().anyMatch(line -> line.contains("CLI") && line.contains(expectedVersion)));
            assertTrue(lines.stream().anyMatch(line -> line.contains(StartupScreen.BRAND_SLOGAN)));
            assertTrue(lines.stream().anyMatch(line -> line.contains(expectedVersion)));
            assertTrue(lines.stream().anyMatch(line -> line.contains("Model auto (model)")));
            for (String capability : List.of("ReAct", "Plan", "MCP")) {
                assertTrue(lines.stream().anyMatch(line -> line.contains(capability)), capability);
            }
            assertTrue(lines.stream().anyMatch(line -> line.contains("Tips for getting started")));
            assertTrue(lines.stream().anyMatch(line -> line.contains("@path")));
            assertTrue(lines.stream().noneMatch(line -> line.contains("for shortcuts")));
            assertTrue(lines.stream().noneMatch(line -> line.contains("────────────────")));
            assertTrue(lines.stream().noneMatch(line -> line.endsWith("║")),
                    "banner should not depend on a padded right border");

            System.setProperty("haocli.render.columns", "24");
            List<String> narrowLines = StartupScreen.startupBannerLines();
            assertTrue(narrowLines.stream().allMatch(line -> TerminalTable.width(line) <= 24));
            assertTrue(narrowLines.stream().noneMatch(line -> line.endsWith("║")));
            assertTrue(narrowLines.stream().noneMatch(line -> line.contains("██")), "narrow terminals drop the logo");
            assertTrue(narrowLines.get(0).contains("Hao CLI"), "narrow terminals use the one-line header");
            // 标题以下的内容换行不能丢字；忽略颜色，只移除换行后比较。
            assertEquals(plainFrom(lines, "Model "), plainFrom(narrowLines, "Model "));
        } finally {
            restoreProperty("haocli.render.columns", oldColumns);
        }
    }

    private static String plainFrom(List<String> lines, String marker) {
        String plain = org.jline.utils.AttributedString.fromAnsi(String.join("", lines)).toString();
        return plain.substring(plain.indexOf(marker));
    }

    @Test
    void brandHeaderFallsBackToOneLineAndHasNoEscapesWithoutColor() {
        assertEquals(StartupScreen.BRAND_LOGO.size() + 2, StartupScreen.brandHeaderLines(80).size(), "logo rows + blank + slogan");
        assertTrue(StartupScreen.BRAND_LOGO.stream().allMatch(row -> TerminalTable.width(row) == 24));
        assertEquals(2, StartupScreen.brandHeaderLines(StartupScreen.BRAND_LOGO_MIN_COLUMNS - 1).size(), "one-line header + slogan");
        if (!com.haocli.util.AnsiStyle.isEnabled()) {
            assertTrue(StartupScreen.brandHeaderLines(80).stream().noneMatch(line -> line.contains("\u001B")));
        }
    }

    @Test
    void formatsBetterHarnessProgressForTerminalFeedback() {
        String progress = Main.formatBetterHarnessProgress(
                new BetterHarnessRunner.ProgressEvent(
                        BetterHarnessRunner.ProgressStage.ANALYZING,
                        "Session Evidence 审查完成",
                        2,
                        5));

        assertEquals("2/5 · Session Evidence 审查完成", progress);
    }

    @Test
    void rendersBetterHarnessMarkdownInsteadOfPrintingSourceMarkers() {
        String rendered = Main.renderBetterHarnessMarkdown("""
                # Hao CLI Better Harness 报告

                ## 范围与限制
                - **会话证据**：仅包含脱敏元数据
                1. **BH-001**：补充验证记录
                """, 100);

        assertTrue(rendered.contains("Hao CLI Better Harness 报告"), rendered);
        assertTrue(rendered.contains("范围与限制"), rendered);
        assertTrue(rendered.contains("- 会话证据：仅包含脱敏元数据"), rendered);
        assertTrue(rendered.contains("1. BH-001：补充验证记录"), rendered);
        assertFalse(rendered.contains("# Hao CLI"), rendered);
        assertFalse(rendered.contains("## 范围"), rendered);
        assertFalse(rendered.contains("**"), rendered);
    }

    @Test
    void promptDoesNotUseBottomSpaciousModeByDefault() {
        assertFalse(Main.defaultSpaciousPrompt(false));
        assertFalse(Main.defaultSpaciousPrompt(true));
    }

    @Test
    void mcpStartupWaitCanBeTunedForTerminalSmoke() {
        String old = System.getProperty("haocli.mcp.startup.wait.seconds");
        try {
            System.setProperty("haocli.mcp.startup.wait.seconds", "2");

            assertEquals(Duration.ofSeconds(2), Main.mcpStartupWait());
        } finally {
            restoreProperty("haocli.mcp.startup.wait.seconds", old);
        }
    }

    @Test
    void submittedPromptIsRenderedBackIntoTranscript() {
        ByteArrayOutputStream sink = new ByteArrayOutputStream();

        Main.printSubmittedPrompt(new PrintStream(sink, true, StandardCharsets.UTF_8), "  这个项目是做什么的？  ");

        String emitted = sink.toString(StandardCharsets.UTF_8);
        assertTrue(emitted.contains(">"), emitted);
        assertTrue(emitted.contains("这个项目是做什么的？"), emitted);
        assertTrue(emitted.endsWith("\n"), emitted);
        assertFalse(emitted.endsWith("\n\n"), emitted);
    }

    @Test
    void submittedSingleLinePromptDoesNotAddExtraBlankLine() {
        ByteArrayOutputStream sink = new ByteArrayOutputStream();

        Main.printSubmittedPrompt(new PrintStream(sink, true, StandardCharsets.UTF_8), "你好啊");

        String emitted = sink.toString(StandardCharsets.UTF_8);
        assertEquals(1, emitted.chars().filter(ch -> ch == '\n').count(), emitted);
        assertTrue(emitted.contains(">"), emitted);
        assertTrue(emitted.contains("你好啊"), emitted);
    }

    @Test
    void submittedSlashCommandIsRenderedBackIntoTranscript() {
        ByteArrayOutputStream sink = new ByteArrayOutputStream();

        Main.printSubmittedInput(null, new PrintStream(sink, true, StandardCharsets.UTF_8), "/memory list");

        String emitted = sink.toString(StandardCharsets.UTF_8);
        assertTrue(emitted.contains(">"), emitted);
        assertTrue(emitted.contains("/memory list"), emitted);
        assertEquals(1, emitted.chars().filter(ch -> ch == '\n').count(), emitted);
    }

    @Test
    void configuresAwtHeadlessOnMac() {
        String oldOs = System.getProperty("os.name");
        String oldHeadless = System.getProperty("java.awt.headless");
        try {
            System.setProperty("os.name", "Mac OS X");
            System.clearProperty("java.awt.headless");

            Main.configureAwtForCli();

            assertEquals("true", System.getProperty("java.awt.headless"));
        } finally {
            restoreProperty("os.name", oldOs);
            restoreProperty("java.awt.headless", oldHeadless);
        }
    }

    @Test
    void doesNotForceAwtHeadlessOnNonMac() {
        String oldOs = System.getProperty("os.name");
        String oldHeadless = System.getProperty("java.awt.headless");
        try {
            System.setProperty("os.name", "Linux");
            System.clearProperty("java.awt.headless");

            Main.configureAwtForCli();

            assertFalse(System.getProperties().containsKey("java.awt.headless"));
        } finally {
            restoreProperty("os.name", oldOs);
            restoreProperty("java.awt.headless", oldHeadless);
        }
    }

    @Test
    void clearsCurrentInputBufferForEscWidget() throws Exception {
        LineReader lineReader = newLineReader();
        lineReader.getBuffer().write("@image:</tmp/shot.png> 这张图呢");

        Main.clearInputBuffer(lineReader);

        assertEquals("", lineReader.getBuffer().toString());
    }

    @Test
    void slashCommandHintsExcludeRemovedCodeIndexCommands() {
        List<String> commands = SlashCommands.slashCommandHints().stream()
                .map(SlashCommands.SlashCommandHint::display)
                .toList();

        assertFalse(commands.contains("/index [路径]"));
        assertFalse(commands.contains("/search <查询>"));
        assertFalse(commands.contains("/graph <类名>"));
        assertTrue(commands.contains("/compact"));
        assertTrue(commands.contains("/better-harness"));
    }

    @Test
    void slashCommandChoicesAreRenderedDirectlyWithoutJLineConfirmationText() {
        String choices = SlashCommands.formatSlashCommandChoices(120);

        assertTrue(choices.contains("/model glm-5.3-flash"), choices);
        assertTrue(choices.contains("/model glm-5.1"), choices);
        assertTrue(choices.contains("/model glm-5v-turbo"), choices);
        assertTrue(choices.contains("/model hunyuan"), choices);
        assertTrue(choices.contains("/model hy4-preview"), choices);
        assertTrue(choices.contains("/model step"), choices);
        assertTrue(choices.contains("/model kimi"), choices);
        assertTrue(choices.contains("/model freellmapi"), choices);
        assertTrue(choices.contains("/model xfyun"), choices);
        assertTrue(choices.contains("/browser status"), choices);
        assertFalse(choices.contains("do you wish"), choices);
        assertTrue(choices.lines().count() < SlashCommands.slashCommandHints().size(),
                "choices should be compact multi-column output");
    }

    @Test
    void exportIncludesSystemOnlyHistoryForPromptInspection() {
        List<LlmClient.Message> history = List.of(LlmClient.Message.system("system prompt"));

        assertTrue(ConversationExport.hasExportableMessages(history));
        assertEquals(1, ConversationExport.countExportedMessages(history));

        String markdown = ConversationExport.renderConversationExport(history, LocalDateTime.of(2026, 6, 10, 14, 17));

        assertTrue(markdown.contains("## System"), markdown);
        assertTrue(markdown.contains("system prompt"), markdown);
        assertFalse(markdown.contains("System prompt 已省略"), markdown);
    }

    @Test
    void rendersConversationExportWithSafeCodeFences() {
        List<LlmClient.Message> history = List.of(
                LlmClient.Message.system("system prompt"),
                LlmClient.Message.user("请读取代码"),
                LlmClient.Message.assistant(
                        "模型思考",
                        "准备调用工具",
                        List.of(new LlmClient.ToolCall("call_1",
                                new LlmClient.ToolCall.Function("write_file",
                                        "{\"path\":\"demo.md\",\"content\":\"```java\\nclass A {}\\n```\"}")))),
                LlmClient.Message.tool("call_1", "工具结果里也有围栏:\n```java\nclass B {}\n```")
        );

        String markdown = ConversationExport.renderConversationExport(history, LocalDateTime.of(2026, 6, 10, 14, 30));

        assertTrue(markdown.contains("**导出时间**: 2026-06-10 14:30"), markdown);
        assertTrue(markdown.contains("## System\n\nsystem prompt"), markdown);
        assertFalse(markdown.contains("System prompt 已省略"), markdown);
        assertTrue(markdown.contains("请读取代码"), markdown);
        assertTrue(markdown.contains("> **思考过程**"), markdown);
        assertTrue(markdown.contains("````json"), markdown);
        assertTrue(markdown.contains("\"content\" : \"```java\\nclass A {}\\n```\""), markdown);
        assertTrue(markdown.contains("````\n工具结果里也有围栏:"), markdown);
        assertTrue(markdown.contains("```java\nclass B {}\n```"), markdown);
        assertTrue(markdown.contains("\n````\n"), markdown);
        assertEquals(4, ConversationExport.countExportedMessages(history));
    }

    @Test
    void classifiesStandaloneEscapeAsCancelIntent() {
        assertEquals(TerminalKeyInput.EscapeSequenceType.STANDALONE_ESC, TerminalKeyInput.classifyEscapeSequence(""));
    }

    @Test
    void classifiesArrowKeysAsControlSequences() {
        assertEquals(TerminalKeyInput.EscapeSequenceType.CONTROL_SEQUENCE, TerminalKeyInput.classifyEscapeSequence("[A"));
        assertEquals(TerminalKeyInput.EscapeSequenceType.CONTROL_SEQUENCE, TerminalKeyInput.classifyEscapeSequence("[B"));
        assertEquals(TerminalKeyInput.EscapeSequenceType.CONTROL_SEQUENCE, TerminalKeyInput.classifyEscapeSequence("OA"));
    }

    @Test
    void classifiesBracketedPasteSequenceSeparately() {
        assertEquals(TerminalKeyInput.EscapeSequenceType.BRACKETED_PASTE, TerminalKeyInput.classifyEscapeSequence("[200~hello"));
    }

    @Test
    void upArrowPrefillsLatestHistoryEntry() throws Exception {
        LineReader lineReader = newLineReader();
        History history = lineReader.getHistory();
        history.add("第一条");
        history.add("最近一条");

        assertEquals("最近一条", TerminalKeyInput.seedBufferForHistoryNavigation(lineReader, "[A"));
    }

    @Test
    void downArrowKeepsPromptEmpty() throws Exception {
        LineReader lineReader = newLineReader();
        lineReader.getHistory().add("最近一条");

        assertEquals("", TerminalKeyInput.seedBufferForHistoryNavigation(lineReader, "[B"));
    }

    @Test
    void decideEscCancelTriggersOnStandaloneEsc() {
        // 单 ESC（escTail 为空）→ 取消
        assertTrue(TerminalKeyInput.decideEscCancel(27, ""));
        assertTrue(TerminalKeyInput.decideEscCancel(27, null));
    }

    @Test
    void decideEscCancelIgnoresArrowKeyEscapeSequence() {
        // 上方向键 ESC[A → CONTROL_SEQUENCE，不取消
        assertFalse(TerminalKeyInput.decideEscCancel(27, "[A"));
        // 下方向键
        assertFalse(TerminalKeyInput.decideEscCancel(27, "[B"));
        // 应用模式方向键
        assertFalse(TerminalKeyInput.decideEscCancel(27, "OA"));
    }

    @Test
    void decideEscCancelIgnoresBracketedPaste() {
        assertFalse(TerminalKeyInput.decideEscCancel(27, "[200~hello"));
    }

    @Test
    void decideEscCancelIgnoresNonEscFirstByte() {
        // 普通字符不应触发
        assertFalse(TerminalKeyInput.decideEscCancel((int) 'a', null));
        assertFalse(TerminalKeyInput.decideEscCancel((int) '/', "cancel"));
        assertFalse(TerminalKeyInput.decideEscCancel(0, null));
        assertFalse(TerminalKeyInput.decideEscCancel(-1, null));
    }

    @Test
    void readEscCancelHandlesNullTerminalSafely() {
        assertFalse(TerminalKeyInput.readEscCancel(null));
    }

    private static void restoreProperty(String key, String value) {
        if (value == null) {
            System.clearProperty(key);
        } else {
            System.setProperty(key, value);
        }
    }

    private static LineReader newLineReader() throws Exception {
        Terminal terminal = TerminalBuilder.builder()
                .dumb(true)
                .streams(new ByteArrayInputStream(new byte[0]), new ByteArrayOutputStream())
                .build();

        DefaultHistory history = new DefaultHistory();
        return LineReaderBuilder.builder()
                .terminal(terminal)
                .history(history)
                .build();
    }
}
