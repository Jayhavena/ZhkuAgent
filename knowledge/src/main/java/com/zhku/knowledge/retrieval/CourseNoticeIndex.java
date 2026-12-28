package com.zhku.knowledge.retrieval;

import com.zhku.knowledge.publication.ReviewedKnowledgePublisher.PublicationTransactionWork;
import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.SQLException;
import java.time.Clock;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;

/** 每次只处理一个已审核来源。索引失败保留内部草稿，不允许通用索引任务代为公开。 */
public record CourseNoticeIndex(DataSource dataSource, EmbeddingProfile profile, String chunkingVersion,
                                EmbeddingClient client) {
    public CourseNoticeIndex {
        Objects.requireNonNull(dataSource);
        Objects.requireNonNull(profile);
        Objects.requireNonNull(client);
        if (chunkingVersion == null || chunkingVersion.isBlank()) throw new IllegalArgumentException("缺少切分版本");
    }

    public static final String FAMILY = "course_selection_fulltime_undergraduate";

    /** 只支持经审核的单一年级全日制本科生，不把自由文本和多对象通知默认为 ALL。 */
    public static Void stageAudience(Connection connection, UUID source, String scope) throws SQLException {
        if (!scope.matches("20[0-9]{2}级全日制本科生")) {
            throw new IllegalArgumentException("暂仅支持单一年级全日制本科生，请核实通知适用范围");
        }
        try (var statement = connection.prepareStatement("""
                WITH target AS (
                    UPDATE knowledge_source
                    SET applicable_cohorts = ARRAY[CAST(? AS text)], doc_family_id = ?
                    WHERE id = ? AND publication_status = 'INDEXING' AND publication_scope = ?
                    RETURNING id, applicable_cohorts, doc_family_id
                )
                UPDATE knowledge_chunk chunk
                SET applicable_cohorts = target.applicable_cohorts, doc_family_id = target.doc_family_id
                FROM target WHERE chunk.source_id = target.id
                """)) {
            statement.setString(1, scope.substring(0, 4));
            statement.setString(2, FAMILY);
            statement.setObject(3, source);
            statement.setString(4, scope);
            if (statement.executeUpdate() == 0) throw new IllegalStateException("无法暂存通知适用范围");
        }
        return null;
    }

    public <T> T activate(UUID source, PublicationTransactionWork<T> finish) {
        Objects.requireNonNull(source);
        Objects.requireNonNull(finish);
        var result = new AtomicReference<T>();
        var repository = new JdbcRetrievalIndexRepository(dataSource, source, connection -> {
            result.set(Objects.requireNonNull(finish.execute(connection)));
            return null;
        });
        if (profile.status() != ProfileStatus.ACTIVE
                || repository.findProfile(profile.profileId()).filter(profile::equals).isEmpty()) {
            throw new IllegalStateException("选课通知索引配置与在用向量空间不符");
        }
        new RetrievalIndexingService(repository, client, new RetrievalEligibilityFilter(Clock.systemUTC()))
                .indexAndActivatePendingSources(profile.profileId(), chunkingVersion, "COURSE_SELECTION_NOTICES", true);
        return Objects.requireNonNull(result.get(), "索引事务未执行通知发布");
    }
}
