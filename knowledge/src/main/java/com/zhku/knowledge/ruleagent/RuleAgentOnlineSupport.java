package com.zhku.knowledge.ruleagent;

import com.zhku.knowledge.ruleagent.RuleAgentContract.Evidence;
import java.util.function.Predicate;
import javax.sql.DataSource;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;

/** 让 HTTP 宿主和只读批处理共用发布资格与管线配置，避免评测依赖 Web 装配。 */
public final class RuleAgentOnlineSupport {
    private RuleAgentOnlineSupport() {}

    public static HybridOnlinePipelineConfig resolvePipelineConfig(Environment env) {
        double abstainThreshold = env.getProperty(
                HybridOnlinePipelineConfig.ABSTAIN_THRESHOLD_PROPERTY,
                Double.class,
                HybridOnlinePipelineConfig.DEFAULT_ABSTAIN_RERANK_THRESHOLD);
        double minPassageScore = env.getProperty(
                HybridOnlinePipelineConfig.MIN_PASSAGE_SCORE_PROPERTY,
                Double.class,
                HybridOnlinePipelineConfig.DEFAULT_MIN_PASSAGE_RERANK_SCORE);
        int candidateLimit = env.getProperty(
                "zhku.rule-agent.online.candidate-limit",
                Integer.class,
                HybridOnlinePipelineConfig.DEFAULT_CANDIDATE_LIMIT);
        int topK = env.getProperty(
                "zhku.rule-agent.online.top-k",
                Integer.class,
                HybridOnlinePipelineConfig.DEFAULT_TOP_K);
        int maxRewriteAttempts = env.getProperty(
                "zhku.rule-agent.online.max-rewrite-attempts",
                Integer.class,
                HybridOnlinePipelineConfig.DEFAULT_MAX_REWRITE_ATTEMPTS);
        String catalogueVersion = env.getProperty(
                "zhku.rule-agent.online.catalogue-version",
                HybridOnlinePipelineConfig.DEFAULT_CATALOGUE_VERSION);
        String defaultRevision = env.getProperty(
                "zhku.rule-agent.online.default-reference-revision",
                HybridOnlinePipelineConfig.DEFAULT_REFERENCE_REVISION);
        return new HybridOnlinePipelineConfig(
                abstainThreshold, minPassageScore, candidateLimit, topK, maxRewriteAttempts,
                catalogueVersion, defaultRevision, true,
                env.getProperty(HybridOnlinePipelineConfig.SUPPLEMENTARY_RETRIEVAL_ENABLED_PROPERTY,
                        Boolean.class, HybridOnlinePipelineConfig.DEFAULT_SUPPLEMENTARY_RETRIEVAL_ENABLED),
                env.getProperty(HybridOnlinePipelineConfig.MAX_SUPPLEMENTARY_QUERIES_PROPERTY,
                        Integer.class, HybridOnlinePipelineConfig.DEFAULT_MAX_SUPPLEMENTARY_QUERIES),
                env.getProperty(HybridOnlinePipelineConfig.EVIDENCE_PACKING_ENABLED_PROPERTY,
                        Boolean.class, HybridOnlinePipelineConfig.DEFAULT_EVIDENCE_PACKING_ENABLED),
                env.getProperty(HybridOnlinePipelineConfig.MAX_PACKED_EVIDENCE_CHARS_PROPERTY,
                        Integer.class, HybridOnlinePipelineConfig.DEFAULT_MAX_PACKED_EVIDENCE_CHARS),
                env.getProperty(HybridOnlinePipelineConfig.RERANK_RELATIVE_DROP_RATIO_PROPERTY,
                        Double.class, HybridOnlinePipelineConfig.DEFAULT_RERANK_RELATIVE_DROP_RATIO),
                env.getProperty(HybridOnlinePipelineConfig.RRF_FALLBACK_RELATIVE_FLOOR_PROPERTY,
                        Double.class, HybridOnlinePipelineConfig.DEFAULT_RRF_FALLBACK_RELATIVE_FLOOR),
                env.getProperty(HybridOnlinePipelineConfig.RRF_FALLBACK_MAX_PASSAGES_PROPERTY,
                        Integer.class, HybridOnlinePipelineConfig.DEFAULT_RRF_FALLBACK_MAX_PASSAGES),
                env.getProperty(HybridOnlinePipelineConfig.MAX_TOTAL_PROMPT_TOKENS_PROPERTY,
                        Integer.class, HybridOnlinePipelineConfig.DEFAULT_MAX_TOTAL_PROMPT_TOKENS),
                env.getProperty(HybridOnlinePipelineConfig.RESERVED_OUTPUT_TOKENS_PROPERTY,
                        Integer.class, HybridOnlinePipelineConfig.DEFAULT_RESERVED_OUTPUT_TOKENS),
                env.getProperty(HybridOnlinePipelineConfig.SKILL_LOOP_ENABLED_PROPERTY,
                        Boolean.class, HybridOnlinePipelineConfig.DEFAULT_SKILL_LOOP_ENABLED),
                env.getProperty(HybridOnlinePipelineConfig.ABSTAIN_GRAY_ZONE_MIN_TOP1_PROPERTY,
                        Double.class, HybridOnlinePipelineConfig.DEFAULT_ABSTAIN_GRAY_ZONE_MIN_TOP1),
                env.getProperty(HybridOnlinePipelineConfig.ABSTAIN_GRAY_ZONE_MIN_TOP2_PROPERTY,
                        Double.class, HybridOnlinePipelineConfig.DEFAULT_ABSTAIN_GRAY_ZONE_MIN_TOP2));
    }

    public static Predicate<Evidence> jdbcEvidenceRevalidator(DataSource source) {
        var jdbc = new JdbcTemplate(source);
        return evidence -> {
            if (evidence == null) {
                return false;
            }
            Integer validCount = jdbc.queryForObject(
                    """
                    SELECT count(*)
                    FROM knowledge_chunk chunk
                    JOIN knowledge_source source ON source.id = chunk.source_id
                    WHERE chunk.id = ?
                      AND chunk.source_id = ?
                      AND chunk.content_checksum = ?
                      AND chunk.effective_status = 'ACTIVE'
                      AND source.effective_status = 'ACTIVE'
                      AND source.publication_status = 'PUBLISHED'
                      AND source.visibility_scope = 'STUDENT_VISIBLE'
                      AND source.sharing_rights_confirmed = TRUE
                    """,
                    Integer.class,
                    evidence.chunkId(), evidence.sourceId(), evidence.checksum());
            return validCount != null && validCount == 1;
        };
    }
}
