package com.haocli.runtime.api;

import com.fasterxml.jackson.core.JsonProcessingException;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.haocli.agent.event.AgentEvent.TurnStatus;
import com.haocli.headless.AgentEventJson;
import com.haocli.runtime.ProcessOwner;
import com.haocli.runtime.task.TaskCheckpointCodec;
import com.haocli.runtime.task.TaskExecution;
import com.haocli.runtime.task.TaskExecution.Checkpoint;
import org.sqlite.SQLiteConfig;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.nio.file.Files;
import java.nio.file.Path;
import java.sql.*;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

public class RuntimeThreadStore implements AutoCloseable {
    private static final Logger log = LoggerFactory.getLogger(RuntimeThreadStore.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private final Connection connection;

    record Turn(String id, String status) {}

    record Work(String threadId, String id, String input, Instant startedAt, int attempt, Checkpoint checkpoint) {}

    record AcceptedTurn(Turn turn, Work work) {
        boolean created() { return work != null; }
    }

    record TurnOutcome(TurnStatus status, String text, String reason) {
        boolean hasAnswer() {
            return status == TurnStatus.COMPLETED || status == TurnStatus.PARTIAL;
        }
    }

    static final class IdempotencyConflict extends RuntimeException {}

    public RuntimeThreadStore(Path dbPath) throws SQLException {
        try {
            Files.createDirectories(dbPath.toAbsolutePath().getParent());
        } catch (Exception e) {
            throw new SQLException("无法创建 Runtime API 数据库目录: " + e.getMessage(), e);
        }
        SQLiteConfig sqlite = new SQLiteConfig();
        sqlite.setTransactionMode(SQLiteConfig.TransactionMode.IMMEDIATE);
        sqlite.setBusyTimeout(5_000);
        this.connection = DriverManager.getConnection("jdbc:sqlite:" + dbPath, sqlite.toProperties());
        try {
            initTables();
            transaction(() -> {
                recoverAbandonedTurns();
                return null;
            });
        } catch (SQLException | RuntimeException e) {
            connection.close();
            throw e;
        }
    }

    public static Path defaultDbPath() {
        String configured = System.getProperty("haocli.runtime.dir");
        if (configured == null || configured.isBlank()) {
            configured = System.getenv("HAOCLI_RUNTIME_DIR");
        }
        if (configured == null || configured.isBlank()) {
            configured = Path.of(System.getProperty("user.home"), ".haocli", "runtime").toString();
        }
        return Path.of(configured).resolve("runtime.db");
    }

    public synchronized String createThread() {
        String id = "thread_" + UUID.randomUUID().toString().replace("-", "").substring(0, 12);
        try (PreparedStatement ps = connection.prepareStatement("""
                INSERT INTO runtime_threads (id, created_at) VALUES (?, ?)
                """)) {
            ps.setString(1, id);
            ps.setString(2, Instant.now().toString());
            ps.executeUpdate();
            appendEvent(id, "thread.created", "{\"thread_id\":\"" + id + "\"}");
            return id;
        } catch (SQLException e) {
            throw new IllegalStateException("创建 runtime thread 失败: " + e.getMessage(), e);
        }
    }

    public synchronized boolean exists(String threadId) {
        try (PreparedStatement ps = connection.prepareStatement("SELECT 1 FROM runtime_threads WHERE id = ?")) {
            ps.setString(1, threadId);
            try (ResultSet rs = ps.executeQuery()) {
                return rs.next();
            }
        } catch (SQLException e) {
            throw new IllegalStateException("读取 runtime thread 失败: " + e.getMessage(), e);
        }
    }

    synchronized AcceptedTurn acceptTurn(String threadId, String input, String key) {
        return acceptTurn(threadId, input, key, null);
    }

    synchronized AcceptedTurn acceptTurn(String threadId, String input, String key, String recoveryScope) {
        try {
            return transaction(() -> {
                if (key != null) {
                    try (PreparedStatement ps = connection.prepareStatement("""
                            SELECT id, status, input FROM runtime_turns WHERE thread_id = ? AND request_key = ?
                            """)) {
                        ps.setString(1, threadId);
                        ps.setString(2, key);
                        try (ResultSet rs = ps.executeQuery()) {
                            if (rs.next()) {
                                if (!input.equals(rs.getString("input"))) throw new IdempotencyConflict();
                                return new AcceptedTurn(new Turn(rs.getString("id"), rs.getString("status")), null);
                            }
                        }
                    }
                }
                String id = "turn_" + UUID.randomUUID().toString().replace("-", "");
                Instant startedAt = Instant.now();
                ProcessOwner owner = ProcessOwner.CURRENT;
                try (PreparedStatement ps = connection.prepareStatement("""
                        INSERT INTO runtime_turns (id, thread_id, input, request_key, status, owner_pid, owner_start)
                        VALUES (?, ?, ?, ?, 'running', ?, ?)
                        """)) {
                    ps.setString(1, id);
                    ps.setString(2, threadId);
                    ps.setString(3, input);
                    ps.setString(4, key);
                    ps.setLong(5, owner.pid());
                    ps.setString(6, owner.start());
                    ps.executeUpdate();
                }
                Checkpoint checkpoint = recoveryScope == null ? null : Checkpoint.INITIAL;
                int attempt = checkpoint == null ? 0 : 1;
                if (checkpoint != null) {
                    try (PreparedStatement ps = connection.prepareStatement("""
                            INSERT INTO runtime_turn_checkpoints (turn_id, scope, started_at, attempt, checkpoint)
                            VALUES (?, ?, ?, ?, ?)
                            """)) {
                        ps.setString(1, id);
                        ps.setString(2, recoveryScope);
                        ps.setString(3, startedAt.toString());
                        ps.setInt(4, attempt);
                        ps.setString(5, encode(checkpoint));
                        ps.executeUpdate();
                    }
                }
                appendEvent(threadId, "turn.started", json("turn_id", id, "input", input));
                return new AcceptedTurn(new Turn(id, "running"), new Work(threadId, id, input, startedAt, attempt, checkpoint));
            });
        } catch (SQLException e) {
            throw new IllegalStateException("接受 Runtime API 请求失败", e);
        }
    }

    synchronized void finishTurn(String threadId, String turnId, TurnOutcome outcome) {
        try {
            transaction(() -> {
                publishOutcome(threadId, turnId, outcome);
                return null;
            });
        } catch (SQLException e) {
            throw new IllegalStateException("写入 Runtime API 轮次结果失败", e);
        }
    }

    /** A checkpoint is a required write. Failure stops the worker before the next model or tool call. */
    synchronized void saveCheckpoint(Work work, Checkpoint checkpoint, TurnOutcome outcome) {
        try {
            transaction(() -> {
                try (PreparedStatement ps = connection.prepareStatement("""
                        UPDATE runtime_turn_checkpoints SET checkpoint = ? WHERE turn_id = ? AND attempt = ?
                        AND EXISTS (SELECT 1 FROM runtime_turns t WHERE t.id = turn_id AND t.owner_pid = ?
                                    AND t.owner_start = ? AND t.status = 'running')
                        """)) {
                    ps.setString(1, encode(checkpoint));
                    ps.setString(2, work.id());
                    ps.setInt(3, work.attempt());
                    ps.setLong(4, ProcessOwner.CURRENT.pid());
                    ps.setString(5, ProcessOwner.CURRENT.start());
                    if (ps.executeUpdate() == 0) throw new SQLException("轮次已结束或执行进程归属已变更");
                }
                if (outcome != null) publishOutcome(work.threadId(), work.id(), outcome);
                return null;
            });
        } catch (SQLException e) {
            throw new IllegalStateException("无法保存 Runtime API 检查点，已停止继续执行", e);
        }
    }

    /** Called inside the same transaction as the status update, including after process restart. */
    private void publishOutcome(String threadId, String turnId, TurnOutcome outcome) throws SQLException {
        boolean hasAnswer = outcome.hasAnswer();
        try (PreparedStatement ps = connection.prepareStatement("""
                UPDATE runtime_turns SET status = ? WHERE id = ? AND thread_id = ? AND status = 'running'
                """)) {
            ps.setString(1, hasAnswer ? "completed" : "failed");
            ps.setString(2, turnId);
            ps.setString(3, threadId);
            if (ps.executeUpdate() == 0) return;
        }
        try (PreparedStatement ps = connection.prepareStatement("DELETE FROM runtime_turn_checkpoints WHERE turn_id = ?")) {
            ps.setString(1, turnId);
            ps.executeUpdate();
        }
        String text = Objects.toString(outcome.text(), "");
        String status = AgentEventJson.status(outcome.status());
        var data = JSON.createObjectNode().put("turn_id", turnId).put("agent_status", status);
        if (outcome.reason() != null && !outcome.reason().isBlank()) data.put("reason", outcome.reason());
        if (hasAnswer) {
            appendEvent(threadId, "message.delta", json("turn_id", turnId, "content", text));
            appendEvent(threadId, "turn.completed", data.put("status", "completed").toString());
        } else {
            appendEvent(threadId, "turn.failed", data.put("error", text).toString());
        }
    }

    private record AbandonedTurn(String threadId, String id) {}

    private void recoverAbandonedTurns() throws SQLException {
        List<AbandonedTurn> abandoned = new ArrayList<>();
        try (Statement stmt = connection.createStatement();
             ResultSet rs = stmt.executeQuery("""
                     SELECT t.id, t.thread_id, t.owner_pid, t.owner_start FROM runtime_turns t
                     WHERE t.status = 'running'
                       AND NOT EXISTS (SELECT 1 FROM runtime_turn_checkpoints c WHERE c.turn_id = t.id)
                     """)) {
            while (rs.next()) {
                if (!new ProcessOwner(rs.getLong("owner_pid"), rs.getString("owner_start")).isAlive()) {
                    abandoned.add(new AbandonedTurn(rs.getString("thread_id"), rs.getString("id")));
                }
            }
        }
        for (AbandonedTurn turn : abandoned) {
            TurnOutcome outcome = recordedOutcome(turn.threadId(), turn.id(), 0);
            if (outcome == null) {
                outcome = interrupted();
            }
            publishOutcome(turn.threadId(), turn.id(), outcome);
        }
    }

    synchronized List<Work> claimInterruptedTurns(String scope) {
        if (scope == null) return List.of();
        try {
            return transaction(() -> claimInScope(scope));
        } catch (SQLException e) {
            throw new IllegalStateException("恢复 Runtime API 轮次失败", e);
        }
    }

    private List<Work> claimInScope(String scope) throws SQLException {
        List<Work> abandoned = new ArrayList<>();
        try (PreparedStatement ps = connection.prepareStatement("""
                SELECT t.id, t.thread_id, t.input, t.owner_pid, t.owner_start, c.started_at, c.attempt, c.checkpoint
                FROM runtime_turn_checkpoints c JOIN runtime_turns t ON t.id = c.turn_id
                WHERE t.status = 'running' AND c.scope = ?
                """)) {
            ps.setString(1, scope);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    if (!new ProcessOwner(rs.getLong("owner_pid"), rs.getString("owner_start")).isAlive()) {
                        abandoned.add(new Work(rs.getString("thread_id"), rs.getString("id"), rs.getString("input"),
                                Instant.parse(rs.getString("started_at")), rs.getInt("attempt"), decode(rs.getString("checkpoint"))));
                    }
                }
            }
        }
        List<Work> recovered = new ArrayList<>();
        for (Work turn : abandoned) {
            TurnOutcome outcome = recordedOutcome(turn.threadId(), turn.id(), turn.attempt());
            if (outcome != null) {
                publishOutcome(turn.threadId(), turn.id(), outcome);
            } else if (turn.checkpoint() == null || !turn.checkpoint().resumable()) {
                publishOutcome(turn.threadId(), turn.id(), interrupted());
            } else if (turn.attempt() >= TaskExecution.MAX_ATTEMPTS) {
                publishOutcome(turn.threadId(), turn.id(), new TurnOutcome(TurnStatus.FAILED,
                        "Runtime API 轮次已达到恢复次数上限。", "recovery_limit"));
            } else {
                recovered.add(claim(turn));
            }
        }
        return recovered;
    }

    private Work claim(Work turn) throws SQLException {
        ProcessOwner owner = ProcessOwner.CURRENT;
        try (PreparedStatement ps = connection.prepareStatement("""
                UPDATE runtime_turns SET owner_pid = ?, owner_start = ? WHERE id = ?
                """)) {
            ps.setLong(1, owner.pid());
            ps.setString(2, owner.start());
            ps.setString(3, turn.id());
            ps.executeUpdate();
        }
        int attempt = turn.attempt() + 1;
        try (PreparedStatement ps = connection.prepareStatement("UPDATE runtime_turn_checkpoints SET attempt = ? WHERE turn_id = ?")) {
            ps.setInt(1, attempt);
            ps.setString(2, turn.id());
            ps.executeUpdate();
        }
        appendEvent(turn.threadId(), "turn.resumed",
                JSON.createObjectNode().put("turn_id", turn.id()).put("attempt", attempt).toString());
        return new Work(turn.threadId(), turn.id(), turn.input(), turn.startedAt(), attempt, turn.checkpoint());
    }

    private static TurnOutcome interrupted() {
        return new TurnOutcome(TurnStatus.FAILED,
                "服务进程在这轮结束前退出。请核对已执行的操作。", "process_interrupted");
    }

    private TurnOutcome recordedOutcome(String threadId, String turnId, int attempt) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement("""
                SELECT data FROM runtime_events
                WHERE thread_id = ? AND type = 'agent.turn_finished'
                  AND CASE WHEN json_valid(data) THEN json_extract(data, '$.turn_id') = ?
                           AND COALESCE(json_extract(data, '$.attempt'), 0) = ? ELSE 0 END
                ORDER BY id DESC LIMIT 1
                """)) {
            ps.setString(1, threadId);
            ps.setString(2, turnId);
            ps.setInt(3, attempt);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) return null;
                JsonNode event = JSON.readTree(rs.getString("data")).path("event");
                return new TurnOutcome(TurnStatus.valueOf(event.path("status").asText().toUpperCase(Locale.ROOT)),
                        event.path("answer").asText(""), event.path("reason").asText(null));
            } catch (JsonProcessingException | IllegalArgumentException e) {
                return null;
            }
        }
    }

    private static String encode(Checkpoint checkpoint) throws SQLException {
        try {
            return TaskCheckpointCodec.encode(checkpoint);
        } catch (JsonProcessingException e) {
            throw new SQLException("无法序列化 Runtime API 检查点", e);
        }
    }

    private static Checkpoint decode(String json) {
        try {
            return TaskCheckpointCodec.decode(json);
        } catch (JsonProcessingException e) {
            log.warn("无法读取 Runtime API 检查点", e);
            return null;
        }
    }

    public synchronized long appendEvent(String threadId, String type, String data) {
        try (PreparedStatement ps = connection.prepareStatement("""
                INSERT INTO runtime_events (thread_id, type, data, created_at)
                VALUES (?, ?, ?, ?)
                """, Statement.RETURN_GENERATED_KEYS)) {
            ps.setString(1, threadId);
            ps.setString(2, type);
            ps.setString(3, data == null ? "{}" : data);
            ps.setString(4, Instant.now().toString());
            ps.executeUpdate();
            try (ResultSet keys = ps.getGeneratedKeys()) {
                return keys.next() ? keys.getLong(1) : 0;
            }
        } catch (SQLException e) {
            throw new IllegalStateException("写入 runtime event 失败: " + e.getMessage(), e);
        }
    }

    public synchronized List<RuntimeEvent> events(String threadId, long afterId) {
        List<RuntimeEvent> events = new ArrayList<>();
        try (PreparedStatement ps = connection.prepareStatement("""
                SELECT id, thread_id, type, data, created_at FROM runtime_events
                WHERE thread_id = ? AND id > ?
                ORDER BY id ASC
                """)) {
            ps.setString(1, threadId);
            ps.setLong(2, afterId);
            try (ResultSet rs = ps.executeQuery()) {
                while (rs.next()) {
                    events.add(new RuntimeEvent(
                            rs.getLong("id"),
                            rs.getString("thread_id"),
                            rs.getString("type"),
                            rs.getString("data"),
                            Instant.parse(rs.getString("created_at"))
                    ));
                }
            }
        } catch (SQLException e) {
            throw new IllegalStateException("读取 runtime events 失败: " + e.getMessage(), e);
        }
        return events;
    }

    private void initTables() throws SQLException {
        try (Statement stmt = connection.createStatement()) {
            stmt.execute("""
                    CREATE TABLE IF NOT EXISTS runtime_threads (
                        id TEXT PRIMARY KEY,
                        created_at TEXT NOT NULL
                    )
                    """);
            stmt.execute("""
                    CREATE TABLE IF NOT EXISTS runtime_events (
                        id INTEGER PRIMARY KEY AUTOINCREMENT,
                        thread_id TEXT NOT NULL,
                        type TEXT NOT NULL,
                        data TEXT NOT NULL,
                        created_at TEXT NOT NULL
                    )
                    """);
            stmt.execute("CREATE INDEX IF NOT EXISTS idx_runtime_events_thread ON runtime_events(thread_id, id)");
            stmt.execute("""
                    CREATE TABLE IF NOT EXISTS runtime_turns (
                        id TEXT PRIMARY KEY,
                        thread_id TEXT NOT NULL,
                        input TEXT NOT NULL,
                        request_key TEXT,
                        status TEXT NOT NULL,
                        owner_pid INTEGER NOT NULL,
                        owner_start TEXT NOT NULL,
                        UNIQUE (thread_id, request_key)
                    )
                    """);
            stmt.execute("CREATE INDEX IF NOT EXISTS idx_runtime_turns_status ON runtime_turns(status)");
            stmt.execute("""
                    CREATE TABLE IF NOT EXISTS runtime_turn_checkpoints (
                        turn_id TEXT PRIMARY KEY,
                        scope TEXT NOT NULL,
                        started_at TEXT NOT NULL,
                        attempt INTEGER NOT NULL,
                        checkpoint TEXT NOT NULL
                    )
                    """);
            stmt.execute("CREATE INDEX IF NOT EXISTS idx_runtime_turn_checkpoints_scope ON runtime_turn_checkpoints(scope)");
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

    private static String json(String key, String value, String otherKey, String otherValue) {
        return JSON.createObjectNode().put(key, value).put(otherKey, otherValue).toString();
    }

    @Override
    public synchronized void close() {
        try {
            connection.close();
        } catch (SQLException ignored) {
        }
    }
}
