package com.haocli.memory;

import com.haocli.llm.LlmClient;
import com.haocli.llm.LlmClient.ContentPart;
import com.haocli.llm.LlmClient.Message;
import com.haocli.lsp.LspDiagnostic;
import com.haocli.lsp.LspDiagnosticFormatter;
import com.haocli.lsp.LspSeverity;
import com.haocli.testing.ScriptedLlmClient;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.stream.IntStream;

import static com.haocli.testing.ToolProtocolAssertions.assertToolCallsPaired;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 压缩之后，用户这一轮说的话和最后一批工具调用原样还在，不管中间夹了诊断、图片还是补充的话。 */
class CompactionKeepsUserWordsTest {
    private static final Message REQUEST = Message.user("把登录接口改成返回 Result，别动数据库");
    private static final Message EXTRA = Message.user("顺便把测试补上");
    private static final int BUDGET = 3_000;
    /** 重建后开头固定是 [system][摘要][确认]。 */
    private static final int HEADER = 3;

    private final ScriptedLlmClient llm = ScriptedLlmClient.of(summary(), summary());
    private final ConversationHistoryCompactor compactor = new ConversationHistoryCompactor(llm);
    private int calls;

    @Test
    void diagnosticsAfterAnEditReplaceNeitherTheRequestNorThatEdit() {
        List<Message> history = conversation(REQUEST);
        addBatches(history, 6);
        history.add(diagnostics());
        List<Message> lastBatch = last(history, 3);

        assertTrue(compactor.compactForRequest(history, BUDGET));

        assertEquals(REQUEST, history.get(HEADER));
        assertEquals(lastBatch, history.subList(HEADER + 1, history.size()));
        assertToolCallsPaired(history);
        assertTrue(summaryInput(1).contains("TOOL: " + InternalUserMessages.LSP_DIAGNOSTICS_MARKER));
        assertFalse(summaryInput(1).contains("USER: " + InternalUserMessages.LSP_DIAGNOSTICS_MARKER),
                "诊断里的“请优先修复”不能记成用户要求");
    }

    @Test
    void olderDiagnosticsGoToTheSummary() {
        List<Message> history = conversation(REQUEST);
        addBatches(history, 3);
        history.add(diagnostics());
        addBatches(history, 3);
        List<Message> lastBatch = last(history, 2);

        assertTrue(compactor.compactForRequest(history, BUDGET));

        assertEquals(REQUEST, history.get(HEADER));
        assertEquals(lastBatch, history.subList(HEADER + 1, history.size()));
    }

    @Test
    void imagesStayWithTheBatchThatReturnedThem() {
        List<Message> history = conversation(REQUEST);
        addBatches(history, 6);
        history.add(image(1));
        history.add(image(2));
        List<Message> lastBatch = last(history, 4);

        assertTrue(compactor.compactForRequest(history, BUDGET));

        assertEquals(REQUEST, history.get(HEADER));
        assertEquals(lastBatch, history.subList(HEADER + 1, history.size()), "这些图模型还没看过，要连同结果一起留");
    }

    @Test
    void whenTheLastBatchAloneDoesNotFitOnlyItsLastImageStays() {
        for (int earlierBatches : new int[]{0, 2}) {
            List<Message> history = conversation(REQUEST);
            addBatches(history, earlierBatches);
            addBatch(history, 4 * BUDGET);
            IntStream.rangeClosed(1, 3).forEach(i -> history.add(image(i)));

            assertTrue(compactor.compactForRequest(history, BUDGET), "前面有 " + earlierBatches + " 批");

            assertEquals(List.of(REQUEST, image(3)), history.subList(HEADER, history.size()));
        }
    }

    @Test
    void whatTheUserAddsMidTurnKeepsTheOriginalRequestAcrossCompactions() {
        Message memory = Message.user(InternalUserMessages.MEMORY_CONTEXT_MARKER + "\n长期记忆");
        List<Message> history = conversation(REQUEST);
        history.add(memory);
        addBatches(history, 3);
        history.add(EXTRA);
        addBatches(history, 3);
        List<Message> lastBatch = last(history, 2);

        assertTrue(compactor.compactForRequest(history, BUDGET));
        assertEquals(List.of(REQUEST, memory, EXTRA), history.subList(HEADER, HEADER + 3));
        assertEquals(lastBatch, history.subList(HEADER + 3, history.size()));

        addBatches(history, 6);
        assertTrue(compactor.compactForRequest(history, BUDGET));
        assertEquals(List.of(REQUEST, memory, EXTRA), history.subList(HEADER, HEADER + 3), "同一轮里压缩第二次也一样");
        assertEquals(HEADER + 5, history.size(), "上一次的摘要不重复留");
    }

    @Test
    void anAnsweredTurnIsLeftToTheSummary() {
        List<Message> history = conversation(Message.user("先看看登录接口"));
        addBatches(history, 2);
        history.add(Message.assistant("看完了"));
        history.add(REQUEST);
        addBatches(history, 4);

        assertTrue(compactor.compactForRequest(history, BUDGET));

        assertEquals(REQUEST, history.get(HEADER));
        assertTrue(summaryInput(1).contains("USER: 先看看登录接口"));
        assertFalse(history.contains(Message.user("先看看登录接口")));
    }

    @Test
    void notesAddedAfterEveryBatchCannotPileUp() {
        List<Message> history = conversation(REQUEST);
        for (int i = 0; i < 40; i++) {
            addBatch(history, 400);
            history.add(Message.user("备注 " + i + " " + "n".repeat(400)));
        }
        List<Message> lastBatch = last(history, 3);

        assertTrue(compactor.compactForRequest(history, BUDGET));

        assertEquals(REQUEST, history.get(HEADER), "最初的要求不占备注的额度");
        List<Message> notes = history.subList(HEADER + 1, history.size() - 3);
        assertFalse(notes.isEmpty());
        assertTrue(TokenBudget.estimateMessagesTokens(notes) <= BUDGET / 4);
        assertTrue(notes.get(notes.size() - 1).content().startsWith("备注 38 "), "留下的是最新的几条");
        assertEquals(lastBatch, last(history, 3));
    }

    @Test
    void manualCompactionKeepsTheWholeLastTurn() {
        List<Message> history = conversation(Message.user("先看看登录接口"));
        history.add(Message.assistant("看完了 " + "a".repeat(4_000)));
        history.add(REQUEST);
        addBatches(history, 1);
        history.add(diagnostics());
        history.add(Message.assistant("改好了"));
        List<Message> lastTurn = last(history, 5);

        assertTrue(compactor.compactNow(history));
        assertEquals(lastTurn, history.subList(HEADER, history.size()));

        List<Message> withExtra = conversation(REQUEST);
        addBatches(withExtra, 3);
        withExtra.add(EXTRA);
        withExtra.add(Message.assistant("改好了"));
        assertTrue(compactor.compactNow(withExtra));
        assertEquals(List.of(REQUEST, EXTRA), withExtra.subList(HEADER, HEADER + 2));
    }

    @Test
    void manualCompactionDoesNotCountTheBudgetInstructionAsARound() {
        List<Message> history = conversation(REQUEST);
        addBatches(history, 3);
        history.add(Message.user(InternalUserMessages.BUDGET_FINALIZATION_PREFIX + "达到轮数上限。\n不要再调用任何工具。"));
        history.add(Message.assistant("部分完成"));
        List<Message> before = List.copyOf(history);

        assertFalse(compactor.compactNow(history), "只有一轮，没有更早的内容可摘");
        assertEquals(before, history);
    }

    private static List<Message> conversation(Message first) {
        return new ArrayList<>(List.of(Message.system("system"), first));
    }

    private void addBatches(List<Message> history, int count) {
        for (int i = 0; i < count; i++) addBatch(history, 3_000);
    }

    private void addBatch(List<Message> history, int resultChars) {
        String id = "c" + calls++;
        history.add(Message.assistant("", List.of(ScriptedLlmClient.call(id, "edit_file", "{\"path\":\"a\"}"))));
        history.add(Message.tool(id, id + " " + "r".repeat(resultChars)));
    }

    private static Message diagnostics() {
        return Message.user(LspDiagnosticFormatter.format(List.of(
                new LspDiagnostic(LspSeverity.ERROR, "Login.java", 3, 1, "cannot find symbol", "javac"))).promptText());
    }

    private static Message image(int n) {
        return Message.user(List.of(ContentPart.text(InternalUserMessages.TOOL_IMAGE_MARKER + "\n工具 shot" + n + " 返回了图片内容"),
                ContentPart.imageBase64("A".repeat(400), "image/png")));
    }

    private static List<Message> last(List<Message> history, int count) {
        return List.copyOf(history.subList(history.size() - count, history.size()));
    }

    private String summaryInput(int request) {
        return llm.request(request).get(1).content();
    }

    private static LlmClient.ChatResponse summary() {
        return ScriptedLlmClient.answer("""
                ## 当前目标与成功条件
                继续
                ## 用户要求与已确认决定
                无
                ## 已完成工作及证据
                改过文件
                ## 未解决问题与下一步
                无""");
    }
}
