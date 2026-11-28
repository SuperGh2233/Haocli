package com.haocli.runtime.task;

import com.haocli.runtime.ProcessOwner;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.sqlite.SQLiteConfig;

import java.io.Closeable;
import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;

import static com.haocli.runtime.task.TaskExecution.*;

public class DurableTaskManager implements Closeable {
    private static final Logger log = LoggerFactory.getLogger(DurableTaskManager.class);
    private static final ProcessOwner PROCESS = ProcessOwner.CURRENT;

    private final String scope;
    private final boolean recoverable;
    private final Path dbPath;
    private final TaskRunner runner;
    private final int workerCount;
    private final Connection connection;
    private final Map<String, Thread> runningTasks = new HashMap<>();
    private ExecutorService workers;
    private volatile boolean running;
    private boolean closed;
    private long nextRecovery;

    public DurableTaskManager(Path dbPath, TaskRunner runner, int workerCount) throws SQLException {
        this.dbPath = dbPath;
        this.runner = runner;
        String configuredScope = runner.recoveryScope();
        this.scope = configuredScope == null ? "" : configuredScope;
        this.recoverable = configuredScope != null;
        this.workerCount = Math.max(1, workerCount);
        try {
            Files.createDirectories(dbPath.toAbsolutePath().getParent());
        } catch (Exception e) {
            throw new SQLException("无法创建任务数据库目录: " + e.getMessage(), e);
        }
        SQLiteConfig sqlite = new SQLiteConfig();
        sqlite.setTransactionMode(SQLiteConfig.TransactionMode.IMMEDIATE);
        sqlite.setBusyTimeout(5_000);
        this.connection = DriverManager.getConnection("jdbc:sqlite:" + dbPath, sqlite.toProperties());
        try {
            initTables();
            transaction(() -> {
                discardUnboundTasks();
                recoverRunningTasks();
                return null;
            });
        } catch (SQLException | RuntimeException failure) {
            connection.close();
            throw failure;
        }
    }

    public static DurableTaskManager openDefault(TaskRunner runner) throws SQLException {
        return new DurableTaskManager(defaultDbPath(), runner, workerCount());
    }

    public static Path defaultDbPath() {
        String configured = System.getProperty("haocli.task.dir");
        if (configured == null || configured.isBlank()) {
            configured = System.getenv("HAOCLI_TASK_DIR");
        }
        if (configured == null || configured.isBlank()) {
            configured = Path.of(System.getProperty("user.home"), ".haocli", "tasks").toString();
        }
        return Path.of(configured).resolve("tasks.db");
    }

    private static int workerCount() {
        String configured = System.getProperty("haocli.task.workers");
        if (configured == null || configured.isBlank()) {
            configured = System.getenv("HAOCLI_TASK_WORKERS");
        }
        if (configured == null || configured.isBlank()) {
            return 2;
        }
        try {
            return Math.max(1, Integer.parseInt(configured.trim()));
        } catch (NumberFormatException e) {
            return 2;
        }
    }

    public synchronized void start() {
        if (closed) throw new IllegalStateException("后台任务管理器已关闭");
        if (running) {
            return;
        }
        running = true;
        workers = Executors.newFixedThreadPool(workerCount, r -> {
            Thread thread = new Thread(r, "haocli-task-worker");
            thread.setDaemon(true);
            return thread;
        });
        for (int i = 0; i < workerCount; i++) {
            workers.submit(this::workerLoop);
        }
    }

    public synchronized DurableTask enqueue(String prompt) {
        if (prompt == null || prompt.isBlank()) {
            throw new IllegalArgumentException("任务内容不能为空");
        }
        String id = "task_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        String now = Instant.now().toString();
        try {
            transaction(() -> {
                update("INSERT INTO runtime_tasks (id, status, prompt, created_at) VALUES (?, ?, ?, ?)",
                        id, TaskStatus.ENQUEUED.value(), prompt.trim(), now);
                update("INSERT INTO runtime_task_state (task_id, scope, checkpoint) VALUES (?, ?, ?)",
                        id, scope, recoverable ? encode(Checkpoint.INITIAL) : null);
                return null;
            });
            notifyAll();
            return find(id).orElseThrow();
        } catch (SQLException e) {
            throw new IllegalStateException("提交后台任务失败: " + e.getMessage(), e);
        }
    }

    public synchronized List<DurableTask> list(int limit) {
        int bounded = Math.max(1, Math.min(limit, 100));
        List<DurableTask> tasks = new ArrayList<>();
        try (PreparedStatement ps = connection.prepareStatement("""
                SELECT * FROM runtime_tasks
                ORDER BY created_at DESC
                LIMIT ?
                """)) {
            ps.setInt(1, bounded);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    tasks.add(fromRow(rs));
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("读取后台任务失败: " + e.getMessage(), e);
        }
        return tasks;
    }

    public synchronized Optional<DurableTask> find(String id) {
        if (id == null || id.isBlank()) {
            return Optional.empty();
        }
        try (PreparedStatement ps = connection.prepareStatement("SELECT * FROM runtime_tasks WHERE id = ?")) {
            ps.setString(1, id.trim());
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next() ? Optional.of(fromRow(rs)) : Optional.empty();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("读取后台任务失败: " + e.getMessage(), e);
        }
    }

    public synchronized boolean cancel(String id) {
        try {
            boolean changed = transaction(() -> {
                DurableTask task = find(id).orElse(null);
                if (task == null || task.terminal()) return false;
                // A second live manager cannot interrupt this process's active work.
                if (task.status() == TaskStatus.RUNNING && !runningTasks.containsKey(task.id())) return false;
                return terminal(task, TaskStatus.CANCELED, null, "用户取消", "user_cancelled");
            });
            if (changed) {
                Thread thread = runningTasks.get(id.trim());
                if (thread != null) thread.interrupt();
                notifyAll();
            }
            return changed;
        } catch (SQLException e) {
            throw new IllegalStateException("取消后台任务失败", e);
        }
    }

    public Path dbPath() {
        return dbPath;
    }

    public record AttemptEvent(int attempt, String kind, String state, String reason, long delayMs, String time) {}

    public synchronized List<AttemptEvent> attemptLog(String id) {
        List<AttemptEvent> rows = new ArrayList<>();
        try (PreparedStatement ps = statement("""
                SELECT attempt, kind, state, reason, delay_ms, at FROM runtime_task_attempt_log
                WHERE task_id = ? ORDER BY seq DESC LIMIT 30
                """, id);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                rows.add(new AttemptEvent(rs.getInt(1), rs.getString(2), rs.getString(3),
                        rs.getString(4), rs.getLong(5), rs.getString(6)));
            }
        } catch (SQLException e) {
            throw new IllegalStateException("读取后台任务尝试记录失败", e);
        }
        java.util.Collections.reverse(rows);
        return rows;
    }

    private void workerLoop() {
        while (running) {
            try {
                Claim claim = claimNext();
                if (claim == null) {
                    synchronized (this) {
                        if (running) wait(300);
                    }
                    continue;
                }
                String result = null;
                Exception failure = null;
                try {
                    result = runner.run(claim.task, claim);
                } catch (Exception e) {
                    failure = e;
                } catch (Error e) {
                    failure = new IllegalStateException("后台任务异常终止", e);
                    throw e;
                } finally {
                    boolean interrupted = Thread.interrupted();
                    try {
                        finish(claim, result, failure, interrupted);
                    } finally {
                        release(claim);
                    }
                }
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return;
            } catch (Exception e) {
                log.warn("后台任务状态更新失败", e);
                synchronized (this) {
                    try {
                        if (running) wait(300);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return;
                    }
                }
            }
        }
    }

    private synchronized void release(Claim claim) {
        runningTasks.remove(claim.task.id());
        closeConnectionIfIdle();
    }

    private synchronized Claim claimNext() throws SQLException {
        if (!running) return null;
        Claim claim = transaction(() -> {
            long now = System.currentTimeMillis();
            if (now >= nextRecovery) {
                recoverRunningTasks();
                nextRecovery = now + 2_000;
            }
            DurableTask candidate;
            int attempt;
            String savedCheckpoint;
            try (PreparedStatement ps = statement("""
                    SELECT t.*, s.attempts, s.checkpoint FROM runtime_tasks t
                    JOIN runtime_task_state s ON t.id = s.task_id
                    WHERE t.status = ? AND s.scope = ? AND s.ready_at <= ?
                    ORDER BY t.created_at ASC LIMIT 1
                    """, TaskStatus.ENQUEUED.value(), scope, now);
                 ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return null;
                candidate = fromRow(rs);
                attempt = rs.getInt("attempts") + 1;
                savedCheckpoint = rs.getString("checkpoint");
            }
            Checkpoint checkpoint = decode(savedCheckpoint);
            if (recoverable && !safeToResume(checkpoint)) {
                terminal(candidate, TaskStatus.FAILED, null, unconfirmedMessage(), "unsafe_checkpoint");
                return null;
            }
            String timestamp = Instant.now().toString();
            update("""
                    UPDATE runtime_tasks SET status = ?, started_at = COALESCE(started_at, ?), updated_at = ?
                    WHERE id = ?
                    """, TaskStatus.RUNNING.value(), timestamp, timestamp, candidate.id());
            update("""
                    UPDATE runtime_task_state SET attempts = ?, owner_pid = ?, owner_start = ?
                    WHERE task_id = ?
                    """, attempt, PROCESS.pid(), PROCESS.start(), candidate.id());
            appendEvent(candidate.id(), attempt, Kind.TASK, "running", null, 0);
            return new Claim(find(candidate.id()).orElseThrow(), attempt, checkpoint);
        });
        if (claim != null) runningTasks.put(claim.task.id(), Thread.currentThread());
        return claim;
    }

    private synchronized void finish(Claim claim, String result, Exception failure, boolean interrupted)
            throws SQLException {
        transaction(() -> {
            DurableTask latest = find(claim.task.id()).orElseThrow();
            if (latest.status() != TaskStatus.RUNNING) return null;
            Checkpoint checkpoint = claim.checkpoint;
            if (checkpoint != null && checkpoint.phase() == Phase.DONE) {
                terminal(latest, TaskStatus.COMPLETED, checkpoint.answer(), null, null);
            } else if (!running && (interrupted || failure != null) && safeToResume(checkpoint)) {
                retryOrFinish(latest, claim.attempt, "worker_shutdown", "任务关闭时仍在执行。");
            } else if (failure instanceof Failure classified && classified.retryable() && safeToResume(checkpoint)) {
                retryOrFinish(latest, claim.attempt, classified.reason(), classified.getMessage());
            } else if (failure != null || interrupted || recoverable) {
                String reason = failure instanceof Failure classified ? classified.reason() : "execution_failed";
                String message = failure == null ? unconfirmedMessage() : failure.getMessage();
                if (checkpoint != null && checkpoint.phase() == Phase.TOOLS_PENDING) {
                    message = unconfirmedMessage() + " " + (message == null ? "" : message);
                }
                terminal(latest, TaskStatus.FAILED, null, message, reason);
            } else {
                terminal(latest, TaskStatus.COMPLETED, result, null, null);
            }
            return null;
        });
        notifyAll();
    }

    private void retryOrFinish(DurableTask task, int attempt, String reason, String error) throws SQLException {
        if (attempt >= MAX_ATTEMPTS) {
            terminal(task, TaskStatus.FAILED, null, error, "retry_limit:" + reason);
            return;
        }
        long delay = 500L << (attempt - 1);
        update("UPDATE runtime_task_state SET ready_at = ?, owner_pid = NULL, owner_start = NULL WHERE task_id = ?",
                System.currentTimeMillis() + delay, task.id());
        update("UPDATE runtime_tasks SET status = ?, error = ?, updated_at = ? WHERE id = ?",
                TaskStatus.ENQUEUED.value(), error, Instant.now().toString(), task.id());
        appendEvent(task.id(), attempt, Kind.TASK, "retry_scheduled", reason, delay);
    }

    private boolean terminal(DurableTask task, TaskStatus status, String result, String error, String reason)
            throws SQLException {
        Instant now = Instant.now();
        long duration = task.startedAt() == null ? 0 : Math.max(0, now.toEpochMilli() - task.startedAt().toEpochMilli());
        int updated = update("""
                UPDATE runtime_tasks SET status = ?, result = ?, error = ?, finished_at = ?, duration_ms = ?, updated_at = ?
                WHERE id = ? AND status = ?
                """, status.value(), result, error, now.toString(), duration, now.toString(), task.id(), task.status().value());
        if (updated == 0) return false;
        update("""
                INSERT INTO runtime_task_attempt_log (task_id, attempt, kind, state, reason, delay_ms, at)
                SELECT task_id, attempts, ?, ?, ?, 0, ? FROM runtime_task_state WHERE task_id = ?
                """, Kind.TASK.name(), status.value(), reason, now.toString(), task.id());
        update("UPDATE runtime_task_state SET owner_pid = NULL, owner_start = NULL, checkpoint = NULL WHERE task_id = ?",
                task.id());
        return true;
    }

    private void initTables() throws SQLException {
        try (Statement stmt = connection.createStatement()) {
            stmt.execute("""
                    CREATE TABLE IF NOT EXISTS runtime_tasks (
                        id TEXT PRIMARY KEY,
                        status TEXT NOT NULL,
                        prompt TEXT NOT NULL,
                        result TEXT,
                        error TEXT,
                        created_at TEXT NOT NULL,
                        started_at TEXT,
                        finished_at TEXT,
                        updated_at TEXT,
                        duration_ms INTEGER DEFAULT 0
                    )
                    """);
            stmt.execute("CREATE INDEX IF NOT EXISTS idx_runtime_tasks_status ON runtime_tasks(status)");
            stmt.execute("CREATE INDEX IF NOT EXISTS idx_runtime_tasks_created ON runtime_tasks(created_at)");
            stmt.execute("""
                    CREATE TABLE IF NOT EXISTS runtime_task_state (
                        task_id TEXT PRIMARY KEY, scope TEXT NOT NULL, attempts INTEGER NOT NULL DEFAULT 0,
                        owner_pid INTEGER, owner_start TEXT, ready_at INTEGER NOT NULL DEFAULT 0, checkpoint TEXT
                    )
                    """);
            stmt.execute("""
                    CREATE TABLE IF NOT EXISTS runtime_task_attempt_log (
                        seq INTEGER PRIMARY KEY, task_id TEXT NOT NULL, attempt INTEGER NOT NULL, kind TEXT NOT NULL,
                        state TEXT NOT NULL, reason TEXT, delay_ms INTEGER NOT NULL, at TEXT NOT NULL
                    )
                    """);
            stmt.execute("CREATE INDEX IF NOT EXISTS idx_runtime_task_attempt_log ON runtime_task_attempt_log(task_id, seq)");
        }
    }

    private void discardUnboundTasks() throws SQLException {
        // Old rows have no project/permission binding or a known safe point.
        update("""
                UPDATE runtime_tasks SET status = ?, error = ?, finished_at = ?, updated_at = ?
                WHERE status IN (?, ?) AND NOT EXISTS
                    (SELECT 1 FROM runtime_task_state s WHERE s.task_id = runtime_tasks.id)
                """, TaskStatus.FAILED.value(), "旧版任务缺少项目权限或恢复记录。请核实已执行的步骤后重新提交。",
                Instant.now().toString(), Instant.now().toString(),
                TaskStatus.ENQUEUED.value(), TaskStatus.RUNNING.value());
    }

    private record Abandoned(DurableTask task, int attempt, Checkpoint checkpoint) {}

    private void recoverRunningTasks() throws SQLException {
        List<Abandoned> abandoned = new ArrayList<>();
        try (PreparedStatement ps = statement("""
                SELECT t.*, s.attempts, s.owner_pid, s.owner_start, s.checkpoint FROM runtime_tasks t
                JOIN runtime_task_state s ON t.id = s.task_id WHERE t.status = ? AND s.scope = ?
                """, TaskStatus.RUNNING.value(), scope);
             ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                if (!new ProcessOwner(rs.getLong("owner_pid"), rs.getString("owner_start")).isAlive()) {
                    abandoned.add(new Abandoned(fromRow(rs), rs.getInt("attempts"), decode(rs.getString("checkpoint"))));
                }
            }
        }
        for (Abandoned entry : abandoned) {
            Checkpoint checkpoint = entry.checkpoint();
            if (checkpoint != null && checkpoint.phase() == Phase.DONE) {
                terminal(entry.task(), TaskStatus.COMPLETED, checkpoint.answer(), null, "recovered_answer");
            } else if (safeToResume(checkpoint)) {
                retryOrFinish(entry.task(), Math.max(1, entry.attempt()), "process_restarted", "任务进程已退出。");
            } else {
                terminal(entry.task(), TaskStatus.FAILED, null, unconfirmedMessage(), "unsafe_checkpoint");
            }
        }
    }

    private static boolean safeToResume(Checkpoint checkpoint) {
        return checkpoint != null && checkpoint.resumable();
    }

    private static String unconfirmedMessage() {
        return "任务停在无安全续跑点的位置。请核实原任务的实际结果，必要时用 /audit pending 检查待核实操作。";
    }

    private final class Claim implements TaskExecution {
        private final DurableTask task;
        private final int attempt;
        private Checkpoint checkpoint;

        private Claim(DurableTask task, int attempt, Checkpoint checkpoint) {
            this.task = task;
            this.attempt = attempt;
            this.checkpoint = checkpoint;
        }

        @Override
        public Checkpoint checkpoint() {
            return checkpoint;
        }

        @Override
        public void save(Checkpoint next, List<Event> events) {
            synchronized (DurableTaskManager.this) {
                if (closed) {
                    throw new Failure("worker_shutdown", "后台任务管理器正在关闭。", false);
                }
                try {
                    transaction(() -> {
                        int changed = update("""
                                UPDATE runtime_task_state SET checkpoint = ? WHERE task_id = ? AND attempts = ?
                                AND owner_pid = ? AND EXISTS (
                                    SELECT 1 FROM runtime_tasks t WHERE t.id = task_id AND t.status = ?
                                )
                                """, encode(next), task.id(), attempt, PROCESS.pid(), TaskStatus.RUNNING.value());
                        if (changed != 1) throw new SQLException("任务已取消或不再归当前执行者");
                        for (Event event : events) {
                            appendEvent(task.id(), attempt, event.kind(), event.state(), event.reason(), 0);
                        }
                        return null;
                    });
                    checkpoint = next;
                } catch (SQLException e) {
                    throw new IllegalStateException("任务检查点写入失败，已停止继续执行", e);
                }
            }
        }
    }

    private void appendEvent(String id, int attempt, Kind kind, String state, String reason, long delay) throws SQLException {
        update("""
                INSERT INTO runtime_task_attempt_log (task_id, attempt, kind, state, reason, delay_ms, at)
                VALUES (?, ?, ?, ?, ?, ?, ?)
                """, id, attempt, kind.name(), state, reason, delay, Instant.now().toString());
    }

    private static String encode(Checkpoint checkpoint) throws SQLException {
        try {
            return TaskCheckpointCodec.encode(checkpoint);
        } catch (Exception e) {
            throw new SQLException("无法序列化任务检查点", e);
        }
    }

    private static Checkpoint decode(String json) {
        try {
            return TaskCheckpointCodec.decode(json);
        } catch (Exception e) {
            log.warn("无法读取任务检查点", e);
            return null;
        }
    }

    private <T> T transaction(SqlOperation<T> action) throws SQLException {
        connection.setAutoCommit(false);
        try {
            T result = action.run();
            connection.commit();
            return result;
        } catch (SQLException | RuntimeException e) {
            connection.rollback();
            throw e;
        } finally {
            connection.setAutoCommit(true);
        }
    }

    @FunctionalInterface
    private interface SqlOperation<T> {
        T run() throws SQLException;
    }

    private PreparedStatement statement(String sql, Object... values) throws SQLException {
        PreparedStatement ps = connection.prepareStatement(sql);
        try {
            for (int i = 0; i < values.length; i++) ps.setObject(i + 1, values[i]);
            return ps;
        } catch (SQLException e) {
            ps.close();
            throw e;
        }
    }

    private int update(String sql, Object... values) throws SQLException {
        try (PreparedStatement ps = statement(sql, values)) {
            return ps.executeUpdate();
        }
    }

    private DurableTask fromRow(ResultSet rs) throws SQLException {
        return new DurableTask(
                rs.getString("id"),
                TaskStatus.from(rs.getString("status")),
                rs.getString("prompt"),
                rs.getString("result"),
                rs.getString("error"),
                parseInstant(rs.getString("created_at")),
                parseInstant(rs.getString("started_at")),
                parseInstant(rs.getString("finished_at")),
                rs.getLong("duration_ms")
        );
    }

    private static Instant parseInstant(String value) {
        if (value == null || value.isBlank()) {
            return null;
        }
        return Instant.parse(value);
    }

    @Override
    public void close() {
        ExecutorService executor;
        synchronized (this) {
            if (closed) return;
            closed = true;
            running = false;
            executor = workers;
            notifyAll();
        }
        if (executor != null) {
            executor.shutdownNow();
            try {
                executor.awaitTermination(2, TimeUnit.SECONDS);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        synchronized (this) {
            closeConnectionIfIdle();
        }
    }

    private void closeConnectionIfIdle() {
        if (closed && runningTasks.isEmpty()) {
            try {
                connection.close();
            } catch (SQLException e) {
                log.warn("无法关闭后台任务数据库", e);
            }
        }
    }
}
