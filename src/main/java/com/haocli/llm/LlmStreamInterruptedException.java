package com.haocli.llm;

import java.io.IOException;

final class LlmStreamInterruptedException extends IOException {
    LlmStreamInterruptedException(String message) {
        super(message);
    }
}
