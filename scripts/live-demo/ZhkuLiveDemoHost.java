package livedemo;

import com.fasterxml.jackson.core.type.TypeReference;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.SerializationFeature;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.zhku.knowledge.controlled.PersistentStudentRuntimeController;
import com.zhku.knowledge.retrieval.EmbeddingClient;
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
import com.zhku.knowledge.retrieval.structured.PgHybridRuleRetriever.TimedRetrievalResult;
import com.zhku.knowledge.retrieval.structured.RuleHandbookChunkerCli;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalPort;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult;
import com.zhku.knowledge.retrieval.structured.StructuredRuleChunker;
import com.zhku.knowledge.retrieval.structured.StructuredRuleChunker.Metadata;
import com.zhku.knowledge.retrieval.structured.StructuredRuleDocument;
import com.zhku.knowledge.retrieval.structured.StructuredRuleDocument.EffectiveStatus;
import com.zhku.knowledge.ruleagent.DashScopeChatConfig;
import com.zhku.knowledge.ruleagent.DashScopeHttpRuleChatClient;
import com.zhku.knowledge.ruleagent.HybridOnlinePipelineConfig;
import com.zhku.knowledge.ruleagent.HybridOnlineRuleAgentFactory;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Evidence;
import com.zhku.knowledge.ruleagent.RuleAgentContract.TaskSnapshot;
import com.zhku.knowledge.ruleagent.RuleAgentTaskStore;
import com.zhku.knowledge.ruleagent.RuleChatClient;
import com.zhku.knowledge.ruleagent.web.RuleAgentControlledLaunchConfiguration;
import com.zhku.knowledge.ruleagent.web.RuleAgentHttpConfiguration;
import com.zhku.knowledge.ruleagent.web.RuleAgentTaskController;
import com.zhku.knowledge.rulecheck.RuleCheckEvidenceSnapshot;
import com.zhku.knowledge.rulecheck.RuleCheckLocatedEvidence;
import com.zhku.knowledge.rulecheck.RuleCheckOriginalEvidenceService;
import com.zhku.knowledge.rulecheck.RuleCheckVerifiedExcerpt;
import com.zhku.knowledge.rulecheck.web.RuleCheckAuthController;
import com.zhku.knowledge.security.PreviewIdentityRepository;
import com.zhku.knowledge.security.RuleCheckPreviewSecurityConfiguration;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.UUID;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.SpringBootConfiguration;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Import;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.security.crypto.bcrypt.BCryptPasswordEncoder;

/**
 * 持久化全量 ONLINE 真机联调宿主（支持幂等入库跳过、磁盘向量缓存与独立隔离 PG16 Web 服务）。
 *
 * <p>为什么独立于 {@code knowledge/src/main}：
 * <ul>
 *   <li>严禁改动生产业务代码或把联调默认账号/本地缓存逻辑带入生产打包；</li>
 *   <li>只连专用隔离容器 {@code zhku-live-demo-pg16}（{@code 127.0.0.1:55466/zhkuagent_live_demo}），
 *       显式拒绝共享库端口 {@code 54329}，保障开发库零风险。</li>
 * </ul>
 */
public final class ZhkuLiveDemoHost {

    private static final Logger LOG = LoggerFactory.getLogger(ZhkuLiveDemoHost.class);
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();
    private static final ObjectMapper PRETTY_JSON = new ObjectMapper()
            .findAndRegisterModules()
            .enable(SerializationFeature.INDENT_OUTPUT);

    private static final Pattern ISOLATED_DB_URL =
            Pattern.compile("^jdbc:postgresql://127\\.0\\.0\\.1:([0-9]{4,5})/zhkuagent_live_demo$");
    private static final int FORBIDDEN_SHARED_PORT = 54329;

    private static final String DEFAULT_DB_URL = "jdbc:postgresql://127.0.0.1:55466/zhkuagent_live_demo";
    private static final String DEFAULT_DB_USER = "zhkuagent";
    private static final String PROFILE_ID = "zhku-live-demo-online-1024";
    private static final String HANDBOOK_DOC_FAMILY = "zhku_student_handbook_2025";
    private static final String REFERENCE_REVISION = "2025.9.2";
    private static final String EXPECTED_HANDBOOK_SHA256 =
            "dd036279ca21beea40351815d21d6d49f1037448a4df45c95e1eb2f8b199f653";
    private static final int EXPECTED_MINIMUM_VECTORS = 1242;
    private static final String PREFIX = "/api/zhku/controlled-preview/v2";

    private static final String DEFAULT_DEMO_LOGIN = "demo-student";
    private static final String DEFAULT_DEMO_PASS = "ZhkuLiveDemo2025!!";

    private static final String EMBED_MODEL = "qwen3.7-text-embedding-flash";
    private static final String PRIMARY_RERANK_MODEL = "qwen3-rerank";
    private static final String FALLBACK_RERANK_MODEL = "qwen3.7-text-rerank";
    private static final String CHAT_MODEL = DashScopeChatConfig.DEFAULT_MODEL;

    private static final List<String> DEFAULT_PDF_CANDIDATES = List.of(
            "/mnt/d/alldesk/Projects/ZhkuAgent/worktrees/projects/SuperAgent-zhkuagent-mvp/data/raw/2025版学生手册2025.9.2.pdf",
            "/mnt/c/Users/nangua/Documents/Obsidian Vault/.trash/2025版学生手册2025.9.2.pdf"
    );
    private static final String FALLBACK_HANDBOOK_JSON_SEED = "/tmp/pr3-handbook-audit/handbook-2025.json";

    private ZhkuLiveDemoHost() {
    }

    public static void main(String[] args) throws Exception {
        if (args.length != 1) {
            throw new IllegalArgumentException("Expected exactly one argument: --ingest-only or --serve");
        }
        String dbUrl = verifyIsolatedDbUrl(envOr("ZHKU_LIVE_DEMO_DB_URL", DEFAULT_DB_URL));
        String dbUser = envOr("ZHKU_LIVE_DEMO_DB_USER", DEFAULT_DB_USER);
        String dbPassword = requireEnv("ZHKU_DB_PASSWORD");
        requireEnv(DashScopeEmbeddingConfig.DEFAULT_API_KEY_ENV_VAR);

        if ("--ingest-only".equals(args[0])) {
            ingestOnly(dbUrl, dbUser, dbPassword);
            return;
        }
        if ("--serve".equals(args[0])) {
            serve(dbUrl, dbUser, dbPassword);
            return;
        }
        throw new IllegalArgumentException("Unsupported mode: " + args[0]);
    }

    private static void ingestOnly(String dbUrl, String dbUser, String dbPassword) throws Exception {
        long startedMs = System.currentTimeMillis();
        Path cacheDir = resolveCacheDir();
        Path vectorCacheDir = cacheDir.resolve("vectors");
        Path handbookJsonCache = cacheDir.resolve("handbook-2025.json");
        String demoLogin = envOr("ZHKU_DEMO_LOGIN", DEFAULT_DEMO_LOGIN);
        String demoPass = envOr("ZHKU_DEMO_PASS", DEFAULT_DEMO_PASS);

        try (HikariDataSource ds = createPool(dbUrl, dbUser, dbPassword, "zhku-live-demo-ingest")) {
            JdbcTemplate jdbc = new JdbcTemplate(ds);

            System.out.println("Running Flyway migrations V1-V25 on " + dbUrl + " ...");
            var flywayResult = Flyway.configure()
                    .dataSource(dbUrl, dbUser, dbPassword)
                    .locations("classpath:db/migration")
                    .outOfOrder(true)
                    .load()
                    .migrate();
            System.out.println("Flyway migrations applied: " + flywayResult.migrationsExecuted
                    + ", targetVersion=" + flywayResult.targetSchemaVersion);

            ensureDemoAccount(jdbc, demoLogin, demoPass);

            // 统计有效 embedding_1024 总数（包含 2020 历史对照条目在内共 1,242 条，不能只按 ACTIVE 过滤以免少算 1 条导致反复重灌）。
            int validVectors = queryInt(
                    jdbc,
                    "SELECT count(*) FROM retrieval_index_entry WHERE profile_id = ? AND embedding_1024 IS NOT NULL",
                    PROFILE_ID);
            int demoUserReady = queryInt(
                    jdbc,
                    "SELECT count(*) FROM preview_identity WHERE login_name = ? AND enabled = TRUE",
                    demoLogin);
            int totalChunks = queryInt(jdbc, "SELECT count(*) FROM knowledge_chunk");

            if (validVectors >= EXPECTED_MINIMUM_VECTORS && demoUserReady >= 1) {
                System.out.println("INGEST_SKIPPED profile=" + PROFILE_ID
                        + " valid_embedding_1024=" + validVectors
                        + " total_chunks=" + totalChunks
                        + " demo_user=ready embedding_api_calls=0");
                syncVectorCacheFromDatabase(jdbc, vectorCacheDir, EMBED_MODEL, validVectors);
                return;
            }

            ResolvedEmbedder resolved = resolveOnlineEmbeddingClient();
            DiskVectorCacheEmbeddingClient cachedEmbedder = new DiskVectorCacheEmbeddingClient(
                    resolved.client(), vectorCacheDir, 10, 80L);
            var ingestor = new JdbcStructuredRuleIngestor(ds);

            if (!sourceExists(jdbc, HANDBOOK_DOC_FAMILY, REFERENCE_REVISION)) {
                StructuredRuleDocument handbook = loadOrChunkFullHandbook(handbookJsonCache);
                IngestResult handbookResult = ingestor.ingest(
                        handbook,
                        PROFILE_ID,
                        "dashscope",
                        resolved.actualModel(),
                        cachedEmbedder,
                        VersionMode.COEXIST_BY_COHORT);
                System.out.println("Ingested 2025 full handbook: parents=" + handbookResult.parentChunks()
                        + ", children=" + handbookResult.childChunks()
                        + ", indexedEntries=" + handbookResult.indexedEntries());
            } else {
                System.out.println("Source already present, skipping 2025 full handbook ingest.");
            }

            int supplementIndexed = ingestMissingCohortSupplements(
                    jdbc, ingestor, cachedEmbedder, resolved.actualModel());

            jdbc.execute("ANALYZE knowledge_source");
            jdbc.execute("ANALYZE knowledge_chunk");
            jdbc.execute("ANALYZE retrieval_index_entry");

            int finalChunks = queryInt(jdbc, "SELECT count(*) FROM knowledge_chunk");
            int finalVectors = queryInt(
                    jdbc,
                    "SELECT count(*) FROM retrieval_index_entry WHERE profile_id = ? AND embedding_1024 IS NOT NULL",
                    PROFILE_ID);
            if (finalVectors < EXPECTED_MINIMUM_VECTORS) {
                throw new IllegalStateException("入库后有效向量不足预期: actual=" + finalVectors
                        + ", expected>=" + EXPECTED_MINIMUM_VECTORS);
            }
            DiskVectorCacheEmbeddingClient.Stats stats = cachedEmbedder.stats();
            long elapsedMs = System.currentTimeMillis() - startedMs;
            System.out.println("INGEST_COMPLETED profile=" + PROFILE_ID
                    + " total_chunks=" + finalChunks
                    + " valid_embedding_1024=" + finalVectors
                    + " supplement_indexed=" + supplementIndexed
                    + " api_batches=" + stats.apiBatches()
                    + " cache_hits=" + stats.cacheHits()
                    + " cache_misses=" + stats.cacheMisses()
                    + " elapsed_ms=" + elapsedMs);
        }
    }

    private static void serve(String dbUrl, String dbUser, String dbPassword) {
        int port = resolveServerPort();
        var app = new SpringApplication(OnlineHttpApp.class);
        app.setAdditionalProfiles("zhku-rule-check-preview");

        var props = new HashMap<String, Object>();
        props.put("zhku.live-demo.db-url", dbUrl);
        props.put("zhku.live-demo.db-user", dbUser);
        props.put("zhku.live-demo.db-password", dbPassword);
        props.put("server.port", String.valueOf(port));
        props.put("server.address", "127.0.0.1");
        props.put("server.servlet.context-path", "/api");
        props.put("server.servlet.session.timeout", "15m");
        props.put("server.servlet.session.persistent", "false");
        props.put("server.servlet.session.tracking-modes", "cookie");
        props.put("server.servlet.session.cookie.name", "ZHKU_RULE_CHECK_SESSION");
        props.put("server.servlet.session.cookie.path", PREFIX);
        props.put("server.servlet.session.cookie.http-only", "true");
        props.put("server.servlet.session.cookie.secure", "false");
        props.put("server.servlet.session.cookie.same-site", "strict");
        props.put("zhku.rule-check-preview.enabled", "true");
        props.put("zhku.persistent-student.enabled", "true");
        props.put("zhku.rule-agent-http.enabled", "true");
        props.put("zhku.rule-agent-launch.enabled", "true");
        props.put("zhku.rule-agent-http.online-enabled", "false");
        props.put("zhku.rule-agent-http.reviewed-tools-enabled", "false");
        props.put(RuleAgentControlledLaunchConfiguration.MODE_PROPERTY, RuleAgentControlledLaunchConfiguration.ONLINE);
        props.put("spring.flyway.enabled", "false");
        props.put("spring.config.location", "optional:classpath:/live-demo-no-config.yml");
        props.put("spring.main.allow-bean-definition-overriding", "true");
        props.put("logging.level.root", "WARN");
        props.put("logging.level.com.zhku.knowledge.ruleagent", "INFO");
        props.put("logging.level.com.zhku.knowledge.retrieval.structured", "INFO");
        props.put("logging.level.livedemo", "INFO");
        app.setDefaultProperties(props);

        app.run("--spring.config.location=optional:classpath:/live-demo-no-config.yml");
    }

    @SpringBootConfiguration(proxyBeanMethods = false)
    @EnableAutoConfiguration(exclude = {DataSourceAutoConfiguration.class, UserDetailsServiceAutoConfiguration.class})
    @Import({
            RuleCheckPreviewSecurityConfiguration.class,
            RuleCheckAuthController.class,
            RuleAgentHttpConfiguration.class,
            RuleAgentControlledLaunchConfiguration.class,
            PersistentStudentRuntimeController.class
    })
    static class OnlineHttpApp {

        @Bean
        Clock clock() {
            return Clock.systemUTC();
        }

        @Bean(destroyMethod = "close")
        HikariDataSource dataSource(org.springframework.core.env.Environment env) {
            return createPool(
                    env.getRequiredProperty("zhku.live-demo.db-url"),
                    env.getRequiredProperty("zhku.live-demo.db-user"),
                    env.getRequiredProperty("zhku.live-demo.db-password"),
                    "zhku-live-demo-hikari");
        }

        @Bean
        PreviewIdentityRepository identities(org.springframework.core.env.Environment env) {
            // 身份查询使用独立直连，避免轮询鉴权干扰业务池观测。
            var identityDs = new DriverManagerDataSource(
                    env.getRequiredProperty("zhku.live-demo.db-url"),
                    env.getRequiredProperty("zhku.live-demo.db-user"),
                    env.getRequiredProperty("zhku.live-demo.db-password"));
            return new PreviewIdentityRepository(identityDs);
        }

        @Bean(name = RuleAgentControlledLaunchConfiguration.ONLINE_FACTORY_BEAN)
        RuleAgentTaskStore.Factory ruleAgentOnlineHttpFactory(DataSource dataSource) {
            // 查询侧严格使用未缓存的实时向量请求，保证线上体感与真实延迟可观测。
            DashScopeEmbeddingConfig embedCfg = new DashScopeEmbeddingConfig(
                    DashScopeEmbeddingConfig.DEFAULT_ENDPOINT,
                    EMBED_MODEL,
                    DashScopeEmbeddingConfig.DEFAULT_DIMENSIONS,
                    DashScopeEmbeddingConfig.DEFAULT_API_KEY_ENV_VAR,
                    10,
                    DashScopeEmbeddingConfig.DEFAULT_CONNECT_TIMEOUT,
                    Duration.ofSeconds(30),
                    5);
            var embedder = new DashScopeHttpEmbeddingClient(embedCfg);

            var reranker = new DashScopeHttpRulePassageReranker(new DashScopeRerankConfig(
                    true,
                    DashScopeRerankConfig.DEFAULT_ENDPOINT,
                    PRIMARY_RERANK_MODEL,
                    DashScopeRerankConfig.DEFAULT_API_KEY_ENV_VAR,
                    HybridOnlinePipelineConfig.DEFAULT_TOP_K,
                    DashScopeRerankConfig.DEFAULT_INSTRUCT,
                    Duration.ofSeconds(5),
                    Duration.ofSeconds(10),
                    Protocol.OPENAI_COMPATIBLE,
                    FALLBACK_RERANK_MODEL));

            var rawRetriever = new PgHybridRuleRetriever(dataSource, PROFILE_ID, embedder, reranker);
            RuleRetrievalPort loggingRetriever = request -> {
                TimedRetrievalResult timed = rawRetriever.retrieveWithTelemetry(request);
                RuleRetrievalResult r = timed.result();
                LOG.info("[LIVE_RETRIEVE] trace={} cohort={} retrievalMs={} rerankMs={} passages={} conflicts={} rerankApplied={} rerankDegraded={} fallback={}",
                        request.traceId(), request.cohort(), timed.retrievalMs(), timed.rerankMs(),
                        r.passages().size(), r.versionConflicts().size(),
                        r.rerankApplied(), r.rerankDegraded(), r.rerankFallbackReason());
                return timed;
            };

            var rawChat = new DashScopeHttpRuleChatClient(DashScopeChatConfig.defaults().withModel(CHAT_MODEL));
            RuleChatClient loggingChat = new RuleChatClient() {
                @Override
                public ChatResponse complete(ChatRequest request) {
                    ChatResponse response = rawChat.complete(request);
                    LOG.info("[LIVE_CHAT] trace={} model={} latencyMs={} promptTokens={} completionTokens={}",
                            request.traceId(), response.model(), response.latencyMs(),
                            response.usage().promptTokens(), response.usage().completionTokens());
                    return response;
                }

                @Override
                public String model() {
                    return rawChat.model();
                }
            };

            return new HybridOnlineRuleAgentFactory(
                    loggingRetriever,
                    loggingChat,
                    HybridOnlinePipelineConfig.defaults(),
                    EMBED_MODEL,
                    PRIMARY_RERANK_MODEL);
        }

        @Bean
        RuleAgentTaskController.OriginalReader originalReader(
                DataSource dataSource,
                ObjectProvider<RuleAgentTaskStore> storeProvider) {
            JdbcTemplate readerJdbc = new JdbcTemplate(dataSource);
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
        RuleCheckOriginalEvidenceService locator(DataSource dataSource) {
            JdbcTemplate readerJdbc = new JdbcTemplate(dataSource);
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

    private static void ensureDemoAccount(JdbcTemplate jdbc, String demoLogin, String demoPass) {
        int existing = queryInt(jdbc, "SELECT count(*) FROM preview_identity WHERE login_name = ?", demoLogin);
        if (existing == 0) {
            var encoder = new BCryptPasswordEncoder();
            int inserted = jdbc.update(
                    "INSERT INTO preview_identity(user_id,login_name,password_hash,role,enabled) "
                            + "VALUES (?,?,?,'USER',true) ON CONFLICT (login_name) DO NOTHING",
                    UUID.randomUUID(), demoLogin, encoder.encode(demoPass));
            System.out.println("Seeded demo account '" + demoLogin + "' (insertedRows=" + inserted + ")");
            return;
        }
        int enabled = queryInt(
                jdbc, "SELECT count(*) FROM preview_identity WHERE login_name = ? AND enabled = TRUE", demoLogin);
        if (enabled == 0) {
            // V19 触发器要求变更 enabled 时必须逐次递增 auth_revision。
            jdbc.update(
                    "UPDATE preview_identity SET enabled = TRUE, auth_revision = auth_revision + 1 WHERE login_name = ?",
                    demoLogin);
            System.out.println("Re-enabled demo account '" + demoLogin + "'");
        } else {
            System.out.println("Demo account '" + demoLogin + "' already ready.");
        }
    }

    private static boolean sourceExists(JdbcTemplate jdbc, String docFamilyId, String docVersion) {
        return queryInt(
                jdbc,
                "SELECT count(*) FROM knowledge_source WHERE doc_family_id = ? AND doc_version = ?",
                docFamilyId, docVersion) > 0;
    }

    private static StructuredRuleDocument loadOrChunkFullHandbook(Path handbookJsonCache) throws IOException {
        if (Files.isRegularFile(handbookJsonCache)) {
            StructuredRuleDocument loaded = JSON.readValue(handbookJsonCache.toFile(), StructuredRuleDocument.class);
            if (EXPECTED_HANDBOOK_SHA256.equalsIgnoreCase(loaded.sourceSha256())) {
                return loaded;
            }
        }
        Path seedJson = Path.of(FALLBACK_HANDBOOK_JSON_SEED);
        if (Files.isRegularFile(seedJson)) {
            StructuredRuleDocument loaded = JSON.readValue(seedJson.toFile(), StructuredRuleDocument.class);
            if (EXPECTED_HANDBOOK_SHA256.equalsIgnoreCase(loaded.sourceSha256())) {
                Files.createDirectories(handbookJsonCache.getParent());
                atomicWrite(handbookJsonCache, Files.readAllBytes(seedJson));
                return loaded;
            }
        }
        Path pdfPath = resolveHandbookPdfPath();
        byte[] pdfBytes = Files.readAllBytes(pdfPath);
        if (!EXPECTED_HANDBOOK_SHA256.equalsIgnoreCase(sha256Bytes(pdfBytes))) {
            throw new IllegalStateException("学生手册 PDF SHA-256 与预期不符: " + pdfPath);
        }
        Files.createDirectories(handbookJsonCache.getParent());
        return RuleHandbookChunkerCli.run(new String[] {
                "--input", pdfPath.toString(),
                "--doc-family", HANDBOOK_DOC_FAMILY,
                "--doc-version", REFERENCE_REVISION,
                "--title", "2025版学生手册",
                "--cohorts", "ALL",
                "--effective-status", "ACTIVE",
                "--output-json", handbookJsonCache.toString()
        });
    }

    private static Path resolveHandbookPdfPath() {
        List<String> candidates = new ArrayList<>();
        String envPdf = System.getenv("ZHKU_HANDBOOK_PDF");
        if (envPdf != null && !envPdf.isBlank()) {
            candidates.add(envPdf.strip());
        }
        String propPdf = System.getProperty("zhku.handbook.pdf");
        if (propPdf != null && !propPdf.isBlank()) {
            candidates.add(propPdf.strip());
        }
        candidates.addAll(DEFAULT_PDF_CANDIDATES);
        for (String candidate : candidates) {
            Path path = Path.of(candidate).toAbsolutePath().normalize();
            if (Files.isRegularFile(path)) {
                return path;
            }
        }
        throw new IllegalStateException("未找到 2025 版学生手册 PDF 原件，可通过 ZHKU_HANDBOOK_PDF 指定路径。");
    }

    private static int ingestMissingCohortSupplements(
            JdbcTemplate jdbc,
            JdbcStructuredRuleIngestor ingestor,
            EmbeddingClient embedder,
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
            if (sourceExists(jdbc, doc.docFamilyId(), doc.docVersion())) {
                continue;
            }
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

    private static void syncVectorCacheFromDatabase(
            JdbcTemplate jdbc, Path vectorCacheDir, String model, int dbValidVectors) {
        try {
            Files.createDirectories(vectorCacheDir);
            String safeModel = model.replaceAll("[^A-Za-z0-9._-]", "_");
            Path cacheFile = vectorCacheDir.resolve("embeddings-" + safeModel + "-"
                    + DashScopeEmbeddingConfig.DEFAULT_DIMENSIONS + ".json");
            Path statsFile = vectorCacheDir.resolve("ingest-stats-" + safeModel + "-"
                    + DashScopeEmbeddingConfig.DEFAULT_DIMENSIONS + ".json");

            if (Files.isRegularFile(cacheFile) && Files.isRegularFile(statsFile)) {
                DiskVectorCacheEmbeddingClient.Stats existingStats =
                        JSON.readValue(statsFile.toFile(), DiskVectorCacheEmbeddingClient.Stats.class);
                if (existingStats != null && existingStats.totalRequested() >= dbValidVectors
                        && existingStats.cachedVectorCount() > 0) {
                    System.out.println("VECTOR_CACHE_READY cache_file=" + cacheFile
                            + " cached_vectors=" + existingStats.cachedVectorCount()
                            + " embedding_api_calls=0");
                    return;
                }
            }

            Map<String, float[]> exported = new LinkedHashMap<>();
            jdbc.query(
                    """
                    SELECT c.content AS content, e.embedding_1024::text AS vec_text
                    FROM retrieval_index_entry e
                    JOIN knowledge_chunk c ON c.id = e.chunk_id
                    WHERE e.profile_id = ?
                      AND e.embedding_1024 IS NOT NULL
                    ORDER BY e.created_at, e.id
                    """,
                    rs -> {
                        String content = rs.getString("content");
                        String vecText = rs.getString("vec_text");
                        if (content != null && vecText != null) {
                            exported.put(sha256Text(content.strip()), parsePgVector(vecText));
                        }
                    },
                    PROFILE_ID);

            if (exported.isEmpty()) {
                return;
            }
            atomicWrite(cacheFile, JSON.writeValueAsBytes(exported));
            var stats = new DiskVectorCacheEmbeddingClient.Stats(
                    model,
                    DashScopeEmbeddingConfig.DEFAULT_DIMENSIONS,
                    10,
                    dbValidVectors,
                    dbValidVectors,
                    0,
                    0,
                    0,
                    0L,
                    exported.size(),
                    true,
                    cacheFile.getFileName().toString(),
                    Instant.now().toString());
            byte[] statsBytes = (PRETTY_JSON.writeValueAsString(stats).replace("\r\n", "\n") + "\n")
                    .getBytes(StandardCharsets.UTF_8);
            atomicWrite(statsFile, statsBytes);
            System.out.println("VECTOR_CACHE_SYNCED cache_file=" + cacheFile
                    + " cached_vectors=" + exported.size()
                    + " embedding_api_calls=0");
        } catch (IOException ex) {
            throw new IllegalStateException("同步向量缓存至磁盘失败: " + vectorCacheDir, ex);
        }
    }

    private static float[] parsePgVector(String raw) {
        String trimmed = raw.strip();
        if (trimmed.startsWith("[") && trimmed.endsWith("]")) {
            trimmed = trimmed.substring(1, trimmed.length() - 1);
        }
        String[] parts = trimmed.split(",");
        if (parts.length != DashScopeEmbeddingConfig.DEFAULT_DIMENSIONS) {
            throw new IllegalStateException("数据库向量维度异常: " + parts.length);
        }
        float[] vec = new float[parts.length];
        for (int i = 0; i < parts.length; i++) {
            vec[i] = Float.parseFloat(parts[i].strip());
        }
        return vec;
    }

    private static ResolvedEmbedder resolveOnlineEmbeddingClient() {
        DashScopeEmbeddingConfig cfg = new DashScopeEmbeddingConfig(
                DashScopeEmbeddingConfig.DEFAULT_ENDPOINT,
                EMBED_MODEL,
                DashScopeEmbeddingConfig.DEFAULT_DIMENSIONS,
                DashScopeEmbeddingConfig.DEFAULT_API_KEY_ENV_VAR,
                10,
                DashScopeEmbeddingConfig.DEFAULT_CONNECT_TIMEOUT,
                Duration.ofSeconds(30),
                5);
        DashScopeHttpEmbeddingClient primary = new DashScopeHttpEmbeddingClient(cfg);
        try {
            primary.embed("学生手册选修课程学分规定");
            return new ResolvedEmbedder(primary, EMBED_MODEL);
        } catch (RetrieverUnavailableException unsupported) {
            String msg = unsupported.getMessage() == null ? "" : unsupported.getMessage();
            if (msg.contains("status=400") || msg.contains("status=404") || msg.contains("Model")) {
                DashScopeHttpEmbeddingClient fallback = new DashScopeHttpEmbeddingClient(
                        cfg.withModel(DashScopeEmbeddingConfig.FALLBACK_MODEL));
                fallback.embed("学生手册选修课程学分规定");
                return new ResolvedEmbedder(fallback, DashScopeEmbeddingConfig.FALLBACK_MODEL);
            }
            throw unsupported;
        }
    }

    private static HikariDataSource createPool(String dbUrl, String dbUser, String dbPassword, String poolName) {
        HikariConfig hc = new HikariConfig();
        hc.setJdbcUrl(dbUrl);
        hc.setUsername(dbUser);
        hc.setPassword(dbPassword);
        hc.setMaximumPoolSize(12);
        hc.setPoolName(poolName);
        return new HikariDataSource(hc);
    }

    private static String verifyIsolatedDbUrl(String url) {
        Matcher matcher = ISOLATED_DB_URL.matcher(url);
        if (!matcher.matches()) {
            throw new IllegalArgumentException("仅允许连接隔离真机联调库 zhkuagent_live_demo (127.0.0.1)");
        }
        int port = Integer.parseInt(matcher.group(1));
        if (port == FORBIDDEN_SHARED_PORT) {
            throw new IllegalArgumentException("严禁连接共享开发库端口 54329");
        }
        return url;
    }

    private static int resolveServerPort() {
        int port = Integer.parseInt(envOr("ZHKU_LIVE_DEMO_PORT", "8124"));
        if (port < 1024 || port > 65535) {
            throw new IllegalArgumentException("监听端口非法: " + port);
        }
        return port;
    }

    private static Path resolveCacheDir() {
        String raw = envOr("ZHKU_LIVE_DEMO_CACHE_DIR",
                Path.of(System.getProperty("user.home"), ".cache", "zhku-live-demo").toString());
        return Path.of(raw).toAbsolutePath().normalize();
    }

    private static int queryInt(JdbcTemplate jdbc, String sql, Object... args) {
        Integer count = jdbc.queryForObject(sql, Integer.class, args);
        return count == null ? 0 : count;
    }

    private static String requireEnv(String name) {
        String val = System.getenv(name);
        if (val == null || val.isBlank()) {
            throw new IllegalStateException("缺少必要环境变量: " + name);
        }
        return val.strip();
    }

    private static String envOr(String name, String fallback) {
        String val = System.getenv(name);
        return (val == null || val.isBlank()) ? fallback : val.strip();
    }

    private static String sha256Text(String content) {
        return sha256Bytes(content.getBytes(StandardCharsets.UTF_8));
    }

    private static String sha256Bytes(byte[] bytes) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(bytes);
            return HexFormat.of().formatHex(digest);
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("缺少 SHA-256 算法", ex);
        }
    }

    private static void atomicWrite(Path target, byte[] bytes) throws IOException {
        Path tmp = target.resolveSibling(target.getFileName() + ".tmp");
        Files.write(tmp, bytes);
        try {
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException fallback) {
            Files.move(tmp, target, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    private record ResolvedEmbedder(DashScopeHttpEmbeddingClient client, String actualModel) {
    }

    private record SupplementDoc(
            String docFamilyId,
            String docVersion,
            String title,
            List<String> applicableCohorts,
            EffectiveStatus effectiveStatus,
            String rawText) {
    }

    /**
     * 入库专用磁盘向量缓存包装器：缓存落盘到仓库外 {@code ~/.cache/zhku-live-demo/vectors/}，
     * 即使销毁重建容器也可 0 Token 极速恢复。
     */
    private static final class DiskVectorCacheEmbeddingClient implements EmbeddingClient {

        private static final TypeReference<Map<String, float[]>> CACHE_MAP_TYPE = new TypeReference<>() { };

        public record Stats(
                String model,
                int dimensions,
                int batchSize,
                int totalRequested,
                int cacheHits,
                int cacheMisses,
                int apiBatches,
                int totalEmbeddingTokens,
                long embeddingElapsedMs,
                int cachedVectorCount,
                boolean cacheReused,
                String cacheFileName,
                String generatedAt
        ) {
        }

        private final DashScopeHttpEmbeddingClient delegate;
        private final Path cacheDir;
        private final Path cacheFile;
        private final Path statsFile;
        private final int batchSize;
        private final long interBatchDelayMs;
        private final Map<String, float[]> vectorsByHash = new LinkedHashMap<>();

        private int totalRequested;
        private int cacheHits;
        private int cacheMisses;
        private int apiBatches;
        private long embeddingElapsedMs;
        private int sessionTokens;
        private Stats previousRecordedStats;

        DiskVectorCacheEmbeddingClient(
                DashScopeHttpEmbeddingClient delegate,
                Path cacheDir,
                int batchSize,
                long interBatchDelayMs
        ) throws IOException {
            this.delegate = Objects.requireNonNull(delegate, "delegate 不能为空");
            this.cacheDir = Objects.requireNonNull(cacheDir, "cacheDir 不能为空").toAbsolutePath().normalize();
            this.batchSize = batchSize;
            this.interBatchDelayMs = Math.max(0L, interBatchDelayMs);
            String safeModel = delegate.model().replaceAll("[^A-Za-z0-9._-]", "_");
            this.cacheFile = this.cacheDir.resolve("embeddings-" + safeModel + "-" + delegate.dimensions() + ".json");
            this.statsFile = this.cacheDir.resolve("ingest-stats-" + safeModel + "-" + delegate.dimensions() + ".json");
            loadExisting();
        }

        @Override
        public int dimensions() {
            return delegate.dimensions();
        }

        @Override
        public float[] embed(String text) {
            return embedAll(List.of(text)).getFirst();
        }

        @Override
        public synchronized List<float[]> embedAll(List<String> texts) {
            Objects.requireNonNull(texts, "texts 不能为空");
            if (texts.isEmpty()) {
                return List.of();
            }

            List<String> hashes = new ArrayList<>(texts.size());
            Map<String, String> missingByHash = new LinkedHashMap<>();
            Set<String> seenInRequest = new LinkedHashSet<>();

            for (String raw : texts) {
                if (raw == null || raw.isBlank()) {
                    throw new IllegalArgumentException("待向量化文本不能为空");
                }
                String clean = raw.strip();
                String hash = sha256Text(clean);
                hashes.add(hash);
                totalRequested++;
                if (vectorsByHash.containsKey(hash)) {
                    cacheHits++;
                } else {
                    cacheMisses++;
                    if (seenInRequest.add(hash)) {
                        missingByHash.put(hash, clean);
                    }
                }
            }

            if (!missingByHash.isEmpty()) {
                List<Map.Entry<String, String>> missingEntries = new ArrayList<>(missingByHash.entrySet());
                int batchesSinceFlush = 0;
                for (int from = 0; from < missingEntries.size(); from += batchSize) {
                    int to = Math.min(missingEntries.size(), from + batchSize);
                    List<Map.Entry<String, String>> slice = missingEntries.subList(from, to);
                    List<String> batchTexts = slice.stream().map(Map.Entry::getValue).toList();

                    int tokensBefore = delegate.cumulativeTotalTokens();
                    long startedNs = System.nanoTime();
                    List<float[]> batchVectors = delegate.embedAll(batchTexts);
                    embeddingElapsedMs += Math.max(0L, (System.nanoTime() - startedNs) / 1_000_000L);
                    sessionTokens += Math.max(0, delegate.cumulativeTotalTokens() - tokensBefore);
                    apiBatches++;
                    batchesSinceFlush++;

                    if (batchVectors.size() != slice.size()) {
                        throw new IllegalStateException("向量返回数量不匹配: expected=" + slice.size()
                                + ", actual=" + batchVectors.size());
                    }
                    for (int i = 0; i < slice.size(); i++) {
                        float[] vec = batchVectors.get(i);
                        if (vec == null || vec.length != dimensions()) {
                            throw new IllegalStateException("向量维度不匹配: expected=" + dimensions());
                        }
                        vectorsByHash.put(slice.get(i).getKey(), vec);
                    }

                    // 每 20 批（200 条）增量落盘，防止网络抖动中断导致重复消耗 Token。
                    if (batchesSinceFlush >= 20) {
                        persistSafe();
                        batchesSinceFlush = 0;
                    }
                    if (interBatchDelayMs > 0L && to < missingEntries.size()) {
                        try {
                            Thread.sleep(interBatchDelayMs);
                        } catch (InterruptedException interrupted) {
                            Thread.currentThread().interrupt();
                            throw new IllegalStateException("向量化批间节流等待被中断", interrupted);
                        }
                    }
                }
                persistSafe();
            } else {
                persistStatsSafe();
            }

            List<float[]> result = new ArrayList<>(hashes.size());
            for (String h : hashes) {
                result.add(vectorsByHash.get(h).clone());
            }
            return result;
        }

        synchronized Stats stats() {
            boolean reused = apiBatches == 0 && cacheHits > 0 && previousRecordedStats != null;
            int effectiveTokens = sessionTokens > 0
                    ? sessionTokens
                    : (previousRecordedStats != null ? previousRecordedStats.totalEmbeddingTokens() : 0);
            int effectiveBatches = apiBatches > 0
                    ? apiBatches
                    : (previousRecordedStats != null ? previousRecordedStats.apiBatches() : 0);
            long effectiveElapsed = embeddingElapsedMs > 0L
                    ? embeddingElapsedMs
                    : (previousRecordedStats != null ? previousRecordedStats.embeddingElapsedMs() : 0L);

            return new Stats(
                    delegate.model(),
                    delegate.dimensions(),
                    batchSize,
                    totalRequested,
                    cacheHits,
                    cacheMisses,
                    effectiveBatches,
                    effectiveTokens,
                    effectiveElapsed,
                    vectorsByHash.size(),
                    reused,
                    cacheFile.getFileName().toString(),
                    Instant.now().toString()
            );
        }

        private void loadExisting() throws IOException {
            Files.createDirectories(cacheDir);
            if (Files.isRegularFile(cacheFile)) {
                Map<String, float[]> loaded = JSON.readValue(cacheFile.toFile(), CACHE_MAP_TYPE);
                if (loaded != null) {
                    for (Map.Entry<String, float[]> e : loaded.entrySet()) {
                        if (e.getValue() != null && e.getValue().length == dimensions()) {
                            vectorsByHash.put(e.getKey(), e.getValue());
                        }
                    }
                }
            }
            if (Files.isRegularFile(statsFile)) {
                try {
                    previousRecordedStats = JSON.readValue(statsFile.toFile(), Stats.class);
                } catch (IOException ignored) {
                    previousRecordedStats = null;
                }
            }
        }

        private void persistSafe() {
            try {
                Files.createDirectories(cacheDir);
                atomicWrite(cacheFile, JSON.writeValueAsBytes(vectorsByHash));
                persistStatsSafe();
            } catch (IOException ex) {
                throw new IllegalStateException("写入向量缓存失败: " + cacheFile, ex);
            }
        }

        private void persistStatsSafe() {
            try {
                Files.createDirectories(cacheDir);
                Stats current = stats();
                byte[] bytes = (PRETTY_JSON.writeValueAsString(current).replace("\r\n", "\n") + "\n")
                        .getBytes(StandardCharsets.UTF_8);
                atomicWrite(statsFile, bytes);
            } catch (IOException ex) {
                throw new IllegalStateException("写入向量缓存统计失败: " + statsFile, ex);
            }
        }
    }
}
