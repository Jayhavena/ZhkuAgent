package com.zhku.knowledge.retrieval.structured;

import com.zhku.knowledge.testing.TestLayers;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.zhku.knowledge.ZhkuDatabaseTestConfig;
import com.zhku.knowledge.ZhkuFlywayTestSupport;
import com.zhku.knowledge.retrieval.RetrieverUnavailableException;
import com.zhku.knowledge.retrieval.structured.DashScopeRerankConfig.Protocol;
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
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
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
 * PR 3 在线检索消融评测：真实 PG16 + 真实百炼 Embedding（{@code qwen3.7-text-embedding-flash}，必要时按白名单回退
 * {@code text-embedding-v4}）+ 真实百炼重排（{@code qwen3.7-text-rerank}）。
 *
 * <p>为什么必须单独建类而非混入离线回归：
 * <ul>
 *   <li>仅当显式开启 {@code -Dzhku.online.eval=true} 且提供 {@code DASHSCOPE_API_KEY} 时运行，确保离线 {@code mvn test}
 *       零公网调用、零密钥依赖；</li>
 *   <li>同库重跑 PR 2 原 21 题探针与新增 14 题口语转述探针，回填 PR 2 账本中占位为
 *       {@code PENDING_ONLINE_EVAL} 的 {@code E5_hybrid_plus_rerank_online} 指标并量化语义/精排净收益。</li>
 * </ul>
 */
@Timeout(300)
@Tag(TestLayers.TEMPDB)
@Tag(TestLayers.ONLINE)
class RuleHybridOnlineAblationTempDbTest {

    private static final Pattern ISOLATED =
            Pattern.compile("^jdbc:postgresql://127\\.0\\.0\\.1:([0-9]{4,5})/zhkuagent_rulecheck_e2e$");
    private static final ObjectMapper JSON = new ObjectMapper()
            .findAndRegisterModules()
            .enable(SerializationFeature.INDENT_OUTPUT);

    private static final String ONLINE_PROFILE_ID = "ablation-pr3-online-1024";
    private static final String WRITE_LEDGER_PROPERTY = "zhku.ablation.writeLedger";
    private static final String ONLINE_EVAL_PROPERTY = "zhku.online.eval";
    private static final String VERIFICATION_LEVEL = "REAL_PG16 + REAL_ONLINE_API";
    private static final int TOP_K = 5;
    private static final int CANDIDATE_LIMIT = 20;

    private static final String CAT_EXACT_CLAUSE = "exact_clause_number";
    private static final String CAT_CONFUSABLE_TERMS = "confusable_academic_terms";
    private static final String CAT_PROVISO_INTEGRITY = "long_clause_proviso_integrity";
    private static final String CAT_FILTERED_HNSW = "filtered_hnsw_high_interference";
    private static final String CAT_COHORT_CONFLICT = "cohort_isolation_and_conflict";
    private static final String CAT_COLLOQUIAL = "colloquial_paraphrase";

    private static HikariDataSource dataSource;
    private static JdbcTemplate jdbc;
    private static Path repoRoot;
    private static String postgresVersion = "";

    @BeforeAll
    static void migrateCleanPg16TempDb() {
        Assumptions.assumeTrue(
                Boolean.parseBoolean(System.getProperty(ONLINE_EVAL_PROPERTY, "false")),
                "未开启 -Dzhku.online.eval=true：跳过在线百炼检索消融评测");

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
        hikari.setMaximumPoolSize(8);
        hikari.setPoolName("zhku-pr3-online-ablation-pg16");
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
    void runsRealOnlineAblationAndBackfillsE5WithColloquialExpansion() throws Exception {
        ResolvedEmbedder resolvedEmbedder = resolveOnlineEmbeddingClient();
        DashScopeHttpEmbeddingClient embedder = resolvedEmbedder.client();

        String rerankModel = System.getProperty("zhku.dashscope.rerank.model", DashScopeRerankConfig.DEFAULT_MODEL);
        DashScopeRerankConfig rerankConfig = new DashScopeRerankConfig(
                true,
                DashScopeRerankConfig.DEFAULT_ENDPOINT,
                rerankModel,
                DashScopeRerankConfig.DEFAULT_API_KEY_ENV_VAR,
                TOP_K,
                DashScopeRerankConfig.DEFAULT_INSTRUCT,
                Duration.ofSeconds(5),
                Duration.ofSeconds(10),
                Protocol.OPENAI_COMPATIBLE);
        DashScopeHttpRulePassageReranker onlineReranker = new DashScopeHttpRulePassageReranker(rerankConfig);

        List<CorpusDoc> corpus = buildCorpusDocs(repoRoot);
        cleanKnowledgeTables();
        IngestTotals totals = ingestStructuredCorpus(corpus, embedder);
        runAnalyze();

        List<ProbeSpec> pr2Probes = buildOriginal21Probes();
        List<ProbeSpec> colloquial14Probes = buildColloquial14Probes();
        List<ProbeSpec> all35Probes = new ArrayList<>(pr2Probes.size() + colloquial14Probes.size());
        all35Probes.addAll(pr2Probes);
        all35Probes.addAll(colloquial14Probes);

        var e1Lexical = new PgHybridRuleRetriever(
                dataSource, ONLINE_PROFILE_ID, embedder, new NoOpRulePassageReranker(),
                PgHybridRuleRetriever.DEFAULT_RRF_K, new RetrievalOptions(false, true, false, false));
        var e4RealHybrid = new PgHybridRuleRetriever(
                dataSource, ONLINE_PROFILE_ID, embedder, new NoOpRulePassageReranker(),
                PgHybridRuleRetriever.DEFAULT_RRF_K, new RetrievalOptions(true, true, true, true));
        var e5OnlineRerank = new PgHybridRuleRetriever(
                dataSource, ONLINE_PROFILE_ID, embedder, onlineReranker,
                PgHybridRuleRetriever.DEFAULT_RRF_K, new RetrievalOptions(true, true, true, true));

        List<ProbeRun> e1Runs35 = executeRetriever("E1_online_eval", e1Lexical, all35Probes);
        List<ProbeRun> e4Runs35 = executeRetriever("E4_real_embed", e4RealHybrid, all35Probes);
        List<ProbeRun> e5Runs35 = executeRetriever("E5_real_rerank", e5OnlineRerank, all35Probes);

        List<ProbeRun> e4Runs21 = e4Runs35.subList(0, pr2Probes.size());
        List<ProbeRun> e5Runs21 = e5Runs35.subList(0, pr2Probes.size());
        List<ProbeRun> e1RunsCol14 = e1Runs35.subList(pr2Probes.size(), all35Probes.size());
        List<ProbeRun> e4RunsCol14 = e4Runs35.subList(pr2Probes.size(), all35Probes.size());
        List<ProbeRun> e5RunsCol14 = e5Runs35.subList(pr2Probes.size(), all35Probes.size());

        GroupReport e4Report21 = summarizeGroup("E4_real_embedding_hybrid",
                "PR 2 同库 21 题 + 真实百炼 Embedding 混合检索（RRF，无重排）", pr2Probes, e4Runs21);
        GroupReport e5Report21 = summarizeGroup("E5_hybrid_plus_rerank_online",
                "PR 2 完整混合链路 + 真实百炼 " + rerankModel + " 重排（REAL_PG16 + REAL_ONLINE_API）",
                pr2Probes, e5Runs21);

        GroupReport e1ReportCol14 = summarizeGroup("E1_colloquial_14",
                "14 题口语转述集 - 仅 PG 词法路", colloquial14Probes, e1RunsCol14);
        GroupReport e4ReportCol14 = summarizeGroup("E4_colloquial_14",
                "14 题口语转述集 - 真实 Embedding 混合检索", colloquial14Probes, e4RunsCol14);
        GroupReport e5ReportCol14 = summarizeGroup("E5_colloquial_14",
                "14 题口语转述集 - 真实 Embedding + " + rerankModel + " 精排", colloquial14Probes, e5RunsCol14);

        GroupReport e1Report35 = summarizeGroup("E1_all_35", "35 题全集 - 仅词法", all35Probes, e1Runs35);
        GroupReport e4Report35 = summarizeGroup("E4_all_35", "35 题全集 - 真实 Embedding 混合", all35Probes, e4Runs35);
        GroupReport e5Report35 = summarizeGroup("E5_all_35", "35 题全集 - 真实 Embedding + 精排", all35Probes, e5Runs35);

        assertThat(e4Report21.crossCohortLeakCount()).isZero();
        assertThat(e5Report21.crossCohortLeakCount()).isZero();
        assertThat(e5Report35.crossCohortLeakCount()).isZero();
        assertThat(e5Report21.butClauseIntegrityRate()).isEqualTo(1.0);
        assertThat(e5Report21.conflictPositiveRecall()).isEqualTo(1.0);
        assertThat(e5Report35.rerankAppliedCount()).isGreaterThan(0);

        Path outputDir = resolveOutputDir();
        Files.createDirectories(outputDir);
        writeArtifacts(outputDir, resolvedEmbedder, rerankModel, totals,
                e4Report21, e5Report21,
                e1ReportCol14, e4ReportCol14, e5ReportCol14,
                e1Report35, e4Report35, e5Report35,
                all35Probes, e1Runs35, e4Runs35, e5Runs35);
    }

    private ResolvedEmbedder resolveOnlineEmbeddingClient() {
        String requested = System.getProperty("zhku.dashscope.embedding.model", DashScopeEmbeddingConfig.DEFAULT_MODEL);
        DashScopeHttpEmbeddingClient primary = new DashScopeHttpEmbeddingClient(
                DashScopeEmbeddingConfig.defaults().withModel(requested));
        try {
            primary.embed("学生手册选修课程学分规定");
            return new ResolvedEmbedder(primary, requested, null);
        } catch (RetrieverUnavailableException unsupported) {
            String msg = unsupported.getMessage() == null ? "" : unsupported.getMessage();
            if (!DashScopeEmbeddingConfig.FALLBACK_MODEL.equals(requested)
                    && (msg.contains("status=400") || msg.contains("status=404") || msg.contains("Model"))) {
                DashScopeHttpEmbeddingClient fallback = new DashScopeHttpEmbeddingClient(
                        DashScopeEmbeddingConfig.defaults().withModel(DashScopeEmbeddingConfig.FALLBACK_MODEL));
                fallback.embed("学生手册选修课程学分规定");
                String note = "请求模型 " + requested + " 返回接口未开放/不可用（" + msg
                        + "），按授权回退使用 " + DashScopeEmbeddingConfig.FALLBACK_MODEL;
                return new ResolvedEmbedder(fallback, DashScopeEmbeddingConfig.FALLBACK_MODEL, note);
            }
            throw unsupported;
        }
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

    private IngestTotals ingestStructuredCorpus(List<CorpusDoc> corpus, DashScopeHttpEmbeddingClient embedder) {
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
                    structured, ONLINE_PROFILE_ID, "dashscope", embedder.model(),
                    embedder, VersionMode.COEXIST_BY_COHORT);
            parents += result.parentChunks();
            children += result.childChunks();
            indexed += result.indexedEntries();
        }
        return new IngestTotals(corpus.size(), parents, children, indexed);
    }

    private List<ProbeRun> executeRetriever(String label, PgHybridRuleRetriever retriever, List<ProbeSpec> probes) {
        List<ProbeRun> runs = new ArrayList<>(probes.size());
        for (ProbeSpec probe : probes) {
            var req = new RuleRetrievalRequest(
                    probe.query(), probe.cohort(), null, CANDIDATE_LIMIT, TOP_K,
                    "pr3-" + label + "-" + probe.id());
            long startNs = System.nanoTime();
            PgHybridRuleRetriever.TimedRetrievalResult timed = retriever.retrieveWithTelemetry(req);
            double totalMs = (System.nanoTime() - startNs) / 1_000_000.0;
            RuleRetrievalResult result = timed.result();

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
                        p.rerankScore(),
                        p.vectorRank(),
                        p.lexicalRank()));
            }
            runs.add(new ProbeRun(
                    probe, hits, result.versionConflicts(), round2(totalMs),
                    timed.retrievalMs(), timed.rerankMs(), result.rerankApplied(), result.rerankDegraded()));
        }
        return runs;
    }

    private void writeArtifacts(
            Path outputDir,
            ResolvedEmbedder resolvedEmbedder,
            String rerankModel,
            IngestTotals totals,
            GroupReport e4Report21,
            GroupReport e5Report21,
            GroupReport e1ReportCol14,
            GroupReport e4ReportCol14,
            GroupReport e5ReportCol14,
            GroupReport e1Report35,
            GroupReport e4Report35,
            GroupReport e5Report35,
            List<ProbeSpec> all35Probes,
            List<ProbeRun> e1Runs35,
            List<ProbeRun> e4Runs35,
            List<ProbeRun> e5Runs35
    ) throws IOException {
        boolean writingLedger = Boolean.parseBoolean(System.getProperty(WRITE_LEDGER_PROPERTY, "false"));
        Path metricsPath = outputDir.resolve("metrics.json");
        Map<String, Object> metricsRoot;
        if (Files.isRegularFile(metricsPath)) {
            metricsRoot = JSON.readValue(Files.readString(metricsPath, StandardCharsets.UTF_8),
                    new TypeReference<>() { });
        } else {
            metricsRoot = new LinkedHashMap<>();
        }

        // 若是从零输出到 target 目录，补齐基本顶层元信息；若更新账本则保留离线 E0..E4 并回填 E4_real 与 E5。
        metricsRoot.putIfAbsent("schemaVersion", 1);
        metricsRoot.put("topic", "pr02-hybrid-retrieval");
        metricsRoot.put("online_evaluated_at", Instant.now().toString());
        metricsRoot.put("online_verification_level", VERIFICATION_LEVEL);
        if (!writingLedger || !"REAL_PG16 + SYNTHETIC_VECTOR".equals(metricsRoot.get("verification_level"))) {
            metricsRoot.put("verification_level", VERIFICATION_LEVEL);
        }
        metricsRoot.put("online_postgres_version", postgresVersion);
        metricsRoot.put("online_embedding_model", resolvedEmbedder.actualModel());
        if (resolvedEmbedder.fallbackNote() != null) {
            metricsRoot.put("online_embedding_fallback_note", resolvedEmbedder.fallbackNote());
        }
        metricsRoot.put("online_embedding_dimensions", resolvedEmbedder.client().dimensions());
        metricsRoot.put("online_embedding_total_tokens", resolvedEmbedder.client().cumulativeTotalTokens());
        metricsRoot.put("online_rerank_model", rerankModel);
        metricsRoot.put("online_corpus_indexed_entries", totals.indexed());

        @SuppressWarnings("unchecked")
        Map<String, Object> candidates = (Map<String, Object>) metricsRoot.computeIfAbsent(
                "candidates", ignored -> new LinkedHashMap<>());

        Map<String, Object> e4RealMap = new LinkedHashMap<>(e4Report21.toJsonMap());
        e4RealMap.put("verification_level", VERIFICATION_LEVEL);
        e4RealMap.put("embedding_mode", resolvedEmbedder.actualModel());
        candidates.put("E4_real_embedding_hybrid", e4RealMap);

        Map<String, Object> e5Map = new LinkedHashMap<>(e5Report21.toJsonMap());
        e5Map.put("verification_level", VERIFICATION_LEVEL);
        e5Map.put("embedding_mode", resolvedEmbedder.actualModel());
        e5Map.put("rerank_model", rerankModel);
        candidates.put("E5_hybrid_plus_rerank_online", e5Map);

        Map<String, Object> colloquialExpansion = new LinkedHashMap<>();
        colloquialExpansion.put("verification_level", VERIFICATION_LEVEL);
        colloquialExpansion.put("embedding_mode", resolvedEmbedder.actualModel());
        colloquialExpansion.put("rerank_model", rerankModel);
        colloquialExpansion.put("colloquial_14_sample_size", 14);
        colloquialExpansion.put("combined_35_sample_size", 35);
        colloquialExpansion.put("colloquial_14", Map.of(
                "E1_lexical_only", e1ReportCol14.toJsonMap(),
                "E4_real_embedding_hybrid", e4ReportCol14.toJsonMap(),
                "E5_hybrid_plus_rerank_online", e5ReportCol14.toJsonMap()));
        colloquialExpansion.put("combined_35", Map.of(
                "E1_lexical_only", e1Report35.toJsonMap(),
                "E4_real_embedding_hybrid", e4Report35.toJsonMap(),
                "E5_hybrid_plus_rerank_online", e5Report35.toJsonMap()));
        metricsRoot.put("online_colloquial_expansion", colloquialExpansion);
        writeJson(metricsPath, metricsRoot);

        List<Map<String, Object>> onlineCases = new ArrayList<>();
        for (int i = 0; i < all35Probes.size(); i++) {
            ProbeSpec p = all35Probes.get(i);
            Map<String, Object> c = new LinkedHashMap<>();
            c.put("probe_id", p.id());
            c.put("category", p.category());
            c.put("query", p.query());
            c.put("cohort", p.cohort());
            c.put("E1_lexical", e1Runs35.get(i).toCaseSummary(p));
            c.put("E4_real_embedding", e4Runs35.get(i).toCaseSummary(p));
            c.put("E5_real_rerank", e5Runs35.get(i).toCaseSummary(p));
            onlineCases.add(c);
        }
        writeJson(outputDir.resolve("online_ablation_cases.json"), Map.of(
                "schemaVersion", 1,
                "verification_level", VERIFICATION_LEVEL,
                "embedding_model", resolvedEmbedder.actualModel(),
                "rerank_model", rerankModel,
                "probes_total", all35Probes.size(),
                "cases", onlineCases));

        updatePr02ReportWithOnlineSection(
                outputDir.resolve("report.md"),
                resolvedEmbedder, rerankModel,
                e4Report21, e5Report21,
                e1ReportCol14, e4ReportCol14, e5ReportCol14,
                e1Report35, e4Report35, e5Report35);
    }

    private static void updatePr02ReportWithOnlineSection(
            Path reportPath,
            ResolvedEmbedder resolvedEmbedder,
            String rerankModel,
            GroupReport e4Real21,
            GroupReport e521,
            GroupReport e1Col14,
            GroupReport e4Col14,
            GroupReport e5Col14,
            GroupReport e1All35,
            GroupReport e4All35,
            GroupReport e5All35
    ) throws IOException {
        String existing = Files.isRegularFile(reportPath)
                ? Files.readString(reportPath, StandardCharsets.UTF_8)
                : "# PR 2 混合检索真实 PG16 消融实证报告\n";

        String marker = "## 7. PR 3 在线实测回填（E4 真实向量 + E5 qwen3.7-text-rerank + 14 题口语转述扩展）";
        int idx = existing.indexOf(marker);
        String base = idx >= 0 ? existing.substring(0, idx).stripTrailing() : existing.stripTrailing();

        // 若已有 E5 占位行，在主表中同步回填实测指标，保持总表与第 7 节一致。
        String pendingRow = "| `E5_hybrid_plus_rerank_online` | `PENDING_ONLINE_EVAL` | `PENDING_ONLINE_EVAL` | `PENDING_ONLINE_EVAL` | `PENDING_ONLINE_EVAL` | `PENDING_ONLINE_EVAL` | `PENDING_ONLINE_EVAL` | `PENDING_ONLINE_EVAL` | `PENDING_ONLINE_EVAL` | - | - |";
        String measuredRow = String.format(Locale.ROOT,
                "| `E5_hybrid_plus_rerank_online` | %.4f | %.4f | %.4f | %.4f | %d | %.4f | %.4f (%d) | %.4f | %.2f | %.2f |",
                e521.recallAt1(), e521.recallAt5(), e521.mrr(), e521.butClauseIntegrityRate(),
                e521.crossCohortLeakCount(), e521.conflictPositiveRecall(),
                e521.versionConflictDetectionAccuracy(), e521.conflictFalsePositiveCount(),
                e521.conflictSuiteAccuracy(), e521.latencyP50Ms(), e521.latencyP95Ms());
        base = base.replace(pendingRow, measuredRow);

        StringBuilder section = new StringBuilder();
        section.append("\n\n").append(marker).append("\n\n");
        section.append("- **验证级别**：`").append(VERIFICATION_LEVEL).append("`\n");
        section.append("- **实际 Embedding 模型**：`").append(resolvedEmbedder.actualModel())
                .append("`（`dimensions=1024`，累计消耗 Token=").append(resolvedEmbedder.client().cumulativeTotalTokens()).append("）");
        if (resolvedEmbedder.fallbackNote() != null) {
            section.append(" — ").append(resolvedEmbedder.fallbackNote());
        }
        section.append("\n");
        section.append("- **实际 Rerank 模型**：`").append(rerankModel).append("`（35 题实测生效 `")
                .append(e5All35.rerankAppliedCount()).append("/35`，降级 `")
                .append(e5All35.rerankDegradedCount()).append("`）\n\n");

        section.append("### 7.1 PR 2 原 21 题真实公网回填对照\n\n");
        section.append("| 实验组 | Recall@1 | Recall@5 | MRR | 但书完整率 | 跨年级串台 | 冲突正例召回 | 全集冲突准确率(误报) | P50 (ms) | P95 (ms) |\n");
        section.append("| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |\n");
        section.append(formatTableRow(e4Real21));
        section.append(formatTableRow(e521));

        section.append("\n### 7.2 新增 14 题口语转述扩展 & 35 题全集净增量（E1 仅词法 vs E4 真实向量 vs E5 在线重排）\n\n");
        section.append("| 数据范围 | 实验组 | Recall@1 | Recall@5 | MRR | 跨年级串台 | P50 (ms) | P95 (ms) |\n");
        section.append("| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |\n");
        section.append(formatColloquialRow("14题口语转述", e1Col14));
        section.append(formatColloquialRow("14题口语转述", e4Col14));
        section.append(formatColloquialRow("14题口语转述", e5Col14));
        section.append(formatColloquialRow("35题合并全集", e1All35));
        section.append(formatColloquialRow("35题合并全集", e4All35));
        section.append(formatColloquialRow("35题合并全集", e5All35));
        section.append("\n完整逐题 Top-3 与重排前后分数对比见 [online_ablation_cases.json](online_ablation_cases.json) 与 [metrics.json](metrics.json)。\n");

        Files.writeString(reportPath, base + section, StandardCharsets.UTF_8);
    }

    private static String formatTableRow(GroupReport r) {
        return String.format(Locale.ROOT,
                "| `%s` | %.4f | %.4f | %.4f | %.4f | %d | %.4f | %.4f (%d) | %.2f | %.2f |\n",
                r.groupId(), r.recallAt1(), r.recallAt5(), r.mrr(), r.butClauseIntegrityRate(),
                r.crossCohortLeakCount(), r.conflictPositiveRecall(),
                r.versionConflictDetectionAccuracy(), r.conflictFalsePositiveCount(),
                r.latencyP50Ms(), r.latencyP95Ms());
    }

    private static String formatColloquialRow(String scope, GroupReport r) {
        return String.format(Locale.ROOT,
                "| %s | `%s` | %.4f | %.4f | %.4f | %d | %.2f | %.2f |\n",
                scope, r.groupId(), r.recallAt1(), r.recallAt5(), r.mrr(),
                r.crossCohortLeakCount(), r.latencyP50Ms(), r.latencyP95Ms());
    }

    private static GroupReport summarizeGroup(
            String groupId, String description, List<ProbeSpec> probes, List<ProbeRun> runs) {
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
        int rerankAppliedCount = 0;
        int rerankDegradedCount = 0;
        List<String> conflictFalsePositiveProbeIds = new ArrayList<>();
        List<Double> latencies = new ArrayList<>(n);

        Map<String, List<ProbeRun>> byCategory = new LinkedHashMap<>();
        for (ProbeRun run : runs) {
            ProbeSpec probe = run.probe();
            latencies.add(run.latencyMs());
            if (run.rerankApplied()) {
                rerankAppliedCount++;
            }
            if (run.rerankDegraded()) {
                rerankDegradedCount++;
            }
            byCategory.computeIfAbsent(probe.category(), ignored -> new ArrayList<>()).add(run);

            boolean top1Hit = !run.hits().isEmpty() && matchesAnyExpected(run.hits().getFirst(), probe.expectedTargets());
            if (top1Hit) {
                sumRecall1 += 1.0;
            }
            int matchedExpected = 0;
            for (TargetClause target : probe.expectedTargets()) {
                if (run.hits().stream().anyMatch(target::matches)) {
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
                if (hit.effectiveStatus() != EffectiveStatus.ACTIVE
                        || (probe.cohort() != null
                        && !hit.applicableCohorts().contains("ALL")
                        && !hit.applicableCohorts().contains(probe.cohort()))) {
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
                rerankAppliedCount,
                rerankDegradedCount,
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
            ProbeSpec p = run.probe();
            if (!run.hits().isEmpty() && matchesAnyExpected(run.hits().getFirst(), p.expectedTargets())) {
                r1 += 1.0;
            }
            int matched = 0;
            for (TargetClause t : p.expectedTargets()) {
                if (run.hits().stream().anyMatch(t::matches)) {
                    matched++;
                }
            }
            r5 += (double) matched / p.expectedTargets().size();
            for (int i = 0; i < run.hits().size(); i++) {
                if (matchesAnyExpected(run.hits().get(i), p.expectedTargets())) {
                    mrr += 1.0 / (i + 1);
                    break;
                }
            }
            for (RetrievedHit hit : run.hits()) {
                if (hit.effectiveStatus() != EffectiveStatus.ACTIVE
                        || (p.cohort() != null
                        && !hit.applicableCohorts().contains("ALL")
                        && !hit.applicableCohorts().contains(p.cohort()))) {
                    leaks++;
                }
            }
        }
        return new CategoryMetrics(n, round4(r1 / n), round4(r5 / n), round4(mrr / n), leaks);
    }

    private static List<CorpusDoc> buildCorpusDocs(Path root) throws IOException {
        Path draftPath = root.resolve("docs/product/rule-check-2025-verbatim-import-draft.json");
        JsonNode draftRoot = JSON.readTree(Files.readString(draftPath, StandardCharsets.UTF_8));
        StringBuilder groupABody = new StringBuilder("第一编 本科生课程管理\n第一章 选修课程管理办法\n");
        for (JsonNode chunk : draftRoot.path("chunks")) {
            groupABody.append(chunk.path("content").asText()).append('\n');
        }

        List<CorpusDoc> docs = new ArrayList<>();
        docs.add(new CorpusDoc(
                "student_handbook_public_elective",
                "2025.9.2",
                "本科生学生手册（2025版）·选修课程管理办法",
                List.of("ALL"),
                EffectiveStatus.ACTIVE,
                groupABody.toString()));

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

    private static List<ProbeSpec> buildOriginal21Probes() {
        List<ProbeSpec> probes = new ArrayList<>();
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

    private static List<ProbeSpec> buildColloquial14Probes() {
        List<ProbeSpec> probes = new ArrayList<>();
        probes.add(new ProbeSpec("P22", CAT_COLLOQUIAL, "一学期报全校性任选的兴趣通识课最多能抢几分", null,
                List.of(new TargetClause("student_handbook_public_elective", "2025.9.2", "第十条")),
                List.of(), false, null, List.of(), List.of()));
        probes.add(new ProbeSpec("P23", CAT_COLLOQUIAL, "这门课之前已经考及格拿分了，嫌分太低想重新上一遍刷高分允许吗", null,
                List.of(new TargetClause("student_handbook_public_elective", "2025.9.2", "第十一条")),
                List.of(), false, null, List.of(), List.of()));
        probes.add(new ProbeSpec("P24", CAT_COLLOQUIAL, "排课表时教务部门会优先确保专业课和公选时间不打架吗", null,
                List.of(new TargetClause("student_handbook_public_elective", "2025.9.2", "第十二条")),
                List.of(), false, null, List.of(), List.of()));
        probes.add(new ProbeSpec("P25", CAT_COLLOQUIAL, "教室里选修的校内兴趣班要是报名人太少低于多少名额就不开班了", null,
                List.of(new TargetClause("student_handbook_public_elective", "2025.9.2", "第六条")),
                List.of(), false, null, List.of(), List.of()));
        probes.add(new ProbeSpec("P26", CAT_COLLOQUIAL, "线上慕课类通识课顶多能顶替毕业要求选修分数的多大比重", null,
                List.of(new TargetClause("student_handbook_public_elective", "2025.9.2", "第八条")),
                List.of(), false, null, List.of(), List.of()));
        probes.add(new ProbeSpec("P27", CAT_COLLOQUIAL, "期末考当天睡过头压根没踏进考场，后续怎么登记分数还有机会重考吗", null,
                List.of(new TargetClause("student_handbook_academic", "2025.9.2", "第二十三条")),
                List.of(), false, null, List.of(), List.of()));
        probes.add(new ProbeSpec("P28", CAT_COLLOQUIAL, "必修挂掉后重新跟班考过拿到了好分数，最终成绩单和绩点怎么算", null,
                List.of(new TargetClause("student_handbook_academic", "2025.9.2", "第二十四条")),
                List.of(), false, null, List.of(), List.of()));
        probes.add(new ProbeSpec("P29", CAT_COLLOQUIAL, "平时逃课太多缺勤超过三分之一课时，任课老师是不是直接让我考不了期末了", null,
                List.of(new TargetClause("student_handbook_academic", "2025.9.2", "第二十六条")),
                List.of(), false, null, List.of(), List.of()));
        probes.add(new ProbeSpec("P30", CAT_COLLOQUIAL, "身体抱恙暂时离校把学籍先保留停读一年，这段时间会扣减最长读大学年数吗", null,
                List.of(new TargetClause("student_handbook_academic", "2025.9.2", "第二十八条")),
                List.of(), false, null, List.of(), List.of()));
        probes.add(new ProbeSpec("P31", CAT_COLLOQUIAL, "大学期间背过记过级别纪律处理并且毕业时一直没撤销，还能领学士帽吗", null,
                List.of(new TargetClause("student_handbook_academic", "2025.9.2", "第二十七条")),
                List.of(), false, null, List.of(), List.of()));
        probes.add(new ProbeSpec("P32", CAT_COLLOQUIAL, "全校性公共选修课正常情况下一共要上多少个教学小时", null,
                List.of(new TargetClause("student_handbook_public_elective", "2025.9.2", "第五条")),
                List.of(), false, null, List.of(), List.of()));
        probes.add(new ProbeSpec("P33", CAT_COLLOQUIAL, "大四临毕业差一点专业任选分且下学期没人再开课了，学院有特别考核补救通道吗", null,
                List.of(new TargetClause("student_handbook_academic", "2025.9.2", "第二十四条")),
                List.of("重修替代考核"), false, null, List.of(), List.of()));
        probes.add(new ProbeSpec("P34", CAT_COLLOQUIAL, "我是2024级新生，一个学期所有课加一块顶格能挑几学分且毕业总共修几分", "2024",
                List.of(new TargetClause("cohort_credit_policy", "2024.9.1", "第三十一条")),
                List.of(), false, null, List.of(), List.of()));
        probes.add(new ProbeSpec("P35", CAT_COLLOQUIAL, "2024级大一想跨大类换学院转专业，成绩排班里多少以内才够格申请", "2024",
                List.of(new TargetClause("cohort_credit_policy", "2024.9.1", "第三十二条")),
                List.of(), false, null, List.of(), List.of()));
        return probes;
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
        if (Boolean.parseBoolean(System.getProperty(WRITE_LEDGER_PROPERTY, "false"))) {
            return repoRoot.resolve("docs/engineering-ledger/evidence/pr02-hybrid-retrieval");
        }
        return repoRoot.resolve("knowledge/target/ablation-evidence/pr02-hybrid-retrieval-online");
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

    private record ResolvedEmbedder(DashScopeHttpEmbeddingClient client, String actualModel, String fallbackNote) {
    }

    private record CorpusDoc(
            String docFamilyId, String docVersion, String title,
            List<String> applicableCohorts, EffectiveStatus effectiveStatus, String rawText) {
    }

    private record IngestTotals(int documents, int parents, int children, int indexed) {
    }

    private record TargetClause(String docFamilyId, String docVersion, String clauseNo) {
        boolean matches(RetrievedHit hit) {
            return docFamilyId.equals(hit.docFamilyId())
                    && docVersion.equals(hit.docVersion())
                    && clauseNo.equals(hit.clauseNo());
        }
    }

    private record ProbeSpec(
            String id, String category, String query, String cohort,
            List<TargetClause> expectedTargets, List<String> provisoSubstrings,
            boolean expectedConflict, String expectedConflictFamily,
            List<String> expectedConflictVersions, List<String> expectedConflictCohorts) {
    }

    private record RetrievedHit(
            int rank, String chunkId, String matchedChunkId,
            String docFamilyId, String docVersion, List<String> applicableCohorts,
            EffectiveStatus effectiveStatus, String clauseNo, String content,
            Double rrfScore, Double rerankScore, Integer vectorRank, Integer lexicalRank) {
    }

    private record ProbeRun(
            ProbeSpec probe, List<RetrievedHit> hits, List<VersionConflict> conflicts,
            double latencyMs, long retrievalMs, long rerankMs, boolean rerankApplied, boolean rerankDegraded) {
        Map<String, Object> toCaseSummary(ProbeSpec spec) {
            int hitRank = 0;
            for (int i = 0; i < hits.size(); i++) {
                if (matchesAnyExpected(hits.get(i), spec.expectedTargets())) {
                    hitRank = i + 1;
                    break;
                }
            }
            List<Map<String, Object>> top3 = new ArrayList<>();
            for (int i = 0; i < Math.min(3, hits.size()); i++) {
                RetrievedHit h = hits.get(i);
                Map<String, Object> item = new LinkedHashMap<>();
                item.put("rank", h.rank());
                item.put("doc_family_id", h.docFamilyId());
                item.put("doc_version", h.docVersion());
                item.put("clause_no", h.clauseNo());
                item.put("vector_rank", h.vectorRank());
                item.put("lexical_rank", h.lexicalRank());
                item.put("rrf_score", h.rrfScore() == null ? null : Math.round(h.rrfScore() * 1_000_000.0) / 1_000_000.0);
                item.put("rerank_score", h.rerankScore() == null ? null : round4(h.rerankScore()));
                item.put("snippet", truncate(h.content(), 120));
                top3.add(item);
            }
            Map<String, Object> summary = new LinkedHashMap<>();
            summary.put("first_relevant_rank", hitRank == 0 ? null : hitRank);
            summary.put("latency_ms", latencyMs);
            summary.put("retrieval_ms", retrievalMs);
            summary.put("rerank_ms", rerankMs);
            summary.put("rerank_applied", rerankApplied);
            summary.put("rerank_degraded", rerankDegraded);
            summary.put("detected_conflicts", conflicts);
            summary.put("top3", top3);
            return summary;
        }
    }

    private record CategoryMetrics(
            int sampleSize, double recallAt1, double recallAt5, double mrr, int crossCohortLeakCount) {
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
            String groupId, String description, String status,
            double recallAt1, double recallAt5, double mrr,
            double butClauseIntegrityRate, double butClauseIntegrityTop1Rate,
            int crossCohortLeakCount, int crossCohortLeakQueries,
            double versionConflictDetectionAccuracy, double conflictSuiteAccuracy,
            double conflictPositiveRecall, int conflictFalsePositiveCount,
            List<String> conflictFalsePositiveProbeIds,
            int rerankAppliedCount, int rerankDegradedCount,
            double latencyP50Ms, double latencyP95Ms,
            Map<String, CategoryMetrics> categoryBreakdown) {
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
            m.put("rerank_applied_count", rerankAppliedCount);
            m.put("rerank_degraded_count", rerankDegradedCount);
            m.put("latency_p50_ms", latencyP50Ms);
            m.put("latency_p95_ms", latencyP95Ms);
            Map<String, Object> cats = new LinkedHashMap<>();
            categoryBreakdown.forEach((k, v) -> cats.put(k, v.toJsonMap()));
            m.put("category_breakdown", cats);
            return m;
        }
    }
}
