package com.haocli.runtime.graph;

import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayDeque;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.stream.Stream;

import static java.nio.file.StandardCopyOption.ATOMIC_MOVE;
import static java.nio.file.StandardCopyOption.REPLACE_EXISTING;
import static java.nio.file.StandardOpenOption.CREATE;
import static java.nio.file.StandardOpenOption.WRITE;

/** Durable node boundaries for an interactive execution graph. One process holds an exclusive lock per run. */
public final class GraphRunStore {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Set<Path> ACTIVE_LOCKS = ConcurrentHashMap.newKeySet();
    private final Path directory;

    public enum Mode { PLAN, TEAM }
    public enum Status { PENDING, RUNNING, COMPLETED, FAILED, SKIPPED, INTERRUPTED }

    public record Node(String id, String description, String type, List<String> dependencies,
                       Status status, String result) {
        public Node {
            Objects.requireNonNull(id);
            Objects.requireNonNull(description);
            Objects.requireNonNull(type);
            dependencies = List.copyOf(dependencies);
            Objects.requireNonNull(status);
        }

        Node withStatus(Status status, String result) {
            return new Node(id, description, type, dependencies, status, result);
        }
    }

    public record Definition(String graphId, String goal, String summary, String submittedInput, String policyRestrictions,
                             boolean explicitTask, int replans, List<Node> nodes) {
        public Definition {
            if (goal == null || submittedInput == null || graphId == null || replans < 0) {
                throw new IllegalArgumentException("执行图记录缺少必要信息");
            }
            nodes = List.copyOf(nodes);
            validate(nodes);
        }

        Definition withNodes(List<Node> nodes) {
            return new Definition(graphId, goal, summary, submittedInput, policyRestrictions, explicitTask, replans, nodes);
        }
    }

    public record Snapshot(String id, Mode mode, Definition definition, boolean finished, String result, long updatedAt) {
        public Snapshot {
            Objects.requireNonNull(id);
            Objects.requireNonNull(mode);
            Objects.requireNonNull(definition);
        }
    }

    public static final class Failure extends IllegalStateException {
        public Failure(String message, Throwable cause) {
            super(message, cause);
        }
    }

    public GraphRunStore(Path directory) {
        this.directory = directory;
    }

    public static GraphRunStore forProject(String project) {
        Path root = Path.of(project).toAbsolutePath().normalize();
        try {
            if (Files.exists(root)) root = root.toRealPath();
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(root.toString().getBytes(StandardCharsets.UTF_8));
            Path base = Path.of(System.getProperty("user.home"), ".haocli", "graphs");
            return new GraphRunStore(base.resolve(HexFormat.of().formatHex(digest)));
        } catch (IOException | NoSuchAlgorithmException e) {
            throw new Failure("无法确定执行图保存位置", e);
        }
    }

    public Run create(Mode mode, Definition graph) {
        String id = "graph_" + UUID.randomUUID().toString().replace("-", "");
        Run run = acquire(id);
        try {
            run.save(new Snapshot(id, mode, graph, false, null, System.currentTimeMillis()));
            return run;
        } catch (RuntimeException e) {
            run.close();
            throw e;
        }
    }

    public Run resume(String id) {
        Run run = acquire(id);
        try {
            Snapshot saved = read(path(id));
            run.snapshot = saved;
            if (!saved.finished() && saved.definition().nodes().stream().anyMatch(node -> node.status() == Status.RUNNING)) {
                run.replace(saved.definition().withNodes(saved.definition().nodes().stream().map(node ->
                        node.status() == Status.RUNNING
                                ? node.withStatus(Status.INTERRUPTED, "上次执行结果待核实") : node).toList()));
            }
            return run;
        } catch (RuntimeException | IOException e) {
            run.close();
            if (e instanceof Failure failure) throw failure;
            throw new Failure("无法恢复执行图 " + id, e);
        }
    }

    public List<Snapshot> unfinished() {
        if (!Files.isDirectory(directory)) return List.of();
        try (Stream<Path> files = Files.list(directory)) {
            var paths = files.filter(p -> p.getFileName().toString().matches("graph_[0-9a-f]{32}\\.json")).toList();
            var snapshots = new java.util.ArrayList<Snapshot>();
            for (Path path : paths) {
                Snapshot snapshot = read(path);
                if (!snapshot.finished()) snapshots.add(snapshot);
            }
            return snapshots.stream().sorted(java.util.Comparator.comparingLong(Snapshot::updatedAt).reversed())
                    .limit(20).toList();
        } catch (IOException e) {
            throw new Failure("无法读取当前项目的执行图", e);
        }
    }

    private Snapshot read(Path path) throws IOException {
        if (!Files.isRegularFile(path, LinkOption.NOFOLLOW_LINKS)) throw new IOException("执行图记录不存在");
        Snapshot saved = JSON.readValue(path.toFile(), Snapshot.class);
        if (!path.getFileName().toString().equals(saved.id() + ".json")) {
            throw new IOException("执行图 ID 与文件名不一致");
        }
        return saved;
    }

    private Run acquire(String id) {
        path(id);
        try {
            Files.createDirectories(directory);
            Path lockPath = directory.toRealPath().resolve(id + ".lock");
            if (!ACTIVE_LOCKS.add(lockPath)) throw new Failure("该执行图仍在运行", null);
            try {
                FileChannel channel = FileChannel.open(lockPath, CREATE, WRITE, LinkOption.NOFOLLOW_LINKS);
                try {
                    FileLock lock = channel.tryLock();
                    if (lock == null) throw new Failure("该执行图仍在运行", null);
                    return new Run(channel, lock, lockPath);
                } catch (IOException | RuntimeException e) {
                    channel.close();
                    if (e instanceof OverlappingFileLockException) throw new Failure("该执行图仍在运行", e);
                    throw e;
                }
            } catch (IOException | RuntimeException e) {
                ACTIVE_LOCKS.remove(lockPath);
                throw e;
            }
        } catch (IOException e) {
            throw new Failure("无法锁定执行图 " + id, e);
        }
    }

    private Path path(String id) {
        if (id == null || !id.matches("graph_[0-9a-f]{32}")) {
            throw new Failure("执行图 ID 无效", null);
        }
        return directory.resolve(id + ".json");
    }

    private static void validate(List<Node> nodes) {
        Map<String, Integer> incoming = new HashMap<>();
        Map<String, List<String>> children = new HashMap<>();
        for (Node node : nodes) {
            if (node.id().isBlank() || incoming.putIfAbsent(node.id(), node.dependencies().size()) != null) {
                throw new IllegalArgumentException("执行图包含无效或重复的节点 ID");
            }
            node.dependencies().forEach(dep -> children.computeIfAbsent(dep, key -> new java.util.ArrayList<>()).add(node.id()));
        }
        ArrayDeque<String> ready = new ArrayDeque<>();
        incoming.forEach((id, count) -> { if (count == 0) ready.add(id); });
        int visited = 0;
        while (!ready.isEmpty()) {
            visited++;
            for (String child : children.getOrDefault(ready.remove(), List.of())) {
                if (incoming.merge(child, -1, Integer::sum) == 0) ready.add(child);
            }
        }
        if (nodes.isEmpty() || visited != nodes.size()) {
            throw new IllegalArgumentException("执行图缺少节点、含未知依赖或存在循环");
        }
    }

    public final class Run implements AutoCloseable {
        private final FileChannel channel;
        private final FileLock lock;
        private final Path lockPath;
        private Snapshot snapshot;
        private boolean closed;
        private Failure failure;

        private Run(FileChannel channel, FileLock lock, Path lockPath) {
            this.channel = channel;
            this.lock = lock;
            this.lockPath = lockPath;
        }

        public synchronized Snapshot snapshot() {
            return snapshot;
        }

        public synchronized void replace(Definition graph) {
            save(new Snapshot(snapshot.id(), snapshot.mode(), graph, false, null, System.currentTimeMillis()));
        }

        public synchronized void startNode(String id) {
            changeNode(id, Status.PENDING, Status.RUNNING, null);
        }

        public synchronized void settleNode(String id, Status status, String result) {
            if (status != Status.COMPLETED && status != Status.FAILED) {
                throw new IllegalArgumentException("无效的节点执行结果");
            }
            changeNode(id, Status.RUNNING, status, result);
        }

        private void changeNode(String id, Status expected, Status next, String result) {
            List<Node> nodes = new java.util.ArrayList<>(snapshot.definition().nodes());
            for (int i = 0; i < nodes.size(); i++) {
                Node node = nodes.get(i);
                if (!node.id().equals(id)) continue;
                if (node.status() != expected) throw new Failure("节点状态已变更：" + id, null);
                nodes.set(i, node.withStatus(next, result));
                replace(snapshot.definition().withNodes(nodes));
                return;
            }
            throw new Failure("执行图中没有该节点：" + id, null);
        }

        public synchronized void finish(String result) {
            var graph = snapshot.definition();
            if (graph.nodes().stream().anyMatch(node -> node.status() == Status.RUNNING)) return;
            var settled = graph.withNodes(graph.nodes().stream().map(node -> node.status() == Status.PENDING
                    ? node.withStatus(Status.SKIPPED, null) : node).toList());
            save(new Snapshot(snapshot.id(), snapshot.mode(), settled, true, result, System.currentTimeMillis()));
        }

        private void save(Snapshot next) {
            if (closed) throw new Failure("执行图已停止", null);
            if (failure != null) throw failure;
            if (snapshot != null && snapshot.finished()) throw new Failure("执行图已结束", null);
            Path temp = null;
            try {
                temp = Files.createTempFile(directory, next.id(), ".tmp");
                try (FileChannel out = FileChannel.open(temp, WRITE)) {
                    ByteBuffer data = ByteBuffer.wrap(JSON.writeValueAsBytes(next));
                    while (data.hasRemaining()) out.write(data);
                    out.force(true);
                }
                Files.move(temp, path(next.id()), ATOMIC_MOVE, REPLACE_EXISTING);
                snapshot = next;
            } catch (IOException e) {
                failure = new Failure("执行图检查点写入失败，已停止继续执行", e);
                throw failure;
            } finally {
                if (temp != null) {
                    try { Files.deleteIfExists(temp); } catch (IOException ignored) {}
                }
            }
        }

        @Override
        public synchronized void close() {
            if (closed) return;
            closed = true;
            try {
                try { lock.release(); } finally { channel.close(); }
            } catch (IOException e) {
                throw new Failure("无法释放执行图锁", e);
            } finally {
                ACTIVE_LOCKS.remove(lockPath);
            }
        }
    }
}
