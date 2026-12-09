package com.zhku.knowledge.ruleagent;

import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** 百炼共用传输边界，单次限时涵盖响应头和完整响应体。 */
public final class DashScopeHttpTransport {
    private DashScopeHttpTransport() { }

    public static HttpResponse<String> send(HttpClient client, HttpRequest.Builder request, Duration readTimeout)
            throws IOException, InterruptedException {
        return send(client, request, readTimeout, RuleAgentProviderCallBudget.unlimited(), "dashscope_http");
    }

    public static HttpResponse<String> send(HttpClient client, HttpRequest.Builder request, Duration readTimeout,
                                            RuleAgentProviderCallBudget budget, String operation)
            throws IOException, InterruptedException {
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedException("HTTP 请求在发送前已中断");
        }
        long started = System.nanoTime();
        var bodyHandler = HttpResponse.BodyHandlers.ofString(StandardCharsets.UTF_8);
        var effectiveBudget = budget == null ? RuleAgentProviderCallBudget.unlimited() : budget;
        HttpRequest httpRequest = RuleAgentRunDeadline.synchronizeAndLimit(readTimeout, timeout -> {
            HttpRequest built = request.timeout(timeout).build();
            RuleAgentRunDeadline.checkActive();
            effectiveBudget.acquire(operation);
            return built;
        });
        try {
            RuleAgentRunDeadline.checkActive();
        } catch (CancellationException stopped) {
            // 只有明确尚未调用 sendAsync 才能退还额度，调用后可能已经外发。
            effectiveBudget.refundUnused();
            throw stopped;
        }
        var exchange = client.sendAsync(httpRequest, bodyHandler);
        try {
            // 用原始 HTTP future 等整个响应体，取消派生 future 可能无法终止实际交换。
            var response = exchange.get(httpRequest.timeout().orElseThrow().toNanos() - (System.nanoTime() - started),
                    TimeUnit.NANOSECONDS);
            RuleAgentRunDeadline.checkActive();
            return response;
        } catch (InterruptedException | CancellationException interrupted) {
            exchange.cancel(true);
            throw interrupted;
        } catch (TimeoutException elapsed) {
            exchange.cancel(true);
            throw new HttpTimeoutException("HTTP 完整响应超过本次请求预算");
        } catch (ExecutionException failed) {
            if (failed.getCause() instanceof IOException io) {
                throw io;
            }
            throw new IOException("HTTP 请求失败", failed.getCause());
        }
    }

    public static void backoff(Duration delay) throws InterruptedException {
        Thread.sleep(RuleAgentRunDeadline.limit(delay));
        RuleAgentRunDeadline.checkActive();
    }
}
