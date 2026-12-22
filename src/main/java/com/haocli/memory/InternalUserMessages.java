package com.haocli.memory;

import com.haocli.llm.LlmClient;

import java.util.LinkedHashSet;
import java.util.Set;

/**
 * 运行时以 user 角色注入、但不是用户输入的消息：Skill 正文、相关长期记忆、子目录规则、各种提醒和通知。
 *
 * <p>压缩器按 user 消息切分轮次，必须先把它们排除掉：否则一次 load_skill 就多出一个假轮次，
 * 挤掉真实的用户上下文；Skill 正文和记忆还会被喂给摘要模型压成一两句，甚至被记成用户要求。
 * 压缩时 Skill 注入直接移出上下文，模型需要时重新 load_skill；移走的记忆在下次相关时重新附上。</p>
 */
public final class InternalUserMessages {

    /** Skill 注入消息的首行标记，由 {@code LoadedSkillMessages} 写入。 */
    public static final String SKILL_INJECTION_MARKER = "[HAOCLI_SKILL_INJECTION]";
    /** 子目录 HAO.md 注入消息的首行标记，由 {@code NestedProjectMemory} 写入。 */
    public static final String NESTED_MEMORY_MARKER = "[HAOCLI_NESTED_MEMORY]";
    /** 后台子 Agent 完成通知的首行标记，由 {@code AgentNotificationHook} 写入。 */
    public static final String AGENT_NOTIFICATION_MARKER = "[HAOCLI_AGENT_NOTIFICATION]";
    /** 工具选择提示的首行标记，由 {@code ToolRoutingHook} 写入。 */
    public static final String TOOL_ROUTING_MARKER = "[HAOCLI_TOOL_ROUTING]";
    /** 相关长期记忆的首行标记，由 {@link MemoryRetriever#buildTurnMessage} 写入，紧跟在用户输入后面。 */
    public static final String MEMORY_CONTEXT_MARKER = "[HAOCLI_MEMORY_CONTEXT]";
    /** Skill 注入里每个 Skill 段的标题前缀，后跟 Skill 名和“（来源：…）”。 */
    public static final String SKILL_SECTION_PREFIX = "## 已加载 Skill：";
    /** {@code RunawayGuard} 提醒的固定前缀，提示词里也按这个前缀向模型解释。 */
    public static final String RUNAWAY_REMINDER_PREFIX = "[runaway guard]";

    private InternalUserMessages() {
    }

    public static boolean isSkillInjection(LlmClient.Message message) {
        return startsWith(message, SKILL_INJECTION_MARKER);
    }

    /** Skill 注入消息里包含的 Skill 名；不是 Skill 注入时为空集合。 */
    public static Set<String> skillNames(LlmClient.Message message) {
        Set<String> names = new LinkedHashSet<>();
        if (!isSkillInjection(message)) {
            return names;
        }
        for (String line : message.content().split("\n")) {
            if (line.startsWith(SKILL_SECTION_PREFIX)) {
                String rest = line.substring(SKILL_SECTION_PREFIX.length());
                int sourceStart = rest.indexOf('（');
                names.add((sourceStart < 0 ? rest : rest.substring(0, sourceStart)).trim());
            }
        }
        return names;
    }

    /** 子目录规则注入里每个规则段的标题前缀，后跟相对项目根的路径。 */
    public static final String NESTED_SECTION_PREFIX = "## 子目录规则：";

    /** 子目录规则注入消息里的规则文件路径；不是这类消息时为空集合。 */
    public static Set<String> nestedMemoryPaths(LlmClient.Message message) {
        Set<String> paths = new LinkedHashSet<>();
        if (!isNestedMemory(message)) {
            return paths;
        }
        for (String line : message.content().split("\\R")) {
            if (line.startsWith(NESTED_SECTION_PREFIX)) {
                paths.add(line.substring(NESTED_SECTION_PREFIX.length()).trim());
            }
        }
        return paths;
    }

    public static boolean isNestedMemory(LlmClient.Message message) {
        return startsWith(message, NESTED_MEMORY_MARKER);
    }

    public static boolean isAgentNotification(LlmClient.Message message) {
        return startsWith(message, AGENT_NOTIFICATION_MARKER);
    }

    public static boolean isToolRouting(LlmClient.Message message) {
        return startsWith(message, TOOL_ROUTING_MARKER);
    }

    public static boolean isMemoryContext(LlmClient.Message message) {
        return startsWith(message, MEMORY_CONTEXT_MARKER);
    }

    public static boolean isRuntimeReminder(LlmClient.Message message) {
        return startsWith(message, RUNAWAY_REMINDER_PREFIX);
    }

    /** 不应计入用户轮次、也不应交给摘要模型的内部消息。 */
    public static boolean isInternal(LlmClient.Message message) {
        return isSkillInjection(message) || isNestedMemory(message) || isAgentNotification(message)
                || isRuntimeReminder(message) || isToolRouting(message) || isMemoryContext(message);
    }

    private static boolean startsWith(LlmClient.Message message, String prefix) {
        return message != null
                && "user".equals(message.role())
                && message.content() != null
                && message.content().startsWith(prefix);
    }
}
