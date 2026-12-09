package com.zhku.knowledge.ruleagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import java.io.IOException;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 阿里云百炼 OpenAI 兼容对话模型客户端（默认 {@code qwen-plus}，{@code temperature=0}，强制 JSON 输出）。
 *
 * <p>严格遵循短事务边界与安全凭据约束：外调前断言不在 DB 事务中；
 * 429/5xx 进行有界退避重试；401/403/429/超时映射为结构化 {@link ErrorKind} 供 Fail-Safe 精准审计。</p>
 */
public final class DashScopeHttpRuleChatClient implements RuleChatClient {

    private static final Logger LOG = LoggerFactory.getLogger(DashScopeHttpRuleChatClient.class);
    private static final ObjectMapper JSON = new ObjectMapper();

    private final DashScopeChatConfig config;
    private final Function<String, String> envReader;
    private final HttpClient httpClient;
    private final RuleAgentProviderCallBudget callBudget;

    public DashScopeHttpRuleChatClient(DashScopeChatConfig config) {
        this(config, System::getenv);
    }

    public DashScopeHttpRuleChatClient(DashScopeChatConfig config, RuleAgentProviderCallBudget callBudget) {
        this(config, System::getenv, callBudget);
    }

    public DashScopeHttpRuleChatClient(DashScopeChatConfig config, Function<String, String> envReader) {
        this(config, envReader, RuleAgentProviderCallBudget.unlimited());
    }

    public DashScopeHttpRuleChatClient(
            DashScopeChatConfig config, Function<String, String> envReader, RuleAgentProviderCallBudget callBudget
    ) {
        this.callBudget = Objects.requireNonNull(callBudget, "callBudget 不能为空");
        this.config = Objects.requireNonNull(config, "config 不能为空");
        this.envReader = Objects.requireNonNull(envReader, "envReader 不能为空");
        this.httpClient = HttpClient.newBuilder()
                .connectTimeout(config.connectTimeout())
                .build();
    }

    @Override
    public String model() {
        return config.model();
    }

    @Override
    public int maxOutputTokens() {
        return config.maxTokens();
    }

    @Override
    public ChatResponse complete(ChatRequest request) {
        Objects.requireNonNull(request, "request 不能为空");
        if (TransactionSynchronizationManager.isActualTransactionActive()) {
            throw new IllegalStateException("严禁在数据库事务内调用对话模型 HTTP 接口");
        }
        String apiKey = envReader.apply(config.apiKeyEnvVar());
        if (apiKey == null || apiKey.isBlank()) {
            throw new ChatClientException(
                    ErrorKind.MISSING_API_KEY,
                    "缺少环境变量 " + config.apiKeyEnvVar() + "，无法调用在线对话模型");
        }

        String payload = buildPayloadJson(request);
        int maxAttempts = 1 + config.maxRetries();
        // 成功响应的时延覆盖前序尝试和退避，避免低估重试轮次的耗时。
        long totalStartedNs = System.nanoTime();
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            try {
                HttpRequest.Builder httpRequest = HttpRequest.newBuilder()
                        .uri(URI.create(config.endpoint()))
                        .header("Authorization", "Bearer " + apiKey.strip())
                        .header("Content-Type", "application/json")
                        .header("Accept", "application/json")
                        .header(RuleAgentTraceContext.TRACE_HEADER, request.traceId())
                        .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8));

                HttpResponse<String> response = DashScopeHttpTransport.send(
                        httpClient, httpRequest, config.readTimeout(), callBudget, "chat:" + config.model());
                long latencyMs = Math.max(0L, (System.nanoTime() - totalStartedNs) / 1_000_000L);
                int status = response.statusCode();

                if (status == 200) {
                    return parseSuccessResponse(response.body(), latencyMs);
                }
                if (status == 401 || status == 403) {
                    throw new ChatClientException(
                            ErrorKind.AUTH_FAILURE, status,
                            "百炼对话模型鉴权失败: status=" + status, null);
                }

                boolean retryable = status == 429 || status == 502 || status == 503 || status == 504;
                if (retryable && attempt < maxAttempts) {
                    LOG.warn("百炼对话模型遇可重试状态 {}，准备重试 ({}/{}): trace_id={}, model={}",
                            status, attempt, config.maxRetries(), request.traceId(), config.model());
                    sleepBackoff(attempt);
                    continue;
                }
                ErrorKind kind = status == 429 ? ErrorKind.RATE_LIMITED : ErrorKind.UPSTREAM_ERROR;
                throw new ChatClientException(
                        kind, status,
                        "百炼对话模型返回错误状态: status=" + status + ", model=" + config.model()
                                + ", summary=" + safeErrorSummary(response.body()),
                        null);
            } catch (RuleAgentProviderCallBudget.ExhaustedException exhausted) {
                throw new ChatClientException(ErrorKind.BUDGET_EXHAUSTED, null, exhausted.getMessage(), exhausted);
            } catch (HttpTimeoutException timeout) {
                RuleAgentRunDeadline.checkActive();
                if (attempt < maxAttempts) {
                    LOG.warn("百炼对话模型超时，准备重试 ({}/{}): trace_id={}, model={}",
                            attempt, config.maxRetries(), request.traceId(), config.model());
                    sleepBackoff(attempt);
                    continue;
                }
                throw new ChatClientException(
                        ErrorKind.TIMEOUT, null,
                        "百炼对话模型请求超时: timeoutMs=" + config.readTimeout().toMillis(),
                        timeout);
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                throw new ChatClientException(
                        ErrorKind.INTERRUPTED, null, "百炼对话模型请求被中断", interrupted);
            } catch (IOException ex) {
                if (attempt < maxAttempts) {
                    sleepBackoff(attempt);
                    continue;
                }
                throw new ChatClientException(
                        ErrorKind.CONNECTION_FAILURE, null,
                        "百炼对话模型连接异常: " + ex.getClass().getSimpleName(),
                        ex);
            }
        }
        throw new ChatClientException(ErrorKind.UPSTREAM_ERROR, "百炼对话模型超出最大重试次数");
    }

    private String buildPayloadJson(ChatRequest request) {
        try {
            Map<String, Object> body = new LinkedHashMap<>();
            body.put("model", config.model());
            body.put("temperature", config.temperature());
            body.put("max_tokens", config.maxTokens());
            body.put("response_format", Map.of("type", "json_object"));
            body.put("messages", List.of(
                    Map.of("role", "system", "content", request.systemPrompt()),
                    Map.of("role", "user", "content", request.userPrompt())
            ));
            return JSON.writeValueAsString(body);
        } catch (IOException ex) {
            throw new IllegalStateException("对话请求体序列化失败", ex);
        }
    }

    private ChatResponse parseSuccessResponse(String body, long latencyMs) {
        try {
            JsonNode root = JSON.readTree(body);
            JsonNode choices = root.path("choices");
            if (!choices.isArray() || choices.isEmpty()) {
                throw new ChatClientException(ErrorKind.INVALID_RESPONSE, "对话响应缺少 choices");
            }
            JsonNode first = choices.get(0);
            String content = first.path("message").path("content").asText("");
            if (content.isBlank()) {
                throw new ChatClientException(ErrorKind.INVALID_RESPONSE, "对话响应 message.content 为空");
            }
            String finishReason = first.path("finish_reason").asText("");
            String modelName = root.path("model").asText("").strip();
            if (modelName.isEmpty()) {
                modelName = config.model();
            }
            JsonNode usageNode = root.path("usage");
            int promptTokens = usageNode.has("prompt_tokens")
                    ? Math.max(0, usageNode.path("prompt_tokens").asInt(0))
                    : Math.max(0, usageNode.path("input_tokens").asInt(0));
            int completionTokens = usageNode.has("completion_tokens")
                    ? Math.max(0, usageNode.path("completion_tokens").asInt(0))
                    : Math.max(0, usageNode.path("output_tokens").asInt(0));
            int totalTokens = Math.max(promptTokens + completionTokens, usageNode.path("total_tokens").asInt(0));
            return new ChatResponse(
                    content,
                    modelName,
                    new TokenUsage(promptTokens, completionTokens, totalTokens),
                    latencyMs,
                    finishReason);
        } catch (ChatClientException ex) {
            throw ex;
        } catch (IOException | RuntimeException ex) {
            throw new ChatClientException(
                    ErrorKind.INVALID_RESPONSE, null,
                    "对话响应 JSON 解析失败: " + ex.getClass().getSimpleName(), ex);
        }
    }

    private static String safeErrorSummary(String body) {
        if (body == null || body.isBlank()) {
            return "<empty>";
        }
        try {
            JsonNode root = JSON.readTree(body);
            JsonNode err = root.path("error");
            String msg = err.path("message").asText(root.path("message").asText(""));
            if (!msg.isBlank()) {
                return msg.length() > 160 ? msg.substring(0, 160) : msg;
            }
        } catch (Exception ignored) {
            // 非 JSON 直接截断返回
        }
        String singleLine = body.replaceAll("[\\r\\n]+", " ").strip();
        return singleLine.length() > 160 ? singleLine.substring(0, 160) : singleLine;
    }

    private static void sleepBackoff(int attempt) {
        try {
            DashScopeHttpTransport.backoff(Duration.ofMillis(300L * attempt));
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new ChatClientException(
                    ErrorKind.INTERRUPTED, null, "百炼对话模型退避等待被中断", interrupted);
        }
    }
}
