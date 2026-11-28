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
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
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
 *   <li>缺密钥、超时或返回 429/5xx 时，仅记录带 {@code trace_id} 的告警并优雅降级回 RRF 排序，绝不阻断检索主链。</li>
 * </ul>
 */
public final class DashScopeHttpRulePassageReranker implements RulePassageReranker {

    private static final Logger LOG = LoggerFactory.getLogger(DashScopeHttpRulePassageReranker.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final DashScopeRerankConfig config;
    private final Function<String, String> envReader;
    private final HttpClient httpClient;

    public DashScopeHttpRulePassageReranker(DashScopeRerankConfig config) {
        this(config, System::getenv);
    }

    public DashScopeHttpRulePassageReranker(DashScopeRerankConfig config, Function<String, String> envReader) {
        this.config = Objects.requireNonNull(config, "config 不能为空");
        this.envReader = Objects.requireNonNull(envReader, "envReader 不能为空");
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

        try {
            String requestBody = buildRequestJson(query, candidates, effectiveTopN);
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
                LOG.warn("百炼重排请求非 200 状态已降级回 RRF: trace_id={}, status={}, model={}",
                        resolvedTrace, response.statusCode(), config.model());
                return new RerankOutcome(fallbackTopN, false, true, "HTTP_" + response.statusCode());
            }

            List<RulePassage> reranked = parseAndReorder(response.body(), candidates, effectiveTopN);
            if (reranked.isEmpty()) {
                LOG.warn("百炼重排响应未包含有效结果已降级回 RRF: trace_id={}, model={}",
                        resolvedTrace, config.model());
                return new RerankOutcome(fallbackTopN, false, true, "EMPTY_RESULTS");
            }
            return new RerankOutcome(reranked, true, false, null);
        } catch (HttpTimeoutException timeout) {
            LOG.warn("百炼重排请求超时已降级回 RRF: trace_id={}, timeoutMs={}, model={}",
                    resolvedTrace, config.readTimeout().toMillis(), config.model());
            return new RerankOutcome(fallbackTopN, false, true, "TIMEOUT");
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            LOG.warn("百炼重排请求被中断已降级回 RRF: trace_id={}, model={}", resolvedTrace, config.model());
            return new RerankOutcome(fallbackTopN, false, true, "INTERRUPTED");
        } catch (IOException | RuntimeException ex) {
            LOG.warn("百炼重排请求异常已降级回 RRF: trace_id={}, error={}, model={}",
                    resolvedTrace, ex.getClass().getSimpleName(), config.model());
            return new RerankOutcome(fallbackTopN, false, true, "IO_OR_PARSE_ERROR:" + ex.getClass().getSimpleName());
        }
    }

    private String buildRequestJson(String query, List<RulePassage> candidates, int topN) throws IOException {
        List<String> documents = candidates.stream()
                .map(DashScopeHttpRulePassageReranker::formatDocumentForRerank)
                .toList();

        Map<String, Object> payload = new LinkedHashMap<>();
        payload.put("model", config.model());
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
