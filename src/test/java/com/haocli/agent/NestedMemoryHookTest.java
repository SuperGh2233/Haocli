package com.haocli.agent;

import com.haocli.llm.LlmClient.Message;
import com.haocli.memory.AutoCompactionManager;
import com.haocli.prompt.NestedProjectMemory;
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
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 读写子目录文件后，注入该目录的 HAO.md：同一轮可见、只注入一次、根目录规则不重复注入。 */
class NestedMemoryHookTest {
    @TempDir Path dir;

    private void write(String relative, String content) throws IOException {
        Path file = dir.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
    }

    private static ConversationContext conversation(ScriptedLlmClient llm) {
        var conversation = new ConversationContext("react", "agent", new AutoCompactionManager(llm), () -> 0);
        conversation.append(Message.system("System"), "system_prompt");
        conversation.append(Message.user("Current task"), "user_input");
        return conversation;
    }

    private List<Message> run(ScriptedLlmClient llm, ConversationContext conversation, ToolRegistry registry) {
        var loop = new AgentLoop(registry, conversation, () -> List.of(new NestedMemoryHook(registry)));
        var result = loop.run(new AgentLoop.Turn(llm, TurnToolPolicy.fromUserInput("look at the service"), null,
                AgentLoop.Host.STREAMED, () -> 95_000, event -> { }));
        assertEquals(AgentLoop.Status.COMPLETED, result.status());
        return llm.request(2);
    }

    private ToolRegistry registry() {
        ToolRegistry registry = new ToolRegistry();
        registry.setProjectPath(dir.toString());
        return registry;
    }

    private static long nestedMessages(List<Message> messages) {
        return messages.stream().filter(m -> "user".equals(m.role()) && m.content() != null
                && m.content().startsWith(NestedProjectMemory.MARKER)).count();
    }

    @Test
    void readingAFileInASubdirectoryInjectsThatDirectorysRulesForTheNextRequest() throws IOException {
        write("HAO.md", "root rules must not be re-injected");
        write("services/HAO.md", "always go through the shared client");
        write("services/a.txt", "hello");
        var llm = ScriptedLlmClient.of(
                toolCalls(call("r1", "read_file", "{\"path\":\"services/a.txt\"}")), answer("done"));
        List<Message> second = run(llm, conversation(llm), registry());
        assertEquals(1, nestedMessages(second));
        String injected = second.stream().filter(m -> m.content() != null
                && m.content().startsWith(NestedProjectMemory.MARKER)).findFirst().orElseThrow().content();
        assertTrue(injected.contains("always go through the shared client"));
        assertFalse(injected.contains("root rules"));
    }

    @Test
    void aSubdirectoryWithoutRulesInjectsNothing() throws IOException {
        write("docs/a.txt", "hello");
        var llm = ScriptedLlmClient.of(
                toolCalls(call("r1", "read_file", "{\"path\":\"docs/a.txt\"}")), answer("done"));
        assertEquals(0, nestedMessages(run(llm, conversation(llm), registry())));
    }

    @Test
    void theSameDirectoryIsInjectedOnlyOnce() throws IOException {
        write("services/HAO.md", "always go through the shared client");
        write("services/a.txt", "a");
        write("services/b.txt", "b");
        var llm = ScriptedLlmClient.of(
                toolCalls(call("r1", "read_file", "{\"path\":\"services/a.txt\"}")),
                toolCalls(call("r2", "read_file", "{\"path\":\"services/b.txt\"}")),
                answer("done"));
        var conversation = conversation(llm);
        var registry = registry();
        var loop = new AgentLoop(registry, conversation, () -> List.of(new NestedMemoryHook(registry)));
        loop.run(new AgentLoop.Turn(llm, TurnToolPolicy.fromUserInput("look at the service"), null,
                AgentLoop.Host.STREAMED, () -> 95_000, event -> { }));
        assertEquals(1, nestedMessages(conversation.messages()));
    }

    @Test
    void aFailedReadInjectsNothing() throws IOException {
        write("services/HAO.md", "rules");
        var llm = ScriptedLlmClient.of(
                toolCalls(call("r1", "read_file", "{\"path\":\"services/missing.txt\"}")), answer("done"));
        assertEquals(0, nestedMessages(run(llm, conversation(llm), registry())));
    }

    @Test
    void pathRulesAreInjectedOnlyForMatchingFilesAndOnlyOnce() throws IOException {
        write(".haocli/rules/tests.md", "---\npaths: [src/test/**]\n---\nuse JUnit 5 only");
        write(".haocli/rules/sql.md", "---\npaths: [\"*.sql\"]\n---\nnever select star");
        write("src/test/A.java", "class A {}");
        write("src/test/B.java", "class B {}");
        var llm = ScriptedLlmClient.of(
                toolCalls(call("r1", "read_file", "{\"path\":\"src/test/A.java\"}")),
                toolCalls(call("r2", "read_file", "{\"path\":\"src/test/B.java\"}")), answer("done"));
        var conversation = conversation(llm);
        var registry = registry();
        var loop = new AgentLoop(registry, conversation, () -> List.of(new NestedMemoryHook(registry)));
        loop.run(new AgentLoop.Turn(llm, TurnToolPolicy.fromUserInput("look"), null,
                AgentLoop.Host.STREAMED, () -> 95_000, event -> { }));
        List<Message> last = llm.request(3);
        assertEquals(1, nestedMessages(last), "两次读同目录文件，规则只注入一次");
        String injected = last.stream().filter(m -> m.content() != null
                && m.content().startsWith(NestedProjectMemory.MARKER)).findFirst().orElseThrow().content();
        assertTrue(injected.contains("use JUnit 5 only"));
        assertTrue(injected.contains("## 子目录规则：.haocli/rules/tests.md"));
        assertFalse(injected.contains("paths:"), "frontmatter 不进入上下文");
        assertFalse(injected.contains("never select star"));
    }
}
