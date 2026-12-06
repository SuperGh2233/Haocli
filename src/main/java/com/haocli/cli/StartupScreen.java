package com.haocli.cli;

import com.haocli.util.AnsiStyle;
import com.haocli.util.TerminalTable;

import java.io.PrintStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/**
 * 启动画面：品牌 Logo、模型和能力摘要、启动提示。
 */
final class StartupScreen {

    static final String BRAND_SLOGAN = "Hao · 好用的 Java Agent";

    /** 大字 HAO，24 列宽；终端窄于 {@link #BRAND_LOGO_MIN_COLUMNS} 时退回单行标题。 */
    static final List<String> BRAND_LOGO = List.of(
            "██   ██  █████   ██████ ",
            "██   ██ ██   ██ ██    ██",
            "███████ ███████ ██    ██",
            "██   ██ ██   ██ ██    ██",
            "██   ██ ██   ██  ██████ ");

    static final int BRAND_LOGO_MIN_COLUMNS = 40;

    private StartupScreen() {
    }

    record StartupScreenInfo(
            String model,
            String provider,
            long mcpReady,
            int mcpTotal,
            int mcpTools,
            int skillsEnabled,
            int skillsTotal,
            String note
    ) {
    }

    static List<String> startupHints() {
        return List.of(
                "输入你的问题或任务",
                "输入 '/' 后按 Tab 补全命令",
                "输入 '@server:protocol://path' 可显式引用 MCP resource",
                "任务运行中按 ESC 取消当前任务",
                "默认模式是 ReAct"
        );
    }

    static void printStartupScreen(PrintStream out, StartupScreenInfo info) {
        for (String line : startupScreenLines(info)) {
            out.println(line);
        }
    }

    static List<String> startupScreenLines(StartupScreenInfo info) {
        List<String> lines = new ArrayList<>(startupBannerLines(info));
        lines.add("");
        return lines;
    }

    static List<String> startupBannerLines() {
        return startupBannerLines(new StartupScreenInfo(
                "auto",
                "model",
                0,
                0,
                0,
                0,
                0,
                ""));
    }

    static List<String> startupBannerLines(StartupScreenInfo info) {
        String model = info.model() == null || info.model().isBlank() ? "auto" : info.model();
        String provider = info.provider() == null || info.provider().isBlank() ? "model" : info.provider();
        String mcp = info.mcpTotal() <= 0
                ? "MCP not configured"
                : "MCP " + info.mcpReady() + "/" + info.mcpTotal() + " · " + info.mcpTools() + " tools";
        String skills = info.skillsTotal() <= 0
                ? "0 skills"
                : info.skillsEnabled() + "/" + info.skillsTotal() + " skills";
        String ready = "Model " + model + " (" + provider + ")";
        String capabilities = "ReAct · Plan · MCP · Browser · Image · Tools · Memory · Code Search";
        String state = mcp + " · " + skills + " · ReAct";
        List<String> lines = new ArrayList<>(brandHeaderLines(Main.terminalColumns()));
        lines.addAll(List.of(
                AnsiStyle.subtle(ready),
                AnsiStyle.subtle(state),
                AnsiStyle.subtle(capabilities),
                "",
                "Tips for getting started:",
                "1. Type " + AnsiStyle.emphasis("/") + " for commands and Tab completion",
                "2. Ask coding questions, edit code or run commands",
                "3. Attach context with " + AnsiStyle.emphasis("@path") + " or " + AnsiStyle.emphasis("@image:")
        ));
        if (info.note() != null && !info.note().isBlank()) {
            lines.add("");
            for (String line : TerminalTable.wrap(info.note().strip(), Main.terminalColumns()).split("\n")) {
                lines.add(AnsiStyle.subtle(line));
            }
        }
        return lines.stream()
                .flatMap(line -> Arrays.stream(TerminalTable.wrap(line, Main.terminalColumns()).split("\n", -1)))
                .toList();
    }

    static List<String> brandHeaderLines(int columns) {
        List<String> lines = new ArrayList<>();
        if (columns < BRAND_LOGO_MIN_COLUMNS) {
            lines.add(AnsiStyle.brandGradient("◆ Hao CLI", 0, 1) + "  " + AnsiStyle.subtle("v" + Main.VERSION));
        } else {
            for (int i = 0; i < BRAND_LOGO.size(); i++) {
                String row = AnsiStyle.brandGradient(BRAND_LOGO.get(i), i, BRAND_LOGO.size());
                if (i == BRAND_LOGO.size() - 1) {
                    row += "  " + AnsiStyle.brandGradient("CLI", i, BRAND_LOGO.size())
                            + "  " + AnsiStyle.subtle("v" + Main.VERSION);
                }
                lines.add(row);
            }
            lines.add("");
        }
        lines.add(AnsiStyle.brand(BRAND_SLOGAN));
        return lines;
    }
}
