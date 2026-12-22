package com.haocli.agent;

import com.haocli.llm.LlmClient;
import com.haocli.memory.InternalUserMessages;
import com.haocli.tool.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.ArrayList;
import java.util.List;
import java.util.Queue;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

class AgentLspDiagnosticsTest {

    @Test
    void injectsPostEditDiagnosticsBeforeNextLlmCall(@TempDir Path tempDir) {
        LlmClient.ToolCall writeBrokenJava = new LlmClient.ToolCall(
                "call_1",
                new LlmClient.ToolCall.Function(
                        "write_file",
                        "{\"path\":\"Broken.java\",\"content\":\"class Broken {\"}"
                )
        );
        RecordingClient llm = new RecordingClient(List.of(
                new LlmClient.ChatResponse("assistant", "", List.of(writeBrokenJava), 10, 2),
                new LlmClient.ChatResponse("assistant", "已看到诊断。", null, 20, 5)
        ));
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(tempDir.toString());
        Agent agent = new Agent(llm, registry);

        agent.run("写一个有语法问题的 Java 文件");

        assertEquals(2, llm.messagesByCall.size());
        List<LlmClient.Message> secondCallMessages = llm.messagesByCall.get(1);
        assertTrue(secondCallMessages.stream()
                        .filter(message -> "user".equals(message.role()))
                        .anyMatch(message -> message.content().contains("[LSP 诊断注入]")
                                && message.content().contains("Broken.java")
                                && message.content().contains("[error]")),
                "第二轮 LLM 请求前应注入 LSP 诊断");
    }

    /** 最常见的顺序：刚改完 Java 文件，诊断加进对话，上下文正好满了。以前压缩后只剩诊断，要求和这次修改都没了。 */
    @Test
    void compactionRightAfterAnEditKeepsTheRequestAndThatEdit(@TempDir Path tempDir) {
        String request = "把这几个 Java 文件写出来，方法统一返回 Result";
        EditUntilCompactedClient llm = new EditUntilCompactedClient();
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(tempDir.toString());

        new Agent(llm, registry).run(request);

        List<LlmClient.Message> next = llm.firstRequestAfterSummary;
        assertEquals(List.of("system", "user", "assistant", "user", "assistant", "tool", "user"),
                next.stream().map(LlmClient.Message::role).toList());
        assertEquals(request, next.get(3).content(), "摘要后面紧跟用户原话");
        assertTrue(next.get(4).toolCalls().get(0).function().arguments().contains("Broken" + llm.edits + ".java"),
                "刚做完的那次修改原样还在");
        assertTrue(InternalUserMessages.isToolOutput(next.get(6)));
        assertTrue(next.get(6).content().contains("Broken" + llm.edits + ".java"), "它的诊断也还在");
    }

    /** 每次请求都写一个有语法错误的大文件，直到触发摘要；摘要之后收尾。 */
    private static final class EditUntilCompactedClient implements LlmClient {
        private int edits;
        private boolean summarized;
        private List<Message> firstRequestAfterSummary = List.of();

        @Override
        public int maxContextWindow() {
            return 64_000;
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools) throws IOException {
            if (messages.get(0).content().startsWith("你是一个对话摘要助手")) {
                summarized = true;
                return new ChatResponse("assistant", """
                        ## 当前目标与成功条件
                        写文件
                        ## 用户要求与已确认决定
                        无
                        ## 已完成工作及证据
                        写过几个文件
                        ## 未解决问题与下一步
                        继续""", null, 10, 5);
            }
            if (summarized) {
                firstRequestAfterSummary = List.copyOf(messages);
                return new ChatResponse("assistant", "写完了", null, 10, 5);
            }
            if (++edits > 10) {
                throw new IOException("一直没有触发压缩");
            }
            return new ChatResponse("assistant", "", List.of(new ToolCall("edit_" + edits, new ToolCall.Function("write_file",
                    "{\"path\":\"Broken" + edits + ".java\",\"content\":\"class Broken" + edits + " { // "
                            + "界".repeat(12_000) + "\"}"))), 10, 5);
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools, StreamListener listener) throws IOException {
            return chat(messages, tools);
        }

        @Override
        public String getModelName() {
            return "test";
        }

        @Override
        public String getProviderName() {
            return "test";
        }
    }

    private static final class RecordingClient implements LlmClient {
        private final Queue<ChatResponse> responses;
        private final List<List<Message>> messagesByCall = new ArrayList<>();

        private RecordingClient(List<ChatResponse> responses) {
            this.responses = new ArrayDeque<>(responses);
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools) throws IOException {
            return chat(messages, tools, StreamListener.NO_OP);
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools, StreamListener listener) throws IOException {
            messagesByCall.add(List.copyOf(messages));
            ChatResponse response = responses.poll();
            if (response == null) {
                throw new IOException("缺少预设响应");
            }
            return response;
        }

        @Override
        public String getModelName() {
            return "test";
        }

        @Override
        public String getProviderName() {
            return "test";
        }
    }
}
