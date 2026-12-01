package com.zhku.knowledge.ruleagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhku.agent.agent.runtime.AgentRunContext;
import com.zhku.agent.agent.runtime.AgentRunState;
import com.zhku.knowledge.retrieval.RetrievedChunk;
import com.zhku.knowledge.ruleagent.RuleAgentContract.*;
import com.zhku.knowledge.ruleagent.RuleAgentTaskStateRepository.AuditEvent;
import com.zhku.knowledge.ruleagent.RuleAgentTaskStateRepository.DbTaskStatus;
import com.zhku.knowledge.ruleagent.RuleAgentTaskStateRepository.ReliabilityConfig;
import com.zhku.knowledge.rulecheck.RuleCheckApplicationService;
import com.zhku.knowledge.rulecheck.RuleCheckApplicabilityGuard;
import com.zhku.knowledge.rulecheck.RuleCheckEvidenceSnapshot;
import com.zhku.knowledge.rulecheck.RuleCheckRuleTemplate;
import com.zhku.knowledge.rulecheck.RuleCheckRuntimeSettings;
import com.zhku.knowledge.rulecheck.RuleCheckTopicGuard;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.MDC;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import static org.assertj.core.api.Assertions.*;

/**
 * PR 1 P0 可靠性底座集成测试（基于 H2 PostgreSQL 模式 + 真实 SQL 迁移 + 真实短事务管理）。
 */
@Timeout(30)
class RuleAgentTaskReliabilityJdbcTest {

    private final Owner owner = new Owner(UUID.randomUUID(), UUID.randomUUID());
    private final AtomicReference<Instant> clockNow = new AtomicReference<>(Instant.parse("2026-11-27T08:00:00Z"));
    private final Clock clock = new Clock() {
        @Override
        public ZoneId getZone() {
            return ZoneOffset.UTC;
        }

        @Override
        public Clock withZone(ZoneId zone) {
            return this;
        }

        @Override
        public Instant instant() {
            return clockNow.get();
        }
    };

    private DriverManagerDataSource dataSource;
    private JdbcTemplate jdbc;
    private DataSourceTransactionManager txManager;
    private JdbcRuleAgentTaskStateRepository repository;
    private BoundedVirtualTaskExecutor executor;

    @BeforeEach
    void setUp() {
        String dbName = "zhku_p0_" + UUID.randomUUID().toString().replace("-", "");
        dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:" + dbName + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1",
                "sa",
                "");
        new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/V24__create_rule_agent_task_reliability_tables.sql"),
                new ClassPathResource("db/migration/V26__add_rule_agent_observability_columns.sql"),
                new ClassPathResource("db/migration/V27__persist_rule_agent_cancel_intent.sql"))
                .execute(dataSource);
        jdbc = new JdbcTemplate(dataSource);
        txManager = new DataSourceTransactionManager(dataSource);
        repository = new JdbcRuleAgentTaskStateRepository(dataSource, txManager);
        executor = new BoundedVirtualTaskExecutor(4, 16);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (executor != null) {
            executor.shutdownNow();
            executor.awaitTermination(3, TimeUnit.SECONDS);
        }
    }

    @Test
    void executesOutsideTransactionOnVirtualThreadWithMdcTraceAndTwoShortTransactions() throws Exception {
        var txActiveInsideWork = new AtomicBoolean(true);
        var virtualThreadInsideWork = new AtomicBoolean(false);
        var mdcTraceInsideWork = new AtomicReference<String>();
        var dbStatusDuringWork = new AtomicReference<String>();
        var dbVersionDuringWork = new AtomicReference<Long>();
        var dbLeaseDuringWork = new AtomicReference<Object>();
        var workEntered = new CountDownLatch(1);
        var allowFinish = new CountDownLatch(1);

        RuleAgentTaskStore.Factory factory = (actor, task) -> {
            var delegate = deterministicWork(actor, task, new AtomicInteger());
            return new RuleAgentTaskStore.Work() {
                @Override
                public RuleAgentRunner.Outcome run(AgentRunContext context, RuleAgentRunner.Input input) {
                    txActiveInsideWork.set(TransactionSynchronizationManager.isActualTransactionActive());
                    virtualThreadInsideWork.set(Thread.currentThread().isVirtual());
                    mdcTraceInsideWork.set(MDC.get(RuleAgentTraceContext.MDC_KEY));
                    var row = jdbc.queryForMap(
                            "SELECT status, version, lease_expires_at FROM rule_agent_task WHERE task_id = ?",
                            input.taskId());
                    dbStatusDuringWork.set((String) row.get("status"));
                    dbVersionDuringWork.set(((Number) row.get("version")).longValue());
                    dbLeaseDuringWork.set(row.get("lease_expires_at"));
                    workEntered.countDown();
                    try {
                        assertThat(allowFinish.await(5, TimeUnit.SECONDS)).isTrue();
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                    }
                    return delegate.run(context, input);
                }

                @Override
                public boolean revalidate(ResultEnvelope previous) {
                    return delegate.revalidate(previous);
                }
            };
        };

        String customTraceId = "trace-p0-no-tx-001";
        try (var store = new RuleAgentTaskStore(
                executor, factory, clock, RuleAgentTaskStore.DEFAULT_LIMITS,
                repository, new ReliabilityConfig(Duration.ofSeconds(60), 2, 32))) {
            var accepted = store.create(
                    owner,
                    new CreateTask("课程类别是什么？", UUID.randomUUID()),
                    "idem-create-no-tx",
                    customTraceId);

            assertThat(workEntered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(txActiveInsideWork.get())
                    .as("执行阶段严禁处于数据库事务中")
                    .isFalse();
            assertThat(virtualThreadInsideWork.get())
                    .as("异步执行器应使用 Java 21 虚拟线程")
                    .isTrue();
            assertThat(mdcTraceInsideWork.get()).isEqualTo(customTraceId);
            assertThat(dbStatusDuringWork.get()).isEqualTo("RUNNING");
            assertThat(dbVersionDuringWork.get()).isEqualTo(1L);
            assertThat(dbLeaseDuringWork.get()).isNotNull();

            allowFinish.countDown();
            TaskSnapshot snapshot = awaitStatus(store, owner, accepted.taskId(), TaskStatus.WAITING_USER);
            assertThat(snapshot.schemaVersion()).isEqualTo(3);
            assertThat(snapshot.continuationToken()).isNotNull();

            var finalRow = jdbc.queryForMap(
                    "SELECT status, version, lease_expires_at, trace_id FROM rule_agent_task WHERE task_id = ?",
                    accepted.taskId());
            assertThat(finalRow.get("status")).isEqualTo("WAITING_USER");
            assertThat(((Number) finalRow.get("version")).longValue()).isEqualTo(2L);
            assertThat(finalRow.get("lease_expires_at")).isNull();
            assertThat(finalRow.get("trace_id")).isEqualTo(customTraceId);

            List<AuditEvent> events = store.auditEvents(accepted.taskId());
            assertThat(events).extracting(AuditEvent::eventType)
                    .containsExactly("TASK_CREATED", "TASK_CLAIMED", "TASK_WAITING_USER");
            assertThat(events).allSatisfy(e -> assertThat(e.traceId()).isEqualTo(customTraceId));
            assertThat(events.getLast().fromStatus()).isEqualTo("RUNNING");
            assertThat(events.getLast().toStatus()).isEqualTo("WAITING_USER");
            assertThat(events.getLast().latencyMs()).isNotNull().isGreaterThanOrEqualTo(0L);
        }
    }

    @Test
    void concurrentClarificationWithSameIdempotencyKeyDeduplicatesCleanlyWithout500() throws Exception {
        var decisions = new AtomicInteger();
        try (var store = new RuleAgentTaskStore(
                executor, (o, t) -> deterministicWork(o, t, decisions), clock,
                RuleAgentTaskStore.DEFAULT_LIMITS, repository, ReliabilityConfig.defaults())) {
            var created = store.create(owner, new CreateTask("课程类别是什么？", UUID.randomUUID()),
                    "idem-create-1", "trace-idem-same");
            TaskSnapshot waiting = awaitStatus(store, owner, created.taskId(), TaskStatus.WAITING_USER);

            int threads = 6;
            var startLatch = new CountDownLatch(1);
            var outcomes = new CopyOnWriteArrayList<RuleAgentTaskStore.Accepted>();
            var errors = new CopyOnWriteArrayList<Throwable>();
            try (ExecutorService callers = Executors.newFixedThreadPool(threads)) {
                List<Future<?>> futures = new ArrayList<>();
                for (int i = 0; i < threads; i++) {
                    futures.add(callers.submit(() -> {
                        try {
                            startLatch.await();
                            outcomes.add(store.message(
                                    owner,
                                    created.taskId(),
                                    new Message("A", waiting.continuationToken(), waiting.version(), UUID.randomUUID()),
                                    "same-clarify-key-001",
                                    "trace-idem-same-msg"));
                        } catch (Throwable failure) {
                            errors.add(failure);
                        }
                    }));
                }
                startLatch.countDown();
                for (Future<?> f : futures) {
                    f.get(10, TimeUnit.SECONDS);
                }
            }

            assertThat(errors).isEmpty();
            assertThat(outcomes).hasSize(threads);
            assertThat(outcomes).extracting(RuleAgentTaskStore.Accepted::runId).containsOnly(outcomes.getFirst().runId());
            assertThat(outcomes).extracting(RuleAgentTaskStore.Accepted::turnId).containsOnly(outcomes.getFirst().turnId());
            assertThat(outcomes.stream().filter(a -> !a.duplicate()).count()).isEqualTo(1L);
            assertThat(outcomes.stream().filter(RuleAgentTaskStore.Accepted::duplicate).count()).isEqualTo(threads - 1L);

            TaskSnapshot resolved = awaitStatus(store, owner, created.taskId(), TaskStatus.RESOLVED);
            assertThat(resolved.result().items().getFirst().clarification()).isEmpty();
            assertThat(decisions.get()).isEqualTo(6);

            Integer runCount = jdbc.queryForObject(
                    "SELECT run_count FROM rule_agent_task WHERE task_id = ?",
                    Integer.class, created.taskId());
            assertThat(runCount).isEqualTo(2);
        }
    }

    @Test
    void concurrentClarificationWithDifferentKeysAllowsExactlyOneCasWinner() throws Exception {
        var decisions = new AtomicInteger();
        try (var store = new RuleAgentTaskStore(
                executor, (o, t) -> deterministicWork(o, t, decisions), clock,
                RuleAgentTaskStore.DEFAULT_LIMITS, repository, ReliabilityConfig.defaults())) {
            var created = store.create(owner, new CreateTask("课程类别是什么？", UUID.randomUUID()),
                    "idem-create-cas", "trace-cas-diff");
            TaskSnapshot waiting = awaitStatus(store, owner, created.taskId(), TaskStatus.WAITING_USER);

            int threads = 6;
            var startLatch = new CountDownLatch(1);
            var accepted = new CopyOnWriteArrayList<RuleAgentTaskStore.Accepted>();
            var conflicts = new AtomicInteger();
            var unexpectedErrors = new CopyOnWriteArrayList<Throwable>();
            try (ExecutorService callers = Executors.newFixedThreadPool(threads)) {
                List<Future<?>> futures = new ArrayList<>();
                for (int i = 0; i < threads; i++) {
                    String uniqueKey = "diff-clarify-key-" + i;
                    futures.add(callers.submit(() -> {
                        try {
                            startLatch.await();
                            accepted.add(store.message(
                                    owner,
                                    created.taskId(),
                                    new Message("A", waiting.continuationToken(), waiting.version(), UUID.randomUUID()),
                                    uniqueKey,
                                    "trace-cas-" + uniqueKey));
                        } catch (RuleAgentTaskStore.Failure failure) {
                            if (failure.code == RuleAgentTaskStore.Code.CONFLICT) {
                                conflicts.incrementAndGet();
                            } else {
                                unexpectedErrors.add(failure);
                            }
                        } catch (Throwable failure) {
                            unexpectedErrors.add(failure);
                        }
                    }));
                }
                startLatch.countDown();
                for (Future<?> f : futures) {
                    f.get(10, TimeUnit.SECONDS);
                }
            }

            assertThat(unexpectedErrors).isEmpty();
            assertThat(accepted).hasSize(1);
            assertThat(conflicts.get()).isEqualTo(threads - 1);

            TaskSnapshot resolved = awaitStatus(store, owner, created.taskId(), TaskStatus.RESOLVED);
            assertThat(resolved.taskStatus()).isEqualTo(TaskStatus.RESOLVED);
            assertThat(decisions.get()).isEqualTo(6);
        }
    }

    @Test
    void restartedStoreCancelsQueuedAndExpiredRunningTasksWithNoLocalHandles() throws Exception {
        var pending = new ArrayList<Runnable>();
        var config = new ReliabilityConfig(Duration.ofSeconds(30), 2, 32);
        RuleAgentTaskStore.Factory mustNotOpen = (actor, task) -> {
            throw new AssertionError("已取消的孤立任务不能重新执行");
        };
        RuleAgentTaskStore.Accepted queued;
        RuleAgentTaskStore.Accepted running;
        try (var original = new RuleAgentTaskStore(pending::add, mustNotOpen, clock,
                RuleAgentTaskStore.DEFAULT_LIMITS, repository, config)) {
            queued = original.create(owner, new CreateTask("第一项任务？", UUID.randomUUID()));
            running = original.create(owner, new CreateTask("第二项任务？", UUID.randomUUID()));
            assertThat(repository.claimForExecution(running.taskId(), running.runId(), 0L,
                    config.leaseDuration(), clock.instant(), "trace-claim")).isPresent();
        }

        var restartedRepository = new JdbcRuleAgentTaskStateRepository(dataSource, txManager);
        try (var restarted = new RuleAgentTaskStore(pending::add, mustNotOpen, clock,
                RuleAgentTaskStore.DEFAULT_LIMITS, restartedRepository, config);
             var reaper = new RuleAgentLeaseReaper(restarted, false, 0)) {
            for (var created : List.of(queued, running)) {
                var request = new Cancel(created.runId(), created.version(), UUID.randomUUID());
                assertThat(restarted.cancel(owner, created.taskId(), request).duplicate()).isFalse();
                assertThat(restarted.cancel(owner, created.taskId(), request).duplicate()).isTrue();
                assertThat(repository.findTask(owner, created.taskId(), clock.instant()).cancelRequestedAt())
                        .isEqualTo(clock.instant());
            }

            clockNow.set(clock.instant().plusSeconds(31));
            assertThat(reaper.reapOnce().total()).isEqualTo(2);
            assertThat(reaper.reapOnce().total()).isZero();
            for (var created : List.of(queued, running)) {
                var row = repository.findTask(owner, created.taskId(), clock.instant());
                var snapshot = restarted.snapshot(owner, created.taskId());
                assertThat(row.retryCount()).isZero();
                assertThat(row.cancelRequestedAt()).isNull();
                assertThat(snapshot.schemaVersion()).isEqualTo(3);
                assertThat(snapshot.taskStatus()).isEqualTo(TaskStatus.STOPPED);
                assertThat(snapshot.runState()).isEqualTo(AgentRunState.CANCELLED);
                assertThat(snapshot.version()).isEqualTo(created.version() + 1);
                assertThat(RuleAgentJson.readSnapshot(new ObjectMapper().writeValueAsString(snapshot))).isEqualTo(snapshot);
                assertThat(restarted.auditEvents(created.taskId())).extracting(AuditEvent::eventType)
                        .filteredOn(event -> event.equals("TASK_CANCEL_REQUESTED") || event.equals("TASK_STOPPED"))
                        .containsExactly("TASK_CANCEL_REQUESTED", "TASK_STOPPED");
            }
        }
        assertThat(pending).hasSize(2);
    }

    @Test
    void cancellationOnAnotherStoreFencesNormalTransactionBWrite() throws Exception {
        var workFinished = new CountDownLatch(1);
        var allowWrite = new CountDownLatch(1);
        var provisional = new AtomicReference<TaskSnapshot>();
        RuleAgentTaskStore.Factory factory = (actor, task) -> new RuleAgentTaskStore.Work() {
            @Override
            public RuleAgentRunner.Outcome run(AgentRunContext context, RuleAgentRunner.Input input) {
                var outcome = deterministicWork(actor, task, new AtomicInteger()).run(context, input);
                provisional.set(outcome.snapshot());
                workFinished.countDown();
                try {
                    if (!allowWrite.await(5, TimeUnit.SECONDS)) {
                        throw new IllegalStateException("未释放事务 B");
                    }
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IllegalStateException(e);
                }
                return outcome;
            }

            @Override
            public boolean revalidate(ResultEnvelope previous) {
                return false;
            }
        };
        var config = ReliabilityConfig.defaults();
        try (var worker = new RuleAgentTaskStore(executor, factory, clock,
                RuleAgentTaskStore.DEFAULT_LIMITS, repository, config);
             var cancelNode = new RuleAgentTaskStore(executor, factory, clock, RuleAgentTaskStore.DEFAULT_LIMITS,
                     new JdbcRuleAgentTaskStateRepository(dataSource, txManager), config)) {
            var created = worker.create(owner, new CreateTask("课程类别是什么？", UUID.randomUUID()));
            try {
                assertThat(workFinished.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(provisional.get().taskStatus()).isEqualTo(TaskStatus.WAITING_USER);
                var request = new Cancel(created.runId(), created.version(), UUID.randomUUID());
                assertThat(cancelNode.cancel(owner, created.taskId(), request).duplicate()).isFalse();
            } finally {
                allowWrite.countDown();
            }

            var stopped = awaitStatus(worker, owner, created.taskId(), TaskStatus.STOPPED);
            assertThat(stopped.runState()).isEqualTo(AgentRunState.CANCELLED);
            assertThat(stopped.continuationToken()).isNull();
            assertThat(worker.auditEvents(created.taskId())).extracting(AuditEvent::eventType)
                    .containsExactly("TASK_CREATED", "TASK_CLAIMED", "TASK_CANCEL_REQUESTED", "TASK_STOPPED");
        }
    }

    @Test
    void zombieReaperRetriesWithinLimitDiscardsStaleWriteAndFailsWhenExhausted() throws Exception {
        var attemptCounter = new AtomicInteger();
        var attempt1Entered = new CountDownLatch(1);
        var attempt1Release = new CountDownLatch(1);
        var staleWriteResult = new AtomicReference<Boolean>();
        var staleRunId = new AtomicReference<UUID>();

        RuleAgentTaskStore.Factory factory = (actor, task) -> {
            var delegate = deterministicWork(actor, task, new AtomicInteger());
            return new RuleAgentTaskStore.Work() {
                @Override
                public RuleAgentRunner.Outcome run(AgentRunContext context, RuleAgentRunner.Input input) {
                    int attempt = attemptCounter.incrementAndGet();
                    if (attempt == 1) {
                        staleRunId.set(context.runId());
                        attempt1Entered.countDown();
                        // 模拟卡死的旧工作线程忽略超时并阻塞，等待租约被回收后再苏醒。
                        boolean released = false;
                        while (!released) {
                            try {
                                released = attempt1Release.await(5, TimeUnit.SECONDS);
                            } catch (InterruptedException ignored) {
                                // 故意吞掉第一次中断以模拟非中断敏感的卡死外部调用，从而验证事务 B 的 DB CAS 栅栏。
                            }
                        }
                    }
                    return delegate.run(context, input);
                }

                @Override
                public boolean revalidate(ResultEnvelope previous) {
                    return delegate.revalidate(previous);
                }
            };
        };

        try (var store = new RuleAgentTaskStore(
                executor, factory, clock, RuleAgentTaskStore.DEFAULT_LIMITS,
                repository, new ReliabilityConfig(Duration.ofSeconds(30), 2, 32));
             var reaper = new RuleAgentLeaseReaper(store, false, 0)) {

            var created = store.create(owner, new CreateTask("课程类别是什么？", UUID.randomUUID()),
                    "idem-zombie-1", "trace-zombie-retry");
            assertThat(attempt1Entered.await(5, TimeUnit.SECONDS)).isTrue();

            // 推进时钟使租约过期
            clockNow.set(clockNow.get().plusSeconds(35));
            RuleAgentLeaseReaper.ReapSummary retrySummary = reaper.reapOnce();
            assertThat(retrySummary.retried()).isEqualTo(1);
            assertThat(retrySummary.failed()).isZero();

            // 重试后的第 2 次运行应成功进入 WAITING_USER
            TaskSnapshot waiting = awaitStatus(store, owner, created.taskId(), TaskStatus.WAITING_USER);
            assertThat(waiting.taskStatus()).isEqualTo(TaskStatus.WAITING_USER);

            // 释放旧僵死线程，并显式验证旧线程即使尝试事务 B CAS 写回也会被安全丢弃
            attempt1Release.countDown();
            boolean staleCommitted = repository.completeExecution(
                    created.taskId(),
                    staleRunId.get(),
                    1L,
                    DbTaskStatus.FAILED,
                    waiting,
                    null,
                    null,
                    0,
                    0,
                    "STALE_ZOMBIE",
                    "trace-zombie-stale",
                    1234L,
                    null,
                    "{}",
                    clock.instant());
            staleWriteResult.set(staleCommitted);
            assertThat(staleWriteResult.get()).isFalse();

            var rowAfterRetry = jdbc.queryForMap(
                    "SELECT status, retry_count, lease_expires_at FROM rule_agent_task WHERE task_id = ?",
                    created.taskId());
            assertThat(rowAfterRetry.get("status")).isEqualTo("WAITING_USER");
            assertThat(((Number) rowAfterRetry.get("retry_count")).intValue()).isEqualTo(1);
            assertThat(rowAfterRetry.get("lease_expires_at")).isNull();

            List<AuditEvent> events = store.auditEvents(created.taskId());
            assertThat(events).extracting(AuditEvent::eventType)
                    .contains("LEASE_REAPED_RETRY", "TASK_STALE_WRITE_DISCARDED");

            // 场景 B：构造 retry_count == max_retries 且租约已过期的 RUNNING 任务，验证回收后准确转入 FAILED 终态
            UUID exhaustedTaskId = UUID.randomUUID();
            UUID exhaustedTurnId = UUID.randomUUID();
            UUID exhaustedRunId = UUID.randomUUID();
            Instant now = clock.instant();
            jdbc.update("""
                    INSERT INTO rule_agent_task(
                        task_id, owner_actor_id, owner_session_nonce, question, status, version, snapshot_version,
                        turn_id, run_id, lease_expires_at, retry_count, max_retries, run_count,
                        clarification_count, model_attempts, trace_id, conditions_json, expires_at, created_at, updated_at
                    ) VALUES (?, ?, ?, ?, 'RUNNING', 3, 1, ?, ?, ?, 2, 2, 3, 0, 0, 'trace-zombie-exhausted', '{}', ?, ?, ?)
                    """,
                    exhaustedTaskId, owner.actorId(), owner.sessionNonce(), "课程类别是什么？",
                    exhaustedTurnId, exhaustedRunId,
                    Timestamp.from(now.minusSeconds(15)),
                    Timestamp.from(now.plusSeconds(600)),
                    Timestamp.from(now), Timestamp.from(now));

            RuleAgentLeaseReaper.ReapSummary failedSummary = reaper.reapOnce();
            assertThat(failedSummary.retried()).isZero();
            assertThat(failedSummary.failed()).isEqualTo(1);

            TaskSnapshot failedSnapshot = store.snapshot(owner, exhaustedTaskId);
            assertThat(failedSnapshot.taskStatus()).isEqualTo(TaskStatus.FAILED);
            assertThat(failedSnapshot.runState()).isEqualTo(AgentRunState.FAILED);
            assertThat(failedSnapshot.terminated()).isTrue();
            assertThat(failedSnapshot.result().items().getFirst().issues().getFirst().reasonCode())
                    .isEqualTo(ReasonCode.TASK_EXECUTION_UNAVAILABLE);
            // 通过严格 schemaVersion=3 协议反序列化校验
            assertThat(RuleAgentJson.readSnapshot(new ObjectMapper().writeValueAsString(failedSnapshot)))
                    .isEqualTo(failedSnapshot);

            var exhaustedRow = jdbc.queryForMap(
                    "SELECT status, failure_code, lease_expires_at, version, finished_at, final_coverage FROM rule_agent_task WHERE task_id = ?",
                    exhaustedTaskId);
            assertThat(exhaustedRow.get("status")).isEqualTo("FAILED");
            assertThat(exhaustedRow.get("failure_code")).isEqualTo("LEASE_EXPIRED_MAX_RETRIES");
            assertThat(exhaustedRow.get("lease_expires_at")).isNull();
            assertThat(((Number) exhaustedRow.get("version")).longValue()).isEqualTo(4L);
            assertThat(exhaustedRow.get("finished_at")).isNotNull();
            assertThat(exhaustedRow.get("final_coverage")).isEqualTo("NONE");

            List<AuditEvent> exhaustedEvents = store.auditEvents(exhaustedTaskId);
            assertThat(exhaustedEvents).extracting(AuditEvent::eventType).containsExactly("LEASE_REAPED_FAILED");
            assertThat(exhaustedEvents.getFirst().fromStatus()).isEqualTo("RUNNING");
            assertThat(exhaustedEvents.getFirst().toStatus()).isEqualTo("FAILED");
        }
    }

    @Test
    void v26RecordsTurnRunCorrelationRealQueueWaitAndTaskLifecycleColumns() {
        var manualQueue = new java.util.concurrent.ConcurrentLinkedQueue<Runnable>();
        var decisions = new AtomicInteger();
        Instant t0 = Instant.parse("2026-11-30T08:00:00Z");
        clockNow.set(t0);

        try (var store = new RuleAgentTaskStore(
                manualQueue::add,
                (o, t) -> deterministicWork(o, t, decisions),
                clock,
                RuleAgentTaskStore.DEFAULT_LIMITS,
                repository,
                ReliabilityConfig.defaults())) {
            var created = store.create(owner, new CreateTask("课程类别是什么？", UUID.randomUUID()),
                    "idem-v26-queue-wait", "trace-v26-queue-wait");

            // 模拟任务在队列中等待 2,500ms 后才被工作线程抢占
            Instant tClaim1 = t0.plusMillis(2500L);
            clockNow.set(tClaim1);
            manualQueue.poll().run();

            TaskSnapshot waiting = store.snapshot(owner, created.taskId());
            assertThat(waiting.taskStatus()).isEqualTo(TaskStatus.WAITING_USER);

            var rowWaiting = jdbc.queryForMap(
                    "SELECT started_at, finished_at, final_coverage FROM rule_agent_task WHERE task_id = ?",
                    created.taskId());
            assertThat(toInstant(rowWaiting.get("started_at"))).isEqualTo(tClaim1);
            assertThat(rowWaiting.get("finished_at")).isNull();
            assertThat(rowWaiting.get("final_coverage")).isNull();

            // 澄清续答后模拟再次排队等待 1,200ms 再被抢占完成
            Instant tResume = tClaim1.plusSeconds(10);
            clockNow.set(tResume);
            var resumed = store.message(
                    owner,
                    created.taskId(),
                    new Message("A", waiting.continuationToken(), waiting.version(), UUID.randomUUID()),
                    "idem-v26-msg-1",
                    "trace-v26-msg");
            Instant tClaim2 = tResume.plusMillis(1200L);
            clockNow.set(tClaim2);
            manualQueue.poll().run();

            TaskSnapshot resolved = store.snapshot(owner, created.taskId());
            assertThat(resolved.taskStatus()).isEqualTo(TaskStatus.RESOLVED);

            var rowResolved = jdbc.queryForMap(
                    "SELECT started_at, finished_at, final_coverage FROM rule_agent_task WHERE task_id = ?",
                    created.taskId());
            assertThat(toInstant(rowResolved.get("started_at")))
                    .as("首次 started_at 在第二轮不得被覆盖")
                    .isEqualTo(tClaim1);
            assertThat(toInstant(rowResolved.get("finished_at"))).isEqualTo(tClaim2);
            assertThat(rowResolved.get("final_coverage")).isEqualTo("COMPLETE");

            List<Map<String, Object>> auditRows = jdbc.queryForList(
                    "SELECT event_type, turn_id, run_id, latency_ms FROM task_audit_events WHERE task_id = ? ORDER BY seq ASC",
                    created.taskId());
            assertThat(auditRows).hasSize(6);
            assertThat(auditRows).allSatisfy(r -> {
                assertThat(r.get("turn_id")).isNotNull();
                assertThat(r.get("run_id")).isNotNull();
            });
            // 首轮 3 条事件归属 created.turnId / created.runId，次轮 3 条事件归属 resumed.turnId / resumed.runId
            assertThat(auditRows.subList(0, 3)).allSatisfy(r -> {
                assertThat(r.get("turn_id")).isEqualTo(created.turnId());
                assertThat(r.get("run_id")).isEqualTo(created.runId());
            });
            assertThat(auditRows.subList(3, 6)).allSatisfy(r -> {
                assertThat(r.get("turn_id")).isEqualTo(resumed.turnId());
                assertThat(r.get("run_id")).isEqualTo(resumed.runId());
            });
            assertThat(((Number) auditRows.get(1).get("latency_ms")).longValue()).isEqualTo(2500L);
            assertThat(((Number) auditRows.get(4).get("latency_ms")).longValue()).isEqualTo(1200L);
        }
    }

    @Test
    void schemaVersion3BackwardCompatibleDeserializationAndBoundedConcurrency() throws Exception {
        // 1. 验证向后兼容反序列化（含未知扩展字段也能正常读回 schemaVersion=3 快照）
        ObjectMapper json = new ObjectMapper();
        JsonNode fixtures;
        try (var stream = getClass().getResourceAsStream("/ruleagent/contract-v3-fixtures.json")) {
            fixtures = json.readTree(stream);
        }
        String sampleSnapshotJson = fixtures.path("snapshots").get(0).path("value").toString();
        String extendedSnapshotJson = sampleSnapshotJson.substring(0, sampleSnapshotJson.length() - 1)
                + ",\"futureAuditMeta\":{\"v\":1}}";
        UUID legacyTaskId = UUID.randomUUID();
        Instant now = clock.instant();
        jdbc.update("""
                INSERT INTO rule_agent_task(
                    task_id, owner_actor_id, owner_session_nonce, question, status, version, snapshot_version,
                    turn_id, run_id, retry_count, max_retries, run_count, clarification_count, model_attempts,
                    trace_id, conditions_json, snapshot_json, expires_at, created_at, updated_at
                ) VALUES (?, ?, ?, '历史任务', 'RESOLVED', 2, 1, ?, ?, 0, 2, 1, 0, 2, 'trace-legacy-v3', '{}', ?, ?, ?, ?)
                """,
                legacyTaskId, owner.actorId(), owner.sessionNonce(),
                UUID.fromString("22222222-2222-4222-8222-222222222222"),
                UUID.fromString("22222222-2222-4222-8222-222222222222"),
                extendedSnapshotJson, Timestamp.from(now.plusSeconds(300)),
                Timestamp.from(now), Timestamp.from(now));

        var loaded = repository.findTask(owner, legacyTaskId, now);
        assertThat(loaded.snapshot()).isNotNull();
        assertThat(loaded.snapshot().schemaVersion()).isEqualTo(3);
        assertThat(loaded.snapshot().taskStatus()).isEqualTo(TaskStatus.RESOLVED);

        // 2. 验证 BoundedVirtualTaskExecutor 有界并发（2 并发 + 1 排队，第 4 个立即被拒绝）
        try (var bounded = new BoundedVirtualTaskExecutor(2, 1)) {
            var started = new CountDownLatch(2);
            var release = new CountDownLatch(1);
            Runnable blocking = () -> {
                started.countDown();
                try {
                    release.await(5, TimeUnit.SECONDS);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                }
            };
            bounded.execute(blocking);
            bounded.execute(blocking);
            assertThat(started.await(2, TimeUnit.SECONDS)).isTrue();
            assertThat(bounded.activePermits()).isEqualTo(2);
            bounded.execute(blocking); // 占满唯一的排队槽
            assertThatThrownBy(() -> bounded.execute(blocking))
                    .isInstanceOf(RejectedExecutionException.class);
            release.countDown();
        }
    }

    private static Instant toInstant(Object raw) {
        if (raw instanceof java.time.OffsetDateTime odt) {
            return odt.toInstant();
        }
        if (raw instanceof Timestamp ts) {
            return ts.toInstant();
        }
        if (raw instanceof Instant inst) {
            return inst;
        }
        throw new AssertionError("无法将时间列转换为 Instant: " + raw);
    }

    private TaskSnapshot awaitStatus(
            RuleAgentTaskStore store,
            Owner actor,
            UUID taskId,
            TaskStatus expectedStatus) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        TaskSnapshot latest = null;
        while (System.nanoTime() < deadline) {
            latest = store.snapshot(actor, taskId);
            if (latest.taskStatus() == expectedStatus) {
                return latest;
            }
            Thread.sleep(15);
        }
        throw new AssertionError("等待状态超时，期望=" + expectedStatus + "，实际=" + latest);
    }

    private RuleAgentTaskStore.Work deterministicWork(Owner actor, UUID task, AtomicInteger decisions) {
        try {
            UUID source = UUID.randomUUID();
            UUID chunk = UUID.randomUUID();
            String text = "合成类别规则，A类可核对。";
            String hash = HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8)));
            var binding = new RuleCheckRuleTemplate.EvidenceBinding(
                    source, chunk, "2025.9.2", hash, 0, text.length(), text);
            var fact = new RuleCheckRuleTemplate.Fact("fact", "A类合成解释", true, Map.of("kind", "A"), List.of(binding));
            var rule = new RuleCheckRuleTemplate(
                    "r", "2025.9.2", RuleCheckRuleTemplate.ReviewState.APPROVED, "synthetic",
                    LocalDate.of(2026, 10, 13), List.of(fact),
                    List.of(new RuleCheckRuleTemplate.Condition("kind", "请选择类别", List.of("A", "B"))),
                    List.of(), List.of());
            var entry = new RuleCheckApplicationService.CatalogEntry(
                    rule, "合成类别范围",
                    new RuleCheckApplicabilityGuard.Coverage(Set.of(RuleCheckApplicabilityGuard.Audience.UNDERGRADUATE)),
                    RuleCheckTopicGuard.Coverage.declared(RuleCheckTopicGuard.Topic.CATEGORY));
            var snapshot = new RuleCheckEvidenceSnapshot("current", source, chunk, "2025.9.2", hash, text, true);
            var candidate = new RetrievedChunk(chunk, text, "synthetic", "synthetic", 1, "2025.9.2", hash, source);
            var tools = new RuleAgentEvidenceTools(
                    actor, task, new RuleCheckRuntimeSettings("p", "c", "s", "2025.9.2", 20, 5),
                    () -> List.of(entry), (q, n) -> List.of(candidate),
                    (s, c) -> Optional.of(snapshot), r -> { }, clock);
            return new RuleAgentTaskStore.Work() {
                @Override
                public RuleAgentRunner.Outcome run(AgentRunContext context, RuleAgentRunner.Input input) {
                    RuleAgentRunner.DecisionPort port = (v, t) -> {
                        decisions.incrementAndGet();
                        NextAction action;
                        if (v.observations().isEmpty()) {
                            action = new Search("q1", "类别");
                        } else if (v.facts().isEmpty()) {
                            action = new Read("q1", List.of(v.observations().getLast().candidates().getFirst().handle()));
                        } else if (!v.userConditions().containsKey("kind")) {
                            action = new Ask("q1", "kind", "必要条件", List.of("r:fact"));
                        } else {
                            action = new Finish(List.of(new Proposal("q1", List.of("r:fact"), List.of(), null)));
                        }
                        try {
                            return new RuleAgentRunner.Reply(new ObjectMapper().writeValueAsString(action), false);
                        } catch (Exception e) {
                            throw new IllegalStateException(e);
                        }
                    };
                    return new RuleAgentRunner(port, new RuleActionBroker(tools), clock).run(context, input);
                }

                @Override
                public boolean revalidate(ResultEnvelope result) {
                    return result.evidence().stream().allMatch(e -> tools.original(actor, task, e.originalToken()).isPresent());
                }
            };
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }
}
