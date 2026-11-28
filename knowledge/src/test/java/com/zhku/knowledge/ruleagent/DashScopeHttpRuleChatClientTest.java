package com.zhku.knowledge.ruleagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.zhku.knowledge.ruleagent.RuleChatClient.ChatClientException;
import com.zhku.knowledge.ruleagent.RuleChatClient.ChatRequest;
import com.zhku.knowledge.ruleagent.RuleChatClient.ChatResponse;
import com.zhku.knowledge.ruleagent.RuleChatClient.ErrorKind;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.transaction.support.TransactionSynchronizationManager;
import static org.assertj.core.api.Assertions.*;

/**
 * 百炼对话模型 HTTP 适配器合同测试：请求体、token 统计、429 重试、超时/鉴权异常映射与非事务防线。
 */
class DashScopeHttpRuleChatClientTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String DUMMY_KEY = "sk-test-chat-secret-do-not-print";

    private HttpServer server;
    private int port;
    private final AtomicReference<String> lastPath = new AtomicReference<>();
    private final AtomicReference<String> lastAuth = new AtomicReference<>();
    private final AtomicReference<String> lastTrace = new AtomicReference<>();
    private final AtomicReference<String> lastBody = new AtomicReference<>();
    private final AtomicInteger statusCode = new AtomicInteger(200);
    private final AtomicReference<String> responseBody = new AtomicReference<>("{}");
    private final AtomicInteger delayMillis = new AtomicInteger(0);
    private final AtomicInteger failFirstCalls = new AtomicInteger(0);
    private final AtomicInteger calls = new AtomicInteger(0);

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            int attempt = calls.incrementAndGet();
            lastPath.set(exchange.getRequestURI().getPath());
            lastAuth.set(exchange.getRequestHeaders().getFirst("Authorization"));
            lastTrace.set(exchange.getRequestHeaders().getFirst("X-Trace-Id"));
            lastBody.set(new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8));
            int delay = delayMillis.get();
            if (delay > 0) {
                try {
                    Thread.sleep(delay);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
            if (attempt <= failFirstCalls.get()) {
                byte[] bytes = "{\"error\":{\"message\":\"rate limit\"}}".getBytes(StandardCharsets.UTF_8);
                exchange.sendResponseHeaders(429, bytes.length);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(bytes);
                }
                return;
            }
            byte[] bytes = responseBody.get().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(statusCode.get(), bytes.length);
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
    void sendsDeterministicJsonRequestAndParsesRealTokenUsage() throws Exception {
        responseBody.set("""
                {
                  "id":"chatcmpl-1",
                  "model":"qwen-plus",
                  "choices":[{"index":0,"message":{"role":"assistant","content":"{\\"decision\\":\\"ABSTAIN\\"}"},"finish_reason":"stop"}],
                  "usage":{"prompt_tokens":312,"completion_tokens":48,"total_tokens":360}
                }
                """);
        var config = new DashScopeChatConfig(
                "http://127.0.0.1:" + port + "/compatible-mode/v1/chat/completions",
                "qwen-plus",
                "DASHSCOPE_API_KEY",
                0.0,
                1200,
                Duration.ofSeconds(1),
                Duration.ofSeconds(3),
                1);
        var client = new DashScopeHttpRuleChatClient(config, Map.of("DASHSCOPE_API_KEY", DUMMY_KEY)::get);

        ChatResponse resp = client.complete(new ChatRequest("SYS", "USR", "trace-chat-001"));

        assertThat(resp.content()).isEqualTo("{\"decision\":\"ABSTAIN\"}");
        assertThat(resp.model()).isEqualTo("qwen-plus");
        assertThat(resp.usage().promptTokens()).isEqualTo(312);
        assertThat(resp.usage().completionTokens()).isEqualTo(48);
        assertThat(resp.usage().totalTokens()).isEqualTo(360);
        assertThat(resp.finishReason()).isEqualTo("stop");

        assertThat(lastPath.get()).isEqualTo("/compatible-mode/v1/chat/completions");
        assertThat(lastAuth.get()).isEqualTo("Bearer " + DUMMY_KEY);
        assertThat(lastTrace.get()).isEqualTo("trace-chat-001");
        assertThat(config.describe()).doesNotContain(DUMMY_KEY);

        JsonNode sent = JSON.readTree(lastBody.get());
        assertThat(sent.path("model").asText()).isEqualTo("qwen-plus");
        assertThat(sent.path("temperature").asDouble()).isEqualTo(0.0);
        assertThat(sent.path("response_format").path("type").asText()).isEqualTo("json_object");
        assertThat(sent.path("messages")).hasSize(2);
    }

    @Test
    void retries429AndMapsAuthTimeoutInvalidResponseAndTxGuard() {
        var config = new DashScopeChatConfig(
                "http://127.0.0.1:" + port + "/compatible-mode/v1/chat/completions",
                "qwen-plus",
                "DASHSCOPE_API_KEY",
                0.0,
                1200,
                Duration.ofMillis(400),
                Duration.ofMillis(250),
                1);
        var client = new DashScopeHttpRuleChatClient(config, Map.of("DASHSCOPE_API_KEY", DUMMY_KEY)::get);

        // 1. 429 重试成功
        failFirstCalls.set(1);
        responseBody.set("""
                {"choices":[{"message":{"content":"{\\"decision\\":\\"ANSWER\\"}"}}],"usage":{"prompt_tokens":10,"completion_tokens":5,"total_tokens":15}}
                """);
        ChatResponse recovered = client.complete(new ChatRequest("SYS", "USR", "trace-retry"));
        assertThat(recovered.usage().totalTokens()).isEqualTo(15);
        assertThat(calls.get()).isEqualTo(2);

        // 2. 401 鉴权失败不重试且透出 AUTH_FAILURE
        failFirstCalls.set(0);
        statusCode.set(401);
        responseBody.set("{\"error\":{\"message\":\"invalid key\"}}");
        assertThatThrownBy(() -> client.complete(new ChatRequest("SYS", "USR", "trace-401")))
                .isInstanceOfSatisfying(ChatClientException.class, e ->
                        assertThat(e.errorKind()).isEqualTo(ErrorKind.AUTH_FAILURE));

        // 3. 非法 JSON 响应体映射为 INVALID_RESPONSE
        statusCode.set(200);
        responseBody.set("not-json-at-all");
        assertThatThrownBy(() -> client.complete(new ChatRequest("SYS", "USR", "trace-badjson")))
                .isInstanceOfSatisfying(ChatClientException.class, e ->
                        assertThat(e.errorKind()).isEqualTo(ErrorKind.INVALID_RESPONSE));

        // 4. 超时映射为 TIMEOUT
        delayMillis.set(500);
        assertThatThrownBy(() -> client.complete(new ChatRequest("SYS", "USR", "trace-timeout")))
                .isInstanceOfSatisfying(ChatClientException.class, e ->
                        assertThat(e.errorKind()).isEqualTo(ErrorKind.TIMEOUT));
        delayMillis.set(0);

        // 5. 缺密钥映射为 MISSING_API_KEY
        var noKey = new DashScopeHttpRuleChatClient(config, k -> null);
        assertThatThrownBy(() -> noKey.complete(new ChatRequest("SYS", "USR", "trace-nokey")))
                .isInstanceOfSatisfying(ChatClientException.class, e ->
                        assertThat(e.errorKind()).isEqualTo(ErrorKind.MISSING_API_KEY));

        // 6. 事务内禁止调用
        TransactionSynchronizationManager.setActualTransactionActive(true);
        assertThatIllegalStateException().isThrownBy(() -> client.complete(new ChatRequest("SYS", "USR", "trace-tx")));
        TransactionSynchronizationManager.setActualTransactionActive(false);
    }
}
