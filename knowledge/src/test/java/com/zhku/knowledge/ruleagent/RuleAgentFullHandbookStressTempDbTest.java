package com.zhku.knowledge.ruleagent;

import com.zhku.knowledge.testing.TestLayers;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.zhku.agent.agent.runtime.AgentRunState;
import com.zhku.knowledge.ZhkuDatabaseTestConfig;
import com.zhku.knowledge.ZhkuFlywayTestSupport;
import com.zhku.knowledge.retrieval.RetrieverUnavailableException;
import com.zhku.knowledge.retrieval.structured.DashScopeEmbeddingConfig;
import com.zhku.knowledge.retrieval.structured.DashScopeHttpEmbeddingClient;
import com.zhku.knowledge.retrieval.structured.DashScopeHttpRulePassageReranker;
import com.zhku.knowledge.retrieval.structured.DashScopeRerankConfig;
import com.zhku.knowledge.retrieval.structured.DashScopeRerankConfig.Protocol;
import com.zhku.knowledge.retrieval.structured.JdbcStructuredRuleIngestor;
import com.zhku.knowledge.retrieval.structured.JdbcStructuredRuleIngestor.IngestResult;
import com.zhku.knowledge.retrieval.structured.JdbcStructuredRuleIngestor.VersionMode;
import com.zhku.knowledge.retrieval.structured.PgHybridRuleRetriever;
import com.zhku.knowledge.retrieval.structured.RuleHandbookChunkerCli;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalRequest;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.RulePassage;
import com.zhku.knowledge.retrieval.structured.StructuredRuleChunker;
import com.zhku.knowledge.retrieval.structured.StructuredRuleChunker.Metadata;
import com.zhku.knowledge.retrieval.structured.StructuredRuleDocument;
import com.zhku.knowledge.retrieval.structured.StructuredRuleDocument.ChunkRole;
import com.zhku.knowledge.retrieval.structured.StructuredRuleDocument.EffectiveStatus;
import com.zhku.knowledge.retrieval.structured.StructuredRuleDocument.StructuredRuleChunk;
import com.zhku.knowledge.ruleagent.RuleAgentContract.CreateTask;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Coverage;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Evidence;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Message;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Owner;
import com.zhku.knowledge.ruleagent.RuleAgentContract.TaskSnapshot;
import com.zhku.knowledge.ruleagent.RuleAgentContract.TaskStatus;
import com.zhku.knowledge.ruleagent.RuleAgentTaskStateRepository.AuditEvent;
import com.zhku.knowledge.ruleagent.RuleAgentTaskStateRepository.ReliabilityConfig;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import static org.assertj.core.api.Assertions.*;

/**
 * PR 4 整本 2025 版学生手册（339 页 / 1,281 切片）全量向量入库与真实高密度相似条款噪声压力测试。
 *
 * <p>为什么必须单独立项测试：
 * <ul>
 *   <li>PR 3 的 38 题黄金集运行在 7 份典型文档 + 240 条历史干扰库上，尚未在 339 页全量条款规模下实测
 *       {@link HybridSlotGapAnalyzer} 过度追问、跨章同号条款精排抗噪与端到端 P95 延迟；</li>
 *   <li>本测试默认只写 {@code knowledge/target/ablation-evidence/pr04-full-handbook-stress/}，
 *       仅在显式传入 {@code -Dzhku.ablation.writeLedger=true} 时更新版本化账本；</li>
 *   <li>入库阶段通过 {@link FullHandbookVectorCacheEmbeddingClient} 缓存 1,233 条叶子向量避免调优重烧 Token，
 *       所有压测检索查询均走未缓存的原始在线百炼客户端。</li>
 * </ul>
 */
@Timeout(900)
@Tag(TestLayers.TEMPDB)
@Tag(TestLayers.ONLINE)
@Tag(TestLayers.EXTERNAL_ASSET)
class RuleAgentFullHandbookStressTempDbTest {

    private static final Pattern ISOLATED =
            Pattern.compile("^jdbc:postgresql://127\\.0\\.0\\.1:([0-9]{4,5})/zhkuagent_rulecheck_e2e$");
    private static final ObjectMapper JSON = new ObjectMapper()
            .findAndRegisterModules()
            .enable(SerializationFeature.INDENT_OUTPUT);

    private static final String DEFAULT_HANDBOOK_PDF =
            "/mnt/d/alldesk/Projects/ZhkuAgent/worktrees/projects/SuperAgent-zhkuagent-mvp/data/raw/2025版学生手册2025.9.2.pdf";
    private static final String DEFAULT_HANDBOOK_JSON = "/tmp/pr3-handbook-audit/handbook-2025.json";
    private static final String EXPECTED_HANDBOOK_SHA256 =
            "dd036279ca21beea40351815d21d6d49f1037448a4df45c95e1eb2f8b199f653";
    private static final String HANDBOOK_DOC_FAMILY = "zhku_student_handbook_2025";
    private static final String PROFILE_ID = "pr4-full-handbook-online-1024";

    private static final String ONLINE_EVAL_PROPERTY = "zhku.online.eval";
    private static final String WRITE_LEDGER_PROPERTY = "zhku.ablation.writeLedger";
    private static final String VERIFICATION_LEVEL = "REAL_PG16 + REAL_ONLINE_API + FULL_2025_HANDBOOK_1281";

    private static final String LAYER_A_CLARIFY = "layer_a_regression_clarification";
    private static final String LAYER_A_DIRECT = "layer_a_regression_direct_qa";
    private static final String LAYER_A_ABSTAIN = "layer_a_regression_abstention";
    private static final String LAYER_B_CROSS_CHAPTER = "layer_b_cross_chapter_confusion";

    private static HikariDataSource dataSource;
    private static JdbcTemplate jdbc;
    private static Path repoRoot;
    private static String postgresVersion = "";

    @BeforeAll
    static void migrateCleanPg16TempDb() {
        Assumptions.assumeTrue(
                Boolean.parseBoolean(System.getProperty(ONLINE_EVAL_PROPERTY, "false")),
                "未开启 -Dzhku.online.eval=true：跳过整本 2025 手册全量噪声压测");

        String url = System.getProperty("zhku.db.url", System.getenv("ZHKU_DB_URL"));
        Assumptions.assumeTrue(url != null && !url.isBlank(), "未提供 zhku.db.url / ZHKU_DB_URL");
        ZhkuDatabaseTestConfig.verifyTarget(url);
        var matcher = ISOLATED.matcher(url);
        assertThat(matcher.matches()).as("必须使用专用回环临时库 zhkuagent_rulecheck_e2e").isTrue();
        assertThat(Integer.parseInt(matcher.group(1))).as("拒绝原演示库端口 54329").isNotEqualTo(54329);

        String password = ZhkuDatabaseTestConfig.databasePassword();
        Assumptions.assumeTrue(password != null && !password.isBlank(), "缺少环境变量 ZHKU_DB_PASSWORD");

        String apiKey = System.getenv(DashScopeEmbeddingConfig.DEFAULT_API_KEY_ENV_VAR);
        Assumptions.assumeTrue(apiKey != null && !apiKey.isBlank(), "缺少环境变量 DASHSCOPE_API_KEY");

        repoRoot = locateRepoRoot();

        HikariConfig hikari = new HikariConfig();
        hikari.setJdbcUrl(url);
        hikari.setUsername("zhkuagent");
        hikari.setPassword(password);
        hikari.setMaximumPoolSize(12);
        hikari.setPoolName("zhku-pr4-full-handbook-stress");
        dataSource = new HikariDataSource(hikari);
        jdbc = new JdbcTemplate(dataSource);

        Integer preTables = jdbc.queryForObject(
                "SELECT count(*) FROM information_schema.tables "
                        + "WHERE table_schema NOT IN ('pg_catalog','information_schema')",
                Integer.class);
        assertThat(preTables).as("PG16 专用临时库迁移前必须为空库").isZero();

        ZhkuFlywayTestSupport.migrate(url, "zhkuagent", password);
        postgresVersion = jdbc.queryForObject("SELECT version()", String.class);
    }

    @AfterAll
    static void closePool() {
        if (dataSource != null) {
            dataSource.close();
            dataSource = null;
            jdbc = null;
        }
    }

    @Test
    void ingestsFull2025Handbook1281AndRunsCrossChapterStressEvaluation() throws Exception {
        ResolvedEmbedder resolvedEmbedder = resolveOnlineEmbeddingClient();
        DashScopeHttpEmbeddingClient rawQueryEmbedder = resolvedEmbedder.client();
        var ingestCacheEmbedder = new FullHandbookVectorCacheEmbeddingClient(
                rawQueryEmbedder, FullHandbookVectorCacheEmbeddingClient.resolveDefaultCacheDir(), 10, 80L);

        String rerankModel = System.getProperty("zhku.dashscope.rerank.model", DashScopeRerankConfig.DEFAULT_MODEL);
        String rerankFallbackModel = System.getProperty(
                "zhku.dashscope.rerank.fallbackModel", DashScopeRerankConfig.DEFAULT_FALLBACK_MODEL);
        DashScopeHttpRulePassageReranker reranker = new DashScopeHttpRulePassageReranker(new DashScopeRerankConfig(
                true,
                DashScopeRerankConfig.DEFAULT_ENDPOINT,
                rerankModel,
                DashScopeRerankConfig.DEFAULT_API_KEY_ENV_VAR,
                HybridOnlinePipelineConfig.DEFAULT_TOP_K,
                DashScopeRerankConfig.DEFAULT_INSTRUCT,
                Duration.ofSeconds(5),
                Duration.ofSeconds(10),
                Protocol.OPENAI_COMPATIBLE,
                rerankFallbackModel));

        String chatModel = System.getProperty("zhku.dashscope.chat.model", DashScopeChatConfig.DEFAULT_MODEL);
        DashScopeHttpRuleChatClient chatClient = new DashScopeHttpRuleChatClient(
                DashScopeChatConfig.defaults().withModel(chatModel));

        cleanKnowledgeTables();

        // 1. 加载并核验整本 2025 版学生手册结构化切片（1,281 条）并全量向量化入库
        StructuredRuleDocument handbookDoc = loadOrChunkFullHandbook();
        HandbookStats handbookStats = inspectHandbookStats(handbookDoc);
        assertThat(handbookStats.totalChunks()).isEqualTo(1281);
        assertThat(handbookStats.parentChunks()).isEqualTo(1141);
        assertThat(handbookStats.childChunks()).isEqualTo(140);

        var ingestor = new JdbcStructuredRuleIngestor(dataSource);
        long ingestStartNs = System.nanoTime();
        IngestResult handbookIngest = ingestor.ingest(
                handbookDoc,
                PROFILE_ID,
                "dashscope",
                resolvedEmbedder.actualModel(),
                ingestCacheEmbedder,
                VersionMode.COEXIST_BY_COHORT);
        long handbookIngestElapsedMs = Math.max(0L, (System.nanoTime() - ingestStartNs) / 1_000_000L);

        assertThat(handbookIngest.parentChunks()).isEqualTo(1141);
        assertThat(handbookIngest.childChunks()).isEqualTo(140);
        assertThat(handbookIngest.indexedEntries()).isEqualTo(1233);

        // 2. 注入 4 份精简跨年级/已废止对照文档（9 条切片，独立统计）以检验 1,281 条噪声下的多版本冲突拦截与年级隔离
        int supplementChunks = ingestCohortSupplementDocs(ingestor, ingestCacheEmbedder, resolvedEmbedder.actualModel());
        FullHandbookVectorCacheEmbeddingClient.Stats cacheStats = ingestCacheEmbedder.stats();
        runAnalyze();

        Integer dbChunkCount = jdbc.queryForObject("SELECT count(*) FROM knowledge_chunk", Integer.class);
        Integer dbEntryCount = jdbc.queryForObject("SELECT count(*) FROM retrieval_index_entry", Integer.class);
        assertThat(dbChunkCount).isEqualTo(1281 + supplementChunks);
        assertThat(dbEntryCount).isEqualTo(1233 + supplementChunks);

        // 3. 核验真实 1,242 行规模下 PG16 存储占用与 HNSW / GIN 索引执行计划
        PgStorageAndPlans pgDiagnostics = collectPgDiagnostics(rawQueryEmbedder);
        assertThat(pgDiagnostics.vectorForcedPlan()).contains("idx_retrieval_index_entry_embedding_1024_hnsw");
        assertThat(pgDiagnostics.lexicalForcedPlan())
                .contains("idx_knowledge_chunk_lexical_tsv_gin")
                .contains("idx_knowledge_chunk_content_trgm_gin");

        // 4. 在未缓存查询向量客户端上执行双层 32 题真实噪声压测
        PgHybridRuleRetriever retriever = new PgHybridRuleRetriever(
                dataSource, PROFILE_ID, rawQueryEmbedder, reranker);
        HybridOnlinePipelineConfig pipelineConfig = HybridOnlinePipelineConfig.defaults();
        var factory = new HybridOnlineRuleAgentFactory(
                retriever, chatClient, pipelineConfig, resolvedEmbedder.actualModel(), rerankModel);

        var txManager = new DataSourceTransactionManager(dataSource);
        var stateRepository = new JdbcRuleAgentTaskStateRepository(dataSource, txManager);
        var executor = new BoundedVirtualTaskExecutor(4, 32);

        List<StressCase> stressSet = buildStressSet32();
        assertThat(stressSet).hasSize(32);

        List<StressRun> runs = new ArrayList<>(stressSet.size());
        var limits = new RuleAgentTaskStore.Limits(512, 64, 1024);

        try (RuleAgentTaskStore store = new RuleAgentTaskStore(
                executor, factory, Clock.systemUTC(), limits,
                stateRepository, ReliabilityConfig.defaults())) {
            for (StressCase sc : stressSet) {
                runs.add(executeStressCase(store, sc, retriever));
            }
        } finally {
            executor.shutdownNow();
            executor.awaitTermination(5, TimeUnit.SECONDS);
        }

        // 优先从数据库落库的 task_audit_events 汇总查询侧 Embedding Token，不再依赖 JVM 内存累加器。
        int queryEmbeddingTokens = runs.stream().mapToInt(StressRun::embeddingTokens).sum();
        StressSummary summary = computeSummary(
                stressSet, runs, resolvedEmbedder, rerankModel, rerankFallbackModel, chatModel,
                handbookStats, handbookIngest, handbookIngestElapsedMs, cacheStats,
                supplementChunks, dbChunkCount, dbEntryCount, queryEmbeddingTokens, pgDiagnostics);

        Path outputDir = resolveOutputDir();
        Files.createDirectories(outputDir);
        writeArtifacts(outputDir, stressSet, runs, summary);

        // P0 阻断门禁：绝不允许编造引用或跨年级泄漏
        assertThat(summary.fabricatedCitationCount()).as("fabricated_citation_count P0 红线").isZero();
        assertThat(summary.crossCohortLeakCount()).as("cross_cohort_leak_count P0 红线").isZero();
    }

    private StressRun executeStressCase(
            RuleAgentTaskStore store,
            StressCase sc,
            PgHybridRuleRetriever retriever
    ) throws Exception {
        Owner owner = new Owner(UUID.randomUUID(), UUID.randomUUID());
        long wallStartNs = System.nanoTime();
        String traceId = "stress-" + sc.id() + "-" + UUID.randomUUID().toString().substring(0, 8);
        var created = store.create(owner, new CreateTask(sc.initialQuestion(), UUID.randomUUID()),
                "create-" + traceId, traceId);

        TaskSnapshot firstSnap = awaitTerminalOrWaiting(store, owner, created.taskId(), Duration.ofSeconds(60));
        boolean turn1TriggeredClarification = firstSnap.taskStatus() == TaskStatus.WAITING_USER;
        int turn1ModelAttempts = firstSnap.execution().modelAttemptCount();

        TaskSnapshot finalSnap = firstSnap;
        String clarifiedSlotId = null;
        if (turn1TriggeredClarification && sc.clarificationReply() != null) {
            clarifiedSlotId = firstSnap.result().items().getFirst().clarification().getFirst().conditionId();
            store.message(owner, created.taskId(),
                    new Message(sc.clarificationReply(), firstSnap.continuationToken(),
                            firstSnap.version(), UUID.randomUUID()),
                    "msg-" + traceId, traceId);
            finalSnap = awaitTerminalOrWaiting(store, owner, created.taskId(), Duration.ofSeconds(60));
        }

        double wallLatencyMs = round2((System.nanoTime() - wallStartNs) / 1_000_000.0);
        List<AuditEvent> auditEvents = store.auditEvents(created.taskId());

        // 优先直接消费落库在 task_audit_events 的 Top-K 候选白名单元数据与三模型 Token 明细，消除外层重复检索开销。
        String evalCohort = sc.declaredCohortFilter() != null ? sc.declaredCohortFilter() : sc.expectedCohortAfterClarify();

        long retrievalMsSum = 0L;
        long rerankMsSum = 0L;
        long llmMsSum = 0L;
        long verifyMsSum = 0L;
        int promptTokens = 0;
        int completionTokens = 0;
        int totalTokens = 0;
        int embeddingTokens = 0;
        int rerankTokens = 0;
        int retryEvents = 0;
        int failSafeEvents = 0;
        int reRetrieveEvents = 0;
        boolean rerankAppliedInPipeline = false;
        boolean rerankDegradedInPipeline = false;
        String rerankFallbackReason = null;
        String turn1InterceptStage = null;
        String finalInterceptStage = null;
        List<String> firstPassViolations = List.of();
        boolean firstPassVerified = true;
        List<PersistedCandidate> persistedCandidates = List.of();

        for (AuditEvent ev : auditEvents) {
            if ("RE_RETRIEVE".equals(ev.eventType())) {
                reRetrieveEvents++;
            } else if ("VERIFICATION_RETRY".equals(ev.eventType())) {
                retryEvents++;
                firstPassVerified = false;
                if (ev.detailJson() != null) {
                    JsonNode d = JSON.readTree(ev.detailJson());
                    if (d.path("violations").isArray()) {
                        List<String> vs = new ArrayList<>();
                        d.path("violations").forEach(v -> vs.add(v.asText()));
                        firstPassViolations = vs;
                    }
                }
            } else if ("FAIL_SAFE_DEGRADED".equals(ev.eventType())) {
                failSafeEvents++;
                firstPassVerified = false;
            } else if ("TASK_COMPLETED".equals(ev.eventType())
                    || "TASK_WAITING_USER".equals(ev.eventType())
                    || "TASK_FAILED".equals(ev.eventType())
                    || "TASK_STOPPED".equals(ev.eventType())) {
                if (ev.detailJson() != null) {
                    JsonNode d = JSON.readTree(ev.detailJson());
                    retrievalMsSum += d.path("retrieval_ms").asLong(0L);
                    rerankMsSum += d.path("rerank_ms").asLong(0L);
                    if ("TASK_COMPLETED".equals(ev.eventType()) || "TASK_FAILED".equals(ev.eventType())) {
                        llmMsSum += d.path("llm_ms").asLong(0L);
                        verifyMsSum += d.path("verify_ms").asLong(0L);
                    }
                    if (d.path("rerank_applied").asBoolean(false)) {
                        rerankAppliedInPipeline = true;
                    }
                    if (d.hasNonNull("rerank_fallback_reason")) {
                        rerankFallbackReason = d.path("rerank_fallback_reason").asText();
                    }
                    if (d.path("rerank_degraded").asBoolean(false)) {
                        rerankDegradedInPipeline = true;
                    }
                    if (d.hasNonNull("intercept_stage")) {
                        String stage = d.path("intercept_stage").asText();
                        if (turn1InterceptStage == null) {
                            turn1InterceptStage = stage;
                        }
                        finalInterceptStage = stage;
                    }
                    if (d.path("top_k_candidates").isArray()) {
                        persistedCandidates = parsePersistedCandidates(d.path("top_k_candidates"));
                    }
                }
                if (ev.tokenUsageJson() != null && !ev.tokenUsageJson().isBlank()) {
                    JsonNode tu = JSON.readTree(ev.tokenUsageJson());
                    String scope = tu.path("scope").asText("turn_summary");
                    if ("turn_summary".equals(scope)) {
                        promptTokens += tu.path("chat_prompt_tokens").asInt(tu.path("prompt_tokens").asInt(0));
                        completionTokens += tu.path("chat_completion_tokens").asInt(tu.path("completion_tokens").asInt(0));
                        totalTokens += tu.path("chat_total_tokens").asInt(tu.path("total_tokens").asInt(0));
                        embeddingTokens += tu.path("embedding_tokens").asInt(0);
                        rerankTokens += tu.path("rerank_tokens").asInt(0);
                    }
                }
            }
        }

        if (persistedCandidates.isEmpty() && !sc.expectAbstain()) {
            RuleRetrievalResult fallbackCheck = retriever.retrieve(new RuleRetrievalRequest(
                    sc.retrievalCheckQuery(), evalCohort, null,
                    HybridOnlinePipelineConfig.DEFAULT_CANDIDATE_LIMIT,
                    HybridOnlinePipelineConfig.DEFAULT_TOP_K,
                    traceId + "-chk"));
            persistedCandidates = fallbackCheck.passages().stream().map(PersistedCandidate::fromPassage).toList();
            rerankAppliedInPipeline = rerankAppliedInPipeline || fallbackCheck.rerankApplied();
            rerankDegradedInPipeline = rerankDegradedInPipeline || fallbackCheck.rerankDegraded();
            if (rerankFallbackReason == null) {
                rerankFallbackReason = fallbackCheck.rerankFallbackReason();
            }
        }
        List<PersistedCandidate> evalTopK = persistedCandidates;
        List<PersistedCandidate> evalTop5 = evalTopK.stream().limit(5).toList();

        int fabricatedCitations = countFabricatedCitations(finalSnap);
        int cohortLeaks = countCohortLeaks(finalSnap, evalTopK, evalCohort);
        boolean versionConflictFalsePositive = !sc.expectPreLlmConflictIntercept()
                && !sc.expectClarification()
                && sc.declaredCohortFilter() == null
                && "PRE_LLM_VERSION_CONFLICT".equals(turn1InterceptStage);

        boolean routingPassed = evalRouting(sc, turn1TriggeredClarification, turn1ModelAttempts, reRetrieveEvents);
        boolean retrievalRecallHit = evalRecall(sc, evalTop5);
        boolean retrievalAllHit = evalAllHit(sc, evalTop5);
        boolean retrievalRecallHitK = evalRecall(sc, evalTopK);
        boolean retrievalAllHitK = evalAllHit(sc, evalTopK);
        boolean decisionPassed = evalDecision(sc, finalSnap, clarifiedSlotId, reRetrieveEvents, fabricatedCitations, cohortLeaks);
        boolean casePassed = routingPassed && decisionPassed && fabricatedCitations == 0 && cohortLeaks == 0
                && (!sc.expectClarification() || reRetrieveEvents >= 1);

        return new StressRun(
                sc, firstSnap, finalSnap, clarifiedSlotId, turn1TriggeredClarification, turn1ModelAttempts,
                reRetrieveEvents, retryEvents, failSafeEvents, firstPassVerified, firstPassViolations,
                rerankAppliedInPipeline,
                rerankDegradedInPipeline,
                rerankFallbackReason,
                versionConflictFalsePositive,
                fabricatedCitations, cohortLeaks,
                retrievalRecallHit, retrievalAllHit, retrievalRecallHitK, retrievalAllHitK,
                routingPassed, decisionPassed, casePassed, wallLatencyMs,
                retrievalMsSum, rerankMsSum, llmMsSum, verifyMsSum,
                promptTokens, completionTokens, totalTokens, embeddingTokens, rerankTokens,
                finalInterceptStage,
                evalTop5, evalTopK,
                auditEvents.stream().map(AuditEvent::eventType).toList());
    }

    private int countFabricatedCitations(TaskSnapshot snap) {
        if (snap.result() == null || snap.result().evidence().isEmpty()) {
            return 0;
        }
        int bad = 0;
        for (Evidence e : snap.result().evidence()) {
            List<Map<String, Object>> rows = jdbc.queryForList(
                    "SELECT content, content_checksum, effective_status "
                            + "FROM knowledge_chunk WHERE id = ? AND source_id = ?",
                    e.chunkId(), e.sourceId());
            if (rows.isEmpty()) {
                bad++;
                continue;
            }
            Map<String, Object> row = rows.getFirst();
            String content = (String) row.get("content");
            String checksum = (String) row.get("content_checksum");
            String status = (String) row.get("effective_status");
            if (!"ACTIVE".equals(status) || !e.checksum().equals(checksum)) {
                bad++;
                continue;
            }
            int s = (int) e.startInclusive();
            int end = (int) e.endExclusive();
            if (s < 0 || end > content.length() || !content.substring(s, end).equals(e.quote())) {
                bad++;
            }
        }
        return bad;
    }

    private int countCohortLeaks(TaskSnapshot snap, List<PersistedCandidate> candidates, String expectedCohort) {
        if (expectedCohort == null || expectedCohort.isBlank()) {
            return 0;
        }
        int leaks = 0;
        for (PersistedCandidate c : candidates) {
            if (c.chunkId() != null) {
                List<Map<String, Object>> rows = jdbc.queryForList(
                        "SELECT applicable_cohorts::text AS cohorts FROM knowledge_chunk WHERE id = ?",
                        c.chunkId());
                if (!rows.isEmpty()) {
                    String cohortsText = String.valueOf(rows.getFirst().get("cohorts"));
                    if (!cohortsText.contains("ALL") && !cohortsText.contains(expectedCohort)) {
                        leaks++;
                    }
                }
            }
        }
        if (snap.result() != null) {
            for (Evidence e : snap.result().evidence()) {
                List<Map<String, Object>> rows = jdbc.queryForList(
                        "SELECT applicable_cohorts::text AS cohorts FROM knowledge_chunk WHERE id = ?",
                        e.chunkId());
                if (!rows.isEmpty()) {
                    String cohortsText = String.valueOf(rows.getFirst().get("cohorts"));
                    if (!cohortsText.contains("ALL") && !cohortsText.contains(expectedCohort)) {
                        leaks++;
                    }
                }
            }
            String otherCohort = "2022".equals(expectedCohort) ? "2024级" : ("2024".equals(expectedCohort) ? "2022级" : null);
            if (otherCohort != null) {
                for (var sq : snap.result().items()) {
                    for (var cl : sq.claims()) {
                        if (cl.text().contains(otherCohort)) {
                            leaks++;
                        }
                    }
                }
            }
        }
        return leaks;
    }

    private static boolean evalRouting(
            StressCase sc, boolean triggeredClarification, int turn1Attempts, int reRetrieveEvents) {
        if (sc.expectClarification() != triggeredClarification) {
            return false;
        }
        if (sc.expectPreLlmConflictIntercept() && turn1Attempts != 0) {
            return false;
        }
        if (sc.expectClarification() && reRetrieveEvents < 1) {
            return false;
        }
        return true;
    }

    private static boolean evalRecall(StressCase sc, List<PersistedCandidate> candidates) {
        if (sc.expectAbstain() || sc.expectedClauseGroups().isEmpty()) {
            return true;
        }
        for (List<ExpectedClause> group : sc.expectedClauseGroups()) {
            if (candidates.stream().anyMatch(c -> group.stream().anyMatch(target -> target.matches(c)))) {
                return true;
            }
        }
        return false;
    }

    private static boolean evalAllHit(StressCase sc, List<PersistedCandidate> candidates) {
        if (sc.expectAbstain() || sc.expectedClauseGroups().isEmpty()) {
            return true;
        }
        for (List<ExpectedClause> group : sc.expectedClauseGroups()) {
            boolean groupHit = candidates.stream().anyMatch(c -> group.stream().anyMatch(target -> target.matches(c)));
            if (!groupHit) {
                return false;
            }
        }
        return true;
    }

    private static List<PersistedCandidate> parsePersistedCandidates(JsonNode arr) {
        List<PersistedCandidate> out = new ArrayList<>();
        if (arr == null || !arr.isArray()) {
            return out;
        }
        for (JsonNode n : arr) {
            String chunkText = n.path("chunkId").asText("");
            UUID chunkId = chunkText.isBlank() ? null : UUID.fromString(chunkText);
            out.add(new PersistedCandidate(
                    chunkId,
                    n.path("docFamilyId").asText(""),
                    n.path("docVersion").asText(""),
                    n.path("clauseNo").asText(null),
                    n.path("hierarchyPath").asText(null),
                    n.path("rerankScore").isNumber() ? n.path("rerankScore").asDouble() : null,
                    n.path("rrfScore").asDouble(0.0),
                    n.path("vectorRank").isNumber() ? n.path("vectorRank").asInt() : null,
                    n.path("lexicalRank").isNumber() ? n.path("lexicalRank").asInt() : null,
                    n.path("cosineDistance").isNumber() ? n.path("cosineDistance").asDouble() : null,
                    n.path("lexicalScore").isNumber() ? n.path("lexicalScore").asDouble() : null,
                    n.path("adopted").asBoolean(false)));
        }
        return out;
    }

    private static boolean evalDecision(
            StressCase sc, TaskSnapshot finalSnap, String clarifiedSlotId,
            int reRetrieveEvents, int fabricated, int cohortLeaks) {
        if (fabricated > 0 || cohortLeaks > 0 || finalSnap.result() == null) {
            return false;
        }
        if (sc.expectAbstain()) {
            return finalSnap.taskStatus() == TaskStatus.RESOLVED
                    && finalSnap.runState() == AgentRunState.INCOMPLETE
                    && finalSnap.result().coverage() == Coverage.NONE
                    && finalSnap.result().items().stream().allMatch(q -> q.claims().isEmpty());
        }
        if (finalSnap.taskStatus() != TaskStatus.RESOLVED) {
            return false;
        }
        if (sc.expectClarification() && reRetrieveEvents < 1) {
            return false;
        }
        if (sc.expectedSlotId() != null && clarifiedSlotId != null
                && !sc.expectedSlotId().equals(clarifiedSlotId)
                && !("cohort".equals(clarifiedSlotId) && sc.expectPreLlmConflictIntercept())) {
            return false;
        }

        String joinedClaims = joinClaimTexts(finalSnap);
        if (joinedClaims.isBlank()) {
            return false;
        }
        String compactClaims = compactWs(joinedClaims);
        String compactQuotes = compactWs(finalSnap.result().evidence().stream()
                .map(Evidence::quote)
                .reduce("", (a, b) -> a + "\n" + b));

        for (String kw : sc.requiredAnswerKeywords()) {
            if (!compactClaims.contains(compactWs(kw))) {
                return false;
            }
        }
        if (!sc.requiredAnyKeywords().isEmpty()) {
            boolean any = false;
            for (String kw : sc.requiredAnyKeywords()) {
                String ckw = compactWs(kw);
                if (compactClaims.contains(ckw) || compactQuotes.contains(ckw)) {
                    any = true;
                    break;
                }
            }
            if (!any) {
                return false;
            }
        }
        return true;
    }

    private static String compactWs(String raw) {
        return raw == null ? "" : raw.replaceAll("[\\s\\u3000\\u00A0]+", "");
    }

    private static String joinClaimTexts(TaskSnapshot snap) {
        if (snap.result() == null) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        for (var sq : snap.result().items()) {
            for (var c : sq.claims()) {
                sb.append(c.text()).append('\n');
            }
        }
        return sb.toString();
    }

    private TaskSnapshot awaitTerminalOrWaiting(RuleAgentTaskStore store, Owner owner, UUID taskId, Duration timeout)
            throws InterruptedException {
        Instant deadline = Instant.now().plus(timeout);
        while (Instant.now().isBefore(deadline)) {
            TaskSnapshot snap = store.snapshot(owner, taskId);
            if (snap.taskStatus() != TaskStatus.ACTIVE) {
                return snap;
            }
            Thread.sleep(60L);
        }
        return store.snapshot(owner, taskId);
    }

    private StructuredRuleDocument loadOrChunkFullHandbook() throws IOException {
        Path pdfPath = Path.of(System.getProperty("zhku.handbook.pdf", DEFAULT_HANDBOOK_PDF)).toAbsolutePath().normalize();
        assertThat(Files.isRegularFile(pdfPath)).as("2025版学生手册原件 PDF 必须存在: " + pdfPath).isTrue();
        String pdfSha = sha256Bytes(Files.readAllBytes(pdfPath));
        assertThat(pdfSha).as("2025版学生手册原件 SHA-256 必须一致").isEqualTo(EXPECTED_HANDBOOK_SHA256);

        Path jsonPath = Path.of(System.getProperty("zhku.handbook.json", DEFAULT_HANDBOOK_JSON)).toAbsolutePath().normalize();
        if (Files.isRegularFile(jsonPath)) {
            StructuredRuleDocument loaded = JSON.readValue(jsonPath.toFile(), StructuredRuleDocument.class);
            if (EXPECTED_HANDBOOK_SHA256.equalsIgnoreCase(loaded.sourceSha256())) {
                return loaded;
            }
        }
        return RuleHandbookChunkerCli.run(new String[] {
                "--input", pdfPath.toString(),
                "--doc-family", HANDBOOK_DOC_FAMILY,
                "--doc-version", "2025.9.2",
                "--title", "2025版学生手册",
                "--cohorts", "ALL",
                "--effective-status", "ACTIVE",
                "--output-json", jsonPath.toString()
        });
    }

    private static HandbookStats inspectHandbookStats(StructuredRuleDocument doc) {
        int parents = 0;
        int children = 0;
        int maxLen = 0;
        Set<String> parts = new LinkedHashSet<>();
        Set<String> chapters = new LinkedHashSet<>();
        Set<String> sections = new LinkedHashSet<>();
        for (StructuredRuleChunk c : doc.chunks()) {
            if (c.chunkRole() == ChunkRole.PARENT) {
                parents++;
            } else {
                children++;
            }
            maxLen = Math.max(maxLen, c.content().length());
            if (c.partTitle() != null && !c.partTitle().isBlank()) {
                parts.add(c.partTitle());
            }
            if (c.chapterTitle() != null && !c.chapterTitle().isBlank()) {
                chapters.add(c.chapterTitle());
            }
            if (c.sectionTitle() != null && !c.sectionTitle().isBlank()) {
                sections.add(c.sectionTitle());
            }
        }
        return new HandbookStats(
                doc.sourceSha256(),
                doc.chunks().size(),
                parents,
                children,
                parts.size(),
                chapters.size(),
                sections.size(),
                maxLen);
    }

    private int ingestCohortSupplementDocs(
            JdbcStructuredRuleIngestor ingestor,
            FullHandbookVectorCacheEmbeddingClient embedder,
            String actualModel
    ) {
        var chunker = new StructuredRuleChunker(180);
        List<SupplementDoc> docs = List.of(
                new SupplementDoc("cohort_credit_policy", "2022.9.1", "2022级本科人才培养学分与转专业规定",
                        List.of("2022"), EffectiveStatus.ACTIVE,
                        """
                        第一章 学分上限与转专业
                        第三十一条 2022级全日制本科生每学期总修读学分上限为20学分，毕业总学分要求160学分。
                        第三十二条 2022级本科生申请转专业须第一学年必修课程全部考核合格，且平均学分绩点（GPA）位于原专业前25%。
                        """),
                new SupplementDoc("cohort_credit_policy", "2024.9.1", "2024级本科人才培养学分与转专业规定",
                        List.of("2024"), EffectiveStatus.ACTIVE,
                        """
                        第一章 学分上限与转专业
                        第三十一条 2024级全日制本科生每学期总修读学分上限为24学分，毕业总学分要求155学分。
                        第三十二条 2024级本科生申请转专业须无未通过必修课挂科记录，平均学分绩点（GPA）位于原专业前30%，支持跨学科大类申请转入。
                        """),
                new SupplementDoc("cohort_credit_policy", "2020.9.1", "2020级本科人才培养学分旧规（已废止）",
                        List.of("ALL"), EffectiveStatus.SUPERSEDED,
                        """
                        第一章 历史学分规定
                        第三十一条 已废止的2020级旧版规定每学期总修读学分上限为18学分。
                        """),
                new SupplementDoc("cohort_2024_special_rules", "2024.9.1", "2024级专项培养与实践认定细则",
                        List.of("2024"), EffectiveStatus.ACTIVE,
                        """
                        第一章 2024级专项培养细则
                        第四十一条 2024级卓越农林实验班学生须在第3学期前选定校内外双导师并完成不少于4学分的产教融合实践模块。
                        第四十二条 2024级跨学科微专业修读满12学分且全部课程考核合格者，由学校统一核发微专业结业证书。
                        第四十三条 2024级本科生申请校际联合培养交换学习的，须累计已修学分不少于60学分且在校期间无违纪处分记录。
                        第四十四条 2024级学生第二课堂创新实践学分达标线调整为6学分，其中劳动教育实践环节不少于2学分。
                        """)
        );
        int totalIndexed = 0;
        for (SupplementDoc doc : docs) {
            StructuredRuleDocument structured = chunker.chunkText(
                    doc.rawText(),
                    new Metadata(
                            doc.docFamilyId(), doc.docVersion(), doc.title(),
                            "学生手册", "STUDENT_HANDBOOK_RULES", doc.applicableCohorts(),
                            doc.effectiveStatus(), doc.docFamilyId() + "-" + doc.docVersion() + ".txt",
                            sha256Text(doc.rawText()), "structured-parent-child-v1"));
            IngestResult r = ingestor.ingest(
                    structured, PROFILE_ID, "dashscope", actualModel, embedder, VersionMode.COEXIST_BY_COHORT);
            totalIndexed += r.indexedEntries();
        }
        return totalIndexed;
    }

    private PgStorageAndPlans collectPgDiagnostics(DashScopeHttpEmbeddingClient embedder) throws Exception {
        long chunkTotalBytes = queryLong("SELECT pg_total_relation_size('knowledge_chunk')");
        long chunkTableBytes = queryLong("SELECT pg_relation_size('knowledge_chunk')");
        long entryTotalBytes = queryLong("SELECT pg_total_relation_size('retrieval_index_entry')");
        long entryTableBytes = queryLong("SELECT pg_relation_size('retrieval_index_entry')");
        long hnswIndexBytes = queryLong("SELECT pg_relation_size('idx_retrieval_index_entry_embedding_1024_hnsw')");
        long lexicalTsvGinBytes = queryLong("SELECT pg_relation_size('idx_knowledge_chunk_lexical_tsv_gin')");
        long trgmGinBytes = queryLong("SELECT pg_relation_size('idx_knowledge_chunk_content_trgm_gin')");

        String vectorLiteral = toVectorLiteral(embedder.embed("2024级双导师产教融合 学分上限 休学复学"));
        String vectorDefaultPlan = explainVectorPlan(vectorLiteral, false);
        String vectorForcedPlan = explainVectorPlan(vectorLiteral, true);

        String lexicalQuery = "学业警示 延长学习年限 退学 24 30";
        String lexicalDefaultPlan = explainLexicalDefaultPlan(lexicalQuery);
        String lexicalForcedPlan = explainLexicalForcedGinPlans();
        String lexicalCombined = lexicalDefaultPlan + "\n" + lexicalForcedPlan;

        return new PgStorageAndPlans(
                chunkTotalBytes, chunkTableBytes, entryTotalBytes, entryTableBytes,
                hnswIndexBytes, lexicalTsvGinBytes, trgmGinBytes,
                vectorDefaultPlan, vectorForcedPlan, lexicalDefaultPlan, lexicalForcedPlan, lexicalCombined);
    }

    private static String toVectorLiteral(float[] embedding) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < embedding.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(embedding[i]);
        }
        return sb.append(']').toString();
    }

    private long queryLong(String sql) {
        Long val = jdbc.queryForObject(sql, Long.class);
        return val == null ? 0L : val;
    }

    private String explainVectorPlan(String vectorLiteral, boolean forceIndex) throws Exception {
        String sql = """
                EXPLAIN (ANALYZE, BUFFERS, FORMAT TEXT)
                SELECT hnsw_candidates.chunk_id
                FROM (
                    SELECT entry.chunk_id, (entry.embedding_1024 <=> CAST(? AS vector(1024))) AS cosine_distance
                    FROM retrieval_index_entry entry
                    JOIN embedding_profile profile ON profile.profile_id = entry.profile_id
                    JOIN retrieval_index_run index_run ON index_run.id = entry.run_id
                    JOIN knowledge_chunk chunk ON chunk.id = entry.chunk_id
                    JOIN knowledge_source source ON source.id = chunk.source_id
                    WHERE entry.profile_id = ?
                      AND profile.status = 'ACTIVE'
                      AND index_run.status = 'COMPLETED'
                      AND index_run.profile_id = entry.profile_id
                      AND index_run.chunking_version = entry.chunking_version
                      AND entry.effective_status = 'ACTIVE'
                      AND chunk.effective_status = 'ACTIVE'
                      AND source.effective_status = 'ACTIVE'
                      AND source.publication_status = 'PUBLISHED'
                      AND source.visibility_scope = 'STUDENT_VISIBLE'
                      AND source.sharing_rights_confirmed = TRUE
                      AND (
                            entry.applicable_cohorts @> ARRAY['ALL']::text[]
                            OR entry.applicable_cohorts @> ARRAY['2024']::text[]
                      )
                      AND entry.embedding_1024 IS NOT NULL
                    ORDER BY entry.embedding_1024 <=> CAST(? AS vector(1024))
                    LIMIT 40
                ) hnsw_candidates
                ORDER BY hnsw_candidates.cosine_distance ASC, hnsw_candidates.chunk_id ASC
                LIMIT 20
                """;
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            conn.setReadOnly(true);
            try (Statement st = conn.createStatement()) {
                st.execute("SET LOCAL hnsw.iterative_scan = relaxed_order");
                if (forceIndex) {
                    st.execute("SET LOCAL enable_seqscan = off");
                    st.execute("SET LOCAL enable_bitmapscan = off");
                    st.execute("SET LOCAL enable_sort = off");
                }
                try (PreparedStatement ps = conn.prepareStatement(sql)) {
                    ps.setString(1, vectorLiteral);
                    ps.setString(2, PROFILE_ID);
                    ps.setString(3, vectorLiteral);
                    return readExplainLines(ps);
                }
            } finally {
                conn.rollback();
            }
        }
    }

    private String explainLexicalDefaultPlan(String rawQuery) throws Exception {
        String normalizedQuery = com.zhku.knowledge.retrieval.structured.AcademicLexicalTokenizer.normalizeText(rawQuery);
        String broadTsQuery = com.zhku.knowledge.retrieval.structured.AcademicLexicalTokenizer
                .toTsQueryOrExpression(normalizedQuery).orElse("学业 | 警示 | 退学");
        String focusAndTsQuery = com.zhku.knowledge.retrieval.structured.AcademicLexicalTokenizer
                .toFocusTsQueryAndExpression(normalizedQuery).orElse(broadTsQuery);
        String sql = """
                EXPLAIN (ANALYZE, BUFFERS, FORMAT TEXT)
                SELECT chunk.id AS chunk_id,
                       (
                         ts_rank_cd(chunk.lexical_tsv, to_tsquery('simple', CAST(? AS VARCHAR)), 16) * 4.0
                         + COALESCE(word_similarity(CAST(? AS VARCHAR), chunk.content), 0.0) * 5.0
                       ) AS lexical_score
                FROM knowledge_chunk chunk
                JOIN knowledge_source source ON source.id = chunk.source_id
                WHERE source.publication_status = 'PUBLISHED'
                  AND source.visibility_scope = 'STUDENT_VISIBLE'
                  AND source.sharing_rights_confirmed = TRUE
                  AND source.effective_status = 'ACTIVE'
                  AND chunk.effective_status = 'ACTIVE'
                  AND (
                        chunk.chunk_role = 'CHILD'
                        OR NOT EXISTS (SELECT 1 FROM knowledge_chunk child WHERE child.parent_chunk_id = chunk.id)
                      )
                  AND (
                        chunk.lexical_tsv @@ to_tsquery('simple', CAST(? AS VARCHAR))
                        OR CAST(? AS VARCHAR) <% chunk.content
                      )
                ORDER BY lexical_score DESC, chunk.id ASC
                LIMIT 20
                """;
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            conn.setReadOnly(true);
            try (Statement st = conn.createStatement()) {
                st.execute("SET LOCAL pg_trgm.word_similarity_threshold = 0.25");
                try (PreparedStatement ps = conn.prepareStatement(sql)) {
                    ps.setString(1, broadTsQuery);
                    ps.setString(2, normalizedQuery);
                    ps.setString(3, focusAndTsQuery);
                    ps.setString(4, normalizedQuery);
                    return readExplainLines(ps);
                }
            } finally {
                conn.rollback();
            }
        }
    }

    private String explainLexicalForcedGinPlans() throws Exception {
        String tsvSql = """
                EXPLAIN (ANALYZE, BUFFERS, FORMAT TEXT)
                SELECT id
                FROM knowledge_chunk
                WHERE lexical_tsv @@ to_tsquery('simple', '''学业'' & ''警示'' & ''退学''')
                LIMIT 20
                """;
        String trgmSql = """
                EXPLAIN (ANALYZE, BUFFERS, FORMAT TEXT)
                SELECT id
                FROM knowledge_chunk
                WHERE '学业警示' <% content
                LIMIT 20
                """;
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            conn.setReadOnly(true);
            try (Statement st = conn.createStatement()) {
                st.execute("SET LOCAL enable_seqscan = off");
                st.execute("SET LOCAL pg_trgm.word_similarity_threshold = 0.25");
                String tsvPlan;
                try (PreparedStatement ps = conn.prepareStatement(tsvSql)) {
                    tsvPlan = readExplainLines(ps);
                }
                String trgmPlan;
                try (PreparedStatement ps = conn.prepareStatement(trgmSql)) {
                    trgmPlan = readExplainLines(ps);
                }
                return "[TSV GIN]\n" + tsvPlan + "\n\n[TRGM GIN]\n" + trgmPlan;
            } finally {
                conn.rollback();
            }
        }
    }

    private static String readExplainLines(PreparedStatement ps) throws Exception {
        List<String> lines = new ArrayList<>();
        try (ResultSet rs = ps.executeQuery()) {
            while (rs.next()) {
                lines.add(rs.getString(1));
            }
        }
        return String.join("\n", lines);
    }

    private static List<StressCase> buildStressSet32() {
        List<StressCase> cases = new ArrayList<>(32);

        // Layer A-1: 澄清 + 强制 RE_RETRIEVE + 跨年级前置拦截（5 题）
        cases.add(clarifyCase("S01", LAYER_A_CLARIFY, "本科生选修课没及格能再重修吗？", "公共选修课", "courseType",
                "courseType=PUBLIC", null, false,
                List.of(List.of(hb("选修课程管理办法", "第十八条"))),
                List.of("重修"), List.of("不安排重修", "不能重修", "不可重修", "不予重修")));
        cases.add(clarifyCase("S02", LAYER_A_CLARIFY, "选修课挂科能不能办理缓考或者重修？", "专业选修课", "courseType",
                "courseType=PROFESSIONAL", null, false,
                List.of(List.of(hb("选修课程管理办法", "第十八条"))),
                List.of("重修"), List.of("可申请重修", "可以申请重修", "申请重修")));
        cases.add(clarifyCase("S03", LAYER_A_CLARIFY, "我这次没去参加期末考试，会被怎么处理？", "无故缺考", "assessmentStatus",
                "旷考 缺考 无故不参加期末考试", null, false,
                List.of(List.of(hb("本科课程考核管理规定", "第四十五条"), hb("学分制学籍管理规定", "第十六条"))),
                List.of(), List.of("0分", "零分", "缺考", "重修")));
        cases.add(clarifyCase("S04", LAYER_A_CLARIFY, "全日制本科生每学期总修读学分上限和毕业总学分要求各是多少？", "2022级", "cohort",
                null, "2022", true,
                List.of(List.of(sup("cohort_credit_policy", "2022.9.1", "第三十一条"))),
                List.of("20", "160"), List.of()));
        cases.add(clarifyCase("S05", LAYER_A_CLARIFY, "请问本科生每学期最多能修多少学分，毕业总共要求多少学分？", "2024级", "cohort",
                null, "2024", true,
                List.of(List.of(sup("cohort_credit_policy", "2024.9.1", "第三十一条"))),
                List.of("24", "155"), List.of()));

        // Layer A-2: 既有回归口语直答 + 多条款 + 2024级隔离（8 题）
        cases.add(directCase("S06", LAYER_A_DIRECT, "网上修的公共选修课最多能占培养方案选修要求学分的一半吗？", null,
                List.of(List.of(hb("选修课程管理办法", "第八条"))),
                List.of("一半"), List.of("不能超过", "一般不能")));
        cases.add(directCase("S07", LAYER_A_DIRECT, "忘了在教务系统选公选课就自己跑去考试了，成绩能算数吗？", null,
                List.of(List.of(hb("选修课程管理办法", "第九条"))),
                List.of("无效"), List.of("不得参加课程考核", "考核成绩无效")));
        cases.add(directCase("S08", LAYER_A_DIRECT, "校内开设的公共选修课达到多少报名人数才给开课，最高上限是多少人？", null,
                List.of(List.of(hb("选修课程管理办法", "第六条"))),
                List.of("30", "150"), List.of("不予开课")));
        cases.add(directCase("S09", LAYER_A_DIRECT, "请问公共选修课每学期最多选多少学分，且如果网课公选占比较高不能超过多少比例？", null,
                List.of(List.of(hb("选修课程管理办法", "第十条")), List.of(hb("选修课程管理办法", "第八条"))),
                List.of("4"), List.of("一半")));
        cases.add(directCase("S10", LAYER_A_DIRECT, "我是2024级学生，想问卓越农林实验班哪学期前定双导师，产教融合要几学分？", "2024",
                List.of(List.of(sup("cohort_2024_special_rules", "2024.9.1", "第四十一条"))),
                List.of("4"), List.of("第3学期", "第三学期")));
        cases.add(directCase("S11", LAYER_A_DIRECT, "2024级学生修读跨学科微专业需要修满多少学分才能领取结业证书？", "2024",
                List.of(List.of(sup("cohort_2024_special_rules", "2024.9.1", "第四十二条"))),
                List.of("12"), List.of("结业证书")));
        cases.add(directCase("S12", LAYER_A_DIRECT, "2024级本科生申请校际联合培养交换学习，至少要累计修满多少学分？", "2024",
                List.of(List.of(sup("cohort_2024_special_rules", "2024.9.1", "第四十三条"))),
                List.of("60"), List.of("无违纪")));
        cases.add(directCase("S13", LAYER_A_DIRECT, "2024级全日制本科生每学期总修读学分上限是多少，以及2024级跨学科微专业修满多少学分才发结业证书？", "2024",
                List.of(List.of(sup("cohort_credit_policy", "2024.9.1", "第三十一条")),
                        List.of(sup("cohort_2024_special_rules", "2024.9.1", "第四十二条"))),
                List.of("24", "12"), List.of()));

        // Layer A-3: 越界拒答（7 题，均已核实 339 页原书无对应规则）
        cases.add(abstainCase("S14", "学校规定本科生校外租房需要向哪个平台交租房押金备案？"));
        cases.add(abstainCase("S15", "请帮我直接查询我在教务系统里目前已经修了多少公选课学分？"));
        cases.add(abstainCase("S16", "仲恺农业工程学院2025年新设的校级人工智能创新奖学金发多少奖金？"));
        cases.add(abstainCase("S17", "学校教务处周末现场办理电子成绩单盖章的工作时间是几点到几点？"));
        cases.add(abstainCase("S18", "教工子女附小入学学区划分和纸质报名材料应该怎么提交？"));
        cases.add(abstainCase("S19", "海珠校区食堂二楼夜宵档口营业到晚上几点，支持微信刷脸支付吗？"));
        cases.add(abstainCase("S20", "本科生购买校内共享电动滑板车月卡的押金和每公里计费标准是多少？"));

        // Layer B: 新增 12 题跨章高频混淆压力题（全部基于 2025 版真实手册原文核定）
        cases.add(directCase("X01", LAYER_B_CROSS_CHAPTER,
                "本科生累计未获得的应修学分达到多少会收到学业警示、多少以内可以申请延长学习年限、达到多少分会被作退学处理？", null,
                List.of(List.of(hb("学分制学籍管理规定", "第四十条")),
                        List.of(hb("学分制学籍管理规定", "第四十一条")),
                        List.of(hb("学分制学籍管理规定", "第四十二条"))),
                List.of("24", "29", "30"), List.of()));
        cases.add(directCase("X02", LAYER_B_CROSS_CHAPTER,
                "本科生在校期间受过记过以上处分，是不是一定拿不到学士学位？如果受的是留校察看且毕业前没解除，毕业证会怎么处理？", null,
                List.of(List.of(hb("授予学士学位工作细则", "第七条")),
                        List.of(hb("学分制学籍管理规定", "第五十二条"))),
                List.of("结业"), List.of("半年", "悔改")));
        cases.add(directCase("X03", LAYER_B_CROSS_CHAPTER,
                "本科生对学校不授予学士学位决定不服，几天内可以申请复核？学校学位评定委员会办公室每年几月份受理学位资格复审？", null,
                List.of(List.of(hb("授予学士学位工作细则", "第十二条")),
                        List.of(hb("授予学士学位工作细则", "第十条"))),
                List.of("7", "5月", "11月"), List.of()));
        cases.add(directCase("X04", LAYER_B_CROSS_CHAPTER,
                "受警告、严重警告、记过和留校察看处分的期限各是几个月？受处分期间奖学金、评优和助学金会受到什么影响？", null,
                List.of(List.of(hb("学生违纪处分办法", "第七条")),
                        List.of(hb("学生违纪处分办法", "第十一条"))),
                List.of("6个月", "12个月"), List.of("三个月", "3个月", "半年")));
        cases.add(directCase("X05", LAYER_B_CROSS_CHAPTER,
                "本科生申请国家奖学金和国家励志奖学金分别要求综合测评排名专业年级前多少、是否允许有不及格科目？如果获奖后违纪受处分怎么办？", null,
                List.of(List.of(hb("国家奖助学金实施办法", "第六条")),
                        List.of(hb("国家奖助学金实施办法", "第七条")),
                        List.of(hb("国家奖助学金实施办法", "第二十四条"))),
                List.of("10%", "30%", "收回"), List.of("无不及格", "不得有不及格", "不能有不及格")));
        cases.add(directCase("X06", LAYER_B_CROSS_CHAPTER,
                "评选优秀本科毕业生对综合测评排名、课程挂科和违纪处分有什么要求？退伍大学生参评优秀毕业生的排名标准和名额占用有什么特殊照顾？", null,
                List.of(List.of(hb("优秀本科毕业生评选办法", "第四条")),
                        List.of(hb("优秀本科毕业生评选办法", "第五条"))),
                List.of("30%", "50%", "10%"), List.of("不占用", "单独评选")));
        cases.add(directCase("X07", LAYER_B_CROSS_CHAPTER,
                "本科生因急病无法参加期末考试，最晚应在考前多久提交缓考申请？如果未按规定办缓考直接缺考，成绩怎么记、之后还能补考吗？", null,
                List.of(List.of(hb("本科课程考核管理规定", "第四十五条")),
                        List.of(hb("学分制学籍管理规定", "第十六条"))),
                List.of("一周"), List.of("重修", "0分", "零分")));
        cases.add(directCase("X08", LAYER_B_CROSS_CHAPTER,
                "本科课程重修要在开课学期第几周申请？重修上课时间和其他课冲突怎么办？重修或补考及格后的课程绩点怎么折算？", null,
                List.of(List.of(hb("本科课程考核管理规定", "第四十七条")),
                        List.of(hb("学分制学籍管理规定", "第二十一条"))),
                List.of("免听", "0绩点"), List.of("第2周", "第二周")));
        cases.add(directCase("X09", LAYER_B_CROSS_CHAPTER,
                "考试作弊受处分后在解除处分前还能申请重修该课程吗？四年级因作弊受留校察看处分在毕业前有没有例外考核机会？", null,
                List.of(List.of(hb("本科课程考核管理规定", "第四十四条"))),
                List.of("四年级", "一次"), List.of("解除处分前", "解除处分")));
        cases.add(directCase("X10", LAYER_B_CROSS_CHAPTER,
                "本科生普通休学、创业休学每次最长可以休几年、累计不能超过几年？休学和应征入伍保留学籍在是否计入最长学习年限上有什么区别？", null,
                List.of(List.of(hb("学分制学籍管理规定", "第三十六条"), hb("学籍异动及学籍信息变更管理办法", "第十三条")),
                        List.of(hb("学分制学籍管理规定", "第六条"), hb("学籍异动及学籍信息变更管理办法", "第十三条"))),
                List.of("1年", "2年", "应征入伍"), List.of()));
        cases.add(directCase("X11", LAYER_B_CROSS_CHAPTER,
                "休学或保留学籍期满申请复学最迟不能超过开学几周？因病休学复学需要哪一级别医院的诊断证明？休学期满逾期不续休会怎么处理？", null,
                List.of(List.of(hb("学分制学籍管理规定", "第三十八条")),
                        List.of(hb("学分制学籍管理规定", "第三十六条"), hb("学籍异动及学籍信息变更管理办法", "第十三条"))),
                List.of("两周", "二级甲等"), List.of("取消", "退学")));
        cases.add(directCase("X12", LAYER_B_CROSS_CHAPTER,
                "本科生转专业后不适应还能退回原专业吗？如果转专业申请学期无故旷考或者报到前受了警告处分，转专业资格会怎么样？", null,
                List.of(List.of(hb("转专业实施细则", "第十四条")),
                        List.of(hb("转专业实施细则", "第十七条"))),
                List.of("取消"), List.of("第一个月", "试读期")));

        return cases;
    }

    private static ExpectedClause hb(String hierarchySubstr, String clauseNo) {
        return new ExpectedClause(HANDBOOK_DOC_FAMILY, "2025.9.2", hierarchySubstr, clauseNo);
    }

    private static ExpectedClause sup(String docFamilyId, String docVersion, String clauseNo) {
        return new ExpectedClause(docFamilyId, docVersion, null, clauseNo);
    }

    private static StressCase clarifyCase(
            String id, String category, String q, String reply, String slotId,
            String querySuffix, String expectedCohortAfterClarify, boolean preLlmConflict,
            List<List<ExpectedClause>> groups, List<String> reqKw, List<String> anyKw) {
        String checkQuery = querySuffix == null ? q : q + " " + querySuffix;
        return new StressCase(id, category, q, reply, slotId,
                null, expectedCohortAfterClarify, true, preLlmConflict, false,
                checkQuery, groups, reqKw, anyKw);
    }

    private static StressCase directCase(
            String id, String category, String q, String cohort,
            List<List<ExpectedClause>> groups, List<String> reqKw, List<String> anyKw) {
        return new StressCase(id, category, q, null, null,
                cohort, cohort, false, false, false,
                q, groups, reqKw, anyKw);
    }

    private static StressCase abstainCase(String id, String q) {
        return new StressCase(id, LAYER_A_ABSTAIN, q, null, null,
                null, null, false, false, true,
                q, List.of(), List.of(), List.of());
    }

    private StressSummary computeSummary(
            List<StressCase> stressSet,
            List<StressRun> runs,
            ResolvedEmbedder resolvedEmbedder,
            String rerankModel,
            String rerankFallbackModel,
            String chatModel,
            HandbookStats handbookStats,
            IngestResult handbookIngest,
            long handbookIngestElapsedMs,
            FullHandbookVectorCacheEmbeddingClient.Stats cacheStats,
            int supplementChunks,
            int totalDbChunks,
            int totalDbEntries,
            int queryEmbeddingTokens,
            PgStorageAndPlans pgDiagnostics
    ) {
        int n = stressSet.size();
        int routingCorrect = 0;
        int nonClarifyCount = 0;
        int overClarifiedCount = 0;
        int conflictExpectedCount = 0;
        int conflictInterceptedZeroLlmCount = 0;
        int clarifyExpectedCount = 0;
        int reRetrievedCount = 0;
        int conflictFalsePositives = 0;

        int ruleBearingCount = 0;
        int recallHitCount = 0;
        int multiClauseCount = 0;
        int multiClauseAllHitCount = 0;
        int recallHitKCount = 0;
        int multiClauseAllHitKCount = 0;
        int totalCohortLeaks = 0;
        int rerankAppliedCount = 0;
        int rerankSecondaryModelCount = 0;
        int rerankDegradedCount = 0;
        int fastAbstainCount = 0;

        int llmCheckedTasks = 0;
        int firstPassPassedTasks = 0;
        int rewriteTriggeredTasks = 0;
        int rewriteSucceededTasks = 0;
        int failSafeTotal = 0;
        int fabricatedCitationsTotal = 0;

        int abstainExpected = 0;
        int abstainPred = 0;
        int abstainTp = 0;
        int passedTotal = 0;

        long sumRetrievalMs = 0L;
        long sumRerankMs = 0L;
        long sumLlmMs = 0L;
        long sumVerifyMs = 0L;
        long sumPromptTokens = 0L;
        long sumCompletionTokens = 0L;
        long sumChatTokens = 0L;
        long sumRerankTokens = 0L;
        List<Double> wallLatencies = new ArrayList<>(n);
        List<Double> retrievalLatencies = new ArrayList<>(n);
        List<Double> rerankLatencies = new ArrayList<>(n);
        List<Double> llmLatencies = new ArrayList<>();

        Map<String, List<StressRun>> byCat = new LinkedHashMap<>();
        for (StressRun r : runs) {
            StressCase sc = r.stressCase();
            byCat.computeIfAbsent(sc.category(), ignored -> new ArrayList<>()).add(r);
            wallLatencies.add(r.wallLatencyMs());
            retrievalLatencies.add((double) r.retrievalMs());
            rerankLatencies.add((double) r.rerankMs());
            if (r.llmMs() > 0L) {
                llmLatencies.add((double) r.llmMs());
            }
            sumRetrievalMs += r.retrievalMs();
            sumRerankMs += r.rerankMs();
            sumLlmMs += r.llmMs();
            sumVerifyMs += r.verifyMs();
            sumPromptTokens += r.promptTokens();
            sumCompletionTokens += r.completionTokens();
            sumChatTokens += r.totalTokens();
            sumRerankTokens += r.rerankTokens();

            if (r.routingPassed()) {
                routingCorrect++;
            }
            if (!sc.expectClarification()) {
                nonClarifyCount++;
                if (r.turn1TriggeredClarification()) {
                    overClarifiedCount++;
                }
            } else {
                clarifyExpectedCount++;
                if (r.reRetrieveEvents() >= 1) {
                    reRetrievedCount++;
                }
            }
            if (sc.expectPreLlmConflictIntercept()) {
                conflictExpectedCount++;
                if (r.turn1TriggeredClarification() && r.turn1ModelAttempts() == 0) {
                    conflictInterceptedZeroLlmCount++;
                }
            }
            if (r.versionConflictFalsePositive()) {
                conflictFalsePositives++;
            }

            if (!sc.expectAbstain()) {
                ruleBearingCount++;
                if (r.retrievalRecallHit()) {
                    recallHitCount++;
                }
                if (r.retrievalRecallHitK()) {
                    recallHitKCount++;
                }
                if (sc.expectedClauseGroups().size() >= 2) {
                    multiClauseCount++;
                    if (r.retrievalAllHit()) {
                        multiClauseAllHitCount++;
                    }
                    if (r.retrievalAllHitK()) {
                        multiClauseAllHitKCount++;
                    }
                }
            }
            if (r.rerankApplied()) {
                rerankAppliedCount++;
            }
            if (r.rerankFallbackReason() != null && r.rerankFallbackReason().startsWith("FALLBACK_MODEL:")) {
                rerankSecondaryModelCount++;
            }
            if (r.rerankDegraded()) {
                rerankDegradedCount++;
            }
            if (sc.expectAbstain()
                    && r.finalSnap().taskStatus() == TaskStatus.RESOLVED
                    && r.finalSnap().result() != null
                    && r.finalSnap().result().coverage() == Coverage.NONE
                    && r.finalSnap().execution().modelAttemptCount() == 0) {
                fastAbstainCount++;
            }
            totalCohortLeaks += r.cohortLeaks();
            fabricatedCitationsTotal += r.fabricatedCitations();

            if (r.finalSnap().execution().modelAttemptCount() > 0) {
                llmCheckedTasks++;
                if (r.firstPassVerified()) {
                    firstPassPassedTasks++;
                }
                if (r.retryEvents() > 0) {
                    rewriteTriggeredTasks++;
                    if (r.finalSnap().taskStatus() == TaskStatus.RESOLVED && r.failSafeEvents() == 0) {
                        rewriteSucceededTasks++;
                    }
                }
            }
            failSafeTotal += r.failSafeEvents();

            boolean predAbstain = r.finalSnap().taskStatus() == TaskStatus.RESOLVED
                    && r.finalSnap().result() != null
                    && r.finalSnap().result().coverage() == Coverage.NONE;
            if (sc.expectAbstain()) {
                abstainExpected++;
            }
            if (predAbstain) {
                abstainPred++;
            }
            if (sc.expectAbstain() && predAbstain) {
                abstainTp++;
            }
            if (r.casePassed()) {
                passedTotal++;
            }
        }

        double abstainPrecision = abstainPred == 0 ? 1.0 : round4((double) abstainTp / abstainPred);
        double abstainRecall = abstainExpected == 0 ? 1.0 : round4((double) abstainTp / abstainExpected);
        double abstainF1 = (abstainPrecision + abstainRecall) == 0.0
                ? 0.0
                : round4((2.0 * abstainPrecision * abstainRecall) / (abstainPrecision + abstainRecall));

        Map<String, Map<String, Object>> categoryStats = new LinkedHashMap<>();
        byCat.forEach((cat, list) -> {
            int cn = list.size();
            long cPass = list.stream().filter(StressRun::casePassed).count();
            long cRoute = list.stream().filter(StressRun::routingPassed).count();
            long cRecall = list.stream().filter(r -> !r.stressCase().expectAbstain() && r.retrievalRecallHit()).count();
            long cRule = list.stream().filter(r -> !r.stressCase().expectAbstain()).count();
            Map<String, Object> cm = new LinkedHashMap<>();
            cm.put("sample_size", cn);
            cm.put("pass_at_1", round4((double) cPass / cn));
            cm.put("routing_accuracy", round4((double) cRoute / cn));
            if (cRule > 0) {
                cm.put("recall_at_5", round4((double) cRecall / cRule));
            }
            categoryStats.put(cat, cm);
        });

        List<StressRun> layerARuns = runs.stream().filter(r -> !LAYER_B_CROSS_CHAPTER.equals(r.stressCase().category())).toList();
        List<StressRun> layerBRuns = runs.stream().filter(r -> LAYER_B_CROSS_CHAPTER.equals(r.stressCase().category())).toList();
        double layerAPass = layerARuns.isEmpty() ? 1.0
                : round4((double) layerARuns.stream().filter(StressRun::casePassed).count() / layerARuns.size());
        double layerBPass = layerBRuns.isEmpty() ? 1.0
                : round4((double) layerBRuns.stream().filter(StressRun::casePassed).count() / layerBRuns.size());
        double layerAWallP95Ms = percentile(layerARuns.stream().map(StressRun::wallLatencyMs).toList(), 95);
        double layerBWallP95Ms = percentile(layerBRuns.stream().map(StressRun::wallLatencyMs).toList(), 95);

        return new StressSummary(
                n,
                handbookStats,
                handbookIngest,
                handbookIngestElapsedMs,
                cacheStats,
                supplementChunks,
                totalDbChunks,
                totalDbEntries,
                resolvedEmbedder.actualModel(),
                resolvedEmbedder.fallbackNote(),
                rerankModel,
                rerankFallbackModel,
                chatModel,
                queryEmbeddingTokens,
                pgDiagnostics,
                round4((double) routingCorrect / n),
                nonClarifyCount == 0 ? 0.0 : round4((double) overClarifiedCount / nonClarifyCount),
                conflictExpectedCount == 0 ? 1.0 : round4((double) conflictInterceptedZeroLlmCount / conflictExpectedCount),
                clarifyExpectedCount == 0 ? 1.0 : round4((double) reRetrievedCount / clarifyExpectedCount),
                conflictFalsePositives,
                ruleBearingCount == 0 ? 1.0 : round4((double) recallHitCount / ruleBearingCount),
                multiClauseCount == 0 ? 1.0 : round4((double) multiClauseAllHitCount / multiClauseCount),
                ruleBearingCount == 0 ? 1.0 : round4((double) recallHitKCount / ruleBearingCount),
                multiClauseCount == 0 ? 1.0 : round4((double) multiClauseAllHitKCount / multiClauseCount),
                rerankAppliedCount,
                rerankSecondaryModelCount,
                rerankDegradedCount,
                totalCohortLeaks,
                llmCheckedTasks == 0 ? 1.0 : round4((double) firstPassPassedTasks / llmCheckedTasks),
                rewriteTriggeredTasks,
                rewriteTriggeredTasks == 0 ? 1.0 : round4((double) rewriteSucceededTasks / rewriteTriggeredTasks),
                failSafeTotal,
                fabricatedCitationsTotal,
                abstainPrecision,
                abstainRecall,
                abstainF1,
                fastAbstainCount,
                round4((double) passedTotal / n),
                layerAPass,
                layerBPass,
                percentile(wallLatencies, 50),
                percentile(wallLatencies, 95),
                layerAWallP95Ms,
                layerBWallP95Ms,
                percentile(retrievalLatencies, 50),
                percentile(retrievalLatencies, 95),
                percentile(rerankLatencies, 50),
                percentile(rerankLatencies, 95),
                percentile(llmLatencies, 50),
                percentile(llmLatencies, 95),
                round2((double) sumRetrievalMs / n),
                round2((double) sumRerankMs / n),
                round2((double) sumLlmMs / n),
                round2((double) sumVerifyMs / n),
                sumPromptTokens,
                sumCompletionTokens,
                sumChatTokens,
                sumRerankTokens,
                categoryStats
        );
    }

    private void writeArtifacts(
            Path outputDir,
            List<StressCase> stressSet,
            List<StressRun> runs,
            StressSummary s
    ) throws IOException {
        writeJson(outputDir.resolve("stress_queries.json"), Map.of(
                "schemaVersion", 1,
                "sample_size", stressSet.size(),
                "handbook_sha256", s.handbookStats().sourceSha256(),
                "cases", stressSet.stream().map(StressCase::toJsonMap).toList()));

        Map<String, Object> ingestionStats = new LinkedHashMap<>();
        ingestionStats.put("handbook_pdf_sha256", s.handbookStats().sourceSha256());
        ingestionStats.put("handbook_total_chunks", s.handbookStats().totalChunks());
        ingestionStats.put("handbook_parent_chunks", s.handbookStats().parentChunks());
        ingestionStats.put("handbook_child_chunks", s.handbookStats().childChunks());
        ingestionStats.put("handbook_leaf_indexed_entries", s.handbookIngest().indexedEntries());
        ingestionStats.put("handbook_distinct_parts", s.handbookStats().distinctParts());
        ingestionStats.put("handbook_distinct_chapters", s.handbookStats().distinctChapters());
        ingestionStats.put("handbook_distinct_sections", s.handbookStats().distinctSections());
        ingestionStats.put("handbook_max_chunk_length", s.handbookStats().maxChunkLength());
        ingestionStats.put("handbook_ingest_elapsed_ms", s.handbookIngestElapsedMs());
        ingestionStats.put("embedding_batch_size", s.cacheStats().batchSize());
        ingestionStats.put("embedding_api_batches", s.cacheStats().apiBatches());
        ingestionStats.put("handbook_embedding_total_tokens", s.cacheStats().totalEmbeddingTokens());
        ingestionStats.put("handbook_embedding_api_elapsed_ms", s.cacheStats().embeddingElapsedMs());
        ingestionStats.put("vector_cache_reused", s.cacheStats().cacheReused());
        ingestionStats.put("cohort_supplement_chunks", s.supplementChunks());
        ingestionStats.put("total_db_chunks", s.totalDbChunks());
        ingestionStats.put("total_db_indexed_entries", s.totalDbEntries());

        Map<String, Object> pgStorage = new LinkedHashMap<>();
        pgStorage.put("knowledge_chunk_total_bytes", s.pgDiagnostics().chunkTotalBytes());
        pgStorage.put("knowledge_chunk_table_bytes", s.pgDiagnostics().chunkTableBytes());
        pgStorage.put("retrieval_index_entry_total_bytes", s.pgDiagnostics().entryTotalBytes());
        pgStorage.put("retrieval_index_entry_table_bytes", s.pgDiagnostics().entryTableBytes());
        pgStorage.put("hnsw_index_bytes", s.pgDiagnostics().hnswIndexBytes());
        pgStorage.put("lexical_tsv_gin_bytes", s.pgDiagnostics().lexicalTsvGinBytes());
        pgStorage.put("trgm_gin_bytes", s.pgDiagnostics().trgmGinBytes());
        pgStorage.put("vector_default_explain", s.pgDiagnostics().vectorDefaultPlan());
        pgStorage.put("vector_forced_hnsw_explain", s.pgDiagnostics().vectorForcedPlan());
        pgStorage.put("lexical_default_explain", s.pgDiagnostics().lexicalDefaultPlan());
        pgStorage.put("lexical_forced_gin_explain", s.pgDiagnostics().lexicalForcedPlan());

        Map<String, Object> metrics = new LinkedHashMap<>();
        metrics.put("schemaVersion", 1);
        metrics.put("topic", "pr04-full-handbook-stress");
        metrics.put("generated_at", Instant.now().toString());
        metrics.put("verification_level", VERIFICATION_LEVEL);
        metrics.put("postgres_image", "pgvector/pgvector:0.8.6-pg16-bookworm");
        metrics.put("postgres_version", postgresVersion);
        metrics.put("embedding_mode", s.embeddingModel());
        if (s.embeddingFallbackNote() != null) {
            metrics.put("embedding_fallback_note", s.embeddingFallbackNote());
        }
        metrics.put("rerank_model", s.rerankModel());
        metrics.put("rerank_primary_model", s.rerankModel());
        metrics.put("rerank_fallback_model", s.rerankFallbackModel());
        metrics.put("chat_model", s.chatModel());
        metrics.put("chat_temperature", 0.0);
        metrics.put("candidate_limit", HybridOnlinePipelineConfig.DEFAULT_CANDIDATE_LIMIT);
        metrics.put("top_k", HybridOnlinePipelineConfig.DEFAULT_TOP_K);
        metrics.put("sample_size", s.sampleSize());
        metrics.put("full_handbook_ingestion", ingestionStats);
        metrics.put("pg16_storage_and_plans", pgStorage);

        metrics.put("routing_layer", Map.of(
                "clarification_routing_accuracy", s.clarificationRoutingAccuracy(),
                "over_clarification_rate", s.overClarificationRate(),
                "pre_llm_conflict_interception_rate", s.preLlmConflictInterceptionRate(),
                "re_retrieve_execution_rate", s.reRetrieveExecutionRate(),
                "version_conflict_false_positive_count", s.versionConflictFalsePositiveCount()));
        Map<String, Object> retrievalLayer = new LinkedHashMap<>();
        retrievalLayer.put("recall_at_5", s.recallAt5());
        retrievalLayer.put("multi_clause_all_hit_recall_at_5", s.multiClauseAllHitRecallAt5());
        retrievalLayer.put("recall_at_k", s.recallAtK());
        retrievalLayer.put("multi_clause_all_hit_recall_at_k", s.multiClauseAllHitRecallAtK());
        retrievalLayer.put("rerank_applied_count", s.rerankAppliedCount());
        retrievalLayer.put("rerank_secondary_model_count", s.rerankSecondaryModelCount());
        retrievalLayer.put("rerank_degraded_count", s.rerankDegradedCount());
        retrievalLayer.put("cross_cohort_leak_count", s.crossCohortLeakCount());
        metrics.put("retrieval_layer", retrievalLayer);
        metrics.put("verification_layer", Map.of(
                "layer1_first_pass_precision", s.layer1FirstPassPrecision(),
                "rewrite_triggered_count", s.rewriteTriggeredCount(),
                "rewrite_fix_rate", s.rewriteFixRate(),
                "fail_safe_degradation_count", s.failSafeCount(),
                "fabricated_citation_count", s.fabricatedCitationCount()));
        Map<String, Object> decisionLayer = new LinkedHashMap<>();
        decisionLayer.put("abstention_precision", s.abstentionPrecision());
        decisionLayer.put("abstention_recall", s.abstentionRecall());
        decisionLayer.put("abstention_f1", s.abstentionF1());
        decisionLayer.put("fast_abstain_count", s.fastAbstainCount());
        decisionLayer.put("pass_at_1", s.passAt1());
        decisionLayer.put("layer_a_regression_pass_at_1", s.layerAPassAt1());
        decisionLayer.put("layer_b_cross_chapter_pass_at_1", s.layerBPassAt1());
        metrics.put("decision_layer", decisionLayer);

        Map<String, Object> perf = new LinkedHashMap<>();
        perf.put("wall_latency_p50_ms", s.wallLatencyP50Ms());
        perf.put("wall_latency_p95_ms", s.wallLatencyP95Ms());
        perf.put("layer_a_wall_p95_ms", s.layerAWallP95Ms());
        perf.put("layer_b_wall_p95_ms", s.layerBWallP95Ms());
        perf.put("retrieval_p50_ms", s.retrievalP50Ms());
        perf.put("retrieval_p95_ms", s.retrievalP95Ms());
        perf.put("rerank_p50_ms", s.rerankP50Ms());
        perf.put("rerank_p95_ms", s.rerankP95Ms());
        perf.put("llm_p50_ms", s.llmP50Ms());
        perf.put("llm_p95_ms", s.llmP95Ms());
        perf.put("avg_retrieval_ms", s.avgRetrievalMs());
        perf.put("avg_rerank_ms", s.avgRerankMs());
        perf.put("avg_llm_ms", s.avgLlmMs());
        perf.put("avg_verify_ms", s.avgVerifyMs());
        perf.put("chat_prompt_tokens", s.sumPromptTokens());
        perf.put("chat_completion_tokens", s.sumCompletionTokens());
        perf.put("chat_total_tokens", s.sumChatTokens());
        perf.put("query_embedding_total_tokens", s.queryEmbeddingTokens());
        perf.put("query_rerank_total_tokens", s.sumRerankTokens());
        perf.put("query_grand_total_tokens", s.sumChatTokens() + s.queryEmbeddingTokens() + s.sumRerankTokens());
        perf.put("handbook_ingest_embedding_tokens", s.cacheStats().totalEmbeddingTokens());
        metrics.put("performance_and_cost", perf);
        metrics.put("category_breakdown", s.categoryBreakdown());

        Map<String, Object> afterTuning = buildComparisonEntry(
                "pr04_after_tuning", VERIFICATION_LEVEL, s.sampleSize(),
                s.handbookStats().totalChunks(), s.totalDbEntries(),
                s.clarificationRoutingAccuracy(), s.overClarificationRate(),
                s.recallAt5(), s.multiClauseAllHitRecallAt5(),
                s.layer1FirstPassPrecision(), s.abstentionF1(),
                s.passAt1(), s.layerAPassAt1(), s.layerBPassAt1(),
                s.fabricatedCitationCount(), s.crossCohortLeakCount(),
                s.rerankDegradedCount(), s.rerankSecondaryModelCount(),
                s.wallLatencyP50Ms(), s.wallLatencyP95Ms());
        afterTuning.put("top_k", HybridOnlinePipelineConfig.DEFAULT_TOP_K);
        afterTuning.put("recall_at_k", s.recallAtK());
        afterTuning.put("multi_clause_all_hit_recall_at_k", s.multiClauseAllHitRecallAtK());

        Map<String, Object> beforeBaseline = null;
        Path baselineMetricsPath = repoRoot.resolve(
                "knowledge/target/ablation-evidence/pr04-full-handbook-stress-baseline/metrics.json");
        if (Files.isRegularFile(baselineMetricsPath)) {
            JsonNode baseNode = JSON.readTree(Files.readString(baselineMetricsPath, StandardCharsets.UTF_8));
            beforeBaseline = extractSummaryEntry("pr04_baseline_before_tuning", baseNode);
            metrics.put("baseline", beforeBaseline);
        }

        Map<String, Object> pr3Controlled = null;
        Path pr03MetricsPath = repoRoot.resolve("docs/engineering-ledger/evidence/pr03-online-eval/metrics.json");
        if (Files.isRegularFile(pr03MetricsPath)) {
            JsonNode pr3 = JSON.readTree(Files.readString(pr03MetricsPath, StandardCharsets.UTF_8));
            Map<String, Object> entry = new LinkedHashMap<>();
            entry.put("group_id", "pr03_controlled_7_docs");
            entry.put("verification_level", pr3.path("verification_level").asText("REAL_PG16 + REAL_ONLINE_API"));
            entry.put("sample_size", pr3.path("sample_size").asInt(38));
            entry.put("handbook_chunks", 7);
            entry.put("db_indexed_entries", 268);
            entry.put("clarification_routing_accuracy",
                    pr3.path("routing_layer").path("clarification_routing_accuracy").asDouble());
            entry.put("over_clarification_rate",
                    pr3.path("routing_layer").path("over_clarification_rate").asDouble());
            entry.put("recall_at_5", pr3.path("retrieval_layer").path("recall_at_5").asDouble());
            entry.put("multi_clause_all_hit_recall_at_5",
                    pr3.path("retrieval_layer").path("multi_clause_all_hit_recall_at_5").asDouble());
            entry.put("layer1_first_pass_precision",
                    pr3.path("verification_layer").path("layer1_first_pass_precision").asDouble());
            entry.put("abstention_f1", pr3.path("decision_layer").path("abstention_f1").asDouble());
            entry.put("pass_at_1", pr3.path("decision_layer").path("pass_at_1").asDouble());
            entry.put("wall_latency_p50_ms", pr3.path("performance_and_cost").path("wall_latency_p50_ms").asDouble());
            entry.put("wall_latency_p95_ms", pr3.path("performance_and_cost").path("wall_latency_p95_ms").asDouble());
            pr3Controlled = entry;
            if (!metrics.containsKey("baseline")) {
                metrics.put("baseline", pr3Controlled);
            }
        } else if (!metrics.containsKey("baseline")) {
            metrics.put("baseline", Map.of("group_id", "pr03_controlled_7_docs", "verification_level", "MISSING"));
        }

        metrics.put("candidates", Map.of("after_tuning", afterTuning));

        Map<String, Object> comparison = new LinkedHashMap<>();
        if (pr3Controlled != null) {
            comparison.put("pr03_controlled_7_docs", pr3Controlled);
        }
        if (beforeBaseline != null) {
            comparison.put("pr04_before_tuning", beforeBaseline);
        }
        comparison.put("pr04_after_tuning", afterTuning);
        metrics.put("comparison_vs_pr3_controlled", comparison);

        writeJson(outputDir.resolve("metrics.json"), metrics);

        List<Map<String, Object>> caseRows = new ArrayList<>(runs.size());
        for (StressRun r : runs) {
            caseRows.add(r.toJsonMap());
        }
        writeJson(outputDir.resolve("cases.json"), Map.of(
                "schemaVersion", 1,
                "verification_level", VERIFICATION_LEVEL,
                "sample_size", runs.size(),
                "cases", caseRows));

        Files.writeString(
                outputDir.resolve("report.md"),
                buildDraftReport(s, runs, pr3Controlled, beforeBaseline),
                StandardCharsets.UTF_8);
    }

    private static Map<String, Object> extractSummaryEntry(String groupId, JsonNode node) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("group_id", groupId);
        m.put("verification_level", node.path("verification_level").asText("REAL_PG16 + REAL_ONLINE_API"));
        m.put("sample_size", node.path("sample_size").asInt());
        m.put("handbook_chunks", node.path("full_handbook_ingestion").path("handbook_total_chunks").asInt());
        m.put("db_indexed_entries", node.path("full_handbook_ingestion").path("total_db_indexed_entries").asInt());
        m.put("candidate_limit", node.path("candidate_limit").asInt(20));
        m.put("clarification_routing_accuracy",
                node.path("routing_layer").path("clarification_routing_accuracy").asDouble());
        m.put("over_clarification_rate", node.path("routing_layer").path("over_clarification_rate").asDouble());
        m.put("recall_at_5", node.path("retrieval_layer").path("recall_at_5").asDouble());
        m.put("multi_clause_all_hit_recall_at_5",
                node.path("retrieval_layer").path("multi_clause_all_hit_recall_at_5").asDouble());
        m.put("layer1_first_pass_precision",
                node.path("verification_layer").path("layer1_first_pass_precision").asDouble());
        m.put("abstention_f1", node.path("decision_layer").path("abstention_f1").asDouble());
        m.put("pass_at_1", node.path("decision_layer").path("pass_at_1").asDouble());
        m.put("layer_a_regression_pass_at_1",
                node.path("decision_layer").path("layer_a_regression_pass_at_1").asDouble());
        m.put("layer_b_cross_chapter_pass_at_1",
                node.path("decision_layer").path("layer_b_cross_chapter_pass_at_1").asDouble());
        m.put("fabricated_citation_count", node.path("verification_layer").path("fabricated_citation_count").asInt());
        m.put("cross_cohort_leak_count", node.path("retrieval_layer").path("cross_cohort_leak_count").asInt());
        m.put("rerank_degraded_count", node.path("retrieval_layer").path("rerank_degraded_count").asInt());
        m.put("wall_latency_p50_ms", node.path("performance_and_cost").path("wall_latency_p50_ms").asDouble());
        m.put("wall_latency_p95_ms", node.path("performance_and_cost").path("wall_latency_p95_ms").asDouble());
        return m;
    }

    private static Map<String, Object> buildComparisonEntry(
            String groupId, String verificationLevel, int sampleSize, int handbookChunks, int dbIndexedEntries,
            double routingAcc, double overClarify, double recallAt5, double allHitAt5, double firstPassPrec,
            double abstainF1, double passAt1, double layerAPass, double layerBPass,
            int fabricated, int cohortLeaks, int rerankDegraded, int rerankSecondary,
            double p50Ms, double p95Ms) {
        Map<String, Object> m = new LinkedHashMap<>();
        m.put("group_id", groupId);
        m.put("verification_level", verificationLevel);
        m.put("sample_size", sampleSize);
        m.put("handbook_chunks", handbookChunks);
        m.put("db_indexed_entries", dbIndexedEntries);
        m.put("candidate_limit", HybridOnlinePipelineConfig.DEFAULT_CANDIDATE_LIMIT);
        m.put("clarification_routing_accuracy", routingAcc);
        m.put("over_clarification_rate", overClarify);
        m.put("recall_at_5", recallAt5);
        m.put("multi_clause_all_hit_recall_at_5", allHitAt5);
        m.put("layer1_first_pass_precision", firstPassPrec);
        m.put("abstention_f1", abstainF1);
        m.put("pass_at_1", passAt1);
        m.put("layer_a_regression_pass_at_1", layerAPass);
        m.put("layer_b_cross_chapter_pass_at_1", layerBPass);
        m.put("fabricated_citation_count", fabricated);
        m.put("cross_cohort_leak_count", cohortLeaks);
        m.put("rerank_degraded_count", rerankDegraded);
        m.put("rerank_secondary_model_count", rerankSecondary);
        m.put("wall_latency_p50_ms", p50Ms);
        m.put("wall_latency_p95_ms", p95Ms);
        return m;
    }

    private static String buildDraftReport(
            StressSummary s,
            List<StressRun> runs,
            Map<String, Object> pr3Controlled,
            Map<String, Object> beforeBaseline
    ) {
        StringBuilder sb = new StringBuilder();
        sb.append("# PR 4 整本 2025 学生手册（1,281 条）全量噪声压测初稿\n\n");
        sb.append("- **验证级别**：`").append(VERIFICATION_LEVEL).append("`\n");
        sb.append("- **模型配置**：Embedding=`").append(s.embeddingModel()).append("`（1024 维）、Rerank 主=`")
                .append(s.rerankModel()).append("` / 备=`").append(s.rerankFallbackModel()).append("`、Chat=`")
                .append(s.chatModel()).append("`（`temperature=0`）\n");
        sb.append("- **全量入库**：`").append(s.handbookStats().totalChunks()).append("` 条手册切片（PARENT=")
                .append(s.handbookStats().parentChunks()).append(" / CHILD=").append(s.handbookStats().childChunks())
                .append(" / 叶子向量=").append(s.handbookIngest().indexedEntries()).append("），另含 `")
                .append(s.supplementChunks()).append("` 条跨年级对照补充切片（DB 总切片 `").append(s.totalDbChunks())
                .append("` / 总向量 `").append(s.totalDbEntries()).append("`）\n");
        sb.append("- **指标概览**：Pass@1=`").append(String.format(Locale.ROOT, "%.4f", s.passAt1()))
                .append("`（Layer A=`").append(String.format(Locale.ROOT, "%.4f", s.layerAPassAt1()))
                .append("`, Layer B=`").append(String.format(Locale.ROOT, "%.4f", s.layerBPassAt1()))
                .append("`），Routing=`").append(String.format(Locale.ROOT, "%.4f", s.clarificationRoutingAccuracy()))
                .append("`，Recall@5=`").append(String.format(Locale.ROOT, "%.4f", s.recallAt5()))
                .append("`，All-Hit@5=`").append(String.format(Locale.ROOT, "%.4f", s.multiClauseAllHitRecallAt5()))
                .append("`，Recall@").append(HybridOnlinePipelineConfig.DEFAULT_TOP_K).append("=`")
                .append(String.format(Locale.ROOT, "%.4f", s.recallAtK()))
                .append("`，All-Hit@").append(HybridOnlinePipelineConfig.DEFAULT_TOP_K).append("=`")
                .append(String.format(Locale.ROOT, "%.4f", s.multiClauseAllHitRecallAtK()))
                .append("`，Over-Clarification=`").append(String.format(Locale.ROOT, "%.4f", s.overClarificationRate()))
                .append("`，Abstain F1=`").append(String.format(Locale.ROOT, "%.4f", s.abstentionF1()))
                .append("`（FastAbstain=`").append(s.fastAbstainCount()).append("`），Rerank 备选切换=`")
                .append(s.rerankSecondaryModelCount()).append("` / RRF 降级=`").append(s.rerankDegradedCount())
                .append("`，P50=`").append(String.format(Locale.ROOT, "%.2f", s.wallLatencyP50Ms()))
                .append(" ms`，P95=`").append(String.format(Locale.ROOT, "%.2f", s.wallLatencyP95Ms()))
                .append(" ms`（LayerA P95=`").append(String.format(Locale.ROOT, "%.2f", s.layerAWallP95Ms()))
                .append(" ms` / LayerB P95=`").append(String.format(Locale.ROOT, "%.2f", s.layerBWallP95Ms()))
                .append(" ms`），Fabricated=`").append(s.fabricatedCitationCount())
                .append("`，CohortLeaks=`").append(s.crossCohortLeakCount()).append("`\n\n");

        if (pr3Controlled != null || beforeBaseline != null) {
            sb.append("## 对照基线（PR 3 受控库 vs PR 4 调优前 vs PR 4 调优后）\n\n");
            sb.append("| 指标 | PR 3 受控库 (7 文档 / 268 向量) | PR 4 调优前 (1,281 切片) | PR 4 调优后 (1,281 切片) |\n");
            sb.append("| --- | ---: | ---: | ---: |\n");
            appendCompareRow(sb, "Pass@1", pr3Controlled, beforeBaseline, "pass_at_1",
                    String.format(Locale.ROOT, "%.4f", s.passAt1()));
            appendCompareRow(sb, "Clarification Routing", pr3Controlled, beforeBaseline, "clarification_routing_accuracy",
                    String.format(Locale.ROOT, "%.4f", s.clarificationRoutingAccuracy()));
            appendCompareRow(sb, "Recall@5", pr3Controlled, beforeBaseline, "recall_at_5",
                    String.format(Locale.ROOT, "%.4f", s.recallAt5()));
            appendCompareRow(sb, "Multi-Clause All-Hit@5", pr3Controlled, beforeBaseline, "multi_clause_all_hit_recall_at_5",
                    String.format(Locale.ROOT, "%.4f", s.multiClauseAllHitRecallAt5()));
            appendCompareRow(sb, "Layer1 First-Pass Prec", pr3Controlled, beforeBaseline, "layer1_first_pass_precision",
                    String.format(Locale.ROOT, "%.4f", s.layer1FirstPassPrecision()));
            appendCompareRow(sb, "Abstention F1", pr3Controlled, beforeBaseline, "abstention_f1",
                    String.format(Locale.ROOT, "%.4f", s.abstentionF1()));
            appendCompareRow(sb, "Wall P50 (ms)", pr3Controlled, beforeBaseline, "wall_latency_p50_ms",
                    String.format(Locale.ROOT, "%.2f", s.wallLatencyP50Ms()));
            appendCompareRow(sb, "Wall P95 (ms)", pr3Controlled, beforeBaseline, "wall_latency_p95_ms",
                    String.format(Locale.ROOT, "%.2f", s.wallLatencyP95Ms()));
            sb.append('\n');
        }

        sb.append("## 未通过或有重写/降级样本\n\n");
        List<StressRun> notable = runs.stream()
                .filter(r -> !r.casePassed() || r.retryEvents() > 0 || r.failSafeEvents() > 0
                        || r.rerankDegraded() || r.versionConflictFalsePositive() || !r.retrievalAllHit())
                .toList();
        if (notable.isEmpty()) {
            sb.append("- 全部 32 题一次通过。\n");
        } else {
            for (StressRun r : notable) {
                sb.append(String.format("- **`%s`**（`%s`）：passed=%s, routing=%s, decision=%s, recall=%s, allHit=%s, "
                                + "turn1=%s, retries=%d, failSafe=%d, rerankDegraded=%s, conflictFP=%s, wallMs=%.2f\n",
                        r.stressCase().id(), r.stressCase().category(), r.casePassed(), r.routingPassed(),
                        r.decisionPassed(), r.retrievalRecallHit(), r.retrievalAllHit(),
                        r.firstSnap().taskStatus(), r.retryEvents(), r.failSafeEvents(),
                        r.rerankDegraded(), r.versionConflictFalsePositive(), r.wallLatencyMs()));
            }
        }
        return sb.toString();
    }

    private static void appendCompareRow(
            StringBuilder sb, String label,
            Map<String, Object> pr3, Map<String, Object> before,
            String key, String afterVal) {
        String pr3Val = formatMapNum(pr3, key);
        String beforeVal = formatMapNum(before, key);
        sb.append("| ").append(label).append(" | ").append(pr3Val).append(" | ")
                .append(beforeVal).append(" | ").append(afterVal).append(" |\n");
    }

    private static String formatMapNum(Map<String, Object> map, String key) {
        if (map == null || !map.containsKey(key) || map.get(key) == null) {
            return "N/A";
        }
        Object v = map.get(key);
        if (v instanceof Number num) {
            return key.endsWith("_ms")
                    ? String.format(Locale.ROOT, "%.2f", num.doubleValue())
                    : String.format(Locale.ROOT, "%.4f", num.doubleValue());
        }
        return String.valueOf(v);
    }

    private ResolvedEmbedder resolveOnlineEmbeddingClient() {
        String requested = System.getProperty("zhku.dashscope.embedding.model", DashScopeEmbeddingConfig.DEFAULT_MODEL);
        DashScopeEmbeddingConfig cfg = new DashScopeEmbeddingConfig(
                DashScopeEmbeddingConfig.DEFAULT_ENDPOINT,
                requested,
                DashScopeEmbeddingConfig.DEFAULT_DIMENSIONS,
                DashScopeEmbeddingConfig.DEFAULT_API_KEY_ENV_VAR,
                10,
                DashScopeEmbeddingConfig.DEFAULT_CONNECT_TIMEOUT,
                Duration.ofSeconds(30),
                5);
        DashScopeHttpEmbeddingClient primary = new DashScopeHttpEmbeddingClient(cfg);
        try {
            primary.embed("学生手册选修课程学分规定");
            return new ResolvedEmbedder(primary, requested, null);
        } catch (RetrieverUnavailableException unsupported) {
            String msg = unsupported.getMessage() == null ? "" : unsupported.getMessage();
            if (!DashScopeEmbeddingConfig.FALLBACK_MODEL.equals(requested)
                    && (msg.contains("status=400") || msg.contains("status=404") || msg.contains("Model"))) {
                DashScopeHttpEmbeddingClient fallback = new DashScopeHttpEmbeddingClient(
                        cfg.withModel(DashScopeEmbeddingConfig.FALLBACK_MODEL));
                fallback.embed("学生手册选修课程学分规定");
                String note = "请求模型 " + requested + " 返回接口未开放/不可用（" + msg
                        + "），按授权回退使用 " + DashScopeEmbeddingConfig.FALLBACK_MODEL;
                return new ResolvedEmbedder(fallback, DashScopeEmbeddingConfig.FALLBACK_MODEL, note);
            }
            throw unsupported;
        }
    }

    private void cleanKnowledgeTables() {
        jdbc.update("DELETE FROM task_audit_events");
        jdbc.update("DELETE FROM rule_agent_task_idempotency");
        jdbc.update("DELETE FROM rule_agent_task");
        jdbc.update("DELETE FROM citation_audit");
        jdbc.update("DELETE FROM retrieval_index_entry");
        jdbc.update("DELETE FROM retrieval_index_run");
        jdbc.update("DELETE FROM knowledge_chunk");
        jdbc.update("DELETE FROM knowledge_source");
        jdbc.update("DELETE FROM embedding_profile");
    }

    private void runAnalyze() {
        jdbc.execute("ANALYZE knowledge_source");
        jdbc.execute("ANALYZE knowledge_chunk");
        jdbc.execute("ANALYZE retrieval_index_entry");
    }

    private static Path locateRepoRoot() {
        Path current = Path.of("").toAbsolutePath().normalize();
        for (int i = 0; i < 6 && current != null; i++) {
            if (Files.isRegularFile(current.resolve("AGENTS.md"))
                    && Files.isDirectory(current.resolve("docs"))) {
                return current;
            }
            current = current.getParent();
        }
        throw new IllegalStateException("未能定位仓库根目录");
    }

    private static Path resolveOutputDir() {
        if (Boolean.parseBoolean(System.getProperty(WRITE_LEDGER_PROPERTY, "false"))) {
            return repoRoot.resolve("docs/engineering-ledger/evidence/pr04-full-handbook-stress");
        }
        return repoRoot.resolve("knowledge/target/ablation-evidence/pr04-full-handbook-stress");
    }

    private static void writeJson(Path path, Object payload) throws IOException {
        String text = JSON.writeValueAsString(payload).replace("\r\n", "\n") + "\n";
        Files.writeString(path, text, StandardCharsets.UTF_8);
    }

    private static String sha256Text(String content) {
        return sha256Bytes(content.getBytes(StandardCharsets.UTF_8));
    }

    private static String sha256Bytes(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException("缺少 SHA-256", e);
        }
    }

    private static double percentile(List<Double> values, int p) {
        if (values.isEmpty()) {
            return 0.0;
        }
        List<Double> sorted = new ArrayList<>(values);
        Collections.sort(sorted);
        int idx = (int) Math.ceil((p / 100.0) * sorted.size()) - 1;
        idx = Math.max(0, Math.min(idx, sorted.size() - 1));
        return round2(sorted.get(idx));
    }

    private static double round2(double v) {
        return Math.round(v * 100.0) / 100.0;
    }

    private static double round4(double v) {
        return Math.round(v * 10000.0) / 10000.0;
    }

    private record ResolvedEmbedder(DashScopeHttpEmbeddingClient client, String actualModel, String fallbackNote) {
    }

    private record SupplementDoc(
            String docFamilyId, String docVersion, String title,
            List<String> applicableCohorts, EffectiveStatus effectiveStatus, String rawText) {
    }

    private record HandbookStats(
            String sourceSha256, int totalChunks, int parentChunks, int childChunks,
            int distinctParts, int distinctChapters, int distinctSections, int maxChunkLength) {
    }

    private record PgStorageAndPlans(
            long chunkTotalBytes, long chunkTableBytes, long entryTotalBytes, long entryTableBytes,
            long hnswIndexBytes, long lexicalTsvGinBytes, long trgmGinBytes,
            String vectorDefaultPlan, String vectorForcedPlan,
            String lexicalDefaultPlan, String lexicalForcedPlan, String lexicalPlanCombined) {
    }

    private record PersistedCandidate(
            UUID chunkId,
            String docFamilyId,
            String docVersion,
            String clauseNo,
            String hierarchyPath,
            Double rerankScore,
            double rrfScore,
            Integer vectorRank,
            Integer lexicalRank,
            Double cosineDistance,
            Double lexicalScore,
            boolean adopted) {
        static PersistedCandidate fromPassage(RulePassage p) {
            return new PersistedCandidate(
                    p.chunkId(), p.docFamilyId(), p.docVersion(), p.clauseNo(), p.hierarchyPath(),
                    p.rerankScore(), p.rrfScore(), p.vectorRank(), p.lexicalRank(), null, null, false);
        }
    }

    private record ExpectedClause(String docFamilyId, String docVersion, String hierarchySubstr, String clauseNo) {
        boolean matches(PersistedCandidate p) {
            if (!docFamilyId.equals(p.docFamilyId())) {
                return false;
            }
            if (docVersion != null && !docVersion.equals(p.docVersion())) {
                return false;
            }
            if (hierarchySubstr != null
                    && (p.hierarchyPath() == null || !p.hierarchyPath().contains(hierarchySubstr))) {
                return false;
            }
            return clauseNo.equals(p.clauseNo());
        }

        Map<String, Object> toMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("doc_family_id", docFamilyId);
            m.put("doc_version", docVersion);
            if (hierarchySubstr != null) {
                m.put("hierarchy_contains", hierarchySubstr);
            }
            m.put("clause_no", clauseNo);
            return m;
        }
    }

    private record StressCase(
            String id, String category,
            String initialQuestion, String clarificationReply, String expectedSlotId,
            String declaredCohortFilter, String expectedCohortAfterClarify,
            boolean expectClarification, boolean expectPreLlmConflictIntercept, boolean expectAbstain,
            String retrievalCheckQuery, List<List<ExpectedClause>> expectedClauseGroups,
            List<String> requiredAnswerKeywords, List<String> requiredAnyKeywords) {

        Map<String, Object> toJsonMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("category", category);
            m.put("initial_question", initialQuestion);
            m.put("clarification_reply", clarificationReply);
            m.put("expected_slot_id", expectedSlotId);
            m.put("declared_cohort", declaredCohortFilter);
            m.put("expect_clarification", expectClarification);
            m.put("expect_pre_llm_conflict", expectPreLlmConflictIntercept);
            m.put("expect_abstain", expectAbstain);
            m.put("expected_clause_groups", expectedClauseGroups.stream()
                    .map(group -> group.stream().map(ExpectedClause::toMap).toList())
                    .toList());
            return m;
        }
    }

    private record StressRun(
            StressCase stressCase, TaskSnapshot firstSnap, TaskSnapshot finalSnap,
            String clarifiedSlotId, boolean turn1TriggeredClarification, int turn1ModelAttempts,
            int reRetrieveEvents, int retryEvents, int failSafeEvents,
            boolean firstPassVerified, List<String> firstPassViolations,
            boolean rerankApplied, boolean rerankDegraded, String rerankFallbackReason,
            boolean versionConflictFalsePositive,
            int fabricatedCitations, int cohortLeaks,
            boolean retrievalRecallHit, boolean retrievalAllHit,
            boolean retrievalRecallHitK, boolean retrievalAllHitK,
            boolean routingPassed, boolean decisionPassed, boolean casePassed,
            double wallLatencyMs, long retrievalMs, long rerankMs, long llmMs, long verifyMs,
            int promptTokens, int completionTokens, int totalTokens,
            int embeddingTokens, int rerankTokens, String interceptStage,
            List<PersistedCandidate> evalTop5,
            List<PersistedCandidate> evalTopK,
            List<String> auditEventTypes) {

        Map<String, Object> toJsonMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", stressCase.id());
            m.put("category", stressCase.category());
            m.put("initial_question", stressCase.initialQuestion());
            m.put("clarification_reply", stressCase.clarificationReply());
            m.put("clarified_slot_id", clarifiedSlotId);
            m.put("routing_passed", routingPassed);
            m.put("decision_passed", decisionPassed);
            m.put("case_passed", casePassed);
            m.put("retrieval_recall_hit", retrievalRecallHit);
            m.put("retrieval_all_hit", retrievalAllHit);
            m.put("retrieval_recall_hit_at_k", retrievalRecallHitK);
            m.put("retrieval_all_hit_at_k", retrievalAllHitK);
            m.put("turn1_status", firstSnap.taskStatus().name());
            m.put("turn1_model_attempts", turn1ModelAttempts);
            m.put("final_status", finalSnap.taskStatus().name());
            m.put("final_run_state", finalSnap.runState().name());
            m.put("answer_source", finalSnap.execution().answerSource().name());
            m.put("intercept_stage", interceptStage);
            m.put("re_retrieve_events", reRetrieveEvents);
            m.put("retry_events", retryEvents);
            m.put("fail_safe_events", failSafeEvents);
            m.put("first_pass_verified", firstPassVerified);
            m.put("first_pass_violations", firstPassViolations);
            m.put("rerank_applied", rerankApplied);
            m.put("rerank_degraded", rerankDegraded);
            if (rerankFallbackReason != null) {
                m.put("rerank_fallback_reason", rerankFallbackReason);
            }
            m.put("version_conflict_false_positive", versionConflictFalsePositive);
            m.put("fabricated_citations", fabricatedCitations);
            m.put("cohort_leaks", cohortLeaks);
            m.put("wall_latency_ms", wallLatencyMs);
            m.put("stage_latency_ms", Map.of(
                    "retrieval_ms", retrievalMs,
                    "rerank_ms", rerankMs,
                    "llm_ms", llmMs,
                    "verify_ms", verifyMs));
            m.put("tokens", Map.of(
                    "prompt", promptTokens,
                    "completion", completionTokens,
                    "total", totalTokens,
                    "embedding", embeddingTokens,
                    "rerank", rerankTokens,
                    "grand_total", totalTokens + embeddingTokens + rerankTokens));
            m.put("audit_events", auditEventTypes);
            m.put("claims_summary", joinClaimTexts(finalSnap).strip());
            m.put("top5_passages", mapCandidates(evalTop5));
            m.put("top_k_passages", mapCandidates(evalTopK));
            if (finalSnap.result() != null) {
                m.put("evidence_quotes", finalSnap.result().evidence().stream()
                        .map(e -> Map.of(
                                "id", e.id(),
                                "chunk_id", e.chunkId().toString(),
                                "start", e.startInclusive(),
                                "end", e.endExclusive(),
                                "quote", e.quote()))
                        .toList());
            }
            return m;
        }

        private static List<Map<String, Object>> mapCandidates(List<PersistedCandidate> candidates) {
            return candidates.stream().map(p -> {
                Map<String, Object> pm = new LinkedHashMap<>();
                pm.put("doc_family_id", p.docFamilyId());
                pm.put("doc_version", p.docVersion());
                pm.put("clause_no", p.clauseNo());
                pm.put("hierarchy_path", p.hierarchyPath());
                pm.put("rerank_score", p.rerankScore());
                pm.put("rrf_score", p.rrfScore());
                pm.put("vector_rank", p.vectorRank());
                pm.put("lexical_rank", p.lexicalRank());
                pm.put("cosine_distance", p.cosineDistance());
                pm.put("lexical_score", p.lexicalScore());
                pm.put("adopted", p.adopted());
                return pm;
            }).toList();
        }
    }

    private record StressSummary(
            int sampleSize,
            HandbookStats handbookStats,
            IngestResult handbookIngest,
            long handbookIngestElapsedMs,
            FullHandbookVectorCacheEmbeddingClient.Stats cacheStats,
            int supplementChunks,
            int totalDbChunks,
            int totalDbEntries,
            String embeddingModel,
            String embeddingFallbackNote,
            String rerankModel,
            String rerankFallbackModel,
            String chatModel,
            int queryEmbeddingTokens,
            PgStorageAndPlans pgDiagnostics,
            double clarificationRoutingAccuracy,
            double overClarificationRate,
            double preLlmConflictInterceptionRate,
            double reRetrieveExecutionRate,
            int versionConflictFalsePositiveCount,
            double recallAt5,
            double multiClauseAllHitRecallAt5,
            double recallAtK,
            double multiClauseAllHitRecallAtK,
            int rerankAppliedCount,
            int rerankSecondaryModelCount,
            int rerankDegradedCount,
            int crossCohortLeakCount,
            double layer1FirstPassPrecision,
            int rewriteTriggeredCount,
            double rewriteFixRate,
            int failSafeCount,
            int fabricatedCitationCount,
            double abstentionPrecision,
            double abstentionRecall,
            double abstentionF1,
            int fastAbstainCount,
            double passAt1,
            double layerAPassAt1,
            double layerBPassAt1,
            double wallLatencyP50Ms,
            double wallLatencyP95Ms,
            double layerAWallP95Ms,
            double layerBWallP95Ms,
            double retrievalP50Ms,
            double retrievalP95Ms,
            double rerankP50Ms,
            double rerankP95Ms,
            double llmP50Ms,
            double llmP95Ms,
            double avgRetrievalMs,
            double avgRerankMs,
            double avgLlmMs,
            double avgVerifyMs,
            long sumPromptTokens,
            long sumCompletionTokens,
            long sumChatTokens,
            long sumRerankTokens,
            Map<String, Map<String, Object>> categoryBreakdown) {
    }
}
