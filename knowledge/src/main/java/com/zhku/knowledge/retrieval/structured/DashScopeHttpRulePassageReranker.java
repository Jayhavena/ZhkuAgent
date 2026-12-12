package com.zhku.knowledge.retrieval.structured;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhku.knowledge.retrieval.structured.DashScopeRerankConfig.Protocol;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.RulePassage;
import com.zhku.knowledge.ruleagent.DashScopeHttpTransport;
import com.zhku.knowledge.ruleagent.RuleAgentProviderCallBudget;
import com.zhku.knowledge.ruleagent.RuleAgentRunDeadline;
import com.zhku.knowledge.ruleagent.RuleAgentTraceContext;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 阿里云百炼文本重排 HTTP 适配器（支持 {@code qwen3.7-text-rerank} / {@code qwen3-rerank}）。
 *
 * <p>可靠性边界：
 * <ul>
 *   <li>外调重排前显式断言当前线程未持有数据库事务，防止网络抖动拖死数据库连接池；</li>
 *   <li>主模型触发额度/状态异常（403/404/429/5xx/超时/空结果）时，若配置了备选模型则自动冷却主模型并切换，
 *       避免回退纯 RRF 造成跨章多条款召回下滑；若仍不可用，则记录带 {@code trace_id} 的告警并优雅降级回 RRF。</li>
 * </ul>
 */
public final class DashScopeHttpRulePassageReranker implements RulePassageReranker {

    private static final Logger LOG = LoggerFactory.getLogger(DashScopeHttpRulePassageReranker.class);
    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Duration PRIMARY_COOLDOWN = Duration.ofMinutes(5);

    private final DashScopeRerankConfig config;
    private final Function<String, String> envReader;
    private final Clock clock;
    private final HttpClient httpClient;
    private final RuleAgentProviderCallBudget callBudget;
    private final AtomicReference<Instant> primaryCooldownUntil = new AtomicReference<>();

    public DashScopeHttpRulePassageReranker(DashScopeRerankConfig config) {
        this(config, System::getenv, Clock.systemUTC());
    }

    public DashScopeHttpRulePassageReranker(DashScopeRerankConfig config, RuleAgentProviderCallBudget callBudget) {
        this(config, System::getenv, Clock.systemUTC(), callBudget);
    }

    public DashScopeHttpRulePassageReranker(DashScopeRerankConfig config, Function<String, String> envReader) {
        this(config, envReader, Clock.systemUTC());
    }

    public DashScopeHttpRulePassageReranker(
            DashScopeRerankConfig config,
            Function<String, String> envReader,
            Clock clock
    ) {
        this(config, envReader, clock, RuleAgentProviderCallBudget.unlimited());
    }

    public DashScopeHttpRulePassageReranker(
            DashScopeRerankConfig config,
            Function<String, String> envReader,
            Clock clock,
            RuleAgentProviderCallBudget callBudget
    ) {
        this.callBudget = Objects.requireNonNull(callBudget, "callBudget 不能为空");
        this.config = Objects.requireNonNull(config, "config 不能为空");
        this.envReader = Objects.requireNonNull(envReader, "envReader 不能为空");
        this.clock = Objects.requireNonNull(clock, "clock 不能为空");
        this.httpClient = DashScopeHttpTransport.newHardenedHttpClient(config.connectTimeout());
    }

    public record RerankUsage(int promptTokens, int completionTokens, int totalTokens) {
        public static final RerankUsage ZERO = new RerankUsage(0, 0, 0);
    }

    /**
     * 扩展重排返回：保留 {@link RerankOutcome} 兼容契约的同时，把当次实际生效模型名（主模型或冷却切换后的备选模型）
     * 与响应 {@code usage} Token 明细透传给检索引擎与审计账本，避免改动受限接口 {@link RulePassageReranker}。
     */
    public record DetailedRerankOutcome(
            RerankOutcome outcome,
            String actualModel,
            RerankUsage usage,
            long latencyMs
    ) {
        public DetailedRerankOutcome {
            Objects.requireNonNull(outcome, "outcome 不能为空");
            usage = usage == null ? RerankUsage.ZERO : usage;
            latencyMs = Math.max(0L, latencyMs);
        }
    }

    public String configuredModel() {
        return config.model();
    }

    public String fallbackModel() {
        return config.fallbackModel();
    }

    @Override
    public RerankOutcome rerank(String query, List<RulePassage> candidates, int topN, String traceId) {
        return rerankWithUsage(query, candidates, topN, traceId).outcome();
    }

    public DetailedRerankOutcome rerankWithUsage(String query, List<RulePassage> candidates, int topN, String traceId) {
        Objects.requireNonNull(query, "query 不能为空");
        Objects.requireNonNull(candidates, "candidates 不能为空");
        if (topN < 1) {
            throw new IllegalArgumentException("topN 必须大于 0: " + topN);
        }
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("严禁在数据库事务内调用重排 HTTP 接口");
        }

        long startedNs = System.nanoTime();
        int effectiveTopN = Math.min(topN, Math.min(config.topN(), Math.max(candidates.size(), 1)));
        List<RulePassage> fallbackTopN = candidates.stream().limit(effectiveTopN).toList();

        if (!config.enabled() || candidates.isEmpty()) {
            return new DetailedRerankOutcome(
                    new RerankOutcome(fallbackTopN, false, false, null),
                    null, RerankUsage.ZERO, elapsedMs(startedNs));
        }

        String resolvedTrace = RuleAgentTraceContext.resolveOrGenerate(traceId);
        String apiKey = envReader.apply(config.apiKeyEnvVar());
        if (apiKey == null || apiKey.isBlank()) {
            LOG.warn("百炼重排已降级回 RRF（未配置密钥环境变量 {}）: trace_id={}",
                    config.apiKeyEnvVar(), resolvedTrace);
            return new DetailedRerankOutcome(
                    new RerankOutcome(fallbackTopN, false, true, "MISSING_API_KEY:" + config.apiKeyEnvVar()),
                    null, RerankUsage.ZERO, elapsedMs(startedNs));
        }

        String secondary = config.fallbackModel();
        Instant now = clock.instant();
        Instant cooldownUntil = primaryCooldownUntil.get();
        if (secondary != null && cooldownUntil != null && now.isBefore(cooldownUntil)) {
            ModelCallResult secResult = callModel(
                    secondary, query, candidates, effectiveTopN, apiKey, resolvedTrace);
            if (secResult.success()) {
                return new DetailedRerankOutcome(
                        new RerankOutcome(secResult.passages(), true, false, "FALLBACK_MODEL:" + secondary),
                        secResult.actualModel(), secResult.usage(), elapsedMs(startedNs));
            }
            return new DetailedRerankOutcome(
                    new RerankOutcome(fallbackTopN, false, true, secResult.failureReason()),
                    null, RerankUsage.ZERO, elapsedMs(startedNs));
        }

        ModelCallResult primaryResult = callModel(
                config.model(), query, candidates, effectiveTopN, apiKey, resolvedTrace);
        if (primaryResult.success()) {
            return new DetailedRerankOutcome(
                    new RerankOutcome(primaryResult.passages(), true, false, null),
                    primaryResult.actualModel(), primaryResult.usage(), elapsedMs(startedNs));
        }

        if (secondary != null && shouldFailoverToSecondary(primaryResult)) {
            // 403 额度耗尽或 404 模型不可用短期内不会自愈，设置冷却窗避免后续请求重复承担无效往返时延。
            if (primaryResult.httpStatus() == 403 || primaryResult.httpStatus() == 404) {
                primaryCooldownUntil.set(now.plus(PRIMARY_COOLDOWN));
            }
            LOG.warn("主重排模型 {} 失败({})，自动切换备选模型 {}: trace_id={}",
                    config.model(), primaryResult.failureReason(), secondary, resolvedTrace);
            ModelCallResult secResult = callModel(
                    secondary, query, candidates, effectiveTopN, apiKey, resolvedTrace);
            if (secResult.success()) {
                return new DetailedRerankOutcome(
                        new RerankOutcome(secResult.passages(), true, false, "FALLBACK_MODEL:" + secondary),
                        secResult.actualModel(), secResult.usage(), elapsedMs(startedNs));
            }
            return new DetailedRerankOutcome(
                    new RerankOutcome(fallbackTopN, false, true, secResult.failureReason()),
                    null, RerankUsage.ZERO, elapsedMs(startedNs));
        }

        return new DetailedRerankOutcome(
                new RerankOutcome(fallbackTopN, false, true, primaryResult.failureReason()),
                null, RerankUsage.ZERO, elapsedMs(startedNs));
    }

    private ModelCallResult callModel(
            String targetModel,
            String query,
            List<RulePassage> candidates,
            int effectiveTopN,
            String apiKey,
            String resolvedTrace
    ) {
        try {
            String requestBody = buildRequestJson(targetModel, query, candidates, effectiveTopN);
            HttpRequest.Builder request = HttpRequest.newBuilder()
                    .uri(URI.create(config.endpoint()))
                    .header("Authorization", "Bearer " + apiKey.strip())
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .header(RuleAgentTraceContext.TRACE_HEADER, resolvedTrace)
                    .POST(HttpRequest.BodyPublishers.ofString(requestBody, StandardCharsets.UTF_8));

            HttpResponse<String> response = DashScopeHttpTransport.send(
                    httpClient, request, config.readTimeout(), callBudget, "rerank:" + targetModel, 512 * 1024);
            if (response.statusCode() != 200) {
                LOG.warn("百炼重排请求非 200 状态已触发降级逻辑: trace_id={}, status={}, model={}",
                        resolvedTrace, response.statusCode(), targetModel);
                return ModelCallResult.failed(response.statusCode(), "HTTP_" + response.statusCode());
            }

            ParsedRerankResponse parsed = parseResponse(response.body(), targetModel, candidates, effectiveTopN);
            if (parsed.passages().isEmpty()) {
                LOG.warn("百炼重排响应未包含有效结果已触发降级逻辑: trace_id={}, model={}",
                        resolvedTrace, targetModel);
                return ModelCallResult.failed(200, "EMPTY_RESULTS");
            }
            return ModelCallResult.succeeded(parsed.passages(), parsed.actualModel(), parsed.usage());
        } catch (RuleAgentProviderCallBudget.ExhaustedException exhausted) {
            return ModelCallResult.failed(-1, "CALL_BUDGET_EXHAUSTED");
        } catch (HttpTimeoutException | RuleAgentRunDeadline.SubBudgetExceededException timeout) {
            RuleAgentRunDeadline.checkActive();
            LOG.warn("百炼重排请求超时: trace_id={}, timeoutMs={}, model={}",
                    resolvedTrace, config.readTimeout().toMillis(), targetModel);
            return ModelCallResult.failed(-1, "TIMEOUT");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            LOG.warn("百炼重排请求被中断: trace_id={}, model={}", resolvedTrace, targetModel);
            var cancelled = new CancellationException("百炼重排请求被中断");
            cancelled.initCause(interrupted);
            throw cancelled;
        } catch (CancellationException cancelled) {
            throw cancelled;
        } catch (DashScopeHttpTransport.ResponseTooLargeException oversized) {
            LOG.warn("百炼重排响应体超出安全上限已降级: trace_id={}, model={}, detail={}",
                    resolvedTrace, targetModel, oversized.getMessage());
            return ModelCallResult.failed(-1, "RESPONSE_TOO_LARGE");
        } catch (IOException | RuntimeException ex) {
            LOG.warn("百炼重排请求异常: trace_id={}, error={}, model={}",
                    resolvedTrace, ex.getClass().getSimpleName(), targetModel);
            return ModelCallResult.failed(-1, "IO_OR_PARSE_ERROR:" + ex.getClass().getSimpleName());
        }
    }

    private static boolean shouldFailoverToSecondary(ModelCallResult result) {
        // 主备模型共用额度，耗尽后切换只会再产生一次拒绝。
        if ("CALL_BUDGET_EXHAUSTED".equals(result.failureReason())) {
            return false;
        }
        int status = result.httpStatus();
        return status == 403 || status == 404 || status == 429 || status >= 500
                || "TIMEOUT".equals(result.failureReason())
                || "EMPTY_RESULTS".equals(result.failureReason());
    }

    private record ModelCallResult(
            boolean success,
            List<RulePassage> passages,
            String actualModel,
            RerankUsage usage,
            int httpStatus,
            String failureReason
    ) {
        static ModelCallResult succeeded(List<RulePassage> passages, String actualModel, RerankUsage usage) {
            return new ModelCallResult(true, passages, actualModel, usage, 200, null);
        }

        static ModelCallResult failed(int httpStatus, String reason) {
            return new ModelCallResult(false, List.of(), null, RerankUsage.ZERO, httpStatus, reason);
        }
    }

    private record ParsedRerankResponse(List<RulePassage> passages, String actualModel, RerankUsage usage) {
    }

    private String buildRequestJson(
            String targetModel, String query, List<RulePassage> candidates, int topN) throws IOException {
        List<String> documents = candidates.stream()
                .map(DashScopeHttpRulePassageReranker::formatDocumentForRerank)
                .toList();

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", targetModel);
        if (config.protocol() == Protocol.OPENAI_COMPATIBLE) {
            payload.put("query", query);
            payload.put("documents", documents);
            payload.put("top_n", topN);
            payload.put("instruct", config.instruct());
        } else {
            payload.put("input", Map.of("query", query, "documents", documents));
            payload.put("parameters", Map.of(
                    "top_n", topN,
                    "return_documents", false,
                    "instruct", config.instruct()
            ));
        }
        return JSON.writeValueAsString(payload);
    }

    private ParsedRerankResponse parseResponse(
            String body, String requestedModel, List<RulePassage> candidates, int topN) throws IOException {
        JsonNode root = JSON.readTree(body);
        String actualModel = root.path("model").asText("").strip();
        if (actualModel.isEmpty()) {
            actualModel = requestedModel;
        }
        RerankUsage usage = parseUsage(root.path("usage"));

        JsonNode resultsNode = root.has("results") ? root.path("results") : root.path("output").path("results");
        if (!resultsNode.isArray() || resultsNode.isEmpty()) {
            return new ParsedRerankResponse(List.of(), actualModel, usage);
        }

        record ScoredIdx(int index, double score) {
        }

        List<ScoredIdx> parsed = new ArrayList<>();
        for (JsonNode item : resultsNode) {
            if (!item.has("index") || !item.get("index").canConvertToInt()) {
                continue;
            }
            int idx = item.get("index").asInt(-1);
            if (idx < 0 || idx >= candidates.size()) {
                continue;
            }
            double score = item.path("relevance_score").asDouble(Double.NaN);
            if (Double.isNaN(score) || Double.isInfinite(score)) {
                continue;
            }
            parsed.add(new ScoredIdx(idx, score));
        }
        if (parsed.isEmpty()) {
            return new ParsedRerankResponse(List.of(), actualModel, usage);
        }

        parsed.sort(Comparator.comparingDouble(ScoredIdx::score).reversed().thenComparingInt(ScoredIdx::index));

        List<RulePassage> reordered = new ArrayList<>();
        boolean[] used = new boolean[candidates.size()];
        for (ScoredIdx entry : parsed) {
            if (used[entry.index()]) {
                continue;
            }
            used[entry.index()] = true;
            reordered.add(candidates.get(entry.index()).withRerankScore(entry.score()));
            if (reordered.size() == topN) {
                break;
            }
        }
        return new ParsedRerankResponse(reordered, actualModel, usage);
    }

    private static RerankUsage parseUsage(JsonNode usageNode) {
        if (usageNode == null || !usageNode.isObject()) {
            return RerankUsage.ZERO;
        }
        int prompt = firstNonNegativeInt(usageNode, "prompt_tokens", "input_tokens");
        int completion = firstNonNegativeInt(usageNode, "completion_tokens", "output_tokens");
        int total = firstNonNegativeInt(usageNode, "total_tokens");
        int normalizedTotal = Math.max(prompt + completion, total);
        // 百炼重排常仅返回 usage.total_tokens（重排无输出生成），归入 promptTokens 以保持 calls[] 口径一致。
        if (prompt == 0 && completion == 0 && normalizedTotal > 0) {
            prompt = normalizedTotal;
        }
        return new RerankUsage(prompt, completion, normalizedTotal);
    }

    private static int firstNonNegativeInt(JsonNode node, String... fieldNames) {
        for (String name : fieldNames) {
            JsonNode child = node.path(name);
            if (child.isNumber()) {
                return Math.max(0, child.asInt(0));
            }
        }
        return 0;
    }

    private static long elapsedMs(long startedNs) {
        return Math.max(0L, (System.nanoTime() - startedNs) / 1_000_000L);
    }

    private static String formatDocumentForRerank(RulePassage passage) {
        if (passage.hierarchyPath() != null && !passage.hierarchyPath().isBlank()) {
            return "[" + passage.hierarchyPath() + "]\n" + passage.content();
        }
        return passage.content();
    }
}
