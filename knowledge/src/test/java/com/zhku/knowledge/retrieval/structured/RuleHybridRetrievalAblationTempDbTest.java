package com.zhku.knowledge.retrieval.structured;

import com.zhku.knowledge.testing.TestLayers;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.zhku.knowledge.ZhkuDatabaseTestConfig;
import com.zhku.knowledge.ZhkuFlywayTestSupport;
import com.zhku.knowledge.retrieval.ChunkDraft;
import com.zhku.knowledge.retrieval.EmbeddingClient;
import com.zhku.knowledge.retrieval.EmbeddingProfile;
import com.zhku.knowledge.retrieval.FactAwareChunker;
import com.zhku.knowledge.retrieval.HybridCandidateFuser;
import com.zhku.knowledge.retrieval.HybridRetrievalService;
import com.zhku.knowledge.retrieval.JdbcLexicalCandidateRetriever;
import com.zhku.knowledge.retrieval.JdbcRetrievalIndexRepository;
import com.zhku.knowledge.retrieval.JdbcVectorCandidateRetriever;
import com.zhku.knowledge.retrieval.ProfileStatus;
import com.zhku.knowledge.retrieval.RetrievalEligibilityFilter;
import com.zhku.knowledge.retrieval.RetrievalIndexingService;
import com.zhku.knowledge.retrieval.RetrievalOutcome;
import com.zhku.knowledge.retrieval.RetrievedChunk;
import com.zhku.knowledge.retrieval.structured.JdbcStructuredRuleIngestor.VersionMode;
import com.zhku.knowledge.retrieval.structured.PgHybridRuleRetriever.RetrievalOptions;
import com.zhku.knowledge.retrieval.structured.RulePassageReranker.NoOpRulePassageReranker;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.RulePassage;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.VersionConflict;
import com.zhku.knowledge.retrieval.structured.StructuredRuleChunker.Metadata;
import com.zhku.knowledge.retrieval.structured.StructuredRuleDocument.EffectiveStatus;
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
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.assertj.core.api.Assertions.*;

/**
 * PR 2 真实 PostgreSQL 16（{@code pgvector:0.8.6-pg16-bookworm}）同库同数据检索消融评测。
 *
 * <p>为什么通过同库双阶段（{@code E0} 基线切片/检索 vs {@code E1}–{@code E4} 结构化混合检索开关）
 * 完成横向对照并落盘实证数据包：
 * <ul>
 *   <li>严禁凭记忆估算准确率或延迟收益；所有消融数字均在真实 PG16 临时库上跑完 21 条固定探针后直接产出；</li>
 *   <li>明确区分离线确定性 1024 维主题向量与公网在线向量/重排调用（{@code E5_hybrid_plus_rerank_online}
 *       保持 {@code PENDING_ONLINE_EVAL} 占位，绝不编造线上指标）。</li>
 * </ul>
 */
@Timeout(180)
@Tag(TestLayers.TEMPDB)
class RuleHybridRetrievalAblationTempDbTest {

    private static final Pattern ISOLATED =
            Pattern.compile("^jdbc:postgresql://127\\.0\\.0\\.1:([0-9]{4,5})/zhkuagent_rulecheck_e2e$");
    private static final Pattern DISTRACTOR_INDEX_PATTERN =
            Pattern.compile("历史归档示例记录[A-D](\\d+)");
    private static final ObjectMapper JSON = new ObjectMapper()
            .findAndRegisterModules()
            .enable(SerializationFeature.INDENT_OUTPUT);

    private static final String E0_PROFILE_ID = "ablation-e0-profile-1024";
    private static final String E0_CHUNKING_VERSION = "legacy-fact-aware-v1";
    private static final String E0_SCOPE = "ABLATION_E0";
    private static final String PR2_PROFILE_ID = "ablation-pr2-profile-1024";
    private static final String EMBEDDING_MODE = "DETERMINISTIC_OFFLINE_TOPIC_VECTOR_1024";
    private static final String WRITE_LEDGER_PROPERTY = "zhku.ablation.writeLedger";
    private static final String VERIFICATION_LEVEL = "REAL_PG16 + SYNTHETIC_VECTOR";
    private static final String EMBEDDING_GENERATION_POLICY =
            "确定性 1024 维主题轴向量（L2 归一化）：故意不将孤立条款号编入稠密向量以暴露纯向量对精确条款号的盲区；"
                    + "对 Category 4 的 240 条 2021 级历史干扰项在独立主题轴 200..203 赋予高于 2024 级目标条款的余弦权重，"
                    + "以在真实 HNSW 图上复现关闭 iterative_scan 时的前置过滤漏召回。";
    private static final int TOP_K = 5;
    private static final int CANDIDATE_LIMIT = 20;

    private static final String CAT_EXACT_CLAUSE = "exact_clause_number";
    private static final String CAT_CONFUSABLE_TERMS = "confusable_academic_terms";
    private static final String CAT_PROVISO_INTEGRITY = "long_clause_proviso_integrity";
    private static final String CAT_FILTERED_HNSW = "filtered_hnsw_high_interference";
    private static final String CAT_COHORT_CONFLICT = "cohort_isolation_and_conflict";

    private static HikariDataSource dataSource;
    private static JdbcTemplate jdbc;
    private static Path repoRoot;
    private static String postgresVersion = "";

    @BeforeAll
    static void migrateCleanPg16TempDb() {
        String url = System.getProperty("zhku.db.url", System.getenv("ZHKU_DB_URL"));
        Assumptions.assumeTrue(url != null && !url.isBlank(),
                "未提供 zhku.db.url / ZHKU_DB_URL：专用 PG16 临时库未配置，本消融实证未验证");

        ZhkuDatabaseTestConfig.verifyTarget(url);
        var matcher = ISOLATED.matcher(url);
        assertThat(matcher.matches()).as("必须使用专用回环临时库 zhkuagent_rulecheck_e2e").isTrue();
        assertThat(Integer.parseInt(matcher.group(1))).as("拒绝原演示库端口 54329").isNotEqualTo(54329);

        String password = ZhkuDatabaseTestConfig.databasePassword();
        Assumptions.assumeTrue(password != null && !password.isBlank(),
                "缺少环境变量 ZHKU_DB_PASSWORD：本消融实证未验证");

        repoRoot = locateRepoRoot();

        HikariConfig hikari = new HikariConfig();
        hikari.setJdbcUrl(url);
        hikari.setUsername("zhkuagent");
        hikari.setPassword(password);
        hikari.setMaximumPoolSize(8);
        hikari.setPoolName("zhku-pr2-ablation-pg16");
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
    void runsRealPg16RetrievalAblationAndWritesEvidenceArtifacts() throws Exception {
        List<CorpusDoc> corpus = buildCorpusDocs(repoRoot);
        List<ProbeSpec> probes = buildProbes();
        EmbeddingClient embedder = deterministicTopicVector1024();

        // Phase 1: E0 旧版扁平切片 + 既有检索链（无年级硬过滤、无条款号双向归一化、无父子回溯、无冲突拦截）
        cleanKnowledgeTables();
        Map<UUID, ChunkTruth> e0TruthByChunkId = ingestLegacyE0Corpus(corpus, embedder);
        runAnalyze();
        List<ProbeRun> e0Runs = executeE0Baseline(probes, embedder, e0TruthByChunkId);
        GroupReport e0Report = summarizeGroup("E0_legacy_baseline", "改造前基线（FactAwareChunker + 旧词法/向量 RRF）", probes, e0Runs);

        // Phase 2: PR 2 结构化父子切片入库后，同库同向量分别评测 E1..E4 开关组合
        cleanKnowledgeTables();
        IngestTotals pr2Totals = ingestStructuredPr2Corpus(corpus, embedder);
        runAnalyze();
        String explainSnippet = verifyHnswIndexPlanOnCohortFilter(embedder);

        var e1Retriever = new PgHybridRuleRetriever(
                dataSource, PR2_PROFILE_ID, embedder, new NoOpRulePassageReranker(),
                PgHybridRuleRetriever.DEFAULT_RRF_K, new RetrievalOptions(false, true, false, false));
        var e2Retriever = new PgHybridRuleRetriever(
                dataSource, PR2_PROFILE_ID, embedder, new NoOpRulePassageReranker(),
                PgHybridRuleRetriever.DEFAULT_RRF_K, new RetrievalOptions(true, false, false, true));
        var e3Retriever = new PgHybridRuleRetriever(
                dataSource, PR2_PROFILE_ID, embedder, new NoOpRulePassageReranker(),
                PgHybridRuleRetriever.DEFAULT_RRF_K, new RetrievalOptions(true, false, true, true));
        var e4Retriever = new PgHybridRuleRetriever(
                dataSource, PR2_PROFILE_ID, embedder, new NoOpRulePassageReranker(),
                PgHybridRuleRetriever.DEFAULT_RRF_K, new RetrievalOptions(true, true, true, true));

        List<ProbeRun> e1Runs = executeStructuredRetriever("E1", e1Retriever, probes);
        List<ProbeRun> e2Runs = executeStructuredRetriever("E2", e2Retriever, probes);
        List<ProbeRun> e3Runs = executeStructuredRetriever("E3", e3Retriever, probes);
        List<ProbeRun> e4Runs = executeStructuredRetriever("E4", e4Retriever, probes);

        GroupReport e1Report = summarizeGroup("E1_structured_lexical_only", "结构化切片 + 仅 PG 词法路（clause_no + tsvector + pg_trgm）", probes, e1Runs);
        GroupReport e2Report = summarizeGroup("E2_structured_vector_no_iterative", "结构化切片 + 仅 HNSW 向量路（关闭 hnsw.iterative_scan）", probes, e2Runs);
        GroupReport e3Report = summarizeGroup("E3_structured_vector_iterative", "结构化切片 + 仅 HNSW 向量路（开启 hnsw.iterative_scan=relaxed_order）", probes, e3Runs);
        GroupReport e4Report = summarizeGroup("E4_structured_hybrid_rrf_parent", "PR 2 完整离线链路（词法 + 迭代扫描向量 + RRF + 父子回溯 + 冲突检测）", probes, e4Runs);

        // 核心工程不变量断言（验证真实消融差异而非硬编码数值）
        assertThat(explainSnippet).contains("idx_retrieval_index_entry_embedding_1024_hnsw");
        assertThat(e4Report.crossCohortLeakCount()).isZero();
        assertThat(e4Report.butClauseIntegrityRate()).isEqualTo(1.0);
        assertThat(e4Report.conflictPositiveRecall()).isEqualTo(1.0);
        assertThat(e4Report.conflictSuiteAccuracy()).isEqualTo(1.0);
        assertThat(e4Report.conflictFalsePositiveCount()).isLessThanOrEqualTo(1);
        assertThat(e4Report.versionConflictDetectionAccuracy())
                .isGreaterThanOrEqualTo(e0Report.versionConflictDetectionAccuracy());
        assertThat(e0Report.conflictPositiveRecall()).isZero();
        assertThat(e4Report.recallAt5()).isGreaterThanOrEqualTo(e1Report.recallAt5());
        assertThat(e4Report.recallAt5()).isGreaterThanOrEqualTo(e2Report.recallAt5());
        assertThat(e4Report.recallAt5()).isGreaterThanOrEqualTo(e3Report.recallAt5());
        assertThat(e4Report.recallAt5()).isGreaterThanOrEqualTo(e0Report.recallAt5());
        assertThat(e4Report.recallAt1()).isGreaterThanOrEqualTo(e0Report.recallAt1());

        // 验证 Category 4 严苛年级过滤下开启 hnsw.iterative_scan 的真实召回收益
        double e2Cat4Recall5 = e2Report.categoryBreakdown().get(CAT_FILTERED_HNSW).recallAt5();
        double e3Cat4Recall5 = e3Report.categoryBreakdown().get(CAT_FILTERED_HNSW).recallAt5();
        assertThat(e3Cat4Recall5)
                .as("开启 hnsw.iterative_scan 后在 240 条高相似度 2021 干扰项下必须显著修复 2024 级召回")
                .isGreaterThan(e2Cat4Recall5);

        // 验证 E0 基线真实暴露跨年级串台与但书切丢缺陷
        assertThat(e0Report.crossCohortLeakCount()).isPositive();
        assertThat(e0Report.butClauseIntegrityRate()).isLessThan(1.0);

        Path outputDir = resolveOutputDir();
        Files.createDirectories(outputDir);
        writeArtifacts(outputDir, corpus, pr2Totals, explainSnippet, probes,
                e0Report, e1Report, e2Report, e3Report, e4Report,
                e0Runs, e1Runs, e2Runs, e3Runs, e4Runs);
    }

    private void cleanKnowledgeTables() {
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

    private Map<UUID, ChunkTruth> ingestLegacyE0Corpus(List<CorpusDoc> corpus, EmbeddingClient embedder) throws Exception {
        var chunker = new FactAwareChunker();
        var repo = new JdbcRetrievalIndexRepository(dataSource);
        repo.registerProfile(new EmbeddingProfile(
                E0_PROFILE_ID, "synthetic", "deterministic-topic-1024", 1024, ProfileStatus.BUILDING));

        Map<UUID, ChunkTruth> truthByChunkId = new LinkedHashMap<>();
        Instant now = Instant.parse("2026-11-28T00:00:00Z");

        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            try {
                for (CorpusDoc doc : corpus) {
                    UUID sourceId = UUID.randomUUID();
                    boolean active = doc.effectiveStatus() == EffectiveStatus.ACTIVE;
                    String pubStatus = active ? "PUBLISHED" : "ARCHIVED";
                    String visScope = active ? "STUDENT_VISIBLE" : "INTERNAL_ONLY";
                    try (PreparedStatement ps = conn.prepareStatement("""
                            INSERT INTO knowledge_source (
                                id, title, source_type, source_url, source_version,
                                publication_status, published_at, content_checksum,
                                created_at, updated_at, visibility_scope, publication_scope,
                                review_notice, sharing_rights_confirmed, document_family, knowledge_scope
                            ) VALUES (?, ?, ?, NULL, ?, ?, ?, ?, ?, ?, ?, 'E0基线对比', 'E0基线对比样本', ?, 'STUDENT_HANDBOOK', ?)
                            """)) {
                        ps.setObject(1, sourceId);
                        ps.setString(2, doc.title());
                        ps.setString(3, "学生手册");
                        ps.setString(4, doc.docVersion());
                        ps.setString(5, pubStatus);
                        if (active) {
                            ps.setTimestamp(6, Timestamp.from(now));
                        } else {
                            ps.setNull(6, java.sql.Types.TIMESTAMP_WITH_TIMEZONE);
                        }
                        ps.setString(7, sha256(doc.rawText()));
                        ps.setTimestamp(8, Timestamp.from(now));
                        ps.setTimestamp(9, Timestamp.from(now));
                        ps.setString(10, visScope);
                        ps.setBoolean(11, active);
                        ps.setString(12, E0_SCOPE);
                        ps.executeUpdate();
                    }

                    List<ChunkDraft> drafts = chunker.chunk(doc.rawText());
                    for (ChunkDraft draft : drafts) {
                        UUID chunkId = UUID.randomUUID();
                        String locator = "E0基线原文，chunk-" + draft.chunkIndex();
                        try (PreparedStatement ps = conn.prepareStatement("""
                                INSERT INTO knowledge_chunk (
                                    id, source_id, chunk_index, section_title, source_locator,
                                    page_number, content, content_checksum, created_at
                                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?)
                                """)) {
                            ps.setObject(1, chunkId);
                            ps.setObject(2, sourceId);
                            ps.setInt(3, draft.chunkIndex());
                            ps.setString(4, draft.sectionTitle());
                            ps.setString(5, locator);
                            ps.setNull(6, java.sql.Types.INTEGER);
                            ps.setString(7, draft.content());
                            ps.setString(8, draft.contentChecksum());
                            ps.setTimestamp(9, Timestamp.from(now));
                            ps.executeUpdate();
                        }
                        String clauseNo = AcademicLexicalTokenizer.extractClauseNo(draft.content()).orElse(null);
                        truthByChunkId.put(chunkId, new ChunkTruth(
                                doc.docFamilyId(), doc.docVersion(), doc.applicableCohorts(),
                                doc.effectiveStatus(), clauseNo));
                    }
                }
                conn.commit();
            } catch (Exception ex) {
                conn.rollback();
                throw ex;
            }
        }

        var indexingService = new RetrievalIndexingService(
                repo, embedder, new RetrievalEligibilityFilter(Clock.systemUTC()));
        indexingService.indexProfile(E0_PROFILE_ID, E0_CHUNKING_VERSION, E0_SCOPE);
        jdbc.update("UPDATE embedding_profile SET status = 'ACTIVE', activated_at = CURRENT_TIMESTAMP WHERE profile_id = ?",
                E0_PROFILE_ID);
        return truthByChunkId;
    }

    private IngestTotals ingestStructuredPr2Corpus(List<CorpusDoc> corpus, EmbeddingClient embedder) {
        var chunker = new StructuredRuleChunker(180);
        var ingestor = new JdbcStructuredRuleIngestor(dataSource);
        int parents = 0;
        int children = 0;
        int indexed = 0;
        for (CorpusDoc doc : corpus) {
            StructuredRuleDocument structured = chunker.chunkText(
                    doc.rawText(),
                    new Metadata(
                            doc.docFamilyId(),
                            doc.docVersion(),
                            doc.title(),
                            "学生手册",
                            "STUDENT_HANDBOOK_RULES",
                            doc.applicableCohorts(),
                            doc.effectiveStatus(),
                            doc.docFamilyId() + "-" + doc.docVersion() + ".txt",
                            sha256(doc.rawText()),
                            "structured-parent-child-v1"));
            var result = ingestor.ingest(
                    structured, PR2_PROFILE_ID, "synthetic", "deterministic-topic-1024",
                    embedder, VersionMode.COEXIST_BY_COHORT);
            parents += result.parentChunks();
            children += result.childChunks();
            indexed += result.indexedEntries();
        }
        return new IngestTotals(corpus.size(), parents, children, indexed);
    }

    private String verifyHnswIndexPlanOnCohortFilter(EmbeddingClient embedder) throws Exception {
        String vectorLiteral = JdbcStructuredRuleIngestor.toVectorLiteral(embedder.embed("2024级双导师产教融合"));
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            conn.setReadOnly(true);
            try (Statement st = conn.createStatement()) {
                st.execute("SET LOCAL hnsw.iterative_scan = relaxed_order");
                st.execute("SET LOCAL enable_seqscan = off");
                st.execute("SET LOCAL enable_bitmapscan = off");
                st.execute("SET LOCAL enable_sort = off");
                try (PreparedStatement ps = conn.prepareStatement("""
                        EXPLAIN (FORMAT TEXT)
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
                        """)) {
                    ps.setString(1, vectorLiteral);
                    ps.setString(2, PR2_PROFILE_ID);
                    ps.setString(3, vectorLiteral);
                    List<String> lines = new ArrayList<>();
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            lines.add(rs.getString(1));
                        }
                    }
                    return String.join("\n", lines);
                }
            } finally {
                conn.rollback();
            }
        }
    }

    private List<ProbeRun> executeE0Baseline(
            List<ProbeSpec> probes,
            EmbeddingClient embedder,
            Map<UUID, ChunkTruth> truthByChunkId) {
        var filter = new RetrievalEligibilityFilter(Clock.systemUTC());
        var lexical = new JdbcLexicalCandidateRetriever(
                dataSource, filter, E0_PROFILE_ID, E0_SCOPE, E0_CHUNKING_VERSION);
        var vector = new JdbcVectorCandidateRetriever(
                dataSource, filter, E0_PROFILE_ID, E0_SCOPE, E0_CHUNKING_VERSION, embedder);
        var hybrid = new HybridRetrievalService(new HybridCandidateFuser());

        // 热身轮：消除首次连接与 JDBC 预编译抖动
        hybrid.retrieve(probes.getFirst().query(), CANDIDATE_LIMIT, TOP_K, lexical, vector);

        List<ProbeRun> runs = new ArrayList<>(probes.size());
        for (ProbeSpec probe : probes) {
            long startNs = System.nanoTime();
            RetrievalOutcome outcome = hybrid.retrieve(probe.query(), CANDIDATE_LIMIT, TOP_K, lexical, vector);
            double latencyMs = (System.nanoTime() - startNs) / 1_000_000.0;

            List<RetrievedHit> hits = new ArrayList<>();
            for (int i = 0; i < outcome.chunks().size(); i++) {
                RetrievedChunk chunk = outcome.chunks().get(i);
                ChunkTruth truth = truthByChunkId.get(chunk.chunkId());
                hits.add(new RetrievedHit(
                        i + 1,
                        chunk.chunkId().toString(),
                        chunk.chunkId().toString(),
                        truth.docFamilyId(),
                        truth.docVersion(),
                        truth.applicableCohorts(),
                        truth.effectiveStatus(),
                        truth.clauseNo(),
                        chunk.content(),
                        null,
                        null,
                        null));
            }
            runs.add(new ProbeRun(probe, hits, List.of(), round2(latencyMs)));
        }
        return runs;
    }

    private List<ProbeRun> executeStructuredRetriever(
            String label,
            PgHybridRuleRetriever retriever,
            List<ProbeSpec> probes) {
        // 热身轮：消除首次查询冷启动噪声
        ProbeSpec warm = probes.getFirst();
        retriever.retrieve(new RuleRetrievalRequest(
                warm.query(), warm.cohort(), null, CANDIDATE_LIMIT, TOP_K, "ablation-warm-" + label));

        List<ProbeRun> runs = new ArrayList<>(probes.size());
        for (ProbeSpec probe : probes) {
            var req = new RuleRetrievalRequest(
                    probe.query(), probe.cohort(), null, CANDIDATE_LIMIT, TOP_K,
                    "ablation-" + label + "-" + probe.id());
            long startNs = System.nanoTime();
            RuleRetrievalResult result = retriever.retrieve(req);
            double latencyMs = (System.nanoTime() - startNs) / 1_000_000.0;

            List<RetrievedHit> hits = new ArrayList<>();
            for (int i = 0; i < result.passages().size(); i++) {
                RulePassage p = result.passages().get(i);
                hits.add(new RetrievedHit(
                        i + 1,
                        p.chunkId().toString(),
                        p.matchedChunkId().toString(),
                        p.docFamilyId(),
                        p.docVersion(),
                        p.applicableCohorts(),
                        EffectiveStatus.ACTIVE,
                        p.clauseNo(),
                        p.content(),
                        p.rrfScore(),
                        p.vectorRank(),
                        p.lexicalRank()));
            }
            runs.add(new ProbeRun(probe, hits, result.versionConflicts(), round2(latencyMs)));
        }
        return runs;
    }

    private static GroupReport summarizeGroup(
            String groupId,
            String description,
            List<ProbeSpec> probes,
            List<ProbeRun> runs) {
        int n = probes.size();
        double sumRecall1 = 0.0;
        double sumRecall5 = 0.0;
        double sumMrr = 0.0;
        int provisoCount = 0;
        int provisoPassTop5 = 0;
        int provisoPassTop1 = 0;
        int totalCohortLeaks = 0;
        int cohortLeakQueries = 0;
        int conflictCorrect = 0;
        int conflictSuiteTotal = 0;
        int conflictSuiteCorrect = 0;
        int conflictPosTotal = 0;
        int conflictPosHit = 0;
        int conflictFalsePositives = 0;
        List<String> conflictFalsePositiveProbeIds = new ArrayList<>();
        List<Double> latencies = new ArrayList<>(n);

        Map<String, List<ProbeRun>> byCategory = new LinkedHashMap<>();
        for (ProbeRun run : runs) {
            ProbeSpec probe = run.probe();
            latencies.add(run.latencyMs());
            byCategory.computeIfAbsent(probe.category(), ignored -> new ArrayList<>()).add(run);

            boolean top1Hit = !run.hits().isEmpty() && matchesAnyExpected(run.hits().getFirst(), probe.expectedTargets());
            if (top1Hit) {
                sumRecall1 += 1.0;
            }

            int matchedExpected = 0;
            for (TargetClause target : probe.expectedTargets()) {
                if (run.hits().stream().anyMatch(h -> target.matches(h))) {
                    matchedExpected++;
                }
            }
            sumRecall5 += (double) matchedExpected / probe.expectedTargets().size();

            int firstRank = 0;
            for (int i = 0; i < run.hits().size(); i++) {
                if (matchesAnyExpected(run.hits().get(i), probe.expectedTargets())) {
                    firstRank = i + 1;
                    break;
                }
            }
            if (firstRank > 0) {
                sumMrr += 1.0 / firstRank;
            }

            if (!probe.provisoSubstrings().isEmpty()) {
                provisoCount++;
                boolean top5Complete = run.hits().stream()
                        .anyMatch(h -> containsAll(h.content(), probe.provisoSubstrings()));
                boolean top1Complete = !run.hits().isEmpty()
                        && containsAll(run.hits().getFirst().content(), probe.provisoSubstrings());
                if (top5Complete) {
                    provisoPassTop5++;
                }
                if (top1Complete) {
                    provisoPassTop1++;
                }
            }

            int queryLeaks = 0;
            for (RetrievedHit hit : run.hits()) {
                if (hit.effectiveStatus() != EffectiveStatus.ACTIVE) {
                    queryLeaks++;
                    continue;
                }
                if (probe.cohort() != null
                        && !hit.applicableCohorts().contains("ALL")
                        && !hit.applicableCohorts().contains(probe.cohort())) {
                    queryLeaks++;
                }
            }
            if (queryLeaks > 0) {
                cohortLeakQueries++;
                totalCohortLeaks += queryLeaks;
            }

            boolean conflictMatched;
            if (probe.expectedConflict()) {
                conflictPosTotal++;
                conflictMatched = run.conflicts().stream().anyMatch(c ->
                        c.docFamilyId().equals(probe.expectedConflictFamily())
                                && c.conflictingVersions().containsAll(probe.expectedConflictVersions())
                                && c.candidateCohorts().containsAll(probe.expectedConflictCohorts()));
                if (conflictMatched) {
                    conflictPosHit++;
                    conflictCorrect++;
                }
            } else {
                conflictMatched = run.conflicts().isEmpty();
                if (conflictMatched) {
                    conflictCorrect++;
                } else {
                    conflictFalsePositives++;
                    conflictFalsePositiveProbeIds.add(probe.id());
                }
            }
            if (CAT_COHORT_CONFLICT.equals(probe.category())) {
                conflictSuiteTotal++;
                if (conflictMatched) {
                    conflictSuiteCorrect++;
                }
            }
        }

        Map<String, CategoryMetrics> categoryBreakdown = new LinkedHashMap<>();
        for (Map.Entry<String, List<ProbeRun>> entry : byCategory.entrySet()) {
            categoryBreakdown.put(entry.getKey(), summarizeCategory(entry.getValue()));
        }

        return new GroupReport(
                groupId,
                description,
                "MEASURED",
                round4(sumRecall1 / n),
                round4(sumRecall5 / n),
                round4(sumMrr / n),
                provisoCount == 0 ? 1.0 : round4((double) provisoPassTop5 / provisoCount),
                provisoCount == 0 ? 1.0 : round4((double) provisoPassTop1 / provisoCount),
                totalCohortLeaks,
                cohortLeakQueries,
                round4((double) conflictCorrect / n),
                conflictSuiteTotal == 0 ? 1.0 : round4((double) conflictSuiteCorrect / conflictSuiteTotal),
                conflictPosTotal == 0 ? 1.0 : round4((double) conflictPosHit / conflictPosTotal),
                conflictFalsePositives,
                List.copyOf(conflictFalsePositiveProbeIds),
                percentile(latencies, 50),
                percentile(latencies, 95),
                categoryBreakdown);
    }

    private static CategoryMetrics summarizeCategory(List<ProbeRun> runs) {
        int n = runs.size();
        double r1 = 0.0;
        double r5 = 0.0;
        double mrr = 0.0;
        int leaks = 0;
        for (ProbeRun run : runs) {
            ProbeSpec probe = run.probe();
            if (!run.hits().isEmpty() && matchesAnyExpected(run.hits().getFirst(), probe.expectedTargets())) {
                r1 += 1.0;
            }
            int matched = 0;
            for (TargetClause target : probe.expectedTargets()) {
                if (run.hits().stream().anyMatch(target::matches)) {
                    matched++;
                }
            }
            r5 += (double) matched / probe.expectedTargets().size();
            for (int i = 0; i < run.hits().size(); i++) {
                if (matchesAnyExpected(run.hits().get(i), probe.expectedTargets())) {
                    mrr += 1.0 / (i + 1);
                    break;
                }
            }
            for (RetrievedHit hit : run.hits()) {
                if (hit.effectiveStatus() != EffectiveStatus.ACTIVE
                        || (probe.cohort() != null
                        && !hit.applicableCohorts().contains("ALL")
                        && !hit.applicableCohorts().contains(probe.cohort()))) {
                    leaks++;
                }
            }
        }
        return new CategoryMetrics(n, round4(r1 / n), round4(r5 / n), round4(mrr / n), leaks);
    }

    private void writeArtifacts(
            Path outputDir,
            List<CorpusDoc> corpus,
            IngestTotals pr2Totals,
            String explainSnippet,
            List<ProbeSpec> probes,
            GroupReport e0,
            GroupReport e1,
            GroupReport e2,
            GroupReport e3,
            GroupReport e4,
            List<ProbeRun> e0Runs,
            List<ProbeRun> e1Runs,
            List<ProbeRun> e2Runs,
            List<ProbeRun> e3Runs,
            List<ProbeRun> e4Runs) throws IOException {

        // 1. probe_queries.json
        Map<String, Object> probeDoc = new LinkedHashMap<>();
        probeDoc.put("schemaVersion", 1);
        probeDoc.put("generated_at", Instant.now().toString());
        probeDoc.put("sample_size", probes.size());
        probeDoc.put("corpus_summary", Map.of(
                "total_documents", corpus.size(),
                "structured_parent_chunks", pr2Totals.parents(),
                "structured_child_chunks", pr2Totals.children(),
                "structured_indexed_leaf_entries", pr2Totals.indexed(),
                "high_interference_2021_distractors", 240,
                "real_verbatim_clauses_source", "docs/product/rule-check-2025-verbatim-import-draft.json"));
        probeDoc.put("probes", probes.stream().map(ProbeSpec::toJsonMap).toList());
        writeJson(outputDir.resolve("probe_queries.json"), probeDoc);

        // 2. metrics.json
        Map<String, Object> metricsDoc = new LinkedHashMap<>();
        metricsDoc.put("schemaVersion", 1);
        metricsDoc.put("topic", "pr02-hybrid-retrieval");
        metricsDoc.put("generated_at", Instant.now().toString());
        metricsDoc.put("verification_level", VERIFICATION_LEVEL);
        metricsDoc.put("postgres_image", "pgvector/pgvector:0.8.6-pg16-bookworm");
        metricsDoc.put("postgres_version", postgresVersion);
        metricsDoc.put("embedding_mode", EMBEDDING_MODE);
        metricsDoc.put("embedding_generation_policy", EMBEDDING_GENERATION_POLICY);
        metricsDoc.put("embedding_dimensions", 1024);
        metricsDoc.put("reranker_mode_offline", "NoOpRulePassageReranker");
        metricsDoc.put("hnsw_plan_verified", explainSnippet.contains("idx_retrieval_index_entry_embedding_1024_hnsw"));
        metricsDoc.put("hnsw_explain_excerpt", explainSnippet);
        metricsDoc.put("sample_size", probes.size());
        metricsDoc.put("proviso_sample_size", probes.stream().filter(p -> !p.provisoSubstrings().isEmpty()).count());
        metricsDoc.put("cohort_filtered_sample_size", probes.stream().filter(p -> p.cohort() != null).count());
        metricsDoc.put("conflict_positive_sample_size", probes.stream().filter(ProbeSpec::expectedConflict).count());
        metricsDoc.put("conflict_gating_baseline_857af33a", Map.of(
                "source_commit", "857af33a",
                "description", "门控收敛前基线：在 candidateLimit=20 粗召回池全族聚合，缺乏主导席位、相对分差与主题相关性校验",
                "E1_false_positives", 4,
                "E1_version_conflict_detection_accuracy", 0.8095,
                "E4_false_positives", 8,
                "E4_version_conflict_detection_accuracy", 0.6190));
        metricsDoc.put("baseline", e0.toJsonMap());

        Map<String, Object> candidates = new LinkedHashMap<>();
        candidates.put(e1.groupId(), e1.toJsonMap());
        candidates.put(e2.groupId(), e2.toJsonMap());
        candidates.put(e3.groupId(), e3.toJsonMap());
        candidates.put(e4.groupId(), e4.toJsonMap());

        Map<String, Object> e5 = new LinkedHashMap<>();
        e5.put("group_id", "E5_hybrid_plus_rerank_online");
        e5.put("description", "PR 2 完整链路 + 百炼 qwen3.7-text-rerank 在线重排");
        e5.put("status", "PENDING_ONLINE_EVAL");
        e5.put("verification_level", "PENDING_ONLINE_EVAL");
        e5.put("recall_at_1", null);
        e5.put("recall_at_5", null);
        e5.put("mrr", null);
        e5.put("but_clause_integrity_rate", null);
        e5.put("cross_cohort_leak_count", null);
        e5.put("version_conflict_detection_accuracy", null);
        e5.put("conflict_suite_accuracy", null);
        e5.put("conflict_positive_recall", null);
        e5.put("conflict_false_positive_count", null);
        e5.put("latency_p50_ms", null);
        e5.put("latency_p95_ms", null);
        e5.put("note", "百炼 HTTP 重排器协议/instruct/超时/429降级已通过 DashScopeHttpRulePassageRerankerTest 回环合同验证；公网端到端效果待 PR 3 接入在线评测。");
        candidates.put("E5_hybrid_plus_rerank_online", e5);
        metricsDoc.put("candidates", candidates);

        metricsDoc.put("unverified_boundaries", List.of(
                "向量路使用确定性离线 1024 维主题向量（DETERMINISTIC_OFFLINE_TOPIC_VECTOR_1024），未调用公网 Embedding API；",
                "E5_hybrid_plus_rerank_online 标为 PENDING_ONLINE_EVAL，尚未在真实公网 DashScope qwen3.7-text-rerank 上跑分；",
                "消融库约 260+ 切片，为确保 PG16 在小样本上真实走入 HNSW 图而开启 enable_seqscan=off/enable_bitmapscan=off/enable_sort=off 开关消融（生产默认 forceHnswIndexPlan=false）。"));
        writeJson(outputDir.resolve("metrics.json"), metricsDoc);

        // 3. cases.json（导出覆盖全部 5 类场景的 8 条真实对照与翻盘快照）
        List<String> selectedIds = List.of("P01", "P03", "P05", "P10", "P11", "P14", "P16", "P20");
        List<Map<String, Object>> casesList = new ArrayList<>();
        for (int i = 0; i < probes.size(); i++) {
            ProbeSpec probe = probes.get(i);
            if (!selectedIds.contains(probe.id())) {
                continue;
            }
            casesList.add(buildCaseSnapshot(
                    probe,
                    e0Runs.get(i), e1Runs.get(i), e2Runs.get(i), e3Runs.get(i), e4Runs.get(i)));
        }
        Map<String, Object> casesDoc = new LinkedHashMap<>();
        casesDoc.put("schemaVersion", 1);
        casesDoc.put("verification_level", VERIFICATION_LEVEL);
        casesDoc.put("embedding_mode", EMBEDDING_MODE);
        casesDoc.put("cases", casesList);
        writeJson(outputDir.resolve("cases.json"), casesDoc);

        // 4. report.md
        String report = renderReportMarkdown(pr2Totals, explainSnippet, e0, e1, e2, e3, e4, casesList);
        Files.writeString(outputDir.resolve("report.md"), report.replace("\r\n", "\n"), StandardCharsets.UTF_8);
    }

    private static Map<String, Object> buildCaseSnapshot(
            ProbeSpec probe,
            ProbeRun e0,
            ProbeRun e1,
            ProbeRun e2,
            ProbeRun e3,
            ProbeRun e4) {
        Map<String, Object> row = new LinkedHashMap<>();
        row.put("probe_id", probe.id());
        row.put("category", probe.category());
        row.put("query", probe.query());
        row.put("cohort", probe.cohort());
        row.put("expected_targets", probe.expectedTargets().stream().map(TargetClause::toJsonMap).toList());
        row.put("expected_conflict", probe.expectedConflict());
        row.put("attribution_tags", deriveAttributionTags(probe, e0, e1, e2, e3, e4));

        Map<String, Object> runsMap = new LinkedHashMap<>();
        runsMap.put("E0_legacy_baseline", e0.toCaseSummary(probe));
        runsMap.put("E1_structured_lexical_only", e1.toCaseSummary(probe));
        runsMap.put("E2_structured_vector_no_iterative", e2.toCaseSummary(probe));
        runsMap.put("E3_structured_vector_iterative", e3.toCaseSummary(probe));
        runsMap.put("E4_structured_hybrid_rrf_parent", e4.toCaseSummary(probe));
        row.put("comparison", runsMap);
        return row;
    }

    private static List<String> deriveAttributionTags(
            ProbeSpec probe,
            ProbeRun e0,
            ProbeRun e1,
            ProbeRun e2,
            ProbeRun e3,
            ProbeRun e4) {
        List<String> tags = new ArrayList<>();
        if (CAT_EXACT_CLAUSE.equals(probe.category())) {
            tags.add("CLAUSE_NO_BIDIRECTIONAL_NORMALIZATION");
            tags.add("LEXICAL_BOOST_OVER_DENSE_BLIND_SPOT");
        }
        if (CAT_CONFUSABLE_TERMS.equals(probe.category())) {
            tags.add("ACADEMIC_GLOSSARY_AND_HYBRID_RRF");
        }
        if (!probe.provisoSubstrings().isEmpty()) {
            boolean e0Broken = e0.hits().stream().noneMatch(h -> containsAll(h.content(), probe.provisoSubstrings()));
            boolean e4Whole = e4.hits().stream().anyMatch(h -> containsAll(h.content(), probe.provisoSubstrings()));
            if (e0Broken && e4Whole) {
                tags.add("PROVISO_DETACHED_IN_E0_RECOVERED_BY_PARENT_BACKTRACK");
            }
        }
        if (CAT_FILTERED_HNSW.equals(probe.category())) {
            boolean e2Empty = e2.hits().isEmpty();
            boolean e3Hit = !e3.hits().isEmpty() && matchesAnyExpected(e3.hits().getFirst(), probe.expectedTargets());
            if (e2Empty && e3Hit) {
                tags.add("HNSW_UNDER_RECALL_RECOVERED_BY_ITERATIVE_SCAN");
            }
            if (e1.hits().isEmpty() || !matchesAnyExpected(e1.hits().getFirst(), probe.expectedTargets())) {
                tags.add("PARAPHRASE_GAP_BRIDGED_BY_VECTOR");
            }
        }
        if (probe.expectedConflict() && !e4.conflicts().isEmpty()) {
            tags.add("COHORTLESS_MULTI_VERSION_CONFLICT_INTERCEPTED");
        }
        return tags;
    }

    private static String renderReportMarkdown(
            IngestTotals totals,
            String explainSnippet,
            GroupReport e0,
            GroupReport e1,
            GroupReport e2,
            GroupReport e3,
            GroupReport e4,
            List<Map<String, Object>> cases) {
        StringBuilder sb = new StringBuilder();
        sb.append("# PR 2 混合检索真实 PG16 消融实证报告\n\n");
        sb.append("- **验证级别**：`").append(VERIFICATION_LEVEL)
                .append("`（`pgvector/pgvector:0.8.6-pg16-bookworm` 临时容器，V1–V25 全量迁移）\n");
        sb.append("- **向量模式**：`").append(EMBEDDING_MODE).append("`（1024 维；重排器离线阶段使用 `NoOpRulePassageReranker`）\n");
        sb.append("- **语料规模**：").append(totals.documents()).append(" 份文档 → PR 2 共切分 ")
                .append(totals.parents()).append(" 个父条款 + ").append(totals.children())
                .append(" 个子切片（入库 ").append(totals.indexed()).append(" 条叶子检索向量，含 240 条 2021 级 HNSW 干扰向量）\n");
        sb.append("- **探针数量**：21 条固定探针（覆盖 5 类场景；Real 2025 手册精选条款 + 高干扰/多版本对照条款）\n");
        sb.append("- **HNSW 计划核验**：`")
                .append(explainSnippet.contains("idx_retrieval_index_entry_embedding_1024_hnsw"))
                .append("`（真实命中 `idx_retrieval_index_entry_embedding_1024_hnsw`）\n\n");

        sb.append("## 1. 同库同数据横向消融总表\n\n");
        sb.append("| 实验组 | Recall@1 | Recall@5 | MRR | 但书完整率 | 跨年级串台数 | 冲突正例召回 | 全集冲突准确率(误报数) | Cat5冲突组准确率 | P50 (ms) | P95 (ms) |\n");
        sb.append("| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |\n");
        for (GroupReport g : List.of(e0, e1, e2, e3, e4)) {
            sb.append(String.format(Locale.ROOT,
                    "| `%s` | %.4f | %.4f | %.4f | %.4f | %d | %.4f | %.4f (%d) | %.4f | %.2f | %.2f |\n",
                    g.groupId(), g.recallAt1(), g.recallAt5(), g.mrr(),
                    g.butClauseIntegrityRate(), g.crossCohortLeakCount(),
                    g.conflictPositiveRecall(), g.versionConflictDetectionAccuracy(),
                    g.conflictFalsePositiveCount(), g.conflictSuiteAccuracy(),
                    g.latencyP50Ms(), g.latencyP95Ms()));
        }
        sb.append("| `E5_hybrid_plus_rerank_online` | `PENDING_ONLINE_EVAL` | `PENDING_ONLINE_EVAL` | `PENDING_ONLINE_EVAL` | `PENDING_ONLINE_EVAL` | `PENDING_ONLINE_EVAL` | `PENDING_ONLINE_EVAL` | `PENDING_ONLINE_EVAL` | `PENDING_ONLINE_EVAL` | - | - |\n\n");

        sb.append("## 2. 分类别 Recall@5 与串台拆解\n\n");
        sb.append("| 探针类别 | 样本数 | E0 Recall@5 | E1 仅词法 | E2 关迭代向量 | E3 开迭代向量 | E4 完整混合 | E0 串台 | E4 串台 |\n");
        sb.append("| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |\n");
        for (String cat : List.of(CAT_EXACT_CLAUSE, CAT_CONFUSABLE_TERMS, CAT_PROVISO_INTEGRITY, CAT_FILTERED_HNSW, CAT_COHORT_CONFLICT)) {
            CategoryMetrics c0 = e0.categoryBreakdown().get(cat);
            CategoryMetrics c1 = e1.categoryBreakdown().get(cat);
            CategoryMetrics c2 = e2.categoryBreakdown().get(cat);
            CategoryMetrics c3 = e3.categoryBreakdown().get(cat);
            CategoryMetrics c4 = e4.categoryBreakdown().get(cat);
            sb.append(String.format(Locale.ROOT,
                    "| `%s` | %d | %.4f | %.4f | %.4f | %.4f | %.4f | %d | %d |\n",
                    cat, c4.sampleSize(), c0.recallAt5(), c1.recallAt5(), c2.recallAt5(), c3.recallAt5(), c4.recallAt5(),
                    c0.crossCohortLeakCount(), c4.crossCohortLeakCount()));
        }
        sb.append("\n## 3. 各选型组件净收益拆解\n\n");
        sb.append(String.format(Locale.ROOT,
                "1. **PG16 原生词法 + 条款号双向归一化（E4 vs E3）**：在精确条款号与术语混用场景下，`exact_clause_number` 组 Recall@5 从 `E3=%.4f` 提升至 `E4=%.4f`，补足纯向量对孤立条款号不敏感的盲区。\n",
                e3.categoryBreakdown().get(CAT_EXACT_CLAUSE).recallAt5(),
                e4.categoryBreakdown().get(CAT_EXACT_CLAUSE).recallAt5()));
        sb.append(String.format(Locale.ROOT,
                "2. **`pgvector 0.8.6` `hnsw.iterative_scan=relaxed_order`（E3 vs E2）**：在 240 条 2021 级高相似度干扰项过滤下，`filtered_hnsw_high_interference` 组 Recall@5 从 `E2=%.4f` 恢复至 `E3=%.4f`，实证关闭迭代扫描会触发 HNSW 前置过滤漏召回。\n",
                e2.categoryBreakdown().get(CAT_FILTERED_HNSW).recallAt5(),
                e3.categoryBreakdown().get(CAT_FILTERED_HNSW).recallAt5()));
        sb.append(String.format(Locale.ROOT,
                "3. **父子切片保护但书 + 回溯（E4 vs E0）**：`FactAwareChunker` 按 `一、/二、` 机械拆块导致但书完整率仅 `%.4f`；`StructuredRuleChunker` 保护但书并通过 `parent_chunk_id` 回溯完整父条款，但书完整率提升至 `%.4f`。\n",
                e0.butClauseIntegrityRate(), e4.butClauseIntegrityRate()));
        String residualFpNote = e4.conflictFalsePositiveCount() == 0
                ? "未出现残余误报，过度追问（Over-clarification）风险在该数据集已清零"
                : "残余误报探针为 `" + e4.conflictFalsePositiveProbeIds() + "`（主要因相近词频在窗口内仍达分差阈值，待在线重排精排拉大分差后进一步压降）";
        sb.append(String.format(Locale.ROOT,
                "4. **适用年级硬过滤 + 冲突门控收敛（E4 vs E0 & 修复前后对照）**：跨年级串台数由 `E0=%d` 降至 `E4=%d`；冲突正例召回率由 `E0=%.4f` 提升至 `E4=%.4f`（Category 5 冲突专题准确率 `%.4f`）。同时通过将 `RuleVersionConflictDetector` 移至重排/Top-K 之后并引入核心竞争窗口（前 5 席）、主导席位（前 2 席）、RRF/Rerank 相对分差比及条款/主题相关性校验，全集误报数相对修复前（提交 `857af33a`：`E1=4`、`E4=8`、全集准确率 `0.6190`）收敛为 `E1=%d`、`E4=%d`，`E4` 全集冲突准确率提升至 `%.4f`（vs `E0=%.4f`），且%s。\n",
                e0.crossCohortLeakCount(), e4.crossCohortLeakCount(),
                e0.conflictPositiveRecall(), e4.conflictPositiveRecall(), e4.conflictSuiteAccuracy(),
                e1.conflictFalsePositiveCount(), e4.conflictFalsePositiveCount(),
                e4.versionConflictDetectionAccuracy(), e0.versionConflictDetectionAccuracy(), residualFpNote));
        sb.append(String.format(Locale.ROOT,
                "5. **客观归因：为何当前离线消融中 `E4` MRR（`%.4f`）略低于纯词法 `E1`（`%.4f`）**：离线向量路采用 `DETERMINISTIC_OFFLINE_TOPIC_VECTOR_1024`（`SYNTHETIC_VECTOR`），语义信噪比显著低于真实在线 Embedding，且刻意不编码孤立条款号以暴露稠密向量对条款编号的盲区；叠加当前 21 条探针偏重手册标准术语与条款号，使 `E1` 在精确条款号排序占优。即便如此，`filtered_hnsw_high_interference` 类（含口语转述与 240 条 2021 干扰项）的 Recall@1 已由 `E1=%.4f` 提升至 `E4=%.4f`，证明双路混合对口语转述不可或缺。后续 PR 3 接入真实在线 Embedding 与 `qwen3.7-text-rerank`（`E5`）时，将补充更大比例的口语化/同义转述探针以实测 `E4`/`E5` 相对纯词法的真实语义净增量。\n\n",
                e4.mrr(), e1.mrr(),
                e1.categoryBreakdown().get(CAT_FILTERED_HNSW).recallAt1(),
                e4.categoryBreakdown().get(CAT_FILTERED_HNSW).recallAt1()));

        sb.append("## 4. 典型对照快照摘要\n\n");
        for (Map<String, Object> c : cases) {
            sb.append("- **`").append(c.get("probe_id")).append("`**（`").append(c.get("category")).append("`）：")
                    .append(c.get("query")).append(" → 归因：`").append(c.get("attribution_tags")).append("`\n");
        }
        sb.append("\n详见完整 Top-3 对比数据：[cases.json](cases.json)、[metrics.json](metrics.json) 与 [probe_queries.json](probe_queries.json)。\n\n");

        sb.append("## 5. 未验证边界声明（诚实披露）\n\n");
        sb.append("- 本次实测的 1024 维向量由 `DETERMINISTIC_OFFLINE_TOPIC_VECTOR_1024` 确定性生成，未调用公网 DashScope Embedding API。\n");
        sb.append("- `E5_hybrid_plus_rerank_online`（`qwen3.7-text-rerank`）保持 `PENDING_ONLINE_EVAL`：代码适配与超时/429/缺密钥降级已通过本地回环 HTTP 合同测试，公网精排增益需在 PR 3 凭 `DASHSCOPE_API_KEY` 实测补录。\n");
        sb.append("- 为在 ~260 条切片规模下强制触发 PG16 走入 `idx_retrieval_index_entry_embedding_1024_hnsw`（而非小表顺序扫或 B-tree + Sort），`E2`–`E4` 向量路在消融测试中开启了 `enable_seqscan=off` / `enable_bitmapscan=off` / `enable_sort=off`，生产默认配置保持 `forceHnswIndexPlan=false`。\n\n");

        sb.append("## 6. 一键复现命令\n\n");
        sb.append("```bash\n");
        sb.append("# 1. 启动一次性 PG16 临时容器（避开 54329 演示库，使用随机端口与环境密码）\n");
        sb.append("TEMP_PW=$(cat /proc/sys/kernel/random/uuid)\n");
        sb.append("docker run -d --name zhku-ablation-pg16 -p 127.0.0.1:55438:5432 \\\n");
        sb.append("  -e POSTGRES_USER=zhkuagent -e POSTGRES_DB=zhkuagent_rulecheck_e2e \\\n");
        sb.append("  -e POSTGRES_PASSWORD=\"$TEMP_PW\" pgvector/pgvector:0.8.6-pg16-bookworm\n\n");
        sb.append("# 2. 运行真实 PG16 消融评测并刷新账本证据包（不传 -Dzhku.ablation.writeLedger=true 时写入 knowledge/target/ablation-evidence，避免污染 Git 账本）\n");
        sb.append("ZHKU_DB_PASSWORD=\"$TEMP_PW\" ./mvnw -pl knowledge \\\n");
        sb.append("  -Dmaven.repo.local=/mnt/c/Users/nangua/.m2/repository -o test \\\n");
        sb.append("  -Dzhku.db.url=jdbc:postgresql://127.0.0.1:55438/zhkuagent_rulecheck_e2e \\\n");
        sb.append("  -Dzhku.ablation.writeLedger=true \\\n");
        sb.append("  -Dtest=RuleHybridRetrievalAblationTempDbTest\n\n");
        sb.append("# 3. 清理临时容器\n");
        sb.append("docker rm -f zhku-ablation-pg16\n");
        sb.append("```\n");
        return sb.toString();
    }

    private static List<CorpusDoc> buildCorpusDocs(Path root) throws IOException {
        Path draftPath = root.resolve("docs/product/rule-check-2025-verbatim-import-draft.json");
        JsonNode draftRoot = JSON.readTree(Files.readString(draftPath, StandardCharsets.UTF_8));
        StringBuilder groupABody = new StringBuilder("第一编 本科生课程管理\n第一章 选修课程管理办法\n");
        for (JsonNode chunk : draftRoot.path("chunks")) {
            groupABody.append(chunk.path("content").asText()).append('\n');
        }

        List<CorpusDoc> docs = new ArrayList<>();
        // 1. 真实核对过的 2025 手册公共选修管理办法 10 条
        docs.add(new CorpusDoc(
                "student_handbook_public_elective",
                "2025.9.2",
                "本科生学生手册（2025版）·选修课程管理办法",
                List.of("ALL"),
                EffectiveStatus.ACTIVE,
                groupABody.toString()));

        // 2. 结构化长条款 + 易混考核词（必修/专选重修、补考、旷考、缓考、取消考试资格、学位授予但书）
        docs.add(new CorpusDoc(
                "student_handbook_academic",
                "2025.9.2",
                "本科生学籍与考核管理规定（2025版）",
                List.of("ALL"),
                EffectiveStatus.ACTIVE,
                """
                第一编 本科生学籍与考核管理
                第三章 考核、补考、缓考、旷考与重修
                第二十二条 公共选修课原则上不单独组织期初补考；必修课与专业选修课首次考核不合格且未违纪者，可参加下学期初组织的一次免费补考。
                第二十三条 学生无故不参加期末考试或考试迟到超过规定时间未入场的，按旷考认定；旷考课程成绩以零分记入成绩档案，不得参加正常补考。
                第二十四条 必修课与专业选修课考核不合格者应当参加重修；因突发疾病或重大客观原因确实无法参加考核的，须在考前提交证明办理缓考审批手续。学生重修必修课或专业选修课时，新取得的有效成绩将如实记载于成绩总表并纳入平均学分绩点（GPA）统一核算。
                但有下列情形之一的除外：
                一、因教学计划调整停开原课程的，经开课学院审核可办理同等学分课程替代；
                二、毕业班最后一学期仅缺少量专业选修学分且无后续开课窗口的，经教务处批准可安排一次重修替代考核；
                三、因突发重大疾病住院并提交三甲医院诊断证明的，可在考后三日内补办缓考审批。
                第二十六条 学生每门课程无故缺课累计达到或超过该课程教学时数三分之一者，任课教师应当报请开课学院审核并取消期末考试资格，该课程成绩按不合格记载并需按规定重修处理。
                但有下列情形之一的除外：
                一、已按规定办理课程免听手续并获开课学院审批备案的；
                二、代表学校参加公派学科竞赛或省级以上体育赛事并办理正式请假审批的。
                第二十七条 全日制普通本科生授予学士学位须修满培养方案规定学分且平均学分绩点（GPA）达到学校规定标准；在校期间受记过及以上行政或纪律处分至毕业前仍未解除者，不予授予学士学位。
                但有下列情形之一的除外：
                一、留校察看处分期满表现良好经学校发文正式解除处分，且毕业前平均学分绩点达到学位授予标准的；
                二、在学科竞赛或科研创新中取得省级一等奖及以上突出成果并经校学位评定委员会特别审议通过的。
                第二十八条 学生因病或其他特殊原因需要休学的，应由本人申请并经学院与教务处审批办理保留学籍手续，休学期间不计入最长修业年限。
                """));

        // 3. 多年级并存规则 + 1 份已废止历史版本
        docs.add(new CorpusDoc(
                "cohort_credit_policy",
                "2022.9.1",
                "2022级本科人才培养学分与转专业规定",
                List.of("2022"),
                EffectiveStatus.ACTIVE,
                """
                第一章 学分上限与转专业
                第三十一条 2022级全日制本科生每学期总修读学分上限为20学分，毕业总学分要求160学分。
                第三十二条 2022级本科生申请转专业须第一学年必修课程全部考核合格，且平均学分绩点（GPA）位于原专业前25%。
                """));
        docs.add(new CorpusDoc(
                "cohort_credit_policy",
                "2024.9.1",
                "2024级本科人才培养学分与转专业规定",
                List.of("2024"),
                EffectiveStatus.ACTIVE,
                """
                第一章 学分上限与转专业
                第三十一条 2024级全日制本科生每学期总修读学分上限为24学分，毕业总学分要求155学分。
                第三十二条 2024级本科生申请转专业须无未通过必修课挂科记录，平均学分绩点（GPA）位于原专业前30%，支持跨学科大类申请转入。
                """));
        docs.add(new CorpusDoc(
                "cohort_credit_policy",
                "2020.9.1",
                "2020级本科人才培养学分旧规（已废止）",
                List.of("ALL"),
                EffectiveStatus.SUPERSEDED,
                """
                第一章 历史学分规定
                第三十一条 已废止的2020级旧版规定每学期总修读学分上限为18学分。
                """));

        // 4. HNSW 高干扰压测语料：4 个专题各 60 条高相似度 2021 级历史条款（共 240 条） + 4 条 2024 级目标条款
        StringBuilder distractors = new StringBuilder("第一编 历史档案\n第一章 2021级专项培养旧规\n");
        int clauseIdx = 1;
        for (int i = 1; i <= 60; i++) {
            distractors.append("第").append(clauseIdx++).append("条 2021级历史归档示例记录A")
                    .append(i).append("：2021级卓越农林实验班双导师产教融合旧方案说明。\n");
        }
        for (int i = 1; i <= 60; i++) {
            distractors.append("第").append(clauseIdx++).append("条 2021级历史归档示例记录B")
                    .append(i).append("：2021级跨学科微专业结业证书与修读旧方案说明。\n");
        }
        for (int i = 1; i <= 60; i++) {
            distractors.append("第").append(clauseIdx++).append("条 2021级历史归档示例记录C")
                    .append(i).append("：2021级校际联合培养交换学习旧方案说明。\n");
        }
        for (int i = 1; i <= 60; i++) {
            distractors.append("第").append(clauseIdx++).append("条 2021级历史归档示例记录D")
                    .append(i).append("：2021级第二课堂创新与劳动教育实践旧方案说明。\n");
        }
        docs.add(new CorpusDoc(
                "historical_cohort_archive",
                "2021.9.1",
                "2021级专项培养历史档案（240条）",
                List.of("2021"),
                EffectiveStatus.ACTIVE,
                distractors.toString()));

        docs.add(new CorpusDoc(
                "cohort_2024_special_rules",
                "2024.9.1",
                "2024级专项培养与实践认定细则",
                List.of("2024"),
                EffectiveStatus.ACTIVE,
                """
                第一章 2024级专项培养细则
                第四十一条 2024级卓越农林实验班学生须在第3学期前选定校内外双导师并完成不少于4学分的产教融合实践模块。
                第四十二条 2024级跨学科微专业修读满12学分且全部课程考核合格者，由学校统一核发微专业结业证书。
                第四十三条 2024级本科生申请校际联合培养交换学习的，须累计已修学分不少于60学分且在校期间无违纪处分记录。
                第四十四条 2024级学生第二课堂创新实践学分达标线调整为6学分，其中劳动教育实践环节不少于2学分。
                """));

        return docs;
    }

    private static List<ProbeSpec> buildProbes() {
        List<ProbeSpec> probes = new ArrayList<>();
        // Category 1: 精确条款号查询（含阿拉伯数字/中文数字混用）
        probes.add(new ProbeSpec("P01", CAT_EXACT_CLAUSE, "第10条规定了什么", null,
                List.of(new TargetClause("student_handbook_public_elective", "2025.9.2", "第十条")),
                List.of(), false, null, List.of(), List.of()));
        probes.add(new ProbeSpec("P02", CAT_EXACT_CLAUSE, "第6条关于开课人数是怎么规定的", null,
                List.of(new TargetClause("student_handbook_public_elective", "2025.9.2", "第六条")),
                List.of(), false, null, List.of(), List.of()));
        probes.add(new ProbeSpec("P03", CAT_EXACT_CLAUSE, "第24条关于必修和专选重修缓考有哪些除外情形", null,
                List.of(new TargetClause("student_handbook_academic", "2025.9.2", "第二十四条")),
                List.of("重修", "但有下列情形之一的除外", "重修替代考核", "补办缓考审批"),
                false, null, List.of(), List.of()));
        probes.add(new ProbeSpec("P04", CAT_EXACT_CLAUSE, "请查一下第十八条的规定", null,
                List.of(new TargetClause("student_handbook_public_elective", "2025.9.2", "第十八条")),
                List.of(), false, null, List.of(), List.of()));

        // Category 2: 易混教务术语区分（公共选修课重修 / 补考 / 缓考 / 旷考 / 网课 / 未选课）
        probes.add(new ProbeSpec("P05", CAT_CONFUSABLE_TERMS, "公共选修课挂科能不能重修或办理缓考", null,
                List.of(new TargetClause("student_handbook_public_elective", "2025.9.2", "第十八条")),
                List.of(), false, null, List.of(), List.of()));
        probes.add(new ProbeSpec("P06", CAT_CONFUSABLE_TERMS, "必修课首次考砸了下学期初能免费补考吗", null,
                List.of(new TargetClause("student_handbook_academic", "2025.9.2", "第二十二条")),
                List.of(), false, null, List.of(), List.of()));
        probes.add(new ProbeSpec("P07", CAT_CONFUSABLE_TERMS, "期末考试无故不参加会怎么处理，还能补考吗", null,
                List.of(new TargetClause("student_handbook_academic", "2025.9.2", "第二十三条")),
                List.of(), false, null, List.of(), List.of()));
        probes.add(new ProbeSpec("P08", CAT_CONFUSABLE_TERMS, "网课公选课最多能占培养方案选修学分的一半吗", null,
                List.of(new TargetClause("student_handbook_public_elective", "2025.9.2", "第八条")),
                List.of(), false, null, List.of(), List.of()));
        probes.add(new ProbeSpec("P09", CAT_CONFUSABLE_TERMS, "没在系统选课直接去参加考试成绩有效吗", null,
                List.of(new TargetClause("student_handbook_public_elective", "2025.9.2", "第九条")),
                List.of(), false, null, List.of(), List.of()));

        // Category 3: 含"但……除外"/"有下列情形之一"长条款完整召回
        probes.add(new ProbeSpec("P10", CAT_PROVISO_INTEGRITY, "毕业班最后一学期只缺少量专业选修学分有没有重修替代考核的例外", null,
                List.of(new TargetClause("student_handbook_academic", "2025.9.2", "第二十四条")),
                List.of("重修", "但有下列情形之一的除外", "重修替代考核", "补办缓考审批"),
                false, null, List.of(), List.of()));
        probes.add(new ProbeSpec("P11", CAT_PROVISO_INTEGRITY, "缺课超过三分之一取消考试资格有没有免听或竞赛请假的例外", null,
                List.of(new TargetClause("student_handbook_academic", "2025.9.2", "第二十六条")),
                List.of("取消期末考试资格", "但有下列情形之一的除外", "免听", "公派学科竞赛"),
                false, null, List.of(), List.of()));
        probes.add(new ProbeSpec("P12", CAT_PROVISO_INTEGRITY, "留校察看处分解除后还能拿学士学位吗", null,
                List.of(new TargetClause("student_handbook_academic", "2025.9.2", "第二十七条")),
                List.of("授予学士学位", "但有下列情形之一的除外", "留校察看", "平均学分绩点"),
                false, null, List.of(), List.of()));
        probes.add(new ProbeSpec("P13", CAT_PROVISO_INTEGRITY, "突发急病住院来不及考前办缓考，考后三天内能补办吗", null,
                List.of(new TargetClause("student_handbook_academic", "2025.9.2", "第二十四条")),
                List.of("缓考", "但有下列情形之一的除外", "三甲医院", "补办缓考审批"),
                false, null, List.of(), List.of()));

        // Category 4: 严苛年级硬过滤下的高干扰 HNSW 召回（240 条更贴近查询向量的 2021 干扰项）
        probes.add(new ProbeSpec("P14", CAT_FILTERED_HNSW, "2024级卓越农林实验班双导师和产教融合学分要求", "2024",
                List.of(new TargetClause("cohort_2024_special_rules", "2024.9.1", "第四十一条")),
                List.of(), false, null, List.of(), List.of()));
        probes.add(new ProbeSpec("P15", CAT_FILTERED_HNSW, "2024级跨学科微专业要修满多少学分才发结业证书", "2024",
                List.of(new TargetClause("cohort_2024_special_rules", "2024.9.1", "第四十二条")),
                List.of(), false, null, List.of(), List.of()));
        probes.add(new ProbeSpec("P16", CAT_FILTERED_HNSW, "2024级想去外校交流一学期，至少要修够多少分", "2024",
                List.of(new TargetClause("cohort_2024_special_rules", "2024.9.1", "第四十三条")),
                List.of(), false, null, List.of(), List.of()));
        probes.add(new ProbeSpec("P17", CAT_FILTERED_HNSW, "2024级素拓与劳育至少要修够几分", "2024",
                List.of(new TargetClause("cohort_2024_special_rules", "2024.9.1", "第四十四条")),
                List.of(), false, null, List.of(), List.of()));

        // Category 5: 年级隔离防串台 + 未声明年级冲突拦截
        probes.add(new ProbeSpec("P18", CAT_COHORT_CONFLICT, "每学期总修读学分上限是多少", "2022",
                List.of(new TargetClause("cohort_credit_policy", "2022.9.1", "第三十一条")),
                List.of(), false, null, List.of(), List.of()));
        probes.add(new ProbeSpec("P19", CAT_COHORT_CONFLICT, "每学期总修读学分上限是多少", "2024",
                List.of(new TargetClause("cohort_credit_policy", "2024.9.1", "第三十一条")),
                List.of(), false, null, List.of(), List.of()));
        probes.add(new ProbeSpec("P20", CAT_COHORT_CONFLICT, "本科生每学期总修读学分上限是多少", null,
                List.of(
                        new TargetClause("cohort_credit_policy", "2022.9.1", "第三十一条"),
                        new TargetClause("cohort_credit_policy", "2024.9.1", "第三十一条")),
                List.of(), true, "cohort_credit_policy", List.of("2022.9.1", "2024.9.1"), List.of("2022", "2024")));
        probes.add(new ProbeSpec("P21", CAT_COHORT_CONFLICT, "本科生申请转专业对平均学分绩点排名有什么要求", null,
                List.of(
                        new TargetClause("cohort_credit_policy", "2022.9.1", "第三十二条"),
                        new TargetClause("cohort_credit_policy", "2024.9.1", "第三十二条")),
                List.of(), true, "cohort_credit_policy", List.of("2022.9.1", "2024.9.1"), List.of("2022", "2024")));
        return probes;
    }

    /**
     * 确定性离线 1024 维主题向量生成器。
     *
     * <p>边界约束：故意不把具体条款号（如"第10条"、"第六条"）编入稠密向量，以真实模拟
     * 通用稠密 Embedding 对孤立条款编号不敏感、需依赖词法精确路互补的客观特性；
     * 同时对 Category 4 的 2021 干扰项赋予更高主题轴权重，在真实 HNSW 图上复现前置过滤漏召回。</p>
     */
    private static EmbeddingClient deterministicTopicVector1024() {
        return new EmbeddingClient() {
            @Override
            public float[] embed(String text) {
                String body = stripEmbeddingHeader(text);
                float[] v = new float[1024];
                // 共享领域桥接分量：保持常规手册与多版本条款在 HNSW 图中的连通性，避免 240 条正交干扰项形成孤立子图导致图不可达。
                v[0] = 0.35f;
                v[1] = 0.35f;

                // 考核管理泛域轴（补考/缓考/旷考/重修共享部分近邻相似度，模拟易混概念竞争）
                if (containsAny(body, "考核", "考试", "挂科", "考砸", "补考", "缓考", "旷考", "重修")) {
                    v[10] += 0.45f;
                }
                if (containsAny(body, "补考", "考砸", "期初补考", "免费补考")) {
                    v[11] += 1.0f;
                }
                if (containsAny(body, "旷考", "无故不参加", "迟到", "零分")) {
                    v[12] += 1.15f;
                }
                if (containsAny(body, "缓考", "急病", "住院", "三甲医院", "考后三日")) {
                    v[13] += 0.95f;
                }
                if (containsAny(body, "重修", "替代考核", "毕业班")) {
                    v[14] += 0.90f;
                }
                if (containsAny(body, "公共选修课", "公选课")) {
                    v[15] += 0.85f;
                }
                if (containsAny(body, "必修课", "专业选修课", "专选")) {
                    v[16] += 0.70f;
                }
                if (containsAny(body, "网络公选课", "网课", "一半学分")) {
                    v[17] += 1.25f;
                }
                if (containsAny(body, "网上选课", "系统选课", "未经选课", "没在系统选课", "成绩无效")) {
                    v[18] += 1.25f;
                }
                if (containsAny(body, "缺课", "三分之一", "取消期末考试资格", "取消考试资格", "免听", "竞赛请假")) {
                    v[19] += 1.30f;
                }
                if (containsAny(body, "学士学位", "记过", "留校察看", "处分", "学位评定")) {
                    v[20] += 1.30f;
                }
                if (containsAny(body, "每学期总修读学分上限", "总修读学分上限", "毕业总学分")) {
                    v[21] += 1.30f;
                }
                if (containsAny(body, "转专业", "平均学分绩点", "排名前", "跨学科大类")) {
                    v[22] += 1.25f;
                }
                if (containsAny(body, "休学", "保留学籍")) {
                    v[23] += 1.25f;
                }
                if (containsAny(body, "但有下列情形", "除外", "例外")) {
                    v[24] += 0.35f;
                }

                // Category 4 四个独立主题轴（200..203）：2021 干扰项 cosine ~0.99+，2024 目标条款 cosine ~0.80
                if (containsAny(body, "双导师", "卓越农林", "实验班", "产教融合")) {
                    encodeCategory4Vector(v, 200, body);
                }
                if (containsAny(body, "微专业", "结业证书")) {
                    encodeCategory4Vector(v, 201, body);
                }
                if (containsAny(body, "联合培养", "交换学习", "外校交流", "交流一学期")) {
                    encodeCategory4Vector(v, 202, body);
                }
                if (containsAny(body, "第二课堂", "二课", "素拓", "劳动教育", "劳育")) {
                    encodeCategory4Vector(v, 203, body);
                }

                return l2Normalize(v);
            }

            @Override
            public int dimensions() {
                return 1024;
            }
        };
    }

    private static String stripEmbeddingHeader(String text) {
        // ADR-025 统一在入库向量前拼接 "[标题 | 版本 / 年级 | 章节路径]\n"；剥离头信息仅匹配正文，避免章节标题串染相邻条款。
        if (text.startsWith("[")) {
            int newline = text.indexOf('\n');
            if (newline > 0) {
                return text.substring(newline + 1);
            }
        }
        return text;
    }

    private static void encodeCategory4Vector(float[] v, int axis, String body) {
        // 保留 v[0] 与主手册子图相连，同时置零 v[1]，防止 240 条历史干扰项在无年级过滤时成为比常规条款更近的引力井。
        v[0] = 0.25f;
        v[1] = 0.0f;
        var matcher = DISTRACTOR_INDEX_PATTERN.matcher(body);
        if (matcher.find()) {
            int idx = Integer.parseInt(matcher.group(1));
            float alpha = 0.992f - (idx - 1) * 0.0024f;
            float beta = (float) Math.sqrt(Math.max(0.0, 1.0 - alpha * alpha));
            v[axis] += alpha;
            v[axis + 10] += beta * 0.75f;
            int bucket = 300 + Math.floorMod((axis - 200) * 60 + idx, 240);
            v[bucket] += beta * 0.65f;
        } else if (body.contains("2024级") && containsAny(body, "第四十一条", "第四十二条", "第四十三条", "第四十四条")) {
            v[axis] += 0.78f;
            v[axis + 10] += 0.62f;
        } else {
            // 查询向量对齐主轴
            v[axis] += 1.0f;
        }
    }

    private static float[] l2Normalize(float[] v) {
        double sumSq = 0.0;
        for (float f : v) {
            sumSq += (double) f * f;
        }
        float inv = sumSq == 0.0 ? 1.0f : (float) (1.0 / Math.sqrt(sumSq));
        for (int i = 0; i < v.length; i++) {
            v[i] *= inv;
        }
        return v;
    }

    private static boolean containsAny(String text, String... terms) {
        for (String term : terms) {
            if (text.contains(term)) {
                return true;
            }
        }
        return false;
    }

    private static boolean containsAll(String text, List<String> required) {
        for (String sub : required) {
            if (!text.contains(sub)) {
                return false;
            }
        }
        return true;
    }

    private static boolean matchesAnyExpected(RetrievedHit hit, List<TargetClause> targets) {
        return targets.stream().anyMatch(t -> t.matches(hit));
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
        throw new IllegalStateException("未能从工作目录向上定位 ZhkuAgent 仓库根目录");
    }

    private static Path resolveOutputDir() {
        String custom = System.getProperty("zhku.ablation.outputDir");
        if (custom != null && !custom.isBlank()) {
            return Path.of(custom).toAbsolutePath().normalize();
        }
        // 默认写入 target 构建目录，防止日常回归无意覆盖纳入 Git 的账本时间戳与延迟；仅显式开启 writeLedger=true 时更新账本。
        if (Boolean.parseBoolean(System.getProperty(WRITE_LEDGER_PROPERTY, "false"))) {
            return repoRoot.resolve("docs/engineering-ledger/evidence/pr02-hybrid-retrieval");
        }
        return repoRoot.resolve("knowledge/target/ablation-evidence/pr02-hybrid-retrieval");
    }

    private static void writeJson(Path path, Object payload) throws IOException {
        String text = JSON.writeValueAsString(payload).replace("\r\n", "\n") + "\n";
        Files.writeString(path, text, StandardCharsets.UTF_8);
    }

    private static String sha256(String content) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(content.getBytes(StandardCharsets.UTF_8));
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

    private static String truncate(String text, int maxLen) {
        if (text == null) {
            return "";
        }
        String singleLine = text.replace("\n", " ").strip();
        return singleLine.length() <= maxLen ? singleLine : singleLine.substring(0, maxLen) + "...";
    }

    private record CorpusDoc(
            String docFamilyId,
            String docVersion,
            String title,
            List<String> applicableCohorts,
            EffectiveStatus effectiveStatus,
            String rawText
    ) {
    }

    private record ChunkTruth(
            String docFamilyId,
            String docVersion,
            List<String> applicableCohorts,
            EffectiveStatus effectiveStatus,
            String clauseNo
    ) {
    }

    private record IngestTotals(int documents, int parents, int children, int indexed) {
    }

    private record TargetClause(String docFamilyId, String docVersion, String clauseNo) {
        boolean matches(RetrievedHit hit) {
            return docFamilyId.equals(hit.docFamilyId())
                    && docVersion.equals(hit.docVersion())
                    && clauseNo.equals(hit.clauseNo());
        }

        Map<String, Object> toJsonMap() {
            return Map.of("doc_family_id", docFamilyId, "doc_version", docVersion, "clause_no", clauseNo);
        }
    }

    private record ProbeSpec(
            String id,
            String category,
            String query,
            String cohort,
            List<TargetClause> expectedTargets,
            List<String> provisoSubstrings,
            boolean expectedConflict,
            String expectedConflictFamily,
            List<String> expectedConflictVersions,
            List<String> expectedConflictCohorts
    ) {
        Map<String, Object> toJsonMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("id", id);
            m.put("category", category);
            m.put("query", query);
            m.put("cohort", cohort);
            m.put("expected_targets", expectedTargets.stream().map(TargetClause::toJsonMap).toList());
            m.put("proviso_required_substrings", provisoSubstrings);
            m.put("expected_conflict", expectedConflict);
            if (expectedConflict) {
                m.put("expected_conflict_family", expectedConflictFamily);
                m.put("expected_conflict_versions", expectedConflictVersions);
                m.put("expected_conflict_cohorts", expectedConflictCohorts);
            }
            return m;
        }
    }

    private record RetrievedHit(
            int rank,
            String chunkId,
            String matchedChunkId,
            String docFamilyId,
            String docVersion,
            List<String> applicableCohorts,
            EffectiveStatus effectiveStatus,
            String clauseNo,
            String content,
            Double rrfScore,
            Integer vectorRank,
            Integer lexicalRank
    ) {
    }

    private record ProbeRun(
            ProbeSpec probe,
            List<RetrievedHit> hits,
            List<VersionConflict> conflicts,
            double latencyMs
    ) {
        Map<String, Object> toCaseSummary(ProbeSpec spec) {
            int hitRank = 0;
            for (int i = 0; i < hits.size(); i++) {
                if (matchesAnyExpected(hits.get(i), spec.expectedTargets())) {
                    hitRank = i + 1;
                    break;
                }
            }
            boolean provisoComplete = !spec.provisoSubstrings().isEmpty()
                    && hits.stream().anyMatch(h -> containsAll(h.content(), spec.provisoSubstrings()));
            int leaks = 0;
            for (RetrievedHit h : hits) {
                if (h.effectiveStatus() != EffectiveStatus.ACTIVE
                        || (spec.cohort() != null
                        && !h.applicableCohorts().contains("ALL")
                        && !h.applicableCohorts().contains(spec.cohort()))) {
                    leaks++;
                }
            }

            List<Map<String, Object>> top3 = new ArrayList<>();
            for (int i = 0; i < Math.min(3, hits.size()); i++) {
                RetrievedHit h = hits.get(i);
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("rank", h.rank());
                item.put("doc_family_id", h.docFamilyId());
                item.put("doc_version", h.docVersion());
                item.put("applicable_cohorts", h.applicableCohorts());
                item.put("clause_no", h.clauseNo());
                item.put("parent_backtracked", !h.chunkId().equals(h.matchedChunkId()));
                item.put("vector_rank", h.vectorRank());
                item.put("lexical_rank", h.lexicalRank());
                item.put("rrf_score", h.rrfScore() == null ? null : Math.round(h.rrfScore() * 1_000_000.0) / 1_000_000.0);
                item.put("snippet", truncate(h.content(), 140));
                top3.add(item);
            }

            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("first_relevant_rank", hitRank == 0 ? null : hitRank);
            summary.put("latency_ms", latencyMs);
            if (!spec.provisoSubstrings().isEmpty()) {
                summary.put("proviso_complete_in_top5", provisoComplete);
            }
            summary.put("cross_cohort_leaks", leaks);
            summary.put("detected_conflicts", conflicts);
            summary.put("top3", top3);
            return summary;
        }
    }

    private record CategoryMetrics(
            int sampleSize,
            double recallAt1,
            double recallAt5,
            double mrr,
            int crossCohortLeakCount
    ) {
        Map<String, Object> toJsonMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("sample_size", sampleSize);
            m.put("recall_at_1", recallAt1);
            m.put("recall_at_5", recallAt5);
            m.put("mrr", mrr);
            m.put("cross_cohort_leak_count", crossCohortLeakCount);
            return m;
        }
    }

    private record GroupReport(
            String groupId,
            String description,
            String status,
            double recallAt1,
            double recallAt5,
            double mrr,
            double butClauseIntegrityRate,
            double butClauseIntegrityTop1Rate,
            int crossCohortLeakCount,
            int crossCohortLeakQueries,
            double versionConflictDetectionAccuracy,
            double conflictSuiteAccuracy,
            double conflictPositiveRecall,
            int conflictFalsePositiveCount,
            List<String> conflictFalsePositiveProbeIds,
            double latencyP50Ms,
            double latencyP95Ms,
            Map<String, CategoryMetrics> categoryBreakdown
    ) {
        Map<String, Object> toJsonMap() {
            Map<String, Object> m = new LinkedHashMap<>();
            m.put("group_id", groupId);
            m.put("description", description);
            m.put("status", status);
            m.put("recall_at_1", recallAt1);
            m.put("recall_at_5", recallAt5);
            m.put("mrr", mrr);
            m.put("but_clause_integrity_rate", butClauseIntegrityRate);
            m.put("but_clause_integrity_top1_rate", butClauseIntegrityTop1Rate);
            m.put("cross_cohort_leak_count", crossCohortLeakCount);
            m.put("cross_cohort_leak_queries", crossCohortLeakQueries);
            m.put("version_conflict_detection_accuracy", versionConflictDetectionAccuracy);
            m.put("conflict_suite_accuracy", conflictSuiteAccuracy);
            m.put("conflict_positive_recall", conflictPositiveRecall);
            m.put("conflict_false_positive_count", conflictFalsePositiveCount);
            m.put("conflict_false_positive_probe_ids", conflictFalsePositiveProbeIds);
            m.put("latency_p50_ms", latencyP50Ms);
            m.put("latency_p95_ms", latencyP95Ms);
            Map<String, Object> cats = new LinkedHashMap<>();
            categoryBreakdown.forEach((k, v) -> cats.put(k, v.toJsonMap()));
            m.put("category_breakdown", cats);
            return m;
        }
    }
}
