package com.haocli.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.haocli.agent.event.AgentEvent;
import com.haocli.headless.ChainRegistry;
import com.haocli.llm.LlmClient.Message;
import com.haocli.llm.MagpieClient;
import com.haocli.memory.AutoCompactionManager;
import com.haocli.tool.ToolRegistry;
import com.haocli.tool.ToolResultBoundary;
import com.haocli.tool.TurnToolPolicy;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.time.Duration;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicReference;

/**
 * One long session that fixes twelve defects in a row under a simulated context window.
 * A request whose estimate exceeds the window is refused locally as a context overflow and never sent.
 */
public final class Chain extends MagpieClient {
    static final String MODEL = "workbuddy/deepseek-v4.1-flash";
    static final ObjectMapper JSON = new ObjectMapper();
    /** Points per token, fitted on 835 earlier requests of the same channel (error below 0.1%). */
    static final double UNCACHED = 36.29e-6, CACHED = 0.72e-6, OUTPUT = 144.98e-6;
    static final int TASK_REQUESTS = 20;

    final Path events = Path.of("events.jsonl");
    final boolean simulate;
    final int window;
    final double pointCap;
    final long tokenCap;
    String task = "";
    String target = "";
    String originalLine = "";
    int taskRequests;
    int attempts;
    long total;
    double points;
    boolean stopped;

    Chain(String[] args) throws IOException {
        super("local", MODEL, "http://127.0.0.1:3425/v1");
        simulate = "dry".equals(args[1]);
        window = Integer.parseInt(args[2]);
        pointCap = Double.parseDouble(args[3]);
        tokenCap = Long.parseLong(args[4]);
        Files.createFile(events);
    }

    void log(String type, Object fields) {
        try {
            var row = JSON.createObjectNode().put("event", type).put("time", System.currentTimeMillis());
            row.set("data", JSON.valueToTree(fields));
            Files.writeString(events, row + "\n", StandardOpenOption.APPEND);
        } catch (IOException e) { throw new UncheckedIOException(e); }
    }

    void startTask(JsonNode spec) {
        task = spec.path("id").asText();
        target = spec.path("target").asText();
        originalLine = spec.path("original").asText();
        taskRequests = 0;
    }

    @Override protected boolean shouldSendReasoningContentInRequestHistory() { return true; }

    @Override protected void customizeRequestBody(ObjectNode body) {
        body.put("max_tokens", 8192);
        body.putObject("stream_options").put("include_usage", true);
    }

    @Override public ChatResponse chat(List<Message> messages, List<Tool> tools, StreamListener listener) throws IOException {
        if (stopped) throw new IOException("Chain stopped");
        if (taskRequests >= TASK_REQUESTS) throw new IOException("Task request limit");
        List<Tool> defs = tools == null ? List.of() : tools;
        int size = OldestFirst.estimate(messages, defs);
        boolean visible = messages.stream().filter(m -> "tool".equals(m.role()) && m.content() != null)
                .anyMatch(m -> m.content().contains(originalLine));
        if (size > window) {
            log("overflow", Map.of("task", task, "estimate", size, "window", window));
            throw new IOException("HTTP 400: maximum context length exceeded (simulated window " + window
                    + ", estimate " + size + ")");
        }
        double reserve = size * 1.5 * UNCACHED + 8192 * OUTPUT;
        if (points + reserve > pointCap || total + 2L * size + 8192 > tokenCap) {
            stopped = true;
            log("cap_stop", Map.of("task", task, "points", points, "reserve", reserve, "total", total));
            throw new IOException("Chain stopped: cap");
        }
        int n = ++attempts;
        int t = ++taskRequests;
        log("request", Map.of("task", task, "n", n, "t", t, "estimate", size, "lineVisible", visible,
                "tools", defs.size(), "kind", tools == null ? "auxiliary" : defs.isEmpty() ? "no-tools" : "turn"));
        long start = System.nanoTime();
        ChatResponse r;
        try {
            if (simulate) {
                List<ToolCall> calls = t == 1 ? List.of(new ToolCall("dry-" + task,
                        new ToolCall.Function("read_file", "{\"path\":\"" + target + "\"}"))) : null;
                r = new ChatResponse("assistant", t == 1 ? "" : "done", null, calls, size + 100, 10, size, MODEL, true);
            } else {
                r = super.chat(messages, tools, listener);
            }
        } catch (IOException | RuntimeException e) {
            log("unresolved", Map.of("task", task, "n", n, "type", e.getClass().getSimpleName(),
                    "message", String.valueOf(e.getMessage())));
            stopped = true;
            throw e;
        }
        if (!r.usagePresent() || r.inputTokens() <= 0 || r.cachedInputTokens() > r.inputTokens()) {
            stopped = true;
            log("missing_usage", Map.of("task", task, "n", n));
            throw new IOException("No reliable usage");
        }
        total += (long) r.inputTokens() + r.outputTokens();
        points += (r.inputTokens() - r.cachedInputTokens()) * UNCACHED + r.cachedInputTokens() * CACHED
                + r.outputTokens() * OUTPUT;
        log("usage", Map.of("task", task, "n", n, "input", r.inputTokens(), "output", r.outputTokens(),
                "cached", r.cachedInputTokens(), "model", String.valueOf(r.resolvedModel()),
                "ms", (System.nanoTime() - start) / 1_000_000));
        return r;
    }

    void event(AgentEvent e) {
        if (e instanceof AgentEvent.ToolCallStarted s) {
            try {
                var args = JSON.readTree(s.argumentsJson());
                String path = args.path("path").asText();
                log("tool", Map.of("task", task, "at", taskRequests, "id", s.id(), "name", s.name(),
                        "target", target.equals(path) || ("./" + target).equals(path),
                        "offset", args.path("offset").asInt(0), "limit", args.path("limit").asInt(0)));
            } catch (IOException ex) { log("invalid", Map.of("task", task, "at", taskRequests)); }
        } else if (e instanceof AgentEvent.ToolCallFinished f) {
            log("result", Map.of("task", task, "id", f.id(), "name", f.name(), "success", f.success(),
                    "status", f.status().name(),
                    "containsOriginal", f.output() != null && f.output().contains(originalLine)));
        } else if (e instanceof AgentEvent.ContextCompacted cc) {
            var row = new LinkedHashMap<String, Object>(JSON.convertValue(cc, Map.class));
            row.put("task", task);
            log("context", row);
        }
    }

    /** Same as the paired runs: unbounded frozen reads pass through the product's large-result handling. */
    static List<Message> prepare(List<Message> prefix, ToolRegistry registry) throws IOException {
        var out = new ArrayList<>(prefix);
        for (int i = 0; i + 1 < prefix.size(); i++) {
            var m = prefix.get(i);
            if (!"assistant".equals(m.role()) || m.toolCalls() == null || m.toolCalls().size() != 1) continue;
            var call = m.toolCalls().get(0);
            if (!"read_file".equals(call.function().name()) || JSON.readTree(call.function().arguments()).has("limit")) continue;
            var raw = registry.executeTools(List.of(new ToolRegistry.ToolInvocation(call.id(), "read_file",
                    call.function().arguments()))).get(0);
            if (!raw.successful() || !ToolResultBoundary.wrap(raw).equals(prefix.get(i + 1).content()))
                throw new IOException("Frozen read mismatch " + call.id());
            out.set(i + 1, Message.tool(call.id(), ToolResultBoundary.wrap(registry.offloadForContext(raw))));
        }
        return out;
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 5 || !List.of("A", "B", "C", "D").contains(args[0])
                || !List.of("dry", "live").contains(args[1])) throw new IllegalArgumentException();
        var client = new Chain(args);
        String arm = args[0];
        var f = HarnessFeatures.parse("subagent,lsp" + ("C".equals(arm) ? "" : "," + Pilot.OFF));
        var allowed = new AtomicReference<>("");
        var registry = ChainRegistry.create(Path.of("project").toRealPath(), allowed::get, f.contextTrim());
        registry.setContextOffloadEnabled(f.contextOffload());
        var spec = JSON.readTree(Path.of("chain.json").toFile());
        var c = new ConversationContext("react", "agent", new AutoCompactionManager(client), () -> 0);
        c.restoreHistory(JSON.treeToValue(spec.path("system"), Message.class), List.of(), "chain", 0L);
        int w = client.window;
        int trigger = w - Math.min(20_000, w / 4) - Math.min(13_000, w / 8);
        // D keeps one instance for the whole session so its replaced set survives across tasks.
        var sticky = new StickyOldestFirst(row -> {
            var data = new LinkedHashMap<String, Object>(row);
            data.put("task", client.task);
            client.log("sticky", data);
        });
        var loop = new AgentLoop(registry, c, () -> {
            var hooks = new ArrayList<>(DefaultTurnHooks.create(f, registry));
            if ("B".equals(arm)) hooks.add(new OldestFirst());
            if ("D".equals(arm)) hooks.add(sticky);
            return hooks;
        });
        for (JsonNode taskSpec : spec.path("tasks")) {
            client.startTask(taskSpec);
            if (client.stopped) {
                client.log("task_skipped", Map.of("task", client.task));
                continue;
            }
            allowed.set(client.target);
            var messages = List.of(JSON.treeToValue(taskSpec.path("messages"), Message[].class));
            for (var m : prepare(messages, registry)) c.append(m, "fixed-prefix");
            var result = loop.run(new AgentLoop.Turn(client,
                    TurnToolPolicy.fromUserInput(messages.get(messages.size() - 1).content()), null,
                    AgentLoop.Host.STREAMED, () -> trigger, client::event,
                    new RunLimits(TASK_REQUESTS, 6_000_000, Duration.ofMinutes(15))));
            client.log("task_done", Map.of("task", client.task, "status", result.status(),
                    "reason", String.valueOf(result.reason()), "requests", client.taskRequests,
                    "history", OldestFirst.estimate(c.messages(), List.of())));
        }
        client.log("done", Map.of("requests", client.attempts, "total", client.total, "points", client.points,
                "stopped", client.stopped));
    }
}
