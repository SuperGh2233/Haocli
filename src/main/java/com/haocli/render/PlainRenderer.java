package com.haocli.render;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.haocli.hitl.ApprovalPolicy;
import com.haocli.hitl.ApprovalRequest;
import com.haocli.hitl.ApprovalResult;
import com.haocli.llm.LlmClient;
import com.haocli.mcp.elicitation.ElicitationPrompter;
import com.haocli.mcp.elicitation.ElicitationRequest;
import com.haocli.mcp.elicitation.ElicitationResponse;
import com.haocli.util.AnsiStyle;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStreamReader;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.util.List;

import static com.haocli.hitl.ApprovalRequest.encodeForDisplay;

/**
 * Plain 渲染器：纯 println 模式，等价 phase-15 行为，无折叠、无状态栏。
 *
 * <p>同时充当 inline / lanterna 两套实现的回退基线——任何高级特性都退化成普通文本。
 */
public final class PlainRenderer implements Renderer {

    private static final ObjectMapper JSON = new ObjectMapper();

    private final PrintStream out;
    private final BufferedReader in;

    public PlainRenderer() {
        this(System.out, new BufferedReader(new InputStreamReader(System.in, StandardCharsets.UTF_8)));
    }

    PlainRenderer(PrintStream out, BufferedReader in) {
        this.out = out;
        this.in = in;
    }

    @Override
    public void start() {
        // no-op
    }

    @Override
    public void close() {
        // no-op：不接管 System.out / System.in，启动者自己管生命周期
    }

    @Override
    public PrintStream stream() {
        return out;
    }

    @Override
    public void appendToolCalls(List<LlmClient.ToolCall> toolCalls) {
        if (toolCalls == null || toolCalls.isEmpty()) {
            return;
        }
        ToolCallSummary.lines(toolCalls).forEach(out::println);
    }

    @Override
    public void appendDiff(String filePath, String before, String after) {
        out.println();
        out.println(AnsiStyle.heading("📝 " + (filePath == null ? "(unnamed)" : filePath)));
        if (before == null && after != null) {
            out.println(AnsiStyle.subtle("  (新建文件，" + after.length() + " 字符)"));
            return;
        }
        if (before != null && after == null) {
            out.println(AnsiStyle.subtle("  (删除文件)"));
            return;
        }
        // Day 4 才做行内 diff；plain 模式只打印长度变化提示。
        int beforeLen = before == null ? 0 : before.length();
        int afterLen = after == null ? 0 : after.length();
        out.println(AnsiStyle.subtle("  " + beforeLen + " → " + afterLen + " 字符"));
    }

    @Override
    public void updateStatus(StatusInfo status) {
        // plain 模式没有状态栏
    }

    @Override
    public ApprovalResult promptApproval(ApprovalRequest request) {
        boolean sensitivePerCall = request.forcePerCall()
                || (request.sensitiveNotice() != null && !request.sensitiveNotice().isBlank());
        out.println();
        out.println("────────── ⚠️  HITL 审批请求 ──────────");
        out.println(request.toDisplayText());

        for (int attempt = 0; attempt < 5; attempt++) {
            out.println();
            if (sensitivePerCall) {
                out.println("请选择操作：" + (request.enterApproves() ? "[y/Enter]" : "[y]") + " 批准本次  [n] 拒绝  [s] 跳过  [m] 修改参数");
            } else if (request.permanentAllowProposal() != null) {
                out.println("请选择操作：[y/Enter] 批准本次  [p] 永久允许（需二次确认）  [a] 本会话全部放行  [n] 拒绝  [s] 跳过  [m] 修改参数");
            } else {
                out.println("请选择操作：[y/Enter] 批准  [a] 全部放行  [n] 拒绝  [s] 跳过  [m] 修改参数");
            }
            out.print("> ");
            out.flush();

            String input;
            try {
                input = in.readLine();
            } catch (IOException e) {
                out.println("  [HITL] 读取用户输入失败，保守处理为拒绝");
                return ApprovalResult.reject("读取输入失败: " + e.getMessage());
            }
            if (input == null) {
                out.println("  [HITL] 输入流已关闭，保守处理为拒绝");
                return ApprovalResult.reject("输入流已关闭");
            }

            String normalized = input.trim().toLowerCase();
            if (normalized.isEmpty() && !request.enterApproves()) {
                out.println("  命令里有陌生网址，回车不算同意，请输入 y/n/s/m");
                continue;
            }
            if (normalized.isEmpty() || normalized.equals("y")) {
                out.println("  已批准");
                return ApprovalResult.approve();
            }
            switch (normalized) {
                case "a" -> {
                    if (sensitivePerCall) {
                        out.println("  当前操作必须逐次确认，不支持全部放行，请选择 y/n/s/m");
                        continue;
                    }
                    return promptApproveAllScope(request);
                }
                case "p" -> {
                    if (request.permanentAllowProposal() == null || sensitivePerCall) {
                        out.println("  当前操作不支持永久授权");
                        continue;
                    }
                    if (confirmPermanentAllow(request)) return ApprovalResult.allowPermanently();
                }
                case "n" -> {
                    out.print("  拒绝原因（可直接回车跳过）：");
                    out.flush();
                    String reason;
                    try {
                        reason = in.readLine();
                    } catch (IOException e) {
                        reason = "";
                    }
                    return ApprovalResult.reject(reason == null ? "" : reason.trim());
                }
                case "s" -> {
                    out.println("  已跳过本次操作");
                    return ApprovalResult.skip();
                }
                case "m" -> {
                    ApprovalResult modified = promptModifiedArguments(request);
                    if (modified != null) {
                        return modified;
                    }
                }
                default -> out.println("  ❓ 无法识别的选项：'" + encodeForDisplay(input) + "'，请输入 y/p/a/n/s/m 之一" + (request.enterApproves() ? "（Enter 等价于 y）" : ""));
            }
        }
        out.println("  [HITL] 连续多次无效输入，保守处理为拒绝");
        return ApprovalResult.reject("连续多次无效输入");
    }

    @Override
    public java.util.Set<String> supportedElicitationModes() {
        return java.util.Set.of("form", "url");
    }

    @Override
    public synchronized ElicitationResponse promptElicitation(ElicitationRequest request) {
        return ElicitationPrompter.prompt(request, out, prompt -> {
            out.print(prompt);
            out.flush();
            return in.readLine();
        }, ElicitationPrompter.desktopBrowser());
    }

    @Override
    public int openPalette(String title, List<String> items) {
        if (items == null || items.isEmpty()) {
            return -1;
        }
        out.println();
        out.println(AnsiStyle.heading("📋 " + (title == null ? "请选择" : title)));
        for (int i = 0; i < items.size(); i++) {
            out.printf("  [%d] %s%n", i + 1, items.get(i));
        }
        out.print("> ");
        out.flush();
        try {
            String line = in.readLine();
            if (line == null || line.isBlank()) {
                return -1;
            }
            int idx = Integer.parseInt(line.trim()) - 1;
            return (idx >= 0 && idx < items.size()) ? idx : -1;
        } catch (IOException | NumberFormatException e) {
            return -1;
        }
    }

    private boolean confirmPermanentAllow(ApprovalRequest request) {
        out.println("\n  即将保存永久授权规则：");
        out.println("  " + encodeForDisplay(ApprovalRequest.scopeDescription(request.permanentAllowProposal())));
        String binding = ApprovalRequest.bindingDescription(request.permanentAllowProposal());
        if (binding != null) out.println("  MCP 配置绑定：" + encodeForDisplay(binding));
        out.println("  项目根目录：" + encodeForDisplay(request.permanentAllowProposal().projectRoot()));
        out.println("  该规则仅适用于当前项目；请准确输入 YES 确认保存：");
        out.print("  > ");
        out.flush();
        try {
            String confirmation = in.readLine();
            if (confirmation != null && confirmation.trim().equals("YES")) {
                out.println("  已确认，将保存永久授权规则");
                return true;
            }
        } catch (IOException ignored) {
            // Fail closed: return to the approval menu without saving.
        }
        out.println("  未确认，永久授权未保存；请重新选择本次审批操作");
        return false;
    }

    private ApprovalResult promptApproveAllScope(ApprovalRequest request) {
        String mcpServer = ApprovalPolicy.mcpServerName(request.toolName());
        if (mcpServer == null || mcpServer.isBlank()) {
            out.println("  已批准，后续 " + encodeForDisplay(request.toolName()) + " 操作将自动通过");
            return ApprovalResult.approveAll();
        }

        out.println("  全部放行范围：");
        out.println("  [tool / Enter] 仅本工具 " + encodeForDisplay(request.toolName()));
        out.println("  [server]       整个 MCP server " + encodeForDisplay(mcpServer) + "（连续浏览器操作推荐）");
        out.print("> ");
        out.flush();
        String scope;
        try {
            scope = in.readLine();
        } catch (IOException e) {
            out.println("  读取范围失败，默认按工具维度放行");
            scope = "";
        }
        String normalized = scope == null ? "" : scope.trim().toLowerCase();
        if ("server".equals(normalized) || "s".equals(normalized)) {
            out.println("  已批准，后续 MCP server " + encodeForDisplay(mcpServer) + " 的工具调用将自动通过");
            return ApprovalResult.approveAllByServer();
        }
        out.println("  已批准，后续 " + encodeForDisplay(request.toolName()) + " 操作将自动通过");
        return ApprovalResult.approveAll();
    }

    private ApprovalResult promptModifiedArguments(ApprovalRequest request) {
        out.println("  当前参数：" + encodeForDisplay(request.arguments()));
        out.print("  请输入修改后的参数（JSON 格式，空行则使用原始参数）：");
        out.flush();

        String modified;
        try {
            modified = in.readLine();
        } catch (IOException e) {
            out.println("  读取失败，回到主菜单");
            return null;
        }
        if (modified == null || modified.isBlank()) {
            if (!request.enterApproves()) return null;  // 回到主菜单，仍要输入 y
            out.println("  输入为空，改为批准原始参数");
            return ApprovalResult.approve();
        }

        String trimmed = modified.trim();
        try {
            JSON.readTree(trimmed);
        } catch (Exception e) {
            out.println("  ❌ 修改后的参数不是合法 JSON：" + encodeForDisplay(e.getMessage()));
            return null;
        }
        return ApprovalResult.modify(trimmed);
    }
}
