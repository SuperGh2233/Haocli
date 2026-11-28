package com.haocli.tool;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.haocli.mcp.protocol.McpToolDescriptor;
import com.haocli.runtime.CancellationContext;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ToolEffectRecoveryTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String COMMAND_TOOL = "execute_command";
    private static final String MCP_TOOL = "mcp__example__mutate";

    @TempDir Path temp;
    private Path project;
    private Path auditDir;
    private String previousAuditDir;

    @BeforeEach
    void isolateProjectAndAudit() throws Exception {
        project = Files.createDirectory(temp.resolve("project"));
        auditDir = temp.resolve("audit");
        previousAuditDir = System.getProperty("haocli.audit.dir");
        System.setProperty("haocli.audit.dir", auditDir.toString());
    }

    @AfterEach
    void restoreAuditDir() {
        if (previousAuditDir == null) {
            System.clearProperty("haocli.audit.dir");
        } else {
            System.setProperty("haocli.audit.dir", previousAuditDir);
        }
    }

    @Test
    void commandTimeoutBlocksDuplicateUntilExplicitResolution() throws Exception {
        String command = "printf x >> effects.txt; exec sleep 20";
        Path marker = project.resolve("effects.txt");
        ToolRegistry first = registry(1);
        ToolRegistry second = registry(1);
        var firstResult = first.executeTools(List.of(
                new ToolRegistry.ToolInvocation("call-1", COMMAND_TOOL, commandArgs(command)))).get(0);
        assertEquals(ToolStatus.UNKNOWN, firstResult.status(), firstResult.result());
        assertEquals(ToolOutput.FailureCode.TOOL_EFFECT_UNCONFIRMED, firstResult.failureCode());
        assertEquals("x", Files.readString(marker));

        var duplicate = second.executeTools(List.of(new ToolRegistry.ToolInvocation(
                "call-2", COMMAND_TOOL, commandArgs(" " + command + " ")))).get(0);
        assertEquals("call-2", duplicate.id());
        assertEquals(ToolStatus.SKIPPED, duplicate.status());
        assertEquals(ToolOutput.FailureCode.TOOL_EFFECT_UNCONFIRMED, duplicate.failureCode());
        assertEquals("x", Files.readString(marker));
        String pending = second.toolRecoveryCommand("pending");
        String id = pending.lines().skip(1).findFirst().orElseThrow().split(" ")[0];
        assertTrue(firstResult.result().contains(id));
        assertTrue(second.toolRecoveryCommand("resolve " + id).contains("--confirm"));
        assertTrue(second.toolRecoveryCommand("resolve " + id + " --confirm").contains("已解除"));

        assertEquals(ToolStatus.UNKNOWN, second.executeToolOutput(COMMAND_TOOL, commandArgs(command)).status());
        assertEquals("xx", Files.readString(marker));
    }

    @Test
    void successfulCommandsCanRunAgainAndPolicyDenialsLeaveNoRecord() throws Exception {
        ToolRegistry registry = registry(2);
        String arguments = commandArgs("printf x >> effects.txt");
        assertTrue(registry.executeToolOutput(COMMAND_TOOL, arguments).successful());
        assertTrue(registry.executeToolOutput(COMMAND_TOOL, arguments).successful());
        assertEquals("xx", Files.readString(project.resolve("effects.txt")));
        var denied = registry.executeToolOutput("write_file", "{\"path\":\"../outside\",\"content\":\"x\"}");
        assertEquals(ToolOutput.FailureCode.DENY_PATH, denied.failureCode());
        assertTrue(registry.toolRecoveryCommand("pending").contains("没有待核实"));
    }

    @Test
    void cancellationTokenStopsStartedCommandAndRetainsItsRecord() throws Exception {
        ToolRegistry registry = registry(30);
        CountDownLatch started = new CountDownLatch(1);
        registry.setCommandExecutionObserver(event -> {
            if (event.phase() == CommandExecutionObserver.Phase.STARTED) {
                started.countDown();
            }
        });
        String args = commandArgs("exec sleep 20");
        var token = CancellationContext.startRun();
        var executor = Executors.newSingleThreadExecutor();
        try {
            var running = executor.submit(() -> registry.executeToolOutput(COMMAND_TOOL, args));
            assertTrue(started.await(5, TimeUnit.SECONDS));
            token.cancel();
            assertEquals(ToolStatus.UNKNOWN, running.get(5, TimeUnit.SECONDS).status());
        } finally {
            CancellationContext.clear(token);
            executor.shutdownNow();
        }
        var blocked = registry(2).executeToolOutput(COMMAND_TOOL, args);
        assertEquals(ToolStatus.SKIPPED, blocked.status());
    }

    @Test
    void sameMcpOperationCannotRunOrBeClearedWhileItIsActive() throws Exception {
        ToolRegistry first = registry(2);
        ToolRegistry second = registry(2);
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch finish = new CountDownLatch(1);
        var descriptor = new McpToolDescriptor("example", "mutate", MCP_TOOL, "test",
                JSON.readTree("{\"type\":\"object\"}"));
        first.registerMcpToolOutput(descriptor, args -> {
            entered.countDown();
            try {
                if (!finish.await(5, TimeUnit.SECONDS)) {
                    throw new AssertionError("test did not release the active operation");
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                throw new AssertionError(e);
            }
            return ToolOutput.unknown("连接已中断，服务器执行结果未知");
        });
        second.registerMcpToolOutput(descriptor, args -> {
            throw new AssertionError("duplicate reached MCP server");
        });
        var executor = Executors.newSingleThreadExecutor();
        try {
            var running = executor.submit(() -> first.executeToolOutput(MCP_TOOL, "{\"b\":2,\"a\":{\"y\":1,\"x\":0}}"));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            var attempt = second.executeToolOutput(MCP_TOOL, "{\"a\":{\"x\":0,\"y\":1},\"b\":2}");
            assertEquals(ToolStatus.SKIPPED, attempt.status());
            String id = second.toolRecoveryCommand("pending").lines().skip(1).findFirst().orElseThrow().split(" ")[0];
            assertTrue(second.toolRecoveryCommand("resolve " + id + " --confirm").contains("仍在执行"));
            finish.countDown();
            assertEquals(ToolStatus.UNKNOWN, running.get(5, TimeUnit.SECONDS).status());
            assertEquals(ToolStatus.SKIPPED,
                    second.executeToolOutput(MCP_TOOL, "{\"a\":{\"x\":0,\"y\":1},\"b\":2}").status());
        } finally {
            finish.countDown();
            executor.shutdownNow();
        }
    }

    @Test
    void aProcessExitAfterDispatchLeavesProtectionForTheNextProcess() throws Exception {
        var child = new ProcessBuilder(Path.of(System.getProperty("java.home"), "bin", "java").toString(),
                "-cp", System.getProperty("java.class.path"), CrashFixture.class.getName(),
                project.toString(), auditDir.toString())
                .redirectErrorStream(true).redirectOutput(temp.resolve("crash.log").toFile()).start();
        try {
            assertTrue(child.waitFor(10, TimeUnit.SECONDS), "child did not exit");
            assertEquals(31, child.exitValue(), () -> readQuietly(temp.resolve("crash.log")));
        } finally {
            child.destroyForcibly();
        }
        ToolRegistry restarted = registry(2);
        restarted.registerMcpToolOutput(crashDescriptor(), args -> {
            throw new AssertionError("restarting must not replay this write");
        });
        assertEquals(ToolStatus.SKIPPED, restarted.executeToolOutput(MCP_TOOL, "{}").status());
        assertEquals("x", Files.readString(project.resolve("crash-effects.txt")));
    }

    @Test
    void failureToPersistProtectionPreventsWritesButAllowsReadOnlyTools() throws Exception {
        Files.writeString(auditDir, "not a directory");
        ToolRegistry registry = registry(2);
        var write = registry.executeToolOutput("write_file", "{\"path\":\"blocked.txt\",\"content\":\"x\"}");
        assertEquals(ToolOutput.FailureCode.TOOL_RECOVERY_UNAVAILABLE, write.failureCode());
        assertFalse(Files.exists(project.resolve("blocked.txt")));
        assertTrue(registry.executeToolOutput("list_dir", "{\"path\":\".\"}").successful());
    }

    private ToolRegistry registry(long timeout) {
        ToolRegistry registry = new ToolRegistry(timeout);
        registry.setProjectPath(project.toString());
        return registry;
    }

    private static String commandArgs(String command) throws Exception {
        return JSON.writeValueAsString(Map.of("command", command));
    }

    private static String readQuietly(Path file) {
        try {
            return Files.readString(file);
        } catch (Exception e) {
            return e.toString();
        }
    }

    private static McpToolDescriptor crashDescriptor() {
        return new McpToolDescriptor("example", "mutate", MCP_TOOL, "test",
                JSON.createObjectNode().put("type", "object"));
    }

    public static class CrashFixture {
        public static void main(String[] args) {
            System.setProperty("haocli.audit.dir", args[1]);
            ToolRegistry registry = new ToolRegistry();
            registry.setProjectPath(args[0]);
            registry.registerMcpToolOutput(crashDescriptor(), ignored -> {
                try {
                    Files.writeString(Path.of(args[0], "crash-effects.txt"), "x");
                } catch (Exception e) {
                    throw new AssertionError(e);
                }
                Runtime.getRuntime().halt(31);
                throw new AssertionError("unreachable");
            });
            registry.executeToolOutput(MCP_TOOL, "{}");
        }
    }
}
