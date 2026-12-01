package com.haocli.prompt;

import com.haocli.llm.LlmClient.Message;
import com.haocli.memory.InternalUserMessages;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 子目录 HAO.md 惰性加载的纯逻辑：找哪些文件、不重复注入、体积上限、内部消息标记。 */
class NestedProjectMemoryTest {
    @TempDir Path root;

    private Path write(String relative, String content) throws IOException {
        Path file = root.resolve(relative);
        Files.createDirectories(file.getParent());
        Files.writeString(file, content);
        return file;
    }

    @Test
    void collectsEveryLevelBetweenTheFileAndTheRootOuterFirstAndSkipsTheRootItself() throws IOException {
        write("HAO.md", "root rules");
        Path outer = write("services/HAO.md", "services rules");
        Path inner = write("services/payment/HAO.md", "payment rules");
        Path touched = write("services/payment/api/Pay.java", "class Pay {}");
        assertEquals(List.of(outer, inner), NestedProjectMemory.candidates(root, touched));
    }

    @Test
    void aFileDirectlyUnderTheRootOrOutsideItHasNoNestedRules() throws IOException {
        write("HAO.md", "root rules");
        Path top = write("README.md", "x");
        assertEquals(List.of(), NestedProjectMemory.candidates(root, top));
        assertEquals(List.of(), NestedProjectMemory.candidates(root, root.getParent().resolve("elsewhere/a.txt")));
    }

    @Test
    void vendoredAndBuildDirectoriesAreIgnored() throws IOException {
        write("node_modules/pkg/HAO.md", "evil");
        Path touched = write("node_modules/pkg/index.js", "x");
        assertEquals(List.of(), NestedProjectMemory.candidates(root, touched));
        write("src/target/HAO.md", "evil");
        assertEquals(List.of(), NestedProjectMemory.candidates(root, write("src/target/a.txt", "x")));
    }

    @Test
    void messageCarriesTheMarkerAndRelativePathsAndIsRecognisedAsInternal() throws IOException {
        Path memory = write("services/HAO.md", "use the shared client");
        String message = NestedProjectMemory.message(root, List.of(memory), List.of());
        assertTrue(message.startsWith(NestedProjectMemory.MARKER));
        assertTrue(message.contains(NestedProjectMemory.SECTION_PREFIX + "services/HAO.md"));
        assertTrue(message.contains("use the shared client"));
        assertTrue(InternalUserMessages.isInternal(Message.user(message)), "压缩器不能把它当成用户轮次");
    }

    @Test
    void anAlreadyInjectedFileIsNotInjectedAgainButANewOneIs() throws IOException {
        Path first = write("services/HAO.md", "services rules");
        Path second = write("services/payment/HAO.md", "payment rules");
        String firstMessage = NestedProjectMemory.message(root, List.of(first), List.of());
        List<Message> history = List.of(Message.user("task"), Message.user(firstMessage));
        assertEquals(java.util.Set.of("services/HAO.md"), NestedProjectMemory.loadedPaths(history));
        assertEquals("", NestedProjectMemory.message(root, List.of(first), history));
        String next = NestedProjectMemory.message(root, List.of(first, second), history);
        assertTrue(next.contains("payment rules"));
        assertFalse(next.contains("services rules"));
    }

    @Test
    void importsInANestedFileAreExpandedButCannotEscapeTheProject() throws IOException {
        write("services/shared.md", "shared payment conventions");
        Path memory = write("services/HAO.md", "own rules\n@shared.md\n@../../outside.md\n");
        Files.writeString(root.getParent().resolve("outside.md"), "SECRET outside the project");
        String message = NestedProjectMemory.message(root, List.of(memory), List.of());
        assertTrue(message.contains("own rules"));
        assertTrue(message.contains("shared payment conventions"), message);
        assertFalse(message.contains("SECRET outside the project"), message);
    }

    @Test
    void oversizedFilesAreCutAndTheTotalIsCapped() throws IOException {
        Path big = write("a/HAO.md", ("rule line\n").repeat(2_000));
        String message = NestedProjectMemory.message(root, List.of(big), List.of());
        assertTrue(message.length() < NestedProjectMemory.MAX_FILE_CHARS + 500);
        assertTrue(message.contains("已截断"));
        // 历史里已注入的总量到了上限，新的不再加
        String filler = NestedProjectMemory.MARKER + "\n" + NestedProjectMemory.SECTION_PREFIX + "x/HAO.md\n\n"
                + "z".repeat(NestedProjectMemory.MAX_TOTAL_CHARS);
        Path another = write("b/HAO.md", "more rules");
        assertEquals("", NestedProjectMemory.message(root, List.of(another), List.of(Message.user(filler))));
    }

    @Test
    void theSwitchDefaultsToOnAndCanBeTurnedOff() {
        String previous = System.getProperty(NestedProjectMemory.PROPERTY);
        try {
            System.clearProperty(NestedProjectMemory.PROPERTY);
            assertTrue(NestedProjectMemory.enabled());
            System.setProperty(NestedProjectMemory.PROPERTY, "off");
            assertFalse(NestedProjectMemory.enabled());
        } finally {
            if (previous == null) System.clearProperty(NestedProjectMemory.PROPERTY);
            else System.setProperty(NestedProjectMemory.PROPERTY, previous);
        }
    }
}
