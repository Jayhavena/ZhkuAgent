package com.zhku.knowledge.ruleagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhku.agent.agent.runtime.AgentRunContext;
import com.zhku.agent.agent.runtime.AgentRunObservationDispatcher;
import com.zhku.agent.agent.runtime.AgentRunState;
import com.zhku.agent.agent.runtime.AgentStopReason;
import com.zhku.agent.agent.runtime.contract.AgentRunEvent;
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
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.CyclicBarrier;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.BooleanSupplier;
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
                new ClassPathResource("db/migration/V27__persist_rule_agent_cancel_intent.sql"),
                new ClassPathResource("db/migration/V28__add_rule_agent_orphan_queued_index.sql"),
                new ClassPathResource("db/migration/V29__add_rule_agent_capacity_lock.sql"),
                new ClassPathResource("db/migration/V31__add_ttft_ms_and_sse_stream_audit.sql"))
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

    @Test
    void executorHeadroomAndOrphanQueuedRecoveryWithDispatchReleaseOnH2AndInMemory() throws Exception {
        // 1. 许可预留严格受限于并发余量，未消费 close 与重复 consume 语义准确，且不泄漏名额。
        try (var bounded = new BoundedVirtualTaskExecutor(2, 2)) {
            assertThat(bounded.availableExecutionHeadroom()).isEqualTo(2);
            var permits = bounded.tryReserveExecutionPermits(10);
            assertThat(permits).hasSize(2);
            assertThat(bounded.availableAdmissionSlots()).isEqualTo(2);
            assertThat(bounded.availableExecutionHeadroom()).isZero();
            assertThat(bounded.tryReserveExecutionPermits(1)).isEmpty();

            permits.getFirst().close();
            permits.getFirst().close(); // 幂等归还
            assertThat(bounded.availableAdmissionSlots()).isEqualTo(3);

            var done = new CountDownLatch(1);
            bounded.executeReserved(permits.get(1), done::countDown);
            assertThat(done.await(3, TimeUnit.SECONDS)).isTrue();
            assertThatThrownBy(() -> bounded.executeReserved(permits.get(1), () -> { }))
                    .isInstanceOf(IllegalStateException.class);
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (System.nanoTime() < deadline && bounded.availableAdmissionSlots() != 4) {
                Thread.sleep(10);
            }
            assertThat(bounded.availableAdmissionSlots()).isEqualTo(4);
        }

        // 2. H2 与 InMemoryRepository 均支持宽限期、取消排除、孤儿补捞与派发失败安全回退。
        var repositories = List.<RuleAgentTaskStateRepository>of(
                repository, new InMemoryRuleAgentTaskStateRepository());
        for (var repo : repositories) {
            Instant t0 = clock.instant();
            clockNow.set(t0);
            var orphan = repo.createTask(
                    owner, "课程类别是什么？", "h2-orphan-" + repo.getClass().getSimpleName(),
                    "0".repeat(64), Map.of(), t0.plusSeconds(300), 2, RuleAgentTaskStore.DEFAULT_LIMITS,
                    "trace-h2-orphan", t0).createdTask();
            var config = new ReliabilityConfig(Duration.ofSeconds(30), 2, 16, Duration.ofSeconds(5));

            try (var store = new RuleAgentTaskStore(
                    executor, (actor, task) -> deterministicWork(actor, task, new AtomicInteger()),
                    clock, RuleAgentTaskStore.DEFAULT_LIMITS, repo, config);
                 var reaper = new RuleAgentLeaseReaper(store, false, 0)) {
                clockNow.set(t0.plusSeconds(2));
                assertThat(reaper.reapOnce().recovered()).isZero();

                clockNow.set(t0.plusSeconds(6));
                assertThat(reaper.reapOnce().recovered()).isEqualTo(1);
                TaskSnapshot waiting = awaitStatus(store, owner, orphan.taskId(), TaskStatus.WAITING_USER);
                assertThat(waiting.taskStatus()).isEqualTo(TaskStatus.WAITING_USER);
            }

            // 派发失败释放语义验证
            Instant t1 = clock.instant();
            var resetCandidate = repo.createTask(
                    owner, "课程类别是什么？", "h2-release-" + repo.getClass().getSimpleName(),
                    "0".repeat(64), Map.of(), t1.plusSeconds(300), 2, RuleAgentTaskStore.DEFAULT_LIMITS,
                    "trace-h2-release", t1).createdTask();
            var claimed = repo.claimOrphanQueuedTasks(
                    t1.plusSeconds(6), Duration.ofSeconds(5), Duration.ofSeconds(30), 1);
            assertThat(claimed).hasSize(1);
            assertThat(repo.releaseClaimedExecutionToQueued(
                    resetCandidate.taskId(), claimed.getFirst().runId(), claimed.getFirst().dbVersion(),
                    t1.plusSeconds(6), claimed.getFirst().traceId())).isTrue();
            var rolledBack = repo.findTask(owner, resetCandidate.taskId(), t1.plusSeconds(6));
            assertThat(rolledBack.status()).isEqualTo(DbTaskStatus.QUEUED);
            assertThat(rolledBack.leaseExpiresAt()).isNull();
            assertThat(repo.listAuditEvents(resetCandidate.taskId())).extracting(AuditEvent::eventType)
                    .containsExactly("TASK_CREATED", "TASK_CLAIMED", "TASK_DISPATCH_RELEASED");
        }
    }

    @Test
    void reservedConcurrencyLocksForegroundPreWorkLeaseCheckAndExpiredQueuedQuotaOnH2AndInMemory() throws Exception {
        // Finding 1A: 预留令牌锁住真实并发信号量，前台插队提交在令牌消费完成前无法进入执行。
        try (var bounded = new BoundedVirtualTaskExecutor(1, 1)) {
            var permits = bounded.tryReserveExecutionPermits(1);
            assertThat(permits).hasSize(1);
            assertThat(bounded.availableConcurrencyPermits()).isZero();
            assertThat(bounded.availableAdmissionSlots()).isEqualTo(1);
            assertThat(bounded.availableExecutionHeadroom()).isZero();

            var order = new CopyOnWriteArrayList<String>();
            var fgEntered = new CountDownLatch(1);
            var fgDone = new CountDownLatch(1);
            bounded.execute(() -> {
                order.add("foreground");
                fgEntered.countDown();
                fgDone.countDown();
            });
            assertThat(fgEntered.await(60, TimeUnit.MILLISECONDS)).isFalse();
            assertThat(order).isEmpty();

            var reservedDone = new CountDownLatch(1);
            bounded.executeReserved(permits.getFirst(), () -> {
                order.add("reserved");
                reservedDone.countDown();
            });
            assertThat(reservedDone.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(fgDone.await(3, TimeUnit.SECONDS)).isTrue();
            assertThat(order).containsExactly("reserved", "foreground");

            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
            while (System.nanoTime() < deadline
                    && (bounded.availableAdmissionSlots() != 2 || bounded.availableConcurrencyPermits() != 1)) {
                Thread.sleep(10);
            }
            assertThat(bounded.availableAdmissionSlots()).isEqualTo(2);
            assertThat(bounded.availableConcurrencyPermits()).isEqualTo(1);
        }

        // Finding 1B / 2 / 3 在 H2 与 InMemory 双仓储上验证。
        var repositories = List.<RuleAgentTaskStateRepository>of(
                repository, new InMemoryRuleAgentTaskStateRepository());
        for (var repo : repositories) {
            Instant t0 = clock.instant();
            clockNow.set(t0);
            var config = new ReliabilityConfig(Duration.ofSeconds(30), 2, 16, Duration.ofSeconds(5));

            // Finding 1B: 若开跑前租约已被回收改版，Work.run 不得被再次调用。
            var supersededWorkRuns = new AtomicInteger();
            var immediateQueue = new ArrayList<Runnable>();
            var secondRepo = (repo instanceof JdbcRuleAgentTaskStateRepository)
                    ? new JdbcRuleAgentTaskStateRepository(dataSource, txManager)
                    : repo;
            RuleAgentTaskStore.Factory leaseStealingFactory = (actor, task) -> {
                clockNow.set(clockNow.get().plusSeconds(35));
                assertThat(secondRepo.reapExpiredLeases(clockNow.get(), 16)).hasSize(1);
                return new RuleAgentTaskStore.Work() {
                    @Override
                    public RuleAgentRunner.Outcome run(AgentRunContext context, RuleAgentRunner.Input input) {
                        supersededWorkRuns.incrementAndGet();
                        return deterministicWork(actor, task, new AtomicInteger()).run(context, input);
                    }

                    @Override
                    public boolean revalidate(ResultEnvelope previous) {
                        return false;
                    }
                };
            };
            try (var store = new RuleAgentTaskStore(
                    immediateQueue::add, leaseStealingFactory, clock,
                    RuleAgentTaskStore.DEFAULT_LIMITS, repo, config)) {
                var lost = store.create(owner, new CreateTask("课程类别是什么？", UUID.randomUUID()),
                        "h2-prework-lease-" + repo.getClass().getSimpleName(), "trace-prework");
                assertThat(immediateQueue).hasSize(1);
                immediateQueue.removeFirst().run();
                assertThat(supersededWorkRuns).hasValue(0);
                assertThat(repo.findTask(owner, lost.taskId(), clockNow.get()).status())
                        .isEqualTo(DbTaskStatus.QUEUED);
            }

            // Finding 2: 背压延期留在 QUEUED 的重试任务超过 expires_at 后，Reaper 收尾 FAILED/TASK_EXPIRED 并释放配额。
            Instant tQuota = clockNow.get().plusSeconds(10);
            clockNow.set(tQuota);
            var busyEntered = new CountDownLatch(1);
            var busyRelease = new CountDownLatch(1);
            try (var narrowExec = new BoundedVirtualTaskExecutor(1, 0);
                 var quotaStore = new RuleAgentTaskStore(
                         narrowExec,
                         (actor, task) -> {
                             var delegate = deterministicWork(actor, task, new AtomicInteger());
                             return new RuleAgentTaskStore.Work() {
                                 @Override
                                 public RuleAgentRunner.Outcome run(AgentRunContext ctx, RuleAgentRunner.Input in) {
                                     busyEntered.countDown();
                                     try {
                                         busyRelease.await(5, TimeUnit.SECONDS);
                                     } catch (InterruptedException interrupted) {
                                         Thread.currentThread().interrupt();
                                     }
                                     return delegate.run(ctx, in);
                                 }

                                 @Override
                                 public boolean revalidate(ResultEnvelope previous) {
                                     return delegate.revalidate(previous);
                                 }
                             };
                         },
                         clock, new RuleAgentTaskStore.Limits(1, 1, 8), repo, config);
                 var quotaReaper = new RuleAgentLeaseReaper(quotaStore, false, 0)) {
                // 清空上一轮遗留测试行后再占满唯一配额
                clockNow.set(tQuota.plusMillis(RuleAgentContract.DEFAULT_BUDGET.taskTtlMillis() + 5_000L));
                quotaReaper.reapOnce();
                tQuota = clockNow.get().plusSeconds(10);
                clockNow.set(tQuota);

                var task1 = quotaStore.create(owner, new CreateTask("课程类别是什么？", UUID.randomUUID()),
                        "h2-quota-1-" + repo.getClass().getSimpleName(), "trace-quota-1");
                assertThat(busyEntered.await(3, TimeUnit.SECONDS)).isTrue();

                // 推进至租约过期，在单槽位仍被占满时触发回收：retry 重置为 QUEUED 但因背压未入队。
                clockNow.set(tQuota.plusSeconds(35));
                assertThat(quotaReaper.reapOnce().retried()).isEqualTo(1);
                busyRelease.countDown();
                long idleDeadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3);
                while (System.nanoTime() < idleDeadline && narrowExec.availableAdmissionSlots() != 1) {
                    Thread.sleep(10);
                }

                // 未过有效期且仍处于 QUEUED，新创建受 Limits(1,1,8) 限制返回 CAPACITY。
                assertThatThrownBy(() -> quotaStore.create(
                        owner, new CreateTask("第二条？", UUID.randomUUID()),
                        "h2-quota-blocked-" + repo.getClass().getSimpleName(), "trace-quota-block"))
                        .isInstanceOfSatisfying(RuleAgentTaskStore.Failure.class,
                                f -> assertThat(f.code).isEqualTo(RuleAgentTaskStore.Code.CAPACITY));

                // 超过有效期但在下次收尾前依然占死配额；巡检收尾后释放配额。
                clockNow.set(tQuota.plusMillis(RuleAgentContract.DEFAULT_BUDGET.taskTtlMillis() + 1_000L));
                assertThatThrownBy(() -> quotaStore.create(
                        owner, new CreateTask("未收尾前仍占配额？", UUID.randomUUID()),
                        "h2-quota-still-blocked-" + repo.getClass().getSimpleName(), "trace-quota-still"))
                        .isInstanceOfSatisfying(RuleAgentTaskStore.Failure.class,
                                f -> assertThat(f.code).isEqualTo(RuleAgentTaskStore.Code.CAPACITY));

                var expiredSummary = quotaReaper.reapOnce();
                assertThat(expiredSummary.failed()).isEqualTo(1);
                assertThat(expiredSummary.recovered()).isZero();
                assertThat(repo.listAuditEvents(task1.taskId())).extracting(AuditEvent::eventType)
                        .contains("QUEUED_TASK_EXPIRED");
                var expiredTask = repo.findTaskForExecution(task1.taskId()).orElseThrow();
                assertThat(expiredTask.status()).isEqualTo(DbTaskStatus.FAILED);
                assertThat(expiredTask.failureCode()).isEqualTo("TASK_EXPIRED");
                assertThat(expiredTask.snapshot().taskStatus()).isEqualTo(TaskStatus.FAILED);

                var task2 = quotaStore.create(owner, new CreateTask("课程类别是什么？", UUID.randomUUID()),
                        "h2-quota-2-" + repo.getClass().getSimpleName(), "trace-quota-2");
                assertThat(awaitStatus(quotaStore, owner, task2.taskId(), TaskStatus.WAITING_USER).taskStatus())
                        .isEqualTo(TaskStatus.WAITING_USER);
            } finally {
                busyRelease.countDown();
            }

            // Finding 3: 自定义未实现 PermitAwareExecutor 的执行器禁止参与孤儿补捞。
            Instant tCustom = clockNow.get().plusSeconds(10);
            clockNow.set(tCustom);
            var unguardedOrphan = repo.createTask(
                    owner, "课程类别是什么？", "h2-custom-exec-" + repo.getClass().getSimpleName(),
                    "0".repeat(64), Map.of(), tCustom.plusSeconds(300), 2, RuleAgentTaskStore.DEFAULT_LIMITS,
                    "trace-custom-exec", tCustom).createdTask();
            clockNow.set(tCustom.plusSeconds(10));
            Executor plainExecutor = Runnable::run;
            try (var customStore = new RuleAgentTaskStore(
                    plainExecutor, (actor, task) -> deterministicWork(actor, task, new AtomicInteger()),
                    clock, RuleAgentTaskStore.DEFAULT_LIMITS, repo, config);
                 var customReaper = new RuleAgentLeaseReaper(customStore, false, 0)) {
                assertThat(customReaper.reapOnce().recovered()).isZero();
                var stayedQueued = repo.findTask(owner, unguardedOrphan.taskId(), clockNow.get());
                assertThat(stayedQueued.status()).isEqualTo(DbTaskStatus.QUEUED);
                assertThat(stayedQueued.dbVersion()).isZero();
            }
        }
    }

    @Test
    void codexRound2EnforcesPreWorkLeaseExpiryCancelHandleAndTaskTtlAcrossH2AndInMemory() throws Exception {
        var repositories = List.<RuleAgentTaskStateRepository>of(
                repository, new InMemoryRuleAgentTaskStateRepository());
        for (var repo : repositories) {
            // 1. P1 回归：即使租约巡检尚未改写数据库行，Clock 跨过 lease_expires_at 后开跑前检查也必须拒绝执行 Work.run。
            Instant tLease = clockNow.get().plusSeconds(10);
            clockNow.set(tLease);
            var config = new ReliabilityConfig(Duration.ofSeconds(30), 2, 16, Duration.ofSeconds(5));
            var expiredLeaseQueue = new ArrayList<Runnable>();
            var expiredLeaseWorkRuns = new AtomicInteger();
            RuleAgentTaskStore.Factory clockAdvancingFactory = (actor, task) -> {
                // 不调用任何 reaper，仅推进时钟跨过 lease_expires_at。
                clockNow.set(tLease.plusSeconds(31));
                return new RuleAgentTaskStore.Work() {
                    @Override
                    public RuleAgentRunner.Outcome run(AgentRunContext context, RuleAgentRunner.Input input) {
                        expiredLeaseWorkRuns.incrementAndGet();
                        return deterministicWork(actor, task, new AtomicInteger()).run(context, input);
                    }

                    @Override
                    public boolean revalidate(ResultEnvelope previous) {
                        return false;
                    }
                };
            };
            try (var store = new RuleAgentTaskStore(
                    expiredLeaseQueue::add, clockAdvancingFactory, clock,
                    RuleAgentTaskStore.DEFAULT_LIMITS, repo, config)) {
                var accepted = store.create(owner, new CreateTask("课程类别是什么？", UUID.randomUUID()),
                        "r2-prework-noreap-" + repo.getClass().getSimpleName(), "trace-r2-prework-noreap");
                assertThat(expiredLeaseQueue).hasSize(1);
                expiredLeaseQueue.removeFirst().run();
                assertThat(expiredLeaseWorkRuns).hasValue(0);
                var row = repo.findTaskForExecution(accepted.taskId()).orElseThrow();
                assertThat(row.status()).isEqualTo(DbTaskStatus.RUNNING);
                assertThat(row.dbVersion()).isEqualTo(1L);
            }
            // 隔离 Step 1 与 Step 2：推进超过总有效期并将上一步 RUNNING 回收为终态，避免污染下一步同库巡检计数。
            clockNow.set(tLease.plusMillis(RuleAgentContract.DEFAULT_BUDGET.taskTtlMillis() + 1_000L));
            assertThat(repo.reapExpiredLeases(clockNow.get(), 16)).hasSize(1);

            // 2. P1 回归：create() 落库 QUEUED 后暂停，Reaper 抢先补捞开跑，晚到 create() 完成槽位注册后仍可取消正在跑的上下文。
            Instant tCancel = clockNow.get().plusSeconds(10);
            clockNow.set(tCancel);
            var workEntered = new CountDownLatch(1);
            var workerInterrupted = new CountDownLatch(1);
            var releaseWork = new CountDownLatch(1);
            var capturedContexts = new CopyOnWriteArrayList<AgentRunContext>();
            var cancelRaceRuns = new AtomicInteger();
            var lateCreateHook = new AtomicReference<Runnable>();

            RuleAgentTaskStateRepository hookingRepo = new DelegatingTaskRepository(repo) {
                @Override
                public CreateOutcome createTask(
                        Owner taskOwner, String question, String idempotencyKey, String requestSha256,
                        Map<String, String> initialConditions, Instant expiresAt, int maxRetries,
                        RuleAgentTaskStore.Limits limits, String traceId, Instant now) {
                    CreateOutcome created = super.createTask(
                            taskOwner, question, idempotencyKey, requestSha256, initialConditions,
                            expiresAt, maxRetries, limits, traceId, now);
                    Runnable hook = lateCreateHook.getAndSet(null);
                    if (hook != null) {
                        hook.run();
                    }
                    return created;
                }
            };

            try (var exec = new BoundedVirtualTaskExecutor(4, 16);
                 var store = new RuleAgentTaskStore(
                         exec,
                         (actor, task) -> new RuleAgentTaskStore.Work() {
                             @Override
                             public RuleAgentRunner.Outcome run(AgentRunContext context, RuleAgentRunner.Input input) {
                                 cancelRaceRuns.incrementAndGet();
                                 capturedContexts.add(context);
                                 workEntered.countDown();
                                 try {
                                     releaseWork.await(5, TimeUnit.SECONDS);
                                 } catch (InterruptedException interrupted) {
                                     workerInterrupted.countDown();
                                     Thread.currentThread().interrupt();
                                     throw new IllegalStateException("worker stopped", interrupted);
                                 }
                                 return deterministicWork(actor, task, new AtomicInteger()).run(context, input);
                             }

                             @Override
                             public boolean revalidate(ResultEnvelope previous) {
                                 return false;
                             }
                         },
                         clock, RuleAgentTaskStore.DEFAULT_LIMITS, hookingRepo, config);
                 var reaper = new RuleAgentLeaseReaper(store, false, 0)) {
                lateCreateHook.set(() -> {
                    // createTask 已提交 QUEUED，模拟提交后暂停：Reaper 推进时钟越过宽限期并补捞开跑，之后 create() 才继续注册。
                    clockNow.set(tCancel.plusSeconds(10));
                    assertThat(reaper.reapOnce().recovered()).isEqualTo(1);
                    try {
                        assertThat(workEntered.await(5, TimeUnit.SECONDS)).isTrue();
                    } catch (InterruptedException e) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError(e);
                    }
                });
                var accepted = store.create(owner, new CreateTask("课程类别是什么？", UUID.randomUUID()),
                        "r2-cancel-race-" + repo.getClass().getSimpleName(), "trace-r2-cancel-race");
                store.cancel(owner, accepted.taskId(),
                        new Cancel(accepted.runId(), accepted.version(), UUID.randomUUID()),
                        "r2-cancel-cmd-" + repo.getClass().getSimpleName(), "trace-r2-cancel-cmd");

                assertThat(capturedContexts).hasSize(1);
                AgentRunContext activeWorkerContext = capturedContexts.getFirst();
                // 工作线程可能在 cancel() 返回前已从 STOP_REQUESTED 推进到终态 CANCELLED，两种状态均已进入停止收敛。
                assertThat(activeWorkerContext.state()).isIn(AgentRunState.STOP_REQUESTED, AgentRunState.CANCELLED);
                assertThat(activeWorkerContext.stopReason()).isEqualTo(AgentStopReason.USER_REQUEST);
                assertThat(workerInterrupted.await(5, TimeUnit.SECONDS)).isTrue();
                assertThat(awaitStatus(store, owner, accepted.taskId(), TaskStatus.STOPPED).taskStatus())
                        .isEqualTo(TaskStatus.STOPPED);
                assertThat(cancelRaceRuns).hasValue(1);
                assertThat(store.history(owner, accepted.taskId())).hasSize(1);
            } finally {
                releaseWork.countDown();
            }

            // 3. P2 回归：已过总有效期 expires_at 的 RUNNING 任务租约回收时必须直接 FAILED/TASK_EXPIRED（不得 RETRY），且正常抢占拒绝过期 QUEUED。
            Instant tTtl = clockNow.get().plusSeconds(10);
            clockNow.set(tTtl);
            var expiredRunning = repo.createTask(
                    owner, "课程类别是什么？", "r2-running-ttl-" + repo.getClass().getSimpleName(),
                    "0".repeat(64), Map.of(), tTtl.plusSeconds(60), 2, RuleAgentTaskStore.DEFAULT_LIMITS,
                    "trace-r2-running-ttl", tTtl).createdTask();
            assertThat(repo.claimForExecution(
                    expiredRunning.taskId(), expiredRunning.runId(), expiredRunning.dbVersion(),
                    Duration.ofSeconds(30), tTtl, "trace-r2-running-ttl")).isPresent();

            var expiredQueued = repo.createTask(
                    owner, "课程类别是什么？", "r2-queued-ttl-" + repo.getClass().getSimpleName(),
                    "0".repeat(64), Map.of(), tTtl.plusSeconds(60), 2, RuleAgentTaskStore.DEFAULT_LIMITS,
                    "trace-r2-queued-ttl", tTtl).createdTask();

            clockNow.set(tTtl.plusSeconds(65));
            // 正常 QUEUED 抢占必须拒绝已过期任务，防止额外启动 Work.run。
            assertThat(repo.claimForExecution(
                    expiredQueued.taskId(), expiredQueued.runId(), expiredQueued.dbVersion(),
                    Duration.ofSeconds(30), clockNow.get(), "trace-r2-queued-ttl")).isEmpty();

            var ttlReaped = repo.reapExpiredLeases(clockNow.get(), 16);
            assertThat(ttlReaped).hasSize(2);
            assertThat(ttlReaped).allSatisfy(item -> assertThat(item.action())
                    .isEqualTo(RuleAgentTaskStateRepository.ReapAction.FAILED));

            var runningTerminal = repo.findTaskForExecution(expiredRunning.taskId()).orElseThrow();
            assertThat(runningTerminal.status()).isEqualTo(DbTaskStatus.FAILED);
            assertThat(runningTerminal.failureCode()).isEqualTo("TASK_EXPIRED");
            assertThat(runningTerminal.retryCount()).isZero();
            assertThat(repo.listAuditEvents(expiredRunning.taskId())).extracting(AuditEvent::eventType)
                    .contains("TASK_EXPIRED_FAILED")
                    .doesNotContain("LEASE_REAPED_RETRY");

            var queuedTerminal = repo.findTaskForExecution(expiredQueued.taskId()).orElseThrow();
            assertThat(queuedTerminal.status()).isEqualTo(DbTaskStatus.FAILED);
            assertThat(queuedTerminal.failureCode()).isEqualTo("TASK_EXPIRED");
        }
    }

    @Test
    void codexRound3FixesObserverLeakLateMessageHistoryAndExactExpiryBoundariesAcrossH2AndInMemory()
            throws Exception {
        var repositories = List.<RuleAgentTaskStateRepository>of(
                repository, new InMemoryRuleAgentTaskStateRepository());
        for (var repo : repositories) {
            // 1. P1 回归：开跑前租约失效（无论时钟到期未改行，还是巡检先触发 requestStop）都不得泄漏观察器 32 名额登记。
            Instant tObs = clockNow.get().plusSeconds(10);
            clockNow.set(tObs);
            var leaseConfig = new ReliabilityConfig(Duration.ofSeconds(30), 2, 16, Duration.ofSeconds(5));
            AgentRunObservationDispatcher dispatcher = AgentRunObservationDispatcher.createOwned();
            try {
                var secondRepo = (repo instanceof JdbcRuleAgentTaskStateRepository)
                        ? new JdbcRuleAgentTaskStateRepository(dataSource, txManager)
                        : repo;
                var obsEvents = new CopyOnWriteArrayList<AgentRunEvent>();
                var noReapQueue = new ArrayList<Runnable>();
                var noReapRuns = new AtomicInteger();
                Instant tNoReap = tObs;
                RuleAgentTaskStore.Factory noReapFactory = (actor, task) -> {
                    // 仅推进到 exact leaseExpiresAt，不提前跑 reaper。
                    clockNow.set(tNoReap.plusSeconds(30));
                    return new RuleAgentTaskStore.Work() {
                        @Override
                        public RuleAgentRunner.Outcome run(AgentRunContext context, RuleAgentRunner.Input input) {
                            noReapRuns.incrementAndGet();
                            return deterministicWork(actor, task, new AtomicInteger()).run(context, input);
                        }

                        @Override
                        public boolean revalidate(ResultEnvelope previous) {
                            return false;
                        }
                    };
                };
                try (var store = new RuleAgentTaskStore(
                        noReapQueue::add, noReapFactory, clock, RuleAgentTaskStore.DEFAULT_LIMITS,
                        obsEvents::add, dispatcher, repo, leaseConfig)) {
                    store.create(owner, new CreateTask("课程类别是什么？", UUID.randomUUID()),
                            "r3-obs-noreap-" + repo.getClass().getSimpleName(), "trace-r3-obs-noreap");
                    assertThat(noReapQueue).hasSize(1);
                    noReapQueue.removeFirst().run();
                    assertThat(noReapRuns).hasValue(0);
                    awaitCondition(() -> dispatcher.status().registeredCount() == 0
                            && dispatcher.status().inFlightCount() == 0
                            && dispatcher.status().ticketCount() == 0,
                            () -> "status=" + dispatcher.status() + ", events=" + obsEvents);
                }
                // store.close() 后仍不得新增或遗留未排空观察器登记，且 exact now == leaseExpiresAt 时巡检必须立即回收。
                assertThat(dispatcher.status().registeredCount()).isZero();
                var reapedAtExactLease = secondRepo.reapExpiredLeases(clockNow.get(), 16);
                assertThat(reapedAtExactLease).hasSize(1);
                assertThat(reapedAtExactLease.getFirst().action()).isEqualTo(RuleAgentTaskStateRepository.ReapAction.RETRY);

                // 清理上一步遗留 QUEUED 行后再测 reaper 先行 requestStop 的开跑前 LEASE_LOST 分支。
                clockNow.set(tObs.plusMillis(RuleAgentContract.DEFAULT_BUDGET.taskTtlMillis() + 5_000L));
                secondRepo.reapExpiredLeases(clockNow.get(), 16);

                Instant tReapedPreWork = clockNow.get().plusSeconds(10);
                clockNow.set(tReapedPreWork);
                var preReapQueue = new ArrayList<Runnable>();
                var preReapRuns = new AtomicInteger();
                var storeRef = new AtomicReference<RuleAgentTaskStore>();
                RuleAgentTaskStore.Factory reapedInFactory = (actor, task) -> {
                    clockNow.set(tReapedPreWork.plusSeconds(31));
                    assertThat(storeRef.get().reapExpiredLeases().retried()).isEqualTo(1);
                    return new RuleAgentTaskStore.Work() {
                        @Override
                        public RuleAgentRunner.Outcome run(AgentRunContext context, RuleAgentRunner.Input input) {
                            preReapRuns.incrementAndGet();
                            return deterministicWork(actor, task, new AtomicInteger()).run(context, input);
                        }

                        @Override
                        public boolean revalidate(ResultEnvelope previous) {
                            return false;
                        }
                    };
                };
                try (var store = new RuleAgentTaskStore(
                        preReapQueue::add, reapedInFactory, clock, RuleAgentTaskStore.DEFAULT_LIMITS,
                        obsEvents::add, dispatcher, repo, leaseConfig)) {
                    storeRef.set(store);
                    store.create(owner, new CreateTask("课程类别是什么？", UUID.randomUUID()),
                            "r3-obs-reaped-" + repo.getClass().getSimpleName(), "trace-r3-obs-reaped");
                    assertThat(preReapQueue).hasSize(1);
                    preReapQueue.removeFirst().run();
                    assertThat(preReapRuns).hasValue(0);
                    awaitCondition(() -> dispatcher.status().registeredCount() == 0
                            && dispatcher.status().inFlightCount() == 0
                            && dispatcher.status().ticketCount() == 0,
                            () -> "repo=" + repo.getClass().getSimpleName()
                                    + ", status=" + dispatcher.status() + ", events=" + obsEvents);
                    // 推进 TTL 并排空重试队列，确保 RETRY 产生的候补上下文也在退出前干净收尾。
                    clockNow.set(tReapedPreWork.plusMillis(RuleAgentContract.DEFAULT_BUDGET.taskTtlMillis() + 5_000L));
                    preReapQueue.forEach(Runnable::run);
                    preReapQueue.clear();
                    assertThat(preReapRuns).hasValue(0);
                    awaitCondition(() -> dispatcher.status().registeredCount() == 0
                            && dispatcher.status().inFlightCount() == 0
                            && dispatcher.status().ticketCount() == 0,
                            () -> "after retry drain status=" + dispatcher.status() + ", events=" + obsEvents);
                }
                assertThat(dispatcher.status().registeredCount()).isZero();
                secondRepo.reapExpiredLeases(clockNow.get(), 16);
            } finally {
                dispatcher.close(Duration.ofSeconds(1));
                awaitCondition(() -> dispatcher.status().liveThreadCount() == 0,
                        () -> "close status=" + dispatcher.status());
            }

            // 2. P2 回归：补捞先于 message() 注册并完成澄清轮后，晚到 message() 返回不得覆盖为首问、须保留真实用户回复与状态。
            Instant tMsg = clockNow.get().plusSeconds(10);
            clockNow.set(tMsg);
            var afterClarificationHook = new AtomicReference<Runnable>();
            RuleAgentTaskStateRepository messageHookRepo = new DelegatingTaskRepository(repo) {
                @Override
                public ClarificationOutcome submitClarification(
                        Owner taskOwner, UUID taskId, UUID continuationToken, long expectedDbVersion,
                        long expectedSnapshotVersion, String idempotencyKey, String requestSha256,
                        Map<String, String> updatedConditions, ResultEnvelope previousResult,
                        RuleAgentTaskStore.Limits limits, String traceId, Instant now) {
                    ClarificationOutcome resumed = super.submitClarification(
                            taskOwner, taskId, continuationToken, expectedDbVersion, expectedSnapshotVersion,
                            idempotencyKey, requestSha256, updatedConditions, previousResult, limits, traceId, now);
                    Runnable hook = afterClarificationHook.getAndSet(null);
                    if (hook != null) {
                        hook.run();
                    }
                    return resumed;
                }
            };
            try (var exec = new BoundedVirtualTaskExecutor(4, 16);
                 var store = new RuleAgentTaskStore(
                         exec, (actor, task) -> deterministicWork(actor, task, new AtomicInteger()),
                         clock, RuleAgentTaskStore.DEFAULT_LIMITS, messageHookRepo, leaseConfig);
                 var reaper = new RuleAgentLeaseReaper(store, false, 0)) {
                var first = store.create(owner, new CreateTask("课程类别是什么？", UUID.randomUUID()),
                        "r3-msg-1-" + repo.getClass().getSimpleName(), "trace-r3-msg-1");
                TaskSnapshot waiting = awaitStatus(store, owner, first.taskId(), TaskStatus.WAITING_USER);

                afterClarificationHook.set(() -> {
                    clockNow.set(tMsg.plusSeconds(10));
                    assertThat(reaper.reapOnce().recovered()).isEqualTo(1);
                    try {
                        awaitStatus(store, owner, first.taskId(), TaskStatus.RESOLVED);
                    } catch (Exception e) {
                        throw new AssertionError(e);
                    }
                });
                store.message(owner, first.taskId(),
                        new Message("A", waiting.continuationToken(), waiting.version(), UUID.randomUUID()),
                        "r3-msg-2-" + repo.getClass().getSimpleName(), "trace-r3-msg-2");

                List<RuleAgentTaskStore.Turn> history = store.history(owner, first.taskId());
                assertThat(history).hasSize(2);
                assertThat(history.get(1).message()).isEqualTo("A");
                assertThat(history.get(1).status()).isEqualTo(TaskStatus.RESOLVED);
                assertThat(history.get(1).attempts()).isPositive();
                awaitExecutorIdle(exec, 20);
            }

            // 3. P2 回归：精确边界（now == leaseExpiresAt == expiresAt、now == expiresAt < leaseExpiresAt、now == expiresAt 正常/孤儿抢占）。
            Instant tBound = clockNow.get().plusSeconds(10);
            clockNow.set(tBound);
            long ttlMs = RuleAgentContract.DEFAULT_BUDGET.taskTtlMillis();
            // 3a: leaseExpiresAt == expiresAt
            var equalBoundaryConfig = new ReliabilityConfig(Duration.ofMillis(ttlMs), 2, 16, Duration.ofSeconds(5));
            var equalQueue = new ArrayList<Runnable>();
            var equalRuns = new AtomicInteger();
            try (var equalStore = new RuleAgentTaskStore(
                    equalQueue::add,
                    (actor, task) -> {
                        clockNow.set(tBound.plusMillis(ttlMs));
                        return new RuleAgentTaskStore.Work() {
                            @Override
                            public RuleAgentRunner.Outcome run(AgentRunContext ctx, RuleAgentRunner.Input in) {
                                equalRuns.incrementAndGet();
                                return deterministicWork(actor, task, new AtomicInteger()).run(ctx, in);
                            }

                            @Override
                            public boolean revalidate(ResultEnvelope prev) {
                                return false;
                            }
                        };
                    },
                    clock, RuleAgentTaskStore.DEFAULT_LIMITS, repo, equalBoundaryConfig)) {
                var eqAccepted = equalStore.create(owner, new CreateTask("课程类别是什么？", UUID.randomUUID()),
                        "r3-eq-bound-" + repo.getClass().getSimpleName(), "trace-r3-eq-bound");
                equalQueue.removeFirst().run();
                assertThat(equalRuns).hasValue(0);
                var eqReaped = repo.reapExpiredLeases(clockNow.get(), 16);
                assertThat(eqReaped).hasSize(1);
                assertThat(eqReaped.getFirst().taskId()).isEqualTo(eqAccepted.taskId());
                assertThat(eqReaped.getFirst().action()).isEqualTo(RuleAgentTaskStateRepository.ReapAction.FAILED);
                assertThat(repo.findTaskForExecution(eqAccepted.taskId()).orElseThrow().failureCode())
                        .isEqualTo("TASK_EXPIRED");
            }

            // 3b: leaseExpiresAt > expiresAt（租约仍有效，但已精确到达总有效期 expiresAt）
            Instant tEarlyTtl = clockNow.get().plusSeconds(10);
            clockNow.set(tEarlyTtl);
            var longerLeaseConfig = new ReliabilityConfig(
                    Duration.ofMillis(ttlMs + 60_000L), 2, 16, Duration.ofSeconds(5));
            var earlyQueue = new ArrayList<Runnable>();
            var earlyRuns = new AtomicInteger();
            try (var earlyStore = new RuleAgentTaskStore(
                    earlyQueue::add,
                    (actor, task) -> {
                        clockNow.set(tEarlyTtl.plusMillis(ttlMs));
                        return new RuleAgentTaskStore.Work() {
                            @Override
                            public RuleAgentRunner.Outcome run(AgentRunContext ctx, RuleAgentRunner.Input in) {
                                earlyRuns.incrementAndGet();
                                return deterministicWork(actor, task, new AtomicInteger()).run(ctx, in);
                            }

                            @Override
                            public boolean revalidate(ResultEnvelope prev) {
                                return false;
                            }
                        };
                    },
                    clock, RuleAgentTaskStore.DEFAULT_LIMITS, repo, longerLeaseConfig)) {
                var ttlAccepted = earlyStore.create(owner, new CreateTask("课程类别是什么？", UUID.randomUUID()),
                        "r3-ttl-bound-" + repo.getClass().getSimpleName(), "trace-r3-ttl-bound");
                earlyQueue.removeFirst().run();
                assertThat(earlyRuns).hasValue(0);
                var ttlReaped = repo.reapExpiredLeases(clockNow.get(), 16);
                assertThat(ttlReaped).hasSize(1);
                assertThat(ttlReaped.getFirst().taskId()).isEqualTo(ttlAccepted.taskId());
                assertThat(ttlReaped.getFirst().action()).isEqualTo(RuleAgentTaskStateRepository.ReapAction.FAILED);
                assertThat(repo.listAuditEvents(ttlAccepted.taskId())).extracting(AuditEvent::eventType)
                        .contains("TASK_EXPIRED_FAILED");
            }

            // 3c: QUEUED 在 exact now == expiresAt 时刻，正常抢占与孤儿补捞均必须拒绝，随后巡检立即收尾。
            Instant tExactQueued = clockNow.get().plusSeconds(10);
            clockNow.set(tExactQueued);
            var exactQueued = repo.createTask(
                    owner, "课程类别是什么？", "r3-queued-exact-" + repo.getClass().getSimpleName(),
                    "0".repeat(64), Map.of(), tExactQueued.plusSeconds(30), 2, RuleAgentTaskStore.DEFAULT_LIMITS,
                    "trace-r3-queued-exact", tExactQueued).createdTask();
            clockNow.set(tExactQueued.plusSeconds(30));
            assertThat(repo.claimForExecution(
                    exactQueued.taskId(), exactQueued.runId(), exactQueued.dbVersion(),
                    Duration.ofSeconds(30), clockNow.get(), "trace-r3-queued-exact")).isEmpty();
            assertThat(repo.claimOrphanQueuedTasks(
                    clockNow.get(), Duration.ZERO, Duration.ofSeconds(30), 16)).isEmpty();
            var reapedQueuedExact = repo.reapExpiredLeases(clockNow.get(), 16);
            assertThat(reapedQueuedExact).hasSize(1);
            assertThat(reapedQueuedExact.getFirst().taskId()).isEqualTo(exactQueued.taskId());
            assertThat(repo.findTaskForExecution(exactQueued.taskId()).orElseThrow().failureCode())
                    .isEqualTo("TASK_EXPIRED");
        }
    }

    @Test
    void codexRound4FixesDispatchCancelRaceVersionRegressionAndFactoryThrowLeaseLostAcrossH2AndInMemory()
            throws Exception {
        var repositories = List.<RuleAgentTaskStateRepository>of(
                repository, new InMemoryRuleAgentTaskStateRepository());
        for (var repo : repositories) {
            var secondRepo = (repo instanceof JdbcRuleAgentTaskStateRepository)
                    ? new JdbcRuleAgentTaskStateRepository(dataSource, txManager)
                    : repo;
            var leaseConfig = new ReliabilityConfig(Duration.ofSeconds(30), 2, 16, Duration.ofSeconds(5));
            AgentRunObservationDispatcher dispatcher = AgentRunObservationDispatcher.createOwned();
            try {
                var obsEvents = new CopyOnWriteArrayList<AgentRunEvent>();
                var dispatchHook = new AtomicReference<Runnable>();
                var allowPermit = new AtomicBoolean(true);
                var foregroundDeferred = new CopyOnWriteArrayList<Runnable>();
                var workRuns = new AtomicInteger();

                RuleAgentTaskStore.PermitAwareExecutor rejectingPermitExecutor =
                        new RuleAgentTaskStore.PermitAwareExecutor() {
                            @Override
                            public List<? extends RuleAgentTaskStore.ExecutionPermit> tryReserveExecutionPermits(
                                    int maxCount) {
                                if (!allowPermit.get()) {
                                    return List.of();
                                }
                                return List.of(() -> { });
                            }

                            @Override
                            public void executeReserved(RuleAgentTaskStore.ExecutionPermit permit, Runnable command) {
                                Runnable hook = dispatchHook.getAndSet(null);
                                if (hook != null) {
                                    hook.run();
                                }
                                throw new RejectedExecutionException("synthetic dispatch rejection");
                            }

                            @Override
                            public void execute(Runnable command) {
                                foregroundDeferred.add(command);
                            }
                        };

                // 1a (Order 1): cancel() 在 executeReserved 抛拒绝前到达 -> 清槽并排空已触发 STOP_REQUESTED 的孤儿上下文。
                Instant t0 = clockNow.get().plusSeconds(10);
                clockNow.set(t0);
                var orphan1 = repo.createTask(
                        owner, "课程类别是什么？", "r4-cancel-order1-" + repo.getClass().getSimpleName(),
                        "0".repeat(64), Map.of(), t0.plusSeconds(300), 2, RuleAgentTaskStore.DEFAULT_LIMITS,
                        "trace-r4-o1", t0).createdTask();

                try (var store = new RuleAgentTaskStore(
                        rejectingPermitExecutor,
                        (actor, task) -> {
                            workRuns.incrementAndGet();
                            return deterministicWork(actor, task, new AtomicInteger());
                        },
                        clock, RuleAgentTaskStore.DEFAULT_LIMITS, obsEvents::add, dispatcher, repo, leaseConfig);
                     var reaper = new RuleAgentLeaseReaper(store, false, 0)) {
                    clockNow.set(t0.plusSeconds(10));
                    dispatchHook.set(() -> store.cancel(
                            owner, orphan1.taskId(),
                            new Cancel(orphan1.runId(), orphan1.snapshotVersion(), UUID.randomUUID()),
                            "r4-cancel-cmd1-" + repo.getClass().getSimpleName(), "trace-r4-o1-cancel"));
                    var summary1 = reaper.reapOnce();
                    assertThat(summary1.recovered()).isZero();
                    assertThat(summary1.stopped()).isEqualTo(1);
                    awaitCondition(() -> dispatcher.status().registeredCount() == 0
                            && dispatcher.status().inFlightCount() == 0
                            && dispatcher.status().ticketCount() == 0,
                            () -> "r4-o1 status=" + dispatcher.status());
                    var row1 = repo.findTaskForExecution(orphan1.taskId()).orElseThrow();
                    assertThat(row1.status()).isEqualTo(DbTaskStatus.STOPPED);
                    assertThat(repo.listAuditEvents(orphan1.taskId())).extracting(AuditEvent::eventType)
                            .contains("TASK_DISPATCH_RELEASED", "TASK_STOPPED");

                    // 1a (Order 2): executeReserved 先抛拒绝清空句柄，紧接着 cancel() -> 持久化取消意图且不得泄漏观察器。
                    Instant t1 = clockNow.get().plusSeconds(10);
                    clockNow.set(t1);
                    var orphan2 = repo.createTask(
                            owner, "课程类别是什么？", "r4-cancel-order2-" + repo.getClass().getSimpleName(),
                            "0".repeat(64), Map.of(), t1.plusSeconds(300), 2, RuleAgentTaskStore.DEFAULT_LIMITS,
                            "trace-r4-o2", t1).createdTask();
                    clockNow.set(t1.plusSeconds(10));
                    var summary2 = reaper.reapOnce();
                    assertThat(summary2.recovered()).isZero();
                    assertThat(summary2.stopped()).isZero();
                    store.cancel(owner, orphan2.taskId(),
                            new Cancel(orphan2.runId(), orphan2.snapshotVersion(), UUID.randomUUID()),
                            "r4-cancel-cmd2-" + repo.getClass().getSimpleName(), "trace-r4-o2-cancel");
                    assertThat(dispatcher.status().registeredCount()).isZero();
                    assertThat(dispatcher.status().ticketCount()).isZero();
                    assertThat(repo.findTaskForExecution(orphan2.taskId()).orElseThrow().cancelRequestedAt())
                            .isNotNull();
                    assertThat(secondRepo.reapExpiredLeases(clockNow.get(), 16)).hasSize(1);

                    // 1b: scheduleRetry 返回 false 时清理未启动重试句柄，随后 cancel() 不得泄漏观察器。
                    Instant tRetry = clockNow.get().plusSeconds(10);
                    clockNow.set(tRetry);
                    var stuck = repo.createTask(
                            owner, "课程类别是什么？", "r4-retry-cancel-" + repo.getClass().getSimpleName(),
                            "0".repeat(64), Map.of(), tRetry.plusSeconds(300), 2, RuleAgentTaskStore.DEFAULT_LIMITS,
                            "trace-r4-retry", tRetry).createdTask();
                    assertThat(repo.claimForExecution(
                            stuck.taskId(), stuck.runId(), stuck.dbVersion(),
                            Duration.ofSeconds(30), tRetry, "trace-r4-retry")).isPresent();
                    clockNow.set(tRetry.plusSeconds(35));
                    allowPermit.set(false);
                    var retrySummary = reaper.reapOnce();
                    assertThat(retrySummary.retried()).isEqualTo(1);
                    var afterRetry = repo.findTaskForExecution(stuck.taskId()).orElseThrow();
                    store.cancel(owner, stuck.taskId(),
                            new Cancel(afterRetry.runId(), afterRetry.snapshotVersion(), UUID.randomUUID()),
                            "r4-retry-cancel-cmd-" + repo.getClass().getSimpleName(), "trace-r4-retry-cancel");
                    assertThat(dispatcher.status().registeredCount()).isZero();
                    assertThat(dispatcher.status().ticketCount()).isZero();
                    assertThat(secondRepo.reapExpiredLeases(clockNow.get(), 16)).hasSize(1);
                }
                assertThat(dispatcher.status().registeredCount()).isZero();

                // 2. P1 回归：补捞以 v1 激活后派发失败清空 activeContext，晚到的前台 create(v0) 不得倒退 activeDbVersion 并重新挂回。
                Instant tVer = clockNow.get().plusSeconds(10);
                clockNow.set(tVer);
                allowPermit.set(true);
                foregroundDeferred.clear();
                var afterCreateHook = new AtomicReference<Runnable>();
                RuleAgentTaskStateRepository hookRepo = new DelegatingTaskRepository(repo) {
                    @Override
                    public CreateOutcome createTask(
                            Owner taskOwner, String question, String idempotencyKey, String requestSha256,
                            Map<String, String> initialConditions, Instant expiresAt, int maxRetries,
                            RuleAgentTaskStore.Limits limits, String traceId, Instant now) {
                        CreateOutcome outcome = super.createTask(
                                taskOwner, question, idempotencyKey, requestSha256,
                                initialConditions, expiresAt, maxRetries, limits, traceId, now);
                        Runnable hook = afterCreateHook.getAndSet(null);
                        if (hook != null) {
                            hook.run();
                        }
                        return outcome;
                    }
                };
                try (var store = new RuleAgentTaskStore(
                        rejectingPermitExecutor,
                        (actor, task) -> {
                            workRuns.incrementAndGet();
                            return deterministicWork(actor, task, new AtomicInteger());
                        },
                        clock, RuleAgentTaskStore.DEFAULT_LIMITS, obsEvents::add, dispatcher, hookRepo, leaseConfig);
                     var reaper = new RuleAgentLeaseReaper(store, false, 0)) {
                    afterCreateHook.set(() -> {
                        clockNow.set(tVer.plusSeconds(10));
                        // 补捞以 v1 激活并抛拒绝，清理 activeContext=null 但保留高水位 activeDbVersion=1；DB 回退为 QUEUED/v2。
                        assertThat(reaper.reapOnce().recovered()).isZero();
                    });
                    var accepted = store.create(owner, new CreateTask("课程类别是什么？", UUID.randomUUID()),
                            "r4-version-hwm-" + repo.getClass().getSimpleName(), "trace-r4-ver");
                    store.cancel(owner, accepted.taskId(),
                            new Cancel(accepted.runId(), accepted.version(), UUID.randomUUID()),
                            "r4-version-cancel-" + repo.getClass().getSimpleName(), "trace-r4-ver-cancel");
                    // 若 create(v0) 错误重新激活了句柄，此处会触发 STOP_REQUESTED 导致 registeredCount=1。
                    assertThat(dispatcher.status().registeredCount()).isZero();
                    assertThat(dispatcher.status().ticketCount()).isZero();
                    foregroundDeferred.forEach(Runnable::run);
                    assertThat(dispatcher.status().registeredCount()).isZero();
                    assertThat(secondRepo.reapExpiredLeases(clockNow.get(), 16)).hasSize(1);
                }

                // 3. P1 回归：maxRetries=0 时 factory.open() 期间巡检终态中断并抛出 CancellationException，必须走 LEASE_LOST 清理且不写事务 B。
                Instant tFactoryThrow = clockNow.get().plusSeconds(10);
                clockNow.set(tFactoryThrow);
                var zeroRetryConfig = new ReliabilityConfig(Duration.ofSeconds(30), 0, 16, Duration.ofSeconds(5));
                var throwQueue = new ArrayList<Runnable>();
                var storeRef = new AtomicReference<RuleAgentTaskStore>();
                RuleAgentTaskStore.Factory throwingFactory = (actor, task) -> {
                    clockNow.set(tFactoryThrow.plusSeconds(31));
                    assertThat(storeRef.get().reapExpiredLeases().failed()).isEqualTo(1);
                    RuleAgentRunDeadline.checkActive();
                    throw new AssertionError("unreachable");
                };
                try (var store = new RuleAgentTaskStore(
                        throwQueue::add, throwingFactory, clock, RuleAgentTaskStore.DEFAULT_LIMITS,
                        obsEvents::add, dispatcher, repo, zeroRetryConfig)) {
                    storeRef.set(store);
                    var accepted = store.create(owner, new CreateTask("课程类别是什么？", UUID.randomUUID()),
                            "r4-factory-throw-" + repo.getClass().getSimpleName(), "trace-r4-factory-throw");
                    assertThat(throwQueue).hasSize(1);
                    throwQueue.removeFirst().run();
                    awaitCondition(() -> dispatcher.status().registeredCount() == 0
                            && dispatcher.status().inFlightCount() == 0
                            && dispatcher.status().ticketCount() == 0,
                            () -> "r4-factory-throw status=" + dispatcher.status());
                    var terminal = repo.findTaskForExecution(accepted.taskId()).orElseThrow();
                    assertThat(terminal.status()).isEqualTo(DbTaskStatus.FAILED);
                    assertThat(terminal.failureCode()).isEqualTo("LEASE_EXPIRED_MAX_RETRIES");
                    assertThat(repo.listAuditEvents(accepted.taskId())).extracting(AuditEvent::eventType)
                            .contains("LEASE_REAPED_FAILED")
                            .doesNotContain("TASK_STALE_WRITE_DISCARDED");
                }
                assertThat(dispatcher.status().registeredCount()).isZero();
                assertThat(workRuns).hasValue(0);
            } finally {
                dispatcher.close(Duration.ofSeconds(1));
                awaitCondition(() -> dispatcher.status().liveThreadCount() == 0,
                        () -> "close status=" + dispatcher.status());
            }
        }
    }

    @Test
    void codexRound5FixesCloseOrphanRacePreWorkProbeAndErrorCleanupAndConcurrentCancelStressAcrossH2AndInMemory()
            throws Exception {
        var repositories = List.<RuleAgentTaskStateRepository>of(
                repository, new InMemoryRuleAgentTaskStateRepository());
        for (var repo : repositories) {
            var secondRepo = (repo instanceof JdbcRuleAgentTaskStateRepository)
                    ? new JdbcRuleAgentTaskStateRepository(dataSource, txManager)
                    : repo;
            var leaseConfig = new ReliabilityConfig(Duration.ofSeconds(30), 2, 16, Duration.ofSeconds(5));
            AgentRunObservationDispatcher dispatcher = AgentRunObservationDispatcher.createOwned();
            ExecutorService racePool = Executors.newFixedThreadPool(2);
            try {
                var obsEvents = new CopyOnWriteArrayList<AgentRunEvent>();
                var factoryCalls = new AtomicInteger();
                var workRuns = new AtomicInteger();

                // 1. P1 回归：孤儿初次派发拒绝清槽后，再次补捞在 claimOrphanQueuedTasks 刚落库即遇 close()，必须回退 QUEUED 且零调用工厂。
                Instant tClose = clockNow.get().plusSeconds(10);
                clockNow.set(tClose);
                var orphanClose = repo.createTask(
                        owner, "课程类别是什么？", "r5-close-race-" + repo.getClass().getSimpleName(),
                        "0".repeat(64), Map.of(), tClose.plusSeconds(300), 2, RuleAgentTaskStore.DEFAULT_LIMITS,
                        "trace-r5-close", tClose).createdTask();

                var rejectOnce = new AtomicBoolean(true);
                var hookAfterClaim = new AtomicReference<Runnable>();
                var failProbe = new AtomicBoolean(false);
                var deferredQueue = new CopyOnWriteArrayList<Runnable>();
                var hookRepo = new DelegatingTaskRepository(repo) {
                    @Override
                    public List<ClaimedExecution> claimOrphanQueuedTasks(
                            Instant now, Duration minQueueAge, Duration leaseDuration, int batchLimit) {
                        List<ClaimedExecution> claimed = super.claimOrphanQueuedTasks(
                                now, minQueueAge, leaseDuration, batchLimit);
                        Runnable hook = hookAfterClaim.getAndSet(null);
                        if (hook != null) {
                            hook.run();
                        }
                        return claimed;
                    }

                    @Override
                    public Optional<TaskRecord> findTaskForExecution(UUID taskId) {
                        if (failProbe.compareAndSet(true, false)) {
                            throw new IllegalStateException("synthetic probe read failure");
                        }
                        return super.findTaskForExecution(taskId);
                    }
                };

                RuleAgentTaskStore.PermitAwareExecutor closeTestExec =
                        new RuleAgentTaskStore.PermitAwareExecutor() {
                            @Override
                            public List<? extends RuleAgentTaskStore.ExecutionPermit> tryReserveExecutionPermits(
                                    int maxCount) {
                                return List.of(() -> { });
                            }

                            @Override
                            public void executeReserved(RuleAgentTaskStore.ExecutionPermit permit, Runnable command) {
                                if (rejectOnce.compareAndSet(true, false)) {
                                    throw new RejectedExecutionException("reject wave 1");
                                }
                                command.run();
                            }

                            @Override
                            public void execute(Runnable command) {
                                deferredQueue.add(command);
                            }
                        };

                try (var closeStore = new RuleAgentTaskStore(
                        closeTestExec,
                        (actor, task) -> {
                            factoryCalls.incrementAndGet();
                            workRuns.incrementAndGet();
                            return deterministicWork(actor, task, new AtomicInteger());
                        },
                        clock, RuleAgentTaskStore.DEFAULT_LIMITS, obsEvents::add, dispatcher, hookRepo, leaseConfig);
                     var closeReaper = new RuleAgentLeaseReaper(closeStore, false, 0)) {
                    clockNow.set(tClose.plusSeconds(10));
                    // 第 1 轮：补捞抢占 v0->v1，派发拒绝清槽并回退为 QUEUED/v2（更新 updated_at）。
                    assertThat(closeReaper.reapOnce().recovered()).isZero();
                    // 第 2 轮：推进越过宽限期，claimOrphanQueuedTasks 刚抢占 v2->v3，在进入激活/派发前关闭 store。
                    clockNow.set(tClose.plusSeconds(20));
                    hookAfterClaim.set(closeStore::close);
                    assertThat(closeReaper.reapOnce().recovered()).isZero();
                }
                assertThat(factoryCalls).hasValue(0);
                assertThat(workRuns).hasValue(0);
                var rolledAfterClose = repo.findTaskForExecution(orphanClose.taskId()).orElseThrow();
                assertThat(rolledAfterClose.status()).isEqualTo(DbTaskStatus.QUEUED);
                assertThat(rolledAfterClose.dbVersion()).isEqualTo(4L);
                assertThat(rolledAfterClose.retryCount()).isZero();
                assertThat(repo.listAuditEvents(orphanClose.taskId())).extracting(AuditEvent::eventType)
                        .contains("TASK_DISPATCH_RELEASED");
                clockNow.set(tClose.plusMillis(RuleAgentContract.DEFAULT_BUDGET.taskTtlMillis() + 5_000L));
                assertThat(secondRepo.reapExpiredLeases(clockNow.get(), 16)).hasSize(1);

                // 2a. P1 回归：factory.open() 抛异常后 checkPreWorkState 复查再抛异常，仍必须清槽并排空观察器。
                Instant tProbe = clockNow.get().plusSeconds(10);
                clockNow.set(tProbe);
                var zeroRetryConfig = new ReliabilityConfig(Duration.ofSeconds(30), 0, 16, Duration.ofSeconds(5));
                var probeQueue = new ArrayList<Runnable>();
                var probeStoreRef = new AtomicReference<RuleAgentTaskStore>();
                RuleAgentTaskStore.Factory probeFailFactory = (actor, task) -> {
                    clockNow.set(tProbe.plusSeconds(31));
                    assertThat(probeStoreRef.get().reapExpiredLeases().failed()).isEqualTo(1);
                    failProbe.set(true);
                    RuleAgentRunDeadline.checkActive();
                    throw new AssertionError("unreachable");
                };
                try (var probeStore = new RuleAgentTaskStore(
                        probeQueue::add, probeFailFactory, clock, RuleAgentTaskStore.DEFAULT_LIMITS,
                        obsEvents::add, dispatcher, hookRepo, zeroRetryConfig)) {
                    probeStoreRef.set(probeStore);
                    var accepted = probeStore.create(owner, new CreateTask("课程类别是什么？", UUID.randomUUID()),
                            "r5-probe-throw-" + repo.getClass().getSimpleName(), "trace-r5-probe-throw");
                    Runnable queuedProbeTask = probeQueue.removeFirst();
                    queuedProbeTask.run();
                    // 显式消费 Future，确认 probe 复核抛异常路径没有向调用线程泄漏未处理异常。
                    ((Future<?>) queuedProbeTask).get();
                    assertThat(failProbe.get()).isFalse();
                    awaitCondition(() -> dispatcher.status().registeredCount() == 0
                            && dispatcher.status().inFlightCount() == 0
                            && dispatcher.status().ticketCount() == 0,
                            () -> "r5-probe-throw status=" + dispatcher.status());
                    assertThat(probeStore.activeJobs()).isZero();
                    assertThat(repo.listAuditEvents(accepted.taskId())).extracting(AuditEvent::eventType)
                            .contains("LEASE_REAPED_FAILED")
                            .doesNotContain("TASK_STALE_WRITE_DISCARDED");
                }
                assertThat(dispatcher.status().registeredCount()).isZero();

                // 2b. P1 回归：factory.open() 因巡检终态中断触发后抛出 Error，仍必须清槽、归还 activeJobs 并排空观察器。
                Instant tErr = clockNow.get().plusSeconds(10);
                clockNow.set(tErr);
                var errQueue = new ArrayList<Runnable>();
                var errStoreRef = new AtomicReference<RuleAgentTaskStore>();
                RuleAgentTaskStore.Factory errFactory = (actor, task) -> {
                    clockNow.set(tErr.plusSeconds(31));
                    assertThat(errStoreRef.get().reapExpiredLeases().failed()).isEqualTo(1);
                    throw new AssertionError("fatal factory error");
                };
                try (var errStore = new RuleAgentTaskStore(
                        errQueue::add, errFactory, clock, RuleAgentTaskStore.DEFAULT_LIMITS,
                        obsEvents::add, dispatcher, repo, zeroRetryConfig)) {
                    errStoreRef.set(errStore);
                    var accepted = errStore.create(owner, new CreateTask("课程类别是什么？", UUID.randomUUID()),
                            "r5-factory-error-" + repo.getClass().getSimpleName(), "trace-r5-factory-error");
                    Runnable queuedErrTask = errQueue.removeFirst();
                    queuedErrTask.run();
                    assertThatThrownBy(() -> ((Future<?>) queuedErrTask).get())
                            .isInstanceOf(java.util.concurrent.ExecutionException.class)
                            .hasCauseInstanceOf(AssertionError.class);
                    awaitCondition(() -> dispatcher.status().registeredCount() == 0
                            && dispatcher.status().inFlightCount() == 0
                            && dispatcher.status().ticketCount() == 0,
                            () -> "r5-factory-error status=" + dispatcher.status());
                    assertThat(errStore.activeJobs()).isZero();
                    assertThat(repo.findTaskForExecution(accepted.taskId()).orElseThrow().status())
                            .isEqualTo(DbTaskStatus.FAILED);
                }
                assertThat(dispatcher.status().registeredCount()).isZero();

                // 3. P2 回归：40 轮（> 32 观察器名额）双线程 CyclicBarrier 并发交错 cancel() 与孤儿派发拒绝，验证无名额泄漏。
                var barrierRef = new AtomicReference<CyclicBarrier>();
                RuleAgentTaskStore.PermitAwareExecutor concurrentRejectExecutor =
                        new RuleAgentTaskStore.PermitAwareExecutor() {
                            @Override
                            public List<? extends RuleAgentTaskStore.ExecutionPermit> tryReserveExecutionPermits(
                                    int maxCount) {
                                return List.of(() -> { });
                            }

                            @Override
                            public void executeReserved(RuleAgentTaskStore.ExecutionPermit permit, Runnable command) {
                                CyclicBarrier barrier = barrierRef.get();
                                if (barrier != null) {
                                    try {
                                        barrier.await(5, TimeUnit.SECONDS);
                                    } catch (Exception e) {
                                        throw new AssertionError(e);
                                    }
                                }
                                throw new RejectedExecutionException("concurrent stress reject");
                            }

                            @Override
                            public void execute(Runnable command) {
                                deferredQueue.add(command);
                            }
                        };

                try (var raceStore = new RuleAgentTaskStore(
                        concurrentRejectExecutor,
                        (actor, task) -> {
                            workRuns.incrementAndGet();
                            return deterministicWork(actor, task, new AtomicInteger());
                        },
                        clock, RuleAgentTaskStore.DEFAULT_LIMITS, obsEvents::add, dispatcher, repo, leaseConfig);
                     var raceReaper = new RuleAgentLeaseReaper(raceStore, false, 0)) {
                    for (int iter = 0; iter < 40; iter++) {
                        Instant tIter = clockNow.get().plusSeconds(310);
                        clockNow.set(tIter);
                        var orphan = repo.createTask(
                                owner, "课程类别是什么？",
                                "r5-stress-" + iter + "-" + repo.getClass().getSimpleName(),
                                "0".repeat(64), Map.of(), tIter.plusSeconds(300), 2,
                                RuleAgentTaskStore.DEFAULT_LIMITS, "trace-r5-stress-" + iter, tIter).createdTask();
                        clockNow.set(tIter.plusSeconds(10));
                        var gate = new CyclicBarrier(2);
                        barrierRef.set(gate);
                        String cancelKey = "r5-stress-cancel-" + iter + "-" + repo.getClass().getSimpleName();
                        final int iterNum = iter;
                        Future<?> reapFuture = racePool.submit(() -> raceReaper.reapOnce());
                        Future<?> cancelFuture = racePool.submit(() -> {
                            try {
                                gate.await(5, TimeUnit.SECONDS);
                            } catch (Exception e) {
                                throw new AssertionError(e);
                            }
                            return raceStore.cancel(
                                    owner, orphan.taskId(),
                                    new Cancel(orphan.runId(), orphan.snapshotVersion(), UUID.randomUUID()),
                                    cancelKey, "trace-r5-stress-cancel-" + iterNum);
                        });
                        reapFuture.get(5, TimeUnit.SECONDS);
                        cancelFuture.get(5, TimeUnit.SECONDS);
                        barrierRef.set(null);
                        // 清理本轮残留队列，防止下轮重收；保留已登记的观察器事件直到 40 轮全检结束。
                        secondRepo.reapExpiredLeases(clockNow.get(), 16);
                    }
                    awaitCondition(() -> dispatcher.status().registeredCount() == 0
                            && dispatcher.status().inFlightCount() == 0
                            && dispatcher.status().ticketCount() == 0,
                            () -> "r5-stress status=" + dispatcher.status());
                    assertThat(workRuns).hasValue(0);
                }
                assertThat(dispatcher.status().registeredCount()).isZero();
            } finally {
                racePool.shutdownNow();
                dispatcher.close(Duration.ofSeconds(1));
                awaitCondition(() -> dispatcher.status().liveThreadCount() == 0,
                        () -> "close status=" + dispatcher.status());
            }
        }
    }

    /**
     * Round 6 Finding #2 回归：scheduleRetry 派发抛出非 RejectedExecutionException（如 IllegalStateException）时，
     * 必须就地清理尚未启动的重试上下文并排空观察器名额，close() 也不得残留已登记名额。
     */
    @Test
    void codexRound6RetryDispatchNonRejectedFailureCleansUnstartedContextAndObserverSlot() throws Exception {
        var repositories = List.<RuleAgentTaskStateRepository>of(
                repository, new InMemoryRuleAgentTaskStateRepository());
        for (var repo : repositories) {
            var retryConfig = new ReliabilityConfig(Duration.ofSeconds(5), 1, 16, Duration.ofSeconds(5));
            AgentRunObservationDispatcher dispatcher = AgentRunObservationDispatcher.createOwned();
            var obsEvents = new CopyOnWriteArrayList<AgentRunEvent>();
            var retryDispatchAttempts = new AtomicInteger();
            Executor retryFailingExecutor = command -> {
                retryDispatchAttempts.incrementAndGet();
                throw new IllegalStateException("simulated retry dispatch failure");
            };
            Instant tSeed = clockNow.get().plusSeconds(10);
            clockNow.set(tSeed);
            // 用真实仓库行构造“租约已过期的 RUNNING 任务”，确保巡检进入 RETRY 分支而不是 FAILED 分支。
            var seeded = repo.createTask(
                    owner, "课程类别是什么？", "r6-retry-dispatch-" + repo.getClass().getSimpleName(),
                    "0".repeat(64), Map.of(), tSeed.plusSeconds(300), 1,
                    RuleAgentTaskStore.DEFAULT_LIMITS, "trace-r6-retry-dispatch", tSeed).createdTask();
            assertThat(repo.claimForExecution(
                    seeded.taskId(), seeded.runId(), seeded.dbVersion(),
                    retryConfig.leaseDuration(), tSeed, "trace-r6-retry-dispatch")).isPresent();
            clockNow.set(tSeed.plusSeconds(retryConfig.leaseDuration().toSeconds() + 1));
            try (var store = new RuleAgentTaskStore(
                    retryFailingExecutor,
                    (actor, task) -> deterministicWork(actor, task, new AtomicInteger()),
                    clock, RuleAgentTaskStore.DEFAULT_LIMITS, obsEvents::add, dispatcher, repo, retryConfig)) {
                assertThatThrownBy(() -> store.reapExpiredLeases())
                        .isInstanceOf(IllegalStateException.class)
                        .hasMessageContaining("simulated retry dispatch failure");
                assertThat(retryDispatchAttempts).hasValue(1);
                assertThat(store.activeJobs()).isZero();
                // 非拒绝类派发异常同样必须释放重试上下文，不能留下已登记但永不终止的观察器名额。
                awaitCondition(() -> dispatcher.status().registeredCount() == 0
                        && dispatcher.status().inFlightCount() == 0
                        && dispatcher.status().ticketCount() == 0,
                        () -> "r6-retry-dispatch status=" + dispatcher.status());
            }
            // close() 之后再次确认没有残留观察器名额。
            assertThat(dispatcher.status().registeredCount()).isZero();
            assertThat(dispatcher.status().inFlightCount()).isZero();
            assertThat(dispatcher.status().ticketCount()).isZero();
            dispatcher.close(Duration.ofSeconds(1));
            awaitCondition(() -> dispatcher.status().liveThreadCount() == 0,
                    () -> "close status=" + dispatcher.status());
        }
    }

    /**
     * 批次重派回归：仓储整批提交过期回收后，Pass 1 必须先向整批旧上下文登记停止；
     * 即便 Pass 2 的首个重派抛出非拒绝异常，也必须继续重派同批后续任务并排空旧观察器名额。
     */
    @Test
    void codexFinalBatchRetryExceptionStillStopsAndDispatchesRemainingTasks() throws Exception {
        var repositories = List.<RuleAgentTaskStateRepository>of(
                repository, new InMemoryRuleAgentTaskStateRepository());
        for (var repo : repositories) {
            var config = new ReliabilityConfig(Duration.ofSeconds(5), 2, 16, Duration.ofSeconds(5));
            AgentRunObservationDispatcher dispatcher = AgentRunObservationDispatcher.createOwned();
            var obsEvents = new CopyOnWriteArrayList<AgentRunEvent>();
            var pool = new BoundedVirtualTaskExecutor(4, 16);
            var failNextRetry = new AtomicBoolean();
            var simulatedRetryFailures = new AtomicInteger();
            // 普通 Executor 只负责正常派发；开关打开后仅首个重派同步失败，验证批次不中断。
            Executor executor = command -> {
                if (failNextRetry.getAndSet(false)) {
                    simulatedRetryFailures.incrementAndGet();
                    throw new IllegalStateException("simulated batch retry failure");
                }
                pool.execute(command);
            };
            var entered = new CountDownLatch(2);
            var releaseWorkers = new CountDownLatch(1);
            Map<UUID, AgentRunContext> oldContexts = new ConcurrentHashMap<>();
            Map<UUID, AtomicInteger> invocationCounts = new ConcurrentHashMap<>();
            RuleAgentTaskStore.Factory factory = (actor, task) -> {
                var delegate = deterministicWork(actor, task, new AtomicInteger());
                var invocations = invocationCounts.computeIfAbsent(task, id -> new AtomicInteger());
                return new RuleAgentTaskStore.Work() {
                    @Override
                    public RuleAgentRunner.Outcome run(AgentRunContext context, RuleAgentRunner.Input input) {
                        if (invocations.incrementAndGet() == 1) {
                            oldContexts.put(task, context);
                            entered.countDown();
                            // 忽略停止中断并保持阻塞，确保回收返回后仍能观察到两个旧上下文的 STOP_REQUESTED。
                            boolean released = false;
                            while (!released) {
                                try {
                                    releaseWorkers.await();
                                    released = true;
                                } catch (InterruptedException ignored) {
                                    // 由测试显式放行，避免旧线程提前完成导致断言竞态。
                                }
                            }
                        }
                        if (context.isStopRequested()) {
                            throw new IllegalStateException("simulated stopped worker");
                        }
                        // 固定 kind 条件让合成 Work 直接完成 RESOLVED，不依赖自然语言条件抽取。
                        var resolvedInput = new RuleAgentRunner.Input(
                                input.owner(), input.taskId(), input.version(), input.question(),
                                input.questions(), Map.of("kind", "A"));
                        return delegate.run(context, resolvedInput);
                    }

                    @Override
                    public boolean revalidate(ResultEnvelope previous) {
                        return delegate.revalidate(previous);
                    }
                };
            };

            try (var store = new RuleAgentTaskStore(
                    executor, factory, clock, RuleAgentTaskStore.DEFAULT_LIMITS,
                    obsEvents::add, dispatcher, repo, config)) {
                Instant t0 = clockNow.get();
                var first = store.create(owner, new CreateTask("课程类别是什么？", UUID.randomUUID()),
                        "idem-batch-retry-first-" + repo.getClass().getSimpleName(),
                        "trace-batch-retry-first");
                // 先等首个任务完成抢占，再拨快 1 秒创建第二个，使回收顺序（lease_expires_at）
                // 稳定为“先创建先重派”，从而确定“第 1 个重派失败、第 2 个必须成功”。
                awaitCondition(() -> store.activeJobs() == 1,
                        () -> "首任务未进入执行: activeJobs=" + store.activeJobs());
                clockNow.set(t0.plusSeconds(1));
                var second = store.create(owner, new CreateTask("课程类别是什么？", UUID.randomUUID()),
                        "idem-batch-retry-second-" + repo.getClass().getSimpleName(),
                        "trace-batch-retry-second");
                assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();

                clockNow.set(t0.plusSeconds(config.leaseDuration().toSeconds() + 2));
                failNextRetry.set(true);
                try {
                    assertThatThrownBy(store::reapExpiredLeases)
                            .isInstanceOf(IllegalStateException.class)
                            .hasMessageContaining("simulated batch retry failure");
                    assertThat(simulatedRetryFailures).hasValue(1);
                    // Pass 1 必须在首个重派异常前通知整批旧上下文，而不是逐个“重派一个停一个”。
                    assertThat(oldContexts.get(first.taskId()).isStopRequested()).isTrue();
                    assertThat(oldContexts.get(second.taskId()).isStopRequested()).isTrue();

                    TaskSnapshot resolved = awaitStatus(store, owner, second.taskId(), TaskStatus.RESOLVED);
                    assertThat(resolved.taskStatus()).isEqualTo(TaskStatus.RESOLVED);
                    assertThat(invocationCounts.get(second.taskId())).hasValue(2);
                    assertThat(repo.findTask(owner, second.taskId(), clockNow.get()).status())
                            .isEqualTo(DbTaskStatus.RESOLVED);
                    // 首个重派失败的任务保留 QUEUED，由后续宽限期补捞，不得被误标终态。
                    assertThat(invocationCounts.get(first.taskId())).hasValue(1);
                    assertThat(repo.findTask(owner, first.taskId(), clockNow.get()).status())
                            .isEqualTo(DbTaskStatus.QUEUED);
                } finally {
                    releaseWorkers.countDown();
                }
                awaitCondition(() -> store.activeJobs() == 0
                                && dispatcher.status().registeredCount() == 0
                                && dispatcher.status().inFlightCount() == 0
                                && dispatcher.status().ticketCount() == 0,
                        () -> "batch-retry 未排空: status=" + dispatcher.status()
                                + ", activeJobs=" + store.activeJobs());
                assertThat(store.activeJobs()).isZero();
                assertThat(dispatcher.status().registeredCount()).isZero();
            } finally {
                releaseWorkers.countDown();
                pool.shutdownNow();
                pool.awaitTermination(3, TimeUnit.SECONDS);
                dispatcher.close(Duration.ofSeconds(1));
                awaitCondition(() -> dispatcher.status().liveThreadCount() == 0,
                        () -> "batch-retry close status=" + dispatcher.status());
            }
        }
    }

    /**
     * 周期性巡检韧性回归：孤儿派发抛出的 AssertionError 被 safeSweep 拦截后，调度器不得自我取消；
     * 下一拍必须继续回收回退为 QUEUED 的任务并收敛成功，且不泄漏线程或观察器名额。
     */
    @Test
    void codexFinalOrphanDispatchErrorDoesNotDisablePeriodicReaper() throws Exception {
        Instant tSeed = clockNow.get();
        var seeded = repository.createTask(
                owner, "课程类别是什么？", "idem-reaper-assertion-orphan", "0".repeat(64),
                Map.of("kind", "A"), tSeed.plusSeconds(600), 2,
                RuleAgentTaskStore.DEFAULT_LIMITS, "trace-reaper-assertion-orphan", tSeed).createdTask();
        var config = new ReliabilityConfig(Duration.ofSeconds(5), 2, 16, Duration.ofSeconds(5));
        clockNow.set(tSeed.plusSeconds(10));

        AgentRunObservationDispatcher dispatcher = AgentRunObservationDispatcher.createOwned();
        var obsEvents = new CopyOnWriteArrayList<AgentRunEvent>();
        var bounded = new BoundedVirtualTaskExecutor(4, 16);
        var executor = new FailFirstOrphanDispatchExecutor(bounded);
        // 夹具不得高估后台补捞余量，否则测试会掩盖真实反压语义。
        assertThat(executor.availableExecutionHeadroom())
                .isEqualTo(bounded.availableExecutionHeadroom());

        try (var store = new RuleAgentTaskStore(
                executor,
                (actor, task) -> deterministicWork(actor, task, new AtomicInteger()),
                clock, RuleAgentTaskStore.DEFAULT_LIMITS, obsEvents::add, dispatcher,
                repository, config);
             var reaper = new RuleAgentLeaseReaper(store, true, 30)) {
            awaitCondition(() -> {
                var current = repository.findTask(owner, seeded.taskId(), clockNow.get());
                if (executor.failedDispatchAttempts() >= 1
                        && current.status() == DbTaskStatus.QUEUED
                        && current.dbVersion() > seeded.dbVersion()
                        && clockNow.get().isBefore(tSeed.plusSeconds(20))) {
                    // 回退 QUEUED 并推进版本号且提交 updated_at 后再快进时钟，避免在写入前抢跑导致仍落入宽限期。
                    clockNow.set(tSeed.plusSeconds(20));
                    current = repository.findTask(owner, seeded.taskId(), clockNow.get());
                }
                return executor.dispatchAttempts() >= 1
                        && current.status() == DbTaskStatus.RESOLVED;
            }, () -> "periodic reaper status=" + dispatcher.status()
                    + ", dispatchAttempts=" + executor.dispatchAttempts()
                    + ", task=" + repository.findTask(owner, seeded.taskId(), clockNow.get()));
            assertThat(executor.failedDispatchAttempts()).isEqualTo(1);
            assertThat(executor.dispatchAttempts()).isGreaterThanOrEqualTo(2);
            awaitCondition(() -> store.activeJobs() == 0
                            && dispatcher.status().registeredCount() == 0
                            && dispatcher.status().inFlightCount() == 0
                            && dispatcher.status().ticketCount() == 0,
                    () -> "periodic reaper settled status=" + dispatcher.status()
                            + ", activeJobs=" + store.activeJobs());
        } finally {
            bounded.shutdownNow();
            bounded.awaitTermination(3, TimeUnit.SECONDS);
            dispatcher.close(Duration.ofSeconds(1));
            awaitCondition(() -> dispatcher.status().liveThreadCount() == 0,
                    () -> "periodic reaper close status=" + dispatcher.status());
        }
    }

    /**
     * P0-B-2：并发不同键突发必须同时受全局 maxTasks 与主体 maxTasksPerActor 约束。
     *
     * <p>H2 通过 V29 全局锁行串行化容量检查，InMemory 通过 monitor 串行化；两种实现都必须零超发，
     * 否则会直接突破任务配额并压垮下游并发资源。</p>
     */
    @Test
    void concurrentDistinctKeyBurstsEnforceGlobalAndActorCapacityOnH2AndInMemory() throws Exception {
        // 场景 G：12 个不同键分布在 4 个主体，全局 maxTasks=3 必须恰好拦截 9 个。
        // Limits 构造器强制 maxTasksPerActor <= maxTasks，因此不能使用题目原本的 3/5 组合；
        // 这里取 3/3 让全局上限成为唯一绑定约束，仍能验证全局零超发。
        for (var repo : List.<RuleAgentTaskStateRepository>of(
                repository, new InMemoryRuleAgentTaskStateRepository())) {
            Instant t0 = clockNow.get().plusSeconds(10);
            clockNow.set(t0);
            var limits = new RuleAgentTaskStore.Limits(3, 3, 64);
            var actors = List.of(
                    new Owner(UUID.randomUUID(), UUID.randomUUID()),
                    new Owner(UUID.randomUUID(), UUID.randomUUID()),
                    new Owner(UUID.randomUUID(), UUID.randomUUID()),
                    new Owner(UUID.randomUUID(), UUID.randomUUID()));
            var results = burst(12, index -> repo.createTask(
                    actors.get(index % actors.size()),
                    "课程类别是什么？",
                    "p0b2-global-" + repo.getClass().getSimpleName() + "-" + index,
                    "0".repeat(64),
                    Map.of(),
                    t0.plusSeconds(600),
                    2,
                    limits,
                    "trace-p0b2-global-" + index,
                    t0));

            assertNoUnexpectedOutcome(results);
            var accepted = acceptedOf(results);
            var failures = capacityFailuresOf(results);
            assertThat(accepted).as("全局容量必须只放行 3 个").hasSize(3);
            assertThat(accepted).allSatisfy(outcome -> assertThat(outcome.accepted().duplicate()).isFalse());
            assertThat(accepted).extracting(outcome -> outcome.accepted().taskId()).doesNotHaveDuplicates();
            assertThat(failures).as("其余 9 个必须精确返回 CAPACITY").hasSize(9);
            if (repo == repository) {
                assertThat(activeTaskCount(t0)).as("H2 活动任务数必须等于配额 3").isEqualTo(3);
                cleanOfflineReliabilityTables();
            }
        }

        // 场景 A：同一主体 10 个不同键，perActor=2 必须恰好放行 2 个。
        for (var repo : List.<RuleAgentTaskStateRepository>of(
                repository, new InMemoryRuleAgentTaskStateRepository())) {
            Instant t0 = clockNow.get().plusSeconds(10);
            clockNow.set(t0);
            var limits = new RuleAgentTaskStore.Limits(20, 2, 64);
            var results = burst(10, index -> repo.createTask(
                    owner,
                    "课程类别是什么？",
                    "p0b2-actor-" + repo.getClass().getSimpleName() + "-" + index,
                    "0".repeat(64),
                    Map.of(),
                    t0.plusSeconds(600),
                    2,
                    limits,
                    "trace-p0b2-actor-" + index,
                    t0));

            assertNoUnexpectedOutcome(results);
            var accepted = acceptedOf(results);
            assertThat(accepted).as("单主体容量必须只放行 2 个").hasSize(2);
            assertThat(accepted).allSatisfy(outcome -> assertThat(outcome.accepted().duplicate()).isFalse());
            assertThat(capacityFailuresOf(results)).as("其余 8 个必须精确返回 CAPACITY").hasSize(8);
            if (repo == repository) {
                assertThat(activeTaskCountForActor(owner, t0)).isEqualTo(2);
                cleanOfflineReliabilityTables();
            }
        }
    }

    /**
     * P0-B-2：紧容量（maxTasks=1, maxTasksPerActor=1）下并发同 requestKey 突发必须先判幂等再判容量，
     * 保证重试风暴得到同一任务而不是 CAPACITY 或重复建任务。
     */
    @Test
    void concurrentDuplicateRequestKeyAtTightCapacityDedupsWithoutCapacityRejectionOnH2AndInMemory()
            throws Exception {
        for (var repo : List.<RuleAgentTaskStateRepository>of(
                repository, new InMemoryRuleAgentTaskStateRepository())) {
            Instant t0 = clockNow.get().plusSeconds(10);
            clockNow.set(t0);
            var limits = new RuleAgentTaskStore.Limits(1, 1, 64);
            String requestKey = "p0b2-dup-" + repo.getClass().getSimpleName();
            String sha = "a".repeat(64);

            var results = burst(10, index -> repo.createTask(
                    owner,
                    "课程类别是什么？",
                    requestKey,
                    sha,
                    Map.of(),
                    t0.plusSeconds(600),
                    2,
                    limits,
                    "trace-p0b2-dup-" + index,
                    t0));

            assertNoUnexpectedOutcome(results);
            var accepted = acceptedOf(results);
            assertThat(accepted).hasSize(10);
            assertThat(accepted.stream().filter(outcome -> !outcome.accepted().duplicate()).count())
                    .as("同键并发只允许 1 个真正创建者").isEqualTo(1L);
            assertThat(accepted.stream().filter(outcome -> outcome.accepted().duplicate()).count())
                    .isEqualTo(9L);
            assertThat(accepted).extracting(outcome -> outcome.accepted().taskId())
                    .as("9 个重放必须共享同一个 taskId").containsOnly(accepted.getFirst().accepted().taskId());
            assertThat(capacityFailuresOf(results)).as("满容量下同键重试不得被误判 CAPACITY").isEmpty();
            if (repo == repository) {
                assertThat(activeTaskCount(t0)).isEqualTo(1);
            }

            // 同键不同请求指纹必须报 CONFLICT，而不是容量失败或静默复用旧任务。
            assertThatThrownBy(() -> repo.createTask(
                    owner,
                    "课程类别是什么？",
                    requestKey,
                    "b".repeat(64),
                    Map.of(),
                    t0.plusSeconds(600),
                    2,
                    limits,
                    "trace-p0b2-dup-conflict",
                    t0))
                    .isInstanceOfSatisfying(RuleAgentTaskStore.Failure.class,
                            failure -> assertThat(failure.code).isEqualTo(RuleAgentTaskStore.Code.CONFLICT));
        }
    }

    /**
     * P0-B-2：创建、取消、澄清共享同一 {@code maxRequestKeys} 配额（Codex P1 #1）。
     *
     * <p>只留 1 个空闲请求键时，跨动作并发必须严格一胜一败。若任一动作在“判容量”和“插入幂等键”
     * 之间被另一动作穿透，就会突破全局请求键上限，重试风暴会直接压垮幂等表。H2 与 InMemory
     * 都必须在同一语义下成立，否则不同部署环境的容量上限会不一致。</p>
     */
    @Test
    void concurrentCreateCancelAndClarifyEnforceSharedMaxRequestKeysOnH2AndInMemory() throws Exception {
        for (var repo : List.<RuleAgentTaskStateRepository>of(
                repository, new InMemoryRuleAgentTaskStateRepository())) {
            String repoTag = repo.getClass().getSimpleName();

            // 场景 C：已有 1 个 QUEUED 任务（占用 1 个创建键），只留 1 个键位给“新建 vs 取消”。
            Instant t1 = clockNow.get().plusSeconds(10);
            clockNow.set(t1);
            var limits = new RuleAgentTaskStore.Limits(10, 10, 2);
            var seed = repo.createTask(
                    owner, "课程类别是什么？", "p0b2-xkey-seed-" + repoTag, "0".repeat(64),
                    Map.of("kind", "A"), t1.plusSeconds(600), 2, limits,
                    "trace-p0b2-xkey-seed", t1).createdTask();
            String createKey = "p0b2-xkey-create-cancel-" + repoTag;
            String cancelKey = "p0b2-xkey-cancel-" + repoTag;
            var cancelRace = burst(2, index -> {
                if (index == 0) {
                    return repo.createTask(
                            owner, "课程类别是什么？", createKey, "1".repeat(64), Map.of(),
                            t1.plusSeconds(600), 2, limits, "trace-p0b2-xkey-create", t1);
                }
                return repo.recordCancelRequest(
                        owner, seed.taskId(), seed.runId(), seed.snapshotVersion(),
                        cancelKey, "2".repeat(64), limits, "trace-p0b2-xkey-cancel", t1);
            });
            assertCrossActionExactlyOneWinner(cancelRace);
            int cancelNewKeys = (idempotencyPresence(repo, t1, RequestAction.CREATE, createKey) ? 1 : 0)
                    + (idempotencyPresence(repo, t1, RequestAction.CANCEL, cancelKey) ? 1 : 0);
            assertThat(cancelNewKeys)
                    .as("新建与取消竞态只能有 1 个新请求键真正落库").isEqualTo(1);
            if (repo == repository) {
                assertThat(idempotencyRowCount())
                        .as("H2 幂等表不得突破 maxRequestKeys=2").isEqualTo(2);
                cleanOfflineReliabilityTables();
            }

            // 场景 M：已有 1 个 WAITING_USER 任务（占用 1 个创建键），只留 1 个键位给“新建 vs 澄清”。
            // InMemory 没有清库语句，场景 C 已占满 2 个键，必须换一个新实例才能复现同一紧容量前提。
            var clarifyRepo = repo == repository
                    ? repository
                    : new InMemoryRuleAgentTaskStateRepository();
            String clarifyTag = clarifyRepo.getClass().getSimpleName() + "-m";
            Instant t2 = clockNow.get().plusSeconds(10);
            clockNow.set(t2);
            var waiting = createWaitingTask(clarifyRepo, t2, limits, "xkey-wait-" + clarifyTag);
            String clarifyCreateKey = "p0b2-xkey-create-clarify-" + clarifyTag;
            String clarifyKey = "p0b2-xkey-clarify-" + clarifyTag;
            var clarifyRace = burst(2, index -> {
                if (index == 0) {
                    return clarifyRepo.createTask(
                            owner, "课程类别是什么？", clarifyCreateKey, "3".repeat(64), Map.of(),
                            t2.plusSeconds(600), 2, limits, "trace-p0b2-xkey-create2", t2);
                }
                return clarifyRepo.submitClarification(
                        owner, waiting.taskId(), waiting.continuationToken(),
                        waiting.dbVersion(), waiting.snapshotVersion(), clarifyKey, "4".repeat(64),
                        Map.of("kind", "A"), waiting.snapshot().result(), limits,
                        "trace-p0b2-xkey-clarify", t2);
            });
            assertCrossActionExactlyOneWinner(clarifyRace);
            int clarifyNewKeys = (idempotencyPresence(clarifyRepo, t2, RequestAction.CREATE, clarifyCreateKey) ? 1 : 0)
                    + (idempotencyPresence(clarifyRepo, t2, RequestAction.MESSAGE, clarifyKey) ? 1 : 0);
            assertThat(clarifyNewKeys)
                    .as("新建与澄清竞态只能有 1 个新请求键真正落库").isEqualTo(1);
            if (clarifyRepo == repository) {
                assertThat(idempotencyRowCount())
                        .as("H2 幂等表不得突破 maxRequestKeys=2").isEqualTo(2);
                cleanOfflineReliabilityTables();
            }
        }
    }

    /**
     * P0-B-2：V29 的 GLOBAL 种子行是全局容量锁的锚点，缺失时必须显式失败，
     * 绝不能静默退化成无锁 count(*) 检查而重新引入超发。
     */
    @Test
    void missingGlobalCapacityLockSeedFailsLoudlyOnH2() {
        Instant t0 = clock.instant();
        jdbc.update("DELETE FROM rule_agent_capacity_lock WHERE scope_key = 'GLOBAL'");

        assertThatThrownBy(() -> repository.createTask(
                owner,
                "课程类别是什么？",
                "p0b2-missing-global",
                "0".repeat(64),
                Map.of(),
                t0.plusSeconds(600),
                2,
                RuleAgentTaskStore.DEFAULT_LIMITS,
                "trace-p0b2-missing-global",
                t0))
                .as("缺失 GLOBAL 锁行必须抛 IllegalStateException 而非绕过容量锁")
                .isInstanceOf(IllegalStateException.class);
    }

    @FunctionalInterface
    private interface BurstCall {
        Object run(int index) throws Exception;
    }

    /** 用 CountDownLatch 起始栅栏让所有调用尽量同一时刻进入仓储，暴露真实竞态。 */
    private static List<Object> burst(int threads, BurstCall call) throws Exception {
        var start = new CountDownLatch(1);
        var results = new CopyOnWriteArrayList<Object>();
        try (ExecutorService pool = Executors.newFixedThreadPool(threads)) {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                final int index = i;
                futures.add(pool.submit(() -> {
                    try {
                        start.await(10, TimeUnit.SECONDS);
                        results.add(call.run(index));
                    } catch (Throwable failure) {
                        results.add(failure);
                    }
                }));
            }
            start.countDown();
            for (Future<?> future : futures) {
                future.get(30, TimeUnit.SECONDS);
            }
        }
        return results;
    }

    private static List<RuleAgentTaskStateRepository.CreateOutcome> acceptedOf(List<Object> results) {
        return results.stream()
                .filter(RuleAgentTaskStateRepository.CreateOutcome.class::isInstance)
                .map(RuleAgentTaskStateRepository.CreateOutcome.class::cast)
                .toList();
    }

    private static List<RuleAgentTaskStore.Failure> capacityFailuresOf(List<Object> results) {
        List<RuleAgentTaskStore.Failure> failures = results.stream()
                .filter(RuleAgentTaskStore.Failure.class::isInstance)
                .map(RuleAgentTaskStore.Failure.class::cast)
                .toList();
        assertThat(failures).allSatisfy(failure ->
                assertThat(failure.code).isEqualTo(RuleAgentTaskStore.Code.CAPACITY));
        return failures;
    }

    private static void assertNoUnexpectedOutcome(List<Object> results) {
        var unexpected = results.stream()
                .filter(item -> !(item instanceof RuleAgentTaskStateRepository.CreateOutcome)
                        && !(item instanceof RuleAgentTaskStore.Failure))
                .toList();
        assertThat(unexpected).as("并发创建不得出现 CAPACITY 之外的异常").isEmpty();
    }

    private int activeTaskCount(Instant now) {
        Integer count = jdbc.queryForObject(
                "SELECT count(*) FROM rule_agent_task WHERE expires_at > ? OR status IN ('QUEUED', 'RUNNING')",
                Integer.class, Timestamp.from(now));
        return count == null ? 0 : count;
    }

    private int activeTaskCountForActor(Owner actor, Instant now) {
        Integer count = jdbc.queryForObject(
                "SELECT count(*) FROM rule_agent_task WHERE owner_actor_id = ? "
                        + "AND (expires_at > ? OR status IN ('QUEUED', 'RUNNING'))",
                Integer.class, actor.actorId(), Timestamp.from(now));
        return count == null ? 0 : count;
    }

    /** 跨动作共享容量竞态的成功结果可能是创建、取消或澄清，统一按“业务成功”归类。 */
    private static void assertCrossActionExactlyOneWinner(List<Object> results) {
        assertThat(results).as("并发竞态必须恰好返回两条结果，出现 SQL 死锁或其他异常说明锁顺序不一致")
                .hasSize(2);
        long successes = results.stream().filter(RuleAgentTaskReliabilityJdbcTest::isCrossActionSuccess).count();
        assertThat(successes).as("跨动作共享同一请求键配额时只能有 1 个成功").isEqualTo(1);
        Object winner = results.stream().filter(RuleAgentTaskReliabilityJdbcTest::isCrossActionSuccess).findFirst().orElseThrow();
        boolean duplicate = winner instanceof RuleAgentTaskStateRepository.CreateOutcome created
                ? created.accepted().duplicate()
                : winner instanceof RuleAgentTaskStore.Accepted accepted
                        ? accepted.duplicate()
                        : ((RuleAgentTaskStateRepository.ClarificationOutcome) winner).accepted().duplicate();
        assertThat(duplicate).as("胜出者必须是真正的新请求键，而不是幂等重放").isFalse();
        var failures = results.stream()
                .filter(RuleAgentTaskStore.Failure.class::isInstance)
                .map(RuleAgentTaskStore.Failure.class::cast)
                .toList();
        assertThat(failures).as("唯一失败方必须显式返回 CAPACITY").hasSize(1);
        assertThat(failures.getFirst().code).isEqualTo(RuleAgentTaskStore.Code.CAPACITY);
    }

    private static boolean isCrossActionSuccess(Object item) {
        return item instanceof RuleAgentTaskStateRepository.CreateOutcome
                || item instanceof RuleAgentTaskStore.Accepted
                || item instanceof RuleAgentTaskStateRepository.ClarificationOutcome;
    }

    /** 幂等键存在性探针：既不依赖仓储内部结构，也能同时覆盖 H2 与 InMemory。 */
    private boolean idempotencyPresence(
            RuleAgentTaskStateRepository repo, Instant now, RequestAction action, String key) {
        try {
            repo.lookupIdempotency(owner, action, key, now);
            return true;
        } catch (RuleAgentTaskStore.Failure failure) {
            if (failure.code == RuleAgentTaskStore.Code.NOT_AVAILABLE) {
                return false;
            }
            throw failure;
        }
    }

    private int idempotencyRowCount() {
        Integer count = jdbc.queryForObject(
                "SELECT count(*) FROM rule_agent_task_idempotency", Integer.class);
        return count == null ? 0 : count;
    }

    /**
     * 构造一个真实的 WAITING_USER 行：先创建并抢占，再用契约合法的等待快照写回。
     *
     * <p>直接改 SQL 或使用仓储私有字段都会绕过生产状态机，无法证明澄清竞态发生在真实行上。</p>
     */
    private RuleAgentTaskStateRepository.TaskRecord createWaitingTask(
            RuleAgentTaskStateRepository repo, Instant now, RuleAgentTaskStore.Limits limits, String keySuffix) {
        var created = repo.createTask(
                owner, "课程类别是什么？", "p0b2-" + keySuffix, "0".repeat(64), Map.of(),
                now.plusSeconds(600), 2, limits, "trace-p0b2-" + keySuffix, now).createdTask();
        var claimed = repo.claimForExecution(
                created.taskId(), created.runId(), created.dbVersion(),
                Duration.ofSeconds(30), now, "trace-p0b2-" + keySuffix + "-claim").orElseThrow();
        UUID token = UUID.randomUUID();
        long nextSnapshotVersion = claimed.snapshotVersion() + 1;
        var snapshot = new TaskSnapshot(
                3, created.taskId(), claimed.turnId(), created.runId(), nextSnapshotVersion,
                TaskStatus.WAITING_USER, AgentRunState.INCOMPLETE, true,
                waitingResult(created.runId(), nextSnapshotVersion), token,
                new Execution(Mode.ONLINE, 0, 0, false, AnswerSource.NONE, ReplayCoverage.NOT_APPLICABLE));
        assertThat(repo.completeExecution(
                created.taskId(), created.runId(), claimed.dbVersion(), DbTaskStatus.WAITING_USER,
                snapshot, token, now.plusSeconds(300), 0, 0, null,
                "trace-p0b2-" + keySuffix + "-complete", 0L, null, "{}", now))
                .as("等待快照必须通过真实 CAS 写回").isTrue();
        return repo.findTaskForExecution(created.taskId()).orElseThrow();
    }

    private static ResultEnvelope waitingResult(UUID runId, long version) {
        var issue = new Issue(
                "i1", IssueKind.CLARIFICATION, ReasonCode.MISSING_CONDITION,
                "需要补充类别条件", "请补充课程类别");
        var clarification = new Clarification("kind", "课程类别？", List.of("A", "B"));
        var subquestion = new Subquestion(
                "q1", Coverage.NONE, List.of(), List.of(issue), List.of(clarification));
        return new ResultEnvelope(
                version, runId, "synthetic-catalogue", "2025.9.2",
                Coverage.NONE, List.of(subquestion), List.of(), List.of());
    }

    /** 只清业务三表与主体锁行，保留 GLOBAL 种子，避免相邻场景污染容量统计或破坏锁锚点。 */
    private void cleanOfflineReliabilityTables() {
        jdbc.update("DELETE FROM task_audit_events");
        jdbc.update("DELETE FROM rule_agent_task_idempotency");
        jdbc.update("DELETE FROM rule_agent_task");
        jdbc.update("DELETE FROM rule_agent_capacity_lock WHERE scope_key <> 'GLOBAL'");
    }

    private static void awaitCondition(
            BooleanSupplier condition,
            java.util.function.Supplier<String> message) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (!condition.getAsBoolean() && System.nanoTime() < deadline) {
            Thread.sleep(10);
        }
        assertThat(condition.getAsBoolean()).withFailMessage(message).isTrue();
    }

    private static void awaitExecutorIdle(BoundedVirtualTaskExecutor target, int expectedSlots) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            if (target.availableAdmissionSlots() == expectedSlots && target.activePermits() == 0) {
                return;
            }
            Thread.sleep(10);
        }
        throw new AssertionError("执行器未归还全部许可: available="
                + target.availableAdmissionSlots() + ", active=" + target.activePermits());
    }

    /** 首次 executeReserved 抛 AssertionError，其余委托真实有界执行器；验证周期巡检拦截 Throwable 后仍能继续。 */
    private static final class FailFirstOrphanDispatchExecutor
            implements RuleAgentTaskStore.PermitAwareExecutor {
        private final BoundedVirtualTaskExecutor delegate;
        private final AtomicInteger attempts = new AtomicInteger();
        private final AtomicInteger failures = new AtomicInteger();

        private FailFirstOrphanDispatchExecutor(BoundedVirtualTaskExecutor delegate) {
            this.delegate = delegate;
        }

        @Override
        public void execute(Runnable command) {
            delegate.execute(command);
        }

        @Override
        public List<? extends RuleAgentTaskStore.ExecutionPermit> tryReserveExecutionPermits(int maxCount) {
            return delegate.tryReserveExecutionPermits(maxCount);
        }

        @Override
        public void executeReserved(RuleAgentTaskStore.ExecutionPermit permit, Runnable command) {
            if (attempts.incrementAndGet() == 1) {
                failures.incrementAndGet();
                // 故意不消费许可，由 TaskStore 的 finally 统一归还，模拟真实派发失败路径。
                throw new AssertionError("simulated orphan dispatch assertion error");
            }
            delegate.executeReserved(permit, command);
        }

        int dispatchAttempts() {
            return attempts.get();
        }

        int failedDispatchAttempts() {
            return failures.get();
        }

        int availableExecutionHeadroom() {
            return delegate.availableExecutionHeadroom();
        }
    }

    private static class DelegatingTaskRepository implements RuleAgentTaskStateRepository {
        private final RuleAgentTaskStateRepository delegate;

        private DelegatingTaskRepository(RuleAgentTaskStateRepository delegate) {
            this.delegate = delegate;
        }

        @Override
        public CreateOutcome createTask(
                Owner owner, String question, String idempotencyKey, String requestSha256,
                Map<String, String> initialConditions, Instant expiresAt, int maxRetries,
                RuleAgentTaskStore.Limits limits, String traceId, Instant now) {
            return delegate.createTask(owner, question, idempotencyKey, requestSha256,
                    initialConditions, expiresAt, maxRetries, limits, traceId, now);
        }

        @Override
        public Optional<ClaimedExecution> claimForExecution(
                UUID taskId, UUID expectedRunId, long expectedDbVersion,
                Duration leaseDuration, Instant now, String traceId) {
            return delegate.claimForExecution(taskId, expectedRunId, expectedDbVersion, leaseDuration, now, traceId);
        }

        @Override
        public boolean completeExecution(
                UUID taskId, UUID expectedRunId, long claimedDbVersion, DbTaskStatus targetStatus,
                TaskSnapshot snapshot, UUID continuationToken, Instant waitingExpiresAt,
                int clarificationCount, int totalModelAttempts, String failureCode,
                String traceId, long latencyMs, String tokenUsageJson, String detailJson, Instant now) {
            return delegate.completeExecution(taskId, expectedRunId, claimedDbVersion, targetStatus,
                    snapshot, continuationToken, waitingExpiresAt, clarificationCount,
                    totalModelAttempts, failureCode, traceId, latencyMs, tokenUsageJson, detailJson, now);
        }

        @Override
        public boolean completeExecution(
                UUID taskId, UUID expectedRunId, long claimedDbVersion, DbTaskStatus targetStatus,
                TaskSnapshot snapshot, UUID continuationToken, Instant waitingExpiresAt,
                int clarificationCount, int totalModelAttempts, String failureCode,
                String traceId, long latencyMs, String tokenUsageJson, String detailJson, Instant now,
                List<RuleAgentRunner.SupplementaryAudit> preCompletionAudits) {
            return delegate.completeExecution(taskId, expectedRunId, claimedDbVersion, targetStatus,
                    snapshot, continuationToken, waitingExpiresAt, clarificationCount,
                    totalModelAttempts, failureCode, traceId, latencyMs, tokenUsageJson,
                    detailJson, now, preCompletionAudits);
        }

        @Override
        public ClarificationPreparation prepareClarification(
                Owner owner, UUID taskId, UUID continuationToken, long expectedSnapshotVersion,
                String idempotencyKey, String requestSha256, Instant now) {
            return delegate.prepareClarification(owner, taskId, continuationToken,
                    expectedSnapshotVersion, idempotencyKey, requestSha256, now);
        }

        @Override
        public ClarificationOutcome submitClarification(
                Owner owner, UUID taskId, UUID continuationToken, long expectedDbVersion,
                long expectedSnapshotVersion, String idempotencyKey, String requestSha256,
                Map<String, String> updatedConditions, ResultEnvelope previousResult,
                RuleAgentTaskStore.Limits limits, String traceId, Instant now) {
            return delegate.submitClarification(owner, taskId, continuationToken, expectedDbVersion,
                    expectedSnapshotVersion, idempotencyKey, requestSha256, updatedConditions,
                    previousResult, limits, traceId, now);
        }

        @Override
        public RuleAgentTaskStore.Accepted recordCancelRequest(
                Owner owner, UUID taskId, UUID runId, long snapshotVersion,
                String idempotencyKey, String requestSha256, RuleAgentTaskStore.Limits limits,
                String traceId, Instant now) {
            return delegate.recordCancelRequest(owner, taskId, runId, snapshotVersion,
                    idempotencyKey, requestSha256, limits, traceId, now);
        }

        @Override
        public TaskRecord findTask(Owner owner, UUID taskId, Instant now) {
            return delegate.findTask(owner, taskId, now);
        }

        @Override
        public Optional<TaskRecord> findTaskForExecution(UUID taskId) {
            return delegate.findTaskForExecution(taskId);
        }

        @Override
        public RuleAgentTaskStore.Accepted lookupIdempotency(
                Owner owner, RequestAction action, String idempotencyKey, Instant now) {
            return delegate.lookupIdempotency(owner, action, idempotencyKey, now);
        }

        @Override
        public List<ReapedTask> reapExpiredLeases(Instant now, int batchLimit) {
            return delegate.reapExpiredLeases(now, batchLimit);
        }

        @Override
        public List<ClaimedExecution> claimOrphanQueuedTasks(
                Instant now, Duration minQueueAge, Duration leaseDuration, int batchLimit) {
            return delegate.claimOrphanQueuedTasks(now, minQueueAge, leaseDuration, batchLimit);
        }

        @Override
        public boolean releaseClaimedExecutionToQueued(
                UUID taskId, UUID expectedRunId, long claimedDbVersion, Instant now, String traceId) {
            return delegate.releaseClaimedExecutionToQueued(taskId, expectedRunId, claimedDbVersion, now, traceId);
        }

        @Override
        public List<AuditEvent> listAuditEvents(UUID taskId) {
            return delegate.listAuditEvents(taskId);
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
