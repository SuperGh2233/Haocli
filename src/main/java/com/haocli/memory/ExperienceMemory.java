package com.haocli.memory;

import com.haocli.history.ConversationLedger;
import com.haocli.history.SessionResume;
import com.haocli.llm.LlmClient;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Locale;

/**
 * 经验记忆：把过去的会话沉淀成长期记忆，两个阶段。
 *
 * <ol>
 *   <li>提炼（{@link ExperienceExtractor}）：每个已结束、还没处理过的会话调一次模型，产出带证据的候选，
 *       落在暂存区（{@link ExperienceStore}）</li>
 *   <li>整合（{@link ExperienceConsolidator}）：不调模型，跨会话聚类、筛选、去重、冲突检查后写入
 *       {@link LongTermMemory}；之后的检索注入和 /memory 管理都和用户保存的事实走同一套</li>
 * </ol>
 *
 * <p>和 {@link AutoFactExtractor} 的分工：那边只从用户这一轮原话里抽偏好，实时、便宜；这里看完整会话
 * （工具结果、失败和修复），离线、按需运行。当前会话不处理（还没结束）。</p>
 */
public final class ExperienceMemory {
    private static final Logger log = LoggerFactory.getLogger(ExperienceMemory.class);
    public static final int DEFAULT_MAX_NEW_SESSIONS = 10;
    private static final int MAX_LISTED_SESSIONS = 200;

    public record Run(int sessionsSeen, int sessionsExtracted, int sessionsAlreadyProcessed,
                      int sessionsFailed, boolean extractionAvailable,
                      int candidatesAdded, int candidatesRejected,
                      int inputTokens, int outputTokens, int cachedInputTokens,
                      ExperienceConsolidator.Report report) {

        public String describe() {
            StringBuilder out = new StringBuilder("🧠 经验整合完成\n");
            out.append(String.format(Locale.ROOT, "   会话：本次提炼 %d 个，之前已处理 %d 个，失败 %d 个（检查了 %d 个历史会话）%n",
                    sessionsExtracted, sessionsAlreadyProcessed, sessionsFailed, sessionsSeen));
            if (!extractionAvailable) {
                out.append("   ⚠️ 没有可用的模型，本次只整合了已有候选\n");
            }
            out.append(String.format(Locale.ROOT, "   候选：新增 %d 条，校验没通过 %d 条；暂存区共 %d 条，归为 %d 类经验%n",
                    candidatesAdded, candidatesRejected, report.candidates(), report.clusters()));
            out.append(String.format(Locale.ROOT,
                    "   长期记忆：新增 %d 条，补充证据 %d 条，没变化 %d 条，等更多会话印证 %d 类，你删过的 %d 条不再写回%n",
                    report.stored().size(), report.merged().size(), report.unchanged(), report.pending(),
                    report.dismissed()));
            for (MemoryEntry entry : report.stored()) {
                out.append("     + ").append(entry.getId()).append(" [").append(entry.getMetadata().get("kind"))
                        .append("，").append(entry.getMetadata().get("support")).append(" 个会话] ")
                        .append(entry.getContent()).append('\n');
                out.append("       证据（会话#行号） ").append(entry.getMetadata().get("evidence")).append('\n');
            }
            for (MemoryEntry entry : report.merged()) {
                out.append("     补充证据 ").append(entry.getId()).append(' ')
                        .append(entry.getMetadata().get("evidence")).append('\n');
            }
            if (!report.conflicts().isEmpty()) {
                out.append("   冲突（没有写入，需要你决定）：\n");
                for (ExperienceConsolidator.Conflict conflict : report.conflicts()) {
                    out.append("     整合得到：").append(conflict.incoming().getContent()).append('\n');
                    for (MemoryEntry existing : conflict.existing()) {
                        out.append("     已有记忆：").append(existing.getId()).append(' ').append(existing.getContent())
                                .append('\n');
                    }
                    out.append("     → 整合得到的对：/memory replace <已有 id> <内容>；已有的对：不用处理\n");
                }
            }
            for (Path draft : report.skillDrafts()) {
                out.append("   Skill 草稿（没有启用，核对后移到 .haocli/skills/）：").append(draft).append('\n');
            }
            if (inputTokens + outputTokens > 0) {
                out.append(String.format(Locale.ROOT, "   提炼消耗：输入 %,d（缓存 %,d）/ 输出 %,d Token%n",
                        inputTokens, cachedInputTokens, outputTokens));
            }
            out.append("   自动整合的记忆标为“待核实”，/memory verify <id> 确认，/memory delete <id> 删除");
            return out.toString();
        }
    }

    private final ExperienceExtractor extractor;

    public ExperienceMemory(LlmClient llmClient) {
        this.extractor = new ExperienceExtractor(llmClient);
    }

    ExperienceMemory(ExperienceExtractor extractor) {
        this.extractor = extractor;
    }

    public void setLlmClient(LlmClient llmClient) {
        extractor.setLlmClient(llmClient);
    }

    /** 提炼时给模型看的已有表述：当前项目可见的长期记忆和暂存候选，最近的在前，去掉重复。 */
    static List<String> knownStatements(LongTermMemory memory, ExperienceStore store, String project) {
        java.util.LinkedHashSet<String> statements = new java.util.LinkedHashSet<>();
        memory.getAll(project).stream()
                .filter(entry -> entry.getType() == MemoryEntry.MemoryType.FACT)
                .sorted(java.util.Comparator.comparing(MemoryEntry::getTimestamp).reversed())
                .forEach(entry -> statements.add(entry.getContent()));
        List<ExperienceCandidate> candidates = new java.util.ArrayList<>(store.readCandidates(project));
        candidates.sort(java.util.Comparator.comparingLong(ExperienceCandidate::observedAt).reversed());
        candidates.forEach(candidate -> statements.add(candidate.content()));
        return new java.util.ArrayList<>(statements);
    }

    /** 会话原始记录所在目录；和 /resume 用的是同一个。 */
    public static Path sessionDirectory(ConversationLedger ledger) {
        if (ledger != null && ledger.isEnabled() && ledger.file() != null) {
            return ledger.file().getParent();
        }
        return Path.of(System.getProperty("user.home"), ".haocli", "history", "raw");
    }

    /**
     * @param sessionDirectory 会话原始记录目录
     * @param projectPath      只处理这个项目的会话
     * @param currentSessionId 正在进行的会话，不处理
     * @param project          长期记忆的项目作用域
     * @param maxNewSessions   本次最多提炼几个新会话（每个一次模型调用）
     */
    public Run run(Path sessionDirectory, String projectPath, String currentSessionId, String project,
                   LongTermMemory memory, int maxNewSessions) {
        ExperienceStore store = new ExperienceStore(memory.storageDirectory().toPath().resolve("experience"));
        return store.withLock(() -> {
            List<SessionResume.SessionSummary> sessions;
            try {
                sessions = SessionResume.listExperienceSessions(sessionDirectory, projectPath, currentSessionId,
                        MAX_LISTED_SESSIONS);
            } catch (IOException e) {
                throw new UncheckedIOException("读取历史会话失败", e);
            }
            int attempts = 0;
            int extracted = 0;
            int already = 0;
            int failed = 0;
            int added = 0;
            int rejected = 0;
            int input = 0;
            int output = 0;
            int cached = 0;
            boolean available = extractor.available();
            List<String> known = knownStatements(memory, store, project);
            for (SessionResume.SessionSummary session : sessions) {
                if (Thread.currentThread().isInterrupted()) {
                    break;
                }
                long size;
                try {
                    size = Files.size(session.file());
                } catch (IOException e) {
                    failed++;
                    continue;
                }
                if (!store.needsExtraction(session.sessionId(), size)) {
                    already++;
                    continue;
                }
                if (!available || attempts >= maxNewSessions) {
                    continue;
                }
                attempts++;
                try {
                    SessionTranscript transcript = SessionTranscript.fromLedger(session.file());
                    ExperienceExtractor.Result result = extractor.extract(transcript, project,
                            session.lastActiveMillis(), known);
                    input += result.inputTokens();
                    output += result.outputTokens();
                    cached += result.cachedInputTokens();
                    if (!result.valid() || Files.size(session.file()) != size) {
                        failed++;
                        continue;
                    }
                    if (Thread.currentThread().isInterrupted()) {
                        break;
                    }
                    store.record(session.sessionId(), size, result.candidates());
                    result.candidates().forEach(candidate -> {
                        if (!known.contains(candidate.content())) {
                            known.add(0, candidate.content());
                        }
                    });
                    if (result.called()) {
                        extracted++;
                    }
                    added += result.candidates().size();
                    rejected += result.rejected();
                } catch (IOException | RuntimeException e) {
                    // 不记为已处理，下次再试
                    log.debug("经验提炼未完成: session={}, error={}", session.sessionId(), e.getClass().getSimpleName());
                    failed++;
                }
            }
            ExperienceConsolidator.Report report = Thread.currentThread().isInterrupted()
                    ? ExperienceConsolidator.Report.empty()
                    : ExperienceConsolidator.consolidate(store.readCandidates(project), project, memory, store);
            return new Run(sessions.size(), extracted, already, failed, available, added, rejected,
                    input, output, cached, report);
        });
    }
}
