package com.haocli.agent;

import com.haocli.llm.LlmClient;
import com.haocli.memory.InternalUserMessages;
import com.haocli.testing.ScriptedLlmClient;
import com.haocli.tool.ToolRegistry;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;

import static com.haocli.testing.ScriptedLlmClient.answer;
import static com.haocli.testing.ScriptedLlmClient.call;
import static com.haocli.testing.ScriptedLlmClient.toolCalls;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 供应商的提示缓存只认“从头开始一模一样”的那一段，工具列表和系统提示词又排在最前面。
 * 所以不管用户说什么，后一次请求都应该是前一次请求再往后接几条消息。
 */
class StableRequestPrefixTest {
    private static final String RESULT_FACT = "登录接口统一返回 Result 包装";
    private static final String PORT_FACT = "启动端口是 8080";

    @TempDir Path directory;
    private Path project;
    private String oldMemoryDir;

    @BeforeEach
    void setUp() throws Exception {
        oldMemoryDir = System.getProperty("haocli.memory.dir");
        System.setProperty("haocli.memory.dir", directory.resolve("memory").toString());
        project = Files.createDirectories(directory.resolve("project"));
        Files.writeString(project.resolve("Login.java"), "class Login {}\n");
    }

    @AfterEach
    void restoreMemoryDirectory() {
        if (oldMemoryDir == null) {
            System.clearProperty("haocli.memory.dir");
        } else {
            System.setProperty("haocli.memory.dir", oldMemoryDir);
        }
    }

    @Test
    void nothingTheUserSaysChangesWhatWasAlreadySent() {
        List<String> inputs = List.of(
                "帮我看看登录接口是怎么实现的",
                "打包用的是 Maven 还是 Gradle",
                "参考 https://docs.spring.io/spring-boot/ 改启动配置",
                "启动报错：端口 8080 被占用，该怎么处理？",
                "不要联网，只看本地代码",
                "把这段重复代码删除",
                "好，按你说的改");
        List<LlmClient.ChatResponse> script = new ArrayList<>();
        script.add(toolCalls(call("c1", "read_file", "{\"path\":\"Login.java\"}")));
        inputs.forEach(input -> script.add(answer("好的")));
        ScriptedLlmClient llm = ScriptedLlmClient.of(script.toArray(LlmClient.ChatResponse[]::new));
        Agent agent = agent(llm);
        agent.getMemoryManager().storeFact(RESULT_FACT);
        agent.getMemoryManager().storeFact(PORT_FACT);

        inputs.forEach(agent::run);

        assertEquals(inputs.size() + 1, llm.requests().size());
        for (int i = 2; i <= llm.requests().size(); i++) {
            List<LlmClient.Message> previous = llm.request(i - 1);
            assertEquals(llm.toolRequests().get(0), llm.toolRequests().get(i - 1), "第 " + i + " 次请求的工具列表");
            assertEquals(previous, llm.request(i).subList(0, previous.size()), "第 " + i + " 次请求的开头");
        }
        List<LlmClient.Message> last = llm.request(llm.requests().size());
        assertFalse(last.get(0).content().contains(RESULT_FACT), "记忆不进系统提示词");
        assertEquals(1, mentions(last, RESULT_FACT), "同一条记忆只给一次");
        assertEquals(1, mentions(last, PORT_FACT));
        assertTrue(InternalUserMessages.isMemoryContext(last.get(2)), "紧跟在用户输入后面");
    }

    @Test
    void systemPromptIsReplacedOnlyWhenProjectRulesReallyChange() throws Exception {
        Files.writeString(project.resolve("HAO.md"), "- 提交信息用英文\n");
        ScriptedLlmClient llm = ScriptedLlmClient.of(answer("1"), answer("2"), answer("3"));
        Agent agent = agent(llm);

        agent.run("第一句");
        Files.writeString(project.resolve("HAO.md"), "- 提交信息用中文\n");
        agent.run("第二句");
        agent.run("第三句");

        assertTrue(systemPrompt(llm, 1).contains("提交信息用英文"));
        assertTrue(systemPrompt(llm, 2).contains("提交信息用中文"), "改了 HAO.md，下一句就生效");
        assertEquals(systemPrompt(llm, 2), systemPrompt(llm, 3));
    }

    @Test
    void projectRuleOutlineFollowsTheFirstInputUntilTheConversationIsCleared() throws Exception {
        String rules = "# 项目规则\n\n" + java.util.stream.IntStream.range(0, 200)
                .mapToObj(i -> "## 通用约定 " + i + "\n\n" + "说明 ".repeat(150) + "\n\n").collect(Collectors.joining())
                + "## 数据库迁移规范\n\n迁移脚本放 db/migration。\n\n## 登录鉴权规范\n\n登录走网关。\n";
        Files.writeString(project.resolve("HAO.md"), rules);
        ScriptedLlmClient llm = ScriptedLlmClient.of(answer("1"), answer("2"), answer("3"));
        Agent agent = agent(llm);

        agent.run("新增一个数据库迁移脚本");
        agent.run("再看看登录鉴权");
        agent.clearHistory();
        agent.run("再看看登录鉴权");

        assertTrue(systemPrompt(llm, 1).contains("数据库迁移规范（和会话开头的任务相关）"));
        assertEquals(systemPrompt(llm, 1), systemPrompt(llm, 2), "中途换话题不重排");
        assertNotEquals(systemPrompt(llm, 2), systemPrompt(llm, 3));
        assertTrue(systemPrompt(llm, 3).contains("登录鉴权规范（和会话开头的任务相关）"));
    }

    @Test
    void clearedConversationGetsMemoryAgainButResumedOneAlreadyHasIt() {
        ScriptedLlmClient llm = ScriptedLlmClient.of(answer("1"), answer("2"), answer("3"));
        Agent agent = agent(llm);
        agent.getMemoryManager().storeFact(PORT_FACT);

        agent.run("启动端口是多少");
        List<LlmClient.Message> saved = List.copyOf(agent.getConversationHistory());
        agent.clearHistory();
        agent.run("启动端口是多少");
        assertEquals(1, mentions(llm.request(2), PORT_FACT), "清空后重新给");

        agent.resumeConversation("old", saved);
        agent.run("启动端口是多少");
        assertEquals(1, mentions(llm.request(3), PORT_FACT), "恢复的对话里已经有了，不再重复");
    }

    @Test
    void continuingFromACheckpointAddsNothing() {
        ScriptedLlmClient llm = ScriptedLlmClient.of(answer("完成"));
        Agent agent = agent(llm);
        agent.getMemoryManager().storeFact(PORT_FACT);
        List<LlmClient.Message> restored = List.of(LlmClient.Message.user("启动端口是多少"));

        agent.runCheckpointed("启动端口是多少", "task", restored, point -> { });

        List<LlmClient.Message> sent = llm.request(1);
        assertEquals(restored, sent.subList(1, sent.size()), "续跑的是同一轮，不再追加输入和记忆");
    }

    private Agent agent(LlmClient llm) {
        ToolRegistry tools = new ToolRegistry();
        tools.setProjectPath(project.toString());
        return new Agent(llm, tools);
    }

    private static String systemPrompt(ScriptedLlmClient llm, int request) {
        return llm.request(request).get(0).content();
    }

    private static long mentions(List<LlmClient.Message> messages, String text) {
        return messages.stream().filter(m -> m.content() != null && m.content().contains(text)).count();
    }
}
