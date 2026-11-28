package com.zhku.knowledge.retrieval.structured;

import com.zhku.knowledge.retrieval.EmbeddingClient;
import com.zhku.knowledge.retrieval.RetrieverUnavailableException;
import com.zhku.knowledge.retrieval.structured.RulePassageReranker.RerankOutcome;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.RulePassage;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.VersionConflict;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * PG16 混合规则检索引擎：前置元数据硬过滤 + {@code pgvector 0.8.6} 迭代扫描 + 中文词法/三元组召回 + RRF + 父子回溯 + 版本冲突拦截 + 重排适配。
 *
 * <p>严格遵守短只读事务与外部 I/O 隔离约定：
 * <ul>
 *   <li>外调 Embedding 模型计算查询向量在外、重排 HTTP 调用在后，绝不跨越 DB 只读事务；</li>
 *   <li>向量检索短事务内执行 {@code SET LOCAL hnsw.iterative_scan = relaxed_order;} 防止过滤漏召回；</li>
 *   <li>单路异常时优雅降级继续另一路并如实汇报 {@code vectorAvailable}/{@code lexicalAvailable}。</li>
 * </ul>
 */
public final class PgHybridRuleRetriever implements RuleRetrievalPort {

    private static final Logger LOG = LoggerFactory.getLogger(PgHybridRuleRetriever.class);
    public static final int DEFAULT_RRF_K = 60;
    private static final int TYPED_HNSW_DIMENSIONS = 1024;

    /** 包内消融实验开关；生产默认始终保持双路启用、HNSW 迭代扫描开启且不干预 PG 优化器计划。 */
    record RetrievalOptions(
            boolean vectorEnabled,
            boolean lexicalEnabled,
            boolean iterativeScanEnabled,
            boolean forceHnswIndexPlan
    ) {
        static final RetrievalOptions PRODUCTION_DEFAULT = new RetrievalOptions(true, true, true, false);
    }

    private final DataSource dataSource;
    private final String profileId;
    private final EmbeddingClient embeddingClient;
    private final RulePassageReranker reranker;
    private final int rrfK;
    private final RetrievalOptions options;

    public PgHybridRuleRetriever(
            DataSource dataSource,
            String profileId,
            EmbeddingClient embeddingClient,
            RulePassageReranker reranker
    ) {
        this(dataSource, profileId, embeddingClient, reranker, DEFAULT_RRF_K);
    }

    public PgHybridRuleRetriever(
            DataSource dataSource,
            String profileId,
            EmbeddingClient embeddingClient,
            RulePassageReranker reranker,
            int rrfK
    ) {
        this(dataSource, profileId, embeddingClient, reranker, rrfK, RetrievalOptions.PRODUCTION_DEFAULT);
    }

    PgHybridRuleRetriever(
            DataSource dataSource,
            String profileId,
            EmbeddingClient embeddingClient,
            RulePassageReranker reranker,
            int rrfK,
            RetrievalOptions options
    ) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource 不能为空");
        if (profileId == null || profileId.isBlank()) {
            throw new IllegalArgumentException("profileId 不能为空");
        }
        this.profileId = profileId.strip();
        this.embeddingClient = embeddingClient;
        this.reranker = Objects.requireNonNull(reranker, "reranker 不能为空");
        if (rrfK < 1) {
            throw new IllegalArgumentException("rrfK 必须大于 0: " + rrfK);
        }
        this.rrfK = rrfK;
        this.options = Objects.requireNonNull(options, "options 不能为空");
    }

    public record TimedRetrievalResult(
            RuleRetrievalResult result,
            long retrievalMs,
            long rerankMs
    ) {
    }

    public RuleRetrievalResult retrieve(RuleRetrievalRequest request) {
        return retrieveWithTelemetry(request).result();
    }

    /** Extract vector + lexical + RRF latency separated from external reranker latency for audit logs. */
    public TimedRetrievalResult retrieveWithTelemetry(RuleRetrievalRequest request) {
        Objects.requireNonNull(request, "request 不能为空");
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("混合检索引擎严禁在外部数据库事务中运行，避免外调模型与重排拖死连接");
        }

        // 1. 先在事务之外计算查询向量；模型不可用或维度冲突时仅标记向量路降级，继续词法路。
        long retrievalStartedNs = System.nanoTime();
        VectorOutcome vectorOutcome = retrieveVectorBranch(request);
        LexicalOutcome lexicalOutcome = retrieveLexicalBranch(request);

        List<RulePassage> fusedParents = fuseAndBacktrackParents(
                vectorOutcome.chunkIds(), lexicalOutcome.chunkIds(), request.candidateLimit());
        long retrievalMs = Math.max(0L, (System.nanoTime() - retrievalStartedNs) / 1_000_000L);

        // 2. 在无数据库事务上下文执行重排（未启用或超时自动降级回 RRF）。
        long rerankStartedNs = System.nanoTime();
        RerankOutcome rerankOutcome = reranker.rerank(
                request.query(), fusedParents, request.topK(), request.traceId());
        long rerankMs = Math.max(0L, (System.nanoTime() - rerankStartedNs) / 1_000_000L);

        // 3. 在最终排序视图上做多版本冲突检测（topK=1 时回退融合候选，避免单条截断掩盖前二席竞争）。
        List<RulePassage> conflictCandidates = rerankOutcome.passages().size() >= 2
                ? rerankOutcome.passages()
                : fusedParents;
        List<VersionConflict> conflicts = RuleVersionConflictDetector.detect(request, conflictCandidates);

        RuleRetrievalResult result = new RuleRetrievalResult(
                rerankOutcome.passages(),
                conflicts,
                vectorOutcome.available(),
                lexicalOutcome.available(),
                rerankOutcome.applied(),
                rerankOutcome.degraded(),
                rerankOutcome.fallbackReason()
        );
        return new TimedRetrievalResult(result, retrievalMs, rerankMs);
    }

    private VectorOutcome retrieveVectorBranch(RuleRetrievalRequest request) {
        if (!options.vectorEnabled() || embeddingClient == null) {
            return new VectorOutcome(false, List.of());
        }
        int declaredDimensions;
        try {
            declaredDimensions = queryActiveProfileDimensions();
            if (embeddingClient.dimensions() != declaredDimensions) {
                LOG.warn("向量路已降级（profile 维度={}，客户端维度={}）: trace_id={}",
                        declaredDimensions, embeddingClient.dimensions(), request.traceId());
                return new VectorOutcome(false, List.of());
            }
            float[] queryVector = embeddingClient.embed(request.query());
            if (queryVector == null || queryVector.length != declaredDimensions) {
                LOG.warn("向量路已降级（查询向量长度不匹配）: trace_id={}", request.traceId());
                return new VectorOutcome(false, List.of());
            }
            List<UUID> rankedIds = queryVectorMatches(
                    request, JdbcStructuredRuleIngestor.toVectorLiteral(queryVector), declaredDimensions);
            return new VectorOutcome(true, rankedIds);
        } catch (SQLException | RuntimeException ex) {
            LOG.warn("向量路检索失败已降级: trace_id={}, error={}",
                    request.traceId(), ex.getClass().getSimpleName());
            return new VectorOutcome(false, List.of());
        }
    }

    private int queryActiveProfileDimensions() throws SQLException {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement ps = connection.prepareStatement(
                     "SELECT dimensions, status FROM embedding_profile WHERE profile_id = ?")) {
            ps.setString(1, profileId);
            try (ResultSet rs = ps.executeQuery()) {
                if (!rs.next()) {
                    throw new RetrieverUnavailableException("profile 未在册: " + profileId);
                }
                if (!"ACTIVE".equals(rs.getString("status"))) {
                    throw new RetrieverUnavailableException("profile 非 ACTIVE 状态: " + rs.getString("status"));
                }
                return rs.getInt("dimensions");
            }
        }
    }

    private List<UUID> queryVectorMatches(
            RuleRetrievalRequest request, String vectorLiteral, int declaredDimensions) throws SQLException {
        boolean useTyped1024 = declaredDimensions == TYPED_HNSW_DIMENSIONS;
        int innerLimit = Math.max(request.candidateLimit() * 2, 24);
        String distanceExpr = useTyped1024
                ? "entry.embedding_1024 <=> CAST(? AS vector(1024))"
                : "entry.embedding <=> CAST(? AS vector)";
        String notNullCol = useTyped1024 ? "entry.embedding_1024 IS NOT NULL" : "entry.embedding IS NOT NULL";

        String sql = """
                SELECT hnsw_candidates.chunk_id
                FROM (
                    SELECT entry.chunk_id, (%s) AS cosine_distance
                    FROM retrieval_index_entry entry
                    JOIN embedding_profile profile ON profile.profile_id = entry.profile_id
                    JOIN retrieval_index_run index_run ON index_run.id = entry.run_id
                    JOIN knowledge_chunk chunk ON chunk.id = entry.chunk_id
                    JOIN knowledge_source source ON source.id = chunk.source_id
                    WHERE entry.profile_id = ?
                      AND profile.status = 'ACTIVE'
                      AND index_run.status = 'COMPLETED'
                      AND index_run.profile_id = entry.profile_id
                      AND index_run.chunking_version = entry.chunking_version
                      AND entry.effective_status = 'ACTIVE'
                      AND chunk.effective_status = 'ACTIVE'
                      AND source.effective_status = 'ACTIVE'
                      AND source.publication_status = 'PUBLISHED'
                      AND source.visibility_scope = 'STUDENT_VISIBLE'
                      AND source.sharing_rights_confirmed = TRUE
                      AND (CAST(? AS VARCHAR) IS NULL OR entry.doc_family_id = CAST(? AS VARCHAR))
                      AND (
                            CAST(? AS VARCHAR) IS NULL
                            OR entry.applicable_cohorts @> ARRAY['ALL']::text[]
                            OR entry.applicable_cohorts @> ARRAY[CAST(? AS VARCHAR)]::text[]
                      )
                      AND %s
                    ORDER BY %s
                    LIMIT ?
                ) hnsw_candidates
                ORDER BY hnsw_candidates.cosine_distance ASC, hnsw_candidates.chunk_id ASC
                LIMIT ?
                """.formatted(distanceExpr, notNullCol, distanceExpr);

        try (Connection connection = dataSource.getConnection()) {
            boolean origAutoCommit = connection.getAutoCommit();
            boolean origReadOnly = connection.isReadOnly();
            connection.setAutoCommit(false);
            connection.setReadOnly(true);
            try {
                // pgvector 0.8.6 迭代扫描：解决在严格年级/状态前置 WHERE 过滤下 HNSW 提前耗尽候选导致的漏召回。
                try (Statement stmt = connection.createStatement()) {
                    stmt.execute(options.iterativeScanEnabled()
                            ? "SET LOCAL hnsw.iterative_scan = relaxed_order"
                            : "SET LOCAL hnsw.iterative_scan = off");
                    if (options.forceHnswIndexPlan()) {
                        stmt.execute("SET LOCAL enable_seqscan = off");
                        stmt.execute("SET LOCAL enable_bitmapscan = off");
                        stmt.execute("SET LOCAL enable_sort = off");
                    }
                }
                try (PreparedStatement ps = connection.prepareStatement(sql)) {
                    ps.setString(1, vectorLiteral);
                    ps.setString(2, profileId);
                    setNullableVarchar(ps, 3, request.docFamilyId());
                    setNullableVarchar(ps, 4, request.docFamilyId());
                    setNullableVarchar(ps, 5, request.cohort());
                    setNullableVarchar(ps, 6, request.cohort());
                    ps.setString(7, vectorLiteral);
                    ps.setInt(8, innerLimit);
                    ps.setInt(9, request.candidateLimit());

                    List<UUID> chunkIds = new ArrayList<>();
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            chunkIds.add(rs.getObject("chunk_id", UUID.class));
                        }
                    }
                    connection.commit();
                    return chunkIds;
                }
            } catch (SQLException | RuntimeException ex) {
                connection.rollback();
                throw ex;
            } finally {
                connection.setReadOnly(origReadOnly);
                connection.setAutoCommit(origAutoCommit);
            }
        }
    }

    private LexicalOutcome retrieveLexicalBranch(RuleRetrievalRequest request) {
        if (!options.lexicalEnabled()) {
            return new LexicalOutcome(false, List.of());
        }
        String normalizedQuery = AcademicLexicalTokenizer.normalizeText(request.query());
        String clauseNo = AcademicLexicalTokenizer.extractClauseNo(normalizedQuery).orElse(null);
        String broadTsQuery = AcademicLexicalTokenizer.toTsQueryOrExpression(normalizedQuery).orElse(null);
        String focusOrTsQuery = AcademicLexicalTokenizer.toFocusTsQueryOrExpression(normalizedQuery).orElse(null);
        String focusAndTsQuery = AcademicLexicalTokenizer.toFocusTsQueryAndExpression(normalizedQuery).orElse(null);

        if (clauseNo == null && broadTsQuery == null && normalizedQuery.isBlank()) {
            return new LexicalOutcome(true, List.of());
        }

        String sql = """
                SELECT chunk.id AS chunk_id,
                       (
                         CASE WHEN CAST(? AS VARCHAR) IS NOT NULL AND chunk.clause_no = CAST(? AS VARCHAR) THEN 10.0 ELSE 0.0 END
                         + CASE WHEN CAST(? AS VARCHAR) IS NOT NULL AND chunk.lexical_tsv @@ to_tsquery('simple', CAST(? AS VARCHAR)) THEN 6.0 ELSE 0.0 END
                         + CASE WHEN CAST(? AS VARCHAR) IS NOT NULL THEN ts_rank_cd(chunk.lexical_tsv, to_tsquery('simple', CAST(? AS VARCHAR)), 16) * 4.0 ELSE 0.0 END
                         + CASE WHEN CAST(? AS VARCHAR) IS NOT NULL THEN ts_rank_cd(chunk.lexical_tsv, to_tsquery('simple', CAST(? AS VARCHAR)), 16) * 2.0 ELSE 0.0 END
                         + COALESCE(word_similarity(CAST(? AS VARCHAR), chunk.content), 0.0) * 5.0
                       ) AS lexical_score
                FROM knowledge_chunk chunk
                JOIN knowledge_source source ON source.id = chunk.source_id
                WHERE source.publication_status = 'PUBLISHED'
                  AND source.visibility_scope = 'STUDENT_VISIBLE'
                  AND source.sharing_rights_confirmed = TRUE
                  AND source.effective_status = 'ACTIVE'
                  AND chunk.effective_status = 'ACTIVE'
                  AND (
                        chunk.chunk_role = 'CHILD'
                        OR NOT EXISTS (SELECT 1 FROM knowledge_chunk child WHERE child.parent_chunk_id = chunk.id)
                      )
                  AND (CAST(? AS VARCHAR) IS NULL OR chunk.doc_family_id = CAST(? AS VARCHAR))
                  AND (
                        CAST(? AS VARCHAR) IS NULL
                        OR chunk.applicable_cohorts @> ARRAY['ALL']::text[]
                        OR chunk.applicable_cohorts @> ARRAY[CAST(? AS VARCHAR)]::text[]
                      )
                  AND (
                        (CAST(? AS VARCHAR) IS NOT NULL AND chunk.clause_no = CAST(? AS VARCHAR))
                        OR (CAST(? AS VARCHAR) IS NOT NULL AND chunk.lexical_tsv @@ to_tsquery('simple', CAST(? AS VARCHAR)))
                        OR CAST(? AS VARCHAR) <% chunk.content
                      )
                ORDER BY lexical_score DESC, chunk.id ASC
                LIMIT ?
                """;

        try (Connection connection = dataSource.getConnection()) {
            boolean origAutoCommit = connection.getAutoCommit();
            boolean origReadOnly = connection.isReadOnly();
            connection.setAutoCommit(false);
            connection.setReadOnly(true);
            try {
                try (Statement stmt = connection.createStatement()) {
                    stmt.execute("SET LOCAL pg_trgm.word_similarity_threshold = 0.25");
                }
                try (PreparedStatement ps = connection.prepareStatement(sql)) {
                    setNullableVarchar(ps, 1, clauseNo);
                    setNullableVarchar(ps, 2, clauseNo);
                    setNullableVarchar(ps, 3, focusAndTsQuery);
                    setNullableVarchar(ps, 4, focusAndTsQuery);
                    setNullableVarchar(ps, 5, focusOrTsQuery);
                    setNullableVarchar(ps, 6, focusOrTsQuery);
                    setNullableVarchar(ps, 7, broadTsQuery);
                    setNullableVarchar(ps, 8, broadTsQuery);
                    ps.setString(9, normalizedQuery);
                    setNullableVarchar(ps, 10, request.docFamilyId());
                    setNullableVarchar(ps, 11, request.docFamilyId());
                    setNullableVarchar(ps, 12, request.cohort());
                    setNullableVarchar(ps, 13, request.cohort());
                    setNullableVarchar(ps, 14, clauseNo);
                    setNullableVarchar(ps, 15, clauseNo);
                    setNullableVarchar(ps, 16, broadTsQuery);
                    setNullableVarchar(ps, 17, broadTsQuery);
                    ps.setString(18, normalizedQuery);
                    ps.setInt(19, request.candidateLimit());

                    List<UUID> chunkIds = new ArrayList<>();
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            chunkIds.add(rs.getObject("chunk_id", UUID.class));
                        }
                    }
                    connection.commit();
                    return new LexicalOutcome(true, chunkIds);
                }
            } catch (SQLException | RuntimeException ex) {
                connection.rollback();
                throw ex;
            } finally {
                connection.setReadOnly(origReadOnly);
                connection.setAutoCommit(origAutoCommit);
            }
        } catch (SQLException ex) {
            LOG.warn("词法路检索失败已降级: trace_id={}, error={}", request.traceId(), ex.getClass().getSimpleName());
            return new LexicalOutcome(false, List.of());
        }
    }

    private List<RulePassage> fuseAndBacktrackParents(
            List<UUID> vectorRankedIds, List<UUID> lexicalRankedIds, int maxParents) {
        Map<UUID, FusedRank> fusedByLeaf = new LinkedHashMap<>();
        accumulateRanks(fusedByLeaf, vectorRankedIds, true);
        accumulateRanks(fusedByLeaf, lexicalRankedIds, false);

        if (fusedByLeaf.isEmpty()) {
            return List.of();
        }

        Map<UUID, ResolvedRow> resolvedByLeaf = loadLeafAndParentRows(List.copyOf(fusedByLeaf.keySet()));

        // 子切片命中的同父节点兄弟切片按最高 RRF 折叠回同一完整父条款，同时保留最优分路名次。
        Map<UUID, RulePassage> collapsedByParent = new LinkedHashMap<>();
        for (Map.Entry<UUID, FusedRank> entry : fusedByLeaf.entrySet()) {
            UUID leafId = entry.getKey();
            ResolvedRow row = resolvedByLeaf.get(leafId);
            if (row == null) {
                continue;
            }
            FusedRank rank = entry.getValue();
            RulePassage candidate = new RulePassage(
                    row.parentId(),
                    leafId,
                    row.sourceId(),
                    row.sourceTitle(),
                    row.docFamilyId(),
                    row.docVersion(),
                    row.applicableCohorts(),
                    row.clauseNo(),
                    row.hierarchyPath(),
                    row.sourceLocator(),
                    row.pageNumber(),
                    row.parentContent(),
                    row.leafSnippet(),
                    row.parentChecksum(),
                    rank.rrfScore(),
                    null,
                    rank.vectorRank(),
                    rank.lexicalRank()
            );

            collapsedByParent.merge(row.parentId(), candidate, PgHybridRuleRetriever::mergeSiblingPassages);
        }

        List<RulePassage> ordered = new ArrayList<>(collapsedByParent.values());
        ordered.sort(Comparator.comparingDouble(RulePassage::rrfScore).reversed()
                .thenComparing(RulePassage::chunkId));
        return ordered.stream().limit(maxParents).toList();
    }

    private void accumulateRanks(Map<UUID, FusedRank> target, List<UUID> rankedIds, boolean vector) {
        for (int i = 0; i < rankedIds.size(); i++) {
            UUID id = rankedIds.get(i);
            int rank = i + 1;
            double delta = 1.0 / (rrfK + rank);
            FusedRank current = target.computeIfAbsent(id, ignored -> new FusedRank());
            current.rrfScore += delta;
            if (vector) {
                current.vectorRank = current.vectorRank == null ? rank : Math.min(current.vectorRank, rank);
            } else {
                current.lexicalRank = current.lexicalRank == null ? rank : Math.min(current.lexicalRank, rank);
            }
        }
    }

    private static RulePassage mergeSiblingPassages(RulePassage first, RulePassage second) {
        RulePassage winner = second.rrfScore() > first.rrfScore() ? second : first;
        Integer bestVector = minNullable(first.vectorRank(), second.vectorRank());
        Integer bestLexical = minNullable(first.lexicalRank(), second.lexicalRank());
        return new RulePassage(
                winner.chunkId(),
                winner.matchedChunkId(),
                winner.sourceId(),
                winner.sourceTitle(),
                winner.docFamilyId(),
                winner.docVersion(),
                winner.applicableCohorts(),
                winner.clauseNo(),
                winner.hierarchyPath(),
                winner.sourceLocator(),
                winner.pageNumber(),
                winner.content(),
                winner.matchedSnippet(),
                winner.contentChecksum(),
                Math.max(first.rrfScore(), second.rrfScore()),
                null,
                bestVector,
                bestLexical
        );
    }

    private Map<UUID, ResolvedRow> loadLeafAndParentRows(List<UUID> leafIds) {
        String sql = """
                SELECT leaf.id AS leaf_id,
                       COALESCE(parent.id, leaf.id) AS parent_id,
                       source.id AS source_id,
                       source.title AS source_title,
                       COALESCE(parent.doc_family_id, leaf.doc_family_id) AS doc_family_id,
                       COALESCE(parent.doc_version, leaf.doc_version) AS doc_version,
                       COALESCE(parent.applicable_cohorts, leaf.applicable_cohorts) AS applicable_cohorts,
                       COALESCE(parent.clause_no, leaf.clause_no) AS clause_no,
                       COALESCE(parent.hierarchy_path, leaf.hierarchy_path) AS hierarchy_path,
                       COALESCE(parent.source_locator, leaf.source_locator) AS source_locator,
                       COALESCE(parent.page_number, leaf.page_number) AS page_number,
                       COALESCE(parent.content, leaf.content) AS parent_content,
                       leaf.content AS leaf_snippet,
                       COALESCE(parent.content_checksum, leaf.content_checksum) AS parent_checksum
                FROM knowledge_chunk leaf
                LEFT JOIN knowledge_chunk parent ON parent.id = leaf.parent_chunk_id
                JOIN knowledge_source source ON source.id = leaf.source_id
                WHERE leaf.id = ANY (?)
                """;
        Map<UUID, ResolvedRow> result = new HashMap<>(leafIds.size());
        try (Connection connection = dataSource.getConnection()) {
            Array uuidArray = connection.createArrayOf("uuid", leafIds.toArray(UUID[]::new));
            try (PreparedStatement ps = connection.prepareStatement(sql)) {
                ps.setArray(1, uuidArray);
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        UUID leafId = rs.getObject("leaf_id", UUID.class);
                        List<String> cohorts = extractSqlArray(rs.getArray("applicable_cohorts"));
                        result.put(leafId, new ResolvedRow(
                                leafId,
                                rs.getObject("parent_id", UUID.class),
                                rs.getObject("source_id", UUID.class),
                                rs.getString("source_title"),
                                rs.getString("doc_family_id"),
                                rs.getString("doc_version"),
                                cohorts,
                                rs.getString("clause_no"),
                                rs.getString("hierarchy_path"),
                                rs.getString("source_locator"),
                                (Integer) rs.getObject("page_number"),
                                rs.getString("parent_content"),
                                rs.getString("leaf_snippet"),
                                rs.getString("parent_checksum")
                        ));
                    }
                }
            } finally {
                uuidArray.free();
            }
            return result;
        } catch (SQLException ex) {
            throw new IllegalStateException("父子条款回溯查询失败", ex);
        }
    }

    private static List<String> extractSqlArray(Array array) throws SQLException {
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

    private static void setNullableVarchar(PreparedStatement ps, int index, String value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.VARCHAR);
        } else {
            ps.setString(index, value);
        }
    }

    private static Integer minNullable(Integer a, Integer b) {
        if (a == null) {
            return b;
        }
        if (b == null) {
            return a;
        }
        return Math.min(a, b);
    }

    private record VectorOutcome(boolean available, List<UUID> chunkIds) {
    }

    private record LexicalOutcome(boolean available, List<UUID> chunkIds) {
    }

    private static final class FusedRank {
        double rrfScore;
        Integer vectorRank;
        Integer lexicalRank;

        double rrfScore() {
            return rrfScore;
        }

        Integer vectorRank() {
            return vectorRank;
        }

        Integer lexicalRank() {
            return lexicalRank;
        }
    }

    private record ResolvedRow(
            UUID leafId,
            UUID parentId,
            UUID sourceId,
            String sourceTitle,
            String docFamilyId,
            String docVersion,
            List<String> applicableCohorts,
            String clauseNo,
            String hierarchyPath,
            String sourceLocator,
            Integer pageNumber,
            String parentContent,
            String leafSnippet,
            String parentChecksum
    ) {
    }
}
