package com.zhku.knowledge.ruleagent;

import java.sql.Date;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 基于 PostgreSQL 短事务与条件更新/行锁的持久化配额仓储（兼容 H2 PostgreSQL 模式）。
 *
 * <p>为什么每个操作均运行在独立 {@code PROPAGATION_REQUIRES_NEW} 短事务内：
 * PostgreSQL 一旦在事务内发生唯一键冲突（SQLState 23505）即标记当前事务为中止（25P02），
 * 不能复用失败事务继续读写；同时外调供应商 HTTP 绝不能持锁等待，必须秒级甚至毫秒级完成预扣与提交。</p>
 */
public final class JdbcRuleAgentQuotaRepository implements RuleAgentQuotaRepository {

    private static final String GLOBAL_PROVIDER_SCOPE = "GLOBAL_PROVIDER_CALL";
    private static final String ACTOR_DAILY_SCOPE = "ACTOR_DAILY_TASK";
    private static final String GLOBAL_KEY = "GLOBAL";

    private final JdbcTemplate jdbc;
    private final TransactionTemplate writeTx;
    private final TransactionTemplate readTx;

    public JdbcRuleAgentQuotaRepository(DataSource dataSource) {
        this(dataSource, new DataSourceTransactionManager(Objects.requireNonNull(dataSource, "dataSource 不能为空")));
    }

    public JdbcRuleAgentQuotaRepository(DataSource dataSource, PlatformTransactionManager transactionManager) {
        this.jdbc = new JdbcTemplate(Objects.requireNonNull(dataSource, "dataSource 不能为空"));
        Objects.requireNonNull(transactionManager, "transactionManager 不能为空");
        this.writeTx = new TransactionTemplate(transactionManager);
        this.writeTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.readTx = new TransactionTemplate(transactionManager);
        this.readTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.readTx.setReadOnly(true);
    }

    @Override
    public boolean tryReserveDailyProviderCall(LocalDate quotaDate, int effectiveLimit, Instant now) {
        Objects.requireNonNull(quotaDate, "quotaDate 不能为空");
        Objects.requireNonNull(now, "now 不能为空");
        if (effectiveLimit <= 0) {
            return false;
        }
        Date sqlDate = Date.valueOf(quotaDate);
        Timestamp nowTs = Timestamp.from(now);

        // 先尝试原子条件更新；若尚无当日行则首插 1，并发首插冲突后在新事务重试条件更新，绝不并发穿透。
        for (int attempt = 0; attempt < 8; attempt++) {
            try {
                Boolean reserved = writeTx.execute(status -> {
                    int updated = jdbc.update("""
                            UPDATE rule_agent_daily_quota
                            SET used_count = used_count + 1,
                                updated_at = ?
                            WHERE quota_date = ?
                              AND scope_type = ?
                              AND scope_key = ?
                              AND used_count < ?
                            """,
                            nowTs, sqlDate, GLOBAL_PROVIDER_SCOPE, GLOBAL_KEY, effectiveLimit);
                    if (updated == 1) {
                        return Boolean.TRUE;
                    }
                    List<Integer> existing = jdbc.queryForList("""
                            SELECT used_count
                            FROM rule_agent_daily_quota
                            WHERE quota_date = ?
                              AND scope_type = ?
                              AND scope_key = ?
                            """,
                            Integer.class, sqlDate, GLOBAL_PROVIDER_SCOPE, GLOBAL_KEY);
                    if (!existing.isEmpty()) {
                        return Boolean.FALSE;
                    }
                    jdbc.update("""
                            INSERT INTO rule_agent_daily_quota(quota_date, scope_type, scope_key, used_count, updated_at)
                            VALUES (?, ?, ?, 1, ?)
                            """,
                            sqlDate, GLOBAL_PROVIDER_SCOPE, GLOBAL_KEY, nowTs);
                    return Boolean.TRUE;
                });
                return Boolean.TRUE.equals(reserved);
            } catch (DataAccessException ex) {
                if (isUniqueViolation(ex)) {
                    continue;
                }
                throw ex;
            }
        }
        return false;
    }

    @Override
    public void refundDailyProviderCall(LocalDate quotaDate, Instant now) {
        Objects.requireNonNull(quotaDate, "quotaDate 不能为空");
        Objects.requireNonNull(now, "now 不能为空");
        Date sqlDate = Date.valueOf(quotaDate);
        Timestamp nowTs = Timestamp.from(now);
        writeTx.executeWithoutResult(status -> jdbc.update("""
                UPDATE rule_agent_daily_quota
                SET used_count = used_count - 1,
                    updated_at = ?
                WHERE quota_date = ?
                  AND scope_type = ?
                  AND scope_key = ?
                  AND used_count > 0
                """,
                nowTs, sqlDate, GLOBAL_PROVIDER_SCOPE, GLOBAL_KEY));
    }

    @Override
    public ProviderCallSnapshot dailyProviderCallSnapshot(LocalDate quotaDate, int dailyLimit) {
        Objects.requireNonNull(quotaDate, "quotaDate 不能为空");
        Date sqlDate = Date.valueOf(quotaDate);
        Integer used = readTx.execute(status -> {
            List<Integer> rows = jdbc.queryForList("""
                    SELECT used_count
                    FROM rule_agent_daily_quota
                    WHERE quota_date = ?
                      AND scope_type = ?
                      AND scope_key = ?
                    """,
                    Integer.class, sqlDate, GLOBAL_PROVIDER_SCOPE, GLOBAL_KEY);
            return rows.isEmpty() ? 0 : rows.getFirst();
        });
        int resolvedUsed = used == null ? 0 : used;
        return new ProviderCallSnapshot(quotaDate, dailyLimit, resolvedUsed, Math.max(0, dailyLimit - resolvedUsed));
    }

    @Override
    public TaskSubmissionDecision tryReserveActorTaskSubmission(
            LocalDate quotaDate,
            UUID actorId,
            int dailyLimit,
            int windowLimit,
            Duration window,
            Instant now
    ) {
        Objects.requireNonNull(quotaDate, "quotaDate 不能为空");
        Objects.requireNonNull(actorId, "actorId 不能为空");
        Objects.requireNonNull(window, "window 不能为空");
        Objects.requireNonNull(now, "now 不能为空");
        if (dailyLimit < 1 || windowLimit < 1 || window.isZero() || window.isNegative()) {
            throw new IllegalArgumentException("单用户配额或频控参数非法");
        }

        Date sqlDate = Date.valueOf(quotaDate);
        String actorScopeKey = actorId.toString();
        Timestamp nowTs = Timestamp.from(now);
        Timestamp cutoffTs = Timestamp.from(now.minus(window));

        ensureActorDailyRow(sqlDate, actorScopeKey, nowTs);

        TaskSubmissionDecision result = writeTx.execute(status -> {
            List<Integer> locked = jdbc.queryForList("""
                    SELECT used_count
                    FROM rule_agent_daily_quota
                    WHERE quota_date = ?
                      AND scope_type = ?
                      AND scope_key = ?
                    FOR UPDATE
                    """,
                    Integer.class, sqlDate, ACTOR_DAILY_SCOPE, actorScopeKey);
            if (locked.isEmpty()) {
                throw new IllegalStateException("单用户日配额种子行缺失");
            }
            int dailyUsed = locked.getFirst();

            jdbc.update("""
                    DELETE FROM rule_agent_task_rate_event
                    WHERE actor_id = ?
                      AND submitted_at <= ?
                    """,
                    actorId, cutoffTs);

            Long windowCountObj = jdbc.queryForObject("""
                    SELECT count(*)
                    FROM rule_agent_task_rate_event
                    WHERE actor_id = ?
                      AND submitted_at > ?
                    """,
                    Long.class, actorId, cutoffTs);
            int windowUsed = windowCountObj == null ? 0 : windowCountObj.intValue();

            if (dailyUsed >= dailyLimit) {
                return TaskSubmissionDecision.rejected(
                        TaskRejectionReason.DAILY_TASK_QUOTA_EXCEEDED, dailyUsed, windowUsed);
            }
            if (windowUsed >= windowLimit) {
                return TaskSubmissionDecision.rejected(
                        TaskRejectionReason.RATE_LIMIT_EXCEEDED, dailyUsed, windowUsed);
            }

            int updated = jdbc.update("""
                    UPDATE rule_agent_daily_quota
                    SET used_count = used_count + 1,
                        updated_at = ?
                    WHERE quota_date = ?
                      AND scope_type = ?
                      AND scope_key = ?
                      AND used_count < ?
                    """,
                    nowTs, sqlDate, ACTOR_DAILY_SCOPE, actorScopeKey, dailyLimit);
            if (updated != 1) {
                return TaskSubmissionDecision.rejected(
                        TaskRejectionReason.DAILY_TASK_QUOTA_EXCEEDED, dailyUsed, windowUsed);
            }

            UUID rateEventId = UUID.randomUUID();
            jdbc.update("""
                    INSERT INTO rule_agent_task_rate_event(id, actor_id, submitted_at)
                    VALUES (?, ?, ?)
                    """,
                    rateEventId, actorId, nowTs);

            return TaskSubmissionDecision.allowed(
                    new TaskSubmissionReservation(quotaDate, actorId, rateEventId),
                    dailyUsed + 1,
                    windowUsed + 1);
        });
        return Objects.requireNonNull(result, "配额预扣事务返回空结果");
    }

    @Override
    public void releaseActorTaskSubmission(TaskSubmissionReservation reservation, Instant now) {
        if (reservation == null) {
            return;
        }
        Objects.requireNonNull(now, "now 不能为空");
        Date sqlDate = Date.valueOf(reservation.quotaDate());
        Timestamp nowTs = Timestamp.from(now);
        writeTx.executeWithoutResult(status -> {
            int deleted = jdbc.update(
                    "DELETE FROM rule_agent_task_rate_event WHERE id = ?",
                    reservation.rateEventId());
            if (deleted > 0) {
                jdbc.update("""
                        UPDATE rule_agent_daily_quota
                        SET used_count = used_count - 1,
                            updated_at = ?
                        WHERE quota_date = ?
                          AND scope_type = ?
                          AND scope_key = ?
                          AND used_count > 0
                        """,
                        nowTs, sqlDate, ACTOR_DAILY_SCOPE, reservation.actorId().toString());
            }
        });
    }

    private void ensureActorDailyRow(Date sqlDate, String actorScopeKey, Timestamp nowTs) {
        Boolean exists = readTx.execute(status -> {
            List<Integer> rows = jdbc.queryForList("""
                    SELECT used_count
                    FROM rule_agent_daily_quota
                    WHERE quota_date = ?
                      AND scope_type = ?
                      AND scope_key = ?
                    """,
                    Integer.class, sqlDate, ACTOR_DAILY_SCOPE, actorScopeKey);
            return !rows.isEmpty();
        });
        if (Boolean.TRUE.equals(exists)) {
            return;
        }
        try {
            writeTx.executeWithoutResult(status -> jdbc.update("""
                    INSERT INTO rule_agent_daily_quota(quota_date, scope_type, scope_key, used_count, updated_at)
                    VALUES (?, ?, ?, 0, ?)
                    """,
                    sqlDate, ACTOR_DAILY_SCOPE, actorScopeKey, nowTs));
        } catch (DataAccessException ex) {
            if (!isUniqueViolation(ex)) {
                throw ex;
            }
        }
    }

    private static boolean isUniqueViolation(Throwable ex) {
        if (ex instanceof DuplicateKeyException) {
            return true;
        }
        for (Throwable cur = ex; cur != null; cur = cur.getCause()) {
            if (cur instanceof SQLException sqlEx && "23505".equals(sqlEx.getSQLState())) {
                return true;
            }
        }
        return false;
    }
}
