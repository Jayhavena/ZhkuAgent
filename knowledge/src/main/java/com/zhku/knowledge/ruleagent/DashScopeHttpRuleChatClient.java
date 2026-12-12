package com.zhku.knowledge.ruleagent;

import com.fasterxml.jackson.core.JsonParser;
import com.fasterxml.jackson.databind.DeserializationFeature;
import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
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
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.transaction.support.TransactionSynchronizationManager;

/**
 * 阿里云百炼 OpenAI 兼容对话模型客户端（默认 {@code qwen-plus}，{@code temperature=0}，强制 JSON 输出）。
 *
 * <p>严格遵循短事务边界与安全凭据约束：外调前断言不在 DB 事务中；
 * 禁止 HTTP 自动重定向与超大响应体（512 KiB 上限）；对 402 或显式欠费/配额耗尽触发短暂冷却熔断
 * （不误伤瞬时 429 限流重试）；每次外调前执行 token 预扣并在收到响应后按实结算。</p>
 */
public final class DashScopeHttpRuleChatClient implements RuleChatClient {

    public static final int MAX_RESPONSE_BYTES = 512 * 1024;
    public static final Duration DEFAULT_QUOTA_COOLDOWN = Duration.ofMinutes(5);
    static final long MAX_RETRY_AFTER_SECONDS = 60L;

    private static final Logger LOG = LoggerFactory.getLogger(DashScopeHttpRuleChatClient.class);
    private static final ObjectMapper JSON = new ObjectMapper()
            .enable(JsonParser.Feature.STRICT_DUPLICATE_DETECTION)
            .enable(DeserializationFeature.FAIL_ON_TRAILING_TOKENS);
    private static final List<String> BILLING_QUOTA_MARKERS = List.of(
            "arrearage",
            "allocationquota",
            "insufficientbalance",
            "insufficient_balance",
            "insufficient_quota",
            "freetieronly",
            "quotaexhausted",
            "quota_exhausted"
    );

    private final DashScopeChatConfig config;
    private final Function<String, String> envReader;
    private final HttpClient httpClient;
    private final RuleAgentProviderCallBudget callBudget;
    private final RuleAgentTokenBudget tokenBudget;
    private final Clock clock;
    private final Duration quotaCooldown;
    private final AtomicReference<Instant> quotaCooldownUntil = new AtomicReference<>();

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
        this(config, envReader, callBudget, RuleAgentTokenBudget.unlimited(), Clock.systemUTC(), DEFAULT_QUOTA_COOLDOWN);
    }

    public DashScopeHttpRuleChatClient(
            DashScopeChatConfig config,
            RuleAgentProviderCallBudget callBudget,
            RuleAgentTokenBudget tokenBudget
    ) {
        this(config, System::getenv, callBudget, tokenBudget, Clock.systemUTC(), DEFAULT_QUOTA_COOLDOWN);
    }

    public DashScopeHttpRuleChatClient(
            DashScopeChatConfig config,
            Function<String, String> envReader,
            RuleAgentProviderCallBudget callBudget,
            RuleAgentTokenBudget tokenBudget,
            Clock clock,
            Duration quotaCooldown
    ) {
        this.callBudget = Objects.requireNonNull(callBudget, "callBudget 不能为空");
        this.tokenBudget = Objects.requireNonNull(tokenBudget, "tokenBudget 不能为空");
        this.config = Objects.requireNonNull(config, "config 不能为空");
        this.envReader = Objects.requireNonNull(envReader, "envReader 不能为空");
        this.clock = Objects.requireNonNull(clock, "clock 不能为空");
        this.quotaCooldown = Objects.requireNonNull(quotaCooldown, "quotaCooldown 不能为空");
        if (quotaCooldown.isNegative()) {
            throw new IllegalArgumentException("quotaCooldown 不能为负数");
        }
        this.httpClient = DashScopeHttpTransport.newHardenedHttpClient(config.connectTimeout());
    }

    @Override
    public String model() {
        return config.model();
    }

    @Override
    public int maxOutputTokens() {
        return config.maxTokens();
    }

    public Instant quotaCooldownUntil() {
        return activeCooldownUntil();
    }

    public RuleAgentTokenBudget tokenBudget() {
        return tokenBudget;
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

        Instant blockedUntil = activeCooldownUntil();
        if (blockedUntil != null) {
            throw new ChatClientException(
                    ErrorKind.QUOTA_COOLDOWN,
                    null,
                    "百炼对话模型配额冷却中，暂停外发请求: until=" + blockedUntil + ", model=" + config.model(),
                    null);
        }

        String payload = buildPayloadJson(request);
        long estimatedTokens = estimateRequestTokens(request);
        int maxAttempts = 1 + config.maxRetries();
        // 成功响应的时延覆盖前序尝试和退避，避免低估重试轮次的耗时。
        long totalStartedNs = System.nanoTime();
        for (int attempt = 1; attempt <= maxAttempts; attempt++) {
            Instant midLoopBlockedUntil = activeCooldownUntil();
            if (midLoopBlockedUntil != null) {
                throw new ChatClientException(
                        ErrorKind.QUOTA_COOLDOWN,
                        null,
                        "百炼对话模型配额冷却中，终止后续重试: until=" + midLoopBlockedUntil + ", model=" + config.model(),
                        null);
            }

            RuleAgentTokenBudget.Reservation reservation;
            try {
                reservation = tokenBudget.reserve("chat:" + config.model(), estimatedTokens);
            } catch (RuleAgentTokenBudget.ExhaustedException exhausted) {
                throw new ChatClientException(ErrorKind.BUDGET_EXHAUSTED, null, exhausted.getMessage(), exhausted);
            }

            boolean settledOrRefunded = false;
            try {
                HttpRequest.Builder httpRequest = HttpRequest.newBuilder()
                        .uri(URI.create(config.endpoint()))
                        .header("Authorization", "Bearer " + apiKey.strip())
                        .header("Content-Type", "application/json")
                        .header("Accept", "application/json")
                        .header(RuleAgentTraceContext.TRACE_HEADER, request.traceId())
                        .POST(HttpRequest.BodyPublishers.ofString(payload, StandardCharsets.UTF_8));

                HttpResponse<String> response = DashScopeHttpTransport.send(
                        httpClient, httpRequest, config.readTimeout(), callBudget,
                        "chat:" + config.model(), MAX_RESPONSE_BYTES);
                long latencyMs = Math.max(0L, (System.nanoTime() - totalStartedNs) / 1_000_000L);
                int status = response.statusCode();

                if (status == 200) {
                    ChatResponse parsed = parseSuccessResponse(response.body(), latencyMs);
                    int actualTotal = parsed.usage().totalTokens();
                    // 仅当上游明确返回正数 total_tokens 时按实退差；缺失 usage 时保守保留整笔预扣。
                    tokenBudget.settle(reservation, actualTotal > 0 ? actualTotal : null);
                    settledOrRefunded = true;
                    return parsed;
                }
                if (isBillingOrQuotaExhausted(status, response.body())) {
                    Instant until = tripQuotaCooldown();
                    tokenBudget.settle(reservation, null);
                    settledOrRefunded = true;
                    throw new ChatClientException(
                            ErrorKind.QUOTA_COOLDOWN,
                            status,
                            "百炼账户欠费或额度耗尽触发配额冷却: status=" + status + ", model=" + config.model()
                                    + (until == null ? "" : ", blockedUntil=" + until)
                                    + ", summary=" + safeErrorSummary(response.body()),
                            null);
                }
                if (status == 401 || status == 403) {
                    tokenBudget.settle(reservation, null);
                    settledOrRefunded = true;
                    throw new ChatClientException(
                            ErrorKind.AUTH_FAILURE, status,
                            "百炼对话模型鉴权失败: status=" + status, null);
                }

                boolean retryable = status == 429 || status == 502 || status == 503 || status == 504;
                if (retryable && attempt < maxAttempts) {
                    Duration delay = resolveRetryDelay(response, attempt);
                    tokenBudget.settle(reservation, null);
                    settledOrRefunded = true;
                    LOG.warn("百炼对话模型遇可重试状态 {}，准备重试 ({}/{}): trace_id={}, model={}, delayMs={}",
                            status, attempt, config.maxRetries(), request.traceId(), config.model(), delay.toMillis());
                    sleepBackoff(delay);
                    continue;
                }
                tokenBudget.settle(reservation, null);
                settledOrRefunded = true;
                ErrorKind kind = status == 429 ? ErrorKind.RATE_LIMITED : ErrorKind.UPSTREAM_ERROR;
                String prefix = (status >= 300 && status < 400)
                        ? "百炼对话模型拒绝重定向状态: status="
                        : "百炼对话模型返回错误状态: status=";
                throw new ChatClientException(
                        kind, status,
                        prefix + status + ", model=" + config.model()
                                + ", summary=" + safeErrorSummary(response.body()),
                        null);
            } catch (RuleAgentProviderCallBudget.ExhaustedException exhausted) {
                // callBudget 在 sendAsync 之前即拒绝外发，未发生实际网络发送才可退还本轮 token 预扣。
                tokenBudget.refundBeforeDispatch(reservation);
                settledOrRefunded = true;
                throw new ChatClientException(ErrorKind.BUDGET_EXHAUSTED, null, exhausted.getMessage(), exhausted);
            } catch (DashScopeHttpTransport.ResponseTooLargeException oversized) {
                tokenBudget.settle(reservation, null);
                settledOrRefunded = true;
                throw new ChatClientException(
                        ErrorKind.INVALID_RESPONSE,
                        null,
                        "百炼对话模型响应体超出安全上限: " + oversized.getMessage(),
                        oversized);
            } catch (HttpTimeoutException timeout) {
                tokenBudget.settle(reservation, null);
                settledOrRefunded = true;
                RuleAgentRunDeadline.checkActive();
                if (attempt < maxAttempts) {
                    LOG.warn("百炼对话模型超时，准备重试 ({}/{}): trace_id={}, model={}",
                            attempt, config.maxRetries(), request.traceId(), config.model());
                    sleepBackoff(Duration.ofMillis(300L * attempt));
                    continue;
                }
                throw new ChatClientException(
                        ErrorKind.TIMEOUT, null,
                        "百炼对话模型请求超时: timeoutMs=" + config.readTimeout().toMillis(),
                        timeout);
            } catch (InterruptedException interrupted) {
                tokenBudget.settle(reservation, null);
                settledOrRefunded = true;
                Thread.currentThread().interrupt();
                throw new ChatClientException(
                        ErrorKind.INTERRUPTED, null, "百炼对话模型请求被中断", interrupted);
            } catch (IOException ex) {
                tokenBudget.settle(reservation, null);
                settledOrRefunded = true;
                if (attempt < maxAttempts) {
                    sleepBackoff(Duration.ofMillis(300L * attempt));
                    continue;
                }
                throw new ChatClientException(
                        ErrorKind.CONNECTION_FAILURE, null,
                        "百炼对话模型连接异常: " + ex.getClass().getSimpleName(),
                        ex);
            } finally {
                if (!settledOrRefunded) {
                    tokenBudget.settle(reservation, null);
                }
            }
        }
        throw new ChatClientException(ErrorKind.UPSTREAM_ERROR, "百炼对话模型超出最大重试次数");
    }

    private Instant activeCooldownUntil() {
        if (quotaCooldown.isZero()) {
            return null;
        }
        Instant until = quotaCooldownUntil.get();
        if (until == null) {
            return null;
        }
        if (!clock.instant().isBefore(until)) {
            quotaCooldownUntil.compareAndSet(until, null);
            return null;
        }
        return until;
    }

    private Instant tripQuotaCooldown() {
        if (quotaCooldown.isZero()) {
            return null;
        }
        Instant candidate = clock.instant().plus(quotaCooldown);
        quotaCooldownUntil.accumulateAndGet(candidate, (prev, next) ->
                prev != null && prev.isAfter(next) ? prev : next);
        return candidate;
    }

    static boolean isBillingOrQuotaExhausted(int status, String body) {
        if (status == 402) {
            return true;
        }
        if (status != 400 && status != 403 && status != 429) {
            return false;
        }
        if (body == null || body.isBlank()) {
            return false;
        }
        String normalized = body.toLowerCase(Locale.ROOT);
        for (String marker : BILLING_QUOTA_MARKERS) {
            if (normalized.contains(marker)) {
                return true;
            }
        }
        return false;
    }

    static Duration parseRetryAfterDelay(String rawHeader, Duration fallbackDelay) {
        if (rawHeader == null || rawHeader.isBlank()) {
            return fallbackDelay;
        }
        try {
            long seconds = Long.parseLong(rawHeader.strip());
            long clamped = Math.max(0L, Math.min(MAX_RETRY_AFTER_SECONDS, seconds));
            return Duration.ofSeconds(clamped);
        } catch (NumberFormatException ignored) {
            return fallbackDelay;
        }
    }

    private static Duration resolveRetryDelay(HttpResponse<?> response, int attempt) {
        Duration fallback = Duration.ofMillis(300L * attempt);
        if (response == null) {
            return fallback;
        }
        return response.headers().firstValue("Retry-After")
                .map(raw -> parseRetryAfterDelay(raw, fallback))
                .orElse(fallback);
    }

    private long estimateRequestTokens(ChatRequest request) {
        long promptEstimate = (long) PromptTokenBudget.estimateTokens(request.systemPrompt())
                + PromptTokenBudget.estimateTokens(request.userPrompt());
        return Math.max(1L, promptEstimate + Math.max(0, config.maxTokens()));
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
            int cachedPromptTokens = extractCachedPromptTokens(usageNode);
            return new ChatResponse(
                    content,
                    modelName,
                    new TokenUsage(promptTokens, completionTokens, totalTokens, cachedPromptTokens),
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

    private static int extractCachedPromptTokens(JsonNode usageNode) {
        if (usageNode == null || usageNode.isMissingNode()) {
            return 0;
        }
        JsonNode details = usageNode.path("prompt_tokens_details");
        if (details.has("cached_tokens")) {
            return Math.max(0, details.path("cached_tokens").asInt(0));
        }
        if (usageNode.has("prompt_cache_hit_tokens")) {
            return Math.max(0, usageNode.path("prompt_cache_hit_tokens").asInt(0));
        }
        if (usageNode.has("cached_tokens")) {
            return Math.max(0, usageNode.path("cached_tokens").asInt(0));
        }
        return 0;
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

    private static void sleepBackoff(Duration delay) {
        if (delay == null || delay.isZero() || delay.isNegative()) {
            return;
        }
        try {
            DashScopeHttpTransport.backoff(delay);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new ChatClientException(
                    ErrorKind.INTERRUPTED, null, "百炼对话模型退避等待被中断", interrupted);
        }
    }
}
