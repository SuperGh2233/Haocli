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
    void cancelledWhileWaitingIsReportedAsCancelledAndKeepsTheInterruptFlag() throws Exception {
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(projectRoot.toString());
        Files.writeString(projectRoot.resolve("B.java"), "x = 1;\n");

        Thread.currentThread().interrupt();
        String result;
        boolean stillInterrupted;
        try {
            result = registry.executeTool("edit_file",
                    "{\"path\":\"B.java\",\"old_text\":\"x = 1;\",\"new_text\":\"x = 2;\"}");
        } finally {
            stillInterrupted = Thread.interrupted();
        }

        assertTrue(stillInterrupted, "中断标志不能丢");
        assertTrue(result.contains("取消"), result);
        assertEquals("x = 1;\n", Files.readString(projectRoot.resolve("B.java")), "取消时不改文件");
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
