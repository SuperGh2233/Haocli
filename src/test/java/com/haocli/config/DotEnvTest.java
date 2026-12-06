package com.haocli.config;

import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;

class DotEnvTest {

    @Test
    void readsTheFirstExactKeyAndIgnoresCommentsAndPrefixes(@TempDir Path dir) throws IOException {
        Path env = dir.resolve(".env");
        Files.writeString(env, """
                # API_KEY=commented
                API_KEY_EXTRA=wrong

                  API_KEY =spaced-key-is-not-a-match
                API_KEY=  first value \s
                API_KEY=second
                EMPTY=
                QUOTED="kept as is"
                """, StandardCharsets.UTF_8);

        assertEquals("first value", DotEnv.read(env, "API_KEY"));
        assertEquals("", DotEnv.read(env, "EMPTY"));
        assertEquals("\"kept as is\"", DotEnv.read(env, "QUOTED"));
        assertNull(DotEnv.read(env, "MISSING"));
    }

    @Test
    void missingFilesAndDirectoriesHaveNoValue(@TempDir Path dir) throws IOException {
        assertNull(DotEnv.read(dir.resolve("absent.env"), "KEY"));
        assertNull(DotEnv.read(dir, "KEY"));
        assertNull(DotEnv.read(null, "KEY"));
        assertNull(DotEnv.readQuietly(dir.resolve("absent.env"), "KEY"));
    }
}
