package com.haocli.agent;

import com.haocli.llm.LlmClient.Message;
import com.haocli.memory.AutoCompactionManager;
import com.haocli.memory.InternalUserMessages;
import com.haocli.testing.ScriptedLlmClient;
import com.haocli.tool.ToolRegistry;
import com.haocli.tool.TurnToolPolicy;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static com.haocli.testing.ScriptedLlmClient.answer;
import static com.haocli.testing.ScriptedLlmClient.call;
import static com.haocli.testing.ScriptedLlmClient.toolCalls;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ToolRoutingHookTest {
    @TempDir Path dir;

    @Test
    void recognizesOnlySimpleReadCommands() {
        assertEquals("read_file", ToolRoutingHook.preferredTool("cat a.txt"));
        assertEquals("read_file", ToolRoutingHook.preferredTool("  head -n 20 src/A.java "));
        assertEquals("grep_code", ToolRoutingHook.preferredTool("grep -rn TODO src"));
        assertEquals("glob_files", ToolRoutingHook.preferredTool("find . -name '*.java'"));
        assertEquals("list_dir", ToolRoutingHook.preferredTool("ls -la"));
        assertNull(ToolRoutingHook.preferredTool("cat a.txt | wc -l"));
        assertNull(ToolRoutingHook.preferredTool("cat a.txt > b.txt"));
        assertNull(ToolRoutingHook.preferredTool("ls && rm -rf x"));
        assertNull(ToolRoutingHook.preferredTool("mvn test"));
        assertNull(ToolRoutingHook.preferredTool(null));
    }

    @Test
    void hintsOncePerPreferredToolAndIsNotUserInput() throws IOException {
        Files.writeString(dir.resolve("a.txt"), "hello");
        var llm = ScriptedLlmClient.of(
                toolCalls(call("c1", "execute_command", "{\"command\":\"cat a.txt\"}")),
                toolCalls(call("c2", "execute_command", "{\"command\":\"head -n 1 a.txt\"}"),
                        call("c3", "execute_command", "{\"command\":\"cat a.txt | wc -c\"}")),
                answer("done"));
        var registry = new ToolRegistry();
        registry.setProjectPath(dir.toString());
        var conversation = new ConversationContext("react", "agent", new AutoCompactionManager(llm), () -> 0);
        conversation.append(Message.system("System"), "system_prompt");
        conversation.append(Message.user("看看 a.txt"), "user_input");
        var loop = new AgentLoop(registry, conversation, () -> List.of(new ToolRoutingHook()));

        var result = loop.run(new AgentLoop.Turn(llm, TurnToolPolicy.fromUserInput("look"), null,
                AgentLoop.Host.STREAMED, () -> 95_000, event -> { }));

        assertEquals(AgentLoop.Status.COMPLETED, result.status());
        List<Message> hints = conversation.messages().stream()
                .filter(InternalUserMessages::isToolRouting).toList();
        assertEquals(1, hints.size(), "cat 和 head 都指向 read_file，只提示一次；带管道的不算");
        assertTrue(hints.get(0).content().contains("优先用 read_file："));
        assertTrue(InternalUserMessages.isInternal(hints.get(0)), "不能被当成用户轮次");
        assertFalse(llm.request(1).stream().anyMatch(InternalUserMessages::isToolRouting));
        assertTrue(llm.request(2).stream().anyMatch(InternalUserMessages::isToolRouting));
    }
}
