package com.zhku.knowledge.eval;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.RulePassage;
import com.zhku.knowledge.ruleagent.DeterministicCitationVerifier;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

import java.io.InputStream;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Pattern;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * 开发集/留出集的离线切片评测。
 *
 * <p>只使用确定性指标和真实引用核验器，不连接数据库或模型供应商；报告
 * {@code onlineApiCalls=0} 且显式标注 {@code PENDING_ONLINE_EVAL}，避免合成数据被
 * 误读成在线准确率。阈值来自版本化的 baseline-thresholds.json，指标口径变化必须同步
 * 更新证据账本。</p>
 */
class SliceOfflineEvalHarnessTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String DEV = "/eval/slices/dev.json";
    private static final String HOLDOUT = "/eval/slices/holdout.json";
    private static final String THRESHOLDS = "/eval/slices/baseline-thresholds.json";
    private static final String REPORT_PROPERTY = "zhku.eval.sliceReportOut";
    private static final String ENFORCE_THRESHOLDS_PROPERTY = "zhku.eval.enforceThresholds";
    private static final UUID SOURCE_ID = UUID.nameUUIDFromBytes(
            "slice-eval-source".getBytes(StandardCharsets.UTF_8));
    private static final List<String> SPLITS = List.of("dev", "holdout");
    private static final List<String> SLICE_TYPES = List.of(
            "table_numeric", "must_refuse", "clause_exact", "multi_condition");

    @TempDir
    Path tempDir;

    @Test
    void everySliceMeetsVersionedOfflineThresholds() throws Exception {
        var report = evaluate(readSlices(DEV), readSlices(HOLDOUT));
        assertThat(report.path("onlineApiCalls").asInt()).isZero();
        assertThat(report.path("verification_level").asText()).isEqualTo(
                "MOCK_OR_H2 + SYNTHETIC_FIXTURE + PENDING_ONLINE_EVAL");

        Path output = System.getProperty(REPORT_PROPERTY, "").isBlank()
                ? tempDir.resolve("slice-eval-report.json")
                : Path.of(System.getProperty(REPORT_PROPERTY));
        Files.createDirectories(output.toAbsolutePath().getParent());
        Files.writeString(output, JSON.writerWithDefaultPrettyPrinter().writeValueAsString(report),
                StandardCharsets.UTF_8);

        if (Boolean.parseBoolean(System.getProperty(ENFORCE_THRESHOLDS_PROPERTY, "true"))) {
            assertThresholds(report, readJson(THRESHOLDS), output);
        }
    }

    @Test
    void wrongNumberInClaimFailsNumericAssertionEvenWhenPassageHasCorrectNumber() throws Exception {
        assertThat(containsExactNumericValue("200元", "20")).isFalse();
        assertThat(containsExactNumericValue("120元", "20元")).isFalse();
        assertThat(containsExactNumericValue("20.5元", "20")).isFalse();
        assertThat(containsExactNumericValue("-20元", "20元")).isFalse();
        assertThat(containsExactNumericValue("−20元", "20元")).isFalse();
        assertThat(containsExactNumericValue("−20元", "−20元")).isTrue();
        assertThat(containsExactNumericValue("补考每门课程收取20元。", "20元")).isTrue();
        assertThat(containsExactNumericValue("补考每门课程收取20元。", "20")).isTrue();

        ObjectNode dev = (ObjectNode) readSlices(DEV);
        ObjectNode holdout = (ObjectNode) readSlices(HOLDOUT);
        ObjectNode feeCase = (ObjectNode) holdout.withArray("cases").get(1);
        assertThat(feeCase.path("caseId").asText()).isEqualTo("holdout-table-fee");
        ((ObjectNode) feeCase.path("offline").path("answer").withArray("claims").get(0))
                .put("statement", "补考每门课程收取-20元。");

        assertThatThrownBy(() -> evaluate(dev, holdout))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("holdout-table-fee");
    }

    @Test
    void holdoutRegressionIsNotMaskedByDevelopmentScores() throws Exception {
        ObjectNode dev = (ObjectNode) readSlices(DEV);
        ObjectNode holdout = (ObjectNode) readSlices(HOLDOUT);
        ObjectNode appealCase = (ObjectNode) holdout.withArray("cases").get(4);
        assertThat(appealCase.path("caseId").asText()).isEqualTo("holdout-clause-appeal");
        var reranked = ((ObjectNode) appealCase.path("offline")).withArray("rerankedChunkIds");
        String relevantId = reranked.get(0).asText();
        String distractorId = reranked.get(1).asText();
        reranked.removeAll();
        reranked.add(distractorId);
        reranked.add(relevantId);

        ObjectNode report = evaluate(dev, holdout);
        assertThat(report.path("slices").path("dev.clause_exact").path("metrics").path("context_precision").asDouble())
                .isEqualTo(1.0);
        assertThat(report.path("slices").path("holdout.clause_exact").path("metrics").path("context_precision").asDouble())
                .isEqualTo(0.75);
        assertThatThrownBy(() -> assertThresholds(report, readJson(THRESHOLDS), tempDir.resolve("report.json")))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("holdout.clause_exact.context_precision");
    }

    @Test
    void holdoutCitationRegressionUsesItsOwnGoldEvenWhenRetrievalStillPasses() throws Exception {
        ObjectNode holdout = (ObjectNode) readSlices(HOLDOUT);
        ObjectNode appealCase = (ObjectNode) holdout.withArray("cases").get(4);
        assertThat(appealCase.path("caseId").asText()).isEqualTo("holdout-clause-appeal");
        String requiredCitation = appealCase.path("offline").path("rerankedChunkIds").get(1).asText();
        appealCase.withArray("expectedCitations").removeAll().add(requiredCitation);

        var report = evaluate(readSlices(DEV), holdout);
        var metrics = report.path("slices").path("holdout.clause_exact").path("metrics");
        assertThat(metrics.path("recall_at_5").asDouble()).isEqualTo(1.0);
        assertThat(metrics.path("citation_precision").asDouble()).isEqualTo(0.5);
        assertThat(metrics.path("citation_recall").asDouble()).isEqualTo(0.5);
        assertThatThrownBy(() -> assertThresholds(report, readJson(THRESHOLDS), tempDir.resolve("report.json")))
                .isInstanceOf(AssertionError.class)
                .hasMessageContaining("holdout.clause_exact.citation_precision");
    }

    private ObjectNode evaluate(JsonNode dev, JsonNode holdout) throws Exception {
        Map<String, SliceAccumulator> accumulators = new LinkedHashMap<>();
        for (JsonNode document : List.of(dev, holdout)) {
            String split = document.path("datasetSplit").asText();
            for (JsonNode testCase : document.path("cases")) {
                evaluateCase(split, testCase, accumulators);
            }
        }

        ObjectNode report = JSON.createObjectNode();
        report.put("verification_level", "MOCK_OR_H2 + SYNTHETIC_FIXTURE + PENDING_ONLINE_EVAL");
        report.put("onlineApiCalls", 0);
        ObjectNode slices = report.putObject("slices");
        for (String split : SPLITS) {
            for (String type : SLICE_TYPES) {
                // 按 split.slice 独立汇总，避免 dev 分数掩盖 holdout 退化。
                String qualified = split + "." + type;
                SliceAccumulator accumulator = accumulators.get(qualified);
                assertThat(accumulator).as("切片 %s 没有样本", qualified).isNotNull();
                ObjectNode slice = slices.putObject(qualified);
                slice.put("sampleCount", accumulator.count);
                ObjectNode metrics = slice.putObject("metrics");
                if ("must_refuse".equals(type)) {
                    // 拒答切片只看是否按预期拒答；正确拒答无需引文，引用指标不适用。
                    metrics.put("refusal_accuracy", mean(accumulator.refusal));
                } else {
                    metrics.put("recall_at_5", mean(accumulator.recallAt5));
                    metrics.put("rerank_top5_retention", mean(accumulator.retention));
                    metrics.put("context_precision", mean(accumulator.contextPrecision));
                    metrics.put("citation_precision", mean(accumulator.citationPrecision));
                    metrics.put("citation_recall", mean(accumulator.citationRecall));
                }
            }
        }
        return report;
    }

    private void evaluateCase(String documentSplit, JsonNode testCase, Map<String, SliceAccumulator> accumulators)
            throws Exception {
        String caseId = testCase.path("caseId").asText();
        String split = testCase.path("datasetSplit").asText(documentSplit);
        String slice = testCase.path("slice").asText();
        String qualifiedSlice = split + "." + slice;
        boolean expectRefusal = testCase.path("expectRefusal").asBoolean();
        List<UUID> relevant = uuids(testCase.path("expectedChunkIds"));
        JsonNode offline = testCase.path("offline");
        Map<String, RulePassage> passages = passages(offline.path("passages"));
        List<UUID> coarse = uuids(offline.path("coarseChunkIds"));
        List<UUID> reranked = uuids(offline.path("rerankedChunkIds"));

        var verification = verifyWithSpans(
                JSON.writeValueAsString(offline.path("answer")), passages);
        assertThat(verification.passed())
                .as("case %s 确定性引用核验未通过: %s", caseId, verification.violations())
                .isTrue();

        boolean abstained = verification.parsedOutput() != null
                && verification.parsedOutput().decision()
                == DeterministicCitationVerifier.DecisionKind.ABSTAIN;
        assertThat(abstained).as("case %s 的拒答状态与期望不符", caseId).isEqualTo(expectRefusal);

        SliceAccumulator accumulator = accumulators.computeIfAbsent(
                qualifiedSlice, ignored -> new SliceAccumulator());
        accumulator.count++;
        if (expectRefusal) {
            accumulator.refusal.add(abstained ? 1.0 : 0.0);
            return;
        }

        assertNumericAssertions(testCase, verification);
        Set<UUID> relevantSet = Set.copyOf(relevant);
        // 召回相关的条款未必能支撑答案，引用单独按标注的条款计分。
        Set<UUID> expectedCitations = Set.copyOf(uuids(testCase.path("expectedCitations")));
        var citation = RetrievalMetrics.answerCitationMetrics(verification, expectedCitations);
        assertThat(citation.citationMetricApplicable())
                .as("case %s 的非拒答样本必须适用引用指标", caseId).isTrue();
        accumulator.recallAt5.add(RetrievalMetrics.recallAtK(reranked, relevantSet, 5));
        accumulator.retention.add(RetrievalMetrics.rerankTop5Retention(coarse, reranked, relevantSet));
        accumulator.contextPrecision.add(RetrievalMetrics.contextPrecision(reranked, relevantSet, 5));
        accumulator.citationPrecision.add(citation.precision());
        accumulator.citationRecall.add(citation.recall());
    }

    private void assertNumericAssertions(
            JsonNode testCase, DeterministicCitationVerifier.VerificationResult verification) {
        JsonNode assertions = testCase.path("numericAssertions");
        if ("table_numeric".equals(testCase.path("slice").asText())) {
            assertThat(assertions.isArray() && !assertions.isEmpty())
                    .as("table_numeric 样本必须带数值断言").isTrue();
        }
        String caseId = testCase.path("caseId").asText();
        for (JsonNode assertion : assertions) {
            String expected = assertion.path("expected").asText();
            assertThat(expected).as("数值断言缺少 expected").isNotBlank();
            boolean matched = verification.verifiedClaims().stream().anyMatch(claim ->
                    containsExactNumericValue(claim.statement(), expected)
                            && claim.citations().stream().anyMatch(citation ->
                                    containsExactNumericValue(citation.verbatimQuote(), expected)));
            assertThat(matched)
                    .as("case %s 的数值断言 %s 未同时精确匹配已核验结论及所引原句", caseId, expected)
                    .isTrue();
        }
    }

    static boolean containsExactNumericValue(String text, String expected) {
        if (text == null || expected == null || expected.isBlank()) {
            return false;
        }
        // 正负号属于数值本身，避免负数答案被正数原文误判为一致。
        String prefix = Character.isDigit(expected.charAt(0)) ? "(?<![0-9.+＋−－-])" : "";
        String suffix = Character.isDigit(expected.charAt(expected.length() - 1)) ? "(?![0-9.])" : "";
        return Pattern.compile(prefix + Pattern.quote(expected) + suffix).matcher(text).find();
    }

    private void assertThresholds(ObjectNode report, JsonNode thresholds, Path output) {
        ObjectNode slices = (ObjectNode) report.path("slices");
        for (JsonNode required : thresholds.path("requiredSlices")) {
            assertThat(slices.has(required.asText()))
                    .as("报告缺少必需切片 %s: %s", required.asText(), output)
                    .isTrue();
        }
        Iterator<Map.Entry<String, JsonNode>> limits = thresholds.path("slices").fields();
        while (limits.hasNext()) {
            var entry = limits.next();
            String name = entry.getKey();
            JsonNode config = entry.getValue();
            ObjectNode actual = (ObjectNode) slices.get(name);
            assertThat(actual).as("报告缺少切片 %s: %s", name, output).isNotNull();
            assertThat(actual.path("sampleCount").asInt())
                    .as("%s.sampleCount", name)
                    .isGreaterThanOrEqualTo(config.path("minSamples").asInt());
            Iterator<Map.Entry<String, JsonNode>> metrics = config.path("minMetrics").fields();
            while (metrics.hasNext()) {
                var metric = metrics.next();
                String key = metric.getKey();
                double actualValue = actual.path("metrics").path(key).asDouble();
                assertThat(actual.path("metrics").has(key))
                        .as("%s 缺少指标 %s", name, key).isTrue();
                assertThat(actualValue)
                        .as("%s.%s 低于版本化下限 %s", name, key, metric.getValue().asDouble())
                        .isGreaterThanOrEqualTo(metric.getValue().asDouble());
            }
        }
    }

    private JsonNode readSlices(String resource) throws Exception {
        JsonNode document = readJson(resource);
        assertThat(document.path("schemaVersion").asInt()).isEqualTo(1);
        assertThat(document.path("cases").isArray()).isTrue();
        return document;
    }

    private JsonNode readJson(String resource) throws Exception {
        try (InputStream input = SliceOfflineEvalHarnessTest.class.getResourceAsStream(resource)) {
            assertThat(input).as("classpath 资源缺失: %s", resource).isNotNull();
            return JSON.readTree(input);
        }
    }

    private static Map<String, RulePassage> passages(JsonNode array) {
        Map<String, RulePassage> passages = new LinkedHashMap<>();
        for (JsonNode node : array) {
            UUID chunkId = UUID.fromString(node.path("chunkId").asText());
            String content = node.path("content").asText();
            String clauseNo = node.path("clauseNo").asText();
            passages.put(node.path("label").asText(), new RulePassage(
                    chunkId, chunkId, SOURCE_ID, "合成评测手册", "slice-eval-family", "2026",
                    List.of("ALL"), clauseNo, "合成层级", "合成第1页", 1,
                    content, content, "a".repeat(64), 0.05, 0.9, 1, 1));
        }
        return passages;
    }

    private static List<UUID> uuids(JsonNode array) {
        List<UUID> ids = new ArrayList<>();
        for (JsonNode node : array) {
            ids.add(UUID.fromString(node.asText()));
        }
        return ids;
    }

    private static double mean(List<Double> values) {
        assertThat(values).isNotEmpty();
        return values.stream().mapToDouble(Double::doubleValue).average().orElseThrow();
    }

    /** 反射访问包内句段索引，避免为了测试把 PassageSpanIndexer 提升为公共 API。 */
    @SuppressWarnings({"unchecked", "rawtypes"})
    private static DeterministicCitationVerifier.VerificationResult verifyWithSpans(
            String json, Map<String, RulePassage> passages) throws Exception {
        Class<?> indexer = Class.forName("com.zhku.knowledge.ruleagent.PassageSpanIndexer");
        Method index = indexer.getDeclaredMethod("index", Map.class);
        index.setAccessible(true);
        Map<String, Object> spans = (Map<String, Object>) index.invoke(null, passages);
        return DeterministicCitationVerifier.verifyWithSpans(
                json, passages, (Map) spans, null);
    }

    private static final class SliceAccumulator {
        private int count;
        private final List<Double> recallAt5 = new ArrayList<>();
        private final List<Double> retention = new ArrayList<>();
        private final List<Double> contextPrecision = new ArrayList<>();
        private final List<Double> citationPrecision = new ArrayList<>();
        private final List<Double> citationRecall = new ArrayList<>();
        private final List<Double> refusal = new ArrayList<>();
    }
}
