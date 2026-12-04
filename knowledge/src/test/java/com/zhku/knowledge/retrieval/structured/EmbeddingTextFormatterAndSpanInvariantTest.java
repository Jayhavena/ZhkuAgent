package com.zhku.knowledge.retrieval.structured;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zhku.knowledge.retrieval.EmbeddingClient;
import com.zhku.knowledge.retrieval.EmbeddingProfile;
import com.zhku.knowledge.retrieval.IndexRunResult;
import com.zhku.knowledge.retrieval.IndexableChunk;
import com.zhku.knowledge.retrieval.ProfileStatus;
import com.zhku.knowledge.retrieval.RetrievalEligibilityFilter;
import com.zhku.knowledge.retrieval.RetrievalIndexRepository;
import com.zhku.knowledge.retrieval.RetrievalIndexingService;
import com.zhku.knowledge.retrieval.SourceEligibilitySnapshot;
import com.zhku.knowledge.retrieval.structured.StructuredRuleChunker.Metadata;
import com.zhku.knowledge.retrieval.structured.StructuredRuleDocument.ChunkRole;
import com.zhku.knowledge.retrieval.structured.StructuredRuleDocument.EffectiveStatus;
import com.zhku.knowledge.retrieval.structured.StructuredRuleDocument.StructuredRuleChunk;
import java.lang.reflect.Method;
import java.time.Clock;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.regex.Pattern;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 离线单元测试：统一向量输入格式与 UTF-16 原文坐标必须彼此独立。
 *
 * <p>为什么要把两件事钉在一起测试：给模型看的字符串可以带
 * {@code [标题 | 版本/年级 | 路径]} 头，但引用校验依赖的切片正文与
 * {@code PassageSpanIndexer} 偏移必须仍是入库原文。任何"顺手把头写进正文"的改动
 * 都会让引用偏移整体漂移，因此这里同时断言格式化结果与原文坐标不变。</p>
 */
class EmbeddingTextFormatterAndSpanInvariantTest {

    private static final String TITLE = "本科生课程考核手册";
    private static final String VERSION = "2025.9.2";
    private static final List<String> COHORTS = List.of("2024", "2025");
    private static final String SHA = "a".repeat(64);

    private static final String REGULATION = """
            第一编 学籍与成绩管理
            第一章 课程考核与学分
            第12条 百分制成绩与绩点换算：3.5绩点对应85分，2.0绩点对应70分；CS-101课程按GB/T-1234标准折算。
            第24条 公共选修课重修与缓考界定：学生公共选修课考核不合格的，应当参加重修并在下一学期教学系统开放窗口期内重新选课修读；因突发疾病或重大客观原因确实无法参加考核的，须在考前提交证明办理缓考手续。
            学生跨学期重修公共选修课时，其新取得的考核成绩将如实记载于成绩总表，并纳入平均学分绩点统一核算，任何学院不得擅自调整核算口径。
            但有下列情形之一的除外：
            （一）因教学计划调整停开原选修课程的，可经学院审核办理同等学分替代；
            （二）毕业班最后一学期仅缺公共选修学分的，经教务处批准可安排一次重修替代考核。
            """;

    @Test
    void legacyChunkJsonStillDeserializesWithStrictUnknownFieldChecking() throws Exception {
        var mapper = new ObjectMapper();
        var document = testDocument();
        var json = mapper.valueToTree(document);
        for (var chunk : json.path("chunks")) {
            ((ObjectNode) chunk).remove(List.of("retrievalText", "generationContent"));
        }
        assertThat(mapper.treeToValue(json, StructuredRuleDocument.class)).isEqualTo(document);
    }

    @Test
    void tableSummaryFeedsEmbeddingAndReuseKeyWhileMarkdownRemainsTheCitationAnchor() {
        var document = testDocument();
        var table = TableSummaryGenerator.parseMarkdownTable("""
                附表1 百分制成绩与绩点
                | 百分制成绩 | 课程绩点 | 课程代码 |
                | :--- | ---: | --- |
                | 85-89 | 3.50 | CS-101\\|必修 |
                """);
        var chunk = TableSummaryGenerator.buildTableChunk("table-1", document.chunks().size(), "成绩换算", null,
                "课程考核", 12, 13, "第12–13页", table);
        assertThat(chunk.parentChunkKey()).isNull();
        assertThat(chunk.content()).isEqualTo(chunk.effectiveGenerationContent()).contains("CS-101\\|必修");
        assertThat(chunk.contentChecksum()).isEqualTo(StructuredRuleChunker.sha256(chunk.content()));
        assertThat(chunk.retrievalText()).contains("百分制成绩=85-89", "课程绩点=3.50", "课程代码=CS-101|必修");
        assertThat(chunk.lexicalTokens().split("\\s+"))
                .contains("3.50", AcademicLexicalTokenizer.toIndexableTokens("CS-101"));
        assertThat(EmbeddingTextFormatter.format(document, chunk))
                .endsWith("\n" + chunk.retrievalText()).doesNotContain(chunk.content());
        var combined = new StructuredRuleChunker().withTableChunks(document, List.of(chunk));
        assertThat(combined.chunks()).startsWith(document.chunks().toArray(StructuredRuleChunk[]::new)).endsWith(chunk);

        String legacyKey = EmbeddingTextFormatter.contextReuseKey(TITLE, COHORTS, "课程考核", null);
        assertThat(EmbeddingTextFormatter.contextReuseKey(TITLE, COHORTS, "课程考核", null, chunk.content(), null))
                .isEqualTo(legacyKey);
        String tableKey = EmbeddingTextFormatter.contextReuseKey(
                TITLE, COHORTS, "课程考核", null, chunk.content(), chunk.retrievalText());
        assertThat(tableKey).isNotEqualTo(legacyKey).isNotEqualTo(EmbeddingTextFormatter.contextReuseKey(
                TITLE, COHORTS, "课程考核", null, chunk.content(), chunk.retrievalText() + "更新"));
        var indexed = new IndexableChunk(UUID.randomUUID(), chunk.content(), chunk.contentChecksum(), VERSION,
                new SourceEligibilitySnapshot(UUID.randomUUID(), "PUBLISHED", "STUDENT_VISIBLE", true, false,
                        "ACADEMIC_RULES", null, null),
                "STUDENT_VISIBLE", TITLE, COHORTS, "课程考核", null, chunk.retrievalText());
        assertThat(EmbeddingTextFormatter.format(indexed)).isEqualTo(EmbeddingTextFormatter.format(document, chunk));
        assertThat(EmbeddingTextFormatter.contextReuseKey(indexed)).isEqualTo(tableKey);
    }

    @Test
    void formatterCoversParentChildAndStandaloneChunksWithoutTouchingRawContent() {
        StructuredRuleDocument document = testDocument();

        List<StructuredRuleChunk> parents = document.chunks().stream()
                .filter(chunk -> chunk.chunkRole() == ChunkRole.PARENT)
                .toList();
        StructuredRuleChunk standalone = parents.stream()
                .filter(parent -> document.chunks().stream()
                        .noneMatch(child -> parent.chunkKey().equals(child.parentChunkKey())))
                .findFirst()
                .orElseThrow();
        StructuredRuleChunk parentWithChildren = parents.stream()
                .filter(parent -> document.chunks().stream()
                        .anyMatch(child -> parent.chunkKey().equals(child.parentChunkKey())))
                .findFirst()
                .orElseThrow();
        StructuredRuleChunk child = document.chunks().stream()
                .filter(chunk -> chunk.chunkRole() == ChunkRole.CHILD)
                .findFirst()
                .orElseThrow();

        // 1. 独立条款：头 + 原文，正文不因格式化而改写。
        String standaloneFormatted = EmbeddingTextFormatter.format(document, standalone);
        assertThat(standaloneFormatted).isEqualTo(expectedHeader(standalone) + "\n" + standalone.content());

        // 2. 有子切片的父条款：父正文本身没有路径前缀，格式化只补头。
        String parentFormatted = EmbeddingTextFormatter.format(document, parentWithChildren);
        assertThat(parentFormatted).isEqualTo(expectedHeader(parentWithChildren) + "\n" + parentWithChildren.content());

        // 3. 子切片：切分器写入的 "[路径] " 前缀在向量输入里去重，但 chunk.content() 保持原样。
        String prefix = "[" + child.hierarchyPath() + "] ";
        String rawChildContent = child.content();
        assertThat(rawChildContent).startsWith(prefix);
        String childBody = rawChildContent.substring(prefix.length());
        String childFormatted = EmbeddingTextFormatter.format(document, child);
        assertThat(childFormatted).isEqualTo(expectedHeader(child) + "\n" + childBody);
        assertThat(childFormatted).doesNotContain(prefix);
        assertThat(childFormatted.split(Pattern.quote(child.hierarchyPath()), -1))
                .as("层级路径只在头部出现一次")
                .hasSize(2);
        assertThat(child.content())
                .as("格式化只能产出新字符串，绝不能回写切片正文")
                .isEqualTo(rawChildContent);

        assertThat(EmbeddingTextFormatter.formatAll(document, document.chunks()))
                .containsExactlyElementsOf(document.chunks().stream()
                        .map(chunk -> EmbeddingTextFormatter.format(document, chunk))
                        .toList());
    }

    @Test
    void indexableChunkFormatterBuildsHeaderFromMetadataAndKeepsLegacyChunksRaw() {
        UUID chunkId = UUID.randomUUID();
        SourceEligibilitySnapshot source = new SourceEligibilitySnapshot(
                UUID.randomUUID(), "PUBLISHED", "STUDENT_VISIBLE", true, false,
                "ACADEMIC_RULES", null, null);

        IndexableChunk full = new IndexableChunk(chunkId, "第一段正文。", "c".repeat(64), "2026版", source,
                "STUDENT_VISIBLE", "学生手册", List.of("2025", "2026"),
                "第一章 总则 > 第二条", "第二节 适用范围");
        assertThat(EmbeddingTextFormatter.format(full))
                .isEqualTo("[学生手册 | 2026版 / 2025,2026 | 第一章 总则 > 第二条]\n第一段正文。");

        IndexableChunk withoutHierarchy = new IndexableChunk(chunkId, "第二段正文。", "d".repeat(64), "2026版",
                source, "STUDENT_VISIBLE", "学生手册", List.of("2026"), null, "第二节 适用范围");
        assertThat(EmbeddingTextFormatter.format(withoutHierarchy))
                .as("缺少完整路径时回退到节标题")
                .isEqualTo("[学生手册 | 2026版 / 2026 | 第二节 适用范围]\n第二段正文。");

        IndexableChunk withoutCohorts = new IndexableChunk(chunkId, "第三段正文。", "e".repeat(64), "2026版",
                source, "STUDENT_VISIBLE", "学生手册", null, "第一章 总则 > 第三条", "第三节 附则");
        assertThat(EmbeddingTextFormatter.format(withoutCohorts))
                .as("缺少适用年级时不能留下空的 '/ ' 片段")
                .isEqualTo("[学生手册 | 2026版 | 第一章 总则 > 第三条]\n第三段正文。");

        IndexableChunk legacyFiveArg = new IndexableChunk(chunkId, "旧调用正文。", "f".repeat(64), "v1", source);
        IndexableChunk legacySixArg = new IndexableChunk(chunkId, "旧调用正文。", "f".repeat(64), "v1", source,
                "INTERNAL_ONLY");
        assertThat(EmbeddingTextFormatter.format(legacyFiveArg)).isEqualTo("旧调用正文。");
        assertThat(EmbeddingTextFormatter.format(legacySixArg)).isEqualTo("旧调用正文。");
    }

    @Test
    void retrievalIndexingServiceEmbedsFormattedHeaderButKeepsContentChecksum() {
        SourceEligibilitySnapshot source = new SourceEligibilitySnapshot(
                UUID.randomUUID(), "PUBLISHED", "STUDENT_VISIBLE", true, false,
                "ACADEMIC_RULES", null, null);
        IndexableChunk chunk = new IndexableChunk(UUID.randomUUID(), "原始正文不得被向量头污染。", "a1".repeat(32),
                "2026版", source, "STUDENT_VISIBLE", "学生手册", List.of("2026"),
                "第一章 总则 > 第二条", "第二节 适用范围");

        RecordingRepository repository = new RecordingRepository(chunk);
        List<String> embeddedTexts = new ArrayList<>();
        EmbeddingClient embeddingClient = new EmbeddingClient() {
            @Override
            public float[] embed(String text) {
                embeddedTexts.add(text);
                return new float[] {1.0f, 0.0f, 0.0f};
            }

            @Override
            public int dimensions() {
                return 3;
            }
        };

        IndexRunResult result = new RetrievalIndexingService(
                repository, embeddingClient, new RetrievalEligibilityFilter(Clock.systemUTC()))
                .indexProfile("formatter-profile", "v1", "ACADEMIC_RULES");

        assertThat(result.indexedEntries()).isEqualTo(1);
        assertThat(embeddedTexts).containsExactly(EmbeddingTextFormatter.format(chunk));
        assertThat(embeddedTexts.getFirst()).startsWith("[学生手册 | 2026版 / 2026 | 第一章 总则 > 第二条]\n");
        assertThat(repository.appended).singleElement().satisfies(appended -> {
            assertThat(appended.content()).isEqualTo(chunk.content());
            assertThat(appended.contentChecksum()).isEqualTo("a1".repeat(32));
        });
    }

    @Test
    void indexableChunkMakesDefensiveImmutableCopyOfApplicableCohorts() {
        SourceEligibilitySnapshot source = new SourceEligibilitySnapshot(
                UUID.randomUUID(), "PUBLISHED", "STUDENT_VISIBLE", true, false,
                "ACADEMIC_RULES", null, null);
        List<String> mutableCohorts = new ArrayList<>(Arrays.asList("2025", null));

        IndexableChunk chunk = new IndexableChunk(UUID.randomUUID(), "正文", "c1".repeat(32), "2026版",
                source, "STUDENT_VISIBLE", "学生手册", mutableCohorts, "第一章", "第一节");
        mutableCohorts.add("2026");
        mutableCohorts.set(0, "2024");

        assertThat(chunk.applicableCohorts()).containsExactly("2025");
        assertThatThrownBy(() -> chunk.applicableCohorts().add("2026"))
                .isInstanceOf(UnsupportedOperationException.class);
    }

    @Test
    void retrievalIndexingServiceDoesNotReuseVectorsAcrossDistinctContextsButReusesSameContextVersionBump() {
        SourceEligibilitySnapshot source = new SourceEligibilitySnapshot(
                UUID.randomUUID(), "PUBLISHED", "STUDENT_VISIBLE", true, false,
                "ACADEMIC_RULES", null, null);
        String body = "第1条 相同正文内容。";
        String checksum = "d1".repeat(32);

        IndexableChunk baseV1 = new IndexableChunk(UUID.randomUUID(), body, checksum, "v1",
                source, "STUDENT_VISIBLE", "手册A", List.of("2025"), "第一章 > 第一条", "第1节");
        IndexableChunk differentTitle = new IndexableChunk(UUID.randomUUID(), body, checksum, "v1",
                source, "STUDENT_VISIBLE", "手册B", List.of("2025"), "第一章 > 第一条", "第1节");
        IndexableChunk differentCohort = new IndexableChunk(UUID.randomUUID(), body, checksum, "v1",
                source, "STUDENT_VISIBLE", "手册A", List.of("2026"), "第一章 > 第一条", "第1节");
        IndexableChunk differentSection = new IndexableChunk(UUID.randomUUID(), body, checksum, "v1",
                source, "STUDENT_VISIBLE", "手册A", List.of("2025"), "第一章 > 第二条", "第2节");
        IndexableChunk baseV2 = new IndexableChunk(UUID.randomUUID(), body, checksum, "v2",
                source, "STUDENT_VISIBLE", "手册A", List.of("2025"), "第一章 > 第一条", "第1节");

        RecordingRepository repository = new RecordingRepository(
                List.of(baseV1, differentTitle, differentCohort, differentSection, baseV2));
        List<String> embeddedTexts = new ArrayList<>();
        EmbeddingClient embeddingClient = new EmbeddingClient() {
            @Override
            public float[] embed(String text) {
                embeddedTexts.add(text);
                return new float[] {1.0f, 0.0f, 0.0f};
            }

            @Override
            public int dimensions() {
                return 3;
            }
        };

        IndexRunResult result = new RetrievalIndexingService(
                repository, embeddingClient, new RetrievalEligibilityFilter(Clock.systemUTC()))
                .indexProfile("context-reuse-profile", "v1", "ACADEMIC_RULES");

        assertThat(result.indexedEntries()).isEqualTo(5);
        // 4 种不同上下文（原版、不同标题、不同年级、不同章节）必须各自调用模型；同上下文 v2 复用 baseV1。
        assertThat(embeddedTexts).containsExactly(
                EmbeddingTextFormatter.format(baseV1),
                EmbeddingTextFormatter.format(differentTitle),
                EmbeddingTextFormatter.format(differentCohort),
                EmbeddingTextFormatter.format(differentSection));
    }

    @Test
    void chunkerNeverWritesEmbeddingHeaderIntoContentAndSpansStayOnRawUtf16Offsets() throws Exception {
        StructuredRuleDocument document = testDocument();

        List<StructuredRuleChunk> parents = document.chunks().stream()
                .filter(chunk -> chunk.chunkRole() == ChunkRole.PARENT)
                .toList();
        assertThat(parents).hasSize(2);
        assertThat(document.chunks()).anyMatch(chunk -> chunk.chunkRole() == ChunkRole.CHILD);

        for (StructuredRuleChunk chunk : document.chunks()) {
            assertThat(chunk.content())
                    .as("切片正文永远不能包含向量头：%s", chunk.chunkKey())
                    .doesNotContain("[" + document.title() + " |");

            assertSpanInvariant(chunk.chunkKey(), chunk.content());
        }

        StructuredRuleChunk standalone = parents.getFirst();
        int decimalOffset = standalone.content().indexOf("3.5");
        assertThat(decimalOffset).isGreaterThanOrEqualTo(0);
        assertThat(standalone.content().substring(decimalOffset, decimalOffset + "3.5".length()))
                .isEqualTo("3.5");

        List<SpanView> spans = spansOf(standalone.chunkKey(), standalone.content());
        assertThat(spans.stream()
                .filter(span -> span.start() <= decimalOffset && decimalOffset + 3 <= span.end())
                .findFirst())
                .as("数字必须被某个原文区间完整覆盖，偏移不因向量头而漂移")
                .isPresent()
                .get()
                .satisfies(span -> assertThat(span.actualSpanText()).contains("3.5"));

        // 增补字符 "𠮷" 占 2 个 UTF-16 code unit（codePoint=1）；核对 span 偏移严格按 UTF-16 计数而非码点数。
        String supplementaryText = """
                第一章 总则
                第1条 𠮷同学申请学分认定。平均学分绩点达到3.5方可免修！
                """;
        StructuredRuleDocument supplementaryDoc = new StructuredRuleChunker(180).chunkText(supplementaryText, new Metadata(
                "supplementary_span_family", VERSION, TITLE, "学生手册", "ACADEMIC_RULES",
                COHORTS, EffectiveStatus.ACTIVE, "supplementary.txt", "b".repeat(64),
                "structured-parent-child-v1"));
        StructuredRuleChunk clauseOne = supplementaryDoc.chunks().getFirst();
        String rawClause = clauseOne.content();
        int expectedCut = rawClause.indexOf("。") + 1;
        assertThat(rawClause.codePoints().count()).isLessThan(rawClause.length());
        List<SpanView> supplementarySpans = spansOf(clauseOne.chunkKey(), rawClause);
        assertThat(supplementarySpans).hasSize(2);
        assertThat(supplementarySpans.get(0).start()).isZero();
        assertThat(supplementarySpans.get(0).end()).isEqualTo(expectedCut);
        assertThat(supplementarySpans.get(0).actualSpanText()).isEqualTo("第1条 𠮷同学申请学分认定。");
        assertThat(supplementarySpans.get(1).start()).isEqualTo(expectedCut);
        assertThat(supplementarySpans.get(1).end()).isEqualTo(rawClause.length());
        assertThat(supplementarySpans.get(1).actualSpanText()).isEqualTo("平均学分绩点达到3.5方可免修！");
    }

    private static StructuredRuleDocument testDocument() {
        return new StructuredRuleChunker(180).chunkText(REGULATION, new Metadata(
                "formatter_span_test_family",
                VERSION,
                TITLE,
                "学生手册",
                "ACADEMIC_RULES",
                COHORTS,
                EffectiveStatus.ACTIVE,
                "formatter-span.txt",
                SHA,
                "structured-parent-child-v1"));
    }

    private static String expectedHeader(StructuredRuleChunk chunk) {
        String edition = VERSION + " / " + String.join(",", COHORTS);
        return "[" + TITLE + " | " + edition + " | " + chunk.hierarchyPath() + "]";
    }

    /** 反射访问包内 {@code PassageSpanIndexer}，避免为了测试把它提升为公共 API。 */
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

    /** 最小内存仓储：本用例只关心"传给模型的文本"和"写入条目的校验和"，不模拟数据库语义。 */
    private static final class RecordingRepository implements RetrievalIndexRepository {

        private final List<IndexableChunk> chunks;
        private final List<IndexableChunk> appended = new ArrayList<>();

        private RecordingRepository(IndexableChunk chunk) {
            this.chunks = List.of(chunk);
        }

        private RecordingRepository(List<IndexableChunk> chunks) {
            this.chunks = chunks;
        }

        @Override
        public void registerProfile(EmbeddingProfile profile) {
        }

        @Override
        public Optional<EmbeddingProfile> findProfile(String profileId) {
            return Optional.of(new EmbeddingProfile(profileId, "stub", "stub-model", 3, ProfileStatus.BUILDING));
        }

        @Override
        public UUID startRun(String profileId, String chunkingVersion) {
            return UUID.randomUUID();
        }

        @Override
        public boolean appendEntry(UUID runId, String profileId, IndexableChunk chunk,
                                   String chunkingVersion, float[] embedding) {
            appended.add(chunk);
            return true;
        }

        @Override
        public void completeRun(UUID runId, int indexedEntries) {
        }

        @Override
        public void failRun(UUID runId) {
        }

        @Override
        public List<IndexableChunk> listChunksWithSourceState() {
            return chunks;
        }
    }
}
