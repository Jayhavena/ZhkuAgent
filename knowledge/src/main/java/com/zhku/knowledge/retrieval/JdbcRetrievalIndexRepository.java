package com.zhku.knowledge.retrieval;

import com.zhku.knowledge.retrieval.structured.EmbeddingTextFormatter;

import com.zhku.knowledge.publication.ReviewedKnowledgePublisher;
import com.zhku.knowledge.publication.ReviewedKnowledgePublisher.PublicationTransactionWork;
import javax.sql.DataSource;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;

/**
 * PostgreSQL 检索索引仓储。
 *
 * <p>每条写入各自提交；索引服务失败时按 run_id 清理本轮新增条目并标 FAILED。
 * 已有同哈希条目保持原审计归属，避免重跑破坏历史引用。</p>
 */
public final class JdbcRetrievalIndexRepository implements RetrievalIndexRepository {

    private static final int LOOKUP_BATCH_SIZE = 500;

    private final DataSource dataSource;

    private final UUID noticeSource;
    private final PublicationTransactionWork<Void> activateNotice;

    public JdbcRetrievalIndexRepository(DataSource dataSource) {
        this(dataSource, null, null);
    }

    JdbcRetrievalIndexRepository(DataSource dataSource, UUID noticeSource,
                                 PublicationTransactionWork<Void> activateNotice) {
        this.noticeSource = noticeSource;
        this.activateNotice = activateNotice;
        this.dataSource = Objects.requireNonNull(dataSource, "数据源不能为空");
    }

    @Override
    public void registerProfile(EmbeddingProfile profile) {
        Objects.requireNonNull(profile, "profile 不能为空");
        String sql = """
                INSERT INTO embedding_profile (profile_id, provider, model, dimensions, status)
                VALUES (?, ?, ?, ?, ?)
                ON CONFLICT (profile_id) DO NOTHING
                """;
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, profile.profileId());
            statement.setString(2, profile.provider());
            statement.setString(3, profile.model());
            statement.setInt(4, profile.dimensions());
            statement.setString(5, profile.status().name());
            statement.executeUpdate();
        } catch (SQLException exception) {
            throw new IllegalStateException("无法登记 embedding profile", exception);
        }
    }

    @Override
    public Optional<EmbeddingProfile> findProfile(String profileId) {
        Objects.requireNonNull(profileId, "profile 标识不能为空");
        String sql = """
                SELECT profile_id, provider, model, dimensions, status
                FROM embedding_profile WHERE profile_id = ?
                """;
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, profileId);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next()) {
                    return Optional.empty();
                }
                return Optional.of(new EmbeddingProfile(
                        result.getString("profile_id"),
                        result.getString("provider"),
                        result.getString("model"),
                        result.getInt("dimensions"),
                        ProfileStatus.valueOf(result.getString("status"))
                ));
            }
        } catch (SQLException exception) {
            throw new IllegalStateException("无法读取 embedding profile", exception);
        }
    }

    @Override
    public UUID startRun(String profileId, String chunkingVersion) {
        Objects.requireNonNull(profileId, "profile 标识不能为空");
        Objects.requireNonNull(chunkingVersion, "切分版本不能为空");
        UUID runId = UUID.randomUUID();
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement("""
                     INSERT INTO retrieval_index_run (id, profile_id, chunking_version, status)
                     VALUES (?, ?, ?, 'RUNNING')
                     """)) {
            statement.setObject(1, runId);
            statement.setString(2, profileId);
            statement.setString(3, chunkingVersion);
            statement.executeUpdate();
        } catch (SQLException exception) {
            throw new IllegalStateException("无法开启索引运行", exception);
        }
        return runId;
    }

    @Override
    public Map<UUID, ExistingEntryFingerprint> findExistingEntriesForProfile(
            String profileId, String chunkingVersion, Collection<UUID> chunkIds) {
        if (chunkIds.isEmpty()) {
            return Map.of();
        }
        List<UUID> ids = List.copyOf(new LinkedHashSet<>(chunkIds));
        Map<UUID, ExistingEntryFingerprint> fingerprints = new HashMap<>();
        try (Connection connection = dataSource.getConnection()) {
            for (int start = 0; start < ids.size(); start += LOOKUP_BATCH_SIZE) {
                List<UUID> batch = ids.subList(start, Math.min(start + LOOKUP_BATCH_SIZE, ids.size()));
                String sql = """
                        SELECT e.chunk_id, e.source_version, e.content_checksum, e.retrieval_text_sha256
                        FROM retrieval_index_entry e JOIN retrieval_index_run r ON r.id = e.run_id
                        WHERE e.profile_id = ? AND e.chunking_version = ?
                          AND r.status = 'COMPLETED' AND e.chunk_id IN (%s)
                        """.formatted(placeholders(batch.size(), "?"));
                try (PreparedStatement statement = connection.prepareStatement(sql)) {
                    statement.setString(1, profileId);
                    statement.setString(2, chunkingVersion);
                    for (int index = 0; index < batch.size(); index++) {
                        statement.setObject(index + 3, batch.get(index));
                    }
                    try (ResultSet result = statement.executeQuery()) {
                        while (result.next()) {
                            String rawRetrievalSha = result.getString("retrieval_text_sha256");
                            String retrievalSha = rawRetrievalSha == null || rawRetrievalSha.isBlank()
                                    ? null
                                    : rawRetrievalSha.stripTrailing();
                            fingerprints.put(result.getObject("chunk_id", UUID.class),
                                    new ExistingEntryFingerprint(result.getString("source_version"),
                                            result.getString("content_checksum").stripTrailing(),
                                            retrievalSha));
                        }
                    }
                }
            }
            return fingerprints;
        } catch (SQLException exception) {
            throw new IllegalStateException("无法批量读取索引指纹", exception);
        }
    }

    @Override
    public Map<String, float[]> findReusableVectorsByChecksumAndModel(
            String provider, String embeddingModel, int dimensions, Collection<String> contentChecksums) {
        if (contentChecksums.isEmpty()) {
            return Map.of();
        }
        List<String> checksums = List.copyOf(new LinkedHashSet<>(contentChecksums));
        Map<String, float[]> vectors = new HashMap<>();
        try (Connection connection = dataSource.getConnection()) {
            for (int start = 0; start < checksums.size(); start += LOOKUP_BATCH_SIZE) {
                List<String> batch = checksums.subList(start, Math.min(start + LOOKUP_BATCH_SIZE, checksums.size()));
                // 供应商、模型名与维度共同界定同一向量空间；参数类型与 CHAR(64) 索引列一致，避免整列转换。
                String sql = """
                        SELECT DISTINCT ON (e.content_checksum) e.content_checksum, CAST(e.embedding AS TEXT) AS vector_text
                        FROM retrieval_index_entry e
                        JOIN embedding_profile p ON p.profile_id = e.profile_id
                        JOIN retrieval_index_run r ON r.id = e.run_id
                        WHERE p.provider = ? AND p.model = ? AND p.dimensions = ? AND r.status = 'COMPLETED'
                          AND e.content_checksum IN (%s)
                          AND e.embedding IS NOT NULL AND vector_dims(e.embedding) = p.dimensions
                        ORDER BY e.content_checksum, e.id
                        """.formatted(placeholders(batch.size(), "CAST(? AS CHAR(64))"));
                try (PreparedStatement statement = connection.prepareStatement(sql)) {
                    statement.setString(1, provider);
                    statement.setString(2, embeddingModel);
                    statement.setInt(3, dimensions);
                    for (int index = 0; index < batch.size(); index++) {
                        statement.setString(index + 4, batch.get(index));
                    }
                    try (ResultSet result = statement.executeQuery()) {
                        while (result.next()) {
                            String checksum = result.getString("content_checksum").stripTrailing();
                            parseVector(result.getString("vector_text"), dimensions)
                                    .ifPresent(vector -> vectors.put(checksum, vector));
                        }
                    }
                }
            }
            return vectors;
        } catch (SQLException exception) {
            throw new IllegalStateException("无法批量读取可复用向量", exception);
        }
    }

    @Override
    public Map<EmbeddingReuseKey, float[]> findReusableVectorsByContext(
            String provider, String embeddingModel, int dimensions, Collection<EmbeddingReuseKey> keys) {
        if (keys.isEmpty()) {
            return Map.of();
        }
        Set<EmbeddingReuseKey> requestedKeys = new LinkedHashSet<>(keys);
        Set<String> distinctChecksums = new LinkedHashSet<>();
        for (EmbeddingReuseKey key : requestedKeys) {
            distinctChecksums.add(key.contentChecksum());
        }
        List<String> checksums = List.copyOf(distinctChecksums);
        Map<EmbeddingReuseKey, float[]> vectors = new HashMap<>();
        try (Connection connection = dataSource.getConnection()) {
            for (int start = 0; start < checksums.size(); start += LOOKUP_BATCH_SIZE) {
                List<String> batch = checksums.subList(start, Math.min(start + LOOKUP_BATCH_SIZE, checksums.size()));
                // 按同供应商/模型/维度及稳定上下文（标题、年级、路径与条目生成时摘要 SHA）复核，防止同正文或原地改写摘要后误复用。
                String sql = """
                        SELECT e.content_checksum, s.title AS source_title, s.applicable_cohorts,
                               c.hierarchy_path, c.section_title, e.retrieval_text_sha256,
                               CAST(e.embedding AS TEXT) AS vector_text
                        FROM retrieval_index_entry e
                        JOIN embedding_profile p ON p.profile_id = e.profile_id
                        JOIN retrieval_index_run r ON r.id = e.run_id
                        JOIN knowledge_chunk c ON c.id = e.chunk_id
                        JOIN knowledge_source s ON s.id = c.source_id
                        WHERE p.provider = ? AND p.model = ? AND p.dimensions = ? AND r.status = 'COMPLETED'
                          AND e.content_checksum IN (%s)
                          AND e.embedding IS NOT NULL AND vector_dims(e.embedding) = p.dimensions
                        ORDER BY e.content_checksum, e.id
                        """.formatted(placeholders(batch.size(), "CAST(? AS CHAR(64))"));
                try (PreparedStatement statement = connection.prepareStatement(sql)) {
                    statement.setString(1, provider);
                    statement.setString(2, embeddingModel);
                    statement.setInt(3, dimensions);
                    for (int index = 0; index < batch.size(); index++) {
                        statement.setString(index + 4, batch.get(index));
                    }
                    try (ResultSet result = statement.executeQuery()) {
                        while (result.next()) {
                            String checksum = result.getString("content_checksum").stripTrailing();
                            String contextKey = EmbeddingTextFormatter.contextReuseKeyWithRetrievalSha(
                                    result.getString("source_title"),
                                    readApplicableCohorts(result),
                                    result.getString("hierarchy_path"),
                                    result.getString("section_title"),
                                    result.getString("retrieval_text_sha256"));
                            EmbeddingReuseKey rowKey = new EmbeddingReuseKey(checksum, contextKey);
                            if (requestedKeys.contains(rowKey) && !vectors.containsKey(rowKey)) {
                                parseVector(result.getString("vector_text"), dimensions)
                                        .ifPresent(vector -> vectors.put(rowKey, vector));
                            }
                        }
                    }
                }
            }
            return vectors;
        } catch (SQLException exception) {
            throw new IllegalStateException("无法按上下文批量读取可复用向量", exception);
        }
    }

    private static String placeholders(int count, String parameter) {
        return String.join(", ", Collections.nCopies(count, parameter));
    }

    private static Optional<float[]> parseVector(String literal, int dimensions) {
        if (literal == null || !literal.startsWith("[") || !literal.endsWith("]")) {
            return Optional.empty();
        }
        String[] values = literal.substring(1, literal.length() - 1).split(",", -1);
        if (values.length != dimensions) {
            return Optional.empty();
        }
        float[] vector = new float[dimensions];
        try {
            for (int index = 0; index < dimensions; index++) {
                vector[index] = Float.parseFloat(values[index]);
                if (!Float.isFinite(vector[index])) {
                    return Optional.empty();
                }
            }
            return Optional.of(vector);
        } catch (NumberFormatException exception) {
            return Optional.empty();
        }
    }

    @Override
    public boolean appendEntry(
            UUID runId,
            String profileId,
            IndexableChunk chunk,
            String chunkingVersion,
            float[] embedding
    ) {
        Objects.requireNonNull(embedding, "向量不能为空");
        String retrievalTextSha = EmbeddingTextFormatter.retrievalTextSha256(chunk.content(), chunk.retrievalText());
        String sql = """
                INSERT INTO retrieval_index_entry (
                    id, run_id, profile_id, chunk_id, source_version,
                    chunking_version, content_checksum, retrieval_text_sha256, embedding,
                    doc_family_id, doc_version, applicable_cohorts, effective_status, embedding_1024
                )
                SELECT ?, ?, ?, c.id, ?, ?, ?, ?, CAST(? AS vector),
                       c.doc_family_id, c.doc_version, c.applicable_cohorts, c.effective_status, CAST(? AS vector(1024))
                FROM knowledge_chunk c WHERE c.id = ?
                ON CONFLICT (profile_id, chunk_id, chunking_version) DO NOTHING
                """;
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setObject(1, UUID.randomUUID());
            statement.setObject(2, runId);
            statement.setString(3, profileId);
            statement.setString(4, chunk.sourceVersion());
            statement.setString(5, chunkingVersion);
            statement.setString(6, chunk.contentChecksum());
            statement.setString(7, retrievalTextSha);
            // 同步填充 HNSW 定维列，异维 profile 仍沿用原通用向量列。
            String vector = toVectorLiteral(embedding);
            statement.setString(8, vector);
            statement.setString(9, embedding.length == 1024 ? vector : null);
            statement.setObject(10, chunk.chunkId());
            if (statement.executeUpdate() == 1) {
                return true;
            }
        } catch (SQLException exception) {
            throw new IllegalStateException("无法写入索引条目", exception);
        }
        // 重跑可以跳过完全相同的条目；同 ID 内容或摘要若变化，必须新切分版本重建。
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement("""
                     SELECT e.source_version, e.content_checksum, e.retrieval_text_sha256, r.status, r.id AS run_id
                     FROM retrieval_index_entry e JOIN retrieval_index_run r ON r.id = e.run_id
                     WHERE e.profile_id = ? AND e.chunk_id = ? AND e.chunking_version = ?
                     """)) {
            statement.setString(1, profileId);
            statement.setObject(2, chunk.chunkId());
            statement.setString(3, chunkingVersion);
            try (ResultSet result = statement.executeQuery()) {
                if (result.next() && chunk.sourceVersion().equals(result.getString(1))
                        && chunk.contentChecksum().equals(result.getString(2).stripTrailing())) {
                    String rawExistingSha = result.getString(3);
                    String existingSha = rawExistingSha == null || rawExistingSha.isBlank()
                            ? null
                            : rawExistingSha.stripTrailing();
                    if (Objects.equals(retrievalTextSha, existingSha)) {
                        // 另一轮仍在运行时，它的条目可能随失败回滚，不能视为本轮已完成。
                        if ("COMPLETED".equals(result.getString("status"))
                                || runId.equals(result.getObject("run_id", UUID.class))) {
                            return false;
                        }
                        throw new IllegalStateException("片段正在由另一轮索引写入，请待其结束后重试");
                    }
                }
            }
            throw new IllegalStateException("同一 profile/切分版本的片段内容已变化（或检索摘要已更新），请新建切分版本");
        } catch (SQLException exception) {
            throw new IllegalStateException("无法核对重复索引条目", exception);
        }
    }

    @Override
    public void completeRun(UUID runId, int indexedEntries) {
        finishRun(runId, "COMPLETED", indexedEntries);
    }

    @Override
    public void completeRunAndActivateSources(
            UUID runId, String profileId, String chunkingVersion, Collection<UUID> indexingSourceIds,
            boolean archivePreviousInScope, int indexedEntries) {
        UUID[] sourceIds = new LinkedHashSet<>(indexingSourceIds).toArray(UUID[]::new);
        if (noticeSource != null && (!archivePreviousInScope || !List.of(sourceIds).equals(List.of(noticeSource)))) {
            throw new IllegalStateException("选课通知只能激活本次审核的唯一来源");
        }
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try {
                if (sourceIds.length > 0) {
                    requireActiveProfileForActivation(connection, profileId);
                    Array ids = connection.createArrayOf("uuid", sourceIds);
                    try {
                        List<UUID> previous = lockActivationSources(connection, ids, archivePreviousInScope);
                        if (archivePreviousInScope && sourceIds.length > 1) {
                            rejectDuplicateScopeTargets(connection, ids);
                        }
                        verifyActivationCoverage(connection, ids, sourceIds.length, runId, profileId, chunkingVersion);
                        activateSources(connection, ids, archivePreviousInScope, profileId, chunkingVersion);
                        if (activateNotice != null) {
                            activateNotice.execute(connection);
                            ReviewedKnowledgePublisher.requireNoticeSupersession(connection, previous);
                        }
                    } finally {
                        ids.free();
                    }
                }
                try (PreparedStatement statement = connection.prepareStatement("""
                        UPDATE retrieval_index_run
                        SET status = 'COMPLETED', finished_at = CURRENT_TIMESTAMP, indexed_entries = ?
                        WHERE id = ? AND profile_id = ? AND chunking_version = ? AND status = 'RUNNING'
                        """)) {
                    statement.setInt(1, indexedEntries);
                    statement.setObject(2, runId);
                    statement.setString(3, profileId);
                    statement.setString(4, chunkingVersion);
                    if (statement.executeUpdate() != 1) {
                        throw new IllegalStateException("索引运行状态或版本已变化，无法激活资料");
                    }
                }
                connection.commit();
            } catch (RuntimeException | SQLException exception) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackFailure) {
                    exception.addSuppressed(rollbackFailure);
                }
                throw exception;
            }
        } catch (SQLException exception) {
            throw new IllegalStateException("无法原子完成索引并激活资料", exception);
        }
    }

    private static void requireActiveProfileForActivation(Connection connection, String profileId) throws SQLException {
        // 锁定并核实目标 profile 为 ACTIVE，防止 BUILDING/RETIRED 索引翻牌并归档线上旧版。
        try (PreparedStatement statement = connection.prepareStatement(
                "SELECT status FROM embedding_profile WHERE profile_id = ? FOR SHARE")) {
            statement.setString(1, profileId);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next() || !"ACTIVE".equals(result.getString("status"))) {
                    throw new IllegalStateException("仅允许在 ACTIVE profile 上原子激活待发布资料：" + profileId);
                }
            }
        }
    }

    private static void rejectDuplicateScopeTargets(Connection connection, Array ids) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT 1 FROM knowledge_source
                WHERE id = ANY (?)
                GROUP BY document_family, knowledge_scope
                HAVING COUNT(*) > 1
                LIMIT 1
                """)) {
            statement.setArray(1, ids);
            try (ResultSet result = statement.executeQuery()) {
                if (result.next()) {
                    throw new IllegalStateException("同一资料族与知识范围存在多个待激活版本，禁止同时翻牌");
                }
            }
        }
    }

    private List<UUID> lockActivationSources(Connection connection, Array ids, boolean archivePreviousInScope)
            throws SQLException {
        // 两轮替换可能涉及不同待发布 ID；按同一顺序锁住同范围来源，避免并发翻牌互相漏归档。
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT source.id, source.publication_status, source.document_family, source.knowledge_scope
                FROM knowledge_source source
                WHERE source.id = ANY (?) OR (? AND EXISTS (
                    SELECT 1 FROM knowledge_source target
                    WHERE target.id = ANY (?)
                      AND target.document_family = source.document_family
                      AND target.knowledge_scope = source.knowledge_scope
                ))
                ORDER BY source.id
                FOR UPDATE OF source
                """)) {
            statement.setArray(1, ids);
            statement.setBoolean(2, archivePreviousInScope);
            statement.setArray(3, ids);
            List<UUID> previous = new ArrayList<>();
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    boolean course = "OFFICIAL_NOTICE".equals(rows.getString(3))
                            && "COURSE_SELECTION_NOTICES".equals(rows.getString(4));
                    if (course && activateNotice == null) {
                        throw new IllegalStateException("选课通知须经审核事务激活，不能由通用索引任务发布");
                    }
                    if (activateNotice != null && !course) {
                        throw new IllegalStateException("通知激活范围已变化");
                    }
                    if ("PUBLISHED".equals(rows.getString(2))) {
                        previous.add(rows.getObject(1, UUID.class));
                    }
                }
            }
            return previous;
        }
    }

    private static void verifyActivationCoverage(
            Connection connection, Array ids, int sourceCount, UUID runId, String profileId, String chunkingVersion)
            throws SQLException {
        // 模型调用期间可能重审资料；以当前片段和来源版本核对，并排除其他运行的半成品。
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT COUNT(*) FROM knowledge_source source
                WHERE source.id = ANY (?)
                  AND source.publication_status = 'INDEXING'
                  AND source.target_visibility_scope = 'STUDENT_VISIBLE'
                  AND source.sharing_rights_confirmed
                  AND EXISTS (SELECT 1 FROM knowledge_chunk c WHERE c.source_id = source.id)
                  AND NOT EXISTS (
                      SELECT 1 FROM knowledge_chunk c
                      WHERE c.source_id = source.id AND NOT EXISTS (
                          SELECT 1 FROM retrieval_index_entry e
                          JOIN retrieval_index_run r ON r.id = e.run_id
                          WHERE e.chunk_id = c.id AND e.profile_id = ? AND e.chunking_version = ?
                            AND e.source_version = source.source_version
                            AND e.content_checksum = c.content_checksum AND e.embedding IS NOT NULL
                            AND r.profile_id = e.profile_id AND r.chunking_version = e.chunking_version
                            AND (r.status = 'COMPLETED' OR (r.id = ? AND r.status = 'RUNNING'))
                      )
                  )
                """)) {
            statement.setArray(1, ids);
            statement.setString(2, profileId);
            statement.setString(3, chunkingVersion);
            statement.setObject(4, runId);
            try (ResultSet result = statement.executeQuery()) {
                if (!result.next() || result.getLong(1) != sourceCount) {
                    throw new IllegalStateException("待发布资料状态已变化或索引覆盖不完整");
                }
            }
        }
    }

    private static void activateSources(
            Connection connection, Array ids, boolean archivePreviousInScope,
            String profileId, String chunkingVersion) throws SQLException {
        if (archivePreviousInScope) {
            try (PreparedStatement archiveStatement = connection.prepareStatement("""
                    WITH archived AS (
                        UPDATE knowledge_source source
                        SET publication_status = 'ARCHIVED', visibility_scope = 'INTERNAL_ONLY',
                            effective_status = 'SUPERSEDED', updated_at = CURRENT_TIMESTAMP
                        WHERE source.publication_status = 'PUBLISHED' AND NOT (source.id = ANY (?))
                          AND EXISTS (
                              SELECT 1 FROM knowledge_source target
                              WHERE target.id = ANY (?)
                                AND target.document_family = source.document_family
                                AND target.knowledge_scope = source.knowledge_scope
                          )
                        RETURNING id
                    ), archived_chunks AS (
                        UPDATE knowledge_chunk chunk
                        SET effective_status = 'SUPERSEDED'
                        FROM archived source WHERE chunk.source_id = source.id
                        RETURNING chunk.id
                    )
                    UPDATE retrieval_index_entry entry
                    SET effective_status = 'SUPERSEDED'
                    FROM archived_chunks chunk WHERE entry.chunk_id = chunk.id
                    """)) {
                archiveStatement.setArray(1, ids);
                archiveStatement.setArray(2, ids);
                archiveStatement.executeUpdate();
            }
        }
        // 只激活本轮已完成核验的 profile/切分版本且校验和匹配的索引条目，避免旧版本残留条目被误激活。
        try (PreparedStatement activateStatement = connection.prepareStatement("""
                WITH activated AS (
                    UPDATE knowledge_source
                    SET publication_status = 'PUBLISHED', visibility_scope = target_visibility_scope,
                        effective_status = CASE
                            WHEN target_visibility_scope = 'STUDENT_VISIBLE' AND sharing_rights_confirmed THEN 'ACTIVE'
                            ELSE 'DRAFT'
                        END,
                        published_at = COALESCE(published_at, CURRENT_TIMESTAMP), updated_at = CURRENT_TIMESTAMP
                    WHERE id = ANY (?) AND publication_status = 'INDEXING'
                    RETURNING id, effective_status
                ), activated_chunks AS (
                    UPDATE knowledge_chunk chunk
                    SET effective_status = source.effective_status
                    FROM activated source WHERE chunk.source_id = source.id
                    RETURNING chunk.id, chunk.effective_status, chunk.content_checksum
                )
                UPDATE retrieval_index_entry entry
                SET effective_status = chunk.effective_status
                FROM activated_chunks chunk
                WHERE entry.chunk_id = chunk.id
                  AND entry.profile_id = ?
                  AND entry.chunking_version = ?
                  AND entry.content_checksum = chunk.content_checksum
                """)) {
            activateStatement.setArray(1, ids);
            activateStatement.setString(2, profileId);
            activateStatement.setString(3, chunkingVersion);
            activateStatement.executeUpdate();
        }
    }

    @Override
    public void failRun(UUID runId) {
        // 同一事务内删除本轮半成品并标记失败，不能让失败运行留下可召回新条目。
        try (Connection connection = dataSource.getConnection()) {
            connection.setAutoCommit(false);
            try (PreparedStatement delete = connection.prepareStatement(
                    "DELETE FROM retrieval_index_entry WHERE run_id = ?");
                 PreparedStatement update = connection.prepareStatement("""
                         UPDATE retrieval_index_run SET status = 'FAILED', finished_at = CURRENT_TIMESTAMP,
                         indexed_entries = 0 WHERE id = ? AND status = 'RUNNING'
                         """)) {
                // 遇到提交结果不明确的连接异常时，禁止清理实际已完成运行的条目。
                update.setObject(1, runId);
                if (update.executeUpdate() == 1) {
                    delete.setObject(1, runId);
                    delete.executeUpdate();
                }
                connection.commit();
            } catch (RuntimeException | SQLException exception) {
                connection.rollback();
                throw exception;
            }
        } catch (SQLException exception) {
            throw new IllegalStateException("无法清理失败索引运行", exception);
        }
    }

    @Override
    public List<IndexableChunk> listChunksWithSourceState() {
        String sql = """
                SELECT chunk.id AS chunk_id, chunk.content, chunk.content_checksum,
                       source.id AS source_id, source.source_version, source.publication_status,
                       source.visibility_scope, source.sharing_rights_confirmed, source.knowledge_scope,
                       source.target_visibility_scope, source.title AS source_title, source.applicable_cohorts,
                       chunk.hierarchy_path, chunk.section_title, chunk.retrieval_text
                FROM knowledge_chunk chunk
                JOIN knowledge_source source ON source.id = chunk.source_id
                %s
                ORDER BY source.id, chunk.chunk_index, chunk.id
                """.formatted(noticeSource == null ? "" : "WHERE source.id = ? AND source.publication_status = 'INDEXING'");
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            if (noticeSource != null) statement.setObject(1, noticeSource);
            try (ResultSet result = statement.executeQuery()) {
                List<IndexableChunk> chunks = new ArrayList<>();
                while (result.next()) {
                    chunks.add(new IndexableChunk(
                            result.getObject("chunk_id", UUID.class),
                            result.getString("content"),
                            result.getString("content_checksum"),
                            result.getString("source_version"),
                            new SourceEligibilitySnapshot(
                                    result.getObject("source_id", UUID.class),
                                    result.getString("publication_status"),
                                    result.getString("visibility_scope"),
                                    result.getBoolean("sharing_rights_confirmed"),
                                    // 来源的"替代"语义由 publication_status=ARCHIVED 表达（无独立列）；
                                    // 时态窗口属于通知表，来源层不设有效期，故此处传 null。
                                    false,
                                    result.getString("knowledge_scope"),
                                    null,
                                    null
                            ),
                            result.getString("target_visibility_scope"),
                            result.getString("source_title"),
                            readApplicableCohorts(result),
                            result.getString("hierarchy_path"),
                            result.getString("section_title"),
                            result.getString("retrieval_text")
                    ));
                }
                return List.copyOf(chunks);
            }
        } catch (SQLException exception) {
            throw new IllegalStateException("无法读取待索引片段", exception);
        }
    }

    private static List<String> readApplicableCohorts(ResultSet result) throws SQLException {
        Array cohorts = result.getArray("applicable_cohorts");
        if (cohorts == null) {
            return null;
        }
        try {
            Object raw = cohorts.getArray();
            if (raw instanceof Object[] array) {
                return Arrays.stream(array)
                        .filter(Objects::nonNull)
                        .map(Object::toString)
                        .toList();
            }
            return List.of();
        } finally {
            cohorts.free();
        }
    }

    private void finishRun(UUID runId, String status, int indexedEntries) {
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement("""
                     UPDATE retrieval_index_run
                     SET status = ?, finished_at = CURRENT_TIMESTAMP, indexed_entries = ?
                     WHERE id = ?
                     """)) {
            statement.setString(1, status);
            statement.setInt(2, indexedEntries);
            statement.setObject(3, runId);
            statement.executeUpdate();
        } catch (SQLException exception) {
            throw new IllegalStateException("无法更新索引运行状态", exception);
        }
    }

    private static String toVectorLiteral(float[] embedding) {
        StringBuilder builder = new StringBuilder("[");
        for (int i = 0; i < embedding.length; i++) {
            if (i > 0) {
                builder.append(',');
            }
            builder.append(embedding[i]);
        }
        return builder.append(']').toString();
    }
}
