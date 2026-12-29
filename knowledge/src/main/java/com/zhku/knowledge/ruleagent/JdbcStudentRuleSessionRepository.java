package com.zhku.knowledge.ruleagent;

import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Owner;
import com.zhku.knowledge.ruleagent.RuleAgentContract.TaskSnapshot;
import com.zhku.knowledge.ruleagent.RuleAgentTaskStateRepository.DbTaskStatus;
import java.nio.charset.StandardCharsets;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Instant;
import java.util.Base64;
import java.util.List;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 基于 JDBC 短事务的持久化学生查证会话仓储，兼容 PostgreSQL 16 与 H2 PostgreSQL 模式。
 *
 * <p>为什么每次读写强制绑定 {@code owner_actor_id = ?}：
 * <ul>
 *   <li>严禁跨账号读取、重命名、删除或绑定任务；非本人会话统一表现为不存在（404），避免暴露会话 ID 存在性；</li>
 *   <li>绑定任务使用 {@code INSERT ... SELECT ... FROM student_rule_session WHERE session_id = ? AND owner_actor_id = ?}，
 *       避免并发删除后复活已删会话；</li>
 *   <li>重命名支持 {@code expectedVersion} 乐观锁 CAS，防止多端并发重命名静默覆盖。</li>
 * </ul>
 */
public final class JdbcStudentRuleSessionRepository implements StudentRuleSessionRepository {

    private static final ObjectMapper SNAPSHOT_JSON = JsonMapper.builder()
            .findAndAddModules()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();

    private final JdbcTemplate jdbc;
    private final TransactionTemplate writeTx;
    private final TransactionTemplate readTx;

    public JdbcStudentRuleSessionRepository(DataSource dataSource, PlatformTransactionManager transactionManager) {
        this.jdbc = new JdbcTemplate(Objects.requireNonNull(dataSource, "dataSource 不能为空"));
        Objects.requireNonNull(transactionManager, "transactionManager 不能为空");
        this.writeTx = new TransactionTemplate(transactionManager);
        this.writeTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.readTx = new TransactionTemplate(transactionManager);
        this.readTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.readTx.setReadOnly(true);
    }

    @Override
    public SessionSummary createSession(UUID ownerActorId, String title, Instant now) {
        Objects.requireNonNull(ownerActorId);
        Objects.requireNonNull(now);
        String normalized = StudentRuleSessionRepository.normalizeTitle(title, true);
        boolean userRenamed = title != null && !title.isBlank() && !DEFAULT_TITLE.equals(normalized);
        UUID sessionId = UUID.randomUUID();
        Timestamp ts = Timestamp.from(now);
        return writeTx.execute(status -> {
            jdbc.update("""
                    INSERT INTO student_rule_session(
                        session_id, owner_actor_id, title, user_renamed, version, last_activity_at, created_at, updated_at
                    ) VALUES (?, ?, ?, ?, 0, ?, ?, ?)
                    """,
                    sessionId, ownerActorId, normalized, userRenamed, ts, ts, ts);
            return new SessionSummary(sessionId, normalized, userRenamed, 0L, 0L, now, now, now);
        });
    }

    @Override
    public SessionPage listSessions(UUID ownerActorId, int limit, String cursor) {
        Objects.requireNonNull(ownerActorId);
        int bounded = Math.max(1, Math.min(MAX_PAGE_SIZE, limit));
        Cursor parsed = decodeCursor(cursor);
        return readTx.execute(status -> {
            List<SessionSummary> rows;
            if (parsed == null) {
                rows = jdbc.query("""
                        SELECT s.session_id, s.title, s.user_renamed, s.version,
                               (SELECT count(*) FROM student_rule_session_item i WHERE i.session_id = s.session_id) AS item_count,
                               s.last_activity_at, s.created_at, s.updated_at
                        FROM student_rule_session s
                        WHERE s.owner_actor_id = ?
                        ORDER BY s.last_activity_at DESC, s.session_id DESC
                        LIMIT ?
                        """,
                        this::mapSummary, ownerActorId, bounded + 1);
            } else {
                rows = jdbc.query("""
                        SELECT s.session_id, s.title, s.user_renamed, s.version,
                               (SELECT count(*) FROM student_rule_session_item i WHERE i.session_id = s.session_id) AS item_count,
                               s.last_activity_at, s.created_at, s.updated_at
                        FROM student_rule_session s
                        WHERE s.owner_actor_id = ?
                          AND (s.last_activity_at < ? OR (s.last_activity_at = ? AND s.session_id < ?))
                        ORDER BY s.last_activity_at DESC, s.session_id DESC
                        LIMIT ?
                        """,
                        this::mapSummary, ownerActorId,
                        Timestamp.from(parsed.lastActivityAt()), Timestamp.from(parsed.lastActivityAt()),
                        parsed.sessionId(), bounded + 1);
            }
            if (rows.size() <= bounded) {
                return new SessionPage(rows, null);
            }
            List<SessionSummary> page = rows.subList(0, bounded);
            SessionSummary last = page.getLast();
            return new SessionPage(page, encodeCursor(last.lastActivityAt(), last.sessionId()));
        });
    }

    @Override
    public Optional<SessionSummary> findSummary(UUID ownerActorId, UUID sessionId) {
        Objects.requireNonNull(ownerActorId);
        Objects.requireNonNull(sessionId);
        return readTx.execute(status -> {
            List<SessionSummary> rows = jdbc.query("""
                    SELECT s.session_id, s.title, s.user_renamed, s.version,
                           (SELECT count(*) FROM student_rule_session_item i WHERE i.session_id = s.session_id) AS item_count,
                           s.last_activity_at, s.created_at, s.updated_at
                    FROM student_rule_session s
                    WHERE s.session_id = ? AND s.owner_actor_id = ?
                    """,
                    this::mapSummary, sessionId, ownerActorId);
            return rows.isEmpty() ? Optional.empty() : Optional.of(rows.getFirst());
        });
    }

    @Override
    public Optional<SessionDetail> findDetail(UUID ownerActorId, UUID sessionId) {
        Objects.requireNonNull(ownerActorId);
        Objects.requireNonNull(sessionId);
        return readTx.execute(status -> {
            List<SessionSummary> summaries = jdbc.query("""
                    SELECT s.session_id, s.title, s.user_renamed, s.version,
                           (SELECT count(*) FROM student_rule_session_item i WHERE i.session_id = s.session_id) AS item_count,
                           s.last_activity_at, s.created_at, s.updated_at
                    FROM student_rule_session s
                    WHERE s.session_id = ? AND s.owner_actor_id = ?
                    """,
                    this::mapSummary, sessionId, ownerActorId);
            if (summaries.isEmpty()) {
                return Optional.empty();
            }
            List<SessionTaskRow> items = jdbc.query("""
                    SELECT t.task_id, t.owner_actor_id, t.owner_session_nonce, t.question, t.status,
                           t.turn_id, t.run_id, t.snapshot_version, t.snapshot_json,
                           t.expires_at, t.created_at, t.updated_at, i.seq
                    FROM student_rule_session_item i
                    JOIN rule_agent_task t
                      ON t.task_id = i.task_id
                     AND t.owner_actor_id = i.owner_actor_id
                    WHERE i.session_id = ? AND i.owner_actor_id = ?
                    ORDER BY i.created_at ASC, i.seq ASC
                    """,
                    this::mapTaskRow, sessionId, ownerActorId);
            return Optional.of(new SessionDetail(summaries.getFirst(), items));
        });
    }

    @Override
    public SessionSummary renameSession(UUID ownerActorId, UUID sessionId, String title, Long expectedVersion, Instant now) {
        Objects.requireNonNull(ownerActorId);
        Objects.requireNonNull(sessionId);
        Objects.requireNonNull(now);
        String normalized = StudentRuleSessionRepository.normalizeTitle(title, false);
        Timestamp ts = Timestamp.from(now);
        return writeTx.execute(status -> {
            int updated;
            if (expectedVersion == null) {
                updated = jdbc.update("""
                        UPDATE student_rule_session
                        SET title = ?,
                            user_renamed = TRUE,
                            version = version + 1,
                            updated_at = ?
                        WHERE session_id = ? AND owner_actor_id = ?
                        """,
                        normalized, ts, sessionId, ownerActorId);
            } else {
                if (expectedVersion < 0) {
                    throw new Failure(FailureCode.INVALID_INPUT);
                }
                updated = jdbc.update("""
                        UPDATE student_rule_session
                        SET title = ?,
                            user_renamed = TRUE,
                            version = version + 1,
                            updated_at = ?
                        WHERE session_id = ? AND owner_actor_id = ? AND version = ?
                        """,
                        normalized, ts, sessionId, ownerActorId, expectedVersion);
            }
            if (updated == 0) {
                Integer exists = jdbc.queryForObject(
                        "SELECT count(*) FROM student_rule_session WHERE session_id = ? AND owner_actor_id = ?",
                        Integer.class, sessionId, ownerActorId);
                if (exists != null && exists > 0) {
                    throw new Failure(FailureCode.CONFLICT);
                }
                throw new Failure(FailureCode.NOT_AVAILABLE);
            }
            List<SessionSummary> rows = jdbc.query("""
                    SELECT s.session_id, s.title, s.user_renamed, s.version,
                           (SELECT count(*) FROM student_rule_session_item i WHERE i.session_id = s.session_id) AS item_count,
                           s.last_activity_at, s.created_at, s.updated_at
                    FROM student_rule_session s
                    WHERE s.session_id = ? AND s.owner_actor_id = ?
                    """,
                    this::mapSummary, sessionId, ownerActorId);
            if (rows.isEmpty()) {
                throw new Failure(FailureCode.NOT_AVAILABLE);
            }
            return rows.getFirst();
        });
    }

    @Override
    public boolean deleteSession(UUID ownerActorId, UUID sessionId) {
        Objects.requireNonNull(ownerActorId);
        Objects.requireNonNull(sessionId);
        Integer deleted = writeTx.execute(status -> jdbc.update(
                "DELETE FROM student_rule_session WHERE session_id = ? AND owner_actor_id = ?",
                sessionId, ownerActorId));
        return deleted != null && deleted == 1;
    }

    @Override
    public boolean attachTaskIfExists(UUID ownerActorId, UUID sessionId, UUID taskId, String question, Instant now) {
        Objects.requireNonNull(ownerActorId);
        Objects.requireNonNull(sessionId);
        Objects.requireNonNull(taskId);
        Objects.requireNonNull(now);
        String autoTitle = StudentRuleSessionRepository.deriveAutoTitle(question);
        Timestamp ts = Timestamp.from(now);
        Boolean attached = writeTx.execute(status -> {
            // 先按归属更新会话（若未手动重命名且仍为默认标题则自动命名），避免并发删除时插入孤儿或复活会话。
            int touched = jdbc.update("""
                    UPDATE student_rule_session
                    SET title = CASE WHEN user_renamed = FALSE AND title = ? THEN ? ELSE title END,
                        last_activity_at = ?,
                        updated_at = ?
                    WHERE session_id = ? AND owner_actor_id = ?
                    """,
                    DEFAULT_TITLE, autoTitle, ts, ts, sessionId, ownerActorId);
            if (touched != 1) {
                return Boolean.FALSE;
            }
            try {
                int inserted = jdbc.update("""
                        INSERT INTO student_rule_session_item(task_id, session_id, owner_actor_id, created_at)
                        SELECT ?, s.session_id, s.owner_actor_id, ?
                        FROM student_rule_session s
                        WHERE s.session_id = ?
                          AND s.owner_actor_id = ?
                          AND NOT EXISTS (SELECT 1 FROM student_rule_session_item existing WHERE existing.task_id = ?)
                        """,
                        taskId, ts, sessionId, ownerActorId, taskId);
                return inserted == 1;
            } catch (org.springframework.dao.DuplicateKeyException alreadyAttached) {
                return Boolean.FALSE;
            }
        });
        return Boolean.TRUE.equals(attached);
    }

    @Override
    public SessionSummary createAndAttachTask(UUID ownerActorId, UUID taskId, String question, Instant now) {
        Objects.requireNonNull(ownerActorId);
        Objects.requireNonNull(taskId);
        Objects.requireNonNull(now);
        String autoTitle = StudentRuleSessionRepository.deriveAutoTitle(question);
        UUID sessionId = UUID.randomUUID();
        Timestamp ts = Timestamp.from(now);
        return writeTx.execute(status -> {
            jdbc.update("""
                    INSERT INTO student_rule_session(
                        session_id, owner_actor_id, title, user_renamed, version, last_activity_at, created_at, updated_at
                    ) VALUES (?, ?, ?, FALSE, 0, ?, ?, ?)
                    """,
                    sessionId, ownerActorId, autoTitle, ts, ts, ts);
            int inserted = jdbc.update("""
                    INSERT INTO student_rule_session_item(task_id, session_id, owner_actor_id, created_at)
                    SELECT ?, ?, ?, ?
                    WHERE NOT EXISTS (SELECT 1 FROM student_rule_session_item existing WHERE existing.task_id = ?)
                    """,
                    taskId, sessionId, ownerActorId, ts, taskId);
            return new SessionSummary(sessionId, autoTitle, false, 0L, inserted, now, now, now);
        });
    }

    @Override
    public Optional<SessionTaskRow> findOwnedItem(UUID ownerActorId, UUID sessionId, UUID taskId) {
        Objects.requireNonNull(ownerActorId);
        Objects.requireNonNull(sessionId);
        Objects.requireNonNull(taskId);
        return readTx.execute(status -> {
            List<SessionTaskRow> rows = jdbc.query("""
                    SELECT t.task_id, t.owner_actor_id, t.owner_session_nonce, t.question, t.status,
                           t.turn_id, t.run_id, t.snapshot_version, t.snapshot_json,
                           t.expires_at, t.created_at, t.updated_at, i.seq
                    FROM student_rule_session_item i
                    JOIN student_rule_session s
                      ON s.session_id = i.session_id
                     AND s.owner_actor_id = i.owner_actor_id
                    JOIN rule_agent_task t
                      ON t.task_id = i.task_id
                     AND t.owner_actor_id = i.owner_actor_id
                    WHERE i.session_id = ? AND i.task_id = ? AND i.owner_actor_id = ?
                    """,
                    this::mapTaskRow, sessionId, taskId, ownerActorId);
            return rows.isEmpty() ? Optional.empty() : Optional.of(rows.getFirst());
        });
    }

    @Override
    public Optional<UUID> findSessionIdByTaskId(UUID ownerActorId, UUID taskId) {
        Objects.requireNonNull(ownerActorId);
        Objects.requireNonNull(taskId);
        return readTx.execute(status -> {
            List<UUID> rows = jdbc.query(
                    """
                    SELECT i.session_id
                    FROM student_rule_session_item i
                    JOIN student_rule_session s
                      ON s.session_id = i.session_id
                     AND s.owner_actor_id = i.owner_actor_id
                    WHERE i.task_id = ? AND i.owner_actor_id = ?
                    """,
                    (rs, rowNum) -> rs.getObject("session_id", UUID.class),
                    taskId, ownerActorId);
            return rows.isEmpty() ? Optional.empty() : Optional.of(rows.getFirst());
        });
    }

    private SessionSummary mapSummary(ResultSet rs, int rowNum) throws SQLException {
        return new SessionSummary(
                rs.getObject("session_id", UUID.class),
                rs.getString("title"),
                rs.getBoolean("user_renamed"),
                rs.getLong("version"),
                rs.getLong("item_count"),
                rs.getTimestamp("last_activity_at").toInstant(),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant());
    }

    private SessionTaskRow mapTaskRow(ResultSet rs, int rowNum) throws SQLException {
        String rawSnapshot = rs.getString("snapshot_json");
        TaskSnapshot snapshot = null;
        if (rawSnapshot != null && !rawSnapshot.isBlank()) {
            try {
                snapshot = SNAPSHOT_JSON.readValue(rawSnapshot, TaskSnapshot.class);
            } catch (Exception invalid) {
                throw new IllegalStateException("历史任务快照反序列化失败", invalid);
            }
        }
        Owner owner = new Owner(
                rs.getObject("owner_actor_id", UUID.class),
                rs.getObject("owner_session_nonce", UUID.class));
        return new SessionTaskRow(
                rs.getObject("task_id", UUID.class),
                owner,
                rs.getString("question"),
                DbTaskStatus.valueOf(rs.getString("status")),
                rs.getObject("turn_id", UUID.class),
                rs.getObject("run_id", UUID.class),
                rs.getLong("snapshot_version"),
                snapshot,
                rs.getTimestamp("expires_at").toInstant(),
                rs.getTimestamp("created_at").toInstant(),
                rs.getTimestamp("updated_at").toInstant(),
                rs.getLong("seq"));
    }

    private record Cursor(Instant lastActivityAt, UUID sessionId) {
    }

    static String encodeCursor(Instant lastActivityAt, UUID sessionId) {
        String payload = lastActivityAt.toEpochMilli() + ":" + lastActivityAt.getNano() + ":" + sessionId;
        return Base64.getUrlEncoder().withoutPadding().encodeToString(payload.getBytes(StandardCharsets.UTF_8));
    }

    static Cursor decodeCursor(String cursor) {
        if (cursor == null || cursor.isBlank()) {
            return null;
        }
        try {
            String decoded = new String(Base64.getUrlDecoder().decode(cursor), StandardCharsets.UTF_8);
            String[] parts = decoded.split(":", 3);
            if (parts.length != 3) {
                throw new Failure(FailureCode.INVALID_INPUT);
            }
            long epochMilli = Long.parseLong(parts[0]);
            int nano = Integer.parseInt(parts[1]);
            UUID sessionId = UUID.fromString(parts[2]);
            long epochSecond = Math.floorDiv(epochMilli, 1000L);
            return new Cursor(Instant.ofEpochSecond(epochSecond, nano), sessionId);
        } catch (IllegalArgumentException invalid) {
            throw new Failure(FailureCode.INVALID_INPUT);
        }
    }
}
