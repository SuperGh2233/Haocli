package com.haocli.memory;

import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * 经验记忆第二阶段：把所有会话的候选整合进长期记忆。纯确定性，不调用模型。
 *
 * <ol>
 *   <li>聚类：同类型、内容等价（复用 {@link MemoryDeduplicator}）或几乎相同的候选归为一簇；
 *       只有数字、版本不同的不归一簇（那是冲突，不是重复）</li>
 *   <li>筛选：被至少 {@link #MIN_SUPPORT} 个不同会话独立提到，或者是用户原话里的偏好，才进长期记忆；
 *       其他只出现过一次的继续留在暂存区，等以后的会话印证。用户提问时提到的内容不算“用户说的经验”：
 *       问“Jackson 报错怎么办”不等于用户认定了某个解法</li>
 *   <li>写入：{@link LongTermMemory#writeExperience} 负责去重（合并证据、更新支持会话数）和冲突
 *       （不覆盖、不写入，交给用户决定）；条目 id 由内容决定，重复整合结果不变</li>
 *   <li>尊重删除：整合过的条目被用户删除或替换后，同一条不再写回</li>
 *   <li>沉淀：至少 {@link #SKILL_MIN_SUPPORT} 个会话都用到的 procedure 生成 Skill 草稿，
 *       不自动启用：来自模型的内容一旦变成 Skill 就会长期影响行为，必须人看过</li>
 * </ol>
 */
public final class ExperienceConsolidator {
    public static final int MIN_SUPPORT = 2;
    public static final int SKILL_MIN_SUPPORT = 3;
    static final double SAME_EXPERIENCE_SIMILARITY = 0.9d;
    /** 两条都至少有这么多个英文词（命令、类名、路径）时，词集合重合度达到阈值也算同一条经验。 */
    static final int MIN_KEY_TERMS = 2;
    static final double SAME_KEY_TERMS = 0.6d;
    /** 词集合相同但整句差很远时（同一个命令的两个不同坑）不归一类。 */
    static final double MIN_SIMILARITY_FOR_KEY_TERMS = 0.6d;

    public record Conflict(MemoryEntry incoming, List<MemoryEntry> existing) { }

    public record Report(int candidates, int clusters, int pending,
                         List<MemoryEntry> stored, List<MemoryEntry> merged, int unchanged,
                         int dismissed, List<Conflict> conflicts, List<Path> skillDrafts) {
        static Report empty() {
            return new Report(0, 0, 0, List.of(), List.of(), 0, 0, List.of(), List.of());
        }
    }

    private static final class Cluster {
        final String kind;
        final List<ExperienceCandidate> members = new ArrayList<>();

        Cluster(String kind) {
            this.kind = kind;
        }

        /**
         * 代表表述：具体数字最少的（“git tag vX.Y.Z”比“git tag v1.4.0”更像经验），
         * 再看被多少会话用过，最后取最早的。写入后条目内容不再变：之后的整合只往里合并证据。
         */
        ExperienceCandidate representative() {
            Map<String, Integer> uses = new LinkedHashMap<>();
            members.forEach(member -> uses.merge(MemoryDeduplicator.canonicalize(member.content()), 1, Integer::sum));
            ExperienceCandidate best = members.get(0);
            for (ExperienceCandidate member : members) {
                int byDigits = Integer.compare(digits(member.content()), digits(best.content()));
                int byUses = Integer.compare(uses.get(MemoryDeduplicator.canonicalize(best.content())),
                        uses.get(MemoryDeduplicator.canonicalize(member.content())));
                if (byDigits < 0 || (byDigits == 0 && byUses < 0)) {
                    best = member;
                }
            }
            return best;
        }

        private static int digits(String text) {
            return (int) text.chars().filter(Character::isDigit).count();
        }

        Set<String> sessions() {
            Set<String> sessions = new LinkedHashSet<>();
            members.forEach(member -> sessions.add(member.sessionId()));
            return sessions;
        }

        boolean userStated() {
            return members.stream().anyMatch(ExperienceCandidate::userStated);
        }

        boolean statedPreference() {
            return "preference".equals(kind) && userStated();
        }
    }

    private ExperienceConsolidator() {
    }

    public static Report consolidate(List<ExperienceCandidate> candidates, String project,
                                     LongTermMemory memory, ExperienceStore store) {
        if (candidates == null || candidates.isEmpty()) {
            return Report.empty();
        }
        List<Cluster> clusters = cluster(candidates);
        List<MemoryEntry> stored = new ArrayList<>();
        List<MemoryEntry> merged = new ArrayList<>();
        List<Conflict> conflicts = new ArrayList<>();
        List<Path> drafts = new ArrayList<>();
        int pending = 0;
        int unchanged = 0;
        int dismissed = 0;
        Set<String> promoted = store == null ? Set.of() : store.readPromoted();
        Set<String> newlyPromoted = new LinkedHashSet<>();
        for (Cluster cluster : clusters) {
            Set<String> sessions = cluster.sessions();
            if (sessions.size() < MIN_SUPPORT && !cluster.statedPreference()) {
                pending++;
                continue;
            }
            MemoryEntry entry = toEntry(cluster, project);
            if (promoted.contains(entry.getId()) && memory.retrieve(entry.getId()).isEmpty()) {
                dismissed++;
                continue;
            }
            LongTermMemory.ExperienceWrite write = memory.writeExperience(entry);
            switch (write.status()) {
                case STORED -> {
                    stored.add(write.entry());
                    newlyPromoted.add(write.entry().getId());
                }
                case MERGED -> merged.add(write.entry());
                case UNCHANGED -> unchanged++;
                case CONFLICT -> conflicts.add(new Conflict(entry, write.conflicts()));
            }
            if ("procedure".equals(cluster.kind) && sessions.size() >= SKILL_MIN_SUPPORT && store != null
                    && write.status() != LongTermMemory.ExperienceWriteStatus.CONFLICT) {
                drafts.add(writeSkillDraft(cluster, write.entry(), store));
            }
        }
        if (store != null && !newlyPromoted.isEmpty()) {
            store.addPromoted(newlyPromoted);
        }
        return new Report(candidates.size(), clusters.size(), pending, stored, merged, unchanged,
                dismissed, conflicts, drafts);
    }

    static List<Cluster> cluster(List<ExperienceCandidate> candidates) {
        List<ExperienceCandidate> ordered = new ArrayList<>(candidates);
        ordered.sort(Comparator.comparingLong(ExperienceCandidate::observedAt));
        List<Cluster> clusters = new ArrayList<>();
        for (ExperienceCandidate candidate : ordered) {
            Cluster target = null;
            for (Cluster cluster : clusters) {
                if (cluster.kind.equals(candidate.kind())
                        && (!STATEMENT_KINDS.contains(cluster.kind) || cluster.members.stream().noneMatch(
                                m -> differentVersions(m.content(), candidate.content())))
                        && cluster.members.stream().anyMatch(m -> sameExperience(m.content(), candidate.content()))) {
                    target = cluster;
                    break;
                }
            }
            if (target == null) {
                target = new Cluster(candidate.kind());
                clusters.add(target);
            }
            target.members.add(candidate);
        }
        return clusters;
    }

    static boolean sameExperience(String left, String right) {
        String a = MemoryDeduplicator.canonicalize(left);
        String b = MemoryDeduplicator.canonicalize(right);
        if (a.isEmpty() || b.isEmpty()) {
            return false;
        }
        if (a.equals(b)) {
            return true;
        }
        if (MemoryConflictDetector.isNumericVariant(a, b)) {
            return false;
        }
        double similarity = MemoryConflictDetector.bigramDice(a, b);
        if (similarity >= SAME_EXPERIENCE_SIMILARITY) {
            return true;
        }
        if (similarity < MIN_SIMILARITY_FOR_KEY_TERMS) {
            return false;
        }
        // 模型每次措辞不同，但命令、类名、路径、参数是稳定的：同一个坑换个说法也能归到一起
        Set<String> left0 = ExperienceExtractor.words(left);
        Set<String> right0 = ExperienceExtractor.words(right);
        if (left0.size() < MIN_KEY_TERMS || right0.size() < MIN_KEY_TERMS) {
            return false;
        }
        Set<String> union = new LinkedHashSet<>(left0);
        union.addAll(right0);
        long shared = left0.stream().filter(right0::contains).count();
        return (double) shared / union.size() >= SAME_KEY_TERMS;
    }

    private static final java.util.regex.Pattern VERSIONED = java.util.regex.Pattern.compile(
            "([A-Za-z][A-Za-z+#]*)[\\s-]*v?(\\d+(?:\\.\\d+)*)");
    private static final Set<String> STATEMENT_KINDS = Set.of("preference", "project_fact");

    /**
     * 版本冲突：两条偏好或项目事实里同一个名字（JDK、Node、Python…）对应的版本号完全不同，
     * 比如“统一用 JDK 21”和“已经升级到 JDK 25，CI 也改了”。句式不同、字面相似度低时
     * {@link MemoryConflictDetector} 认不出来，这里补上。只用于经验写入，不改变 /save 的行为。
     */
    static boolean versionConflict(MemoryEntry existing, MemoryEntry incoming) {
        if (!statement(existing) || !statement(incoming) || !MemoryDeduplicator.sameDomain(existing, incoming)) {
            return false;
        }
        return differentVersions(existing.getContent(), incoming.getContent());
    }

    private static boolean differentVersions(String existing, String incoming) {
        Map<String, Set<String>> left = versions(existing);
        Map<String, Set<String>> right = versions(incoming);
        for (Map.Entry<String, Set<String>> name : left.entrySet()) {
            Set<String> other = right.get(name.getKey());
            if (other != null && java.util.Collections.disjoint(name.getValue(), other)) {
                return true;
            }
        }
        return false;
    }

    private static boolean statement(MemoryEntry entry) {
        String source = entry.getMetadata().get("source");
        return "experience".equals(source)
                ? STATEMENT_KINDS.contains(entry.getMetadata().get("kind"))
                : "fact".equals(source);
    }

    private static Map<String, Set<String>> versions(String text) {
        Map<String, Set<String>> versions = new LinkedHashMap<>();
        java.util.regex.Matcher matcher = VERSIONED.matcher(text);
        while (matcher.find()) {
            String name = matcher.group(1).toLowerCase(java.util.Locale.ROOT);
            if (name.length() >= 2) {
                versions.computeIfAbsent(name, key -> new LinkedHashSet<>()).add(matcher.group(2));
            }
        }
        return versions;
    }

    static MemoryEntry toEntry(Cluster cluster, String project) {
        ExperienceCandidate first = cluster.representative();
        Set<String> evidence = new LinkedHashSet<>();
        cluster.members.forEach(member -> evidence.addAll(member.evidenceRefs()));
        Set<String> sessions = cluster.sessions();
        Map<String, String> metadata = new LinkedHashMap<>();
        metadata.put("source", "experience");
        metadata.put("kind", cluster.kind);
        metadata.put("scope", "project");
        metadata.put("project", project);
        metadata.put("verification_pending", "true");
        metadata.put("sessions", String.join(",", sessions));
        metadata.put("evidence", String.join(",", evidence));
        metadata.put("support", String.valueOf(sessions.size()));
        metadata.put("user_stated", String.valueOf(cluster.userStated()));
        String id = "exp-" + shortHash(project + "\u0000" + cluster.kind + "\u0000"
                + MemoryDeduplicator.canonicalize(first.content()));
        return new MemoryEntry(id, first.content(), MemoryEntry.MemoryType.FACT, metadata,
                MemoryEntry.estimateTokens(first.content()));
    }

    private static Path writeSkillDraft(Cluster cluster, MemoryEntry entry, ExperienceStore store) {
        Path file = store.skillDraftsDirectory().resolve(entry.getId()).resolve("SKILL.md");
        StringBuilder body = new StringBuilder();
        body.append("---\n")
                .append("name: ").append(entry.getId()).append('\n')
                .append("description: |\n  ").append(oneLine(entry.getContent(), 120)).append('\n')
                .append("---\n\n")
                .append("> HaoCli 从 ").append(cluster.sessions().size())
                .append(" 次会话中整理的草稿，**没有启用**。核对内容后移入项目的 `.haocli/skills/`，")
                .append("再用 `/skill reload` 和 `/skill trust ").append(entry.getId()).append("` 加载并信任。\n\n")
                .append("## 做法\n\n").append(entry.getContent()).append("\n\n");
        Set<String> variants = new LinkedHashSet<>();
        cluster.members.forEach(member -> variants.add(member.content()));
        variants.remove(entry.getContent());
        if (!variants.isEmpty()) {
            body.append("## 其他会话里的表述\n\n");
            variants.forEach(variant -> body.append("- ").append(variant).append('\n'));
            body.append('\n');
        }
        body.append("## 证据（会话#行号）\n\n");
        cluster.members.forEach(member -> body.append("- ").append(String.join(", ", member.evidenceRefs()))
                .append('\n'));
        store.writeDraft(file, body.toString());
        return file;
    }

    private static String oneLine(String text, int max) {
        String flat = text.replaceAll("\\s+", " ").trim();
        return flat.length() <= max ? flat : flat.substring(0, max) + "…";
    }

    private static String shortHash(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            return HexFormat.of().formatHex(digest, 0, 4);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }
}
