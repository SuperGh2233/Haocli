package com.haocli.agent;

import com.haocli.agent.event.AgentEvent;
import com.haocli.llm.LlmClient.Message;
import com.haocli.memory.AutoCompactionManager;
import com.haocli.memory.TokenBudget;
import com.haocli.memory.ToolResultClearer;
import com.haocli.testing.ScriptedLlmClient;
import com.haocli.tool.ToolRegistry;
import org.junit.jupiter.api.Test;

import java.util.List;

import static com.haocli.testing.ScriptedLlmClient.call;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 离线重放 2026-12-20 正式对照里 C 组的失败过程：32K 窗口（有效预算 20,000），固定前半段 18 次读取，
 * 之后每次请求再读一段新代码。旧实现每次请求都触发、每段新读的代码只活 2 次请求，模型因此反复重读。
 * 数字解读见 docs/articles/haocli-context-collapse-pitfall.md。
 */
class ContextCollapseReplayTest {
    private static final int BUDGET = 20_000;
    private static final int REQUESTS = 20;

    @Test
    void rereadCodeSurvivesManyRequestsAndMostOfEachRequestReusesThePreviousPrefix() {
        var conversation = new ConversationContext("react", "agent",
                new AutoCompactionManager(ScriptedLlmClient.of()), () -> 0);
        conversation.append(Message.system("System " + "s".repeat(6_000)), "system_prompt");
        conversation.append(Message.user("Fix the bug and verify"), "user_input");
        for (int i = 0; i < 18; i++) read(conversation, "p" + i, 3_600);
        var layers = new AutoCompactionManager.Layers(false, false, true, false);

        List<Message> previous = List.of();
        int fired = 0;
        long reused = 0;
        long sent = 0;
        int[] visibleFor = new int[REQUESTS];
        for (int n = 0; n < REQUESTS; n++) {
            int[] events = {0};
            var context = new TurnHook.Context() {
                public ConversationContext conversation() { return conversation; }
                public int compressionTriggerTokens() { return BUDGET; }
                public void notice(String text) { }
                public void emit(AgentEvent event) { if (event instanceof AgentEvent.ContextCompacted) events[0]++; }
            };
            // 每轮新建 hook，和产品里每个用户轮次重新创建一致
            List<Message> request = new ContextCompactionHook(layers, new ToolRegistry())
                    .prepareRequest(new TurnHook.Request(conversation.messages(), List.of(), false), context)
                    .messages();
            int common = 0;
            while (common < previous.size() && common < request.size()
                    && previous.get(common).equals(request.get(common))) common++;
            reused += TokenBudget.estimateMessagesTokens(request.subList(0, common));
            sent += TokenBudget.estimateMessagesTokens(request);
            fired += events[0];
            for (int k = 0; k < n; k++) {
                String id = "r" + k;
                if (request.stream().anyMatch(m -> id.equals(m.toolCallId())
                        && !m.content().contains(ToolResultClearer.PLACEHOLDER_PREFIX))) visibleFor[k]++;
            }
            previous = request;
            read(conversation, "r" + n, 4_800);
        }

        assertTrue(fired <= 5, "只在接近上限时整理，不是每次请求都整理: " + fired);
        for (int k = 0; k < REQUESTS - 6; k++) {
            assertTrue(visibleFor[k] >= 6, "第 " + k + " 次新读的代码至少留 6 次请求: " + visibleFor[k]);
        }
        assertTrue(reused * 100 >= 75 * sent, "相邻请求的前缀大部分相同: " + reused + "/" + sent);
    }

    private static void read(ConversationContext conversation, String id, int size) {
        conversation.append(Message.assistant("", List.of(call(id, "read_file", "{\"path\":\"Plan.java\"}"))),
                "llm_response");
        conversation.append(Message.tool(id, "    1 | " + id + " " + "x".repeat(size)), "tool_execution");
    }
}
