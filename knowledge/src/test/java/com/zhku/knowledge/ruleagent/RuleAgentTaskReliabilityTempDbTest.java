package com.zhku.knowledge.ruleagent;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import com.zhku.agent.agent.runtime.AgentRunContext;
import com.zhku.agent.agent.runtime.AgentRunState;
import com.zhku.knowledge.ZhkuDatabaseTestConfig;
import com.zhku.knowledge.ZhkuFlywayTestSupport;
import com.zhku.knowledge.retrieval.RetrievedChunk;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Ask;
import com.zhku.knowledge.ruleagent.RuleAgentContract.CreateTask;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Finish;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Message;
import com.zhku.knowledge.ruleagent.RuleAgentContract.NextAction;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Owner;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Proposal;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Read;
import com.zhku.knowledge.ruleagent.RuleAgentContract.ReasonCode;
import com.zhku.knowledge.ruleagent.RuleAgentContract.ResultEnvelope;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Search;
import com.zhku.knowledge.ruleagent.RuleAgentContract.TaskSnapshot;
import com.zhku.knowledge.ruleagent.RuleAgentContract.TaskStatus;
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
import java.util.List;
import java.util.HexFormat;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.MDC;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DataSourceTransactionManager;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import static org.assertj.core.api.Assertions.*;

/**
 * PR 1 P0 可靠性底座真实 PostgreSQL 16 临时库集成测试。
 *
 * <p>为什么不合并进 {@link RuleAgentTaskReliabilityJdbcTest}：
 * <ul>
 *   <li>H2 版本保留为无外部依赖的离线快速单测，确保任意开发机均可在零 Docker 条件下秒级回归；</li>
 *   <li>本类专用于真实 PG16 专用临时库（{@code 127.0.0.1:<非54329>/zhkuagent_rulecheck_e2e}），
 *       在迁移前先证明为空库，再通过 {@link ZhkuFlywayTestSupport#migrate} 执行完整 {@code V1}–{@code V24}，
 *       用于实证 SQL 方言、唯一约束 {@code 23505}、连接释放与僵尸租约回收 CAS 在真实 PG16 上的行为。</li>
 * </ul>
 */
@Timeout(60)
class RuleAgentTaskReliabilityTempDbTest {

    private static final Pattern ISOLATED =
            Pattern.compile("^jdbc:postgresql://127\\.0\\.0\\.1:([0-9]{4,5})/zhkuagent_rulecheck_e2e$");

    private static HikariDataSource dataSource;
    private static JdbcTemplate jdbc;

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

    private Owner owner;
    private DataSourceTransactionManager txManager;
    private JdbcRuleAgentTaskStateRepository repository;
    private BoundedVirtualTaskExecutor executor;

    /** 在任何连接/迁移动作前严格核对只允许回环专用临时库，硬拒绝 54329 演示库与其他扩展 URL。 */
    static void verifyIsolatedTarget(String url) {
        ZhkuDatabaseTestConfig.verifyTarget(url);
        var matcher = ISOLATED.matcher(url);
        assertThat(matcher.matches()).as("必须使用专用回环临时库 zhkuagent_rulecheck_e2e").isTrue();
        assertThat(Integer.parseInt(matcher.group(1))).as("拒绝原演示库端口 54329").isNotEqualTo(54329);
    }

    @BeforeAll
    static void migrateCleanTempDb() {
        String url = System.getProperty("zhku.db.url", System.getenv("ZHKU_DB_URL"));
        Assumptions.assumeTrue(url != null && !url.isBlank(),
                "未提供 zhku.db.url / ZHKU_DB_URL：专用 PG16 临时库未配置，本项未验证");
        verifyIsolatedTarget(url);

        // 通过统一凭证入口读取，防止通过命令行参数 -Dzhku.db.password 注入或泄露密钥。
        String password = ZhkuDatabaseTestConfig.databasePassword();
        Assumptions.assumeTrue(password != null && !password.isBlank(),
                "缺少环境变量 ZHKU_DB_PASSWORD：本项未验证");

        HikariConfig hikari = new HikariConfig();
        hikari.setJdbcUrl(url);
        hikari.setUsername("zhkuagent");
        hikari.setPassword(password);
        hikari.setMaximumPoolSize(12);
        hikari.setPoolName("zhku-p0-pg16-tempdb");
        dataSource = new HikariDataSource(hikari);
        jdbc = new JdbcTemplate(dataSource);

        // 先证明专用临时库为空，再执行完整 V1-V24 迁移，避免复用脏库掩盖增量 DDL/索引缺陷。
        Integer preMigrationTables = jdbc.queryForObject(
                "SELECT count(*) FROM information_schema.tables "
                        + "WHERE table_schema NOT IN ('pg_catalog','information_schema')",
                Integer.class);
        assertThat(preMigrationTables).as("PG16 专用临时库在迁移前必须为空库").isZero();

        ZhkuFlywayTestSupport.migrate(url, "zhkuagent", password);
    }

    @AfterAll
    static void closeDataSource() {
        if (dataSource != null) {
            dataSource.close();
            dataSource = null;
            jdbc = null;
        }
    }

    @BeforeEach
    void setUp() {
        clockNow.set(Instant.parse("2026-11-27T08:00:00Z"));
        owner = new Owner(UUID.randomUUID(), UUID.randomUUID());
        // 仅清理 P0 三张表，保留 V1-V24 迁移结构与 flyway_schema_history 以隔离各用例数据。
        jdbc.update("DELETE FROM task_audit_events");
        jdbc.update("DELETE FROM rule_agent_task_idempotency");
        jdbc.update("DELETE FROM rule_agent_task");

        txManager = new DataSourceTransactionManager(dataSource);
        repository = new JdbcRuleAgentTaskStateRepository(dataSource, txManager);
        executor = new BoundedVirtualTaskExecutor(4, 16);
    }

    @AfterEach
    void tearDown() throws Exception {
        if (executor != null) {
            executor.shutdownNow();
            executor.awaitTermination(5, TimeUnit.SECONDS);
        }
    }

    @Test
    void fullV1ToV24FlywayMigrationCreatesReliabilitySchemaOnPostgres16() {
        Integer v24Applied = jdbc.queryForObject(
                "SELECT count(*) FROM flyway_schema_history WHERE version = '24' AND success = TRUE",
                Integer.class);
        assertThat(v24Applied).as("Flyway V24 必须在 PG16 上成功落盘").isEqualTo(1);

        Integer versionedCount = jdbc.queryForObject(
                "SELECT count(*) FROM flyway_schema_history WHERE version IS NOT NULL AND success = TRUE",
                Integer.class);
        assertThat(versionedCount).as("完整 V1-V24 版本化迁移记录应全部成功").isGreaterThanOrEqualTo(20);

        List<String> tables = jdbc.queryForList(
                "SELECT table_name FROM information_schema.tables "
                        + "WHERE table_schema = 'public' "
                        + "AND table_name IN ('rule_agent_task', 'rule_agent_task_idempotency', 'task_audit_events')",
                String.class);
        assertThat(tables).containsExactlyInAnyOrder(
                "rule_agent_task", "rule_agent_task_idempotency", "task_audit_events");

        String uniqueConstraintType = jdbc.queryForObject(
                "SELECT contype::text FROM pg_constraint WHERE conname = 'uq_rule_agent_task_idempotency'",
                String.class);
        assertThat(uniqueConstraintType).as("幂等联合唯一约束 uq_rule_agent_task_idempotency 必须存在").isEqualTo("u");

        List<String> indexes = jdbc.queryForList(
                "SELECT indexname FROM pg_indexes WHERE schemaname = 'public' "
                        + "AND tablename IN ('rule_agent_task', 'rule_agent_task_idempotency', 'task_audit_events')",
                String.class);
        assertThat(indexes).containsAll(List.of(
                "idx_rule_agent_task_reaper",
                "idx_rule_agent_task_owner",
                "idx_rule_agent_task_idem_expires",
                "idx_task_audit_events_task_created",
                "idx_task_audit_events_trace_id"));

        String seqIsIdentity = jdbc.queryForObject(
                "SELECT is_identity FROM information_schema.columns "
                        + "WHERE table_schema = 'public' AND table_name = 'task_audit_events' AND column_name = 'seq'",
                String.class);
        assertThat(seqIsIdentity).isEqualTo("YES");

        String leaseColumnType = jdbc.queryForObject(
                "SELECT data_type FROM information_schema.columns "
                        + "WHERE table_schema = 'public' AND table_name = 'rule_agent_task' AND column_name = 'lease_expires_at'",
                String.class);
        assertThat(leaseColumnType).isEqualTo("timestamp with time zone");
    }

    @Test
    void executesOutsideTransactionOnVirtualThreadWithZeroActiveDbConnectionsAndMdcTrace() throws Exception {
        var txActiveInsideWork = new AtomicBoolean(true);
        var activeConnsInsideWork = new AtomicInteger(-1);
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
                    // 优先采样连接池活跃连接数：必须在自检查询前确认事务 A 已完全归还 PG16 连接。
                    HikariPoolMXBean pool = dataSource.getHikariPoolMXBean();
                    activeConnsInsideWork.set(pool == null ? -1 : pool.getActiveConnections());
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
                        assertThat(allowFinish.await(10, TimeUnit.SECONDS)).isTrue();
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

        String customTraceId = "trace-pg16-no-tx-001";
        try (var store = new RuleAgentTaskStore(
                executor, factory, clock, RuleAgentTaskStore.DEFAULT_LIMITS,
                repository, new ReliabilityConfig(Duration.ofSeconds(60), 2, 32))) {
            var accepted = store.create(
                    owner,
                    new CreateTask("课程类别是什么？", UUID.randomUUID()),
                    "pg16-idem-create-no-tx",
                    customTraceId);

            assertThat(workEntered.await(10, TimeUnit.SECONDS)).isTrue();
            assertThat(activeConnsInsideWork.get())
                    .as("事务 A 抢占后必须立即释放连接，执行阶段 PG16 活跃连接数应为 0")
                    .isZero();
            assertThat(txActiveInsideWork.get())
                    .as("异步执行阶段严禁处于数据库事务中")
                    .isFalse();
            assertThat(virtualThreadInsideWork.get())
                    .as("异步执行器应运行在 Java 21 虚拟线程")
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
                    "SELECT status, version, lease_expires_at, waiting_expires_at, trace_id FROM rule_agent_task WHERE task_id = ?",
                    accepted.taskId());
            assertThat(finalRow.get("status")).isEqualTo("WAITING_USER");
            assertThat(((Number) finalRow.get("version")).longValue()).isEqualTo(2L);
            assertThat(finalRow.get("lease_expires_at")).isNull();
            assertThat(finalRow.get("waiting_expires_at")).isNotNull();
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
    void concurrentCreateWithSameIdempotencyKeyHandlesPostgres23505Without500() throws Exception {
        var decisions = new AtomicInteger();
        try (var store = new RuleAgentTaskStore(
                executor, (o, t) -> deterministicWork(o, t, decisions), clock,
                RuleAgentTaskStore.DEFAULT_LIMITS, repository, ReliabilityConfig.defaults())) {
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
                            outcomes.add(store.create(
                                    owner,
                                    new CreateTask("课程类别是什么？", UUID.randomUUID()),
                                    "pg16-same-create-key",
                                    "trace-pg16-create"));
                        } catch (Throwable failure) {
                            errors.add(failure);
                        }
                    }));
                }
                startLatch.countDown();
                for (Future<?> f : futures) {
                    f.get(15, TimeUnit.SECONDS);
                }
            }

            assertThat(errors).isEmpty();
            assertThat(outcomes).hasSize(threads);
            UUID winningTaskId = outcomes.getFirst().taskId();
            assertThat(outcomes).extracting(RuleAgentTaskStore.Accepted::taskId).containsOnly(winningTaskId);
            assertThat(outcomes).extracting(RuleAgentTaskStore.Accepted::turnId).containsOnly(outcomes.getFirst().turnId());
            assertThat(outcomes).extracting(RuleAgentTaskStore.Accepted::runId).containsOnly(outcomes.getFirst().runId());
            assertThat(outcomes.stream().filter(a -> !a.duplicate()).count()).isEqualTo(1L);
            assertThat(outcomes.stream().filter(RuleAgentTaskStore.Accepted::duplicate).count()).isEqualTo(threads - 1L);

            // 等待异步首轮执行完成到 WAITING_USER，避免后台线程在断言与用例结束清理间并发读写。
            TaskSnapshot waiting = awaitStatus(store, owner, winningTaskId, TaskStatus.WAITING_USER);
            assertThat(waiting.taskStatus()).isEqualTo(TaskStatus.WAITING_USER);

            Integer taskCount = jdbc.queryForObject("SELECT count(*) FROM rule_agent_task", Integer.class);
            Integer idemCount = jdbc.queryForObject(
                    "SELECT count(*) FROM rule_agent_task_idempotency WHERE action = 'CREATE'", Integer.class);
            Integer runCount = jdbc.queryForObject(
                    "SELECT run_count FROM rule_agent_task WHERE task_id = ?", Integer.class, winningTaskId);
            assertThat(taskCount).isEqualTo(1);
            assertThat(idemCount).isEqualTo(1);
            assertThat(runCount).isEqualTo(1);

            assertThatThrownBy(() -> store.create(
                    owner,
                    new CreateTask("不同的问题？", UUID.randomUUID()),
                    "pg16-same-create-key",
                    "trace-pg16-create-conflict"))
                    .isInstanceOfSatisfying(RuleAgentTaskStore.Failure.class,
                            failure -> assertThat(failure.code).isEqualTo(RuleAgentTaskStore.Code.CONFLICT));
        }
    }

    @Test
    void concurrentClarificationWithSameAndDifferentKeysEnforcesPostgresCasAndDedup() throws Exception {
        // 场景 A：并发同键续答，触发 PG16 唯一约束冲突回滚并重读获胜幂等记录，绝不 500。
        var sameKeyDecisions = new AtomicInteger();
        try (var store = new RuleAgentTaskStore(
                executor, (o, t) -> deterministicWork(o, t, sameKeyDecisions), clock,
                RuleAgentTaskStore.DEFAULT_LIMITS, repository, ReliabilityConfig.defaults())) {
            var created = store.create(owner, new CreateTask("课程类别是什么？", UUID.randomUUID()),
                    "pg16-idem-clarify-create", "trace-pg16-idem-same");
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
                                    "pg16-same-clarify-key",
                                    "trace-pg16-same-msg"));
                        } catch (Throwable failure) {
                            errors.add(failure);
                        }
                    }));
                }
                startLatch.countDown();
                for (Future<?> f : futures) {
                    f.get(15, TimeUnit.SECONDS);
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
            assertThat(sameKeyDecisions.get()).isEqualTo(6);

            Integer runCount = jdbc.queryForObject(
                    "SELECT run_count FROM rule_agent_task WHERE task_id = ?",
                    Integer.class, created.taskId());
            assertThat(runCount).isEqualTo(2);
        }

        // 场景 B：并发异键续答同一等待澄清任务，只允许 1 个数据库乐观锁 CAS 获胜，其余精确 409 CONFLICT。
        var diffKeyDecisions = new AtomicInteger();
        try (var store = new RuleAgentTaskStore(
                executor, (o, t) -> deterministicWork(o, t, diffKeyDecisions), clock,
                RuleAgentTaskStore.DEFAULT_LIMITS, repository, ReliabilityConfig.defaults())) {
            var created = store.create(owner, new CreateTask("课程类别是什么？", UUID.randomUUID()),
                    "pg16-cas-clarify-create", "trace-pg16-cas-diff");
            TaskSnapshot waiting = awaitStatus(store, owner, created.taskId(), TaskStatus.WAITING_USER);

            int threads = 6;
            var startLatch = new CountDownLatch(1);
            var accepted = new CopyOnWriteArrayList<RuleAgentTaskStore.Accepted>();
            var conflicts = new AtomicInteger();
            var unexpectedErrors = new CopyOnWriteArrayList<Throwable>();
            try (ExecutorService callers = Executors.newFixedThreadPool(threads)) {
                List<Future<?>> futures = new ArrayList<>();
                for (int i = 0; i < threads; i++) {
                    String uniqueKey = "pg16-diff-clarify-key-" + i;
                    futures.add(callers.submit(() -> {
                        try {
                            startLatch.await();
                            accepted.add(store.message(
                                    owner,
                                    created.taskId(),
                                    new Message("A", waiting.continuationToken(), waiting.version(), UUID.randomUUID()),
                                    uniqueKey,
                                    "trace-pg16-cas-" + uniqueKey));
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
                    f.get(15, TimeUnit.SECONDS);
                }
            }

            assertThat(unexpectedErrors).isEmpty();
            assertThat(accepted).hasSize(1);
            assertThat(conflicts.get()).isEqualTo(threads - 1);

            TaskSnapshot resolved = awaitStatus(store, owner, created.taskId(), TaskStatus.RESOLVED);
            assertThat(resolved.taskStatus()).isEqualTo(TaskStatus.RESOLVED);
            assertThat(diffKeyDecisions.get()).isEqualTo(6);

            Integer runCount = jdbc.queryForObject(
                    "SELECT run_count FROM rule_agent_task WHERE task_id = ?",
                    Integer.class, created.taskId());
            assertThat(runCount).isEqualTo(2);
        }
    }

    @Test
    void zombieLeaseReaperRetriesDiscardsStaleWriteAndFailsWhenExhaustedOnPostgres16() throws Exception {
        var attemptCounter = new AtomicInteger();
        var attempt1Entered = new CountDownLatch(1);
        var attempt1Release = new CountDownLatch(1);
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
                        // 模拟僵死工作线程忽略首次中断，验证 PG16 事务 B 的 version + runId CAS 栅栏。
                        boolean released = false;
                        while (!released) {
                            try {
                                released = attempt1Release.await(10, TimeUnit.SECONDS);
                            } catch (InterruptedException ignored) {
                                // 故意吞掉中断直到测试显式放行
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
                    "pg16-idem-zombie-1", "trace-pg16-zombie-retry");
            assertThat(attempt1Entered.await(10, TimeUnit.SECONDS)).isTrue();

            clockNow.set(clockNow.get().plusSeconds(35));
            RuleAgentLeaseReaper.ReapSummary retrySummary = reaper.reapOnce();
            assertThat(retrySummary.retried()).isEqualTo(1);
            assertThat(retrySummary.failed()).isZero();

            TaskSnapshot waiting = awaitStatus(store, owner, created.taskId(), TaskStatus.WAITING_USER);
            assertThat(waiting.taskStatus()).isEqualTo(TaskStatus.WAITING_USER);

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
                    "trace-pg16-zombie-stale",
                    1234L,
                    null,
                    "{}",
                    clock.instant());
            assertThat(staleCommitted).isFalse();

            var rowAfterRetry = jdbc.queryForMap(
                    "SELECT status, retry_count, lease_expires_at FROM rule_agent_task WHERE task_id = ?",
                    created.taskId());
            assertThat(rowAfterRetry.get("status")).isEqualTo("WAITING_USER");
            assertThat(((Number) rowAfterRetry.get("retry_count")).intValue()).isEqualTo(1);
            assertThat(rowAfterRetry.get("lease_expires_at")).isNull();

            List<AuditEvent> events = store.auditEvents(created.taskId());
            assertThat(events).extracting(AuditEvent::eventType)
                    .contains("LEASE_REAPED_RETRY", "TASK_STALE_WRITE_DISCARDED");

            UUID exhaustedTaskId = UUID.randomUUID();
            UUID exhaustedTurnId = UUID.randomUUID();
            UUID exhaustedRunId = UUID.randomUUID();
            Instant now = clock.instant();
            jdbc.update("""
                    INSERT INTO rule_agent_task(
                        task_id, owner_actor_id, owner_session_nonce, question, status, version, snapshot_version,
                        turn_id, run_id, lease_expires_at, retry_count, max_retries, run_count,
                        clarification_count, model_attempts, trace_id, conditions_json, expires_at, created_at, updated_at
                    ) VALUES (?, ?, ?, ?, 'RUNNING', 3, 1, ?, ?, ?, 2, 2, 3, 0, 0, 'trace-pg16-zombie-exhausted', '{}', ?, ?, ?)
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
            assertThat(RuleAgentJson.readSnapshot(new ObjectMapper().writeValueAsString(failedSnapshot)))
                    .isEqualTo(failedSnapshot);

            var exhaustedRow = jdbc.queryForMap(
                    "SELECT status, failure_code, lease_expires_at, version FROM rule_agent_task WHERE task_id = ?",
                    exhaustedTaskId);
            assertThat(exhaustedRow.get("status")).isEqualTo("FAILED");
            assertThat(exhaustedRow.get("failure_code")).isEqualTo("LEASE_EXPIRED_MAX_RETRIES");
            assertThat(exhaustedRow.get("lease_expires_at")).isNull();
            assertThat(((Number) exhaustedRow.get("version")).longValue()).isEqualTo(4L);

            List<AuditEvent> exhaustedEvents = store.auditEvents(exhaustedTaskId);
            assertThat(exhaustedEvents).extracting(AuditEvent::eventType).containsExactly("LEASE_REAPED_FAILED");
            assertThat(exhaustedEvents.getFirst().fromStatus()).isEqualTo("RUNNING");
            assertThat(exhaustedEvents.getFirst().toStatus()).isEqualTo("FAILED");
        }
    }

    private TaskSnapshot awaitStatus(
            RuleAgentTaskStore store,
            Owner actor,
            UUID taskId,
            TaskStatus expectedStatus) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        TaskSnapshot latest = null;
        while (System.nanoTime() < deadline) {
            latest = store.snapshot(actor, taskId);
            if (latest.taskStatus() == expectedStatus) {
                return latest;
            }
            Thread.sleep(20);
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
