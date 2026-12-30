package com.zhku.knowledge.controlled;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.zhku.knowledge.ZhkuDatabaseTestConfig;
import com.zhku.knowledge.retrieval.EmbeddingClient;
import com.zhku.knowledge.retrieval.structured.PgHybridRuleRetriever;
import com.zhku.knowledge.retrieval.structured.RulePassageReranker;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalPort;
import com.zhku.knowledge.retrieval.structured.StructuredHandbookIngestCli;
import com.zhku.knowledge.retrieval.structured.StructuredRuleDocument;
import com.zhku.knowledge.retrieval.structured.StructuredRuleDocument.ChunkRole;
import com.zhku.knowledge.retrieval.structured.StructuredRuleDocument.EffectiveStatus;
import com.zhku.knowledge.retrieval.structured.StructuredRuleDocument.StructuredRuleChunk;
import com.zhku.knowledge.ruleagent.RuleChatClient;
import com.zhku.knowledge.rulecheck.web.RuleCheckPreviewApplication;
import com.zhku.knowledge.rulecheck.web.RuleCheckPreviewConfiguration;
import com.zhku.knowledge.testing.TestLayers;
import java.io.File;
import java.io.IOException;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.ServerSocket;
import java.net.URI;
import java.net.URLEncoder;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.sql.Connection;
import java.sql.DriverManager;
import java.sql.Statement;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import javax.sql.DataSource;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.Timeout;
import org.junit.jupiter.api.io.TempDir;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.mock.env.MockEnvironment;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

/**
 * Deploy-S1 真实 PG16 实库端到端验收：
 * <ul>
 *   <li>Flyway V1–V34 迁移 + {@link StructuredHandbookIngestCli} 父子结构入库、幂等跳过与磁盘向量缓存复用；</li>
 *   <li>{@code PRELOADED_FULL_HANDBOOK} 全量预入库模式启动守卫、{@code PgHybridRuleRetriever} 父子回溯
 *       与 {@code /tasks/{taskId}/originals/{token}} 命中 {@code ruleAgentHybridOriginalLocator}（验证父条款由子片索引支撑时不报 EXPIRED）；</li>
 *   <li>独立子 JVM 运行 {@link ControlledPilotDockerServer}（单 PG16 同端口双库 + {@code 0.0.0.0} + {@code cookieSecure=true}
 *       + 无 stdin 阻塞 + {@code SIGTERM} 优雅退出）。</li>
 * </ul>
 */
@Tag(TestLayers.TEMPDB)
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@Timeout(value = 180, unit = TimeUnit.SECONDS)
class ControlledPilotDockerServerTempDbTest {

    private static final String PREFIX = "/api/zhku/controlled-preview/v2";
    private static final String PROFILE_ID = "zhku-handbook-2025-1024";
    private static final String DOC_FAMILY = "zhku_student_handbook_2025";
    private static final String DOC_VERSION = "2025.9.2";
    private static final String PARENT_CONTENT =
            "第二十一条 本科生修满培养方案规定学分且平均学分绩点达到 2.0 及以上者准予毕业并授予学士学位。因学业困难可申请延长修业年限，最长不超过六年。";
    private static final String CHILD_A_CONTENT =
            "本科生修满培养方案规定学分且平均学分绩点达到 2.0 及以上者准予毕业并授予学士学位。";
    private static final String CHILD_B_CONTENT =
            "因学业困难可申请延长修业年限，最长不超过六年。";
    private static final String STANDALONE_CONTENT =
            "第三十五条 学生每学期选修公共选修课原则上不超过四学分。";
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();

    private static String ruleUrl;
    private static String identityUrl;
    private static String dbPassword;
    private static HikariDataSource ruleDs;

    @TempDir
    static Path tempDir;

    @BeforeAll
    static void setUpDatabase() throws Exception {
        ruleUrl = ZhkuDatabaseTestConfig.databaseUrl();
        dbPassword = ZhkuDatabaseTestConfig.databasePassword();
        assertThat(dbPassword).as("缺少 ZHKU_DB_PASSWORD").isNotBlank();
        identityUrl = ruleUrl.replace("/zhkuagent_rulecheck_e2e", "/zhkuagent_rulecheck_identity");
        assertThat(identityUrl).isNotEqualTo(ruleUrl);

        // 模拟 deploy/postgres-init/01-init-databases.sql：在同一 PG16 端口下建独立身份库。
        try (Connection conn = DriverManager.getConnection(ruleUrl, "zhkuagent", dbPassword);
             Statement stmt = conn.createStatement()) {
            stmt.execute("CREATE DATABASE zhkuagent_rulecheck_identity");
        }

        HikariConfig cfg = new HikariConfig();
        cfg.setJdbcUrl(ruleUrl);
        cfg.setUsername("zhkuagent");
        cfg.setPassword(dbPassword);
        cfg.setMaximumPoolSize(4);
        cfg.setPoolName("deploy-s1-tempdb-probe");
        ruleDs = new HikariDataSource(cfg);
    }

    @AfterAll
    static void tearDown() {
        if (ruleDs != null) {
            ruleDs.close();
        }
    }

    @Test
    @Order(1)
    void ingestCliMigratesIngestsIdempotentlyAndReusesDiskVectorCache() throws Exception {
        Path docPath = tempDir.resolve("handbook_2025_parent_child.json");
        Path cacheDir = tempDir.resolve("vector-cache");
        String sourceSha = sha256Hex("deploy-s1-handbook-2025-fixture");

        StructuredRuleDocument document = new StructuredRuleDocument(
                StructuredRuleDocument.CURRENT_SCHEMA_VERSION,
                DOC_FAMILY,
                DOC_VERSION,
                "2025版学生手册",
                "学生手册",
                "STUDENT_HANDBOOK_RULES",
                List.of("ALL"),
                EffectiveStatus.ACTIVE,
                "2025版学生手册2025.9.2.pdf",
                sourceSha,
                "structured-parent-child-v1",
                List.of(
                        new StructuredRuleChunk(
                                "p-21", null, ChunkRole.PARENT, 0,
                                "普通本科生学籍管理规定", "第五章 毕业与学位", null, "第二十一条",
                                "普通本科生学籍管理规定 > 第五章 毕业与学位 > 第二十一条",
                                42, 42, "p.42 第二十一条", PARENT_CONTENT, sha256Hex(PARENT_CONTENT),
                                "本科生 毕业 学位 绩点 2.0 延长修业年限 六年"),
                        new StructuredRuleChunk(
                                "p-21-c1", "p-21", ChunkRole.CHILD, 1,
                                "普通本科生学籍管理规定", "第五章 毕业与学位", null, "第二十一条",
                                "普通本科生学籍管理规定 > 第五章 毕业与学位 > 第二十一条",
                                42, 42, "p.42 第二十一条", CHILD_A_CONTENT, sha256Hex(CHILD_A_CONTENT),
                                "本科生 毕业 学位 平均学分绩点 2.0"),
                        new StructuredRuleChunk(
                                "p-21-c2", "p-21", ChunkRole.CHILD, 2,
                                "普通本科生学籍管理规定", "第五章 毕业与学位", null, "第二十一条",
                                "普通本科生学籍管理规定 > 第五章 毕业与学位 > 第二十一条",
                                42, 42, "p.42 第二十一条", CHILD_B_CONTENT, sha256Hex(CHILD_B_CONTENT),
                                "学业困难 延长修业年限 六年"),
                        new StructuredRuleChunk(
                                "p-35", null, ChunkRole.PARENT, 3,
                                "普通本科生选课管理办法", "第三章 选课规则", null, "第三十五条",
                                "普通本科生选课管理办法 > 第三章 选课规则 > 第三十五条",
                                58, 58, "p.58 第三十五条", STANDALONE_CONTENT, sha256Hex(STANDALONE_CONTENT),
                                "公共选修课 每学期 四学分")));
        JSON.writerWithDefaultPrettyPrinter().writeValue(docPath.toFile(), document);

        AtomicInteger embedCalls = new AtomicInteger();
        EmbeddingClient deterministicEmbedder = deterministicEmbedder(embedCalls);
        Clock fixedClock = Clock.fixed(Instant.parse("2026-12-11T10:00:00Z"), ZoneOffset.UTC);

        // 1) 首次入库：自动执行 Flyway V1–V34，写入 4 切片（1 父 + 2 子 + 1 独立父）与 3 条叶子向量。
        StructuredHandbookIngestCli.Options firstOptions = StructuredHandbookIngestCli.parseOptions(
                new String[]{
                        "--input", docPath.toString(),
                        "--profile-id", PROFILE_ID,
                        "--expected-sha256", sourceSha,
                        "--vector-cache-dir", cacheDir.toString(),
                        "--inter-batch-delay-ms", "0"
                },
                Map.<String, String>of()::get);
        StructuredHandbookIngestCli.RunOutcome first = StructuredHandbookIngestCli.execute(
                firstOptions, ruleDs, deterministicEmbedder, fixedClock);
        assertThat(first.skipped()).isFalse();
        assertThat(first.migrationsExecuted()).isGreaterThanOrEqualTo(30);
        assertThat(first.totalChunks()).isEqualTo(4);
        assertThat(first.indexedVectors()).isEqualTo(3);
        assertThat(first.cacheMisses()).isEqualTo(3);
        assertThat(embedCalls.get()).isEqualTo(3);

        JdbcTemplate jdbc = new JdbcTemplate(ruleDs);
        Integer latestFlyway = jdbc.queryForObject(
                "SELECT max(version::integer) FROM flyway_schema_history WHERE success = TRUE AND version IS NOT NULL",
                Integer.class);
        assertThat(latestFlyway).isGreaterThanOrEqualTo(34);

        // 2) 重复执行且不加 --force：幂等跳过，零额外向量调用。
        embedCalls.set(0);
        StructuredHandbookIngestCli.RunOutcome second = StructuredHandbookIngestCli.execute(
                firstOptions, ruleDs, deterministicEmbedder, fixedClock);
        assertThat(second.skipped()).isTrue();
        assertThat(second.indexedVectors()).isEqualTo(3);
        assertThat(embedCalls.get()).isZero();

        // 3) 显式 --force 重建：100% 命中磁盘向量缓存，零额外向量 API 调用，旧源被 superseded。
        StructuredHandbookIngestCli.Options forceOptions = StructuredHandbookIngestCli.parseOptions(
                new String[]{
                        "--input", docPath.toString(),
                        "--profile-id", PROFILE_ID,
                        "--expected-sha256", sourceSha,
                        "--vector-cache-dir", cacheDir.toString(),
                        "--inter-batch-delay-ms", "0",
                        "--force"
                },
                Map.<String, String>of()::get);
        StructuredHandbookIngestCli.RunOutcome third = StructuredHandbookIngestCli.execute(
                forceOptions, ruleDs, deterministicEmbedder, fixedClock);
        assertThat(third.skipped()).isFalse();
        assertThat(third.indexedVectors()).isEqualTo(3);
        assertThat(third.supersededSources()).isEqualTo(1);
        assertThat(third.cacheHits()).isEqualTo(3);
        assertThat(third.cacheMisses()).isZero();
        assertThat(embedCalls.get()).isZero();
    }

    @Test
    @Order(2)
    void preloadedFullHandbookServesHybridOriginalForParentChunkBackedByIndexedChild() throws Exception {
        // 先验证启动向量守卫对缺失 profile / 向量不足均快速失败。
        MockEnvironment missingProfile = new MockEnvironment()
                .withProperty("zhku.rule-agent.online.profile-id", "missing-profile-1024");
        assertThatThrownBy(() -> RuleCheckPreviewConfiguration.verifyPreloadedHandbookProfile(ruleDs, missingProfile))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("未在册");

        MockEnvironment tooHighMin = new MockEnvironment()
                .withProperty("zhku.rule-agent.online.profile-id", PROFILE_ID)
                .withProperty(RuleCheckPreviewConfiguration.MIN_INDEXED_VECTORS_PROPERTY, "999");
        assertThatThrownBy(() -> RuleCheckPreviewConfiguration.verifyPreloadedHandbookProfile(ruleDs, tooHighMin))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("有效 1024 维向量不足");

        int port = findFreePort();
        SpringApplication app = new SpringApplication(RuleCheckPreviewApplication.class, DeterministicOnlineStubs.class);
        app.setAdditionalProfiles("zhku-rule-check-preview");
        app.addInitializers(ctx -> RuleCheckPreviewConfiguration.validateEnvironment(ctx.getEnvironment()));
        app.setRegisterShutdownHook(false);

        String[] args = new String[]{
                "--server.address=127.0.0.1",
                "--server.port=" + port,
                "--server.servlet.session.cookie.secure=false",
                "--spring.main.banner-mode=off",
                "--zhku.db.url=" + ruleUrl,
                "--zhku.db.username=zhkuagent",
                "--zhku.rule-check-preview.enabled=true",
                "--zhku.rule-check-preview.initialize=true",
                "--zhku.rule-check-preview.container-deployment=true",
                "--zhku.rule-check-preview.catalogue-mode=" + RuleCheckPreviewConfiguration.CATALOGUE_MODE_PRELOADED_FULL_HANDBOOK,
                "--zhku.rule-check-preview.persistent-identity.enabled=false",
                "--zhku.rule-check-preview.profile-id=" + PROFILE_ID,
                "--zhku.rule-check-preview.chunking-version=structured-parent-child-v1",
                "--zhku.rule-check-preview.required-scope=STUDENT_HANDBOOK_RULES",
                "--zhku.rule-check-preview.reference-revision=" + DOC_VERSION,
                "--zhku.rule-check-preview.candidate-limit=32",
                "--zhku.rule-check-preview.result-limit=8",
                "--zhku.persistent-student.enabled=true",
                "--zhku.rule-agent-http.enabled=true",
                "--zhku.rule-agent-launch.enabled=true",
                "--zhku.rule-agent-launch.executor=ONLINE",
                "--zhku.rule-agent-http.online-enabled=true",
                "--zhku.rule-agent-http.reviewed-tools-enabled=false",
                "--zhku.rule-agent.online.pipeline-mode=hybrid",
                "--zhku.rule-agent.online.profile-id=" + PROFILE_ID,
                "--zhku.rule-agent.online.min-indexed-vectors=3",
                "--zhku.rule-agent.quota.daily-provider-calls=100",
                "--zhku.rule-agent.online.call-allowance=100",
                "--zhku.rule-agent.quota.actor-daily-tasks=20",
                "--zhku.rule-agent.quota.actor-window-tasks=10",
                "--zhku.rule-agent.quota.actor-window-seconds=60"
        };

        try (ServletWebServerApplicationContext context = (ServletWebServerApplicationContext) app.run(args)) {
            // 核心验证 1：旧单范围原文定位器未抢占，真实生效的是 ruleAgentHybridOriginalLocator。
            assertThat(context.containsBean("ruleAgentHybridOriginalLocator")).isTrue();
            assertThat(context.containsBean("ruleCheckOriginalEvidenceService")).isFalse();
            assertThat(context.containsBean("persistentStudentAssets")).isFalse();
            var profileStatus = context.getBean(RuleCheckPreviewConfiguration.PreloadedHandbookProfileStatus.class);
            assertThat(profileStatus.profileId()).isEqualTo(PROFILE_ID);
            assertThat(profileStatus.activeIndexedVectors()).isEqualTo(3L);

            try (HttpSessionClient client = new HttpSessionClient(port)) {
                String username = "pilot-s1-" + UUID.randomUUID().toString().substring(0, 8);
                String secret = "PilotS1-Pass-" + UUID.randomUUID().toString().substring(0, 8);
                client.refreshCsrf();
                HttpResponse<String> register = client.postJson(
                        "/auth/register",
                        JSON.writeValueAsString(Map.of("username", username, "password", secret, "confirmPassword", secret)));
                assertThat(register.statusCode()).isEqualTo(201);

                HttpResponse<String> login = client.postForm(
                        "/auth/login",
                        "username=" + URLEncoder.encode(username, StandardCharsets.UTF_8)
                                + "&password=" + URLEncoder.encode(secret, StandardCharsets.UTF_8));
                assertThat(login.statusCode()).isEqualTo(200);
                client.refreshCsrf();

                assertThat(JSON.readTree(client.get("/skills").body()).path("skills").size()).isGreaterThanOrEqualTo(2);
                assertThat(JSON.readTree(client.get("/memory").body()).path("detail").asText()).isEqualTo("BRIEF");
                String memory = JSON.writeValueAsString(Map.of("cohort", "2025", "educationLevel", "UPGRADE", "detail", "DETAILED"));
                assertThat(client.writeMemory("PUT", memory, false).statusCode()).isEqualTo(403);
                assertThat(client.writeMemory("PUT", "{\"detail\":\"BRIEF\",\"userId\":\"other\"}", true).statusCode()).isEqualTo(400);
                assertThat(client.writeMemory("PUT", memory, true).statusCode()).isEqualTo(200);
                try (var second = new HttpSessionClient(port)) {
                    assertThat(second.get("/memory").statusCode()).isEqualTo(401);
                    second.refreshCsrf();
                    String other = "other-" + UUID.randomUUID().toString().substring(0, 8);
                    assertThat(second.postJson("/auth/register", JSON.writeValueAsString(Map.of(
                            "username", other, "password", secret, "confirmPassword", secret))).statusCode()).isEqualTo(201);
                    assertThat(second.postForm("/auth/login", "username=" + other + "&password=" + secret).statusCode()).isEqualTo(200);
                    assertThat(JSON.readTree(second.get("/memory").body()).path("cohort").isNull()).isTrue();
                }
                try (var fresh = new HttpSessionClient(port)) {
                    fresh.refreshCsrf();
                    assertThat(fresh.postForm("/auth/login", "username=" + username + "&password=" + secret).statusCode()).isEqualTo(200);
                    fresh.refreshCsrf();
                    assertThat(JSON.readTree(fresh.get("/memory").body())).isEqualTo(JSON.readTree(memory));
                    assertThat(fresh.writeMemory("DELETE", "", true).statusCode()).isEqualTo(200);
                }
                assertThat(JSON.readTree(client.get("/memory").body()).path("cohort").isNull()).isTrue();

                // 另一会话已清空资料，迟到的确认不能恢复旧字段；重新读取后仍可显式确认。
                var stale = client.writeMemory("PUT", JSON.writeValueAsString(Map.of(
                        "cohort", "2026", "detail", "DETAILED", "expected", JSON.readTree(memory))), true);
                assertThat(stale.statusCode()).isEqualTo(409);
                assertThat(JSON.readTree(stale.body()).path("code").asText()).isEqualTo("MEMORY_CONFLICT");
                var cleared = JSON.readTree(client.get("/memory").body());
                assertThat(cleared.path("cohort").isNull()).isTrue();
                assertThat(cleared.path("detail").asText()).isEqualTo("BRIEF");
                assertThat(client.writeMemory("PUT", JSON.writeValueAsString(Map.of(
                        "cohort", "2026", "detail", "BRIEF", "expected", cleared)), true).statusCode()).isEqualTo(200);
                assertThat(client.writeMemory("DELETE", "", true).statusCode()).isEqualTo(200);

                // 锁定路由仍必须保持 403 denyAll。
                assertThat(client.get("/tasks/runtime").statusCode()).isEqualTo(403);
                assertThat(client.postJson("/rule-check", "{\"question\":\"毕业学分\"}").statusCode()).isEqualTo(403);

                // 创建真实混合检索任务：命中子片 p-21-c1 并回溯到未直接索引的父条款 p-21。
                HttpResponse<String> created = client.postJson(
                        "/tasks",
                        JSON.writeValueAsString(Map.of(
                                "question", "本科生毕业和授予学士学位要求平均学分绩点达到多少？",
                                "clientRequestId", UUID.randomUUID().toString())));
                assertThat(created.statusCode()).isEqualTo(202);
                String taskId = JSON.readTree(created.body()).path("taskId").asText();

                JsonNode resolved = awaitTerminalTask(client, taskId);
                assertThat(resolved.path("taskStatus").asText()).isEqualTo("RESOLVED");
                JsonNode evidence = resolved.path("result").path("evidence");
                assertThat(evidence.isArray() && !evidence.isEmpty()).isTrue();
                String originalToken = evidence.get(0).path("originalToken").asText();
                assertThat(originalToken).isNotBlank();

                // 核心验证 2：查看父条款原文必须命中 ruleAgentHybridOriginalLocator 返回 200（不再报 EXPIRED）。
                HttpResponse<String> originalResp = client.get("/tasks/" + taskId + "/originals/" + originalToken);
                assertThat(originalResp.statusCode())
                        .as("父条款由已索引子片支撑时 /originals/{token} 必须返回 200 而非 EXPIRED: %s", originalResp.body())
                        .isEqualTo(200);
                JsonNode original = JSON.readTree(originalResp.body());
                assertThat(original.path("title").asText()).isEqualTo("2025版学生手册");
                assertThat(original.path("sourceLocator").asText()).isEqualTo("第二十一条");
                assertThat(original.path("recordedPageNumber").asInt()).isEqualTo(42);
                assertThat(original.path("contextText").asText()).contains("平均学分绩点达到 2.0");

                String contextPath = "/tasks/" + taskId + "/context";
                assertThat(client.get(contextPath).statusCode()).isEqualTo(200);
                var followUp = JSON.writeValueAsString(Map.of("question", "我是本科生，平均学分绩点要求是多少？",
                        "skill", "off", "parentTaskId", taskId, "clientRequestId", UUID.randomUUID().toString()));
                var next = client.postJson("/tasks", followUp);
                assertThat(next.statusCode()).isEqualTo(202);
                String nextId = JSON.readTree(next.body()).path("taskId").asText();
                assertThat(awaitTerminalTask(client, nextId).path("taskStatus").asText()).isEqualTo("RESOLVED");
                var projection = JSON.readTree(client.get("/tasks/" + nextId + "/context").body());
                assertThat(projection.path("parentTaskId").asText()).isEqualTo(taskId);
                assertThat(projection.path("suggestions").path("educationLevel").asText()).isEqualTo("UNDERGRADUATE");
                assertThat(projection.has("question")).isFalse();
                assertThat(JSON.readTree(client.get("/memory").body()).path("educationLevel").isNull()).isTrue();
                assertThat(client.postJson("/tasks", followUp.replace(taskId, "invalid")).statusCode()).isEqualTo(400);
                // 用真实任务、授权、检索、审计回读验证工具循环。只有一条父条款，重复召回不算新增。
                var calls = context.getBean(DeterministicOnlineStubs.class).calls;
                calls.clear();
                var loop = client.postJson("/tasks", JSON.writeValueAsString(Map.of(
                        "question", "本科生公选课学分不足会影响毕业吗？", "skill", "auto",
                        "clientRequestId", UUID.randomUUID().toString())));
                assertThat(loop.statusCode()).isEqualTo(202);
                var loopId = JSON.readTree(loop.body()).path("taskId").asText();
                var done = awaitTerminalTask(client, loopId);
                assertThat(done.path("taskStatus").asText()).isEqualTo("RESOLVED");
                // 公选课学分已被覆盖，毕业学分补查后无剩余候选，不再请求模型决定 finish。
                assertThat(calls).containsExactly("plan", "answer");
                assertThat(done.path("execution").path("modelAttemptCount").asInt()).isEqualTo(calls.size());
                var audit = new JdbcTemplate(ruleDs).queryForMap("""
                        SELECT detail_json::jsonb->>'skill_loop_stop' AS stop,
                               detail_json::jsonb->>'skill_plan_attempts' AS attempts
                        FROM task_audit_events
                        WHERE task_id = ? AND detail_json::jsonb->>'skill_loop_stop' IS NOT NULL
                        """, UUID.fromString(loopId));
                assertThat(audit).containsEntry("stop", "EVIDENCE_SUFFICIENT").containsEntry("attempts", "1");
                String path = "/tasks/" + loopId + "/context";
                assertThat(JSON.readTree(client.get(path).body()).has("checks")).isFalse();
                var checked = JSON.readTree(client.get(path + "?includeChecks=true").body());
                assertThat(checked.path("checks")).isEqualTo(JSON.readTree("""
                        [{"tool":"graduation-credits","status":"NO_NEW_EVIDENCE"}]
                        """));
                // 同账号重新登录可读取账号资料，任务的访问和引用仍严格绑定创建会话。
                try (var fresh = new HttpSessionClient(port)) {
                    assertThat(fresh.get(contextPath).statusCode()).isEqualTo(401);
                    fresh.refreshCsrf();
                    assertThat(fresh.postForm("/auth/login", "username=" + username + "&password=" + secret).statusCode()).isEqualTo(200);
                    fresh.refreshCsrf();
                    assertThat(fresh.get(contextPath).statusCode()).isEqualTo(404);
                    assertThat(fresh.get(path + "?includeChecks=true").statusCode()).isEqualTo(404);
                    assertThat(fresh.postJson("/tasks", followUp).statusCode()).isEqualTo(404);
                }
            }
        }
    }

    @Test
    @Order(3)
    void dockerServerStartsOnDualDatabaseSamePortWithoutStdinAndExitsGracefullyOnSigterm() throws Exception {
        int port = findFreePort();
        String javaBin = Path.of(System.getProperty("java.home"), "bin", "java").toString();
        String classpath = System.getProperty("java.class.path");

        Path serverLog = tempDir.resolve("docker-server.log");
        Files.deleteIfExists(serverLog);
        ProcessBuilder pb = new ProcessBuilder(
                javaBin,
                "-Dfile.encoding=UTF-8",
                "-cp", classpath,
                ControlledPilotDockerServer.class.getName());
        pb.redirectErrorStream(true);
        pb.redirectOutput(serverLog.toFile());
        // 显式关闭标准输入（等同容器无 TTY 运行），验证绝不因等待 stdin STOP 而提前退出或阻塞。
        pb.redirectInput(ProcessBuilder.Redirect.from(new File("/dev/null")));

        Map<String, String> env = pb.environment();
        env.put("ZHKU_SERVER_ADDRESS", "0.0.0.0");
        env.put("ZHKU_RULECHECK_PORT", String.valueOf(port));
        env.put("ZHKU_COOKIE_SECURE", "true");
        env.put("ZHKU_DB_URL", ruleUrl);
        env.put("ZHKU_DB_USERNAME", "zhkuagent");
        env.put("ZHKU_DB_USER", "zhkuagent");
        env.put("ZHKU_DB_PASSWORD", dbPassword);
        env.put("ZHKU_RULECHECK_IDENTITY_DB_ENABLED", "true");
        env.put("ZHKU_RULECHECK_IDENTITY_DB_URL", identityUrl);
        env.put("ZHKU_RULECHECK_IDENTITY_DB_USER", "zhkuagent");
        env.put("ZHKU_RULECHECK_IDENTITY_DB_PASSWORD", dbPassword);
        // 仅用于满足启动凭据存在性校验；本用例只访问 /auth/csrf 与 denyAll 路由，零公网外调。
        env.put("DASHSCOPE_API_KEY", "sk-offline-startup-verification-only");
        env.put("ZHKU_RULE_AGENT_ONLINE_PROFILE_ID", PROFILE_ID);
        env.put("ZHKU_RULE_AGENT_MIN_INDEXED_VECTORS", "3");
        env.put("ZHKU_RULE_AGENT_CALL_ALLOWANCE", "500");
        env.put("ZHKU_RULE_AGENT_ACTOR_DAILY_TASKS", "20");
        env.put("ZHKU_RULE_AGENT_ACTOR_WINDOW_TASKS", "6");
        env.put("ZHKU_RULE_AGENT_ACTOR_WINDOW_SECONDS", "60");

        Process process = pb.start();
        try {
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(45);
            String readyLine = null;
            while (System.nanoTime() < deadline) {
                if (Files.exists(serverLog)) {
                    readyLine = Files.readAllLines(serverLog, StandardCharsets.UTF_8).stream()
                            .filter(l -> l.contains("CONTROLLED_PILOT_SERVER_READY"))
                            .findFirst()
                            .orElse(null);
                    if (readyLine != null) {
                        break;
                    }
                }
                if (!process.isAlive()) {
                    String content = Files.exists(serverLog) ? Files.readString(serverLog, StandardCharsets.UTF_8) : "";
                    throw new AssertionError("ControlledPilotDockerServer 提前退出，日志: " + content);
                }
                Thread.sleep(100);
            }
            assertThat(readyLine)
                    .as("未在 45s 内看到 READY 日志，当前输出: %s",
                            Files.exists(serverLog) ? Files.readString(serverLog, StandardCharsets.UTF_8) : "")
                    .isNotNull()
                    .contains("mode=PRELOADED_FULL_HANDBOOK")
                    .contains("profile=" + PROFILE_ID)
                    .contains("vectors=3")
                    .contains("address=0.0.0.0");

            // 验证 /auth/csrf 可达且 Set-Cookie 在 ZHKU_COOKIE_SECURE=true 下带 Secure。
            try (HttpClient http = HttpClient.newBuilder().connectTimeout(Duration.ofSeconds(5)).build()) {
                HttpResponse<String> csrf = http.send(
                        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + PREFIX + "/auth/csrf"))
                                .timeout(Duration.ofSeconds(5)).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertThat(csrf.statusCode()).isEqualTo(200);
                assertThat(JSON.readTree(csrf.body()).path("token").asText()).isNotBlank();
                assertThat(csrf.headers().allValues("Set-Cookie"))
                        .anySatisfy(cookie -> assertThat(cookie).contains("ZHKU_RULE_CHECK_SESSION").contains("Secure"));

                // 验证旧 /tasks/runtime 与 /rule-check 在容器模式下依旧拒绝访问（未登录返回 401，已登录返回 403）。
                HttpResponse<String> runtime = http.send(
                        HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + PREFIX + "/tasks/runtime"))
                                .timeout(Duration.ofSeconds(5)).GET().build(),
                        HttpResponse.BodyHandlers.ofString());
                assertThat(runtime.statusCode()).isIn(401, 403);
            }

            // 验证独立身份库已由 Flyway 建表，且与规章库同端口隔离。
            try (Connection idConn = DriverManager.getConnection(identityUrl, "zhkuagent", dbPassword);
                 var ps = idConn.prepareStatement(
                         "SELECT count(*) FROM information_schema.tables WHERE table_name IN ('preview_identity','student_memory')");
                 var rs = ps.executeQuery()) {
                assertThat(rs.next()).isTrue();
                assertThat(rs.getInt(1)).isEqualTo(2);
            }

            // 发送 SIGTERM（与 docker stop 相同信号）并验证优雅排空退出日志。
            process.toHandle().destroy();
            boolean exited = process.waitFor(20, TimeUnit.SECONDS);
            String fullLog = Files.readString(serverLog, StandardCharsets.UTF_8);
            assertThat(exited).as("收到 SIGTERM 后未在 20s 内优雅退出，日志: %s", fullLog).isTrue();
            assertThat(fullLog).contains("CONTROLLED_PILOT_SERVER_STOPPED");
        } finally {
            if (process.isAlive()) {
                process.destroyForcibly();
                process.waitFor(5, TimeUnit.SECONDS);
            }
        }
    }

    /**
     * 仅替换外部模型网络端点的轻量配置：保留真实 {@link PgHybridRuleRetriever}、真实 PG16 与全部生产安全/原文定位器 Bean。
     */
    @Configuration(proxyBeanMethods = false)
    static class DeterministicOnlineStubs {
        final List<String> calls = new java.util.concurrent.CopyOnWriteArrayList<>();

        @Bean
        RuleRetrievalPort ruleRetrievalPort(DataSource dataSource) {
            EmbeddingClient embedder = deterministicEmbedder(new AtomicInteger());
            RulePassageReranker fixedReranker = (query, candidates, topN, traceId) -> {
                List<com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.RulePassage> scored = new ArrayList<>();
                for (int i = 0; i < Math.min(topN, candidates.size()); i++) {
                    scored.add(candidates.get(i).withRerankScore(0.95 - i * 0.05));
                }
                return new RulePassageReranker.RerankOutcome(scored, true, false, null);
            };
            return new PgHybridRuleRetriever(dataSource, PROFILE_ID, embedder, fixedReranker);
        }

        @Bean
        RuleChatClient ruleChatClient() {
            return new RuleChatClient() {
                @Override
                public ChatResponse complete(ChatRequest request) {
                    boolean planning = request.systemPrompt().contains("补查调度器");
                    calls.add(planning ? "plan" : "answer");
                    if (planning) {
                        String action = request.userPrompt().contains("NO_NEW_EVIDENCE")
                                ? "{\"action\":\"finish\"}"
                                : "{\"action\":\"search\",\"tool\":\"graduation-credits\"}";
                        return new ChatResponse(action, model(), new TokenUsage(30, 10, 40), 1L, "stop");
                    }
                    return new ChatResponse(
                            """
                            {
                              "decision":"ANSWER",
                              "claims":[{
                                "statement":"本科生修满培养方案规定学分且平均学分绩点达到 2.0 及以上者准予毕业并授予学士学位。",
                                "spanIds":["P1-S1"]
                              }],
                              "unaddressed_gaps":[]
                            }
                            """,
                            "deterministic-test-chat",
                            new TokenUsage(120, 48, 168),
                            15L,
                            "stop");
                }

                @Override
                public String model() {
                    return "deterministic-test-chat";
                }
            };
        }
    }

    private static EmbeddingClient deterministicEmbedder(AtomicInteger counter) {
        return new EmbeddingClient() {
            @Override
            public float[] embed(String text) {
                counter.incrementAndGet();
                float[] v = new float[1024];
                if (text != null && (text.contains("毕业") || text.contains("绩点") || text.contains("学位") || text.contains("修业年限"))) {
                    v[0] = 0.95f;
                    v[1] = 0.31f;
                } else {
                    v[2] = 0.95f;
                    v[3] = 0.31f;
                }
                return v;
            }

            @Override
            public int dimensions() {
                return 1024;
            }
        };
    }

    private static JsonNode awaitTerminalTask(HttpSessionClient client, String taskId) throws Exception {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(15);
        while (System.nanoTime() < deadline) {
            HttpResponse<String> resp = client.get("/tasks/" + taskId);
            assertThat(resp.statusCode()).isEqualTo(200);
            JsonNode snap = JSON.readTree(resp.body());
            String status = snap.path("taskStatus").asText();
            if (!"QUEUED".equals(status) && !"ACTIVE".equals(status) && !"RUNNING".equals(status)) {
                return snap;
            }
            Thread.sleep(100);
        }
        throw new AssertionError("任务在 15s 内未进入终态: " + taskId);
    }

    private static int findFreePort() throws IOException {
        try (ServerSocket socket = new ServerSocket(0)) {
            socket.setReuseAddress(true);
            return socket.getLocalPort();
        }
    }

    private static String sha256Hex(String text) throws Exception {
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        return HexFormat.of().formatHex(md.digest(text.getBytes(StandardCharsets.UTF_8)));
    }

    private static final class HttpSessionClient implements AutoCloseable {
        private final int port;
        private final HttpClient client;
        private String csrfToken = "";

        HttpSessionClient(int port) {
            this.port = port;
            CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
            this.client = HttpClient.newBuilder()
                    .cookieHandler(cookies)
                    .connectTimeout(Duration.ofSeconds(5))
                    .build();
        }

        void refreshCsrf() throws Exception {
            HttpResponse<String> resp = get("/auth/csrf");
            assertThat(resp.statusCode()).isEqualTo(200);
            csrfToken = JSON.readTree(resp.body()).path("token").asText();
            assertThat(csrfToken).isNotBlank();
        }

        HttpResponse<String> get(String path) throws Exception {
            return client.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + PREFIX + path))
                            .timeout(Duration.ofSeconds(5))
                            .GET()
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
        }

        HttpResponse<String> postJson(String path, String json) throws Exception {
            return client.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + PREFIX + path))
                            .timeout(Duration.ofSeconds(5))
                            .header("Content-Type", "application/json; charset=UTF-8")
                            .header("X-CSRF-TOKEN", csrfToken)
                            .POST(HttpRequest.BodyPublishers.ofString(json))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
        }

        HttpResponse<String> writeMemory(String method, String json, boolean csrf) throws Exception {
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + PREFIX + "/memory"))
                    .timeout(Duration.ofSeconds(5)).header("Content-Type", "application/json")
                    .method(method, HttpRequest.BodyPublishers.ofString(json));
            if (csrf) request.header("X-CSRF-TOKEN", csrfToken);
            return client.send(request.build(), HttpResponse.BodyHandlers.ofString());
        }

        HttpResponse<String> postForm(String path, String form) throws Exception {
            return client.send(
                    HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + PREFIX + path))
                            .timeout(Duration.ofSeconds(5))
                            .header("Content-Type", "application/x-www-form-urlencoded")
                            .header("X-CSRF-TOKEN", csrfToken)
                            .POST(HttpRequest.BodyPublishers.ofString(form))
                            .build(),
                    HttpResponse.BodyHandlers.ofString());
        }

        @Override
        public void close() {
            client.close();
        }
    }
}
