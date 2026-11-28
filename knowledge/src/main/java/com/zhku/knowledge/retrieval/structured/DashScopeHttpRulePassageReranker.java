package com.zhku.knowledge.retrieval.structured;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhku.knowledge.retrieval.structured.DashScopeRerankConfig.Protocol;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.RulePassage;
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
    private final AtomicReference<Instant> primaryCooldownUntil = new AtomicReference<>();

    public DashScopeHttpRulePassageReranker(DashScopeRerankConfig config) {
        this(config, System::getenv, Clock.systemUTC());
    }

    public DashScopeHttpRulePassageReranker(DashScopeRerankConfig config, Function<String, String> envReader) {
        this(config, envReader, Clock.systemUTC());
    }

    public DashScopeHttpRulePassageReranker(
            DashScopeRerankConfig config,
            Function<String, String> envReader,
            Clock clock
    ) {
        this.config = Objects.requireNonNull(config, "config 不能为空");
        this.envReader = Objects.requireNonNull(envReader, "envReader 不能为空");
        this.clock = Objects.requireNonNull(clock, "clock 不能为空");
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(config.connectTimeout())
                .build();
    }

    @Override
    public RerankOutcome rerank(String query, List<RulePassage> candidates, int topN, String traceId) {
        Objects.requireNonNull(query, "query 不能为空");
        Objects.requireNonNull(candidates, "candidates 不能为空");
        if (topN < 1) {
            throw new IllegalArgumentException("topN 必须大于 0: " + topN);
        }
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("严禁在数据库事务内调用重排 HTTP 接口");
        }

        int effectiveTopN = Math.min(topN, Math.min(config.topN(), Math.max(candidates.size(), 1)));
        List<RulePassage> fallbackTopN = candidates.stream().limit(effectiveTopN).toList();

        if (!config.enabled() || candidates.isEmpty()) {
            return new RerankOutcome(fallbackTopN, false, false, null);
        }

        String resolvedTrace = RuleAgentTraceContext.resolveOrGenerate(traceId);
        String apiKey = envReader.apply(config.apiKeyEnvVar());
        if (apiKey == null || apiKey.isBlank()) {
            LOG.warn("百炼重排已降级回 RRF（未配置密钥环境变量 {}）: trace_id={}",
                    config.apiKeyEnvVar(), resolvedTrace);
            return new RerankOutcome(fallbackTopN, false, true, "MISSING_API_KEY:" + config.apiKeyEnvVar());
        }

        String secondary = config.fallbackModel();
        Instant now = clock.instant();
        Instant cooldownUntil = primaryCooldownUntil.get();
        if (secondary != null && cooldownUntil != null && now.isBefore(cooldownUntil)) {
            ModelCallResult secResult = callModel(
                    secondary, query, candidates, effectiveTopN, apiKey, resolvedTrace);
            if (secResult.success()) {
                return new RerankOutcome(secResult.passages(), true, false, "FALLBACK_MODEL:" + secondary);
            }
            return new RerankOutcome(fallbackTopN, false, true, secResult.failureReason());
        }

        ModelCallResult primaryResult = callModel(
                config.model(), query, candidates, effectiveTopN, apiKey, resolvedTrace);
        if (primaryResult.success()) {
            return new RerankOutcome(primaryResult.passages(), true, false, null);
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
                return new RerankOutcome(secResult.passages(), true, false, "FALLBACK_MODEL:" + secondary);
            }
            return new RerankOutcome(fallbackTopN, false, true, secResult.failureReason());
        }

        return new RerankOutcome(fallbackTopN, false, true, primaryResult.failureReason());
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
            HttpRequest request = HttpRequest.newBuilder()
                    .uri(URI.create(config.endpoint()))
                    .timeout(config.readTimeout())
                    .header("Authorization", "Bearer " + apiKey.strip())
                    .header("Content-Type", "application/json")
                    .header("Accept", "application/json")
                    .header(RuleAgentTraceContext.TRACE_HEADER, resolvedTrace)
                    .POST(HttpRequest.BodyPublishers.ofString(requestBody, StandardCharsets.UTF_8))
                    .build();

            HttpResponse<String> response = httpClient.send(
                    request, HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8));
            if (response.statusCode() != 200) {
                LOG.warn("百炼重排请求非 200 状态已触发降级逻辑: trace_id={}, status={}, model={}",
                        resolvedTrace, response.statusCode(), targetModel);
                return ModelCallResult.failed(response.statusCode(), "HTTP_" + response.statusCode());
            }

            List<RulePassage> reranked = parseAndReorder(response.body(), candidates, effectiveTopN);
            if (reranked.isEmpty()) {
                LOG.warn("百炼重排响应未包含有效结果已触发降级逻辑: trace_id={}, model={}",
                        resolvedTrace, targetModel);
                return ModelCallResult.failed(200, "EMPTY_RESULTS");
            }
            return ModelCallResult.succeeded(reranked);
        } catch (HttpTimeoutException timeout) {
            LOG.warn("百炼重排请求超时: trace_id={}, timeoutMs={}, model={}",
                    resolvedTrace, config.readTimeout().toMillis(), targetModel);
            return ModelCallResult.failed(-1, "TIMEOUT");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            LOG.warn("百炼重排请求被中断: trace_id={}, model={}", resolvedTrace, targetModel);
            return ModelCallResult.failed(-1, "INTERRUPTED");
        } catch (IOException | RuntimeException ex) {
            LOG.warn("百炼重排请求异常: trace_id={}, error={}, model={}",
                    resolvedTrace, ex.getClass().getSimpleName(), targetModel);
            return ModelCallResult.failed(-1, "IO_OR_PARSE_ERROR:" + ex.getClass().getSimpleName());
        }
    }

    private static boolean shouldFailoverToSecondary(ModelCallResult result) {
        if ("INTERRUPTED".equals(result.failureReason())) {
            return false;
        }
        int status = result.httpStatus();
        return status == 403 || status == 404 || status == 429 || status >= 500
                || "TIMEOUT".equals(result.failureReason())
                || "EMPTY_RESULTS".equals(result.failureReason());
    }

    private record ModelCallResult(boolean success, List<RulePassage> passages, int httpStatus, String failureReason) {
        static ModelCallResult succeeded(List<RulePassage> passages) {
            return new ModelCallResult(true, passages, 200, null);
        }

        static ModelCallResult failed(int httpStatus, String reason) {
            return new ModelCallResult(false, List.of(), httpStatus, reason);
        }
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

    private List<RulePassage> parseAndReorder(String body, List<RulePassage> candidates, int topN) throws IOException {
        JsonNode root = JSON.readTree(body);
        JsonNode resultsNode = root.has("results") ? root.path("results") : root.path("output").path("results");
        if (!resultsNode.isArray() || resultsNode.isEmpty()) {
            return List.of();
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
            return List.of();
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
        return reordered;
    }

    private static String formatDocumentForRerank(RulePassage passage) {
        if (passage.hierarchyPath() != null && !passage.hierarchyPath().isBlank()) {
            return "[" + passage.hierarchyPath() + "]\n" + passage.content();
        }
        return passage.content();
    }
}
