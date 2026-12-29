package com.zhku.knowledge.ruleagent;

import com.zhku.agent.agent.runtime.AgentRunState;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Clarification;
import com.zhku.knowledge.ruleagent.RuleAgentContract.ReasonCode;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Owner;
import com.zhku.knowledge.ruleagent.RuleAgentContract.RequestAction;
import com.zhku.knowledge.ruleagent.RuleAgentContract.ResultEnvelope;
import com.zhku.knowledge.ruleagent.RuleAgentContract.TaskSnapshot;
import java.time.Duration;
import java.time.Instant;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * 规则查证异步任务状态机仓储接口。
 *
 * <p>主状态以任务表 {@code status + version} 为唯一真相，{@code task_audit_events} 仅作只追加审计；
 * 所有状态跃迁方法均应表现为短事务，绝不允许在数据库事务或锁内执行外部检索或模型调用。</p>
 */
public interface RuleAgentTaskStateRepository {

    enum DbTaskStatus {
        QUEUED,
        RUNNING,
        WAITING_USER,
        RESOLVED,
        STOPPED,
        FAILED;

        public boolean isTerminal() {
            return this == RESOLVED || this == STOPPED || this == FAILED;
        }
    }

    enum ReapAction {
        RETRY,
        FAILED,
        STOPPED
    }

    record ReliabilityConfig(
            Duration leaseDuration,
            int maxRetries,
            int reaperBatchSize,
            Duration orphanQueueGracePeriod) {
        public static final Duration DEFAULT_ORPHAN_QUEUE_GRACE_PERIOD = Duration.ofSeconds(5);

        public ReliabilityConfig(Duration leaseDuration, int maxRetries, int reaperBatchSize) {
            this(leaseDuration, maxRetries, reaperBatchSize, DEFAULT_ORPHAN_QUEUE_GRACE_PERIOD);
        }

        public ReliabilityConfig {
            Objects.requireNonNull(leaseDuration, "租约时长不能为空");
            if (leaseDuration.isZero() || leaseDuration.isNegative()) {
                throw new IllegalArgumentException("租约时长必须大于 0");
            }
            if (maxRetries < 0 || maxRetries > 16) {
                throw new IllegalArgumentException("最大重试次数必须位于 0..16");
            }
            if (reaperBatchSize < 1 || reaperBatchSize > 256) {
                throw new IllegalArgumentException("租约回收批大小必须位于 1..256");
            }
            Objects.requireNonNull(orphanQueueGracePeriod, "孤儿排队宽限期不能为空");
            if (orphanQueueGracePeriod.isNegative()) {
                throw new IllegalArgumentException("孤儿排队宽限期不能为负数");
            }
        }

        public static ReliabilityConfig defaults() {
            return new ReliabilityConfig(Duration.ofSeconds(120), 2, 32, DEFAULT_ORPHAN_QUEUE_GRACE_PERIOD);
        }
    }

    record TaskRecord(
            UUID taskId,
            Owner owner,
            String question,
            DbTaskStatus status,
            long dbVersion,
            long snapshotVersion,
            UUID turnId,
            UUID runId,
            UUID continuationToken,
            Instant leaseExpiresAt,
            Instant cancelRequestedAt,
            int retryCount,
            int maxRetries,
            int runCount,
            int clarificationCount,
            int modelAttempts,
            String traceId,
            String failureCode,
            Map<String, String> conditions,
            TaskSnapshot snapshot,
            ResultEnvelope previousResult,
            Instant waitingExpiresAt,
            Instant expiresAt) {
        public TaskRecord {
            conditions = conditions == null ? Map.of() : Map.copyOf(conditions);
        }
    }

    record ClaimedExecution(
            UUID taskId,
            Owner owner,
            String question,
            long dbVersion,
            long snapshotVersion,
            UUID turnId,
            UUID runId,
            int runCount,
            int clarificationCount,
            int modelAttempts,
            String traceId,
            Map<String, String> conditions,
            Instant leaseExpiresAt) {
        public ClaimedExecution {
            conditions = conditions == null ? Map.of() : Map.copyOf(conditions);
        }
    }

    record CreateOutcome(RuleAgentTaskStore.Accepted accepted, TaskRecord createdTask) {
    }

    record ClarificationPreparation(
            RuleAgentTaskStore.Accepted duplicateAccepted,
            TaskRecord waitingTask,
            ResultEnvelope previousResult,
            Clarification clarification) {
    }

    record ClarificationOutcome(RuleAgentTaskStore.Accepted accepted, TaskRecord resumedTask) {
    }

    record ReapedTask(
            UUID taskId,
            Owner owner,
            String question,
            ReapAction action,
            long newDbVersion,
            long snapshotVersion,
            UUID turnId,
            UUID previousRunId,
            UUID newRunId,
            int retryCount,
            String traceId,
            Map<String, String> conditions,
            ResultEnvelope previousResult) {
        public ReapedTask {
            conditions = conditions == null ? Map.of() : Map.copyOf(conditions);
        }
    }

    record AuditEvent(
            UUID id,
            UUID taskId,
            String traceId,
            String eventType,
            String fromStatus,
            String toStatus,
            Long latencyMs,
            String tokenUsageJson,
            String detailJson,
            Instant createdAt,
            Long ttftMs) {
        public AuditEvent(UUID id, UUID taskId, String traceId, String eventType, String fromStatus,
                          String toStatus, Long latencyMs, String tokenUsageJson, String detailJson, Instant createdAt) {
            this(id, taskId, traceId, eventType, fromStatus, toStatus, latencyMs, tokenUsageJson, detailJson, createdAt,
                    null);
        }
    }

    /**
     * 任务创建同事务历史会话绑定意图：
     * {@link #NONE} 不绑定；{@link #autoCreate()} 自动新建并关联；{@link #attachExisting(UUID)} 仅关联既有归属会话。
     */
    record SessionBinding(boolean enabled, UUID targetSessionId) {
        public static final SessionBinding NONE = new SessionBinding(false, null);

        public static SessionBinding autoCreate() {
            return new SessionBinding(true, null);
        }

        public static SessionBinding attachExisting(UUID sessionId) {
            return new SessionBinding(true, Objects.requireNonNull(sessionId, "sessionId 不能为空"));
        }

        public String canonicalIntent() {
            if (!enabled) {
                return "NONE";
            }
            return targetSessionId == null ? "AUTO_CREATE" : "SESSION:" + targetSessionId;
        }
    }

    CreateOutcome createTask(
            Owner owner,
            String question,
            String idempotencyKey,
            String requestSha256,
            Map<String, String> initialConditions,
            Instant expiresAt,
            int maxRetries,
            RuleAgentTaskStore.Limits limits,
            String traceId,
            Instant now);

    default CreateOutcome createTask(
            Owner owner,
            String question,
            String idempotencyKey,
            String requestSha256,
            Map<String, String> initialConditions,
            Instant expiresAt,
            int maxRetries,
            RuleAgentTaskStore.Limits limits,
            String traceId,
            Instant now,
            SessionBinding sessionBinding) {
        return createTask(owner, question, idempotencyKey, requestSha256, initialConditions,
                expiresAt, maxRetries, limits, traceId, now);
    }

    /** 事务 A：毫秒级 CAS 抢占 QUEUED -> RUNNING 并写入租约截止时间，立即提交释放数据库连接。 */
    Optional<ClaimedExecution> claimForExecution(
            UUID taskId,
            UUID expectedRunId,
            long expectedDbVersion,
            Duration leaseDuration,
            Instant now,
            String traceId);

    /** 事务 B：按 id + runId + status='RUNNING' + version 做 CAS 写回并同事务追加审计事件。 */
    boolean completeExecution(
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
            Instant now);

    /** 重载入口：支持在 CAS 成功写回主状态同一事务内先顺序落盘 RE_RETRIEVE / 重试等前置审计事件。 */
    default boolean completeExecution(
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
        return completeExecution(
                taskId, expectedRunId, claimedDbVersion, targetStatus, snapshot,
                continuationToken, waitingExpiresAt, clarificationCount, totalModelAttempts,
                failureCode, traceId, latencyMs, tokenUsageJson, detailJson, now);
    }

    ClarificationPreparation prepareClarification(
            Owner owner,
            UUID taskId,
            UUID continuationToken,
            long expectedSnapshotVersion,
            String idempotencyKey,
            String requestSha256,
            Instant now);

    ClarificationOutcome submitClarification(
            Owner owner,
            UUID taskId,
            UUID continuationToken,
            long expectedDbVersion,
            long expectedSnapshotVersion,
            String idempotencyKey,
            String requestSha256,
            Map<String, String> updatedConditions,
            ResultEnvelope previousResult,
            RuleAgentTaskStore.Limits limits,
            String traceId,
            Instant now);

    /** 同一短事务校验当前运行、持久化取消意图并记录幂等回执。 */
    RuleAgentTaskStore.Accepted recordCancelRequest(
            Owner owner,
            UUID taskId,
            UUID runId,
            long snapshotVersion,
            String idempotencyKey,
            String requestSha256,
            RuleAgentTaskStore.Limits limits,
            String traceId,
            Instant now);

    /** 事务 B 用相同判定区分真正的用户取消与预算耗尽等其他 STOPPED 结果。 */
    static boolean isCancellationCompletion(DbTaskStatus targetStatus, TaskSnapshot snapshot, String failureCode) {
        return targetStatus == DbTaskStatus.STOPPED && snapshot.runState() == AgentRunState.CANCELLED
                && ReasonCode.CANCELLED.name().equals(failureCode);
    }

    TaskRecord findTask(Owner owner, UUID taskId, Instant now);

    Optional<TaskRecord> findTaskForExecution(UUID taskId);

    RuleAgentTaskStore.Accepted lookupIdempotency(
            Owner owner,
            RequestAction action,
            String idempotencyKey,
            Instant now);

    List<ReapedTask> reapExpiredLeases(Instant now, int batchLimit);

    /**
     * 拾取超过 {@code minQueueAge} 且未取消的普通 {@code QUEUED} 孤儿任务，在同一短事务内推进为 {@code RUNNING}。
     * 调用前应先确认本地并发许可余量，避免一次性超量锁行或捞进无法执行的任务。
     */
    List<ClaimedExecution> claimOrphanQueuedTasks(
            Instant now,
            Duration minQueueAge,
            Duration leaseDuration,
            int batchLimit);

    /**
     * 本地派发已拾取任务失败时的安全回退：按 {@code taskId + runId + status='RUNNING' + version}
     * 将任务恢复为 {@code QUEUED}（不增加重试次数，保留并发取消意图），供后续重新拾取。
     */
    boolean releaseClaimedExecutionToQueued(
            UUID taskId,
            UUID expectedRunId,
            long claimedDbVersion,
            Instant now,
            String traceId);

    List<AuditEvent> listAuditEvents(UUID taskId);

    default List<AuditEvent> listAuditEventsByTraceId(String traceId) {
        throw new UnsupportedOperationException("当前任务仓储未提供按 trace_id 查询审计");
    }

    // TTFT 沿既有完成审计载荷传入，只在当前运行 CAS 写回成功后提取。
    static Long ttftFromAuditDetail(String detailJson) {
        try {
            var ttft = RuleAgentJson.readTreeStrict(detailJson).path("ttft_ms");
            return ttft.isIntegralNumber() && ttft.canConvertToLong() && ttft.longValue() >= 0
                    ? ttft.longValue() : null;
        } catch (IllegalArgumentException invalid) {
            return null;
        }
    }
}
