package com.zhku.knowledge.retrieval.structured;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.zhku.knowledge.retrieval.structured.DashScopeRerankConfig.Protocol;
import com.zhku.knowledge.retrieval.structured.RulePassageReranker.RerankOutcome;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.RulePassage;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneOffset;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import static org.assertj.core.api.Assertions.*;

/**
 * 阿里云百炼文本重排适配器合同测试：协议体、{@code instruct} 参数、超时与错误状态优雅降级。
 */
class DashScopeHttpRulePassageRerankerTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String DUMMY_KEY = "sk-test-rerank-secret-do-not-print";

    private HttpServer server;
    private int port;
    private final AtomicReference<String> lastPath = new AtomicReference<>();
    private final AtomicReference<String> lastAuth = new AtomicReference<>();
    private final AtomicReference<String> lastTrace = new AtomicReference<>();
    private final AtomicReference<String> lastBody = new AtomicReference<>();
    private final AtomicInteger statusCode = new AtomicInteger(200);
    private final AtomicReference<String> responseBody = new AtomicReference<>("{}");
    private final AtomicInteger delayMillis = new AtomicInteger(0);

    @BeforeEach
    void setUp() throws Exception {
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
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
        if (server != null) {
            server.stop(0);
        }
    }

    @Test
    void serializesOpenAiCompatibleProtocolWithInstructAndReordersCandidates() throws Exception {
        responseBody.set("""
                {"id":"req-1","results":[{"index":1,"relevance_score":0.94},{"index":0,"relevance_score":0.42}]}
                """);
        var config = new DashScopeRerankConfig(
                true,
                "http://127.0.0.1:" + port + "/compatible-api/v1/reranks",
                "qwen3.7-text-rerank",
                "DASHSCOPE_API_KEY",
                2,
                "Prioritize rules with explicit thresholds and provisos.",
                Duration.ofSeconds(2),
                Duration.ofSeconds(2),
                Protocol.OPENAI_COMPATIBLE);

        var reranker = new DashScopeHttpRulePassageReranker(config, Map.of("DASHSCOPE_API_KEY", DUMMY_KEY)::get);
        List<RulePassage> input = List.of(
                passage("概述条款：公共选修课简介。", 0.032),
                passage("第二十四条 公共选修课每学期不超过4学分，但毕业班除外。", 0.030));

        RerankOutcome outcome = reranker.rerank("公共选修课学分上限", input, 2, "trace-rerank-001");

        assertThat(outcome.applied()).isTrue();
        assertThat(outcome.degraded()).isFalse();
        assertThat(outcome.fallbackReason()).isNull();
        assertThat(outcome.passages()).hasSize(2);
        assertThat(outcome.passages().getFirst().content()).contains("第二十四条");
        assertThat(outcome.passages().getFirst().rerankScore()).isCloseTo(0.94, within(1e-6));
        assertThat(outcome.passages().get(1).rerankScore()).isCloseTo(0.42, within(1e-6));

        assertThat(lastPath.get()).isEqualTo("/compatible-api/v1/reranks");
        assertThat(lastAuth.get()).isEqualTo("Bearer " + DUMMY_KEY);
        assertThat(lastTrace.get()).isEqualTo("trace-rerank-001");
        assertThat(config.describe()).doesNotContain(DUMMY_KEY);

        JsonNode sent = JSON.readTree(lastBody.get());
        assertThat(sent.path("model").asText()).isEqualTo("qwen3.7-text-rerank");
        assertThat(sent.path("query").asText()).isEqualTo("公共选修课学分上限");
        assertThat(sent.path("top_n").asInt()).isEqualTo(2);
        assertThat(sent.path("instruct").asText()).contains("explicit thresholds and provisos");
        assertThat(sent.path("documents")).hasSize(2);
    }

    @Test
    void supportsQwen3RerankModelWithDashScopeNativeProtocol() throws Exception {
        responseBody.set("""
                {"output":{"results":[{"index":1,"relevance_score":0.88},{"index":0,"relevance_score":0.31}]}}
                """);
        var config = new DashScopeRerankConfig(
                true,
                "http://127.0.0.1:" + port + "/api/v1/services/rerank/text-rerank/text-rerank",
                "qwen3-rerank",
                "DASHSCOPE_API_KEY",
                2,
                DashScopeRerankConfig.DEFAULT_INSTRUCT,
                Duration.ofSeconds(2),
                Duration.ofSeconds(2),
                Protocol.DASHSCOPE_NATIVE);

        var reranker = new DashScopeHttpRulePassageReranker(config, Map.of("DASHSCOPE_API_KEY", DUMMY_KEY)::get);
        List<RulePassage> input = List.of(
                passage("一般性说明。", 0.032),
                passage("第二十五条 重修费用与学分限制，但免修学生除外。", 0.029));

        RerankOutcome outcome = reranker.rerank("重修限制", input, 2, "trace-rerank-native");

        assertThat(outcome.applied()).isTrue();
        assertThat(outcome.degraded()).isFalse();
        assertThat(outcome.passages().getFirst().content()).contains("第二十五条");

        JsonNode sent = JSON.readTree(lastBody.get());
        assertThat(sent.path("model").asText()).isEqualTo("qwen3-rerank");
        assertThat(sent.path("input").path("query").asText()).isEqualTo("重修限制");
        assertThat(sent.path("input").path("documents")).hasSize(2);
        assertThat(sent.path("parameters").path("top_n").asInt()).isEqualTo(2);
        assertThat(sent.path("parameters").path("return_documents").asBoolean()).isFalse();
        assertThat(sent.path("parameters").path("instruct").asText()).contains("exceptions or provisos");
    }

    @Test
    void degradesGracefullyToRrfOnTimeoutHttpErrorsAndMissingApiKey() {
        List<RulePassage> rrfOrder = List.of(
                passage("第一条 RRF 首位", 0.033),
                passage("第二条 RRF 次位", 0.031));

        // 1. 缺密钥降级
        var enabledConfig = new DashScopeRerankConfig(
                true,
                "http://127.0.0.1:" + port + "/compatible-api/v1/reranks",
                "qwen3.7-text-rerank",
                "DASHSCOPE_API_KEY",
                2,
                DashScopeRerankConfig.DEFAULT_INSTRUCT,
                Duration.ofMillis(500),
                Duration.ofMillis(200),
                Protocol.OPENAI_COMPATIBLE);

        RerankOutcome missingKey = new DashScopeHttpRulePassageReranker(enabledConfig, k -> null)
                .rerank("选修课", rrfOrder, 2, "trace-missing-key");
        assertThat(missingKey.applied()).isFalse();
        assertThat(missingKey.degraded()).isTrue();
        assertThat(missingKey.fallbackReason()).contains("MISSING_API_KEY");
        assertThat(missingKey.passages()).containsExactlyElementsOf(rrfOrder);

        var reranker = new DashScopeHttpRulePassageReranker(
                enabledConfig, Map.of("DASHSCOPE_API_KEY", DUMMY_KEY)::get);

        // 2. HTTP 429 限流降级
        statusCode.set(429);
        RerankOutcome rateLimited = reranker.rerank("选修课", rrfOrder, 2, "trace-429");
        assertThat(rateLimited.applied()).isFalse();
        assertThat(rateLimited.degraded()).isTrue();
        assertThat(rateLimited.fallbackReason()).isEqualTo("HTTP_429");
        assertThat(rateLimited.passages()).containsExactlyElementsOf(rrfOrder);

        // 3. HTTP 503 服务端错误降级
        statusCode.set(503);
        RerankOutcome serverError = reranker.rerank("选修课", rrfOrder, 2, "trace-503");
        assertThat(serverError.applied()).isFalse();
        assertThat(serverError.degraded()).isTrue();
        assertThat(serverError.fallbackReason()).isEqualTo("HTTP_503");
        assertThat(serverError.passages()).containsExactlyElementsOf(rrfOrder);

        // 4. 读超时降级
        statusCode.set(200);
        delayMillis.set(600);
        RerankOutcome timedOut = reranker.rerank("选修课", rrfOrder, 2, "trace-timeout");
        assertThat(timedOut.applied()).isFalse();
        assertThat(timedOut.degraded()).isTrue();
        assertThat(timedOut.fallbackReason()).isEqualTo("TIMEOUT");
        assertThat(timedOut.passages()).containsExactlyElementsOf(rrfOrder);

        // 5. NoOp 实现直接透传且不标降级
        RerankOutcome noop = new RulePassageReranker.NoOpRulePassageReranker()
                .rerank("选修课", rrfOrder, 1, "trace-noop");
        assertThat(noop.applied()).isFalse();
        assertThat(noop.degraded()).isFalse();
        assertThat(noop.passages()).containsExactly(rrfOrder.getFirst());

        // 6. 非回环明文 HTTP 端点配置必须在构造期即被拒绝
        assertThatIllegalArgumentException().isThrownBy(() -> new DashScopeRerankConfig(
                true,
                "http://dashscope.aliyuncs.com/compatible-api/v1/reranks",
                "qwen3.7-text-rerank",
                "DASHSCOPE_API_KEY",
                5,
                null,
                Duration.ofSeconds(1),
                Duration.ofSeconds(1),
                Protocol.OPENAI_COMPATIBLE));
    }

    @Test
    void failsOverToFallbackModelOnPrimary403WithCooldownAndDegradesToRrfIfFallbackAlsoFails() throws Exception {
        server.stop(0);
        List<String> requestedModels = new ArrayList<>();
        AtomicInteger primaryStatus = new AtomicInteger(403);
        AtomicInteger fallbackStatus = new AtomicInteger(200);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            JsonNode req = JSON.readTree(body);
            String model = req.path("model").asText();
            requestedModels.add(model);
            int code = "qwen3-rerank".equals(model) ? fallbackStatus.get() : primaryStatus.get();
            String resp = code == 200
                    ? "{\"results\":[{\"index\":1,\"relevance_score\":0.91},{\"index\":0,\"relevance_score\":0.44}]}"
                    : "{\"code\":\"AllocationQuota.FreeTierOnly\",\"message\":\"Free quota exhausted.\"}";
            byte[] bytes = resp.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(code, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        port = server.getAddress().getPort();

        var config = new DashScopeRerankConfig(
                true,
                "http://127.0.0.1:" + port + "/compatible-api/v1/reranks",
                "qwen3.7-text-rerank",
                "DASHSCOPE_API_KEY",
                2,
                DashScopeRerankConfig.DEFAULT_INSTRUCT,
                Duration.ofSeconds(1),
                Duration.ofSeconds(1),
                Protocol.OPENAI_COMPATIBLE,
                "qwen3-rerank");
        Clock fixedClock = Clock.fixed(Instant.parse("2026-11-28T12:00:00Z"), ZoneOffset.UTC);
        var reranker = new DashScopeHttpRulePassageReranker(
                config, Map.of("DASHSCOPE_API_KEY", DUMMY_KEY)::get, fixedClock);
        List<RulePassage> rrfOrder = List.of(
                passage("概述条款：选修课简介。", 0.032),
                passage("第十八条 专业选修课可申请重修。", 0.030));

        // 1. 首次请求主模型返回 403 -> 自动切换备选模型 qwen3-rerank 并成功返回 applied=true, degraded=false
        RerankOutcome first = reranker.rerank("专业选修课重修", rrfOrder, 2, "trace-failover-1");
        assertThat(first.applied()).isTrue();
        assertThat(first.degraded()).isFalse();
        assertThat(first.fallbackReason()).isEqualTo("FALLBACK_MODEL:qwen3-rerank");
        assertThat(first.passages().getFirst().content()).contains("第十八条");
        assertThat(requestedModels).containsExactly("qwen3.7-text-rerank", "qwen3-rerank");

        // 2. 冷却期内第二次请求直接走备选模型，不再重复发起无效的 403 主模型请求
        RerankOutcome second = reranker.rerank("专业选修课重修", rrfOrder, 2, "trace-failover-2");
        assertThat(second.applied()).isTrue();
        assertThat(second.degraded()).isFalse();
        assertThat(second.fallbackReason()).isEqualTo("FALLBACK_MODEL:qwen3-rerank");
        assertThat(requestedModels).containsExactly("qwen3.7-text-rerank", "qwen3-rerank", "qwen3-rerank");

        // 3. 主备均不可用时优雅降级回 RRF，绝不阻断检索主链
        fallbackStatus.set(503);
        var freshReranker = new DashScopeHttpRulePassageReranker(
                config, Map.of("DASHSCOPE_API_KEY", DUMMY_KEY)::get, fixedClock);
        RerankOutcome bothFailed = freshReranker.rerank("专业选修课重修", rrfOrder, 2, "trace-failover-both-down");
        assertThat(bothFailed.applied()).isFalse();
        assertThat(bothFailed.degraded()).isTrue();
        assertThat(bothFailed.fallbackReason()).isEqualTo("HTTP_503");
        assertThat(bothFailed.passages()).containsExactlyElementsOf(rrfOrder);
    }

    @Test
    void rerankWithUsageExtractsTokensAndEffectiveModelAcrossPrimaryAndFailover() throws Exception {
        // 1. 主模型成功（OpenAI 兼容仅返回 usage.total_tokens）
        responseBody.set("""
                {
                  "id":"req-usage-1",
                  "model":"qwen3.7-text-rerank",
                  "usage":{"total_tokens":345},
                  "results":[{"index":1,"relevance_score":0.95},{"index":0,"relevance_score":0.31}]
                }
                """);
        var primaryConfig = new DashScopeRerankConfig(
                true,
                "http://127.0.0.1:" + port + "/compatible-api/v1/reranks",
                "qwen3.7-text-rerank",
                "DASHSCOPE_API_KEY",
                2,
                DashScopeRerankConfig.DEFAULT_INSTRUCT,
                Duration.ofSeconds(1),
                Duration.ofSeconds(1),
                Protocol.OPENAI_COMPATIBLE,
                "qwen3-rerank");
        var reranker = new DashScopeHttpRulePassageReranker(
                primaryConfig, Map.of("DASHSCOPE_API_KEY", DUMMY_KEY)::get);
        List<RulePassage> rrfOrder = List.of(
                passage("概述条款：选修课简介。", 0.032),
                passage("第十八条 专业选修课可申请重修。", 0.030));

        DashScopeHttpRulePassageReranker.DetailedRerankOutcome primary =
                reranker.rerankWithUsage("专业选修课重修", rrfOrder, 2, "trace-usage-primary");
        assertThat(primary.outcome().applied()).isTrue();
        assertThat(primary.actualModel()).isEqualTo("qwen3.7-text-rerank");
        assertThat(primary.usage().totalTokens()).isEqualTo(345);
        assertThat(primary.usage().promptTokens()).isEqualTo(345);
        assertThat(primary.usage().completionTokens()).isZero();

        // 2. 主模型 403 自动切换备选模型 qwen3-rerank（返回 input_tokens / total_tokens）
        server.stop(0);
        server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/", exchange -> {
            String body = new String(exchange.getRequestBody().readAllBytes(), StandardCharsets.UTF_8);
            String model = JSON.readTree(body).path("model").asText();
            int code = "qwen3-rerank".equals(model) ? 200 : 403;
            String resp = code == 200
                    ? "{\"usage\":{\"input_tokens\":210,\"output_tokens\":0,\"total_tokens\":210},"
                            + "\"results\":[{\"index\":1,\"relevance_score\":0.92},{\"index\":0,\"relevance_score\":0.39}]}"
                    : "{\"code\":\"AllocationQuota.FreeTierOnly\",\"message\":\"quota exhausted\"}";
            byte[] bytes = resp.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(code, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        port = server.getAddress().getPort();

        var failoverConfig = new DashScopeRerankConfig(
                true,
                "http://127.0.0.1:" + port + "/compatible-api/v1/reranks",
                "qwen3.7-text-rerank",
                "DASHSCOPE_API_KEY",
                2,
                DashScopeRerankConfig.DEFAULT_INSTRUCT,
                Duration.ofSeconds(1),
                Duration.ofSeconds(1),
                Protocol.OPENAI_COMPATIBLE,
                "qwen3-rerank");
        var failoverReranker = new DashScopeHttpRulePassageReranker(
                failoverConfig,
                Map.of("DASHSCOPE_API_KEY", DUMMY_KEY)::get,
                Clock.fixed(Instant.parse("2026-11-30T09:00:00Z"), ZoneOffset.UTC));

        DashScopeHttpRulePassageReranker.DetailedRerankOutcome switched =
                failoverReranker.rerankWithUsage("专业选修课重修", rrfOrder, 2, "trace-usage-failover-1");
        assertThat(switched.outcome().applied()).isTrue();
        assertThat(switched.outcome().fallbackReason()).isEqualTo("FALLBACK_MODEL:qwen3-rerank");
        assertThat(switched.actualModel()).isEqualTo("qwen3-rerank");
        assertThat(switched.usage().promptTokens()).isEqualTo(210);
        assertThat(switched.usage().totalTokens()).isEqualTo(210);

        DashScopeHttpRulePassageReranker.DetailedRerankOutcome cooldownDirect =
                failoverReranker.rerankWithUsage("专业选修课重修", rrfOrder, 2, "trace-usage-failover-2");
        assertThat(cooldownDirect.actualModel()).isEqualTo("qwen3-rerank");
        assertThat(cooldownDirect.usage().totalTokens()).isEqualTo(210);
    }

    private static RulePassage passage(String content, double rrfScore) {
        UUID id = UUID.randomUUID();
        return new RulePassage(
                id,
                id,
                UUID.randomUUID(),
                "本科生学生手册",
                "student_handbook_academic",
                "2025.9.2",
                List.of("ALL"),
                "第二十四条",
                "第二章 > 第二十四条",
                "第1页",
                1,
                content,
                content,
                "c".repeat(64),
                rrfScore,
                null,
                1,
                1);
    }
}
