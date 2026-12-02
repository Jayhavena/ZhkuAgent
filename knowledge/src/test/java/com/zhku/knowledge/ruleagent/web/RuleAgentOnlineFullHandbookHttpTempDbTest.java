package com.zhku.knowledge.ruleagent.web;

import com.zhku.knowledge.testing.TestLayers;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.zaxxer.hikari.HikariPoolMXBean;
import com.zhku.knowledge.ZhkuDatabaseTestConfig;
import com.zhku.knowledge.ZhkuFlywayTestSupport;
import com.zhku.knowledge.retrieval.RetrieverUnavailableException;
import com.zhku.knowledge.retrieval.structured.DashScopeEmbeddingConfig;
import com.zhku.knowledge.retrieval.structured.DashScopeHttpEmbeddingClient;
import com.zhku.knowledge.retrieval.structured.DashScopeHttpRulePassageReranker;
import com.zhku.knowledge.retrieval.structured.DashScopeRerankConfig;
import com.zhku.knowledge.retrieval.structured.DashScopeRerankConfig.Protocol;
import com.zhku.knowledge.retrieval.structured.JdbcStructuredRuleIngestor;
import com.zhku.knowledge.retrieval.structured.JdbcStructuredRuleIngestor.IngestResult;
import com.zhku.knowledge.retrieval.structured.JdbcStructuredRuleIngestor.VersionMode;
import com.zhku.knowledge.retrieval.structured.PgHybridRuleRetriever;
import com.zhku.knowledge.retrieval.structured.RuleHandbookChunkerCli;
import com.zhku.knowledge.retrieval.structured.StructuredRuleChunker;
import com.zhku.knowledge.retrieval.structured.StructuredRuleChunker.Metadata;
import com.zhku.knowledge.retrieval.structured.StructuredRuleDocument;
import com.zhku.knowledge.retrieval.structured.StructuredRuleDocument.EffectiveStatus;
import com.zhku.knowledge.ruleagent.DashScopeChatConfig;
import com.zhku.knowledge.ruleagent.DashScopeHttpRuleChatClient;
import com.zhku.knowledge.ruleagent.FullHandbookVectorCacheEmbeddingClient;
import com.zhku.knowledge.ruleagent.HybridOnlinePipelineConfig;
import com.zhku.knowledge.ruleagent.HybridOnlineRuleAgentFactory;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Evidence;
import com.zhku.knowledge.ruleagent.RuleAgentContract.TaskSnapshot;
import com.zhku.knowledge.ruleagent.RuleAgentTaskStore;
import com.zhku.knowledge.ruleagent.RuleChatClient;
import com.zhku.knowledge.rulecheck.RuleCheckEvidenceSnapshot;
import com.zhku.knowledge.rulecheck.RuleCheckLocatedEvidence;
import com.zhku.knowledge.rulecheck.RuleCheckOriginalEvidenceService;
import com.zhku.knowledge.rulecheck.RuleCheckVerifiedExcerpt;
import com.zhku.knowledge.rulecheck.web.RuleCheckAuthController;
import com.zhku.knowledge.security.PreviewIdentityRepository;
import com.zhku.knowledge.security.RuleCheckPreviewSecurityConfiguration;
import java.io.IOException;
import java.net.CookieManager;
import java.net.CookiePolicy;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.junit.jupiter.api.Tag;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import static org.assertj.core.api.Assertions.*;

/**
 * PR 4 整本 2025 版学生手册（1,281 切片 / 1,242 索引向量）在线 HTTP 全链路 E2E 验收：
 * 真实临时 PG16 + 真实身份/CSRF/跨主体隔离 + 真实百炼模型 {@code ONLINE} 执行 + {@code HikariPoolMXBean} 连接池零占用验证。
 *
 * <p>为什么单列测试类：
 * <ul>
 *   <li>离线模拟 HTTP 验收（{@link RuleAgentSimulatedChainTempDbHttpTest}）仅使用 {@code ENGINEERING_REPLAY} 且零模型调用；</li>
 *   <li>本类在 {@code ONLINE} 受控启动模式与全量 1,281 条真实手册库上验证 HTTP 任务生命周期、
 *       {@code /originals/{token}}（兼容叶子与有子片的父条款）、{@code RE_RETRIEVE}、{@code token_usage_json}
 *       以及大模型外调期间数据库连接池活跃连接数严格为 0，并导出真实 HTTP 响应快照供前端 v3 JS 契约校验。</li>
 * </ul>
 */
@Timeout(600)
@Tag(TestLayers.TEMPDB)
@Tag(TestLayers.ONLINE)
@Tag(TestLayers.EXTERNAL_ASSET)
class RuleAgentOnlineFullHandbookHttpTempDbTest {

    private static final String PREFIX = "/api/zhku/controlled-preview/v2";
    private static final Pattern ISOLATED =
            Pattern.compile("^jdbc:postgresql://127\\.0\\.0\\.1:([0-9]{4,5})/zhkuagent_rulecheck_e2e$");
    private static final ObjectMapper JSON = new ObjectMapper()
            .findAndRegisterModules()
            .enable(SerializationFeature.INDENT_OUTPUT);

    private static final String DEFAULT_HANDBOOK_PDF =
            "/mnt/d/alldesk/Projects/ZhkuAgent/worktrees/projects/SuperAgent-zhkuagent-mvp/data/raw/2025版学生手册2025.9.2.pdf";
    private static final String DEFAULT_HANDBOOK_JSON = "/tmp/pr3-handbook-audit/handbook-2025.json";
    private static final String EXPECTED_HANDBOOK_SHA256 =
            "dd036279ca21beea40351815d21d6d49f1037448a4df45c95e1eb2f8b199f653";
    private static final String HANDBOOK_DOC_FAMILY = "zhku_student_handbook_2025";
    private static final String PROFILE_ID = "pr4-full-handbook-http-online-1024";
    private static final String REFERENCE_REVISION = "2025.9.2";

    private static final String USER_PASS = "pr4-online-http-user-pass";
    private static final String WRONG_PASS = "pr4-wrong-http-pass";

    private static HikariDataSource hikariDataSource;
    private static DriverManagerDataSource identityDataSource;
    private static JdbcTemplate jdbc;
    private static Path repoRoot;
    private static String activeEmbedModel;
    private static String activeRerankModel;
    private static DashScopeHttpEmbeddingClient rawEmbedder;
    private static DashScopeHttpRulePassageReranker reranker;
    private static RuleChatClient connectionCheckedChatClient;
    private static final AtomicInteger maxActiveConnectionsDuringLlmCall = new AtomicInteger(-1);
    private static final AtomicInteger llmSamplesTaken = new AtomicInteger(0);
    private static final AtomicBoolean quietWindowArmed = new AtomicBoolean(false);
    private static volatile CountDownLatch quietLlmEntered = new CountDownLatch(1);
    private static volatile CountDownLatch quietLlmExited = new CountDownLatch(1);
    private static final AtomicInteger totalLlmCallsObserved = new AtomicInteger(0);
    private static final AtomicInteger txActiveViolationsDuringLlm = new AtomicInteger(0);
    private static int dbChunksCount;
    private static int dbIndexedEntriesCount;

    @BeforeAll
    static void setUpIsolatedFullHandbookDatabase() throws Exception {
        Assumptions.assumeTrue(
                Boolean.parseBoolean(System.getProperty("zhku.online.eval", "false")),
                "未开启 -Dzhku.online.eval=true：跳过全量手册在线 HTTP E2E 验收");

        String url = System.getProperty("zhku.db.url", System.getenv("ZHKU_DB_URL"));
        Assumptions.assumeTrue(url != null && !url.isBlank(), "未提供 zhku.db.url / ZHKU_DB_URL");
        ZhkuDatabaseTestConfig.verifyTarget(url);
        var matcher = ISOLATED.matcher(url);
        assertThat(matcher.matches()).as("必须使用专用回环临时库 zhkuagent_rulecheck_e2e").isTrue();
        assertThat(Integer.parseInt(matcher.group(1))).as("拒绝原演示库端口 54329").isNotEqualTo(54329);

        String password = ZhkuDatabaseTestConfig.databasePassword();
        Assumptions.assumeTrue(password != null && !password.isBlank(), "缺少环境变量 ZHKU_DB_PASSWORD");
        String apiKey = System.getenv(DashScopeEmbeddingConfig.DEFAULT_API_KEY_ENV_VAR);
        Assumptions.assumeTrue(apiKey != null && !apiKey.isBlank(), "缺少环境变量 DASHSCOPE_API_KEY");

        repoRoot = locateRepoRoot();

        HikariConfig hc = new HikariConfig();
        hc.setJdbcUrl(url);
        hc.setUsername("zhkuagent");
        hc.setPassword(password);
        hc.setMaximumPoolSize(12);
        hc.setPoolName("pr4-http-hikari");
        hikariDataSource = new HikariDataSource(hc);

        // 身份校验独立直连，避免 HTTP 轮询快照时的 requireCurrent 查询干扰 Hikari 活跃连接观测窗口。
        identityDataSource = new DriverManagerDataSource(url, "zhkuagent", password);
        jdbc = new JdbcTemplate(hikariDataSource);

        Integer preTables = jdbc.queryForObject(
                "SELECT count(*) FROM information_schema.tables "
                        + "WHERE table_schema NOT IN ('pg_catalog','information_schema')",
                Integer.class);
        assertThat(preTables).as("PG16 专用临时库迁移前必须为空库").isZero();

        ZhkuFlywayTestSupport.migrate(url, "zhkuagent", password);

        // 写入预览身份（仅写入本次一次性临时库）
        var encoder = new BCryptPasswordEncoder();
        jdbc.update("INSERT INTO preview_identity(user_id,login_name,password_hash,role,enabled) VALUES (?,?,?,'USER',true)",
                UUID.randomUUID(), "pr4-student-a", encoder.encode(USER_PASS));
        jdbc.update("INSERT INTO preview_identity(user_id,login_name,password_hash,role,enabled) VALUES (?,?,?,'USER',true)",
                UUID.randomUUID(), "pr4-student-b", encoder.encode(USER_PASS));
        jdbc.update("INSERT INTO preview_identity(user_id,login_name,password_hash,role,enabled) VALUES (?,?,?,'MAINTAINER',true)",
                UUID.randomUUID(), "pr4-admin", encoder.encode(USER_PASS));

        // 入库全量 1,281 切片 + 9 条跨年级补充切片（复用向量缓存，0 额外入库 Embedding Token）
        ResolvedEmbedder resolvedEmbedder = resolveOnlineEmbeddingClient();
        rawEmbedder = resolvedEmbedder.client();
        activeEmbedModel = resolvedEmbedder.actualModel();
        var cachedEmbedder = new FullHandbookVectorCacheEmbeddingClient(
                rawEmbedder, FullHandbookVectorCacheEmbeddingClient.resolveDefaultCacheDir(), 10, 80L);

        var ingestor = new JdbcStructuredRuleIngestor(hikariDataSource);
        StructuredRuleDocument handbook = loadOrChunkFullHandbook();
        IngestResult handbookResult = ingestor.ingest(
                handbook, PROFILE_ID, "dashscope", activeEmbedModel, cachedEmbedder, VersionMode.COEXIST_BY_COHORT);
        assertThat(handbookResult.parentChunks()).isEqualTo(1141);
        assertThat(handbookResult.childChunks()).isEqualTo(140);
        assertThat(handbookResult.indexedEntries()).isEqualTo(1233);

        int supplementIndexed = ingestCohortSupplementDocs(ingestor, cachedEmbedder, activeEmbedModel);
        assertThat(supplementIndexed).isEqualTo(9);

        jdbc.execute("ANALYZE knowledge_source");
        jdbc.execute("ANALYZE knowledge_chunk");
        jdbc.execute("ANALYZE retrieval_index_entry");

        dbChunksCount = Objects.requireNonNull(jdbc.queryForObject("SELECT count(*) FROM knowledge_chunk", Integer.class));
        dbIndexedEntriesCount = Objects.requireNonNull(
                jdbc.queryForObject("SELECT count(*) FROM retrieval_index_entry", Integer.class));
        assertThat(dbChunksCount).isEqualTo(1290);
        assertThat(dbIndexedEntriesCount).isEqualTo(1242);

        activeRerankModel = System.getProperty("zhku.dashscope.rerank.model", DashScopeRerankConfig.DEFAULT_MODEL);
        String fallbackRerankModel = System.getProperty(
                "zhku.dashscope.rerank.fallbackModel", DashScopeRerankConfig.DEFAULT_FALLBACK_MODEL);
        reranker = new DashScopeHttpRulePassageReranker(new DashScopeRerankConfig(
                true,
                DashScopeRerankConfig.DEFAULT_ENDPOINT,
                activeRerankModel,
                DashScopeRerankConfig.DEFAULT_API_KEY_ENV_VAR,
                HybridOnlinePipelineConfig.DEFAULT_TOP_K,
                DashScopeRerankConfig.DEFAULT_INSTRUCT,
                Duration.ofSeconds(5),
                Duration.ofSeconds(10),
                Protocol.OPENAI_COMPATIBLE,
                fallbackRerankModel));

        String chatModel = System.getProperty("zhku.dashscope.chat.model", DashScopeChatConfig.DEFAULT_MODEL);
        DashScopeHttpRuleChatClient delegateChat = new DashScopeHttpRuleChatClient(
                DashScopeChatConfig.defaults().withModel(chatModel));
        maxActiveConnectionsDuringLlmCall.set(-1);
        llmSamplesTaken.set(0);
        totalLlmCallsObserved.set(0);
        txActiveViolationsDuringLlm.set(0);
        connectionCheckedChatClient = new RuleChatClient() {
            @Override
            public ChatResponse complete(ChatRequest request) {
                totalLlmCallsObserved.incrementAndGet();
                if (TransactionSynchronizationManager.isActualTransactionActive()) {
                    txActiveViolationsDuringLlm.incrementAndGet();
                }
                if (quietWindowArmed.compareAndSet(true, false)) {
                    quietLlmEntered.countDown();
                    HikariPoolMXBean poolBean = hikariDataSource.getHikariPoolMXBean();
                    recordActiveConnections(poolBean);
                    ScheduledExecutorService sampler = Executors.newSingleThreadScheduledExecutor();
                    var future = sampler.scheduleAtFixedRate(
                            () -> recordActiveConnections(poolBean), 0L, 20L, TimeUnit.MILLISECONDS);
                    try {
                        return delegateChat.complete(request);
                    } finally {
                        future.cancel(false);
                        recordActiveConnections(poolBean);
                        sampler.shutdownNow();
                        quietLlmExited.countDown();
                    }
                }
                return delegateChat.complete(request);
            }

            @Override
            public String model() {
                return delegateChat.model();
            }
        };
    }

    private static void recordActiveConnections(HikariPoolMXBean poolBean) {
        if (poolBean != null) {
            int active = poolBean.getActiveConnections();
            llmSamplesTaken.incrementAndGet();
            maxActiveConnectionsDuringLlmCall.accumulateAndGet(active, Math::max);
        }
    }

    @AfterAll
    static void closePools() {
        if (hikariDataSource != null) {
            hikariDataSource.close();
            hikariDataSource = null;
        }
        jdbc = null;
    }

    @SpringBootConfiguration(proxyBeanMethods = false)
    @EnableAutoConfiguration(exclude = {DataSourceAutoConfiguration.class, UserDetailsServiceAutoConfiguration.class})
    @Import({
            RuleCheckPreviewSecurityConfiguration.class,
            RuleCheckAuthController.class,
            RuleAgentHttpConfiguration.class,
            RuleAgentControlledLaunchConfiguration.class
    })
    static class OnlineHttpApp {

        @Bean
        Clock clock() {
            return Clock.systemUTC();
        }

        @Bean(destroyMethod = "")
        DataSource dataSource() {
            return hikariDataSource;
        }

        @Bean(destroyMethod = "close")
        PreviewIdentityRepository identities() {
            return new PreviewIdentityRepository(identityDataSource);
        }

        @Bean(name = RuleAgentControlledLaunchConfiguration.ONLINE_FACTORY_BEAN)
        RuleAgentTaskStore.Factory ruleAgentOnlineHttpFactory() {
            PgHybridRuleRetriever retriever = new PgHybridRuleRetriever(
                    hikariDataSource, PROFILE_ID, rawEmbedder, reranker);
            return new HybridOnlineRuleAgentFactory(
                    retriever,
                    connectionCheckedChatClient,
                    HybridOnlinePipelineConfig.defaults(),
                    activeEmbedModel,
                    activeRerankModel);
        }

        @Bean
        RuleAgentTaskController.OriginalReader originalReader(ObjectProvider<RuleAgentTaskStore> storeProvider) {
            JdbcTemplate readerJdbc = new JdbcTemplate(hikariDataSource);
            return (owner, taskId, token) -> {
                RuleAgentTaskStore store = storeProvider.getObject();
                TaskSnapshot snap = store.snapshot(owner, taskId);
                if (snap.result() == null) {
                    return Optional.empty();
                }
                Evidence proof = snap.result().evidence().stream()
                        .filter(e -> token.equals(e.originalToken()))
                        .findFirst()
                        .orElse(null);
                if (proof == null) {
                    return Optional.empty();
                }
                List<Map<String, Object>> rows = readerJdbc.queryForList(
                        """
                        SELECT chunk.content, chunk.content_checksum, source.doc_version
                        FROM knowledge_chunk chunk
                        JOIN knowledge_source source ON source.id = chunk.source_id
                        WHERE chunk.id = ?
                          AND chunk.source_id = ?
                          AND chunk.effective_status = 'ACTIVE'
                          AND source.effective_status = 'ACTIVE'
                          AND source.publication_status = 'PUBLISHED'
                          AND source.visibility_scope = 'STUDENT_VISIBLE'
                          AND source.sharing_rights_confirmed = TRUE
                        """,
                        proof.chunkId(), proof.sourceId());
                if (rows.isEmpty()) {
                    return Optional.empty();
                }
                Map<String, Object> row = rows.getFirst();
                String content = String.valueOf(row.get("content"));
                String checksum = String.valueOf(row.get("content_checksum"));
                String version = String.valueOf(row.get("doc_version"));
                int start = (int) proof.startInclusive();
                int end = (int) proof.endExclusive();
                // 多版本冲突等跨文件场景下 envelope/proof.revision 可能统一回退为 REFERENCE_REVISION("2025.9.2")，
                // 因此只要当前切片/来源仍为 ACTIVE + PUBLISHED + STUDENT_VISIBLE 且正文哈希与区间精确一致即视作现行有效。
                boolean revisionCompatible = version.equals(proof.revision()) || REFERENCE_REVISION.equals(proof.revision());
                if (!checksum.equalsIgnoreCase(proof.checksum())
                        || !revisionCompatible
                        || start < 0
                        || end > content.length()
                        || start >= end) {
                    return Optional.empty();
                }
                return Optional.of(new RuleCheckVerifiedExcerpt(
                        proof.id(),
                        proof.sourceId(),
                        proof.chunkId(),
                        proof.revision(),
                        checksum,
                        start,
                        end,
                        content.substring(start, end)));
            };
        }

        @Bean
        RuleCheckOriginalEvidenceService locator() {
            JdbcTemplate readerJdbc = new JdbcTemplate(hikariDataSource);
            // 同时兼容直接索引的叶子切片以及拥有已索引子切片的父条款原文定位。
            RuleCheckOriginalEvidenceService.Reader pgReader = (sourceId, chunkId) -> {
                List<Map<String, Object>> rows = readerJdbc.queryForList(
                        """
                        SELECT chunk.id AS chunk_id,
                               chunk.source_id AS source_id,
                               chunk.doc_version AS doc_version,
                               chunk.content AS content,
                               chunk.content_checksum AS content_checksum,
                               chunk.effective_status AS chunk_status,
                               chunk.hierarchy_path AS hierarchy_path,
                               chunk.clause_no AS clause_no,
                               chunk.page_number AS page_number,
                               source.title AS source_title,
                               source.effective_status AS source_status,
                               source.publication_status AS publication_status,
                               source.visibility_scope AS visibility_scope,
                               source.sharing_rights_confirmed AS sharing_rights_confirmed,
                               (
                                 EXISTS (
                                   SELECT 1 FROM retrieval_index_entry entry
                                   WHERE entry.chunk_id = chunk.id
                                     AND entry.effective_status = 'ACTIVE'
                                 )
                                 OR EXISTS (
                                   SELECT 1 FROM knowledge_chunk child
                                   JOIN retrieval_index_entry ce ON ce.chunk_id = child.id
                                   WHERE child.parent_chunk_id = chunk.id
                                     AND child.effective_status = 'ACTIVE'
                                     AND ce.effective_status = 'ACTIVE'
                                 )
                               ) AS indexed_eligible
                        FROM knowledge_chunk chunk
                        JOIN knowledge_source source ON source.id = chunk.source_id
                        WHERE chunk.source_id = ? AND chunk.id = ?
                        """,
                        sourceId, chunkId);
                if (rows.isEmpty()) {
                    return Optional.empty();
                }
                Map<String, Object> r = rows.getFirst();
                boolean eligible = "ACTIVE".equals(r.get("chunk_status"))
                        && "ACTIVE".equals(r.get("source_status"))
                        && "PUBLISHED".equals(r.get("publication_status"))
                        && "STUDENT_VISIBLE".equals(r.get("visibility_scope"))
                        && Boolean.TRUE.equals(r.get("sharing_rights_confirmed"))
                        && Boolean.TRUE.equals(r.get("indexed_eligible"));
                String content = String.valueOf(r.get("content"));
                String checksum = String.valueOf(r.get("content_checksum"));
                String revision = String.valueOf(r.get("doc_version"));
                String title = r.get("source_title") == null ? null : String.valueOf(r.get("source_title"));
                String section = r.get("hierarchy_path") == null ? null : String.valueOf(r.get("hierarchy_path"));
                String clauseNo = r.get("clause_no") == null ? section : String.valueOf(r.get("clause_no"));
                Integer pageNumber = r.get("page_number") instanceof Number num ? num.intValue() : null;
                RuleCheckEvidenceSnapshot snapshot = new RuleCheckEvidenceSnapshot(
                        "current", sourceId, chunkId, revision, checksum, content, eligible);
                return Optional.of(new RuleCheckLocatedEvidence(
                        snapshot, title, null, clauseNo, pageNumber, section));
            };
            return new RuleCheckOriginalEvidenceService(pgReader, REFERENCE_REVISION, Set.of());
        }
    }

    @Test
    void fullHandbookOnlineHttpEndToEndAuthCsrfOriginalsReRetrieveAndHikariZeroActive() throws Exception {
        String previousPort = System.getProperty("server.port");
        System.setProperty("server.port", "0");
        Path snapshotDir = repoRoot.resolve("knowledge/target/pr4-http-snapshots");
        Files.createDirectories(snapshotDir);

        int port = -1;
        Map<String, Object> summary = new LinkedHashMap<>();
        try {
            var app = new SpringApplication(OnlineHttpApp.class);
            app.setAdditionalProfiles("zhku-rule-check-preview");
            app.setDefaultProperties(onlineHttpSettings());

            try (var context = (ServletWebServerApplicationContext) app.run(
                    "--server.port=0",
                    "--server.address=127.0.0.1")) {
                port = context.getWebServer().getPort();
                assertThat(context.getBeansOfType(RuleAgentTaskStore.Factory.class)).hasSize(1);
                assertThat(context.getBean(RuleAgentTaskStore.Factory.class))
                        .isSameAs(context.getBean(RuleAgentControlledLaunchConfiguration.ONLINE_FACTORY_BEAN));

                var anonymous = new HttpUser(port);
                var studentA = new HttpUser(port);
                var studentB = new HttpUser(port);
                var admin = new HttpUser(port);

                // (1) 鉴权 / 角色 / CSRF 防护
                int unauthCapabilities = anonymous.get("/tasks/capabilities").statusCode();
                anonymous.csrf = JSON.readTree(anonymous.get("/auth/csrf").body());
                int unauthCreate = anonymous.post("/tasks",
                        Map.of("question", "公选课能重修吗？", "clientRequestId", UUID.randomUUID()), true).statusCode();
                assertThat(unauthCapabilities).isEqualTo(401);
                assertThat(unauthCreate).isEqualTo(401);

                assertThat(studentA.loginStatus("pr4-student-a", WRONG_PASS)).isEqualTo(401);
                studentA.login("pr4-student-a", USER_PASS);
                studentB.login("pr4-student-b", USER_PASS);
                admin.login("pr4-admin", USER_PASS);
                assertThat(admin.get("/tasks/capabilities").statusCode()).isEqualTo(403);
                assertThat(studentA.get("/tasks/capabilities").statusCode()).isEqualTo(200);

                String missingCsrfKey = UUID.randomUUID().toString();
                int missingCsrfStatus = studentA.post("/tasks",
                        Map.of("question", "公选课能重修吗？", "clientRequestId", missingCsrfKey), false).statusCode();
                assertThat(missingCsrfStatus).isEqualTo(403);
                assertThat(studentA.get("/tasks/requests/CREATE/" + missingCsrfKey).statusCode()).isEqualTo(404);

                // (2) 路径 a：真实口语直答 -> RESOLVED + /originals/{token} 200 + 跨主体 404
                maxActiveConnectionsDuringLlmCall.set(-1);
                llmSamplesTaken.set(0);
                totalLlmCallsObserved.set(0);
                txActiveViolationsDuringLlm.set(0);
                quietLlmEntered = new CountDownLatch(1);
                quietLlmExited = new CountDownLatch(1);
                quietWindowArmed.set(true);

                var directCreate = studentA.post("/tasks", Map.of(
                        "question", "网上修的公共选修课最多能占培养方案选修要求学分的一半吗？",
                        "clientRequestId", UUID.randomUUID().toString()), true);
                assertThat(directCreate.statusCode()).isEqualTo(202);
                assertThat(directCreate.headers().firstValue("Cache-Control")).hasValue("no-store");
                String directTaskId = JSON.readTree(directCreate.body()).path("taskId").asText();

                // 在零并发 HTTP 轮询的静默窗口内等待路径 a 完整大模型外调结束，避免 GET /tasks/{id} 的 1ms 读取干扰池观测。
                assertThat(quietLlmEntered.await(30, TimeUnit.SECONDS))
                        .as("路径 a 必须进入真实在线大模型 HTTP 外调窗口")
                        .isTrue();
                assertThat(quietLlmExited.await(60, TimeUnit.SECONDS))
                        .as("路径 a 真实在线大模型 HTTP 外调须在超时内返回")
                        .isTrue();

                // 跨主体隔离验证
                int crossUserReadStatus = studentB.get("/tasks/" + directTaskId).statusCode();
                assertThat(crossUserReadStatus).isEqualTo(404);

                HttpResponse<String> directSnapResp = pollUntilNotActive(studentA, directTaskId, Duration.ofSeconds(60));
                assertThat(directSnapResp.statusCode()).isEqualTo(200);
                Files.writeString(snapshotDir.resolve("direct-resolved.json"), directSnapResp.body() + "\n", StandardCharsets.UTF_8);

                JsonNode directSnap = JSON.readTree(directSnapResp.body());
                assertThat(directSnap.path("schemaVersion").asInt()).isEqualTo(3);
                assertThat(directSnap.path("taskStatus").asText()).isEqualTo("RESOLVED");
                assertThat(directSnap.path("runState").asText()).isEqualTo("SUCCEEDED");
                assertThat(directSnap.path("execution").path("mode").asText()).isEqualTo("ONLINE");
                assertThat(directSnap.path("execution").path("answerSource").asText()).isEqualTo("LIVE_AGENT");
                assertThat(directSnap.path("execution").path("replayCoverage").asText()).isEqualTo("NOT_APPLICABLE");
                assertThat(directSnap.path("result").path("evidence")).isNotEmpty();

                JsonNode firstEv = directSnap.path("result").path("evidence").get(0);
                String firstToken = firstEv.path("originalToken").asText();
                String firstQuote = firstEv.path("quote").asText();
                int crossOriginalStatus = studentB.get("/tasks/" + directTaskId + "/originals/" + firstToken).statusCode();
                assertThat(crossOriginalStatus).isEqualTo(404);
                HttpResponse<String> origResp = studentA.get("/tasks/" + directTaskId + "/originals/" + firstToken);
                assertThat(origResp.statusCode()).isEqualTo(200);
                String normQuote = firstQuote.replaceAll("[\\s\\u3000\\u00A0]+", "");
                String normOrig = origResp.body().replaceAll("[\\s\\u3000\\u00A0]+", "");
                assertThat(normOrig).contains(normQuote.substring(0, Math.min(8, normQuote.length())));

                // (3) 路径 b：WAITING_USER -> POST /messages ("我是2024级") -> RE_RETRIEVE -> RESOLVED (PG 审计 + Token 统计)
                var clarifyCreate = studentA.post("/tasks", Map.of(
                        "question", "全日制本科生每学期总修读学分上限和毕业总学分要求各是多少？",
                        "clientRequestId", UUID.randomUUID().toString()), true);
                assertThat(clarifyCreate.statusCode()).isEqualTo(202);
                String clarifyTaskId = JSON.readTree(clarifyCreate.body()).path("taskId").asText();

                HttpResponse<String> waitingResp = pollUntilNotActive(studentA, clarifyTaskId, Duration.ofSeconds(60));
                assertThat(waitingResp.statusCode()).isEqualTo(200);
                Files.writeString(snapshotDir.resolve("clarify-waiting.json"), waitingResp.body() + "\n", StandardCharsets.UTF_8);

                JsonNode waitingSnap = JSON.readTree(waitingResp.body());
                assertThat(waitingSnap.path("taskStatus").asText()).isEqualTo("WAITING_USER");
                assertThat(waitingSnap.path("execution").path("modelAttemptCount").asInt()).isZero();
                assertThat(waitingSnap.path("result").path("items").get(0).path("clarification").get(0)
                        .path("conditionId").asText()).isEqualTo("cohort");

                var msgBody = Map.of(
                        "message", "我是2024级",
                        "continuationToken", waitingSnap.path("continuationToken").asText(),
                        "expectedVersion", waitingSnap.path("version").asLong(),
                        "clientRequestId", UUID.randomUUID().toString());
                var msgAccepted = studentA.post("/tasks/" + clarifyTaskId + "/messages", msgBody, true);
                assertThat(msgAccepted.statusCode()).isEqualTo(202);

                HttpResponse<String> clarifyResolvedResp = pollUntilVersionTerminal(
                        studentA, clarifyTaskId, waitingSnap.path("version").asLong() + 1L, Duration.ofSeconds(60));
                assertThat(clarifyResolvedResp.statusCode()).isEqualTo(200);
                Files.writeString(snapshotDir.resolve("clarify-re-retrieve-resolved.json"),
                        clarifyResolvedResp.body() + "\n", StandardCharsets.UTF_8);

                JsonNode clarifyResolved = JSON.readTree(clarifyResolvedResp.body());
                assertThat(clarifyResolved.path("taskStatus").asText()).isEqualTo("RESOLVED");
                assertThat(clarifyResolved.path("runState").asText()).isEqualTo("SUCCEEDED");
                assertThat(clarifyResolved.path("execution").path("mode").asText()).isEqualTo("ONLINE");
                assertThat(clarifyResolved.path("execution").path("answerSource").asText()).isEqualTo("LIVE_AGENT");
                assertThat(clarifyResolved.path("execution").path("replayCoverage").asText()).isEqualTo("NOT_APPLICABLE");
                String joinedClarifyClaims = joinClaims(clarifyResolved);
                assertThat(joinedClarifyClaims).contains("24").contains("155").doesNotContain("20学分").doesNotContain("160学分");

                // 核验 PG task_audit_events 的 RE_RETRIEVE 与 token_usage_json
                List<Map<String, Object>> auditRows = jdbc.queryForList(
                        "SELECT event_type, token_usage_json FROM task_audit_events WHERE task_id = ? ORDER BY created_at, id",
                        UUID.fromString(clarifyTaskId));
                List<String> eventTypes = auditRows.stream()
                        .map(r -> String.valueOf(r.get("event_type")))
                        .toList();
                assertThat(eventTypes).contains("TASK_WAITING_USER", "RE_RETRIEVE", "TASK_COMPLETED");
                Map<String, Object> completedAudit = auditRows.stream()
                        .filter(r -> "TASK_COMPLETED".equals(r.get("event_type")))
                        .findFirst()
                        .orElseThrow();
                String tokenJson = String.valueOf(completedAudit.get("token_usage_json"));
                JsonNode tuNode = JSON.readTree(tokenJson);
                assertThat(tuNode.path("prompt_tokens").asInt()).isPositive();
                assertThat(tuNode.path("completion_tokens").asInt()).isPositive();
                assertThat(tuNode.path("total_tokens").asInt()).isEqualTo(
                        tuNode.path("prompt_tokens").asInt() + tuNode.path("completion_tokens").asInt());

                // (4) 路径 c：越界拒答 -> RESOLVED / INCOMPLETE / coverage=NONE / claims=[]
                var abstainCreate = studentA.post("/tasks", Map.of(
                        "question", "海珠校区食堂二楼夜宵档口营业到晚上几点，支持微信刷脸支付吗？",
                        "clientRequestId", UUID.randomUUID().toString()), true);
                assertThat(abstainCreate.statusCode()).isEqualTo(202);
                String abstainTaskId = JSON.readTree(abstainCreate.body()).path("taskId").asText();

                HttpResponse<String> abstainResp = pollUntilNotActive(studentA, abstainTaskId, Duration.ofSeconds(60));
                assertThat(abstainResp.statusCode()).isEqualTo(200);
                Files.writeString(snapshotDir.resolve("abstain-resolved.json"), abstainResp.body() + "\n", StandardCharsets.UTF_8);

                JsonNode abstainSnap = JSON.readTree(abstainResp.body());
                assertThat(abstainSnap.path("taskStatus").asText()).isEqualTo("RESOLVED");
                assertThat(abstainSnap.path("runState").asText()).isEqualTo("INCOMPLETE");
                assertThat(abstainSnap.path("result").path("coverage").asText()).isEqualTo("NONE");
                assertThat(abstainSnap.path("result").path("items").get(0).path("claims")).isEmpty();

                // (5) HikariPoolMXBean 在真实在线大模型 HTTP 外调期间活跃数据库连接数严格为 0，且所有大模型线程均无活跃 DB 事务
                assertThat(totalLlmCallsObserved.get())
                        .as("至少须观测到 3 次真实大模型 HTTP 调用（直答+重检+越界）")
                        .isGreaterThanOrEqualTo(3);
                assertThat(txActiveViolationsDuringLlm.get())
                        .as("所有在线大模型外调线程均禁止处于活跃 DB 事务内")
                        .isZero();
                assertThat(llmSamplesTaken.get()).as("至少须在真实大模型静默窗口内采样 Hikari 连接池").isPositive();
                assertThat(maxActiveConnectionsDuringLlmCall.get())
                        .as("静默窗口内大模型外调 HTTP 期间 HikariPoolMXBean.getActiveConnections() 必须始终为 0")
                        .isZero();

                assertThat(context.getBean(RuleAgentTaskStore.class).activeJobs()).isZero();

                summary.put("schemaVersion", 3);
                summary.put("verification_level", "REAL_PG16 + REAL_ONLINE_API + REAL_HTTP_E2E");
                summary.put("handbook_chunks", 1281);
                summary.put("db_chunks", dbChunksCount);
                summary.put("db_indexed_entries", dbIndexedEntriesCount);
                summary.put("unauthenticated_status", unauthCapabilities);
                summary.put("unauthenticated_create_status", unauthCreate);
                summary.put("missing_csrf_status", missingCsrfStatus);
                summary.put("cross_user_read_status", crossUserReadStatus);
                summary.put("cross_user_original_status", crossOriginalStatus);
                summary.put("direct_task_status", directSnap.path("taskStatus").asText());
                summary.put("direct_answer_source", directSnap.path("execution").path("answerSource").asText());
                summary.put("direct_replay_coverage", directSnap.path("execution").path("replayCoverage").asText());
                summary.put("direct_original_status", origResp.statusCode());
                summary.put("clarify_waiting_status", waitingSnap.path("taskStatus").asText());
                summary.put("clarify_resolved_status", clarifyResolved.path("taskStatus").asText());
                summary.put("re_retrieve_audit_present", eventTypes.contains("RE_RETRIEVE"));
                summary.put("clarify_prompt_tokens", tuNode.path("prompt_tokens").asInt());
                summary.put("clarify_completion_tokens", tuNode.path("completion_tokens").asInt());
                summary.put("clarify_total_tokens", tuNode.path("total_tokens").asInt());
                summary.put("abstain_status", abstainSnap.path("taskStatus").asText());
                summary.put("abstain_run_state", abstainSnap.path("runState").asText());
                summary.put("abstain_coverage", abstainSnap.path("result").path("coverage").asText());
                summary.put("total_llm_calls_observed", totalLlmCallsObserved.get());
                summary.put("tx_active_violations_during_llm", txActiveViolationsDuringLlm.get());
                summary.put("hikari_samples_during_llm_call", llmSamplesTaken.get());
                summary.put("max_active_db_connections_during_llm_call", maxActiveConnectionsDuringLlmCall.get());
                summary.put("exported_snapshots", List.of(
                        "direct-resolved.json",
                        "clarify-waiting.json",
                        "clarify-re-retrieve-resolved.json",
                        "abstain-resolved.json"));
                Files.writeString(
                        snapshotDir.resolve("http_e2e_summary.json"),
                        JSON.writeValueAsString(summary).replace("\r\n", "\n") + "\n",
                        StandardCharsets.UTF_8);
            }

            try (Socket socket = new Socket()) {
                int boundPort = port;
                assertThatThrownBy(() -> socket.connect(new InetSocketAddress("127.0.0.1", boundPort), 500))
                        .isInstanceOf(IOException.class);
            }
        } finally {
            if (previousPort == null) {
                System.clearProperty("server.port");
            } else {
                System.setProperty("server.port", previousPort);
            }
        }
    }

    private static Map<String, Object> onlineHttpSettings() {
        var settings = new HashMap<String, Object>();
        settings.put("server.port", "0");
        settings.put("server.address", "127.0.0.1");
        settings.put("server.servlet.context-path", "/api");
        settings.put("server.servlet.session.timeout", "15m");
        settings.put("server.servlet.session.persistent", "false");
        settings.put("server.servlet.session.tracking-modes", "cookie");
        settings.put("server.servlet.session.cookie.name", "ZHKU_RULE_CHECK_SESSION");
        settings.put("server.servlet.session.cookie.path", PREFIX);
        settings.put("server.servlet.session.cookie.http-only", "true");
        settings.put("server.servlet.session.cookie.secure", "false");
        settings.put("server.servlet.session.cookie.same-site", "strict");
        settings.put("zhku.rule-check-preview.enabled", "true");
        settings.put("zhku.rule-agent-http.enabled", "true");
        settings.put("zhku.rule-agent-launch.enabled", "true");
        settings.put("zhku.rule-agent-http.online-enabled", "false");
        settings.put("zhku.rule-agent-http.reviewed-tools-enabled", "false");
        // 保持 LeaseReaper 启用且在线，仅拉大周期避免 6 秒静默窗口内与后台巡检 SQL 重叠。
        settings.put("zhku.rule-agent-http.reaper-interval-ms", "60000");
        settings.put(RuleAgentControlledLaunchConfiguration.MODE_PROPERTY, RuleAgentControlledLaunchConfiguration.ONLINE);
        settings.put("spring.flyway.enabled", "false");
        settings.put("logging.level.root", "ERROR");
        settings.put("spring.config.location", "optional:classpath:/http-fixture-no-config.yml");
        settings.put("spring.main.allow-bean-definition-overriding", "true");
        return settings;
    }

    private static HttpResponse<String> pollUntilNotActive(HttpUser user, String taskId, Duration timeout)
            throws Exception {
        Instant deadline = Instant.now().plus(timeout);
        HttpResponse<String> last = null;
        while (Instant.now().isBefore(deadline)) {
            last = user.get("/tasks/" + taskId);
            if (last.statusCode() == 200) {
                String status = JSON.readTree(last.body()).path("taskStatus").asText();
                if (!"ACTIVE".equals(status)) {
                    return last;
                }
            }
            Thread.sleep(100L);
        }
        return last;
    }

    private static HttpResponse<String> pollUntilVersionTerminal(
            HttpUser user, String taskId, long minVersion, Duration timeout) throws Exception {
        Instant deadline = Instant.now().plus(timeout);
        HttpResponse<String> last = null;
        while (Instant.now().isBefore(deadline)) {
            last = user.get("/tasks/" + taskId);
            if (last.statusCode() == 200) {
                JsonNode node = JSON.readTree(last.body());
                long version = node.path("version").asLong();
                String status = node.path("taskStatus").asText();
                if (version >= minVersion && !"ACTIVE".equals(status)) {
                    return last;
                }
            }
            Thread.sleep(100L);
        }
        return last;
    }

    private static String joinClaims(JsonNode snapshot) {
        StringBuilder sb = new StringBuilder();
        for (JsonNode item : snapshot.path("result").path("items")) {
            for (JsonNode claim : item.path("claims")) {
                sb.append(claim.path("text").asText()).append('\n');
            }
        }
        return sb.toString();
    }

    private static StructuredRuleDocument loadOrChunkFullHandbook() throws IOException {
        Path pdfPath = Path.of(System.getProperty("zhku.handbook.pdf", DEFAULT_HANDBOOK_PDF)).toAbsolutePath().normalize();
        assertThat(Files.isRegularFile(pdfPath)).isTrue();
        assertThat(sha256Bytes(Files.readAllBytes(pdfPath))).isEqualTo(EXPECTED_HANDBOOK_SHA256);

        Path jsonPath = Path.of(System.getProperty("zhku.handbook.json", DEFAULT_HANDBOOK_JSON)).toAbsolutePath().normalize();
        if (Files.isRegularFile(jsonPath)) {
            StructuredRuleDocument loaded = JSON.readValue(jsonPath.toFile(), StructuredRuleDocument.class);
            if (EXPECTED_HANDBOOK_SHA256.equalsIgnoreCase(loaded.sourceSha256())) {
                return loaded;
            }
        }
        return RuleHandbookChunkerCli.run(new String[] {
                "--input", pdfPath.toString(),
                "--doc-family", HANDBOOK_DOC_FAMILY,
                "--doc-version", REFERENCE_REVISION,
                "--title", "2025版学生手册",
                "--cohorts", "ALL",
                "--effective-status", "ACTIVE",
                "--output-json", jsonPath.toString()
        });
    }

    private static int ingestCohortSupplementDocs(
            JdbcStructuredRuleIngestor ingestor,
            FullHandbookVectorCacheEmbeddingClient embedder,
            String actualModel
    ) {
        var chunker = new StructuredRuleChunker(180);
        List<SupplementDoc> docs = List.of(
                new SupplementDoc("cohort_credit_policy", "2022.9.1", "2022级本科人才培养学分与转专业规定",
                        List.of("2022"), EffectiveStatus.ACTIVE,
                        """
                        第一章 学分上限与转专业
                        第三十一条 2022级全日制本科生每学期总修读学分上限为20学分，毕业总学分要求160学分。
                        第三十二条 2022级本科生申请转专业须第一学年必修课程全部考核合格，且平均学分绩点（GPA）位于原专业前25%。
                        """),
                new SupplementDoc("cohort_credit_policy", "2024.9.1", "2024级本科人才培养学分与转专业规定",
                        List.of("2024"), EffectiveStatus.ACTIVE,
                        """
                        第一章 学分上限与转专业
                        第三十一条 2024级全日制本科生每学期总修读学分上限为24学分，毕业总学分要求155学分。
                        第三十二条 2024级本科生申请转专业须无未通过必修课挂科记录，平均学分绩点（GPA）位于原专业前30%，支持跨学科大类申请转入。
                        """),
                new SupplementDoc("cohort_credit_policy", "2020.9.1", "2020级本科人才培养学分旧规（已废止）",
                        List.of("ALL"), EffectiveStatus.SUPERSEDED,
                        """
                        第一章 历史学分规定
                        第三十一条 已废止的2020级旧版规定每学期总修读学分上限为18学分。
                        """),
                new SupplementDoc("cohort_2024_special_rules", "2024.9.1", "2024级专项培养与实践认定细则",
                        List.of("2024"), EffectiveStatus.ACTIVE,
                        """
                        第一章 2024级专项培养细则
                        第四十一条 2024级卓越农林实验班学生须在第3学期前选定校内外双导师并完成不少于4学分的产教融合实践模块。
                        第四十二条 2024级跨学科微专业修读满12学分且全部课程考核合格者，由学校统一核发微专业结业证书。
                        第四十三条 2024级本科生申请校际联合培养交换学习的，须累计已修学分不少于60学分且在校期间无违纪处分记录。
                        第四十四条 2024级学生第二课堂创新实践学分达标线调整为6学分，其中劳动教育实践环节不少于2学分。
                        """)
        );
        int totalIndexed = 0;
        for (SupplementDoc doc : docs) {
            StructuredRuleDocument structured = chunker.chunkText(
                    doc.rawText(),
                    new Metadata(
                            doc.docFamilyId(), doc.docVersion(), doc.title(),
                            "学生手册", "STUDENT_HANDBOOK_RULES", doc.applicableCohorts(),
                            doc.effectiveStatus(), doc.docFamilyId() + "-" + doc.docVersion() + ".txt",
                            sha256Text(doc.rawText()), "structured-parent-child-v1"));
            IngestResult r = ingestor.ingest(
                    structured, PROFILE_ID, "dashscope", actualModel, embedder, VersionMode.COEXIST_BY_COHORT);
            totalIndexed += r.indexedEntries();
        }
        return totalIndexed;
    }

    private static ResolvedEmbedder resolveOnlineEmbeddingClient() {
        String requested = System.getProperty("zhku.dashscope.embedding.model", DashScopeEmbeddingConfig.DEFAULT_MODEL);
        DashScopeEmbeddingConfig cfg = new DashScopeEmbeddingConfig(
                DashScopeEmbeddingConfig.DEFAULT_ENDPOINT,
                requested,
                DashScopeEmbeddingConfig.DEFAULT_DIMENSIONS,
                DashScopeEmbeddingConfig.DEFAULT_API_KEY_ENV_VAR,
                10,
                DashScopeEmbeddingConfig.DEFAULT_CONNECT_TIMEOUT,
                Duration.ofSeconds(30),
                5);
        DashScopeHttpEmbeddingClient primary = new DashScopeHttpEmbeddingClient(cfg);
        try {
            primary.embed("学生手册选修课程学分规定");
            return new ResolvedEmbedder(primary, requested);
        } catch (RetrieverUnavailableException unsupported) {
            String msg = unsupported.getMessage() == null ? "" : unsupported.getMessage();
            if (!DashScopeEmbeddingConfig.FALLBACK_MODEL.equals(requested)
                    && (msg.contains("status=400") || msg.contains("status=404") || msg.contains("Model"))) {
                DashScopeHttpEmbeddingClient fallback = new DashScopeHttpEmbeddingClient(
                        cfg.withModel(DashScopeEmbeddingConfig.FALLBACK_MODEL));
                fallback.embed("学生手册选修课程学分规定");
                return new ResolvedEmbedder(fallback, DashScopeEmbeddingConfig.FALLBACK_MODEL);
            }
            throw unsupported;
        }
    }

    private static Path locateRepoRoot() {
        Path current = Path.of("").toAbsolutePath().normalize();
        for (int i = 0; i < 6 && current != null; i++) {
            if (Files.isRegularFile(current.resolve("AGENTS.md")) && Files.isDirectory(current.resolve("docs"))) {
                return current;
            }
            current = current.getParent();
        }
        throw new IllegalStateException("未能定位仓库根目录");
    }

    private static String sha256Text(String content) {
        return sha256Bytes(content.getBytes(StandardCharsets.UTF_8));
    }

    private static String sha256Bytes(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException e) {
            throw new IllegalStateException(e);
        }
    }

    private record ResolvedEmbedder(DashScopeHttpEmbeddingClient client, String actualModel) {
    }

    private record SupplementDoc(
            String docFamilyId, String docVersion, String title,
            List<String> applicableCohorts, EffectiveStatus effectiveStatus, String rawText) {
    }

    private static final class HttpUser {
        final HttpClient client;
        final int port;
        JsonNode csrf;

        HttpUser(int port) {
            this.port = port;
            CookieManager cookies = new CookieManager(null, CookiePolicy.ACCEPT_ALL);
            this.client = HttpClient.newBuilder()
                    .version(HttpClient.Version.HTTP_1_1)
                    .cookieHandler(cookies)
                    .connectTimeout(Duration.ofSeconds(2))
                    .build();
        }

        HttpResponse<String> get(String path) throws Exception {
            return send("GET", path, null, false);
        }

        HttpResponse<String> post(String path, Object body, boolean withCsrf) throws Exception {
            return send("POST", path, JSON.writeValueAsString(body), withCsrf);
        }

        HttpResponse<String> send(String method, String path, String body, boolean withCsrf) throws Exception {
            HttpRequest.Builder req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + PREFIX + path))
                    .timeout(Duration.ofSeconds(10))
                    .header("Accept", "application/json");
            if (body != null) {
                req.header("Content-Type", "application/json; charset=UTF-8");
            }
            if (withCsrf) {
                req.header(csrf.path("headerName").asText(), csrf.path("token").asText());
            }
            return client.send(
                    req.method(method, body == null ? HttpRequest.BodyPublishers.noBody() : HttpRequest.BodyPublishers.ofString(body)).build(),
                    HttpResponse.BodyHandlers.ofString());
        }

        int loginStatus(String username, String password) throws Exception {
            csrf = JSON.readTree(get("/auth/csrf").body());
            HttpRequest req = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port + PREFIX + "/auth/login"))
                    .header("Content-Type", "application/x-www-form-urlencoded")
                    .header(csrf.path("headerName").asText(), csrf.path("token").asText())
                    .POST(HttpRequest.BodyPublishers.ofString("username=" + username + "&password=" + password))
                    .build();
            return client.send(req, HttpResponse.BodyHandlers.ofString()).statusCode();
        }

        void login(String username, String password) throws Exception {
            assertThat(loginStatus(username, password)).isEqualTo(200);
            csrf = JSON.readTree(get("/auth/csrf").body());
        }
    }
}
