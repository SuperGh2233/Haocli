package com.haocli.agent;

import com.haocli.tool.ToolMetadata;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** 压缩时可清理、可 Snip 的工具名单不能包含结果拿不回来的工具。 */
class ContextPruningMetadataTest {
    @Test
    void cleanableResultsAreAllRecoverableOrRepeatable() {
        for (String name : ContextPruning.RECOVERABLE_RESULTS) {
            var meta = ToolMetadata.of(name).orElseThrow(() -> new AssertionError(name + " 没登记"));
            assertNotEquals(ToolMetadata.Recoverability.NON_REPRODUCIBLE, meta.recoverability(), name);
            assertTrue(meta.effect() != ToolMetadata.Effect.DELEGATE && meta.effect() != ToolMetadata.Effect.PERSIST,
                    name);
        }
    }

    @Test
    void snipCandidatesAreReadOnlyAndReproducible() {
        for (String name : ContextPruning.READ_RESULTS) {
            var meta = ToolMetadata.of(name).orElseThrow(() -> new AssertionError(name + " 没登记"));
            assertTrue(meta.readOnly(), name);
            assertEquals(ToolMetadata.Effect.READ_LOCAL == meta.effect() || meta.effect() == ToolMetadata.Effect.READ_EXTERNAL,
                    true, name);
        }
    }
}
