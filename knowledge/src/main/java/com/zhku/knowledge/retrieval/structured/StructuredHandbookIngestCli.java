package com.zhku.knowledge.retrieval.structured;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.zhku.knowledge.retrieval.EmbeddingClient;
import com.zhku.knowledge.retrieval.structured.JdbcStructuredRuleIngestor.IngestResult;
import com.zhku.knowledge.retrieval.structured.JdbcStructuredRuleIngestor.VersionMode;
import com.zhku.knowledge.retrieval.structured.StructuredRuleDocument.ChunkRole;
import com.zhku.knowledge.retrieval.structured.StructuredRuleDocument.EffectiveStatus;
import com.zhku.knowledge.retrieval.structured.StructuredRuleDocument.StructuredRuleChunk;
import java.io.IOException;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Timestamp;
import java.time.Clock;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
import java.util.function.Function;
import java.util.regex.Pattern;
import javax.sql.DataSource;
import org.flywaydb.core.Flyway;

/**
 * 生产可用的全量学生手册结构化入库 CLI。
 *
 * <p>为什么独立提供生产 CLI 而不复用联调脚本 {@code ZhkuLiveDemoHost}：
 * <ul>
 *   <li>严禁硬编码库名、自动种入演示账号或夹带测试用跨年级补丁文档；</li>
 *   <li>数据库密码与模型密钥仅由进程环境变量继承，拒绝命令行或 JDBC URL 透传；</li>
 *   <li>默认拒绝连接本机共享演示库端口 {@code 54329}，并在外调 Embedding 前完成幂等检查，
 *       避免重复入库造成重复切片或无效 Token 消耗。</li>
 * </ul>
 */
public final class StructuredHandbookIngestCli {

    public static final String DEFAULT_PROFILE_ID = "zhku-handbook-2025-1024";
    public static final String DEFAULT_DOC_FAMILY = "zhku_student_handbook_2025";
    public static final String DEFAULT_DOC_VERSION = "2025.9.2";
    public static final String DEFAULT_TITLE = "2025版学生手册";
    public static final String DEFAULT_SOURCE_TYPE = "学生手册";
    public static final String DEFAULT_KNOWLEDGE_SCOPE = "STUDENT_HANDBOOK_RULES";
    public static final String DEFAULT_CHUNKING_VERSION = "structured-parent-child-v1";
    public static final String DEFAULT_PROVIDER = "dashscope";
    public static final long DEFAULT_INTER_BATCH_DELAY_MS = 80L;

    private static final int FORBIDDEN_SHARED_LOCAL_PORT = 54329;
    private static final Pattern PROFILE_ID_PATTERN = Pattern.compile("[A-Za-z0-9._-]{1,128}");
    private static final Pattern DB_NAME_PATTERN = Pattern.compile("[a-z][a-z0-9_]{0,62}");
    private static final Pattern DB_USER_PATTERN = Pattern.compile("[A-Za-z_][A-Za-z0-9_]{0,62}");
    private static final Pattern HOST_PATTERN = Pattern.compile("[A-Za-z0-9][A-Za-z0-9.-]{0,252}");
    private static final Pattern SHA256_PATTERN = Pattern.compile("[0-9a-fA-F]{64}");
    private static final ObjectMapper JSON = new ObjectMapper().findAndRegisterModules();

    private static final String USAGE = """
            用法：StructuredHandbookIngestCli --input <handbook.pdf|handbook.json> [选项]
              --profile-id <id>             向量索引 profile（默认 zhku-handbook-2025-1024）
              --doc-family <id>             PDF 入库文档族（默认 zhku_student_handbook_2025）
              --doc-version <ver>           PDF 入库修订号（默认 2025.9.2）
              --title <title>               PDF 入库标题（默认 2025版学生手册）
              --cohorts <csv>               PDF 适用年级（默认 ALL）
              --expected-sha256 <hex>       校验输入原件 / JSON 的 SHA-256 指纹
              --version-mode <mode>         SUPERSEDE_PREVIOUS_IN_FAMILY（默认）或 COEXIST_BY_COHORT
              --embedding-model <model>     向量模型（默认 qwen3.7-text-embedding-flash）
              --embedding-endpoint <url>    可选向量端点覆盖
              --vector-cache-dir <dir>      可选磁盘向量缓存目录（复用历史向量避免重复计费）
              --chunk-json-out <path>       PDF 切片同时输出 JSON 路径
              --batch-size <1..64>          单批向量请求条数（默认 10）
              --inter-batch-delay-ms <ms>   批间节流毫秒数（默认 80）
              --skip-flyway                 跳过 Flyway V1–V34 迁移（默认自动执行）
              --force                       强制替换同 (doc_family, doc_version) 已生效记录
            数据库连接与模型密钥仅从环境变量读取：
              ZHKU_DB_URL、ZHKU_DB_USERNAME（或 ZHKU_DB_USER，默认 zhkuagent）、ZHKU_DB_PASSWORD、DASHSCOPE_API_KEY
            """;

    public record Options(
            Path input,
            String profileId,
            String docFamily,
            String docVersion,
            String title,
            String sourceType,
            String knowledgeScope,
            List<String> cohorts,
            String chunkingVersion,
            EffectiveStatus effectiveStatus,
            int maxChildChars,
            String expectedSha256,
            VersionMode versionMode,
            String provider,
            String embeddingModel,
            String embeddingEndpoint,
            Path vectorCacheDir,
            Path chunkJsonOut,
            int batchSize,
            long interBatchDelayMs,
            boolean skipFlyway,
            boolean force
    ) {
        public Options {
            Objects.requireNonNull(input, "input 不能为空");
            if (profileId == null || !PROFILE_ID_PATTERN.matcher(profileId).matches()) {
                throw new IllegalArgumentException("profileId 非法");
            }
            if (docFamily == null || docFamily.isBlank()) {
                throw new IllegalArgumentException("docFamily 不能为空");
            }
            if (docVersion == null || docVersion.isBlank()) {
                throw new IllegalArgumentException("docVersion 不能为空");
            }
            if (title == null || title.isBlank()) {
                throw new IllegalArgumentException("title 不能为空");
            }
            if (sourceType == null || sourceType.isBlank()) {
                throw new IllegalArgumentException("sourceType 不能为空");
            }
            if (knowledgeScope == null || knowledgeScope.isBlank()) {
                throw new IllegalArgumentException("knowledgeScope 不能为空");
            }
            cohorts = StructuredRuleDocument.normalizeCohorts(cohorts);
            if (chunkingVersion == null || chunkingVersion.isBlank()) {
                throw new IllegalArgumentException("chunkingVersion 不能为空");
            }
            Objects.requireNonNull(effectiveStatus, "effectiveStatus 不能为空");
            if (maxChildChars < 100) {
                throw new IllegalArgumentException("maxChildChars 不能小于 100");
            }
            if (expectedSha256 != null && !SHA256_PATTERN.matcher(expectedSha256).matches()) {
                throw new IllegalArgumentException("expectedSha256 必须为 64 位十六进制 SHA-256");
            }
            Objects.requireNonNull(versionMode, "versionMode 不能为空");
            if (provider == null || provider.isBlank()) {
                throw new IllegalArgumentException("provider 不能为空");
            }
            if (embeddingModel == null || embeddingModel.isBlank()) {
                throw new IllegalArgumentException("embeddingModel 不能为空");
            }
            if (batchSize < 1 || batchSize > 64) {
                throw new IllegalArgumentException("batchSize 必须位于 1..64");
            }
            if (interBatchDelayMs < 0L) {
                throw new IllegalArgumentException("interBatchDelayMs 不能为负");
            }
        }
    }

    public record RunOutcome(
            boolean skipped,
            String profileId,
            String docFamilyId,
            String docVersion,
            String sourceSha256,
            int totalChunks,
            int parentChunks,
            int childChunks,
            int indexedVectors,
            int supersededSources,
            int migrationsExecuted,
            int cacheHits,
            int cacheMisses,
            int apiBatches
    ) {
    }

    private StructuredHandbookIngestCli() {
    }

    public static void main(String[] args) {
        if (args.length == 1 && ("--help".equals(args[0]) || "-h".equals(args[0]))) {
            System.out.print(USAGE);
            return;
        }
        try {
            RunOutcome outcome = runFromEnvironment(args, System::getenv);
            if (outcome.skipped()) {
                System.out.printf(
                        "INGEST_SKIPPED profile=%s docFamily=%s docVersion=%s totalChunks=%d indexedVectors=%d migrationsExecuted=%d embeddingApiCalls=0%n",
                        outcome.profileId(), outcome.docFamilyId(), outcome.docVersion(),
                        outcome.totalChunks(), outcome.indexedVectors(), outcome.migrationsExecuted());
            } else {
                System.out.printf(
                        "INGEST_COMPLETED profile=%s docFamily=%s docVersion=%s totalChunks=%d parents=%d children=%d indexedVectors=%d superseded=%d migrationsExecuted=%d cacheHits=%d cacheMisses=%d apiBatches=%d%n",
                        outcome.profileId(), outcome.docFamilyId(), outcome.docVersion(),
                        outcome.totalChunks(), outcome.parentChunks(), outcome.childChunks(),
                        outcome.indexedVectors(), outcome.supersededSources(), outcome.migrationsExecuted(),
                        outcome.cacheHits(), outcome.cacheMisses(), outcome.apiBatches());
            }
        } catch (IllegalArgumentException invalid) {
            System.err.println("INGEST_INVALID_CONFIG: " + invalid.getMessage());
            System.exit(2);
        } catch (Exception failure) {
            // 不打印可能携带底层连接串或第三方响应正文的完整栈，仅输出安全故障摘要。
            System.err.println("INGEST_FAILED: " + failure.getClass().getSimpleName() + ": " + sanitizeError(failure.getMessage()));
            System.exit(1);
        }
    }

    static RunOutcome runFromEnvironment(String[] args, Function<String, String> env) throws Exception {
        Options options = parseOptions(args, env);
        String dbUrl = validateDbUrl(requiredEnv(env, "ZHKU_DB_URL"));
        String dbUser = firstNonBlank(env.apply("ZHKU_DB_USERNAME"), env.apply("ZHKU_DB_USER"), "zhkuagent");
        if (!DB_USER_PATTERN.matcher(dbUser).matches()) {
            throw new IllegalArgumentException("数据库用户名非法");
        }
        String dbPassword = requiredEnv(env, "ZHKU_DB_PASSWORD");

        DashScopeEmbeddingConfig baseCfg = DashScopeEmbeddingConfig.defaults().withModel(options.embeddingModel());
        String endpoint = options.embeddingEndpoint() != null && !options.embeddingEndpoint().isBlank()
                ? options.embeddingEndpoint()
                : baseCfg.endpoint();
        DashScopeEmbeddingConfig embedCfg = new DashScopeEmbeddingConfig(
                endpoint,
                options.embeddingModel(),
                baseCfg.dimensions(),
                baseCfg.apiKeyEnvVar(),
                options.batchSize(),
                baseCfg.connectTimeout(),
                Duration.ofSeconds(30),
                5);
        EmbeddingClient rawEmbedder = new DashScopeHttpEmbeddingClient(embedCfg, env);

        try (HikariDataSource ds = createIngestPool(dbUrl, dbUser, dbPassword)) {
            return execute(options, ds, rawEmbedder, Clock.systemUTC());
        }
    }

    public static Options parseOptions(String[] args, Function<String, String> env) {
        Objects.requireNonNull(args, "args 不能为空");
        Objects.requireNonNull(env, "env 不能为空");
        Map<String, String> kv = new LinkedHashMap<>();
        boolean skipFlyway = false;
        boolean force = false;
        for (int i = 0; i < args.length; i++) {
            String token = args[i];
            if ("--skip-flyway".equals(token)) {
                skipFlyway = true;
                continue;
            }
            if ("--force".equals(token)) {
                force = true;
                continue;
            }
            if (!token.startsWith("--")) {
                throw new IllegalArgumentException("不支持的位置参数: " + token);
            }
            if (token.contains("password") || token.contains("secret") || token.contains("api-key")) {
                throw new IllegalArgumentException("凭据与密钥仅允许通过进程环境变量提供: " + token);
            }
            if (i + 1 >= args.length || args[i + 1].startsWith("--")) {
                throw new IllegalArgumentException("参数缺少值: " + token);
            }
            String value = args[++i];
            if (kv.put(token, value) != null) {
                throw new IllegalArgumentException("重复参数: " + token);
            }
        }

        Set<String> allowedKeys = Set.of(
                "--input", "--profile-id", "--doc-family", "--doc-version", "--title",
                "--source-type", "--knowledge-scope", "--cohorts", "--chunking-version",
                "--effective-status", "--max-child-chars", "--expected-sha256", "--version-mode",
                "--provider", "--embedding-model", "--embedding-endpoint", "--vector-cache-dir",
                "--chunk-json-out", "--batch-size", "--inter-batch-delay-ms");
        for (String key : kv.keySet()) {
            if (!allowedKeys.contains(key)) {
                throw new IllegalArgumentException("未知参数: " + key);
            }
        }

        String rawInput = firstNonBlank(kv.get("--input"), env.apply("ZHKU_INGEST_INPUT"), null);
        if (rawInput == null) {
            throw new IllegalArgumentException("缺少必填参数 --input（或环境变量 ZHKU_INGEST_INPUT）");
        }
        Path input = Path.of(rawInput).toAbsolutePath().normalize();
        String profileId = firstNonBlank(kv.get("--profile-id"), env.apply("ZHKU_RULE_AGENT_ONLINE_PROFILE_ID"), DEFAULT_PROFILE_ID);
        String docFamily = firstNonBlank(kv.get("--doc-family"), env.apply("ZHKU_INGEST_DOC_FAMILY"), DEFAULT_DOC_FAMILY);
        String docVersion = firstNonBlank(kv.get("--doc-version"), env.apply("ZHKU_INGEST_DOC_VERSION"), DEFAULT_DOC_VERSION);
        String title = firstNonBlank(kv.get("--title"), env.apply("ZHKU_INGEST_TITLE"), DEFAULT_TITLE);
        String sourceType = firstNonBlank(kv.get("--source-type"), null, DEFAULT_SOURCE_TYPE);
        String knowledgeScope = firstNonBlank(kv.get("--knowledge-scope"), null, DEFAULT_KNOWLEDGE_SCOPE);
        String cohortsRaw = firstNonBlank(kv.get("--cohorts"), env.apply("ZHKU_INGEST_COHORTS"), "ALL");
        List<String> cohorts = Arrays.stream(cohortsRaw.split(",")).map(String::strip).filter(s -> !s.isEmpty()).toList();
        String chunkingVersion = firstNonBlank(kv.get("--chunking-version"), null, DEFAULT_CHUNKING_VERSION);
        EffectiveStatus effectiveStatus = EffectiveStatus.valueOf(
                firstNonBlank(kv.get("--effective-status"), null, "ACTIVE").toUpperCase(Locale.ROOT));
        int maxChildChars = Integer.parseInt(firstNonBlank(
                kv.get("--max-child-chars"), null, String.valueOf(StructuredRuleChunker.DEFAULT_MAX_CHILD_CHARS)));
        String expectedSha256 = firstNonBlank(kv.get("--expected-sha256"), env.apply("ZHKU_INGEST_EXPECTED_SHA256"), null);
        VersionMode versionMode = VersionMode.valueOf(
                firstNonBlank(kv.get("--version-mode"), env.apply("ZHKU_INGEST_VERSION_MODE"), VersionMode.SUPERSEDE_PREVIOUS_IN_FAMILY.name())
                        .toUpperCase(Locale.ROOT));
        String provider = firstNonBlank(kv.get("--provider"), null, DEFAULT_PROVIDER);
        String embeddingModel = firstNonBlank(
                kv.get("--embedding-model"), env.apply("ZHKU_RULE_AGENT_ONLINE_EMBEDDING_MODEL"), DashScopeEmbeddingConfig.DEFAULT_MODEL);
        String embeddingEndpoint = firstNonBlank(
                kv.get("--embedding-endpoint"), env.apply("ZHKU_RULE_AGENT_ONLINE_EMBEDDING_ENDPOINT"), null);
        String cacheDirRaw = firstNonBlank(kv.get("--vector-cache-dir"), env.apply("ZHKU_INGEST_VECTOR_CACHE_DIR"), null);
        Path vectorCacheDir = cacheDirRaw == null ? null : Path.of(cacheDirRaw).toAbsolutePath().normalize();
        String chunkJsonOutRaw = firstNonBlank(kv.get("--chunk-json-out"), env.apply("ZHKU_INGEST_CHUNK_JSON_OUT"), null);
        Path chunkJsonOut = chunkJsonOutRaw == null ? null : Path.of(chunkJsonOutRaw).toAbsolutePath().normalize();
        int batchSize = Integer.parseInt(firstNonBlank(
                kv.get("--batch-size"), null, String.valueOf(DashScopeEmbeddingConfig.DEFAULT_BATCH_SIZE)));
        long interBatchDelayMs = Long.parseLong(firstNonBlank(
                kv.get("--inter-batch-delay-ms"), null, String.valueOf(DEFAULT_INTER_BATCH_DELAY_MS)));

        return new Options(
                input, profileId, docFamily, docVersion, title, sourceType, knowledgeScope, cohorts,
                chunkingVersion, effectiveStatus, maxChildChars, expectedSha256, versionMode,
                provider, embeddingModel, embeddingEndpoint, vectorCacheDir, chunkJsonOut,
                batchSize, interBatchDelayMs, skipFlyway, force);
    }

    public static String validateDbUrl(String rawUrl) {
        if (rawUrl == null || rawUrl.isBlank() || !rawUrl.startsWith("jdbc:postgresql://")) {
            throw new IllegalArgumentException("ZHKU_DB_URL 必须为显式 jdbc:postgresql:// 地址");
        }
        URI target;
        try {
            target = URI.create(rawUrl.substring("jdbc:".length()));
        } catch (RuntimeException invalid) {
            throw new IllegalArgumentException("ZHKU_DB_URL 格式非法");
        }
        String host = target.getHost();
        int port = target.getPort();
        String path = target.getPath();
        if (host == null || !HOST_PATTERN.matcher(host).matches()
                || port < 1 || port > 65535
                || path == null || !path.startsWith("/") || !DB_NAME_PATTERN.matcher(path.substring(1)).matches()
                || target.getRawUserInfo() != null || target.getRawFragment() != null) {
            throw new IllegalArgumentException("ZHKU_DB_URL 非法或包含嵌入式凭据");
        }
        if (target.getRawQuery() != null && !target.getRawQuery().isBlank()) {
            String lowerQuery = target.getRawQuery().toLowerCase(Locale.ROOT);
            if (lowerQuery.contains("password") || lowerQuery.contains("passfile") || lowerQuery.contains("user=")) {
                throw new IllegalArgumentException("ZHKU_DB_URL 禁止携带数据库凭据参数");
            }
        }
        if (port == FORBIDDEN_SHARED_LOCAL_PORT
                && ("127.0.0.1".equals(host) || "localhost".equalsIgnoreCase(host))) {
            throw new IllegalArgumentException("拒绝向本机共享演示库端口 54329 写入");
        }
        return rawUrl.strip();
    }

    public static RunOutcome execute(
            Options options,
            DataSource dataSource,
            EmbeddingClient rawEmbeddingClient,
            Clock clock
    ) throws IOException, SQLException {
        Objects.requireNonNull(options, "options 不能为空");
        Objects.requireNonNull(dataSource, "dataSource 不能为空");
        Objects.requireNonNull(rawEmbeddingClient, "rawEmbeddingClient 不能为空");
        Objects.requireNonNull(clock, "clock 不能为空");

        StructuredRuleDocument document = loadDocument(options);
        List<StructuredRuleChunk> leafChunks = extractLeafChunks(document);
        if (leafChunks.isEmpty()) {
            throw new IllegalArgumentException("待入库文档无有效叶子切片");
        }

        int migrationsExecuted = 0;
        if (!options.skipFlyway()) {
            var result = Flyway.configure()
                    .dataSource(dataSource)
                    .locations("classpath:db/migration")
                    .outOfOrder(false)
                    .load()
                    .migrate();
            migrationsExecuted = result.migrationsExecuted;
        }

        ExistingState existing = inspectExistingState(dataSource, options.profileId(), document, rawEmbeddingClient.dimensions());
        if (!options.force()) {
            if (existing.matchingActiveSources() > 0
                    && existing.profileActive()
                    && existing.matchingActiveVectors() >= leafChunks.size()) {
                return new RunOutcome(
                        true,
                        options.profileId(),
                        document.docFamilyId(),
                        document.docVersion(),
                        document.sourceSha256(),
                        document.chunks().size(),
                        countRole(document, ChunkRole.PARENT),
                        countRole(document, ChunkRole.CHILD),
                        existing.matchingActiveVectors(),
                        0,
                        migrationsExecuted,
                        0,
                        0,
                        0);
            }
            if (existing.sameVersionActiveSources() > 0) {
                throw new IllegalStateException(
                        "目标库已存在同版本生效文档（docFamily=" + document.docFamilyId()
                                + ", docVersion=" + document.docVersion()
                                + "），但指纹或目标 profile 向量不完整；如需替换请显式追加 --force");
            }
        }

        DiskEmbeddingCacheClient cacheWrapper = options.vectorCacheDir() == null
                ? null
                : new DiskEmbeddingCacheClient(
                        rawEmbeddingClient,
                        options.embeddingModel(),
                        options.vectorCacheDir(),
                        options.batchSize(),
                        options.interBatchDelayMs());
        EmbeddingClient effectiveEmbedder = cacheWrapper != null ? cacheWrapper : rawEmbeddingClient;

        // 全部外部 Embedding 计算在修改数据库状态之前完成，确保模型故障时旧生效版本零受损。
        List<String> leafTexts = EmbeddingTextFormatter.formatAll(document, leafChunks);
        List<float[]> precomputedVectors = effectiveEmbedder.embedAll(leafTexts);
        if (precomputedVectors == null || precomputedVectors.size() != leafChunks.size()) {
            throw new IllegalStateException("向量计算返回数量与叶子切片数量不符");
        }

        int retiredSameVersion = 0;
        if (options.force() && existing.sameVersionActiveSources() > 0) {
            retiredSameVersion = supersedeSameVersion(dataSource, document.docFamilyId(), document.docVersion(), clock);
        }

        EmbeddingClient precomputedClient = new PrecomputedEmbeddingClient(
                effectiveEmbedder.dimensions(), leafTexts, precomputedVectors);
        var ingestor = new JdbcStructuredRuleIngestor(dataSource, clock);
        IngestResult ingestResult = ingestor.ingest(
                document,
                options.profileId(),
                options.provider(),
                options.embeddingModel(),
                precomputedClient,
                options.versionMode());

        analyzeIfPostgres(dataSource);

        DiskEmbeddingCacheClient.Stats cacheStats = cacheWrapper == null ? null : cacheWrapper.stats();
        return new RunOutcome(
                false,
                options.profileId(),
                document.docFamilyId(),
                document.docVersion(),
                document.sourceSha256(),
                document.chunks().size(),
                ingestResult.parentChunks(),
                ingestResult.childChunks(),
                ingestResult.indexedEntries(),
                ingestResult.supersededSources() + retiredSameVersion,
                migrationsExecuted,
                cacheStats == null ? 0 : cacheStats.cacheHits(),
                cacheStats == null ? 0 : cacheStats.cacheMisses(),
                cacheStats == null ? 0 : cacheStats.apiBatches());
    }

    public static StructuredRuleDocument loadDocument(Options options) throws IOException {
        Path input = options.input();
        if (!Files.isRegularFile(input)) {
            throw new IllegalArgumentException("输入文件不存在: " + input);
        }
        String lowerName = input.getFileName().toString().toLowerCase(Locale.ROOT);
        if (lowerName.endsWith(".json")) {
            StructuredRuleDocument doc = JSON.readValue(input.toFile(), StructuredRuleDocument.class);
            if (options.expectedSha256() != null
                    && !options.expectedSha256().equalsIgnoreCase(doc.sourceSha256())) {
                throw new IllegalArgumentException("切片 JSON 的 sourceSha256 与 --expected-sha256 不一致");
            }
            return doc;
        }
        if (lowerName.endsWith(".pdf")) {
            if (options.expectedSha256() != null) {
                String actualSha = sha256Hex(Files.readAllBytes(input));
                if (!options.expectedSha256().equalsIgnoreCase(actualSha)) {
                    throw new IllegalArgumentException("PDF 原件 SHA-256 与 --expected-sha256 不一致");
                }
            }
            List<String> cliArgs = new ArrayList<>(List.of(
                    "--input", input.toString(),
                    "--doc-family", options.docFamily(),
                    "--doc-version", options.docVersion(),
                    "--title", options.title(),
                    "--source-type", options.sourceType(),
                    "--knowledge-scope", options.knowledgeScope(),
                    "--cohorts", String.join(",", options.cohorts()),
                    "--chunking-version", options.chunkingVersion(),
                    "--effective-status", options.effectiveStatus().name(),
                    "--max-child-chars", String.valueOf(options.maxChildChars())));
            if (options.chunkJsonOut() != null) {
                cliArgs.add("--output-json");
                cliArgs.add(options.chunkJsonOut().toString());
            }
            return RuleHandbookChunkerCli.run(cliArgs.toArray(String[]::new));
        }
        throw new IllegalArgumentException("仅支持 .pdf 或 .json 输入文件: " + input.getFileName());
    }

    static List<StructuredRuleChunk> extractLeafChunks(StructuredRuleDocument document) {
        Set<String> parentsWithChildren = new HashSet<>();
        for (StructuredRuleChunk chunk : document.chunks()) {
            if (chunk.chunkRole() == ChunkRole.CHILD && chunk.parentChunkKey() != null) {
                parentsWithChildren.add(chunk.parentChunkKey());
            }
        }
        List<StructuredRuleChunk> leaves = new ArrayList<>();
        for (StructuredRuleChunk chunk : document.chunks()) {
            if (chunk.chunkRole() != ChunkRole.PARENT || !parentsWithChildren.contains(chunk.chunkKey())) {
                leaves.add(chunk);
            }
        }
        return leaves;
    }

    private record ExistingState(
            boolean profileActive,
            int sameVersionActiveSources,
            int matchingActiveSources,
            int matchingActiveVectors
    ) {
    }

    private static ExistingState inspectExistingState(
            DataSource dataSource, String profileId, StructuredRuleDocument document, int dimensions) throws SQLException {
        String vectorColCheck = dimensions == 1024 ? "e.embedding_1024 IS NOT NULL" : "e.embedding IS NOT NULL";
        try (Connection connection = dataSource.getConnection()) {
            boolean profileActive = false;
            try (PreparedStatement ps = connection.prepareStatement(
                    "SELECT status, dimensions FROM embedding_profile WHERE profile_id = ?")) {
                ps.setString(1, profileId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        profileActive = "ACTIVE".equals(rs.getString("status")) && rs.getInt("dimensions") == dimensions;
                    }
                }
            }

            int sameVersionActiveSources = 0;
            int matchingActiveSources = 0;
            try (PreparedStatement ps = connection.prepareStatement("""
                    SELECT count(*) AS total_active,
                           COALESCE(SUM(CASE WHEN content_checksum = ? THEN 1 ELSE 0 END), 0) AS matching_active
                    FROM knowledge_source
                    WHERE doc_family_id = ?
                      AND doc_version = ?
                      AND effective_status = 'ACTIVE'
                    """)) {
                ps.setString(1, document.sourceSha256());
                ps.setString(2, document.docFamilyId());
                ps.setString(3, document.docVersion());
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        sameVersionActiveSources = rs.getInt("total_active");
                        matchingActiveSources = rs.getInt("matching_active");
                    }
                }
            }

            int matchingActiveVectors = 0;
            String vectorSql = """
                    SELECT count(*)
                    FROM retrieval_index_entry e
                    JOIN retrieval_index_run r ON r.id = e.run_id
                    JOIN knowledge_chunk c ON c.id = e.chunk_id
                    JOIN knowledge_source s ON s.id = c.source_id
                    WHERE e.profile_id = ?
                      AND r.status = 'COMPLETED'
                      AND e.effective_status = 'ACTIVE'
                      AND c.effective_status = 'ACTIVE'
                      AND s.effective_status = 'ACTIVE'
                      AND s.publication_status = 'PUBLISHED'
                      AND s.visibility_scope = 'STUDENT_VISIBLE'
                      AND s.sharing_rights_confirmed = TRUE
                      AND s.doc_family_id = ?
                      AND s.doc_version = ?
                      AND s.content_checksum = ?
                      AND %s
                    """.formatted(vectorColCheck);
            try (PreparedStatement ps = connection.prepareStatement(vectorSql)) {
                ps.setString(1, profileId);
                ps.setString(2, document.docFamilyId());
                ps.setString(3, document.docVersion());
                ps.setString(4, document.sourceSha256());
                try (ResultSet rs = ps.executeQuery()) {
                    if (rs.next()) {
                        matchingActiveVectors = rs.getInt(1);
                    }
                }
            }
            return new ExistingState(profileActive, sameVersionActiveSources, matchingActiveSources, matchingActiveVectors);
        }
    }

    private static int supersedeSameVersion(
            DataSource dataSource, String docFamilyId, String docVersion, Clock clock) throws SQLException {
        Timestamp nowTs = Timestamp.from(clock.instant());
        try (Connection connection = dataSource.getConnection()) {
            boolean originalAutoCommit = connection.getAutoCommit();
            connection.setAutoCommit(false);
            try {
                int sourcesUpdated;
                try (PreparedStatement ps = connection.prepareStatement("""
                        UPDATE knowledge_source
                        SET effective_status = 'SUPERSEDED',
                            publication_status = CASE WHEN publication_status = 'PUBLISHED' THEN 'ARCHIVED' ELSE publication_status END,
                            visibility_scope = 'INTERNAL_ONLY',
                            updated_at = ?
                        WHERE doc_family_id = ?
                          AND doc_version = ?
                          AND effective_status = 'ACTIVE'
                        """)) {
                    ps.setTimestamp(1, nowTs);
                    ps.setString(2, docFamilyId);
                    ps.setString(3, docVersion);
                    sourcesUpdated = ps.executeUpdate();
                }
                try (PreparedStatement ps = connection.prepareStatement("""
                        UPDATE knowledge_chunk
                        SET effective_status = 'SUPERSEDED'
                        WHERE doc_family_id = ?
                          AND doc_version = ?
                          AND effective_status = 'ACTIVE'
                        """)) {
                    ps.setString(1, docFamilyId);
                    ps.setString(2, docVersion);
                    ps.executeUpdate();
                }
                try (PreparedStatement ps = connection.prepareStatement("""
                        UPDATE retrieval_index_entry
                        SET effective_status = 'SUPERSEDED'
                        WHERE doc_family_id = ?
                          AND doc_version = ?
                          AND effective_status = 'ACTIVE'
                        """)) {
                    ps.setString(1, docFamilyId);
                    ps.setString(2, docVersion);
                    ps.executeUpdate();
                }
                connection.commit();
                return sourcesUpdated;
            } catch (SQLException | RuntimeException ex) {
                connection.rollback();
                throw ex;
            } finally {
                connection.setAutoCommit(originalAutoCommit);
            }
        }
    }

    private static void analyzeIfPostgres(DataSource dataSource) throws SQLException {
        try (Connection connection = dataSource.getConnection()) {
            String product = connection.getMetaData().getDatabaseProductName();
            if (product != null && product.toLowerCase(Locale.ROOT).contains("postgres")) {
                try (Statement stmt = connection.createStatement()) {
                    stmt.execute("ANALYZE knowledge_source");
                    stmt.execute("ANALYZE knowledge_chunk");
                    stmt.execute("ANALYZE retrieval_index_entry");
                }
            }
        }
    }

    private static HikariDataSource createIngestPool(String jdbcUrl, String user, String password) {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(jdbcUrl);
        config.setUsername(user);
        config.setPassword(password);
        config.setPoolName("zhku-handbook-ingest");
        config.setMaximumPoolSize(4);
        config.setMinimumIdle(0);
        config.setConnectionTimeout(5_000L);
        config.addDataSourceProperty("connectTimeout", "5");
        config.addDataSourceProperty("socketTimeout", "60");
        return new HikariDataSource(config);
    }

    private static int countRole(StructuredRuleDocument document, ChunkRole role) {
        int count = 0;
        for (StructuredRuleChunk chunk : document.chunks()) {
            if (chunk.chunkRole() == role) {
                count++;
            }
        }
        return count;
    }

    private static String requiredEnv(Function<String, String> env, String key) {
        String value = env.apply(key);
        if (value == null || value.isBlank()) {
            throw new IllegalArgumentException("缺少环境变量: " + key);
        }
        return value.strip();
    }

    private static String firstNonBlank(String primary, String secondary, String fallback) {
        if (primary != null && !primary.isBlank()) {
            return primary.strip();
        }
        if (secondary != null && !secondary.isBlank()) {
            return secondary.strip();
        }
        return fallback;
    }

    private static String sha256Hex(byte[] bytes) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(bytes));
        } catch (NoSuchAlgorithmException ex) {
            throw new IllegalStateException("缺少 SHA-256 算法", ex);
        }
    }

    private static String sanitizeError(String message) {
        if (message == null || message.isBlank()) {
            return "入库失败";
        }
        String singleLine = message.replaceAll("\\s+", " ").trim();
        return singleLine.length() > 240 ? singleLine.substring(0, 240) + "..." : singleLine;
    }

    /** 传递已提前在事务外算好的向量，避免替换同版本数据时外调失败造成空窗。 */
    private static final class PrecomputedEmbeddingClient implements EmbeddingClient {
        private final int dimensions;
        private final List<String> expectedTexts;
        private final List<float[]> vectors;

        PrecomputedEmbeddingClient(int dimensions, List<String> expectedTexts, List<float[]> vectors) {
            this.dimensions = dimensions;
            this.expectedTexts = expectedTexts;
            this.vectors = vectors;
        }

        @Override
        public int dimensions() {
            return dimensions;
        }

        @Override
        public float[] embed(String text) {
            return embedAll(List.of(text)).getFirst();
        }

        @Override
        public List<float[]> embedAll(List<String> texts) {
            if (!expectedTexts.equals(texts)) {
                throw new IllegalStateException("预计算向量输入与入库切片列表不一致");
            }
            return vectors;
        }
    }
}
