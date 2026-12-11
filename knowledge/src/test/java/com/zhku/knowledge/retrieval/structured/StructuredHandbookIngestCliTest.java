package com.zhku.knowledge.retrieval.structured;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhku.knowledge.retrieval.EmbeddingClient;
import com.zhku.knowledge.retrieval.structured.StructuredRuleChunker.Metadata;
import com.zhku.knowledge.retrieval.structured.StructuredRuleDocument.EffectiveStatus;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.apache.pdfbox.pdmodel.PDDocument;
import org.apache.pdfbox.pdmodel.PDPage;
import org.apache.pdfbox.pdmodel.PDPageContentStream;
import org.apache.pdfbox.pdmodel.font.PDType1Font;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import static org.assertj.core.api.Assertions.*;

class StructuredHandbookIngestCliTest {

    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();

    @Test
    void diskEmbeddingCachePersistsAndReusesVectorsAcrossInstances(@TempDir Path tmp) throws Exception {
        AtomicInteger delegateBatches = new AtomicInteger();
        AtomicInteger delegateTexts = new AtomicInteger();
        EmbeddingClient stub = new EmbeddingClient() {
            @Override
            public int dimensions() {
                return 4;
            }

            @Override
            public float[] embed(String text) {
                return embedAll(List.of(text)).getFirst();
            }

            @Override
            public List<float[]> embedAll(List<String> texts) {
                delegateBatches.incrementAndGet();
                delegateTexts.addAndGet(texts.size());
                return texts.stream().map(t -> new float[]{t.length(), 1.0f, 0.5f, 0.25f}).toList();
            }
        };

        var first = new DiskEmbeddingCacheClient(stub, "qwen3.7-text-embedding-flash", tmp, 2, 0L);
        List<float[]> firstResult = first.embedAll(List.of("第一条 选修课规则", "第二条 补考规则", "第一条 选修课规则", "第三条 毕业学分"));
        assertThat(firstResult).hasSize(4);
        assertThat(delegateBatches.get()).isEqualTo(2);
        assertThat(delegateTexts.get()).isEqualTo(3);
        assertThat(first.stats().cacheHits()).isZero();
        assertThat(first.stats().cacheMisses()).isEqualTo(4);
        assertThat(first.cacheFile()).isRegularFile();

        // 新实例挂载同一缓存目录应 100% 命中，不再触发外调。
        var second = new DiskEmbeddingCacheClient(stub, "qwen3.7-text-embedding-flash", tmp, 2, 0L);
        List<float[]> secondResult = second.embedAll(List.of("第一条 选修课规则", "第二条 补考规则", "第三条 毕业学分"));
        assertThat(secondResult).hasSize(3);
        assertThat(secondResult.get(0)).containsExactly(firstResult.get(0));
        assertThat(delegateBatches.get()).isEqualTo(2);
        assertThat(second.stats().cacheHits()).isEqualTo(3);
        assertThat(second.stats().cacheMisses()).isZero();
        assertThat(second.stats().apiBatches()).isZero();
    }

    @Test
    void diskEmbeddingCacheFailsFastOnCorruptedJsonFile(@TempDir Path tmp) throws Exception {
        Path badCache = tmp.resolve("embeddings-test-model-4.json");
        Files.writeString(badCache, "{not-valid-json", StandardCharsets.UTF_8);
        EmbeddingClient stub = new EmbeddingClient() {
            @Override public int dimensions() { return 4; }
            @Override public float[] embed(String text) { return new float[4]; }
        };
        assertThatThrownBy(() -> new DiskEmbeddingCacheClient(stub, "test-model", tmp, 4, 0L))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("JSON");
    }

    @Test
    void validateDbUrlAllowsDockerServiceNameAndRefusesSharedDemoPortAndCredentials() {
        assertThat(StructuredHandbookIngestCli.validateDbUrl("jdbc:postgresql://postgres:5432/zhkuagent_rulecheck_e2e"))
                .isEqualTo("jdbc:postgresql://postgres:5432/zhkuagent_rulecheck_e2e");
        assertThat(StructuredHandbookIngestCli.validateDbUrl("jdbc:postgresql://127.0.0.1:55441/zhkuagent_rulecheck_e2e"))
                .isEqualTo("jdbc:postgresql://127.0.0.1:55441/zhkuagent_rulecheck_e2e");

        for (String bad : List.of(
                "jdbc:postgresql://127.0.0.1:54329/zhkuagent",
                "jdbc:postgresql://localhost:54329/zhkuagent_rulecheck_e2e",
                "jdbc:postgresql://user:secret@postgres:5432/zhkuagent_rulecheck_e2e",
                "jdbc:postgresql://postgres:5432/zhkuagent_rulecheck_e2e?password=secret",
                "jdbc:mysql://postgres:3306/zhkuagent",
                "jdbc:postgresql://postgres:5432/Invalid-DB")) {
            assertThatThrownBy(() -> StructuredHandbookIngestCli.validateDbUrl(bad))
                    .isInstanceOf(IllegalArgumentException.class);
        }
    }

    @Test
    void parseOptionsAppliesDefaultsEnvFallbacksAndRejectsSecretFlags(@TempDir Path tmp) {
        Path jsonPath = tmp.resolve("handbook.json");
        Map<String, String> env = Map.of(
                "ZHKU_RULE_AGENT_ONLINE_PROFILE_ID", "custom-profile-1024",
                "ZHKU_INGEST_VECTOR_CACHE_DIR", tmp.resolve("cache").toString());
        var opts = StructuredHandbookIngestCli.parseOptions(
                new String[]{"--input", jsonPath.toString(), "--force", "--skip-flyway"}, env::get);
        assertThat(opts.input()).isEqualTo(jsonPath.toAbsolutePath().normalize());
        assertThat(opts.profileId()).isEqualTo("custom-profile-1024");
        assertThat(opts.vectorCacheDir()).isEqualTo(tmp.resolve("cache").toAbsolutePath().normalize());
        assertThat(opts.force()).isTrue();
        assertThat(opts.skipFlyway()).isTrue();

        var defaultOpts = StructuredHandbookIngestCli.parseOptions(
                new String[]{"--input", jsonPath.toString()}, key -> null);
        assertThat(defaultOpts.profileId()).isEqualTo(StructuredHandbookIngestCli.DEFAULT_PROFILE_ID);
        assertThat(defaultOpts.skipFlyway()).isFalse();
        assertThat(defaultOpts.force()).isFalse();

        assertThatThrownBy(() -> StructuredHandbookIngestCli.parseOptions(
                new String[]{"--input", jsonPath.toString(), "--db-password", "leak"}, key -> null))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> StructuredHandbookIngestCli.parseOptions(
                new String[]{"--input", jsonPath.toString(), "--unknown", "x"}, key -> null))
                .isInstanceOf(IllegalArgumentException.class);
    }

    @Test
    void loadDocumentSupportsJsonWithShaVerificationAndPdfWithChunkExport(@TempDir Path tmp) throws Exception {
        StructuredRuleDocument sample = new StructuredRuleChunker(180).chunkText(
                "第一章 课程考核\n第一条 本科生公共选修课每学期修读不超过4学分。\n第二条 旷考课程成绩以零分计。",
                new Metadata(
                        "zhku_student_handbook_2025", "2025.9.2", "2025版学生手册",
                        "学生手册", "STUDENT_HANDBOOK_RULES", List.of("ALL"),
                        EffectiveStatus.ACTIVE, "handbook.txt", "a".repeat(64),
                        "structured-parent-child-v1"));
        Path jsonFile = tmp.resolve("handbook.json");
        JSON.writeValue(jsonFile.toFile(), sample);

        var okOpts = StructuredHandbookIngestCli.parseOptions(
                new String[]{"--input", jsonFile.toString(), "--expected-sha256", "a".repeat(64)}, key -> null);
        StructuredRuleDocument loaded = StructuredHandbookIngestCli.loadDocument(okOpts);
        assertThat(loaded.chunks()).hasSize(sample.chunks().size());
        assertThat(StructuredHandbookIngestCli.extractLeafChunks(loaded)).isNotEmpty();

        var badShaOpts = StructuredHandbookIngestCli.parseOptions(
                new String[]{"--input", jsonFile.toString(), "--expected-sha256", "b".repeat(64)}, key -> null);
        assertThatThrownBy(() -> StructuredHandbookIngestCli.loadDocument(badShaOpts))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("--expected-sha256");

        // 构造单页临时 PDF 验证 PDFBox 抽取与 chunk-json-out 落盘。
        Path pdfFile = tmp.resolve("mini-handbook.pdf");
        Path exportedJson = tmp.resolve("out/chunks.json");
        createSimplePdf(pdfFile, "Article 1 Students must attend exams on time.");
        var pdfOpts = StructuredHandbookIngestCli.parseOptions(
                new String[]{"--input", pdfFile.toString(), "--chunk-json-out", exportedJson.toString()}, key -> null);
        StructuredRuleDocument fromPdf = StructuredHandbookIngestCli.loadDocument(pdfOpts);
        assertThat(fromPdf.docFamilyId()).isEqualTo(StructuredHandbookIngestCli.DEFAULT_DOC_FAMILY);
        assertThat(fromPdf.chunks()).isNotEmpty();
        assertThat(exportedJson).isRegularFile();
    }

    private static void createSimplePdf(Path target, String text) throws IOException {
        try (PDDocument doc = new PDDocument()) {
            PDPage page = new PDPage();
            doc.addPage(page);
            try (PDPageContentStream stream = new PDPageContentStream(doc, page)) {
                stream.beginText();
                stream.setFont(PDType1Font.HELVETICA, 12);
                stream.newLineAtOffset(50, 700);
                stream.showText(text);
                stream.endText();
            }
            doc.save(target.toFile());
        }
    }
}
