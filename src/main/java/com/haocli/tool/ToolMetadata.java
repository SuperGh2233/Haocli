package com.haocli.tool;

import java.util.LinkedHashMap;
import java.util.Map;
import java.util.Optional;

/**
 * 内置工具的行为说明：有什么副作用、结果丢掉后能不能再取回来、是不是只读。
 *
 * <p>现在有三份各自维护的工具名单（可并行的只读工具、压缩时可清理的旧结果、协调者能用的工具），
 * 加新工具时容易漏改其中一份。这里把每个内置工具的性质集中写在一处，{@code ToolMetadataTest} 用它检查那几份名单
 * 没有互相矛盾；新增内置工具如果没在这里登记，测试会失败。名单本身仍由各自的类使用，这里不替代它们。</p>
 *
 * <p>MCP 工具不在表里：{@link #of(String)} 对 {@code mcp__} 开头的名字返回“外部、不可重建、非只读”的保守说明。</p>
 */
public record ToolMetadata(String name, Effect effect, Recoverability recoverability, boolean readOnly) {

    /** 工具对外界的影响。 */
    public enum Effect {
        /** 读本地文件或索引 */
        READ_LOCAL,
        /** 读网页、联网搜索（结果会随时间变） */
        READ_EXTERNAL,
        /** 写本地文件、改工作区 */
        WRITE_LOCAL,
        /** 执行命令（影响不可预知） */
        EXECUTE,
        /** 写长期记忆或 Skill 参考资料 */
        PERSIST,
        /** 派子 Agent 或管理它们 */
        DELEGATE,
        /** 控制浏览器 */
        BROWSER,
        /** 只改上下文，不碰外界（Snip、延迟加载） */
        CONTEXT
    }

    /** 结果被清出上下文后，能不能靠再调一次拿回来。 */
    public enum Recoverability {
        REPRODUCIBLE,
        /** 能重取，但结果可能已经变了，或重跑有代价 */
        REPRODUCIBLE_WITH_RISK,
        NON_REPRODUCIBLE
    }

    private static final Map<String, ToolMetadata> BUILTIN = new LinkedHashMap<>();

    private static void add(String name, Effect effect, Recoverability recoverability, boolean readOnly) {
        BUILTIN.put(name, new ToolMetadata(name, effect, recoverability, readOnly));
    }

    static {
        add("read_file", Effect.READ_LOCAL, Recoverability.REPRODUCIBLE, true);
        add("list_dir", Effect.READ_LOCAL, Recoverability.REPRODUCIBLE, true);
        add("glob_files", Effect.READ_LOCAL, Recoverability.REPRODUCIBLE, true);
        add("grep_code", Effect.READ_LOCAL, Recoverability.REPRODUCIBLE, true);
        add("search_code", Effect.READ_LOCAL, Recoverability.REPRODUCIBLE, true);
        add("web_search", Effect.READ_EXTERNAL, Recoverability.REPRODUCIBLE_WITH_RISK, true);
        add("web_fetch", Effect.READ_EXTERNAL, Recoverability.REPRODUCIBLE_WITH_RISK, true);
        add("load_skill", Effect.READ_LOCAL, Recoverability.REPRODUCIBLE, true);
        add("snip_context", Effect.CONTEXT, Recoverability.NON_REPRODUCIBLE, true);
        add("tool_search", Effect.CONTEXT, Recoverability.REPRODUCIBLE, true);
        add("write_file", Effect.WRITE_LOCAL, Recoverability.REPRODUCIBLE_WITH_RISK, false);
        add("edit_file", Effect.WRITE_LOCAL, Recoverability.REPRODUCIBLE_WITH_RISK, false);
        add("create_project", Effect.WRITE_LOCAL, Recoverability.NON_REPRODUCIBLE, false);
        add("revert_turn", Effect.WRITE_LOCAL, Recoverability.NON_REPRODUCIBLE, false);
        add("execute_command", Effect.EXECUTE, Recoverability.REPRODUCIBLE_WITH_RISK, false);
        add("save_memory", Effect.PERSIST, Recoverability.NON_REPRODUCIBLE, false);
        add("save_skill_reference", Effect.PERSIST, Recoverability.NON_REPRODUCIBLE, false);
        add("browser_connect", Effect.BROWSER, Recoverability.NON_REPRODUCIBLE, false);
        add("browser_disconnect", Effect.BROWSER, Recoverability.NON_REPRODUCIBLE, false);
        add("browser_status", Effect.BROWSER, Recoverability.REPRODUCIBLE_WITH_RISK, false);
        add("agent", Effect.DELEGATE, Recoverability.NON_REPRODUCIBLE, false);
        add("send_message", Effect.DELEGATE, Recoverability.NON_REPRODUCIBLE, false);
        add("stop_agent", Effect.DELEGATE, Recoverability.NON_REPRODUCIBLE, false);
    }

    /** 已登记的内置工具；MCP 工具返回保守说明；其他返回空。 */
    public static Optional<ToolMetadata> of(String name) {
        if (name == null) return Optional.empty();
        ToolMetadata known = BUILTIN.get(name);
        if (known != null) return Optional.of(known);
        if (name.startsWith("mcp__")) {
            return Optional.of(new ToolMetadata(name, Effect.EXECUTE, Recoverability.NON_REPRODUCIBLE, false));
        }
        return Optional.empty();
    }

    /** 所有登记的内置工具名。 */
    public static java.util.Set<String> builtinNames() {
        return java.util.Collections.unmodifiableSet(BUILTIN.keySet());
    }
}
