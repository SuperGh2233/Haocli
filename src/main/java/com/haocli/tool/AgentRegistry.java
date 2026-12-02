package com.haocli.tool;

import com.haocli.llm.LlmClient;
import com.haocli.runtime.CancellationToken;

import java.time.Instant;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.Deque;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Consumer;

/**
 * 一个会话里所有子 Agent 的登记表（内存，会话结束即丢；每条消息本身已经写进会话记录，审计看那里）。
 *
 * <p>状态只能按 {@code PENDING → RUNNING → COMPLETED / FAILED / KILLED}（或 {@code PENDING → KILLED}）迁移，
 * 终态不再变化；非法迁移抛 {@link IllegalStateException}。所有读写在同一把锁里。</p>
 *
 * <p>后台子 Agent 完成后把通知放进这里的队列，由父 Agent 的 {@code AgentNotificationHook}
 * 在下一次模型请求之前取走（取出即清空，同一条通知不会被消费两次）。</p>
 */
public final class AgentRegistry {
    public enum Status {
        PENDING, RUNNING, COMPLETED, FAILED, KILLED;

        public boolean terminal() {
            return this == COMPLETED || this == FAILED || this == KILLED;
        }
    }

    /** 某一时刻的只读快照。{@code note} 是附加说明，比如"达到上限前停止"。 */
    public record Snapshot(String id, String parentId, int depth, String type, String label, String prompt,
                           Status status, boolean background, String result, String note,
                           Instant createdAt, Instant startedAt, Instant finishedAt,
                           int modelRequests, int toolCalls, long inputTokens, long outputTokens,
                           int resumeCount, int unreadMessages) {
        public long durationMillis() {
            if (startedAt == null) return 0;
            Instant end = finishedAt == null ? Instant.now() : finishedAt;
            return Math.max(0, end.toEpochMilli() - startedAt.toEpochMilli());
        }
    }

    public enum StopOutcome { STOPPED, QUEUED_STOPPED, NOT_FOUND, NOT_BACKGROUND, ALREADY_FINISHED }

    public record StopResult(StopOutcome outcome, String message) {
    }

    public enum SendOutcome { QUEUED, NOT_FOUND, NOT_BACKGROUND, FINISHED, FULL, TOO_LONG }

    public record SendResult(SendOutcome outcome, String message) {
    }

    /** {@link #beginResume} 的结果：成功时有句柄、历史和积压的消息，失败时只有 {@code error}。 */
    public record ResumeStart(Handle handle, List<LlmClient.Message> transcript, List<String> pendingMessages,
                              String error) {
        static ResumeStart failure(String error) {
            return new ResumeStart(null, List.of(), List.of(), error);
        }
    }

    static final int MAX_ENTRIES = 50;
    static final int MAX_NOTIFICATIONS = 50;
    static final int MAX_QUEUED_BACKGROUND = 10;
    static final int MAX_INBOX = 20;
    static final int MAX_MESSAGE_CHARS = 4_000;
    /** 最多同时保留几份可恢复的对话历史（每份可能很大），超出的丢最老的。 */
    static final int MAX_TRANSCRIPTS = 10;
    static final String TRANSCRIPT_MAX_PROPERTY = "haocli.subagent.transcript.max";
    static final int DEFAULT_TRANSCRIPT_MAX_MESSAGES = 300;
    static final int NOTIFICATION_RESULT_CHARS = 6_000;

    private static final class Entry {
        final String id;
        final String parentId;
        final int depth;
        final String type;
        final String label;
        final String prompt;
        final boolean background;
        final CancellationToken token;
        final Instant createdAt = Instant.now();
        Status status = Status.PENDING;
        boolean killRequested;
        boolean notifyOnFinish;
        /** 被父 Agent 同步恢复过：结果已经作为 send_message 的工具结果交回，不再发通知。 */
        boolean quiet;
        int resumeCount;
        final Deque<String> inbox = new ArrayDeque<>();
        List<LlmClient.Message> transcript;
        long transcriptSeq;
        String result;
        String note;
        Instant startedAt;
        Instant finishedAt;
        int modelRequests;
        int toolCalls;
        long inputTokens;
        long outputTokens;

        Entry(String id, String parentId, int depth, String type, String label, String prompt,
              boolean background, CancellationToken token) {
            this.id = id;
            this.parentId = parentId;
            this.depth = depth;
            this.type = type;
            this.label = label;
            this.prompt = prompt;
            this.background = background;
            this.token = token;
        }

        Snapshot snapshot() {
            return new Snapshot(id, parentId, depth, type, label, prompt, status, background, result, note,
                    createdAt, startedAt, finishedAt, modelRequests, toolCalls, inputTokens, outputTokens,
                    resumeCount, inbox.size());
        }
    }

    /** 子 Agent 自己持有的句柄：开始、结束、查询是否被要求停止。 */
    public final class Handle {
        private final Entry entry;

        private Handle(Entry entry) {
            this.entry = entry;
        }

        public String id() {
            return entry.id;
        }

        /** 排队中的后台任务可能在开始前已被停止：返回 false 时调用方不要再运行。 */
        public boolean markRunning() {
            synchronized (AgentRegistry.this) {
                if (entry.status != Status.PENDING) {
                    return false;
                }
                entry.status = Status.RUNNING;
                entry.startedAt = Instant.now();
                return true;
            }
        }

        public CancellationToken token() {
            return entry.token;
        }

        /** 取走发给这个子 Agent 的消息（取出即清空，同一条不会被读两次）。 */
        public List<String> drainMessages() {
            synchronized (AgentRegistry.this) {
                if (entry.inbox.isEmpty()) return List.of();
                List<String> out = new ArrayList<>(entry.inbox);
                entry.inbox.clear();
                return out;
            }
        }

        /**
         * 保存这次运行结束时的完整对话，供之后 {@code send_message} 恢复。超过
         * {@code haocli.subagent.transcript.max} 条就不保存（那样的对话恢复出来也放不进上下文）。
         */
        public void saveTranscript(List<LlmClient.Message> messages) {
            if (messages == null || messages.isEmpty() || messages.size() > transcriptMax()) return;
            synchronized (AgentRegistry.this) {
                entry.transcript = List.copyOf(messages);
                entry.transcriptSeq = ++transcriptCounter;
                trimTranscriptsLocked();
            }
        }

        public boolean killRequested() {
            synchronized (AgentRegistry.this) {
                return entry.killRequested;
            }
        }

        /**
         * 结束并记录用量。被要求停止过的一律记 {@code KILLED}（保留已有的部分结果）。
         * 后台任务在这里把通知放进队列（被模型自己用 stop_agent 停掉的除外）。
         */
        public void finish(Status requested, String result, String note,
                           int modelRequests, int toolCalls, long inputTokens, long outputTokens) {
            if (!requested.terminal()) {
                throw new IllegalArgumentException("finish needs a terminal status: " + requested);
            }
            synchronized (AgentRegistry.this) {
                if (entry.status.terminal()) {
                    throw new IllegalStateException(entry.id + " is already " + entry.status);
                }
                if (entry.status != Status.RUNNING) {
                    throw new IllegalStateException(entry.id + " cannot finish from " + entry.status);
                }
                entry.status = entry.killRequested ? Status.KILLED : requested;
                entry.result = result;
                entry.note = note;
                entry.finishedAt = Instant.now();
                entry.modelRequests = modelRequests;
                entry.toolCalls = toolCalls;
                entry.inputTokens = inputTokens;
                entry.outputTokens = outputTokens;
                if (entry.background && !entry.quiet && (!entry.killRequested || entry.notifyOnFinish)) {
                    enqueueNotificationLocked(entry.snapshot());
                }
                evictLocked();
            }
        }
    }

    private final Map<String, Entry> entries = new LinkedHashMap<>();
    private long transcriptCounter;
    private final Deque<String> notifications = new ArrayDeque<>();
    private volatile Consumer<String> noticeSink;
    private ThreadPoolExecutor background;

    public Handle register(String id, String parentId, int depth, String type, String label, String prompt,
                           boolean background, CancellationToken token) {
        synchronized (this) {
            if (entries.containsKey(id)) {
                throw new IllegalStateException("duplicate agent id " + id);
            }
            Entry entry = new Entry(id, parentId, depth, type, label, prompt, background,
                    token == null ? new CancellationToken() : token);
            entries.put(id, entry);
            evictLocked();
            return new Handle(entry);
        }
    }

    public synchronized List<Snapshot> snapshot() {
        List<Snapshot> out = new ArrayList<>(entries.size());
        for (Entry entry : entries.values()) out.add(entry.snapshot());
        return out;
    }

    public synchronized Snapshot get(String id) {
        Entry entry = entries.get(id);
        return entry == null ? null : entry.snapshot();
    }

    /** 还没结束的后台子 Agent 数（排队 + 运行中）。 */
    public synchronized int activeBackground() {
        int count = 0;
        for (Entry entry : entries.values()) {
            if (entry.background && !entry.status.terminal()) count++;
        }
        return count;
    }

    /**
     * 停止一个后台子 Agent。排队中的立即记为 KILLED；运行中的置位取消令牌，等它在下一个检查点退出。
     * {@code notify} 为 true 时（用户在 /agents 里停的）完成后也给父 Agent 发一条通知。
     */
    public StopResult stop(String id, boolean notify) {
        synchronized (this) {
            Entry entry = id == null ? null : entries.get(id.trim());
            if (entry == null) {
                return new StopResult(StopOutcome.NOT_FOUND, "没有这个子 Agent：" + id);
            }
            if (!entry.background) {
                return new StopResult(StopOutcome.NOT_BACKGROUND,
                        entry.id + " 是前台子 Agent，父 Agent 正在等它，不能单独停止。");
            }
            if (entry.status.terminal()) {
                return new StopResult(StopOutcome.ALREADY_FINISHED, entry.id + " 已经结束（" + entry.status + "）。");
            }
            entry.killRequested = true;
            entry.notifyOnFinish = notify;
            if (entry.status == Status.PENDING) {
                entry.status = Status.KILLED;
                entry.finishedAt = Instant.now();
                entry.note = "排队时被停止";
                if (notify) enqueueNotificationLocked(entry.snapshot());
                return new StopResult(StopOutcome.QUEUED_STOPPED, entry.id + " 还在排队，已取消。");
            }
            entry.token.cancel();
            return new StopResult(StopOutcome.STOPPED, entry.id + " 已请求停止，会在下一个检查点退出。");
        }
    }

    /** 停止所有还没结束的后台子 Agent，返回数量。 */
    public int stopAll(boolean notify) {
        List<String> ids = new ArrayList<>();
        synchronized (this) {
            for (Entry entry : entries.values()) {
                if (entry.background && !entry.status.terminal()) ids.add(entry.id);
            }
        }
        int count = 0;
        for (String id : ids) {
            StopOutcome outcome = stop(id, notify).outcome();
            if (outcome == StopOutcome.STOPPED || outcome == StopOutcome.QUEUED_STOPPED) count++;
        }
        return count;
    }

    // ---- 父到子的消息 ----

    /**
     * 给一个还没结束的子 Agent 发一条消息：入它的收件箱，它在下一次模型请求之前读到。
     * 已经结束的返回 {@code FINISHED}，由调用方决定是否恢复。
     */
    public SendResult sendMessage(String id, String message) {
        synchronized (this) {
            Entry entry = id == null ? null : entries.get(id.trim());
            if (entry == null) {
                return new SendResult(SendOutcome.NOT_FOUND, "没有这个子 Agent：" + id);
            }
            if (message == null || message.isBlank()) {
                return new SendResult(SendOutcome.TOO_LONG, "消息不能为空。");
            }
            if (message.length() > MAX_MESSAGE_CHARS) {
                return new SendResult(SendOutcome.TOO_LONG, "消息太长（超过 " + MAX_MESSAGE_CHARS + " 字符），请精简。");
            }
            if (entry.status.terminal()) {
                return new SendResult(SendOutcome.FINISHED, entry.id + " 已经结束（" + entry.status + "）。");
            }
            if (!entry.background) {
                return new SendResult(SendOutcome.NOT_BACKGROUND,
                        entry.id + " 是前台子 Agent，父 Agent 正在等它，没法在它运行时追加消息。");
            }
            if (entry.inbox.size() >= MAX_INBOX) {
                return new SendResult(SendOutcome.FULL, entry.id + " 的收件箱已满（" + MAX_INBOX + " 条），它还没来得及读。");
            }
            entry.inbox.addLast(message.strip());
            return new SendResult(SendOutcome.QUEUED, "已发给 " + entry.id + "，它会在下一次模型请求前读到。");
        }
    }

    /**
     * 恢复一个已结束（COMPLETED 或 FAILED）的子 Agent：状态回到 RUNNING，恢复次数加一，取走收件箱里积压的消息。
     * 这是唯一能离开终态的路径。被停止的（KILLED）、还在运行的、没保存对话的、恢复次数用完的都会拒绝。
     */
    public ResumeStart beginResume(String id, int maxResume) {
        synchronized (this) {
            Entry entry = id == null ? null : entries.get(id.trim());
            if (entry == null) {
                return ResumeStart.failure("没有这个子 Agent：" + id);
            }
            if (entry.status == Status.KILLED) {
                return ResumeStart.failure(entry.id + " 已被停止，不能恢复。需要的话重新派一个。");
            }
            if (!entry.status.terminal()) {
                return ResumeStart.failure(entry.id + " 还在运行（" + entry.status + "），不能恢复。");
            }
            if (entry.transcript == null) {
                return ResumeStart.failure(entry.id + " 的对话没有保存（太长或已被清理），不能恢复。需要的话重新派一个。");
            }
            if (entry.resumeCount >= maxResume) {
                return ResumeStart.failure(entry.id + " 已经恢复过 " + entry.resumeCount + " 次，达到上限。");
            }
            entry.status = Status.RUNNING;
            entry.finishedAt = null;
            entry.result = null;
            entry.note = null;
            entry.killRequested = false;
            entry.quiet = true;
            entry.resumeCount++;
            List<String> pending = new ArrayList<>(entry.inbox);
            entry.inbox.clear();
            return new ResumeStart(new Handle(entry), entry.transcript, pending, null);
        }
    }

    static int transcriptMax() {
        String raw = System.getProperty(TRANSCRIPT_MAX_PROPERTY);
        if (raw == null || raw.isBlank()) return DEFAULT_TRANSCRIPT_MAX_MESSAGES;
        try {
            int value = Integer.parseInt(raw.trim());
            return value > 0 ? value : DEFAULT_TRANSCRIPT_MAX_MESSAGES;
        } catch (NumberFormatException e) {
            return DEFAULT_TRANSCRIPT_MAX_MESSAGES;
        }
    }

    private void trimTranscriptsLocked() {
        List<Entry> kept = new ArrayList<>();
        for (Entry entry : entries.values()) {
            if (entry.transcript != null) kept.add(entry);
        }
        if (kept.size() <= MAX_TRANSCRIPTS) return;
        kept.sort(java.util.Comparator.comparingLong(e -> e.transcriptSeq));
        for (int i = 0; i < kept.size() - MAX_TRANSCRIPTS; i++) {
            kept.get(i).transcript = null;
        }
    }

    // ---- 后台线程池（会话级，守护线程） ----

    /** 提交一个后台任务；队列满了返回 false。池的大小用第一次提交时的 {@code size}。 */
    public synchronized boolean submitBackground(Runnable task, int size) {
        if (background == null) {
            int n = Math.max(1, size);
            background = new ThreadPoolExecutor(n, n, 60, TimeUnit.SECONDS,
                    new LinkedBlockingQueue<>(MAX_QUEUED_BACKGROUND), runnable -> {
                Thread thread = new Thread(runnable, "haocli-background-agent");
                thread.setDaemon(true);
                return thread;
            });
            background.allowCoreThreadTimeOut(true);
        }
        try {
            background.execute(task);
            return true;
        } catch (RejectedExecutionException e) {
            return false;
        }
    }

    // ---- 完成通知 ----

    /** 终端提示的出口：只在父 Agent 的一轮正在跑时设置，轮结束后清掉（避免在输入提示符中间乱写）。 */
    public void setNoticeSink(Consumer<String> sink) {
        this.noticeSink = sink;
    }

    public void notice(String line) {
        Consumer<String> sink = noticeSink;
        if (sink == null) return;
        try {
            sink.accept(line);
        } catch (RuntimeException ignored) {
            // 显示失败不影响子 Agent
        }
    }

    private void enqueueNotificationLocked(Snapshot snapshot) {
        notifications.addLast(notificationText(snapshot));
        while (notifications.size() > MAX_NOTIFICATIONS) {
            notifications.removeFirst();
        }
    }

    /** 取走全部待发通知（取出即清空）。 */
    public synchronized List<String> drainNotifications() {
        if (notifications.isEmpty()) return List.of();
        List<String> out = new ArrayList<>(notifications);
        notifications.clear();
        return out;
    }

    public synchronized int pendingNotifications() {
        return notifications.size();
    }

    /**
     * 压缩摘要后要保留的子 Agent 状态，每条一行：编号、类型、状态、简短标签。没完成的排在前面，
     * 其余按最近的在前，最多 {@code limit} 条；有没注入的完成通知时在最前面加一行数量。
     * 只给模型"有哪些子 Agent、什么状态"的线索，结果正文要用 {@code agent} 相关工具或通知取，不放进摘要。
     */
    public synchronized List<String> describeForRecovery(int limit) {
        List<String> lines = new ArrayList<>();
        if (!notifications.isEmpty()) {
            lines.add("还有 " + notifications.size() + " 条子 Agent 完成通知没读，下一轮请求前会注入");
        }
        List<Snapshot> all = snapshot();
        java.util.Collections.reverse(all);
        List<Snapshot> ordered = new ArrayList<>(all.size());
        all.stream().filter(s -> !s.status().terminal()).forEach(ordered::add);
        all.stream().filter(s -> s.status().terminal()).forEach(ordered::add);
        for (Snapshot s : ordered) {
            if (lines.size() >= limit) break;
            StringBuilder line = new StringBuilder(s.id()).append(' ').append(s.type()).append(' ')
                    .append(statusText(s.status())).append(s.background() ? "（后台）" : "");
            String label = s.label() == null ? "" : s.label().replaceAll("[\\p{Cntrl}\\s]+", " ").trim();
            if (!label.isEmpty()) {
                line.append(" - ").append(label.length() > 40 ? label.substring(0, 40) : label);
            }
            if (s.resumeCount() > 0) line.append("，已恢复 ").append(s.resumeCount()).append(" 次");
            if (s.unreadMessages() > 0) line.append("，有 ").append(s.unreadMessages()).append(" 条未读指令");
            lines.add(line.toString());
        }
        return lines;
    }

    private static String statusText(Status status) {
        return switch (status) {
            case PENDING -> "排队中";
            case RUNNING -> "运行中";
            case COMPLETED -> "已完成";
            case FAILED -> "失败";
            case KILLED -> "已停止";
        };
    }

    /** 通知正文：固定标签，结果是子 Agent 的自由文本，转义后截断，当作数据看。 */
    static String notificationText(Snapshot s) {
        String result = s.result() == null ? "" : s.result().strip();
        String suffix = "";
        if (result.length() > NOTIFICATION_RESULT_CHARS) {
            suffix = "\n…（已截断，共 " + result.length() + " 字符）";
            result = result.substring(0, NOTIFICATION_RESULT_CHARS);
        }
        StringBuilder out = new StringBuilder();
        out.append("<agent-notification>\n");
        out.append("  <id>").append(escape(s.id())).append("</id>\n");
        out.append("  <status>").append(s.status().name().toLowerCase(java.util.Locale.ROOT)).append("</status>\n");
        out.append("  <label>").append(escape(s.label())).append("</label>\n");
        if (s.note() != null && !s.note().isBlank()) {
            out.append("  <note>").append(escape(s.note())).append("</note>\n");
        }
        out.append("  <usage requests=\"").append(s.modelRequests())
                .append("\" tool_calls=\"").append(s.toolCalls())
                .append("\" tokens=\"").append(s.inputTokens() + s.outputTokens())
                .append("\" duration_ms=\"").append(s.durationMillis()).append("\"/>\n");
        out.append("  <result>").append(escape(result)).append(escape(suffix)).append("</result>\n");
        out.append("</agent-notification>");
        return out.toString();
    }

    private static String escape(String text) {
        return text == null ? "" : text.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;");
    }

    /** 超过上限时丢掉最老的已结束记录；没结束的永远保留。 */
    private void evictLocked() {
        if (entries.size() <= MAX_ENTRIES) return;
        List<String> drop = new ArrayList<>();
        int excess = entries.size() - MAX_ENTRIES;
        for (Entry entry : entries.values()) {
            if (drop.size() >= excess) break;
            if (entry.status.terminal()) drop.add(entry.id);
        }
        drop.forEach(entries::remove);
    }
}
