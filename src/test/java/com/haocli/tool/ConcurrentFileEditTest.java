package com.haocli.tool;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * Plan 的并行任务和 Team 的并行 worker 各用一个 ToolRegistry，可能同时改同一个文件。
 * edit_file 是“读整个文件 → 替换 → 写回整个文件”，以前没有锁，后写的会把先写的悄悄盖掉
 * （修复前这个测试在本机几乎每轮都丢更新）。
 */
class ConcurrentFileEditTest {
    private static final int WORKERS = 8;
    private static final int ROUNDS = 10;

    @TempDir
    Path projectRoot;

    @Test
    void parallelEditsOfDifferentLinesInTheSameFileAreAllKept() throws Exception {
        List<ToolRegistry> registries = new ArrayList<>();
        for (int i = 0; i < WORKERS; i++) {
            ToolRegistry registry = new ToolRegistry();
            registry.setProjectPath(projectRoot.toString());
            registries.add(registry);
        }
        Path file = projectRoot.resolve("Shared.java");
        ExecutorService pool = Executors.newFixedThreadPool(WORKERS);
        try {
            for (int round = 0; round < ROUNDS; round++) {
                StringBuilder initial = new StringBuilder();
                for (int i = 0; i < WORKERS; i++) initial.append("slot").append(i).append(" = r").append(round).append("old;\n");
                Files.writeString(file, initial.toString());
                CyclicBarrier start = new CyclicBarrier(WORKERS);
                List<Future<String>> results = new ArrayList<>();
                for (int i = 0; i < WORKERS; i++) {
                    int worker = i;
                    int currentRound = round;
                    results.add(pool.submit(() -> {
                        start.await(10, TimeUnit.SECONDS);
                        return registries.get(worker).executeTool("edit_file", "{\"path\":\"Shared.java\","
                                + "\"old_text\":\"slot" + worker + " = r" + currentRound + "old;\","
                                + "\"new_text\":\"slot" + worker + " = r" + currentRound + "new;\"}");
                    }));
                }
                for (Future<String> result : results) {
                    String text = result.get(30, TimeUnit.SECONDS);
                    assertTrue(text.contains("文件已编辑"), text);
                }
                String after = Files.readString(file);
                for (int i = 0; i < WORKERS; i++) {
                    assertTrue(after.contains("slot" + i + " = r" + round + "new;"),
                            "第 " + round + " 轮 worker " + i + " 的修改丢了:\n" + after);
                }
            }
            assertFalse(ToolRegistry.hasFileWriteLock(file.toRealPath()), "用完的文件锁从表里移除");
        } finally {
            pool.shutdownNow();
        }
    }

    @Test
    void editInterruptedWhileWaitingForTheLockIsCancelledAndLeavesNothingPending() throws Exception {
        Path file = projectRoot.resolve("B.java");
        Files.writeString(file, "x = 1;\n");
        String args = "{\"path\":\"B.java\",\"old_text\":\"x = 1;\",\"new_text\":\"x = 2;\"}";

        String[] result = runWhileLockIsHeld(file, args, "edit_file", Thread::interrupt, null);

        assertTrue(result[0].contains("取消"), result[0]);
        assertEquals("true", result[1], "中断标志不能丢");
        assertEquals("x = 1;\n", Files.readString(file), "取消时不改文件");
        assertTrue(registry().executeTool("edit_file", args).contains("文件已编辑"), "没有留下待核实记录，同样的操作能重试");
    }

    @Test
    void writeInterruptedWhileWaitingForTheLockIsCancelledAndLeavesNothingPending() throws Exception {
        Path file = projectRoot.resolve("C.txt");
        Files.writeString(file, "old");
        String args = "{\"path\":\"C.txt\",\"content\":\"new\"}";

        String[] result = runWhileLockIsHeld(file, args, "write_file", Thread::interrupt, null);

        assertTrue(result[0].contains("取消"), result[0]);
        assertEquals("true", result[1], "中断标志不能丢");
        assertEquals("old", Files.readString(file), "取消时不改文件");
        assertTrue(registry().executeTool("write_file", args).contains("文件已写入"), "没有留下待核实记录，同样的操作能重试");
    }

    @Test
    void writeCancelledWhileWaitingIsNotWrittenAfterTheLockIsReleased() throws Exception {
        Path file = projectRoot.resolve("D.txt");
        Files.writeString(file, "old");
        String args = "{\"path\":\"D.txt\",\"content\":\"new\"}";
        com.haocli.runtime.CancellationToken token = new com.haocli.runtime.CancellationToken();

        // 取消只设标记、不中断线程：拿到锁之后必须再看一次
        String[] result = runWhileLockIsHeld(file, args, "write_file", worker -> token.cancel(), token);

        assertTrue(result[0].contains("取消"), result[0]);
        assertEquals("old", Files.readString(file), "等锁期间取消，拿到锁后也不能写");
        assertTrue(registry().executeTool("write_file", args).contains("文件已写入"), "没有留下待核实记录");
    }

    /**
     * 另一个线程先拿住文件锁，工具调用在等锁时执行 onWaiting（中断或取消），然后放锁。
     * 返回 {工具结果, 工具线程结束时的中断标志}。
     */
    private String[] runWhileLockIsHeld(Path file, String args, String tool,
                                        java.util.function.Consumer<Thread> onWaiting,
                                        com.haocli.runtime.CancellationToken token) throws Exception {
        java.util.concurrent.CountDownLatch held = new java.util.concurrent.CountDownLatch(1);
        java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
        Thread holder = new Thread(() -> {
            try {
                ToolRegistry.withFileWriteLock(file.toRealPath(), () -> {
                    held.countDown();
                    release.await(10, TimeUnit.SECONDS);
                    return null;
                });
            } catch (Exception e) {
                throw new IllegalStateException(e);
            }
        });
        holder.start();
        assertTrue(held.await(5, TimeUnit.SECONDS));
        ToolRegistry registry = registry();
        String[] out = new String[2];
        Thread worker = new Thread(() -> {
            if (token != null) com.haocli.runtime.CancellationContext.startIsolatedRun(token);
            out[0] = registry.executeTool(tool, args);
            out[1] = String.valueOf(Thread.currentThread().isInterrupted());
        });
        worker.start();
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (worker.getState() != Thread.State.WAITING && System.nanoTime() < deadline) {
            Thread.onSpinWait();
        }
        assertEquals(Thread.State.WAITING, worker.getState(), "工具调用应当在等文件锁");
        onWaiting.accept(worker);
        release.countDown();
        worker.join(10_000);
        holder.join(10_000);
        return out;
    }

    private ToolRegistry registry() {
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(projectRoot.toString());
        return registry;
    }

    @Test
    void editStillFailsCleanlyWhenTheTextIsGone() throws Exception {
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(projectRoot.toString());
        Files.writeString(projectRoot.resolve("A.java"), "x = 2;\n");

        String result = registry.executeTool("edit_file",
                "{\"path\":\"A.java\",\"old_text\":\"x = 1;\",\"new_text\":\"x = 3;\"}");

        assertTrue(result.contains("工具执行失败"), result);
        assertEquals("x = 2;\n", Files.readString(projectRoot.resolve("A.java")), "原文不在时不改文件");
    }
}
