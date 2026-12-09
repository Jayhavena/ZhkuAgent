package com.zhku.knowledge.retrieval.structured;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhku.knowledge.retrieval.EmbeddingClient;
import com.zhku.knowledge.retrieval.EmbeddingProfile;
import com.zhku.knowledge.retrieval.IndexRunResult;
import com.zhku.knowledge.retrieval.IndexableChunk;
import com.zhku.knowledge.retrieval.ProfileStatus;
import com.zhku.knowledge.retrieval.RetrievalEligibilityFilter;
import com.zhku.knowledge.retrieval.RetrievalIndexRepository;
import com.zhku.knowledge.retrieval.RetrievalIndexingService;
import com.zhku.knowledge.retrieval.SourceEligibilitySnapshot;
import com.zhku.knowledge.retrieval.structured.StructuredRuleDocument.ChunkRole;
import com.zhku.knowledge.retrieval.structured.StructuredRuleDocument.StructuredRuleChunk;
import com.zhku.knowledge.retrieval.structured.TableSummaryGenerator.MarkdownTable;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Step 5 表格双视图的离线单元测试：只验证 Java 侧确定性契约，
 * 不依赖 PG16、不触网，也不把真实索引/召回行为当成这里能证明的东西。
 */
class TableDualViewAndPackingTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String TABLE_CAPTION = "表1 成绩与绩点换算";

    @Test
    void parseMarkdownTableSupportsCaptionEscapesAlignmentAndRaggedRows() {
        MarkdownTable withCaption = TableSummaryGenerator.parseMarkdownTable("""
                表1 成绩构成
                | 学号 | 姓名 | 成绩 |
                | --- | --- | --- |
                | 001 | 张三 | 90 |
                """);
        assertThat(withCaption.caption()).isEqualTo("表1 成绩构成");
        assertThat(withCaption.headers()).containsExactly("学号", "姓名", "成绩");
        assertThat(withCaption.rows()).containsExactly(List.of("001", "张三", "90"));

        MarkdownTable withoutCaption = TableSummaryGenerator.parseMarkdownTable("""
                | 科目 | 成绩 |
                | :--- | ---: |
                | 数学 | 90 |
                """);
        assertThat(withoutCaption.caption()).isEmpty();
        assertThat(withoutCaption.headers()).containsExactly("科目", "成绩");
        assertThat(withoutCaption.rows()).containsExactly(List.of("数学", "90"));

        MarkdownTable escaped = TableSummaryGenerator.parseMarkdownTable(
                "| 公式 | 说明 |\n| :---: | ---: |\n| a \\| b | c \\\\ d |\n");
        assertThat(escaped.headers()).containsExactly("公式", "说明");
        assertThat(escaped.rows()).containsExactly(List.of("a | b", "c \\ d"));

        MarkdownTable ragged = TableSummaryGenerator.parseMarkdownTable(
                "| A | B | C |\n| --- | --- | --- |\n| 1 |\n| 1 | 2 | 3 | 4 |\n");
        assertThat(ragged.rows()).containsExactly(
                List.of("1", "", ""),
                List.of("1", "2", "3"));
    }

    @Test
    void parseMarkdownTableRejectsMissingSeparatorAndColumnMismatch() {
        assertThatThrownBy(() -> TableSummaryGenerator.parseMarkdownTable("| A | B |\n| 1 | 2 |"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("分隔行");
        assertThatThrownBy(() -> TableSummaryGenerator.parseMarkdownTable(
                "| A | B |\n| --- | --- | --- |\n| 1 | 2 | 3 |"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("列数不一致");
    }

    @Test
    void renderAndSummaryKeepCaptionHeadersAndRowPairs() {
        MarkdownTable table = new MarkdownTable(TABLE_CAPTION,
                List.of("分数段", "等级", "绩点"),
                List.of(List.of("90-100", "优秀", "4.0-5.0"),
                        List.of("80-89", "良好", "3.0-3.9"),
                        List.of("<60", "不及格", "0.0")));

        String rendered = TableSummaryGenerator.renderMarkdownTable(table);
        assertThat(rendered).isEqualTo("""
                表1 成绩与绩点换算
                | 分数段 | 等级 | 绩点 |
                | --- | --- | --- |
                | 90-100 | 优秀 | 4.0-5.0 |
                | 80-89 | 良好 | 3.0-3.9 |
                | <60 | 不及格 | 0.0 |""");

        String retrieval = TableSummaryGenerator.generateRetrievalText(
                TABLE_CAPTION, "第一章 总则 > 第一条", table.headers(), table.rows());
        assertThat(retrieval)
                .startsWith(TABLE_CAPTION + "（第一章 总则 > 第一条）：包含列[分数段、等级、绩点]；共3行")
                .contains("第1行：分数段=90-100，等级=优秀，绩点=4.0-5.0")
                .contains("第3行：分数段=<60，等级=不及格，绩点=0.0")
                .endsWith("。");

        String fromMarkdown = TableSummaryGenerator.generateFromMarkdown(
                "自定义表名", "第一章 总则 > 第一条", rendered);
        assertThat(fromMarkdown)
                .startsWith("自定义表名（第一章 总则 > 第一条）：")
                .doesNotContain(TABLE_CAPTION);
    }

    @Test
    void buildTableChunkProducesTableRoleDualViewAndProtectedLexicalTokens() {
        MarkdownTable table = new MarkdownTable(TABLE_CAPTION,
                List.of("分数", "等级", "课程代码"),
                List.of(List.of("3.50", "优秀", "CS-101"),
                        List.of("<60", "不及格", "CS-101")));

        StructuredRuleChunk chunk = TableSummaryGenerator.buildTableChunk(
                "table-0001-001", 3, TABLE_CAPTION, null,
                "第一章 总则 > 表1 成绩与绩点换算", 2, 3, "第2-3页，表1，分片1", table);

        assertThat(chunk.chunkRole()).isEqualTo(ChunkRole.TABLE);
        assertThat(chunk.parentChunkKey()).isNull();
        assertThat(chunk.content()).isEqualTo(chunk.generationContent());
        assertThat(chunk.content()).isEqualTo(TableSummaryGenerator.renderMarkdownTable(table));
        assertThat(chunk.contentChecksum()).isEqualTo(StructuredRuleChunker.sha256(chunk.content()));
        assertThat(chunk.retrievalText())
                .contains(TABLE_CAPTION, "包含列[分数、等级、课程代码]")
                .contains("第1行：分数=3.50，等级=优秀，课程代码=CS-101")
                .contains("第2行：分数=<60，等级=不及格，课程代码=CS-101");
        assertThat(chunk.lexicalTokens())
                .contains("3.50")
                .contains(AcademicLexicalTokenizer.toIndexableTokens("CS-101"))
                .doesNotContain("| --- |");
    }

    @Test
    void legacyFifteenFieldJsonStillDeserializesWithNullDualView() throws Exception {
        String legacy = """
                {
                  "schemaVersion": 1,
                  "docFamilyId": "legacy_family",
                  "docVersion": "1",
                  "title": "旧版结构化规章",
                  "sourceType": "REGULATION",
                  "knowledgeScope": "ACADEMIC_RULES",
                  "applicableCohorts": ["ALL"],
                  "effectiveStatus": "ACTIVE",
                  "sourceFileName": "legacy.md",
                  "sourceSha256": "%s",
                  "chunkingVersion": "structured-parent-child-v1",
                  "chunks": [{
                    "chunkKey": "clause-0001",
                    "parentChunkKey": null,
                    "chunkRole": "PARENT",
                    "chunkIndex": 0,
                    "partTitle": null,
                    "chapterTitle": "第一章 总则",
                    "sectionTitle": "第一条",
                    "clauseNo": "第一条",
                    "hierarchyPath": "第一章 总则 > 第一条",
                    "pageStart": 1,
                    "pageEnd": 1,
                    "sourceLocator": "PDF第1页，第一条",
                    "content": "第一条 本规定适用于全日制本科生。",
                    "contentChecksum": "%s",
                    "lexicalTokens": "第一条 本规定 适用 全日制 本科生"
                  }]
                }
                """.formatted("a".repeat(64),
                StructuredRuleChunker.sha256("第一条 本规定适用于全日制本科生。"));

        StructuredRuleDocument document = JSON.readValue(legacy, StructuredRuleDocument.class);
        StructuredRuleChunk chunk = document.chunks().getFirst();
        assertThat(chunk.retrievalText()).isNull();
        assertThat(chunk.generationContent()).isNull();
        assertThat(chunk.effectiveRetrievalText()).isEqualTo(chunk.content());
        assertThat(chunk.effectiveGenerationContent()).isEqualTo(chunk.content());
    }

    @Test
    void tableRoleJsonMatchingExtractorOutputDeserializesCleanly() throws Exception {
        String tableJson = """
                {
                  "schemaVersion": 1,
                  "docFamilyId": "table_family",
                  "docVersion": "1",
                  "title": "表格规章",
                  "sourceType": "REGULATION",
                  "knowledgeScope": "ACADEMIC_RULES",
                  "applicableCohorts": ["ALL"],
                  "effectiveStatus": "ACTIVE",
                  "sourceFileName": "table.md",
                  "sourceSha256": "%s",
                  "chunkingVersion": "dual-view-table-v1",
                  "chunks": [{
                    "chunkKey": "table-0001-001",
                    "parentChunkKey": null,
                    "chunkRole": "TABLE",
                    "chunkIndex": 0,
                    "partTitle": null,
                    "chapterTitle": null,
                    "sectionTitle": "表1 成绩与绩点换算",
                    "clauseNo": null,
                    "hierarchyPath": "第一章 总则 > 表1 成绩与绩点换算",
                    "pageStart": 2,
                    "pageEnd": 2,
                    "sourceLocator": "第2页，表1 成绩与绩点换算，分片1",
                    "content": "%s",
                    "contentChecksum": "%s",
                    "lexicalTokens": "",
                    "retrievalText": "%s",
                    "generationContent": "%s"
                  }]
                }
                """.formatted("b".repeat(64),
                "表1 成绩与绩点换算\\n| 分数段 | 等级 | 绩点 |\\n| --- | --- | --- |\\n| <60 | 不及格 | 0.0 |",
                StructuredRuleChunker.sha256(
                        "表1 成绩与绩点换算\n| 分数段 | 等级 | 绩点 |\n| --- | --- | --- |\n| <60 | 不及格 | 0.0 |"),
                "表1 成绩与绩点换算：包含列[分数段、等级、绩点]；共1行；第1行：分数段=<60，等级=不及格，绩点=0.0。",
                "表1 成绩与绩点换算\\n| 分数段 | 等级 | 绩点 |\\n| --- | --- | --- |\\n| <60 | 不及格 | 0.0 |");

        StructuredRuleDocument document = JSON.readValue(tableJson, StructuredRuleDocument.class);
        StructuredRuleChunk chunk = document.chunks().getFirst();
        assertThat(chunk.chunkRole()).isEqualTo(ChunkRole.TABLE);
        assertThat(chunk.parentChunkKey()).isNull();
        assertThat(chunk.content()).isEqualTo(chunk.generationContent());
        assertThat(chunk.effectiveRetrievalText()).isEqualTo(chunk.retrievalText());
        assertThat(chunk.effectiveGenerationContent()).isEqualTo(chunk.content());
        assertThat(chunk.contentChecksum()).isEqualTo(StructuredRuleChunker.sha256(chunk.content()));
    }

    @Test
    void tableRoleWithParentChunkKeyIsRejected() {
        assertThatThrownBy(() -> new StructuredRuleChunk(
                "table-0001-001", "clause-0001", ChunkRole.TABLE, 1,
                null, null, "表1", null, "第一章 > 表1", 1, 1, "第1页，表1",
                "| A | B |\n| --- | --- |\n| 1 | 2 |", "c".repeat(64), "", "摘要", "原文"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("parentChunkKey");
    }

    @Test
    void tableEmbeddingTextUsesRetrievalViewWithoutLeakingRawMarkdown() {
        String content = "表1 成绩与绩点换算\n| 分数段 | 等级 | 绩点 |\n| --- | --- | --- |\n| <60 | 不及格 | 0.0 |";
        String retrieval = "表1 成绩与绩点换算：包含列[分数段、等级、绩点]；共1行；"
                + "第1行：分数段=<60，等级=不及格，绩点=0.0。";
        String checksum = StructuredRuleChunker.sha256(content);
        IndexableChunk chunk = indexableChunk(content, checksum, retrieval);

        String formatted = EmbeddingTextFormatter.format(chunk);
        assertThat(formatted).isEqualTo("[手册 | 1 / ALL | 第一章 > 表1]\n" + retrieval);
        assertThat(formatted).doesNotContain("| --- |", "| 分数段 |");
        // 向量输入可以独立进化，但引用原文与校验和绝不跟着摘要改写。
        assertThat(chunk.content()).isEqualTo(content);
        assertThat(chunk.contentChecksum()).isEqualTo(checksum);
    }

    @Test
    void retrievalTextChangeInvalidatesContextReuseKeyWhileNullKeepsStepTwoBehavior() {
        String content = "表1 成绩与绩点换算\n| 分数段 | 等级 | 绩点 |\n| --- | --- | --- |\n| <60 | 不及格 | 0.0 |";
        String checksum = StructuredRuleChunker.sha256(content);

        IndexableChunk first = indexableChunk(content, checksum, "摘要A：包含列[分数段、等级、绩点]。");
        IndexableChunk rewritten = indexableChunk(content, checksum, "摘要B：包含列[分数段、等级、绩点]。");

        String firstKey = EmbeddingTextFormatter.contextReuseKey(first);
        String rewrittenKey = EmbeddingTextFormatter.contextReuseKey(rewritten);
        assertThat(rewrittenKey).isNotEqualTo(firstKey);
        // contentChecksum 未变，差异必须来自 retrievalText，防止错误复用旧摘要向量。
        assertThat(first.contentChecksum()).isEqualTo(rewritten.contentChecksum());

        IndexableChunk legacy = indexableChunk(content, checksum, null);
        assertThat(EmbeddingTextFormatter.contextReuseKey(legacy))
                .isEqualTo(EmbeddingTextFormatter.contextReuseKey(
                        "手册", List.of("ALL"), "第一章 > 表1", "表1"));
    }

    @Test
    void structuredRuleChunkRejectsGenerationContentThatDiffersFromContent() {
        // 引用校验和锚定 content；generationContent 一旦不同就会让引用与校验和契约分叉。
        assertThatThrownBy(() -> new StructuredRuleChunk(
                "table-0001-001", null, ChunkRole.TABLE, 1,
                null, null, "表1", null, "第一章 > 表1", 1, 1, "第1页，表1",
                "| A | B |\n| --- | --- |\n| 1 | 2 |", "c".repeat(64), "", "摘要", "与 content 不同的原文"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("generationContent")
                .hasMessageContaining("校验和");
    }

    @Test
    void retrievalTextShaDriftOnSameChunkingVersionFailsBeforeAnyEmbeddingCall() {
        String content = "表1 成绩换算\n| 分数 | 等级 |\n| --- | --- |\n| 90-100 | 优秀 |";
        String summaryA = "表1 成绩换算：包含列[分数、等级]；共1行；第1行：分数=90-100，等级=优秀。";
        String summaryB = "表1 成绩换算：包含列[分数、等级]；共1行；第1行：分数=90-100，等级=未通过。";
        String checksum = StructuredRuleChunker.sha256(content);

        String oldSha = EmbeddingTextFormatter.retrievalTextSha256(content, summaryA);
        String newSha = EmbeddingTextFormatter.retrievalTextSha256(content, summaryB);
        assertThat(oldSha).isNotNull();
        assertThat(newSha).isNotNull().isNotEqualTo(oldSha);

        IndexableChunk candidate = new IndexableChunk(
                UUID.randomUUID(), content, checksum, "1",
                new SourceEligibilitySnapshot(
                        UUID.randomUUID(), "PUBLISHED", "STUDENT_VISIBLE", true,
                        false, "ACADEMIC_RULES", null, null),
                "STUDENT_VISIBLE", "手册", List.of("ALL"),
                "第一章 > 表1", "表1", summaryB);
        DriftRepository repository = new DriftRepository(candidate,
                new RetrievalIndexRepository.ExistingEntryFingerprint("1", checksum, oldSha));
        CountingEmbeddingClient embedding = new CountingEmbeddingClient();

        assertThatThrownBy(() -> new RetrievalIndexingService(
                repository, embedding, new RetrievalEligibilityFilter(Clock.systemUTC()))
                .indexProfile("retrieval-sha-drift-profile", "v1", "ACADEMIC_RULES"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("片段内容已变化");

        // 漂移必须在预检查阶段拦下，不能先花模型调用再失败。
        assertThat(embedding.calls).isEmpty();
        assertThat(repository.failedRuns).isEqualTo(1);
    }

    private static IndexableChunk indexableChunk(String content, String checksum, String retrievalText) {
        return new IndexableChunk(
                UUID.randomUUID(), content, checksum, "1",
                new SourceEligibilitySnapshot(
                        UUID.randomUUID(), "PUBLISHED", "STUDENT_VISIBLE", true,
                        false, "ACADEMIC_RULES", null, null),
                "INTERNAL_ONLY", "手册", List.of("ALL"),
                "第一章 > 表1", "表1", retrievalText);
    }

    /** 只记录模型调用次数的确定性 embedding：断言重点是"漂移时一次都不能调用"。 */
    private static final class CountingEmbeddingClient implements EmbeddingClient {

        private final List<String> calls = new ArrayList<>();

        @Override
        public float[] embed(String text) {
            calls.add(text);
            return new float[] {1.0f, 0.0f, 0.0f};
        }

        @Override
        public int dimensions() {
            return 3;
        }
    }

    /** 已存在条目指纹与候选片段摘要不一致的最小仓储，模拟同版本原地改写 retrievalText。 */
    private static final class DriftRepository implements RetrievalIndexRepository {

        private final IndexableChunk chunk;
        private final ExistingEntryFingerprint fingerprint;
        private int failedRuns;

        private DriftRepository(IndexableChunk chunk, ExistingEntryFingerprint fingerprint) {
            this.chunk = chunk;
            this.fingerprint = fingerprint;
        }

        @Override
        public void registerProfile(EmbeddingProfile profile) {
        }

        @Override
        public Optional<EmbeddingProfile> findProfile(String profileId) {
            return Optional.of(new EmbeddingProfile(
                    profileId, "stub", "stub-model", 3, ProfileStatus.BUILDING));
        }

        @Override
        public UUID startRun(String profileId, String chunkingVersion) {
            return UUID.randomUUID();
        }

        @Override
        public boolean appendEntry(UUID runId, String profileId, IndexableChunk chunk,
                                   String chunkingVersion, float[] embedding) {
            throw new AssertionError("摘要漂移批次不能写入任何索引条目");
        }

        @Override
        public Map<UUID, ExistingEntryFingerprint> findExistingEntriesForProfile(
                String profileId, String chunkingVersion, Collection<UUID> chunkIds) {
            return Map.of(chunk.chunkId(), fingerprint);
        }

        @Override
        public void completeRun(UUID runId, int indexedEntries) {
            throw new AssertionError("摘要漂移批次不能标记完成");
        }

        @Override
        public void failRun(UUID runId) {
            failedRuns++;
        }

        @Override
        public List<IndexableChunk> listChunksWithSourceState() {
            return List.of(chunk);
        }
    }
}
