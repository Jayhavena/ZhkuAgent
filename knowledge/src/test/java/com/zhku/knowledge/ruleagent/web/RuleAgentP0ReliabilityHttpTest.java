package com.zhku.knowledge.ruleagent.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhku.agent.agent.runtime.AgentRunContext;
import com.zhku.agent.agent.runtime.AgentRunState;
import com.zhku.knowledge.retrieval.RetrievedChunk;
import com.zhku.knowledge.ruleagent.*;
import com.zhku.knowledge.rulecheck.*;
import com.zhku.knowledge.rulecheck.web.RuleCheckAuthController;
import com.zhku.knowledge.security.PreviewIdentityRepository;
import com.zhku.knowledge.security.PreviewPrincipal;
import com.zhku.knowledge.security.RuleCheckPreviewSecurityConfiguration;
import com.zhku.knowledge.security.TrustedActor;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.*;
import java.util.concurrent.*;
import java.util.concurrent.atomic.AtomicBoolean;
import javax.sql.DataSource;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.slf4j.MDC;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.core.io.ClassPathResource;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import static com.zhku.knowledge.ruleagent.RuleAgentContract.*;
import static org.assertj.core.api.Assertions.*;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * PR 1 HTTP 全链路回归：auth/csrf → register → login → POST /tasks (Idempotency-Key + X-Trace-Id)
 * → 异步虚拟线程无事务执行 → WAITING_USER → 并发澄清幂等/CAS → RESOLVED → logout。
 */
@Timeout(90)
class RuleAgentP0ReliabilityHttpTest {

    private static final String P = "/api/zhku/controlled-preview/v2";
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final UUID SOURCE = UUID.randomUUID();
    private static final UUID CHUNK = UUID.randomUUID();
    private static final String QUOTE = "合成条款：PR1全链路可靠性回归样本。";
    private static final String HASH = sha(QUOTE);

    private static final AtomicBoolean sawActiveTxDuringWork = new AtomicBoolean(false);
    private static final AtomicBoolean sawVirtualThreadDuringWork = new AtomicBoolean(false);
    private static final List<String> observedWorkTraceIds = new CopyOnWriteArrayList<>();
    private static final Map<String, RegisteredUser> users = new ConcurrentHashMap<>();
    private static volatile DriverManagerDataSource currentDb;

    private record RegisteredUser(TrustedActor actor, char[] password) { }

    @BeforeEach
    void resetState() {
        sawActiveTxDuringWork.set(false);
        sawVirtualThreadDuringWork.set(false);
        observedWorkTraceIds.clear();
        users.clear();
        String dbName = "zhku_p0_http_" + UUID.randomUUID().toString().replace("-", "");
        currentDb = new DriverManagerDataSource(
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
                .execute(currentDb);
    }

    @SpringBootConfiguration(proxyBeanMethods = false)
    @EnableAutoConfiguration(exclude = {DataSourceAutoConfiguration.class, UserDetailsServiceAutoConfiguration.class})
    @Import({
            RuleCheckPreviewSecurityConfiguration.class,
            RuleCheckAuthController.class,
            RuleAgentHttpConfiguration.class,
            RuleAgentControlledLaunchConfiguration.class
    })
    static class App {
        @Bean
        Clock clock() {
            return Clock.systemUTC();
        }

        @Bean
        DataSource dataSource() {
            return currentDb;
        }

        @Bean
        PreviewIdentityRepository identities() {
            var repo = mock(PreviewIdentityRepository.class);
            when(repo.register(anyString(), any(char[].class))).thenAnswer(inv -> {
                String login = inv.getArgument(0);
                char[] pass = ((char[]) inv.getArgument(1)).clone();
                if (users.containsKey(login)) {
                    throw new PreviewIdentityRepository.Failure(PreviewIdentityRepository.Code.LOGIN_EXISTS);
                }
                var actor = new TrustedActor(UUID.randomUUID(), TrustedActor.Role.USER, 0);
                users.put(login, new RegisteredUser(actor, pass));
                return new PreviewIdentityRepository.Account(actor.userId(), login, login, "ACTIVE", Instant.now());
            });
            when(repo.authenticate(anyString(), any(char[].class))).thenAnswer(inv -> {
                String login = inv.getArgument(0);
                char[] pass = inv.getArgument(1);
                RegisteredUser entry = users.get(login);
                if (entry != null && Arrays.equals(entry.password(), pass)) {
                    return Optional.of(new PreviewPrincipal(entry.actor()));
                }
                return Optional.empty();
            });
            return repo;
        }

        @Bean
        RuleAgentTaskToolsRegistry registry(Clock clock) {
            return new RuleAgentTaskToolsRegistry((owner, task) -> {
                var binding = new RuleCheckRuleTemplate.EvidenceBinding(SOURCE, CHUNK, "2025.9.2", HASH, 0, QUOTE.length(), QUOTE);
                var fact = new RuleCheckRuleTemplate.Fact("fixture-fact", "合成确认内容", true, Map.of(), List.of(binding));
                var rule = new RuleCheckRuleTemplate("fixture", "2025.9.2", RuleCheckRuleTemplate.ReviewState.APPROVED,
                        "SYNTHETIC_TEST", LocalDate.of(2026, 10, 14), List.of(fact), List.of(), List.of(), List.of());
                var candidate = new RetrievedChunk(CHUNK, QUOTE, "synthetic", "synthetic", 1, "2025.9.2", HASH, SOURCE);
                return new RuleAgentEvidenceTools(
                        owner, task, new RuleCheckRuntimeSettings("p", "c", "s", "2025.9.2", 20, 5),
                        () -> List.of(new RuleCheckApplicationService.CatalogEntry(rule, "合成范围")),
                        (q, n) -> List.of(candidate),
                        (s, c) -> Optional.of(new RuleCheckEvidenceSnapshot("current", SOURCE, CHUNK, "2025.9.2", HASH, QUOTE, true)),
                        r -> { }, clock);
            }, clock, RuleAgentTaskStore.DEFAULT_LIMITS.maxTasks());
        }

        @Bean(name = RuleAgentControlledLaunchConfiguration.SIMULATED_EXECUTOR_BEAN)
        RuleAgentTaskStore.Factory simulatedExecutor(RuleAgentTaskToolsRegistry registry) {
            return (owner, task) -> new RuleAgentTaskStore.Work() {
                @Override
                public boolean revalidate(ResultEnvelope old) {
                    return old.evidence().stream().allMatch(e -> registry.read(owner, task, e.originalToken()).isPresent());
                }

                @Override
                public RuleAgentRunner.Outcome run(AgentRunContext context, RuleAgentRunner.Input input) {
                    if (TransactionSynchronizationManager.isActualTransactionActive()) {
                        sawActiveTxDuringWork.set(true);
                    }
                    if (Thread.currentThread().isVirtual()) {
                        sawVirtualThreadDuringWork.set(true);
                    }
                    String trace = MDC.get(RuleAgentTraceContext.MDC_KEY);
                    if (trace != null) {
                        observedWorkTraceIds.add(trace);
                    }
                    context.start();
                    boolean waiting = input.userConditions().isEmpty();
                    var tools = registry.open(owner, task);
                    var found = tools.search(owner, task, context.runId(), 1, new Search("q1", "合成条款"));
                    var read = tools.read(owner, task, context.runId(), 2,
                            new Read("q1", List.of(found.candidates().getFirst().handle())));
                    List<Evidence> evidence = read.observation().evidence();
                    var items = List.of(new Subquestion(
                            "q1",
                            waiting ? Coverage.PARTIAL : Coverage.COMPLETE,
                            List.of(new Claim("answer", "fixture-fact", "合成确认内容", Map.of(), ConditionSource.USER_DECLARED)),
                            waiting ? List.of(new Issue("condition", IssueKind.CLARIFICATION, ReasonCode.MISSING_CONDITION, "请确认课程类别", "补充必要条件")) : List.of(),
                            waiting ? List.of(new Clarification("courseType", "课程类别？", List.of("PUBLIC", "PROFESSIONAL"))) : List.of()));
                    var relations = new ArrayList<EvidenceRelation>();
                    relations.add(new EvidenceRelation(evidence.getFirst().id(), "q1", EvidenceRole.CLAIM, "answer"));
                    if (waiting) {
                        relations.add(new EvidenceRelation(evidence.getFirst().id(), "q1", EvidenceRole.CLARIFICATION, "courseType"));
                    }
                    var result = new ResultEnvelope(input.version(), context.runId(), "simulated-http-v1", "2025.9.2",
                            items.getFirst().coverage(), items, evidence, relations);
                    var state = waiting ? AgentRunState.INCOMPLETE : AgentRunState.SUCCEEDED;
                    context.finish(state);
                    context.cleanupOnce(() -> { });
                    context.signalTermination();
                    context.publishTermination();
                    return new RuleAgentRunner.Outcome(new TaskSnapshot(
                            3, task, UUID.randomUUID(), context.runId(), input.version(),
                            waiting ? TaskStatus.WAITING_USER : TaskStatus.RESOLVED,
                            state, true, result, waiting ? UUID.randomUUID() : null,
                            new Execution(Mode.ENGINEERING_REPLAY, 0, 2, false, AnswerSource.VERIFIED_RULE_ONLY, ReplayCoverage.HIT)),
                            List.of());
                }
            };
        }

        @Bean
        RuleCheckOriginalEvidenceService locator() {
            return new RuleCheckOriginalEvidenceService(
                    (s, c) -> Optional.of(new RuleCheckLocatedEvidence(
                            new RuleCheckEvidenceSnapshot("current", SOURCE, CHUNK, "2025.9.2", HASH, QUOTE, true),
                            "合成手册", null, "合成条款", null, null)),
                    "2025.9.2",
                    Set.of());
        }
    }

    @Test
    void fullSimulatedAuthCsrfIdempotencyTraceAndLogoutChain() throws Exception {
        String previousPort = System.getProperty("server.port");
        System.setProperty("server.port", "0");
        try {
            var app = new SpringApplication(App.class);
            app.setAdditionalProfiles("zhku-rule-check-preview");
            var settings = new HashMap<String, Object>();
            settings.put("server.port", "0");
            settings.put("server.address", "127.0.0.1");
            settings.put("server.servlet.context-path", "/api");
            settings.put("server.servlet.session.timeout", "15m");
            settings.put("server.servlet.session.persistent", "false");
            settings.put("server.servlet.session.tracking-modes", "cookie");
            settings.put("server.servlet.session.cookie.name", "ZHKU_RULE_CHECK_SESSION");
            settings.put("server.servlet.session.cookie.path", P);
            settings.put("server.servlet.session.cookie.http-only", "true");
            settings.put("server.servlet.session.cookie.secure", "false");
            settings.put("server.servlet.session.cookie.same-site", "strict");
            settings.put("zhku.rule-check-preview.enabled", "true");
            settings.put("zhku.rule-agent-http.enabled", "true");
            settings.put("zhku.rule-agent-launch.enabled", "true");
            settings.put(RuleAgentControlledLaunchConfiguration.MODE_PROPERTY, RuleAgentControlledLaunchConfiguration.SIMULATED);
            settings.put("spring.flyway.enabled", "false");
            settings.put("logging.level.root", "ERROR");
            settings.put("spring.config.location", "optional:classpath:/http-fixture-no-config.yml");
            app.setDefaultProperties(settings);

            try (var context = (ServletWebServerApplicationContext) app.run()) {
                int port = context.getWebServer().getPort();
                var user = new HttpSessionUser(port);
                String loginName = "p0-student-" + UUID.randomUUID().toString().substring(0, 8);
                String password = "Synthetic-Password-12345";

                // 1. csrf -> register -> login -> refresh csrf
                user.refreshCsrf();
                var reg = user.post("/auth/register", Map.of(
                        "username", loginName, "password", password, "confirmPassword", password), true, Map.of());
                assertThat(reg.statusCode()).isEqualTo(201);
                assertThat(user.loginForm(loginName, password).statusCode()).isEqualTo(200);
                user.refreshCsrf();

                // 2. POST /tasks 携带 Idempotency-Key + X-Trace-Id（省略 clientRequestId 以验证新请求头模式）
                String createTrace = "trace-http-create-01";
                var createResp = user.post("/tasks",
                        Map.of("question", "我这门选修课没过，能不能重修？"),
                        true,
                        Map.of("Idempotency-Key", "http-create-key-001", "X-Trace-Id", createTrace));
                assertThat(createResp.statusCode()).isEqualTo(202);
                assertThat(createResp.headers().firstValue("X-Trace-Id")).hasValue(createTrace);
                JsonNode accepted = JSON.readTree(createResp.body());
                UUID taskId = UUID.fromString(accepted.path("taskId").asText());

                // 3. 轮询至 WAITING_USER，校验 schemaVersion=3 与无事务执行断言
                JsonNode waiting = awaitHttpStatus(user, taskId, "WAITING_USER");
                assertThat(RuleAgentJson.readSnapshot(waiting.toString()).schemaVersion()).isEqualTo(3);
                assertThat(sawActiveTxDuringWork.get()).isFalse();
                assertThat(sawVirtualThreadDuringWork.get()).isTrue();
                assertThat(observedWorkTraceIds).contains(createTrace);

                // 4. 并发双点相同 Idempotency-Key 提交澄清：全部返回 202 且同一 runId，绝无 500
                String msgKey = "http-msg-same-key-001";
                String msgTrace = "trace-http-msg-same-01";
                Map<String, Object> msgBody = Map.of(
                        "message", "PUBLIC",
                        "continuationToken", waiting.path("continuationToken").asText(),
                        "expectedVersion", waiting.path("version").asLong());
                List<HttpResponse<String>> sameKeyResponses = runConcurrently(4, i ->
                        user.post("/tasks/" + taskId + "/messages", msgBody, true,
                                Map.of("Idempotency-Key", msgKey, "X-Trace-Id", msgTrace)));
                assertThat(sameKeyResponses).allSatisfy(r -> assertThat(r.statusCode()).isEqualTo(202));
                assertThat(sameKeyResponses.stream().map(r -> jsonField(r, "runId")).distinct()).hasSize(1);
                assertThat(sameKeyResponses.stream().filter(r -> !jsonBool(r, "duplicate")).count()).isEqualTo(1L);
                assertThat(sameKeyResponses.stream().filter(r -> jsonBool(r, "duplicate")).count()).isEqualTo(3L);

                // 5. 轮询至 RESOLVED，校验原文入口与审计表完整轨迹
                JsonNode resolved = awaitHttpStatus(user, taskId, "RESOLVED");
                String originalToken = resolved.path("result").path("evidence").get(0).path("originalToken").asText();
                assertThat(user.get("/tasks/" + taskId + "/originals/" + originalToken).statusCode()).isEqualTo(200);
                assertThat(observedWorkTraceIds).contains(msgTrace);

                var jdbc = new JdbcTemplate(currentDb);
                List<String> eventTypes = jdbc.queryForList(
                        "SELECT event_type FROM task_audit_events WHERE task_id = ? ORDER BY created_at ASC, seq ASC",
                        String.class, taskId);
                assertThat(eventTypes).containsExactly(
                        "TASK_CREATED", "TASK_CLAIMED", "TASK_WAITING_USER",
                        "TASK_CLARIFICATION_RESUMED", "TASK_CLAIMED", "TASK_COMPLETED");
                Integer missingCorrelation = jdbc.queryForObject(
                        "SELECT count(*) FROM task_audit_events WHERE task_id = ? AND (turn_id IS NULL OR run_id IS NULL)",
                        Integer.class, taskId);
                assertThat(missingCorrelation).isZero();
                var taskObs = jdbc.queryForMap(
                        "SELECT started_at, finished_at, final_coverage FROM rule_agent_task WHERE task_id = ?",
                        taskId);
                assertThat(taskObs.get("started_at")).isNotNull();
                assertThat(taskObs.get("finished_at")).isNotNull();
                assertThat(taskObs.get("final_coverage")).isEqualTo("COMPLETE");

                // 6. 第二任务验证不同 Idempotency-Key 并发 CAS 竞争（仅 1 个 202，其余 409）与旧 clientRequestId 兼容
                String compatKey = UUID.randomUUID().toString();
                var compatResp = user.post("/tasks",
                        Map.of("question", "我这门选修课没过，能不能重修？", "clientRequestId", compatKey),
                        true, Map.of());
                assertThat(compatResp.statusCode()).isEqualTo(202);
                UUID task2 = UUID.fromString(JSON.readTree(compatResp.body()).path("taskId").asText());
                JsonNode waiting2 = awaitHttpStatus(user, task2, "WAITING_USER");
                Map<String, Object> msgBody2 = Map.of(
                        "message", "PUBLIC",
                        "continuationToken", waiting2.path("continuationToken").asText(),
                        "expectedVersion", waiting2.path("version").asLong());
                List<HttpResponse<String>> diffKeyResponses = runConcurrently(4, i ->
                        user.post("/tasks/" + task2 + "/messages", msgBody2, true,
                                Map.of("Idempotency-Key", "http-msg-diff-" + i)));
                assertThat(diffKeyResponses.stream().filter(r -> r.statusCode() == 202).count()).isEqualTo(1L);
                assertThat(diffKeyResponses.stream().filter(r -> r.statusCode() == 409).count()).isEqualTo(3L);
                awaitHttpStatus(user, task2, "RESOLVED");

                // 未知字段仍严格返回 400
                assertThat(user.post("/tasks", Map.of("question", "问题", "actorId", UUID.randomUUID()),
                        true, Map.of("Idempotency-Key", "bad-extra-field")).statusCode()).isEqualTo(400);

                // 7. logout 后旧会话不可访问任务
                assertThat(user.post("/auth/logout", null, true, Map.of()).statusCode()).isEqualTo(204);
                assertThat(user.get("/tasks/" + taskId).statusCode()).isEqualTo(401);
            }
        } finally {
            if (previousPort == null) {
                System.clearProperty("server.port");
            } else {
                System.setProperty("server.port", previousPort);
            }
        }
    }

    private static List<HttpResponse<String>> runConcurrently(
            int count, ThrowingIntFunction<HttpResponse<String>> call) throws Exception {
        var start = new CountDownLatch(1);
        var results = new CopyOnWriteArrayList<HttpResponse<String>>();
        var failures = new CopyOnWriteArrayList<Throwable>();
        try (ExecutorService pool = Executors.newFixedThreadPool(count)) {
            List<Future<?>> futures = new ArrayList<>();
            for (int i = 0; i < count; i++) {
                int index = i;
                futures.add(pool.submit(() -> {
                    try {
                        start.await();
                        results.add(call.apply(index));
                    } catch (Throwable ex) {
                        failures.add(ex);
                    }
                }));
            }
            start.countDown();
            for (Future<?> f : futures) {
                f.get(15, TimeUnit.SECONDS);
            }
        }
        assertThat(failures).isEmpty();
        return results;
    }

    private static JsonNode awaitHttpStatus(HttpSessionUser user, UUID taskId, String expectedStatus) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(10);
        JsonNode latest = null;
        while (System.nanoTime() < deadline) {
            var res = user.get("/tasks/" + taskId);
            assertThat(res.statusCode()).isEqualTo(200);
            latest = JSON.readTree(res.body());
            if (expectedStatus.equals(latest.path("taskStatus").asText())) {
                return latest;
            }
            Thread.sleep(20);
        }
        throw new AssertionError("HTTP 状态轮询超时，期望=" + expectedStatus + "，实际=" + latest);
    }

    private static String jsonField(HttpResponse<String> response, String field) {
        try {
            return JSON.readTree(response.body()).path(field).asText();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static boolean jsonBool(HttpResponse<String> response, String field) {
        try {
            return JSON.readTree(response.body()).path(field).asBoolean();
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    private static String sha(String value) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @FunctionalInterface
    private interface ThrowingIntFunction<R> {
        R apply(int index) throws Exception;
    }

    private static final class HttpSessionUser {
        final HttpClient client;
        final int port;
        JsonNode csrf;

        HttpSessionUser(int port) {
            this.port = port;
            this.client = HttpClient.newBuilder()
                    .version(HttpClient.Version.HTTP_1_1)
                    .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL))
                    .connectTimeout(Duration.ofSeconds(2))
                    .build();
        }

        void refreshCsrf() throws Exception {
            var response = get("/auth/csrf");
            assertThat(response.statusCode()).isEqualTo(200);
            csrf = JSON.readTree(response.body());
        }

        HttpResponse<String> loginForm(String username, String password) throws Exception {
            String form = "username=" + URLEncoder.encode(username, StandardCharsets.UTF_8)
                    + "&password=" + URLEncoder.encode(password, StandardCharsets.UTF_8);
            var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + P + "/auth/login"))
                    .timeout(Duration.ofSeconds(3))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .header(csrf.path("headerName").asText(), csrf.path("token").asText())
                    .POST(HttpRequest.BodyPublishers.ofString(form))
                    .build();
            return client.send(req, HttpResponse.BodyHandlers.ofString());
        }

        HttpResponse<String> get(String path) throws Exception {
            var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + P + path))
                    .timeout(Duration.ofSeconds(3))
                    .header("Accept", "application/json")
                    .GET()
                    .build();
            return client.send(req, HttpResponse.BodyHandlers.ofString());
        }

        HttpResponse<String> post(String path, Object body, boolean includeCsrf, Map<String, String> headers) throws Exception {
            String payload = body == null ? null : JSON.writeValueAsString(body);
            var builder = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + P + path))
                    .timeout(Duration.ofSeconds(3))
                    .header("Accept", "application/json");
            if (payload != null) {
                builder.header("Content-Type", "application/json; charset=UTF-8");
            }
            if (includeCsrf) {
                builder.header(csrf.path("headerName").asText(), csrf.path("token").asText());
            }
            headers.forEach(builder::header);
            var req = builder.POST(payload == null
                    ? HttpRequest.BodyPublishers.noBody()
                    : HttpRequest.BodyPublishers.ofString(payload)).build();
            return client.send(req, HttpResponse.BodyHandlers.ofString());
        }
    }
}
