package com.zhku.knowledge.retrieval.structured;

import com.zhku.knowledge.ZhkuDatabaseTestConfig;
import com.zhku.knowledge.ZhkuFlywayTestSupport;
import com.zhku.knowledge.retrieval.EmbeddingClient;
import com.zhku.knowledge.retrieval.JdbcRetrievalIndexRepository;
import com.zhku.knowledge.retrieval.RetrievalEligibilityFilter;
import com.zhku.knowledge.retrieval.RetrievalIndexingService;
import com.zhku.knowledge.retrieval.structured.JdbcStructuredRuleIngestor.VersionMode;
import com.zhku.knowledge.retrieval.structured.RulePassageReranker.NoOpRulePassageReranker;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.RulePassage;
import com.zhku.knowledge.retrieval.structured.StructuredRuleChunker.Metadata;
import com.zhku.knowledge.retrieval.structured.StructuredRuleDocument.ChunkRole;
import com.zhku.knowledge.retrieval.structured.StructuredRuleDocument.EffectiveStatus;
import com.zhku.knowledge.retrieval.structured.StructuredRuleDocument.StructuredRuleChunk;
import com.zhku.knowledge.testing.TestLayers;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import java.lang.reflect.Method;
import java.time.Clock;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Stream;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import org.springframework.jdbc.core.JdbcTemplate;
import static org.assertj.core.api.Assertions.assertThat;

/**
 * PG16（{@code pgvector:0.8.6-pg16-bookworm}）真实词法保护与端到端入库集成测试。
 *
 * <p>离线测试只能证明 Java 侧产出了"看起来安全"的字符串；这里把同一份词元真正交给
 * PostgreSQL {@code to_tsquery('simple', ?)} 编译，并让 {@code JdbcStructuredRuleIngestor}
 * 与 {@code PgHybridRuleRetriever} 走完整 Flyway + 索引 + 召回链路，确认：
 * <ol>
 *   <li>小数、带小数点/连字符的条款号、课程代码在真实词法解析下既不报错也不误命中；</li>
 *   <li>向量输入带统一头，但入库正文与引用跨度仍是原始 UTF-16 坐标；</li>
 *   <li>关键课程代码与绩点条件能把目标条款稳定召回 Top-1。</li>
 * </ol>
 */
@Timeout(120)
@Tag(TestLayers.TEMPDB)
class StructuredLexicalTokenProtectionTempDbTest {

    private static final Pattern ISOLATED =
            Pattern.compile("^jdbc:postgresql://127\\.0\\.0\\.1:([0-9]{4,5})/zhkuagent_rulecheck_e2e$");
    private static final String PROFILE_ID = "pg16-lexical-protection-1024";

    private static final String TITLE = "结构化规章保护词测试手册";
    private static final String VERSION = "2025.9.2";
    private static final List<String> COHORTS = List.of("2024");

    private static final String REGULATION = """
            第一编 学籍与成绩管理
            第一章 课程与成绩
            第3条 课程代码 CS-101 与 GB/T-1234 的绩点换算：平均学分绩点为3.5，依据第3.2条执行，补考后仍按3.5计算。
            第9条 学生重修公共选修课应按下列规定办理：重修课程须在下一学期教学系统开放窗口期内重新选课修读，并按规定缴纳学分学费。
            学生跨学期重修公共选修课时，其新取得的考核成绩将如实记载于成绩总表，并纳入平均学分绩点统一核算，任何学院不得擅自调整核算口径。
            但有下列情形之一的除外：
            （一）因教学计划调整停开原选修课程的，可经学院审核办理同等学分替代；
            （二）毕业班最后一学期仅缺公共选修学分的，经教务处批准可安排一次重修替代考核。
            """;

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
        hikari.setPoolName("zhku-lexical-protection-pg16-tempdb");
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

    static Stream<Arguments> protectedTokenCases() {
        return Stream.of(
                Arguments.of("3.5", "3.6"),
                Arguments.of("2.0", "2.1"),
                Arguments.of("0.75", "0.76"),
                Arguments.of("1.2.3", "1.2.4"),
                Arguments.of("第3.2条", "第3.3条"),
                Arguments.of("第24-1条", "第24-2条"),
                Arguments.of("CS-101", "CS-102"),
                Arguments.of("ERR_404", "ERR_500"),
                Arguments.of("GB/T-1234", "GB/T-9999"),
                Arguments.of("ZK-2025-01", "ZK-2025-02"));
    }

    @ParameterizedTest(name = "{0} 精确命中且 {1} 不误命中")
    @MethodSource("protectedTokenCases")
    void realPg16TsQueryMatchesOnlyExactProtectedToken(String token, String distractor) {
        String matchingDocument = AcademicLexicalTokenizer.toIndexableTokens(token);
        String distractorDocument = AcademicLexicalTokenizer.toIndexableTokens(distractor);

        String broadOr = AcademicLexicalTokenizer.toTsQueryOrExpression(token).orElseThrow();
        String focusOr = AcademicLexicalTokenizer.toFocusTsQueryOrExpression(token).orElseThrow();

        assertThat(matches(matchingDocument, broadOr))
                .as("broad OR 必须命中完整受保护词元: %s", token).isTrue();
        assertThat(matches(distractorDocument, broadOr))
                .as("broad OR 不得命中邻近干扰词: %s -> %s", token, distractor).isFalse();
        assertThat(matches(matchingDocument, focusOr))
                .as("focus OR 必须命中完整受保护词元: %s", token).isTrue();
        assertThat(matches(distractorDocument, focusOr))
                .as("focus OR 不得命中邻近干扰词: %s -> %s", token, distractor).isFalse();

        // toFocusTsQueryAndExpression 只在 2–5 个焦点词组时成立；用"受保护词 + 重修"构造真实 AND 查询。
        String andExpression = AcademicLexicalTokenizer.toFocusTsQueryAndExpression(token + " 重修").orElseThrow();
        String matchingAndDocument = AcademicLexicalTokenizer.toIndexableTokens(token + " 重修");
        String distractorAndDocument = AcademicLexicalTokenizer.toIndexableTokens(distractor + " 重修");
        assertThat(matches(matchingAndDocument, andExpression))
                .as("focus AND 必须同时命中受保护词与第二核心词: %s", token).isTrue();
        assertThat(matches(distractorAndDocument, andExpression))
                .as("focus AND 不得被共享的第二核心词带偏: %s -> %s", token, distractor).isFalse();
    }

    @Test
    void punctuationHeavyMixedQueryCompilesCleanlyInPg16() {
        String query = "GPA>=3.5 且课程 CS-101 / GB/T-1234 符合第3.2条?!";
        List<String> expressions = List.of(
                AcademicLexicalTokenizer.toTsQueryOrExpression(query).orElseThrow(),
                AcademicLexicalTokenizer.toFocusTsQueryOrExpression(query).orElseThrow(),
                AcademicLexicalTokenizer.toFocusTsQueryAndExpression(query).orElseThrow());

        for (String expression : expressions) {
            String compiled = jdbc.queryForObject(
                    "SELECT to_tsquery('simple', ?)::text", String.class, expression);
            assertThat(compiled).isNotBlank();
        }
    }

    @Test
    void endToEndIngestAndRetrievalKeepHeaderOutOfStoredContentAndRecallTargetTopOne() throws Exception {
        var chunker = new StructuredRuleChunker(180);
        StructuredRuleDocument document = chunker.chunkText(REGULATION, new Metadata(
                "lexical_protection_family",
                VERSION,
                TITLE,
                "学生手册",
                "ACADEMIC_RULES",
                COHORTS,
                EffectiveStatus.ACTIVE,
                "lexical-protection.txt",
                "b".repeat(64),
                "structured-parent-child-v1"));

        CapturingEmbeddingClient embeddingClient = new CapturingEmbeddingClient();
        var ingestor = new JdbcStructuredRuleIngestor(dataSource);
        var ingestResult = ingestor.ingest(document, PROFILE_ID, "synthetic", "synthetic-1024",
                embeddingClient, VersionMode.COEXIST_BY_COHORT);

        assertThat(ingestResult.parentChunks()).isEqualTo(2);
        assertThat(ingestResult.childChunks()).isGreaterThanOrEqualTo(2);
        assertThat(embeddingClient.capturedInputs).hasSize(ingestResult.indexedEntries());

        String expectedHeaderPrefix = "[" + TITLE + " | " + VERSION + " / " + String.join(",", COHORTS) + " | ";
        for (String input : embeddingClient.capturedInputs) {
            assertThat(input)
                    .as("每条向量输入都必须带统一头")
                    .startsWith(expectedHeaderPrefix)
                    .contains("]\n");
            // 头只允许出现一次；子切片正文里重复的 "[路径] " 前缀必须已被去重。
            assertThat(input.indexOf('['))
                    .as("子切片向量输入不得重复携带 [路径] 前缀: %s", input.substring(0, Math.min(80, input.length())))
                    .isEqualTo(input.lastIndexOf('['));
            String body = input.substring(input.indexOf('\n') + 1);
            assertThat(body).doesNotStartWith("[").isNotBlank();
        }

        List<Map.Entry<String, String>> storedRows = jdbc.query(
                "SELECT content, content_checksum FROM knowledge_chunk",
                (rs, rowNum) -> Map.entry(rs.getString("content"), rs.getString("content_checksum").stripTrailing()));
        List<Map.Entry<String, String>> expectedRows = document.chunks().stream()
                .map(chunk -> Map.entry(chunk.content(), chunk.contentChecksum()))
                .toList();
        assertThat(storedRows)
                .as("入库正文与校验和必须与切分器原文逐条完全一致，不能写入向量头或去前缀")
                .containsExactlyInAnyOrderElementsOf(expectedRows);

        List<String> storedContents = storedRows.stream().map(Map.Entry::getKey).toList();
        for (String content : storedContents) {
            assertThat(content)
                    .as("入库正文绝不能包含向量头")
                    .doesNotContain("[" + TITLE + " |");
            assertSpanInvariant("stored", content);
        }

        List<StructuredRuleChunk> children = document.chunks().stream()
                .filter(chunk -> chunk.chunkRole() == ChunkRole.CHILD)
                .toList();
        assertThat(children).allSatisfy(child -> assertThat(child.content())
                .startsWith("[" + child.hierarchyPath() + "] "));
        String clauseThreeContent = storedContents.stream()
                .filter(content -> content.contains("CS-101"))
                .findFirst()
                .orElseThrow();
        assertThat(clauseThreeContent).contains("CS-101", "GB/T-1234", "3.5", "第3.2条");
        assertThat(spansOf("P1", clauseThreeContent)).singleElement().satisfies(span ->
                assertThat(span.actualSpanText()).isEqualTo(clauseThreeContent));

        var retriever = new PgHybridRuleRetriever(
                dataSource, PROFILE_ID, embeddingClient, new NoOpRulePassageReranker());

        RuleRetrievalResult byCodesAndPoint = retriever.retrieve(
                RuleRetrievalRequest.of("CS-101 绩点 3.5 第3.2条"));
        assertThat(byCodesAndPoint.passages()).isNotEmpty();
        RulePassage codeTop = byCodesAndPoint.passages().getFirst();
        assertThat(codeTop.content())
                .as("课程代码 + 绩点 + 条款号应把目标条款召回 Top-1")
                .contains("CS-101", "GB/T-1234", "第3.2条", "3.5");

        RuleRetrievalResult byStandard = retriever.retrieve(RuleRetrievalRequest.of("GB/T-1234"));
        assertThat(byStandard.passages()).isNotEmpty();
        assertThat(byStandard.passages().getFirst().content())
                .as("斜杠标准号必须能稳定召回目标条款")
                .contains("GB/T-1234");
    }

    @Test
    void legacyPreStep2CodeRowsAndAdjacentFormsMatchAccuratelyInPg16() {
        String legacyCs101 = "cs 101 重修";
        String legacyGb1234 = "gb t 1234 考核";
        String legacyDistractor = "cs 102 重修";

        assertThat(matches(legacyCs101, AcademicLexicalTokenizer.toTsQueryOrExpression("CS-101").orElseThrow()))
                .as("Step 2 上线前已入库的 cs/101 旧分词行仍须命中 broad OR")
                .isTrue();
        assertThat(matches(legacyCs101,
                AcademicLexicalTokenizer.toFocusTsQueryAndExpression("CS-101 重修").orElseThrow()))
                .as("Step 2 上线前已入库的 cs/101 旧分词行仍须命中 focus AND")
                .isTrue();
        assertThat(matches(legacyGb1234,
                AcademicLexicalTokenizer.toTsQueryOrExpression("GB/T-1234").orElseThrow()))
                .isTrue();
        assertThat(matches(legacyDistractor,
                AcademicLexicalTokenizer.toTsQueryOrExpression("CS-101").orElseThrow()))
                .isFalse();
        assertThat(matches(AcademicLexicalTokenizer.toIndexableTokens("CS-102 重修"),
                AcademicLexicalTokenizer.toTsQueryOrExpression("CS-101").orElseThrow()))
                .as("Step 2 新入库的不同课程代码严格隔离，不能被旧词形分支误命中")
                .isFalse();

        assertThat(matches(AcademicLexicalTokenizer.toIndexableTokens("平均学分绩点 3.50"),
                AcademicLexicalTokenizer.toTsQueryOrExpression("GPA-3.50").orElseThrow()))
                .isTrue();
        assertThat(matches(AcademicLexicalTokenizer.toIndexableTokens("学分达到 50"),
                AcademicLexicalTokenizer.toTsQueryOrExpression("GPA-3.50").orElseThrow()))
                .as("GPA-3.50 不得泄漏 50 导致误命中仅含 50 的条款")
                .isFalse();

        assertThat(matches(AcademicLexicalTokenizer.toIndexableTokens("版本 V1.2.3 发布"),
                AcademicLexicalTokenizer.toTsQueryOrExpression("v1.2.3").orElseThrow()))
                .isTrue();
        assertThat(matches(AcademicLexicalTokenizer.toIndexableTokens("版本 v1.2.4 发布"),
                AcademicLexicalTokenizer.toTsQueryOrExpression("v1.2.3").orElseThrow()))
                .isFalse();
    }

    @Test
    void pg16VectorReuseDistinguishesContextsWhileReusingSameContextVersionBump() {
        var chunker = new StructuredRuleChunker(180);
        String body = """
                第一章 总则
                第1条 相同正文，平均学分绩点要求达到 3.5。
                """;
        var ingestor = new JdbcStructuredRuleIngestor(dataSource);
        CapturingEmbeddingClient seedClient = new CapturingEmbeddingClient();

        StructuredRuleDocument docA = chunker.chunkText(body, new Metadata(
                "reuse_guard_a", "v1", "手册A", "学生手册", "ACADEMIC_RULES",
                List.of("2025"), EffectiveStatus.ACTIVE, "a.txt", "1".repeat(64),
                "structured-parent-child-v1"));
        StructuredRuleDocument docAV2 = chunker.chunkText(body, new Metadata(
                "reuse_guard_a_v2", "v2", "手册A", "学生手册", "ACADEMIC_RULES",
                List.of("2025"), EffectiveStatus.ACTIVE, "a2.txt", "2".repeat(64),
                "structured-parent-child-v1"));
        StructuredRuleDocument docB = chunker.chunkText(body, new Metadata(
                "reuse_guard_b", "v1", "手册B", "学生手册", "ACADEMIC_RULES",
                List.of("2025"), EffectiveStatus.ACTIVE, "b.txt", "3".repeat(64),
                "structured-parent-child-v1"));

        ingestor.ingest(docA, PROFILE_ID, "synthetic", "synthetic-1024", seedClient, VersionMode.COEXIST_BY_COHORT);
        ingestor.ingest(docAV2, PROFILE_ID, "synthetic", "synthetic-1024", seedClient, VersionMode.COEXIST_BY_COHORT);
        ingestor.ingest(docB, PROFILE_ID, "synthetic", "synthetic-1024", seedClient, VersionMode.COEXIST_BY_COHORT);

        // 仅删除 docAV2 与 docB 的条目，保留 docA 作为 PG16 已完成向量；检验同上下文复用与跨标题不串用。
        jdbc.update("DELETE FROM retrieval_index_entry WHERE chunk_id IN "
                + "(SELECT id FROM knowledge_chunk WHERE doc_family_id IN ('reuse_guard_a_v2', 'reuse_guard_b'))");

        List<String> incrementalEmbedCalls = new ArrayList<>();
        EmbeddingClient trackingClient = new EmbeddingClient() {
            @Override
            public float[] embed(String text) {
                incrementalEmbedCalls.add(text);
                return CapturingEmbeddingClient.vector(text);
            }

            @Override
            public int dimensions() {
                return 1024;
            }
        };

        var result = new RetrievalIndexingService(
                new JdbcRetrievalIndexRepository(dataSource),
                trackingClient,
                new RetrievalEligibilityFilter(Clock.systemUTC()))
                .indexProfile(PROFILE_ID, "structured-parent-child-v1", "ACADEMIC_RULES");

        assertThat(result.indexedEntries()).isEqualTo(2);
        assertThat(incrementalEmbedCalls).singleElement().satisfies(embedded -> {
            assertThat(embedded).startsWith("[手册B | v1 / 2025 | 第一章 总则 > 第一条]\n");
            assertThat(embedded).contains("第1条 相同正文");
        });
    }

    private static boolean matches(String document, String expression) {
        Boolean matched = jdbc.queryForObject(
                "SELECT to_tsvector('simple', ?) @@ to_tsquery('simple', ?)",
                Boolean.class, document, expression);
        return Boolean.TRUE.equals(matched);
    }

    private static void assertSpanInvariant(String label, String content) throws Exception {
        List<SpanView> spans = spansOf(label, content);
        if (content.isEmpty()) {
            assertThat(spans).isEmpty();
            return;
        }
        assertThat(spans).isNotEmpty();
        int cursor = 0;
        for (SpanView span : spans) {
            assertThat(span.start()).as("区间必须从上一段末尾无缝续接").isEqualTo(cursor);
            assertThat(span.end()).isGreaterThan(span.start());
            assertThat(span.actualSpanText()).isEqualTo(content.substring(span.start(), span.end()));
            cursor = span.end();
        }
        assertThat(cursor).isEqualTo(content.length());
    }

    @SuppressWarnings("unchecked")
    private static List<SpanView> spansOf(String label, String content) throws Exception {
        Class<?> indexer = Class.forName("com.zhku.knowledge.ruleagent.PassageSpanIndexer");
        Method index = indexer.getDeclaredMethod("index", String.class, String.class);
        index.setAccessible(true);
        Map<String, Object> spans = (Map<String, Object>) index.invoke(null, label, content);

        List<SpanView> result = new ArrayList<>(spans.size());
        for (Map.Entry<String, Object> entry : spans.entrySet()) {
            Object span = entry.getValue();
            Method start = span.getClass().getDeclaredMethod("start");
            Method end = span.getClass().getDeclaredMethod("end");
            Method passageLabel = span.getClass().getDeclaredMethod("passageLabel");
            Method text = span.getClass().getDeclaredMethod("text", String.class);
            start.setAccessible(true);
            end.setAccessible(true);
            passageLabel.setAccessible(true);
            text.setAccessible(true);
            result.add(new SpanView(entry.getKey(), String.valueOf(passageLabel.invoke(span)),
                    (Integer) start.invoke(span), (Integer) end.invoke(span),
                    String.valueOf(text.invoke(span, content))));
        }
        return result;
    }

    private record SpanView(String id, String passageLabel, int start, int end, String actualSpanText) {
    }

    /** 捕获入库阶段真正送入模型的文本；查询阶段只产向量，不污染捕获列表。 */
    private static final class CapturingEmbeddingClient implements EmbeddingClient {

        private final List<String> capturedInputs = new ArrayList<>();

        @Override
        public float[] embed(String text) {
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
            if (lower.contains("cs-101")) {
                vector[10] += 1.0f;
            }
            if (lower.contains("gb/t-1234")) {
                vector[11] += 1.0f;
            }
            if (lower.contains("3.5")) {
                vector[12] += 1.0f;
            }
            if (lower.contains("第3.2条")) {
                vector[13] += 1.0f;
            }
            if (lower.contains("绩点")) {
                vector[14] += 1.0f;
            }
            if (lower.contains("重修")) {
                vector[20] += 1.0f;
            }
            if (lower.contains("缓考")) {
                vector[21] += 1.0f;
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
}
