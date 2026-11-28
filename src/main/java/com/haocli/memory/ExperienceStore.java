package com.haocli.memory;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.PosixFilePermissions;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Supplier;

/**
 * 经验候选暂存区：第一阶段的产物先落在这里，第二阶段整合时才进长期记忆。
 *
 * <ul>
 *   <li>{@code candidates.jsonl}：所有候选，带来源会话和证据行号</li>
 *   <li>{@code processed.json}：每个会话提炼时的会话文件大小；大小不变就不再提炼（不重复花钱），
 *       会话之后又继续了（文件变大）就重新提炼并替换这个会话的旧候选</li>
 *   <li>{@code promoted.json}：整合进长期记忆的条目 id；条目后来不见了说明用户删掉或替换了，不再写回</li>
 *   <li>{@code skill-drafts/}：反复出现的有效步骤整理成的 Skill 草稿，不会自动启用</li>
 * </ul>
 *
 * <p>内容来自会话原文，文件只给当前用户读写；整个整合过程持有跨进程文件锁。</p>
 */
final class ExperienceStore {
    private static final ObjectMapper JSON = new ObjectMapper()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES);
    private static final String CANDIDATES = "candidates.jsonl";
    private static final String PROCESSED = "processed.json";
    private static final String PROMOTED = "promoted.json";
    private static final String LOCK = "experience.lock";
    private static final Map<Path, ReentrantLock> PROCESS_LOCKS = new ConcurrentHashMap<>();

    private final Path directory;

    ExperienceStore(Path directory) {
        this.directory = Objects.requireNonNull(directory, "directory");
    }

    Path directory() {
        return directory;
    }

    Path skillDraftsDirectory() {
        return directory.resolve("skill-drafts");
    }

    /** 跨进程互斥地执行一次提炼加整合。 */
    <T> T withLock(Supplier<T> action) {
        try {
            ensureDirectory();
            Path lockFile = directory.toRealPath().resolve(LOCK);
            ReentrantLock processLock = PROCESS_LOCKS.computeIfAbsent(lockFile, ignored -> new ReentrantLock());
            processLock.lockInterruptibly();
            try (FileChannel channel = FileChannel.open(lockFile,
                    StandardOpenOption.CREATE, StandardOpenOption.WRITE);
                 FileLock ignored = channel.lock()) {
                return action.get();
            } finally {
                processLock.unlock();
            }
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw new UncheckedIOException(new java.io.InterruptedIOException("等待经验记忆存储锁时被取消"));
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    boolean needsExtraction(String sessionId, long ledgerSize) {
        Long processedSize = readProcessed().get(sessionId);
        return processedSize == null || processedSize != ledgerSize;
    }

    /** 替换这个会话的旧候选，再记下已处理的大小；中途崩溃最多导致下次重新提炼一次。 */
    void record(String sessionId, long ledgerSize, List<ExperienceCandidate> candidates) {
        List<ExperienceCandidate> kept = new ArrayList<>();
        for (ExperienceCandidate existing : readCandidates()) {
            if (!existing.sessionId().equals(sessionId)) {
                kept.add(existing);
            }
        }
        kept.addAll(candidates);
        StringBuilder lines = new StringBuilder();
        for (ExperienceCandidate candidate : kept) {
            lines.append(toJson(candidate)).append('\n');
        }
        writeAtomically(directory.resolve(CANDIDATES), lines.toString());

        Map<String, Long> processed = new LinkedHashMap<>(readProcessed());
        processed.put(sessionId, ledgerSize);
        writeAtomically(directory.resolve(PROCESSED), toJson(processed));
    }

    List<ExperienceCandidate> readCandidates() {
        Path file = directory.resolve(CANDIDATES);
        if (!Files.isRegularFile(file)) {
            return List.of();
        }
        List<ExperienceCandidate> result = new ArrayList<>();
        try {
            for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
                if (line.isBlank()) {
                    continue;
                }
                try {
                    result.add(JSON.readValue(line, ExperienceCandidate.class));
                } catch (IOException ignored) {
                    // 单行损坏不影响其他候选
                }
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
        return result;
    }

    List<ExperienceCandidate> readCandidates(String project) {
        return readCandidates().stream().filter(c -> Objects.equals(c.project(), project)).toList();
    }

    Map<String, Long> readProcessed() {
        Path file = directory.resolve(PROCESSED);
        if (!Files.isRegularFile(file)) {
            return Map.of();
        }
        try {
            return JSON.readValue(file.toFile(), new TypeReference<LinkedHashMap<String, Long>>() { });
        } catch (IOException e) {
            // 损坏时当作都没处理过：最坏是重新提炼一遍，不会丢记忆
            return Map.of();
        }
    }

    Set<String> readPromoted() {
        Path file = directory.resolve(PROMOTED);
        if (!Files.isRegularFile(file)) {
            return Set.of();
        }
        try {
            return JSON.readValue(file.toFile(), new TypeReference<LinkedHashSet<String>>() { });
        } catch (IOException e) {
            return Set.of();
        }
    }

    void addPromoted(Set<String> ids) {
        Set<String> all = new LinkedHashSet<>(readPromoted());
        all.addAll(ids);
        writeAtomically(directory.resolve(PROMOTED), toJson(all));
    }

    void writeDraft(Path file, String content) {
        try {
            Files.createDirectories(file.getParent());
            if (!Files.exists(file)) {
                writeAtomically(file, content);
            }
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }

    private void writeAtomically(Path file, String content) {
        Path temp = null;
        try {
            ensureDirectory();
            temp = Files.createTempFile(file.getParent(), file.getFileName().toString(), ".tmp");
            restrict(temp);
            Files.writeString(temp, content, StandardCharsets.UTF_8);
            try {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING, StandardCopyOption.ATOMIC_MOVE);
            } catch (AtomicMoveNotSupportedException e) {
                Files.move(temp, file, StandardCopyOption.REPLACE_EXISTING);
            }
            temp = null;
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        } finally {
            if (temp != null) {
                try {
                    Files.deleteIfExists(temp);
                } catch (IOException ignored) {
                    // 保留原始写入异常
                }
            }
        }
    }

    private void ensureDirectory() throws IOException {
        if (!Files.isDirectory(directory)) {
            Files.createDirectories(directory);
            try {
                Files.setPosixFilePermissions(directory, PosixFilePermissions.fromString("rwx------"));
            } catch (UnsupportedOperationException ignored) {
                // 非 POSIX 文件系统
            }
        }
    }

    private static void restrict(Path file) throws IOException {
        try {
            Files.setPosixFilePermissions(file, PosixFilePermissions.fromString("rw-------"));
        } catch (UnsupportedOperationException ignored) {
            // 非 POSIX 文件系统
        }
    }

    private static String toJson(Object value) {
        try {
            return JSON.writeValueAsString(value);
        } catch (IOException e) {
            throw new UncheckedIOException(e);
        }
    }
}
