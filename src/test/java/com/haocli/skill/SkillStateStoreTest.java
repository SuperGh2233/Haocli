package com.haocli.skill;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.*;

class SkillStateStoreTest {

    @Test
    void returnsEmptyDisabledWhenFileMissing(@TempDir Path tempDir) {
        SkillStateStore store = new SkillStateStore(tempDir.resolve("skills.json"));
        assertTrue(store.disabled().isEmpty());
    }

    @Test
    void persistsDisabledList(@TempDir Path tempDir) {
        Path file = tempDir.resolve("skills.json");
        SkillStateStore store = new SkillStateStore(file);

        store.disable("web-access");
        store.disable("verbose-debug");

        SkillStateStore reload = new SkillStateStore(file);
        Set<String> disabled = reload.disabled();
        assertEquals(2, disabled.size());
        assertTrue(disabled.contains("web-access"));
        assertTrue(disabled.contains("verbose-debug"));
    }

    @Test
    void enableRemovesFromDisabled(@TempDir Path tempDir) {
        Path file = tempDir.resolve("skills.json");
        SkillStateStore store = new SkillStateStore(file);
        store.disable("a");
        store.disable("b");
        store.enable("a");

        Set<String> disabled = new SkillStateStore(file).disabled();
        assertEquals(Set.of("b"), disabled);
    }

    @Test
    void treatsCorruptFileAsEmpty(@TempDir Path tempDir) throws Exception {
        Path file = tempDir.resolve("skills.json");
        Files.writeString(file, "not json {{");
        SkillStateStore store = new SkillStateStore(file);
        assertTrue(store.disabled().isEmpty());
    }

    @Test
    void recordsLoadCountsWithoutTouchingDisabledOrTrust(@TempDir Path tempDir) {
        Path file = tempDir.resolve("skills.json");
        SkillStateStore store = new SkillStateStore(file);
        store.disable("off");
        assertEquals(0, store.loads("web-access"));
        store.recordLoad("web-access");
        store.recordLoad("web-access");
        store.recordLoad(" ");
        store.recordLoad(null);

        SkillStateStore reload = new SkillStateStore(file);
        assertEquals(2, reload.loads("web-access"));
        assertEquals(0, reload.loads("never-loaded"));
        assertEquals(Set.of("off"), reload.disabled());
        reload.enable("off");
        assertEquals(2, new SkillStateStore(file).loads("web-access"), "改启停不丢计数");
    }

    @Test
    void skillConfigIsPersistedValidatedAndIndependentOfOtherState(@TempDir Path tempDir) {
        Path file = tempDir.resolve("skills.json");
        SkillStateStore store = new SkillStateStore(file);
        assertNull(store.setConfig("deploy", "env", "staging"));
        assertNull(store.setConfig("deploy", "region", "cn-north-1"));
        store.disable("other");
        store.recordLoad("deploy");

        SkillStateStore reload = new SkillStateStore(file);
        assertEquals(java.util.List.of("env", "region"), java.util.List.copyOf(reload.config("deploy").keySet()));
        assertEquals("staging", reload.config("deploy").get("env"));
        assertTrue(reload.config("never").isEmpty());
        assertEquals(Set.of("other"), reload.disabled());

        assertNotNull(store.setConfig("deploy", "Bad Key", "x"));
        assertNotNull(store.setConfig("deploy", "env", "line1\nline2"));
        assertNotNull(store.setConfig("deploy", "env", "x".repeat(SkillStateStore.MAX_CONFIG_VALUE_CHARS + 1)));
        assertEquals("staging", store.config("deploy").get("env"), "被拒绝的写入不改旧值");
        store.unsetConfig("deploy", "env");
        assertFalse(store.config("deploy").containsKey("env"));
        for (int i = 0; i < SkillStateStore.MAX_CONFIG_KEYS; i++) store.setConfig("many", "k" + i, "v");
        assertNotNull(store.setConfig("many", "overflow", "v"));
    }

    @Test
    void exposureCountsSessionsSeparatelyFromLoads(@TempDir Path tempDir) {
        Path file = tempDir.resolve("skills.json");
        SkillStateStore store = new SkillStateStore(file);
        store.recordExposure(java.util.List.of("a", "b"));
        store.recordExposure(java.util.List.of("a"));
        store.recordLoad("a");
        store.recordExposure(java.util.List.of());
        store.recordExposure(null);

        SkillStateStore reload = new SkillStateStore(file);
        assertEquals(2, reload.sessionsListed("a"));
        assertEquals(1, reload.sessionsListed("b"));
        assertEquals(1, reload.loads("a"));
        assertEquals(0, reload.sessionsListed("c"));
    }
}
