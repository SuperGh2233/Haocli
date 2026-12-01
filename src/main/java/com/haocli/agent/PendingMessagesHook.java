package com.haocli.agent;

import com.haocli.llm.LlmClient;
import com.haocli.tool.AgentRegistry;

import java.util.List;

/**
 * 子 Agent 的"收件箱"：每次模型请求之前，把父 Agent 用 {@code send_message} 发来的消息取出来，
 * 作为一条用户消息追加到自己的对话里。取出即清空，同一条不会被读两次。
 *
 * <p>只挂在子 Agent 的循环上（由 {@link SubAgentRunner} 作为前置模块加入）。这条消息是父 Agent 对任务的
 * 补充要求，不当作内部消息处理，压缩时会和任务说明一样保留。</p>
 */
final class PendingMessagesHook implements TurnHook {
    static final String PREFIX = "[来自主 Agent 的补充指令]\n";

    private final AgentRegistry.Handle handle;

    PendingMessagesHook(AgentRegistry.Handle handle) {
        this.handle = handle;
    }

    @Override
    public void beforeModelRequest(Context context) {
        List<String> messages = handle.drainMessages();
        if (messages.isEmpty()) {
            return;
        }
        context.conversation().append(LlmClient.Message.user(PREFIX + String.join("\n---\n", messages)),
                "parent_message");
    }
}
