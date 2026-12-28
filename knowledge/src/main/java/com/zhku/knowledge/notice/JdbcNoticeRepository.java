package com.zhku.knowledge.notice;

import javax.sql.DataSource;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.HashMap;
import java.util.Objects;
import java.util.UUID;

/** PostgreSQL 通知仓储，发布替代与新版本写入共用一个事务。 */
public final class JdbcNoticeRepository implements NoticeRepository {

    private final DataSource dataSource;

    public JdbcNoticeRepository(DataSource dataSource) {
        this.dataSource = Objects.requireNonNull(dataSource, "数据源不能为空");
    }

    /**
     * 将一个审核完成的当前通知发布到其学期和类型范围。
     *
     * <p>先锁定并替代旧通知，再写入新版；若写入失败，事务回滚，旧通知不会变成无依据状态。</p>
     */
    public void publishReplacingScope(PublishedNotice notice) {
        Objects.requireNonNull(notice, "通知不能为空");
        try (Connection connection = dataSource.getConnection()) {
            boolean autoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                publishReplacingScope(connection, notice);
                connection.commit();
            } catch (SQLException | RuntimeException exception) {
                connection.rollback();
                throw exception;
            } finally {
                connection.setAutoCommit(autoCommit);
            }
        } catch (SQLException exception) {
            throw new IllegalStateException("无法发布当前通知", exception);
        }
    }

    /**
     * 复用资料发布器已经打开的事务写入通知。
     *
     * <p>调用方不得自行提交该连接；同一事务才能保证来源替代、通知替代和审核
     * 记录要么全部可见，要么全部回滚。</p>
     */
    public void publishReplacingScope(Connection connection, PublishedNotice notice)
            throws SQLException {
        Objects.requireNonNull(connection, "数据库连接不能为空");
        validatePublishedStudentVisibleNotice(notice);
        if (notice.officialSnapshot().origin().channel() == NoticeEvidenceChannel.USER_PROVIDED
                && !"zhkuagent_rulecheck_e2e".equals(connection.getCatalog())) {
            throw new IllegalArgumentException("用户材料仅限隔离验收库");
        }
        List<UUID> replacedIds = lockAndSupersedeCurrent(connection, notice);
        insertNotice(connection, notice);
        insertFacts(connection, notice);
        linkReplacedNotices(connection, replacedIds, notice.noticeId());
    }

    private static void validatePublishedStudentVisibleNotice(
            PublishedNotice notice
    ) {
        Objects.requireNonNull(notice, "通知不能为空");
        if (notice.status() != NoticeLifecycleStatus.PUBLISHED
                || !notice.studentVisible()
                || !notice.sharingRightsConfirmed()) {
            throw new IllegalArgumentException("发布通知必须已审核且学生可见");
        }
    }

    @Override
    public List<PublishedNotice> listNotices() {
        String sql = """
                SELECT notice.id, notice.source_id, source.title, source.source_version,
                       source.publication_scope, notice.academic_term, notice.notice_type,
                       notice.lifecycle_status, notice.valid_from, notice.valid_to,
                       notice.official_url, notice.evidence_channel, notice.issuing_unit,
                       notice.delivery_channel, notice.material_reference, notice.snapshot_storage_key,
                       notice.snapshot_checksum, notice.snapshot_captured_at,
                       notice.snapshot_media_type, notice.student_visible,
                       notice.sharing_rights_confirmed
                FROM official_notice notice
                JOIN knowledge_source source ON source.id = notice.source_id
                ORDER BY notice.created_at, notice.id
                """;
        try (Connection connection = dataSource.getConnection();
             PreparedStatement statement = connection.prepareStatement(sql);
             ResultSet result = statement.executeQuery()) {
            List<PublishedNotice> notices = new ArrayList<>();
            while (result.next()) {
                UUID noticeId = result.getObject("id", UUID.class);
                notices.add(new PublishedNotice(
                        noticeId,
                        result.getObject("source_id", UUID.class),
                        result.getString("title"),
                        result.getString("source_version"),
                        result.getString("publication_scope"),
                        new AcademicTerm(result.getString("academic_term")),
                        NoticeType.valueOf(result.getString("notice_type")),
                        NoticeLifecycleStatus.valueOf(
                                result.getString("lifecycle_status")
                        ),
                        instantOf(result, "valid_from"),
                        instantOf(result, "valid_to"),
                        new OfficialWebSnapshot(
                                result.getString("official_url"),
                                result.getString("snapshot_storage_key"),
                                result.getString("snapshot_checksum"),
                                instantOf(result, "snapshot_captured_at"),
                                result.getString("snapshot_media_type"),
                                new NoticeEvidenceOrigin(
                                        NoticeEvidenceChannel.valueOf(result.getString("evidence_channel")),
                                        result.getString("official_url"), result.getString("issuing_unit"),
                                        result.getString("delivery_channel"), result.getString("material_reference")
                                )
                        ),
                        result.getBoolean("student_visible"),
                        result.getBoolean("sharing_rights_confirmed"),
                        factsFor(connection, noticeId)
                ));
            }
            return List.copyOf(notices);
        } catch (SQLException exception) {
            throw new IllegalStateException("无法读取通知资料", exception);
        }
    }

    private record Coverage(NoticeFactType type, NoticeScope.Category category, String cohort) { }

    // 年级并集相同仍可能漏掉某一课型或办理事项。允许换页、换候选编号及调整时段，
    // 不允许在普通更正中增减各年级的事实数。旧格式仍按原投稿范围判断。
    private static Map<Coverage, Integer> coverage(List<NoticeFact> facts) {
        Map<Coverage, Integer> counts = new HashMap<>();
        for (var fact : facts) {
            if (fact.scope() == null) continue;
            for (var cohort : fact.scope().cohorts()) {
                counts.merge(new Coverage(fact.type(), fact.scope().category(), cohort), 1, Integer::sum);
            }
        }
        return counts;
    }

    private static List<UUID> lockAndSupersedeCurrent(
            Connection connection,
            PublishedNotice replacement
    ) throws SQLException {
        List<UUID> replacedIds = new ArrayList<>();
        try (PreparedStatement select = connection.prepareStatement("""
                SELECT n.id, previous_source.publication_scope, next_source.publication_scope,
                       CURRENT_TIMESTAMP AS publication_time,
                       (n.valid_from <= CURRENT_TIMESTAMP AND CURRENT_TIMESTAMP < n.valid_to) AS current_window,
                       (next_source.publication_status = 'PUBLISHED'
                        AND next_source.visibility_scope = 'STUDENT_VISIBLE'
                        AND next_source.sharing_rights_confirmed = TRUE
                        AND next_source.published_at <= CURRENT_TIMESTAMP) AS source_ready
                FROM official_notice n
                JOIN knowledge_source previous_source ON previous_source.id = n.source_id
                JOIN knowledge_source next_source ON next_source.id = ?
                WHERE n.academic_term = ? AND n.notice_type = ?
                  AND n.lifecycle_status = 'PUBLISHED'
                FOR UPDATE
                """)) {
            select.setObject(1, replacement.sourceId());
            select.setString(2, replacement.academicTerm().value());
            select.setString(3, replacement.type().name());
            try (ResultSet result = select.executeQuery()) {
                while (result.next()) {
                    // V6 每学期每类型仅容纳一条当前通知。范围不同必须拒绝并回滚整个发布事务。
                    String previousScope = result.getString(2);
                    if (previousScope == null || previousScope.isBlank() || !previousScope.equals(result.getString(3))) {
                        throw new IllegalArgumentException("通知适用范围不一致，不能替代当前通知");
                    }
                    // 旧来源可能已在外层事务内归档，仍按旧通知窗口保护它。拒绝后外层统一回滚。
                    // 与学生召回复用事务时刻和左闭右开窗口，INDEXING 暂存不能提前占用当前版本。
                    Instant now = instantOf(result, "publication_time");
                    if (result.getBoolean("current_window")
                            && (!result.getBoolean("source_ready")
                                || now.isBefore(replacement.validFrom()) || !now.isBefore(replacement.validTo()))) {
                        throw new IllegalArgumentException("替代通知尚未生效、已过期或来源未公开，不能替代当前有效通知");
                    }
                    UUID previousId = result.getObject(1, UUID.class);
                    if (!coverage(factsFor(connection, previousId)).equals(coverage(replacement.facts()))) {
                        throw new IllegalArgumentException("年级、课型或事项覆盖有变化，不能直接替代当前通知");
                    }
                    replacedIds.add(previousId);
                }
            }
        }
        try (PreparedStatement update = connection.prepareStatement("""
                UPDATE official_notice
                SET lifecycle_status = 'SUPERSEDED', updated_at = CURRENT_TIMESTAMP
                WHERE id = ?
                """)) {
            for (UUID replacedId : replacedIds) {
                update.setObject(1, replacedId);
                update.addBatch();
            }
            update.executeBatch();
        }
        return List.copyOf(replacedIds);
    }

    private static void insertNotice(Connection connection, PublishedNotice notice)
            throws SQLException {
        String sql = """
                INSERT INTO official_notice (
                    id, source_id, academic_term, notice_type, lifecycle_status,
                    valid_from, valid_to, official_url, evidence_channel, issuing_unit,
                    delivery_channel, material_reference, snapshot_storage_key,
                    snapshot_checksum, snapshot_captured_at, snapshot_media_type,
                    student_visible, sharing_rights_confirmed
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            statement.setObject(1, notice.noticeId());
            statement.setObject(2, notice.sourceId());
            statement.setString(3, notice.academicTerm().value());
            statement.setString(4, notice.type().name());
            statement.setString(5, notice.status().name());
            statement.setTimestamp(6, Timestamp.from(notice.validFrom()));
            statement.setTimestamp(7, Timestamp.from(notice.validTo()));
            statement.setString(8, notice.officialSnapshot().officialUrl());
            NoticeEvidenceOrigin origin = notice.officialSnapshot().origin();
            statement.setString(9, origin.channel().name());
            statement.setString(10, origin.issuingUnit());
            statement.setString(11, origin.deliveryChannel());
            statement.setString(12, origin.materialReference());
            statement.setString(13, notice.officialSnapshot().storageKey());
            statement.setString(14, notice.officialSnapshot().sha256());
            statement.setTimestamp(15, Timestamp.from(
                    notice.officialSnapshot().capturedAt()
            ));
            statement.setString(16, notice.officialSnapshot().mediaType());
            statement.setBoolean(17, notice.studentVisible());
            statement.setBoolean(18, notice.sharingRightsConfirmed());
            statement.executeUpdate();
        }
    }

    private static void insertFacts(Connection connection, PublishedNotice notice)
            throws SQLException {
        if (notice.facts().getFirst().scope() != null) {
            insertScopedFacts(connection, notice);
            return;
        }
        String sql = """
                INSERT INTO official_notice_fact (
                    id, notice_id, fact_type, starts_at, ends_at,
                    official_entry_url, starts_at_confirmed, ends_at_confirmed
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """;
        try (PreparedStatement statement = connection.prepareStatement(sql)) {
            for (NoticeFact fact : notice.facts()) {
                statement.setObject(1, UUID.randomUUID());
                statement.setObject(2, notice.noticeId());
                statement.setString(3, fact.type().name());
                statement.setTimestamp(4, Timestamp.from(fact.startsAt()));
                statement.setTimestamp(5, Timestamp.from(fact.endsAt()));
                statement.setString(6, fact.officialEntryUrl());
                statement.setBoolean(7, fact.startsAtConfirmed());
                statement.setBoolean(8, fact.endsAtConfirmed());
                statement.addBatch();
            }
            statement.executeBatch();
        }
    }

    private static void insertScopedFacts(Connection connection, PublishedNotice notice) throws SQLException {
        try (var insert = connection.prepareStatement("""
                INSERT INTO official_notice_scoped_fact
                    (notice_id,chunk_id,category,fact_type,starts_at,ends_at,official_entry_url,
                     evidence_group_id,evidence_part_index,evidence_part_count)
                SELECT ?, id, ?, ?, ?, ?, ?, ?, ?, ? FROM knowledge_chunk
                WHERE source_id = ? AND notice_candidate_id = ? AND applicable_cohorts = ?
                """)) {
            for (var fact : notice.facts()) {
                var cont = fact.scope().continuation();
                insert.setObject(1, notice.noticeId());
                insert.setString(2, fact.scope().category().name());
                insert.setString(3, fact.type().name());
                insert.setTimestamp(4, fact.startsAt() == null ? null : Timestamp.from(fact.startsAt()));
                insert.setTimestamp(5, fact.endsAt() == null ? null : Timestamp.from(fact.endsAt()));
                insert.setString(6, fact.officialEntryUrl());
                insert.setObject(7, cont == null ? null : cont.groupId());
                if (cont == null) {
                    insert.setNull(8, java.sql.Types.INTEGER);
                    insert.setNull(9, java.sql.Types.INTEGER);
                } else {
                    insert.setInt(8, cont.partIndex());
                    insert.setInt(9, cont.partCount());
                }
                insert.setObject(10, notice.sourceId());
                insert.setObject(11, fact.scope().candidateId());
                var cohorts = connection.createArrayOf("text", fact.scope().cohorts().toArray());
                try {
                    insert.setArray(12, cohorts);
                    if (insert.executeUpdate() != 1) throw new IllegalStateException("通知事实与审核摘录不一致");
                } finally {
                    cohorts.free();
                }
            }
        }
    }

    private static List<NoticeFact> scopedFacts(Connection connection, UUID noticeId) throws SQLException {
        try (var statement = connection.prepareStatement("""
                SELECT f.*, c.notice_candidate_id, c.applicable_cohorts
                FROM official_notice_scoped_fact f JOIN knowledge_chunk c ON c.id = f.chunk_id
                JOIN official_notice n ON n.id = f.notice_id AND n.source_id = c.source_id
                WHERE f.notice_id = ? ORDER BY c.chunk_index
                """)) {
            statement.setObject(1, noticeId);
            var facts = new ArrayList<NoticeFact>();
            try (var rows = statement.executeQuery()) {
                while (rows.next()) {
                    UUID groupId = rows.getObject("evidence_group_id", UUID.class);
                    NoticeScope.Continuation cont = groupId == null ? null
                            : new NoticeScope.Continuation(groupId,
                                    rows.getInt("evidence_part_index"),
                                    rows.getInt("evidence_part_count"));
                    var scope = new NoticeScope(rows.getObject("notice_candidate_id", UUID.class),
                            NoticeScope.Category.valueOf(rows.getString("category")),
                            List.of((String[]) rows.getArray("applicable_cohorts").getArray()), cont);
                    var type = NoticeFactType.valueOf(rows.getString("fact_type"));
                    facts.add(new NoticeFact(type,
                            type.requiresWindow() ? instantOf(rows, "starts_at") : null,
                            type.requiresWindow() ? instantOf(rows, "ends_at") : null,
                            rows.getString("official_entry_url"), type.requiresWindow(), type.requiresWindow(), scope));
                }
            }
            return List.copyOf(facts);
        }
    }

    private static void linkReplacedNotices(
            Connection connection,
            List<UUID> replacedIds,
            UUID replacementNoticeId
    ) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                UPDATE official_notice
                SET superseded_by_notice_id = ?, updated_at = CURRENT_TIMESTAMP
                WHERE id = ?
                """)) {
            for (UUID replacedId : replacedIds) {
                statement.setObject(1, replacementNoticeId);
                statement.setObject(2, replacedId);
                statement.addBatch();
            }
            statement.executeBatch();
        }
    }

    private static List<NoticeFact> factsFor(
            Connection connection,
            UUID noticeId
    ) throws SQLException {
        try (PreparedStatement statement = connection.prepareStatement("""
                SELECT fact_type, starts_at, ends_at, official_entry_url,
                       starts_at_confirmed, ends_at_confirmed
                FROM official_notice_fact WHERE notice_id = ? ORDER BY created_at, id
                """)) {
            statement.setObject(1, noticeId);
            try (ResultSet result = statement.executeQuery()) {
                List<NoticeFact> facts = new ArrayList<>();
                while (result.next()) {
                    facts.add(new NoticeFact(
                            NoticeFactType.valueOf(result.getString("fact_type")),
                            instantOf(result, "starts_at"),
                            instantOf(result, "ends_at"),
                            result.getString("official_entry_url"),
                            result.getBoolean("starts_at_confirmed"),
                            result.getBoolean("ends_at_confirmed")
                    ));
                }
                return facts.isEmpty() ? scopedFacts(connection, noticeId) : List.copyOf(facts);
            }
        }
    }

    private static Instant instantOf(ResultSet result, String column)
            throws SQLException {
        return result.getTimestamp(column).toInstant();
    }
}
