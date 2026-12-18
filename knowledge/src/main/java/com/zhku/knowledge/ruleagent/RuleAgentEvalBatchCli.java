package com.zhku.knowledge.ruleagent;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import com.zaxxer.hikari.HikariDataSource;
import com.zhku.knowledge.retrieval.structured.DashScopeEmbeddingConfig;
import com.zhku.knowledge.retrieval.structured.DashScopeHttpEmbeddingClient;
import com.zhku.knowledge.retrieval.structured.DashScopeHttpRulePassageReranker;
import com.zhku.knowledge.retrieval.structured.DashScopeRerankConfig;
import com.zhku.knowledge.retrieval.structured.PgHybridRuleRetriever;
import com.zhku.knowledge.ruleagent.RuleAgentTraceInspectCli.Settings;
import com.zhku.knowledge.retrieval.structured.DiskEmbeddingCacheClient;
import java.net.URI;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.sql.SQLException;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.HexFormat;
import java.util.List;
import java.util.Map;
import java.util.Set;
import org.springframework.core.env.Environment;
import org.springframework.core.env.StandardEnvironment;

/** 受控评测入口。预检与执行均只读 PG，不启动应用、不迁移、不发布学生任务。 */
public final class RuleAgentEvalBatchCli {
    static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final String ONLINE = "zhku.rule-agent.online.";

    private RuleAgentEvalBatchCli() {}

    public static void main(String[] args) {
        int status = execute(args);
        if (status != 0) System.exit(status);
    }

    static int execute(String... args) {
        Options options;
        try {
            options = Options.parse(args);
            Files.createDirectories(options.out());
            if (Files.exists(options.out().resolve("results.jsonl"))
                    || Files.exists(options.out().resolve("summary.json"))) {
                System.err.println("OUTPUT_ALREADY_EXISTS");
                return 2;
            }
        } catch (IOException | RuntimeException invalid) {
            System.err.println("INVALID_ARGUMENTS");
            return 2;
        }
        ObjectNode ready = JSON.createObjectNode().put("ready", false);
        ready.putArray("errors");
        ready.putArray("unmapped");
        Path file = options.out().resolve("ready.json");
        String stage = "INPUT_INVALID";
        try {
            String input = Files.readString(options.input(), StandardCharsets.UTF_8);
            var cases = parseInput(input);
            ready.put("inputHash", sha256(input));
            stage = "MODEL_CONFIG_INVALID";
            var settings = settings(new StandardEnvironment());
            for (var item : cases) EvalScenario.parse(item).pipeline(settings.pipeline());
            ready.put("experimentSchema", 1);
            ready.put("configHash", sha256(settings.toString()));
            ready.put("promptHash", sha256(HybridOnlineRuleAgentPipeline.systemPrompt(settings.pipeline())));
            ready.putObject("models").put("profileId", settings.profileId())
                    .put("embedding", settings.embedding().model()).put("chat", settings.chat().model())
                    .put("rerank", settings.rerank().enabled() ? settings.rerank().model() : "DISABLED")
                    .put("rerankFallback", settings.rerank().fallbackModel());
            if (env("DASHSCOPE_API_KEY", "").isBlank()) ready.withArray("errors").add("MODEL_KEY_MISSING");
            String password = env("ZHKU_DB_PASSWORD", "");
            if (password.isBlank()) ready.withArray("errors").add("DB_PASSWORD_MISSING");
            if (!ready.path("errors").isEmpty()) return rejected(file, ready);

            stage = "DB_UNAVAILABLE";
            var config = RuleAgentTraceInspectCli.readOnlyDataSourceConfig(
                    env("ZHKU_DB_URL", "jdbc:postgresql://127.0.0.1:54329/zhkuagent"),
                    env("ZHKU_DB_USER", "zhkuagent"), password);
            // 同一轮内词法和向量查询并发，不让单连接池改变线上召回行为。
            config.setMaximumPoolSize(2);
            config.addDataSourceProperty("socketTimeout", "15");
            try (var source = new HikariDataSource(config)) {
                EvalCorpus corpus;
                try {
                    corpus = EvalCorpus.load(source, settings, cases);
                } catch (IllegalArgumentException invalid) {
                    String code = invalid.getMessage();
                    ready.withArray("errors").add(code != null && code.matches("[A-Z0-9_]{1,64}")
                            ? code : "CORPUS_INVALID");
                    return rejected(file, ready);
                }
                ready.put("corpusHash", corpus.corpusHash());
                Set<String> anchors = new HashSet<>();
                cases.forEach(c -> c.path("anchors").forEach(a -> anchors.add(a.path("key").asText())));
                ready.put("caseCount", cases.size()).put("anchorCount", anchors.size());
                ready.set("unmapped", JSON.valueToTree(corpus.unmapped()));
                if (!corpus.unmapped().isEmpty()) {
                    ready.withArray("errors").add("ANCHOR_MAPPING_FAILED");
                    return rejected(file, ready);
                }
                stage = "PREFLIGHT_WRITE_FAILED";
                ready.put("ready", true);
                // 若复用预检目录，禁止把已核对的题单、模型或语料静默换掉。
                if (!options.preflight() && Files.exists(file) && !ready.equals(JSON.readTree(file.toFile()))) {
                    System.err.println("PREFLIGHT_CHANGED");
                    return 2;
                }
                writeAtomic(file, JSON.writeValueAsString(ready));
                if (options.preflight()) return 0;

                var budget = RuleAgentProviderCallBudget.bounded(options.maxCalls());
                var tokens = options.tokens();
                var embedding = new DashScopeHttpEmbeddingClient(settings.embedding(), budget);
                var cache = options.cacheDir() == null ? null : new DiskEmbeddingCacheClient(
                        embedding, settings.embedding().model(), options.cacheDir(), settings.embedding().batchSize(), 0);
                var retriever = new PgHybridRuleRetriever(source, settings.profileId(), cache == null ? embedding : cache,
                        new DashScopeHttpRulePassageReranker(settings.rerank(), budget));
                var chat = new DashScopeHttpRuleChatClient(settings.chat(), budget, tokens);
                var evaluator = new EvalBatchCase(settings, corpus, retriever::retrieveWithTelemetry, chat,
                        RuleAgentOnlineSupport.jdbcEvidenceRevalidator(source), budget, tokens,
                        RuleAgentOnlineSupport.jdbcCrossReferenceLookup(source));
                return EvalBatchRun.run(options, cases, budget, cache, (item, context) -> {
                    int before = embedding.cumulativeTotalTokens();
                    var row = evaluator.evaluate(item, context);
                    // 缓存包装器走通用向量接口，检索遥测无法感知未命中时的实际消耗。
                    if (cache != null && embedding.cumulativeTotalTokens() > before) {
                        var metrics = row.withObject("/metrics");
                        metrics.put("tokens", metrics.path("tokens").asLong() + embedding.cumulativeTotalTokens() - before);
                    }
                    return row;
                });
            }
        } catch (IOException | SQLException | RuntimeException failure) {
            // JDBC、HTTP 与 JSON 异常可能带参数、凭证或原始报文，只允许固定错误码离开进程。
            if (ready.path("ready").asBoolean()) {
                System.err.println("BATCH_EXECUTION_FAILED");
                return 1;
            }
            ready.withArray("errors").add(stage);
            return rejected(file, ready);
        }
    }

    private static int rejected(Path file, ObjectNode ready) {
        try {
            writeAtomic(file, JSON.writeValueAsString(ready));
        } catch (IOException failure) {
            System.err.println("PREFLIGHT_WRITE_FAILED");
        }
        return 2;
    }

    static Settings settings(Environment env) {
        String profile = env.getProperty(ONLINE + "profile-id",
                env.getProperty("zhku.rule-check-preview.profile-id", "zhku-handbook-2025-1024"));
        var embedding = DashScopeEmbeddingConfig.defaults().withModel(
                env.getProperty(ONLINE + "embedding-model", DashScopeEmbeddingConfig.DEFAULT_MODEL));
        var rerank = DashScopeRerankConfig.defaults(env.getProperty(ONLINE + "rerank-enabled", Boolean.class, true))
                .withModel(env.getProperty(ONLINE + "rerank-model", DashScopeRerankConfig.DEFAULT_MODEL))
                .withFallbackModel(env.getProperty(ONLINE + "rerank-fallback-model", DashScopeRerankConfig.DEFAULT_FALLBACK_MODEL));
        var chat = DashScopeChatConfig.defaults().withModel(
                env.getProperty(ONLINE + "chat-model", DashScopeChatConfig.DEFAULT_MODEL));
        var pipeline = RuleAgentOnlineSupport.resolvePipelineConfig(env);
        if (!"hybrid".equals(env.getProperty(ONLINE + "pipeline-mode", "hybrid"))
                || pipeline.reservedOutputTokens() < chat.maxTokens()) {
            throw new IllegalArgumentException("MODEL_CONFIG_INVALID");
        }
        // 回环验收必须同时指定所有端点，拒绝部分覆盖后静默回落到公网。
        String e = env.getProperty(ONLINE + "embedding-endpoint", embedding.endpoint());
        String r = env.getProperty(ONLINE + "rerank-endpoint", rerank.endpoint());
        String c = env.getProperty(ONLINE + "chat-endpoint", chat.endpoint());
        if (Boolean.parseBoolean(env.getProperty("ZHKU_EVAL_LOOPBACK_ONLY", "false"))
                || !e.equals(embedding.endpoint()) || !r.equals(rerank.endpoint()) || !c.equals(chat.endpoint())) {
            for (String endpoint : List.of(e, r, c)) {
                URI uri = URI.create(endpoint);
                if (!"http".equals(uri.getScheme()) || !"127.0.0.1".equals(uri.getHost())
                        || uri.getPort() < 1 || uri.getPort() > 65535 || uri.getUserInfo() != null
                        || uri.getQuery() != null || uri.getFragment() != null)
                    throw new IllegalArgumentException("MODEL_CONFIG_INVALID");
            }
            embedding = new DashScopeEmbeddingConfig(e, embedding.model(), embedding.dimensions(), embedding.apiKeyEnvVar(),
                    embedding.batchSize(), embedding.connectTimeout(), embedding.readTimeout(), embedding.maxRetries());
            rerank = new DashScopeRerankConfig(rerank.enabled(), r, rerank.model(), rerank.apiKeyEnvVar(), rerank.topN(),
                    rerank.instruct(), rerank.connectTimeout(), rerank.readTimeout(), rerank.protocol(), rerank.fallbackModel());
            chat = new DashScopeChatConfig(c, chat.model(), chat.apiKeyEnvVar(), chat.temperature(), chat.maxTokens(),
                    chat.connectTimeout(), chat.readTimeout(), chat.maxRetries());
        }
        for (String name : List.of(profile, embedding.model(), rerank.model(), chat.model(),
                rerank.fallbackModel() == null ? "DISABLED" : rerank.fallbackModel())) {
            if (!name.matches("[a-zA-Z0-9][a-zA-Z0-9._:/-]{0,127}")) throw new IllegalArgumentException();
        }
        return new Settings(profile, pipeline, embedding, rerank, chat);
    }

    static List<JsonNode> parseInput(String input) throws IOException {
        List<JsonNode> cases = new ArrayList<>();
        Set<String> ids = new HashSet<>();
        for (String line : input.lines().toList()) {
            JsonNode row = JSON.readTree(line);
            String id = row.path("caseId").asText("");
            String question = row.path("question").asText("");
            if (!row.path("caseId").isTextual() || !id.matches("[A-Za-z0-9][A-Za-z0-9_.:-]{0,127}")
                    || !ids.add(id) || !row.path("question").isTextual() || question.isBlank()
                    || question.length() > 2048 || !row.path("anchors").isArray()) {
                throw new IllegalArgumentException("INPUT_INVALID");
            }
            EvalScenario.parse(row);
            cases.add(row);
        }
        if (cases.isEmpty()) throw new IllegalArgumentException("INPUT_EMPTY");
        return List.copyOf(cases);
    }

    static void writeAtomic(Path target, String value) throws IOException {
        Path tmp = Files.createTempFile(target.getParent(), ".eval-", ".tmp");
        try {
            Files.writeString(tmp, value, StandardCharsets.UTF_8);
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING);
        } finally {
            Files.deleteIfExists(tmp);
        }
    }

    private static String sha256(String value) {
        try {
            return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256")
                    .digest(value.getBytes(StandardCharsets.UTF_8)));
        } catch (NoSuchAlgorithmException impossible) {
            throw new IllegalStateException(impossible);
        }
    }

    private static String env(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value;
    }

    record Options(Path input, Path out, boolean preflight, int maxCalls, int seconds,
                   RuleAgentTokenBudget tokens, Path cacheDir) {
        Options(Path input, Path out, boolean preflight, int maxCalls, int seconds) {
            this(input, out, preflight, maxCalls, seconds, RuleAgentTokenBudget.unlimited(), null);
        }

        static Options parse(String... args) {
            Map<String, String> values = new HashMap<>();
            for (int i = 0; i < args.length; i++) {
                String arg = args[i];
                String value = "--preflight".equals(arg) ? "true" : args[++i];
                if (value.isBlank() || value.startsWith("--") || values.put(arg, value) != null)
                    throw new IllegalArgumentException();
            }
            boolean preflight = values.containsKey("--preflight");
            String allowance = values.remove("--max-tokens");
            if (allowance == null) allowance = env(RuleAgentTokenBudget.TOKEN_ALLOWANCE_ENV, "");
            var tokens = allowance.isBlank() ? RuleAgentTokenBudget.unlimited()
                    : RuleAgentTokenBudget.bounded(Long.parseLong(allowance.strip()));
            if (tokens.snapshot().limit() == 0) throw new IllegalArgumentException();
            String dir = values.remove("--vector-cache-dir");
            if (dir == null) dir = env("ZHKU_VECTOR_CACHE_DIR", "");
            if (!values.keySet().equals(preflight ? Set.of("--preflight", "--input", "--out")
                    : Set.of("--input", "--out", "--max-calls", "--seconds"))) throw new IllegalArgumentException();
            int calls = Integer.parseInt(values.getOrDefault("--max-calls", "0"));
            int seconds = Integer.parseInt(values.getOrDefault("--seconds", "0"));
            if (!preflight && (calls <= 0 || calls > 500 || seconds <= 0)) throw new IllegalArgumentException();
            return new Options(Path.of(values.get("--input")), Path.of(values.get("--out")), preflight, calls, seconds,
                    tokens, dir.isBlank() ? null : Path.of(dir));
        }
    }
}
