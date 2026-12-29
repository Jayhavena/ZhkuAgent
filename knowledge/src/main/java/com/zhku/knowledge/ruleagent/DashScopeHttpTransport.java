package com.zhku.knowledge.ruleagent;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.net.http.HttpTimeoutException;
import java.nio.ByteBuffer;
import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.List;
import java.util.Objects;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CompletionStage;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Flow;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

/** 百炼共用传输边界，单次限时涵盖响应头和完整响应体，并限制重定向与最大响应体。 */
public final class DashScopeHttpTransport {
    public static final int DEFAULT_MAX_RESPONSE_BYTES = 4 * 1024 * 1024;

    private DashScopeHttpTransport() { }

    /** 响应体体积超出上限异常；继承 IOException 但各调用方应在普通网络重试前直接拦截。 */
    public static final class ResponseTooLargeException extends IOException {
        private final long observedBytes;
        private final int maxResponseBytes;

        public ResponseTooLargeException(long observedBytes, int maxResponseBytes) {
            super("HTTP 响应体超出安全上限: observedBytes=" + observedBytes
                    + ", maxResponseBytes=" + maxResponseBytes);
            this.observedBytes = observedBytes;
            this.maxResponseBytes = maxResponseBytes;
        }

        public long observedBytes() {
            return observedBytes;
        }

        public int maxResponseBytes() {
            return maxResponseBytes;
        }
    }

    /** 构建禁止自动重定向的 HttpClient，避免鉴权请求头被 302 转发或跳向非预期主机。 */
    public static HttpClient newHardenedHttpClient(Duration connectTimeout) {
        Objects.requireNonNull(connectTimeout, "connectTimeout 不能为空");
        return HttpClient.newBuilder()
                .connectTimeout(connectTimeout)
                .followRedirects(HttpClient.Redirect.NEVER)
                .build();
    }

    public static HttpResponse<String> send(HttpClient client, HttpRequest.Builder request, Duration readTimeout)
            throws IOException, InterruptedException {
        return send(client, request, readTimeout, RuleAgentProviderCallBudget.unlimited(), "dashscope_http");
    }

    public static HttpResponse<String> send(HttpClient client, HttpRequest.Builder request, Duration readTimeout,
                                            RuleAgentProviderCallBudget budget, String operation)
            throws IOException, InterruptedException {
        return send(client, request, readTimeout, budget, operation, DEFAULT_MAX_RESPONSE_BYTES);
    }

    public static HttpResponse<String> send(HttpClient client, HttpRequest.Builder request, Duration readTimeout,
                                            RuleAgentProviderCallBudget budget, String operation, int maxResponseBytes)
            throws IOException, InterruptedException {
        if (maxResponseBytes <= 0) {
            throw new IllegalArgumentException("maxResponseBytes 必须为正整数");
        }
        if (Thread.currentThread().isInterrupted()) {
            throw new InterruptedException("HTTP 请求在发送前已中断");
        }
        long started = System.nanoTime();
        HttpResponse.BodyHandler<String> bodyHandler = responseInfo -> {
            long declaredLength = responseInfo.headers().firstValueAsLong("Content-Length").orElse(-1L);
            return new BoundedUtf8BodySubscriber(maxResponseBytes, declaredLength);
        };
        var effectiveBudget = budget == null ? RuleAgentProviderCallBudget.unlimited() : budget;
        long requestNanos = readTimeout.toNanos();
        RuleAgentRunDeadline.synchronizeAndLimit(readTimeout, timeout -> {
            request.timeout(timeout).build(); // 预扣前校验请求
            RuleAgentRunDeadline.checkActive();
            effectiveBudget.acquire(operation);
            return null;
        });
        HttpRequest httpRequest;
        try {
            long left = requestNanos - (System.nanoTime() - started);
            Duration remaining = RuleAgentRunDeadline.limit(readTimeout);
            if (left <= 0) throw new HttpTimeoutException("预扣期间请求预算已耗尽");
            httpRequest = request.timeout(Duration.ofNanos(Math.min(left, remaining.toNanos()))).build();
            if (!RuleAgentStopScope.admit(started, requestNanos)) {
                RuleAgentRunDeadline.limit(readTimeout);
                throw new HttpTimeoutException("派发前请求预算已耗尽");
            }
        } catch (RuntimeException | HttpTimeoutException stopped) {
            // 此处尚未准入，恰好归还一次。准入后发送结果不确定时不能退款。
            try (var ignored = RuleAgentRunDeadline.terminalAuditRead()) {
                effectiveBudget.refundUnused();
            }
            throw stopped;
        }
        var exchange = client.sendAsync(httpRequest, bodyHandler);
        try {
            long left = requestNanos - (System.nanoTime() - started);
            long wait = Math.min(left, RuleAgentRunDeadline.limit(readTimeout).toNanos());
            if (wait <= 0) throw new TimeoutException();
            var response = exchange.get(wait, TimeUnit.NANOSECONDS);
            RuleAgentRunDeadline.limit(readTimeout);
            if (System.nanoTime() - started >= requestNanos) throw new TimeoutException();
            return response;
        } catch (InterruptedException | CancellationException | RuleAgentRunDeadline.SubBudgetExceededException interrupted) {
            exchange.cancel(true);
            throw interrupted;
        } catch (TimeoutException elapsed) {
            exchange.cancel(true);
            throw new HttpTimeoutException("HTTP 完整响应超过本次请求预算");
        } catch (ExecutionException failed) {
            ResponseTooLargeException tooLarge = findCause(failed, ResponseTooLargeException.class);
            if (tooLarge != null) {
                throw tooLarge;
            }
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

    private static <T extends Throwable> T findCause(Throwable error, Class<T> target) {
        Throwable cursor = error;
        while (cursor != null) {
            if (target.isInstance(cursor)) {
                return target.cast(cursor);
            }
            cursor = cursor.getCause();
        }
        return null;
    }

    /** 流式统计接收字节并在超限拷贝前取消订阅，防止异常大包撑爆堆内存。 */
    private static final class BoundedUtf8BodySubscriber implements HttpResponse.BodySubscriber<String> {
        private final int maxResponseBytes;
        private final long declaredContentLength;
        private final CompletableFuture<String> result = new CompletableFuture<>();
        private final ByteArrayOutputStream buffer;
        private Flow.Subscription subscription;
        private long totalBytes;
        private volatile boolean terminated;

        private BoundedUtf8BodySubscriber(int maxResponseBytes, long declaredContentLength) {
            this.maxResponseBytes = maxResponseBytes;
            this.declaredContentLength = declaredContentLength;
            this.buffer = new ByteArrayOutputStream(Math.min(maxResponseBytes, 4096));
        }

        @Override
        public void onSubscribe(Flow.Subscription subscription) {
            this.subscription = subscription;
            if (declaredContentLength > maxResponseBytes) {
                terminated = true;
                subscription.cancel();
                result.completeExceptionally(new ResponseTooLargeException(declaredContentLength, maxResponseBytes));
                return;
            }
            subscription.request(Long.MAX_VALUE);
        }

        @Override
        public void onNext(List<ByteBuffer> items) {
            if (terminated || items == null) {
                return;
            }
            for (ByteBuffer item : items) {
                int remaining = item.remaining();
                if (remaining <= 0) {
                    continue;
                }
                if (totalBytes + remaining > maxResponseBytes) {
                    terminated = true;
                    if (subscription != null) {
                        subscription.cancel();
                    }
                    result.completeExceptionally(new ResponseTooLargeException(totalBytes + remaining, maxResponseBytes));
                    return;
                }
                byte[] chunk = new byte[remaining];
                item.get(chunk);
                buffer.writeBytes(chunk);
                totalBytes += remaining;
            }
        }

        @Override
        public void onError(Throwable throwable) {
            if (!terminated) {
                terminated = true;
                result.completeExceptionally(throwable);
            }
        }

        @Override
        public void onComplete() {
            if (!terminated) {
                terminated = true;
                result.complete(buffer.toString(StandardCharsets.UTF_8));
            }
        }

        @Override
        public CompletionStage<String> getBody() {
            return result;
        }
    }
}
