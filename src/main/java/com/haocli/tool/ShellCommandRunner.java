package com.haocli.tool;

import com.haocli.policy.CommandGuard;
import com.haocli.policy.PolicyException;
import com.haocli.runtime.CancellationContext;

import java.io.BufferedReader;
import java.io.File;
import java.io.InputStreamReader;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Supplier;

/**
 * {@code execute_command} 的执行器：CommandGuard 检查 → （可选）沙箱 → bash 子进程 → 超时 / 取消 → 收集输出。
 *
 * <p>只负责“怎么跑一条命令”；参数校验、审批、PathGuard 和审计都在 {@link ToolRegistry} 的调度层。
 * 配置（沙箱、环境变量清洗、观察器）由 ToolRegistry 的同名 setter 转发进来，项目根和输出卸载器每次执行时读取，
 * 所以切换项目后立即生效。
 */
final class ShellCommandRunner {

    static final int MAX_OUTPUT_CHARS = 8_000;
    /** 开启工具输出卸载时，命令输出先完整捕获到这个上限，超过 {@link #MAX_OUTPUT_CHARS} 的部分写入会话文件而不是丢弃。 */
    static final int MAX_CAPTURE_CHARS = 2_000_000;

    private final long timeoutSeconds;
    private final Supplier<String> projectPath;
    private final Supplier<ToolResultOffloader> offloader;
    private final AtomicLong invocationIds = new AtomicLong();
    private final AtomicLong observationFailures = new AtomicLong();
    private volatile boolean sanitizeEnvironment;
    private volatile CommandSandbox sandbox;
    /** REQUIRED 模式下沙箱不可用的原因；非 null 且没有沙箱时拒绝执行。 */
    private volatile String requiredSandboxFailure;
    private volatile CommandExecutionObserver observer;

    ShellCommandRunner(long timeoutSeconds, Supplier<String> projectPath, Supplier<ToolResultOffloader> offloader) {
        this.timeoutSeconds = timeoutSeconds;
        this.projectPath = projectPath;
        this.offloader = offloader;
    }

    void setSanitizeEnvironment(boolean sanitizeEnvironment) {
        this.sanitizeEnvironment = sanitizeEnvironment;
    }

    void setObserver(CommandExecutionObserver observer) {
        this.observer = observer;
    }

    long observationFailures() {
        return observationFailures.get();
    }

    CommandSandbox sandbox() {
        return sandbox;
    }

    void setSandbox(CommandSandbox sandbox) {
        this.sandbox = sandbox;
    }

    void setRequiredSandboxFailure(String reason) {
        this.requiredSandboxFailure = reason;
    }

    /** 执行一条命令；被 CommandGuard 或必需的沙箱拒绝时抛 {@link PolicyException}，由调度层统一审计。 */
    ToolOutput run(String command) {
        String normalized = command == null ? "" : command.trim();
        String projectRoot = projectPath.get();
        CommandExecutionObserver observer = this.observer;
        CommandObservation observation = observer == null ? null
                : new CommandObservation(invocationIds.incrementAndGet(), observer, normalized, projectRoot);
        if (normalized.isEmpty()) {
            observeCommand(observation, CommandExecutionObserver.Phase.REJECTED,
                    CommandExecutionObserver.Outcome.EMPTY_COMMAND, null);
            return ToolOutput.failure("执行命令失败: 命令不能为空");
        }
        String denyReason = CommandGuard.check(normalized);
        if (denyReason != null) {
            observeCommand(observation, CommandExecutionObserver.Phase.REJECTED,
                    CommandExecutionObserver.Outcome.POLICY_DENIED, null);
            // 抛 PolicyException 让外层 executeTool 统一写 audit 并格式化拒绝消息，
            // 命令围栏与路径围栏的拒绝路径走同一个出口。
            throw new PolicyException(denyReason, PolicyException.Kind.COMMAND);
        }
        String sandboxFailure = requiredSandboxFailure;
        if (sandbox == null && sandboxFailure != null) {
            observeCommand(observation, CommandExecutionObserver.Phase.REJECTED,
                    CommandExecutionObserver.Outcome.POLICY_DENIED, null);
            throw new PolicyException("命令沙箱不可用（" + sandboxFailure + "），"
                    + CommandSandboxMode.ENV + "=required 时不在宿主直接执行命令", PolicyException.Kind.COMMAND);
        }

        ExecutorService outputReaderExecutor = Executors.newSingleThreadExecutor(r -> {
            Thread thread = new Thread(r, "haocli-command-output");
            thread.setDaemon(true);
            return thread;
        });

        Process process = null;
        try {
            CommandSandbox activeSandbox = sandbox;
            CommandSandbox.Invocation sandboxInvocation = activeSandbox == null
                    ? null
                    : activeSandbox.prepare(Path.of(projectRoot), normalized);
            ProcessBuilder pb = sandboxInvocation == null
                    ? new ProcessBuilder("bash", "-c", normalized)
                    : new ProcessBuilder(sandboxInvocation.arguments());
            pb.directory(sandboxInvocation == null
                    ? new File(projectRoot)
                    : sandboxInvocation.workingDirectory().toFile());
            pb.redirectErrorStream(true);
            if (sanitizeEnvironment || activeSandbox != null) {
                removeSensitiveCommandEnvironment(pb.environment());
            }
            if (activeSandbox != null) {
                activeSandbox.configureEnvironment(pb.environment());
            }
            if (observation != null) observation.arguments = List.copyOf(pb.command());
            process = pb.start();
            if (observation != null) observation.processId = process.pid();
            observeCommand(observation, CommandExecutionObserver.Phase.STARTED,
                    CommandExecutionObserver.Outcome.NONE, null);

            Process runningProcess = process;
            Future<String> outputFuture = outputReaderExecutor.submit(() -> readProcessOutput(runningProcess));

            boolean finished = waitForCommand(process);
            if (!finished) {
                boolean cancelled = CancellationContext.isCancelled();
                process.destroyForcibly();
                process.waitFor(2, TimeUnit.SECONDS);
                outputFuture.cancel(true);
                ToolOutput result = ToolOutput.unknown(
                        cancelled ? "命令启动后被取消，副作用待核实。"
                                : "命令执行超时（" + timeoutSeconds + "秒），已请求强制终止");
                if (observation != null && !process.isAlive()) observation.exitCode = process.exitValue();
                observeCommand(observation, CommandExecutionObserver.Phase.FINISHED,
                        cancelled ? CommandExecutionObserver.Outcome.INTERRUPTED
                                : CommandExecutionObserver.Outcome.TIMED_OUT, result);
                return result;
            }

            String output = getCommandOutput(outputFuture);
            int exitCode = process.exitValue();
            String result = String.format("命令执行完成 (exit code: %d)\n%s", exitCode, output);
            ToolOutput toolOutput = exitCode == 0 ? ToolOutput.text(result) : ToolOutput.failure(result);
            if (observation != null) observation.exitCode = exitCode;
            observeCommand(observation, CommandExecutionObserver.Phase.FINISHED,
                    CommandExecutionObserver.Outcome.EXITED, toolOutput);
            return toolOutput;
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            if (process != null) {
                process.destroyForcibly();
            }
            ToolOutput result = process == null ? ToolOutput.skipped("命令启动前被取消。")
                    : ToolOutput.unknown("命令启动后被取消，副作用待核实。");
            observeCommand(observation, CommandExecutionObserver.Phase.FINISHED,
                    CommandExecutionObserver.Outcome.INTERRUPTED, result);
            return result;
        } catch (Exception e) {
            if (process != null) {
                process.destroyForcibly();
            }
            ToolOutput result = process == null ? ToolOutput.failure("执行命令失败: " + e.getMessage())
                    : ToolOutput.unknown("命令已启动，但未能取得完整结果: " + e.getMessage());
            observeCommand(observation, CommandExecutionObserver.Phase.FINISHED,
                    CommandExecutionObserver.Outcome.FAILED, result);
            return result;
        } finally {
            outputReaderExecutor.shutdownNow();
        }
    }

    private boolean waitForCommand(Process process) throws InterruptedException {
        long started = System.nanoTime();
        long budget = TimeUnit.SECONDS.toNanos(timeoutSeconds);
        long poll = TimeUnit.MILLISECONDS.toNanos(100);
        while (!CancellationContext.isCancelled()) {
            long remaining = budget - (System.nanoTime() - started);
            if (remaining <= 0) {
                break;
            }
            if (process.waitFor(Math.min(remaining, poll), TimeUnit.NANOSECONDS)) {
                return true;
            }
        }
        return !process.isAlive();
    }

    private void observeCommand(CommandObservation observation, CommandExecutionObserver.Phase phase,
                                CommandExecutionObserver.Outcome outcome, ToolOutput output) {
        if (observation == null) return;
        try {
            String hash = output == null ? "" : java.util.HexFormat.of().formatHex(
                    java.security.MessageDigest.getInstance("SHA-256").digest(output.text().getBytes(StandardCharsets.UTF_8)));
            observation.observer.onEvent(new CommandExecutionObserver.Event(observation.id, phase,
                    observation.command, observation.workingDirectory, observation.arguments,
                    observation.processId, System.currentTimeMillis(), observation.exitCode, outcome,
                    hash, output == null ? 0 : output.text().length()));
        } catch (Throwable failure) {
            if (failure instanceof VirtualMachineError fatal) throw fatal;
            if (failure instanceof ThreadDeath stopped) throw stopped;
            observationFailures.incrementAndGet();
        }
    }

    private static final class CommandObservation {
        final long id;
        final CommandExecutionObserver observer;
        final String command, workingDirectory;
        List<String> arguments = List.of();
        long processId;
        Integer exitCode;
        CommandObservation(long id, CommandExecutionObserver observer, String command, String workingDirectory) {
            this.id = id; this.observer = observer; this.command = command; this.workingDirectory = workingDirectory;
        }
    }

    static void removeSensitiveCommandEnvironment(Map<String, String> environment) {
        if (environment == null || environment.isEmpty()) {
            return;
        }
        environment.keySet().removeIf(ShellCommandRunner::isSensitiveEnvironmentName);
    }

    static boolean isSensitiveEnvironmentName(String name) {
        if (name == null || name.isBlank()) {
            return false;
        }
        String normalized = name.trim().toUpperCase(Locale.ROOT);
        return normalized.endsWith("_API_KEY")
                || normalized.endsWith("_AUTH_TOKEN")
                || normalized.endsWith("_ACCESS_TOKEN")
                || normalized.endsWith("_REFRESH_TOKEN")
                || normalized.endsWith("_SECRET")
                || normalized.endsWith("_PASSWORD")
                || normalized.contains("PRIVATE_KEY")
                || normalized.contains("SECRET_ACCESS_KEY")
                || normalized.contains("CLIENT_SECRET")
                || normalized.equals("ANTHROPIC_AUTH_TOKEN")
                || normalized.equals("AUTHORIZATION");
    }

    private String readProcessOutput(Process process) throws Exception {
        ToolResultOffloader offloader = this.offloader.get();
        boolean offload = offloader.isEnabled();
        int captureLimit = offload ? MAX_CAPTURE_CHARS : MAX_OUTPUT_CHARS;
        StringBuilder output = new StringBuilder();
        boolean overflow = false;
        try (BufferedReader reader = new BufferedReader(new InputStreamReader(process.getInputStream()))) {
            String line;
            while ((line = reader.readLine()) != null) {
                if (output.length() < captureLimit) {
                    int remaining = captureLimit - output.length();
                    if (line.length() > remaining) {
                        output.append(line, 0, remaining);
                        overflow = true;
                    } else {
                        output.append(line);
                    }
                    output.append("\n");
                } else {
                    overflow = true;
                }
            }
        }
        if (output.length() <= MAX_OUTPUT_CHARS) {
            return output.toString();
        }
        if (offload) {
            String full = overflow
                    ? output + "...(超过 " + MAX_CAPTURE_CHARS + " 字符的部分未保存)\n"
                    : output.toString();
            return offloader.offload("execute_command", full, MAX_OUTPUT_CHARS);
        }
        return output.substring(0, MAX_OUTPUT_CHARS) + "\n...(输出已截断)";
    }

    private String getCommandOutput(Future<String> outputFuture) throws Exception {
        try {
            return outputFuture.get(2, TimeUnit.SECONDS);
        } catch (TimeoutException e) {
            outputFuture.cancel(true);
            return "(命令已结束，但输出读取超时)";
        }
    }
}
