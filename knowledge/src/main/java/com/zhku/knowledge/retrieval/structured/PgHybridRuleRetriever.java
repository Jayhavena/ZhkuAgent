package com.zhku.knowledge.retrieval.structured;

import com.zhku.knowledge.notice.NoticeQuery;
import com.zhku.knowledge.notice.NoticePlan;

import com.zhku.knowledge.retrieval.EmbeddingClient;
import com.zhku.knowledge.retrieval.RetrieverUnavailableException;
import com.zhku.knowledge.retrieval.structured.RulePassageReranker.RerankOutcome;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.RulePassage;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.VersionConflict;
import com.zhku.knowledge.ruleagent.RuleAgentContract;
import com.zhku.knowledge.ruleagent.RuleAgentExecutionContext;
import com.zhku.knowledge.ruleagent.RuleAgentProviderCallBudget;
import com.zhku.knowledge.ruleagent.RuleAgentRunDeadline;
import java.net.SocketTimeoutException;
import java.net.http.HttpTimeoutException;
import java.sql.Array;
import java.sql.Connection;
import java.sql.PreparedStatement;
import java.sql.ResultSet;
import java.sql.SQLException;
import java.sql.Statement;
import java.sql.Types;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.HashMap;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorCompletionService;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;
import javax.sql.DataSource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * PG16 混合规则检索引擎：前置元数据硬过滤 + {@code pgvector 0.8.6} 迭代扫描 + 中文词法/三元组召回 + RRF + 父子回溯 + 版本冲突拦截 + 重排适配。
 *
 * <p>严格遵守短只读事务与外部 I/O 隔离约定：
 * <ul>
 *   <li>外调 Embedding 模型计算查询向量在外、重排 HTTP 调用在后，绝不跨越 DB 只读事务；</li>
 *   <li>向量检索短事务内执行 {@code SET LOCAL hnsw.iterative_scan = relaxed_order;} 防止过滤漏召回；</li>
 *   <li>单路异常时优雅降级继续另一路并如实汇报 {@code vectorAvailable}/{@code lexicalAvailable}。</li>
 * </ul>
 */
public final class PgHybridRuleRetriever implements RuleRetrievalPort {

    private static final Logger LOG = LoggerFactory.getLogger(PgHybridRuleRetriever.class);
    public static final int DEFAULT_RRF_K = 60;
    private static final int TYPED_HNSW_DIMENSIONS = 1024;
    private static final Duration DEFAULT_BRANCH_TIMEOUT =
            Duration.ofMillis(RuleAgentContract.DEFAULT_BUDGET.maxRunMillis());

    /** 包内消融实验开关；生产默认始终保持双路启用、HNSW 迭代扫描开启且不干预 PG 优化器计划。 */
    record RetrievalOptions(
            boolean vectorEnabled,
            boolean lexicalEnabled,
            boolean iterativeScanEnabled,
            boolean forceHnswIndexPlan
    ) {
        static final RetrievalOptions PRODUCTION_DEFAULT = new RetrievalOptions(true, true, true, false);
    }

    private final DataSource dataSource;
    private final String profileId;
    private final EmbeddingClient embeddingClient;
    private final RulePassageReranker reranker;
    private final int rrfK;
    private final RetrievalOptions options;
    private final boolean parallelBranches;
    private final Duration branchTimeout;

    public PgHybridRuleRetriever(
            DataSource dataSource,
            String profileId,
            EmbeddingClient embeddingClient,
            RulePassageReranker reranker
    ) {
        this(dataSource, profileId, embeddingClient, reranker, DEFAULT_RRF_K);
    }

    public PgHybridRuleRetriever(
            DataSource dataSource,
            String profileId,
            EmbeddingClient embeddingClient,
            RulePassageReranker reranker,
            int rrfK
    ) {
        this(dataSource, profileId, embeddingClient, reranker, rrfK, RetrievalOptions.PRODUCTION_DEFAULT);
    }

    PgHybridRuleRetriever(
            DataSource dataSource,
            String profileId,
            EmbeddingClient embeddingClient,
            RulePassageReranker reranker,
            int rrfK,
            RetrievalOptions options
    ) {
        this(dataSource, profileId, embeddingClient, reranker, rrfK, options, true, DEFAULT_BRANCH_TIMEOUT);
    }

    public PgHybridRuleRetriever(DataSource dataSource, String profileId, EmbeddingClient embeddingClient,
                                 RulePassageReranker reranker, boolean parallelBranches, Duration branchTimeout) {
        this(dataSource, profileId, embeddingClient, reranker, DEFAULT_RRF_K,
                RetrievalOptions.PRODUCTION_DEFAULT, parallelBranches, branchTimeout);
    }

    private PgHybridRuleRetriever(DataSource dataSource, String profileId, EmbeddingClient embeddingClient,
                                  RulePassageReranker reranker, int rrfK, RetrievalOptions options,
                                  boolean parallelBranches, Duration branchTimeout) {
        this.dataSource = Objects.requireNonNull(dataSource, "dataSource 不能为空");
        if (profileId == null || profileId.isBlank()) {
            throw new IllegalArgumentException("profileId 不能为空");
        }
        this.profileId = profileId.strip();
        this.embeddingClient = embeddingClient;
        this.reranker = Objects.requireNonNull(reranker, "reranker 不能为空");
        if (rrfK < 1) {
            throw new IllegalArgumentException("rrfK 必须大于 0: " + rrfK);
        }
        this.rrfK = rrfK;
        this.options = Objects.requireNonNull(options, "options 不能为空");
        this.parallelBranches = parallelBranches;
        this.branchTimeout = branchTimeout == null ? DEFAULT_BRANCH_TIMEOUT : branchTimeout;
        if (this.branchTimeout.toNanos() <= 0) {
            throw new IllegalArgumentException("检索分路超时必须大于 0");
        }
    }

    /** 父条款维度的原始双路分值（同一父条款命中多个子切片时保留最小余弦距离与最高词法得分）。 */
    public record CandidateScore(Double cosineDistance, Double lexicalScore) {
    }

    /**
     * 检索全链路细分遥测：在不修改 {@link RuleRetrievalResult} 外部契约的前提下，
     * 透传子阶段耗时、各路候选规模、实际生效模型、Embedding/Rerank Token 与原始得分给审计落库。
     */
    public record RetrievalTelemetry(
            long embeddingMs,
            long vectorSqlMs,
            long lexicalSqlMs,
            long rrfParentMs,
            long conflictDetectMs,
            int vectorCandidateCount,
            int lexicalCandidateCount,
            int fusedParentCount,
            String embeddingModel,
            int embeddingPromptTokens,
            int embeddingTotalTokens,
            String rerankModel,
            int rerankPromptTokens,
            int rerankCompletionTokens,
            int rerankTotalTokens,
            Map<UUID, CandidateScore> candidateScores
    ) {
        public static final RetrievalTelemetry EMPTY = new RetrievalTelemetry(
                0L, 0L, 0L, 0L, 0L,
                0, 0, 0,
                null, 0, 0,
                null, 0, 0, 0,
                Map.of());

        public RetrievalTelemetry {
            candidateScores = candidateScores == null ? Map.of() : Map.copyOf(candidateScores);
        }
    }

    public record TimedRetrievalResult(
            RuleRetrievalResult result,
            long retrievalMs,
            long rerankMs,
            RetrievalTelemetry telemetry
    ) {
        public TimedRetrievalResult(RuleRetrievalResult result, long retrievalMs, long rerankMs) {
            this(result, retrievalMs, rerankMs, RetrievalTelemetry.EMPTY);
        }

        public TimedRetrievalResult {
            telemetry = telemetry == null ? RetrievalTelemetry.EMPTY : telemetry;
        }
    }

    public record RecallHit(UUID chunkId, Double score, String snippet) {
    }

    public record RecallInspection(List<RecallHit> vectorHits, List<RecallHit> lexicalHits, List<RulePassage> fusedParents) {
        public RecallInspection {
            vectorHits = List.copyOf(vectorHits);
            lexicalHits = List.copyOf(lexicalHits);
            fusedParents = List.copyOf(fusedParents);
        }
    }

    public RuleRetrievalResult retrieve(RuleRetrievalRequest request) {
        return retrieveWithTelemetry(request).result();
    }

    /** Extract vector + lexical + RRF latency separated from external reranker latency for audit logs. */
    public TimedRetrievalResult retrieveWithTelemetry(RuleRetrievalRequest request) {
        return retrieveWithTelemetry(request, null);
    }

    /** 诊断复用本次回溯已经读取的子块正文，避免额外查库导致候选、分数和摘录取自不同时间。 */
    public TimedRetrievalResult retrieveWithTelemetry(
            RuleRetrievalRequest request, Consumer<RecallInspection> inspection) {
        Objects.requireNonNull(request, "request 不能为空");
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("混合检索引擎严禁在外部数据库事务中运行，避免外调模型与重排拖死连接");
        }

        long retrievalStartedNs = System.nanoTime();
        var timings = new BranchTimings();
        Branches branches = parallelBranches
                ? retrieveParallel(request, timings)
                : retrieveSerial(request, timings);
        VectorOutcome vectorOutcome = branches.vector();
        LexicalOutcome lexicalOutcome = branches.lexical();
        RuleAgentRunDeadline.checkActive();

        long rrfStartedNs = System.nanoTime();
        FusionOutcome fusion = fuseAndBacktrackParents(
                vectorOutcome.matches(), lexicalOutcome.matches(), request.candidateLimit(), inspection != null);
        long rrfParentMs = elapsedMs(rrfStartedNs);
        List<RulePassage> fusedParents = fusion.passages();
        long retrievalMs = elapsedMs(retrievalStartedNs);
        if (inspection != null) {
            inspection.accept(new RecallInspection(
                    inspectHits(vectorOutcome.matches(), fusion.resolvedLeaves()),
                    inspectHits(lexicalOutcome.matches(), fusion.resolvedLeaves()),
                    fusedParents));
        }

        // 2. 在无数据库事务上下文执行重排（未启用或超时自动降级回 RRF），并透传实际生效模型与 Token 用量。
        RuleAgentRunDeadline.checkActive();
        long rerankStartedNs = System.nanoTime();
        RerankOutcome rerankOutcome;
        String actualRerankModel = null;
        int rerankPromptTokens = 0;
        int rerankCompletionTokens = 0;
        int rerankTotalTokens = 0;
        if (reranker instanceof DashScopeHttpRulePassageReranker dashReranker) {
            DashScopeHttpRulePassageReranker.DetailedRerankOutcome detailed = dashReranker.rerankWithUsage(
                    request.query(), fusedParents, request.topK(), request.traceId());
            rerankOutcome = detailed.outcome();
            actualRerankModel = detailed.actualModel();
            rerankPromptTokens = detailed.usage().promptTokens();
            rerankCompletionTokens = detailed.usage().completionTokens();
            rerankTotalTokens = detailed.usage().totalTokens();
        } else {
            rerankOutcome = reranker.rerank(
                    request.query(), fusedParents, request.topK(), request.traceId());
        }
        RuleAgentRunDeadline.checkActive();
        long rerankMs = elapsedMs(rerankStartedNs);

        // 3. 开启逐条过滤时由在线管线用保留证据检测冲突。RRF 路径仍使用现有候选窗口。
        long conflictStartedNs = System.nanoTime();
        List<VersionConflict> conflicts = List.of();
        if (!request.deferRerankedConflicts() || !rerankOutcome.applied()) {
            // topK=1 时回退融合候选，避免单条截断掩盖前二席竞争。
            List<RulePassage> conflictCandidates = rerankOutcome.passages().size() >= 2
                    ? rerankOutcome.passages()
                    : fusedParents;
            conflicts = RuleVersionConflictDetector.detect(request, conflictCandidates);
        }
        long conflictDetectMs = elapsedMs(conflictStartedNs);

        RuleRetrievalResult result = new RuleRetrievalResult(
                rerankOutcome.passages(),
                conflicts,
                vectorOutcome.available(),
                lexicalOutcome.available(),
                rerankOutcome.applied(),
                rerankOutcome.degraded(),
                rerankOutcome.fallbackReason(),
                vectorOutcome.fallbackReason(),
                lexicalOutcome.fallbackReason()
        );
        RetrievalTelemetry telemetry = new RetrievalTelemetry(
                timings.embedding.elapsedMs(),
                timings.vectorSql.elapsedMs(),
                timings.lexicalSql.elapsedMs(),
                rrfParentMs,
                conflictDetectMs,
                vectorOutcome.matches().size(),
                lexicalOutcome.matches().size(),
                fusedParents.size(),
                vectorOutcome.embeddingModel(),
                vectorOutcome.embeddingPromptTokens(),
                vectorOutcome.embeddingTotalTokens(),
                actualRerankModel,
                rerankPromptTokens,
                rerankCompletionTokens,
                rerankTotalTokens,
                fusion.scoresByParent()
        );
        return new TimedRetrievalResult(result, retrievalMs, rerankMs, telemetry);
    }

    private Branches retrieveSerial(RuleRetrievalRequest request, BranchTimings timings) {
        VectorOutcome vector;
        try (var ignored = RuleAgentRunDeadline.capWindow(branchTimeout)) {
            vector = retrieveVectorBranch(request, timings, null);
        }
        RuleAgentRunDeadline.checkActive();
        try (var ignored = RuleAgentRunDeadline.capWindow(branchTimeout)) {
            return new Branches(vector, retrieveLexicalBranch(request, timings, null));
        }
    }

    private Branches retrieveParallel(RuleRetrievalRequest request, BranchTimings timings) {
        Duration window = RuleAgentRunDeadline.limit(branchTimeout);
        long deadline = System.nanoTime() + window.toNanos();
        AtomicBoolean phaseCancelled = new AtomicBoolean(false);
        // 分路共用绝对截止点，等待其中一路时不会给另一路重新计时。
        try (var ignored = RuleAgentRunDeadline.capWindow(window)) {
            var context = RuleAgentExecutionContext.capture();
            var completion = new ExecutorCompletionService<BranchOutcome>(
                    task -> context.start("zhku-rule-recall", task));
            try {
                Future<BranchOutcome> dense = completion.submit(
                        context.wrap(() -> retrieveVectorBranch(request, timings, phaseCancelled)));
                Future<BranchOutcome> lexical = completion.submit(
                        context.wrap(() -> retrieveLexicalBranch(request, timings, phaseCancelled)));
                BranchOutcome first = awaitBranch(completion, deadline);
                if (first != null) {
                    awaitBranch(completion, deadline);
                }
                RuleAgentRunDeadline.checkActive();
                VectorOutcome vector = (VectorOutcome) completedBranch(dense);
                LexicalOutcome words = (LexicalOutcome) completedBranch(lexical);
                if (vector == null) {
                    LOG.warn("向量路检索超时已降级: trace_id={}", request.traceId());
                    vector = new VectorOutcome(false, List.of(), null, 0, 0, "TIMEOUT");
                }
                if (words == null) {
                    LOG.warn("词法路检索超时已降级: trace_id={}", request.traceId());
                    words = new LexicalOutcome(false, List.of(), "TIMEOUT");
                }
                // 双路均不可用时保留 fullyDegraded 契约，由调用方拦截生成。
                return new Branches(vector, words);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                RuleAgentRunDeadline.checkActive();
                throw new CancellationException("分路检索已中断");
            } catch (ExecutionException failure) {
                RuleAgentRunDeadline.checkActive();
                if (failure.getCause() instanceof RuntimeException runtime) {
                    throw runtime;
                }
                if (failure.getCause() instanceof Error error) {
                    throw error;
                }
                throw new RetrieverUnavailableException("分路检索失败", failure.getCause());
            } finally {
                // 先发布阶段取消标志，防止被 JDBC 吞掉中断的子线程继续外调 Embedding 或起 SQL。
                phaseCancelled.set(true);
                timings.stop();
                RuleAgentExecutionContext.finish(List.of(context));
            }
        }
    }

    private static void checkPhaseActive(AtomicBoolean phaseCancelled) {
        if (phaseCancelled != null && phaseCancelled.get()) {
            throw new CancellationException("分路检索阶段已取消");
        }
        RuleAgentRunDeadline.checkActive();
    }

    private static BranchOutcome awaitBranch(ExecutorCompletionService<BranchOutcome> completion, long deadline)
            throws InterruptedException, ExecutionException {
        var next = completion.poll(Math.max(0L, deadline - System.nanoTime()), TimeUnit.NANOSECONDS);
        return next == null ? null : next.get();
    }

    private static BranchOutcome completedBranch(Future<BranchOutcome> future)
            throws InterruptedException, ExecutionException {
        return future.isDone() ? future.get() : null;
    }

    private VectorOutcome retrieveVectorBranch(
            RuleRetrievalRequest request, BranchTimings timings, AtomicBoolean phaseCancelled) {
        if (!options.vectorEnabled() || embeddingClient == null) {
            return VectorOutcome.unavailable(null, 0, 0);
        }
        String embeddingModel = null;
        int embeddingPromptTokens = 0;
        int embeddingTotalTokens = 0;
        try {
            checkPhaseActive(phaseCancelled);
            int declaredDimensions = queryActiveProfileDimensions();
            if (embeddingClient.dimensions() != declaredDimensions) {
                LOG.warn("向量路已降级（profile 维度={}，客户端维度={}）: trace_id={}",
                        declaredDimensions, embeddingClient.dimensions(), request.traceId());
                return VectorOutcome.unavailable(null, 0, 0);
            }
            float[] queryVector;
            checkPhaseActive(phaseCancelled);
            RuleAgentRunDeadline.limit(branchTimeout);
            timings.embedding.start();
            try {
                // profile 连接已归还，HTTP 本身不能持有数据库连接。
                if (embeddingClient instanceof DashScopeHttpEmbeddingClient dashEmbed) {
                    var vecResult = dashEmbed.embedWithUsage(request.query());
                    queryVector = vecResult.vector();
                    embeddingModel = dashEmbed.model();
                    if (vecResult.usage() != null) {
                        embeddingPromptTokens = Math.max(0, vecResult.usage().promptTokens());
                        embeddingTotalTokens = Math.max(0, vecResult.usage().totalTokens());
                    }
                } else {
                    queryVector = embeddingClient.embed(request.query());
                }
            } finally {
                timings.embedding.stop();
            }
            checkPhaseActive(phaseCancelled);
            RuleAgentRunDeadline.limit(branchTimeout);
            if (queryVector == null || queryVector.length != declaredDimensions) {
                LOG.warn("向量路已降级（查询向量长度不匹配）: trace_id={}", request.traceId());
                return VectorOutcome.unavailable(embeddingModel, embeddingPromptTokens, embeddingTotalTokens);
            }
            timings.vectorSql.start();
            try {
                List<ScoredMatch> rankedMatches = queryVectorMatches(
                        request, JdbcStructuredRuleIngestor.toVectorLiteral(queryVector), declaredDimensions);
                RuleAgentRunDeadline.limit(branchTimeout);
                return new VectorOutcome(true, rankedMatches, embeddingModel,
                        embeddingPromptTokens, embeddingTotalTokens, null);
            } finally {
                timings.vectorSql.stop();
            }
        } catch (CancellationException stopped) {
            throw stopped;
        } catch (SQLException | RuntimeException ex) {
            checkPhaseActive(phaseCancelled);
            LOG.warn("向量路检索失败已降级: trace_id={}, error={}",
                    request.traceId(), ex.getClass().getSimpleName());
            // 即使词法路能继续，也要保留供应商额度拒绝或超时的归因。
            String fallbackReason = RuleAgentProviderCallBudget.isExhaustion(ex)
                    ? "CALL_BUDGET_EXHAUSTED"
                    : isTimeoutFailure(ex) ? "TIMEOUT"
                    : ex instanceof RetrieverUnavailableException ? "EMBEDDING_UNAVAILABLE" : null;
            return new VectorOutcome(false, List.of(), embeddingModel,
                    embeddingPromptTokens, embeddingTotalTokens, fallbackReason);
        }
    }

    private static boolean isTimeoutFailure(Throwable failure) {
        var visited = Collections.newSetFromMap(new IdentityHashMap<Throwable, Boolean>());
        for (Throwable cause = failure; cause != null && visited.add(cause); cause = cause.getCause()) {
            if (cause instanceof TimeoutException || cause instanceof HttpTimeoutException
                    || cause instanceof SocketTimeoutException
                    || cause instanceof java.sql.SQLTimeoutException
                    || (cause instanceof SQLException sql && "57014".equals(sql.getSQLState()))
                    || cause instanceof RuleAgentRunDeadline.SubBudgetExceededException
                    || (cause instanceof RetrieverUnavailableException
                    && cause.getMessage() != null && cause.getMessage().contains("超时"))) {
                return true;
            }
        }
        return false;
    }

    private int queryActiveProfileDimensions() throws SQLException {
        return inRecallTransaction(connection -> {
            try (PreparedStatement ps = connection.prepareStatement(
                    "SELECT dimensions, status FROM embedding_profile WHERE profile_id = ?")) {
                boundStatementTimeout(ps);
                ps.setString(1, profileId);
                try (ResultSet rs = ps.executeQuery()) {
                    if (!rs.next()) {
                        throw new RetrieverUnavailableException("profile 未在册: " + profileId);
                    }
                    if (!"ACTIVE".equals(rs.getString("status"))) {
                        throw new RetrieverUnavailableException("profile 非 ACTIVE 状态: " + rs.getString("status"));
                    }
                    return rs.getInt("dimensions");
                }
            }
        });
    }

    @FunctionalInterface
    private interface RecallQuery<T> {
        T run(Connection connection) throws SQLException;
    }

    private <T> T inRecallTransaction(RecallQuery<T> query) throws SQLException {
        RuleAgentRunDeadline.limit(branchTimeout);
        try (var ignored = RuleAgentRunDeadline.jdbcWindow();
             Connection connection = dataSource.getConnection()) {
            RuleAgentRunDeadline.limit(branchTimeout);
            boolean origAutoCommit = connection.getAutoCommit();
            boolean origReadOnly = connection.isReadOnly();
            connection.setAutoCommit(false);
            connection.setReadOnly(true);
            try {
                T result = query.run(connection);
                connection.commit();
                return result;
            } catch (SQLException | RuntimeException failure) {
                try {
                    connection.rollback();
                } catch (SQLException rollbackFailure) {
                    failure.addSuppressed(rollbackFailure);
                }
                throw failure;
            } finally {
                connection.setReadOnly(origReadOnly);
                connection.setAutoCommit(origAutoCommit);
            }
        }
    }

    private void boundStatementTimeout(Statement statement) throws SQLException {
        // JDBC 超时按秒向上取整；调用方按纳秒停止等待，驱动负责取消可能仍在执行的 SQL。
        long nanos = RuleAgentRunDeadline.limit(branchTimeout).toNanos();
        statement.setQueryTimeout(Math.clamp(Math.ceilDiv(nanos, TimeUnit.SECONDS.toNanos(1)), 1, Integer.MAX_VALUE));
    }

    // 两路召回和回表均检查，避免已失效通知占用候选或在召回后继续返回正文。
    static final String STUDENT_SOURCE_VISIBLE = com.zhku.knowledge.publication.StudentSourceVisibility.SQL;

    private static String noticePattern(RuleRetrievalRequest request) {
        var selection = NoticeQuery.resolve(request.query(), request.cohort());
        return selection == null ? null : selection.sqlPattern();
    }

    private List<ScoredMatch> queryVectorMatches(
            RuleRetrievalRequest request, String vectorLiteral, int declaredDimensions) throws SQLException {
        boolean useTyped1024 = declaredDimensions == TYPED_HNSW_DIMENSIONS;
        int innerLimit = Math.max(request.candidateLimit() * 2, 24);
        String distanceExpr = useTyped1024
                ? "entry.embedding_1024 <=> CAST(? AS vector(1024))"
                : "entry.embedding <=> CAST(? AS vector)";
        String notNullCol = useTyped1024 ? "entry.embedding_1024 IS NOT NULL" : "entry.embedding IS NOT NULL";

        String sql = """
                SELECT hnsw_candidates.chunk_id, hnsw_candidates.cosine_distance
                FROM (
                    SELECT entry.chunk_id, (%s) AS cosine_distance
                    FROM retrieval_index_entry entry
                    JOIN embedding_profile profile ON profile.profile_id = entry.profile_id
                    JOIN retrieval_index_run index_run ON index_run.id = entry.run_id
                    JOIN knowledge_chunk chunk ON chunk.id = entry.chunk_id
                    JOIN knowledge_source source ON source.id = chunk.source_id
                    WHERE entry.profile_id = ?
                      AND profile.status = 'ACTIVE'
                      AND index_run.status = 'COMPLETED'
                      AND index_run.profile_id = entry.profile_id
                      AND index_run.chunking_version = entry.chunking_version
                      AND entry.effective_status = 'ACTIVE'
                      AND chunk.effective_status = 'ACTIVE'
                      AND source.effective_status = 'ACTIVE'
                      AND %s
                      AND (CAST(? AS VARCHAR) IS NULL OR entry.doc_family_id = CAST(? AS VARCHAR))
                      AND (
                            CAST(? AS VARCHAR) IS NULL
                            OR entry.applicable_cohorts @> ARRAY['ALL']::text[]
                            OR entry.applicable_cohorts @> ARRAY[CAST(? AS VARCHAR)]::text[]
                      )
                      AND (NOT starts_with(chunk.doc_family_id, 'course_notice:') OR (
                          chunk.doc_family_id LIKE ?
                          AND COALESCE(regexp_replace(chunk.content, '[[:space:]]+', '', 'g') ~ CAST(? AS text), TRUE)
                      ))
                      AND %s
                    ORDER BY %s
                    LIMIT ?
                ) hnsw_candidates
                ORDER BY hnsw_candidates.cosine_distance ASC, hnsw_candidates.chunk_id ASC
                LIMIT ?
                """.formatted(distanceExpr, STUDENT_SOURCE_VISIBLE, notNullCol, distanceExpr);

        return inRecallTransaction(connection -> {
            // pgvector 0.8.6 迭代扫描：解决在严格年级/状态前置 WHERE 过滤下 HNSW 提前耗尽候选导致的漏召回。
            try (Statement stmt = connection.createStatement()) {
                boundStatementTimeout(stmt);
                stmt.execute(options.iterativeScanEnabled()
                        ? "SET LOCAL hnsw.iterative_scan = relaxed_order"
                        : "SET LOCAL hnsw.iterative_scan = off");
                if (options.forceHnswIndexPlan()) {
                    boundStatementTimeout(stmt);
                    stmt.execute("SET LOCAL enable_seqscan = off");
                    boundStatementTimeout(stmt);
                    stmt.execute("SET LOCAL enable_bitmapscan = off");
                    boundStatementTimeout(stmt);
                    stmt.execute("SET LOCAL enable_sort = off");
                }
            }
            try (PreparedStatement ps = connection.prepareStatement(sql)) {
                boundStatementTimeout(ps);
                ps.setString(1, vectorLiteral);
                ps.setString(2, profileId);
                setNullableVarchar(ps, 3, request.docFamilyId());
                setNullableVarchar(ps, 4, request.docFamilyId());
                setNullableVarchar(ps, 5, request.cohort());
                setNullableVarchar(ps, 6, request.cohort());
                ps.setString(7, noticePattern(request));
                ps.setString(8, NoticePlan.from(request.query(), request.cohort()).generalTopicPattern());
                ps.setString(9, vectorLiteral);
                ps.setInt(10, innerLimit);
                ps.setInt(11, request.candidateLimit());

                List<ScoredMatch> matches = new ArrayList<>();
                try (ResultSet rs = ps.executeQuery()) {
                    while (rs.next()) {
                        double dist = rs.getDouble("cosine_distance");
                        matches.add(new ScoredMatch(
                                rs.getObject("chunk_id", UUID.class),
                                rs.wasNull() || Double.isNaN(dist) || Double.isInfinite(dist) ? null : dist));
                    }
                }
                return matches;
            }
        });
    }

    private LexicalOutcome retrieveLexicalBranch(
            RuleRetrievalRequest request, BranchTimings timings, AtomicBoolean phaseCancelled) {
        if (!options.lexicalEnabled()) {
            return new LexicalOutcome(false, List.of(), null);
        }
        checkPhaseActive(phaseCancelled);
        String normalizedQuery = AcademicLexicalTokenizer.normalizeText(request.query());
        String clauseNo = AcademicLexicalTokenizer.extractClauseNo(normalizedQuery).orElse(null);
        String broadTsQuery = AcademicLexicalTokenizer.toTsQueryOrExpression(normalizedQuery).orElse(null);
        String focusOrTsQuery = AcademicLexicalTokenizer.toFocusTsQueryOrExpression(normalizedQuery).orElse(null);
        String focusAndTsQuery = AcademicLexicalTokenizer.toFocusTsQueryAndExpression(normalizedQuery).orElse(null);

        if (clauseNo == null && broadTsQuery == null && normalizedQuery.isBlank()) {
            return new LexicalOutcome(true, List.of(), null);
        }

        String sql = """
                SELECT chunk.id AS chunk_id,
                       (
                         CASE WHEN CAST(? AS VARCHAR) IS NOT NULL AND chunk.clause_no = CAST(? AS VARCHAR) THEN 10.0 ELSE 0.0 END
                         + CASE WHEN CAST(? AS VARCHAR) IS NOT NULL AND chunk.lexical_tsv @@ to_tsquery('simple', CAST(? AS VARCHAR)) THEN 6.0 ELSE 0.0 END
                         + CASE WHEN CAST(? AS VARCHAR) IS NOT NULL THEN ts_rank_cd(chunk.lexical_tsv, to_tsquery('simple', CAST(? AS VARCHAR)), 16) * 4.0 ELSE 0.0 END
                         + CASE WHEN CAST(? AS VARCHAR) IS NOT NULL THEN ts_rank_cd(chunk.lexical_tsv, to_tsquery('simple', CAST(? AS VARCHAR)), 16) * 2.0 ELSE 0.0 END
                         + GREATEST(COALESCE(word_similarity(CAST(? AS VARCHAR), chunk.content), 0.0),
                                    COALESCE(word_similarity(CAST(? AS VARCHAR), chunk.retrieval_text), 0.0)) * 5.0
                       ) AS lexical_score
                FROM knowledge_chunk chunk
                JOIN knowledge_source source ON source.id = chunk.source_id
                WHERE %s
                  AND source.effective_status = 'ACTIVE'
                  AND chunk.effective_status = 'ACTIVE'
                  AND (
                        chunk.chunk_role IN ('CHILD', 'TABLE')
                        OR NOT EXISTS (SELECT 1 FROM knowledge_chunk child WHERE child.parent_chunk_id = chunk.id)
                      )
                  AND (CAST(? AS VARCHAR) IS NULL OR chunk.doc_family_id = CAST(? AS VARCHAR))
                  AND (
                        CAST(? AS VARCHAR) IS NULL
                        OR chunk.applicable_cohorts @> ARRAY['ALL']::text[]
                        OR chunk.applicable_cohorts @> ARRAY[CAST(? AS VARCHAR)]::text[]
                      )
                  AND (
                        (CAST(? AS VARCHAR) IS NOT NULL AND chunk.clause_no = CAST(? AS VARCHAR))
                        OR (CAST(? AS VARCHAR) IS NOT NULL AND chunk.lexical_tsv @@ to_tsquery('simple', CAST(? AS VARCHAR)))
                        OR CAST(? AS VARCHAR) <%% chunk.content
                        OR (chunk.retrieval_text IS NOT NULL AND CAST(? AS VARCHAR) <%% chunk.retrieval_text)
                      )
                  AND (NOT starts_with(chunk.doc_family_id, 'course_notice:') OR (
                          chunk.doc_family_id LIKE ?
                          AND COALESCE(regexp_replace(chunk.content, '[[:space:]]+', '', 'g') ~ CAST(? AS text), TRUE)
                      ))
                ORDER BY lexical_score DESC, chunk.id ASC
                LIMIT ?
                """.formatted(STUDENT_SOURCE_VISIBLE);

        checkPhaseActive(phaseCancelled);
        timings.lexicalSql.start();
        try {
            List<ScoredMatch> rankedMatches = inRecallTransaction(connection -> {
                try (Statement stmt = connection.createStatement()) {
                    boundStatementTimeout(stmt);
                    stmt.execute("SET LOCAL pg_trgm.word_similarity_threshold = 0.25");
                }
                try (PreparedStatement ps = connection.prepareStatement(sql)) {
                    boundStatementTimeout(ps);
                    setNullableVarchar(ps, 1, clauseNo);
                    setNullableVarchar(ps, 2, clauseNo);
                    setNullableVarchar(ps, 3, focusAndTsQuery);
                    setNullableVarchar(ps, 4, focusAndTsQuery);
                    setNullableVarchar(ps, 5, focusOrTsQuery);
                    setNullableVarchar(ps, 6, focusOrTsQuery);
                    setNullableVarchar(ps, 7, broadTsQuery);
                    setNullableVarchar(ps, 8, broadTsQuery);
                    ps.setString(9, normalizedQuery);
                    ps.setString(10, normalizedQuery);
                    setNullableVarchar(ps, 11, request.docFamilyId());
                    setNullableVarchar(ps, 12, request.docFamilyId());
                    setNullableVarchar(ps, 13, request.cohort());
                    setNullableVarchar(ps, 14, request.cohort());
                    setNullableVarchar(ps, 15, clauseNo);
                    setNullableVarchar(ps, 16, clauseNo);
                    setNullableVarchar(ps, 17, broadTsQuery);
                    setNullableVarchar(ps, 18, broadTsQuery);
                    ps.setString(19, normalizedQuery);
                    ps.setString(20, normalizedQuery);
                    ps.setString(21, noticePattern(request));
                    ps.setString(22, NoticePlan.from(request.query(), request.cohort()).generalTopicPattern());
                    ps.setInt(23, request.candidateLimit());

                    List<ScoredMatch> matches = new ArrayList<>();
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            double score = rs.getDouble("lexical_score");
                            matches.add(new ScoredMatch(
                                    rs.getObject("chunk_id", UUID.class),
                                    rs.wasNull() || Double.isNaN(score) || Double.isInfinite(score) ? null : score));
                        }
                    }
                    return matches;
                }
            });
            RuleAgentRunDeadline.limit(branchTimeout);
            return new LexicalOutcome(true, rankedMatches, null);
        } catch (CancellationException stopped) {
            throw stopped;
        } catch (SQLException | RuntimeException ex) {
            checkPhaseActive(phaseCancelled);
            LOG.warn("词法路检索失败已降级: trace_id={}, error={}", request.traceId(), ex.getClass().getSimpleName());
            String fallbackReason = isTimeoutFailure(ex) ? "TIMEOUT" : null;
            return new LexicalOutcome(false, List.of(), fallbackReason);
        } finally {
            timings.lexicalSql.stop();
        }
    }

    private FusionOutcome fuseAndBacktrackParents(
            List<ScoredMatch> vectorMatches, List<ScoredMatch> lexicalMatches, int maxParents, boolean inspect) {
        Map<UUID, FusedRank> fusedByLeaf = new LinkedHashMap<>();
        accumulateRanks(fusedByLeaf, vectorMatches, true);
        accumulateRanks(fusedByLeaf, lexicalMatches, false);

        if (fusedByLeaf.isEmpty()) {
            return new FusionOutcome(List.of(), Map.of(), Map.of());
        }

        Map<UUID, ResolvedRow> resolvedByLeaf = loadLeafAndParentRows(List.copyOf(fusedByLeaf.keySet()));

        // 子切片命中的同父节点兄弟切片按最高 RRF 折叠回同一完整父条款，同时保留最优分路名次与原始得分。
        Map<UUID, RulePassage> collapsedByParent = new LinkedHashMap<>();
        Map<UUID, CandidateScore> scoresByParent = new LinkedHashMap<>();
        for (Map.Entry<UUID, FusedRank> entry : fusedByLeaf.entrySet()) {
            UUID leafId = entry.getKey();
            ResolvedRow row = resolvedByLeaf.get(leafId);
            if (row == null) {
                continue;
            }
            FusedRank rank = entry.getValue();
            RulePassage candidate = new RulePassage(
                    row.parentId(),
                    leafId,
                    row.sourceId(),
                    row.sourceTitle(),
                    row.docFamilyId(),
                    row.docVersion(),
                    row.applicableCohorts(),
                    row.clauseNo(),
                    row.hierarchyPath(),
                    row.sourceLocator(),
                    row.pageNumber(),
                    row.parentContent(),
                    row.leafSnippet(),
                    row.parentChecksum(),
                    rank.rrfScore(),
                    null,
                    rank.vectorRank(),
                    rank.lexicalRank()
            );

            collapsedByParent.merge(row.parentId(), candidate, PgHybridRuleRetriever::mergeSiblingPassages);
            scoresByParent.merge(
                    row.parentId(),
                    new CandidateScore(rank.cosineDistance(), rank.lexicalScore()),
                    PgHybridRuleRetriever::mergeCandidateScores);
        }

        List<RulePassage> ordered = new ArrayList<>(collapsedByParent.values());
        ordered.sort(Comparator.comparingDouble(RulePassage::rrfScore).reversed()
                .thenComparing(RulePassage::chunkId));
        List<RulePassage> limited = ordered.stream().limit(maxParents).toList();
        Map<UUID, CandidateScore> retainedScores = new LinkedHashMap<>(limited.size());
        for (RulePassage p : limited) {
            CandidateScore score = scoresByParent.get(p.chunkId());
            if (score != null) {
                retainedScores.put(p.chunkId(), score);
            }
        }
        return new FusionOutcome(limited, retainedScores, inspect ? resolvedByLeaf : Map.of());
    }

    private static List<RecallHit> inspectHits(List<ScoredMatch> matches, Map<UUID, ResolvedRow> resolvedLeaves) {
        return matches.stream().map(match -> {
            ResolvedRow row = resolvedLeaves.get(match.chunkId());
            return new RecallHit(match.chunkId(), match.score(), row == null ? null : row.leafSnippet());
        }).toList();
    }

    private void accumulateRanks(Map<UUID, FusedRank> target, List<ScoredMatch> rankedMatches, boolean vector) {
        for (int i = 0; i < rankedMatches.size(); i++) {
            ScoredMatch match = rankedMatches.get(i);
            UUID id = match.chunkId();
            int rank = i + 1;
            double delta = 1.0 / (rrfK + rank);
            FusedRank current = target.computeIfAbsent(id, ignored -> new FusedRank());
            current.rrfScore += delta;
            if (vector) {
                current.vectorRank = current.vectorRank == null ? rank : Math.min(current.vectorRank, rank);
                current.cosineDistance = minNullableDouble(current.cosineDistance, match.score());
            } else {
                current.lexicalRank = current.lexicalRank == null ? rank : Math.min(current.lexicalRank, rank);
                current.lexicalScore = maxNullableDouble(current.lexicalScore, match.score());
            }
        }
    }

    private static CandidateScore mergeCandidateScores(CandidateScore first, CandidateScore second) {
        return new CandidateScore(
                minNullableDouble(first.cosineDistance(), second.cosineDistance()),
                maxNullableDouble(first.lexicalScore(), second.lexicalScore()));
    }

    private static RulePassage mergeSiblingPassages(RulePassage first, RulePassage second) {
        RulePassage winner = second.rrfScore() > first.rrfScore() ? second : first;
        Integer bestVector = minNullable(first.vectorRank(), second.vectorRank());
        Integer bestLexical = minNullable(first.lexicalRank(), second.lexicalRank());
        return new RulePassage(
                winner.chunkId(),
                winner.matchedChunkId(),
                winner.sourceId(),
                winner.sourceTitle(),
                winner.docFamilyId(),
                winner.docVersion(),
                winner.applicableCohorts(),
                winner.clauseNo(),
                winner.hierarchyPath(),
                winner.sourceLocator(),
                winner.pageNumber(),
                winner.content(),
                winner.matchedSnippet(),
                winner.contentChecksum(),
                Math.max(first.rrfScore(), second.rrfScore()),
                null,
                bestVector,
                bestLexical
        );
    }

    private Map<UUID, ResolvedRow> loadLeafAndParentRows(List<UUID> leafIds) {
        String sql = """
                SELECT leaf.id AS leaf_id,
                       COALESCE(parent.id, leaf.id) AS parent_id,
                       source.id AS source_id,
                       source.title AS source_title,
                       COALESCE(parent.doc_family_id, leaf.doc_family_id) AS doc_family_id,
                       COALESCE(parent.doc_version, leaf.doc_version) AS doc_version,
                       COALESCE(parent.applicable_cohorts, leaf.applicable_cohorts) AS applicable_cohorts,
                       COALESCE(parent.clause_no, leaf.clause_no) AS clause_no,
                       COALESCE(parent.hierarchy_path, leaf.hierarchy_path) AS hierarchy_path,
                       COALESCE(parent.source_locator, leaf.source_locator) AS source_locator,
                       COALESCE(parent.page_number, leaf.page_number) AS page_number,
                       COALESCE(parent.generation_content, parent.content,
                                leaf.generation_content, leaf.content) AS parent_content,
                       COALESCE(leaf.retrieval_text, leaf.content) AS leaf_snippet,
                       COALESCE(parent.content_checksum, leaf.content_checksum) AS parent_checksum
                FROM knowledge_chunk leaf
                LEFT JOIN knowledge_chunk parent ON parent.id = leaf.parent_chunk_id
                JOIN knowledge_source source ON source.id = leaf.source_id
                WHERE leaf.id = ANY (?)
                  AND source.effective_status = 'ACTIVE'
                  AND %s
                """.formatted(STUDENT_SOURCE_VISIBLE);
        try {
            return inRecallTransaction(connection -> {
                Map<UUID, ResolvedRow> result = new HashMap<>(leafIds.size());
                Array uuidArray = connection.createArrayOf("uuid", leafIds.toArray(UUID[]::new));
                try (PreparedStatement ps = connection.prepareStatement(sql)) {
                    boundStatementTimeout(ps);
                    ps.setArray(1, uuidArray);
                    try (ResultSet rs = ps.executeQuery()) {
                        while (rs.next()) {
                            UUID leafId = rs.getObject("leaf_id", UUID.class);
                            List<String> cohorts = extractSqlArray(rs.getArray("applicable_cohorts"));
                            result.put(leafId, new ResolvedRow(
                                    leafId,
                                    rs.getObject("parent_id", UUID.class),
                                    rs.getObject("source_id", UUID.class),
                                    rs.getString("source_title"),
                                    rs.getString("doc_family_id"),
                                    rs.getString("doc_version"),
                                    cohorts,
                                    rs.getString("clause_no"),
                                    rs.getString("hierarchy_path"),
                                    rs.getString("source_locator"),
                                    (Integer) rs.getObject("page_number"),
                                    rs.getString("parent_content"),
                                    rs.getString("leaf_snippet"),
                                    rs.getString("parent_checksum").toLowerCase(java.util.Locale.ROOT)
                            ));
                        }
                    }
                } finally {
                    uuidArray.free();
                }
                return result;
            });
        } catch (SQLException ex) {
            RuleAgentRunDeadline.checkActive();
            if (isTimeoutFailure(ex)) {
                throw new RetrieverUnavailableException("父子条款回溯查询超时", ex);
            }
            throw new IllegalStateException("父子条款回溯查询失败", ex);
        }
    }

    private static List<String> extractSqlArray(Array array) throws SQLException {
        if (array == null) {
            return List.of("ALL");
        }
        try {
            Object raw = array.getArray();
            if (raw instanceof String[] strings) {
                return StructuredRuleDocument.normalizeCohorts(List.of(strings));
            }
            return List.of("ALL");
        } finally {
            array.free();
        }
    }

    private static void setNullableVarchar(PreparedStatement ps, int index, String value) throws SQLException {
        if (value == null) {
            ps.setNull(index, Types.VARCHAR);
        } else {
            ps.setString(index, value);
        }
    }

    private static Integer minNullable(Integer a, Integer b) {
        if (a == null) {
            return b;
        }
        if (b == null) {
            return a;
        }
        return Math.min(a, b);
    }

    private static long elapsedMs(long startedNs) {
        return Math.max(0L, (System.nanoTime() - startedNs) / 1_000_000L);
    }

    private static Double minNullableDouble(Double a, Double b) {
        if (a == null) {
            return b;
        }
        if (b == null) {
            return a;
        }
        return Math.min(a, b);
    }

    private static Double maxNullableDouble(Double a, Double b) {
        if (a == null) {
            return b;
        }
        if (b == null) {
            return a;
        }
        return Math.max(a, b);
    }

    private record ScoredMatch(UUID chunkId, Double score) {
    }

    private sealed interface BranchOutcome permits VectorOutcome, LexicalOutcome {}

    private record Branches(VectorOutcome vector, LexicalOutcome lexical) {}

    private record VectorOutcome(
            boolean available,
            List<ScoredMatch> matches,
            String embeddingModel,
            int embeddingPromptTokens,
            int embeddingTotalTokens,
            String fallbackReason
    ) implements BranchOutcome {
        static VectorOutcome unavailable(String model, int promptTokens, int totalTokens) {
            return new VectorOutcome(false, List.of(), model, promptTokens, totalTokens, null);
        }
    }

    private record LexicalOutcome(boolean available, List<ScoredMatch> matches, String fallbackReason)
            implements BranchOutcome {}

    private static final class BranchTimings {
        private final StageTimer embedding = new StageTimer();
        private final StageTimer vectorSql = new StageTimer();
        private final StageTimer lexicalSql = new StageTimer();

        void stop() {
            embedding.stop();
            vectorSql.stop();
            lexicalSql.stop();
        }
    }

    private static final class StageTimer {
        private Long started;
        private Long finished;

        synchronized void start() {
            if (finished == null) {
                started = System.nanoTime();
            }
        }

        synchronized void stop() {
            if (finished == null) {
                finished = System.nanoTime();
            }
        }

        synchronized long elapsedMs() {
            return started == null ? 0L : TimeUnit.NANOSECONDS.toMillis(finished - started);
        }
    }

    private record FusionOutcome(
            List<RulePassage> passages, Map<UUID, CandidateScore> scoresByParent, Map<UUID, ResolvedRow> resolvedLeaves) {
    }

    private static final class FusedRank {
        double rrfScore;
        Integer vectorRank;
        Integer lexicalRank;
        Double cosineDistance;
        Double lexicalScore;

        double rrfScore() {
            return rrfScore;
        }

        Integer vectorRank() {
            return vectorRank;
        }

        Integer lexicalRank() {
            return lexicalRank;
        }

        Double cosineDistance() {
            return cosineDistance;
        }

        Double lexicalScore() {
            return lexicalScore;
        }
    }

    private record ResolvedRow(
            UUID leafId,
            UUID parentId,
            UUID sourceId,
            String sourceTitle,
            String docFamilyId,
            String docVersion,
            List<String> applicableCohorts,
            String clauseNo,
            String hierarchyPath,
            String sourceLocator,
            Integer pageNumber,
            String parentContent,
            String leafSnippet,
            String parentChecksum
    ) {
    }
}
