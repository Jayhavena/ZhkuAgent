package com.zhku.knowledge.notice;

import org.h2.jdbcx.JdbcDataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;

import java.sql.SQLException;
import java.time.Clock;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.List;
import java.util.UUID;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/** 纯合成通知，内存 H2 验证 JDBC 事务，不依赖学校资料或外部服务。 */
class NoticeScopeSafetyTest {
    private final JdbcDataSource db = new JdbcDataSource();
    private final JdbcNoticeRepository repository = new JdbcNoticeRepository(db);
    private final AcademicTerm term = new AcademicTerm("2026-2027-2");
    private Instant start;
    private PublishedNotice first;

    @BeforeEach
    void prepare() throws SQLException {
        db.setURL("jdbc:h2:mem:" + UUID.randomUUID() + ";MODE=PostgreSQL;DB_CLOSE_DELAY=-1");
        try (var c = db.getConnection(); var s = c.createStatement()) {
            // 取数据库时间作锚点，旧版横跨整个测试，避免固定日期随日历失效。
            try (var now = s.executeQuery("SELECT CURRENT_TIMESTAMP")) {
                now.next();
                start = now.getTimestamp(1).toInstant().truncatedTo(java.time.temporal.ChronoUnit.SECONDS)
                        .minusSeconds(600);
            }
            s.execute("""
                    CREATE TABLE knowledge_source(id UUID PRIMARY KEY, publication_scope VARCHAR NOT NULL,
                        publication_status VARCHAR DEFAULT 'PUBLISHED', visibility_scope VARCHAR DEFAULT 'STUDENT_VISIBLE',
                        published_at TIMESTAMP WITH TIME ZONE DEFAULT CURRENT_TIMESTAMP,
                        sharing_rights_confirmed BOOLEAN DEFAULT TRUE,
                        title VARCHAR DEFAULT '合成通知', source_version VARCHAR DEFAULT 'test');
                    CREATE TABLE official_notice(id UUID PRIMARY KEY, source_id UUID REFERENCES knowledge_source(id),
                        academic_term VARCHAR, notice_type VARCHAR, lifecycle_status VARCHAR,
                        valid_from TIMESTAMP WITH TIME ZONE, valid_to TIMESTAMP WITH TIME ZONE,
                        official_url VARCHAR, evidence_channel VARCHAR, issuing_unit VARCHAR,
                        delivery_channel VARCHAR, material_reference VARCHAR, snapshot_storage_key VARCHAR,
                        snapshot_checksum VARCHAR, snapshot_captured_at TIMESTAMP WITH TIME ZONE,
                        snapshot_media_type VARCHAR, student_visible BOOLEAN, sharing_rights_confirmed BOOLEAN,
                        created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP, updated_at TIMESTAMP, superseded_by_notice_id UUID);
                    CREATE TABLE official_notice_fact(id UUID PRIMARY KEY, notice_id UUID, fact_type VARCHAR,
                        starts_at TIMESTAMP WITH TIME ZONE, ends_at TIMESTAMP WITH TIME ZONE,
                        official_entry_url VARCHAR, starts_at_confirmed BOOLEAN, ends_at_confirmed BOOLEAN,
                        created_at TIMESTAMP DEFAULT CURRENT_TIMESTAMP)
                    """);
        }
        first = fixture("合成甲学院", UUID.randomUUID());
        repository.publishReplacingScope(first);
    }

    @Test
    void rejectsCrossCollegeReplacementWithoutLosingOriginal() throws SQLException {
        var foreign = fixture("合成乙学院", UUID.randomUUID());
        assertThatThrownBy(() -> repository.publishReplacingScope(foreign))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("适用范围");
        assertThat(repository.listNotices()).containsExactly(first);
    }

    @Test
    void duplicateIdRollsBackSupersession() throws SQLException {
        var duplicate = fixture("合成甲学院", first.noticeId());
        assertThatThrownBy(() -> repository.publishReplacingScope(duplicate))
                .isInstanceOf(IllegalStateException.class).hasCauseInstanceOf(SQLException.class);
        assertThat(repository.listNotices()).containsExactly(first);
    }

    @Test
    void sameScopeCorrectionIsCurrentOnlyWithinHalfOpenWindow() throws SQLException {
        var correction = fixture("合成甲学院", UUID.randomUUID());
        repository.publishReplacingScope(correction);
        assertThat(repository.listNotices()).filteredOn(n -> n.noticeId().equals(first.noticeId()))
                .extracting(PublishedNotice::status).containsExactly(NoticeLifecycleStatus.SUPERSEDED);
        assertThat(at(start.minusNanos(1))).isEmpty();
        assertThat(at(start)).contains(correction);
        assertThat(at(correction.validTo().minusNanos(1))).contains(correction);
        assertThat(at(correction.validTo())).isEmpty();
    }

    @Test
    void futureNoticeCannotDisplaceLiveVersion() throws SQLException {
        var future = fixture("合成甲学院", UUID.randomUUID(), start.plusSeconds(1200));
        assertThatThrownBy(() -> repository.publishReplacingScope(future))
                .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("生效");
        assertThat(repository.listNotices()).containsExactly(first);
        assertThat(at(start.plusSeconds(600))).contains(first);
        assertThat(at(future.validFrom())).contains(first);
    }

    @Test
    void expiredNoticeAndFutureSourceCannotDisplaceLiveVersion() throws SQLException {
        var expired = fixture("合成甲学院", UUID.randomUUID(), start.minusSeconds(3600));
        var embargoed = fixture("合成甲学院", UUID.randomUUID());
        try (var c = db.getConnection(); var s = c.prepareStatement(
                "UPDATE knowledge_source SET published_at=CURRENT_TIMESTAMP + INTERVAL '1' DAY WHERE id=?")) {
            s.setObject(1, embargoed.sourceId());
            assertThat(s.executeUpdate()).isEqualTo(1);
        }
        for (var rejected : List.of(expired, embargoed)) {
            assertThatThrownBy(() -> repository.publishReplacingScope(rejected))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("生效");
            assertThat(repository.listNotices()).containsExactly(first);
        }
    }

    @Test
    void inactiveSourceCannotDisplaceLiveVersionInCallerTransaction() throws SQLException {
        var staged = fixture("合成甲学院", UUID.randomUUID());
        try (var c = db.getConnection(); var s = c.createStatement()) {
            s.executeUpdate("UPDATE knowledge_source SET publication_status='INDEXING', "
                    + "visibility_scope='INTERNAL_ONLY', published_at=NULL WHERE id='" + staged.sourceId() + "'");
            c.setAutoCommit(false);
            // 模拟旧发布器在通知回调前归档旧来源，失败时由外层事务统一回滚。
            s.executeUpdate("UPDATE knowledge_source SET publication_status='ARCHIVED' WHERE id='"
                    + first.sourceId() + "'");
            assertThatThrownBy(() -> repository.publishReplacingScope(c, staged))
                    .isInstanceOf(IllegalArgumentException.class).hasMessageContaining("生效");
            c.rollback();
            try (var rows = s.executeQuery("SELECT publication_status FROM knowledge_source WHERE id='"
                    + first.sourceId() + "'")) {
                assertThat(rows.next()).isTrue();
                assertThat(rows.getString(1)).isEqualTo("PUBLISHED");
            }
        }
        assertThat(repository.listNotices()).containsExactly(first);
    }

    @Test
    void sameScopeReplacementCanActivateAtExactStart() throws SQLException {
        try (var c = db.getConnection(); var s = c.createStatement()) {
            c.setAutoCommit(false);
            Instant now;
            try (var row = s.executeQuery("SELECT CURRENT_TIMESTAMP")) {
                row.next();
                now = row.getTimestamp(1).toInstant();
            }
            var next = fixture("合成甲学院", UUID.randomUUID(), now);
            s.executeUpdate("UPDATE knowledge_source SET published_at=CURRENT_TIMESTAMP WHERE id='"
                    + next.sourceId() + "'");
            repository.publishReplacingScope(c, next);
            c.commit();
            assertThat(at(now)).contains(next);
            assertThat(at(next.validTo())).isEmpty();
        }
    }

    private java.util.Optional<PublishedNotice> at(Instant instant) {
        return new CurrentNoticeFinder(repository, Clock.fixed(instant, ZoneOffset.UTC))
                .find(term, NoticeType.COURSE_SELECTION);
    }

    private PublishedNotice fixture(String scope, UUID id) throws SQLException {
        return fixture(scope, id, start);
    }

    private PublishedNotice fixture(String scope, UUID id, Instant start) throws SQLException {
        UUID source = UUID.randomUUID();
        try (var c = db.getConnection(); var s = c.prepareStatement(
                "INSERT INTO knowledge_source(id, publication_scope) VALUES (?, ?)")) {
            s.setObject(1, source);
            s.setString(2, scope);
            s.executeUpdate();
        }
        String url = "https://example.invalid/synthetic";
        return new PublishedNotice(id, source, "合成通知", "test", scope, term, NoticeType.COURSE_SELECTION,
                NoticeLifecycleStatus.PUBLISHED, start, start.plusSeconds(3600),
                new OfficialWebSnapshot(url, "synthetic.pdf", "A".repeat(64), start, "application/pdf"),
                true, true, List.of(new NoticeFact(NoticeFactType.COURSE_SELECTION,
                        start, start.plusSeconds(3600), url, true, true)));
    }
}
