package com.haocli.cli;

import com.haocli.llm.LlmClient.Message;
import com.haocli.memory.InternalUserMessages;
import com.haocli.skill.Skill;
import com.haocli.skill.SkillIndexFormatter;
import com.haocli.skill.SkillRegistry;
import com.haocli.skill.SkillStateStore;
import com.haocli.tool.LoadedSkillMessages;
import com.haocli.tool.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** disable-model-invocation：模型看不见也加载不了，用户用 /skill use 手动加载。 */
class SkillUserInvocationTest {
    @TempDir Path dir;

    private static void skill(Path root, String name, String extraFrontmatter) throws IOException {
        Path skillDir = root.resolve(name);
        Files.createDirectories(skillDir);
        Files.writeString(skillDir.resolve("SKILL.md"), "---\nname: " + name + "\ndescription: do " + name
                + "\n" + extraFrontmatter + "---\nbody for " + name + "\n");
    }

    private SkillRegistry registry(Path userRoot, Path projectRoot) throws IOException {
        SkillRegistry registry = new SkillRegistry(null, userRoot, projectRoot,
                new SkillStateStore(dir.resolve("skills.json")));
        registry.reload();
        return registry;
    }

    private SkillRegistry userRegistry() throws IOException {
        Path userRoot = dir.resolve("user-skills");
        skill(userRoot, "model-ok", "");
        skill(userRoot, "manual-only", "disable-model-invocation: true\n");
        return registry(userRoot, null);
    }

    @Test
    void theFlagIsParsedAndDefaultsToOff() throws IOException {
        SkillRegistry registry = userRegistry();
        assertTrue(registry.findAnySkill("manual-only").modelInvocationDisabled());
        assertFalse(registry.findAnySkill("model-ok").modelInvocationDisabled());
    }

    @Test
    void theModelFacingIndexOmitsUserOnlySkills() throws IOException {
        String index = SkillIndexFormatter.format(userRegistry().enabledSkills());
        assertTrue(index.contains("model-ok"));
        assertFalse(index.contains("manual-only"), index);
        assertEquals("", SkillIndexFormatter.format(List.of(userRegistry().findAnySkill("manual-only"))));
    }

    @Test
    void loadSkillRefusesUserOnlySkillsButStillLoadsOthers() throws IOException {
        ToolRegistry tools = new ToolRegistry();
        tools.setProjectPath(dir.toString());
        tools.setSkillRegistry(userRegistry());
        String refused = tools.executeTool("load_skill", "{\"name\":\"manual-only\"}");
        assertTrue(refused.contains("只允许用户手动加载"), refused);
        assertFalse(refused.contains("body for manual-only"));
        assertTrue(tools.executeTool("load_skill", "{\"name\":\"model-ok\"}").contains("已加载 skill"));
    }

    @Test
    void forUserBuildsAnInternalInjectionOnceAndRefusesDuplicates() throws IOException {
        SkillRegistry registry = userRegistry();
        Skill skill = registry.findAnySkill("manual-only");
        LoadedSkillMessages.UserLoad first = LoadedSkillMessages.forUser(skill, registry, List.of());
        assertTrue(first.message().startsWith(InternalUserMessages.SKILL_INJECTION_MARKER));
        assertTrue(first.message().contains(InternalUserMessages.SKILL_SECTION_PREFIX + "manual-only"));
        assertTrue(first.message().contains("body for manual-only"));
        assertTrue(InternalUserMessages.isInternal(Message.user(first.message())), "压缩器不能把它当成用户轮次");

        LoadedSkillMessages.UserLoad again = LoadedSkillMessages.forUser(skill, registry,
                List.of(Message.user(first.message())));
        assertEquals("", again.message());
        assertTrue(again.reason().contains("已经在当前上下文里"));
    }

    @Test
    void forUserRefusesAnUntrustedProjectSkill() throws IOException {
        Path projectRoot = dir.resolve("project-skills");
        skill(projectRoot, "repo-skill", "");
        SkillRegistry registry = registry(null, projectRoot);
        LoadedSkillMessages.UserLoad load = LoadedSkillMessages.forUser(
                registry.findAnySkill("repo-skill"), registry, List.of());
        assertEquals("", load.message());
        assertTrue(load.reason().contains("/skill trust repo-skill"), load.reason());
    }

    @Test
    void useCommandReportsSuccessAndEachFailure() throws IOException {
        SkillRegistry registry = userRegistry();
        List<String> loaded = new java.util.ArrayList<>();
        String ok = SkillCommandHandler.use(registry, skill -> { loaded.add(skill.name()); return ""; }, "manual-only");
        assertEquals(List.of("manual-only"), loaded);
        assertTrue(ok.contains("已把 skill 加载进当前对话"), ok);

        assertTrue(SkillCommandHandler.use(registry, skill -> "", " ").contains("请提供 skill 名称"));
        assertTrue(SkillCommandHandler.use(registry, skill -> "", "ghost").contains("Skill 未找到"));
        assertTrue(SkillCommandHandler.use(registry, skill -> "占用预算", "model-ok").contains("占用预算"));

        new SkillStateStore(dir.resolve("skills.json")).disable("model-ok");
        assertTrue(SkillCommandHandler.use(registry, skill -> "", "model-ok").contains("已被禁用"));
    }

    @Test
    void showMentionsTheFlagAndTheParserKnowsTheCommand() throws IOException {
        assertTrue(SkillCommandHandler.show(userRegistry(), "manual-only").contains("disable-model-invocation: true"));
        CliCommandParser.ParsedCommand command = CliCommandParser.parse("/skill use manual-only");
        assertEquals(CliCommandParser.CommandType.SKILL_USE, command.type());
        assertEquals("manual-only", command.payload());
        assertNotNull(CliCommandParser.parse("/skill show manual-only"));
    }
}
