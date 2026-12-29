package com.zhku.knowledge.ruleagent;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.zhku.knowledge.ZhkuDatabaseTestConfig;
import com.zhku.knowledge.ZhkuFlywayTestSupport;
import com.zhku.knowledge.ruleagent.RuleAgentProviderCallBudget.ExhaustedException;
import com.zhku.knowledge.testing.TestLayers;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.dao.DataIntegrityViolationException;
import org.springframework.jdbc.core.JdbcTemplate;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * PG16 真实 V34 持久化配额与提交频控验收。
 *
 * <p>H2 PostgreSQL 模式无法完全替代真实 PostgreSQL 16 的行锁争用、
 * 唯一约束冲突回滚（23505 / 25P02）与 CHECK 约束；这里在隔离临时库上实测全套语义。</p>
 */
@Timeout(180)
@Tag(TestLayers.TEMPDB)
class RuleAgentQuotaTempDbTest {

    private static final Pattern ISOLATED =
            Pattern.compile("^jdbc:postgresql://127\\.0\\.0\\.1:([0-9]{4,5})/zhkuagent_rulecheck_e2e$");
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private static HikariDataSource dataSource;
    private static JdbcTemplate jdbc;

    @BeforeAll
    static void migrateCleanPg16TempDb() {
        String url = System.getProperty("zhku.db.url", System.getenv("ZHKU_DB_URL"));
        Assumptions.assumeTrue(url != null && !url.isBlank(),
                "未提供 zhku.db.url / ZHKU_DB_URL：专用 PG16 临时库未配置，本项未验证");

        ZhkuDatabaseTestConfig.verifyTarget(url);
        var matcher = ISOLATED.matcher(url);
        assertThat(matcher.matches()).as("必须使用专用回环临时库 zhkuagent_rulecheck_e2e").isTrue();
        assertThat(Integer.parseInt(matcher.group(1))).as("拒绝原演示库端口 54329").isNotEqualTo(54329);

        String password = ZhkuDatabaseTestConfig.databasePassword();
        Assumptions.assumeTrue(password != null && !password.isBlank(),
                "缺少环境变量 ZHKU_DB_PASSWORD：本项未验证");

        HikariConfig hikari = new HikariConfig();
        hikari.setJdbcUrl(url);
        hikari.setUsername("zhkuagent");
        hikari.setPassword(password);
        hikari.setMaximumPoolSize(16);
        hikari.setPoolName("zhku-rule-agent-quota-pg16-tempdb");
        dataSource = new HikariDataSource(hikari);
        jdbc = new JdbcTemplate(dataSource);

        Integer preTables = jdbc.queryForObject(
                "SELECT count(*) FROM information_schema.tables "
                        + "WHERE table_schema NOT IN ('pg_catalog','information_schema')",
                Integer.class);
        assertThat(preTables).as("PG16 专用临时库迁移前必须为空库").isZero();

        ZhkuFlywayTestSupport.migrate(url, "zhkuagent", password);
    }

    @AfterAll
    static void closePool() {
        if (dataSource != null) {
            dataSource.close();
            dataSource = null;
            jdbc = null;
        }
    }

    @BeforeEach
    void cleanQuotaTables() {
        jdbc.update("DELETE FROM rule_agent_task_rate_event");
        jdbc.update("DELETE FROM rule_agent_daily_quota");
    }

    @org.junit.jupiter.params.ParameterizedTest
    @org.junit.jupiter.params.provider.ValueSource(strings = {"notice", "cross-reference", "before-execute"})
    void stopDuringHybridLookup(String site) throws Exception {
        var context = com.zhku.agent.agent.runtime.AgentRunContext.create("hybrid-lookup");
        var deadline = new RuleAgentRunDeadline(context, Duration.ofSeconds(10));
        var hits = new AtomicInteger();
        var executed = new AtomicInteger();
        var returned = new AtomicInteger();
        var clean = new AtomicInteger();
        Runnable stop = () -> {
            hits.incrementAndGet();
            context.requestStop(com.zhku.agent.agent.runtime.AgentStopReason.USER_REQUEST);
            deadline.interruptWorker();
        };
        var probe = new org.springframework.jdbc.datasource.DelegatingDataSource(dataSource) {
            @Override
            public java.sql.Connection getConnection() throws java.sql.SQLException {
                var raw = super.getConnection();
                return (java.sql.Connection) java.lang.reflect.Proxy.newProxyInstance(
                        getClass().getClassLoader(), new Class<?>[]{java.sql.Connection.class},
                        (proxy, method, args) -> {
                            Object result = invokeJdbc(raw, method, args);
                            if (method.getName().equals("close") && !Thread.currentThread().isInterrupted()) {
                                clean.incrementAndGet();
                            }
                            if (!(result instanceof java.sql.Statement statement)) return result;
                            if (site.equals("before-execute")) stop.run();
                            return java.lang.reflect.Proxy.newProxyInstance(getClass().getClassLoader(),
                                    new Class<?>[]{method.getReturnType()}, (ignored, operation, parameters) -> {
                                        if (!operation.getName().equals("executeQuery")) {
                                            return invokeJdbc(statement, operation, parameters);
                                        }
                                        if (!site.equals("before-execute")) stop.run();
                                        executed.incrementAndGet();
                                        Object rows = invokeJdbc(statement, operation, parameters);
                                        returned.incrementAndGet();
                                        return rows;
                                    });
                        });
            }
        };
        try (var pool = Executors.newVirtualThreadPerTaskExecutor()) {
            pool.submit(() -> {
                try (var ignored = deadline.start()) {
                    Throwable failure = org.assertj.core.api.Assertions.catchThrowable(() -> {
                        if (site.equals("cross-reference")) {
                            RuleAgentOnlineSupport.jdbcCrossReferenceLookup(probe).listKnownRegulationRoots("synthetic");
                        } else {
                            NoticeScopePrompt.ask("明天可以选课吗", java.util.Map.of(),
                                    RuleAgentOnlineSupport.jdbcNoticeEvidenceGroupPort(probe));
                        }
                    });
                    System.out.printf("lookup=%s hits=%d executed=%d returned=%d cleanClose=%d restored=%s outcome=%s%n",
                            site, hits.get(), executed.get(), returned.get(), clean.get(),
                            Thread.currentThread().isInterrupted(), failure == null ? "none" : failure.getClass().getName());
                    assertThat(hits).hasValue(1);
                    assertThat(executed).hasValue(site.equals("before-execute") ? 0 : 1);
                    assertThat(returned.get()).isEqualTo(executed.get());
                    assertThat(clean).hasValue(1);
                    assertThat(Thread.currentThread().isInterrupted()).isTrue();
                    assertThat(failure).isInstanceOf(java.util.concurrent.CancellationException.class);
                    assertThat(context.stopReason()).isEqualTo(com.zhku.agent.agent.runtime.AgentStopReason.USER_REQUEST);
                }
            }).get(12, TimeUnit.SECONDS);
        }
        assertThat(dataSource.getHikariPoolMXBean().getActiveConnections()).isZero();
        assertThat(jdbc.queryForObject("SELECT 1", Integer.class)).isOne();
    }

    private static Object invokeJdbc(Object target, java.lang.reflect.Method method, Object[] args) throws Throwable {
        try {
            return method.invoke(target, args);
        } catch (java.lang.reflect.InvocationTargetException failure) {
            throw failure.getCause();
        }
    }

    @Test
    void stopAtQuotaCommitRefundsOnceAndLeavesTimerFree() throws Exception {
        var context = com.zhku.agent.agent.runtime.AgentRunContext.create("quota-stop");
        var deadline = new RuleAgentRunDeadline(context, Duration.ofSeconds(10));
        var entered = new CountDownLatch(1);
        var release = new CountDownLatch(1);
        var writes = new AtomicInteger();
        var tx = new org.springframework.jdbc.datasource.DataSourceTransactionManager(dataSource) {
            @Override
            protected void doCommit(org.springframework.transaction.support.DefaultTransactionStatus status) {
                if (!status.isReadOnly() && writes.incrementAndGet() == 1) {
                    entered.countDown();
                    try {
                        assertThat(release.await(6, TimeUnit.SECONDS)).isTrue();
                    } catch (InterruptedException ex) {
                        Thread.currentThread().interrupt();
                        throw new AssertionError("interrupted inside commit", ex);
                    }
                }
                super.doCommit(status);
            }
        };
        var clock = Clock.fixed(Instant.parse("2026-12-09T04:00:00Z"), SHANGHAI);
        var peer = RuleAgentProviderCallBudget.persistentDaily(6, new JdbcRuleAgentQuotaRepository(dataSource), clock);
        peer.acquire("prior");
        var budget = RuleAgentProviderCallBudget.persistentDaily(6, new JdbcRuleAgentQuotaRepository(dataSource, tx), clock);
        var client = org.mockito.Mockito.mock(java.net.http.HttpClient.class);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var result = workers.submit(() -> {
                try (var ignored = deadline.start()) {
                    assertThatThrownBy(() -> DashScopeHttpTransport.send(client,
                            java.net.http.HttpRequest.newBuilder(java.net.URI.create("http://127.0.0.1/")),
                            Duration.ofSeconds(5), budget, "probe")).isInstanceOf(java.util.concurrent.CancellationException.class);
                    var audit = budget.toAuditMap();
                    assertThat(Thread.currentThread().isInterrupted()).isTrue();
                    return audit;
                }
            });
            try {
                assertThat(entered.await(3, TimeUnit.SECONDS)).isTrue();
                context.requestStop(com.zhku.agent.agent.runtime.AgentStopReason.USER_REQUEST);
                workers.submit(deadline::interruptWorker).get(1, TimeUnit.SECONDS);
                var other = workers.submit(() -> {
                    var second = com.zhku.agent.agent.runtime.AgentRunContext.create("independent-timer");
                    try (var ignored = new RuleAgentRunDeadline(second, Duration.ofMillis(50)).start()) {
                        assertThatThrownBy(() -> new CountDownLatch(1).await(2, TimeUnit.SECONDS))
                                .isInstanceOf(InterruptedException.class);
                        return second.stopReason();
                    }
                });
                assertThat(other.get(2, TimeUnit.SECONDS)).isEqualTo(com.zhku.agent.agent.runtime.AgentStopReason.RUN_TIMEOUT);
            } finally {
                release.countDown();
            }
            assertThat(result.get(3, TimeUnit.SECONDS)).containsEntry("consumed", 1).containsEntry("remaining", 5);
        }
        org.mockito.Mockito.verifyNoInteractions(client);
        assertThat(writes).hasValue(2);
        assertThat(peer.snapshot().consumed()).isOne();
        assertThat(dataSource.getHikariPoolMXBean().getActiveConnections()).isZero();
    }

    @Test
    void interruptedVirtualWorkerReadsPersistedTerminalAuditAndRestoresInterrupt() throws Exception {
        var clock = Clock.fixed(Instant.parse("2026-12-09T04:00:00Z"), SHANGHAI);
        var budget = RuleAgentProviderCallBudget.persistentDaily(
                6, new JdbcRuleAgentQuotaRepository(dataSource), clock, SHANGHAI);
        budget.acquire("first");
        // 另一实例也已扣费，终止审计不能用本地计数替代数据库快照。
        var peer = RuleAgentProviderCallBudget.persistentDaily(
                6, new JdbcRuleAgentQuotaRepository(dataSource), clock, SHANGHAI);
        peer.acquire("second");
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            var audit = workers.submit(() -> {
                var context = com.zhku.agent.agent.runtime.AgentRunContext.create(UUID.randomUUID(), "停止审计");
                try (var deadline = new RuleAgentRunDeadline(context, Duration.ofSeconds(10)).start()) {
                    deadline.interruptWorker();
                    assertThat(Thread.currentThread().isInterrupted()).isTrue();
                    var result = budget.toAuditMap();
                    assertThat(Thread.currentThread().isInterrupted()).isTrue();
                    return result;
                }
            }).get(15, TimeUnit.SECONDS);
            assertThat(audit).containsEntry("consumed", 2).containsEntry("remaining", 4)
                    .containsEntry("limit", 6).containsEntry("rejected", 0);
        }
        assertThat(dataSource.getHikariPoolMXBean().getActiveConnections()).isZero();
        assertThat(peer.snapshot().consumed()).isEqualTo(2);
        peer.acquire("next");
        assertThat(budget.snapshot().consumed()).isEqualTo(3);
    }

    @Test
    void stopArrivingInsideAuditTransactionIsDeliveredAfterCommit() throws Exception {
        var context = com.zhku.agent.agent.runtime.AgentRunContext.create(UUID.randomUUID(), "审计读竞争");
        var deadline = new RuleAgentRunDeadline(context, Duration.ofSeconds(10));
        var txManager = new org.springframework.jdbc.datasource.DataSourceTransactionManager(dataSource) {
            @Override
            protected void doBegin(Object tx, org.springframework.transaction.TransactionDefinition definition) {
                super.doBegin(tx, definition);
                deadline.interruptWorker();
                assertThat(Thread.currentThread().isInterrupted()).isFalse();
            }
        };
        var budget = RuleAgentProviderCallBudget.persistentDaily(
                6, new JdbcRuleAgentQuotaRepository(dataSource, txManager), Clock.systemUTC(), SHANGHAI);
        try (var workers = Executors.newVirtualThreadPerTaskExecutor()) {
            workers.submit(() -> {
                try (var ignored = deadline.start()) {
                    assertThat(budget.toAuditMap()).containsEntry("consumed", 0).containsEntry("remaining", 6);
                    assertThat(Thread.currentThread().isInterrupted()).isTrue();
                }
            }).get(15, TimeUnit.SECONDS);
        }
        assertThat(dataSource.getHikariPoolMXBean().getActiveConnections()).isZero();
    }

    @Test
    void v34MigrationAddsTablesConstraintsAndIndexes() {
        List<String> quotaCols = jdbc.queryForList(
                "SELECT column_name FROM information_schema.columns WHERE table_name = 'rule_agent_daily_quota'",
                String.class);
        assertThat(quotaCols).contains("quota_date", "scope_type", "scope_key", "used_count", "updated_at");

        List<String> rateCols = jdbc.queryForList(
                "SELECT column_name FROM information_schema.columns WHERE table_name = 'rule_agent_task_rate_event'",
                String.class);
        assertThat(rateCols).contains("id", "actor_id", "submitted_at");

        List<String> indexes = jdbc.queryForList(
                "SELECT indexname FROM pg_indexes WHERE schemaname = 'public' AND tablename = 'rule_agent_task_rate_event'",
                String.class);
        assertThat(indexes).contains("idx_rule_agent_task_rate_actor_submitted");

        assertThatThrownBy(() -> jdbc.update(
                "INSERT INTO rule_agent_daily_quota(quota_date, scope_type, scope_key, used_count) "
                        + "VALUES (DATE '2026-12-09', 'UNKNOWN_SCOPE', 'GLOBAL', 1)"))
                .isInstanceOf(DataIntegrityViolationException.class);
    }

    @Test
    void pg16ConcurrentReservationsNeverExceedLimitsAndPersistAcrossRepositoryReconstruction() throws Exception {
        Instant now = Instant.parse("2026-12-09T04:00:00Z");
        Clock fixedClock = Clock.fixed(now, ZoneId.of("UTC"));
        LocalDate quotaDate = now.atZone(SHANGHAI).toLocalDate();

        JdbcRuleAgentQuotaRepository firstRepo = new JdbcRuleAgentQuotaRepository(dataSource);
        RuleAgentProviderCallBudget budget = RuleAgentProviderCallBudget.persistentDaily(
                6, firstRepo, fixedClock, SHANGHAI);

        int threads = 20;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger callOk = new AtomicInteger();
        AtomicInteger callRejected = new AtomicInteger();
        try (var pool = Executors.newFixedThreadPool(threads)) {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    try {
                        budget.acquire("pg16-concurrent-call");
                        callOk.incrementAndGet();
                    } catch (ExhaustedException ex) {
                        callRejected.incrementAndGet();
                    }
                    return null;
                }));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            for (Future<?> f : futures) {
                f.get(15, TimeUnit.SECONDS);
            }
        }
        assertThat(callOk.get()).isEqualTo(6);
        assertThat(callRejected.get()).isEqualTo(14);

        // 模拟应用重启：新建仓储和配额实例后仍保留 6 次消耗，后续调用继续被拒。
        RuleAgentProviderCallBudget restarted = RuleAgentProviderCallBudget.persistentDaily(
                6, new JdbcRuleAgentQuotaRepository(dataSource), fixedClock, SHANGHAI);
        assertThat(restarted.snapshot().consumed()).isEqualTo(6);
        assertThat(restarted.snapshot().remaining()).isZero();
        assertThatThrownBy(() -> restarted.acquire("after-restart"))
                .isInstanceOf(ExhaustedException.class);

        // 单用户日任务 + 滑窗并发抢占测试（日限 5，窗限 3，窗口 60s，12 线程并发）-> 仅 3 通过、9 被 RATE_LIMIT。
        UUID actorId = UUID.randomUUID();
        CountDownLatch actorReady = new CountDownLatch(12);
        CountDownLatch actorGo = new CountDownLatch(1);
        AtomicInteger actorOk = new AtomicInteger();
        AtomicInteger actorRateLimited = new AtomicInteger();
        try (var pool = Executors.newFixedThreadPool(12)) {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < 12; i++) {
                futures.add(pool.submit(() -> {
                    actorReady.countDown();
                    actorGo.await();
                    var decision = firstRepo.tryReserveActorTaskSubmission(
                            quotaDate, actorId, 5, 3, Duration.ofSeconds(60), now);
                    if (decision.allowed()) {
                        actorOk.incrementAndGet();
                    } else if (decision.rejectionReason() == RuleAgentQuotaRepository.TaskRejectionReason.RATE_LIMIT_EXCEEDED) {
                        actorRateLimited.incrementAndGet();
                    } else {
                        throw new AssertionError("意外拒绝原因: " + decision.rejectionReason());
                    }
                    return null;
                }));
            }
            assertThat(actorReady.await(5, TimeUnit.SECONDS)).isTrue();
            actorGo.countDown();
            for (Future<?> f : futures) {
                f.get(15, TimeUnit.SECONDS);
            }
        }
        assertThat(actorOk.get()).isEqualTo(3);
        assertThat(actorRateLimited.get()).isEqualTo(9);
    }
}
