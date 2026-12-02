package com.haocli.skill;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ArrayNode;
import com.fasterxml.jackson.databind.node.ObjectNode;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashSet;
import java.util.Set;

/**
 * Skill 启用状态与项目级 Skill 信任记录的持久化。
 *
 * 设计：仅持久化 disabled 列表，启用为隐式默认——这样新加的 skill 不会被遗漏。
 * 项目级 Skill 随仓库分发，信任按 SKILL.md 绝对路径 + 正文 SHA-256 记录，正文一改就要重新信任。
 *
 * 另外记录每个 Skill 被加载的次数（只在本机、skills.json 里，不上传），用来发现从不触发的 Skill。
 *
 * 文件不存在或解析失败一律视为空状态，并在 stderr 警告，不阻塞主流程。
 */
public final class SkillStateStore {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String DISABLED = "disabled";
    private static final String TRUSTED_PROJECT_SKILLS = "trustedProjectSkills";
    private static final String USAGE = "usage";
    private static final String CONFIG = "config";
    static final int MAX_CONFIG_KEYS = 20;
    static final int MAX_CONFIG_VALUE_CHARS = 200;

    private final Path file;

    public SkillStateStore(Path file) {
        this.file = file;
    }

    public Path file() {
        return file;
    }

    public synchronized Set<String> disabled() {
        Set<String> result = new LinkedHashSet<>();
        JsonNode disabled = readRoot().path(DISABLED);
        if (disabled.isArray()) {
            disabled.forEach(node -> {
                if (node.isTextual() && !node.asText().isBlank()) {
                    result.add(node.asText());
                }
            });
        }
        return result;
    }

    public synchronized void disable(String name) {
        Set<String> set = new LinkedHashSet<>(disabled());
        set.add(name);
        writeDisabled(set);
    }

    public synchronized void enable(String name) {
        Set<String> set = new LinkedHashSet<>(disabled());
        set.remove(name);
        writeDisabled(set);
    }

    public synchronized boolean isTrusted(Path skillMdPath, String sha256) {
        if (skillMdPath == null || sha256 == null) {
            return false;
        }
        String path = skillMdPath.toAbsolutePath().normalize().toString();
        for (JsonNode entry : readRoot().path(TRUSTED_PROJECT_SKILLS)) {
            if (path.equals(entry.path("path").asText()) && sha256.equals(entry.path("sha256").asText())) {
                return true;
            }
        }
        return false;
    }

    /** 记录信任；同一路径只保留最新一次信任的正文指纹。 */
    public synchronized void trust(Path skillMdPath, String sha256) {
        String path = skillMdPath.toAbsolutePath().normalize().toString();
        ObjectNode root = readRoot();
        ArrayNode next = MAPPER.createArrayNode();
        for (JsonNode entry : root.path(TRUSTED_PROJECT_SKILLS)) {
            if (!path.equals(entry.path("path").asText())) {
                next.add(entry);
            }
        }
        next.addObject().put("path", path).put("sha256", sha256);
        root.set(TRUSTED_PROJECT_SKILLS, next);
        write(root);
    }

    /** 记一次加载（模型的 load_skill 或用户的 /skill use）。 */
    public synchronized void recordLoad(String name) {
        if (name == null || name.isBlank()) {
            return;
        }
        ObjectNode root = readRoot();
        ObjectNode usage = root.path(USAGE) instanceof ObjectNode existing ? existing : MAPPER.createObjectNode();
        ObjectNode entry = usage.path(name) instanceof ObjectNode current ? current : MAPPER.createObjectNode();
        entry.put("loads", entry.path("loads").asInt(0) + 1);
        entry.put("lastLoadedAt", java.time.Instant.now().toString());
        usage.set(name, entry);
        root.set(USAGE, usage);
        write(root);
    }

    /** 某个 Skill 的用户配置（键值，按写入顺序）；没配置是空。 */
    public synchronized java.util.Map<String, String> config(String skillName) {
        java.util.Map<String, String> out = new java.util.LinkedHashMap<>();
        JsonNode node = readRoot().path(CONFIG).path(skillName);
        node.fields().forEachRemaining(e -> {
            if (e.getValue().isTextual()) out.put(e.getKey(), e.getValue().asText());
        });
        return out;
    }

    /**
     * 设置一项配置。键只能是小写字母、数字、下划线、连字符；值最长 {@value #MAX_CONFIG_VALUE_CHARS} 字符且不含控制字符
     * （配置会进入模型上下文，不能夹带换行）；每个 Skill 最多 {@value #MAX_CONFIG_KEYS} 项。
     * 返回 null 表示成功，否则是拒绝原因。
     */
    public synchronized String setConfig(String skillName, String key, String value) {
        if (skillName == null || skillName.isBlank()) return "Skill 名称为空";
        if (key == null || !key.matches("[a-z][a-z0-9_-]{0,31}")) return "配置名只能用小写字母、数字、下划线和连字符，且以字母开头";
        if (value == null || value.length() > MAX_CONFIG_VALUE_CHARS
                || value.chars().anyMatch(Character::isISOControl)) {
            return "配置值不能超过 " + MAX_CONFIG_VALUE_CHARS + " 个字符，也不能含换行等控制字符";
        }
        ObjectNode root = readRoot();
        ObjectNode all = root.path(CONFIG) instanceof ObjectNode existing ? existing : MAPPER.createObjectNode();
        ObjectNode mine = all.path(skillName) instanceof ObjectNode current ? current : MAPPER.createObjectNode();
        if (!mine.has(key) && mine.size() >= MAX_CONFIG_KEYS) return "每个 Skill 最多 " + MAX_CONFIG_KEYS + " 项配置";
        mine.put(key, value);
        all.set(skillName, mine);
        root.set(CONFIG, all);
        write(root);
        return null;
    }

    /** 删除一项配置；不存在时什么也不做。 */
    public synchronized void unsetConfig(String skillName, String key) {
        ObjectNode root = readRoot();
        if (root.path(CONFIG).path(skillName) instanceof ObjectNode mine && mine.has(key)) {
            mine.remove(key);
            write(root);
        }
    }

    /** 一个会话里这些 Skill 出现在了系统提示词索引里（每个会话记一次），用来算“出现过几次、被加载几次”。 */
    public synchronized void recordExposure(java.util.Collection<String> names) {
        if (names == null || names.isEmpty()) {
            return;
        }
        ObjectNode root = readRoot();
        ObjectNode usage = root.path(USAGE) instanceof ObjectNode existing ? existing : MAPPER.createObjectNode();
        for (String name : names) {
            if (name == null || name.isBlank()) continue;
            ObjectNode entry = usage.path(name) instanceof ObjectNode current ? current : MAPPER.createObjectNode();
            entry.put("sessionsListed", entry.path("sessionsListed").asInt(0) + 1);
            usage.set(name, entry);
        }
        root.set(USAGE, usage);
        write(root);
    }

    /** 出现在索引里的会话数；没记录是 0。 */
    public synchronized int sessionsListed(String name) {
        return readRoot().path(USAGE).path(name).path("sessionsListed").asInt(0);
    }

    /** 被加载过几次；没记录是 0。 */
    public synchronized int loads(String name) {
        return readRoot().path(USAGE).path(name).path("loads").asInt(0);
    }

    private void writeDisabled(Set<String> disabled) {
        ObjectNode root = readRoot();
        root.putPOJO(DISABLED, disabled);
        write(root);
    }

    private ObjectNode readRoot() {
        if (file == null || !Files.exists(file)) {
            return MAPPER.createObjectNode();
        }
        try {
            String content = Files.readString(file);
            if (content.isBlank()) {
                return MAPPER.createObjectNode();
            }
            JsonNode root = MAPPER.readTree(content);
            return root instanceof ObjectNode object ? object : MAPPER.createObjectNode();
        } catch (Exception e) {
            System.err.println("⚠️ skills.json 解析失败，忽略已保存的 Skill 状态: " + e.getMessage());
            return MAPPER.createObjectNode();
        }
    }

    private void write(ObjectNode root) {
        if (file == null) {
            return;
        }
        try {
            Files.createDirectories(file.getParent());
            Files.writeString(file, MAPPER.writerWithDefaultPrettyPrinter().writeValueAsString(root));
        } catch (IOException e) {
            System.err.println("⚠️ skills.json 写入失败: " + e.getMessage());
        }
    }
}
