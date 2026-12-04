package com.zhku.knowledge.retrieval.structured;

import com.zhku.knowledge.retrieval.EmbeddingClient;
import com.zhku.knowledge.retrieval.structured.StructuredRuleDocument.ChunkRole;
import com.zhku.knowledge.retrieval.structured.StructuredRuleDocument.EffectiveStatus;
import com.zhku.knowledge.retrieval.structured.StructuredRuleDocument.StructuredRuleChunk;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Clock;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import javax.sql.DataSource;

/**
 * 事务性结构化规则入库与版本切换器。
 *
 * <p>严格沿用 PR 1 的连接/事务纪律：全部叶子切片的向量计算（外调模型或本地测试向量）
 * 必须在开启数据库事务之前完成；单次 DB 事务只执行幂等版本替代、父子切片写入与索引落库。</p>
 */
public final class JdbcStructuredRuleIngestor {

    public enum VersionMode {
        /** 导入同文档族新版本时，同一事务内将同族旧版本标记为 SUPERSEDED。 */
        SUPERSEDE_PREVIOUS_IN_FAMILY,
        /** 按年级隔离共存（例如 2022 级方案与 2024 级方案同时 ACTIVE）。 */
        COEXIST_BY_COHORT
    }

    /** 父子计数保留原角色含义，indexedEntries 统计全部叶子，包括独立表格。 */
    public record IngestResult(
            UUID sourceId,
            UUID runId,
            int parentChunks,
            int childChunks,
            int indexedEntries,
            int supersededSources
    ) {
    }

    private final DataSource dataSource;
    private final Clock clock;

    public JdbcStructuredRuleIngestor(DataSource dataSource) {
        this(dataSource, Clock.systemUTC());
    }

    public JdbcStructuredRuleIngestor(DataSource dataSource, Clock clock) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource 不能为空");
        this.clock = Objects.requireNonNull(clock, "clock 不能为空");
    }

    public IngestResult ingest(
            StructuredRuleDocument document,
            String profileId,
            String provider,
            String model,
            EmbeddingClient embeddingClient,
            VersionMode versionMode
    ) {
        Objects.requireNonNull(document, "document 不能为空");
        if (profileId == null || profileId.isBlank()) {
            throw new IllegalArgumentException("profileId 不能为空");
        }
        Objects.requireNonNull(provider, "provider 不能为空");
        Objects.requireNonNull(model, "model 不能为空");
        Objects.requireNonNull(embeddingClient, "embeddingClient 不能为空");
        Objects.requireNonNull(versionMode, "versionMode 不能为空");

        if (document.chunks().isEmpty()) {
            throw new IllegalArgumentException("待入库文档不包含任何切片");
        }

        List<StructuredRuleChunk> parents = document.chunks().stream()
                .filter(c -> c.chunkRole() == ChunkRole.PARENT)
                .toList();
        List<StructuredRuleChunk> children = document.chunks().stream()
                .filter(c -> c.chunkRole() == ChunkRole.CHILD)
                .toList();
        Set<String> parentsWithChildren = new HashSet<>();
        for (StructuredRuleChunk child : children) {
            parentsWithChildren.add(child.parentChunkKey());
        }

        // 只为叶子检索单元生成向量（有子切片的子条款仅检索子切片，召回后再回溯父条款原文）。
        List<StructuredRuleChunk> leafChunks = new ArrayList<>();
        for (StructuredRuleChunk chunk : document.chunks()) {
            if (chunk.chunkRole() != ChunkRole.PARENT || !parentsWithChildren.contains(chunk.chunkKey())) {
                leafChunks.add(chunk);
            }
        }

        // 全部外调向量计算必须在开启 DB 事务之前完成，并通过 embedAll 批量请求减少在线 RT 次数。
        int dimensions = embeddingClient.dimensions();
        List<String> leafTexts = EmbeddingTextFormatter.formatAll(document, leafChunks);
        List<float[]> embeddedVectors = embeddingClient.embedAll(leafTexts);
        if (embeddedVectors == null || embeddedVectors.size() != leafChunks.size()) {
            throw new IllegalStateException("批量向量数量不符，期望=" + leafChunks.size()
                    + "，实际=" + (embeddedVectors == null ? "null" : embeddedVectors.size()));
        }
        Map<String, float[]> leafVectors = new HashMap<>(leafChunks.size());
        for (int i = 0; i < leafChunks.size(); i++) {
            float[] vector = embeddedVectors.get(i);
            if (vector == null || vector.length != dimensions) {
                throw new IllegalStateException("向量维度不符，期望=" + dimensions
                        + "，实际=" + (vector == null ? "null" : vector.length));
            }
            leafVectors.put(leafChunks.get(i).chunkKey(), vector);
        }

        UUID sourceId = UUID.randomUUID();
        UUID runId = UUID.randomUUID();
        Instant now = clock.instant();
        Timestamp nowTs = Timestamp.from(now);
        String[] cohortArray = document.applicableCohorts().toArray(String[]::new);

        try (Connection connection = dataSource.getConnection()) {
            boolean originalAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                int superseded = 0;
                if (versionMode == VersionMode.SUPERSEDE_PREVIOUS_IN_FAMILY
                        && document.effectiveStatus() == EffectiveStatus.ACTIVE) {
                    superseded = supersedePreviousVersions(
                            connection, document.docFamilyId(), document.docVersion(), nowTs);
                }

                ensureActiveProfile(connection, profileId.strip(), provider, model, dimensions);
                insertSource(connection, sourceId, document, cohortArray, nowTs);

                Map<String, UUID> chunkUuids = new HashMap<>(document.chunks().size());
                for (StructuredRuleChunk parent : parents) {
                    UUID id = UUID.randomUUID();
                    chunkUuids.put(parent.chunkKey(), id);
                    insertChunk(connection, id, sourceId, null, document, parent, cohortArray, nowTs);
                }
                for (StructuredRuleChunk child : children) {
                    UUID parentUuid = chunkUuids.get(child.parentChunkKey());
                    if (parentUuid == null) {
                        throw new IllegalStateException("找不到子切片的父条款键: " + child.parentChunkKey());
                    }
                    UUID id = UUID.randomUUID();
                    chunkUuids.put(child.chunkKey(), id);
                    insertChunk(connection, id, sourceId, parentUuid, document, child, cohortArray, nowTs);
                }

                // 表格必须在子切片完成父键解析后再加入映射，防止表格被误用为父条款。
                for (StructuredRuleChunk leaf : leafChunks) {
                    if (leaf.chunkRole() == ChunkRole.TABLE) {
                        UUID id = UUID.randomUUID();
                        chunkUuids.put(leaf.chunkKey(), id);
                        insertChunk(connection, id, sourceId, null, document, leaf, cohortArray, nowTs);
                    }
                }
                insertIndexRun(connection, runId, profileId.strip(), document.chunkingVersion(), nowTs);
                for (StructuredRuleChunk leaf : leafChunks) {
                    UUID leafId = chunkUuids.get(leaf.chunkKey());
                    insertIndexEntry(
                            connection,
                            runId,
                            profileId.strip(),
                            leafId,
                            document,
                            leaf,
                            cohortArray,
                            leafVectors.get(leaf.chunkKey()),
                            nowTs);
                }
                completeIndexRun(connection, runId, leafChunks.size(), nowTs);

                connection.commit();
                return new IngestResult(
                        sourceId, runId, parents.size(), children.size(), leafChunks.size(), superseded);
            } catch (SQLException | RuntimeException ex) {
                connection.rollback();
                throw ex;
            } finally {
                connection.setAutoCommit(originalAutoCommit);
            }
        } catch (SQLException ex) {
            throw new IllegalStateException("结构化规则事务入库失败", ex);
        }
    }

    private static int supersedePreviousVersions(
            Connection connection, String docFamilyId, String newDocVersion, Timestamp nowTs) throws SQLException {
        int sourcesUpdated;
        try (PreparedStatement ps = connection.prepareStatement("""
                UPDATE knowledge_source
                SET effective_status = 'SUPERSEDED',
                    publication_status = CASE WHEN publication_status = 'PUBLISHED' THEN 'ARCHIVED' ELSE publication_status END,
                    visibility_scope = 'INTERNAL_ONLY',
                    updated_at = ?
                WHERE doc_family_id = ?
                  AND doc_version <> ?
                  AND effective_status = 'ACTIVE'
                """)) {
            ps.setTimestamp(1, nowTs);
            ps.setString(2, docFamilyId);
            ps.setString(3, newDocVersion);
            sourcesUpdated = ps.executeUpdate();
        }
        try (PreparedStatement ps = connection.prepareStatement("""
                UPDATE knowledge_chunk
                SET effective_status = 'SUPERSEDED'
                WHERE doc_family_id = ?
                  AND doc_version <> ?
                  AND effective_status = 'ACTIVE'
                """)) {
            ps.setString(1, docFamilyId);
            ps.setString(2, newDocVersion);
            ps.executeUpdate();
        }
        try (PreparedStatement ps = connection.prepareStatement("""
                UPDATE retrieval_index_entry
                SET effective_status = 'SUPERSEDED'
                WHERE doc_family_id = ?
                  AND doc_version <> ?
                  AND effective_status = 'ACTIVE'
                """)) {
            ps.setString(1, docFamilyId);
            ps.setString(2, newDocVersion);
            ps.executeUpdate();
        }
        return sourcesUpdated;
    }

    private static void ensureActiveProfile(
            Connection connection, String profileId, String provider, String model, int dimensions) throws SQLException {
        try (PreparedStatement select = connection.prepareStatement(
                "SELECT dimensions, status FROM embedding_profile WHERE profile_id = ?")) {
            select.setString(1, profileId);
            try (ResultSet rs = select.executeQuery()) {
                if (rs.next()) {
                    int existingDims = rs.getInt("dimensions");
                    if (existingDims != dimensions) {
                        throw new IllegalArgumentException(
                                "profile 维度冲突: " + profileId + " 已登记维度=" + existingDims + ", 本次=" + dimensions);
                    }
                    String status = rs.getString("status");
                    if ("ACTIVE".equals(status)) {
                        return;
                    }
                }
            }
        }

        // uq_embedding_profile_single_active 要求全局最多一个 ACTIVE，切换前先退役已有 ACTIVE profile。
        try (PreparedStatement retire = connection.prepareStatement(
                "UPDATE embedding_profile SET status = 'RETIRED' WHERE status = 'ACTIVE' AND profile_id <> ?")) {
            retire.setString(1, profileId);
            retire.executeUpdate();
        }

        try (PreparedStatement upsert = connection.prepareStatement("""
                INSERT INTO embedding_profile (profile_id, provider, model, dimensions, status, activated_at)
                VALUES (?, ?, ?, ?, 'ACTIVE', CURRENT_TIMESTAMP)
                ON CONFLICT (profile_id) DO UPDATE
                SET status = 'ACTIVE',
                    activated_at = COALESCE(embedding_profile.activated_at, CURRENT_TIMESTAMP)
                """)) {
            upsert.setString(1, profileId);
            upsert.setString(2, provider);
            upsert.setString(3, model);
            upsert.setInt(4, dimensions);
            upsert.executeUpdate();
        }
    }

    private static void insertSource(
            Connection connection, UUID sourceId, StructuredRuleDocument document,
            String[] cohortArray, Timestamp nowTs) throws SQLException {
        String publicationStatus = switch (document.effectiveStatus()) {
            case ACTIVE -> "PUBLISHED";
            case SUPERSEDED -> "ARCHIVED";
            case DRAFT -> "DRAFT";
        };
        String visibilityScope = document.effectiveStatus() == EffectiveStatus.ACTIVE
                ? "STUDENT_VISIBLE"
                : "INTERNAL_ONLY";
        boolean sharingConfirmed = document.effectiveStatus() == EffectiveStatus.ACTIVE;

        Array sqlCohorts = connection.createArrayOf("text", cohortArray);
        try (PreparedStatement ps = connection.prepareStatement("""
                INSERT INTO knowledge_source (
                    id, title, source_type, source_url, source_version,
                    publication_status, published_at, content_checksum,
                    created_at, updated_at, visibility_scope, publication_scope,
                    review_notice, sharing_rights_confirmed, document_family, knowledge_scope,
                    doc_family_id, doc_version, applicable_cohorts, effective_status
                ) VALUES (?, ?, ?, NULL, ?, ?, ?, ?, ?, ?, ?, '结构化规则校对入库', '已核对原始出处指纹并按适用年级隔离。', ?, ?, ?, ?, ?, ?, ?)
                """)) {
            ps.setObject(1, sourceId);
            ps.setString(2, document.title());
            ps.setString(3, document.sourceType());
            ps.setString(4, document.docVersion());
            ps.setString(5, publicationStatus);
            if ("PUBLISHED".equals(publicationStatus)) {
                ps.setTimestamp(6, nowTs);
            } else {
                ps.setNull(6, Types.TIMESTAMP_WITH_TIMEZONE);
            }
            ps.setString(7, document.sourceSha256());
            ps.setTimestamp(8, nowTs);
            ps.setTimestamp(9, nowTs);
            ps.setString(10, visibilityScope);
            ps.setBoolean(11, sharingConfirmed);
            ps.setString(12, document.docFamilyId());
            ps.setString(13, document.knowledgeScope());
            ps.setString(14, document.docFamilyId());
            ps.setString(15, document.docVersion());
            ps.setArray(16, sqlCohorts);
            ps.setString(17, document.effectiveStatus().name());
            ps.executeUpdate();
        } finally {
            sqlCohorts.free();
        }
    }

    private static void insertChunk(
            Connection connection,
            UUID chunkId,
            UUID sourceId,
            UUID parentChunkId,
            StructuredRuleDocument document,
            StructuredRuleChunk chunk,
            String[] cohortArray,
            Timestamp nowTs
    ) throws SQLException {
        Array sqlCohorts = connection.createArrayOf("text", cohortArray);
        try (PreparedStatement ps = connection.prepareStatement("""
                INSERT INTO knowledge_chunk (
                    id, source_id, chunk_index, section_title, source_locator, page_number,
                    content, content_checksum, created_at,
                    doc_family_id, doc_version, applicable_cohorts, effective_status,
                    clause_no, hierarchy_path, chunk_role, parent_chunk_id, lexical_tokens,
                    retrieval_text, generation_content
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """)) {
            ps.setObject(1, chunkId);
            ps.setObject(2, sourceId);
            ps.setInt(3, chunk.chunkIndex());
            ps.setString(4, chunk.sectionTitle());
            ps.setString(5, chunk.sourceLocator());
            if (chunk.pageStart() == null) {
                ps.setNull(6, Types.INTEGER);
            } else {
                ps.setInt(6, chunk.pageStart());
            }
            ps.setString(7, chunk.content());
            ps.setString(8, chunk.contentChecksum());
            ps.setTimestamp(9, nowTs);
            ps.setString(10, document.docFamilyId());
            ps.setString(11, document.docVersion());
            ps.setArray(12, sqlCohorts);
            ps.setString(13, document.effectiveStatus().name());
            ps.setString(14, chunk.clauseNo());
            ps.setString(15, chunk.hierarchyPath());
            ps.setString(16, chunk.chunkRole().name());
            if (parentChunkId == null) {
                ps.setNull(17, Types.OTHER);
            } else {
                ps.setObject(17, parentChunkId);
            }
            // 离线提取器可以留空词元，入库时用同一个 Java 分词器保留精确数字与代码。
            ps.setString(18, chunk.chunkRole() == ChunkRole.TABLE
                    ? TableSummaryGenerator.lexicalTokens(chunk.hierarchyPath(), chunk.effectiveRetrievalText(), chunk.content())
                    : chunk.lexicalTokens());
            ps.setString(19, chunk.retrievalText());
            ps.setString(20, chunk.generationContent());
            ps.executeUpdate();
        } finally {
            sqlCohorts.free();
        }
    }

    private static void insertIndexRun(
            Connection connection, UUID runId, String profileId, String chunkingVersion, Timestamp nowTs)
            throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement("""
                INSERT INTO retrieval_index_run (id, profile_id, chunking_version, status, started_at)
                VALUES (?, ?, ?, 'RUNNING', ?)
                """)) {
            ps.setObject(1, runId);
            ps.setString(2, profileId);
            ps.setString(3, chunkingVersion);
            ps.setTimestamp(4, nowTs);
            ps.executeUpdate();
        }
    }

    private static void insertIndexEntry(
            Connection connection,
            UUID runId,
            String profileId,
            UUID chunkId,
            StructuredRuleDocument document,
            StructuredRuleChunk leaf,
            String[] cohortArray,
            float[] embedding,
            Timestamp nowTs
    ) throws SQLException {
        String vectorLiteral = toVectorLiteral(embedding);
        String retrievalTextSha = EmbeddingTextFormatter.retrievalTextSha256(leaf.content(), leaf.retrievalText());
        Array sqlCohorts = connection.createArrayOf("text", cohortArray);
        try (PreparedStatement ps = connection.prepareStatement("""
                INSERT INTO retrieval_index_entry (
                    id, run_id, profile_id, chunk_id, source_version, chunking_version, content_checksum,
                    retrieval_text_sha256, embedding, created_at, doc_family_id, doc_version,
                    applicable_cohorts, effective_status, embedding_1024
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, CAST(? AS vector), ?, ?, ?, ?, ?, CAST(? AS vector(1024)))
                """)) {
            ps.setObject(1, UUID.randomUUID());
            ps.setObject(2, runId);
            ps.setString(3, profileId);
            ps.setObject(4, chunkId);
            ps.setString(5, document.docVersion());
            ps.setString(6, document.chunkingVersion());
            ps.setString(7, leaf.contentChecksum());
            ps.setString(8, retrievalTextSha);
            ps.setString(9, vectorLiteral);
            ps.setTimestamp(10, nowTs);
            ps.setString(11, document.docFamilyId());
            ps.setString(12, document.docVersion());
            ps.setArray(13, sqlCohorts);
            ps.setString(14, document.effectiveStatus().name());
            if (embedding.length == 1024) {
                ps.setString(15, vectorLiteral);
            } else {
                ps.setNull(15, Types.OTHER);
            }
            ps.executeUpdate();
        } finally {
            sqlCohorts.free();
        }
    }

    private static void completeIndexRun(
            Connection connection, UUID runId, int indexedEntries, Timestamp nowTs) throws SQLException {
        try (PreparedStatement ps = connection.prepareStatement("""
                UPDATE retrieval_index_run
                SET status = 'COMPLETED', finished_at = ?, indexed_entries = ?
                WHERE id = ?
                """)) {
            ps.setTimestamp(1, nowTs);
            ps.setInt(2, indexedEntries);
            ps.setObject(3, runId);
            ps.executeUpdate();
        }
    }

    static String toVectorLiteral(float[] embedding) {
        StringBuilder sb = new StringBuilder("[");
        for (int i = 0; i < embedding.length; i++) {
            if (i > 0) {
                sb.append(',');
            }
            sb.append(embedding[i]);
        }
        return sb.append(']').toString();
    }
}
