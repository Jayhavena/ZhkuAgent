package com.zhku.knowledge.retrieval;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.zhku.knowledge.ZhkuDatabaseTestConfig;
import com.zhku.knowledge.ZhkuFlywayTestSupport;
import com.zhku.knowledge.publication.ReviewedKnowledgeChunk;
import com.zhku.knowledge.publication.ReviewedKnowledgePublication;
import com.zhku.knowledge.publication.ReviewedKnowledgePublisher;
import com.zhku.knowledge.retrieval.structured.PgHybridRuleRetriever;
import com.zhku.knowledge.retrieval.structured.RulePassageReranker.NoOpRulePassageReranker;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalRequest;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.RulePassage;
import com.zhku.knowledge.testing.TestLayers;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.jdbc.core.JdbcTemplate;

import java.sql.Timestamp;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * PR Step 1 的真实 PG16（{@code pgvector:0.8.6-pg16-bookworm}）临时库集成测试。
 *
 * <p>验证重点：
 * <ol>
 *   <li>{@code publishAsIndexing} 暂存的 v2 在索引成功前对全部线上检索入口不可见；</li>
 *   <li>embedding 中途失败时整轮标记 FAILED、清空半成品、v2 仍为 INDEXING，v1 继续可检索；</li>
 *   <li>重试成功时只对变化内容补算向量，C1/C2 按 {@code (content_checksum, embedding_model)} 从 PG 复用；</li>
 *   <li>向量/词法/发布查询/PG16 混合检索四路在原子翻牌后只返回 v2，v1 彻底退出；</li>
 *   <li>无变化重跑 0 次模型调用、0 条新条目；已 PUBLISHED 的 sourceId 不允许再次暂存。</li>
 * </ol>
 */
@Timeout(120)
@Tag(TestLayers.TEMPDB)
class JdbcAtomicPublishAndIndexingTempDbTest {

    private static final String PROFILE_ID = "step1-atomic-1024";
    private static final String PROVIDER = "stub-provider";
    private static final String MODEL = "stub-atomic-1024";
    private static final int DIMENSIONS = 1024;
    private static final String CHUNKING_VERSION = "step1-atomic-v1";
    private static final String SCOPE = "PUBLIC_ELECTIVE_CREDIT_LIMIT";
    private static final String DOC_FAMILY = "student_handbook_atomic";

    private static final UUID SOURCE_V1 = UUID.fromString("5b100000-0000-4000-8000-000000000001");
    private static final UUID SOURCE_V2 = UUID.fromString("5b100000-0000-4000-8000-000000000002");

    private static final String CREDIT_QUERY = "公共选修课最高修读四学分";
    private static final String WARNING_QUERY = "纳入学期学业预警核算";
    private static final String C1 = "第一条 每学期公共选修课最高修读四学分。";
    private static final String C2 = "第二条 公共选修课不办理缓考，不及格者应当重修。";
    private static final String C3_V1 = "第三条 公共选修课成绩计入平均学分绩点。";
    private static final String C3_V2 = "第三条 公共选修课成绩计入平均学分绩点，并纳入学期学业预警核算。";

    private static HikariDataSource dataSource;
    private static JdbcTemplate jdbc;
    private static RetrievalEligibilityFilter eligibilityFilter;

    @BeforeAll
    static void migrateCleanPg16TempDb() {
        String url = System.getProperty("zhku.db.url", System.getenv("ZHKU_DB_URL"));
        Assumptions.assumeTrue(url != null && !url.isBlank(),
                "未提供 zhku.db.url / ZHKU_DB_URL：专用 PG16 临时库未配置，本项未验证");
        // verifyTarget 同时拒绝原演示库端口 54329 与非回环/非专用库名，禁止落到共享数据上。
        ZhkuDatabaseTestConfig.verifyTarget(url);
        String password = ZhkuDatabaseTestConfig.databasePassword();
        Assumptions.assumeTrue(password != null && !password.isBlank(),
                "缺少环境变量 ZHKU_DB_PASSWORD：本项未验证");

        HikariConfig hikari = new HikariConfig();
        hikari.setJdbcUrl(url);
        hikari.setUsername("zhkuagent");
        hikari.setPassword(password);
        hikari.setMaximumPoolSize(6);
        hikari.setPoolName("zhku-step1-atomic-tempdb");
        dataSource = new HikariDataSource(hikari);
        jdbc = new JdbcTemplate(dataSource);

        ZhkuFlywayTestSupport.migrate(url, "zhkuagent", password);
        eligibilityFilter = new RetrievalEligibilityFilter(Clock.systemUTC());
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
        deleteKnowledgeTables();
    }

    @AfterEach
    void tearDownKnowledgeTables() {
        deleteKnowledgeTables();
    }

    private void deleteKnowledgeTables() {
        jdbc.update("DELETE FROM citation_audit");
        jdbc.update("DELETE FROM retrieval_index_entry");
        jdbc.update("DELETE FROM retrieval_index_run");
        jdbc.update("DELETE FROM knowledge_chunk");
        jdbc.update("DELETE FROM knowledge_source");
        jdbc.update("DELETE FROM embedding_profile");
    }

    @Test
    void atomicFlipRollsBackOnFailureReusesVectorsAndIsIdempotent() {
        activateProfile();
        ReviewedKnowledgePublisher publisher = new ReviewedKnowledgePublisher(dataSource);
        RetrievalIndexingService indexing = new RetrievalIndexingService(
                new JdbcRetrievalIndexRepository(dataSource), new Deterministic1024EmbeddingClient(),
                eligibilityFilter);

        // 1. 发布并索引 v1：这是后续复用向量的唯一来源，也是翻牌失败时的线上兜底版本。
        publisher.publishReplacingScope(publication(SOURCE_V1, "学生手册 2026 版 v1",
                List.of(chunk(0, C1), chunk(1, C2), chunk(2, C3_V1))), DOC_FAMILY, SCOPE);
        IndexRunResult v1Run = indexing.indexProfile(PROFILE_ID, CHUNKING_VERSION, SCOPE);
        assertThat(v1Run.indexedEntries()).isEqualTo(3);
        List<UUID> v1ChunkIds = chunkIdsOf(SOURCE_V1);
        assertThat(v1ChunkIds).hasSize(3);

        // 2. v1 必须同时能被向量路、词法路、学生可见发布查询与 PG16 混合检索读到。
        assertThat(vectorChunkIds(CREDIT_QUERY)).containsExactlyInAnyOrderElementsOf(v1ChunkIds);
        assertThat(lexicalChunkIds(CREDIT_QUERY)).containsExactly(v1ChunkIds.getFirst());
        assertThat(publisher.searchStudentVisiblePublished(CREDIT_QUERY))
                .isNotEmpty()
                .allSatisfy(hit -> assertThat(hit.sourceId()).isEqualTo(SOURCE_V1));
        RuleRetrievalResult hybridV1 = hybridRetrieve(CREDIT_QUERY);
        assertThat(hybridV1.vectorAvailable()).as("1024 维应走 embedding_1024 HNSW 向量路").isTrue();
        assertThat(hybridV1.passages()).extracting(RulePassage::chunkId)
                .containsExactlyInAnyOrderElementsOf(v1ChunkIds);

        // 3. 暂存 v2：C1/C2 内容与 v1 完全一致（校验和相同），只有 C3 更新。
        publisher.publishAsIndexing(publication(SOURCE_V2, "学生手册 2026 版 v2",
                List.of(chunk(0, C1), chunk(1, C2), chunk(2, C3_V2))), DOC_FAMILY, SCOPE);
        List<UUID> v2ChunkIds = chunkIdsOf(SOURCE_V2);
        assertThat(v2ChunkIds).hasSize(3);
        UUID v2UpdatedChunkId = v2ChunkIds.get(2);

        // 4. 索引前 v2 不得泄漏到任何线上入口；v1 保持可检索。
        assertThat(entryCountForSource(SOURCE_V2)).isZero();
        assertThat(vectorChunkIds(CREDIT_QUERY)).containsExactlyInAnyOrderElementsOf(v1ChunkIds);
        assertThat(lexicalChunkIds(CREDIT_QUERY)).containsExactly(v1ChunkIds.getFirst());
        assertThat(publisher.searchStudentVisiblePublished(CREDIT_QUERY))
                .isNotEmpty()
                .allSatisfy(hit -> assertThat(hit.sourceId()).isEqualTo(SOURCE_V1));
        assertThat(hybridRetrieve(CREDIT_QUERY).passages()).extracting(RulePassage::chunkId)
                .containsExactlyInAnyOrderElementsOf(v1ChunkIds);

        // 5. 模拟 embedding 在 C3 上失败：整轮 FAILED、半成品清空、v2 仍处于暂存态。
        FailingOnContentEmbeddingClient failing =
                new FailingOnContentEmbeddingClient(C3_V2, "simulated embed failure");
        RetrievalIndexingService failingService = new RetrievalIndexingService(
                new JdbcRetrievalIndexRepository(dataSource), failing, eligibilityFilter);
        assertThatThrownBy(() -> failingService.indexAndActivatePendingSources(
                PROFILE_ID, CHUNKING_VERSION, SCOPE, true))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("simulated embed failure");

        UUID failedRunId = latestRunId("FAILED");
        assertThat(entryCountForRun(failedRunId)).isZero();
        assertThat(latestRunStatus()).isEqualTo("FAILED");
        assertThat(sourceString(SOURCE_V2, "publication_status")).isEqualTo("INDEXING");
        assertThat(sourceString(SOURCE_V2, "visibility_scope")).isEqualTo("INTERNAL_ONLY");
        assertThat(sourceTimestamp(SOURCE_V2, "published_at")).isNull();
        assertThat(entryCountForSource(SOURCE_V2)).isZero();

        // 失败不能影响线上快照：v2 仍 0 条，v1 仍完整可见。
        assertThat(vectorChunkIds(CREDIT_QUERY)).containsExactlyInAnyOrderElementsOf(v1ChunkIds);
        assertThat(lexicalChunkIds(CREDIT_QUERY)).containsExactly(v1ChunkIds.getFirst());
        assertThat(publisher.searchStudentVisiblePublished(CREDIT_QUERY))
                .isNotEmpty()
                .allSatisfy(hit -> assertThat(hit.sourceId()).isEqualTo(SOURCE_V1));
        assertThat(hybridRetrieve(CREDIT_QUERY).passages()).extracting(RulePassage::chunkId)
                .containsExactlyInAnyOrderElementsOf(v1ChunkIds);

        // 6. 健康重试：C1/C2 复用 v1 在 PG 中的向量，只对变化的 C3 调一次模型，然后原子翻牌。
        CountingEmbeddingClient healthy = new CountingEmbeddingClient();
        RetrievalIndexingService retryService = new RetrievalIndexingService(
                new JdbcRetrievalIndexRepository(dataSource), healthy, eligibilityFilter);
        IndexRunResult retried = retryService.indexAndActivatePendingSources(
                PROFILE_ID, CHUNKING_VERSION, SCOPE, true);

        assertThat(healthy.embeddedTexts).containsExactly(
                "[学生手册（原子发布测试） | 学生手册 2026 版 v2 / ALL | 公共选修课学分管理 第3节]\n" + C3_V2);
        assertThat(retried.indexedEntries()).isEqualTo(3);

        assertThat(sourceString(SOURCE_V1, "publication_status")).isEqualTo("ARCHIVED");
        assertThat(sourceString(SOURCE_V1, "visibility_scope")).isEqualTo("INTERNAL_ONLY");
        assertThat(sourceString(SOURCE_V1, "effective_status")).isEqualTo("SUPERSEDED");
        assertThat(sourceString(SOURCE_V2, "publication_status")).isEqualTo("PUBLISHED");
        assertThat(sourceString(SOURCE_V2, "visibility_scope")).isEqualTo("STUDENT_VISIBLE");
        assertThat(sourceString(SOURCE_V2, "effective_status")).isEqualTo("ACTIVE");
        assertThat(sourceTimestamp(SOURCE_V2, "published_at")).isNotNull();
        assertThat(sourceString(SOURCE_V2, "publication_status")).isEqualTo("PUBLISHED");

        // 四路检索只返回 v2（含更新后的 C3），且完全不包含任何 v1 片段。
        assertThat(vectorChunkIds(CREDIT_QUERY)).containsExactlyInAnyOrderElementsOf(v2ChunkIds);
        assertThat(lexicalChunkIds(CREDIT_QUERY)).containsExactly(v2ChunkIds.getFirst());
        assertThat(publisher.searchStudentVisiblePublished(CREDIT_QUERY))
                .isNotEmpty()
                .allSatisfy(hit -> assertThat(hit.sourceId()).isEqualTo(SOURCE_V2));
        assertThat(publisher.searchStudentVisiblePublished(WARNING_QUERY))
                .anySatisfy(hit -> assertThat(hit.content()).contains("学业预警"));
        RuleRetrievalResult hybridV2 = hybridRetrieve(CREDIT_QUERY);
        assertThat(hybridV2.vectorAvailable()).isTrue();
        assertThat(hybridV2.passages()).extracting(RulePassage::chunkId)
                .containsExactlyInAnyOrderElementsOf(v2ChunkIds);
        assertThat(hybridV2.passages()).extracting(RulePassage::chunkId)
                .doesNotContainAnyElementsOf(v1ChunkIds);

        assertThat(vectorChunkIds(WARNING_QUERY)).contains(v2UpdatedChunkId);
        assertThat(vectorChunkIds(CREDIT_QUERY)).doesNotContainAnyElementsOf(v1ChunkIds);
        assertThat(lexicalChunkIds(WARNING_QUERY)).containsExactly(v2UpdatedChunkId);
        assertThat(hybridRetrieve(WARNING_QUERY).passages()).extracting(RulePassage::chunkId)
                .contains(v2UpdatedChunkId)
                .doesNotContainAnyElementsOf(v1ChunkIds);

        // 7. 无变化重跑：0 次模型调用、0 条新条目，运行仍正常完成。
        CountingEmbeddingClient noChange = new CountingEmbeddingClient();
        IndexRunResult idempotent = new RetrievalIndexingService(
                new JdbcRetrievalIndexRepository(dataSource), noChange, eligibilityFilter)
                .indexAndActivatePendingSources(PROFILE_ID, CHUNKING_VERSION, SCOPE, true);
        assertThat(noChange.embeddedTexts).isEmpty();
        assertThat(idempotent.indexedEntries()).isZero();
        assertThat(latestRunStatus()).isEqualTo("COMPLETED");
    }

    @Test
    void restagingAlreadyPublishedSourceIdIsRejectedWithoutMutation() {
        ReviewedKnowledgePublisher publisher = new ReviewedKnowledgePublisher(dataSource);
        publisher.publishReplacingScope(publication(SOURCE_V1, "学生手册 2026 版 v1",
                List.of(chunk(0, C1), chunk(1, C2), chunk(2, C3_V1))), DOC_FAMILY, SCOPE);
        String checksumBefore = sourceString(SOURCE_V1, "content_checksum");
        List<UUID> chunkIdsBefore = chunkIdsOf(SOURCE_V1);

        // 已上线来源必须换新 ID 暂存；同 ID 重暂存不能把线上资料撤回成 INDEXING。
        assertThatThrownBy(() -> publisher.publishAsIndexing(
                publication(SOURCE_V1, "学生手册 2026 版 v1 重试",
                        List.of(chunk(0, C1), chunk(1, C2), chunk(2, C3_V2))), DOC_FAMILY, SCOPE))
                .isInstanceOf(IllegalStateException.class);

        assertThat(sourceString(SOURCE_V1, "publication_status")).isEqualTo("PUBLISHED");
        assertThat(sourceString(SOURCE_V1, "visibility_scope")).isEqualTo("STUDENT_VISIBLE");
        assertThat(sourceString(SOURCE_V1, "content_checksum")).isEqualTo(checksumBefore);
        assertThat(sourceString(SOURCE_V1, "source_version")).isEqualTo("学生手册 2026 版 v1");
        assertThat(chunkIdsOf(SOURCE_V1)).containsExactlyElementsOf(chunkIdsBefore);
        assertThat(jdbc.queryForObject(
                "SELECT content FROM knowledge_chunk WHERE id = ?", String.class, chunkIdsBefore.get(2)))
                .isEqualTo(C3_V1);
    }

    @Test
    void guardsRejectBuildingProfileDuplicateScopeTargetsArchivedRestagingAndCrossProviderReuse() {
        activateProfile();
        ReviewedKnowledgePublisher publisher = new ReviewedKnowledgePublisher(dataSource);
        JdbcRetrievalIndexRepository repo = new JdbcRetrievalIndexRepository(dataSource);

        // 1. 发布并索引 v1
        publisher.publishReplacingScope(publication(SOURCE_V1, "学生手册 2026 版 v1",
                List.of(chunk(0, C1), chunk(1, C2))), DOC_FAMILY, SCOPE);
        new RetrievalIndexingService(repo, new Deterministic1024EmbeddingClient(), eligibilityFilter)
                .indexProfile(PROFILE_ID, CHUNKING_VERSION, SCOPE);

        // 2. 用不同 provider 的 BUILDING profile 尝试翻牌：必须被拒绝，v1 保留且 v2 保持 INDEXING。
        String buildingProfileId = "step1-building-other-provider";
        new JdbcEmbeddingProfileStore(dataSource).save(new EmbeddingProfile(
                buildingProfileId, "other-provider", MODEL, DIMENSIONS, ProfileStatus.BUILDING));
        publisher.publishAsIndexing(publication(SOURCE_V2, "学生手册 2026 版 v2",
                List.of(chunk(0, C1), chunk(1, C3_V2))), DOC_FAMILY, SCOPE);

        CountingEmbeddingClient otherProviderClient = new CountingEmbeddingClient();
        RetrievalIndexingService buildingService = new RetrievalIndexingService(
                repo, otherProviderClient, eligibilityFilter);
        assertThatThrownBy(() -> buildingService.indexAndActivatePendingSources(
                buildingProfileId, CHUNKING_VERSION, SCOPE, true))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("ACTIVE");
        // 不同供应商同名模型不得跨供应商复用 v1 的 C1/C2 向量：本轮应自己计算全部条目（含同批去重后的 C1, C2, C3_V2）后再因非 ACTIVE 回滚。
        assertThat(otherProviderClient.embeddedTexts).containsExactlyInAnyOrder(
                "[学生手册（原子发布测试） | 学生手册 2026 版 v1 / ALL | 公共选修课学分管理 第1节]\n" + C1,
                "[学生手册（原子发布测试） | 学生手册 2026 版 v1 / ALL | 公共选修课学分管理 第2节]\n" + C2,
                "[学生手册（原子发布测试） | 学生手册 2026 版 v2 / ALL | 公共选修课学分管理 第2节]\n" + C3_V2);
        assertThat(sourceString(SOURCE_V1, "publication_status")).isEqualTo("PUBLISHED");
        assertThat(sourceString(SOURCE_V2, "publication_status")).isEqualTo("INDEXING");
        assertThat(latestRunStatus()).isEqualTo("FAILED");

        // 3. 同一资料族+范围同时存在两个待激活版本 (v2 + v3) 时禁止一次翻牌。
        UUID sourceV3 = UUID.fromString("5b100000-0000-4000-8000-000000000003");
        publisher.publishAsIndexing(publication(sourceV3, "学生手册 2026 版 v3",
                List.of(chunk(0, C1), chunk(1, C3_V2))), DOC_FAMILY, SCOPE);
        RetrievalIndexingService activeService = new RetrievalIndexingService(
                repo, new Deterministic1024EmbeddingClient(), eligibilityFilter);
        assertThatThrownBy(() -> activeService.indexAndActivatePendingSources(
                PROFILE_ID, CHUNKING_VERSION, SCOPE, true))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("多个待激活版本");
        assertThat(sourceString(SOURCE_V1, "publication_status")).isEqualTo("PUBLISHED");
        assertThat(sourceString(SOURCE_V2, "publication_status")).isEqualTo("INDEXING");
        assertThat(sourceString(sourceV3, "publication_status")).isEqualTo("INDEXING");

        // 4. 清理 v3 后单独翻牌 v2，v1 归档；随后禁止对已归档的 v1 原地再暂存。
        jdbc.update("DELETE FROM knowledge_chunk WHERE source_id = ?", sourceV3);
        jdbc.update("DELETE FROM knowledge_source WHERE id = ?", sourceV3);
        activeService.indexAndActivatePendingSources(PROFILE_ID, CHUNKING_VERSION, SCOPE, true);
        assertThat(sourceString(SOURCE_V1, "publication_status")).isEqualTo("ARCHIVED");
        assertThat(sourceString(SOURCE_V2, "publication_status")).isEqualTo("PUBLISHED");

        assertThatThrownBy(() -> publisher.publishAsIndexing(
                publication(SOURCE_V1, "学生手册 2026 版 v1 篡改重试",
                        List.of(chunk(0, C3_V2))), DOC_FAMILY, SCOPE))
                .isInstanceOf(IllegalStateException.class);
        assertThat(sourceString(SOURCE_V1, "publication_status")).isEqualTo("ARCHIVED");
    }

    private void activateProfile() {
        // ACTIVE profile 必须带 activated_at；用 store 而不是仓储直接 INSERT，避免绕过该约束。
        new JdbcEmbeddingProfileStore(dataSource).save(new EmbeddingProfile(
                PROFILE_ID, PROVIDER, MODEL, DIMENSIONS, ProfileStatus.ACTIVE));
    }

    private static ReviewedKnowledgePublication publication(
            UUID sourceId, String sourceVersion, List<ReviewedKnowledgeChunk> chunks) {
        return new ReviewedKnowledgePublication(
                sourceId,
                "学生手册（原子发布测试）",
                "STUDENT_HANDBOOK",
                sourceVersion,
                "https://example.invalid/student-handbook",
                "本地临时库",
                "自动化测试资料，仅用于 PG16 临时库",
                true,
                true,
                ReviewedKnowledgePublication.APPROVED_STATUS,
                Instant.parse("2026-09-01T00:00:00Z"),
                chunks);
    }

    private static ReviewedKnowledgeChunk chunk(int index, String content) {
        return new ReviewedKnowledgeChunk(index, "公共选修课学分管理 第" + (index + 1) + "节",
                "第 " + (index + 1) + " 页", index + 1, content);
    }

    private List<UUID> vectorChunkIds(String query) {
        return new JdbcVectorCandidateRetriever(
                dataSource, eligibilityFilter, PROFILE_ID, SCOPE, CHUNKING_VERSION,
                new Deterministic1024EmbeddingClient())
                .retrieve(query, 10).stream()
                .map(RetrievedChunk::chunkId)
                .toList();
    }

    private List<UUID> lexicalChunkIds(String query) {
        return new JdbcLexicalCandidateRetriever(
                dataSource, eligibilityFilter, PROFILE_ID, SCOPE, CHUNKING_VERSION)
                .retrieve(query, 10).stream()
                .map(RetrievedChunk::chunkId)
                .toList();
    }

    private RuleRetrievalResult hybridRetrieve(String query) {
        return new PgHybridRuleRetriever(
                dataSource, PROFILE_ID, new Deterministic1024EmbeddingClient(), new NoOpRulePassageReranker())
                .retrieve(RuleRetrievalRequest.of(query));
    }

    private List<UUID> chunkIdsOf(UUID sourceId) {
        return jdbc.queryForList(
                "SELECT id FROM knowledge_chunk WHERE source_id = ? ORDER BY chunk_index",
                UUID.class, sourceId);
    }

    private String sourceString(UUID sourceId, String column) {
        return jdbc.queryForObject(
                "SELECT " + column + " FROM knowledge_source WHERE id = ?", String.class, sourceId);
    }

    private Timestamp sourceTimestamp(UUID sourceId, String column) {
        return jdbc.queryForObject(
                "SELECT " + column + " FROM knowledge_source WHERE id = ?", Timestamp.class, sourceId);
    }

    private int entryCountForSource(UUID sourceId) {
        Integer count = jdbc.queryForObject("""
                SELECT COUNT(*) FROM retrieval_index_entry entry
                JOIN knowledge_chunk chunk ON chunk.id = entry.chunk_id
                WHERE chunk.source_id = ?
                """, Integer.class, sourceId);
        return count == null ? 0 : count;
    }

    private int entryCountForRun(UUID runId) {
        Integer count = jdbc.queryForObject(
                "SELECT COUNT(*) FROM retrieval_index_entry WHERE run_id = ?", Integer.class, runId);
        return count == null ? 0 : count;
    }

    private UUID latestRunId(String status) {
        return jdbc.queryForObject(
                "SELECT id FROM retrieval_index_run WHERE status = ? "
                        + "ORDER BY started_at DESC, id DESC LIMIT 1", UUID.class, status);
    }

    private String latestRunStatus() {
        return jdbc.queryForObject(
                "SELECT status FROM retrieval_index_run ORDER BY started_at DESC, id DESC LIMIT 1",
                String.class);
    }

    /** 确定性 1024 维特征向量：只需稳定排序，不依赖真实供应商。 */
    private static float[] vectorFor(String text) {
        float[] vector = new float[DIMENSIONS];
        long seed = text.hashCode() * 31L;
        for (int i = 0; i < DIMENSIONS; i++) {
            vector[i] = Math.floorMod(seed + i * 17L, 997) / 997.0f;
        }
        // 保证范数非零：全零向量会让余弦距离退化成 NaN。
        vector[0] += 1.0f;
        return vector;
    }

    private static class Deterministic1024EmbeddingClient implements EmbeddingClient {
        @Override
        public float[] embed(String text) {
            return vectorFor(text);
        }

        @Override
        public int dimensions() {
            return DIMENSIONS;
        }
    }

    /** 记录每次实际调用文本，用于断言"只补算变化内容"而非按批次全量重算。 */
    private static final class CountingEmbeddingClient extends Deterministic1024EmbeddingClient {
        private final List<String> embeddedTexts = new ArrayList<>();

        @Override
        public float[] embed(String text) {
            embeddedTexts.add(text);
            return super.embed(text);
        }
    }

    private static final class FailingOnContentEmbeddingClient extends Deterministic1024EmbeddingClient {
        private final String failingContent;
        private final String message;

        private FailingOnContentEmbeddingClient(String failingContent, String message) {
            this.failingContent = failingContent;
            this.message = message;
        }

        @Override
        public float[] embed(String text) {
            if (failingContent.equals(text.substring(text.indexOf('\n') + 1))) {
                throw new IllegalStateException(message);
            }
            return super.embed(text);
        }
    }
}
