package com.zhku.knowledge.retrieval.structured;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.zhku.knowledge.retrieval.RetrieverUnavailableException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import static org.assertj.core.api.Assertions.*;

/**
 * 百炼 OpenAI 兼容文本向量客户端回环合同测试：批量切片顺序、1024 维校验、429 重试、token 统计与非事务防线。
 */
class DashScopeHttpEmbeddingClientTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String DUMMY_KEY = "sk-test-embed-secret-do-not-print";

    private HttpServer server;
    private int port;
    private final AtomicReference<String> lastPath = new AtomicReference<>();
    private final AtomicReference<String> lastAuth = new AtomicReference<>();
    private final AtomicReference<String> lastBody = new AtomicReference<>();
    private final AtomicInteger calls = new AtomicInteger();
    private final AtomicInteger failFirstCalls = new AtomicInteger(0);
    private final AtomicInteger errorStatus = new AtomicInteger(429);

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            int attempt = calls.incrementAndGet();
            lastPath.set(exchange.getRequestURI().getPath());
            lastAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            String reqBody = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            lastBody.set(reqBody);

            if (attempt <= failFirstCalls.get()) {
                byte[] err = "{\"error\":{\"code\":\"RateLimit\",\"message\":\"slow down\"}}"
                        .getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(errorStatus.get(), err.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(err);
                }
                return;
            }

            JsonNode reqJson = JSON.readTree(reqBody);
            int dims = reqJson.path("dimensions").asInt(1024);
            JsonNode inputNode = reqJson.path("input");
            int count = inputNode.isArray() ? inputNode.size() : 1;

            StringBuilder data = new StringBuilder("[");
            // 倒序返回 data 数组以验证客户端按 index 正确对齐原顺序。
            for (int i = count - 1; i >= 0; i--) {
                if (data.length() > 1) {
                    data.append(',');
                }
                data.append("{\"object\":\"embedding\",\"index\":").append(i).append(",\"embedding\":[");
                for (int d = 0; d < dims; d++) {
                    if (d > 0) {
                        data.append(',');
                    }
                    data.append(d == i ? "0.8" : "0.01");
                }
                data.append("]}");
            }
            data.append(']');

            String resp = """
                    {"object":"list","data":%s,"model":"%s","usage":{"prompt_tokens":42,"total_tokens":42}}
                    """.formatted(data, reqJson.path("model").asText());
            byte[] bytes = resp.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        port = server.getAddress().getPort();
    }

    @AfterEach
    void tearDown() {
        TransactionSynchronizationManager.setActualTransactionActive(false);
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void embedsBatchedTextsInOriginalOrderTracksUsageAndSupportsModelOverride() throws Exception {
        var config = new DashScopeEmbeddingConfig(
                "http://127.0.0.1:" + port + "/compatible-mode/v1/embeddings",
                DashScopeEmbeddingConfig.DEFAULT_MODEL,
                1024,
                "DASHSCOPE_API_KEY",
                2,
                Duration.ofSeconds(2),
                Duration.ofSeconds(3),
                2);
        var client = new DashScopeHttpEmbeddingClient(config, Map.of("DASHSCOPE_API_KEY", DUMMY_KEY)::get);

        List<float[]> vectors = client.embedAll(List.of("第一句选修课", "第二句必修课", "第三句缓考"));

        assertThat(vectors).hasSize(3);
        assertThat(vectors.get(0)).hasSize(1024);
        assertThat(vectors.get(0)[0]).isCloseTo(0.8f, within(1e-5f));
        assertThat(vectors.get(1)[1]).isCloseTo(0.8f, within(1e-5f));
        assertThat(vectors.get(2)[0]).isCloseTo(0.8f, within(1e-5f));
        assertThat(calls.get()).isEqualTo(2);
        assertThat(client.cumulativePromptTokens()).isEqualTo(84);
        assertThat(client.cumulativeTotalTokens()).isEqualTo(84);
        assertThat(lastPath.get()).isEqualTo("/compatible-mode/v1/embeddings");
        assertThat(lastAuth.get()).isEqualTo("Bearer " + DUMMY_KEY);
        assertThat(config.describe()).doesNotContain(DUMMY_KEY);

        JsonNode sent = JSON.readTree(lastBody.get());
        assertThat(sent.path("model").asText()).isEqualTo("qwen3.7-text-embedding-flash");
        assertThat(sent.path("dimensions").asInt()).isEqualTo(1024);

        DashScopeEmbeddingConfig v4 = config.withModel(DashScopeEmbeddingConfig.FALLBACK_MODEL);
        var v4Client = new DashScopeHttpEmbeddingClient(v4, Map.of("DASHSCOPE_API_KEY", DUMMY_KEY)::get);
        float[] v4Vec = v4Client.embed("切回 v4 测试");
        assertThat(v4Vec).hasSize(1024);
        assertThat(JSON.readTree(lastBody.get()).path("model").asText()).isEqualTo("text-embedding-v4");
    }

    @Test
    void retries429RejectsActiveTransactionAndEnforcesHttps() {
        failFirstCalls.set(1);
        var config = new DashScopeEmbeddingConfig(
                "http://127.0.0.1:" + port + "/compatible-mode/v1/embeddings",
                DashScopeEmbeddingConfig.DEFAULT_MODEL,
                16,
                "DASHSCOPE_API_KEY",
                4,
                Duration.ofSeconds(1),
                Duration.ofSeconds(2),
                1);
        var client = new DashScopeHttpEmbeddingClient(config, Map.of("DASHSCOPE_API_KEY", DUMMY_KEY)::get);

        float[] recovered = client.embed("429 重试恢复");
        assertThat(recovered).hasSize(16);
        assertThat(calls.get()).isEqualTo(2);

        // 缺少密钥拒绝调用且不泄漏密钥
        var noKey = new DashScopeHttpEmbeddingClient(config, k -> null);
        assertThatThrownBy(() -> noKey.embed("缺失密钥"))
                .isInstanceOf(RetrieverUnavailableException.class)
                .hasMessageContaining("DASHSCOPE_API_KEY");

        // 数据库事务内严禁外调
        TransactionSynchronizationManager.setActualTransactionActive(true);
        assertThatIllegalStateException().isThrownBy(() -> client.embed("禁止事务内调用"));
        TransactionSynchronizationManager.setActualTransactionActive(false);

        // 非回环明文 HTTP 构造期拒绝
        assertThatIllegalArgumentException().isThrownBy(() -> new DashScopeEmbeddingConfig(
                "http://dashscope.aliyuncs.com/compatible-mode/v1/embeddings",
                "qwen3.7-text-embedding-flash",
                1024,
                "DASHSCOPE_API_KEY",
                10,
                Duration.ofSeconds(1),
                Duration.ofSeconds(1),
                1));
    }
}
