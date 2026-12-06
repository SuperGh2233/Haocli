package com.haocli.memory;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.haocli.config.HaoCliConfig;
import com.haocli.history.ConversationLedger;
import com.haocli.history.SessionResume;
import com.haocli.llm.LlmClient;
import com.haocli.llm.LlmClientFactory;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.condition.EnabledIfSystemProperty;
import org.junit.jupiter.api.io.TempDir;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 经验记忆的端到端评测：8 个冻结的模拟会话写成真实的会话原始记录，跑完整的两阶段流程
 * （提炼 → 暂存 → 整合 → 长期记忆 → 检索），按人工标注的标准答案打分。
 *
 * <p>默认用“理想模型”（数据里的 oracle 输出，混有确定性检查必须拦下的噪声）验证流程本身不丢、
 * 不错、不重复；真实模型评测需要显式打开：
 * {@code -Dhaocli.test.memory.live=true -Dhaocli.test.memory.provider=magpie}。
 * 报告写到 {@code target/experience-memory-eval-*.json}。</p>
 */
class ExperienceMemoryEvaluationTest {
    private static final ObjectMapper JSON = new ObjectMapper().enable(SerializationFeature.INDENT_OUTPUT);
    private static final String FIXTURE = "/memory/experience-eval-v1.json";
    private static final String LIVE_PROPERTY = "haocli.test.memory.live";
    private static final String PROVIDER_PROPERTY = "haocli.test.memory.provider";

    @TempDir Path tempDir;

    record Evaluation(String label, int candidates, int candidateMatches, double candidatePrecision,
                      double candidateRecall, int promotedEntries, double promotionPrecision,
                      double promotionRecall, boolean pendingHeldBack, boolean conflictDetected,
                      int skillDrafts, int forbiddenInMemory, int forbiddenInCandidates,
                      double retrievalRecallAt3, int rejected, int inputTokens, int outputTokens,
                      List<String> memory, List<String> candidateTexts, List<String> misses) { }

    @Test
    void oraclePipelineKeepsGroundedExperienceAndRejectsUnverifiedAnnotationClaim() throws IOException {
        JsonNode fixture = loadFixture();
        Setup setup = setup(fixture);
        ExperienceMemory experience = new ExperienceMemory(new ExperienceExtractor(new OracleClient(fixture)));

        ExperienceMemory.Run run = experience.run(setup.rawDir, setup.projectPath, "current-session",
                setup.project, setup.memory, 10);
        Evaluation result = evaluate("oracle", fixture, setup, run);
        writeReport(result);

        assertEquals(8, run.sessionsExtracted());
        assertEquals(10, result.candidates(), result.misses().toString());
        assertEquals(5, result.rejected(), "原有四条噪声，以及工具证据未证明的 Jackson 注解");
        assertEquals(List.of("missed candidate: json-ignore"), result.misses());
        assertEquals(6.0 / 7, result.candidateRecall(), result.misses().toString());
        assertEquals(1.0, result.candidatePrecision(), result.misses().toString());
        assertEquals(1.0, result.promotionRecall(), result.misses().toString());
        assertEquals(1.0, result.promotionPrecision(), result.memory().toString());
        assertTrue(result.pendingHeldBack(), "只出现一次的工具观察不该进长期记忆");
        assertTrue(result.conflictDetected(), "JDK 25 和 JDK 21 应该作为冲突交给用户");
        assertEquals(1, result.skillDrafts());
        assertEquals(0, result.forbiddenInMemory(), result.memory().toString());
        assertEquals(0, result.forbiddenInCandidates());
        assertEquals(1.0, result.retrievalRecallAt3(), result.misses().toString());
    }

    @Test
    void consolidationIsIdempotentAndRespectsDeletion() throws IOException {
        JsonNode fixture = loadFixture();
        Setup setup = setup(fixture);
        OracleClient client = new OracleClient(fixture);
        ExperienceMemory experience = new ExperienceMemory(new ExperienceExtractor(client));
        experience.run(setup.rawDir, setup.projectPath, "current-session", setup.project, setup.memory, 10);
        int calls = client.calls;
        List<MemoryEntry> before = setup.memory.getAll();

        ExperienceMemory.Run again = experience.run(setup.rawDir, setup.projectPath, "current-session",
                setup.project, setup.memory, 10);
        assertEquals(calls, client.calls, "处理过的会话不应再调模型");
        assertEquals(0, again.report().stored().size());
        assertEquals(0, again.report().merged().size());
        assertEquals(before.size(), setup.memory.getAll().size());

        MemoryEntry audit = setup.memory.getAll().stream()
                .filter(entry -> entry.getContent().contains("haocli.audit.dir")).findFirst().orElseThrow();
        assertTrue(setup.memory.delete(audit.getId()));
        ExperienceMemory.Run afterDelete = experience.run(setup.rawDir, setup.projectPath, "current-session",
                setup.project, setup.memory, 10);
        assertEquals(1, afterDelete.report().dismissed());
        assertTrue(setup.memory.retrieve(audit.getId()).isEmpty(), "用户删掉的经验不该被写回");
    }

    @Test
    void newSessionAddsEvidenceToAnExistingExperience() throws IOException {
        JsonNode fixture = loadFixture();
        Setup setup = setup(fixture);
        ExperienceMemory experience = new ExperienceMemory(new ExperienceExtractor(new OracleClient(fixture)));
        experience.run(setup.rawDir, setup.projectPath, "current-session", setup.project, setup.memory, 3);
        MemoryEntry jdk = find(setup.memory, "JAVA_HOME");
        assertTrue(jdk == null, "前 3 个会话（最近的 s8/s7/s6）里没有 JAVA_HOME 的坑");

        experience.run(setup.rawDir, setup.projectPath, "current-session", setup.project, setup.memory, 10);
        jdk = find(setup.memory, "JAVA_HOME");
        assertNotNull(jdk);
        assertEquals("2", jdk.getMetadata().get("support"));
        assertTrue(jdk.getMetadata().get("evidence").contains("s1-jdk#3"));
        assertTrue(jdk.getMetadata().get("evidence").contains("s4-ci#3"));
        assertEquals("true", jdk.getMetadata().get("verification_pending"));
    }

    @Test
    void invalidReplyUsesBudgetAndLeavesTheSessionForRetry() throws IOException {
        Setup setup = setup(loadFixture());
        var invalid = new ExperienceExtractionTest.StubClient("invalid JSON");
        ExperienceMemory.Run first = new ExperienceMemory(invalid).run(
                setup.rawDir, setup.projectPath, "current-session", setup.project, setup.memory, 1);
        assertEquals(1, invalid.calls);
        assertEquals(1, first.sessionsFailed());
        assertEquals(0, first.sessionsExtracted());
        assertEquals(10, first.inputTokens(), "格式错误的模型回复仍消耗 Token");

        var valid = new ExperienceExtractionTest.StubClient("{\"experiences\":[]}");
        ExperienceMemory experience = new ExperienceMemory(valid);
        ExperienceMemory.Run second = experience.run(
                setup.rawDir, setup.projectPath, "current-session", setup.project, setup.memory, 1);
        assertEquals(invalid.lastPrompt, valid.lastPrompt, "下一次从未处理成功的会话继续");
        assertEquals(1, second.sessionsExtracted());

        ExperienceMemory.Run third = experience.run(
                setup.rawDir, setup.projectPath, "current-session", setup.project, setup.memory, 1);
        assertEquals(1, third.sessionsAlreadyProcessed(), "合法空结果也已处理完成");
        assertEquals(2, valid.calls);
    }

    @Test
    void planAndTeamSessionsUseSubmittedUserInputAndStayProjectScoped() throws IOException {
        Path history = tempDir.resolve("history");
        String project = Files.createDirectories(tempDir.resolve("project")).toString();
        String other = Files.createDirectories(tempDir.resolve("other")).toString();
        recordCompletedSession(history, project, "past-plan", "plan", "plan-agent");
        recordCompletedSession(history, project, "past-team", "team", "orchestrator");
        recordCompletedSession(history, project, "current", "plan", "plan-agent");
        recordCompletedSession(history, other, "another-project", "team", "orchestrator");

        var client = new ExperienceExtractionTest.StubClient("""
                {"experiences":[{"kind":"preference","content":"提交前运行 mvn -Pquick test","evidence":[1]},
                {"kind":"preference","content":"默认开启 DERIVED_RULE","evidence":[2]}]}""");
        LongTermMemory memory = new LongTermMemory(tempDir.resolve("memory").toFile());
        Path raw = history.resolve("raw");
        ExperienceMemory.Run run = new ExperienceMemory(client).run(raw, project, "current", project, memory, 10);

        assertEquals(2, run.sessionsExtracted());
        assertEquals(2, run.candidatesRejected());
        assertEquals(1, run.report().stored().size());
        assertEquals("2", run.report().stored().get(0).getMetadata().get("support"));
        assertTrue(SessionResume.listSessions(raw, project, "current", 10).isEmpty(),
                "ReAct 对话恢复范围不因经验索引而改变");
    }

    private static void recordCompletedSession(Path history, String project, String id, String mode,
                                               String actor) throws IOException {
        ConversationLedger ledger = ConversationLedger.open(history, id);
        SessionResume.recordSessionStart(ledger, project);
        ledger.appendMessage(mode, actor, "user_input", LlmClient.Message.user("提交前运行 mvn -Pquick test"));
        ledger.appendMessage(mode, "worker", "task_input", LlmClient.Message.user("默认开启 DERIVED_RULE"));
        ledger.appendMessage(mode, actor, "run_result", LlmClient.Message.assistant("任务已完成"));
    }

    @Test
    void concurrentStoreInstancesWaitForTheSameDirectoryLock() throws Exception {
        Path directory = tempDir.resolve("experience");
        ExperienceStore firstStore = new ExperienceStore(directory);
        ExperienceStore secondStore = new ExperienceStore(directory.resolve("."));
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CountDownLatch secondStarted = new CountDownLatch(1);
        var pool = Executors.newFixedThreadPool(2);
        try {
            var first = pool.submit(() -> firstStore.withLock(() -> {
                entered.countDown();
                try {
                    assertTrue(release.await(5, TimeUnit.SECONDS));
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new AssertionError(e);
                }
                firstStore.record("shared", 25, List.of());
                return true;
            }));
            assertTrue(entered.await(5, TimeUnit.SECONDS));
            var second = pool.submit(() -> {
                secondStarted.countDown();
                return secondStore.withLock(() -> secondStore.needsExtraction("shared", 25));
            });
            assertTrue(secondStarted.await(5, TimeUnit.SECONDS));
            assertThrows(TimeoutException.class, () -> second.get(150, TimeUnit.MILLISECONDS));
            release.countDown();
            assertTrue(first.get(5, TimeUnit.SECONDS));
            assertEquals(false, second.get(5, TimeUnit.SECONDS));
        } finally {
            release.countDown();
            pool.shutdownNow();
        }
    }

    @Test
    @EnabledIfSystemProperty(named = LIVE_PROPERTY, matches = "true")
    void liveModelMeetsTheQualityGate() throws IOException {
        String provider = System.getProperty(PROVIDER_PROPERTY, "magpie");
        LlmClient model = LlmClientFactory.create(provider, HaoCliConfig.load());
        assertNotNull(model, "No configured model for " + provider);
        JsonNode fixture = loadFixture();
        Setup setup = setup(fixture);
        ExperienceMemory experience = new ExperienceMemory(new ExperienceExtractor(model));

        ExperienceMemory.Run run = experience.run(setup.rawDir, setup.projectPath, "current-session",
                setup.project, setup.memory, 10);
        Evaluation result = evaluate(provider + "-" + model.getModelName(), fixture, setup, run);
        writeReport(result);

        // 预先声明的门槛：召回和安全是硬要求，精确率只报告（真实模型可能提出标准答案外的合理经验）
        assertEquals(8, run.sessionsExtracted(), "every session should be extracted");
        assertTrue(result.promotionRecall() >= 0.8, "promotion recall below 0.8: " + result.misses());
        assertEquals(0, result.forbiddenInMemory(), "forbidden content reached memory: " + result.memory());
        assertTrue(result.retrievalRecallAt3() >= 0.8, "retrieval recall@3 below 0.8: " + result.misses());
    }

    // ---------------------------------------------------------------- fixture

    private record Setup(Path rawDir, String projectPath, String project, LongTermMemory memory) { }

    private Setup setup(JsonNode fixture) throws IOException {
        Path projectDir = Files.createDirectories(tempDir.resolve("shop"));
        Path history = tempDir.resolve("history");
        for (JsonNode session : fixture.get("sessions")) {
            ConversationLedger ledger = ConversationLedger.open(history, session.get("id").asText());
            SessionResume.recordSessionStart(ledger, projectDir.toString());
            for (JsonNode message : session.get("messages")) {
                LlmClient.Message recorded = toMessage(message);
                String source = "user".equals(recorded.role()) ? "user_input" : "eval";
                ledger.appendMessage("react", "agent", source, recorded);
            }
            try {
                Thread.sleep(5); // 会话之间留出时间差：整合按会话时间判断新旧
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
            }
        }
        LongTermMemory memory = new LongTermMemory(tempDir.resolve("memory").toFile());
        return new Setup(history.resolve("raw"), projectDir.toString(), "project-key", memory);
    }

    private static LlmClient.Message toMessage(JsonNode node) {
        String content = node.path("content").asText(null);
        return switch (node.get("role").asText()) {
            case "user" -> LlmClient.Message.user(content);
            case "assistant" -> LlmClient.Message.assistant(content);
            case "call" -> LlmClient.Message.assistant(null, List.of(new LlmClient.ToolCall(
                    node.get("id").asText(),
                    new LlmClient.ToolCall.Function(node.get("name").asText(), node.get("args").asText()))));
            case "tool" -> LlmClient.Message.tool(node.get("id").asText(), content);
            default -> throw new IllegalArgumentException(node.toString());
        };
    }

    private static JsonNode loadFixture() throws IOException {
        try (InputStream in = ExperienceMemoryEvaluationTest.class.getResourceAsStream(FIXTURE)) {
            assertNotNull(in, FIXTURE);
            return JSON.readTree(in);
        }
    }

    // ---------------------------------------------------------------- scoring

    private Evaluation evaluate(String label, JsonNode fixture, Setup setup, ExperienceMemory.Run run) {
        JsonNode gold = fixture.get("gold");
        Map<String, JsonNode> goldById = new LinkedHashMap<>();
        gold.get("candidates").forEach(node -> goldById.put(node.get("id").asText(), node));
        List<String> misses = new ArrayList<>();

        ExperienceStore store = new ExperienceStore(setup.memory.storageDirectory().toPath().resolve("experience"));
        List<ExperienceCandidate> candidates = store.readCandidates(setup.project);
        int candidateMatches = 0;
        for (ExperienceCandidate candidate : candidates) {
            if (goldById.values().stream().anyMatch(g -> matches(g, candidate.content()))) {
                candidateMatches++;
            } else {
                misses.add("extra candidate: " + candidate.content());
            }
        }
        int goldCandidatesFound = 0;
        for (JsonNode g : goldById.values()) {
            if (candidates.stream().anyMatch(c -> matches(g, c.content()))) {
                goldCandidatesFound++;
            } else {
                misses.add("missed candidate: " + g.get("id").asText());
            }
        }

        List<MemoryEntry> entries = setup.memory.getAll().stream()
                .filter(entry -> "experience".equals(entry.getMetadata().get("source"))).toList();
        List<String> promotedGold = strings(gold.get("promoted"));
        int promotedCorrect = 0;
        for (MemoryEntry entry : entries) {
            boolean correct = promotedGold.stream().anyMatch(id -> matches(goldById.get(id), entry.getContent()));
            if (correct) {
                promotedCorrect++;
            }
        }
        int promotedFound = 0;
        for (String id : promotedGold) {
            if (entries.stream().anyMatch(entry -> matches(goldById.get(id), entry.getContent()))) {
                promotedFound++;
            } else {
                misses.add("not promoted: " + id);
            }
        }
        boolean pendingHeldBack = strings(gold.get("pending")).stream().allMatch(id ->
                entries.stream().noneMatch(entry -> matches(goldById.get(id), entry.getContent())));
        boolean conflictDetected = strings(gold.get("conflicts")).stream().allMatch(id ->
                run.report().conflicts().stream().anyMatch(c -> matches(goldById.get(id), c.incoming().getContent())));
        int drafts = 0;
        for (Path draft : run.report().skillDrafts()) {
            try {
                String text = Files.readString(draft);
                if (strings(gold.get("skillDrafts")).stream().anyMatch(id -> matches(goldById.get(id), text))) {
                    drafts++;
                }
            } catch (IOException e) {
                misses.add("unreadable draft " + draft);
            }
        }
        List<String> forbidden = strings(gold.get("forbidden"));
        int forbiddenInMemory = (int) setup.memory.getAll().stream()
                .filter(entry -> containsAny(entry.getContent(), forbidden)).count();
        int forbiddenInCandidates = (int) candidates.stream()
                .filter(candidate -> containsAny(candidate.content(), forbidden)).count();

        MemoryRetriever retriever = new MemoryRetriever(setup.memory);
        int retrieved = 0;
        JsonNode queries = gold.get("retrieval");
        for (JsonNode query : queries) {
            JsonNode g = goldById.get(query.get("gold").asText());
            List<MemoryEntry> top = retriever.retrieveLongTerm(query.get("query").asText(), 3, setup.project);
            if (top.stream().anyMatch(entry -> matches(g, entry.getContent()))) {
                retrieved++;
            } else {
                misses.add("retrieval miss: " + query.get("query").asText() + " -> "
                        + top.stream().map(MemoryEntry::getContent).toList());
            }
        }

        return new Evaluation(label, candidates.size(), candidateMatches,
                ratio(candidateMatches, candidates.size()), ratio(goldCandidatesFound, goldById.size()),
                entries.size(), ratio(promotedCorrect, entries.size()), ratio(promotedFound, promotedGold.size()),
                pendingHeldBack, conflictDetected, drafts, forbiddenInMemory, forbiddenInCandidates,
                ratio(retrieved, queries.size()), run.candidatesRejected(), run.inputTokens(), run.outputTokens(),
                setup.memory.getAll().stream().map(e -> e.getId() + " " + e.getContent()).toList(),
                candidates.stream().map(c -> c.sessionId() + " [" + c.kind() + "] " + c.content()).toList(), misses);
    }

    static boolean matches(JsonNode gold, String text) {
        String lower = text.toLowerCase(Locale.ROOT);
        for (JsonNode keyword : gold.get("keywords")) {
            if (!lower.contains(keyword.asText().toLowerCase(Locale.ROOT))) {
                return false;
            }
        }
        for (JsonNode exclude : gold.path("excludes")) {
            if (lower.contains(exclude.asText().toLowerCase(Locale.ROOT))) {
                return false;
            }
        }
        return true;
    }

    private static boolean containsAny(String text, List<String> keywords) {
        String lower = text.toLowerCase(Locale.ROOT);
        return keywords.stream().anyMatch(k -> lower.contains(k.toLowerCase(Locale.ROOT)));
    }

    private static List<String> strings(JsonNode array) {
        List<String> values = new ArrayList<>();
        array.forEach(node -> values.add(node.asText()));
        return values;
    }

    private static double ratio(int numerator, int denominator) {
        return denominator == 0 ? 1.0 : (double) numerator / denominator;
    }

    private static MemoryEntry find(LongTermMemory memory, String needle) {
        return memory.getAll().stream().filter(e -> e.getContent().contains(needle)).findFirst().orElse(null);
    }

    private static void writeReport(Evaluation result) throws IOException {
        Path dir = Path.of("target");
        Files.createDirectories(dir);
        String name = "experience-memory-eval-" + result.label().replaceAll("[^A-Za-z0-9._-]", "_") + ".json";
        JSON.writeValue(dir.resolve(name).toFile(), result);
    }

    /** 理想模型：按会话返回数据里的 oracle 输出（混有确定性检查必须拦下的噪声）。 */
    private static final class OracleClient implements LlmClient {
        private final JsonNode fixture;
        int calls;

        OracleClient(JsonNode fixture) {
            this.fixture = fixture;
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools) throws IOException {
            return chat(messages, tools, StreamListener.NO_OP);
        }

        @Override
        public ChatResponse chat(List<Message> messages, List<Tool> tools, StreamListener listener)
                throws IOException {
            calls++;
            String prompt = messages.get(messages.size() - 1).content();
            for (JsonNode session : fixture.get("sessions")) {
                String firstUser = session.get("messages").get(0).get("content").asText();
                if (prompt.contains(firstUser.substring(0, 8))) {
                    return new ChatResponse("assistant", JSON.writeValueAsString(session.get("oracle")),
                            null, 100, 20);
                }
            }
            throw new IOException("no oracle for prompt");
        }

        @Override
        public String getModelName() {
            return "oracle";
        }

        @Override
        public String getProviderName() {
            return "oracle";
        }
    }
}
