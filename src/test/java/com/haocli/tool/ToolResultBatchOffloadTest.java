package com.haocli.tool;

import com.haocli.memory.MemoryEntry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 第 1 层的整批上限和非 ASCII 预览。单条阈值按字符算，中文 3 万字符约合 2 万 Token：一批几条都不到单条阈值，
 * 合计却能超过小窗口的预算（2026-12-21 离线复现：32K 预算下 8 条 3 万汉字的结果，第 4 层保留 2 条后仍有 4 万 Token）。
 */
class ToolResultBatchOffloadTest {
    private static final Pattern FILE_LINE = Pattern.compile("文件: (\\S+)");
    private static final String EMOJI = "😀";

    @TempDir
    Path projectRoot;

    @AfterEach
    void clearProperty() {
        System.clearProperty(ToolResultOffloader.BATCH_MAX_TOKENS_PROPERTY);
    }

    @Test
    void previewNeverSplitsASurrogatePair() throws Exception {
        ToolResultOffloader offloader = new ToolResultOffloader(projectRoot, true, 5_000);
        // 开头预览截在第 2,000 个字符、结尾预览从倒数第 800 个字符起，两处都正好落在表情符号中间。
        String content = "a".repeat(1_999) + EMOJI + "汉".repeat(6_000) + EMOJI + "b".repeat(799);

        String summary = offloader.offloadIfOversized("grep_code", "{}", content);

        assertTrue(summary.startsWith(ToolResultOffloader.OFFLOAD_MARKER), summary.substring(0, 80));
        assertNoLoneSurrogate(summary);
        assertEquals(content, Files.readString(projectRoot.resolve(filePath(summary))), "落盘文件保留完整的非 ASCII 正文");
    }

    @Test
    void batchLimitIsOffByDefault() {
        ToolResultOffloader configured = ToolResultOffloader.fromConfiguration(projectRoot);
        assertEquals(0, configured.batchMaxTokens());
        List<String> contents = cjkBatch(8);

        assertSame(contents, configured.offloadBatchIfOversized(names(8), args(8), contents),
                "默认不限制，整批原样返回");
    }

    @Test
    void batchLimitComesFromConfiguration() {
        System.setProperty(ToolResultOffloader.BATCH_MAX_TOKENS_PROPERTY, "16000");

        assertEquals(16_000, ToolResultOffloader.fromConfiguration(projectRoot).batchMaxTokens());
    }

    @Test
    void oversizedBatchOffloadsLargestResultsFirstAndKeepsOrderAndFullText() throws Exception {
        // 每条约 2 万 Token；落盘后的摘要带 2,000 字符开头预览，中文约 1,900 Token。
        ToolResultOffloader offloader = new ToolResultOffloader(projectRoot, true, 32_000, 40_000);
        List<String> contents = cjkBatch(8);
        contents.add("small result");
        int before = total(contents);
        assertTrue(before > 100_000, "复现条件：每条都不到单条阈值，合计远超上限");

        List<String> out = offloader.offloadBatchIfOversized(names(9), args(9), contents);

        assertEquals(contents.size(), out.size(), "结果条数不变，调用和结果仍一一对应");
        assertTrue(total(out) <= 40_000, "合计回到上限以内: " + total(out));
        assertEquals("small result", out.get(8), "小结果不动");
        assertTrue(out.get(7).startsWith(ToolResultOffloader.OFFLOAD_MARKER), "最大的一条（最后一条）先落盘");
        int offloaded = 0;
        for (int i = 0; i < 8; i++) {
            if (out.get(i).startsWith(ToolResultOffloader.OFFLOAD_MARKER)) {
                offloaded++;
                assertTrue(out.get(i).contains("tool: read_file"));
                assertNoLoneSurrogate(out.get(i));
                assertEquals(contents.get(i), Files.readString(projectRoot.resolve(filePath(out.get(i)))),
                        "第 " + i + " 条的完整正文可以读回");
            } else {
                assertEquals(contents.get(i), out.get(i), "没落盘的结果原样保留");
            }
        }
        assertTrue(offloaded >= 1 && offloaded < 8, "只落盘必要的几条: " + offloaded);
    }

    @Test
    void sameInputGivesTheSameChoice() {
        List<String> contents = cjkBatch(6);
        List<Boolean> first = offloadedFlags(new ToolResultOffloader(projectRoot, true, 32_000, 30_000)
                .offloadBatchIfOversized(names(6), args(6), contents));
        List<Boolean> second = offloadedFlags(new ToolResultOffloader(projectRoot, true, 32_000, 30_000)
                .offloadBatchIfOversized(names(6), args(6), contents));

        assertEquals(first, second, "选哪几条落盘只取决于输入，前缀缓存才稳定");
    }

    @Test
    void batchLimitNeverReoffloadsReadBackOrAlreadyOffloadedResults() {
        ToolResultOffloader offloader = new ToolResultOffloader(projectRoot, true, 32_000, 1_000);
        String readBack = "汉".repeat(20_000);
        String alreadyOffloaded = offloader.offload("grep_code", "x".repeat(40_000), 0);
        List<String> contents = List.of(readBack, alreadyOffloaded);
        List<String> names = List.of("read_file", "grep_code");
        List<String> arguments = List.of("{\"path\":\".haocli/tool-outputs/s/001-grep_code.txt\",\"offset\":1}", "{}");

        assertSame(contents, offloader.offloadBatchIfOversized(names, arguments, contents),
                "读回落盘文件、已经落过盘的结果都不再处理，避免循环");
    }

    @Test
    void registryKeepsIdsAndMetadataWhenTheBatchIsOffloaded() {
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(projectRoot.toString());
        registry.setToolResultOffloader(new ToolResultOffloader(projectRoot, true, 32_000, 15_000));
        List<ToolRegistry.ToolExecutionResult> batch = new ArrayList<>();
        List<String> contents = cjkBatch(4);
        for (int i = 0; i < contents.size(); i++) {
            batch.add(new ToolRegistry.ToolExecutionResult("c" + i, "web_fetch", "{}", contents.get(i), 3, false,
                    List.of(), true, List.of("https://example.com/" + i)));
        }

        List<ToolRegistry.ToolExecutionResult> out = registry.offloadBatchForContext(batch);

        assertEquals(4, out.size());
        for (int i = 0; i < 4; i++) {
            assertEquals("c" + i, out.get(i).id());
            assertEquals(List.of("https://example.com/" + i), out.get(i).discoveredUrls());
            assertTrue(out.get(i).successful());
        }
        assertTrue(out.stream().anyMatch(r -> r.result().startsWith(ToolResultOffloader.OFFLOAD_MARKER)));

        registry.setToolResultOffloader(new ToolResultOffloader(projectRoot, true, 32_000));
        assertSame(batch, registry.offloadBatchForContext(batch), "上限为 0 时整批原样返回");
    }

    @Test
    void aResultWhoseSummaryIsNotSmallerIsSkippedAndTheRestAreStillOffloaded() {
        ToolResultOffloader offloader = new ToolResultOffloader(projectRoot, true, 32_000, 2_000);
        // 2,050 个汉字约 1,367 Token，是最大的一条；摘要带 2,000 字开头预览和说明，反而不比原文小。
        String notShrinkable = "汉".repeat(2_050);
        // 5,000 个英文字符约 1,250 Token；摘要只留首尾预览，能明显变小。
        String shrinkable = "a".repeat(5_000);
        List<String> contents = List.of(notShrinkable, shrinkable);

        List<String> out = offloader.offloadBatchIfOversized(names(2), args(2), contents);

        assertEquals(notShrinkable, out.get(0), "摘要不比原文小的那条保持原样");
        try (var files = Files.list(projectRoot.resolve(offloader.sessionDirectory()))) {
            assertEquals(1, files.count(), "跳过的那条不写盘，只有真正落盘的一条留下文件");
        } catch (java.io.IOException e) {
            throw new AssertionError(e);
        }
        assertTrue(out.get(1).startsWith(ToolResultOffloader.OFFLOAD_MARKER),
                "跳过它之后继续处理下一条（以前会直接退出，整批都不处理）");
    }

    /** 每条 3 万字符左右的中文（不到 32,000 字符的单条阈值），越往后越大，末尾带一个表情符号。 */
    private static List<String> cjkBatch(int count) {
        List<String> contents = new ArrayList<>();
        for (int i = 0; i < count; i++) {
            contents.add("第" + i + "条\n" + "汉".repeat(29_000 + i * 100) + EMOJI);
        }
        return contents;
    }

    private static List<String> names(int count) {
        List<String> names = new ArrayList<>();
        for (int i = 0; i < count; i++) names.add("read_file");
        return names;
    }

    private static List<String> args(int count) {
        List<String> args = new ArrayList<>();
        for (int i = 0; i < count; i++) args.add("{\"path\":\"src/F" + i + ".java\"}");
        return args;
    }

    private static int total(List<String> contents) {
        return contents.stream().mapToInt(MemoryEntry::estimateTokens).sum();
    }

    private static List<Boolean> offloadedFlags(List<String> contents) {
        return contents.stream().map(c -> c.startsWith(ToolResultOffloader.OFFLOAD_MARKER)).toList();
    }

    private static void assertNoLoneSurrogate(String text) {
        for (int i = 0; i < text.length(); i++) {
            char c = text.charAt(i);
            if (Character.isHighSurrogate(c)) {
                assertTrue(i + 1 < text.length() && Character.isLowSurrogate(text.charAt(i + 1)),
                        "第 " + i + " 位是半个表情符号");
                i++;
            } else {
                assertFalse(Character.isLowSurrogate(c), "第 " + i + " 位是半个表情符号");
            }
        }
    }

    private static String filePath(String summary) {
        Matcher matcher = FILE_LINE.matcher(summary);
        assertTrue(matcher.find(), summary);
        return matcher.group(1);
    }
}
