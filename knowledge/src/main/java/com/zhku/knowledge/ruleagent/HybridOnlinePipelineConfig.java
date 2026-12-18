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
        boolean qualificationPublishingConstraintEnabled,
        boolean supplementaryRetrievalEnabled,
        int maxSupplementaryQueries,
        boolean evidencePackingEnabled,
        int maxPackedEvidenceChars,
        double rerankRelativeDropRatio,
        double rrfFallbackRelativeFloor,
        int rrfFallbackMaxPassages,
        int maxTotalPromptTokens,
        int reservedOutputTokens,
        boolean skillLoopEnabled,
        double abstainGrayZoneMinTop1,
        double abstainGrayZoneMinTop2,
        boolean crossRefFollowEnabled
) {

    public static final String ABSTAIN_THRESHOLD_PROPERTY = "zhku.rule-agent.online.abstain-rerank-threshold";
    public static final String ABSTAIN_GRAY_ZONE_MIN_TOP1_PROPERTY = "zhku.rule-agent.online.abstain-gray-zone-min-top1";
    public static final String ABSTAIN_GRAY_ZONE_MIN_TOP2_PROPERTY = "zhku.rule-agent.online.abstain-gray-zone-min-top2";
    public static final String MIN_PASSAGE_SCORE_PROPERTY = "zhku.rule-agent.online.min-passage-rerank-score";
    public static final double DEFAULT_ABSTAIN_RERANK_THRESHOLD = 0.75;
    public static final double DEFAULT_ABSTAIN_GRAY_ZONE_MIN_TOP1 = 0.65;
    public static final double DEFAULT_ABSTAIN_GRAY_ZONE_MIN_TOP2 = 0.60;
    public static final double DEFAULT_MIN_PASSAGE_RERANK_SCORE = 0.30;
    /** 1,281+ 全量手册下保持在合同 maxEvidenceFragments=8 上限内放宽终选证据上限，避免 3 子问复合问题第 3 条款被 top5 挤出。 */
    public static final int DEFAULT_CANDIDATE_LIMIT = 32;
    public static final int DEFAULT_TOP_K = 8;
    public static final int DEFAULT_MAX_REWRITE_ATTEMPTS = 1;
    public static final String DEFAULT_CATALOGUE_VERSION = "hybrid-pg16-v3";
    public static final String DEFAULT_REFERENCE_REVISION = "2025.9.2";

    public static final String SKILL_LOOP_ENABLED_PROPERTY = "zhku.rule-agent.online.skill-loop-enabled";
    public static final boolean DEFAULT_SKILL_LOOP_ENABLED = true;
    public static final String CROSS_REF_FOLLOW_ENABLED_PROPERTY = "zhku.rule-agent.online.cross-ref-follow-enabled";
    public static final boolean DEFAULT_CROSS_REF_FOLLOW_ENABLED = true;
    public static final String SUPPLEMENTARY_RETRIEVAL_ENABLED_PROPERTY = "zhku.rule-agent.online.supplementary-retrieval-enabled";
    public static final boolean DEFAULT_SUPPLEMENTARY_RETRIEVAL_ENABLED = true;
    public static final String MAX_SUPPLEMENTARY_QUERIES_PROPERTY = "zhku.rule-agent.online.max-supplementary-queries";
    public static final int DEFAULT_MAX_SUPPLEMENTARY_QUERIES = 2;
    public static final String EVIDENCE_PACKING_ENABLED_PROPERTY = "zhku.rule-agent.online.evidence-packing-enabled";
    public static final boolean DEFAULT_EVIDENCE_PACKING_ENABLED = true;
    public static final String MAX_PACKED_EVIDENCE_CHARS_PROPERTY = "zhku.rule-agent.online.max-packed-evidence-chars";
    public static final int DEFAULT_MAX_PACKED_EVIDENCE_CHARS = 3600;

    // 保留 0.75 门槛上的 0.30 边界证据，只有领先分较高时才收紧弱尾。
    public static final String RERANK_RELATIVE_DROP_RATIO_PROPERTY = "zhku.rule-agent.online.rerank-relative-drop-ratio";
    public static final double DEFAULT_RERANK_RELATIVE_DROP_RATIO = 0.39;
    public static final String RRF_FALLBACK_RELATIVE_FLOOR_PROPERTY = "zhku.rule-agent.online.rrf-fallback-relative-floor";
    public static final double DEFAULT_RRF_FALLBACK_RELATIVE_FLOOR = 0.50;
    public static final String RRF_FALLBACK_MAX_PASSAGES_PROPERTY = "zhku.rule-agent.online.rrf-fallback-max-passages";
    public static final int DEFAULT_RRF_FALLBACK_MAX_PASSAGES = DEFAULT_TOP_K;
    public static final String MAX_TOTAL_PROMPT_TOKENS_PROPERTY = "zhku.rule-agent.online.max-total-prompt-tokens";
    public static final int DEFAULT_MAX_TOTAL_PROMPT_TOKENS = 12_000;
    public static final String RESERVED_OUTPUT_TOKENS_PROPERTY = "zhku.rule-agent.online.reserved-output-tokens";
    public static final int DEFAULT_RESERVED_OUTPUT_TOKENS = 1_500;

    public HybridOnlinePipelineConfig {
        if (Double.isNaN(abstainRerankThreshold) || abstainRerankThreshold < 0.0 || abstainRerankThreshold > 1.0) {
            throw new IllegalArgumentException("abstainRerankThreshold 必须在 [0, 1] 之间: " + abstainRerankThreshold);
        }
        if (Double.isNaN(abstainGrayZoneMinTop1) || abstainGrayZoneMinTop1 < 0.0 || abstainGrayZoneMinTop1 > 1.0) {
            throw new IllegalArgumentException("abstainGrayZoneMinTop1 必须在 [0, 1] 之间: " + abstainGrayZoneMinTop1);
        }
        if (Double.isNaN(abstainGrayZoneMinTop2) || abstainGrayZoneMinTop2 < 0.0 || abstainGrayZoneMinTop2 > 1.0) {
            throw new IllegalArgumentException("abstainGrayZoneMinTop2 必须在 [0, 1] 之间: " + abstainGrayZoneMinTop2);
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
        if (maxSupplementaryQueries < 0 || maxSupplementaryQueries > 3) {
            throw new IllegalArgumentException("maxSupplementaryQueries 必须位于 0..3: " + maxSupplementaryQueries);
        }
        if (maxPackedEvidenceChars < 600 || maxPackedEvidenceChars > 32768) {
            throw new IllegalArgumentException("maxPackedEvidenceChars 必须位于 600..32768: " + maxPackedEvidenceChars);
        }
        if (!(rerankRelativeDropRatio >= 0.0 && rerankRelativeDropRatio <= 1.0)) {
            throw new IllegalArgumentException("rerankRelativeDropRatio 必须位于 [0, 1]");
        }
        if (!(rrfFallbackRelativeFloor >= 0.0 && rrfFallbackRelativeFloor <= 1.0)) {
            throw new IllegalArgumentException("rrfFallbackRelativeFloor 必须位于 [0, 1]");
        }
        if (rrfFallbackMaxPassages < 1 || rrfFallbackMaxPassages > 8) {
            throw new IllegalArgumentException("rrfFallbackMaxPassages 必须位于 1..8");
        }
        if (maxTotalPromptTokens < 1 || reservedOutputTokens < 0 || reservedOutputTokens >= maxTotalPromptTokens) {
            throw new IllegalArgumentException("Prompt 总预算须为正数，且输出预留须小于总预算");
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

    public HybridOnlinePipelineConfig(double abstainRerankThreshold, double minPassageRerankScore,
                                      int candidateLimit, int topK, int maxRewriteAttempts,
                                      String catalogueVersion, String defaultReferenceRevision,
                                      boolean qualificationPublishingConstraintEnabled) {
        this(abstainRerankThreshold, minPassageRerankScore, candidateLimit, topK, maxRewriteAttempts,
                catalogueVersion, defaultReferenceRevision, qualificationPublishingConstraintEnabled,
                DEFAULT_SUPPLEMENTARY_RETRIEVAL_ENABLED, DEFAULT_MAX_SUPPLEMENTARY_QUERIES,
                DEFAULT_EVIDENCE_PACKING_ENABLED, DEFAULT_MAX_PACKED_EVIDENCE_CHARS);
    }

    public HybridOnlinePipelineConfig(double abstainRerankThreshold, double minPassageRerankScore,
                                      int candidateLimit, int topK, int maxRewriteAttempts,
                                      String catalogueVersion, String defaultReferenceRevision,
                                      boolean qualificationPublishingConstraintEnabled,
                                      boolean supplementaryRetrievalEnabled, int maxSupplementaryQueries,
                                      boolean evidencePackingEnabled, int maxPackedEvidenceChars) {
        this(abstainRerankThreshold, minPassageRerankScore, candidateLimit, topK, maxRewriteAttempts,
                catalogueVersion, defaultReferenceRevision, qualificationPublishingConstraintEnabled,
                supplementaryRetrievalEnabled, maxSupplementaryQueries, evidencePackingEnabled, maxPackedEvidenceChars,
                DEFAULT_RERANK_RELATIVE_DROP_RATIO, DEFAULT_RRF_FALLBACK_RELATIVE_FLOOR,
                DEFAULT_RRF_FALLBACK_MAX_PASSAGES, DEFAULT_MAX_TOTAL_PROMPT_TOKENS, DEFAULT_RESERVED_OUTPUT_TOKENS);
    }

    public HybridOnlinePipelineConfig(double abstainRerankThreshold, double minPassageRerankScore,
                                      int candidateLimit, int topK, int maxRewriteAttempts,
                                      String catalogueVersion, String defaultReferenceRevision,
                                      boolean qualificationPublishingConstraintEnabled,
                                      boolean supplementaryRetrievalEnabled, int maxSupplementaryQueries,
                                      boolean evidencePackingEnabled, int maxPackedEvidenceChars,
                                      double rerankRelativeDropRatio, double rrfFallbackRelativeFloor,
                                      int rrfFallbackMaxPassages, int maxTotalPromptTokens, int reservedOutputTokens) {
        this(abstainRerankThreshold, minPassageRerankScore, candidateLimit, topK, maxRewriteAttempts,
                catalogueVersion, defaultReferenceRevision, qualificationPublishingConstraintEnabled,
                supplementaryRetrievalEnabled, maxSupplementaryQueries, evidencePackingEnabled, maxPackedEvidenceChars,
                rerankRelativeDropRatio, rrfFallbackRelativeFloor, rrfFallbackMaxPassages,
                maxTotalPromptTokens, reservedOutputTokens, DEFAULT_SKILL_LOOP_ENABLED);
    }

    public HybridOnlinePipelineConfig(double abstainRerankThreshold, double minPassageRerankScore,
                                      int candidateLimit, int topK, int maxRewriteAttempts,
                                      String catalogueVersion, String defaultReferenceRevision,
                                      boolean qualificationPublishingConstraintEnabled,
                                      boolean supplementaryRetrievalEnabled, int maxSupplementaryQueries,
                                      boolean evidencePackingEnabled, int maxPackedEvidenceChars,
                                      double rerankRelativeDropRatio, double rrfFallbackRelativeFloor,
                                      int rrfFallbackMaxPassages, int maxTotalPromptTokens, int reservedOutputTokens,
                                      boolean skillLoopEnabled) {
        this(abstainRerankThreshold, minPassageRerankScore, candidateLimit, topK, maxRewriteAttempts,
                catalogueVersion, defaultReferenceRevision, qualificationPublishingConstraintEnabled,
                supplementaryRetrievalEnabled, maxSupplementaryQueries, evidencePackingEnabled, maxPackedEvidenceChars,
                rerankRelativeDropRatio, rrfFallbackRelativeFloor, rrfFallbackMaxPassages,
                maxTotalPromptTokens, reservedOutputTokens, skillLoopEnabled,
                DEFAULT_ABSTAIN_GRAY_ZONE_MIN_TOP1, DEFAULT_ABSTAIN_GRAY_ZONE_MIN_TOP2);
    }

    public HybridOnlinePipelineConfig(double abstainRerankThreshold, double minPassageRerankScore,
                                      int candidateLimit, int topK, int maxRewriteAttempts,
                                      String catalogueVersion, String defaultReferenceRevision,
                                      boolean qualificationPublishingConstraintEnabled,
                                      boolean supplementaryRetrievalEnabled, int maxSupplementaryQueries,
                                      boolean evidencePackingEnabled, int maxPackedEvidenceChars,
                                      double rerankRelativeDropRatio, double rrfFallbackRelativeFloor,
                                      int rrfFallbackMaxPassages, int maxTotalPromptTokens, int reservedOutputTokens,
                                      boolean skillLoopEnabled, double abstainGrayZoneMinTop1,
                                      double abstainGrayZoneMinTop2) {
        this(abstainRerankThreshold, minPassageRerankScore, candidateLimit, topK, maxRewriteAttempts,
                catalogueVersion, defaultReferenceRevision, qualificationPublishingConstraintEnabled,
                supplementaryRetrievalEnabled, maxSupplementaryQueries, evidencePackingEnabled, maxPackedEvidenceChars,
                rerankRelativeDropRatio, rrfFallbackRelativeFloor, rrfFallbackMaxPassages,
                maxTotalPromptTokens, reservedOutputTokens, skillLoopEnabled,
                abstainGrayZoneMinTop1, abstainGrayZoneMinTop2, DEFAULT_CROSS_REF_FOLLOW_ENABLED);
    }

    public HybridOnlinePipelineConfig withCrossRefFollow(boolean enabled) {
        return new HybridOnlinePipelineConfig(abstainRerankThreshold, minPassageRerankScore,
                candidateLimit, topK, maxRewriteAttempts, catalogueVersion, defaultReferenceRevision,
                qualificationPublishingConstraintEnabled, supplementaryRetrievalEnabled, maxSupplementaryQueries,
                evidencePackingEnabled, maxPackedEvidenceChars, rerankRelativeDropRatio, rrfFallbackRelativeFloor,
                rrfFallbackMaxPassages, maxTotalPromptTokens, reservedOutputTokens, skillLoopEnabled,
                abstainGrayZoneMinTop1, abstainGrayZoneMinTop2, enabled);
    }

    public HybridOnlinePipelineConfig withAbstainGrayZone(double minTop1, double minTop2) {
        return new HybridOnlinePipelineConfig(abstainRerankThreshold, minPassageRerankScore,
                candidateLimit, topK, maxRewriteAttempts, catalogueVersion, defaultReferenceRevision,
                qualificationPublishingConstraintEnabled, supplementaryRetrievalEnabled, maxSupplementaryQueries,
                evidencePackingEnabled, maxPackedEvidenceChars, rerankRelativeDropRatio, rrfFallbackRelativeFloor,
                rrfFallbackMaxPassages, maxTotalPromptTokens, reservedOutputTokens, skillLoopEnabled,
                minTop1, minTop2, crossRefFollowEnabled);
    }

    public HybridOnlinePipelineConfig withSkillLoop(boolean enabled) {
        return new HybridOnlinePipelineConfig(abstainRerankThreshold, minPassageRerankScore,
                candidateLimit, topK, maxRewriteAttempts, catalogueVersion, defaultReferenceRevision,
                qualificationPublishingConstraintEnabled, supplementaryRetrievalEnabled, maxSupplementaryQueries,
                evidencePackingEnabled, maxPackedEvidenceChars, rerankRelativeDropRatio, rrfFallbackRelativeFloor,
                rrfFallbackMaxPassages, maxTotalPromptTokens, reservedOutputTokens, enabled,
                abstainGrayZoneMinTop1, abstainGrayZoneMinTop2, crossRefFollowEnabled);
    }

    public HybridOnlinePipelineConfig withQualificationPublishingConstraint(boolean enabled) {
        return new HybridOnlinePipelineConfig(abstainRerankThreshold, minPassageRerankScore,
                candidateLimit, topK, maxRewriteAttempts, catalogueVersion, defaultReferenceRevision, enabled,
                supplementaryRetrievalEnabled, maxSupplementaryQueries, evidencePackingEnabled, maxPackedEvidenceChars,
                rerankRelativeDropRatio, rrfFallbackRelativeFloor, rrfFallbackMaxPassages,
                maxTotalPromptTokens, reservedOutputTokens, skillLoopEnabled,
                abstainGrayZoneMinTop1, abstainGrayZoneMinTop2, crossRefFollowEnabled);
    }

    public HybridOnlinePipelineConfig withSupplementaryRetrieval(boolean enabled, int maxQueries) {
        return new HybridOnlinePipelineConfig(abstainRerankThreshold, minPassageRerankScore,
                candidateLimit, topK, maxRewriteAttempts, catalogueVersion, defaultReferenceRevision,
                qualificationPublishingConstraintEnabled, enabled, maxQueries, evidencePackingEnabled,
                maxPackedEvidenceChars, rerankRelativeDropRatio, rrfFallbackRelativeFloor, rrfFallbackMaxPassages,
                maxTotalPromptTokens, reservedOutputTokens, skillLoopEnabled,
                abstainGrayZoneMinTop1, abstainGrayZoneMinTop2, crossRefFollowEnabled);
    }

    public HybridOnlinePipelineConfig withEvidencePacking(boolean enabled, int maxChars) {
        return new HybridOnlinePipelineConfig(abstainRerankThreshold, minPassageRerankScore,
                candidateLimit, topK, maxRewriteAttempts, catalogueVersion, defaultReferenceRevision,
                qualificationPublishingConstraintEnabled, supplementaryRetrievalEnabled, maxSupplementaryQueries,
                enabled, maxChars, rerankRelativeDropRatio, rrfFallbackRelativeFloor, rrfFallbackMaxPassages,
                maxTotalPromptTokens, reservedOutputTokens, skillLoopEnabled,
                abstainGrayZoneMinTop1, abstainGrayZoneMinTop2, crossRefFollowEnabled);
    }

    public HybridOnlinePipelineConfig withRerankRelativeDropRatio(double ratio) {
        return new HybridOnlinePipelineConfig(abstainRerankThreshold, minPassageRerankScore, candidateLimit, topK,
                maxRewriteAttempts, catalogueVersion, defaultReferenceRevision, qualificationPublishingConstraintEnabled,
                supplementaryRetrievalEnabled, maxSupplementaryQueries, evidencePackingEnabled, maxPackedEvidenceChars,
                ratio, rrfFallbackRelativeFloor, rrfFallbackMaxPassages, maxTotalPromptTokens, reservedOutputTokens,
                skillLoopEnabled, abstainGrayZoneMinTop1, abstainGrayZoneMinTop2, crossRefFollowEnabled);
    }

    public HybridOnlinePipelineConfig withRrfFallbackCutoff(double relativeFloor, int maxPassages) {
        return new HybridOnlinePipelineConfig(abstainRerankThreshold, minPassageRerankScore, candidateLimit, topK,
                maxRewriteAttempts, catalogueVersion, defaultReferenceRevision, qualificationPublishingConstraintEnabled,
                supplementaryRetrievalEnabled, maxSupplementaryQueries, evidencePackingEnabled, maxPackedEvidenceChars,
                rerankRelativeDropRatio, relativeFloor, maxPassages, maxTotalPromptTokens, reservedOutputTokens,
                skillLoopEnabled, abstainGrayZoneMinTop1, abstainGrayZoneMinTop2, crossRefFollowEnabled);
    }

    public HybridOnlinePipelineConfig withPromptTokenBudget(int maxTotalTokens, int reservedOutputTokens) {
        return new HybridOnlinePipelineConfig(abstainRerankThreshold, minPassageRerankScore, candidateLimit, topK,
                maxRewriteAttempts, catalogueVersion, defaultReferenceRevision, qualificationPublishingConstraintEnabled,
                supplementaryRetrievalEnabled, maxSupplementaryQueries, evidencePackingEnabled, maxPackedEvidenceChars,
                rerankRelativeDropRatio, rrfFallbackRelativeFloor, rrfFallbackMaxPassages,
                maxTotalTokens, reservedOutputTokens, skillLoopEnabled,
                abstainGrayZoneMinTop1, abstainGrayZoneMinTop2, crossRefFollowEnabled);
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
