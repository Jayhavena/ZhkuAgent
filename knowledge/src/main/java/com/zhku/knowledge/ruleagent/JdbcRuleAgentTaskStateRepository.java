package com.zhku.knowledge.ruleagent;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.json.JsonMapper;
import com.zhku.agent.agent.runtime.AgentRunState;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Clarification;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Owner;
import com.zhku.knowledge.ruleagent.RuleAgentContract.RequestAction;
import com.zhku.knowledge.ruleagent.RuleAgentContract.ResultEnvelope;
import com.zhku.knowledge.ruleagent.RuleAgentContract.TaskSnapshot;
import com.zhku.knowledge.ruleagent.RuleAgentTaskStore.Accepted;
import com.zhku.knowledge.ruleagent.RuleAgentTaskStore.Code;
import com.zhku.knowledge.ruleagent.RuleAgentTaskStore.Failure;
import com.zhku.knowledge.ruleagent.RuleAgentTaskStore.Limits;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Timestamp;
import java.sql.Types;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.dao.DataAccessException;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.PlatformTransactionManager;
import org.springframework.transaction.TransactionDefinition;
import org.springframework.transaction.support.TransactionTemplate;

/**
 * 基于 JDBC 短事务与乐观锁 CAS 的异步任务状态仓储。
 *
 * <p>为什么每次读写使用独立 {@code TransactionTemplate(PROPAGATION_REQUIRES_NEW)}：
 * 强制把数据库连接持有时间压缩到毫秒级的状态检查/CAS 更新内，绝不允许在外调/执行阶段挂着 DB 事务连接；
 * 同时通过唯一约束冲突回滚 + 独立新事务重读幂等记录，消除并发重复提交时的竞态脏状态与 500 错误。</p>
 */
public final class JdbcRuleAgentTaskStateRepository implements RuleAgentTaskStateRepository {

    private static final Logger LOG = LoggerFactory.getLogger(JdbcRuleAgentTaskStateRepository.class);
    private static final TypeReference<Map<String, String>> STRING_MAP_TYPE = new TypeReference<>() { };

    /**
     * 持久化反序列化单独放宽未知字段检查：保证 schemaVersion=3 只增不减，
     * 避免未来新增可空扩展字段时破坏旧任务 JSON 读取；对外入口仍由 RuleAgentJson 严格把关。
     */
    private static final ObjectMapper PERSISTENCE_JSON = JsonMapper.builder()
            .findAndAddModules()
            .disable(DeserializationFeature.FAIL_ON_UNKNOWN_PROPERTIES)
            .build();

    private static final String TASK_COLUMNS = """
            task_id, owner_actor_id, owner_session_nonce, question, status, version, snapshot_version,
            turn_id, run_id, continuation_token, lease_expires_at, cancel_requested_at, retry_count, max_retries,
            run_count, clarification_count, model_attempts, trace_id, failure_code,
            conditions_json, snapshot_json, previous_result_json, waiting_expires_at, expires_at
            """;

    private final JdbcTemplate jdbc;
    private final TransactionTemplate writeTx;
    private final TransactionTemplate readTx;
    // 供 PG16 在同一数据库上对比旧基线与 V29 锁策略，生产构造默认启用锁。
    private final boolean atomicCapacityLockEnabled;

    public JdbcRuleAgentTaskStateRepository(DataSource dataSource, PlatformTransactionManager transactionManager) {
        this(dataSource, transactionManager, true);
    }

    JdbcRuleAgentTaskStateRepository(
            DataSource dataSource,
            PlatformTransactionManager transactionManager,
            boolean atomicCapacityLockEnabled) {
        this.jdbc = new JdbcTemplate(Objects.requireNonNull(dataSource, "dataSource 不能为空"));
        this.atomicCapacityLockEnabled = atomicCapacityLockEnabled;
        Objects.requireNonNull(transactionManager, "transactionManager 不能为空");
        this.writeTx = new TransactionTemplate(transactionManager);
        this.writeTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.readTx = new TransactionTemplate(transactionManager);
        this.readTx.setPropagationBehavior(TransactionDefinition.PROPAGATION_REQUIRES_NEW);
        this.readTx.setReadOnly(true);
    }

    @Override
    public CreateOutcome createTask(
            Owner owner,
            String question,
            String idempotencyKey,
            String requestSha256,
            Map<String, String> initialConditions,
            Instant expiresAt,
            int maxRetries,
            Limits limits,
            String traceId,
            Instant now) {
        return createTask(owner, question, idempotencyKey, requestSha256, initialConditions,
                expiresAt, maxRetries, limits, traceId, now, SessionBinding.NONE);
    }

    @Override
    public CreateOutcome createTask(
            Owner owner,
            String question,
            String idempotencyKey,
            String requestSha256,
            Map<String, String> initialConditions,
            Instant expiresAt,
            int maxRetries,
            Limits limits,
            String traceId,
            Instant now,
            SessionBinding sessionBinding) {
        Objects.requireNonNull(owner);
        Objects.requireNonNull(question);
        Objects.requireNonNull(idempotencyKey);
        Objects.requireNonNull(requestSha256);
        Objects.requireNonNull(expiresAt);
        Objects.requireNonNull(limits);
        Objects.requireNonNull(now);
        SessionBinding resolvedBinding = sessionBinding == null ? SessionBinding.NONE : sessionBinding;
        String resolvedTrace = RuleAgentTraceContext.resolveOrGenerate(traceId);

        CreateOutcome fastDuplicate = readTx.execute(status -> {
            Optional<Accepted> existing = findIdempotency(owner, RequestAction.CREATE, idempotencyKey, requestSha256, now);
            return existing.map(accepted -> new CreateOutcome(accepted, null)).orElse(null);
        });
        if (fastDuplicate != null) {
            return fastDuplicate;
        }

        UUID taskId = UUID.randomUUID();
        UUID turnId = UUID.randomUUID();
        UUID runId = UUID.randomUUID();
        String conditionsJson = writeJson(initialConditions == null ? Map.of() : initialConditions);

        try {
            CreateOutcome created = writeTx.execute(status -> {
                if (atomicCapacityLockEnabled) {
                    acquireCreateCapacityLocks(owner);
                }
                purgeExpiredIdempotency(now);
                // 在锁内重查幂等键，确保满容量时同键重试仍能取得原结果。
                Optional<Accepted> existing = findIdempotency(owner, RequestAction.CREATE, idempotencyKey, requestSha256, now);
                if (existing.isPresent()) {
                    return new CreateOutcome(existing.get(), null);
                }
                checkCapacityForCreate(owner, limits, now);

                Timestamp nowTs = Timestamp.from(now);
                Timestamp expiresTs = Timestamp.from(expiresAt);
                jdbc.update("""
                        INSERT INTO rule_agent_task(
                            task_id, owner_actor_id, owner_session_nonce, question, status, version, snapshot_version,
                            turn_id, run_id, continuation_token, lease_expires_at, retry_count, max_retries,
                            run_count, clarification_count, model_attempts, trace_id, failure_code,
                            conditions_json, snapshot_json, previous_result_json, waiting_expires_at, expires_at,
                            created_at, updated_at
                        ) VALUES (?, ?, ?, ?, 'QUEUED', 0, 1, ?, ?, NULL, NULL, 0, ?, 1, 0, 0, ?, NULL, ?, NULL, NULL, NULL, ?, ?, ?)
                        """,
                        taskId, owner.actorId(), owner.sessionNonce(), question,
                        turnId, runId, maxRetries, resolvedTrace, conditionsJson, expiresTs, nowTs, nowTs);

                insertIdempotency(owner, RequestAction.CREATE, idempotencyKey, requestSha256,
                        taskId, turnId, runId, 1L, resolvedTrace, expiresAt, now);

                insertAuditEvent(
                        taskId,
                        turnId,
                        runId,
                        resolvedTrace,
                        "TASK_CREATED",
                        null,
                        DbTaskStatus.QUEUED.name(),
                        null,
                        null,
                        writeJson(Map.of(
                                "turnId", turnId.toString(),
                                "runId", runId.toString(),
                                "snapshotVersion", 1,
                                "dbVersion", 0)),
                        now);

                // 同事务绑定持久化会话：任一步失败（含目标会话已删除/不存在/触发器异常）整笔回滚，
                // 避免已建任务却丢历史或已扣额度且已启动 Worker。
                if (resolvedBinding.enabled()) {
                    bindSessionInCurrentTx(owner.actorId(), taskId, question, resolvedBinding.targetSessionId(), nowTs);
                }

                TaskRecord record = new TaskRecord(
                        taskId, owner, question, DbTaskStatus.QUEUED, 0L, 1L, turnId, runId,
                        null, null, null, 0, maxRetries, 1, 0, 0, resolvedTrace, null,
                        initialConditions == null ? Map.of() : initialConditions, null, null, null, expiresAt);
                return new CreateOutcome(new Accepted(taskId, turnId, runId, 1L, false), record);
            });
            if (created != null) {
                return created;
            }
        } catch (DataAccessException ex) {
            if (!isUniqueViolation(ex)) {
                throw ex;
            }
        }

        // 关闭容量锁时，并发同键仍可能触发唯一约束，回滚后用新事务读取已提交的幂等结果。
        Accepted winner = readTx.execute(status ->
                findIdempotency(owner, RequestAction.CREATE, idempotencyKey, requestSha256, now)
                        .orElseThrow(() -> new Failure(Code.CONFLICT)));
        return new CreateOutcome(winner, null);
    }

    private void bindSessionInCurrentTx(UUID ownerActorId, UUID taskId, String question, UUID targetSessionId, Timestamp ts) {
        String autoTitle = StudentRuleSessionRepository.deriveAutoTitle(question);
        if (targetSessionId != null) {
            int touched = jdbc.update("""
                    UPDATE student_rule_session
                    SET title = CASE WHEN user_renamed = FALSE AND title = ? THEN ? ELSE title END,
                        last_activity_at = ?,
                        updated_at = ?
                    WHERE session_id = ? AND owner_actor_id = ?
                    """,
                    StudentRuleSessionRepository.DEFAULT_TITLE, autoTitle, ts, ts, targetSessionId, ownerActorId);
            if (touched != 1) {
                // 已删除或非本人会话绝不复活，也不自动新建替代会话。
                throw new Failure(Code.NOT_AVAILABLE);
            }
            int inserted = jdbc.update("""
                    INSERT INTO student_rule_session_item(task_id, session_id, owner_actor_id, created_at)
                    SELECT ?, s.session_id, s.owner_actor_id, ?
                    FROM student_rule_session s
                    WHERE s.session_id = ?
                      AND s.owner_actor_id = ?
                      AND NOT EXISTS (SELECT 1 FROM student_rule_session_item existing WHERE existing.task_id = ?)
                    """,
                    taskId, ts, targetSessionId, ownerActorId, taskId);
            if (inserted != 1) {
                throw new Failure(Code.NOT_AVAILABLE);
            }
            return;
        }
        UUID newSessionId = UUID.randomUUID();
        jdbc.update("""
                INSERT INTO student_rule_session(
                    session_id, owner_actor_id, title, user_renamed, version, last_activity_at, created_at, updated_at
                ) VALUES (?, ?, ?, FALSE, 0, ?, ?, ?)
                """,
                newSessionId, ownerActorId, autoTitle, ts, ts, ts);
        int inserted = jdbc.update("""
                INSERT INTO student_rule_session_item(task_id, session_id, owner_actor_id, created_at)
                SELECT ?, ?, ?, ?
                WHERE NOT EXISTS (SELECT 1 FROM student_rule_session_item existing WHERE existing.task_id = ?)
                """,
                taskId, newSessionId, ownerActorId, ts, taskId);
        if (inserted != 1) {
            throw new IllegalStateException("自动创建会话并关联任务失败");
        }
    }

    @Override
    public Optional<ClaimedExecution> claimForExecution(
            UUID taskId,
            UUID expectedRunId,
            long expectedDbVersion,
            Duration leaseDuration,
            Instant now,
            String traceId) {
        Objects.requireNonNull(taskId);
        Objects.requireNonNull(expectedRunId);
        Objects.requireNonNull(leaseDuration);
        Objects.requireNonNull(now);
        String resolvedTrace = RuleAgentTraceContext.resolveOrGenerate(traceId);
        Instant leaseExpiresAt = now.plus(leaseDuration);

        return writeTx.execute(status -> {
            Timestamp nowTs = Timestamp.from(now);
            // 先读取抢占前的入队时间 updated_at，用真实排队等待时长替代硬编码 0L，同时兼容首轮入队、澄清恢复与租约回收重试；已过总有效期的 QUEUED 任务不可再进入 RUNNING。
            List<PreClaimRow> preRows = jdbc.query("""
                    SELECT turn_id, updated_at
                    FROM rule_agent_task
                    WHERE task_id = ?
                      AND run_id = ?
                      AND status = 'QUEUED'
                      AND version = ?
                      AND expires_at > ?
                    """,
                    (rs, idx) -> new PreClaimRow(
                            rs.getObject("turn_id", UUID.class),
                            rs.getTimestamp("updated_at").toInstant()),
                    taskId, expectedRunId, expectedDbVersion, nowTs);
            if (preRows.isEmpty()) {
                return Optional.empty();
            }
            long queueWaitMs = Math.max(0L, Duration.between(preRows.getFirst().updatedAt(), now).toMillis());

            int updated = jdbc.update("""
                    UPDATE rule_agent_task
                    SET status = 'RUNNING',
                        started_at = COALESCE(started_at, ?),
                        lease_expires_at = ?,
                        trace_id = ?,
                        version = version + 1,
                        updated_at = ?
                    WHERE task_id = ?
                      AND run_id = ?
                      AND status = 'QUEUED'
                      AND version = ?
                      AND expires_at > ?
                    """,
                    nowTs, Timestamp.from(leaseExpiresAt), resolvedTrace, nowTs,
                    taskId, expectedRunId, expectedDbVersion, nowTs);
            if (updated != 1) {
                return Optional.empty();
            }
            TaskRecord row = loadById(taskId).orElseThrow();
            insertAuditEvent(
                    taskId,
                    row.turnId(),
                    row.runId(),
                    row.traceId(),
                    "TASK_CLAIMED",
                    DbTaskStatus.QUEUED.name(),
                    DbTaskStatus.RUNNING.name(),
                    queueWaitMs,
                    null,
                    writeJson(Map.of(
                            "turnId", row.turnId().toString(),
                            "runId", row.runId().toString(),
                            "dbVersion", row.dbVersion(),
                            "retryCount", row.retryCount(),
                            "queueWaitMs", queueWaitMs,
                            "leaseExpiresAt", leaseExpiresAt.toString())),
                    now);
            return Optional.of(new ClaimedExecution(
                    row.taskId(),
                    row.owner(),
                    row.question(),
                    row.dbVersion(),
                    row.snapshotVersion(),
                    row.turnId(),
                    row.runId(),
                    row.runCount(),
                    row.clarificationCount(),
                    row.modelAttempts(),
                    row.traceId(),
                    row.conditions(),
                    row.leaseExpiresAt()));
        });
    }

    @Override
    public boolean completeExecution(
            UUID taskId,
            UUID expectedRunId,
            long claimedDbVersion,
            DbTaskStatus targetStatus,
            TaskSnapshot snapshot,
            UUID continuationToken,
            Instant waitingExpiresAt,
            int clarificationCount,
            int totalModelAttempts,
            String failureCode,
            String traceId,
            long latencyMs,
            String tokenUsageJson,
            String detailJson,
            Instant now) {
        return completeExecution(
                taskId, expectedRunId, claimedDbVersion, targetStatus, snapshot,
                continuationToken, waitingExpiresAt, clarificationCount, totalModelAttempts,
                failureCode, traceId, latencyMs, tokenUsageJson, detailJson, now, List.of());
    }

    @Override
    public boolean completeExecution(
            UUID taskId,
            UUID expectedRunId,
            long claimedDbVersion,
            DbTaskStatus targetStatus,
            TaskSnapshot snapshot,
            UUID continuationToken,
            Instant waitingExpiresAt,
            int clarificationCount,
            int totalModelAttempts,
            String failureCode,
            String traceId,
            long latencyMs,
            String tokenUsageJson,
            String detailJson,
            Instant now,
            List<RuleAgentRunner.SupplementaryAudit> preCompletionAudits) {
        Objects.requireNonNull(taskId);
        Objects.requireNonNull(expectedRunId);
        Objects.requireNonNull(targetStatus);
        Objects.requireNonNull(snapshot);
        Objects.requireNonNull(now);
        if (targetStatus == DbTaskStatus.QUEUED || targetStatus == DbTaskStatus.RUNNING) {
            throw new IllegalArgumentException("事务 B 只能落库终态或等待澄清状态: " + targetStatus);
        }
        String resolvedTrace = RuleAgentTraceContext.resolveOrGenerate(traceId);
        String snapshotJson = writeJson(snapshot);
        long safeLatency = Math.max(0L, latencyMs);
        String safeDetail = (detailJson == null || detailJson.isBlank()) ? "{}" : detailJson;
        List<RuleAgentRunner.SupplementaryAudit> safePreAudits =
                preCompletionAudits == null ? List.of() : preCompletionAudits;

        Boolean committed = writeTx.execute(status -> {
            boolean terminal = targetStatus.isTerminal();
            Instant finishedAt = terminal ? now : null;
            String finalCoverage = terminal
                    && snapshot.result() != null
                    && snapshot.result().coverage() != null
                    ? snapshot.result().coverage().name()
                    : null;
            UUID auditTurnId = snapshot.turnId();

            int updated = jdbc.update("""
                    UPDATE rule_agent_task
                    SET status = ?,
                        snapshot_version = ?,
                        continuation_token = ?,
                        waiting_expires_at = ?,
                        lease_expires_at = NULL,
                        clarification_count = ?,
                        model_attempts = ?,
                        failure_code = ?,
                        snapshot_json = ?,
                        previous_result_json = NULL,
                        cancel_requested_at = NULL,
                        trace_id = ?,
                        finished_at = ?,
                        final_coverage = ?,
                        version = version + 1,
                        updated_at = ?
                    WHERE task_id = ?
                      AND run_id = ?
                      AND status = 'RUNNING'
                      AND version = ?
                      AND (cancel_requested_at IS NULL OR ?)
                    """, ps -> {
                ps.setString(1, targetStatus.name());
                ps.setLong(2, snapshot.version());
                if (continuationToken == null) {
                    ps.setNull(3, Types.OTHER);
                } else {
                    ps.setObject(3, continuationToken);
                }
                if (waitingExpiresAt == null) {
                    ps.setNull(4, Types.TIMESTAMP_WITH_TIMEZONE);
                } else {
                    ps.setTimestamp(4, Timestamp.from(waitingExpiresAt));
                }
                ps.setInt(5, clarificationCount);
                ps.setInt(6, totalModelAttempts);
                if (failureCode == null) {
                    ps.setNull(7, Types.VARCHAR);
                } else {
                    ps.setString(7, failureCode);
                }
                ps.setString(8, snapshotJson);
                ps.setString(9, resolvedTrace);
                if (finishedAt == null) {
                    ps.setNull(10, Types.TIMESTAMP_WITH_TIMEZONE);
                } else {
                    ps.setTimestamp(10, Timestamp.from(finishedAt));
                }
                if (finalCoverage == null) {
                    ps.setNull(11, Types.VARCHAR);
                } else {
                    ps.setString(11, finalCoverage);
                }
                ps.setTimestamp(12, Timestamp.from(now));
                ps.setObject(13, taskId);
                ps.setObject(14, expectedRunId);
                ps.setLong(15, claimedDbVersion);
                ps.setBoolean(16, RuleAgentTaskStateRepository.isCancellationCompletion(targetStatus, snapshot, failureCode));
            });

            if (updated == 1) {
                for (RuleAgentRunner.SupplementaryAudit audit : safePreAudits) {
                    Map<String, Object> auditDetail = new LinkedHashMap<>();
                    if (audit.detail() != null) {
                        auditDetail.putAll(audit.detail());
                    }
                    if (auditTurnId != null) {
                        auditDetail.putIfAbsent("turnId", auditTurnId.toString());
                    }
                    auditDetail.putIfAbsent("runId", expectedRunId.toString());
                    insertAuditEvent(
                            taskId,
                            auditTurnId,
                            expectedRunId,
                            resolvedTrace,
                            audit.eventType(),
                            audit.fromStatus(),
                            audit.toStatus(),
                            audit.latencyMs(),
                            audit.tokenUsageJson(),
                            writeJson(auditDetail),
                            now);
                }
                insertAuditEvent(
                        taskId,
                        auditTurnId,
                        expectedRunId,
                        resolvedTrace,
                        auditEventTypeForCompletion(targetStatus),
                        DbTaskStatus.RUNNING.name(),
                        targetStatus.name(),
                        safeLatency,
                        tokenUsageJson,
                        safeDetail,
                        now,
                        RuleAgentTaskStateRepository.ttftFromAuditDetail(safeDetail));
                return Boolean.TRUE;
            }

            loadById(taskId).ifPresent(current -> {
                if (current.status() == DbTaskStatus.RUNNING && current.runId().equals(expectedRunId)
                        && current.dbVersion() == claimedDbVersion && current.cancelRequestedAt() != null) {
                    // 当前运行仍可提交取消终态。调用方按取消语义收尾，保留真实的迟到写回审计。
                    return;
                }
                LOG.warn("CAS 写回未命中，安全丢弃迟到结果: taskId={}, runId={}, claimedDbVersion={}, targetStatus={}",
                        taskId, expectedRunId, claimedDbVersion, targetStatus);
                UUID staleTurnId = auditTurnId != null ? auditTurnId : current.turnId();
                insertAuditEvent(
                        taskId,
                        staleTurnId,
                        expectedRunId,
                        resolvedTrace,
                        "TASK_STALE_WRITE_DISCARDED",
                        current.status().name(),
                        current.status().name(),
                        safeLatency,
                        tokenUsageJson,
                        writeJson(Map.of(
                                "turnId", staleTurnId.toString(),
                                "discardedRunId", expectedRunId.toString(),
                                "currentRunId", current.runId().toString(),
                                "claimedDbVersion", claimedDbVersion,
                                "currentDbVersion", current.dbVersion(),
                                "intendedStatus", targetStatus.name())),
                        now);
            });
            return Boolean.FALSE;
        });
        return Boolean.TRUE.equals(committed);
    }

    @Override
    public ClarificationPreparation prepareClarification(
            Owner owner,
            UUID taskId,
            UUID continuationToken,
            long expectedSnapshotVersion,
            String idempotencyKey,
            String requestSha256,
            Instant now) {
        Objects.requireNonNull(owner);
        Objects.requireNonNull(taskId);
        Objects.requireNonNull(continuationToken);
        Objects.requireNonNull(idempotencyKey);
        Objects.requireNonNull(requestSha256);
        Objects.requireNonNull(now);

        return readTx.execute(status -> {
            Optional<Accepted> duplicate = findIdempotency(owner, RequestAction.MESSAGE, idempotencyKey, requestSha256, now);
            if (duplicate.isPresent()) {
                return new ClarificationPreparation(duplicate.get(), null, null, null);
            }
            TaskRecord row = loadOwned(owner, taskId, now, false);
            if (row.status() != DbTaskStatus.WAITING_USER
                    || row.snapshotVersion() != expectedSnapshotVersion
                    || !Objects.equals(row.continuationToken(), continuationToken)
                    || row.snapshot() == null
                    || row.snapshot().result() == null) {
                // READ COMMITTED 下，首次查键与读取任务之间同一请求可能已提交。
                // 只复用同一所有者、动作、幂等键和请求摘要的结果，其他过期提交仍冲突。
                return findIdempotency(owner, RequestAction.MESSAGE, idempotencyKey, requestSha256, now)
                        .map(accepted -> new ClarificationPreparation(accepted, null, null, null))
                        .orElseThrow(() -> new Failure(Code.CONFLICT));
            }
            if (row.waitingExpiresAt() == null || !now.isBefore(row.waitingExpiresAt())) {
                throw new Failure(Code.EXPIRED);
            }
            ResultEnvelope previous = row.snapshot().result();
            Clarification condition = previous.items().stream()
                    .flatMap(q -> q.clarification().stream())
                    .findFirst()
                    .orElseThrow(() -> new Failure(Code.CONFLICT));
            return new ClarificationPreparation(null, row, previous, condition);
        });
    }

    @Override
    public ClarificationOutcome submitClarification(
            Owner owner,
            UUID taskId,
            UUID continuationToken,
            long expectedDbVersion,
            long expectedSnapshotVersion,
            String idempotencyKey,
            String requestSha256,
            Map<String, String> updatedConditions,
            ResultEnvelope previousResult,
            Limits limits,
            String traceId,
            Instant now) {
        Objects.requireNonNull(owner);
        Objects.requireNonNull(taskId);
        Objects.requireNonNull(continuationToken);
        Objects.requireNonNull(idempotencyKey);
        Objects.requireNonNull(requestSha256);
        Objects.requireNonNull(previousResult);
        Objects.requireNonNull(limits);
        Objects.requireNonNull(now);

        String resolvedTrace = RuleAgentTraceContext.resolveOrGenerate(traceId);
        UUID nextTurnId = UUID.randomUUID();
        UUID nextRunId = UUID.randomUUID();
        long nextSnapshotVersion = expectedSnapshotVersion + 1;
        String conditionsJson = writeJson(updatedConditions == null ? Map.of() : updatedConditions);
        String previousResultJson = writeJson(previousResult);

        try {
            ClarificationOutcome outcome = writeTx.execute(status -> {
                if (atomicCapacityLockEnabled) {
                    // 创建、澄清和取消共享幂等键配额，先锁 GLOBAL，避免并发通过容量检查后超发。
                    acquireGlobalCapacityLock();
                }
                purgeExpiredIdempotency(now);
                Optional<Accepted> duplicate = findIdempotency(owner, RequestAction.MESSAGE, idempotencyKey, requestSha256, now);
                if (duplicate.isPresent()) {
                    return new ClarificationOutcome(duplicate.get(), null);
                }
                checkIdempotencyCapacity(limits, now);

                int updated = jdbc.update("""
                        UPDATE rule_agent_task
                        SET status = 'QUEUED',
                            version = version + 1,
                            snapshot_version = ?,
                            turn_id = ?,
                            run_id = ?,
                            continuation_token = NULL,
                            waiting_expires_at = NULL,
                            lease_expires_at = NULL,
                            run_count = run_count + 1,
                            conditions_json = ?,
                            previous_result_json = ?,
                            snapshot_json = NULL,
                            trace_id = ?,
                            failure_code = NULL,
                            updated_at = ?
                        WHERE task_id = ?
                          AND owner_actor_id = ?
                          AND owner_session_nonce = ?
                          AND status = 'WAITING_USER'
                          AND version = ?
                          AND snapshot_version = ?
                          AND continuation_token = ?
                        """,
                        nextSnapshotVersion, nextTurnId, nextRunId, conditionsJson, previousResultJson,
                        resolvedTrace, Timestamp.from(now),
                        taskId, owner.actorId(), owner.sessionNonce(), expectedDbVersion,
                        expectedSnapshotVersion, continuationToken);

                if (updated != 1) {
                    return null;
                }

                TaskRecord row = loadById(taskId).orElseThrow();
                insertIdempotency(owner, RequestAction.MESSAGE, idempotencyKey, requestSha256,
                        taskId, nextTurnId, nextRunId, nextSnapshotVersion, resolvedTrace, row.expiresAt(), now);
                insertAuditEvent(
                        taskId,
                        nextTurnId,
                        nextRunId,
                        resolvedTrace,
                        "TASK_CLARIFICATION_RESUMED",
                        DbTaskStatus.WAITING_USER.name(),
                        DbTaskStatus.QUEUED.name(),
                        null,
                        null,
                        writeJson(Map.of(
                                "turnId", nextTurnId.toString(),
                                "runId", nextRunId.toString(),
                                "snapshotVersion", nextSnapshotVersion,
                                "dbVersion", row.dbVersion())),
                        now);
                return new ClarificationOutcome(
                        new Accepted(taskId, nextTurnId, nextRunId, nextSnapshotVersion, false),
                        row);
            });
            if (outcome != null) {
                return outcome;
            }
        } catch (DataAccessException ex) {
            if (!isUniqueViolation(ex)) {
                throw ex;
            }
        }

        // CAS 返回 0 或并发唯一冲突：独立新事务复查同键是否已由并发请求成功提交，保证同键返回幂等结果、异键返回 409。
        Accepted winner = readTx.execute(status ->
                findIdempotency(owner, RequestAction.MESSAGE, idempotencyKey, requestSha256, now)
                        .orElseThrow(() -> new Failure(Code.CONFLICT)));
        return new ClarificationOutcome(winner, null);
    }

    @Override
    public Accepted recordCancelRequest(
            Owner owner,
            UUID taskId,
            UUID runId,
            long snapshotVersion,
            String idempotencyKey,
            String requestSha256,
            Limits limits,
            String traceId,
            Instant now) {
        Objects.requireNonNull(owner);
        Objects.requireNonNull(taskId);
        Objects.requireNonNull(runId);
        Objects.requireNonNull(idempotencyKey);
        Objects.requireNonNull(requestSha256);
        Objects.requireNonNull(limits);
        Objects.requireNonNull(now);
        String resolvedTrace = RuleAgentTraceContext.resolveOrGenerate(traceId);

        try {
            Accepted created = writeTx.execute(status -> {
                if (atomicCapacityLockEnabled) {
                    // 固定顺序为容量锁 GLOBAL → 容量锁 ACTOR:<uuid>（创建时）→ 任务行。
                    // 先锁 GLOBAL 再锁任务行及检查配额，避免跨操作超发及与创建、事务 B、租约回收形成环路。
                    acquireGlobalCapacityLock();
                }
                purgeExpiredIdempotency(now);
                Optional<Accepted> duplicate = findIdempotency(owner, RequestAction.CANCEL, idempotencyKey, requestSha256, now);
                if (duplicate.isPresent()) {
                    return duplicate.get();
                }
                // 同一任务的取消、事务 B 和租约回收都在这行排序，避免先通知线程后落库失败。
                TaskRecord row = loadOwned(owner, taskId, now, true);
                duplicate = findIdempotency(owner, RequestAction.CANCEL, idempotencyKey, requestSha256, now);
                if (duplicate.isPresent()) {
                    return duplicate.get();
                }
                if ((row.status() != DbTaskStatus.QUEUED && row.status() != DbTaskStatus.RUNNING)
                        || row.snapshotVersion() != snapshotVersion || !row.runId().equals(runId)) {
                    throw new Failure(Code.CONFLICT);
                }
                checkIdempotencyCapacity(limits, now);
                insertIdempotency(owner, RequestAction.CANCEL, idempotencyKey, requestSha256,
                        taskId, row.turnId(), runId, snapshotVersion, resolvedTrace, row.expiresAt(), now);
                if (row.cancelRequestedAt() == null) {
                    // 意图不改变运行身份或版本，原执行者仍可用现有 CAS 提交 STOPPED。
                    jdbc.update("UPDATE rule_agent_task SET cancel_requested_at = ? WHERE task_id = ?",
                            Timestamp.from(now), taskId);
                    insertAuditEvent(
                            taskId, row.turnId(), runId, resolvedTrace, "TASK_CANCEL_REQUESTED",
                            row.status().name(), row.status().name(), null, null,
                            writeJson(Map.of("turnId", row.turnId().toString(),
                                    "runId", runId.toString(), "snapshotVersion", snapshotVersion)), now);
                }
                return new Accepted(taskId, row.turnId(), runId, snapshotVersion, false);
            });
            if (created != null) {
                return created;
            }
        } catch (DataAccessException ex) {
            if (!isUniqueViolation(ex)) {
                throw ex;
            }
        }

        return readTx.execute(status ->
                findIdempotency(owner, RequestAction.CANCEL, idempotencyKey, requestSha256, now)
                        .orElseThrow(() -> new Failure(Code.CONFLICT)));
    }

    @Override
    public TaskRecord findTask(Owner owner, UUID taskId, Instant now) {
        Objects.requireNonNull(owner);
        Objects.requireNonNull(taskId);
        Objects.requireNonNull(now);
        return readTx.execute(status -> loadOwned(owner, taskId, now, false));
    }

    @Override
    public Optional<TaskRecord> findTaskForExecution(UUID taskId) {
        Objects.requireNonNull(taskId);
        return readTx.execute(status -> loadById(taskId));
    }

    @Override
    public Accepted lookupIdempotency(Owner owner, RequestAction action, String idempotencyKey, Instant now) {
        Objects.requireNonNull(owner);
        Objects.requireNonNull(action);
        Objects.requireNonNull(idempotencyKey);
        Objects.requireNonNull(now);
        return readTx.execute(status -> {
            List<IdempotencyRow> rows = jdbc.query("""
                    SELECT request_sha256, task_id, turn_id, run_id, snapshot_version, expires_at
                    FROM rule_agent_task_idempotency
                    WHERE owner_actor_id = ?
                      AND owner_session_nonce = ?
                      AND action = ?
                      AND idempotency_key = ?
                    """,
                    (rs, idx) -> new IdempotencyRow(
                            rs.getString("request_sha256"),
                            rs.getObject("task_id", UUID.class),
                            rs.getObject("turn_id", UUID.class),
                            rs.getObject("run_id", UUID.class),
                            rs.getLong("snapshot_version"),
                            rs.getTimestamp("expires_at").toInstant()),
                    owner.actorId(), owner.sessionNonce(), action.name(), idempotencyKey);
            if (rows.isEmpty()) {
                throw new Failure(Code.NOT_AVAILABLE);
            }
            IdempotencyRow row = rows.getFirst();
            if (!now.isBefore(row.expiresAt())) {
                throw new Failure(Code.EXPIRED);
            }
            return new Accepted(row.taskId(), row.turnId(), row.runId(), row.snapshotVersion(), false);
        });
    }

    @Override
    public List<ReapedTask> reapExpiredLeases(Instant now, int batchLimit) {
        Objects.requireNonNull(now);
        if (batchLimit < 1) {
            throw new IllegalArgumentException("batchLimit 必须大于 0");
        }
        return writeTx.execute(status -> {
            Timestamp nowTs = Timestamp.from(now);
            // PG16 与测试使用的 H2 2.3 均支持此语法。取锁和状态推进同事务，重派在提交后执行。
            List<TaskRecord> candidates = jdbc.query(
                    "SELECT " + TASK_COLUMNS + """
                            FROM rule_agent_task
                            WHERE status = 'QUEUED' AND cancel_requested_at IS NOT NULL
                            ORDER BY cancel_requested_at, task_id
                            LIMIT ? FOR UPDATE SKIP LOCKED
                            """,
                    this::mapTaskRow, batchLimit);
            int remaining = batchLimit - candidates.size();
            if (remaining > 0) {
                // 背压延期留在 QUEUED 的未取消任务过期后也必须收敛终态，否则将长期占死容量配额。
                candidates.addAll(jdbc.query(
                        "SELECT " + TASK_COLUMNS + """
                                FROM rule_agent_task
                                WHERE status = 'QUEUED'
                                  AND cancel_requested_at IS NULL
                                  AND expires_at <= ?
                                ORDER BY expires_at, task_id
                                LIMIT ? FOR UPDATE SKIP LOCKED
                                """,
                        this::mapTaskRow, nowTs, remaining));
            }
            remaining = batchLimit - candidates.size();
            if (remaining > 0) {
                // 租约到期与总有效期均统一采用 <=（即 !now.isBefore(...)）与开跑前检查对齐，同时防止已过总有效期的 RUNNING 任务滞留占配额。
                candidates.addAll(jdbc.query(
                        "SELECT " + TASK_COLUMNS + """
                                FROM rule_agent_task
                                WHERE status = 'RUNNING'
                                  AND (lease_expires_at <= ? OR expires_at <= ?)
                                ORDER BY CASE
                                    WHEN lease_expires_at IS NULL OR expires_at < lease_expires_at THEN expires_at
                                    ELSE lease_expires_at
                                END, task_id
                                LIMIT ? FOR UPDATE SKIP LOCKED
                                """,
                        this::mapTaskRow, nowTs, nowTs, remaining));
            }
            return candidates.stream().map(candidate -> reapSingle(candidate, now)).toList();
        });
    }

    @Override
    public List<ClaimedExecution> claimOrphanQueuedTasks(
            Instant now,
            Duration minQueueAge,
            Duration leaseDuration,
            int batchLimit) {
        Objects.requireNonNull(now);
        Objects.requireNonNull(minQueueAge);
        Objects.requireNonNull(leaseDuration);
        if (minQueueAge.isNegative()) {
            throw new IllegalArgumentException("minQueueAge 不能为负数");
        }
        if (leaseDuration.isZero() || leaseDuration.isNegative()) {
            throw new IllegalArgumentException("leaseDuration 必须大于 0");
        }
        if (batchLimit < 1) {
            throw new IllegalArgumentException("batchLimit 必须大于 0");
        }
        Instant cutoff = now.minus(minQueueAge);
        Instant leaseExpiresAt = now.plus(leaseDuration);
        Timestamp cutoffTs = Timestamp.from(cutoff);
        Timestamp nowTs = Timestamp.from(now);
        Timestamp leaseTs = Timestamp.from(leaseExpiresAt);

        return writeTx.execute(status -> {
            // 与正常 claimForExecution 共用 RUNNING + lease_expires_at 状态机，严格按 updated_at 宽限期防撞车并排除已取消行。
            List<QueuedOrphanRow> candidates = jdbc.query(
                    "SELECT " + TASK_COLUMNS + ", updated_at " + """
                            FROM rule_agent_task
                            WHERE status = 'QUEUED'
                              AND cancel_requested_at IS NULL
                              AND updated_at <= ?
                              AND expires_at > ?
                            ORDER BY updated_at ASC, task_id ASC
                            LIMIT ? FOR UPDATE SKIP LOCKED
                            """,
                    (rs, rowNum) -> new QueuedOrphanRow(
                            mapTaskRow(rs, rowNum),
                            rs.getTimestamp("updated_at").toInstant()),
                    cutoffTs, nowTs, batchLimit);
            List<ClaimedExecution> claimed = new ArrayList<>(candidates.size());
            for (QueuedOrphanRow item : candidates) {
                TaskRecord row = item.task();
                int updated = jdbc.update("""
                        UPDATE rule_agent_task
                        SET status = 'RUNNING',
                            started_at = COALESCE(started_at, ?),
                            lease_expires_at = ?,
                            version = version + 1,
                            updated_at = ?
                        WHERE task_id = ?
                          AND run_id = ?
                          AND status = 'QUEUED'
                          AND version = ?
                          AND cancel_requested_at IS NULL
                          AND expires_at > ?
                        """,
                        nowTs, leaseTs, nowTs,
                        row.taskId(), row.runId(), row.dbVersion(), nowTs);
                if (updated != 1) {
                    continue;
                }
                long nextDbVersion = row.dbVersion() + 1;
                long queueWaitMs = Math.max(0L, Duration.between(item.updatedAt(), now).toMillis());
                insertAuditEvent(
                        row.taskId(),
                        row.turnId(),
                        row.runId(),
                        row.traceId(),
                        "TASK_CLAIMED",
                        DbTaskStatus.QUEUED.name(),
                        DbTaskStatus.RUNNING.name(),
                        queueWaitMs,
                        null,
                        writeJson(Map.of(
                                "turnId", row.turnId().toString(),
                                "runId", row.runId().toString(),
                                "dbVersion", nextDbVersion,
                                "retryCount", row.retryCount(),
                                "queueWaitMs", queueWaitMs,
                                "leaseExpiresAt", leaseExpiresAt.toString(),
                                "recoveredOrphan", true)),
                        now);
                claimed.add(new ClaimedExecution(
                        row.taskId(),
                        row.owner(),
                        row.question(),
                        nextDbVersion,
                        row.snapshotVersion(),
                        row.turnId(),
                        row.runId(),
                        row.runCount(),
                        row.clarificationCount(),
                        row.modelAttempts(),
                        row.traceId(),
                        row.conditions(),
                        leaseExpiresAt));
            }
            return List.copyOf(claimed);
        });
    }

    @Override
    public boolean releaseClaimedExecutionToQueued(
            UUID taskId,
            UUID expectedRunId,
            long claimedDbVersion,
            Instant now,
            String traceId) {
        Objects.requireNonNull(taskId);
        Objects.requireNonNull(expectedRunId);
        Objects.requireNonNull(now);
        String resolvedTrace = RuleAgentTraceContext.resolveOrGenerate(traceId);
        Timestamp nowTs = Timestamp.from(now);

        Boolean released = writeTx.execute(status -> {
            // 仅重置 RUNNING -> QUEUED 并清空租约：不消耗 retry_count，也不清除并发到达的 cancel_requested_at。
            int updated = jdbc.update("""
                    UPDATE rule_agent_task
                    SET status = 'QUEUED',
                        lease_expires_at = NULL,
                        version = version + 1,
                        updated_at = ?
                    WHERE task_id = ?
                      AND run_id = ?
                      AND status = 'RUNNING'
                      AND version = ?
                    """,
                    nowTs, taskId, expectedRunId, claimedDbVersion);
            if (updated != 1) {
                return Boolean.FALSE;
            }
            TaskRecord row = loadById(taskId).orElseThrow();
            insertAuditEvent(
                    taskId,
                    row.turnId(),
                    row.runId(),
                    resolvedTrace,
                    "TASK_DISPATCH_RELEASED",
                    DbTaskStatus.RUNNING.name(),
                    DbTaskStatus.QUEUED.name(),
                    null,
                    null,
                    writeJson(Map.of(
                            "turnId", row.turnId().toString(),
                            "runId", row.runId().toString(),
                            "dbVersion", row.dbVersion(),
                            "reason", "LOCAL_DISPATCH_FAILED")),
                    now);
            return Boolean.TRUE;
        });
        return Boolean.TRUE.equals(released);
    }

    @Override
    public List<AuditEvent> listAuditEvents(UUID taskId) {
        return listAuditEvents("task_id = ?", Objects.requireNonNull(taskId));
    }

    @Override
    public List<AuditEvent> listAuditEventsByTraceId(String traceId) {
        return listAuditEvents("trace_id = ?", Objects.requireNonNull(traceId));
    }

    private List<AuditEvent> listAuditEvents(String filter, Object key) {
        return readTx.execute(status -> jdbc.query("""
                SELECT id, task_id, trace_id, event_type, from_status, to_status,
                       latency_ms, token_usage_json, detail_json, created_at, ttft_ms
                FROM task_audit_events
                WHERE %s
                ORDER BY created_at ASC, seq ASC
                """.formatted(filter),
                (rs, idx) -> new AuditEvent(
                        rs.getObject("id", UUID.class),
                        rs.getObject("task_id", UUID.class),
                        rs.getString("trace_id"),
                        rs.getString("event_type"),
                        rs.getString("from_status"),
                        rs.getString("to_status"),
                        rs.getObject("latency_ms", Long.class),
                        rs.getString("token_usage_json"),
                        rs.getString("detail_json"),
                        rs.getTimestamp("created_at").toInstant(),
                        rs.getObject("ttft_ms", Long.class)),
                key));
    }

    private ReapedTask reapSingle(TaskRecord candidate, Instant now) {
        boolean cancelled = candidate.cancelRequestedAt() != null;
        // 总有效期 expires_at 对 QUEUED 与 RUNNING 同等生效，防止已超 TTL 的租约再重排为 QUEUED 继续浪费一轮。
        boolean taskExpired = !now.isBefore(candidate.expiresAt());
        if (!cancelled && !taskExpired && candidate.retryCount() < candidate.maxRetries()) {
            UUID nextRunId = UUID.randomUUID();
            int nextRetry = candidate.retryCount() + 1;
            jdbc.update("""
                    UPDATE rule_agent_task
                    SET status = 'QUEUED',
                        lease_expires_at = NULL,
                        retry_count = ?,
                        run_id = ?,
                        version = version + 1,
                        updated_at = ?
                    WHERE task_id = ?
                    """,
                    nextRetry, nextRunId, Timestamp.from(now), candidate.taskId());
            long nextDbVersion = candidate.dbVersion() + 1;
            insertAuditEvent(
                    candidate.taskId(),
                    candidate.turnId(),
                    nextRunId,
                    candidate.traceId(),
                    "LEASE_REAPED_RETRY",
                    DbTaskStatus.RUNNING.name(),
                    DbTaskStatus.QUEUED.name(),
                    null,
                    null,
                    writeJson(Map.of(
                            "turnId", candidate.turnId().toString(),
                            "previousRunId", candidate.runId().toString(),
                            "newRunId", nextRunId.toString(),
                            "retryCount", nextRetry,
                            "maxRetries", candidate.maxRetries())),
                    now);
            return new ReapedTask(
                    candidate.taskId(),
                    candidate.owner(),
                    candidate.question(),
                    ReapAction.RETRY,
                    nextDbVersion,
                    candidate.snapshotVersion(),
                    candidate.turnId(),
                    candidate.runId(),
                    nextRunId,
                    nextRetry,
                    candidate.traceId(),
                    candidate.conditions(),
                    candidate.previousResult());
        }

        long nextSnapshotVersion = candidate.snapshotVersion() + 1;
        DbTaskStatus terminalStatus = cancelled ? DbTaskStatus.STOPPED : DbTaskStatus.FAILED;
        String failureCode = cancelled ? "CANCELLED" : (taskExpired ? "TASK_EXPIRED" : "LEASE_EXPIRED_MAX_RETRIES");
        String eventType = cancelled
                ? "TASK_STOPPED"
                : (taskExpired
                        ? (candidate.status() == DbTaskStatus.QUEUED ? "QUEUED_TASK_EXPIRED" : "TASK_EXPIRED_FAILED")
                        : "LEASE_REAPED_FAILED");
        TaskSnapshot snapshot = buildReapedSnapshot(candidate, nextSnapshotVersion, cancelled, taskExpired);
        Timestamp nowTs = Timestamp.from(now);
        jdbc.update("""
                UPDATE rule_agent_task
                SET status = ?,
                    lease_expires_at = NULL,
                    cancel_requested_at = NULL,
                    failure_code = ?,
                    snapshot_version = ?,
                    snapshot_json = ?,
                    previous_result_json = NULL,
                    finished_at = ?,
                    final_coverage = 'NONE',
                    version = version + 1,
                    updated_at = ?
                WHERE task_id = ?
                """,
                terminalStatus.name(), failureCode, nextSnapshotVersion, writeJson(snapshot), nowTs, nowTs,
                candidate.taskId());
        insertAuditEvent(
                candidate.taskId(),
                candidate.turnId(),
                candidate.runId(),
                candidate.traceId(),
                eventType,
                candidate.status().name(),
                terminalStatus.name(),
                null,
                null,
                writeJson(Map.of(
                        "turnId", candidate.turnId().toString(),
                        "runId", candidate.runId().toString(),
                        "failureCode", failureCode,
                        "coverage", "NONE",
                        "retryCount", candidate.retryCount(),
                        "maxRetries", candidate.maxRetries())),
                now);
        return new ReapedTask(
                candidate.taskId(),
                candidate.owner(),
                candidate.question(),
                cancelled ? ReapAction.STOPPED : ReapAction.FAILED,
                candidate.dbVersion() + 1,
                nextSnapshotVersion,
                candidate.turnId(),
                candidate.runId(),
                candidate.runId(),
                candidate.retryCount(),
                candidate.traceId(),
                candidate.conditions(),
                null);
    }

    static TaskSnapshot buildReapedSnapshot(TaskRecord candidate, long snapshotVersion, boolean cancelled) {
        return buildReapedSnapshot(candidate, snapshotVersion, cancelled, false);
    }

    static TaskSnapshot buildReapedSnapshot(
            TaskRecord candidate,
            long snapshotVersion,
            boolean cancelled,
            boolean taskExpired) {
        String issueId = cancelled ? "cancelled" : (taskExpired ? "task-expired" : "lease-expired");
        String message = cancelled
                ? "本轮已停止，未完成的部分不作结论。"
                : (taskExpired
                        ? (candidate.status() == DbTaskStatus.QUEUED
                                ? "任务在排队等待期间已超过有效期（TASK_EXPIRED）。"
                                : "任务在执行期间已超过总有效期（TASK_EXPIRED）。")
                        : "任务执行租约超时且已达到最大重试次数（LEASE_EXPIRED_MAX_RETRIES）。");
        var issue = new RuleAgentContract.Issue(
                issueId,
                RuleAgentContract.IssueKind.PROCESSING_FAILURE,
                cancelled ? RuleAgentContract.ReasonCode.CANCELLED : RuleAgentContract.ReasonCode.TASK_EXECUTION_UNAVAILABLE,
                message,
                "请查询任务状态后重新发起查证。");
        var questions = RuleAgentTaskStore.splitQuestions(candidate.question());
        var items = questions.stream()
                .map(q -> new RuleAgentContract.Subquestion(
                        q.id(), RuleAgentContract.Coverage.NONE, List.of(), List.of(issue), List.of()))
                .toList();
        var envelope = new ResultEnvelope(
                snapshotVersion,
                candidate.runId(),
                "unavailable",
                "2025.9.2",
                RuleAgentContract.Coverage.NONE,
                items,
                List.of(),
                List.of());
        var execution = new RuleAgentContract.Execution(
                RuleAgentContract.Mode.ONLINE,
                0,
                0,
                false,
                RuleAgentContract.AnswerSource.NONE,
                RuleAgentContract.ReplayCoverage.NOT_APPLICABLE);
        return new TaskSnapshot(
                RuleAgentContract.SCHEMA_VERSION,
                candidate.taskId(),
                candidate.turnId(),
                candidate.runId(),
                snapshotVersion,
                cancelled ? RuleAgentContract.TaskStatus.STOPPED : RuleAgentContract.TaskStatus.FAILED,
                cancelled ? AgentRunState.CANCELLED : AgentRunState.FAILED,
                true,
                envelope,
                null,
                execution);
    }

    private Optional<Accepted> findIdempotency(
            Owner owner,
            RequestAction action,
            String idempotencyKey,
            String requestSha256,
            Instant now) {
        List<IdempotencyRow> rows = jdbc.query("""
                SELECT request_sha256, task_id, turn_id, run_id, snapshot_version, expires_at
                FROM rule_agent_task_idempotency
                WHERE owner_actor_id = ?
                  AND owner_session_nonce = ?
                  AND action = ?
                  AND idempotency_key = ?
                """,
                (rs, idx) -> new IdempotencyRow(
                        rs.getString("request_sha256"),
                        rs.getObject("task_id", UUID.class),
                        rs.getObject("turn_id", UUID.class),
                        rs.getObject("run_id", UUID.class),
                        rs.getLong("snapshot_version"),
                        rs.getTimestamp("expires_at").toInstant()),
                owner.actorId(), owner.sessionNonce(), action.name(), idempotencyKey);
        if (rows.isEmpty()) {
            return Optional.empty();
        }
        IdempotencyRow row = rows.getFirst();
        if (!now.isBefore(row.expiresAt())) {
            return Optional.empty();
        }
        if (!row.requestSha256().equals(requestSha256)) {
            throw new Failure(Code.CONFLICT);
        }
        return Optional.of(new Accepted(row.taskId(), row.turnId(), row.runId(), row.snapshotVersion(), true));
    }

    private void purgeExpiredIdempotency(Instant now) {
        jdbc.update("DELETE FROM rule_agent_task_idempotency WHERE expires_at <= ?", Timestamp.from(now));
    }

    private void checkIdempotencyCapacity(Limits limits, Instant now) {
        Long count = jdbc.queryForObject(
                "SELECT count(*) FROM rule_agent_task_idempotency WHERE expires_at > ?",
                Long.class, Timestamp.from(now));
        if (count != null && count >= limits.maxRequestKeys()) {
            throw new Failure(Code.CAPACITY);
        }
    }

    private void acquireGlobalCapacityLock() {
        List<String> global = jdbc.queryForList(
                "SELECT scope_key FROM rule_agent_capacity_lock WHERE scope_key = ? FOR UPDATE", String.class, "GLOBAL");
        if (global.isEmpty()) {
            throw new IllegalStateException("rule_agent_capacity_lock 缺少 GLOBAL 种子行");
        }
    }

    private void acquireCreateCapacityLocks(Owner owner) {
        acquireGlobalCapacityLock();
        // 固定先锁全局再锁主体，全局锁保证主体行首次插入时没有其他创建事务竞争。
        String lockScope = "SELECT scope_key FROM rule_agent_capacity_lock WHERE scope_key = ? FOR UPDATE";
        String actorScope = "ACTOR:" + owner.actorId();
        if (jdbc.queryForList(lockScope, String.class, actorScope).isEmpty()) {
            jdbc.update("INSERT INTO rule_agent_capacity_lock(scope_key) VALUES (?)", actorScope);
        }
    }

    private void checkCapacityForCreate(Owner owner, Limits limits, Instant now) {
        checkIdempotencyCapacity(limits, now);
        Timestamp nowTs = Timestamp.from(now);
        Long totalTasks = jdbc.queryForObject(
                "SELECT count(*) FROM rule_agent_task WHERE expires_at > ? OR status IN ('QUEUED', 'RUNNING')",
                Long.class, nowTs);
        if (totalTasks != null && totalTasks >= limits.maxTasks()) {
            throw new Failure(Code.CAPACITY);
        }
        Long actorTasks = jdbc.queryForObject(
                "SELECT count(*) FROM rule_agent_task WHERE owner_actor_id = ? AND (expires_at > ? OR status IN ('QUEUED', 'RUNNING'))",
                Long.class, owner.actorId(), nowTs);
        if (actorTasks != null && actorTasks >= limits.maxTasksPerActor()) {
            throw new Failure(Code.CAPACITY);
        }
    }

    private void insertIdempotency(
            Owner owner,
            RequestAction action,
            String idempotencyKey,
            String requestSha256,
            UUID taskId,
            UUID turnId,
            UUID runId,
            long snapshotVersion,
            String traceId,
            Instant expiresAt,
            Instant now) {
        jdbc.update("""
                INSERT INTO rule_agent_task_idempotency(
                    id, owner_actor_id, owner_session_nonce, action, idempotency_key, request_sha256,
                    task_id, turn_id, run_id, snapshot_version, trace_id, expires_at, created_at
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """,
                UUID.randomUUID(), owner.actorId(), owner.sessionNonce(), action.name(), idempotencyKey, requestSha256,
                taskId, turnId, runId, snapshotVersion, traceId, Timestamp.from(expiresAt), Timestamp.from(now));
    }

    private void insertAuditEvent(
            UUID taskId,
            UUID turnId,
            UUID runId,
            String traceId,
            String eventType,
            String fromStatus,
            String toStatus,
            Long latencyMs,
            String tokenUsageJson,
            String detailJson,
            Instant now) {
        insertAuditEvent(taskId, turnId, runId, traceId, eventType, fromStatus, toStatus, latencyMs,
                tokenUsageJson, detailJson, now, null);
    }

    private void insertAuditEvent(
            UUID taskId,
            UUID turnId,
            UUID runId,
            String traceId,
            String eventType,
            String fromStatus,
            String toStatus,
            Long latencyMs,
            String tokenUsageJson,
            String detailJson,
            Instant now,
            Long ttftMs) {
        jdbc.update("""
                INSERT INTO task_audit_events(
                    id, task_id, turn_id, run_id, trace_id, event_type, from_status, to_status,
                    latency_ms, token_usage_json, detail_json, created_at, ttft_ms
                ) VALUES (?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?, ?)
                """, ps -> {
            ps.setObject(1, UUID.randomUUID());
            ps.setObject(2, taskId);
            if (turnId == null) {
                ps.setNull(3, Types.OTHER);
            } else {
                ps.setObject(3, turnId);
            }
            if (runId == null) {
                ps.setNull(4, Types.OTHER);
            } else {
                ps.setObject(4, runId);
            }
            ps.setString(5, traceId);
            ps.setString(6, eventType);
            if (fromStatus == null) {
                ps.setNull(7, Types.VARCHAR);
            } else {
                ps.setString(7, fromStatus);
            }
            ps.setString(8, toStatus);
            if (latencyMs == null) {
                ps.setNull(9, Types.BIGINT);
            } else {
                ps.setLong(9, latencyMs);
            }
            if (tokenUsageJson == null) {
                ps.setNull(10, Types.VARCHAR);
            } else {
                ps.setString(10, tokenUsageJson);
            }
            ps.setString(11, detailJson == null ? "{}" : detailJson);
            ps.setTimestamp(12, Timestamp.from(now));
            ps.setObject(13, ttftMs, Types.BIGINT);
        });
    }

    private TaskRecord loadOwned(Owner owner, UUID taskId, Instant now, boolean lock) {
        List<TaskRecord> owned = jdbc.query("SELECT " + TASK_COLUMNS + """
                FROM rule_agent_task
                WHERE task_id = ? AND owner_actor_id = ? AND owner_session_nonce = ?
                """ + (lock ? " FOR UPDATE" : ""), this::mapTaskRow,
                taskId, owner.actorId(), owner.sessionNonce());
        if (owned.isEmpty()) {
            throw new Failure(Code.NOT_AVAILABLE);
        }
        TaskRecord row = owned.getFirst();
        if (!now.isBefore(row.expiresAt())) {
            throw new Failure(Code.EXPIRED);
        }
        return row;
    }

    private Optional<TaskRecord> loadById(UUID taskId) {
        List<TaskRecord> rows = jdbc.query(
                "SELECT " + TASK_COLUMNS + " FROM rule_agent_task WHERE task_id = ?",
                this::mapTaskRow,
                taskId);
        return rows.isEmpty() ? Optional.empty() : Optional.of(rows.getFirst());
    }

    private TaskRecord mapTaskRow(ResultSet rs, int rowNum) throws SQLException {
        UUID taskId = rs.getObject("task_id", UUID.class);
        Owner owner = new Owner(
                rs.getObject("owner_actor_id", UUID.class),
                rs.getObject("owner_session_nonce", UUID.class));
        Timestamp leaseTs = rs.getTimestamp("lease_expires_at");
        Timestamp cancelTs = rs.getTimestamp("cancel_requested_at");
        Timestamp waitingTs = rs.getTimestamp("waiting_expires_at");
        Map<String, String> conditions = readJson(rs.getString("conditions_json"), STRING_MAP_TYPE);
        TaskSnapshot snapshot = readJson(rs.getString("snapshot_json"), TaskSnapshot.class);
        ResultEnvelope previousResult = readJson(rs.getString("previous_result_json"), ResultEnvelope.class);
        return new TaskRecord(
                taskId,
                owner,
                rs.getString("question"),
                DbTaskStatus.valueOf(rs.getString("status")),
                rs.getLong("version"),
                rs.getLong("snapshot_version"),
                rs.getObject("turn_id", UUID.class),
                rs.getObject("run_id", UUID.class),
                rs.getObject("continuation_token", UUID.class),
                leaseTs == null ? null : leaseTs.toInstant(),
                cancelTs == null ? null : cancelTs.toInstant(),
                rs.getInt("retry_count"),
                rs.getInt("max_retries"),
                rs.getInt("run_count"),
                rs.getInt("clarification_count"),
                rs.getInt("model_attempts"),
                rs.getString("trace_id"),
                rs.getString("failure_code"),
                conditions == null ? Map.of() : conditions,
                snapshot,
                previousResult,
                waitingTs == null ? null : waitingTs.toInstant(),
                rs.getTimestamp("expires_at").toInstant());
    }

    private static String auditEventTypeForCompletion(DbTaskStatus status) {
        return switch (status) {
            case WAITING_USER -> "TASK_WAITING_USER";
            case RESOLVED -> "TASK_COMPLETED";
            case STOPPED -> "TASK_STOPPED";
            case FAILED -> "TASK_FAILED";
            default -> "TASK_UPDATED";
        };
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

    private static String writeJson(Object value) {
        try {
            return PERSISTENCE_JSON.writeValueAsString(value);
        } catch (Exception invalid) {
            throw new IllegalStateException("任务持久化 JSON 序列化失败", invalid);
        }
    }

    private static <T> T readJson(String raw, Class<T> type) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return PERSISTENCE_JSON.readValue(raw, type);
        } catch (Exception invalid) {
            throw new IllegalStateException("任务持久化 JSON 反序列化失败", invalid);
        }
    }

    private static <T> T readJson(String raw, TypeReference<T> type) {
        if (raw == null || raw.isBlank()) {
            return null;
        }
        try {
            return PERSISTENCE_JSON.readValue(raw, type);
        } catch (Exception invalid) {
            throw new IllegalStateException("任务持久化 Map JSON 反序列化失败", invalid);
        }
    }

    private record PreClaimRow(UUID turnId, Instant updatedAt) {
    }

    private record QueuedOrphanRow(TaskRecord task, Instant updatedAt) {
    }

    private record IdempotencyRow(
            String requestSha256,
            UUID taskId,
            UUID turnId,
            UUID runId,
            long snapshotVersion,
            Instant expiresAt) {
    }
}
