package com.haocli.runtime;

import java.time.Instant;

/** PID plus process start time, since a PID alone can be reused after an exit. */
public record ProcessOwner(long pid, String start) {
    public static final ProcessOwner CURRENT = current();

    private static ProcessOwner current() {
        ProcessHandle process = ProcessHandle.current();
        return new ProcessOwner(process.pid(), process.info().startInstant().map(Instant::toString).orElse(""));
    }

    public boolean isAlive() {
        return pid > 0 && ProcessHandle.of(pid).filter(ProcessHandle::isAlive)
                .filter(process -> start == null || start.isBlank() ||
                        process.info().startInstant().map(value -> value.toString().equals(start)).orElse(true))
                .isPresent();
    }
}
