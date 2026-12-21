package com.haocli.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * 可恢复的工具输出卸载。
 *
 * <p>超过阈值的工具结果完整写入项目内 {@code .haocli/tool-outputs/<session>/} 下的会话文件，
 * 上下文里只保留大小、文件路径和首尾预览。模型需要细节时用 {@code read_file offset/limit}
 * 按段读回——信息没有丢，只是换了个地方放。放在项目根内是因为 {@code read_file} 受
 * PathGuard 限制只能读项目根之内的文件。</p>
 */
public final class ToolResultOffloader {
    private static final Logger log = LoggerFactory.getLogger(ToolResultOffloader.class);
    private static final ObjectMapper MAPPER = new ObjectMapper();

    static final String ENABLED_PROPERTY = "haocli.tool.offload.enabled";
    static final String ENABLED_ENV = "HAOCLI_TOOL_OFFLOAD_ENABLED";
    static final String THRESHOLD_PROPERTY = "haocli.tool.offload.threshold.chars";
    static final String THRESHOLD_ENV = "HAOCLI_TOOL_OFFLOAD_THRESHOLD_CHARS";
    static final int DEFAULT_THRESHOLD_CHARS = 32_000;
    static final int MIN_THRESHOLD_CHARS = 2_000;
    /**
     * 同一批工具结果合计的估算 Token 上限，超过时从最大的结果起逐个落盘，尽量让合计回到上限以内
     * （可落盘的都处理完仍超限就停）。
     * 默认 0 表示关闭（行为和以前一样）。单条阈值按字符算，中文 30K 字符约合 2 万 Token，
     * 小窗口下一批几条就能超过预算；按 Token 算才不会把字符和 Token 混比。
     */
    static final String BATCH_MAX_TOKENS_PROPERTY = "haocli.tool.offload.batch.max.tokens";
    static final String BATCH_MAX_TOKENS_ENV = "HAOCLI_TOOL_OFFLOAD_BATCH_MAX_TOKENS";
    static final String OUTPUT_DIR = ".haocli/tool-outputs";
    /** 落盘摘要的第一行；评测按它统计第 1 层落盘次数。 */
    public static final String OFFLOAD_MARKER = "[工具输出过大，完整内容已卸载到会话文件]";

    private static final int HEAD_PREVIEW_CHARS = 2_000;
    private static final int TAIL_PREVIEW_CHARS = 800;
    private static final int SUGGESTED_READ_LINES = 200;

    private final boolean enabled;
    private final int thresholdChars;
    private final int batchMaxTokens;
    private final String sessionId;
    private final AtomicInteger sequence = new AtomicInteger();
    private volatile Path projectRoot;

    public ToolResultOffloader(Path projectRoot, boolean enabled, int thresholdChars) {
        this(projectRoot, enabled, thresholdChars, 0);
    }

    public ToolResultOffloader(Path projectRoot, boolean enabled, int thresholdChars, int batchMaxTokens) {
        this.projectRoot = projectRoot.toAbsolutePath().normalize();
        this.enabled = enabled;
        this.thresholdChars = Math.max(MIN_THRESHOLD_CHARS, thresholdChars);
        this.batchMaxTokens = Math.max(0, batchMaxTokens);
        this.sessionId = "session-" + LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
                + "-" + UUID.randomUUID().toString().substring(0, 6);
    }

    public static ToolResultOffloader fromConfiguration(Path projectRoot) {
        return new ToolResultOffloader(projectRoot, configuredEnabled(), configuredThreshold(),
                configuredInt(BATCH_MAX_TOKENS_PROPERTY, BATCH_MAX_TOKENS_ENV, 0));
    }

    public boolean isEnabled() {
        return enabled;
    }

    public int thresholdChars() {
        return thresholdChars;
    }

    /** 同一批结果合计的估算 Token 上限；0 表示不限制。 */
    public int batchMaxTokens() {
        return batchMaxTokens;
    }

    /**
     * 按整批合计控制上下文里的结果大小：合计超过 {@link #batchMaxTokens()} 时，从估算 Token 最大的结果起
     * 逐个落盘（同样大时先落靠前的），直到合计回到上限以内或没有可落盘的结果（所以不保证一定回到上限以内）。
     * 落盘后摘要不比原文小的那条保持原样，继续处理下一条。结果的数量和顺序不变，
     * 只替换被落盘那几条的正文；已经落过盘的、读回落盘文件的、不到 {@link #MIN_THRESHOLD_CHARS} 字符的不动。
     *
     * @return 和输入等长的新正文列表；没有变化时返回同一个列表
     */
    public java.util.List<String> offloadBatchIfOversized(java.util.List<String> toolNames,
                                                          java.util.List<String> argumentsJson,
                                                          java.util.List<String> contents) {
        if (!enabled || batchMaxTokens <= 0 || contents == null || contents.isEmpty()) {
            return contents;
        }
        java.util.List<String> out = new java.util.ArrayList<>(contents);
        int[] tokens = new int[out.size()];
        long total = 0;
        for (int i = 0; i < out.size(); i++) {
            tokens[i] = com.haocli.memory.MemoryEntry.estimateTokens(out.get(i));
            total += tokens[i];
        }
        boolean changed = false;
        boolean[] skipped = new boolean[out.size()];
        while (total > batchMaxTokens) {
            int pick = -1;
            for (int i = 0; i < out.size(); i++) {
                String content = out.get(i);
                if (skipped[i] || content == null || content.length() <= MIN_THRESHOLD_CHARS
                        || content.startsWith(OFFLOAD_MARKER)
                        || readsOffloadedOutput(toolNames.get(i), argumentsJson.get(i))) {
                    continue;
                }
                if (pick < 0 || tokens[i] > tokens[pick]) pick = i;
            }
            if (pick < 0) break;
            // 先按同样格式估算摘要大小，不变小就不写盘（原文只比预览长一点时会这样），这一条保持原样，继续看下一条
            if (com.haocli.memory.MemoryEntry.estimateTokens(projectedSummary(toolNames.get(pick), out.get(pick)))
                    >= tokens[pick]) {
                skipped[pick] = true;
                continue;
            }
            Written written = writeAndSummarize(toolNames.get(pick), out.get(pick));
            String replaced = written == null ? null : written.summary();
            int replacedTokens = replaced == null ? Integer.MAX_VALUE
                    : com.haocli.memory.MemoryEntry.estimateTokens(replaced);
            if (replacedTokens >= tokens[pick]) {
                // 预估和实际可能差一点（并行落盘时文件编号会多一位）：实际没变小就删掉刚写的文件，保持原文
                if (written != null) {
                    try {
                        Files.deleteIfExists(written.file());
                    } catch (IOException e) {
                        log.warn("删除未使用的落盘文件失败: {}", written.file());
                    }
                }
                skipped[pick] = true;
                continue;
            }
            total -= tokens[pick] - replacedTokens;
            tokens[pick] = replacedTokens;
            out.set(pick, replaced);
            changed = true;
        }
        return changed ? out : contents;
    }

    public void setProjectRoot(Path projectRoot) {
        this.projectRoot = projectRoot.toAbsolutePath().normalize();
    }

    /** 当前会话的卸载目录（相对项目根），用于提示词和测试。 */
    public String sessionDirectory() {
        return OUTPUT_DIR + "/" + sessionId;
    }

    /**
     * 结果超过阈值时写入会话文件并返回摘要；否则原样返回。
     *
     * @param argumentsJson 用于识别 read_file 的显式分段读取，避免“卸载 → 读回 → 再卸载”的循环
     */
    public String offloadIfOversized(String toolName, String argumentsJson, String content) {
        if (!enabled || content == null || content.length() <= thresholdChars || isExempt(toolName, argumentsJson)) {
            return content;
        }
        return offload(toolName, content, 0);
    }

    /**
     * 无条件卸载，供自带截断预算的工具（如 execute_command）在截断时保留完整输出。
     *
     * @param inlineHeadChars 摘要中保留的开头字符数；0 表示使用默认预览长度
     */
    public String offload(String toolName, String content, int inlineHeadChars) {
        try {
            Path file = write(toolName, content);
            return summary(toolName, content, file, inlineHeadChars > 0 ? inlineHeadChars : HEAD_PREVIEW_CHARS);
        } catch (IOException | RuntimeException e) {
            log.warn("工具输出卸载失败，回退为截断: tool={}, error={}", toolName, e.getMessage());
            return content.substring(0, safeEnd(content, Math.min(content.length(), thresholdChars)))
                    + "\n...(输出过大且写入会话文件失败，已截断，原始 " + content.length() + " 字符)";
        }
    }

    private record Written(String summary, Path file) {
    }

    /** 整批处理用：写盘并返回摘要和文件；写盘失败返回 null（这一条保持原文，不截断）。 */
    private Written writeAndSummarize(String toolName, String content) {
        try {
            Path file = write(toolName, content);
            return new Written(summary(toolName, content, file, HEAD_PREVIEW_CHARS), file);
        } catch (IOException | RuntimeException e) {
            log.warn("整批落盘写文件失败，保持原文: tool={}, error={}", toolName, e.getMessage());
            return null;
        }
    }

    private boolean isExempt(String toolName, String argumentsJson) {
        if (!"read_file".equals(toolName)) {
            return false;
        }
        JsonNode args = parseArgs(argumentsJson);
        if (args.hasNonNull("offset") || args.hasNonNull("limit")) {
            return true;
        }
        return readsOffloadedOutput(toolName, argumentsJson);
    }

    /** 读回已落盘的输出：再落一次会形成“读回 → 落盘 → 再读回”的循环。 */
    private boolean readsOffloadedOutput(String toolName, String argumentsJson) {
        if (!"read_file".equals(toolName)) {
            return false;
        }
        String raw = parseArgs(argumentsJson).path("path").asText("").replace('\\', '/');
        if (raw.isBlank()) {
            return false;
        }
        try {
            // 相对路径、./ 开头和项目内绝对路径都按解析后的位置判断
            Path resolved = projectRoot.resolve(raw).normalize();
            return resolved.startsWith(projectRoot.resolve(OUTPUT_DIR));
        } catch (java.nio.file.InvalidPathException e) {
            return false;
        }
    }

    private Path write(String toolName, String content) throws IOException {
        Path outputRoot = projectRoot.resolve(OUTPUT_DIR);
        Path sessionDir = outputRoot.resolve(sessionId);
        Files.createDirectories(sessionDir);
        Path gitignore = outputRoot.resolve(".gitignore");
        if (!Files.exists(gitignore)) {
            // 卸载文件可能包含网页正文、命令输出等敏感内容，默认不进版本库。
            Files.writeString(gitignore, "*\n", StandardCharsets.UTF_8);
        }
        String fileName = String.format("%03d-%s.txt", sequence.incrementAndGet(), sanitize(toolName));
        Path file = sessionDir.resolve(fileName);
        Files.writeString(file, content, StandardCharsets.UTF_8);
        return file;
    }

    /** 落盘后摘要的样子（文件名用占位编号），只用来估算大小，不写盘。 */
    private String projectedSummary(String toolName, String content) {
        Path placeholder = projectRoot.resolve(OUTPUT_DIR).resolve(sessionId)
                .resolve(String.format("%03d-%s.txt", sequence.get() + 1, sanitize(toolName)));
        return summary(toolName, content, placeholder, HEAD_PREVIEW_CHARS);
    }

    private String summary(String toolName, String content, Path file, int headChars) {
        String relative = projectRoot.relativize(file).toString().replace('\\', '/');
        long lines = content.lines().count();
        StringBuilder sb = new StringBuilder();
        sb.append(OFFLOAD_MARKER).append("\n")
                .append("tool: ").append(toolName).append("\n")
                .append("原始大小: ").append(content.length()).append(" 字符 / ").append(lines).append(" 行\n")
                .append("文件: ").append(relative).append("\n")
                .append("读回: read_file {\"path\":\"").append(relative)
                .append("\",\"offset\":1,\"limit\":").append(SUGGESTED_READ_LINES).append("}，按需调整 offset 分段读取\n")
                .append("--- 开头预览 ---\n")
                .append(head(content, headChars));
        if (content.length() > headChars + TAIL_PREVIEW_CHARS) {
            sb.append("\n--- 结尾预览 ---\n").append(tail(content, TAIL_PREVIEW_CHARS));
        }
        return sb.toString();
    }

    private static String head(String content, int chars) {
        if (content.length() <= chars) {
            return content;
        }
        String cut = content.substring(0, safeEnd(content, chars));
        int newline = cut.lastIndexOf('\n');
        return newline > chars / 2 ? cut.substring(0, newline) : cut;
    }

    private static String tail(String content, int chars) {
        int start = content.length() - chars;
        if (start > 0 && Character.isLowSurrogate(content.charAt(start))
                && Character.isHighSurrogate(content.charAt(start - 1))) {
            start++;
        }
        String cut = content.substring(start);
        int newline = cut.indexOf('\n');
        return newline >= 0 && newline < chars / 2 ? cut.substring(newline + 1) : cut;
    }

    /** 截断位置落在代理对（表情符号等）中间时往前退一位，预览里不留半个字符。 */
    private static int safeEnd(String content, int end) {
        if (end > 0 && end < content.length() && Character.isHighSurrogate(content.charAt(end - 1))
                && Character.isLowSurrogate(content.charAt(end))) {
            return end - 1;
        }
        return end;
    }

    private static String sanitize(String toolName) {
        String name = toolName == null || toolName.isBlank() ? "tool" : toolName;
        String safe = name.replaceAll("[^A-Za-z0-9_.-]", "_");
        return safe.length() > 60 ? safe.substring(0, 60) : safe;
    }

    private static JsonNode parseArgs(String argumentsJson) {
        if (argumentsJson == null || argumentsJson.isBlank()) {
            return MAPPER.createObjectNode();
        }
        try {
            return MAPPER.readTree(argumentsJson);
        } catch (IOException e) {
            return MAPPER.createObjectNode();
        }
    }

    private static boolean configuredEnabled() {
        String raw = configValue(ENABLED_PROPERTY, ENABLED_ENV);
        if (raw == null) {
            return true;
        }
        String value = raw.trim().toLowerCase(java.util.Locale.ROOT);
        return !("false".equals(value) || "0".equals(value) || "no".equals(value) || "off".equals(value));
    }

    private static int configuredThreshold() {
        return configuredInt(THRESHOLD_PROPERTY, THRESHOLD_ENV, DEFAULT_THRESHOLD_CHARS);
    }

    private static int configuredInt(String property, String env, int fallback) {
        String raw = configValue(property, env);
        if (raw == null) {
            return fallback;
        }
        try {
            return Integer.parseInt(raw.trim());
        } catch (NumberFormatException e) {
            return fallback;
        }
    }

    /** 系统属性 → 进程环境变量 → .env 文件（和 .env.example 的写法一致）。 */
    private static String configValue(String property, String env) {
        String raw = System.getProperty(property);
        if (raw == null || raw.isBlank()) {
            raw = System.getenv(env);
        }
        if (raw == null || raw.isBlank()) {
            raw = com.haocli.config.DotEnv.lookupNonBlank(env);
        }
        return raw == null || raw.isBlank() ? null : raw;
    }
}
