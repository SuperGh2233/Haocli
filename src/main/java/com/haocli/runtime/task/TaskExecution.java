package com.haocli.runtime.task;

import com.haocli.llm.LlmClient.Message;

import java.util.List;
import java.util.Set;

/** Durable state for one claim of a background task. A failed save aborts execution. */
public interface TaskExecution {
    int MAX_ATTEMPTS = 3;

    enum Phase { READY, TOOLS_PENDING, FINALIZING, DONE }

    record Checkpoint(Phase phase, List<Message> messages, Set<String> completedEffects,
                      int modelRequests, long tokens, String answer) {
        public static final Checkpoint INITIAL = new Checkpoint(Phase.READY, List.of(), Set.of(), 0, 0, null);

        public Checkpoint {
            messages = List.copyOf(messages);
            completedEffects = Set.copyOf(completedEffects);
        }

        public boolean resumable() {
            return phase == Phase.READY;
        }
    }

    enum Kind { LLM, TOOL, TASK, CONTEXT }

    record Event(Kind kind, String state, String reason) {}

    Checkpoint checkpoint();

    void save(Checkpoint checkpoint, List<Event> events);

    /** Only a failure with a READY checkpoint and an explicitly retryable reason can requeue. */
    final class Failure extends RuntimeException {
        private final String reason;
        private final boolean retryable;

        public Failure(String reason, String message, boolean retryable) {
            super(message);
            this.reason = reason;
            this.retryable = retryable;
        }

        public String reason() { return reason; }
        boolean retryable() { return retryable; }
    }
}
