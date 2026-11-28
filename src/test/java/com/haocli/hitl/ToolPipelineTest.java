package com.haocli.hitl;

import com.haocli.policy.AuditLog;
import com.haocli.tool.ToolOutput;
import com.haocli.tool.ToolRegistry;
import com.haocli.tool.ToolStatus;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Function;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 统一执行管道：检查链 → 审批阶段（HITL）→ 调度层硬检查 → 执行 → 审计。
 * 验证顺序（检查链先于审批，被检查链拒绝的调用不会弹确认框）、两个公开入口都不能绕过、每次拒绝只审计一次、
 * 人工拒绝和跳过的状态与原因、审批后仍由调度层的 PathGuard 把关。
 */
class ToolPipelineTest {

    @TempDir
    Path root;
    private String oldAuditDir;
    private Path project;

    @BeforeEach
    void isolateAudit() throws Exception {
        oldAuditDir = System.getProperty("haocli.audit.dir");
        System.setProperty("haocli.audit.dir", root.resolve("audit").toString());
        project = Files.createDirectories(root.resolve("project"));
        Files.writeString(root.resolve("secret.txt"), "secret");
    }

    @AfterEach
    void restore() {
        if (oldAuditDir == null) System.clearProperty("haocli.audit.dir");
        else System.setProperty("haocli.audit.dir", oldAuditDir);
    }

    private static final class Handler implements HitlHandler {
        final List<ApprovalRequest> asked = new ArrayList<>();
        private final Function<ApprovalRequest, ApprovalResult> decision;
        Handler(Function<ApprovalRequest, ApprovalResult> decision) { this.decision = decision; }
        @Override public ApprovalResult requestApproval(ApprovalRequest request) { asked.add(request); return decision.apply(request); }
        @Override public boolean isEnabled() { return true; }
        @Override public void setEnabled(boolean enabled) { }
    }

    private HitlToolRegistry hitl(Handler handler) {
        HitlToolRegistry registry = new HitlToolRegistry(handler);
        registry.setProjectPath(project.toString());
        return registry;
    }

    private static long auditCount(ToolRegistry registry, String tool) {
        return registry.getAuditLog().readRecent(200).stream().filter(e -> tool.equals(e.tool())).count();
    }

    @Test
    void gateRunsBeforeApprovalSoADeniedCallNeverPromptsAndIsAuditedOnce() {
        Handler handler = new Handler(r -> ApprovalResult.approve());
        HitlToolRegistry registry = hitl(handler);
        registry.addGate((name, args) -> "write_file".equals(name)
                ? ToolOutput.denied(ToolOutput.FailureCode.DENY_UNATTENDED, "检查链拒绝 write_file") : null);

        ToolOutput output = registry.executeToolOutput("write_file", "{\"path\":\"a.txt\",\"content\":\"x\"}");

        assertEquals(ToolStatus.DENIED, output.status());
        assertEquals(ToolOutput.FailureCode.DENY_UNATTENDED, output.failureCode());
        assertTrue(handler.asked.isEmpty(), "检查链已经拒绝，不再弹确认框");
        assertFalse(Files.exists(project.resolve("a.txt")));
        assertEquals(1, auditCount(registry, "write_file"), "拒绝只审计一次");
    }

    @Test
    void bothPublicEntriesGoThroughTheChain() {
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(project.toString());
        registry.addGate((name, args) -> "list_dir".equals(name)
                ? ToolOutput.denied(ToolOutput.FailureCode.DENY_POLICY, "不允许列目录") : null);

        assertEquals("不允许列目录", registry.executeTool("list_dir", "{\"path\":\".\"}"),
                "旧的 String 入口以前直接调 doExecuteTool，会绕过检查链");
        assertEquals(ToolStatus.DENIED, registry.executeToolOutput("list_dir", "{\"path\":\".\"}").status());
    }

    @Test
    void humanRejectionAndSkipKeepTheirOwnStatusAndReason() {
        HitlToolRegistry rejecting = hitl(new Handler(r -> ApprovalResult.reject("不需要写这个文件")));
        ToolOutput rejected = rejecting.executeToolOutput("write_file", "{\"path\":\"a.txt\",\"content\":\"x\"}");
        assertEquals(ToolStatus.DENIED, rejected.status());
        assertEquals(ToolOutput.FailureCode.DENY_HUMAN, rejected.failureCode());
        assertTrue(rejected.text().startsWith("[HITL] 操作已被拒绝"), "给模型看的文字不变");
        assertFalse(Files.exists(project.resolve("a.txt")));

        HitlToolRegistry skipping = hitl(new Handler(r -> ApprovalResult.skip()));
        ToolOutput skipped = skipping.executeToolOutput("write_file", "{\"path\":\"b.txt\",\"content\":\"x\"}");
        assertEquals(ToolStatus.SKIPPED, skipped.status(), "跳过不是拒绝，也不是失败");
        assertFalse(Files.exists(project.resolve("b.txt")));
    }

    @Test
    void approvalNeverOverridesTheHardGuards() {
        Handler handler = new Handler(r -> ApprovalResult.approve());
        HitlToolRegistry registry = hitl(handler);

        ToolOutput output = registry.executeToolOutput("write_file", "{\"path\":\"../escape.txt\",\"content\":\"x\"}");

        assertEquals(ToolStatus.DENIED, output.status(), output.text());
        assertEquals(ToolOutput.FailureCode.DENY_PATH, output.failureCode(), "人批准了也越不过 PathGuard");
        assertFalse(Files.exists(root.resolve("escape.txt")));
    }
}
