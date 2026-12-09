package com.zhku.knowledge.eval;

import com.zhku.knowledge.retrieval.RetrievedChunk;
import com.zhku.knowledge.ruleagent.DeterministicCitationVerifier;

import static com.zhku.knowledge.ruleagent.DeterministicCitationVerifier.DecisionKind.ABSTAIN;

import java.util.HashSet;
import java.util.List;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;

/**
 * 检索评测指标：Recall@K、MRR、引用准确率。
 *
 * <p>口径固定（改动即基线变更，须登记证据账本）：
 * <ul>
 *   <li>Recall@K = 前 K 名中命中的相关片段数 / 该问题全部相关片段数；</li>
 *   <li>MRR = 第一条相关命中的名次倒数（1/rank），无命中记 0；</li>
 *   <li>引用准确率 = 实际引用的片段中属于相关集的比例。</li>
 * </ul>
 * 相关集为空视为评测集构造错误，返回 0 而非满分——避免 0/0 被误读成"完美"。</p>
 */
public final class RetrievalMetrics {

    private RetrievalMetrics() {
    }

    public static double recallAtK(List<UUID> ranked, Set<UUID> relevant, int k) {
        Objects.requireNonNull(ranked, "排名列表不能为空");
        Objects.requireNonNull(relevant, "相关集不能为空");
        if (relevant.isEmpty() || k <= 0) {
            return 0.0;
        }
        Set<UUID> topK = new HashSet<>(ranked.subList(0, Math.min(k, ranked.size())));
        long hit = relevant.stream().filter(topK::contains).count();
        return (double) hit / relevant.size();
    }

    public static double reciprocalRank(List<UUID> ranked, Set<UUID> relevant) {
        Objects.requireNonNull(ranked, "排名列表不能为空");
        Objects.requireNonNull(relevant, "相关集不能为空");
        if (relevant.isEmpty()) {
            return 0.0;
        }
        for (int index = 0; index < ranked.size(); index++) {
            if (relevant.contains(ranked.get(index))) {
                return 1.0 / (index + 1);
            }
        }
        return 0.0;
    }

    public static double citationAccuracy(List<RetrievedChunk> retrieved, Set<UUID> relevant) {
        Objects.requireNonNull(retrieved, "引用列表不能为空");
        Objects.requireNonNull(relevant, "相关集不能为空");
        if (retrieved.isEmpty()) {
            return 0.0;
        }
        long relevantCitations = retrieved.stream()
                .filter(chunk -> relevant.contains(chunk.chunkId()))
                .count();
        return (double) relevantCitations / retrieved.size();
    }

    public static double rerankTopKRetention(
            List<UUID> coarseRanked, List<UUID> reranked, Set<UUID> relevant, int k) {
        Objects.requireNonNull(coarseRanked);
        Objects.requireNonNull(reranked);
        Objects.requireNonNull(relevant);
        if (k <= 0 || relevant.isEmpty()) {
            return 0.0;
        }
        // 分母只包含粗排已命中的片段，用于区分召回遗漏与重排淘汰。
        Set<UUID> coarseHits = new HashSet<>(coarseRanked);
        coarseHits.retainAll(relevant);
        if (coarseHits.isEmpty()) {
            return 0.0;
        }
        Set<UUID> rerankedTopK = new HashSet<>(reranked.subList(0, Math.min(k, reranked.size())));
        return (double) coarseHits.stream().filter(rerankedTopK::contains).count() / coarseHits.size();
    }

    public static double rerankTop5Retention(List<UUID> coarseRanked, List<UUID> reranked, Set<UUID> relevant) {
        return rerankTopKRetention(coarseRanked, reranked, relevant, 5);
    }

    public static double contextPrecision(List<UUID> ranked, Set<UUID> relevant, int k) {
        Objects.requireNonNull(ranked);
        Objects.requireNonNull(relevant);
        if (k <= 0 || relevant.isEmpty() || ranked.isEmpty()) {
            return 0.0;
        }
        Set<UUID> seenRelevantHits = new HashSet<>();
        double precisionSum = 0.0;
        int rank = 0;
        // 重复片段占用排名位置；只在首次命中时累计，避免重复证据抬高分数。
        for (UUID id : ranked.subList(0, Math.min(k, ranked.size()))) {
            rank++;
            if (relevant.contains(id) && seenRelevantHits.add(id)) {
                precisionSum += (double) seenRelevantHits.size() / rank;
            }
        }
        return seenRelevantHits.isEmpty() ? 0.0 : precisionSum / seenRelevantHits.size();
    }

    public static double contextPrecision(List<UUID> ranked, Set<UUID> relevant) {
        return contextPrecision(ranked, relevant, Integer.MAX_VALUE);
    }

    public record AnswerCitationMetrics(
            double precision, double recall, double f1, int citedChunkCount, int relevantCitedChunkCount,
            int relevantTotalCount, boolean verifiedPassed, boolean abstained, boolean citationMetricApplicable) { }

    public static AnswerCitationMetrics answerCitationMetrics(
            DeterministicCitationVerifier.VerificationResult verificationResult, Set<UUID> relevantChunkIds) {
        Objects.requireNonNull(verificationResult);
        Objects.requireNonNull(relevantChunkIds);
        Set<UUID> citedIds = new HashSet<>();
        for (var claim : verificationResult.verifiedClaims()) {
            for (var citation : claim.citations()) {
                citedIds.add(citation.passage().chunkId());
            }
        }
        var parsed = verificationResult.parsedOutput();
        boolean abstained = parsed != null && parsed.decision() == ABSTAIN;
        int citedCount = citedIds.size();
        int relevantTotal = relevantChunkIds.size();
        int relevantCited = (int) citedIds.stream().filter(relevantChunkIds::contains).count();
        // 正确拒答且无需引文时标记不适用，切片均值可以排除这类 0/0 样本。
        boolean applicable = !(relevantTotal == 0 && citedCount == 0 && abstained && verificationResult.passed());
        double precision = citedCount == 0 ? 0.0 : (double) relevantCited / citedCount;
        double recall = relevantTotal == 0 ? 0.0 : (double) relevantCited / relevantTotal;
        double f1 = precision + recall == 0.0 ? 0.0 : 2.0 * precision * recall / (precision + recall);
        return new AnswerCitationMetrics(precision, recall, f1, citedCount, relevantCited, relevantTotal,
                verificationResult.passed(), abstained, applicable);
    }
}
