package com.zhku.knowledge.ruleagent;

import com.zhku.knowledge.ruleagent.RuleAgentContract.Clarification;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Owner;
import com.zhku.knowledge.ruleagent.RuleAgentContract.RequestAction;
import com.zhku.knowledge.ruleagent.RuleAgentContract.ResultEnvelope;
import com.zhku.knowledge.ruleagent.RuleAgentContract.TaskSnapshot;
import com.zhku.knowledge.ruleagent.RuleAgentTaskStore.Accepted;
import com.zhku.knowledge.ruleagent.RuleAgentTaskStore.Code;
import com.zhku.knowledge.ruleagent.RuleAgentTaskStore.Failure;
import com.zhku.knowledge.ruleagent.RuleAgentTaskStore.Limits;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.UUID;

/**
 * 内存态状态仓储实现：与 {@link JdbcRuleAgentTaskStateRepository} 遵循完全一致的
 * 状态机、CAS 语义、幂等防重与租约回收规则，供无数据库单元测试与轻量 HTTP 夹具使用。
 */
public final class InMemoryRuleAgentTaskStateRepository implements RuleAgentTaskStateRepository {

    private record IdempotencyKey(Owner owner, RequestAction action, String key) {
    }

    private record IdempotencyEntry(
            String requestSha256,
            UUID taskId,
            UUID turnId,
            UUID runId,
            long snapshotVersion,
            Instant expiresAt) {
    }

    @FunctionalInterface
    interface AtomicSessionBinder {
        void bind(UUID ownerActorId, UUID taskId, String question, UUID targetSessionId, Instant now);
    }

    private final Object monitor = new Object();
    private final Map<UUID, TaskRecord> tasks = new LinkedHashMap<>();
    private final Map<UUID, Instant> updatedAtByTask = new LinkedHashMap<>();
    private final Map<IdempotencyKey, IdempotencyEntry> idempotency = new LinkedHashMap<>();
    private final List<AuditEvent> auditEvents = new ArrayList<>();
    private volatile AtomicSessionBinder sessionBinder;

    void setSessionBinder(AtomicSessionBinder sessionBinder) {
        this.sessionBinder = sessionBinder;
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

        synchronized (monitor) {
            purgeExpired(now);
            IdempotencyKey key = new IdempotencyKey(owner, RequestAction.CREATE, idempotencyKey);
            Accepted dup = findDuplicate(key, requestSha256, now);
            if (dup != null) {
                return new CreateOutcome(dup, null);
            }
            if (idempotency.size() >= limits.maxRequestKeys()) {
                throw new Failure(Code.CAPACITY);
            }
            long activeCount = tasks.values().stream()
                    .filter(t -> now.isBefore(t.expiresAt()) || t.status() == DbTaskStatus.QUEUED || t.status() == DbTaskStatus.RUNNING)
                    .count();
            long actorCount = tasks.values().stream()
                    .filter(t -> t.owner().actorId().equals(owner.actorId()))
                    .filter(t -> now.isBefore(t.expiresAt()) || t.status() == DbTaskStatus.QUEUED || t.status() == DbTaskStatus.RUNNING)
                    .count();
            if (activeCount >= limits.maxTasks() || actorCount >= limits.maxTasksPerActor()) {
                throw new Failure(Code.CAPACITY);
            }
            UUID taskId = UUID.randomUUID();
            UUID turnId = UUID.randomUUID();
            UUID runId = UUID.randomUUID();
            if (resolvedBinding.enabled()) {
                AtomicSessionBinder binder = this.sessionBinder;
                if (binder != null) {
                    binder.bind(owner.actorId(), taskId, question, resolvedBinding.targetSessionId(), now);
                }
            }
            TaskRecord record = new TaskRecord(
                    taskId, owner, question, DbTaskStatus.QUEUED, 0L, 1L, turnId, runId,
                    null, null, null, 0, maxRetries, 1, 0, 0, resolvedTrace, null,
                    initialConditions == null ? Map.of() : initialConditions, null, null, null, expiresAt);
            tasks.put(taskId, record);
            updatedAtByTask.put(taskId, now);
            idempotency.put(key, new IdempotencyEntry(requestSha256, taskId, turnId, runId, 1L, expiresAt));
            appendAudit(taskId, resolvedTrace, "TASK_CREATED", null, DbTaskStatus.QUEUED.name(), null, null,
                    "{\"runId\":\"" + runId + "\"}", now);
            return new CreateOutcome(new Accepted(taskId, turnId, runId, 1L, false), record);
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
        String resolvedTrace = RuleAgentTraceContext.resolveOrGenerate(traceId);
        Instant leaseExpiresAt = now.plus(leaseDuration);
        synchronized (monitor) {
            TaskRecord row = tasks.get(taskId);
            if (row == null
                    || !row.runId().equals(expectedRunId)
                    || row.status() != DbTaskStatus.QUEUED
                    || row.dbVersion() != expectedDbVersion
                    || !now.isBefore(row.expiresAt())) {
                return Optional.empty();
            }
            TaskRecord next = new TaskRecord(
                    row.taskId(), row.owner(), row.question(), DbTaskStatus.RUNNING,
                    row.dbVersion() + 1, row.snapshotVersion(), row.turnId(), row.runId(),
                    row.continuationToken(), leaseExpiresAt, row.cancelRequestedAt(), row.retryCount(), row.maxRetries(),
                    row.runCount(), row.clarificationCount(), row.modelAttempts(), resolvedTrace,
                    row.failureCode(), row.conditions(), row.snapshot(), row.previousResult(),
                    row.waitingExpiresAt(), row.expiresAt());
            tasks.put(taskId, next);
            updatedAtByTask.put(taskId, now);
            appendAudit(taskId, resolvedTrace, "TASK_CLAIMED", DbTaskStatus.QUEUED.name(), DbTaskStatus.RUNNING.name(),
                    0L, null, "{\"runId\":\"" + row.runId() + "\"}", now);
            return Optional.of(new ClaimedExecution(
                    next.taskId(), next.owner(), next.question(), next.dbVersion(), next.snapshotVersion(),
                    next.turnId(), next.runId(), next.runCount(), next.clarificationCount(), next.modelAttempts(),
                    next.traceId(), next.conditions(), next.leaseExpiresAt()));
        }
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
        String resolvedTrace = RuleAgentTraceContext.resolveOrGenerate(traceId);
        long safeLatency = Math.max(0L, latencyMs);
        List<RuleAgentRunner.SupplementaryAudit> safePreAudits =
                preCompletionAudits == null ? List.of() : preCompletionAudits;
        synchronized (monitor) {
            TaskRecord row = tasks.get(taskId);
            if (row == null
                    || !row.runId().equals(expectedRunId)
                    || row.status() != DbTaskStatus.RUNNING
                    || row.dbVersion() != claimedDbVersion) {
                if (row != null) {
                    appendAudit(taskId, resolvedTrace, "TASK_STALE_WRITE_DISCARDED",
                            row.status().name(), row.status().name(), safeLatency, tokenUsageJson,
                            "{\"discardedRunId\":\"" + expectedRunId + "\"}", now);
                }
                return false;
            }
            if (row.cancelRequestedAt() != null
                    && !RuleAgentTaskStateRepository.isCancellationCompletion(targetStatus, snapshot, failureCode)) {
                return false;
            }
            TaskRecord next = new TaskRecord(
                    row.taskId(), row.owner(), row.question(), targetStatus,
                    row.dbVersion() + 1, snapshot.version(), row.turnId(), row.runId(),
                    continuationToken, null, null, row.retryCount(), row.maxRetries(),
                    row.runCount(), clarificationCount, totalModelAttempts, resolvedTrace,
                    failureCode, row.conditions(), snapshot, null, waitingExpiresAt, row.expiresAt());
            tasks.put(taskId, next);
            updatedAtByTask.put(taskId, now);
            for (RuleAgentRunner.SupplementaryAudit audit : safePreAudits) {
                appendAudit(taskId, resolvedTrace, audit.eventType(), audit.fromStatus(),
                        audit.toStatus(), audit.latencyMs(), audit.tokenUsageJson(),
                        serializeMap(audit.detail()), now);
            }
            auditEvents.add(new AuditEvent(UUID.randomUUID(), taskId, resolvedTrace,
                    "TASK_" + targetStatus.name(), DbTaskStatus.RUNNING.name(), targetStatus.name(),
                    safeLatency, tokenUsageJson, detailJson == null ? "{}" : detailJson, now,
                    RuleAgentTaskStateRepository.ttftFromAuditDetail(detailJson)));
            return true;
        }
    }

    private static String serializeMap(Map<String, Object> detail) {
        if (detail == null || detail.isEmpty()) {
            return "{}";
        }
        try {
            return new com.fasterxml.jackson.databind.ObjectMapper().writeValueAsString(detail);
        } catch (Exception ex) {
            return "{}";
        }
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
        synchronized (monitor) {
            purgeExpired(now);
            Accepted dup = findDuplicate(new IdempotencyKey(owner, RequestAction.MESSAGE, idempotencyKey), requestSha256, now);
            if (dup != null) {
                return new ClarificationPreparation(dup, null, null, null);
            }
            TaskRecord row = requireOwned(owner, taskId, now);
            if (row.status() != DbTaskStatus.WAITING_USER
                    || row.snapshotVersion() != expectedSnapshotVersion
                    || !Objects.equals(row.continuationToken(), continuationToken)
                    || row.snapshot() == null
                    || row.snapshot().result() == null) {
                throw new Failure(Code.CONFLICT);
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
        }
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
        String resolvedTrace = RuleAgentTraceContext.resolveOrGenerate(traceId);
        synchronized (monitor) {
            purgeExpired(now);
            IdempotencyKey key = new IdempotencyKey(owner, RequestAction.MESSAGE, idempotencyKey);
            Accepted dup = findDuplicate(key, requestSha256, now);
            if (dup != null) {
                return new ClarificationOutcome(dup, null);
            }
            if (idempotency.size() >= limits.maxRequestKeys()) {
                throw new Failure(Code.CAPACITY);
            }
            TaskRecord row = tasks.get(taskId);
            if (row == null
                    || !row.owner().equals(owner)
                    || row.status() != DbTaskStatus.WAITING_USER
                    || row.dbVersion() != expectedDbVersion
                    || row.snapshotVersion() != expectedSnapshotVersion
                    || !Objects.equals(row.continuationToken(), continuationToken)) {
                throw new Failure(Code.CONFLICT);
            }
            UUID nextTurnId = UUID.randomUUID();
            UUID nextRunId = UUID.randomUUID();
            long nextSnapshotVersion = expectedSnapshotVersion + 1;
            TaskRecord next = new TaskRecord(
                    row.taskId(), row.owner(), row.question(), DbTaskStatus.QUEUED,
                    row.dbVersion() + 1, nextSnapshotVersion, nextTurnId, nextRunId,
                    null, null, null, row.retryCount(), row.maxRetries(),
                    row.runCount() + 1, row.clarificationCount(), row.modelAttempts(),
                    resolvedTrace, null, updatedConditions, null, previousResult, null, row.expiresAt());
            tasks.put(taskId, next);
            updatedAtByTask.put(taskId, now);
            idempotency.put(key, new IdempotencyEntry(requestSha256, taskId, nextTurnId, nextRunId, nextSnapshotVersion, row.expiresAt()));
            appendAudit(taskId, resolvedTrace, "TASK_CLARIFICATION_RESUMED",
                    DbTaskStatus.WAITING_USER.name(), DbTaskStatus.QUEUED.name(), null, null,
                    "{\"runId\":\"" + nextRunId + "\"}", now);
            return new ClarificationOutcome(new Accepted(taskId, nextTurnId, nextRunId, nextSnapshotVersion, false), next);
        }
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
        String resolvedTrace = RuleAgentTraceContext.resolveOrGenerate(traceId);
        synchronized (monitor) {
            purgeExpired(now);
            IdempotencyKey key = new IdempotencyKey(owner, RequestAction.CANCEL, idempotencyKey);
            Accepted dup = findDuplicate(key, requestSha256, now);
            if (dup != null) {
                return dup;
            }
            TaskRecord row = requireOwned(owner, taskId, now);
            if ((row.status() != DbTaskStatus.QUEUED && row.status() != DbTaskStatus.RUNNING)
                    || row.snapshotVersion() != snapshotVersion || !row.runId().equals(runId)) {
                throw new Failure(Code.CONFLICT);
            }
            if (idempotency.size() >= limits.maxRequestKeys()) {
                throw new Failure(Code.CAPACITY);
            }
            idempotency.put(key, new IdempotencyEntry(
                    requestSha256, taskId, row.turnId(), runId, snapshotVersion, row.expiresAt()));
            if (row.cancelRequestedAt() == null) {
                tasks.put(taskId, new TaskRecord(
                        row.taskId(), row.owner(), row.question(), row.status(), row.dbVersion(), row.snapshotVersion(),
                        row.turnId(), row.runId(), row.continuationToken(), row.leaseExpiresAt(), now,
                        row.retryCount(), row.maxRetries(), row.runCount(), row.clarificationCount(), row.modelAttempts(),
                        row.traceId(), row.failureCode(), row.conditions(), row.snapshot(), row.previousResult(),
                        row.waitingExpiresAt(), row.expiresAt()));
                appendAudit(taskId, resolvedTrace, "TASK_CANCEL_REQUESTED", row.status().name(), row.status().name(),
                        null, null, "{\"runId\":\"" + runId + "\"}", now);
            }
            return new Accepted(taskId, row.turnId(), runId, snapshotVersion, false);
        }
    }

    @Override
    public TaskRecord findTask(Owner owner, UUID taskId, Instant now) {
        synchronized (monitor) {
            return requireOwned(owner, taskId, now);
        }
    }

    @Override
    public Optional<TaskRecord> findTaskForExecution(UUID taskId) {
        synchronized (monitor) {
            return Optional.ofNullable(tasks.get(taskId));
        }
    }

    @Override
    public Accepted lookupIdempotency(Owner owner, RequestAction action, String idempotencyKey, Instant now) {
        synchronized (monitor) {
            IdempotencyEntry entry = idempotency.get(new IdempotencyKey(owner, action, idempotencyKey));
            if (entry == null) {
                throw new Failure(Code.NOT_AVAILABLE);
            }
            if (!now.isBefore(entry.expiresAt())) {
                throw new Failure(Code.EXPIRED);
            }
            return new Accepted(entry.taskId(), entry.turnId(), entry.runId(), entry.snapshotVersion(), false);
        }
    }

    @Override
    public List<ReapedTask> reapExpiredLeases(Instant now, int batchLimit) {
        synchronized (monitor) {
            List<TaskRecord> candidates = tasks.values().stream()
                    .filter(t -> (t.status() == DbTaskStatus.RUNNING
                            && ((t.leaseExpiresAt() != null && !now.isBefore(t.leaseExpiresAt()))
                                    || !now.isBefore(t.expiresAt())))
                            || (t.status() == DbTaskStatus.QUEUED && t.cancelRequestedAt() != null)
                            || (t.status() == DbTaskStatus.QUEUED && t.cancelRequestedAt() == null && !now.isBefore(t.expiresAt())))
                    .sorted(Comparator.comparingInt((TaskRecord t) -> {
                                if (t.status() == DbTaskStatus.QUEUED && t.cancelRequestedAt() != null) {
                                    return 0;
                                }
                                return t.status() == DbTaskStatus.QUEUED ? 1 : 2;
                            })
                            .thenComparing(t -> {
                                if (t.status() == DbTaskStatus.QUEUED && t.cancelRequestedAt() != null) {
                                    return t.cancelRequestedAt();
                                }
                                if (t.status() == DbTaskStatus.QUEUED) {
                                    return t.expiresAt();
                                }
                                return (t.leaseExpiresAt() == null || t.expiresAt().isBefore(t.leaseExpiresAt()))
                                        ? t.expiresAt() : t.leaseExpiresAt();
                            })
                            .thenComparing(TaskRecord::taskId))
                    .limit(batchLimit)
                    .toList();
            List<ReapedTask> reaped = new ArrayList<>();
            for (TaskRecord candidate : candidates) {
                boolean cancelled = candidate.cancelRequestedAt() != null;
                boolean taskExpired = !now.isBefore(candidate.expiresAt());
                if (!cancelled && !taskExpired && candidate.retryCount() < candidate.maxRetries()) {
                    UUID nextRunId = UUID.randomUUID();
                    int nextRetry = candidate.retryCount() + 1;
                    TaskRecord next = new TaskRecord(
                            candidate.taskId(), candidate.owner(), candidate.question(), DbTaskStatus.QUEUED,
                            candidate.dbVersion() + 1, candidate.snapshotVersion(), candidate.turnId(), nextRunId,
                            candidate.continuationToken(), null, null, nextRetry, candidate.maxRetries(),
                            candidate.runCount(), candidate.clarificationCount(), candidate.modelAttempts(),
                            candidate.traceId(), candidate.failureCode(), candidate.conditions(),
                            candidate.snapshot(), candidate.previousResult(), candidate.waitingExpiresAt(),
                            candidate.expiresAt());
                    tasks.put(candidate.taskId(), next);
                    updatedAtByTask.put(candidate.taskId(), now);
                    appendAudit(candidate.taskId(), candidate.traceId(), "LEASE_REAPED_RETRY",
                            DbTaskStatus.RUNNING.name(), DbTaskStatus.QUEUED.name(), null, null,
                            "{\"retryCount\":" + nextRetry + "}", now);
                    reaped.add(new ReapedTask(
                            candidate.taskId(), candidate.owner(), candidate.question(), ReapAction.RETRY,
                            next.dbVersion(), next.snapshotVersion(), next.turnId(), candidate.runId(),
                            nextRunId, nextRetry, next.traceId(), next.conditions(), next.previousResult()));
                } else {
                    long nextSnapshotVersion = candidate.snapshotVersion() + 1;
                    DbTaskStatus target = cancelled ? DbTaskStatus.STOPPED : DbTaskStatus.FAILED;
                    String failureCode = cancelled ? "CANCELLED"
                            : (taskExpired ? "TASK_EXPIRED" : "LEASE_EXPIRED_MAX_RETRIES");
                    String eventType = cancelled ? "TASK_STOPPED"
                            : (taskExpired
                                    ? (candidate.status() == DbTaskStatus.QUEUED ? "QUEUED_TASK_EXPIRED" : "TASK_EXPIRED_FAILED")
                                    : "LEASE_REAPED_FAILED");
                    TaskSnapshot snapshot = JdbcRuleAgentTaskStateRepository.buildReapedSnapshot(
                            candidate, nextSnapshotVersion, cancelled, taskExpired);
                    TaskRecord next = new TaskRecord(
                            candidate.taskId(), candidate.owner(), candidate.question(), target,
                            candidate.dbVersion() + 1, nextSnapshotVersion, candidate.turnId(), candidate.runId(),
                            null, null, null, candidate.retryCount(), candidate.maxRetries(),
                            candidate.runCount(), candidate.clarificationCount(), candidate.modelAttempts(),
                            candidate.traceId(), failureCode, candidate.conditions(),
                            snapshot, null, null, candidate.expiresAt());
                    tasks.put(candidate.taskId(), next);
                    updatedAtByTask.put(candidate.taskId(), now);
                    appendAudit(candidate.taskId(), candidate.traceId(),
                            eventType,
                            candidate.status().name(), target.name(), null, null,
                            "{\"failureCode\":\"" + failureCode + "\"}", now);
                    reaped.add(new ReapedTask(
                            candidate.taskId(), candidate.owner(), candidate.question(),
                            cancelled ? ReapAction.STOPPED : ReapAction.FAILED,
                            next.dbVersion(), nextSnapshotVersion, next.turnId(), candidate.runId(),
                            candidate.runId(), candidate.retryCount(), next.traceId(), next.conditions(), null));
                }
            }
            return List.copyOf(reaped);
        }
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
        if (minQueueAge.isNegative() || leaseDuration.isZero() || leaseDuration.isNegative() || batchLimit < 1) {
            throw new IllegalArgumentException("孤儿补捞参数无效");
        }
        Instant cutoff = now.minus(minQueueAge);
        Instant leaseExpiresAt = now.plus(leaseDuration);
        synchronized (monitor) {
            List<TaskRecord> candidates = tasks.values().stream()
                    .filter(t -> t.status() == DbTaskStatus.QUEUED
                            && t.cancelRequestedAt() == null
                            && now.isBefore(t.expiresAt()))
                    .filter(t -> {
                        Instant updatedAt = updatedAtByTask.getOrDefault(t.taskId(), now);
                        return !updatedAt.isAfter(cutoff);
                    })
                    .sorted(Comparator.comparing((TaskRecord t) -> updatedAtByTask.getOrDefault(t.taskId(), now))
                            .thenComparing(TaskRecord::taskId))
                    .limit(batchLimit)
                    .toList();
            List<ClaimedExecution> claimed = new ArrayList<>(candidates.size());
            for (TaskRecord row : candidates) {
                Instant queuedAt = updatedAtByTask.getOrDefault(row.taskId(), now);
                long queueWaitMs = Math.max(0L, Duration.between(queuedAt, now).toMillis());
                TaskRecord next = new TaskRecord(
                        row.taskId(), row.owner(), row.question(), DbTaskStatus.RUNNING,
                        row.dbVersion() + 1, row.snapshotVersion(), row.turnId(), row.runId(),
                        row.continuationToken(), leaseExpiresAt, null, row.retryCount(), row.maxRetries(),
                        row.runCount(), row.clarificationCount(), row.modelAttempts(), row.traceId(),
                        row.failureCode(), row.conditions(), row.snapshot(), row.previousResult(),
                        row.waitingExpiresAt(), row.expiresAt());
                tasks.put(row.taskId(), next);
                updatedAtByTask.put(row.taskId(), now);
                appendAudit(row.taskId(), row.traceId(), "TASK_CLAIMED",
                        DbTaskStatus.QUEUED.name(), DbTaskStatus.RUNNING.name(), queueWaitMs, null,
                        "{\"runId\":\"" + row.runId() + "\",\"recoveredOrphan\":true}", now);
                claimed.add(new ClaimedExecution(
                        next.taskId(), next.owner(), next.question(), next.dbVersion(), next.snapshotVersion(),
                        next.turnId(), next.runId(), next.runCount(), next.clarificationCount(), next.modelAttempts(),
                        next.traceId(), next.conditions(), next.leaseExpiresAt()));
            }
            return List.copyOf(claimed);
        }
    }

    @Override
    public boolean releaseClaimedExecutionToQueued(
            UUID taskId,
            UUID expectedRunId,
            long claimedDbVersion,
            Instant now,
            String traceId) {
        String resolvedTrace = RuleAgentTraceContext.resolveOrGenerate(traceId);
        synchronized (monitor) {
            TaskRecord row = tasks.get(taskId);
            if (row == null
                    || !row.runId().equals(expectedRunId)
                    || row.status() != DbTaskStatus.RUNNING
                    || row.dbVersion() != claimedDbVersion) {
                return false;
            }
            TaskRecord next = new TaskRecord(
                    row.taskId(), row.owner(), row.question(), DbTaskStatus.QUEUED,
                    row.dbVersion() + 1, row.snapshotVersion(), row.turnId(), row.runId(),
                    row.continuationToken(), null, row.cancelRequestedAt(), row.retryCount(), row.maxRetries(),
                    row.runCount(), row.clarificationCount(), row.modelAttempts(), row.traceId(),
                    row.failureCode(), row.conditions(), row.snapshot(), row.previousResult(),
                    row.waitingExpiresAt(), row.expiresAt());
            tasks.put(taskId, next);
            updatedAtByTask.put(taskId, now);
            appendAudit(taskId, resolvedTrace, "TASK_DISPATCH_RELEASED",
                    DbTaskStatus.RUNNING.name(), DbTaskStatus.QUEUED.name(), null, null,
                    "{\"runId\":\"" + row.runId() + "\",\"reason\":\"LOCAL_DISPATCH_FAILED\"}", now);
            return true;
        }
    }

    @Override
    public List<AuditEvent> listAuditEvents(UUID taskId) {
        synchronized (monitor) {
            return auditEvents.stream().filter(e -> e.taskId().equals(taskId)).toList();
        }
    }

    @Override
    public List<AuditEvent> listAuditEventsByTraceId(String traceId) {
        Objects.requireNonNull(traceId);
        synchronized (monitor) {
            return auditEvents.stream().filter(e -> traceId.equals(e.traceId())).toList();
        }
    }

    private TaskRecord requireOwned(Owner owner, UUID taskId, Instant now) {
        TaskRecord row = tasks.get(taskId);
        if (row == null || !row.owner().equals(owner)) {
            throw new Failure(Code.NOT_AVAILABLE);
        }
        if (!now.isBefore(row.expiresAt())) {
            throw new Failure(Code.EXPIRED);
        }
        return row;
    }

    private Accepted findDuplicate(IdempotencyKey key, String requestSha256, Instant now) {
        IdempotencyEntry entry = idempotency.get(key);
        if (entry == null || !now.isBefore(entry.expiresAt())) {
            return null;
        }
        if (!entry.requestSha256().equals(requestSha256)) {
            throw new Failure(Code.CONFLICT);
        }
        return new Accepted(entry.taskId(), entry.turnId(), entry.runId(), entry.snapshotVersion(), true);
    }

    private void purgeExpired(Instant now) {
        idempotency.entrySet().removeIf(e -> !now.isBefore(e.getValue().expiresAt()));
        tasks.entrySet().removeIf(e -> {
            boolean expired = (e.getValue().status().isTerminal() || e.getValue().status() == DbTaskStatus.WAITING_USER)
                    && !now.isBefore(e.getValue().expiresAt());
            if (expired) {
                updatedAtByTask.remove(e.getKey());
            }
            return expired;
        });
    }

    private void appendAudit(
            UUID taskId,
            String traceId,
            String eventType,
            String fromStatus,
            String toStatus,
            Long latencyMs,
            String tokenUsageJson,
            String detailJson,
            Instant now) {
        auditEvents.add(new AuditEvent(
                UUID.randomUUID(), taskId, traceId, eventType, fromStatus, toStatus,
                latencyMs, tokenUsageJson, detailJson, now));
    }
}
