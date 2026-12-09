package com.zhku.knowledge.retrieval.structured;

import com.zhku.knowledge.ZhkuDatabaseTestConfig;
import com.zhku.knowledge.ZhkuFlywayTestSupport;
import com.zhku.knowledge.retrieval.EmbeddingClient;
import com.zhku.knowledge.retrieval.EmbeddingProfile;
import com.zhku.knowledge.retrieval.IndexRunResult;
import com.zhku.knowledge.retrieval.IndexableChunk;
import com.zhku.knowledge.retrieval.JdbcRetrievalIndexRepository;
import com.zhku.knowledge.retrieval.ProfileStatus;
import com.zhku.knowledge.retrieval.RetrievalEligibilityFilter;
import com.zhku.knowledge.retrieval.RetrievalIndexRepository.EmbeddingReuseKey;
import com.zhku.knowledge.retrieval.RetrievalIndexingService;
import com.zhku.knowledge.retrieval.structured.JdbcStructuredRuleIngestor.VersionMode;
import com.zhku.knowledge.retrieval.structured.RulePassageReranker.NoOpRulePassageReranker;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.RulePassage;
import com.zhku.knowledge.retrieval.structured.StructuredRuleChunker.Metadata;
import com.zhku.knowledge.retrieval.structured.StructuredRuleDocument.EffectiveStatus;
import com.zhku.knowledge.retrieval.structured.StructuredRuleDocument.StructuredRuleChunk;
import com.zhku.knowledge.retrieval.structured.TableSummaryGenerator.MarkdownTable;
import com.zhku.knowledge.ruleagent.HybridOnlinePipelineConfig;
import com.zhku.knowledge.ruleagent.HybridOnlineRuleAgentPipeline;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Owner;
import com.zhku.knowledge.ruleagent.RuleAgentContract.TaskStatus;
import com.zhku.knowledge.ruleagent.RuleAgentRunner;
import com.zhku.knowledge.ruleagent.RuleChatClient;
import com.zhku.knowledge.ruleagent.RuleChatClient.ChatRequest;
import com.zhku.knowledge.ruleagent.RuleChatClient.ChatResponse;
import com.zhku.knowledge.ruleagent.RuleChatClient.TokenUsage;
import com.zhku.knowledge.testing.TestLayers;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.sql.PreparedStatement;
import java.sql.Types;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import com.zhku.agent.agent.runtime.AgentRunContext;

/**
 * PG16（{@code pgvector:0.8.6-pg16-bookworm}）真实 V32 双视图表格验收。
 *
 * <p>离线测试只能证明 Java 构造了正确的字符串；这里在专用临时库上验证：
 * 迁移列/部分 GIN 索引/角色约束真实生效，入库时表格向量使用摘要而非 Markdown，
 * 召回后引用仍指向 generation_content，并按 retrieval_text 决定向量能否复用。</p>
 */
@Timeout(180)
@Tag(TestLayers.TEMPDB)
class TableDualViewRetrievalTempDbTest {

    private static final Pattern ISOLATED =
            Pattern.compile("^jdbc:postgresql://127\\.0\\.0\\.1:([0-9]{4,5})/zhkuagent_rulecheck_e2e$");
    private static final String PROFILE_ID = "pg16-table-dual-view-1024";

    private static final String TITLE = "表格双视图测试手册";
    private static final String VERSION = "2025.9.2";
    private static final List<String> COHORTS = List.of("ALL");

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
        hikari.setPoolName("zhku-table-dual-view-pg16-tempdb");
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
    void v32MigrationAddsDualViewColumnsPartialGinIndexAndTableConstraints() {
        List<String> columns = jdbc.queryForList(
                "SELECT column_name FROM information_schema.columns WHERE table_name = 'knowledge_chunk'",
                String.class);
        assertThat(columns).contains("retrieval_text", "generation_content");

        String indexDefinition = jdbc.queryForObject(
                "SELECT indexdef FROM pg_indexes "
                        + "WHERE schemaname = 'public' AND indexname = 'idx_knowledge_chunk_retrieval_text_trgm_gin'",
                String.class);
        assertThat(indexDefinition)
                .contains("USING gin")
                .contains("gin_trgm_ops")
                .contains("retrieval_text IS NOT NULL");

        UUID sourceId = insertSource("v32_constraint_family");
        insertChunk(sourceId, 0, "PARENT", null);
        insertChunk(sourceId, 1, "TABLE", null);
        assertThat(jdbc.queryForObject(
                "SELECT chunk_role FROM knowledge_chunk WHERE chunk_index = 1", String.class))
                .isEqualTo("TABLE");

        assertThatThrownBy(() -> insertChunk(sourceId, 2, "UNKNOWN", null))
                .isInstanceOf(DataIntegrityViolationException.class);

        UUID parentId = jdbc.queryForObject(
                "SELECT id FROM knowledge_chunk WHERE chunk_index = 0", UUID.class);
        assertThatThrownBy(() -> insertChunk(sourceId, 3, "TABLE", parentId))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void endToEndDualViewIngestRetrievalPackingCitationAndVectorReuseOnPg16() {
        MarkdownTable table = new MarkdownTable(
                "表1 绩点换算表",
                List.of("分数段", "等级", "绩点"),
                List.of(
                        List.of("90-100", "优秀", "4.0-5.0"),
                        List.of("80-89", "良好", "3.0-3.9"),
                        List.of("<60", "不及格", "0.0")));

        StructuredRuleDocument prose = new StructuredRuleChunker(180).chunkText("""
                第一章 总则
                第1条 本办法适用于全日制本科生学分绩点换算。
                第2条 学生成绩与绩点按照附表1换算。
                """, new Metadata(
                "table_dual_view_family", VERSION, TITLE, "REGULATION", "ACADEMIC_RULES",
                COHORTS, EffectiveStatus.ACTIVE, "table-dual-view.md", "a".repeat(64),
                "dual-view-table-v1"));

        StructuredRuleChunk tableChunk = TableSummaryGenerator.buildTableChunk(
                "table-0001-001", prose.chunks().size(), "表1 绩点换算表", null,
                "第一章 总则 > 表1 绩点换算表", 1, 1,
                "第1页，表1 绩点换算表，分片1", table);
        StructuredRuleDocument document = new StructuredRuleChunker(180)
                .withTableChunks(prose, List.of(tableChunk));

        CapturingEmbeddingClient embeddingClient = new CapturingEmbeddingClient();
        var ingestResult = new JdbcStructuredRuleIngestor(dataSource).ingest(
                document, PROFILE_ID, "synthetic", "synthetic-1024",
                embeddingClient, VersionMode.COEXIST_BY_COHORT);

        assertThat(ingestResult.indexedEntries()).isEqualTo(document.chunks().size());
        assertThat(embeddingClient.capturedInputs).hasSize(document.chunks().size());
        String tableVectorInput = embeddingClient.capturedInputs.stream()
                .filter(input -> input.contains(tableChunk.retrievalText()))
                .findFirst()
                .orElseThrow();
        assertThat(tableVectorInput)
                .as("表格必须用 retrievalText 生成向量，不能把 Markdown 分隔行喂给模型")
                .contains(tableChunk.retrievalText())
                .doesNotContain("| --- |");

        var retriever = new PgHybridRuleRetriever(
                dataSource, PROFILE_ID, embeddingClient, new NoOpRulePassageReranker());
        RuleRetrievalResult retrieval = retriever.retrieve(
                RuleRetrievalRequest.of("分数段 不及格 0.0 绩点"));
        RulePassage tablePassage = retrieval.passages().stream()
                .filter(passage -> tableChunk.content().equals(passage.content()))
                .findFirst()
                .orElseThrow(() -> new AssertionError("混合召回未返回表格原文: " + retrieval.passages()));

        assertThat(tablePassage.content()).isEqualTo(tableChunk.generationContent());
        assertThat(tablePassage.matchedSnippet()).isEqualTo(tableChunk.retrievalText());
        assertThat(tablePassage.contentChecksum())
                .isEqualTo(StructuredRuleChunker.sha256(tableChunk.content()));

        RuleRetrievalIndexRepositoryReuse reuse = new RuleRetrievalIndexRepositoryReuse(dataSource);
        IndexableChunk storedTable = reuse.tableChunk(tableChunk.content());
        assertThat(storedTable.retrievalText()).isEqualTo(tableChunk.retrievalText());
        String unchangedKey = EmbeddingTextFormatter.contextReuseKey(storedTable);
        assertThat(reuse.findReusable(storedTable, unchangedKey)).isTrue();

        String rewrittenRetrieval = tableChunk.retrievalText().replace("不及格", "未通过");
        String changedKey = EmbeddingTextFormatter.contextReuseKey(
                storedTable.sourceTitle(), storedTable.applicableCohorts(),
                storedTable.hierarchyPath(), storedTable.sectionTitle(),
                storedTable.content(), rewrittenRetrieval);
        assertThat(changedKey).isNotEqualTo(unchangedKey);
        assertThat(reuse.findReusable(storedTable, changedKey))
                .as("摘要变化后必须停止复用旧向量").isFalse();

        String question = "绩点换算表中不及格对应多少绩点？";
        CapturingChatClient chat = new CapturingChatClient();
        var pipeline = new HybridOnlineRuleAgentPipeline(
                retriever, chat, HybridOnlinePipelineConfig.defaults().withSupplementaryRetrieval(false, 0),
                "synthetic-1024", "synthetic-rerank");
        var input = RuleAgentRunner.Input.single(new Owner(UUID.randomUUID(), UUID.randomUUID()),
                UUID.randomUUID(), question);
        var outcome = pipeline.run(AgentRunContext.create(question), input);

        assertThat(outcome.snapshot().taskStatus()).isEqualTo(TaskStatus.RESOLVED);
        assertThat(outcome.snapshot().result().evidence()).isNotEmpty();
        var rowEvidence = outcome.snapshot().result().evidence().stream()
                .filter(evidence -> evidence.quote().contains("不及格"))
                .findFirst()
                .orElseThrow(() -> new AssertionError("未产出表格行证据: " + outcome.snapshot().result()));
        assertThat(rowEvidence.quote())
                .contains("<60")
                .contains("不及格")
                .contains("0.0");
        assertThat(tableChunk.content().substring(
                (int) rowEvidence.startInclusive(), (int) rowEvidence.endExclusive()))
                .as("证据偏移必须能在 generation_content 上逐字还原")
                .isEqualTo(rowEvidence.quote());
        assertThat(outcome.snapshot().result().evidence())
                .anyMatch(evidence -> evidence.quote().contains("| --- |"));
    }

    @Test
    void v32GenerationContentConstraintRejectsInsertAndUpdateDrift() {
        UUID sourceId = insertSource("generation_content_constraint_family");

        // INSERT 时 generation_content 与 content 不一致必须被 V32 约束拒绝。
        assertThatThrownBy(() -> jdbc.update("""
                INSERT INTO knowledge_chunk (
                    id, source_id, chunk_index, source_locator, content, content_checksum,
                    chunk_role, generation_content
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """, UUID.randomUUID(), sourceId, 0, "第1页", "原文A", "e".repeat(64),
                "TABLE", "与原文不一致"))
                .isInstanceOf(DataIntegrityViolationException.class);

        UUID chunkId = insertDualViewChunk(sourceId, 1, "TABLE", "原文A", "摘要A");

        // 原地 UPDATE 把 generation_content 改成不同正文同样必须被拒绝。
        assertThatThrownBy(() -> jdbc.update(
                "UPDATE knowledge_chunk SET generation_content = ? WHERE id = ?",
                "与原文不一致", chunkId))
                .isInstanceOf(DataIntegrityViolationException.class);
        assertThat(jdbc.queryForObject(
                "SELECT generation_content FROM knowledge_chunk WHERE id = ?", String.class, chunkId))
                .isEqualTo("原文A");
    }

    @Test
    void inPlaceRetrievalTextUpdateFailsSameVersionButNewVersionEmbedsFreshSummary() {
        String content = "表1 成绩换算\n| 分数 | 等级 |\n| --- | --- |\n| 90-100 | 优秀 |";
        String summaryA = "表1 成绩换算：包含列[分数、等级]；共1行；第1行：分数=90-100，等级=优秀。";
        String summaryB = "表1 成绩换算：包含列[分数、等级]；共1行；第1行：分数=90-100，等级=未通过。";

        UUID sourceId = insertEligibleSource("dual_view_drift_family");
        UUID chunkId = insertDualViewChunk(sourceId, 0, "TABLE", content, summaryA);
        JdbcRetrievalIndexRepository repository = new JdbcRetrievalIndexRepository(dataSource);
        repository.registerProfile(new EmbeddingProfile(
                PROFILE_ID, "synthetic", "synthetic-1024", 1024, ProfileStatus.BUILDING));
        RetrievalEligibilityFilter filter = new RetrievalEligibilityFilter(Clock.systemUTC());

        CapturingEmbeddingClient firstClient = new CapturingEmbeddingClient();
        IndexRunResult first = new RetrievalIndexingService(repository, firstClient, filter)
                .indexProfile(PROFILE_ID, "v1", "ACADEMIC_RULES");
        assertThat(first.indexedEntries()).isEqualTo(1);
        assertThat(firstClient.capturedInputs).anyMatch(input -> input.contains(summaryA));

        // 原地改写摘要但保持 content 不变：同切分版本重跑必须报漂移，而不是静默跳过。
        jdbc.update("UPDATE knowledge_chunk SET retrieval_text = ? WHERE id = ?", summaryB, chunkId);

        CapturingEmbeddingClient driftClient = new CapturingEmbeddingClient();
        assertThatThrownBy(() -> new RetrievalIndexingService(
                new JdbcRetrievalIndexRepository(dataSource), driftClient, filter)
                .indexProfile(PROFILE_ID, "v1", "ACADEMIC_RULES"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("片段内容已变化");
        assertThat(driftClient.capturedInputs).isEmpty();

        // 新建切分版本后，摘要 B 的 SHA 与旧条目摘要 A 不同，绝不能复用旧向量。
        CapturingEmbeddingClient v2Client = new CapturingEmbeddingClient();
        IndexRunResult v2 = new RetrievalIndexingService(
                new JdbcRetrievalIndexRepository(dataSource), v2Client, filter)
                .indexProfile(PROFILE_ID, "v2", "ACADEMIC_RULES");
        assertThat(v2.indexedEntries()).isEqualTo(1);
        assertThat(v2Client.capturedInputs).anyMatch(input -> input.contains(summaryB));
        assertThat(v2Client.capturedInputs).noneMatch(input -> input.contains(summaryA));
    }

    // ------------------------------------------------------------------
    // PG16 写入/断言辅助
    // ------------------------------------------------------------------

    private static UUID insertSource(String docFamilyId) {
        UUID sourceId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO knowledge_source (
                    id, title, source_type, source_version, content_checksum,
                    doc_family_id, doc_version, effective_status
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """, sourceId, "表格双视图测试来源", "REGULATION", "1",
                "f".repeat(64), docFamilyId, "1", "ACTIVE");
        return sourceId;
    }

    private static void insertChunk(UUID sourceId, int chunkIndex, String role, UUID parentChunkId) {
        jdbc.update(connection -> {
            PreparedStatement statement = connection.prepareStatement("""
                    INSERT INTO knowledge_chunk (
                        id, source_id, chunk_index, source_locator, content,
                        content_checksum, chunk_role, parent_chunk_id
                    ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                    """);
            statement.setObject(1, UUID.randomUUID());
            statement.setObject(2, sourceId);
            statement.setInt(3, chunkIndex);
            statement.setString(4, "第1页");
            statement.setString(5, "合成测试片段");
            statement.setString(6, "e".repeat(64));
            statement.setString(7, role);
            if (parentChunkId == null) {
                statement.setNull(8, Types.OTHER);
            } else {
                statement.setObject(8, parentChunkId);
            }
            return statement;
        });
    }

    private static UUID insertEligibleSource(String docFamilyId) {
        UUID sourceId = UUID.randomUUID();
        // 可被资格过滤器接受：PUBLISHED + 学生可见 + 分享权利已确认 + 明确知识范围。
        jdbc.update("""
                INSERT INTO knowledge_source (
                    id, title, source_type, source_version, content_checksum,
                    doc_family_id, doc_version, effective_status,
                    publication_status, published_at, visibility_scope, sharing_rights_confirmed,
                    knowledge_scope, target_visibility_scope, applicable_cohorts
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, 'PUBLISHED', CURRENT_TIMESTAMP,
                          'STUDENT_VISIBLE', TRUE, ?, 'STUDENT_VISIBLE', ARRAY['ALL']::TEXT[])
                """, sourceId, TITLE, "REGULATION", "1", "f".repeat(64),
                docFamilyId, "1", "ACTIVE", "ACADEMIC_RULES");
        return sourceId;
    }

    private static UUID insertDualViewChunk(
            UUID sourceId, int chunkIndex, String role, String content, String retrievalText) {
        UUID chunkId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO knowledge_chunk (
                    id, source_id, chunk_index, source_locator, content, content_checksum,
                    chunk_role, parent_chunk_id, retrieval_text, generation_content,
                    hierarchy_path, section_title, lexical_tokens
                ) VALUES (?, ?, ?, ?, ?, ?, ?, NULL, ?, ?, ?, ?, '')
                """, chunkId, sourceId, chunkIndex, "第1页", content,
                StructuredRuleChunker.sha256(content), role, retrievalText, content,
                "第一章 > 表1", "表1");
        return chunkId;
    }

    /** 只复用仓储读取与上下文复用判定，避免把断言逻辑散落在测试方法里。 */
    private static final class RuleRetrievalIndexRepositoryReuse {
        private final JdbcRetrievalIndexRepository repository;

        private RuleRetrievalIndexRepositoryReuse(javax.sql.DataSource dataSource) {
            this.repository = new JdbcRetrievalIndexRepository(dataSource);
        }

        private IndexableChunk tableChunk(String content) {
            return repository.listChunksWithSourceState().stream()
                    .filter(chunk -> content.equals(chunk.content()))
                    .findFirst()
                    .orElseThrow(() -> new AssertionError("listChunksWithSourceState 未读到表格切片"));
        }

        private boolean findReusable(IndexableChunk chunk, String contextKey) {
            EmbeddingReuseKey key = new EmbeddingReuseKey(chunk.contentChecksum(), contextKey);
            return repository.findReusableVectorsByContext(
                    "synthetic", "synthetic-1024", 1024, List.of(key)).containsKey(key);
        }
    }

    /** 捕获入库阶段真正送入模型的文本；查询阶段只产向量，不污染捕获列表。 */
    private static final class CapturingEmbeddingClient implements EmbeddingClient {

        private final List<String> capturedInputs = new ArrayList<>();

        @Override
        public float[] embed(String text) {
            capturedInputs.add(text);
            return vector(text);
        }

        @Override
        public List<float[]> embedAll(List<String> texts) {
            capturedInputs.addAll(texts);
            return texts.stream().map(CapturingEmbeddingClient::vector).toList();
        }

        @Override
        public int dimensions() {
            return 1024;
        }

        private static float[] vector(String text) {
            String lower = text.toLowerCase(Locale.ROOT);
            float[] vector = new float[1024];
            vector[0] = 0.05f;
            if (lower.contains("绩点换算")) {
                vector[10] += 1.0f;
            }
            if (lower.contains("分数段")) {
                vector[11] += 1.0f;
            }
            if (lower.contains("不及格")) {
                vector[12] += 1.0f;
            }
            if (lower.contains("0.0")) {
                vector[13] += 1.0f;
            }
            if (lower.contains("优秀")) {
                vector[14] += 1.0f;
            }
            if (lower.contains("良好")) {
                vector[15] += 1.0f;
            }
            double norm = 0.0;
            for (float value : vector) {
                norm += value * value;
            }
            float inverse = (float) (1.0 / Math.sqrt(norm));
            for (int i = 0; i < vector.length; i++) {
                vector[i] *= inverse;
            }
            return vector;
        }
    }

    /** 从最终提示词里定位真实 spanId，避免硬编码易随裁剪顺序漂移的 S1/S2。 */
    private static final class CapturingChatClient implements RuleChatClient {

        private static final Pattern SPAN = Pattern.compile("\\[(P\\d+-S\\d+)\\] ");

        @Override
        public ChatResponse complete(ChatRequest request) {
            String headerId = spanId(request.userPrompt(), "| --- |");
            String rowId = spanId(request.userPrompt(), "不及格");
            return new ChatResponse("""
                    {"decision":"ANSWER","claims":[{
                      "statement":"绩点换算表规定 90-100 分为优秀，低于 60 分为不及格且绩点为 0.0。",
                      "spanIds":["%s","%s"]
                    }],"unaddressed_gaps":[]}
                    """.formatted(headerId, rowId), "stub", TokenUsage.ZERO, 5L, "stop");
        }

        @Override
        public String model() {
            return "stub";
        }

        private static String spanId(String prompt, String marker) {
            Matcher matcher = SPAN.matcher(prompt);
            List<Integer> starts = new ArrayList<>();
            List<Integer> ends = new ArrayList<>();
            List<String> ids = new ArrayList<>();
            while (matcher.find()) {
                starts.add(matcher.end());
                ends.add(matcher.start());
                ids.add(matcher.group(1));
            }
            for (int index = 0; index < ids.size(); index++) {
                int from = starts.get(index);
                int to = index + 1 < ids.size() ? ends.get(index + 1) : prompt.length();
                String block = prompt.substring(from, to);
                if (block.contains(marker)) {
                    return ids.get(index);
                }
            }
            throw new AssertionError("提示词中没有包含 " + marker + " 的 span: " + prompt);
        }
    }
}
