package com.zhku.knowledge.ruleagent;

import com.sun.net.httpserver.HttpServer;
import com.zhku.agent.agent.runtime.AgentRunContext;
import com.zhku.knowledge.retrieval.RetrieverUnavailableException;
import com.zhku.knowledge.retrieval.structured.DashScopeEmbeddingConfig;
import com.zhku.knowledge.retrieval.structured.DashScopeHttpEmbeddingClient;
import com.zhku.knowledge.retrieval.structured.DashScopeHttpRulePassageReranker;
import com.zhku.knowledge.retrieval.structured.DashScopeRerankConfig;
import com.zhku.knowledge.retrieval.structured.RuleRetrievalResult.RulePassage;
import com.zhku.knowledge.ruleagent.RuleChatClient.ChatClientException;
import com.zhku.knowledge.ruleagent.RuleChatClient.ChatRequest;
import com.zhku.knowledge.ruleagent.RuleChatClient.ErrorKind;
import java.net.InetSocketAddress;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.EnumSource;
import org.mockito.ArgumentCaptor;
import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class DashScopeHttpDeadlineTest {
    private static final Duration CONNECT_TIMEOUT = Duration.ofSeconds(2);
    private static final Duration PROVIDER_TIMEOUT = Duration.ofSeconds(30);
    private static final String KEY_VARIABLE = "DASHSCOPE_API_KEY";

    enum Adapter { EMBEDDING, RERANK, CHAT }

    @ParameterizedTest
    @EnumSource(Adapter.class)
    void interruptDuringResponseBodyAbortsExchangeAndSkipsRetry(Adapter adapter) throws Exception {
        try (var server = new StalledBody()) {
            var failure = new CompletableFuture<Throwable>();
            var interruptRestored = new CompletableFuture<Boolean>();
            Thread caller = Thread.startVirtualThread(() -> {
                try {
                    invoke(adapter, server.endpoint(), PROVIDER_TIMEOUT);
                    failure.complete(null);
                } catch (Throwable stopped) {
                    failure.complete(stopped);
                } finally {
                    interruptRestored.complete(Thread.currentThread().isInterrupted());
                }
            });

            assertThat(server.headersSent.await(5, TimeUnit.SECONDS)).isTrue();
            caller.interrupt();
            assertThat(failure.get(2, TimeUnit.SECONDS))
                    .isInstanceOf(switch (adapter) {
                        case EMBEDDING -> RetrieverUnavailableException.class;
                        case RERANK -> CancellationException.class;
                        case CHAT -> ChatClientException.class;
                    })
                    .hasCauseInstanceOf(InterruptedException.class);
            assertThat(interruptRestored.get(2, TimeUnit.SECONDS)).isTrue();
            assertThat(server.requests).hasValue(1);
        }
    }

    @Test
    void readTimeoutIncludesStalledResponseBody() throws Exception {
        try (var server = new StalledBody()) {
            var failure = new CompletableFuture<Throwable>();
            Thread.startVirtualThread(() -> {
                try {
                    invoke(Adapter.CHAT, server.endpoint(), Duration.ofMillis(500));
                    failure.complete(null);
                } catch (Throwable stopped) {
                    failure.complete(stopped);
                }
            });

            assertThat(server.headersSent.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(failure.get(2, TimeUnit.SECONDS)).isInstanceOfSatisfying(ChatClientException.class,
                    error -> assertThat(error.errorKind()).isEqualTo(ErrorKind.TIMEOUT));
            assertThat(server.requests).hasValue(1);
        }
    }

    @Test
    @SuppressWarnings("unchecked")
    void successiveRequestsUseSameRemainingBudget() throws Exception {
        HttpClient client = mock(HttpClient.class);
        HttpResponse<String> response = mock(HttpResponse.class);
        when(client.sendAsync(any(HttpRequest.class), any(HttpResponse.BodyHandler.class)))
                .thenReturn(CompletableFuture.completedFuture(response));
        var captured = ArgumentCaptor.forClass(HttpRequest.class);
        Duration budget = Duration.ofSeconds(3);
        var context = AgentRunContext.create(UUID.randomUUID(), "测试共享截止点");
        try (var ignored = new RuleAgentRunDeadline(context, budget).start()) {
            URI uri = URI.create("http://127.0.0.1/");
            DashScopeHttpTransport.send(client, HttpRequest.newBuilder(uri), PROVIDER_TIMEOUT);
            DashScopeHttpTransport.send(client, HttpRequest.newBuilder(uri), PROVIDER_TIMEOUT);
        }

        verify(client, times(2)).sendAsync(captured.capture(), any(HttpResponse.BodyHandler.class));
        var requests = captured.getAllValues();
        Duration first = requests.getFirst().timeout().orElseThrow();
        Duration second = requests.getLast().timeout().orElseThrow();
        assertThat(first).isPositive().isLessThanOrEqualTo(budget);
        assertThat(second).isPositive().isLessThan(first);
    }

    private static void invoke(Adapter adapter, String endpoint, Duration readTimeout) {
        switch (adapter) {
            case EMBEDDING -> new DashScopeHttpEmbeddingClient(new DashScopeEmbeddingConfig(
                    endpoint, "embedding", 2, KEY_VARIABLE, 1, CONNECT_TIMEOUT, readTimeout, 2),
                    ignored -> "fixture-only").embed("测试");
            case RERANK -> {
                UUID id = UUID.randomUUID();
                var passage = new RulePassage(id, id, id, "测试规定", "test-family", "2025.9.2",
                        List.of(), "第一条", "第一章", "p1", 1, "测试正文", "正文",
                        "fixture", 0.1, null, 1, 1);
                new DashScopeHttpRulePassageReranker(new DashScopeRerankConfig(true, endpoint, "primary",
                        KEY_VARIABLE, 1, "", CONNECT_TIMEOUT, readTimeout,
                        DashScopeRerankConfig.Protocol.OPENAI_COMPATIBLE, "secondary"),
                        ignored -> "fixture-only").rerank("测试", List.of(passage), 1, "test-trace");
            }
            case CHAT -> new DashScopeHttpRuleChatClient(new DashScopeChatConfig(
                    endpoint, "chat", KEY_VARIABLE, 0.0, 1200, CONNECT_TIMEOUT, readTimeout,
                    readTimeout.equals(PROVIDER_TIMEOUT) ? 2 : 0), ignored -> "fixture-only")
                    .complete(new ChatRequest("system", "user", "test-trace"));
        }
    }

    private static final class StalledBody implements AutoCloseable {
        private final CountDownLatch headersSent = new CountDownLatch(1);
        private final CountDownLatch release = new CountDownLatch(1);
        private final AtomicInteger requests = new AtomicInteger();
        private final HttpServer server;

        StalledBody() throws Exception {
            server = HttpServer.create(new InetSocketAddress("127.0.0.1", 0), 0);
            server.createContext("/", exchange -> {
                try (exchange) {
                    requests.incrementAndGet();
                    exchange.getRequestBody().readAllBytes();
                    exchange.sendResponseHeaders(200, 2);
                    var body = exchange.getResponseBody();
                    body.write('{');
                    body.flush();
                    headersSent.countDown();
                    if (release.await(30, TimeUnit.SECONDS)) {
                        body.write('}');
                    }
                } catch (InterruptedException stopped) {
                    Thread.currentThread().interrupt();
                }
            });
            server.start();
        }

        String endpoint() {
            return "http://127.0.0.1:" + server.getAddress().getPort() + "/";
        }

        @Override
        public void close() {
            release.countDown();
            server.stop(0);
        }
    }
}
