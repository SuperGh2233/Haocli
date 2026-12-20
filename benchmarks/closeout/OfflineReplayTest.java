package com.haocli.agent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.haocli.context.ContextProfile;
import com.haocli.headless.HarnessMetrics;
import com.haocli.llm.LlmClient.Message;
import com.haocli.llm.LlmClient.Tool;
import com.haocli.testing.ScriptedLlmClient;
import com.haocli.tool.ToolRegistry;
import com.haocli.tool.ToolRegistry.ToolExecutionResult;
import com.haocli.tool.ToolRegistry.ToolInvocation;
import com.haocli.tool.ToolResultBoundary;
import com.haocli.tool.ToolResultOffloader;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;

import static com.haocli.agent.OfflineBoundaryTest.State;
import static com.haocli.agent.OldestFirst.estimate;
import static com.haocli.testing.ScriptedLlmClient.answer;
import static com.haocli.testing.ScriptedLlmClient.call;
import static com.haocli.testing.ToolProtocolAssertions.assertToolCallsPaired;
import static org.junit.jupiter.api.Assertions.*;

/** Compare the next request only, using exactly the same source events for every arm. */
class OfflineReplayTest {
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String OFF = "context.offload,context.snip,context.micro_compact,context.collapse,context.summary";
    private static final List<String> ARMS = List.of("A","B","C","-offload","-snip","-micro_compact","-collapse","-summary");
    private static final String LAST = "继续完成修复，并验证结果。";
    @TempDir Path scratch;

    record Trace(String instruction, List<ToolExecutionResult> results) { }

    private static List<Message> history(Trace trace, ToolRegistry registry) {
        List<Message> messages = new ArrayList<>();
        messages.add(Message.system("在指定 Java 项目中工作。只修改允许的文件，不能修改验收测试。"));
        messages.add(Message.user(trace.instruction()));
        for (var raw : trace.results()) {
            var r = registry == null ? raw : registry.offloadForContext(raw);
            messages.add(Message.assistant("",List.of(call(r.id(),r.name(),r.argumentsJson()))));
            messages.add(Message.tool(r.id(),ToolResultBoundary.wrap(r)));
        }
        messages.add(Message.assistant("已查看相关源码和测试诊断。"));
        messages.add(Message.user(LAST));
        return messages;
    }

    // Read the broken sources once. Use actual output and line ranges, no artificial padding.
    private static Trace capture(JsonNode spec, Path project, ToolRegistry registry, List<Tool> defs)
            throws IOException {
        var invocations = new ArrayList<ToolInvocation>();
        int low = spec.path("low").asInt();
        int high = spec.path("high").asInt();
        boolean full = spec.path("largeRead").asBoolean();
        for (var path : spec.path("paths")) {
            String file = path.asText();
            int lines = Files.readAllLines(project.resolve(file)).size();
            if (full && Files.size(project.resolve(file)) > 36000 && Files.size(project.resolve(file)) < 49000) {
                invocations.add(new ToolInvocation("read"+invocations.size(),"read_file",
                        JSON.createObjectNode().put("path",file).toString()));
                full = false;
                continue;
            }
            for (int i=1;i<=lines;i+=60) {
                invocations.add(new ToolInvocation("read"+invocations.size(),"read_file",
                        JSON.createObjectNode().put("path",file).put("offset",i).put("limit",60).toString()));
            }
        }
        var readings = new ArrayList<ToolExecutionResult>();
        var trace = new Trace(spec.path("instruction").asText(),readings);
        for (var raw : registry.executeTools(invocations)) {
            assertTrue(raw.successful(),raw.id());
            readings.add(raw);
            int size = estimate(history(trace,null),defs);
            if (size > high) readings.remove(readings.size()-1);
            else if (size >= low) return trace;
        }
        fail(spec.path("id")+" insufficient history "+estimate(history(trace,null),defs));
        throw new IllegalStateException();
    }

    private static boolean retained(List<Message> messages, String s) {
        return messages.stream().anyMatch(m -> m.content()!=null && m.content().contains(s));
    }

    private record Row(String id, int window, String arm, int before, int sent, int threshold, boolean over,
                       int offloads, int snips, int idle, int projections, int summaries, int summaryRequests,
                       int truncated, boolean firstRule, boolean secondRule, boolean latestInput, boolean defectLine) {}

    // The marker is for external scoring only. Check it inside the original read, never other files.
    private static boolean defectVisible(JsonNode spec, List<Message> messages) {
        int line = spec.path("evidenceLine").asInt();
        String id = "read" + ((line-1)/60);
        String literal = String.format("%5d | %s",line,spec.path("evidenceText").asText());
        return messages.stream().anyMatch(m -> id.equals(m.toolCallId())
                && m.content().lines().anyMatch(literal::equals));
    }

    private Row replay(JsonNode spec, Trace trace, int window, String arm, List<Tool> defs) {
        var config = HarnessFeatures.parse(arm.startsWith("-") ? "context."+arm.substring(1)
                : arm.equals("C") ? "none" : OFF);
        assertTrue(config.runawayReminder());
        var registry = new ToolRegistry();
        registry.setProjectPath(scratch.toString());
        registry.setContextOffloadEnabled(config.contextOffload());
        // Deliberately generic. A canned summary cannot measure comprehension of earlier rules.
        var fake = ScriptedLlmClient.of(answer("## 当前目标与成功条件\n修复\n## 用户要求与已确认决定\n查看要求\n"
                +"## 已完成工作及证据\n检查过代码\n## 未解决问题与下一步\n验证"));
        var c = OfflineBoundaryTest.start(fake);
        var prepared = history(trace,registry);
        c.restoreHistory(prepared.get(0),prepared,"fixed-prefix",0L);
        var before = List.copyOf(c.messages());
        int threshold = ContextProfile.custom(window).compressionTriggerTokens();
        var ctx = new State(c,threshold,new ArrayList<>());
        TurnHook strategy = arm.equals("B") ? new OldestFirst() : new ContextCompactionHook(config.compactionLayers(),registry);
        var projected = strategy.prepareRequest(new TurnHook.Request(c.messages(),defs,true),ctx);
        var out = projected.messages();
        assertToolCallsPaired(out);
        var stats = new HarnessMetrics.Collector();
        ctx.events().forEach(stats::onEvent);
        var events = stats.contextStats();
        int offloads = 0;
        for (int i=0;i<trace.results().size();i++) {
            if (before.get(3+i*2).content().contains(ToolResultOffloader.OFFLOAD_MARKER+"\ntool:")) offloads++;
        }
        int sent = estimate(out,projected.tools());
        int original = estimate(history(trace,null),defs);
        int truncated = (int)out.stream().filter(m -> "tool".equals(m.role())
                && m.content().contains("[旧结果已省略，可按原参数重读]")).count();
        if (events.summaries()==0) assertEquals(before,c.messages());
        if (arm.equals("A")) assertEquals(original,sent);
        if (!config.contextSummary()) assertTrue(fake.requests().isEmpty());
        if (!config.contextClearing()) assertEquals(0,events.clearingRuns());
        if (!config.contextOffload()) assertEquals(0,offloads);
        assertEquals(fake.requests().size(),events.summaries(),"unexpected summary failure");
        assertTrue(retained(out,LAST));
        if (window==32000 && spec.path("id").asText().equals("P2")) {
            if (arm.equals("B")) assertTrue(truncated>0);
            if (arm.equals("C")) assertTrue(events.clearingRuns()+events.summaries()>0);
        }
        return new Row(spec.path("id").asText(),window,arm,original,sent,threshold,sent>=threshold,
                offloads,events.trimRuns(),events.foldRuns(),events.clearingRuns(),events.summaries(),
                fake.requests().size(),truncated,retained(out,spec.path("rules").get(0).asText()),
                retained(out,spec.path("rules").get(1).asText()),retained(out,LAST),
                defectVisible(spec,out));
    }

    @Test void frozenHistoryMatrix() throws IOException {
        Path root = Path.of(System.getProperty("closeout.dir"));
        var rows = new ArrayList<Row>();
        var orderProbe = new ArrayList<Row>();
        for (JsonNode spec : JSON.readTree(root.resolve("inputs.json").toFile())) {
            var dest = root.resolve(spec.path("id").asText());
            Path project = dest.resolve("project");
            var registry = new ToolRegistry();
            registry.setProjectPath(project.toString());
            var defs = registry.getToolDefinitions().stream().filter(t ->
                    Set.of("read_file","grep_code","glob_files","edit_file","list_dir").contains(t.name())).toList();
            assertEquals(5,defs.size());
            Trace trace = capture(spec,project,registry,defs);
            var prefix = history(trace,null);
            assertTrue(defectVisible(spec,prefix),spec.path("id").asText());
            JSON.writeValue(dest.resolve("prefix.json").toFile(),prefix);
            for (int window : List.of(32000,64000,128000)) {
                for (String arm : ARMS) rows.add(replay(spec,trace,window,arm,defs));
            }
            // Post-hoc sensitivity only. Preserve IDs, calls, text and byte counts. Never change prefix.json.
            if (!spec.path("id").asText().startsWith("P")) {
                String target = spec.path("paths").get(0).asText();
                var ordered = new ArrayList<ToolExecutionResult>();
                var last = new ArrayList<ToolExecutionResult>();
                for (var r : trace.results()) {
                    boolean isTarget = target.equals(JSON.readTree(r.argumentsJson()).path("path").asText());
                    (isTarget ? last : ordered).add(r);
                }
                assertFalse(last.isEmpty());
                assertFalse(ordered.isEmpty());
                ordered.addAll(last);
                var alternate = new Trace(trace.instruction(),ordered);
                assertEquals(estimate(prefix,defs),estimate(history(alternate,null),defs));
                for (String arm : List.of("A","B","C")) orderProbe.add(replay(spec,alternate,32000,arm,defs));
            }
        }
        assertEquals(14*3*8,rows.size());
        JSON.writeValue(root.resolve("matrix.json").toFile(),rows);
        assertEquals(36,orderProbe.size());
        JSON.writeValue(root.resolve("target-last.json").toFile(),orderProbe);
    }
}
