package com.zhku.knowledge.retrieval.structured;

import java.time.Duration;
import java.util.Objects;

/**
 * 阿里云百炼 OpenAI 兼容文本向量模型配置（仅保存环境变量名，绝不持有或输出明文 {@code DASHSCOPE_API_KEY}）。
 */
public record DashScopeEmbeddingConfig(
        String endpoint,
        String model,
        int dimensions,
        String apiKeyEnvVar,
        int batchSize,
        Duration connectTimeout,
        Duration readTimeout,
        int maxRetries
) {

    public static final String DEFAULT_ENDPOINT =
            "https://dashscope.aliyuncs.com/compatible-mode/v1/embeddings";
    public static final String DEFAULT_MODEL = "qwen3.7-text-embedding-flash";
    public static final String FALLBACK_MODEL = "text-embedding-v4";
    public static final int DEFAULT_DIMENSIONS = 1024;
    public static final String DEFAULT_API_KEY_ENV_VAR = "DASHSCOPE_API_KEY";
    public static final int DEFAULT_BATCH_SIZE = 10;
    public static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(5);
    public static final Duration DEFAULT_READ_TIMEOUT = Duration.ofSeconds(20);
    public static final int DEFAULT_MAX_RETRIES = 2;

    public DashScopeEmbeddingConfig {
        endpoint = requireText(endpoint, "endpoint 不能为空");
        if (!endpoint.startsWith("https://") && !isLoopback(endpoint)) {
            throw new IllegalArgumentException("非回环向量端点必须使用 HTTPS: " + endpoint);
        }
        model = requireText(model, "model 不能为空");
        if (dimensions < 1 || dimensions > 4096) {
            throw new IllegalArgumentException("dimensions 必须位于 1..4096: " + dimensions);
        }
        apiKeyEnvVar = requireText(apiKeyEnvVar, "apiKeyEnvVar 不能为空");
        if (batchSize < 1 || batchSize > 64) {
            throw new IllegalArgumentException("batchSize 必须位于 1..64: " + batchSize);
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

    public static DashScopeEmbeddingConfig defaults() {
        return new DashScopeEmbeddingConfig(
                DEFAULT_ENDPOINT,
                DEFAULT_MODEL,
                DEFAULT_DIMENSIONS,
                DEFAULT_API_KEY_ENV_VAR,
                DEFAULT_BATCH_SIZE,
                DEFAULT_CONNECT_TIMEOUT,
                DEFAULT_READ_TIMEOUT,
                DEFAULT_MAX_RETRIES
        );
    }

    public DashScopeEmbeddingConfig withModel(String overrideModel) {
        return new DashScopeEmbeddingConfig(
                endpoint, overrideModel, dimensions, apiKeyEnvVar,
                batchSize, connectTimeout, readTimeout, maxRetries);
    }

    public String describe() {
        return "endpoint=" + endpoint + ", model=" + model + ", dimensions=" + dimensions
                + ", batchSize=" + batchSize + ", apiKeyFrom=" + apiKeyEnvVar;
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
