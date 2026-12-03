package com.zhku.knowledge.ruleagent;

import java.util.Objects;

/**
 * PR 3 在线查证闭环配置（门控阈值、重写上限、目录与版本标识）。
 */
public record HybridOnlinePipelineConfig(
        double abstainRerankThreshold,
        double minPassageRerankScore,
        int candidateLimit,
        int topK,
        int maxRewriteAttempts,
        String catalogueVersion,
        String defaultReferenceRevision,
        boolean qualificationPublishingConstraintEnabled
) {

    public static final String ABSTAIN_THRESHOLD_PROPERTY = "zhku.rule-agent.online.abstain-rerank-threshold";
    public static final String MIN_PASSAGE_SCORE_PROPERTY = "zhku.rule-agent.online.min-passage-rerank-score";
    public static final double DEFAULT_ABSTAIN_RERANK_THRESHOLD = 0.75;
    public static final double DEFAULT_MIN_PASSAGE_RERANK_SCORE = 0.30;
    /** 1,281+ 全量手册下保持在合同 maxEvidenceFragments=8 上限内放宽终选证据上限，避免 3 子问复合问题第 3 条款被 top5 挤出。 */
    public static final int DEFAULT_CANDIDATE_LIMIT = 32;
    public static final int DEFAULT_TOP_K = 8;
    public static final int DEFAULT_MAX_REWRITE_ATTEMPTS = 1;
    public static final String DEFAULT_CATALOGUE_VERSION = "hybrid-pg16-v3";
    public static final String DEFAULT_REFERENCE_REVISION = "2025.9.2";

    public HybridOnlinePipelineConfig {
        if (Double.isNaN(abstainRerankThreshold) || abstainRerankThreshold < 0.0 || abstainRerankThreshold > 1.0) {
            throw new IllegalArgumentException("abstainRerankThreshold 必须在 [0, 1] 之间: " + abstainRerankThreshold);
        }
        if (Double.isNaN(minPassageRerankScore) || minPassageRerankScore < 0.0 || minPassageRerankScore > 1.0) {
            throw new IllegalArgumentException("minPassageRerankScore 必须在 [0, 1] 之间: " + minPassageRerankScore);
        }
        if (topK < 1 || topK > 8) {
            throw new IllegalArgumentException("topK 必须位于 1..8: " + topK);
        }
        if (candidateLimit < topK || candidateLimit > 50) {
            throw new IllegalArgumentException("candidateLimit 必须位于 topK..50: " + candidateLimit);
        }
        if (maxRewriteAttempts < 0 || maxRewriteAttempts > 2) {
            throw new IllegalArgumentException("maxRewriteAttempts 必须位于 0..2: " + maxRewriteAttempts);
        }
        Objects.requireNonNull(catalogueVersion, "catalogueVersion 不能为空");
        Objects.requireNonNull(defaultReferenceRevision, "defaultReferenceRevision 不能为空");
    }

    public HybridOnlinePipelineConfig(double abstainRerankThreshold, double minPassageRerankScore,
                                      int candidateLimit, int topK, int maxRewriteAttempts,
                                      String catalogueVersion, String defaultReferenceRevision) {
        this(abstainRerankThreshold, minPassageRerankScore, candidateLimit, topK, maxRewriteAttempts,
                catalogueVersion, defaultReferenceRevision, true);
    }

    public HybridOnlinePipelineConfig withQualificationPublishingConstraint(boolean enabled) {
        return new HybridOnlinePipelineConfig(abstainRerankThreshold, minPassageRerankScore,
                candidateLimit, topK, maxRewriteAttempts, catalogueVersion, defaultReferenceRevision, enabled);
    }

    public static HybridOnlinePipelineConfig defaults() {
        return defaults(DEFAULT_ABSTAIN_RERANK_THRESHOLD, DEFAULT_MIN_PASSAGE_RERANK_SCORE);
    }

    public static HybridOnlinePipelineConfig defaults(double abstainRerankThreshold, double minPassageRerankScore) {
        return new HybridOnlinePipelineConfig(
                abstainRerankThreshold,
                minPassageRerankScore,
                DEFAULT_CANDIDATE_LIMIT,
                DEFAULT_TOP_K,
                DEFAULT_MAX_REWRITE_ATTEMPTS,
                DEFAULT_CATALOGUE_VERSION,
                DEFAULT_REFERENCE_REVISION
        );
    }
}
