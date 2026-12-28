package com.zhku.knowledge.retrieval;

import com.zhku.knowledge.testing.TestLayers;
import java.net.HttpCookie;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.sql.Connection;
import java.sql.Statement;
import java.time.Duration;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;

import static com.zhku.knowledge.retrieval.RuleCheckPreviewHttpTest.*;
import static org.assertj.core.api.Assertions.*;

/** 真实 HTTP 与临时 PostgreSQL：持久登录在正常并发、重登录、撤权、隔离、过期与真实阻塞下的行为。 */
@Timeout(120)
@Tag(TestLayers.TEMPDB)
class RuleCheckPersistentIdentityConcurrencyHttpTest {
    private static final String REMEMBER = "ZHKU_RULE_CHECK_REMEMBER";

    @Test
    void persistentLoginParallelRequestsHaveNoSpurious503() throws Exception {
        withApp(app -> {
            var account = app.accounts().get(0);
            var taskId = UUID.randomUUID();
            try (var user = new User(app.port())) {
                loginRemember(user, account);
                var status503 = new AtomicInteger();
                var waves = List.of(
                        List.of("/tasks/" + taskId, "/memory", "/skills"),
                        List.of("/memory", "/skills", "/tasks/" + taskId),
                        List.of("/skills", "/tasks/" + taskId, "/memory"),
                        List.of("/auth/me", "/auth/account", "/tasks/" + taskId),
                        List.of("/auth/me", "/auth/account", "/memory", "/skills", "/tasks/" + taskId, "/auth/me"));
                var pool = Executors.newFixedThreadPool(6);
                try {
                    for (int round = 0; round < 3; round++) {
                        // 模拟重登录场景：第二轮丢弃会话并重新以 remember-me 登录。
                        if (round == 1) {
                            user.cookies.getCookieStore().removeAll();
                            loginRemember(user, account);
                        }
                        for (var wave : waves) {
                            var ready = new CountDownLatch(wave.size());
                            var go = new CountDownLatch(1);
                            List<Future<Outcome>> futures = new ArrayList<>(wave.size());
                            for (String path : wave) {
                                futures.add(pool.submit(() -> {
                                    ready.countDown();
                                    if (!go.await(5, TimeUnit.SECONDS)) throw new AssertionError("起跑超时");
                                    var response = user.get(path);
                                    return new Outcome(path, response.statusCode(), code(response.body()));
                                }));
                            }
                            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
                            go.countDown();
                            for (var future : futures) {
                                var outcome = future.get(10, TimeUnit.SECONDS);
                                if (outcome.status() == 503) {
                                    status503.incrementAndGet();
                                    System.out.println("CONCURRENCY_503 round=" + round + " path=" + outcome.path()
                                            + " code=" + outcome.code());
                                }
                                if (outcome.path().equals("/auth/me") || outcome.path().equals("/auth/account")) {
                                    assertThat(outcome.status())
                                            .as("round=%d path=%s code=%s", round, outcome.path(), outcome.code())
                                            .isEqualTo(200);
                                } else {
                                    assertThat(outcome.status())
                                            .as("round=%d path=%s code=%s", round, outcome.path(), outcome.code())
                                            .isEqualTo(403);
                                }
                            }
                        }
                    }
                } finally {
                    pool.shutdownNow();
                    assertThat(pool.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
                }
                assertThat(status503).hasValue(0);
            }
        });
    }

    @Test
    void rememberOnlyConcurrentGetsAndColdStartHaveNoSpurious503() throws Exception {
        UUID persistedId = UUID.randomUUID();
        String persistedLogin = "cold-" + UUID.randomUUID().toString().substring(0, 12);
        String persistedPassword = "Synthetic-" + UUID.randomUUID();
        String[] tokenHolder = new String[1];
        java.util.concurrent.atomic.AtomicReference<javax.sql.DataSource> sourceRef = new java.util.concurrent.atomic.AtomicReference<>();
        var taskId = UUID.randomUUID();
        var status503 = new AtomicInteger();

        try {
            // 第一阶段：独立应用实例登录并签发长期 Cookie，随后完整关闭模拟进程冷启动。
            withApp(app -> {
                sourceRef.set(app.source());
                try (Connection c = app.source().getConnection(); var ps = c.prepareStatement(
                        "INSERT INTO preview_identity(user_id,login_name,password_hash,role,enabled,auth_revision) VALUES(?,?,?,'USER',true,0)")) {
                    ps.setObject(1, persistedId);
                    ps.setString(2, persistedLogin);
                    ps.setString(3, new org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder(10).encode(persistedPassword));
                    ps.executeUpdate();
                }
                var persistedAccount = new Account(persistedId, persistedLogin, persistedPassword, "USER");
                try (var initial = new User(app.port())) {
                    loginRemember(initial, persistedAccount);
                    tokenHolder[0] = remember(initial);
                }
            });

            // 第二阶段：新实例冷启动，每次并发请求均仅携带 remember Cookie、不含任何 HTTP session Cookie。
            withApp(app -> {
                var waves = List.of(
                        List.of("/auth/me", "/auth/account", "/memory"),
                        List.of("/auth/me", "/auth/account", "/memory", "/skills", "/tasks/" + taskId, "/auth/me"));
                var pool = Executors.newFixedThreadPool(6);
                try {
                    for (int round = 0; round < 3; round++) {
                        for (var wave : waves) {
                            var ready = new CountDownLatch(wave.size());
                            var go = new CountDownLatch(1);
                            List<Future<Outcome>> futures = new ArrayList<>(wave.size());
                            for (String path : wave) {
                                futures.add(pool.submit(() -> {
                                    // 每个并发请求使用全新 User（无 session Cookie），强制走 PersistentPreviewLogin.renewPersistent。
                                    try (var fresh = new User(app.port())) {
                                        putRemember(fresh, tokenHolder[0]);
                                        ready.countDown();
                                        if (!go.await(5, TimeUnit.SECONDS)) throw new AssertionError("起跑超时");
                                        var response = fresh.get(path);
                                        if (response.statusCode() == 200) {
                                            var json = JSON.readTree(response.body());
                                            if (path.equals("/auth/me")) {
                                                assertThat(json.path("userId").asText()).isEqualTo(persistedId.toString());
                                            } else if (path.equals("/auth/account")) {
                                                assertThat(json.path("username").asText()).isEqualTo(persistedLogin);
                                            }
                                        }
                                        return new Outcome(path, response.statusCode(), code(response.body()));
                                    }
                                }));
                            }
                            assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
                            go.countDown();
                            for (var future : futures) {
                                var outcome = future.get(10, TimeUnit.SECONDS);
                                if (outcome.status() == 503) {
                                    status503.incrementAndGet();
                                    System.out.println("RENEW_503 round=" + round + " path=" + outcome.path()
                                            + " code=" + outcome.code());
                                }
                                int expected = (outcome.path().equals("/auth/me") || outcome.path().equals("/auth/account")) ? 200 : 403;
                                assertThat(outcome.status())
                                        .as("cold-start remember-only round=%d path=%s code=%s", round, outcome.path(), outcome.code())
                                        .isEqualTo(expected);
                            }
                        }
                    }
                } finally {
                    pool.shutdownNow();
                    assertThat(pool.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
                }
                assertThat(status503).hasValue(0);
            });
        } finally {
            var ds = sourceRef.get();
            if (ds != null) {
                try (Connection c = ds.getConnection(); var ps = c.prepareStatement(
                        "DELETE FROM preview_identity WHERE user_id = ?")) {
                    ps.setObject(1, persistedId);
                    ps.executeUpdate();
                }
            }
        }
    }

    @Test
    void rememberOnlyOldTaskRecoveryDoesNotResubmit() throws Exception {
        OldTaskTestConfig.RUNS.set(0);
        var overrides = Map.of(
                "zhku.rule-agent-http.enabled", "true",
                "zhku.rule-agent-http.reaper-enabled", "false",
                "spring.main.allow-bean-definition-overriding", "true");
        withApp(OldTaskTestConfig.class, overrides, app -> {
            var account = app.accounts().get(0);
            try (var initial = new User(app.port())) {
                loginRemember(initial, account);
                String rememberToken = remember(initial);
                initial.csrf();
                String createBody = JSON.writeValueAsString(Map.of(
                        "question", "旧任务恢复验证",
                        "clientRequestId", UUID.randomUUID().toString()));
                var created = initial.encoded(PREFIX + "/tasks", "application/json; charset=UTF-8", createBody, true);
                assertThat(created.statusCode()).isEqualTo(202);
                String taskId = JSON.readTree(created.body()).path("taskId").asText();
                assertThat(UUID.fromString(taskId)).isNotNull();

                // 等待首次任务执行完成（或最多 2 秒），记录提交/执行次数基线。
                long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(2);
                while (OldTaskTestConfig.RUNS.get() < 1 && System.nanoTime() < deadline) {
                    Thread.sleep(10);
                }
                int baselineRuns = OldTaskTestConfig.RUNS.get();
                assertThat(baselineRuns).isEqualTo(1);

                // 原会话查询旧任务应为 200。
                assertThat(initial.get("/tasks/" + taskId).statusCode()).isEqualTo(200);

                // 模拟重开浏览器：仅保留 remember Cookie，无普通 HTTP session Cookie，发起 3 路并发 GET。
                var pool = Executors.newFixedThreadPool(3);
                try {
                    var ready = new CountDownLatch(3);
                    var go = new CountDownLatch(1);
                    var fTask = pool.submit(() -> {
                        try (var fresh = new User(app.port())) {
                            putRemember(fresh, rememberToken);
                            ready.countDown();
                            if (!go.await(5, TimeUnit.SECONDS)) throw new AssertionError("起跑超时");
                            return fresh.get("/tasks/" + taskId);
                        }
                    });
                    var fMe = pool.submit(() -> {
                        try (var fresh = new User(app.port())) {
                            putRemember(fresh, rememberToken);
                            ready.countDown();
                            if (!go.await(5, TimeUnit.SECONDS)) throw new AssertionError("起跑超时");
                            return fresh.get("/auth/me");
                        }
                    });
                    var fAcc = pool.submit(() -> {
                        try (var fresh = new User(app.port())) {
                            putRemember(fresh, rememberToken);
                            ready.countDown();
                            if (!go.await(5, TimeUnit.SECONDS)) throw new AssertionError("起跑超时");
                            return fresh.get("/auth/account");
                        }
                    });
                    assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
                    go.countDown();

                    var rTask = fTask.get(10, TimeUnit.SECONDS);
                    var rMe = fMe.get(10, TimeUnit.SECONDS);
                    var rAcc = fAcc.get(10, TimeUnit.SECONDS);

                    assertThat(rTask.statusCode()).isEqualTo(404);
                    assertThat(code(rTask.body())).isEqualTo("TASK_NOT_AVAILABLE");
                    assertThat(rMe.statusCode()).isEqualTo(200);
                    assertThat(JSON.readTree(rMe.body()).path("userId").asText()).isEqualTo(account.id().toString());
                    assertThat(rAcc.statusCode()).isEqualTo(200);
                    assertThat(JSON.readTree(rAcc.body()).path("username").asText()).isEqualTo(account.login());
                } finally {
                    pool.shutdownNow();
                    assertThat(pool.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
                }

                // 确认恢复并发读取未触发任何自动重提或重复执行。
                assertThat(OldTaskTestConfig.RUNS).hasValue(baselineRuns);
            }
        });
    }

    @org.springframework.context.annotation.Configuration(proxyBeanMethods = false)
    @org.springframework.context.annotation.Import(com.zhku.knowledge.ruleagent.web.RuleAgentHttpConfiguration.class)
    static class OldTaskTestConfig {
        static final AtomicInteger RUNS = new AtomicInteger();

        @org.springframework.context.annotation.Bean
        com.zhku.knowledge.ruleagent.RuleAgentTaskStore.Factory oldTaskFactory() {
            return (owner, task) -> new com.zhku.knowledge.ruleagent.RuleAgentTaskStore.Work() {
                @Override
                public boolean revalidate(com.zhku.knowledge.ruleagent.RuleAgentContract.ResultEnvelope old) {
                    return true;
                }

                @Override
                public com.zhku.knowledge.ruleagent.RuleAgentRunner.Outcome run(
                        com.zhku.agent.agent.runtime.AgentRunContext context,
                        com.zhku.knowledge.ruleagent.RuleAgentRunner.Input input) {
                    RUNS.incrementAndGet();
                    context.start();
                    var issue = new com.zhku.knowledge.ruleagent.RuleAgentContract.Issue(
                            "condition",
                            com.zhku.knowledge.ruleagent.RuleAgentContract.IssueKind.CLARIFICATION,
                            com.zhku.knowledge.ruleagent.RuleAgentContract.ReasonCode.MISSING_CONDITION,
                            "请确认课程类别",
                            "补充必要条件");
                    var sub = new com.zhku.knowledge.ruleagent.RuleAgentContract.Subquestion(
                            "q1",
                            com.zhku.knowledge.ruleagent.RuleAgentContract.Coverage.NONE,
                            List.of(),
                            List.of(issue),
                            List.of(new com.zhku.knowledge.ruleagent.RuleAgentContract.Clarification(
                                    "courseType", "课程类别？", List.of("PUBLIC", "PROFESSIONAL"))));
                    var result = new com.zhku.knowledge.ruleagent.RuleAgentContract.ResultEnvelope(
                            input.version(), context.runId(), "synthetic-http-v1", "2025.9.2",
                            com.zhku.knowledge.ruleagent.RuleAgentContract.Coverage.NONE,
                            List.of(sub), List.of(), List.of());
                    context.finish(com.zhku.agent.agent.runtime.AgentRunState.INCOMPLETE);
                    context.cleanupOnce(() -> {});
                    context.signalTermination();
                    context.publishTermination();
                    var snapshot = new com.zhku.knowledge.ruleagent.RuleAgentContract.TaskSnapshot(
                            3, task, UUID.randomUUID(), context.runId(), input.version(),
                            com.zhku.knowledge.ruleagent.RuleAgentContract.TaskStatus.WAITING_USER,
                            com.zhku.agent.agent.runtime.AgentRunState.INCOMPLETE, true, result, UUID.randomUUID(),
                            new com.zhku.knowledge.ruleagent.RuleAgentContract.Execution(
                                    com.zhku.knowledge.ruleagent.RuleAgentContract.Mode.ONLINE, 0, 0, false,
                                    com.zhku.knowledge.ruleagent.RuleAgentContract.AnswerSource.NONE,
                                    com.zhku.knowledge.ruleagent.RuleAgentContract.ReplayCoverage.NOT_APPLICABLE));
                    return new com.zhku.knowledge.ruleagent.RuleAgentRunner.Outcome(snapshot, List.of());
                }
            };
        }

        @org.springframework.context.annotation.Bean
        com.zhku.knowledge.ruleagent.web.RuleAgentTaskController.OriginalReader oldTaskOriginalReader() {
            return (owner, task, token) -> java.util.Optional.empty();
        }
    }

    @Test
    void reloginRevocationExpiredAndCrossAccountIsolationRemainIntact() throws Exception {
        withApp(app -> {
            var accountA = app.accounts().get(0);
            var accountB = app.accounts().get(1);
            try (var a1 = new User(app.port()); var a2 = new User(app.port());
                 var b1 = new User(app.port()); var replay = new User(app.port())) {
                loginRemember(a1, accountA);
                String originalToken = remember(a1);
                loginRemember(b1, accountB);

                // 跨账号并发：两个账号并发访问 /auth/me 与 /auth/account，互不串号且无 503。
                var pool = Executors.newFixedThreadPool(4);
                try {
                    var ready = new CountDownLatch(4);
                    var go = new CountDownLatch(1);
                    var faMe = pool.submit(() -> { ready.countDown(); go.await(5, TimeUnit.SECONDS); return a1.get("/auth/me"); });
                    var faAcc = pool.submit(() -> { ready.countDown(); go.await(5, TimeUnit.SECONDS); return a1.get("/auth/account"); });
                    var fbMe = pool.submit(() -> { ready.countDown(); go.await(5, TimeUnit.SECONDS); return b1.get("/auth/me"); });
                    var fbAcc = pool.submit(() -> { ready.countDown(); go.await(5, TimeUnit.SECONDS); return b1.get("/auth/account"); });
                    assertThat(ready.await(5, TimeUnit.SECONDS)).isTrue();
                    go.countDown();
                    var raMe = faMe.get(10, TimeUnit.SECONDS);
                    var raAcc = faAcc.get(10, TimeUnit.SECONDS);
                    var rbMe = fbMe.get(10, TimeUnit.SECONDS);
                    var rbAcc = fbAcc.get(10, TimeUnit.SECONDS);
                    assertThat(raMe.statusCode()).isEqualTo(200);
                    assertThat(raAcc.statusCode()).isEqualTo(200);
                    assertThat(rbMe.statusCode()).isEqualTo(200);
                    assertThat(rbAcc.statusCode()).isEqualTo(200);
                    assertThat(JSON.readTree(raMe.body()).path("userId").asText()).isEqualTo(accountA.id().toString());
                    assertThat(JSON.readTree(raAcc.body()).path("username").asText()).isEqualTo(accountA.login());
                    assertThat(JSON.readTree(rbMe.body()).path("userId").asText()).isEqualTo(accountB.id().toString());
                    assertThat(JSON.readTree(rbAcc.body()).path("username").asText()).isEqualTo(accountB.login());
                } finally {
                    pool.shutdownNow();
                    assertThat(pool.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
                }

                // 过期凭据必须返回 401 AUTH_REVOKED。
                try (Connection c = app.source().getConnection(); var ps = c.prepareStatement(
                        "UPDATE preview_persistent_login SET expires_at = clock_timestamp() - interval '1 minute' WHERE user_id = ?")) {
                    ps.setObject(1, accountA.id());
                    assertThat(ps.executeUpdate()).isEqualTo(1);
                }
                var expired = a1.get("/auth/me");
                assertThat(expired.statusCode()).isEqualTo(401);
                assertThat(code(expired.body())).isEqualTo("AUTH_REVOKED");

                // 重登录后新会话可用；退出撤销长期凭据。
                loginRemember(a2, accountA);
                String newToken = remember(a2);
                assertThat(a2.get("/auth/me").statusCode()).isEqualTo(200);
                a2.csrf();
                assertThat(a2.post("/auth/logout", "", true).statusCode()).isEqualTo(204);
                putRemember(replay, newToken);
                assertThat(replay.get("/auth/me").statusCode()).isEqualTo(401);
                putRemember(replay, originalToken);
                assertThat(replay.get("/auth/me").statusCode()).isEqualTo(401);
            }
        });
    }

    @Test
    void briefLockWaitsAndSustainedLockRejectsBoundedly() throws Exception {
        withApp(app -> {
            var account = app.accounts().get(0);
            try (var user = new User(app.port())) {
                loginRemember(user, account);

                // 短暂阻塞（约 250ms）：并发请求应等待锁释放并正常返回 200。
                try (Connection blocker = app.source().getConnection()) {
                    blocker.setAutoCommit(false);
                    try (Statement st = blocker.createStatement()) {
                        st.execute("LOCK TABLE preview_persistent_login IN ACCESS EXCLUSIVE MODE");
                        var pool = Executors.newFixedThreadPool(3);
                        try {
                            var f1 = pool.submit(() -> user.get("/auth/me"));
                            var f2 = pool.submit(() -> user.get("/auth/account"));
                            var f3 = pool.submit(() -> user.get("/auth/me"));
                            Thread.sleep(250);
                            blocker.rollback();
                            for (var f : List.of(f1, f2, f3)) {
                                var r = f.get(10, TimeUnit.SECONDS);
                                assertThat(r.statusCode()).isEqualTo(200);
                            }
                        } finally {
                            blocker.rollback();
                            pool.shutdownNow();
                            assertThat(pool.awaitTermination(5, TimeUnit.SECONDS)).isTrue();
                        }
                    }
                }

                // 持续阻塞（超过 2 秒预算）：必须有界返回 503 IDENTITY_UNAVAILABLE，不得无限等待；恢复后可正常 200。
                try (Connection blocker = app.source().getConnection()) {
                    blocker.setAutoCommit(false);
                    try (Statement st = blocker.createStatement()) {
                        st.execute("LOCK TABLE preview_persistent_login IN ACCESS EXCLUSIVE MODE");
                        long start = System.nanoTime();
                        var r = user.get("/auth/me");
                        Duration elapsed = Duration.ofNanos(System.nanoTime() - start);
                        assertThat(r.statusCode()).isEqualTo(503);
                        assertThat(code(r.body())).isEqualTo("IDENTITY_UNAVAILABLE");
                        assertThat(elapsed).isLessThan(Duration.ofSeconds(5));
                        blocker.rollback();
                    }
                }
                assertThat(user.get("/auth/me").statusCode()).isEqualTo(200);
            }
        });
    }

    private record Outcome(String path, int status, String code) {}

    private static void loginRemember(User user, Account account) throws Exception {
        user.csrf();
        String body = "username=" + URLEncoder.encode(account.login(), StandardCharsets.UTF_8)
                + "&password=" + URLEncoder.encode(account.password(), StandardCharsets.UTF_8)
                + "&remember-me=true";
        assertThat(user.post("/auth/login", body, true).statusCode()).isEqualTo(200);
    }

    private static String remember(User user) {
        return user.cookies.getCookieStore().get(URI.create("http://127.0.0.1:" + user.port + PREFIX)).stream()
                .filter(c -> REMEMBER.equals(c.getName()))
                .map(HttpCookie::getValue)
                .findFirst()
                .orElseThrow();
    }

    private static void putRemember(User user, String token) {
        var cookie = new HttpCookie(REMEMBER, token);
        cookie.setPath(PREFIX);
        cookie.setHttpOnly(true);
        user.cookies.getCookieStore().add(URI.create("http://127.0.0.1:" + user.port + PREFIX), cookie);
    }

    private static String code(String body) {
        try {
            return JSON.readTree(body).path("code").asText("");
        } catch (Exception ignored) {
            return "";
        }
    }
}
