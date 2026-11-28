package com.zhku.knowledge.ruleagent;

import java.time.Duration;
import java.util.Objects;

/**
 * 阿里云百炼 OpenAI 兼容对话模型配置（默认 {@code qwen-plus}，{@code temperature=0} 锁定确定性评测与控幻觉输出）。
 */
public record DashScopeChatConfig(
        String endpoint,
        String model,
        String apiKeyEnvVar,
        double temperature,
        int maxTokens,
        Duration connectTimeout,
        Duration readTimeout,
        int maxRetries
) {

    public static final String DEFAULT_ENDPOINT =
            "https://dashscope.aliyuncs.com/compatible-mode/v1/chat/completions";
    public static final String DEFAULT_MODEL = "qwen-plus";
    public static final String DEFAULT_API_KEY_ENV_VAR = "DASHSCOPE_API_KEY";
    public static final double DEFAULT_TEMPERATURE = 0.0;
    public static final int DEFAULT_MAX_TOKENS = 1200;
    public static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(5);
    public static final Duration DEFAULT_READ_TIMEOUT = Duration.ofSeconds(30);
    public static final int DEFAULT_MAX_RETRIES = 2;

    public DashScopeChatConfig {
        endpoint = requireText(endpoint, "endpoint 不能为空");
        if (!endpoint.startsWith("https://") && !isLoopback(endpoint)) {
            throw new IllegalArgumentException("非回环对话端点必须使用 HTTPS: " + endpoint);
        }
        model = requireText(model, "model 不能为空");
        apiKeyEnvVar = requireText(apiKeyEnvVar, "apiKeyEnvVar 不能为空");
        if (Double.isNaN(temperature) || temperature < 0.0 || temperature > 2.0) {
            throw new IllegalArgumentException("temperature 必须位于 [0, 2]: " + temperature);
        }
        if (maxTokens < 128 || maxTokens > 8192) {
            throw new IllegalArgumentException("maxTokens 必须位于 128..8192: " + maxTokens);
        }
        Objects.requireNonNull(connectTimeout, "connectTimeout 不能为空");
        Objects.requireNonNull(readTimeout, "readTimeout 不能为空");
        if (connectTimeout.isZero() || connectTimeout.isNegative()
                || readTimeout.isZero() || readTimeout.isNegative()) {
            throw new IllegalArgumentException("连接和读取超时必须为正数");
        }
        if (maxRetries < 0 || maxRetries > 5) {
            throw new IllegalArgumentException("maxRetries 必须位于 0..5: " + maxRetries);
        }
    }

    public static DashScopeChatConfig defaults() {
        return new DashScopeChatConfig(
                DEFAULT_ENDPOINT,
                DEFAULT_MODEL,
                DEFAULT_API_KEY_ENV_VAR,
                DEFAULT_TEMPERATURE,
                DEFAULT_MAX_TOKENS,
                DEFAULT_CONNECT_TIMEOUT,
                DEFAULT_READ_TIMEOUT,
                DEFAULT_MAX_RETRIES
        );
    }

    public DashScopeChatConfig withModel(String overrideModel) {
        return new DashScopeChatConfig(
                endpoint, overrideModel, apiKeyEnvVar, temperature,
                maxTokens, connectTimeout, readTimeout, maxRetries);
    }

    public String describe() {
        return "endpoint=" + endpoint + ", model=" + model + ", temperature=" + temperature
                + ", maxTokens=" + maxTokens + ", apiKeyFrom=" + apiKeyEnvVar;
    }

    private static boolean isLoopback(String url) {
        return url.startsWith("http://127.0.0.1") || url.startsWith("http://localhost");
    }

    private static String requireText(String raw, String msg) {
        Objects.requireNonNull(raw, msg);
        String trimmed = raw.strip();
        if (trimmed.isEmpty()) {
            throw new IllegalArgumentException(msg);
        }
        return trimmed;
    }
}
