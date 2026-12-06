package com.haocli.llm;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;

class ChatCompletionsUrlTest {

    private static final String DEFAULT = "https://api.example.com/v1";

    @Test
    void blankBaseUrlFallsBackToTheProviderDefault() {
        assertEquals(DEFAULT + "/chat/completions", AbstractOpenAiCompatibleClient.chatCompletionsUrl(null, DEFAULT));
        assertEquals(DEFAULT + "/chat/completions", AbstractOpenAiCompatibleClient.chatCompletionsUrl("  ", DEFAULT));
    }

    @Test
    void trailingSlashesAreDroppedAndTheEndpointIsAppendedOnce() {
        assertEquals("http://localhost:8080/v1/chat/completions",
                AbstractOpenAiCompatibleClient.chatCompletionsUrl(" http://localhost:8080/v1// ", DEFAULT));
        assertEquals("http://localhost:8080/v1/chat/completions",
                AbstractOpenAiCompatibleClient.chatCompletionsUrl("http://localhost:8080/v1/chat/completions/", DEFAULT));
    }

    @Test
    void benchmarkOutputLimitMustBeWithinRange() {
        assertEquals(1, AbstractOpenAiCompatibleClient.requireBenchmarkMaxOutputTokens(1));
        assertEquals(16_384, AbstractOpenAiCompatibleClient.requireBenchmarkMaxOutputTokens(16_384));
        assertThrows(IllegalArgumentException.class,
                () -> AbstractOpenAiCompatibleClient.requireBenchmarkMaxOutputTokens(0));
        assertThrows(IllegalArgumentException.class,
                () -> AbstractOpenAiCompatibleClient.requireBenchmarkMaxOutputTokens(16_385));
    }
}
