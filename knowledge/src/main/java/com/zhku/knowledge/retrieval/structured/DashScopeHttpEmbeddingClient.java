package com.zhku.knowledge.retrieval.structured;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhku.knowledge.retrieval.EmbeddingClient;
import com.zhku.knowledge.retrieval.RetrieverUnavailableException;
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
import java.time.Duration;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 阿里云百炼 OpenAI 兼容向量客户端（默认 {@code qwen3.7-text-embedding-flash}，可切换 {@code text-embedding-v4}）。
 *
 * <p>工程约束：
 * <ul>
 *   <li>外调模型前强制校验当前线程无活跃数据库事务，防止长耗时 HTTP 阻塞连接池；</li>
 *   <li>支持分批 {@link #embedAll(List)} 与 429/5xx 有界退避重试；</li>
 *   <li>异常信息与描述字符串绝不包含密钥或敏感请求内容。</li>
 * </ul>
 */
public final class DashScopeHttpEmbeddingClient implements EmbeddingClient {

    public record EmbeddingUsage(int promptTokens, int totalTokens, long latencyMs) {
    }

    public record EmbeddingVectorResult(float[] vector, EmbeddingUsage usage) {
    }

    private static final Logger LOG = LoggerFactory.getLogger(DashScopeHttpEmbeddingClient.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final DashScopeEmbeddingConfig config;
    private final Function<String, String> envReader;
    private final HttpClient httpClient;
    private final RuleAgentProviderCallBudget callBudget;
    private final AtomicInteger cumulativePromptTokens = new AtomicInteger();
    private final AtomicInteger cumulativeTotalTokens = new AtomicInteger();
    private final AtomicLong totalRequests = new AtomicLong();

    public DashScopeHttpEmbeddingClient(DashScopeEmbeddingConfig config) {
        this(config, System::getenv);
    }

    public DashScopeHttpEmbeddingClient(DashScopeEmbeddingConfig config, RuleAgentProviderCallBudget callBudget) {
        this(config, System::getenv, callBudget);
    }

    public DashScopeHttpEmbeddingClient(DashScopeEmbeddingConfig config, Function<String, String> envReader) {
        this(config, envReader, RuleAgentProviderCallBudget.unlimited());
    }

    public DashScopeHttpEmbeddingClient(
            DashScopeEmbeddingConfig config, Function<String, String> envReader, RuleAgentProviderCallBudget callBudget
    ) {
        this.callBudget = Objects.requireNonNull(callBudget, "callBudget 不能为空");
        this.config = Objects.requireNonNull(config, "config 不能为空");
        this.envReader = Objects.requireNonNull(envReader, "envReader 不能为空");
        this.httpClient = DashScopeHttpTransport.newHardenedHttpClient(config.connectTimeout());
    }

    @Override
    public int dimensions() {
        return config.dimensions();
    }

    public String model() {
        return config.model();
    }

    public int cumulativePromptTokens() {
        return cumulativePromptTokens.get();
    }

    public int cumulativeTotalTokens() {
        return cumulativeTotalTokens.get();
    }

    public long totalRequests() {
        return totalRequests.get();
    }

    @Override
    public float[] embed(String text) {
        return embedWithUsage(text).vector();
    }

    public EmbeddingVectorResult embedWithUsage(String text) {
        Objects.requireNonNull(text, "text 不能为空");
        String trimmed = text.strip();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException("待向量化文本不能为空");
        }
        BatchResult batch = requestBatch(List.of(trimmed));
        return new EmbeddingVectorResult(batch.vectors().getFirst(), batch.usage());
    }

    @Override
    public List<float[]> embedAll(List<String> texts) {
        Objects.requireNonNull(texts, "texts 不能为空");
        if (texts.isEmpty()) {
            return List.of();
        }
        List<String> sanitized = new ArrayList<>(texts.size());
        for (String t : texts) {
            if (t == null || t.isBlank()) {
                throw new IllegalArgumentException("批量向量化输入包含空文本");
            }
            sanitized.add(t.strip());
        }

        List<float[]> allVectors = new ArrayList<>(sanitized.size());
        int step = config.batchSize();
        for (int from = 0; from < sanitized.size(); from += step) {
            int to = Math.min(sanitized.size(), from + step);
            BatchResult batch = requestBatch(sanitized.subList(from, to));
            allVectors.addAll(batch.vectors());
        }
        return allVectors;
    }

    private BatchResult requestBatch(List<String> inputs) {
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("严禁在数据库事务内调用 Embedding HTTP 接口");
        }
        String apiKey = envReader.apply(config.apiKeyEnvVar());
        if (apiKey == null || apiKey.isBlank()) {
            throw new RetrieverUnavailableException("缺少环境变量 " + config.apiKeyEnvVar() + "，无法调用在线向量模型");
        }
        String traceId = RuleAgentTraceContext.currentOrGenerate();
        String payload = buildPayloadJson(inputs);

        int maxAttempts = 1 + config.maxRetries();
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            long startedNs = System.nanoTime();
            try {
                HttpRequest.Builder request = HttpRequest.newBuilder()
                        .uri(URI.create(config.endpoint()))
                        .header("Authorization", "Bearer " + apiKey.strip())
                        .header("Content-Type", "application/json")
                        .header("Accept", "application/json")
                        .header(RuleAgentTraceContext.TRACE_HEADER, traceId)
                        .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8));

                HttpResponse<String> response = DashScopeHttpTransport.send(
                        httpClient, request, config.readTimeout(), callBudget, "embedding");
                long latencyMs = Math.max(0L, (System.nanoTime() - startedNs) / 1_000_000L);
                int status = response.statusCode();

                if (status == 200) {
                    BatchResult parsed = parseResponse(response.body(), inputs.size(), latencyMs);
                    cumulativePromptTokens.addAndGet(parsed.usage().promptTokens());
                    cumulativeTotalTokens.addAndGet(parsed.usage().totalTokens());
                    totalRequests.incrementAndGet();
                    return parsed;
                }

                boolean retryable = status == 429 || (status >= 500 && status <= 599);
                if (retryable && attempt < maxAttempts) {
                    LOG.warn("百炼向量请求遇到可重试状态 {}，准备重试 ({}/{}): trace_id={}, model={}",
                            status, attempt, config.maxRetries(), traceId, config.model());
                    sleepBackoff(attempt);
                    continue;
                }
                throw new RetrieverUnavailableException(
                        "百炼向量请求失败: status=" + status + ", model=" + config.model()
                                + ", body=" + summarizeSafeErrorBody(response.body()));
            } catch (RuleAgentProviderCallBudget.ExhaustedException exhausted) {
                throw new RetrieverUnavailableException("CALL_BUDGET_EXHAUSTED:" + exhausted.getMessage(), exhausted);
            } catch (HttpTimeoutException timeout) {
                RuleAgentRunDeadline.checkActive();
                if (attempt < maxAttempts) {
                    LOG.warn("百炼向量请求超时，准备重试 ({}/{}): trace_id={}, model={}",
                            attempt, config.maxRetries(), traceId, config.model());
                    sleepBackoff(attempt);
                    continue;
                }
                throw new RetrieverUnavailableException(
                        "百炼向量请求超时: timeoutMs=" + config.readTimeout().toMillis(), timeout);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new RetrieverUnavailableException("百炼向量请求被中断", interrupted);
            } catch (DashScopeHttpTransport.ResponseTooLargeException oversized) {
                throw new RetrieverUnavailableException("百炼向量响应体超出安全上限: " + oversized.getMessage(), oversized);
            } catch (IOException ex) {
                if (attempt < maxAttempts) {
                    sleepBackoff(attempt);
                    continue;
                }
                throw new RetrieverUnavailableException("百炼向量网络异常: " + ex.getClass().getSimpleName(), ex);
            }
        }
        throw new RetrieverUnavailableException("百炼向量请求超出最大重试次数");
    }

    private String buildPayloadJson(List<String> inputs) {
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", config.model());
            body.put("input", inputs.size() == 1 ? inputs.getFirst() : inputs);
            body.put("dimensions", config.dimensions());
            body.put("encoding_format", "float");
            return JSON.writeValueAsString(body);
        } catch (IOException ex) {
            throw new IllegalStateException("向量请求体序列化失败", ex);
        }
    }

    private BatchResult parseResponse(String body, int expectedCount, long latencyMs) throws IOException {
        JsonNode root = JSON.readTree(body);
        JsonNode dataNode = root.path("data");
        if (!dataNode.isArray() || dataNode.size() != expectedCount) {
            throw new RetrieverUnavailableException(
                    "百炼向量响应数量不匹配: expected=" + expectedCount + ", actual=" + dataNode.size());
        }
        record IndexedVector(int index, float[] vector) {
        }
        List<IndexedVector> parsed = new ArrayList<>(expectedCount);
        for (int i = 0; i < dataNode.size(); i++) {
            JsonNode item = dataNode.get(i);
            int idx = item.has("index") && item.get("index").canConvertToInt() ? item.get("index").asInt() : i;
            JsonNode embNode = item.path("embedding");
            if (!embNode.isArray() || embNode.size() != config.dimensions()) {
                throw new RetrieverUnavailableException(
                        "百炼向量维度不匹配: expected=" + config.dimensions() + ", actual=" + embNode.size());
            }
            float[] vector = new float[config.dimensions()];
            for (int d = 0; d < config.dimensions(); d++) {
                vector[d] = (float) embNode.get(d).asDouble();
            }
            parsed.add(new IndexedVector(idx, vector));
        }
        parsed.sort(Comparator.comparingInt(IndexedVector::index));
        List<float[]> vectors = parsed.stream().map(IndexedVector::vector).toList();

        JsonNode usageNode = root.path("usage");
        int promptTokens = Math.max(0, usageNode.path("prompt_tokens").asInt(0));
        int totalTokens = Math.max(promptTokens, usageNode.path("total_tokens").asInt(promptTokens));
        return new BatchResult(vectors, new EmbeddingUsage(promptTokens, totalTokens, latencyMs));
    }

    private static String summarizeSafeErrorBody(String body) {
        if (body == null || body.isBlank()) {
            return "<empty>";
        }
        try {
            JsonNode root = JSON.readTree(body);
            JsonNode err = root.path("error");
            String code = err.path("code").asText(root.path("code").asText(""));
            String msg = err.path("message").asText(root.path("message").asText(""));
            String combined = (code + " " + msg).strip();
            if (!combined.isEmpty()) {
                return combined.length() > 160 ? combined.substring(0, 160) : combined;
            }
        } catch (Exception ignored) {
            // 非 JSON 错误体直接截断返回安全摘要
        }
        String clean = body.replaceAll("[\\r\\n]+", " ").strip();
        return clean.length() > 160 ? clean.substring(0, 160) : clean;
    }

    private static void sleepBackoff(int attempt) {
        try {
            DashScopeHttpTransport.backoff(Duration.ofMillis(250L * attempt));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new RetrieverUnavailableException("百炼向量退避等待被中断", interrupted);
        }
    }

    private record BatchResult(List<float[]> vectors, EmbeddingUsage usage) {
    }
}
