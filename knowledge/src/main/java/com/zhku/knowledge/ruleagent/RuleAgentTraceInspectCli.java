package com.zhku.knowledge.ruleagent;

import static com.zhku.knowledge.ruleagent.HybridOnlinePipelineConfig.ABSTAIN_GRAY_ZONE_MIN_TOP1_PROPERTY;
import static com.zhku.knowledge.ruleagent.HybridOnlinePipelineConfig.ABSTAIN_GRAY_ZONE_MIN_TOP2_PROPERTY;
import static com.zhku.knowledge.ruleagent.HybridOnlinePipelineConfig.ABSTAIN_THRESHOLD_PROPERTY;
import static com.zhku.knowledge.ruleagent.HybridOnlinePipelineConfig.CROSS_REF_FOLLOW_ENABLED_PROPERTY;
import static com.zhku.knowledge.ruleagent.HybridOnlinePipelineConfig.DEFAULT_ABSTAIN_GRAY_ZONE_MIN_TOP1;
import static com.zhku.knowledge.ruleagent.HybridOnlinePipelineConfig.DEFAULT_ABSTAIN_GRAY_ZONE_MIN_TOP2;
import static com.zhku.knowledge.ruleagent.HybridOnlinePipelineConfig.DEFAULT_ABSTAIN_RERANK_THRESHOLD;
import static com.zhku.knowledge.ruleagent.HybridOnlinePipelineConfig.DEFAULT_CROSS_REF_FOLLOW_ENABLED;
import static com.zhku.knowledge.ruleagent.HybridOnlinePipelineConfig.DEFAULT_MAX_TOTAL_PROMPT_TOKENS;
import static com.zhku.knowledge.ruleagent.HybridOnlinePipelineConfig.DEFAULT_MIN_PASSAGE_RERANK_SCORE;
import static com.zhku.knowledge.ruleagent.HybridOnlinePipelineConfig.DEFAULT_RERANK_RELATIVE_DROP_RATIO;
import static com.zhku.knowledge.ruleagent.HybridOnlinePipelineConfig.DEFAULT_RESERVED_OUTPUT_TOKENS;
import static com.zhku.knowledge.ruleagent.HybridOnlinePipelineConfig.DEFAULT_RRF_FALLBACK_MAX_PASSAGES;
import static com.zhku.knowledge.ruleagent.HybridOnlinePipelineConfig.DEFAULT_RRF_FALLBACK_RELATIVE_FLOOR;
import static com.zhku.knowledge.ruleagent.HybridOnlinePipelineConfig.MAX_TOTAL_PROMPT_TOKENS_PROPERTY;
import static com.zhku.knowledge.ruleagent.HybridOnlinePipelineConfig.MIN_PASSAGE_SCORE_PROPERTY;
import static com.zhku.knowledge.ruleagent.HybridOnlinePipelineConfig.RERANK_RELATIVE_DROP_RATIO_PROPERTY;
import static com.zhku.knowledge.ruleagent.HybridOnlinePipelineConfig.RESERVED_OUTPUT_TOKENS_PROPERTY;
import static com.zhku.knowledge.ruleagent.HybridOnlinePipelineConfig.RRF_FALLBACK_MAX_PASSAGES_PROPERTY;
import static com.zhku.knowledge.ruleagent.HybridOnlinePipelineConfig.RRF_FALLBACK_RELATIVE_FLOOR_PROPERTY;

import com.zaxxer.hikari.HikariConfig;
import com.zaxxer.hikari.HikariDataSource;
import com.zhku.agent.agent.runtime.AgentRunContext;
import com.zhku.knowledge.retrieval.structured.CrossReferenceLookupPort;
import com.zhku.knowledge.retrieval.structured.DashScopeEmbeddingConfig;
import com.zhku.knowledge.retrieval.structured.DashScopeHttpEmbeddingClient;
import com.zhku.knowledge.retrieval.structured.DashScopeHttpRulePassageReranker;
import com.zhku.knowledge.retrieval.structured.DashScopeRerankConfig;
import com.zhku.knowledge.retrieval.structured.PgHybridRuleRetriever;
import com.zhku.knowledge.retrieval.structured.PgHybridRuleRetriever.RecallInspection;
import com.zhku.knowledge.retrieval.structured.PgHybridRuleRetriever.TimedRetrievalResult;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalRequest;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Owner;
import com.zhku.knowledge.ruleagent.RuleAgentRunner.Input;
import com.zhku.knowledge.ruleagent.RuleAgentRunner.Question;
import java.io.IOException;
import java.io.PrintStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.UUID;
import java.util.function.BiFunction;
import java.util.function.Consumer;
import org.springframework.core.env.Environment;
import org.springframework.core.env.StandardEnvironment;

/** 通过在线混合管线单次检查校规问题，直接返回内存结果。 */
public final class RuleAgentTraceInspectCli {

    private static final String USAGE = """
            用法：RuleAgentTraceInspectCli --query "校规问题" [--cohort 2025]
              [--confirmed courseType=PUBLIC] [--retrieval-only] [--output trace.md|trace.txt]
            --confirmed 可重复使用，支持 courseType、educationLevel、assessmentStatus；年级可用 --cohort。
            读取环境变量 ZHKU_DB_PASSWORD、DASHSCOPE_API_KEY，以及可选的 ZHKU_DB_URL、ZHKU_DB_USER、
            ZHKU_RULE_AGENT_ONLINE_PROFILE_ID。
            """;

    private RuleAgentTraceInspectCli() {
    }

    public static void main(String[] args) {
        if (args.length == 1 && "--help".equals(args[0])) {
            writeUtf8(System.out, USAGE);
            return;
        }
        Options options;
        try {
            options = Options.parse(args);
        } catch (IllegalArgumentException invalid) {
            // 参数可能包含用户问题或误贴的密钥，错误信息不回显参数值。
            writeUtf8(System.err, invalid.getMessage() + "\n" + USAGE);
            System.exit(2);
            return;
        }

        String password = System.getenv("ZHKU_DB_PASSWORD");
        String apiKey = System.getenv("DASHSCOPE_API_KEY");
        if (password == null || password.isBlank() || apiKey == null || apiKey.isBlank()) {
            writeUtf8(System.err, "请通过进程环境配置 ZHKU_DB_PASSWORD 和 DASHSCOPE_API_KEY。\n");
            System.exit(2);
            return;
        }

        var env = new StandardEnvironment();
        var pipeline = resolvePipelineConfig(env);
        Settings settings = Settings.onlineDefaults(
                envOrDefault("ZHKU_RULE_AGENT_ONLINE_PROFILE_ID", "zhku-handbook-2025-1024"), pipeline);
        try (HikariDataSource dataSource = new HikariDataSource(readOnlyDataSourceConfig(
                envOrDefault("ZHKU_DB_URL", "jdbc:postgresql://127.0.0.1:54329/zhkuagent"),
                envOrDefault("ZHKU_DB_USER", "zhkuagent"), password))) {
            PgHybridRuleRetriever retriever = new PgHybridRuleRetriever(
                    dataSource, settings.profileId(), new DashScopeHttpEmbeddingClient(settings.embedding()),
                    new DashScopeHttpRulePassageReranker(settings.rerank()));
            String report = inspect(options, settings, retriever::retrieveWithTelemetry,
                    new DashScopeHttpRuleChatClient(settings.chat()),
                    RuleAgentOnlineSupport.jdbcCrossReferenceLookup(dataSource));
            if (options.output() == null) {
                writeUtf8(System.out, report);
            } else {
                Files.writeString(options.output(), report, StandardCharsets.UTF_8);
            }
        } catch (IOException | RuntimeException failure) {
            // JDBC 异常和供应商原始错误可能带连接信息；报告只保留管线的结构化诊断码。
            writeUtf8(System.err, "诊断无法执行或写出报告（" + failure.getClass().getSimpleName() + "）。\n");
            System.exit(1);
        }
    }

    private static void writeUtf8(PrintStream target, String text) {
        target.writeBytes(text.getBytes(StandardCharsets.UTF_8));
        target.flush();
    }

    static HikariConfig readOnlyDataSourceConfig(String jdbcUrl, String user, String password) {
        HikariConfig config = new HikariConfig();
        config.setJdbcUrl(jdbcUrl);
        config.setUsername(user);
        config.setPassword(password);
        config.setReadOnly(true);
        config.setMaximumPoolSize(1);
        config.setConnectionTimeout(5_000);
        // 回溯父块和读取 profile 也走自动提交连接，必须让 PostgreSQL 在会话级执行只读约束。
        config.addDataSourceProperty("readOnlyMode", "always");
        config.setConnectionInitSql("SET SESSION CHARACTERISTICS AS TRANSACTION READ ONLY");
        return config;
    }

    static String inspect(
            Options options,
            Settings settings,
            BiFunction<RuleRetrievalRequest, Consumer<RecallInspection>, TimedRetrievalResult> retriever,
            RuleChatClient chatClient) {
        return inspect(options, settings, retriever, chatClient, CrossReferenceLookupPort.NOOP);
    }

    static String inspect(
            Options options,
            Settings settings,
            BiFunction<RuleRetrievalRequest, Consumer<RecallInspection>, TimedRetrievalResult> retriever,
            RuleChatClient chatClient,
            CrossReferenceLookupPort crossRefLookup) {
        RuleAgentTraceInspection trace = new RuleAgentTraceInspection(options.retrievalOnly());
        HybridOnlineRuleAgentPipeline pipeline = new HybridOnlineRuleAgentPipeline(
                request -> retriever.apply(request, trace::recalled), chatClient, settings.pipeline(),
                settings.embedding().model(), settings.rerank().model(),
                RuleAgentProviderCallBudget.unlimited(), RuleAgentTokenBudget.unlimited(), crossRefLookup);
        // 模拟首问或首次澄清恢复的版本语义。直接运行管线，避免创建 TaskStore、审计仓储或启动 Flyway。
        Input input = new Input(new Owner(UUID.randomUUID(), UUID.randomUUID()), UUID.randomUUID(),
                options.conditions().isEmpty() ? 2 : 4, options.query(),
                List.of(new Question("q1", options.query())), options.conditions());
        var outcome = pipeline.inspect(AgentRunContext.create(input.question()), input, trace);
        return trace.render(settings, outcome);
    }

    static HybridOnlinePipelineConfig resolvePipelineConfig(Environment env) {
        return HybridOnlinePipelineConfig.defaults(
                        env.getProperty(ABSTAIN_THRESHOLD_PROPERTY, Double.class, DEFAULT_ABSTAIN_RERANK_THRESHOLD),
                        env.getProperty(MIN_PASSAGE_SCORE_PROPERTY, Double.class, DEFAULT_MIN_PASSAGE_RERANK_SCORE))
                .withAbstainGrayZone(
                        env.getProperty(ABSTAIN_GRAY_ZONE_MIN_TOP1_PROPERTY, Double.class, DEFAULT_ABSTAIN_GRAY_ZONE_MIN_TOP1),
                        env.getProperty(ABSTAIN_GRAY_ZONE_MIN_TOP2_PROPERTY, Double.class, DEFAULT_ABSTAIN_GRAY_ZONE_MIN_TOP2))
                .withRerankRelativeDropRatio(env.getProperty(
                        RERANK_RELATIVE_DROP_RATIO_PROPERTY, Double.class, DEFAULT_RERANK_RELATIVE_DROP_RATIO))
                .withRrfFallbackCutoff(
                        env.getProperty(RRF_FALLBACK_RELATIVE_FLOOR_PROPERTY, Double.class, DEFAULT_RRF_FALLBACK_RELATIVE_FLOOR),
                        env.getProperty(RRF_FALLBACK_MAX_PASSAGES_PROPERTY, Integer.class, DEFAULT_RRF_FALLBACK_MAX_PASSAGES))
                .withPromptTokenBudget(
                        env.getProperty(MAX_TOTAL_PROMPT_TOKENS_PROPERTY, Integer.class, DEFAULT_MAX_TOTAL_PROMPT_TOKENS),
                        env.getProperty(RESERVED_OUTPUT_TOKENS_PROPERTY, Integer.class, DEFAULT_RESERVED_OUTPUT_TOKENS))
                .withCrossRefFollow(env.getProperty(
                        CROSS_REF_FOLLOW_ENABLED_PROPERTY, Boolean.class, DEFAULT_CROSS_REF_FOLLOW_ENABLED));
    }

    private static String envOrDefault(String name, String fallback) {
        String value = System.getenv(name);
        return value == null || value.isBlank() ? fallback : value.strip();
    }

    record Settings(String profileId, HybridOnlinePipelineConfig pipeline, DashScopeEmbeddingConfig embedding,
                    DashScopeRerankConfig rerank, DashScopeChatConfig chat) {
        static Settings onlineDefaults(String profileId) {
            return onlineDefaults(profileId, HybridOnlinePipelineConfig.defaults());
        }

        static Settings onlineDefaults(String profileId, HybridOnlinePipelineConfig pipeline) {
            return new Settings(profileId, pipeline,
                    DashScopeEmbeddingConfig.defaults(), DashScopeRerankConfig.defaults(true),
                    DashScopeChatConfig.defaults());
        }
    }

    record Options(String query, Map<String, String> conditions, boolean retrievalOnly, Path output) {
        static Options parse(String[] args) {
            String query = null;
            boolean retrievalOnly = false;
            Path output = null;
            Map<String, String> conditions = new LinkedHashMap<>();
            for (int index = 0; index < args.length; index++) {
                String option = args[index];
                if ("--retrieval-only".equals(option)) {
                    if (retrievalOnly) {
                        throw new IllegalArgumentException("--retrieval-only 只能指定一次。");
                    }
                    retrievalOnly = true;
                    continue;
                }
                if (++index >= args.length || args[index].isBlank() || args[index].startsWith("--")) {
                    throw new IllegalArgumentException("参数缺少值。");
                }
                String value = args[index];
                switch (option) {
                    case "--query" -> {
                        if (query != null || value.length() > 2048) {
                            throw new IllegalArgumentException("--query 只能指定一次，且最多 2048 字符。");
                        }
                        query = value;
                    }
                    case "--cohort" -> putCondition(conditions, "cohort", value.strip());
                    case "--confirmed" -> {
                        String[] pair = value.split("=", 2);
                        if (pair.length != 2) {
                            throw new IllegalArgumentException("--confirmed 需要 conditionId=value。");
                        }
                        putCondition(conditions, pair[0].strip(), pair[1].strip());
                    }
                    case "--output" -> {
                        String lower = value.toLowerCase(Locale.ROOT);
                        if (output != null || !(lower.endsWith(".md") || lower.endsWith(".txt"))) {
                            throw new IllegalArgumentException("--output 仅接受一个 .md 或 .txt 路径。");
                        }
                        try {
                            output = Path.of(value);
                        } catch (java.nio.file.InvalidPathException invalid) {
                            throw new IllegalArgumentException("--output 路径无效。");
                        }
                    }
                    default -> throw new IllegalArgumentException("未知参数。");
                }
            }
            if (query == null) {
                throw new IllegalArgumentException("必须指定 --query。");
            }
            return new Options(query, Map.copyOf(conditions), retrievalOnly, output);
        }

        private static void putCondition(Map<String, String> conditions, String key, String value) {
            if (Arrays.stream(HybridSlotGapAnalyzer.AcademicSlot.values()).noneMatch(slot -> slot.conditionId().equals(key))
                    || value.isEmpty() || value.length() > 128 || ("cohort".equals(key) && !value.matches("20[0-9]{2}级?"))) {
                throw new IllegalArgumentException("已确认条件无效，年级应形如 2025 或 2025级。");
            }
            if (conditions.putIfAbsent(key, value) != null) {
                throw new IllegalArgumentException("同一个已确认条件只能指定一次。");
            }
        }
    }
}
