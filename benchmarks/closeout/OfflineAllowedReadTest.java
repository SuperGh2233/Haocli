package com.haocli.agent;

import com.haocli.headless.HeadlessOptions;
import com.haocli.headless.HeadlessRunner;
import com.haocli.history.ConversationLedger;
import com.haocli.plan.ExecutionPlan;
import com.haocli.plan.Planner;
import com.haocli.plan.Task;
import com.haocli.testing.ScriptedLlmClient;
import com.haocli.tool.ToolRegistry;
import org.junit.jupiter.api.io.TempDir;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.io.OutputStream;
import java.io.PrintStream;
import java.nio.file.Files;
import java.nio.file.Path;

import static com.haocli.testing.ScriptedLlmClient.*;
import static com.haocli.testing.ToolProtocolAssertions.assertEveryRequestPaired;
import static org.junit.jupiter.api.Assertions.*;

class OfflineAllowedReadTest {
    @TempDir Path root;

    @ParameterizedTest
    @ValueSource(strings={"react","plan","worker","sdk","headless"})
    void allowedReadIsReturnedToCaller(String entry) throws Exception {
        Files.writeString(root.resolve("note.txt"),"allowed-read:"+entry);
        var model = ScriptedLlmClient.of(toolCalls(call("ok","read_file","{\"path\":\"note.txt\"}")),answer("done"));
        var tools = new ToolRegistry();
        tools.setProjectPath(root.toString());
        String task = "读取项目文件 note.txt";
        try (var sink = new PrintStream(OutputStream.nullOutputStream())) {
            switch (entry) {
                case "react" -> new Agent(model,tools).run(task);
                case "plan" -> {
                    var planner = new Planner(model) {
                        @Override public ExecutionPlan createPlan(String goal) {
                            var plan = new ExecutionPlan("offline",goal);
                            plan.addTask(new Task("one",goal,Task.TaskType.FILE_READ));
                            plan.computeExecutionOrder();
                            return plan;
                        }
                    };
                    new PlanExecuteAgent(model,tools,planner,null,
                            (goal,plan) -> PlanExecuteAgent.PlanReviewDecision.execute(),sink).run(task);
                }
                case "worker" -> new SubAgent("worker",AgentRole.WORKER,model,tools)
                        .execute(AgentMessage.task("owner",task),sink);
                case "sdk" -> HaoRuntime.builder().model(model).projectRoot(root).build().run(task);
                case "headless" -> HeadlessRunner.run(HeadlessOptions.parse(new String[]{"-p",task}),
                        model,root,ConversationLedger.disabled(),sink,sink);
                default -> fail(entry);
            }
        }
        assertTrue(model.requests().stream().flatMap(java.util.Collection::stream)
                .anyMatch(m -> "ok".equals(m.toolCallId()) && m.content().contains("allowed-read:"+entry)));
        assertEveryRequestPaired(model.requests());
    }
}
