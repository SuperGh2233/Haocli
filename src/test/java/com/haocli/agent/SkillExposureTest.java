package com.haocli.agent;

import com.haocli.skill.SkillRegistry;
import com.haocli.skill.SkillStateStore;
import com.haocli.testing.ScriptedLlmClient;
import com.haocli.tool.ToolRegistry;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;

import static com.haocli.testing.ScriptedLlmClient.answer;
import static org.junit.jupiter.api.Assertions.assertEquals;

/** 一个会话里 Skill 出现在系统提示词索引里，只记一次，不管提示词重建多少回。 */
class SkillExposureTest {
    @TempDir Path dir;

    @Test
    void listedSkillIsCountedOncePerAgentSession() throws Exception {
        Path skillDir = dir.resolve("skills/release-check");
        Files.createDirectories(skillDir);
        Files.writeString(skillDir.resolve("SKILL.md"),
                "---\nname: release-check\ndescription: 发版前检查清单\n---\nbody");
        var store = new SkillStateStore(dir.resolve("skills.json"));
        var skills = new SkillRegistry(null, dir.resolve("skills"), null, store);
        skills.reload();
        var tools = new ToolRegistry();
        tools.setProjectPath(dir.toString());
        var llm = ScriptedLlmClient.of(answer("a"), answer("b"));
        var agent = new Agent(llm, tools);
        agent.setSkillRegistry(skills);

        agent.run("hello");
        agent.run("again");

        assertEquals(1, store.sessionsListed("release-check"));
    }
}
