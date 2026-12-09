package com.zhku.knowledge.retrieval.structured;

import com.zhku.knowledge.testing.TestLayers;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.zhku.knowledge.ZhkuDatabaseTestConfig;
import com.zhku.knowledge.ZhkuFlywayTestSupport;
import com.zhku.knowledge.retrieval.EmbeddingClient;
import com.zhku.knowledge.retrieval.structured.JdbcStructuredRuleIngestor.VersionMode;
import com.zhku.knowledge.retrieval.structured.RulePassageReranker.NoOpRulePassageReranker;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.RulePassage;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.VersionConflict;
import com.zhku.knowledge.retrieval.structured.StructuredRuleChunker.Metadata;
import com.zhku.knowledge.retrieval.structured.StructuredRuleDocument.EffectiveStatus;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.Statement;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.assertj.core.api.Assertions.*;

/**
 * PR 2 真实 PG16（{@code pgvector:0.8.6-pg16-bookworm}）临时库混合检索集成测试。
 *
 * <p>验证重点：
 * <ol>
 *   <li>完整 {@code V1}–{@code V25} Flyway 迁移与 {@code pg_trgm} / GIN / {@code vector(1024)} HNSW 索引落盘；</li>
 *   <li>{@code SET LOCAL hnsw.iterative_scan = relaxed_order} 在严苛前置 {@code applicable_cohorts} 过滤下防漏召回；</li>
 *   <li>中文词法 + 三元组 + 向量 RRF 对"选修课重修 / 补考 / 缓考 / 旷考"及"第24条"的区分度与父子回溯；</li>
 *   <li>多适用年级并存隔离不串台，及未声明年级时的多版本冲突拦截信号。</li>
 * </ol>
 */
@Timeout(120)
@Tag(TestLayers.TEMPDB)
class RuleHybridRetrievalTempDbTest {

    private static final Pattern ISOLATED =
            Pattern.compile("^jdbc:postgresql://127\\.0\\.0\\.1:([0-9]{4,5})/zhkuagent_rulecheck_e2e$");
    private static final String PROFILE_ID = "pg16-test-profile-1024";

    private static HikariDataSource dataSource;
    private static JdbcTemplate jdbc;

    @BeforeAll
    static void migrateCleanPg16TempDb() {
        String url = System.getProperty("zhku.db.url", System.getenv("ZHKU_DB_URL"));
        Assumptions.assumeTrue(url != null && !url.isBlank(),
                "未提供 zhku.db.url / ZHKU_DB_URL：专用 PG16 临时库未配置，本项未验证");

        ZhkuDatabaseTestConfig.verifyTarget(url);
        var matcher = ISOLATED.matcher(url);
        assertThat(matcher.matches()).as("必须使用专用回环临时库 zhkuagent_rulecheck_e2e").isTrue();
        assertThat(Integer.parseInt(matcher.group(1))).as("拒绝原演示库端口 54329").isNotEqualTo(54329);

        String password = ZhkuDatabaseTestConfig.databasePassword();
        Assumptions.assumeTrue(password != null && !password.isBlank(),
                "缺少环境变量 ZHKU_DB_PASSWORD：本项未验证");

        HikariConfig hikari = new HikariConfig();
        hikari.setJdbcUrl(url);
        hikari.setUsername("zhkuagent");
        hikari.setPassword(password);
        hikari.setMaximumPoolSize(8);
        hikari.setPoolName("zhku-pr2-pg16-tempdb");
        dataSource = new HikariDataSource(hikari);
        jdbc = new JdbcTemplate(dataSource);

        Integer preTables = jdbc.queryForObject(
                "SELECT count(*) FROM information_schema.tables "
                        + "WHERE table_schema NOT IN ('pg_catalog','information_schema')",
                Integer.class);
        assertThat(preTables).as("PG16 专用临时库迁移前必须为空库").isZero();

        ZhkuFlywayTestSupport.migrate(url, "zhkuagent", password);
    }

    @AfterAll
    static void closePool() {
        if (dataSource != null) {
            dataSource.close();
            dataSource = null;
            jdbc = null;
        }
    }

    @BeforeEach
    void cleanKnowledgeTables() {
        jdbc.update("DELETE FROM citation_audit");
        jdbc.update("DELETE FROM retrieval_index_entry");
        jdbc.update("DELETE FROM retrieval_index_run");
        jdbc.update("DELETE FROM knowledge_chunk");
        jdbc.update("DELETE FROM knowledge_source");
        jdbc.update("DELETE FROM embedding_profile");
    }

    @Test
    void fullV1ToV25MigrationCreatesStructuredColumnsGinAndHnswIndexes() {
        Integer v25Applied = jdbc.queryForObject(
                "SELECT count(*) FROM flyway_schema_history WHERE version = '25' AND success = TRUE",
                Integer.class);
        assertThat(v25Applied).isEqualTo(1);
        Integer v26Applied = jdbc.queryForObject(
                "SELECT count(*) FROM flyway_schema_history WHERE version = '26' AND success = TRUE",
                Integer.class);
        assertThat(v26Applied).isEqualTo(1);

        List<String> extensions = jdbc.queryForList(
                "SELECT extname FROM pg_extension WHERE extname IN ('vector', 'pg_trgm')",
                String.class);
        assertThat(extensions).containsExactlyInAnyOrder("vector", "pg_trgm");

        List<String> chunkCols = jdbc.queryForList(
                "SELECT column_name FROM information_schema.columns "
                        + "WHERE table_schema = 'public' AND table_name = 'knowledge_chunk'",
                String.class);
        assertThat(chunkCols).contains(
                "doc_family_id", "doc_version", "applicable_cohorts", "effective_status",
                "clause_no", "hierarchy_path", "chunk_role", "parent_chunk_id",
                "lexical_tokens", "lexical_tsv");

        String hnswIndexDef = jdbc.queryForObject(
                "SELECT indexdef FROM pg_indexes WHERE schemaname = 'public' "
                        + "AND indexname = 'idx_retrieval_index_entry_embedding_1024_hnsw'",
                String.class);
        assertThat(hnswIndexDef).containsIgnoringCase("USING hnsw").contains("vector_cosine_ops");

        List<String> ginIndexes = jdbc.queryForList(
                "SELECT indexname FROM pg_indexes WHERE schemaname = 'public' AND indexdef ILIKE '%USING gin%'",
                String.class);
        assertThat(ginIndexes).contains(
                "idx_knowledge_chunk_cohorts_gin",
                "idx_knowledge_chunk_lexical_tsv_gin",
                "idx_knowledge_chunk_content_trgm_gin",
                "idx_retrieval_index_entry_cohorts_gin");
    }

    @Test
    void pgvector086IterativeScanPreventsFilteredHnswUnderRecallOn1024DimEmbeddings() throws Exception {
        // 1. 实证 HNSW 迭代扫描 GUC 与 HNSW 部分索引在 PG16 上真实可用且能进计划。
        try (Connection conn = dataSource.getConnection()) {
            conn.setAutoCommit(false);
            conn.setReadOnly(true);
            try (Statement st = conn.createStatement()) {
                st.execute("SET LOCAL hnsw.iterative_scan = relaxed_order");
                try (ResultSet rs = st.executeQuery("SHOW hnsw.iterative_scan")) {
                    assertThat(rs.next()).isTrue();
                    assertThat(rs.getString(1)).isEqualTo("relaxed_order");
                }
                st.execute("SET LOCAL enable_seqscan = off");
                try (PreparedStatement explain = conn.prepareStatement("""
                        EXPLAIN (FORMAT TEXT)
                        SELECT chunk_id
                        FROM retrieval_index_entry
                        WHERE embedding_1024 IS NOT NULL
                        ORDER BY embedding_1024 <=> CAST(? AS vector(1024))
                        LIMIT 5
                        """)) {
                    explain.setString(1, JdbcStructuredRuleIngestor.toVectorLiteral(unitBasis(0)));
                    List<String> planLines = new ArrayList<>();
                    try (ResultSet prs = explain.executeQuery()) {
                        while (prs.next()) {
                            planLines.add(prs.getString(1));
                        }
                    }
                    assertThat(String.join("\n", planLines))
                            .as("PG16 优化器应识别并使用 HNSW 索引 idx_retrieval_index_entry_embedding_1024_hnsw")
                            .contains("idx_retrieval_index_entry_embedding_1024_hnsw");
                }
            } finally {
                conn.rollback();
            }
        }

        // 2. 构造高干扰过滤压力场景：90 条更贴近查询向量的 2021 级 / SUPERSEDED 干扰条文 + 仅 3 条 2024 级 ACTIVE 目标条文。
        var chunker = new StructuredRuleChunker();
        var ingestor = new JdbcStructuredRuleIngestor(dataSource);

        StringBuilder noiseBody = new StringBuilder("第一编 历史档案\n第一章 2021级选课规范\n");
        for (int i = 1; i <= 90; i++) {
            noiseBody.append("第").append(i).append("条 2021级历史噪声条款编号").append(i).append("，与2024级无关。\n");
        }
        StructuredRuleDocument noise2021 = chunker.chunkText(
                noiseBody.toString(),
                new Metadata("noise_family", "2021.9.1", "2021噪声手册", "学生手册",
                        "NOISE_SCOPE", List.of("2021"), EffectiveStatus.ACTIVE,
                        "noise.txt", "a".repeat(64), "v1"));
        ingestor.ingest(noise2021, PROFILE_ID, "synthetic", "synthetic-1024",
                fixedQueryClient(1024, angled1024(0.99f)), VersionMode.COEXIST_BY_COHORT);

        StructuredRuleDocument target2024 = chunker.chunkText("""
                第一编 培养规范
                第一章 2024级选课要求
                第1条 2024级通识选修学分不得低于8学分。
                第2条 2024级专业选修最高可跨学院选修6学分。
                第3条 2024级每学期限选公共选修课2门。
                """,
                new Metadata("target_family", "2024.9.1", "2024目标细则", "学生手册",
                        "TARGET_SCOPE", List.of("2024"), EffectiveStatus.ACTIVE,
                        "target2024.txt", "b".repeat(64), "v1"));
        ingestor.ingest(target2024, PROFILE_ID, "synthetic", "synthetic-1024",
                fixedQueryClient(1024, angled1024(0.70f)), VersionMode.COEXIST_BY_COHORT);

        // 查询文本刻意不使用任何文档词元，强制由带 cohort='2024' 硬过滤的 HNSW 迭代扫描召回全部 3 条目标记录。
        EmbeddingClient queryVectorClient = fixedQueryClient(1024, angled1024(1.0f));
        var retriever = new PgHybridRuleRetriever(
                dataSource, PROFILE_ID, queryVectorClient, new NoOpRulePassageReranker());

        RuleRetrievalResult result = retriever.retrieve(
                new RuleRetrievalRequest("zzz_pure_vector_probe_xyz", "2024", null, 10, 5, "trace-iter-scan"));

        assertThat(result.vectorAvailable()).isTrue();
        assertThat(result.passages()).hasSize(3);
        assertThat(result.passages()).allSatisfy(p -> {
            assertThat(p.docVersion()).isEqualTo("2024.9.1");
            assertThat(p.applicableCohorts()).containsExactly("2024");
            assertThat(p.vectorRank()).as("必须来自 HNSW 迭代扫描向量路而非词法路").isNotNull();
        });
    }

    @Test
    void chineseLexicalTrigramClauseBoostAndParentChildBacktrackWorkEndToEnd() {
        var chunker = new StructuredRuleChunker(180);
        var ingestor = new JdbcStructuredRuleIngestor(dataSource);

        StructuredRuleDocument handbook = chunker.chunkText("""
                第一编 本科生课程考核管理
                第三章 重修、补考、缓考与旷考
                第22条 公共选修课补考规定：公共选修课原则上不单独组织期初补考。
                第23条 旷考处理规定：学生无故不参加期末考试按旷考认定，该门课程成绩以零分记入成绩档案。
                第24条 公共选修课重修与缓考界定：学生公共选修课考核不合格的，应当参加重修并在下一学期教学系统开放窗口期内重新选课修读；因突发疾病或重大客观原因确实无法参加考核的，须在考前提交证明办理缓考手续。
                学生跨学期重修公共选修课时，其新取得的考核成绩将如实记载于成绩总表，并纳入平均学分绩点统一核算。
                但有下列情形之一的除外：
                （一）因教学计划调整停开原选修课程的，可经学院审核办理同等学分替代；
                （二）毕业班最后一学期仅缺公共选修学分的，经教务处批准可安排一次重修替代考核。
                """,
                new Metadata("student_handbook_academic", "2025.9.2", "学生手册 2025版", "学生手册",
                        "ACADEMIC_RULES", List.of("ALL"), EffectiveStatus.ACTIVE,
                        "handbook-2025.txt", "c".repeat(64), "structured-parent-child-v1"));

        var ingestResult = ingestor.ingest(handbook, PROFILE_ID, "synthetic", "synthetic-1024",
                academicSemantic1024(), VersionMode.COEXIST_BY_COHORT);
        assertThat(ingestResult.parentChunks()).isEqualTo(3);
        assertThat(ingestResult.childChunks()).isGreaterThanOrEqualTo(2);

        var retriever = new PgHybridRuleRetriever(
                dataSource, PROFILE_ID, academicSemantic1024(), new NoOpRulePassageReranker());

        // 1. 区分 "重修" vs "补考" vs "旷考" 并验证子切片命中自动回溯完整父条款（含但书）及细分遥测与原始得分采集
        PgHybridRuleRetriever.TimedRetrievalResult retakeTimed =
                retriever.retrieveWithTelemetry(RuleRetrievalRequest.of("公共选修课考核不及格重修有什么规定"));
        RuleRetrievalResult retake = retakeTimed.result();
        assertThat(retake.passages()).isNotEmpty();
        RulePassage topRetake = retake.passages().getFirst();
        assertThat(topRetake.clauseNo()).isEqualTo("第二十四条");
        assertThat(topRetake.matchedChunkId())
                .as("长条款命中子切片后应回溯到完整父条款 UUID")
                .isNotEqualTo(topRetake.chunkId());
        assertThat(topRetake.content())
                .contains("应当参加重修")
                .contains("但有下列情形之一的除外")
                .contains("（二）毕业班最后一学期仅缺公共选修学分的");

        PgHybridRuleRetriever.RetrievalTelemetry telemetry = retakeTimed.telemetry();
        assertThat(telemetry.vectorCandidateCount()).isPositive();
        assertThat(telemetry.lexicalCandidateCount()).isPositive();
        assertThat(telemetry.fusedParentCount()).isPositive();
        assertThat(telemetry.embeddingMs()).isGreaterThanOrEqualTo(0L);
        assertThat(telemetry.vectorSqlMs()).isGreaterThanOrEqualTo(0L);
        assertThat(telemetry.lexicalSqlMs()).isGreaterThanOrEqualTo(0L);
        assertThat(telemetry.rrfParentMs()).isGreaterThanOrEqualTo(0L);
        assertThat(telemetry.conflictDetectMs()).isGreaterThanOrEqualTo(0L);
        PgHybridRuleRetriever.CandidateScore topScore = telemetry.candidateScores().get(topRetake.chunkId());
        assertThat(topScore).isNotNull();
        assertThat(topScore.cosineDistance()).isNotNull().isGreaterThanOrEqualTo(0.0);
        assertThat(topScore.lexicalScore()).isNotNull().isPositive();

        // 2. 阿拉伯数字条款号精确查询（第24条 -> 第二十四条）
        RuleRetrievalResult byClauseNo = retriever.retrieve(RuleRetrievalRequest.of("第24条规定了什么"));
        assertThat(byClauseNo.passages().getFirst().clauseNo()).isEqualTo("第二十四条");

        // 3. 易混概念区分：补考 vs 旷考
        RuleRetrievalResult makeup = retriever.retrieve(RuleRetrievalRequest.of("公共选修课能不能安排补考"));
        assertThat(makeup.passages().getFirst().clauseNo()).isEqualTo("第二十二条");

        RuleRetrievalResult absent = retriever.retrieve(RuleRetrievalRequest.of("期末考试无故旷考成绩怎么处理"));
        assertThat(absent.passages().getFirst().clauseNo()).isEqualTo("第二十三条");
    }

    @Test
    void multiCohortIsolationPreventsCrossTalkAndSignalsConflictWhenCohortOmitted() {
        var chunker = new StructuredRuleChunker();
        var ingestor = new JdbcStructuredRuleIngestor(dataSource);

        StructuredRuleDocument doc2022 = chunker.chunkText("""
                第一章 学分管理
                第25条 2022级本科生每学期公共选修课最高修读学分上限为20学分。
                """,
                new Metadata("student_handbook_academic", "2022.9.1", "2022级培养方案手册", "学生手册",
                        "ACADEMIC_RULES", List.of("2022"), EffectiveStatus.ACTIVE,
                        "handbook-2022.txt", "d".repeat(64), "structured-parent-child-v1"));
        StructuredRuleDocument doc2024 = chunker.chunkText("""
                第一章 学分管理
                第25条 2024级本科生每学期公共选修课最高修读学分上限为24学分。
                """,
                new Metadata("student_handbook_academic", "2024.9.1", "2024级培养方案手册", "学生手册",
                        "ACADEMIC_RULES", List.of("2024"), EffectiveStatus.ACTIVE,
                        "handbook-2024.txt", "e".repeat(64), "structured-parent-child-v1"));

        ingestor.ingest(doc2022, PROFILE_ID, "synthetic", "synthetic-1024",
                academicSemantic1024(), VersionMode.COEXIST_BY_COHORT);
        ingestor.ingest(doc2024, PROFILE_ID, "synthetic", "synthetic-1024",
                academicSemantic1024(), VersionMode.COEXIST_BY_COHORT);

        var retriever = new PgHybridRuleRetriever(
                dataSource, PROFILE_ID, academicSemantic1024(), new NoOpRulePassageReranker());

        // 1. 声明 2022 级 -> 只命中 20学分，绝不串到 2024 级
        RuleRetrievalResult res2022 = retriever.retrieve(
                RuleRetrievalRequest.withCohort("每学期选修学分上限是多少", "2022"));
        assertThat(res2022.hasVersionConflict()).isFalse();
        assertThat(res2022.passages()).isNotEmpty();
        assertThat(res2022.passages()).allSatisfy(p -> {
            assertThat(p.docVersion()).isEqualTo("2022.9.1");
            assertThat(p.content()).contains("20学分").doesNotContain("24学分");
        });

        // 2. 声明 2024 级 -> 只命中 24学分，绝不串到 2022 级
        RuleRetrievalResult res2024 = retriever.retrieve(
                RuleRetrievalRequest.withCohort("每学期选修学分上限是多少", "2024"));
        assertThat(res2024.hasVersionConflict()).isFalse();
        assertThat(res2024.passages()).isNotEmpty();
        assertThat(res2024.passages()).allSatisfy(p -> {
            assertThat(p.docVersion()).isEqualTo("2024.9.1");
            assertThat(p.content()).contains("24学分").doesNotContain("20学分");
        });

        // 3. 未声明年级 -> 同族同问题同时命中两个年级版本，显式产出冲突信号供上层 WAITING_USER 追问
        RuleRetrievalResult ambiguous = retriever.retrieve(
                RuleRetrievalRequest.of("每学期选修学分上限是多少"));
        assertThat(ambiguous.hasVersionConflict()).isTrue();
        assertThat(ambiguous.versionConflicts()).containsExactly(new VersionConflict(
                "student_handbook_academic",
                List.of("2022.9.1", "2024.9.1"),
                List.of("2022", "2024")));

        // 4. 整族覆盖更新 -> 旧版本自动标为 SUPERSEDED，后续检索彻底隔离不再出现冲突
        StructuredRuleDocument doc2025 = chunker.chunkText("""
                第一章 学分管理
                第25条 自2025版修订起全校本科生每学期公共选修课最高修读学分上限统一为26学分。
                """,
                new Metadata("student_handbook_academic", "2025.9.2", "2025版统一修订手册", "学生手册",
                        "ACADEMIC_RULES", List.of("ALL"), EffectiveStatus.ACTIVE,
                        "handbook-2025-new.txt", "f".repeat(64), "structured-parent-child-v1"));
        var supersedeResult = ingestor.ingest(doc2025, PROFILE_ID, "synthetic", "synthetic-1024",
                academicSemantic1024(), VersionMode.SUPERSEDE_PREVIOUS_IN_FAMILY);
        assertThat(supersedeResult.supersededSources()).isEqualTo(2);

        RuleRetrievalResult afterSupersede = retriever.retrieve(
                RuleRetrievalRequest.of("每学期选修学分上限是多少"));
        assertThat(afterSupersede.hasVersionConflict()).isFalse();
        assertThat(afterSupersede.passages()).hasSize(1);
        assertThat(afterSupersede.passages().getFirst().docVersion()).isEqualTo("2025.9.2");
        assertThat(afterSupersede.passages().getFirst().content()).contains("26学分");
    }

    private static float[] unitBasis(int axis) {
        float[] vec = new float[1024];
        vec[axis] = 1.0f;
        return vec;
    }

    private static float[] angled1024(float axis0) {
        float[] vec = new float[1024];
        vec[0] = axis0;
        if (axis0 < 1.0f) {
            vec[1] = (float) Math.sqrt(Math.max(0.0, 1.0 - axis0 * axis0));
        }
        return vec;
    }

    private static EmbeddingClient fixedQueryClient(int dims, float[] vector) {
        return new EmbeddingClient() {
            @Override
            public float[] embed(String text) {
                return vector.clone();
            }

            @Override
            public int dimensions() {
                return dims;
            }
        };
    }

    /** 确定性离线 1024 维特征向量器：把重修/补考/旷考/缓考/学分等概念映射到正交轴并做 L2 归一化。 */
    private static EmbeddingClient academicSemantic1024() {
        return new EmbeddingClient() {
            @Override
            public float[] embed(String text) {
                // 统一向量输入为 "[标题 | 版本/年级 | 路径]\n正文"。头里的章节名只是弱上下文，
                // 真正决定语义主题的是正文；否则共享章节名会让不同条款在饱和权重下打成平手。
                String header = "";
                String body = text;
                if (text.startsWith("[")) {
                    int newline = text.indexOf('\n');
                    if (newline > 0) {
                        header = text.substring(0, newline);
                        body = text.substring(newline + 1);
                    }
                }
                float[] v = new float[1024];
                v[0] = 0.05f;
                v[10] += topicWeight(header, body, "重修", 1.0f);
                v[20] += topicWeight(header, body, "补考", 1.0f);
                v[30] += topicWeight(header, body, "旷考", 1.0f);
                v[40] += topicWeight(header, body, "缓考", 1.0f);
                if (body.contains("学分") || body.contains("上限")) {
                    v[50] += 1.0f;
                } else if (header.contains("学分") || header.contains("上限")) {
                    v[50] += 0.2f;
                }
                if (body.contains("第二十四条") || body.contains("第24条")) {
                    v[60] += 0.8f;
                } else if (header.contains("第二十四条") || header.contains("第24条")) {
                    v[60] += 0.2f;
                }
                // 年级只用于同族多版本区分，正文和头里都按同一强度保留。
                if (text.contains("2022")) v[70] += 0.3f;
                if (text.contains("2024")) v[71] += 0.3f;
                double norm = 0.0;
                for (float f : v) {
                    norm += f * f;
                }
                float inv = (float) (1.0 / Math.sqrt(norm));
                for (int i = 0; i < v.length; i++) {
                    v[i] *= inv;
                }
                return v;
            }

            private float topicWeight(String header, String body, String keyword, float bodyWeight) {
                if (body.contains(keyword)) {
                    return bodyWeight;
                }
                return header.contains(keyword) ? 0.2f : 0.0f;
            }

            @Override
            public int dimensions() {
                return 1024;
            }
        };
    }
}
