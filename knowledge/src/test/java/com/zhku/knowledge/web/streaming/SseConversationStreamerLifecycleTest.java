package com.zhku.knowledge.web.streaming;

import com.zhku.agent.agent.runtime.AgentRunState;
import com.zhku.agent.agent.runtime.AgentStopReason;
import com.zhku.knowledge.conversation.ConversationStore;
import com.zhku.knowledge.conversation.InMemoryConversationStore;
import com.zhku.knowledge.conversation.PendingField;
import com.zhku.knowledge.conversation.PendingIntent;
import com.zhku.knowledge.conversation.elective.ElectiveRetakeReplyType;
import com.zhku.knowledge.routing.AnswerRoute;
import com.zhku.knowledge.telemetry.TelemetryRecorder;
import com.zhku.knowledge.web.LocalPreviewAnswerChain;
import com.zhku.knowledge.web.LocalPreviewConversationFacade;
import org.junit.jupiter.api.Test;
import org.springframework.mock.web.MockHttpServletRequest;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.servlet.AsyncHandlerInterceptor;

import java.io.IOException;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicReference;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.mockito.Mockito.when;

class SseConversationStreamerLifecycleTest {

    private static final String MESSAGE = "公共选修课";
    private final Clock clock = Clock.systemUTC();
    private final InMemoryConversationStore store = new InMemoryConversationStore();
    private final LocalPreviewAnswerChain chain = mock(LocalPreviewAnswerChain.class);
    private final TelemetryRecorder telemetry = mock(TelemetryRecorder.class);
    private final LocalPreviewConversationFacade facade = new LocalPreviewConversationFacade(
            store, chain, clock, Duration.ofMinutes(10), null, null, telemetry);
    private final UUID sessionId = facade.createConversation().sessionId();
    private final ConversationStreamProcessor processor = new ConversationStreamProcessor(facade, store, clock);
    private final Executor async = command -> Thread.ofVirtual().start(command);
    private final CompletableFuture<SseConversationStreamer.StreamRunOutcome> outcome = new CompletableFuture<>();
    private final List<Frame> frames = new CopyOnWriteArrayList<>();

    @Test
    void heartbeatPrecedesStructuredTimeoutWithoutLateReply() throws Exception {
        CountDownLatch blocked = new CountDownLatch(1);
        when(chain.reply(sessionId, MESSAGE)).thenAnswer(call -> {
            try {
                blocked.await();
            } catch (InterruptedException ignored) {
                // 模拟吞掉中断后仍返回作答的下游。
            }
            return reply();
        });

        try (var streamer = new SseConversationStreamer(processor, async, 1_000, 20, 500,
                (emitter, event) -> frames.add(frame(event)), outcome::complete)) {
            streamer.stream(sessionId, MESSAGE);
            var ended = terminal(streamer, AgentRunState.CANCELLED, AgentStopReason.SSE_TIMEOUT);
            assertThat(ended.heartbeatsSent()).isPositive();
            assertThat(ended.errorEventSent()).isTrue();
            assertThat(frames.getFirst().name()).isEqualTo("accepted");
            assertThat(frames).extracting(Frame::name).contains("heartbeat").doesNotContain("reply", "complete");
            assertError("STREAM_TIMEOUT", "SSE_TIMEOUT");
            verifyNoInteractions(telemetry);
        }
    }

    @Test
    void userCancellationBlocksLatePendingWriteAndTelemetry() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        CompletableFuture<Boolean> writeBlocked = new CompletableFuture<>();
        when(chain.reply(sessionId, MESSAGE)).thenAnswer(call -> {
            entered.countDown();
            awaitIgnoringInterrupts(release);
            try {
                store.savePending(sessionId, 0, PendingIntent.ELECTIVE_RETAKE_AFTER_FAILURE,
                        PendingField.COURSE_TYPE, clock.instant().plusSeconds(300), clock);
                writeBlocked.complete(false);
            } catch (CancellationException stopped) {
                writeBlocked.complete(true);
            }
            return reply();
        });

        try (var streamer = streamer(async, (emitter, event) -> frames.add(frame(event)))) {
            streamer.stream(sessionId, MESSAGE);
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(streamer.cancelSession(sessionId, AgentStopReason.USER_REQUEST)).isTrue();
            release.countDown();
            terminal(streamer, AgentRunState.CANCELLED, AgentStopReason.USER_REQUEST);
            assertThat(writeBlocked.get(5, TimeUnit.SECONDS)).isTrue();
            assertThat(store.find(sessionId, clock).state().revision()).isZero();
            assertThat(frames).extracting(Frame::name).containsExactly("accepted", "error");
            assertError("STREAM_CANCELLED", "USER_REQUEST");
            verifyNoInteractions(telemetry);
        } finally {
            release.countDown();
        }
    }

    @Test
    void slowConsumerReleasesWorkerWhileSendStillIgnoresInterrupt() throws Exception {
        CountDownLatch sendEntered = new CountDownLatch(1);
        CountDownLatch sendReleased = new CountDownLatch(1);
        try (var streamer = new SseConversationStreamer(processor, async, 10_000, 10_000, 200,
                (emitter, event) -> {
                    sendEntered.countDown();
                    awaitIgnoringInterrupts(sendReleased);
                }, outcome::complete)) {
            streamer.stream(sessionId, MESSAGE);
            assertThat(sendEntered.await(5, TimeUnit.SECONDS)).isTrue();
            var ended = terminal(streamer, AgentRunState.CANCELLED, AgentStopReason.SEND_FAILURE);
            assertThat(ended.errorEventSent()).isFalse();
            verifyNoInteractions(telemetry);
        } finally {
            sendReleased.countDown();
        }
    }

    @Test
    void disconnectDoesNotAttemptAnotherFrame() throws Exception {
        try (var streamer = streamer(Runnable::run, (emitter, event) -> {
            frames.add(frame(event));
            throw new IOException("断连");
        })) {
            streamer.stream(sessionId, MESSAGE);
            var ended = terminal(streamer, AgentRunState.CANCELLED, AgentStopReason.CLIENT_DISCONNECTED);
            assertThat(ended.errorEventSent()).isFalse();
            assertThat(frames).extracting(Frame::name).containsExactly("accepted");
        }
    }

    @Test
    void businessFailureUsesSafeErrorPayload() throws Exception {
        when(chain.reply(sessionId, MESSAGE)).thenThrow(new IllegalStateException("内部错误详情"));
        try (var streamer = streamer(Runnable::run, (emitter, event) -> frames.add(frame(event)))) {
            streamer.stream(sessionId, MESSAGE);
            var ended = terminal(streamer, AgentRunState.FAILED, AgentStopReason.NONE);
            assertThat(ended.errorEventSent()).isTrue();
            assertThat(frames).extracting(Frame::name).containsExactly("accepted", "error");
            assertError("STREAM_PROCESSING_FAILED", "NONE");
            assertThat(frames.getLast().payload().message()).doesNotContain("内部错误详情");
        }
    }

    @Test
    void rejectedExecutorCleansUpAndClosedStreamerRejectsNewRuns() throws Exception {
        var streamer = streamer(command -> { throw new RejectedExecutionException(); },
                (emitter, event) -> frames.add(frame(event)));
        try (streamer) {
            assertThatThrownBy(() -> streamer.stream(sessionId, MESSAGE))
                    .isInstanceOf(RejectedExecutionException.class);
            terminal(streamer, AgentRunState.FAILED, AgentStopReason.NONE);
            assertThat(frames).isEmpty();
        }
        assertThatThrownBy(() -> streamer.stream(sessionId, MESSAGE)).isInstanceOf(IllegalStateException.class);
    }

    @Test
    void cancelOrTimeoutAfterCompleteNeverEmitsSecondTerminalErrorFrame() throws Exception {
        when(chain.reply(sessionId, MESSAGE)).thenReturn(reply());
        var streamerRef = new AtomicReference<SseConversationStreamer>();
        try (var streamer = streamer(async, (emitter, event) -> {
            Frame frame = frame(event);
            frames.add(frame);
            if (frame.name().equals("complete")) {
                // complete 刚写出后若并发收到停止请求，只允许收敛上下文状态，不得补发第二枚终止帧。
                streamerRef.get().cancelSession(sessionId, AgentStopReason.USER_REQUEST);
            }
        })) {
            streamerRef.set(streamer);
            streamer.stream(sessionId, MESSAGE);
            var ended = outcome.get(5, TimeUnit.SECONDS);
            assertThat(ended.sessionId()).isEqualTo(sessionId);
            assertThat(ended.finalState()).isIn(AgentRunState.SUCCEEDED, AgentRunState.CANCELLED);
            assertThat(ended.cleanupCount()).isEqualTo(1);
            assertThat(ended.errorEventSent()).isFalse();
            assertThat(streamer.activeStreamCount()).isZero();
            assertThat(frames).extracting(Frame::name).containsExactly("accepted", "reply", "complete");
        }
    }

    @Test
    void asyncDispatchInterceptorHoldsFirstFrameUntilAfterConcurrentHandlingStartedAndAbortsIfNotDispatched()
            throws Exception {
        AsyncHandlerInterceptor interceptor = SseConversationStreamer.asyncDispatchInterceptor();
        var request = new MockHttpServletRequest("POST", "/zhku/local-preview/conversations/" + sessionId + "/messages");
        var response = new MockHttpServletResponse();
        Object handler = new Object();
        interceptor.preHandle(request, response, handler);

        var frameWritten = new CountDownLatch(1);
        when(chain.reply(sessionId, MESSAGE)).thenReturn(reply());
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(request, response));
        try (var streamer = streamer(async, (emitter, event) -> {
            frames.add(frame(event));
            frameWritten.countDown();
        })) {
            streamer.stream(sessionId, MESSAGE);
            // handler 尚未初始化完成前必须阻塞首帧，防止落入 earlySendAttempts 绕过发送看门狗。
            assertThat(frameWritten.await(150, TimeUnit.MILLISECONDS)).isFalse();
            assertThat(frames).isEmpty();
            interceptor.afterConcurrentHandlingStarted(request, response, handler);
            terminal(streamer, AgentRunState.SUCCEEDED, AgentStopReason.NONE);
            assertThat(frames).extracting(Frame::name).containsExactly("accepted", "reply", "complete");
            interceptor.afterCompletion(request, response, handler, null);
        } finally {
            RequestContextHolder.resetRequestAttributes();
        }

        UUID secondSession = facade.createConversation().sessionId();
        var secondFrames = new CopyOnWriteArrayList<Frame>();
        var secondOutcome = new CompletableFuture<SseConversationStreamer.StreamRunOutcome>();
        var abortRequest = new MockHttpServletRequest(
                "POST", "/zhku/local-preview/conversations/" + secondSession + "/messages");
        var abortResponse = new MockHttpServletResponse();
        interceptor.preHandle(abortRequest, abortResponse, handler);
        RequestContextHolder.setRequestAttributes(new ServletRequestAttributes(abortRequest, abortResponse));
        try (var streamer = new SseConversationStreamer(processor, async, 10_000, 10_000, 1_000,
                (emitter, event) -> secondFrames.add(frame(event)), secondOutcome::complete)) {
            streamer.stream(secondSession, MESSAGE);
            Thread.sleep(50);
            assertThat(secondFrames).isEmpty();
            // 未进入异步分派即结束请求时，拦截器应立即中止工作线程并完成单次清理。
            interceptor.afterCompletion(abortRequest, abortResponse, handler,
                    new IllegalStateException("dispatch aborted"));
            var aborted = secondOutcome.get(5, TimeUnit.SECONDS);
            assertThat(aborted.finalState()).isEqualTo(AgentRunState.CANCELLED);
            assertThat(aborted.stopReason()).isEqualTo(AgentStopReason.SEND_FAILURE);
            assertThat(aborted.cleanupCount()).isEqualTo(1);
            assertThat(aborted.errorEventSent()).isFalse();
            assertThat(streamer.activeStreamCount()).isZero();
            assertThat(secondFrames).isEmpty();
        } finally {
            RequestContextHolder.resetRequestAttributes();
        }
    }

    @Test
    void blockedStoreLookupDuringErrorFrameRespectsSendTimeoutAndReleasesWorker() throws Exception {
        var blockOnErrorLookup = new AtomicBoolean(false);
        var storeBlocked = new CountDownLatch(1);
        var storeEnteredErrorLookup = new CountDownLatch(1);
        var storeLookupExited = new CountDownLatch(1);
        var sendCalls = new java.util.concurrent.atomic.AtomicInteger();
        ConversationStore slowErrorStore = new ConversationStore() {
            @Override
            public com.zhku.knowledge.conversation.StoreResult create(com.zhku.knowledge.conversation.ConversationState initialState) {
                return store.create(initialState);
            }

            @Override
            public com.zhku.knowledge.conversation.StoreResult find(UUID id, Clock c) {
                if (blockOnErrorLookup.get()) {
                    storeEnteredErrorLookup.countDown();
                    try {
                        awaitIgnoringInterrupts(storeBlocked);
                    } finally {
                        storeLookupExited.countDown();
                    }
                }
                return store.find(id, c);
            }

            @Override
            public com.zhku.knowledge.conversation.StoreResult savePending(UUID id, long rev, PendingIntent intent,
                    PendingField field, java.time.Instant nextExpiresAt, Clock c) {
                return store.savePending(id, rev, intent, field, nextExpiresAt, c);
            }

            @Override
            public com.zhku.knowledge.conversation.StoreResult clearPending(UUID id, long rev,
                    java.time.Instant nextExpiresAt, Clock c) {
                return store.clearPending(id, rev, nextExpiresAt, c);
            }

            @Override
            public com.zhku.knowledge.conversation.StoreResult cancel(UUID id, long rev, Clock c) {
                return store.cancel(id, rev, c);
            }

            @Override
            public int clearExpired(Clock c) {
                return store.clearExpired(c);
            }
        };
        var slowFacade = new LocalPreviewConversationFacade(slowErrorStore, chain, clock, Duration.ofMinutes(10));
        var slowProcessor = new ConversationStreamProcessor(slowFacade, slowErrorStore, clock);
        when(chain.reply(sessionId, MESSAGE)).thenAnswer(call -> {
            // Facade 在调用 chain.reply 前已读过会话状态；在此之后才开启阻塞，精准命中错误帧查库路径。
            blockOnErrorLookup.set(true);
            throw new IllegalStateException("下游失败");
        });
        ExecutorService singleWorker = Executors.newSingleThreadExecutor(
                Thread.ofPlatform().name("zhku-err-store-", 0).factory());
        try (var streamer = new SseConversationStreamer(slowProcessor, singleWorker, 10_000, 10_000, 100,
                (emitter, event) -> {
                    sendCalls.incrementAndGet();
                    frames.add(frame(event));
                }, outcome::complete)) {
            streamer.stream(sessionId, MESSAGE);
            assertThat(storeEnteredErrorLookup.await(5, TimeUnit.SECONDS)).isTrue();
            var ended = outcome.get(5, TimeUnit.SECONDS);
            assertThat(ended.cleanupCount()).isEqualTo(1);
            assertThat(ended.errorEventSent()).isFalse();
            assertThat(ended.finalState()).isEqualTo(AgentRunState.CANCELLED);
            assertThat(ended.stopReason()).isEqualTo(AgentStopReason.SEND_FAILURE);
            assertThat(streamer.activeStreamCount()).isZero();
            // 错误帧查库即使吞掉中断，单线程有界工作槽仍必须在超时后释放。
            assertThat(singleWorker.submit(() -> "slot-reused").get(2, TimeUnit.SECONDS))
                    .isEqualTo("slot-reused");
            assertThat(frames).extracting(Frame::name).containsExactly("accepted");
            // 释放阻塞查库后，已超时的错误快照不得再触发延迟发送。
            storeBlocked.countDown();
            assertThat(storeLookupExited.await(5, TimeUnit.SECONDS)).isTrue();
            Thread.sleep(50);
            assertThat(sendCalls.get()).isEqualTo(1);
            assertThat(frames).extracting(Frame::name).containsExactly("accepted");
        } finally {
            storeBlocked.countDown();
            singleWorker.shutdownNow();
            singleWorker.awaitTermination(2, TimeUnit.SECONDS);
        }
    }

    private SseConversationStreamer streamer(Executor executor, SseConversationStreamer.EventSender sender) {
        return new SseConversationStreamer(processor, executor, 10_000, 10_000, 1_000, sender, outcome::complete);
    }

    private SseConversationStreamer.StreamRunOutcome terminal(
            SseConversationStreamer streamer, AgentRunState state, AgentStopReason reason) throws Exception {
        var ended = outcome.get(5, TimeUnit.SECONDS);
        assertThat(ended.sessionId()).isEqualTo(sessionId);
        assertThat(ended.finalState()).isEqualTo(state);
        assertThat(ended.stopReason()).isEqualTo(reason);
        assertThat(ended.cleanupCount()).isEqualTo(1);
        assertThat(streamer.activeStreamCount()).isZero();
        return ended;
    }

    private void assertError(String code, String reason) {
        Frame error = frames.getLast();
        assertThat(error.name()).isEqualTo("error");
        assertThat(error.payload().errorCode()).isEqualTo(code);
        assertThat(error.payload().stopReason()).isEqualTo(reason);
        assertThat(error.payload().handoffRequired()).isTrue();
    }

    private static Frame frame(org.springframework.web.servlet.mvc.method.annotation.SseEmitter.SseEventBuilder event) {
        var data = event.build().iterator();
        String name = data.next().getData().toString().lines().findFirst().orElseThrow().substring("event:".length());
        return new Frame(name, (ConversationStreamEvent) data.next().getData());
    }

    private static LocalPreviewAnswerChain.RoutedReply reply() {
        return new LocalPreviewAnswerChain.RoutedReply(ElectiveRetakeReplyType.ANSWER, "回复", null,
                AnswerRoute.HIGH_RISK_RULE, false, List.of(), List.of());
    }

    private static void awaitIgnoringInterrupts(CountDownLatch latch) {
        for (;;) {
            try {
                latch.await();
                return;
            } catch (InterruptedException ignored) {
                // 模拟下游收到中断后仍继续阻塞。
            }
        }
    }

    private record Frame(String name, ConversationStreamEvent payload) {
    }
}
