package com.zhku.knowledge.ruleagent;

import com.zhku.knowledge.publication.StudentSourceVisibility;
import com.zhku.knowledge.retrieval.structured.CrossReferenceLookupPort;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.RulePassage;
import com.zhku.knowledge.retrieval.structured.StructuredRuleDocument;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Evidence;
import java.sql.Array;
import java.sql.SQLException;
import java.sql.Statement;
import java.time.Duration;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.function.Predicate;
import java.util.function.Supplier;
import javax.sql.DataSource;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.core.RowCallbackHandler;
import org.springframework.jdbc.core.RowMapper;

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

    /** 跨页通知任一兄弟片段失效、过期或撤回时，原件回读与任务复用也须一并拒绝，避免返回孤立半句。 */
    public static final String COMPLETE_NOTICE_GROUP_SQL = """
            NOT EXISTS (
                SELECT 1
                FROM official_notice_scoped_fact f
                WHERE f.chunk_id = chunk.id
                  AND f.evidence_group_id IS NOT NULL
                  AND (
                      SELECT count(*)
                      FROM official_notice_scoped_fact sib
                      JOIN official_notice sn ON sn.id = sib.notice_id
                      JOIN knowledge_chunk sc ON sc.id = sib.chunk_id
                      JOIN knowledge_source ss ON ss.id = sc.source_id
                      WHERE sib.notice_id = f.notice_id
                        AND sib.evidence_group_id = f.evidence_group_id
                        AND sc.source_id = sn.source_id
                        AND sn.lifecycle_status = 'PUBLISHED'
                        AND sn.valid_from <= CURRENT_TIMESTAMP
                        AND CURRENT_TIMESTAMP < sn.valid_to
                        AND sc.effective_status = 'ACTIVE'
                        AND ss.effective_status = 'ACTIVE'
                        AND %s
                  ) <> f.evidence_part_count
            )
            """.formatted(StudentSourceVisibility.SQL.replace("source.", "ss."));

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
                      AND %s
                      AND %s
                    """.formatted(StudentSourceVisibility.SQL, COMPLETE_NOTICE_GROUP_SQL),
                    Integer.class,
                    evidence.chunkId(), evidence.sourceId(), evidence.checksum());
            return validCount != null && validCount == 1;
        };
    }

    // 只保护轮次内的通知和交叉引用。澄清请求的 revalidate 在执行轮次外。
    private static final class LookupJdbc {
        private static final Duration MAX_QUERY = Duration.ofSeconds(5);
        private final JdbcTemplate delegate;

        LookupJdbc(DataSource source) {
            delegate = new JdbcTemplate(source) {
                @Override
                protected void applyStatementSettings(Statement statement) throws SQLException {
                    super.applyStatementSettings(statement);
                    // 借池和创建语句也会耗时。每条 SQL 在执行前重新检查，不共享可变超时。
                    long nanos = RuleAgentRunDeadline.limit(MAX_QUERY).toNanos();
                    statement.setQueryTimeout((int) Math.ceilDiv(nanos, 1_000_000_000L));
                }
            };
        }

        <T> List<T> query(String sql, RowMapper<T> mapper, Object... args) {
            return read(() -> args.length == 0 ? delegate.query(sql, mapper) : delegate.query(sql, mapper, args));
        }

        void query(String sql, RowCallbackHandler callback, Object... args) {
            read(() -> {
                delegate.query(sql, callback, args);
                return null;
            });
        }

        private static <T> T read(Supplier<T> query) {
            RuleAgentRunDeadline.limit(MAX_QUERY);
            T result;
            try (var ignored = RuleAgentRunDeadline.jdbcWindow()) {
                result = query.get();
            }
            // JdbcTemplate 已关闭结果集和语句、释放连接，停止后不得消费结果或启动下一次查询。
            RuleAgentRunDeadline.limit(MAX_QUERY);
            return result;
        }
    }

    public static CrossReferenceLookupPort jdbcCrossReferenceLookup(DataSource source) {
        var jdbc = new LookupJdbc(source);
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
                        WHERE %s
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
                        """.formatted(StudentSourceVisibility.SQL),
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
                        WHERE %s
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
                        """.formatted(StudentSourceVisibility.SQL),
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
                        WHERE %s
                          AND source.effective_status = 'ACTIVE'
                          AND chunk.effective_status = 'ACTIVE'
                          AND chunk.parent_chunk_id IS NULL
                          AND chunk.doc_family_id = ?
                        """.formatted(StudentSourceVisibility.SQL),
                        (rs, rowNum) -> CrossReferenceCatalog.deriveRegulationRoot(
                                rs.getString("root_part"), rs.getString("source_title"), docFamilyId),
                        docFamilyId);
                return Set.copyOf(new LinkedHashSet<>(roots));
            }
        };
    }

    /**
     * 在送入模型前校验跨页通知证据组完整性：
     * <ul>
     *   <li>若组内全部片段均现行有效、同源、严格相邻物理页且适用范围一致，则按段序补齐整组证据；</li>
     *   <li>若缺任一段或任一约束不满足，则整组移除，禁止依据半句推断。</li>
     * </ul>
     */
    public static NoticeEvidenceGroupPort jdbcNoticeEvidenceGroupPort(DataSource source) {
        var jdbc = new LookupJdbc(source);
        return new NoticeEvidenceGroupPort() {
            @Override
            public List<Scope> scopes() {
                return jdbc.query("""
                        SELECT DISTINCT year_value, c.doc_family_id
                        FROM official_notice_scoped_fact f
                        JOIN official_notice n ON n.id = f.notice_id
                        JOIN knowledge_chunk c ON c.id = f.chunk_id AND c.source_id = n.source_id
                        JOIN knowledge_source source ON source.id = c.source_id
                        JOIN retrieval_index_entry e ON e.chunk_id = c.id AND e.doc_family_id = c.doc_family_id
                        CROSS JOIN LATERAL unnest(c.applicable_cohorts) AS years(year_value)
                        WHERE e.effective_status = 'ACTIVE' AND e.applicable_cohorts = c.applicable_cohorts
                          AND c.effective_status = 'ACTIVE' AND source.effective_status = 'ACTIVE'
                          AND n.notice_type = 'COURSE_SELECTION' AND n.lifecycle_status = 'PUBLISHED'
                          AND n.student_visible AND n.sharing_rights_confirmed
                          AND n.valid_from <= CURRENT_TIMESTAMP AND CURRENT_TIMESTAMP < n.valid_to
                          AND year_value ~ '^20[0-9]{2}$' AND %s
                        ORDER BY 1, 2 LIMIT 257
                        """.formatted(StudentSourceVisibility.SQL),
                        (rs, row) -> new Scope(rs.getString(1), rs.getString(2)));
            }

            @Override
            public Map<UUID, UUID> groupIds(List<RulePassage> passages) {
                if (passages == null || passages.isEmpty()) {
                    return Map.of();
                }
                var noticeChunkIds = passages.stream()
                        .filter(p -> p.docFamilyId() != null
                                && p.docFamilyId().startsWith(com.zhku.knowledge.notice.NoticeQuery.PREFIX))
                        .map(RulePassage::chunkId)
                        .distinct()
                        .toList();
                if (noticeChunkIds.isEmpty()) {
                    return Map.of();
                }
                String placeholders = String.join(",", java.util.Collections.nCopies(noticeChunkIds.size(), "?"));
                var map = new java.util.LinkedHashMap<UUID, UUID>();
                jdbc.query(
                        """
                        SELECT f.chunk_id, f.evidence_group_id
                        FROM official_notice_scoped_fact f
                        WHERE f.evidence_group_id IS NOT NULL
                          AND f.chunk_id IN (%s)
                        """.formatted(placeholders),
                        rs -> {
                            map.put(rs.getObject("chunk_id", UUID.class),
                                    rs.getObject("evidence_group_id", UUID.class));
                        },
                        noticeChunkIds.toArray());
                return Map.copyOf(map);
            }

            @Override
            public List<RulePassage> requireCompleteGroups(List<RulePassage> passages) {
                if (passages == null || passages.isEmpty()) {
                    return List.of();
                }
                var noticeChunkIds = passages.stream()
                        .filter(p -> p.docFamilyId() != null
                                && p.docFamilyId().startsWith(com.zhku.knowledge.notice.NoticeQuery.PREFIX))
                        .map(RulePassage::chunkId)
                        .distinct()
                        .toList();
                if (noticeChunkIds.isEmpty()) {
                    return passages;
                }
                String placeholders = String.join(",", java.util.Collections.nCopies(noticeChunkIds.size(), "?"));
                var memberships = jdbc.query(
                        """
                        SELECT f.chunk_id, f.notice_id, f.evidence_group_id, f.evidence_part_count
                        FROM official_notice_scoped_fact f
                        WHERE f.evidence_group_id IS NOT NULL
                          AND f.chunk_id IN (%s)
                        """.formatted(placeholders),
                        (rs, rowNum) -> new GroupMembership(
                                rs.getObject("chunk_id", UUID.class),
                                rs.getObject("notice_id", UUID.class),
                                rs.getObject("evidence_group_id", UUID.class),
                                rs.getInt("evidence_part_count")),
                        noticeChunkIds.toArray());
                if (memberships.isEmpty()) {
                    return passages;
                }
                var passageByChunk = new java.util.LinkedHashMap<UUID, RulePassage>();
                for (var p : passages) {
                    passageByChunk.put(p.chunkId(), p);
                }
                var membershipByChunk = new java.util.HashMap<UUID, GroupMembership>();
                var groupKeys = new java.util.LinkedHashMap<String, GroupMembership>();
                for (var m : memberships) {
                    membershipByChunk.put(m.chunkId(), m);
                    groupKeys.putIfAbsent(m.noticeId() + ":" + m.groupId(), m);
                }
                var expandedByGroup = new java.util.HashMap<String, List<RulePassage>>();
                for (var entry : groupKeys.entrySet()) {
                    var key = entry.getValue();
                    var rows = jdbc.query(
                            """
                            SELECT f.evidence_part_index, f.evidence_part_count, f.category, f.fact_type,
                                   c.id AS chunk_id, c.source_id, s.title AS source_title,
                                   c.doc_family_id, c.doc_version, c.applicable_cohorts,
                                   c.clause_no, c.hierarchy_path, c.source_locator, c.page_number,
                                   COALESCE(c.generation_content, c.content) AS body,
                                   COALESCE(c.retrieval_text, c.content) AS snippet,
                                   c.content_checksum
                            FROM official_notice_scoped_fact f
                            JOIN official_notice n ON n.id = f.notice_id
                            JOIN knowledge_chunk c ON c.id = f.chunk_id
                            JOIN knowledge_source s ON s.id = c.source_id
                            WHERE f.notice_id = ?
                              AND f.evidence_group_id = ?
                              AND c.source_id = n.source_id
                              AND n.lifecycle_status = 'PUBLISHED'
                              AND n.valid_from <= CURRENT_TIMESTAMP
                              AND CURRENT_TIMESTAMP < n.valid_to
                              AND c.effective_status = 'ACTIVE'
                              AND s.effective_status = 'ACTIVE'
                              AND %s
                            ORDER BY f.evidence_part_index ASC
                            """.formatted(StudentSourceVisibility.SQL.replace("source.", "s.")),
                            (rs, rowNum) -> {
                                UUID chunkId = rs.getObject("chunk_id", UUID.class);
                                RulePassage existing = passageByChunk.get(chunkId);
                                var cohorts = extractCohorts(rs.getArray("applicable_cohorts"));
                                RulePassage p = existing != null ? existing : new RulePassage(
                                        chunkId,
                                        chunkId,
                                        rs.getObject("source_id", UUID.class),
                                        rs.getString("source_title"),
                                        rs.getString("doc_family_id"),
                                        rs.getString("doc_version"),
                                        cohorts,
                                        rs.getString("clause_no"),
                                        rs.getString("hierarchy_path"),
                                        rs.getString("source_locator"),
                                        (Integer) rs.getObject("page_number"),
                                        rs.getString("body"),
                                        rs.getString("snippet"),
                                        rs.getString("content_checksum").toLowerCase(java.util.Locale.ROOT),
                                        0.0,
                                        null,
                                        null,
                                        null);
                                return new GroupPartRow(
                                        rs.getInt("evidence_part_index"),
                                        rs.getInt("evidence_part_count"),
                                        rs.getString("category"),
                                        rs.getString("fact_type"),
                                        cohorts,
                                        p);
                            },
                            key.noticeId(), key.groupId());
                    if (isCompleteAdjacentGroup(rows, key.partCount())) {
                        expandedByGroup.put(entry.getKey(), rows.stream().map(GroupPartRow::passage).toList());
                    } else {
                        expandedByGroup.put(entry.getKey(), List.of());
                    }
                }
                var result = new java.util.ArrayList<RulePassage>();
                var emittedGroups = new java.util.HashSet<String>();
                var emittedChunks = new java.util.HashSet<UUID>();
                for (var p : passages) {
                    var m = membershipByChunk.get(p.chunkId());
                    if (m == null) {
                        if (emittedChunks.add(p.chunkId())) {
                            result.add(p);
                        }
                        continue;
                    }
                    String gkey = m.noticeId() + ":" + m.groupId();
                    if (!emittedGroups.add(gkey)) {
                        continue;
                    }
                    for (var sibling : expandedByGroup.getOrDefault(gkey, List.of())) {
                        if (emittedChunks.add(sibling.chunkId())) {
                            result.add(sibling);
                        }
                    }
                }
                return List.copyOf(result);
            }
        };
    }

    private record GroupMembership(UUID chunkId, UUID noticeId, UUID groupId, int partCount) {}

    private record GroupPartRow(int partIndex, int partCount, String category, String factType,
                                List<String> cohorts, RulePassage passage) {}

    private static boolean isCompleteAdjacentGroup(List<GroupPartRow> rows, int expectedCount) {
        if (expectedCount < 2 || rows.size() != expectedCount) {
            return false;
        }
        var first = rows.getFirst();
        if (first.passage().pageNumber() == null) {
            return false;
        }
        for (int i = 0; i < rows.size(); i++) {
            var row = rows.get(i);
            if (row.partIndex() != i + 1
                    || row.partCount() != expectedCount
                    || row.passage().pageNumber() == null
                    || !first.passage().sourceId().equals(row.passage().sourceId())
                    || !first.category().equals(row.category())
                    || !first.factType().equals(row.factType())
                    || !first.cohorts().equals(row.cohorts())) {
                return false;
            }
            if (i > 0 && rows.get(i - 1).passage().pageNumber() + 1 != row.passage().pageNumber()) {
                return false;
            }
        }
        return true;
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
