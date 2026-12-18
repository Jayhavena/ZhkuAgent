package com.zhku.knowledge.ruleagent;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.sun.net.httpserver.HttpServer;
import com.zhku.agent.agent.runtime.AgentRunContext;
import com.zhku.knowledge.retrieval.structured.DashScopeEmbeddingConfig;
import com.zhku.knowledge.retrieval.structured.DashScopeHttpEmbeddingClient;
import com.zhku.knowledge.retrieval.structured.DashScopeHttpRulePassageReranker;
import com.zhku.knowledge.retrieval.structured.DashScopeRerankConfig;
import com.zhku.knowledge.retrieval.RetrieverUnavailableException;
import com.zhku.knowledge.retrieval.structured.PgHybridRuleRetriever.TimedRetrievalResult;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalPort;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.RulePassage;
import com.zhku.knowledge.ruleagent.DeterministicCitationVerifier.Violation;
import com.zhku.knowledge.ruleagent.DeterministicCitationVerifier.ViolationCode;
import com.zhku.knowledge.ruleagent.RuleAgentContract.Owner;
import com.zhku.knowledge.ruleagent.RuleAgentContract.ReasonCode;
import com.zhku.knowledge.ruleagent.RuleChatClient.ChatClientException;
import com.zhku.knowledge.ruleagent.RuleChatClient.ChatRequest;
import com.zhku.knowledge.ruleagent.RuleChatClient.ChatResponse;
import com.zhku.knowledge.ruleagent.RuleChatClient.ErrorKind;
import java.io.IOException;
import java.io.OutputStream;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpRequest;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.time.ZoneId;
import java.time.ZoneOffset;
import java.util.List;
import java.util.Map;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.Function;
import org.junit.jupiter.api.Test;
import org.springframework.mock.env.MockEnvironment;
import static org.assertj.core.api.Assertions.*;

/**
 * 源自 EchoFrame 轻量化加固契约测试（本地 127.0.0.1 回环，零外部密钥与真实 API 调用）：
 * <ul>
 *   <li>402 / 显式账单配额耗尽 5 分钟冷却熔断与瞬时 429 退避重试隔离（同夹具消融）；</li>
 *   <li>{@link RuleAgentTokenBudget} 预扣 / 按实结算 / 缺失 usage 保留 / 发送前退还（同夹具消融）；</li>
 *   <li>三端 HttpClient 禁止 HTTP 302 重定向、512 KiB/4 MiB 有界响应体防 OOM；</li>
 *   <li>确定性引用核验器与对话客户端拒绝重复键及尾部多余 JSON token；</li>
 *   <li>前缀缓存命中 token（{@code cached_tokens} / {@code prompt_cache_hit_tokens}）透传及管线审计落盘。</li>
 * </ul>
 */
class RuleAgentClientHardeningAndTokenBudgetTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final String SYNTHETIC_KEY = "sk-test-hardening-synthetic-key";
    private static final Function<String, String> ENV =
            name -> "DASHSCOPE_API_KEY".equals(name) ? SYNTHETIC_KEY : null;

    @Test
    void quotaCooldownAblationZeroVsFiveMinutesAndTransientRateLimitIsolation() throws Exception {
        AtomicInteger requests = new AtomicInteger();
        AtomicInteger statusToServe = new AtomicInteger(402);
        AtomicReference<String> bodyToServe = new AtomicReference<>(
                "{\"error\":{\"code\":\"Arrearage\",\"message\":\"Account in arrears\"}}");
        AtomicReference<String> retryAfterHeader = new AtomicReference<>(null);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat", exchange -> {
            requests.incrementAndGet();
            String retryAfter = retryAfterHeader.get();
            if (retryAfter != null) {
                exchange.getResponseHeaders().add("Retry-After", retryAfter);
            }
            byte[] payload = bodyToServe.get().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(statusToServe.get(), payload.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(payload);
            }
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            DashScopeChatConfig cfg = new DashScopeChatConfig(
                    "http://127.0.0.1:" + port + "/chat",
                    "qwen-plus",
                    "DASHSCOPE_API_KEY",
                    0.0,
                    128,
                    Duration.ofSeconds(2),
                    Duration.ofSeconds(2),
                    2);

            MutableClock clock = new MutableClock(Instant.parse("2026-12-12T00:00:00Z"));

            // 1. 同夹具基线：quotaCooldown = ZERO，连续 5 次遇到 402 均会穿透至上游（5 次 HTTP 往返）。
            var baselineClient = new DashScopeHttpRuleChatClient(
                    cfg, ENV, RuleAgentProviderCallBudget.unlimited(), RuleAgentTokenBudget.unlimited(),
                    clock, Duration.ZERO);
            for (int i = 0; i < 5; i++) {
                assertThatThrownBy(() -> baselineClient.complete(new ChatRequest("sys", "usr", "t-base-" + System.nanoTime())))
                        .isInstanceOf(ChatClientException.class)
                        .satisfies(ex -> assertThat(((ChatClientException) ex).errorKind()).isEqualTo(ErrorKind.QUOTA_COOLDOWN));
            }
            assertThat(requests.get()).isEqualTo(5);
            assertThat(baselineClient.quotaCooldownUntil()).isNull();

            // 2. 候选加固：quotaCooldown = 5 分钟，第 1 次 402 立刻熔断（不触发 maxRetries=2 重试），后续 4 次零外发。
            requests.set(0);
            var candidateClient = new DashScopeHttpRuleChatClient(
                    cfg, ENV, RuleAgentProviderCallBudget.unlimited(), RuleAgentTokenBudget.unlimited(),
                    clock, Duration.ofMinutes(5));
            for (int i = 0; i < 5; i++) {
                assertThatThrownBy(() -> candidateClient.complete(new ChatRequest("sys", "usr", "t-cand-" + System.nanoTime())))
                        .isInstanceOf(ChatClientException.class)
                        .satisfies(ex -> assertThat(((ChatClientException) ex).errorKind()).isEqualTo(ErrorKind.QUOTA_COOLDOWN));
                clock.advance(Duration.ofSeconds(15));
            }
            assertThat(requests.get()).isEqualTo(1);
            assertThat(candidateClient.quotaCooldownUntil()).isNotNull();

            // 3. 推进时钟越过 5 分钟窗口后自动恢复，且后续 200 正常放行。
            statusToServe.set(200);
            bodyToServe.set(okChatJson("{\"decision\":\"ABSTAIN\"}", 40, 10, 50, 0));
            clock.advance(Duration.ofMinutes(5));
            ChatResponse recovered = candidateClient.complete(new ChatRequest("sys", "usr", "t-rec"));
            assertThat(requests.get()).isEqualTo(2);
            assertThat(recovered.usage().totalTokens()).isEqualTo(50);
            assertThat(candidateClient.quotaCooldownUntil()).isNull();

            // 4. 验证 403 Arrearage 与 429 insufficient_quota 同样触发配额冷却。
            for (int[] statusCase : new int[][]{{403}, {429}}) {
                int code = statusCase[0];
                String marker = code == 403
                        ? "{\"error\":{\"code\":\"Arrearage\",\"message\":\"arrears\"}}"
                        : "{\"error\":{\"code\":\"insufficient_quota\",\"message\":\"quota exhausted\"}}";
                statusToServe.set(code);
                bodyToServe.set(marker);
                requests.set(0);
                var fresh = new DashScopeHttpRuleChatClient(
                        cfg, ENV, RuleAgentProviderCallBudget.unlimited(), RuleAgentTokenBudget.unlimited(),
                        clock, Duration.ofMinutes(5));
                assertThatThrownBy(() -> fresh.complete(new ChatRequest("sys", "usr", "t-mark")))
                        .isInstanceOf(ChatClientException.class)
                        .satisfies(ex -> assertThat(((ChatClientException) ex).errorKind()).isEqualTo(ErrorKind.QUOTA_COOLDOWN));
                assertThat(requests.get()).isEqualTo(1);
                assertThat(fresh.quotaCooldownUntil()).isNotNull();
            }

            // 5. 瞬时 429 rate limit（携带 Retry-After: 0）不得触发配额冷却，应正常按退避重试直至成功或 RATE_LIMITED。
            requests.set(0);
            statusToServe.set(429);
            bodyToServe.set("{\"error\":{\"message\":\"rate limit\"}}");
            retryAfterHeader.set("0");
            var rateClient = new DashScopeHttpRuleChatClient(
                    cfg, ENV, RuleAgentProviderCallBudget.unlimited(), RuleAgentTokenBudget.unlimited(),
                    clock, Duration.ofMinutes(5));
            assertThatThrownBy(() -> rateClient.complete(new ChatRequest("sys", "usr", "t-429")))
                    .isInstanceOf(ChatClientException.class)
                    .satisfies(ex -> assertThat(((ChatClientException) ex).errorKind()).isEqualTo(ErrorKind.RATE_LIMITED));
            assertThat(requests.get()).isEqualTo(3);
            assertThat(rateClient.quotaCooldownUntil()).isNull();

            // 6. Retry-After 解析钳位 [0, 60] 秒与异常字符串回退验证。
            Duration fallback = Duration.ofMillis(300);
            assertThat(DashScopeHttpRuleChatClient.parseRetryAfterDelay("120", fallback)).isEqualTo(Duration.ofSeconds(60));
            assertThat(DashScopeHttpRuleChatClient.parseRetryAfterDelay("-5", fallback)).isEqualTo(Duration.ZERO);
            assertThat(DashScopeHttpRuleChatClient.parseRetryAfterDelay("12", fallback)).isEqualTo(Duration.ofSeconds(12));
            assertThat(DashScopeHttpRuleChatClient.parseRetryAfterDelay("not-a-number", fallback)).isEqualTo(fallback);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void tokenBudgetAblationPreReserveSettleMissingRetentionTimeoutAndPreDispatchRefund() throws Exception {
        AtomicInteger serverRequests = new AtomicInteger();
        AtomicInteger delayMs = new AtomicInteger(0);
        AtomicInteger statusToServe = new AtomicInteger(200);
        AtomicReference<String> bodyToServe = new AtomicReference<>(
                okChatJson("{\"ok\":true}", 120, 30, 150, 0));

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/chat", exchange -> {
            serverRequests.incrementAndGet();
            int sleep = delayMs.get();
            if (sleep > 0) {
                try {
                    Thread.sleep(sleep);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
            byte[] payload = bodyToServe.get().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(statusToServe.get(), payload.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(payload);
            }
        });
        server.start();
        try {
            int port = server.getAddress().getPort();
            DashScopeChatConfig cfg = new DashScopeChatConfig(
                    "http://127.0.0.1:" + port + "/chat",
                    "qwen-plus",
                    "DASHSCOPE_API_KEY",
                    0.0,
                    128,
                    Duration.ofSeconds(2),
                    Duration.ofMillis(120),
                    0);
            ChatRequest smallReq = new ChatRequest("sys", "usr", "t-tok");
            long expectedReserve = (long) PromptTokenBudget.estimateTokens(smallReq.systemPrompt())
                    + PromptTokenBudget.estimateTokens(smallReq.userPrompt()) + 128L;

            // 1. 同夹具消融：5 次 150-token 调用，baseline=unlimited 全部 5 次外发（750 tokens），
            // candidate=bounded(400) 在前 2 次实结 300 tokens 后只剩 100 < 预扣所需，第 3..5 次本地拦阻（0 新增外发）。
            serverRequests.set(0);
            var baselineUnlimited = RuleAgentTokenBudget.unlimited();
            var baselineClient = new DashScopeHttpRuleChatClient(
                    cfg, ENV, RuleAgentProviderCallBudget.unlimited(), baselineUnlimited,
                    Clock.systemUTC(), Duration.ZERO);
            for (int i = 0; i < 5; i++) {
                baselineClient.complete(smallReq);
            }
            assertThat(serverRequests.get()).isEqualTo(5);
            assertThat(baselineUnlimited.snapshot().consumed()).isEqualTo(750L);
            assertThat(baselineUnlimited.snapshot().rejected()).isZero();

            serverRequests.set(0);
            var bounded400 = RuleAgentTokenBudget.bounded(400L);
            var boundedClient = new DashScopeHttpRuleChatClient(
                    cfg, ENV, RuleAgentProviderCallBudget.unlimited(), bounded400,
                    Clock.systemUTC(), Duration.ZERO);
            int boundedRejected = 0;
            for (int i = 0; i < 5; i++) {
                try {
                    boundedClient.complete(smallReq);
                } catch (ChatClientException ex) {
                    assertThat(ex.errorKind()).isEqualTo(ErrorKind.BUDGET_EXHAUSTED);
                    boundedRejected++;
                }
            }
            assertThat(serverRequests.get()).isEqualTo(2);
            assertThat(boundedRejected).isEqualTo(3);
            assertThat(bounded400.snapshot().consumed()).isEqualTo(300L);
            assertThat(bounded400.snapshot().inflightReserved()).isZero();
            assertThat(bounded400.snapshot().remaining()).isEqualTo(100L);
            assertThat(bounded400.snapshot().rejected()).isEqualTo(3L);

            // 2. HTTP 200 但响应缺失 usage（total_tokens=0）时，保守保留整笔预扣，不虚报 0 消耗。
            var missingUsageBudget = RuleAgentTokenBudget.bounded(500L);
            bodyToServe.set("{\"model\":\"qwen-plus\",\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"content\":\"{\\\"ok\\\":true}\"}}]}");
            var missingUsageClient = new DashScopeHttpRuleChatClient(
                    cfg, ENV, RuleAgentProviderCallBudget.unlimited(), missingUsageBudget,
                    Clock.systemUTC(), Duration.ZERO);
            missingUsageClient.complete(smallReq);
            assertThat(missingUsageBudget.snapshot().consumed()).isEqualTo(expectedReserve);
            assertThat(missingUsageBudget.snapshot().inflightReserved()).isZero();

            // 3. 超时失败（可能服务端已计费）同样保守保留全额预扣并清空在途预留。
            var timeoutBudget = RuleAgentTokenBudget.bounded(500L);
            delayMs.set(300);
            var timeoutClient = new DashScopeHttpRuleChatClient(
                    cfg, ENV, RuleAgentProviderCallBudget.unlimited(), timeoutBudget,
                    Clock.systemUTC(), Duration.ZERO);
            assertThatThrownBy(() -> timeoutClient.complete(smallReq))
                    .isInstanceOf(ChatClientException.class)
                    .satisfies(ex -> assertThat(((ChatClientException) ex).errorKind()).isEqualTo(ErrorKind.TIMEOUT));
            assertThat(timeoutBudget.snapshot().consumed()).isEqualTo(expectedReserve);
            assertThat(timeoutBudget.snapshot().inflightReserved()).isZero();

            // 4. callBudget 在 sendAsync 前拒绝外发时，tokenBudget 全额退还（consumed=0, remaining=limit）。
            delayMs.set(0);
            serverRequests.set(0);
            var preDispatchTokenBudget = RuleAgentTokenBudget.bounded(500L);
            var zeroCallClient = new DashScopeHttpRuleChatClient(
                    cfg, ENV, RuleAgentProviderCallBudget.bounded(0), preDispatchTokenBudget,
                    Clock.systemUTC(), Duration.ZERO);
            assertThatThrownBy(() -> zeroCallClient.complete(smallReq))
                    .isInstanceOf(ChatClientException.class)
                    .satisfies(ex -> assertThat(((ChatClientException) ex).errorKind()).isEqualTo(ErrorKind.BUDGET_EXHAUSTED));
            assertThat(serverRequests.get()).isZero();
            assertThat(preDispatchTokenBudget.snapshot().consumed()).isZero();
            assertThat(preDispatchTokenBudget.snapshot().inflightReserved()).isZero();
            assertThat(preDispatchTokenBudget.snapshot().remaining()).isEqualTo(500L);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void allThreeDashScopeClientsBlockHttpRedirects() throws Exception {
        AtomicInteger primaryHits = new AtomicInteger();
        AtomicInteger redirectedHits = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/redirected", exchange -> {
            redirectedHits.incrementAndGet();
            byte[] body = "{\"choices\":[{\"message\":{\"content\":\"hijacked\"}}]}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.createContext("/target", exchange -> {
            primaryHits.incrementAndGet();
            exchange.getResponseHeaders().add("Location", "http://127.0.0.1:" + server.getAddress().getPort() + "/redirected");
            byte[] body = "{\"redirect\":true}".getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(302, body.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(body);
            }
        });
        server.start();
        try {
            String baseUrl = "http://127.0.0.1:" + server.getAddress().getPort() + "/target";

            // Chat client
            var chatClient = new DashScopeHttpRuleChatClient(
                    new DashScopeChatConfig(baseUrl, "qwen-plus", "DASHSCOPE_API_KEY", 0.0, 128,
                            Duration.ofSeconds(2), Duration.ofSeconds(2), 2),
                    ENV);
            assertThatThrownBy(() -> chatClient.complete(new ChatRequest("sys", "usr", "t-chat-302")))
                    .isInstanceOf(ChatClientException.class)
                    .satisfies(ex -> {
                        var ce = (ChatClientException) ex;
                        assertThat(ce.errorKind()).isEqualTo(ErrorKind.UPSTREAM_ERROR);
                        assertThat(ce.httpStatus()).isEqualTo(302);
                    });

            // Embedding client
            var embedClient = new DashScopeHttpEmbeddingClient(
                    new DashScopeEmbeddingConfig(baseUrl, DashScopeEmbeddingConfig.DEFAULT_MODEL, 4,
                            "DASHSCOPE_API_KEY", 4, Duration.ofSeconds(2), Duration.ofSeconds(2), 2),
                    ENV,
                    RuleAgentProviderCallBudget.unlimited());
            assertThatThrownBy(() -> embedClient.embed("学分绩点如何计算"))
                    .isInstanceOf(RetrieverUnavailableException.class)
                    .hasMessageContaining("status=302");

            // Rerank client
            var reranker = new DashScopeHttpRulePassageReranker(
                    new DashScopeRerankConfig(true, baseUrl, DashScopeRerankConfig.DEFAULT_MODEL,
                            "DASHSCOPE_API_KEY", 2, DashScopeRerankConfig.DEFAULT_INSTRUCT,
                            Duration.ofSeconds(2), Duration.ofSeconds(2),
                            DashScopeRerankConfig.Protocol.OPENAI_COMPATIBLE, "qwen3-rerank"),
                    ENV);
            RulePassage p1 = samplePassage("第一条 规定原文至少包含八个字以上用于测试。");
            var rerankResult = reranker.rerank("学分", List.of(p1), 1, "t-rerank-302");
            assertThat(rerankResult.degraded()).isTrue();
            assertThat(rerankResult.fallbackReason()).isEqualTo("HTTP_302");

            assertThat(primaryHits.get()).isEqualTo(3);
            assertThat(redirectedHits.get()).isZero();
        } finally {
            server.stop(0);
        }
    }

    @Test
    void boundedResponseSubscriberDefendsAgainstOversizedContentLengthAndChunkedStreams() throws Exception {
        AtomicInteger hits = new AtomicInteger();
        AtomicReference<String> mode = new AtomicReference<>("CHUNKED_600K");
        byte[] chunk600K = ("{\"data\":\"" + "x".repeat(600 * 1024) + "\"}").getBytes(StandardCharsets.UTF_8);

        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/oversized", exchange -> {
            hits.incrementAndGet();
            String currentMode = mode.get();
            if ("HEADER_5M".equals(currentMode)) {
                // 仅写入超 4 MiB 的响应头测试 onSubscribe 快速拒收，避免无需意义地构造大字节数组
                exchange.getResponseHeaders().set("Content-Length", String.valueOf(DashScopeHttpTransport.DEFAULT_MAX_RESPONSE_BYTES + 1024L));
                exchange.sendResponseHeaders(200, DashScopeHttpTransport.DEFAULT_MAX_RESPONSE_BYTES + 1024L);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write("{\"tiny_prefix\":true}".getBytes(StandardCharsets.UTF_8));
                }
                return;
            }
            if ("CHUNKED_600K".equals(currentMode)) {
                exchange.sendResponseHeaders(200, 0);
                try (OutputStream out = exchange.getResponseBody()) {
                    out.write(chunk600K);
                }
                return;
            }
            byte[] small2K = ("{\"msg\":\"" + "y".repeat(2048) + "\"}").getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, small2K.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(small2K);
            }
        });
        server.start();
        try {
            String url = "http://127.0.0.1:" + server.getAddress().getPort() + "/oversized";

            // 1. Chat: 分块流 > 512 KiB 直接抛 INVALID_RESPONSE（包裹 ResponseTooLargeException）且零重试。
            hits.set(0);
            var chatClient = new DashScopeHttpRuleChatClient(
                    new DashScopeChatConfig(url, "qwen-plus", "DASHSCOPE_API_KEY", 0.0, 128,
                            Duration.ofSeconds(2), Duration.ofSeconds(2), 2),
                    ENV);
            assertThatThrownBy(() -> chatClient.complete(new ChatRequest("sys", "usr", "t-big-chat")))
                    .isInstanceOf(ChatClientException.class)
                    .satisfies(ex -> {
                        var ce = (ChatClientException) ex;
                        assertThat(ce.errorKind()).isEqualTo(ErrorKind.INVALID_RESPONSE);
                        assertThat(ce.getCause()).isInstanceOf(DashScopeHttpTransport.ResponseTooLargeException.class);
                    });
            assertThat(hits.get()).isEqualTo(1);

            // 2. Rerank: 分块流 > 512 KiB 优雅降级为 RESPONSE_TOO_LARGE 且不切换备选模型（1 次 HTTP）。
            hits.set(0);
            var reranker = new DashScopeHttpRulePassageReranker(
                    new DashScopeRerankConfig(true, url, DashScopeRerankConfig.DEFAULT_MODEL,
                            "DASHSCOPE_API_KEY", 2, DashScopeRerankConfig.DEFAULT_INSTRUCT,
                            Duration.ofSeconds(2), Duration.ofSeconds(2),
                            DashScopeRerankConfig.Protocol.OPENAI_COMPATIBLE, "qwen3-rerank"),
                    ENV);
            RulePassage p1 = samplePassage("第一条 规定原文至少包含八个字以上用于测试。");
            var rerankRes = reranker.rerank("学分", List.of(p1), 1, "t-big-rerank");
            assertThat(rerankRes.degraded()).isTrue();
            assertThat(rerankRes.fallbackReason()).isEqualTo("RESPONSE_TOO_LARGE");
            assertThat(hits.get()).isEqualTo(1);

            // 3. Embedding: Content-Length 声明超过 4 MiB 默认上限，onSubscribe 立即拒收且不触发 maxRetries=2 重试。
            mode.set("HEADER_5M");
            hits.set(0);
            var embedClient = new DashScopeHttpEmbeddingClient(
                    new DashScopeEmbeddingConfig(url, DashScopeEmbeddingConfig.DEFAULT_MODEL, 4,
                            "DASHSCOPE_API_KEY", 4, Duration.ofSeconds(2), Duration.ofSeconds(2), 2),
                    ENV,
                    RuleAgentProviderCallBudget.unlimited());
            assertThatThrownBy(() -> embedClient.embed("超限测试"))
                    .isInstanceOf(RetrieverUnavailableException.class)
                    .hasCauseInstanceOf(DashScopeHttpTransport.ResponseTooLargeException.class);
            assertThat(hits.get()).isEqualTo(1);

            // 4. DashScopeHttpTransport 显式小上限 (1024 B) 阻断 2048 B 响应体。
            mode.set("SMALL_2K");
            var httpClient = DashScopeHttpTransport.newHardenedHttpClient(Duration.ofSeconds(2));
            HttpRequest.Builder req = HttpRequest.newBuilder().uri(URI.create(url)).GET();
            assertThatThrownBy(() -> DashScopeHttpTransport.send(
                    httpClient, req, Duration.ofSeconds(2), RuleAgentProviderCallBudget.unlimited(), "test_cap", 1024))
                    .isInstanceOf(DashScopeHttpTransport.ResponseTooLargeException.class);
        } finally {
            server.stop(0);
        }
    }

    @Test
    void strictJsonParsingRejectsDuplicateKeysAndTrailingTokensInVerifierAndChatClient() throws Exception {
        // 1. DeterministicCitationVerifier 拦截重复键与尾部多余 token。
        String duplicateKeyDecision = """
                {"decision":"ABSTAIN","decision":"ANSWER","answer_summary":"ok","claims":[],"unaddressed_gaps":[]}
                """;
        var dupRes = DeterministicCitationVerifier.verifyWithSpans(
                duplicateKeyDecision, Map.of(), Map.of(), null);
        assertThat(dupRes.passed()).isFalse();
        assertThat(dupRes.violations()).extracting(Violation::code).contains(ViolationCode.INVALID_JSON);

        String trailingTokensDecision = """
                {"decision":"ABSTAIN","answer_summary":"ok","claims":[],"unaddressed_gaps":[]} {"injected":"payload"}
                """;
        var trailRes = DeterministicCitationVerifier.verifyWithSpans(
                trailingTokensDecision, Map.of(), Map.of(), null);
        assertThat(trailRes.passed()).isFalse();
        assertThat(trailRes.violations()).extracting(Violation::code).contains(ViolationCode.INVALID_JSON);

        // 2. DashScopeHttpRuleChatClient 拦截上游 JSON 重复键与尾随 token。
        AtomicReference<String> rawBody = new AtomicReference<>();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/strict", exchange -> {
            byte[] payload = rawBody.get().getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(200, payload.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(payload);
            }
        });
        server.start();
        try {
            var chatClient = new DashScopeHttpRuleChatClient(
                    new DashScopeChatConfig("http://127.0.0.1:" + server.getAddress().getPort() + "/strict",
                            "qwen-plus", "DASHSCOPE_API_KEY", 0.0, 128,
                            Duration.ofSeconds(2), Duration.ofSeconds(2), 0),
                    ENV);

            rawBody.set("{\"model\":\"qwen-plus\",\"model\":\"tampered\",\"choices\":[{\"message\":{\"content\":\"{}\"}}]}");
            assertThatThrownBy(() -> chatClient.complete(new ChatRequest("sys", "usr", "t-dup")))
                    .isInstanceOf(ChatClientException.class)
                    .satisfies(ex -> assertThat(((ChatClientException) ex).errorKind()).isEqualTo(ErrorKind.INVALID_RESPONSE));

            rawBody.set(okChatJson("{\"decision\":\"ABSTAIN\"}", 10, 5, 15, 0) + " {\"extra\":1}");
            assertThatThrownBy(() -> chatClient.complete(new ChatRequest("sys", "usr", "t-trail")))
                    .isInstanceOf(ChatClientException.class)
                    .satisfies(ex -> assertThat(((ChatClientException) ex).errorKind()).isEqualTo(ErrorKind.INVALID_RESPONSE));
        } finally {
            server.stop(0);
        }
    }

    @Test
    void prefixCacheTelemetryFlowsIntoPipelineAuditDetailAndEnvironmentConfigIsBackwardCompatible() throws Exception {
        // 1. Environment 配置向后兼容性：未配置时为 unlimited()，显式属性覆盖环境变量。
        assertThat(RuleAgentTokenBudget.fromEnvironment(new MockEnvironment()).snapshot().bounded()).isFalse();
        MockEnvironment envOnly = new MockEnvironment()
                .withProperty(RuleAgentTokenBudget.TOKEN_ALLOWANCE_ENV, "5000");
        assertThat(RuleAgentTokenBudget.fromEnvironment(envOnly).snapshot().limit()).isEqualTo(5000L);
        MockEnvironment propOverride = new MockEnvironment()
                .withProperty(RuleAgentTokenBudget.TOKEN_ALLOWANCE_ENV, "5000")
                .withProperty(RuleAgentTokenBudget.TOKEN_ALLOWANCE_PROPERTY, "3000");
        assertThat(RuleAgentTokenBudget.fromEnvironment(propOverride).snapshot().limit()).isEqualTo(3000L);
        MockEnvironment invalid = new MockEnvironment()
                .withProperty(RuleAgentTokenBudget.TOKEN_ALLOWANCE_PROPERTY, "-1");
        assertThatThrownBy(() -> RuleAgentTokenBudget.fromEnvironment(invalid))
                .isInstanceOf(IllegalArgumentException.class);

        // 2. 验证 OpenAI prompt_tokens_details.cached_tokens 与 DashScope/DeepSeek prompt_cache_hit_tokens 两种前缀缓存字段，
        // 并端到端穿过 HybridOnlineRuleAgentPipeline 落入 token_budget 与 tokenUsageJson。
        AtomicInteger callSeq = new AtomicInteger();
        HttpServer server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
        server.createContext("/cache", exchange -> {
            int seq = callSeq.incrementAndGet();
            String body;
            if (seq == 1) {
                String answer = """
                        {"decision":"ANSWER","claims":[{"statement":"公共选修课不组织期初补考，需按规定重修。","spanIds":["P1-S1"]}],"unaddressed_gaps":[]}
                        """;
                body = okChatJson(answer, 200, 40, 240, 80);
            } else if (seq == 2) {
                body = "{\"model\":\"qwen-plus\",\"choices\":[{\"finish_reason\":\"stop\",\"message\":{\"content\":\"{}\"}}],"
                        + "\"usage\":{\"prompt_tokens\":160,\"completion_tokens\":20,\"total_tokens\":180,\"prompt_cache_hit_tokens\":64}}";
            } else {
                body = "{\"error\":{\"code\":\"Arrearage\",\"message\":\"arrears\"}}";
            }
            byte[] bytes = body.getBytes(StandardCharsets.UTF_8);
            exchange.sendResponseHeaders(seq >= 3 ? 402 : 200, bytes.length);
            try (OutputStream out = exchange.getResponseBody()) {
                out.write(bytes);
            }
        });
        server.start();
        try {
            DashScopeChatConfig cfg = new DashScopeChatConfig(
                    "http://127.0.0.1:" + server.getAddress().getPort() + "/cache",
                    "qwen-plus",
                    "DASHSCOPE_API_KEY",
                    0.0,
                    256,
                    Duration.ofSeconds(2),
                    Duration.ofSeconds(2),
                    0);
            // ADR-039/ADR-042/ADR-046 扩充系统提示词后第 3 轮预扣约 1921+256 Token，须留足预算才能实际命中 HTTP 402 验证 QUOTA_COOLDOWN。
            var tokenBudget = RuleAgentTokenBudget.bounded(3000L);
            MutableClock clock = new MutableClock(Instant.parse("2026-12-12T01:00:00Z"));
            var chatClient = new DashScopeHttpRuleChatClient(
                    cfg, ENV, RuleAgentProviderCallBudget.unlimited(), tokenBudget, clock, Duration.ofMinutes(5));

            RulePassage pubElective = samplePassage("第十八条 公共选修课原则上不组织期初补考，需按规定重修。");
            RuleRetrievalPort stubRetriever = req -> new TimedRetrievalResult(
                    new RuleRetrievalResult(List.of(pubElective), List.of(), true, true, true, false, null),
                    5L, 10L);
            HybridOnlineRuleAgentPipeline pipeline = new HybridOnlineRuleAgentPipeline(
                    stubRetriever, chatClient, HybridOnlinePipelineConfig.defaults(),
                    "qwen3.7-text-embedding-flash", "qwen3.7-text-rerank");

            Owner owner = new Owner(UUID.randomUUID(), UUID.randomUUID());
            String question = "公共选修课挂科能不能补考";
            var outcome = pipeline.run(
                    AgentRunContext.create(UUID.randomUUID(), question),
                    RuleAgentRunner.Input.single(owner, UUID.randomUUID(), question));

            JsonNode usage = JSON.readTree(outcome.tokenUsageJson());
            assertThat(usage.path("cached_prompt_tokens").asInt()).isEqualTo(80);
            assertThat(usage.path("chat_cached_prompt_tokens").asInt()).isEqualTo(80);
            boolean chatEntryCached80 = false;
            for (JsonNode entry : usage.path("calls")) {
                if ("qwen-plus".equals(entry.path("model").asText())
                        && entry.path("cached_prompt_tokens").asInt() == 80) {
                    chatEntryCached80 = true;
                }
            }
            assertThat(chatEntryCached80).isTrue();

            @SuppressWarnings("unchecked")
            Map<String, Object> tokenBudgetAudit = (Map<String, Object>) outcome.auditDetail().get("token_budget");
            assertThat(tokenBudgetAudit)
                    .containsEntry("bounded", true)
                    .containsEntry("limit", 3000L)
                    .containsEntry("consumed", 240L)
                    .containsEntry("remaining", 2760L)
                    .containsEntry("rejected", 0L);

            // 直接验证第二套字段 prompt_cache_hit_tokens 解析。
            ChatResponse hitResp = chatClient.complete(new ChatRequest("sys", "usr", "t-hit"));
            assertThat(hitResp.usage().cachedPromptTokens()).isEqualTo(64);
            assertThat(tokenBudget.snapshot().consumed()).isEqualTo(420L);

            // 管线捕获 QUOTA_COOLDOWN 时应映射为 ReasonCode.MODEL_RATE_LIMIT 与 CHAT_QUOTA_COOLDOWN 审计归因。
            var cooledOutcome = pipeline.run(
                    AgentRunContext.create(UUID.randomUUID(), question),
                    RuleAgentRunner.Input.single(owner, UUID.randomUUID(), question));
            assertThat(cooledOutcome.auditDetail()).containsEntry("degradation_reason", "CHAT_QUOTA_COOLDOWN");
            assertThat(cooledOutcome.snapshot().result().items().getFirst().issues())
                    .anyMatch(issue -> issue.reasonCode() == ReasonCode.MODEL_RATE_LIMIT);
        } finally {
            server.stop(0);
        }
    }

    private static String okChatJson(String contentJson, int prompt, int completion, int total, int cached)
            throws IOException {
        Map<String, Object> payload = Map.of(
                "model", "qwen-plus",
                "choices", List.of(Map.of(
                        "finish_reason", "stop",
                        "message", Map.of("content", contentJson))),
                "usage", Map.of(
                        "prompt_tokens", prompt,
                        "completion_tokens", completion,
                        "total_tokens", total,
                        "prompt_tokens_details", Map.of("cached_tokens", cached)));
        return JSON.writeValueAsString(payload);
    }

    private static RulePassage samplePassage(String content) {
        UUID cid = UUID.randomUUID();
        return new RulePassage(
                cid,
                cid,
                UUID.fromString("11111111-1111-1111-1111-111111111111"),
                "仲恺农业工程学院学生手册",
                "student_handbook_public_elective",
                "2025.9.2",
                List.of("ALL"),
                "第十八条",
                "第四章 考核",
                "p42",
                42,
                content,
                content,
                "0".repeat(64),
                0.90,
                0.92,
                1,
                1);
    }

    private static final class MutableClock extends Clock {
        private final AtomicReference<Instant> current;
        private final ZoneId zone;

        private MutableClock(Instant initial) {
            this(initial, ZoneOffset.UTC);
        }

        private MutableClock(Instant initial, ZoneId zone) {
            this.current = new AtomicReference<>(initial);
            this.zone = zone;
        }

        void advance(Duration delta) {
            current.updateAndGet(now -> now.plus(delta));
        }

        @Override
        public ZoneId getZone() {
            return zone;
        }

        @Override
        public Clock withZone(ZoneId newZone) {
            return new MutableClock(current.get(), newZone);
        }

        @Override
        public Instant instant() {
            return current.get();
        }
    }
}
