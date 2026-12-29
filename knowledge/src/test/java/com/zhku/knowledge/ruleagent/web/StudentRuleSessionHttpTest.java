package com.zhku.knowledge.ruleagent.web;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhku.agent.agent.runtime.AgentRunContext;
import com.zhku.agent.agent.runtime.AgentRunState;
import com.zhku.knowledge.retrieval.RetrievedChunk;
import com.zhku.knowledge.ruleagent.RuleAgentContract.AnswerSource;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Claim;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Clarification;
import com.zhku.knowledge.ruleagent.RuleAgentContract.ConditionSource;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Coverage;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Evidence;
import com.zhku.knowledge.ruleagent.RuleAgentContract.EvidenceRelation;
import com.zhku.knowledge.ruleagent.RuleAgentContract.EvidenceRole;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Execution;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Issue;
import com.zhku.knowledge.ruleagent.RuleAgentContract.IssueKind;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Mode;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Read;
import com.zhku.knowledge.ruleagent.RuleAgentContract.ReasonCode;
import com.zhku.knowledge.ruleagent.RuleAgentContract.ReplayCoverage;
import com.zhku.knowledge.ruleagent.RuleAgentContract.ResultEnvelope;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Search;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Subquestion;
import com.zhku.knowledge.ruleagent.RuleAgentContract.TaskSnapshot;
import com.zhku.knowledge.ruleagent.RuleAgentContract.TaskStatus;
import com.zhku.knowledge.ruleagent.RuleAgentEvidenceTools;
import com.zhku.knowledge.ruleagent.RuleAgentRunner;
import com.zhku.knowledge.ruleagent.RuleAgentTaskStore;
import com.zhku.knowledge.rulecheck.RuleCheckApplicationService;
import com.zhku.knowledge.rulecheck.RuleCheckEvidenceSnapshot;
import com.zhku.knowledge.rulecheck.RuleCheckLocatedEvidence;
import com.zhku.knowledge.rulecheck.RuleCheckOriginalEvidenceService;
import com.zhku.knowledge.rulecheck.RuleCheckRuleTemplate;
import com.zhku.knowledge.rulecheck.RuleCheckRuntimeSettings;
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
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.time.Clock;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/** 真实 Spring Security / CSRF / Cookie / HTTP 链下验证持久化会话 CRUD、跨浏览器恢复、用户隔离与证据撤回。 */
@Timeout(90)
class StudentRuleSessionHttpTest {

    static final String P = "/api/zhku/controlled-preview/v2";
    static final ObjectMapper JSON = new ObjectMapper();
    static final TrustedActor A = new TrustedActor(UUID.randomUUID(), TrustedActor.Role.USER, 0);
    static final TrustedActor B = new TrustedActor(UUID.randomUUID(), TrustedActor.Role.USER, 0);
    static final TrustedActor ADMIN = new TrustedActor(UUID.randomUUID(), TrustedActor.Role.MAINTAINER, 0);
    static final BlockingQueue<Runnable> queue = new LinkedBlockingQueue<>();
    static final AtomicBoolean originalCurrent = new AtomicBoolean(true);
    static final UUID SOURCE = UUID.randomUUID();
    static final UUID CHUNK = UUID.randomUUID();
    static final String QUOTE = "合成条款：仅用于持久化会话接口验收。";
    static final String HASH = sha(QUOTE);

    static String sha(String value) {
        try {
            return HexFormat.of().formatHex(
                    MessageDigest.getInstance("SHA-256").digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (Exception e) {
            throw new IllegalStateException(e);
        }
    }

    @SpringBootConfiguration(proxyBeanMethods = false)
    @EnableAutoConfiguration(exclude = {DataSourceAutoConfiguration.class, UserDetailsServiceAutoConfiguration.class})
    @Import({RuleCheckPreviewSecurityConfiguration.class, RuleCheckAuthController.class, RuleAgentHttpConfiguration.class})
    static class App {
        @Bean Clock clock() { return Clock.systemUTC(); }

        @Bean PreviewIdentityRepository identities() {
            var repo = mock(PreviewIdentityRepository.class);
            for (var entry : Map.of("student-a", A, "student-b", B, "maintainer", ADMIN).entrySet()) {
                when(repo.authenticate(eq(entry.getKey()), any(char[].class))).thenAnswer(call ->
                        Arrays.equals(call.getArgument(1, char[].class), "synthetic-only-password".toCharArray())
                                ? Optional.of(new PreviewPrincipal(entry.getValue())) : Optional.empty());
            }
            return repo;
        }

        @Bean RuleAgentTaskStore.Factory factory(RuleAgentTaskToolsRegistry registry) {
            return (owner, task) -> new RuleAgentTaskStore.Work() {
                public boolean revalidate(ResultEnvelope old) {
                    return old.evidence().stream().allMatch(e -> registry.read(owner, task, e.originalToken()).isPresent());
                }

                public RuleAgentRunner.Outcome run(AgentRunContext context, RuleAgentRunner.Input input) {
                    context.start();
                    boolean waiting = input.question().equals("需要澄清") && input.userConditions().isEmpty();
                    var tools = registry.open(owner, task);
                    List<Evidence> evidence = List.of();
                    if (!waiting) {
                        var found = tools.search(owner, task, context.runId(), 1, new Search("q1", "合成条款"));
                        var read = tools.read(owner, task, context.runId(), 2,
                                new Read("q1", List.of(found.candidates().getFirst().handle())));
                        evidence = read.observation().evidence();
                    }
                    var issue = new Issue("cond", IssueKind.CLARIFICATION, ReasonCode.MISSING_CONDITION,
                            "请补充课程类别", "选择适用范围");
                    var items = List.of(new Subquestion(
                            "q1", waiting ? Coverage.NONE : Coverage.COMPLETE,
                            waiting ? List.of() : List.of(new Claim("ans", "fixture-fact", "合成确认内容", Map.of(), ConditionSource.USER_DECLARED)),
                            waiting ? List.of(issue) : List.of(),
                            waiting ? List.of(new Clarification("courseType", "请选择课程类别", List.of("PUBLIC", "PROFESSIONAL"))) : List.of()));
                    var relations = waiting ? List.<EvidenceRelation>of()
                            : List.of(new EvidenceRelation(evidence.getFirst().id(), "q1", EvidenceRole.CLAIM, "ans"));
                    var result = new ResultEnvelope(input.version(), context.runId(), "synthetic-v1", "2025.9.2",
                            items.getFirst().coverage(), items, evidence, relations);
                    var state = waiting ? AgentRunState.INCOMPLETE : AgentRunState.SUCCEEDED;
                    context.finish(state);
                    context.cleanupOnce(() -> {});
                    context.signalTermination();
                    context.publishTermination();
                    return new RuleAgentRunner.Outcome(new TaskSnapshot(3, task, UUID.randomUUID(), context.runId(),
                            input.version(), waiting ? TaskStatus.WAITING_USER : TaskStatus.RESOLVED, state, true,
                            result, waiting ? UUID.randomUUID() : null,
                            new Execution(Mode.ONLINE, 0, waiting ? 0 : 2, false,
                                    waiting ? AnswerSource.NONE : AnswerSource.VERIFIED_RULE_ONLY,
                                    ReplayCoverage.NOT_APPLICABLE)), List.of());
                }
            };
        }

        @Bean(name = "ruleAgentHttpExecutor") java.util.concurrent.Executor executor() { return queue::add; }

        @Bean RuleAgentTaskToolsRegistry registry(Clock clock) {
            return new RuleAgentTaskToolsRegistry((owner, task) -> {
                var binding = new RuleCheckRuleTemplate.EvidenceBinding(SOURCE, CHUNK, "2025.9.2", HASH, 0, QUOTE.length(), QUOTE);
                var fact = new RuleCheckRuleTemplate.Fact("fixture-fact", "合成确认内容", true, Map.of(), List.of(binding));
                var rule = new RuleCheckRuleTemplate("fixture", "2025.9.2", RuleCheckRuleTemplate.ReviewState.APPROVED,
                        "SYNTHETIC_TEST", LocalDate.of(2026, 10, 14), List.of(fact), List.of(), List.of(), List.of());
                var candidate = new RetrievedChunk(CHUNK, QUOTE, "synthetic", "synthetic", 1, "2025.9.2", HASH, SOURCE);
                return new RuleAgentEvidenceTools(owner, task, new RuleCheckRuntimeSettings("p", "c", "s", "2025.9.2", 20, 5),
                        () -> List.of(new RuleCheckApplicationService.CatalogEntry(rule, "合成范围")),
                        (q, n) -> List.of(candidate),
                        (s, c) -> Optional.of(new RuleCheckEvidenceSnapshot("current", SOURCE, CHUNK, "2025.9.2", HASH, QUOTE, originalCurrent.get())),
                        r -> {}, clock);
            }, clock, RuleAgentTaskStore.DEFAULT_LIMITS.maxTasks());
        }

        @Bean RuleCheckOriginalEvidenceService locator() {
            return new RuleCheckOriginalEvidenceService((s, c) -> Optional.of(new RuleCheckLocatedEvidence(
                    new RuleCheckEvidenceSnapshot("current", SOURCE, CHUNK, "2025.9.2", HASH, QUOTE, originalCurrent.get()),
                    "合成手册", null, "合成条款", 3, "第一章")), "2025.9.2", Set.of());
        }
    }

    private static SpringApplication application() {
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
        settings.put("logging.level.root", "ERROR");
        settings.put("spring.main.allow-bean-definition-overriding", "true");
        settings.put("spring.config.location", "optional:classpath:/http-fixture-no-config.yml");
        app.setDefaultProperties(settings);
        return app;
    }

    @Test
    void fullPersistentSessionLifecycleAcrossBrowsersIsolationAndRevocation() throws Exception {
        queue.clear();
        originalCurrent.set(true);
        try (var context = (ServletWebServerApplicationContext) application().run()) {
            int port = context.getWebServer().getPort();
            var browser1 = new Browser(port);
            var browser2 = new Browser(port);
            var studentB = new Browser(port);
            var admin = new Browser(port);
            var anon = new Browser(port);

            assertThat(anon.get("/sessions").statusCode()).isEqualTo(401);
            browser1.login("student-a");
            browser2.login("student-a");
            studentB.login("student-b");
            admin.login("maintainer");
            assertThat(admin.get("/sessions").statusCode()).isEqualTo(403);

            // 创建 7 个会话（超过旧 5 条上限），其中第 1 个绑定 RESOLVED 任务、第 2 个绑定 WAITING_USER 任务。
            String resolvedReqId = UUID.randomUUID().toString();
            var resolvedAccept = browser1.sendJson("POST", "/tasks",
                    Map.of("question", "公选课学分要求", "clientRequestId", resolvedReqId), true);
            assertThat(resolvedAccept.statusCode()).isEqualTo(202);
            JsonNode acceptedBody = JSON.readTree(resolvedAccept.body());
            // 严格 5 字段兼容旧客户端，并通过兼容响应头回传 sessionId。
            assertThat(acceptedBody.size()).isEqualTo(5);
            String headerSessionId = resolvedAccept.headers().firstValue(RuleAgentTaskController.SESSION_ID_HEADER).orElse(null);
            assertThat(headerSessionId).isNotNull();
            String resolvedTaskId = acceptedBody.path("taskId").asText();
            queue.remove().run();

            // 原请求恢复查询返回严格 5 字段与同一 X-Zhku-Session-Id；同键更换目标会话返回 409。
            var lookupResp = browser1.get("/tasks/requests/CREATE/" + resolvedReqId);
            assertThat(lookupResp.statusCode()).isEqualTo(200);
            assertThat(JSON.readTree(lookupResp.body()).size()).isEqualTo(5);
            assertThat(lookupResp.headers().firstValue(RuleAgentTaskController.SESSION_ID_HEADER)).contains(headerSessionId);
            assertThat(browser1.sendJson("POST", "/tasks",
                    Map.of("question", "公选课学分要求", "clientRequestId", resolvedReqId, "sessionId", UUID.randomUUID().toString()), true)
                    .statusCode()).isEqualTo(409);

            // 同登录原 nonce 读取 GET /tasks/{taskId} 返回真实 X-Zhku-Session-Id；换浏览器新 nonce 与异账号均 404。
            var liveSnapB1 = browser1.get("/tasks/" + resolvedTaskId);
            assertThat(liveSnapB1.statusCode()).isEqualTo(200);
            assertThat(liveSnapB1.headers().firstValue(RuleAgentTaskController.SESSION_ID_HEADER)).contains(headerSessionId);
            var liveSnapB2 = browser2.get("/tasks/" + resolvedTaskId);
            assertThat(liveSnapB2.statusCode()).isEqualTo(404);
            assertThat(liveSnapB2.headers().firstValue(RuleAgentTaskController.SESSION_ID_HEADER)).isEmpty();
            var liveSnapOther = studentB.get("/tasks/" + resolvedTaskId);
            assertThat(liveSnapOther.statusCode()).isEqualTo(404);
            assertThat(liveSnapOther.headers().firstValue(RuleAgentTaskController.SESSION_ID_HEADER)).isEmpty();

            var waitingAccept = browser1.sendJson("POST", "/tasks",
                    Map.of("question", "需要澄清", "clientRequestId", UUID.randomUUID().toString()), true);
            assertThat(waitingAccept.statusCode()).isEqualTo(202);
            queue.remove().run();

            for (int i = 1; i <= 5; i++) {
                var created = browser1.sendJson("POST", "/sessions", Map.of("title", "自定义会话 " + i), true);
                assertThat(created.statusCode()).isEqualTo(201);
            }

            // 同账号在完全独立的 browser2 上恢复全部 7 条持久化会话。
            var listB2 = browser2.get("/sessions?limit=30");
            assertThat(listB2.statusCode()).isEqualTo(200);
            JsonNode sessionsB2 = JSON.readTree(listB2.body()).path("sessions");
            assertThat(sessionsB2).hasSize(7);

            String resolvedSessionId = null;
            String waitingSessionId = null;
            for (JsonNode s : sessionsB2) {
                if ("公选课学分要求".equals(s.path("title").asText())) resolvedSessionId = s.path("sessionId").asText();
                if ("需要澄清".equals(s.path("title").asText())) waitingSessionId = s.path("sessionId").asText();
            }
            assertThat(resolvedSessionId).isNotNull();
            assertThat(waitingSessionId).isNotNull();

            // 跨浏览器读取 RESOLVED：liveResumable=false，但正文与原文引用仍可核验读取。
            var detailB2 = JSON.readTree(browser2.get("/sessions/" + resolvedSessionId).body());
            JsonNode resolvedItem = detailB2.path("items").get(0);
            assertThat(resolvedItem.path("liveResumable").asBoolean()).isFalse();
            assertThat(resolvedItem.path("evidenceState").asText()).isEqualTo("VALID");
            String origToken = resolvedItem.path("snapshot").path("result").path("evidence").get(0).path("originalToken").asText();
            assertThat(browser2.get("/sessions/" + resolvedSessionId + "/items/" + resolvedTaskId + "/originals/" + origToken).statusCode())
                    .isEqualTo(200);

            // 跨浏览器读取 WAITING_USER：不外泄 continuationToken，诚实标记 clarificationExpired。
            var waitingB2 = JSON.readTree(browser2.get("/sessions/" + waitingSessionId).body()).path("items").get(0);
            assertThat(waitingB2.path("liveResumable").asBoolean()).isFalse();
            assertThat(waitingB2.path("clarificationExpired").asBoolean()).isTrue();
            assertThat(waitingB2.path("snapshot").isNull()).isTrue();
            assertThat(waitingB2.toString()).doesNotContain("continuationToken");

            // 撤回资料后，旧回答立即失效且原文接口返回 409。
            originalCurrent.set(false);
            var invalidatedB2 = JSON.readTree(browser2.get("/sessions/" + resolvedSessionId).body()).path("items").get(0);
            assertThat(invalidatedB2.path("evidenceState").asText()).isEqualTo("INVALIDATED");
            assertThat(invalidatedB2.path("snapshot").isNull()).isTrue();
            assertThat(browser2.get("/sessions/" + resolvedSessionId + "/items/" + resolvedTaskId + "/originals/" + origToken).statusCode())
                    .isEqualTo(409);
            originalCurrent.set(true);

            // 跨账号隔离：studentB 读写改删与越权绑定全部返回 404。
            assertThat(studentB.get("/sessions").body()).contains("\"sessions\":[]");
            assertThat(studentB.get("/sessions/" + resolvedSessionId).statusCode()).isEqualTo(404);
            assertThat(studentB.sendJson("PATCH", "/sessions/" + resolvedSessionId, Map.of("title", "越权"), true).statusCode()).isEqualTo(404);
            assertThat(studentB.send("DELETE", "/sessions/" + resolvedSessionId, null, true).statusCode()).isEqualTo(404);
            assertThat(studentB.get("/sessions/" + resolvedSessionId + "/items/" + resolvedTaskId + "/originals/" + origToken).statusCode()).isEqualTo(404);
            assertThat(studentB.sendJson("POST", "/tasks",
                    Map.of("question", "越权绑定", "clientRequestId", UUID.randomUUID().toString(), "sessionId", resolvedSessionId), true).statusCode())
                    .isEqualTo(404);

            // CSRF 与内容类型保护 + 乐观锁重命名 + 硬删除。
            assertThat(browser2.sendJson("PATCH", "/sessions/" + resolvedSessionId, Map.of("title", "缺CSRF"), false).statusCode()).isEqualTo(403);
            assertThat(browser2.sendJson("PATCH", "/sessions/" + resolvedSessionId, Map.of("title", "   "), true).statusCode()).isEqualTo(400);
            var renamed = browser2.sendJson("PATCH", "/sessions/" + resolvedSessionId,
                    Map.of("title", "已归档学分规定", "expectedVersion", 0), true);
            assertThat(renamed.statusCode()).isEqualTo(200);
            assertThat(JSON.readTree(renamed.body()).path("version").asLong()).isEqualTo(1L);
            assertThat(browser1.sendJson("PATCH", "/sessions/" + resolvedSessionId,
                    Map.of("title", "过期覆盖", "expectedVersion", 0), true).statusCode()).isEqualTo(409);

            assertThat(browser2.send("DELETE", "/sessions/" + resolvedSessionId, null, false).statusCode()).isEqualTo(403);
            assertThat(browser2.send("DELETE", "/sessions/" + resolvedSessionId, null, true).statusCode()).isEqualTo(204);
            assertThat(browser2.send("DELETE", "/sessions/" + resolvedSessionId, null, true).statusCode()).isEqualTo(404);
            assertThat(browser1.get("/sessions/" + resolvedSessionId).statusCode()).isEqualTo(404);
        }
    }

    static final class Browser {
        final int port;
        final HttpClient client = HttpClient.newBuilder()
                .cookieHandler(new CookieManager(null, CookiePolicy.ACCEPT_ALL)).build();
        String headerName, token;

        Browser(int port) { this.port = port; }

        void csrf() throws Exception {
            var res = JSON.readTree(get("/auth/csrf").body());
            headerName = res.path("headerName").asText();
            token = res.path("token").asText();
        }

        void login(String username) throws Exception {
            csrf();
            var req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + P + "/auth/login"))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .header(headerName, token)
                    .POST(HttpRequest.BodyPublishers.ofString("username=" + username + "&password=synthetic-only-password"))
                    .build();
            assertThat(client.send(req, HttpResponse.BodyHandlers.ofString()).statusCode()).isEqualTo(200);
            csrf();
        }

        HttpResponse<String> get(String path) throws Exception {
            return client.send(HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + P + path)).GET().build(),
                    HttpResponse.BodyHandlers.ofString());
        }

        HttpResponse<String> sendJson(String method, String path, Object body, boolean withCsrf) throws Exception {
            return send(method, path, JSON.writeValueAsString(body), withCsrf);
        }

        HttpResponse<String> send(String method, String path, String body, boolean withCsrf) throws Exception {
            var b = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + P + path))
                    .header("Content-Type", "application/json");
            if (withCsrf) b.header(headerName, token);
            var pub = body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body);
            return client.send(b.method(method, pub).build(), HttpResponse.BodyHandlers.ofString());
        }
    }
}
