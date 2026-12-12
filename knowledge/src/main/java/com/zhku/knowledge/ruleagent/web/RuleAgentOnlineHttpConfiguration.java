package com.zhku.knowledge.ruleagent.web;

import com.zhku.knowledge.retrieval.structured.DashScopeEmbeddingConfig;
import com.zhku.knowledge.retrieval.structured.DashScopeHttpEmbeddingClient;
import com.zhku.knowledge.retrieval.structured.DashScopeHttpRulePassageReranker;
import com.zhku.knowledge.retrieval.structured.DashScopeRerankConfig;
import com.zhku.knowledge.retrieval.structured.PgHybridRuleRetriever;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalPort;
import com.zhku.knowledge.ruleagent.*;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Evidence;
import com.zhku.knowledge.ruleagent.RuleAgentContract.TaskSnapshot;
import com.zhku.knowledge.rulecheck.RuleCheckEvidenceSnapshot;
import com.zhku.knowledge.rulecheck.RuleCheckLocatedEvidence;
import com.zhku.knowledge.rulecheck.RuleCheckOriginalEvidenceService;
import com.zhku.knowledge.rulecheck.RuleCheckVerifiedExcerpt;
import java.time.Clock;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.Optional;
import java.util.Set;
import java.util.function.*;
import javax.sql.DataSource;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.autoconfigure.condition.ConditionalOnMissingBean;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.*;
import org.springframework.core.env.Environment;
import org.springframework.jdbc.core.JdbcTemplate;

/**
 * 双显式开关受控在线 HTTP 装配：默认对齐 PR 3/4 {@link HybridOnlineRuleAgentPipeline}，
 * 并通过 {@code zhku.rule-agent.online.pipeline-mode=legacy} 保留旧版 {@link RuleAgentOnlineFactory} 一键回退路径；
 * 绝不以工程模拟或离线回放替代缺失的在线装配。
 */
@Configuration(proxyBeanMethods = false)
@ConditionalOnProperty(name = {"zhku.rule-agent-http.enabled", "zhku.rule-agent-http.online-enabled"}, havingValue = "true")
@Import(RuleAgentQuotaConfiguration.class)
public class RuleAgentOnlineHttpConfiguration {

    public static final String PIPELINE_MODE_PROPERTY = "zhku.rule-agent.online.pipeline-mode";
    public static final String MODE_HYBRID = "hybrid";
    public static final String MODE_LEGACY = "legacy";

    public static HybridOnlinePipelineConfig resolvePipelineConfig(Environment env) {
        return Hybrid.resolvePipelineConfig(env);
    }

    /** 离线启动的评测进程也必须按发布时的同一套资格条件复查证据。 */
    public static Predicate<Evidence> jdbcEvidenceRevalidator(DataSource dataSource) {
        return Hybrid.buildJdbcEvidenceRevalidator(new JdbcTemplate(dataSource));
    }

    public record Options(RuleAgentProvider.Settings settings, Supplier<String> key, Consumer<RuleAgentProvider.Trace> audit, int allowance) {
        public Options {
            Objects.requireNonNull(settings);
            Objects.requireNonNull(key);
            Objects.requireNonNull(audit);
            // 保持受控小规模试点额度上界与 PersistentRuleCheckLocalHost 同步，保留 >=1 与 LOCAL_TEST_ONLY 拦截。
            if ("LOCAL_TEST_ONLY".equals(settings.authorizationId()) || allowance < 1 || allowance > 5000) {
                throw new IllegalArgumentException("在线HTTP装配须显式真实配置与有界额度");
            }
        }
    }

    /**
     * 默认在线混合管线分支（{@code pipeline-mode=hybrid} 或缺省）：
     * 与 PR 3/4 黄金评测及全量手册压测同源，构造阶段不读取密钥、不访问数据库、不产生任何外发请求。
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(
            prefix = "zhku.rule-agent.online",
            name = "pipeline-mode",
            havingValue = MODE_HYBRID,
            matchIfMissing = true
    )
    static class Hybrid {

        @Bean
        @ConditionalOnMissingBean(RuleAgentProviderCallBudget.class)
        RuleAgentProviderCallBudget ruleAgentProviderCallBudget(
                Environment environment,
                RuleAgentQuotaRepository quotaRepository,
                ObjectProvider<Clock> clockProvider) {
            // 三个 HTTP 客户端共用持久化应用级日额度，缺配置直接 fail-fast 阻断启动。
            return RuleAgentProviderCallBudget.fromEnvironment(
                    environment, quotaRepository, clockProvider.getIfAvailable(Clock::systemUTC));
        }

        @Bean
        @ConditionalOnMissingBean(RuleAgentTokenBudget.class)
        RuleAgentTokenBudget ruleAgentTokenBudget(Environment environment) {
            // 未显式配置时返回 unlimited()，保证未声明 token 软上限的既有上下文完全兼容。
            return RuleAgentTokenBudget.fromEnvironment(environment);
        }

        @Bean
        @ConditionalOnMissingBean(RuleAgentTaskQuotaPolicy.class)
        RuleAgentTaskQuotaPolicy ruleAgentOnlineTaskQuotaPolicy(Environment environment) {
            return RuleAgentTaskQuotaPolicy.fromEnvironment(environment, true);
        }

        @Bean(name = RuleAgentControlledLaunchConfiguration.ONLINE_FACTORY_BEAN)
        @ConditionalOnMissingBean(name = RuleAgentControlledLaunchConfiguration.ONLINE_FACTORY_BEAN)
        HybridOnlineRuleAgentFactory ruleAgentOnlineHttpFactory(
                ObjectProvider<RuleRetrievalPort> retrievalPortProvider,
                ObjectProvider<RuleChatClient> chatClientProvider,
                ObjectProvider<HybridOnlinePipelineConfig> pipelineConfigProvider,
                ObjectProvider<DataSource> dataSourceProvider,
                RuleAgentProviderCallBudget callBudget,
                RuleAgentTokenBudget tokenBudget,
                Environment environment
        ) {
            HybridOnlinePipelineConfig pipelineConfig = pipelineConfigProvider.getIfAvailable(
                    () -> resolvePipelineConfig(environment));
            String embeddingModel = environment.getProperty(
                    "zhku.rule-agent.online.embedding-model", DashScopeEmbeddingConfig.DEFAULT_MODEL);
            String rerankModel = environment.getProperty(
                    "zhku.rule-agent.online.rerank-model", DashScopeRerankConfig.DEFAULT_MODEL);
            String rerankFallbackModel = environment.getProperty(
                    "zhku.rule-agent.online.rerank-fallback-model", DashScopeRerankConfig.DEFAULT_FALLBACK_MODEL);
            boolean rerankEnabled = environment.getProperty(
                    "zhku.rule-agent.online.rerank-enabled", Boolean.class, true);
            String chatModel = environment.getProperty(
                    "zhku.rule-agent.online.chat-model", DashScopeChatConfig.DEFAULT_MODEL);

            DataSource dataSource = dataSourceProvider.getIfAvailable();
            RuleRetrievalPort retriever = retrievalPortProvider.getIfAvailable();
            if (retriever == null) {
                if (dataSource == null) {
                    throw new IllegalStateException(
                            "在线混合管线（zhku.rule-agent.online.pipeline-mode=hybrid）必须提供 DataSource 或 RuleRetrievalPort");
                }
                String profileId = environment.getProperty(
                        "zhku.rule-agent.online.profile-id",
                        environment.getProperty("zhku.rule-check-preview.profile-id", "zhku-handbook-2025-1024"));
                DashScopeEmbeddingConfig baseEmbed = DashScopeEmbeddingConfig.defaults().withModel(embeddingModel);
                String embedEndpoint = environment.getProperty("zhku.rule-agent.online.embedding-endpoint");
                DashScopeEmbeddingConfig embedConfig = (embedEndpoint == null || embedEndpoint.isBlank())
                        ? baseEmbed
                        : new DashScopeEmbeddingConfig(
                                embedEndpoint, baseEmbed.model(), baseEmbed.dimensions(), baseEmbed.apiKeyEnvVar(),
                                baseEmbed.batchSize(), baseEmbed.connectTimeout(), baseEmbed.readTimeout(), baseEmbed.maxRetries());

                DashScopeRerankConfig baseRerank = DashScopeRerankConfig.defaults(rerankEnabled)
                        .withModel(rerankModel)
                        .withFallbackModel(rerankFallbackModel);
                String rerankEndpoint = environment.getProperty("zhku.rule-agent.online.rerank-endpoint");
                DashScopeRerankConfig rerankConfig = (rerankEndpoint == null || rerankEndpoint.isBlank())
                        ? baseRerank
                        : new DashScopeRerankConfig(
                                baseRerank.enabled(), rerankEndpoint, baseRerank.model(), baseRerank.apiKeyEnvVar(),
                                baseRerank.topN(), baseRerank.instruct(), baseRerank.connectTimeout(),
                                baseRerank.readTimeout(), baseRerank.protocol(), baseRerank.fallbackModel());

                retriever = new PgHybridRuleRetriever(
                        dataSource,
                        profileId,
                        new DashScopeHttpEmbeddingClient(embedConfig, callBudget),
                        new DashScopeHttpRulePassageReranker(rerankConfig, callBudget));
            }

            RuleChatClient chatClient = chatClientProvider.getIfAvailable();
            if (chatClient == null) {
                DashScopeChatConfig baseChat = DashScopeChatConfig.defaults().withModel(chatModel);
                String chatEndpoint = environment.getProperty("zhku.rule-agent.online.chat-endpoint");
                DashScopeChatConfig chatConfig = (chatEndpoint == null || chatEndpoint.isBlank())
                        ? baseChat
                        : new DashScopeChatConfig(
                                chatEndpoint, baseChat.model(), baseChat.apiKeyEnvVar(), baseChat.temperature(),
                                baseChat.maxTokens(), baseChat.connectTimeout(), baseChat.readTimeout(), baseChat.maxRetries());
                chatClient = new DashScopeHttpRuleChatClient(chatConfig, callBudget, tokenBudget);
            }

            Predicate<Evidence> revalidator = dataSource == null
                    ? evidence -> true
                    : buildJdbcEvidenceRevalidator(new JdbcTemplate(dataSource));
            return new HybridOnlineRuleAgentFactory(
                    retriever, chatClient, pipelineConfig, embeddingModel, rerankModel, revalidator, callBudget, tokenBudget);
        }

        @Bean
        @ConditionalOnMissingBean(RuleAgentTaskController.OriginalReader.class)
        RuleAgentTaskController.OriginalReader ruleAgentHybridOriginalReader(
                ObjectProvider<RuleAgentTaskStore> storeProvider,
                ObjectProvider<DataSource> dataSourceProvider,
                Environment environment
        ) {
            String defaultRevision = environment.getProperty(
                    "zhku.rule-agent.online.default-reference-revision",
                    HybridOnlinePipelineConfig.DEFAULT_REFERENCE_REVISION);
            return (owner, taskId, token) -> {
                DataSource dataSource = dataSourceProvider.getIfAvailable();
                RuleAgentTaskStore store = storeProvider.getIfAvailable();
                if (dataSource == null || store == null) {
                    return Optional.empty();
                }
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
                List<Map<String, Object>> rows = new JdbcTemplate(dataSource).queryForList(
                        """
                        SELECT COALESCE(chunk.generation_content, chunk.content) AS content, chunk.content_checksum, source.doc_version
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
                // 跨版本冲突等场景下 envelope/proof.revision 可能统一回退默认修订号，
                // 只要当前切片与来源仍现行有效且正文 SHA-256 与 UTF-16 跨度严格一致即放行原文核对。
                boolean revisionCompatible = version.equals(proof.revision()) || defaultRevision.equals(proof.revision());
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
        @ConditionalOnMissingBean(RuleCheckOriginalEvidenceService.class)
        RuleCheckOriginalEvidenceService ruleAgentHybridOriginalLocator(
                ObjectProvider<DataSource> dataSourceProvider,
                Environment environment
        ) {
            String defaultRevision = environment.getProperty(
                    "zhku.rule-agent.online.default-reference-revision",
                    HybridOnlinePipelineConfig.DEFAULT_REFERENCE_REVISION);
            // 同时兼容直接索引的叶子切片以及拥有已索引子切片的父条款原文定位；装配期零 DB 访问。
            RuleCheckOriginalEvidenceService.Reader pgReader = (sourceId, chunkId) -> {
                DataSource dataSource = dataSourceProvider.getIfAvailable();
                if (dataSource == null) {
                    return Optional.empty();
                }
                List<Map<String, Object>> rows = new JdbcTemplate(dataSource).queryForList(
                        """
                        SELECT chunk.id AS chunk_id,
                               chunk.source_id AS source_id,
                               chunk.doc_version AS doc_version,
                               COALESCE(chunk.generation_content, chunk.content) AS content,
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
            return new RuleCheckOriginalEvidenceService(pgReader, defaultRevision, Set.of());
        }

        public static HybridOnlinePipelineConfig resolvePipelineConfig(Environment env) {
            double abstainThreshold = env.getProperty(
                    HybridOnlinePipelineConfig.ABSTAIN_THRESHOLD_PROPERTY,
                    Double.class,
                    HybridOnlinePipelineConfig.DEFAULT_ABSTAIN_RERANK_THRESHOLD);
            double minPassageScore = env.getProperty(
                    HybridOnlinePipelineConfig.MIN_PASSAGE_SCORE_PROPERTY,
                    Double.class,
                    HybridOnlinePipelineConfig.DEFAULT_MIN_PASSAGE_RERANK_SCORE);
            int candidateLimit = env.getProperty(
                    "zhku.rule-agent.online.candidate-limit",
                    Integer.class,
                    HybridOnlinePipelineConfig.DEFAULT_CANDIDATE_LIMIT);
            int topK = env.getProperty(
                    "zhku.rule-agent.online.top-k",
                    Integer.class,
                    HybridOnlinePipelineConfig.DEFAULT_TOP_K);
            int maxRewriteAttempts = env.getProperty(
                    "zhku.rule-agent.online.max-rewrite-attempts",
                    Integer.class,
                    HybridOnlinePipelineConfig.DEFAULT_MAX_REWRITE_ATTEMPTS);
            String catalogueVersion = env.getProperty(
                    "zhku.rule-agent.online.catalogue-version",
                    HybridOnlinePipelineConfig.DEFAULT_CATALOGUE_VERSION);
            String defaultRevision = env.getProperty(
                    "zhku.rule-agent.online.default-reference-revision",
                    HybridOnlinePipelineConfig.DEFAULT_REFERENCE_REVISION);
            return new HybridOnlinePipelineConfig(
                    abstainThreshold, minPassageScore, candidateLimit, topK, maxRewriteAttempts,
                    catalogueVersion, defaultRevision, true,
                    env.getProperty(HybridOnlinePipelineConfig.SUPPLEMENTARY_RETRIEVAL_ENABLED_PROPERTY,
                            Boolean.class, HybridOnlinePipelineConfig.DEFAULT_SUPPLEMENTARY_RETRIEVAL_ENABLED),
                    env.getProperty(HybridOnlinePipelineConfig.MAX_SUPPLEMENTARY_QUERIES_PROPERTY,
                            Integer.class, HybridOnlinePipelineConfig.DEFAULT_MAX_SUPPLEMENTARY_QUERIES),
                    env.getProperty(HybridOnlinePipelineConfig.EVIDENCE_PACKING_ENABLED_PROPERTY,
                            Boolean.class, HybridOnlinePipelineConfig.DEFAULT_EVIDENCE_PACKING_ENABLED),
                    env.getProperty(HybridOnlinePipelineConfig.MAX_PACKED_EVIDENCE_CHARS_PROPERTY,
                            Integer.class, HybridOnlinePipelineConfig.DEFAULT_MAX_PACKED_EVIDENCE_CHARS),
                    env.getProperty(HybridOnlinePipelineConfig.RERANK_RELATIVE_DROP_RATIO_PROPERTY,
                            Double.class, HybridOnlinePipelineConfig.DEFAULT_RERANK_RELATIVE_DROP_RATIO),
                    env.getProperty(HybridOnlinePipelineConfig.RRF_FALLBACK_RELATIVE_FLOOR_PROPERTY,
                            Double.class, HybridOnlinePipelineConfig.DEFAULT_RRF_FALLBACK_RELATIVE_FLOOR),
                    env.getProperty(HybridOnlinePipelineConfig.RRF_FALLBACK_MAX_PASSAGES_PROPERTY,
                            Integer.class, HybridOnlinePipelineConfig.DEFAULT_RRF_FALLBACK_MAX_PASSAGES),
                    env.getProperty(HybridOnlinePipelineConfig.MAX_TOTAL_PROMPT_TOKENS_PROPERTY,
                            Integer.class, HybridOnlinePipelineConfig.DEFAULT_MAX_TOTAL_PROMPT_TOKENS),
                    env.getProperty(HybridOnlinePipelineConfig.RESERVED_OUTPUT_TOKENS_PROPERTY,
                            Integer.class, HybridOnlinePipelineConfig.DEFAULT_RESERVED_OUTPUT_TOKENS));
        }

        private static Predicate<Evidence> buildJdbcEvidenceRevalidator(JdbcTemplate jdbc) {
            return evidence -> {
                if (evidence == null) {
                    return false;
                }
                Integer validCount = jdbc.queryForObject(
                        """
                        SELECT count(*)
                        FROM knowledge_chunk chunk
                        JOIN knowledge_source source ON source.id = chunk.source_id
                        WHERE chunk.id = ?
                          AND chunk.source_id = ?
                          AND chunk.content_checksum = ?
                          AND chunk.effective_status = 'ACTIVE'
                          AND source.effective_status = 'ACTIVE'
                          AND source.publication_status = 'PUBLISHED'
                          AND source.visibility_scope = 'STUDENT_VISIBLE'
                          AND source.sharing_rights_confirmed = TRUE
                        """,
                        Integer.class,
                        evidence.chunkId(), evidence.sourceId(), evidence.checksum());
                return validCount != null && validCount == 1;
            };
        }
    }

    /**
     * 显式回退旧版在线管线分支（{@code zhku.rule-agent.online.pipeline-mode=legacy}）：
     * 完整保留 T06 受控工具索引与 {@link RuleAgentOnlineFactory} 装配契约，确保配置切换即可无缝回退。
     */
    @Configuration(proxyBeanMethods = false)
    @ConditionalOnProperty(
            prefix = "zhku.rule-agent.online",
            name = "pipeline-mode",
            havingValue = MODE_LEGACY,
            matchIfMissing = false
    )
    static class Legacy {

        @Bean(destroyMethod = "close")
        RuleAgentTaskToolsRegistry ruleAgentTaskToolsRegistry(RuleAgentTaskToolsRegistry.ToolFactory tools, Clock clock) {
            return new RuleAgentTaskToolsRegistry(tools, clock, RuleAgentTaskStore.DEFAULT_LIMITS.maxTasks());
        }

        @Bean(name = RuleAgentControlledLaunchConfiguration.ONLINE_FACTORY_BEAN, destroyMethod = "close")
        RuleAgentOnlineFactory ruleAgentOnlineHttpFactory(Options options, RuleAgentTaskToolsRegistry registry, Clock clock) {
            // 同一任务的执行和原文使用同一工具实例；原文不能另外构造绕过任务token与目录快照。
            // Options由服务端提供，本地配置值不替代新外发授权，不能复用已关闭的P01额度。
            return new RuleAgentOnlineFactory(options.settings(), options.key(), registry::open, options.audit(), options.allowance(), clock);
        }
    }
}
