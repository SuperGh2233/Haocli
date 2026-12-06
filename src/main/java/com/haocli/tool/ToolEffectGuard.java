package com.haocli.tool;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.node.JsonNodeFactory;

import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.HexFormat;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** Records a potentially mutating invocation before dispatch. A process exit leaves its marker behind. */
final class ToolEffectGuard {
    private static final Object MUTATIONS = new Object();
    // Avoid opening a second channel to a locked file in this JVM. On some
    // systems closing that channel would release this process's original lock.
    private static final Map<Path, String> ACTIVE = new HashMap<>();
    private static final String SUFFIX = ".pending";
    private final Path root;

    ToolEffectGuard(Path auditDir) {
        root = auditDir.resolve("tool-recovery");
    }

    String operationId(String name, JsonNode args) {
        String payload = "execute_command".equals(name) && args.path("command").isTextual()
                ? args.path("command").textValue().trim()
                : ordered(args).toString();
        return hash(name + "\0" + payload);
    }

    Attempt begin(Path project, String id, String tool) throws IOException {
        Path directory = directory(project);
        return mutate(directory, () -> {
            Path marker = directory.toRealPath().resolve(id + SUFFIX);
            if (Files.exists(marker, LinkOption.NOFOLLOW_LINKS)) {
                return null;
            }
            FileChannel channel = FileChannel.open(marker, StandardOpenOption.CREATE_NEW,
                    StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
            try {
                channel.lock();
                String safeName = tool.replaceAll("[^a-zA-Z0-9_.:-]", "_");
                ByteBuffer name = StandardCharsets.UTF_8.encode(safeName);
                while (name.hasRemaining()) {
                    channel.write(name);
                }
                channel.force(true);
                ACTIVE.put(marker, safeName);
                return new Attempt(marker, channel);
            } catch (IOException | RuntimeException e) {
                channel.close();
                throw e;
            }
        });
    }

    String list(Path project) throws IOException {
        Path directory = directory(project);
        if (Files.notExists(directory)) {
            return "当前项目没有待核实的工具操作。";
        }
        return mutate(directory, () -> {
            List<Path> markers;
            try (var files = Files.list(directory.toRealPath())) {
                markers = files.filter(path -> path.getFileName().toString().matches("[0-9a-f]{64}\\.pending"))
                        .sorted().toList();
            }
            if (markers.isEmpty()) {
                return "当前项目没有待核实的工具操作。";
            }
            StringBuilder out = new StringBuilder("可能仍在执行或需要核实的工具操作\n");
            for (Path marker : markers) {
                out.append(marker.getFileName().toString(), 0, 64).append(' ');
                if (ACTIVE.containsKey(marker)) {
                    out.append(ACTIVE.get(marker)).append(' ');
                } else if (Files.isRegularFile(marker, LinkOption.NOFOLLOW_LINKS) && Files.size(marker) <= 256) {
                    out.append(Files.readString(marker).replaceAll("[^a-zA-Z0-9_.:-]", "_")).append(' ');
                }
                out.append(Files.getLastModifiedTime(marker, LinkOption.NOFOLLOW_LINKS).toInstant()).append('\n');
            }
            return out.toString().stripTrailing();
        });
    }

    String resolve(Path project, String id) throws IOException {
        if (!id.matches("[0-9a-f]{64}")) {
            return "操作 ID 应为 64 位小写十六进制字符串。可用 /audit pending 查看。";
        }
        Path directory = directory(project);
        if (Files.notExists(directory)) {
            return "当前项目没有这条待核实记录。";
        }
        return mutate(directory, () -> {
            Path marker = directory.toRealPath().resolve(id + SUFFIX);
            if (Files.notExists(marker, LinkOption.NOFOLLOW_LINKS)) {
                return "当前项目没有这条待核实记录。";
            }
            if (ACTIVE.containsKey(marker)) {
                return "该操作仍在执行。等执行结束后再核实。";
            }
            try (FileChannel channel = FileChannel.open(marker, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS)) {
                try (FileLock lock = channel.tryLock()) {
                    if (lock == null) {
                        return "该操作仍在执行。等执行结束后再核实。";
                    }
                }
            } catch (OverlappingFileLockException e) {
                return "该操作仍在执行。等执行结束后再核实。";
            }
            Files.delete(marker);
            return "已解除重复执行限制。";
        });
    }

    private Path directory(Path project) {
        return root.resolve(hash(project.toString()));
    }

    @FunctionalInterface
    private interface Mutation<T> {
        T run() throws IOException;
    }

    private static <T> T mutate(Path directory, Mutation<T> operation) throws IOException {
        synchronized (MUTATIONS) {
            Files.createDirectories(directory);
            try (FileChannel channel = FileChannel.open(directory.resolve("state.lock"),
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE, LinkOption.NOFOLLOW_LINKS);
                 FileLock ignored = channel.lock()) {
                return operation.run();
            }
        }
    }

    static final class Attempt implements AutoCloseable {
        private final Path marker;
        private final FileChannel channel;
        private boolean complete;

        private Attempt(Path marker, FileChannel channel) {
            this.marker = marker;
            this.channel = channel;
        }

        void complete() {
            complete = true;
        }

        @Override
        public void close() throws IOException {
            synchronized (MUTATIONS) {
                try {
                    if (complete) {
                        mutate(marker.getParent(), () -> {
                            channel.close();
                            Files.delete(marker);
                            return null;
                        });
                    }
                } finally {
                    ACTIVE.remove(marker);
                    channel.close();
                }
            }
        }
    }

    private static JsonNode ordered(JsonNode node) {
        if (node.isObject()) {
            Map<String, JsonNode> fields = new TreeMap<>();
            node.fields().forEachRemaining(field -> fields.put(field.getKey(), field.getValue()));
            var object = JsonNodeFactory.instance.objectNode();
            fields.forEach((name, value) -> object.set(name, ordered(value)));
            return object;
        }
        if (node.isArray()) {
            var array = JsonNodeFactory.instance.arrayNode();
            node.forEach(value -> array.add(ordered(value)));
            return array;
        }
        return node;
    }

    private static String hash(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("SHA-256 unavailable", e);
        }
    }
}
