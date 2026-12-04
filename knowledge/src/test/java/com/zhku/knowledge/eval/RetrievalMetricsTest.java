package com.zhku.knowledge.eval;

import com.zhku.knowledge.retrieval.RetrievedChunk;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.RulePassage;
import com.zhku.knowledge.ruleagent.DeterministicCitationVerifier;
import org.junit.jupiter.api.Test;

import java.lang.reflect.Method;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 评测指标的边界与口径测试。
 *
 * <p>口径必须先钉死再谈数字：Recall@K 的分母是"该问题的相关片段数"，
 * MRR 只看第一条相关命中的位置，引用准确率只看"实际引用的片段中有多少是相关的"。
 * 相关集为空时不计入（避免 0/0 被当成满分）。</p>
 */
class RetrievalMetricsTest {

    private static final UUID R1 = UUID.fromString("e1e11111-1111-4111-8111-111111111111");
    private static final UUID R2 = UUID.fromString("e2e22222-2222-4222-8222-222222222222");
    private static final UUID OTHER = UUID.fromString("e3e33333-3333-4333-8333-333333333333");

    @Test
    void shouldComputeRecallAtK() {
        List<UUID> ranked = List.of(R1, OTHER, R2);

        assertThat(RetrievalMetrics.recallAtK(ranked, Set.of(R1, R2), 3)).isEqualTo(1.0);
        assertThat(RetrievalMetrics.recallAtK(ranked, Set.of(R1, R2), 1)).isEqualTo(0.5);
        assertThat(RetrievalMetrics.recallAtK(ranked, Set.of(R1, R2), 2)).isEqualTo(0.5);
        assertThat(RetrievalMetrics.recallAtK(List.of(OTHER), Set.of(R1), 5)).isEqualTo(0.0);
    }

    @Test
    void shouldComputeReciprocalRankFromFirstRelevantHit() {
        assertThat(RetrievalMetrics.reciprocalRank(List.of(R1, R2), Set.of(R2))).isEqualTo(0.5);
        assertThat(RetrievalMetrics.reciprocalRank(List.of(R2, R1), Set.of(R2))).isEqualTo(1.0);
        assertThat(RetrievalMetrics.reciprocalRank(List.of(OTHER), Set.of(R1))).isZero();
        assertThat(RetrievalMetrics.reciprocalRank(List.of(), Set.of(R1))).isZero();
    }

    @Test
    void shouldComputeCitationAccuracyOverRetrievedChunks() {
        List<RetrievedChunk> retrieved = List.of(chunk(R1), chunk(R2), chunk(OTHER));

        // 引用了 3 条，其中 2 条相关 → 2/3，不做任何"宽松"处理。
        assertThat(RetrievalMetrics.citationAccuracy(retrieved, Set.of(R1, R2)))
                .isCloseTo(2.0 / 3.0, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(RetrievalMetrics.citationAccuracy(List.of(), Set.of(R1))).isZero();
    }

    @Test
    void shouldTreatEmptyRelevantSetAsZeroInsteadOfPerfectScore() {
        // 相关集为空属于评测集构造错误；返回 0 并要求评测集自检，而不是判满分。
        assertThat(RetrievalMetrics.recallAtK(List.of(R1), Set.of(), 3)).isZero();
        assertThat(RetrievalMetrics.reciprocalRank(List.of(R1), Set.of())).isZero();
    }

    @Test
    void separatesCoarseRetentionAndRankedContextPrecision() {
        var coarse = List.of(R1, R1, OTHER, R2);
        var reranked = List.of(R1, R1, OTHER, R2);
        var relevant = Set.of(R1, R2);
        assertThat(RetrievalMetrics.rerankTopKRetention(coarse, reranked, relevant, 3)).isEqualTo(0.5);
        assertThat(RetrievalMetrics.rerankTop5Retention(coarse, reranked, relevant)).isEqualTo(1.0);
        assertThat(RetrievalMetrics.contextPrecision(reranked, relevant)).isEqualTo(0.75);
        assertThat(RetrievalMetrics.contextPrecision(reranked, relevant, 3)).isEqualTo(1.0);
    }

    @Test
    void rerankRetentionDistinguishesPartialFullAndDegenerateInputs() {
        assertThat(RetrievalMetrics.rerankTopKRetention(
                List.of(R1, OTHER, R2), List.of(R1, OTHER, R2), Set.of(R1, R2), 5)).isEqualTo(1.0);
        assertThat(RetrievalMetrics.rerankTop5Retention(
                List.of(R1, R2), List.of(OTHER, R1), Set.of(R1, R2))).isEqualTo(0.5);
        // 粗排没命中相关片段时，重排保留率没有分母，必须记 0 而不是满分。
        assertThat(RetrievalMetrics.rerankTop5Retention(
                List.of(OTHER), List.of(R1), Set.of(R1))).isZero();
        assertThat(RetrievalMetrics.rerankTop5Retention(
                List.of(R1), List.of(R1), Set.of())).isZero();
        assertThat(RetrievalMetrics.rerankTopKRetention(
                List.of(R1), List.of(R1), Set.of(R1), 0)).isZero();
    }

    @Test
    void contextPrecisionPenalizesNoiseBeforeHitsButNotDuplicateHits() {
        assertThat(RetrievalMetrics.contextPrecision(
                List.of(R1, R2), Set.of(R1, R2))).isEqualTo(1.0);
        // 噪声排在第一，命中只能拿 1/2 的排序精度。
        assertThat(RetrievalMetrics.contextPrecision(
                List.of(OTHER, R1), Set.of(R1))).isEqualTo(0.5);
        // 重复命中的第二份不再加分：[R1,R1,R2] 为 (1/1 + 2/3)/2 = 5/6。
        assertThat(RetrievalMetrics.contextPrecision(
                List.of(R1, R1, R2), Set.of(R1, R2)))
                .isCloseTo(5.0 / 6.0, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(RetrievalMetrics.contextPrecision(
                List.of(R1, R1, R2), Set.of(R1, R2)))
                .isLessThan(RetrievalMetrics.contextPrecision(List.of(R1, R2), Set.of(R1, R2)));
        assertThat(RetrievalMetrics.contextPrecision(
                List.of(R1, R1), Set.of(R1))).isEqualTo(1.0);
    }

    @Test
    void answerCitationMetricsFromRealVerifierHandlesHitPartialFailureAndAbstain() throws Exception {
        RulePassage p1 = passage("第一条", "学生每学期最多可以修读三十学分。");
        RulePassage p2 = passage("第二条", "公共选修课选课调整须在开学后两周内办理。");
        Map<String, RulePassage> passages = Map.of("P1", p1, "P2", p2);
        UUID p1Id = p1.chunkId();

        var full = verifyWithSpans("""
                {"decision":"ANSWER","claims":[{
                  "statement":"学生每学期最多可以修读三十学分。","spanIds":["P1-S1"]
                }],"unaddressed_gaps":[]}
                """, passages);
        assertThat(full.passed()).isTrue();
        assertThat(RetrievalMetrics.answerCitationMetrics(full, Set.of(p1Id)))
                .isEqualTo(new RetrievalMetrics.AnswerCitationMetrics(
                        1.0, 1.0, 1.0, 1, 1, 1, true, false, true));

        var partial = verifyWithSpans("""
                {"decision":"ANSWER","claims":[
                  {"statement":"学生每学期最多可以修读三十学分。","spanIds":["P1-S1"]},
                  {"statement":"公共选修课选课调整须在开学后两周内办理。","spanIds":["P2-S1"]}
                ],"unaddressed_gaps":[]}
                """, passages);
        assertThat(partial.passed()).isTrue();
        var partialMetrics = RetrievalMetrics.answerCitationMetrics(partial, Set.of(p1Id));
        assertThat(partialMetrics.precision()).isEqualTo(0.5);
        assertThat(partialMetrics.recall()).isEqualTo(1.0);
        assertThat(partialMetrics.f1())
                .isCloseTo(2.0 / 3.0, org.assertj.core.data.Offset.offset(1e-9));
        assertThat(partialMetrics.citedChunkCount()).isEqualTo(2);
        assertThat(partialMetrics.relevantCitedChunkCount()).isEqualTo(1);

        var failed = verifyWithSpans("""
                {"decision":"ANSWER","claims":[{
                  "statement":"学生每学期最多可以修读三十学分。","spanIds":["P9-S1"]
                }],"unaddressed_gaps":[]}
                """, passages);
        assertThat(failed.passed()).isFalse();
        var failedMetrics = RetrievalMetrics.answerCitationMetrics(failed, Set.of(p1Id));
        assertThat(failedMetrics.verifiedPassed()).isFalse();
        assertThat(failedMetrics.citationMetricApplicable()).isTrue();
        assertThat(failedMetrics.precision()).isZero();
        assertThat(failedMetrics.recall()).isZero();

        var abstained = verifyWithSpans("""
                {"decision":"ABSTAIN","claims":[],"unaddressed_gaps":["资料不足"],
                 "abstain_reason":"资料不足"}
                """, passages);
        assertThat(abstained.passed()).isTrue();
        assertThat(RetrievalMetrics.answerCitationMetrics(abstained, Set.of()))
                .isEqualTo(new RetrievalMetrics.AnswerCitationMetrics(
                        0, 0, 0, 0, 0, 0, true, true, false));
    }

    @Test
    void countsUniqueVerifiedParentChunksInAnswerMetrics() {
        var relevant = citation(R1);
        var irrelevant = citation(OTHER);
        var claims = List.of(
                new DeterministicCitationVerifier.VerifiedClaim("第一项", List.of(relevant)),
                new DeterministicCitationVerifier.VerifiedClaim("第二项", List.of(relevant, irrelevant)));
        var result = new DeterministicCitationVerifier.VerificationResult(true, null, claims, List.of(), 0);
        var metrics = RetrievalMetrics.answerCitationMetrics(result, Set.of(R1, R2));
        assertThat(metrics).isEqualTo(new RetrievalMetrics.AnswerCitationMetrics(
                0.5, 0.5, 0.5, 2, 1, 2, true, false, true));
    }

    @Test
    void distinguishesValidNoCitationAbstentionFromAnUnverifiedResponse() {
        var abstention = new DeterministicCitationVerifier.ParsedModelOutput(
                DeterministicCitationVerifier.DecisionKind.ABSTAIN, List.of(), List.of(), "资料不足", null);
        var valid = new DeterministicCitationVerifier.VerificationResult(true, abstention, List.of(), List.of(), 0);
        var failed = new DeterministicCitationVerifier.VerificationResult(false, abstention, List.of(), List.of(), 0);
        assertThat(RetrievalMetrics.answerCitationMetrics(valid, Set.of()))
                .isEqualTo(new RetrievalMetrics.AnswerCitationMetrics(0, 0, 0, 0, 0, 0, true, true, false));
        assertThat(RetrievalMetrics.answerCitationMetrics(failed, Set.of()).citationMetricApplicable()).isTrue();
        assertThat(RetrievalMetrics.answerCitationMetrics(valid, Set.of(R1)).citationMetricApplicable()).isTrue();
    }

    private static RulePassage passage(String clauseNo, String content) {
        UUID chunkId = UUID.randomUUID();
        return new RulePassage(
                chunkId, chunkId, chunkId, "合成手册", "eval-family", "2025", List.of("ALL"),
                clauseNo, clauseNo, "合成第1页", 1, content, content, "a".repeat(64),
                0.05, 0.9, 1, 1);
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

    private static DeterministicCitationVerifier.VerifiedCitation citation(UUID parent) {
        var passage = mock(RulePassage.class);
        when(passage.chunkId()).thenReturn(parent);

        return new DeterministicCitationVerifier.VerifiedCitation("P1", passage, 0, 2, "合成");
    }

    private static RetrievedChunk chunk(UUID chunkId) {
        return new RetrievedChunk(
                chunkId, "内容", "学生手册 2026 版", "第 1 页", 1, "学生手册 2026 版", "a".repeat(64));
    }
}
