package com.zhku.knowledge.retrieval;

import com.zhku.knowledge.publication.ReviewedKnowledgePublisher.PublicationTransactionWork;
import javax.sql.DataSource;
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
