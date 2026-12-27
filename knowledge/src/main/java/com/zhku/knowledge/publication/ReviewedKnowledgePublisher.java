package com.zhku.knowledge.publication;

import javax.sql.DataSource;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HexFormat;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.UUID;

/**
 * 将人工审核资料写入知识库，并提供开发阶段的关键词检索。
 *
 * <p>这里刻意不接入嵌入模型或通用 Agent：先证明“审核状态—片段—出处”的数据链正确，再进入 RAG 阶段。</p>
 */
public final class ReviewedKnowledgePublisher {

    private final DataSource dataSource;

    public ReviewedKnowledgePublisher(DataSource dataSource) {
        this.dataSource = Objects.requireNonNull(dataSource, "数据源不能为空");
    }

    /**
     * 在同一事务中发布来源与片段。
     *
     * <p>若任一片段写入失败，整个事务回滚，避免来源显示为已发布却没有完整引用片段。</p>
     */
    public void publish(ReviewedKnowledgePublication publication) {
        publishInScope(publication, "LEGACY", "LEGACY", PublicationMode.IMMEDIATE, ignored -> null);
    }

    /**
     * 用同一资料族、知识范围内的新版本替换旧版本。
     *
     * <p>归档旧来源和写入新版共用一个事务，发布失败时旧知识仍保持可检索。</p>
     */
    public void publishReplacingScope(
            ReviewedKnowledgePublication publication,
            String documentFamily,
            String knowledgeScope
    ) {
        publishInScope(
                publication,
                requireScopeText(documentFamily, "资料族不能为空"),
                requireScopeText(knowledgeScope, "知识范围不能为空"),
                PublicationMode.REPLACE,
                ignored -> null
        );
    }

    /**
     * 在范围替换事务内追加暂存区状态变更，避免发布器与治理仓储各自提交。
     */
    public <T> T publishReplacingScope(
            ReviewedKnowledgePublication publication,
            String documentFamily,
            String knowledgeScope,
            PublicationTransactionWork<T> afterPublication
    ) {
        return publishInScope(
                publication,
                requireScopeText(documentFamily, "资料族不能为空"),
                requireScopeText(knowledgeScope, "知识范围不能为空"),
                PublicationMode.REPLACE,
                Objects.requireNonNull(afterPublication, "事务回调不能为空")
        );
    }

    public void publishAsIndexing(
            ReviewedKnowledgePublication publication, String documentFamily, String knowledgeScope) {
        publishAsIndexing(publication, documentFamily, knowledgeScope, ignored -> null);
    }

    public <T> T publishAsIndexing(
            ReviewedKnowledgePublication publication, String documentFamily, String knowledgeScope,
            PublicationTransactionWork<T> afterPublication) {
        return publishInScope(
                publication,
                requireScopeText(documentFamily, "资料族不能为空"),
                requireScopeText(knowledgeScope, "知识范围不能为空"),
                PublicationMode.STAGE,
                Objects.requireNonNull(afterPublication, "事务回调不能为空")
        );
    }

    private enum PublicationMode { IMMEDIATE, REPLACE, STAGE }

    private <T> T publishInScope(
            ReviewedKnowledgePublication publication,
            String documentFamily,
            String knowledgeScope,
            PublicationMode mode,
            PublicationTransactionWork<T> afterPublication
    ) {
        Objects.requireNonNull(publication, "发布资料不能为空");
        publication.requireApproved();

        try (Connection connection = dataSource.getConnection()) {
            boolean originalAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                List<UUID> archivedNoticeSources = List.of();
                if (mode == PublicationMode.REPLACE) {
                    archivedNoticeSources = archivePublishedScope(
                            connection,
                            publication.sourceId(),
                            documentFamily,
                            knowledgeScope
                    );
                }
                boolean staging = mode == PublicationMode.STAGE;
                upsertSource(connection, publication, documentFamily, knowledgeScope, staging);
                if (staging) {
                    deleteOmittedStagedChunks(connection, publication);
                }
                for (ReviewedKnowledgeChunk chunk : publication.chunks().stream()
                        .sorted(Comparator.comparingInt(
                                ReviewedKnowledgeChunk::chunkIndex
                        ))
                        .toList()) {
                    upsertChunk(connection, publication.sourceId(), chunk,
                            staging ? documentFamily.toLowerCase(Locale.ROOT) : null,
                            publication.sourceVersion());
                }
                T result = afterPublication.execute(connection);
                requireNoticeSupersession(connection, archivedNoticeSources);
                connection.commit();
                return result;
            } catch (SQLException | RuntimeException exception) {
                connection.rollback();
                throw exception;
            } finally {
                connection.setAutoCommit(originalAutoCommit);
            }
        } catch (SQLException exception) {
            throw new IllegalStateException("无法发布已审核知识资料", exception);
        }
    }

    @FunctionalInterface
    public interface PublicationTransactionWork<T> {
        T execute(Connection connection) throws SQLException;
    }

    /**
     * 仅从当前已发布资料中按关键词返回片段。
     *
     * <p>这是首个数据闭环的可验证检索，不替代后续的语义检索；小规模资料使用它能避免过早引入模型依赖。</p>
     */
    public List<PublishedKnowledgeChunk> searchPublished(String keyword) {
        return search(keyword, false);
    }

    /**
     * 面向未来学生接口的检索边界。
     *
     * <p>不能复用本地验证检索：PUBLISHED 的内部资料尚未自动获得学生公开资格。</p>
     */
    public List<PublishedKnowledgeChunk> searchStudentVisiblePublished(
            String keyword
    ) {
        return search(keyword, true);
    }

    private List<PublishedKnowledgeChunk> search(
            String keyword,
            boolean studentVisibleOnly
    ) {
        String normalizedKeyword = requireKeyword(keyword);
        String pattern = "%" + escapeLike(normalizedKeyword) + "%";
        String studentVisibilityCondition = studentVisibleOnly
                ? """
                  AND source.visibility_scope = 'STUDENT_VISIBLE'
                  AND source.sharing_rights_confirmed = TRUE
                  """
                : "";
        String sql = """
                SELECT source.id, source.title, chunk.source_locator,
                       chunk.page_number, chunk.content
                FROM knowledge_chunk chunk
                JOIN knowledge_source source ON source.id = chunk.source_id
                WHERE source.publication_status = 'PUBLISHED'
                """ + studentVisibilityCondition + """
                  AND (chunk.content ILIKE ? ESCAPE '\\'
                       OR chunk.section_title ILIKE ? ESCAPE '\\')
                ORDER BY source.published_at DESC, chunk.chunk_index ASC
                """;

        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setString(1, pattern);
            statement.setString(2, pattern);
            try (ResultSet result = statement.executeQuery()) {
                List<PublishedKnowledgeChunk> chunks = new ArrayList<>();
                while (result.next()) {
                    chunks.add(new PublishedKnowledgeChunk(
                            result.getObject(1, UUID.class),
                            result.getString(2),
                            result.getString(3),
                            result.getInt(4),
                            result.getString(5)
                    ));
                }
                return List.copyOf(chunks);
            }
        } catch (SQLException exception) {
            throw new IllegalStateException("无法检索已发布知识片段", exception);
        }
    }

    private void upsertSource(
            Connection connection,
            ReviewedKnowledgePublication publication,
            String documentFamily,
            String knowledgeScope,
            boolean staging
    ) throws SQLException {
        // 预发布必须使用新版本身份，避免重试把已上线或已归档的同 ID 资料原地覆盖或重新激活。
        String stagedColumns = staging ? ", target_visibility_scope, effective_status, doc_family_id, doc_version" : "";
        String stagedValues = staging ? ", ?, 'DRAFT', ?, ?" : "";
        String stagedUpdates = staging ? """
                , target_visibility_scope = EXCLUDED.target_visibility_scope,
                  effective_status = EXCLUDED.effective_status,
                  doc_family_id = EXCLUDED.doc_family_id, doc_version = EXCLUDED.doc_version
                WHERE knowledge_source.publication_status NOT IN ('PUBLISHED', 'ARCHIVED')
                """ : "";
        String sql = """
                INSERT INTO knowledge_source (
                    id, title, source_type, source_url, source_version,
                    publication_status, published_at, content_checksum,
                    visibility_scope, publication_scope, review_notice,
                    sharing_rights_confirmed, document_family, knowledge_scope%s
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?%s)
                ON CONFLICT (id) DO UPDATE SET
                    title = EXCLUDED.title,
                    source_type = EXCLUDED.source_type,
                    source_url = EXCLUDED.source_url,
                    source_version = EXCLUDED.source_version,
                    publication_status = EXCLUDED.publication_status,
                    published_at = EXCLUDED.published_at,
                    content_checksum = EXCLUDED.content_checksum,
                    visibility_scope = EXCLUDED.visibility_scope,
                    publication_scope = EXCLUDED.publication_scope,
                    review_notice = EXCLUDED.review_notice,
                    sharing_rights_confirmed = EXCLUDED.sharing_rights_confirmed,
                    document_family = EXCLUDED.document_family,
                    knowledge_scope = EXCLUDED.knowledge_scope,
                    updated_at = CURRENT_TIMESTAMP%s
                """.formatted(stagedColumns, stagedValues, stagedUpdates);
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setObject(1, publication.sourceId());
            statement.setString(2, publication.sourceTitle());
            statement.setString(3, publication.sourceType());
            statement.setString(4, publication.sourceUrl());
            statement.setString(5, publication.sourceVersion());
            statement.setString(6, staging ? "INDEXING" : "PUBLISHED");
            // PostgreSQL JDBC 不会推断 Instant 的 SQL 类型，显式转为时间戳才能稳定写入 TIMESTAMPTZ。
            statement.setTimestamp(7, staging ? null : Timestamp.from(publication.reviewedAt()));
            statement.setString(8, checksumOfPublication(publication));
            String targetVisibility = publication.studentVisible() ? "STUDENT_VISIBLE" : "INTERNAL_ONLY";
            statement.setString(9, staging ? "INTERNAL_ONLY" : targetVisibility);
            statement.setString(10, publication.publicationScope());
            statement.setString(11, publication.reviewNotice());
            statement.setBoolean(12, publication.sharingRightsConfirmed());
            statement.setString(13, documentFamily);
            statement.setString(14, knowledgeScope);
            if (staging) {
                statement.setString(15, targetVisibility);
                statement.setString(16, documentFamily.toLowerCase(Locale.ROOT));
                statement.setString(17, publication.sourceVersion());
            }
            if (statement.executeUpdate() != 1) {
                throw new IllegalStateException("来源已发布或已归档，请使用新来源 ID 暂存新版本");
            }
        }
    }

    private static List<UUID> archivePublishedScope(
            Connection connection,
            UUID replacementSourceId,
            String documentFamily,
            String knowledgeScope
    ) throws SQLException {
        boolean courseNotices = "OFFICIAL_NOTICE".equals(documentFamily)
                && "COURSE_SELECTION_NOTICES".equals(knowledgeScope);
        try (PreparedStatement statement = connection.prepareStatement("""
                UPDATE knowledge_source
                SET publication_status = 'ARCHIVED',
                    visibility_scope = 'INTERNAL_ONLY',
                    updated_at = CURRENT_TIMESTAMP
                WHERE document_family = ?
                  AND knowledge_scope = ?
                  AND publication_status = 'PUBLISHED'
                  AND id <> ?
                """ + (courseNotices ? " RETURNING id" : ""))) {
            statement.setString(1, documentFamily);
            statement.setString(2, knowledgeScope);
            statement.setObject(3, replacementSourceId);
            if (!courseNotices) {
                statement.executeUpdate();
                return List.of();
            }
            List<UUID> archived = new ArrayList<>();
            try (ResultSet rows = statement.executeQuery()) {
                while (rows.next()) {
                    archived.add(rows.getObject(1, UUID.class));
                }
            }
            return archived;
        }
    }

    // 普通归档只区分资料族和知识范围。等通知回调完成后，仅核对本事务归档的来源，
    // 避免把其他学期尚未到期的通知连同投稿提前归档。拒绝时由外层统一回滚。
    private static void requireNoticeSupersession(Connection connection, List<UUID> archived) throws SQLException {
        if (archived.isEmpty()) {
            return;
        }
        var ids = connection.createArrayOf("uuid", archived.toArray(UUID[]::new));
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT 1 FROM official_notice
                WHERE source_id = ANY (?) AND lifecycle_status = 'PUBLISHED'
                  AND valid_to > CURRENT_TIMESTAMP
                LIMIT 1
                """)) {
            statement.setArray(1, ids);
            try (ResultSet rows = statement.executeQuery()) {
                if (rows.next()) {
                    throw new IllegalArgumentException("不能归档尚未到期且未被替代的选课通知，请核对学期");
                }
            }
        } finally {
            ids.free();
        }
    }

    private static void deleteOmittedStagedChunks(
            Connection connection, ReviewedKnowledgePublication publication) throws SQLException {
        // 暂存重试以本次审核的片段清单为准；若旧片段已有索引引用，外键阻止覆盖历史。
        var retainedIndices = connection.createArrayOf("integer", publication.chunks().stream()
                .map(ReviewedKnowledgeChunk::chunkIndex).toArray(Integer[]::new));
        try (PreparedStatement statement = connection.prepareStatement("""
                DELETE FROM knowledge_chunk WHERE source_id = ? AND NOT (chunk_index = ANY (?))
                """)) {
            statement.setObject(1, publication.sourceId());
            statement.setArray(2, retainedIndices);
            statement.executeUpdate();
        } finally {
            retainedIndices.free();
        }
    }

    private void upsertChunk(
            Connection connection,
            UUID sourceId,
            ReviewedKnowledgeChunk chunk,
            String stagedDocumentFamily,
            String sourceVersion
    ) throws SQLException {
        boolean staging = stagedDocumentFamily != null;
        String sql = """
                INSERT INTO knowledge_chunk (
                    id, source_id, chunk_index, section_title,
                    source_locator, page_number, content, content_checksum%s
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?%s)
                ON CONFLICT (source_id, chunk_index) DO UPDATE SET
                    section_title = EXCLUDED.section_title,
                    source_locator = EXCLUDED.source_locator,
                    page_number = EXCLUDED.page_number,
                    content = EXCLUDED.content,
                    content_checksum = EXCLUDED.content_checksum%s
                """.formatted(
                staging ? ", doc_family_id, doc_version, effective_status" : "",
                staging ? ", ?, ?, 'DRAFT'" : "",
                staging ? """
                        , doc_family_id = EXCLUDED.doc_family_id,
                          doc_version = EXCLUDED.doc_version, effective_status = EXCLUDED.effective_status
                        """ : "");
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setObject(1, stableChunkId(sourceId, chunk.chunkIndex()));
            statement.setObject(2, sourceId);
            statement.setInt(3, chunk.chunkIndex());
            statement.setString(4, chunk.sectionTitle());
            statement.setString(5, chunk.sourceLocator());
            statement.setInt(6, chunk.pageNumber());
            statement.setString(7, chunk.content());
            statement.setString(8, sha256(chunk.content()));
            if (staging) {
                statement.setString(9, stagedDocumentFamily);
                statement.setString(10, sourceVersion);
            }
            statement.executeUpdate();
        }
    }

    private static String requireKeyword(String keyword) {
        Objects.requireNonNull(keyword, "检索关键词不能为空");
        String normalized = keyword.strip();
        if (normalized.isEmpty()) {
            throw new IllegalArgumentException("检索关键词不能为空");
        }
        return normalized;
    }

    private static String requireScopeText(String value, String message) {
        Objects.requireNonNull(value, message);
        String normalized = value.strip();
        if (normalized.isEmpty()) {
            throw new IllegalArgumentException(message);
        }
        return normalized;
    }

    private static String escapeLike(String keyword) {
        return keyword.replace("\\", "\\\\")
                .replace("%", "\\%")
                .replace("_", "\\_");
    }

    private static UUID stableChunkId(UUID sourceId, int chunkIndex) {
        String identity = sourceId + ":" + chunkIndex;
        return UUID.nameUUIDFromBytes(identity.getBytes(StandardCharsets.UTF_8));
    }

    private static String checksumOfPublication(
            ReviewedKnowledgePublication publication
    ) {
        String canonicalContent = publication.chunks().stream()
                .sorted(Comparator.comparingInt(ReviewedKnowledgeChunk::chunkIndex))
                .map(chunk -> chunk.chunkIndex() + "\n" + chunk.content())
                .reduce("", (left, right) -> left + right + "\n");
        return sha256(canonicalContent);
    }

    private static String sha256(String value) {
        try {
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            return HexFormat.of().formatHex(
                    digest.digest(value.getBytes(StandardCharsets.UTF_8))
            ).toUpperCase();
        } catch (NoSuchAlgorithmException exception) {
            throw new IllegalStateException("当前 Java 环境不支持 SHA-256", exception);
        }
    }
}
