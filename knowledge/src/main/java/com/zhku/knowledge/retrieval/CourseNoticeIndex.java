package com.zhku.knowledge.retrieval;

import com.zhku.knowledge.publication.ReviewedKnowledgePublisher.PublicationTransactionWork;
import com.zhku.knowledge.governance.KnowledgeCandidate;
import com.zhku.knowledge.governance.KnowledgeSubmission;
import com.zhku.knowledge.notice.NoticePublicationCommand;
import java.util.List;
import java.util.stream.Collectors;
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

    public static final String SCOPED = com.zhku.knowledge.notice.NoticeQuery.PREFIX;

    public static Void stageFacts(Connection connection, UUID source, KnowledgeSubmission submission,
                                  List<KnowledgeCandidate> approved, NoticePublicationCommand command) throws SQLException {
        var facts = command.facts().stream().collect(Collectors.toMap(f -> f.scope().candidateId(), f -> f));
        if (!command.audience().equals(submission.applicableScope()) || facts.size() != approved.size()) {
            throw new IllegalArgumentException("通知声明的年级、通过片段与事实范围必须完整对应");
        }
        String family = SCOPED + command.academicTerm().value();
        try (var sourceUpdate = connection.prepareStatement("""
                UPDATE knowledge_source SET applicable_cohorts = ?, doc_family_id = ?
                WHERE id = ? AND publication_status = 'INDEXING' AND publication_scope = ?
                """);
             var chunkUpdate = connection.prepareStatement("""
                UPDATE knowledge_chunk SET applicable_cohorts = ?, doc_family_id = ?, notice_candidate_id = ?
                WHERE source_id = ? AND chunk_index = ? AND page_number = ? AND content = ?
                """)) {
            var years = connection.createArrayOf("text", command.cohorts().toArray());
            try {
                sourceUpdate.setArray(1, years);
                sourceUpdate.setString(2, family);
                sourceUpdate.setObject(3, source);
                sourceUpdate.setString(4, command.audience());
                if (sourceUpdate.executeUpdate() != 1) throw new IllegalStateException("通知暂存来源已变化");
            } finally {
                years.free();
            }
            var groups = new java.util.HashMap<UUID, java.util.List<java.util.Map.Entry<Integer, Integer>>>();
            for (int i = 0; i < approved.size(); i++) {
                var candidate = approved.get(i);
                var fact = facts.get(candidate.id());
                if (fact == null || !candidate.submissionId().equals(submission.id())
                        || candidate.startPageNumber() != candidate.endPageNumber()
                        || !candidate.rawText().contains(candidate.editedText())) {
                    throw new IllegalArgumentException("每条事实必须绑定本通知已通过的单页连续摘录");
                }
                if (fact.scope().continuation() != null) {
                    var cont = fact.scope().continuation();
                    groups.computeIfAbsent(cont.groupId(), ignored -> new java.util.ArrayList<>())
                            .add(java.util.Map.entry(cont.partIndex(), candidate.startPageNumber()));
                }
                var cohorts = connection.createArrayOf("text", fact.scope().cohorts().toArray());
                try {
                    chunkUpdate.setArray(1, cohorts);
                    chunkUpdate.setString(2, family + ":" + fact.scope().category() + ":" + fact.type());
                    chunkUpdate.setObject(3, candidate.id());
                    chunkUpdate.setObject(4, source);
                    chunkUpdate.setInt(5, i);
                    chunkUpdate.setInt(6, candidate.startPageNumber());
                    chunkUpdate.setString(7, candidate.editedText());
                    if (chunkUpdate.executeUpdate() != 1) throw new IllegalStateException("通知片段与审核证据不符");
                } finally {
                    cohorts.free();
                }
            }
            // 仅允许同一来源的严格相邻物理页组成跨页证据组，禁止跳页或同页冒充跨页。
            for (var entries : groups.values()) {
                entries.sort(java.util.Comparator.comparingInt(java.util.Map.Entry::getKey));
                for (int k = 1; k < entries.size(); k++) {
                    if (entries.get(k - 1).getValue() + 1 != entries.get(k).getValue()) {
                        throw new IllegalArgumentException("跨页证据组必须来自同一来源的相邻物理页");
                    }
                }
            }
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
