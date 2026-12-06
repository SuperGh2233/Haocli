package com.haocli.runtime.api;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.haocli.agent.event.AgentEvent;
import com.haocli.agent.event.AgentEvent.TurnStatus;
import com.haocli.agent.event.AgentEventListener;
import com.haocli.headless.AgentEventJson;
import com.haocli.runtime.api.RuntimeThreadStore.Turn;
import com.haocli.runtime.api.RuntimeThreadStore.TurnOutcome;
import com.haocli.runtime.api.RuntimeThreadStore.Work;
import com.haocli.runtime.task.DurableTask;
import com.haocli.runtime.task.TaskExecution;
import com.haocli.runtime.task.TaskExecution.Checkpoint;
import com.haocli.runtime.task.TaskExecution.Phase;
import com.haocli.runtime.task.TaskRunner;
import com.haocli.runtime.task.TaskStatus;

import java.util.List;
import java.util.Objects;
import java.util.concurrent.Executor;
import java.util.concurrent.RejectedExecutionException;
import java.util.regex.Pattern;

/** Coordinates durable turn acceptance and asynchronous execution independently of the HTTP transport. */
final class RuntimeTurns {
    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final Pattern REQUEST_KEY = Pattern.compile("[A-Za-z0-9._:-]{1,128}");

    private final RuntimeThreadStore store;
    private final TaskRunner runner;
    private final Executor executor;
    private final String recoveryScope;

    RuntimeTurns(RuntimeThreadStore store, TaskRunner runner, Executor executor) {
        this.store = store;
        this.runner = runner;
        this.executor = executor;
        this.recoveryScope = runner.recoveryScope();
    }

    void resumeInterrupted() {
        store.claimInterruptedTurns(recoveryScope).forEach(this::schedule);
    }

    Turn submit(String threadId, String input, String requestKey) {
        if (requestKey != null && !REQUEST_KEY.matcher(requestKey).matches()) {
            throw new IllegalArgumentException("invalid_idempotency_key");
        }
        var accepted = store.acceptTurn(threadId, input, requestKey, recoveryScope);
        if (accepted.created() && !schedule(accepted.work())) {
            return new Turn(accepted.turn().id(), "failed");
        }
        return accepted.turn();
    }

    private boolean schedule(Work work) {
        try {
            executor.execute(() -> run(work));
            return true;
        } catch (RejectedExecutionException e) {
            store.finishTurn(work.threadId(), work.id(), new TurnOutcome(TurnStatus.FAILED,
                    "服务暂时无法开始执行这一轮。", "execution_unavailable"));
            return false;
        }
    }

    private void run(Work work) {
        TurnEventWriter events = new TurnEventWriter(store, work.threadId(), work.id(), work.attempt());
        TurnExecution execution = work.checkpoint() == null ? null : new TurnExecution(work, events);
        TurnOutcome outcome;
        try {
            if (execution == null) {
                String answer = runner.run(work.input(), events);
                outcome = outcome(events.finished(), answer);
            } else {
                var task = new DurableTask(work.id(), TaskStatus.RUNNING, work.input(), null, null,
                        work.startedAt(), work.startedAt(), null, 0);
                runner.run(task, execution, events);
                if (execution.checkpoint().phase() == Phase.DONE) return;
                throw new TaskExecution.Failure("incomplete_checkpoint", "任务结束时缺少最终检查点。", false);
            }
        } catch (Exception e) {
            String reason = e instanceof TaskExecution.Failure failure ? failure.reason() : null;
            AgentEvent.TurnFinished finished = events.finished();
            TurnStatus status = finished != null && finished.status() == TurnStatus.CANCELLED
                    ? TurnStatus.CANCELLED : TurnStatus.FAILED;
            outcome = new TurnOutcome(status, Objects.toString(e.getMessage(), ""), reason);
        }
        try {
            events.flush();
        } finally {
            store.finishTurn(work.threadId(), work.id(), outcome);
        }
    }

    private static TurnOutcome outcome(AgentEvent.TurnFinished finished, String answer) {
        if (finished == null) return new TurnOutcome(TurnStatus.COMPLETED, answer, null);
        TurnStatus status = finished.status();
        if ((status == TurnStatus.FAILED || status == TurnStatus.CANCELLED)
                && finished.answer() != null && !finished.answer().isBlank()) {
            answer = finished.answer();
        }
        return new TurnOutcome(status, answer, finished.reason());
    }

    private final class TurnExecution implements TaskExecution {
        private final Work work;
        private final TurnEventWriter writer;
        private Checkpoint saved;

        TurnExecution(Work work, TurnEventWriter writer) {
            this.work = work;
            this.writer = writer;
            this.saved = work.checkpoint();
        }

        @Override
        public Checkpoint checkpoint() {
            return saved;
        }

        @Override
        public void save(Checkpoint checkpoint, List<Event> events) {
            TurnOutcome completion = null;
            if (checkpoint.phase() == Phase.DONE) {
                writer.flush();
                completion = outcome(writer.finished(), checkpoint.answer());
            }
            store.saveCheckpoint(work, checkpoint, completion);
            saved = checkpoint;
        }
    }

    /**
     * 把一轮的 Agent 事件写进 thread 的事件流。思考 / 正文增量一个 token 一条，每条都写库太慢，
     * 所以连续的同类增量先攒着，攒满 {@link #MERGE_LIMIT} 个字符或来了别的事件时合并成一条写入。
     */
    static final class TurnEventWriter implements AgentEventListener {
        static final int MERGE_LIMIT = 512;

        private final RuntimeThreadStore store;
        private final String threadId;
        private final String turnId;
        private final int attempt;
        private final StringBuilder pending = new StringBuilder();
        /** 正在攒的增量是哪一类；null 表示没有。 */
        private Class<? extends AgentEvent> pendingType;
        /** 本轮的结束事件；runner 不发事件时一直是 null。 */
        private AgentEvent.TurnFinished finished;

        TurnEventWriter(RuntimeThreadStore store, String threadId, String turnId) {
            this(store, threadId, turnId, 0);
        }

        TurnEventWriter(RuntimeThreadStore store, String threadId, String turnId, int attempt) {
            this.store = store;
            this.threadId = threadId;
            this.turnId = turnId;
            this.attempt = attempt;
        }

        @Override
        public synchronized void onEvent(AgentEvent event) {
            if (event instanceof AgentEvent.TurnFinished turnFinished) {
                finished = turnFinished;
            }
            String delta = event instanceof AgentEvent.TextDelta text ? text.text()
                    : event instanceof AgentEvent.ReasoningDelta reasoning ? reasoning.text() : null;
            if (delta == null) {
                flush();
                write(event);
                return;
            }
            if (pendingType != null && pendingType != event.getClass()) {
                flush();
            }
            pendingType = event.getClass();
            pending.append(delta);
            if (pending.length() >= MERGE_LIMIT) {
                flush();
            }
        }

        synchronized AgentEvent.TurnFinished finished() {
            return finished;
        }

        /** 把攒着的增量写出去；一轮结束时调用方也要调一次，免得最后一段丢掉。 */
        synchronized void flush() {
            if (pendingType == null) {
                return;
            }
            String text = pending.toString();
            AgentEvent merged = pendingType == AgentEvent.TextDelta.class
                    ? new AgentEvent.TextDelta(text)
                    : new AgentEvent.ReasoningDelta(text);
            pendingType = null;
            pending.setLength(0);
            write(merged);
        }

        private void write(AgentEvent event) {
            ObjectNode payload = AgentEventJson.toJson(event);
            ObjectNode data = MAPPER.createObjectNode();
            data.put("turn_id", turnId);
            if (attempt > 0) data.put("attempt", attempt);
            data.set("event", payload);
            store.appendEvent(threadId, "agent." + payload.path("type").asText("unknown"), data.toString());
        }
    }

}
