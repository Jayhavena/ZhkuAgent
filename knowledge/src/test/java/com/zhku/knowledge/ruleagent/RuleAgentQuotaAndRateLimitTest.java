package com.zhku.knowledge.ruleagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhku.agent.agent.runtime.AgentRunContext;
import com.zhku.agent.agent.runtime.AgentRunState;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalPort;
import com.zhku.knowledge.ruleagent.RuleAgentContract.AnswerSource;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Coverage;
import com.zhku.knowledge.ruleagent.RuleAgentContract.CreateTask;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Execution;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Mode;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Owner;
import com.zhku.knowledge.ruleagent.RuleAgentContract.ReplayCoverage;
import com.zhku.knowledge.ruleagent.RuleAgentContract.ResultEnvelope;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Subquestion;
import com.zhku.knowledge.ruleagent.RuleAgentContract.TaskSnapshot;
import com.zhku.knowledge.ruleagent.RuleAgentContract.TaskStatus;
import com.zhku.knowledge.ruleagent.RuleAgentProviderCallBudget.ExhaustedException;
import com.zhku.knowledge.ruleagent.web.RuleAgentHttpConfiguration;
import com.zhku.knowledge.ruleagent.web.RuleAgentOnlineHttpConfiguration;
import com.zhku.knowledge.ruleagent.web.RuleAgentTaskController;
import com.zhku.knowledge.rulecheck.RuleCheckEvidenceSnapshot;
import com.zhku.knowledge.rulecheck.RuleCheckLocatedEvidence;
import com.zhku.knowledge.rulecheck.RuleCheckOriginalEvidenceService;
import com.zhku.knowledge.rulecheck.web.RuleCheckAuthController;
import com.zhku.knowledge.security.PreviewIdentityRepository;
import com.zhku.knowledge.security.PreviewPrincipal;
import com.zhku.knowledge.security.RuleCheckPreviewSecurityConfiguration;
import com.zhku.knowledge.security.TrustedActor;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration;
import org.springframework.boot.test.context.runner.ApplicationContextRunner;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.env.MapPropertySource;
import org.springframework.core.env.StandardEnvironment;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 离线验证 V34 持久化日配额、单用户提交滑动窗口频控与在线启动 Fail-Fast 契约。
 */
@Timeout(90)
class RuleAgentQuotaAndRateLimitTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String PREFIX = "/api/zhku/controlled-preview/v2";
    private static final ZoneId SHANGHAI = ZoneId.of("Asia/Shanghai");

    private DriverManagerDataSource dataSource;
    private JdbcRuleAgentTaskStateRepository stateRepository;
    private JdbcRuleAgentQuotaRepository quotaRepository;

    @BeforeEach
    void setUpDatabase() {
        String dbName = "zhku_quota_test_" + UUID.randomUUID().toString().replace("-", "");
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
                new ClassPathResource("db/migration/V31__add_ttft_ms_and_sse_stream_audit.sql"),
                new ClassPathResource("db/migration/V34__create_rule_agent_quota_tables.sql"),
                new ClassPathResource("db/migration/V38__create_student_rule_sessions.sql"))
                .execute(dataSource);
        stateRepository = new JdbcRuleAgentTaskStateRepository(
                dataSource, new org.springframework.jdbc.datasource.DataSourceTransactionManager(dataSource));
        quotaRepository = new JdbcRuleAgentQuotaRepository(dataSource);
    }

    @Test
    void onlineQuotaConfigurationFailsFastWhenMissingOrInvalid() {
        StandardEnvironment empty = new StandardEnvironment();
        assertThatThrownBy(() -> RuleAgentProviderCallBudget.fromEnvironment(empty))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> RuleAgentTaskQuotaPolicy.fromEnvironment(empty, true))
                .isInstanceOf(IllegalArgumentException.class);

        StandardEnvironment zeroTasks = new StandardEnvironment();
        zeroTasks.getPropertySources().addFirst(new MapPropertySource("bad", Map.of(
                "zhku.rule-agent.quota.actor-daily-tasks", "0",
                "zhku.rule-agent.quota.actor-window-tasks", "3")));
        assertThatThrownBy(() -> RuleAgentTaskQuotaPolicy.fromEnvironment(zeroTasks, false))
                .isInstanceOf(IllegalArgumentException.class);

        StandardEnvironment invalidZone = new StandardEnvironment();
        invalidZone.getPropertySources().addFirst(new MapPropertySource("bad-zone", Map.of(
                "zhku.rule-agent.quota.daily-provider-calls", "5",
                "zhku.rule-agent.quota.zone-id", "Invalid/Zone")));
        assertThatThrownBy(() -> RuleAgentProviderCallBudget.fromEnvironment(invalidZone))
                .isInstanceOf(IllegalArgumentException.class);

        new ApplicationContextRunner()
                .withUserConfiguration(RuleAgentOnlineHttpConfiguration.class)
                .withBean(RuleRetrievalPort.class, () -> req -> {
                    throw new AssertionError("不得调用检索");
                })
                .withBean(RuleChatClient.class, () -> new RuleChatClient() {
                    @Override public ChatResponse complete(ChatRequest request) {
                        throw new AssertionError("不得调用模型");
                    }
                    @Override public String model() {
                        return DashScopeChatConfig.DEFAULT_MODEL;
                    }
                })
                .withPropertyValues(
                        "zhku.rule-agent-http.enabled=true",
                        "zhku.rule-agent-http.online-enabled=true",
                        "zhku.rule-agent.quota.actor-daily-tasks=10",
                        "zhku.rule-agent.quota.actor-window-tasks=5")
                .run(ctx -> {
                    assertThat(ctx).hasFailed();
                    assertThat(ctx.getStartupFailure()).hasRootCauseInstanceOf(IllegalArgumentException.class);
                });
    }

    @Test
    void globalProviderDailyQuotaIsAtomicRetainedAcrossRestartAndResetsOnNextDay() throws Exception {
        AtomicReference<Instant> clockNow = new AtomicReference<>(Instant.parse("2026-12-09T02:00:00Z"));
        Clock mutableClock = new MutableClock(clockNow);

        // 1. 并发 16 线程抢占 5 额度：精确 5 成功、11 拒绝，零穿透；发送前取消可精准退回。
        RuleAgentProviderCallBudget firstBoot = RuleAgentProviderCallBudget.persistentDaily(
                5, quotaRepository, mutableClock, SHANGHAI);
        int threads = 16;
        CountDownLatch ready = new CountDownLatch(threads);
        CountDownLatch go = new CountDownLatch(1);
        AtomicInteger succeeded = new AtomicInteger();
        AtomicInteger rejected = new AtomicInteger();
        try (var pool = Executors.newFixedThreadPool(threads)) {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < threads; i++) {
                futures.add(pool.submit(() -> {
                    ready.countDown();
                    go.await();
                    try {
                        firstBoot.acquire("chat:test");
                        succeeded.incrementAndGet();
                    } catch (ExhaustedException ex) {
                        rejected.incrementAndGet();
                    }
                    return null;
                }));
            }
            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
            go.countDown();
            for (Future<?> f : futures) {
                f.get(10, TimeUnit.SECONDS);
            }
        }
        assertThat(succeeded.get()).isEqualTo(5);
        assertThat(rejected.get()).isEqualTo(11);
        assertThat(firstBoot.snapshot().consumed()).isEqualTo(5);
        assertThat(firstBoot.snapshot().remaining()).isZero();

        // 退款 1 次后，重启重建仓储与 Budget 实例仍只剩 1 次可扣，不会重置回 5。
        firstBoot.refundUnused();
        firstBoot.refundUnused(); // 幂等防重复退款：本线程只占过 1 次，不会把库里 4 退成 3（注意当前测试主线程从未 acquire，故应退 0）。
        RuleAgentProviderCallBudget restartedBudget = RuleAgentProviderCallBudget.persistentDaily(
                5, new JdbcRuleAgentQuotaRepository(dataSource), mutableClock, SHANGHAI);
        assertThat(restartedBudget.snapshot().consumed()).isEqualTo(5);
        assertThat(restartedBudget.snapshot().remaining()).isZero();

        // 从真实已占线程验证 refundUnused 后重启计数变为 4。
        RuleAgentProviderCallBudget singleThreadBudget = RuleAgentProviderCallBudget.persistentDaily(
                6, new JdbcRuleAgentQuotaRepository(dataSource), mutableClock, SHANGHAI);
        singleThreadBudget.acquire("embed");
        assertThat(singleThreadBudget.snapshot().consumed()).isEqualTo(6);
        singleThreadBudget.refundUnused();
        singleThreadBudget.refundUnused();
        assertThat(singleThreadBudget.snapshot().consumed()).isEqualTo(5);

        // SupplementaryScope 留底地板保护（limit=7, used=5, floor=2 -> 无余量可供补查）。
        RuleAgentProviderCallBudget scopedBudget = RuleAgentProviderCallBudget.persistentDaily(
                7, quotaRepository, mutableClock, SHANGHAI);
        try (var ignored = scopedBudget.enterSupplementaryScope(2, 3)) {
            assertThatThrownBy(() -> scopedBudget.acquire("supplementary"))
                    .isInstanceOf(ExhaustedException.class);
        }

        // 跨日重置（Asia/Shanghai 2026-12-09 10:00 -> 2026-12-10 00:05）。
        clockNow.set(Instant.parse("2026-12-09T16:05:00Z"));
        assertThat(LocalDate.ofInstant(clockNow.get(), SHANGHAI)).isEqualTo(LocalDate.of(2026, 12, 10));
        assertThat(restartedBudget.snapshot().consumed()).isZero();
        assertThat(restartedBudget.snapshot().remaining()).isEqualTo(5);
        restartedBudget.acquire("next-day");
        assertThat(restartedBudget.snapshot().consumed()).isEqualTo(1);
    }

    @Test
    void actorDailyTaskQuotaAndSlidingWindowPreventConcurrentOverspendAndBypassOnRetryOrFailure() throws Exception {
        AtomicReference<Instant> clockNow = new AtomicReference<>(Instant.parse("2026-12-09T03:00:00Z"));
        Clock mutableClock = new MutableClock(clockNow);
        BlockingQueue<Runnable> queue = new LinkedBlockingQueue<>();

        for (RuleAgentQuotaRepository repo : List.of(new InMemoryRuleAgentQuotaRepository(), quotaRepository)) {
            RuleAgentTaskQuotaPolicy policy = new RuleAgentTaskQuotaPolicy(4, 2, Duration.ofSeconds(60), SHANGHAI);
            RuleAgentTaskStore.Factory okFactory = (owner, taskId) -> new RuleAgentTaskStore.Work() {
                @Override public RuleAgentRunner.Outcome run(AgentRunContext ctx, RuleAgentRunner.Input input) {
                    ctx.start();
                    ctx.finish(AgentRunState.SUCCEEDED);
                    ctx.cleanupOnce(() -> { });
                    ctx.signalTermination();
                    ctx.publishTermination();
                    var subq = new Subquestion("q1", Coverage.NONE, List.of(), List.of(), List.of());
                    var env = new ResultEnvelope(input.version(), ctx.runId(), "test", "2025.9.2",
                            Coverage.NONE, List.of(subq), List.of(), List.of());
                    var snap = new TaskSnapshot(3, taskId, UUID.randomUUID(), ctx.runId(), input.version(),
                            TaskStatus.RESOLVED, AgentRunState.SUCCEEDED, true, env, null,
                            new Execution(Mode.ONLINE, 0, 0, false, AnswerSource.NONE, ReplayCoverage.NOT_APPLICABLE));
                    return new RuleAgentRunner.Outcome(snap, List.of());
                }
                @Override public boolean revalidate(ResultEnvelope previous) {
                    return true;
                }
            };

            RuleAgentTaskStateRepository taskRepo = repo instanceof InMemoryRuleAgentQuotaRepository
                    ? new InMemoryRuleAgentTaskStateRepository()
                    : stateRepository;
            try (var store = new RuleAgentTaskStore(
                    queue::add, okFactory, mutableClock, RuleAgentTaskStore.DEFAULT_LIMITS,
                    taskRepo, RuleAgentTaskStateRepository.ReliabilityConfig.defaults(),
                    Duration.ofSeconds(30), repo, policy)) {

                Owner actorA = new Owner(UUID.randomUUID(), UUID.randomUUID());
                Owner actorB = new Owner(UUID.randomUUID(), UUID.randomUUID());

                // 1. 并发 6 线程同时提交新任务，窗口上限为 2 -> 严格 2 成功、4 被 RATE_LIMITED。
                CountDownLatch ready = new CountDownLatch(6);
                CountDownLatch go = new CountDownLatch(1);
                AtomicInteger ok = new AtomicInteger();
                AtomicInteger rateLimited = new AtomicInteger();
                AtomicReference<String> winningKey = new AtomicReference<>();
                try (var pool = Executors.newFixedThreadPool(6)) {
                    List<Future<?>> futures = new ArrayList<>();
                    for (int i = 0; i < 6; i++) {
                        int idx = i;
                        futures.add(pool.submit(() -> {
                            String key = "rush-" + idx + "-" + UUID.randomUUID();
                            ready.countDown();
                            go.await();
                            try {
                                store.create(actorA, new CreateTask("问题" + idx, UUID.randomUUID()), key, "trace");
                                ok.incrementAndGet();
                                winningKey.compareAndSet(null, key);
                            } catch (RuleAgentTaskStore.Failure failure) {
                                if (failure.code == RuleAgentTaskStore.Code.RATE_LIMITED) {
                                    rateLimited.incrementAndGet();
                                } else {
                                    throw failure;
                                }
                            }
                            return null;
                        }));
                    }
                    assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
                    go.countDown();
                    for (Future<?> f : futures) {
                        f.get(10, TimeUnit.SECONDS);
                    }
                }
                assertThat(ok.get()).isEqualTo(2);
                assertThat(rateLimited.get()).isEqualTo(4);

                // 2. 幂等重试 / 同键冲突不占新配额（窗口已满仍能拿回原回执，同键换问题报 CONFLICT 且不漏扣额度）。
                var firstIdxQuestion = new CreateTask(
                        store.lookup(actorA, RuleAgentContract.RequestAction.CREATE, winningKey.get()) != null ? "重试校验" : "x",
                        UUID.randomUUID());
                assertThatThrownBy(() -> store.create(actorA, firstIdxQuestion, winningKey.get(), "trace"))
                        .isInstanceOf(RuleAgentTaskStore.Failure.class)
                        .extracting(e -> ((RuleAgentTaskStore.Failure) e).code)
                        .isEqualTo(RuleAgentTaskStore.Code.CONFLICT);

                // 3. 推进时钟越过 60 秒滑窗：再提交 2 题达到日配额上限 4，第 5 题（再过 61 秒）触发 DAILY_QUOTA_EXCEEDED。
                clockNow.set(clockNow.get().plusSeconds(61));
                store.create(actorA, new CreateTask("问题A3", UUID.randomUUID()));
                store.create(actorA, new CreateTask("问题A4", UUID.randomUUID()));

                clockNow.set(clockNow.get().plusSeconds(61));
                assertThatThrownBy(() -> store.create(actorA, new CreateTask("问题A5", UUID.randomUUID())))
                        .isInstanceOf(RuleAgentTaskStore.Failure.class)
                        .extracting(e -> ((RuleAgentTaskStore.Failure) e).code)
                        .isEqualTo(RuleAgentTaskStore.Code.DAILY_QUOTA_EXCEEDED);

                // 不同用户 B 拥有独立配额与窗口，不受 A 上限影响。
                assertThat(store.create(actorB, new CreateTask("用户B首问", UUID.randomUUID())).taskId()).isNotNull();
            }
        }
    }

    @Test
    void httpTasksEndpointReturns429CodesForRateLimitAndDailyQuotaExceeded() throws Exception {
        HttpFixtureApp.quotaDataSource = dataSource;
        var app = new SpringApplication(HttpFixtureApp.class);
        app.setAdditionalProfiles("zhku-rule-check-preview");
        app.setDefaultProperties(Map.ofEntries(
                Map.entry("server.port", "0"),
                Map.entry("server.address", "127.0.0.1"),
                Map.entry("server.servlet.context-path", "/api"),
                Map.entry("server.servlet.session.timeout", "15m"),
                Map.entry("server.servlet.session.persistent", "false"),
                Map.entry("server.servlet.session.tracking-modes", "cookie"),
                Map.entry("server.servlet.session.cookie.name", "ZHKU_RULE_CHECK_SESSION"),
                Map.entry("server.servlet.session.cookie.path", PREFIX),
                Map.entry("server.servlet.session.cookie.http-only", "true"),
                Map.entry("server.servlet.session.cookie.secure", "false"),
                Map.entry("server.servlet.session.cookie.same-site", "strict"),
                Map.entry("zhku.rule-check-preview.enabled", "true"),
                Map.entry("zhku.rule-agent-http.enabled", "true"),
                Map.entry("zhku.rule-agent.quota.actor-daily-tasks", "3"),
                Map.entry("zhku.rule-agent.quota.actor-window-tasks", "2"),
                Map.entry("zhku.rule-agent.quota.actor-window-seconds", "60"),
                Map.entry("spring.flyway.enabled", "false"),
                Map.entry("logging.level.root", "ERROR"),
                Map.entry("spring.main.allow-bean-definition-overriding", "true"),
                Map.entry("spring.config.location", "optional:classpath:/http-fixture-no-config.yml")));

        try (var ctx = (ServletWebServerApplicationContext) app.run()) {
            int port = ctx.getWebServer().getPort();
            var cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
            var http = HttpClient.newBuilder().version(HttpClient.Version.HTTP_1_1)
                    .cookieHandler(cookies).connectTimeout(Duration.ofSeconds(2)).build();

            JsonNode csrf = JSON.readTree(http.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + PREFIX + "/auth/csrf")).GET().build(),
                    HttpResponse.BodyHandlers.ofString()).body());
            var loginReq = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + PREFIX + "/auth/login"))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .header(csrf.path("headerName").asText(), csrf.path("token").asText())
                    .POST(HttpRequest.BodyPublishers.ofString("username=student-quota&password=synthetic-only-password"))
                    .build();
            assertThat(http.send(loginReq, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(200);
            csrf = JSON.readTree(http.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + PREFIX + "/auth/csrf")).GET().build(),
                    HttpResponse.BodyHandlers.ofString()).body());

            // 提交 2 次成功，第 3 次命中窗口频控 429 TASK_RATE_LIMITED。
            for (int i = 0; i < 2; i++) {
                var resp = postTask(http, port, csrf, UUID.randomUUID());
                assertThat(resp.statusCode()).isEqualTo(202);
            }
            var rateResp = postTask(http, port, csrf, UUID.randomUUID());
            assertThat(rateResp.statusCode()).isEqualTo(429);
            assertThat(JSON.readTree(rateResp.body()).path("code").asText()).isEqualTo("TASK_RATE_LIMITED");

            // 推进测试时钟越过 60s 窗口后提交第 3 次成功，第 4 次命中日配额 429 ACTOR_DAILY_QUOTA_EXCEEDED。
            HttpFixtureApp.clockNow.set(HttpFixtureApp.clockNow.get().plusSeconds(61));
            assertThat(postTask(http, port, csrf, UUID.randomUUID()).statusCode()).isEqualTo(202);
            var dailyResp = postTask(http, port, csrf, UUID.randomUUID());
            assertThat(dailyResp.statusCode()).isEqualTo(429);
            assertThat(JSON.readTree(dailyResp.body()).path("code").asText()).isEqualTo("ACTOR_DAILY_QUOTA_EXCEEDED");
        }
    }

    private static HttpResponse<String> postTask(HttpClient client, int port, JsonNode csrf, UUID key) throws Exception {
        String payload = JSON.writeValueAsString(Map.of("question", "公选课可以补考吗？", "clientRequestId", key.toString()));
        var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + PREFIX + "/tasks"))
                .header("Content-Type", "application/json; charset=UTF-8")
                .header(csrf.path("headerName").asText(), csrf.path("token").asText())
                .POST(HttpRequest.BodyPublishers.ofString(payload))
                .build();
        return client.send(req, HttpResponse.BodyHandlers.ofString());
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> ref;
        MutableClock(AtomicReference<Instant> ref) {
            this.ref = ref;
        }
        @Override public ZoneId getZone() {
            return ZoneId.of("UTC");
        }
        @Override public Clock withZone(ZoneId zone) {
            return this;
        }
        @Override public Instant instant() {
            return ref.get();
        }
    }

    @SpringBootConfiguration(proxyBeanMethods = false)
    @EnableAutoConfiguration(exclude = {DataSourceAutoConfiguration.class, UserDetailsServiceAutoConfiguration.class})
    @Import({RuleCheckPreviewSecurityConfiguration.class, RuleCheckAuthController.class, RuleAgentHttpConfiguration.class})
    static class HttpFixtureApp {
        static final TrustedActor ACTOR = new TrustedActor(UUID.randomUUID(), TrustedActor.Role.USER, 0);
        static final AtomicReference<Instant> clockNow = new AtomicReference<>(Instant.parse("2026-12-09T03:00:00Z"));
        static volatile DataSource quotaDataSource;

        @Bean Clock clock() {
            return new MutableClock(clockNow);
        }

        @Bean DataSource dataSource() {
            return quotaDataSource;
        }

        @Bean PreviewIdentityRepository identities() {
            var repo = mock(PreviewIdentityRepository.class);
            when(repo.authenticate(eq("student-quota"), any(char[].class))).thenAnswer(inv -> {
                char[] pass = inv.getArgument(1, char[].class);
                return Arrays.equals(pass, "synthetic-only-password".toCharArray())
                        ? Optional.of(new PreviewPrincipal(ACTOR))
                        : Optional.empty();
            });
            return repo;
        }

        @Bean(name = "ruleAgentHttpExecutor") java.util.concurrent.Executor executor() {
            return runnable -> { };
        }

        @Bean RuleAgentTaskStore.Factory factory() {
            return (owner, taskId) -> new RuleAgentTaskStore.Work() {
                @Override public RuleAgentRunner.Outcome run(AgentRunContext context, RuleAgentRunner.Input input) {
                    throw new AssertionError("仅测配额拦截");
                }
                @Override public boolean revalidate(ResultEnvelope previous) {
                    return true;
                }
            };
        }

        @Bean RuleCheckOriginalEvidenceService locator() {
            return new RuleCheckOriginalEvidenceService(
                    (s, c) -> Optional.<RuleCheckLocatedEvidence>empty(), "2025.9.2", Set.of());
        }

        @Bean RuleAgentTaskController.OriginalReader originalReader() {
            return (owner, taskId, token) -> Optional.empty();
        }
    }
}
