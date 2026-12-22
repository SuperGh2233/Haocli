package com.haocli.skill;

import java.util.List;

/**
 * 把启用 skill 渲染成 system prompt 索引段。
 *
 * 预算约束（命中即截断 + stderr 警告）：
 * - 单条 description ≤ 500 codepoint
 * - 启用 skill 数 ≤ 20（超出时按和会话开头任务的相关性保留，相关性相同再按 name 字典序）
 * - 总段大小 ≤ 4096 字符
 *
 * 注入位置：每个 Agent / SubAgent 的 system prompt 中静态段之后、运行时日期和 Project Context 之前，
 * 只在 /skill 启停或重载时变化，不破坏前缀缓存。
 */
public final class SkillIndexFormatter {

    public static final int MAX_DESCRIPTION_CODEPOINTS = 500;
    public static final int MAX_ENABLED_SKILLS = 20;
    public static final int MAX_INDEX_BYTES = 4096;

    private SkillIndexFormatter() {
    }

    public static String format(List<Skill> enabled) {
        return format(enabled, "");
    }

    /**
     * taskHint 是任务的文字（主 Agent 用会话第一句输入，整段会话不换）：skill 超过上限时，
     * 名字和描述里命中任务关键词多的优先进索引，其余仍可通过 /skill 列表发现、用 load_skill 按名字加载。
     */
    public static String format(List<Skill> enabled, String taskHint) {
        if (enabled == null || enabled.isEmpty()) {
            return "";
        }
        // 只许用户手动加载的 Skill 不让模型看见，也不占索引的 20 个名额
        enabled = enabled.stream().filter(skill -> !skill.modelInvocationDisabled()).toList();
        if (enabled.isEmpty()) {
            return "";
        }

        List<Skill> effective = enabled;
        if (enabled.size() > MAX_ENABLED_SKILLS) {
            java.util.Set<String> keywords = com.haocli.prompt.TaskRelevance.keywords(taskHint);
            effective = enabled.stream()
                    .sorted(java.util.Comparator
                            .comparingInt((Skill s) -> -com.haocli.prompt.TaskRelevance.score(
                                    s.name() + " " + s.description(), keywords))
                            .thenComparing(Skill::name))
                    .limit(MAX_ENABLED_SKILLS)
                    .toList();
            System.err.println("⚠️ 已检测到 " + enabled.size()
                    + " 个 skill，按和会话开头任务的相关性保留 " + MAX_ENABLED_SKILLS + " 个进入 system prompt 索引");
        }

        StringBuilder sb = new StringBuilder();
        sb.append("## 可用 Skills（按需调用 load_skill 加载完整指引）\n\n");

        for (Skill skill : effective) {
            String desc = truncateByCodepoint(skill.description().trim(), MAX_DESCRIPTION_CODEPOINTS);
            sb.append("- **").append(skill.name()).append("**：").append(desc).append('\n');
        }

        sb.append('\n');
        sb.append("判断准则：当任务描述匹配某个 skill 的触发场景时，调用 load_skill(name) 加载完整指引；")
                .append("加载后完整指引会紧跟在 load_skill 工具结果之后，以 \"## 已加载 Skill\" 段落出现，先读指引再继续当前任务。")
                .append("正文还在上下文里时直接按它做；上下文压缩后正文会被移出，还需要时重新 load_skill。\n");

        if (sb.length() > MAX_INDEX_BYTES) {
            String truncated = sb.substring(0, MAX_INDEX_BYTES) + "\n...(skill 索引段被截断)\n";
            System.err.println("⚠️ skill 索引段超过 " + MAX_INDEX_BYTES + " 字符，已截断");
            return truncated;
        }
        return sb.toString();
    }

    static String truncateByCodepoint(String s, int limit) {
        if (s == null) return "";
        if (s.codePointCount(0, s.length()) <= limit) return s;
        StringBuilder sb = new StringBuilder();
        int count = 0;
        int i = 0;
        while (i < s.length() && count < limit) {
            int cp = s.codePointAt(i);
            sb.appendCodePoint(cp);
            i += Character.charCount(cp);
            count++;
        }
        return sb.toString() + "...";
    }
}
