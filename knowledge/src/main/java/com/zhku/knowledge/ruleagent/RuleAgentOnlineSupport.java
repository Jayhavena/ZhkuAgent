package com.zhku.knowledge.ruleagent;

import com.zhku.knowledge.retrieval.structured.CrossReferenceLookupPort;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.RulePassage;
import com.zhku.knowledge.retrieval.structured.StructuredRuleDocument;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Evidence;
import java.sql.Array;
import java.sql.SQLException;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import java.util.UUID;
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
                        Double.class, HybridOnlinePipelineConfig.DEFAULT_ABSTAIN_GRAY_ZONE_MIN_TOP2),
                env.getProperty(HybridOnlinePipelineConfig.CROSS_REF_FOLLOW_ENABLED_PROPERTY,
                        Boolean.class, HybridOnlinePipelineConfig.DEFAULT_CROSS_REF_FOLLOW_ENABLED));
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
                      AND LOWER(chunk.content_checksum) = ?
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

    public static CrossReferenceLookupPort jdbcCrossReferenceLookup(DataSource source) {
        var jdbc = new JdbcTemplate(source);
        jdbc.setQueryTimeout(5);
        return new CrossReferenceLookupPort() {
            @Override
            public List<ClauseTarget> resolveTargets(ClauseLookupRequest request) {
                // 不在 SQL 中写死 docVersion，让调用方能够区分“同版缺失”和“仅有跨版本条款”；
                // 同时同一手册 doc_family_id 下并存 50 部规章（单版本高频条号可达 47 行），LIMIT 32 会在 Java 按规章根过滤前截断。
                return jdbc.query(
                        """
                        SELECT chunk.id AS chunk_id,
                               source.title AS source_title,
                               chunk.doc_family_id,
                               chunk.doc_version,
                               chunk.clause_no,
                               chunk.hierarchy_path
                        FROM knowledge_chunk chunk
                        JOIN knowledge_source source ON source.id = chunk.source_id
                        WHERE source.publication_status = 'PUBLISHED'
                          AND source.visibility_scope = 'STUDENT_VISIBLE'
                          AND source.sharing_rights_confirmed = TRUE
                          AND source.effective_status = 'ACTIVE'
                          AND chunk.effective_status = 'ACTIVE'
                          AND chunk.parent_chunk_id IS NULL
                          AND chunk.doc_family_id = ?
                          AND chunk.clause_no = ?
                          AND (
                                CAST(? AS VARCHAR) IS NULL
                                OR chunk.applicable_cohorts @> ARRAY['ALL']::text[]
                                OR chunk.applicable_cohorts @> ARRAY[CAST(? AS VARCHAR)]::text[]
                              )
                        ORDER BY chunk.doc_version DESC, chunk.chunk_index ASC, chunk.id ASC
                        LIMIT 256
                        """,
                        (rs, rowNum) -> new ClauseTarget(
                                rs.getObject("chunk_id", UUID.class),
                                rs.getString("source_title"),
                                rs.getString("doc_family_id"),
                                rs.getString("doc_version"),
                                rs.getString("clause_no"),
                                rs.getString("hierarchy_path")),
                        request.docFamilyId(), request.clauseNo(), request.cohort(), request.cohort());
            }

            @Override
            public List<RulePassage> fetchClause(ClauseFetchRequest request) {
                return jdbc.query(
                        """
                        SELECT chunk.id AS chunk_id,
                               source.id AS source_id,
                               source.title AS source_title,
                               chunk.doc_family_id,
                               chunk.doc_version,
                               chunk.applicable_cohorts,
                               chunk.clause_no,
                               chunk.hierarchy_path,
                               chunk.source_locator,
                               chunk.page_number,
                               COALESCE(chunk.generation_content, chunk.content) AS body,
                               COALESCE(chunk.retrieval_text, chunk.content) AS snippet,
                               chunk.content_checksum
                        FROM knowledge_chunk chunk
                        JOIN knowledge_source source ON source.id = chunk.source_id
                        WHERE source.publication_status = 'PUBLISHED'
                          AND source.visibility_scope = 'STUDENT_VISIBLE'
                          AND source.sharing_rights_confirmed = TRUE
                          AND source.effective_status = 'ACTIVE'
                          AND chunk.effective_status = 'ACTIVE'
                          AND chunk.parent_chunk_id IS NULL
                          AND chunk.doc_family_id = ?
                          AND chunk.doc_version = ?
                          AND chunk.clause_no = ?
                          AND chunk.hierarchy_path = ?
                          AND (
                                CAST(? AS VARCHAR) IS NULL
                                OR chunk.applicable_cohorts @> ARRAY['ALL']::text[]
                                OR chunk.applicable_cohorts @> ARRAY[CAST(? AS VARCHAR)]::text[]
                              )
                        ORDER BY chunk.chunk_index ASC, chunk.id ASC
                        LIMIT 16
                        """,
                        (rs, rowNum) -> {
                            UUID chunkId = rs.getObject("chunk_id", UUID.class);
                            return new RulePassage(
                                    chunkId,
                                    chunkId,
                                    rs.getObject("source_id", UUID.class),
                                    rs.getString("source_title"),
                                    rs.getString("doc_family_id"),
                                    rs.getString("doc_version"),
                                    extractCohorts(rs.getArray("applicable_cohorts")),
                                    rs.getString("clause_no"),
                                    rs.getString("hierarchy_path"),
                                    rs.getString("source_locator"),
                                    (Integer) rs.getObject("page_number"),
                                    rs.getString("body"),
                                    rs.getString("snippet"),
                                    rs.getString("content_checksum"),
                                    0.0,
                                    null,
                                    null,
                                    null);
                        },
                        request.docFamilyId(), request.docVersion(), request.clauseNo(),
                        request.hierarchyPath(), request.cohort(), request.cohort());
            }

            @Override
            public Set<String> listKnownRegulationRoots(String docFamilyId) {
                if (docFamilyId == null || docFamilyId.isBlank()) {
                    return Set.of();
                }
                List<String> roots = jdbc.query(
                        """
                        SELECT DISTINCT split_part(chunk.hierarchy_path, ' > ', 1) AS root_part,
                               source.title AS source_title
                        FROM knowledge_chunk chunk
                        JOIN knowledge_source source ON source.id = chunk.source_id
                        WHERE source.publication_status = 'PUBLISHED'
                          AND source.visibility_scope = 'STUDENT_VISIBLE'
                          AND source.sharing_rights_confirmed = TRUE
                          AND source.effective_status = 'ACTIVE'
                          AND chunk.effective_status = 'ACTIVE'
                          AND chunk.parent_chunk_id IS NULL
                          AND chunk.doc_family_id = ?
                        """,
                        (rs, rowNum) -> CrossReferenceCatalog.deriveRegulationRoot(
                                rs.getString("root_part"), rs.getString("source_title"), docFamilyId),
                        docFamilyId);
                return Set.copyOf(new LinkedHashSet<>(roots));
            }
        };
    }

    private static List<String> extractCohorts(Array array) throws SQLException {
        if (array == null) {
            return List.of("ALL");
        }
        try {
            Object raw = array.getArray();
            if (raw instanceof String[] strings) {
                return StructuredRuleDocument.normalizeCohorts(List.of(strings));
            }
            return List.of("ALL");
        } finally {
            array.free();
        }
    }
}
