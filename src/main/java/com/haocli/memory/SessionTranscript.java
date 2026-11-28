package com.haocli.memory;

import com.haocli.history.ConversationLedger;
import com.haocli.llm.LlmClient;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.regex.Pattern;

/**
 * 一次已结束会话的精简记录，供经验提炼（第一阶段）使用。
 *
 * <p>来源是 {@link ConversationLedger} 的原始 JSONL，不是被压缩改写过的对话视图，所以压缩、
 * 清理都不会让经验丢失。系统提示词、Skill 注入、运行时提醒和压缩摘要不进记录（它们是派生内容，
 * 不是会话里发生的事）；工具结果只保留头尾；含凭证或个人信息的句子替换掉，不会发给提炼模型。</p>
 *
 * <p>每行有稳定行号，提炼结果用行号引用证据，证据可以回溯到具体会话和行。</p>
 */
public final class SessionTranscript {
    /** 一行记录。role 是 user / assistant / call（模型发起的工具调用）/ tool（工具结果）。 */
    public record Line(int index, String role, String tool, String text, Integer callIndex, boolean external) {
        boolean fromUser() {
            return "user".equals(role);
        }

        boolean fromTool() {
            return "tool".equals(role);
        }
    }

    record Excerpt(String text, List<Line> lines) { }

    private record ToolCallSource(String name, boolean external, int index) { }
    private record ToolCallKey(String mode, String actor, String id) { }

    static final String SUMMARY_PREFIX = "[已压缩的历史对话摘要]";
    static final String REDACTED = "[已省略敏感内容]";
    static final String EXTERNAL = "[已省略外部来源或无法确认来源的工具内容]";
    private static final int MAX_USER_CHARS = 600;
    private static final int MAX_ASSISTANT_CHARS = 400;
    private static final int MAX_CALL_ARGS_CHARS = 200;
    private static final int TOOL_HEAD_CHARS = 220;
    private static final int TOOL_TAIL_CHARS = 160;
    /**
     * 凭证和个人信息的“值”的形状。会话里经常正常讨论 token、密钥配置，所以按值的形状判断，
     * 不按单词判断；命中的句子整体替换。
     */
    static final Pattern CREDENTIAL = Pattern.compile(
            "(?i)\\bsk-[a-z0-9_-]{8,}|\\bghp_[a-z0-9]{20,}|xox[bp]-[a-z0-9-]{10,}|AKIA[0-9A-Z]{16}"
                    + "|bearer\\s+[a-z0-9._-]{12,}|-----BEGIN [A-Z ]*PRIVATE KEY"
                    + "|(api[_-]?key|secret|password|passwd|access[_-]?token|auth[_-]?token)\\s*[:=]\\s*\\S{6,}"
                    + "|(密码|密钥|口令|验证码)\\s*[:：是为]\\s*\\S{4,}"
                    + "|[\\w.+-]+@[\\w-]+\\.[a-z]{2,}|(?<!\\d)1[3-9]\\d{9}(?!\\d)|(?<!\\d)\\d{17}[\\dx](?!\\d)");

    private final String sessionId;
    private final String projectPath;
    private final List<Line> lines;

    SessionTranscript(String sessionId, String projectPath, List<Line> lines) {
        this.sessionId = sessionId;
        this.projectPath = projectPath;
        this.lines = List.copyOf(lines);
    }

    public static SessionTranscript fromLedger(Path file) throws IOException {
        String name = file.getFileName().toString();
        String sessionId = name.endsWith(".jsonl") ? name.substring(0, name.length() - 6) : name;
        return fromEntries(sessionId, ConversationLedger.readEntriesSkippingBrokenLines(file));
    }

    static SessionTranscript fromEntries(String sessionId, List<ConversationLedger.Entry> entries) {
        String project = null;
        Map<ToolCallKey, ToolCallSource> toolCalls = new HashMap<>();
        List<Line> lines = new ArrayList<>();
        for (ConversationLedger.Entry entry : entries) {
            if (ConversationLedger.SESSION_START_EVENT.equals(entry.event()) && entry.metadata() != null
                    && entry.metadata().get("projectPath") != null) {
                project = String.valueOf(entry.metadata().get("projectPath"));
            }
            LlmClient.Message message = entry.message();
            if (message == null || message.role() == null) {
                continue;
            }
            switch (message.role()) {
                case "user" -> {
                    String text = message.content();
                    if (text == null || text.isBlank() || InternalUserMessages.isInternal(message)
                            || text.startsWith(SUMMARY_PREFIX)) {
                        continue;
                    }
                    boolean submittedByUser = "user_input".equals(entry.source())
                            || "runtime_steer_included".equals(entry.source());
                    if (submittedByUser) {
                        add(lines, "user", null, clip(text, MAX_USER_CHARS), null, false);
                    } else {
                        add(lines, "context", null, "[已省略 Agent 生成的上下文]", null, false);
                    }
                }
                case "assistant" -> {
                    if (message.content() != null && !message.content().isBlank()) {
                        add(lines, "assistant", null, clip(message.content(), MAX_ASSISTANT_CHARS), null, false);
                    }
                    if (message.toolCalls() != null) {
                        for (LlmClient.ToolCall call : message.toolCalls()) {
                            if (call == null || call.function() == null) {
                                continue;
                            }
                            String tool = call.function().name();
                            String arguments = call.function().arguments();
                            boolean external = tool == null || tool.isBlank()
                                    || ExternalContextTracker.isExternalContentTool(tool)
                                    || ExternalContextTracker.isRecordedWebCommand(tool, arguments);
                            ToolCallKey key = new ToolCallKey(entry.mode(), entry.actor(), call.id());
                            int callIndex = lines.size() + 1;
                            if (call.id() != null) {
                                toolCalls.put(key, new ToolCallSource(tool, external, callIndex));
                            }
                            String text = external ? EXTERNAL : tool + " " + clip(arguments, MAX_CALL_ARGS_CHARS);
                            add(lines, "call", tool, text, callIndex, external);
                        }
                    }
                }
                case "tool" -> {
                    String callId = message.toolCallId();
                    ToolCallSource source = toolCalls.get(new ToolCallKey(entry.mode(), entry.actor(), callId));
                    boolean external = source == null || source.external();
                    add(lines, "tool", source == null ? "unknown" : source.name(),
                            external ? EXTERNAL : headAndTail(message.content()),
                            source == null ? null : source.index(), external);
                }
                default -> {
                    // system 提示词每次启动都一样，不是会话里发生的事
                }
            }
        }
        return new SessionTranscript(sessionId, project, lines);
    }

    public String sessionId() {
        return sessionId;
    }

    public Optional<String> projectPath() {
        return Optional.ofNullable(projectPath);
    }

    public List<Line> lines() {
        return lines;
    }

    public Optional<Line> line(int index) {
        return index >= 1 && index <= lines.size() ? Optional.of(lines.get(index - 1)) : Optional.empty();
    }

    public boolean hasUserTurn() {
        return lines.stream().anyMatch(Line::fromUser);
    }

    /**
     * 渲染成带行号的文本。超过 {@code maxChars} 时保留开头（任务和要求）和结尾（结果和结论），
     * 中间用一行说明代替；行号不变，证据引用始终有效。
     */
    public String render(int maxChars) {
        return excerpt(maxChars).text();
    }

    Excerpt excerpt(int maxChars) {
        List<String> rendered = lines.stream().map(SessionTranscript::format).toList();
        int total = rendered.stream().mapToInt(s -> s.length() + 1).sum();
        if (total <= maxChars) {
            return new Excerpt(String.join("\n", rendered), lines);
        }
        int lineBudget = Math.max(0, maxChars - 30);
        int headBudget = (int) (lineBudget * 0.4);
        int tailBudget = lineBudget - headBudget;
        int head = 0;
        int used = 0;
        while (head < rendered.size() && used + rendered.get(head).length() + 1 <= headBudget) {
            used += rendered.get(head++).length() + 1;
        }
        int tail = rendered.size();
        used = 0;
        while (tail > head && used + rendered.get(tail - 1).length() + 1 <= tailBudget) {
            used += rendered.get(--tail).length() + 1;
        }
        List<String> kept = new ArrayList<>(rendered.subList(0, head));
        kept.add("…（中间省略 " + (tail - head) + " 行）…");
        kept.addAll(rendered.subList(tail, rendered.size()));
        List<Line> visible = new ArrayList<>(lines.subList(0, head));
        visible.addAll(lines.subList(tail, lines.size()));
        return new Excerpt(String.join("\n", kept), List.copyOf(visible));
    }

    private static String format(Line line) {
        String who = switch (line.role()) {
            case "user" -> "用户";
            case "assistant" -> "助手";
            case "call" -> "调用";
            case "context" -> "运行时";
            default -> "结果(" + line.tool() + ")";
        };
        return "[" + line.index() + "] " + who + ": " + line.text();
    }

    private static void add(List<Line> lines, String role, String tool, String text, Integer callIndex,
                            boolean external) {
        lines.add(new Line(lines.size() + 1, role, tool, text, callIndex, external));
    }

    /** 含凭证或个人信息的句子整体替换，其余保留。 */
    static String redact(String text) {
        if (text == null || text.isEmpty()) {
            return "";
        }
        StringBuilder safe = new StringBuilder();
        for (String sentence : text.split("(?<=[。；;\\n])", -1)) {
            safe.append(CREDENTIAL.matcher(sentence).find() ? REDACTED : sentence);
        }
        return safe.toString();
    }

    private static String headAndTail(String text) {
        String flat = flatten(text);
        if (flat.length() <= TOOL_HEAD_CHARS + TOOL_TAIL_CHARS + 10) {
            return flat;
        }
        return flat.substring(0, TOOL_HEAD_CHARS) + " … " + flat.substring(flat.length() - TOOL_TAIL_CHARS);
    }

    private static String clip(String text, int max) {
        String flat = flatten(text);
        return flat.length() <= max ? flat : flat.substring(0, max) + "…";
    }

    private static String flatten(String text) {
        return text == null ? "" : redact(text).replaceAll("\\s+", " ").trim();
    }
}
