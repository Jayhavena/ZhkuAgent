package com.zhku.knowledge.retrieval.structured;

import java.time.Duration;
import java.util.Objects;

/**
 * 阿里云百炼重排模型配置（仅保存环境变量名，绝不持有或输出明文 {@code DASHSCOPE_API_KEY}）。
 */
public record DashScopeRerankConfig(
        boolean enabled,
        String endpoint,
        String model,
        String apiKeyEnvVar,
        int topN,
        String instruct,
        Duration connectTimeout,
        Duration readTimeout,
        Protocol protocol
) {

    public enum Protocol {
        OPENAI_COMPATIBLE,
        DASHSCOPE_NATIVE
    }

    public static final String DEFAULT_ENDPOINT =
            "https://dashscope.aliyuncs.com/compatible-api/v1/reranks";
    public static final String DEFAULT_MODEL = "qwen3.7-text-rerank";
    public static final String DEFAULT_API_KEY_ENV_VAR = "DASHSCOPE_API_KEY";
    public static final int DEFAULT_TOP_N = 5;
    public static final Duration DEFAULT_CONNECT_TIMEOUT = Duration.ofSeconds(3);
    public static final Duration DEFAULT_READ_TIMEOUT = Duration.ofSeconds(5);
    public static final String DEFAULT_INSTRUCT =
            "Given a university academic regulation query, prioritize passages containing explicit "
                    + "eligibility conditions, credit or numerical thresholds, exact clause numbers, "
                    + "and exceptions or provisos ('但'/'除外'), while ranking down general introductory summaries.";

    public DashScopeRerankConfig {
        endpoint = requireText(endpoint, "endpoint 不能为空");
        if (!endpoint.startsWith("https://") && !isLoopback(endpoint)) {
            throw new IllegalArgumentException("非回环重排端点必须使用 HTTPS: " + endpoint);
        }
        model = requireText(model, "model 不能为空");
        apiKeyEnvVar = requireText(apiKeyEnvVar, "apiKeyEnvVar 不能为空");
        if (topN < 1) {
            throw new IllegalArgumentException("topN 必须大于 0: " + topN);
        }
        instruct = instruct == null || instruct.isBlank() ? DEFAULT_INSTRUCT : instruct.strip();
        Objects.requireNonNull(connectTimeout, "connectTimeout 不能为空");
        Objects.requireNonNull(readTimeout, "readTimeout 不能为空");
        if (connectTimeout.isZero() || connectTimeout.isNegative()
                || readTimeout.isZero() || readTimeout.isNegative()) {
            throw new IllegalArgumentException("连接和读取超时必须为正数");
        }
        Objects.requireNonNull(protocol, "protocol 不能为空");
    }

    public static DashScopeRerankConfig defaults(boolean enabled) {
        return new DashScopeRerankConfig(
                enabled,
                DEFAULT_ENDPOINT,
                DEFAULT_MODEL,
                DEFAULT_API_KEY_ENV_VAR,
                DEFAULT_TOP_N,
                DEFAULT_INSTRUCT,
                DEFAULT_CONNECT_TIMEOUT,
                DEFAULT_READ_TIMEOUT,
                Protocol.OPENAI_COMPATIBLE
        );
    }

    public String describe() {
        return "enabled=" + enabled + ", endpoint=" + endpoint + ", model=" + model
                + ", topN=" + topN + ", protocol=" + protocol + ", apiKeyFrom=" + apiKeyEnvVar;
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
