package com.haocli.memory;

import com.haocli.skill.SkillRegistry;
import com.haocli.skill.SkillStateStore;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Path;
import java.nio.file.Files;
import java.io.UncheckedIOException;
import java.time.Instant;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 第二阶段整合：筛选、去重、冲突、证据合并、尊重删除。 */
class ExperienceConsolidatorTest {
    @TempDir Path tempDir;

    private static final String PROJECT = "proj";

    @Test
    void singleToolObservationWaitsForASecondSession() {
        LongTermMemory memory = memory();
        ExperienceStore store = store();
        ExperienceCandidate first = pitfall("s1", "构建报 release version 21 not supported 时先 export JAVA_HOME 再构建", 1);

        ExperienceConsolidator.Report one = ExperienceConsolidator.consolidate(List.of(first), PROJECT, memory, store);
        assertEquals(1, one.pending());
        assertEquals(0, memory.size());

        ExperienceCandidate second = pitfall("s2", "构建报 release version 21 not supported 时，先 export JAVA_HOME 再构建", 2);
        ExperienceConsolidator.Report two = ExperienceConsolidator.consolidate(List.of(first, second), PROJECT, memory, store);
        assertEquals(1, two.stored().size());
        MemoryEntry entry = two.stored().get(0);
        assertEquals("2", entry.getMetadata().get("support"));
        assertEquals("s1#1,s2#1", entry.getMetadata().get("evidence"));
        assertEquals("true", entry.getMetadata().get("verification_pending"));
        assertEquals(first.content(), entry.getContent(), "数字一样多、各用一次时取最早的表述");
    }

    @Test
    void theMostGeneralPhrasingRepresentsTheCluster() {
        LongTermMemory memory = memory();
        ExperienceConsolidator.Report report = ExperienceConsolidator.consolidate(List.of(
                procedure("s1", "发版时先运行 mvn clean test -Pquick，通过后再 git tag v1.4.0 打标签", 1),
                procedure("s2", "发版时先运行 mvn clean test -Pquick，通过后再 git tag vX.Y.Z 打标签", 2)),
                PROJECT, memory, store());
        assertEquals(1, report.stored().size());
        assertTrue(report.stored().get(0).getContent().contains("vX.Y.Z"), report.stored().toString());
    }

    @Test
    void userStatedExperienceIsPromotedImmediately() {
        LongTermMemory memory = memory();
        ExperienceCandidate preference = new ExperienceCandidate("s1", PROJECT, "preference",
                "提交代码前必须运行 mvn -Pquick test", List.of(1), true, 1);
        ExperienceConsolidator.Report report = ExperienceConsolidator.consolidate(
                List.of(preference), PROJECT, memory, store());
        assertEquals(1, report.stored().size());
    }

    @Test
    void aQuestionTheUserAskedIsNotAUserStatedExperience() {
        LongTermMemory memory = memory();
        ExperienceCandidate asked = new ExperienceCandidate("s1", PROJECT, "pitfall",
                "Jackson 报 UnrecognizedPropertyException 时给类加 @JsonIgnoreProperties(ignoreUnknown = true)",
                List.of(1, 7), true, 1);
        ExperienceConsolidator.Report report = ExperienceConsolidator.consolidate(
                List.of(asked), PROJECT, memory, store());
        assertEquals(1, report.pending(), "用户只是问了问题，解法要等另一个会话印证");
        assertEquals(0, memory.size());
    }

    @Test
    void duplicateOfAUserFactOnlyAddsEvidence() {
        LongTermMemory memory = memory();
        Instant verified = Instant.parse("2026-01-01T00:00:00Z");
        Map<String, String> metadata = new LinkedHashMap<>();
        metadata.put("source", "fact");
        metadata.put("scope", "project");
        metadata.put("project", PROJECT);
        memory.store(new MemoryEntry("fact-1", "提交代码前必须运行 mvn -Pquick test", MemoryEntry.MemoryType.FACT,
                verified, verified, metadata, 10));

        ExperienceCandidate same = new ExperienceCandidate("s9", PROJECT, "preference",
                "提交代码前必须运行 mvn -Pquick test。", List.of(3), true, 5);
        ExperienceConsolidator.Report report = ExperienceConsolidator.consolidate(List.of(same), PROJECT, memory, store());

        assertEquals(1, report.merged().size());
        MemoryEntry merged = memory.retrieve("fact-1").orElseThrow();
        assertEquals("fact", merged.getMetadata().get("source"));
        assertEquals("s9#3", merged.getMetadata().get("evidence"));
        assertEquals(verified, merged.getLastVerifiedAt(), "经验佐证不等于用户核实");
        assertFalse(merged.getMetadata().containsKey("verification_pending"));
        assertEquals(1, memory.size());
    }

    @Test
    void conflictingExperienceIsReportedNotWritten() {
        LongTermMemory memory = memory();
        ExperienceCandidate old = new ExperienceCandidate("s1", PROJECT, "preference", "项目统一使用 JDK 21",
                List.of(1), true, 1);
        ExperienceCandidate newer = new ExperienceCandidate("s2", PROJECT, "preference", "项目统一使用 JDK 25",
                List.of(1), true, 2);
        ExperienceConsolidator.Report report = ExperienceConsolidator.consolidate(
                List.of(newer, old), PROJECT, memory, store());

        assertEquals(1, report.stored().size());
        assertTrue(report.stored().get(0).getContent().contains("21"), "按会话时间，先发生的先写入");
        assertEquals(1, report.conflicts().size());
        assertTrue(report.conflicts().get(0).incoming().getContent().contains("25"));
        assertEquals(1, memory.size());
    }

    @Test
    void differentVersionOfTheSameToolIsAConflictEvenWhenWordedDifferently() {
        LongTermMemory memory = memory();
        ExperienceCandidate old = new ExperienceCandidate("s1", PROJECT, "preference",
                "这个项目统一使用 JDK 21，提交前必须运行 mvn -Pquick test", List.of(1), true, 1);
        ExperienceCandidate newer = new ExperienceCandidate("s2", PROJECT, "preference",
                "项目已升级到 JDK 25，以后统一使用 JDK 25，CI 配置的 java-version 也用 25", List.of(1), true, 2);
        ExperienceConsolidator.Report report = ExperienceConsolidator.consolidate(
                List.of(old, newer), PROJECT, memory, store());
        assertEquals(1, report.stored().size());
        assertEquals(1, report.conflicts().size());
    }

    @Test
    void nearIdenticalPreferencesWithDifferentVersionsRemainInConflict() {
        LongTermMemory memory = memory();
        ExperienceStore store = store();
        ExperienceCandidate old = new ExperienceCandidate("s1", PROJECT, "preference",
                "项目默认使用 JDK 21，提交前必须运行 mvn -Pquick test 并确认所有模块正常编译",
                List.of(1), true, 1);
        ExperienceCandidate newer = new ExperienceCandidate("s2", PROJECT, "preference",
                "项目默认使用 JDK 25，提交前应运行 mvn -Pquick test 并确认所有模块正常编译",
                List.of(1), true, 2);
        assertTrue(ExperienceConsolidator.sameExperience(old.content(), newer.content()),
                "仅靠字面相似度会把这两条并为一条");
        ExperienceConsolidator.Report together = ExperienceConsolidator.consolidate(
                List.of(old, newer), PROJECT, memory, store);
        assertEquals(1, together.conflicts().size());

        ExperienceConsolidator.Report later = ExperienceConsolidator.consolidate(
                List.of(newer), PROJECT, memory, store);
        assertEquals(1, later.conflicts().size());
        assertEquals("1", memory.getAll().get(0).getMetadata().get("support"));
    }

    @Test
    void versionsInsidePitfallsDoNotCountAsConflicts() {
        LongTermMemory memory = memory();
        List<ExperienceCandidate> candidates = List.of(
                new ExperienceCandidate("s1", PROJECT, "preference", "项目统一使用 JDK 25", List.of(1), true, 3),
                pitfall("s1", "报 release version 21 not supported 时是 JAVA_HOME 指向了 JDK 17，先切换 JDK 再构建", 1),
                pitfall("s2", "报 release version 21 not supported 时是 JAVA_HOME 指向了 JDK 17，先切换 JDK 再构建", 2));
        ExperienceConsolidator.Report report = ExperienceConsolidator.consolidate(candidates, PROJECT, memory, store());
        assertEquals(2, report.stored().size(), report.conflicts().toString());
        assertEquals(0, report.conflicts().size());
    }

    @Test
    void rerunIsIdempotentAndDeletedEntriesStayDeleted() {
        LongTermMemory memory = memory();
        ExperienceStore store = store();
        List<ExperienceCandidate> candidates = List.of(
                pitfall("s1", "ToolRegistryTest 报 AccessDeniedException 时加 -Dhaocli.audit.dir=/tmp/a", 1),
                pitfall("s2", "测试报 AccessDeniedException 时运行 mvn 加 -Dhaocli.audit.dir=/tmp/a", 2));
        ExperienceConsolidator.Report first = ExperienceConsolidator.consolidate(candidates, PROJECT, memory, store);
        assertEquals(1, first.stored().size(), "措辞不同但命令和参数相同，归为同一条经验");

        ExperienceConsolidator.Report again = ExperienceConsolidator.consolidate(candidates, PROJECT, memory, store);
        assertEquals(0, again.stored().size());
        assertEquals(1, again.unchanged());

        memory.delete(first.stored().get(0).getId());
        ExperienceConsolidator.Report afterDelete = ExperienceConsolidator.consolidate(candidates, PROJECT, memory, store);
        assertEquals(1, afterDelete.dismissed());
        assertEquals(0, memory.size());
    }

    @Test
    void numericVariantsNeverCluster() {
        assertFalse(ExperienceConsolidator.sameExperience("项目统一使用 JDK 21", "项目统一使用 JDK 25"));
        assertTrue(ExperienceConsolidator.sameExperience(
                "发布前先运行 mvn clean test -Pquick，通过后再用 git tag 打版本标签",
                "发版时先运行 mvn clean test -Pquick，通过后再 git tag 打标签并推送"));
        assertFalse(ExperienceConsolidator.sameExperience(
                "mvn -Pquick test 报内存不足时调大堆",
                "mvn -Pquick test 卡住不动是因为端口被占用了需要先结束旧进程"));
    }

    @Test
    void repeatedProcedureBecomesAnInactiveSkillDraft() throws Exception {
        LongTermMemory memory = memory();
        ExperienceStore store = store();
        List<ExperienceCandidate> candidates = List.of(
                procedure("s1", "发布前先运行 mvn clean test -Pquick，通过后再用 git tag 打版本标签", 1),
                procedure("s2", "发版时先运行 mvn clean test -Pquick，通过后再 git tag 打标签并推送", 2),
                procedure("s3", "发布版本前运行 mvn clean test -Pquick，测试通过后再打 git tag", 3));
        ExperienceConsolidator.Report report = ExperienceConsolidator.consolidate(candidates, PROJECT, memory, store);

        assertEquals(1, report.skillDrafts().size());
        Path draft = report.skillDrafts().get(0);
        assertTrue(draft.startsWith(store.skillDraftsDirectory()), "草稿不在任何 Skill 加载目录里");
        String text = java.nio.file.Files.readString(draft);
        assertTrue(text.contains("没有启用"));
        assertTrue(text.contains("s3#1"));

        Path projectSkills = Files.createDirectories(tempDir.resolve("project-skills"));
        SkillRegistry skills = new SkillRegistry(null, null, projectSkills,
                new SkillStateStore(tempDir.resolve("skill-state.json")));
        skills.reload();
        assertTrue(skills.allSkills().isEmpty(), "草稿不会自动注册");
        Path installed = Files.createDirectories(projectSkills.resolve(draft.getParent().getFileName()));
        Files.copy(draft, installed.resolve("SKILL.md"));
        skills.reload();
        var skill = skills.findSkill(installed.getFileName().toString());
        assertNotNull(skill);
        assertFalse(skills.isTrusted(skill));
        skills.trust(skill);
        assertTrue(skills.isTrusted(skill));

        Files.writeString(draft, text + "\n人工审核备注");
        ExperienceConsolidator.consolidate(candidates, PROJECT, memory, store);
        assertTrue(Files.readString(draft).endsWith("人工审核备注"));
    }

    @Test
    void writeFailureDoesNotReportPromotionOrKeepAnInMemoryEntry() throws Exception {
        LongTermMemory memory = memory();
        ExperienceStore store = store();
        Files.createDirectory(memory.storageDirectory().toPath().resolve("long_term_memory.json"));
        List<ExperienceCandidate> candidates = List.of(
                pitfall("s1", "构建报 release version 21 not supported 时先 export JAVA_HOME 再构建", 1),
                pitfall("s2", "构建报 release version 21 not supported 时先 export JAVA_HOME 再构建", 2));
        assertThrows(UncheckedIOException.class,
                () -> ExperienceConsolidator.consolidate(candidates, PROJECT, memory, store));
        assertEquals(0, memory.size());
        assertTrue(store.readPromoted().isEmpty());
    }

    private LongTermMemory memory() {
        return new LongTermMemory(tempDir.resolve("memory").toFile());
    }

    private ExperienceStore store() {
        return new ExperienceStore(tempDir.resolve("memory").resolve("experience"));
    }

    private static ExperienceCandidate pitfall(String session, String content, long at) {
        return new ExperienceCandidate(session, PROJECT, "pitfall", content, List.of(1), false, at);
    }

    private static ExperienceCandidate procedure(String session, String content, long at) {
        return new ExperienceCandidate(session, PROJECT, "procedure", content, List.of(1), false, at);
    }
}
