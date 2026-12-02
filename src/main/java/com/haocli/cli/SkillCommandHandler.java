package com.haocli.cli;

import com.haocli.skill.Skill;
import com.haocli.skill.SkillRegistry;
import com.haocli.skill.SkillStateStore;

import java.util.List;
import java.util.ArrayList;
import com.haocli.util.AnsiStyle;
import com.haocli.util.TerminalTable;

/**
 * /skill 命令组的展示与状态切换逻辑。
 * 抽出独立类便于单测；Main.java 只负责 dispatch + 打印。
 */
final class SkillCommandHandler {

    private SkillCommandHandler() {
    }

    static String startupSummary(SkillRegistry registry) {
        List<Skill> all = registry.allSkills();
        if (all.isEmpty()) {
            return "📚 Skills: 未发现可用 skill";
        }
        List<Skill> enabled = registry.enabledSkills();
        return "📚 Skills: " + enabled.size() + "/" + all.size() + " 启用";
    }

    static String list(SkillRegistry registry) {
        List<Skill> all = registry.allSkills();
        if (all.isEmpty()) {
            return "📚 Skills: 未发现可用 skill\n   /skill reload 重新扫描";
        }
        List<Skill> enabled = registry.enabledSkills();
        List<List<String>> rows = new ArrayList<>();
        for (Skill skill : all) {
            boolean isEnabled = enabled.contains(skill);
            String name = (isEnabled ? "● " : "○ ") + skill.name();
            rows.add(List.of(isEnabled ? AnsiStyle.section(name) : AnsiStyle.subtle(name),
                    sourceLabel(registry, skill), skill.version() == null ? "—" : skill.version(),
                    loadsLabel(registry, skill), abbreviate(skill.description(), 48)));
        }
        String undertriggered = undertriggeredNotice(registry, enabled);
        return AnsiStyle.emphasis("Skills · " + enabled.size() + "/" + all.size() + " 启用") + "\n\n"
                + TerminalTable.render(List.of("Skill", "来源", "版本", "加载", "摘要"), rows, TerminalTable.columns())
                + "\n\n" + AnsiStyle.subtle("● 启用 · ○ 停用 · 加载 = 被加载次数/出现在索引里的会话数（出现很多次却一直是 0，多半是 description 没写到点上）· project（未信任）的正文只作为不可信数据交给模型") + "\n"
                + undertriggered
                + TerminalTable.wrap("详情：/skill show <name>\n启停：/skill on/off <name>\n信任项目级：/skill trust <name>",
                TerminalTable.columns());
    }

    /** 出现在索引里至少这么多个会话却一次没被加载，就算触发不足。 */
    static final int UNDERTRIGGER_MIN_SESSIONS = 5;

    /** 触发不足的 Skill 提示：多半是 description 没写清“什么时候该用”，或者这个 Skill 本来就用不上。 */
    private static String undertriggeredNotice(SkillRegistry registry, List<Skill> enabled) {
        SkillStateStore store = registry.stateStore();
        if (store == null) return "";
        List<String> names = enabled.stream()
                .filter(s -> store.sessionsListed(s.name()) >= UNDERTRIGGER_MIN_SESSIONS && store.loads(s.name()) == 0)
                .map(Skill::name).toList();
        if (names.isEmpty()) return "";
        return "⚠️ 触发不足（出现在 " + UNDERTRIGGER_MIN_SESSIONS + " 个以上会话的索引里却从没被加载）："
                + String.join("、", names) + "\n   检查 description 有没有写清“什么时候该用”，用不上的可以 /skill off。\n\n";
    }

    /** 本机记录的加载次数；启用了却一次没加载过的标 0，方便发现描述写得不好、从不触发的 Skill。 */
    private static String loadsLabel(SkillRegistry registry, Skill skill) {
        SkillStateStore store = registry.stateStore();
        return store == null ? "—" : store.loads(skill.name()) + "/" + store.sessionsListed(skill.name());
    }

    static String show(SkillRegistry registry, String name) {
        if (name == null || name.isBlank()) {
            return "❌ 请提供 skill 名称，例如 /skill show web-access";
        }
        Skill skill = registry.findAnySkill(name);
        if (skill == null) {
            return "❌ Skill 未找到: " + name + "（用 /skill list 查看可用 skill）";
        }
        StringBuilder sb = new StringBuilder();
        sb.append("📖 Skill: ").append(skill.name())
                .append(" (").append(skill.displaySource())
                .append(skill.version() == null ? "" : ", v" + skill.version())
                .append(")\n");
        sb.append("  路径: ").append(skill.skillMdPath()).append('\n');
        if (skill.referencesDir() != null) {
            sb.append("  references/: ").append(skill.referencesDir()).append('\n');
        }
        sb.append('\n');
        sb.append("---\n");
        sb.append("name: ").append(skill.name()).append('\n');
        sb.append("description: ").append(skill.description()).append('\n');
        if (skill.version() != null) sb.append("version: \"").append(skill.version()).append("\"\n");
        if (skill.author() != null) sb.append("author: ").append(skill.author()).append('\n');
        if (!skill.tags().isEmpty()) sb.append("tags: ").append(skill.tags()).append('\n');
        if (skill.modelInvocationDisabled()) sb.append("disable-model-invocation: true\n");
        sb.append("---\n\n");
        sb.append(skill.body());
        return sb.toString();
    }

    /** /skill use：用户手动把某个 Skill 的正文加载进当前对话；loader 返回空串表示成功，否则是原因。 */
    static String use(SkillRegistry registry, java.util.function.Function<Skill, String> loader, String name) {
        if (name == null || name.isBlank()) {
            return "❌ 请提供 skill 名称，例如 /skill use deploy-checklist";
        }
        Skill skill = registry.findSkill(name.trim());
        if (skill == null) {
            return registry.findAnySkill(name.trim()) == null
                    ? "❌ Skill 未找到: " + name + "（用 /skill list 查看可用 skill）"
                    : "❌ Skill 已被禁用: " + name + "（先 /skill on " + name + "）";
        }
        String reason = loader.apply(skill);
        if (reason != null && !reason.isEmpty()) {
            return "❌ " + reason;
        }
        if (registry.stateStore() != null) registry.stateStore().recordLoad(skill.name());
        return "📥 已把 skill 加载进当前对话: " + skill.name() + "（" + skill.body().length() + " 字符，下一轮起生效）";
    }

    static String enable(SkillRegistry registry, SkillStateStore stateStore, String name) {
        if (name == null || name.isBlank()) {
            return "❌ 请提供 skill 名称，例如 /skill on web-access";
        }
        if (registry.findAnySkill(name) == null) {
            return "❌ Skill 未找到: " + name + "（用 /skill list 查看可用 skill）";
        }
        stateStore.enable(name);
        return "▶️ 已启用 skill: " + name + "（下一轮 LLM 调用生效）";
    }

    static String disable(SkillRegistry registry, SkillStateStore stateStore, String name) {
        if (name == null || name.isBlank()) {
            return "❌ 请提供 skill 名称，例如 /skill off web-access";
        }
        if (registry.findAnySkill(name) == null) {
            return "❌ Skill 未找到: " + name;
        }
        stateStore.disable(name);
        return "⏸️ 已禁用 skill: " + name + "（已写入 ~/.haocli/skills.json，下一轮 LLM 调用生效）";
    }

    /**
     * 项目级 Skill 随仓库分发，信任前正文只作为不可信数据交给模型。用户先用 /skill show 看过正文再信任，
     * 信任绑定当前正文指纹，仓库更新改动正文后需要重新信任。
     */
    /** /skill config <name> [key=value | key=]：查看、设置或删除（值留空）一个 Skill 的用户配置。 */
    static String config(SkillRegistry registry, String payload) {
        String[] parts = payload == null ? new String[0] : payload.trim().split("\\s+", 2);
        if (parts.length == 0 || parts[0].isBlank()) {
            return "❌ 用法：/skill config <name> [key=value]（key= 留空表示删除）";
        }
        Skill skill = registry.findAnySkill(parts[0]);
        SkillStateStore store = registry.stateStore();
        if (skill == null) {
            return "❌ Skill 未找到: " + parts[0] + "（用 /skill list 查看可用 skill）";
        }
        if (store == null) {
            return "❌ 没有可用的 Skill 状态文件，无法保存配置";
        }
        if (parts.length == 1) {
            var current = store.config(skill.name());
            if (current.isEmpty()) {
                return "ℹ️ " + skill.name() + " 还没有配置。设置：/skill config " + skill.name() + " key=value";
            }
            StringBuilder sb = new StringBuilder("⚙️ " + skill.name() + " 的配置：");
            current.forEach((k, v) -> sb.append("\n  ").append(k).append(" = ").append(v));
            return sb.toString();
        }
        int eq = parts[1].indexOf('=');
        if (eq <= 0) {
            return "❌ 格式应为 key=value（key= 留空表示删除）";
        }
        String key = parts[1].substring(0, eq).trim();
        String value = parts[1].substring(eq + 1).trim();
        if (value.isEmpty()) {
            store.unsetConfig(skill.name(), key);
            return "🗑️ 已删除 " + skill.name() + " 的配置 " + key;
        }
        String problem = store.setConfig(skill.name(), key, value);
        return problem == null ? "⚙️ 已保存 " + skill.name() + " 的配置 " + key + "（模型加载这个 Skill 时会看到）"
                : "❌ " + problem;
    }

    static String trust(SkillRegistry registry, String name) {
        if (name == null || name.isBlank()) {
            return "❌ 请提供 skill 名称，例如 /skill trust deploy-checklist";
        }
        Skill skill = registry.findAnySkill(name);
        if (skill == null) {
            return "❌ Skill 未找到: " + name + "（用 /skill list 查看可用 skill）";
        }
        if (skill.source() != Skill.Source.PROJECT) {
            return "ℹ️ " + name + " 是" + skill.displaySource() + " skill，由你自己安装，无需信任";
        }
        if (registry.isTrusted(skill)) {
            return "ℹ️ 项目级 skill " + name + " 的当前正文已信任";
        }
        registry.trust(skill);
        return "🔓 已信任项目级 skill: " + name + "（" + skill.skillMdPath() + "）\n"
                + "   之后加载时正文作为可信指引注入；SKILL.md 正文改动后需要重新信任";
    }

    private static String sourceLabel(SkillRegistry registry, Skill skill) {
        if (skill.source() != Skill.Source.PROJECT) {
            return skill.displaySource();
        }
        return registry.isTrusted(skill) ? "project（已信任）" : "project（未信任）";
    }

    private static String abbreviate(String s, int max) {
        if (s == null) return "";
        return s.length() <= max ? s : s.substring(0, max) + "...";
    }
}
