package com.zhku.knowledge.web.streaming;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.zhku.agent.agent.runtime.AgentRunState;
import com.zhku.agent.agent.runtime.AgentStopReason;
import com.zhku.knowledge.conversation.ConversationRunGuard;
import com.zhku.knowledge.conversation.ConversationState;
import com.zhku.knowledge.conversation.ConversationStatus;
import com.zhku.knowledge.conversation.ConversationStore;
import com.zhku.knowledge.conversation.InMemoryConversationStore;
import com.zhku.knowledge.conversation.PendingField;
import com.zhku.knowledge.conversation.PendingIntent;
import com.zhku.knowledge.conversation.StoreResult;
import com.zhku.knowledge.conversation.elective.CourseType;
import com.zhku.knowledge.conversation.elective.ElectiveRetakeConversationService;
import com.zhku.knowledge.conversation.elective.ElectiveRetakeEvidence;
import com.zhku.knowledge.conversation.elective.ElectiveRetakeEvidenceFinder;
import com.zhku.knowledge.conversation.publicelective.CreditLimitEvidence;
import com.zhku.knowledge.conversation.publicelective.PublicElectiveConversationRouter;
import com.zhku.knowledge.conversation.publicelective.PublicElectiveCreditLimitService;
import com.zhku.knowledge.telemetry.TelemetryRecorder;
import com.zhku.knowledge.web.LocalPreviewAnswerChain;
import com.zhku.knowledge.web.LocalPreviewConversationFacade;
import com.zhku.knowledge.web.ZhkuLocalPreviewConversationController;
import com.zhku.knowledge.web.streaming.SseConversationStreamer.StreamRunOutcome;
import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.MethodOrderer;
import org.junit.jupiter.api.Order;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.TestMethodOrder;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.boot.SpringApplication;
import org.springframework.boot.autoconfigure.EnableAutoConfiguration;
import org.springframework.boot.autoconfigure.jdbc.DataSourceAutoConfiguration;
import org.springframework.boot.autoconfigure.security.servlet.SecurityAutoConfiguration;
import org.springframework.boot.autoconfigure.security.servlet.UserDetailsServiceAutoConfiguration;
import org.springframework.boot.web.servlet.context.ServletWebServerApplicationContext;
import org.springframework.context.ConfigurableApplicationContext;
import org.springframework.context.annotation.Bean;
import org.springframework.web.servlet.config.annotation.InterceptorRegistry;
import org.springframework.web.servlet.config.annotation.WebMvcConfigurer;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.BufferedReader;
import java.io.IOException;
import java.io.InputStream;
import java.io.InputStreamReader;
import java.net.InetSocketAddress;
import java.net.Socket;
import java.net.URI;
import java.net.http.HttpClient;
import java.net.http.HttpRequest;
import java.net.http.HttpResponse;
import java.nio.charset.StandardCharsets;
import java.time.Clock;
import java.time.Duration;
import java.time.Instant;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.CancellationException;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Consumer;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * P2 的<b>真实本机 HTTP SSE</b> 生命周期验收。
 *
 * <p>为什么不复用 {@code SseConversationStreamerLifecycleTest}：那份测试直接注入事件发送器，
 * 看不到 Tomcat 的异步 I/O、真实分块传输和真实断连检测；本套件在 127.0.0.1:0 上启动真实
 * 嵌入式 Tomcat，用 {@link HttpClient} 与裸 {@link Socket} 驱动同一套生产控制器、流式适配器、
 * 会话域服务和回答链路。</p>
 *
 * <p>为什么用 {@link InMemoryConversationStore} 而不是 {@code JdbcConversationStore}：后者的
 * {@code UPDATE ... RETURNING} 已由真实 PG16 合同测试锁定；本套件的目标是传输/取消/脏写边界，
 * 因此用一个记录写入尝试的包装器观察"谁在什么时候试图写"，避免把数据库可用性混进传输验收。</p>
 *
 * <p>执行顺序固定（{@link Order}），最后一个用例统一打印一行真实测量的
 * {@code P2_SSE_METRIC}，失败时也能留下已完成场景的实测值。</p>
 */
@TestMethodOrder(MethodOrderer.OrderAnnotation.class)
@Timeout(120)
class SseConversationLifecycleHttpTest {

    private static final ObjectMapper JSON = new ObjectMapper();
    private static final Duration SESSION_TTL = Duration.ofMinutes(10);
    /** 不含课程类别的问法：命中"待补充课程类型"，因此只会产生一次 savePending。 */
    private static final String MESSAGE_CLARIFY = "选修课没及格，还能重修吗？";
    private static final String MESSAGE_PROFESSIONAL = "专业选修课没及格，还能重修吗？";
    private static final String MESSAGE_PUBLIC = "公共选修课没及格，还能重修吗？";
    private static final UUID RETAKE_SOURCE_ID = UUID.fromString("72e1a0a5-4c9e-4f86-b5fd-2fe2a3957c14");
    private static final UUID CREDIT_SOURCE_ID = UUID.fromString("f4d0b0a0-c78a-4c7a-94e0-9b2942d0b8f5");

    private static final ElectiveRetakeEvidence PROFESSIONAL_EVIDENCE = new ElectiveRetakeEvidence(
            RETAKE_SOURCE_ID, "本科生学生手册（2025版）", "2025版", "PDF 第 77 页，第 18 条",
            "全日制普通本科生的专业选修课", "专业选修课成绩不合格者可申请重修学习。");
    private static final ElectiveRetakeEvidence PUBLIC_EVIDENCE = new ElectiveRetakeEvidence(
            RETAKE_SOURCE_ID, "本科生学生手册（2025版）", "2025版", "PDF 第 77 页，第 18 条",
            "全日制普通本科生的公共选修课", "公共选修课不办理缓考，成绩不合格者不安排重修。");
    private static final CreditLimitEvidence CREDIT_EVIDENCE = new CreditLimitEvidence(
            CREDIT_SOURCE_ID, "本科生学生手册（2025版）", "2025版", "PDF 第 76—77 页，第 8、10 条",
            "办理公共选修课程选课的本科生；个人培养方案与当期通知仍需核对",
            "学生应以人才培养方案为选课依据；每学期公共选修课最高不得超过 4 学分。");

    private static final Metrics METRICS = new Metrics();

    // ---------------------------------------------------------------- 场景 1

    @Test
    @Order(1)
    void normalStreamEmitsAcceptedHeartbeatsReplyAndCompleteWithinLowFirstEventLatency() throws Exception {
        var fixture = new Fixture();
        // 澄清路径不查询证据库，真正的"慢下游"落在会话写入上：把一次 savePending 放慢到 320ms，
        // 用来验证心跳在作答窗口内持续可达（而不是只在超时场景里才出现）。
        fixture.store.beforeSavePending = ignored -> sleepQuietly(320);
        try (var app = EmbeddedApp.start(fixture, new StreamingSettings(5_000, 80, 1_000, 4, 16))) {
            UUID sessionId = app.createSession();
            long startedNanos = System.nanoTime();
            var exchange = app.openStream(sessionId, MESSAGE_CLARIFY);

            Frame accepted = exchange.next(5_000);
            long firstEventLatencyMillis = (accepted.nanos() - startedNanos) / 1_000_000L;
            assertThat(accepted.event()).isEqualTo("accepted");

            List<Frame> beforeReply = new ArrayList<>();
            Frame reply = null;
            while (reply == null) {
                Frame frame = exchange.next(10_000);
                if (frame.event().equals("reply")) {
                    reply = frame;
                } else {
                    beforeReply.add(frame);
                }
            }
            int heartbeats = (int) beforeReply.stream().filter(f -> f.event().equals("heartbeat")).count();

            Frame complete = exchange.next(5_000);
            assertThat(complete.event()).isEqualTo("complete");
            exchange.awaitEof(5_000);
            exchange.close();

            JsonNode replyPayload = JSON.readTree(reply.data());
            assertThat(replyPayload.path("type").asText()).isEqualTo("NEED_CLARIFICATION");
            assertThat(replyPayload.path("revision").asLong()).isEqualTo(1);
            assertThat(replyPayload.path("answer").isNull()).isTrue();

            assertThat(firstEventLatencyMillis)
                    .as("首个 accepted 事件必须低延迟到达")
                    .isLessThan(1_000L);
            assertThat(heartbeats)
                    .as("作答窗口内至少应观察到 2 个心跳帧")
                    .isGreaterThanOrEqualTo(2);

            StreamRunOutcome outcome = app.awaitOutcome(sessionId, 5_000);
            assertThat(outcome.finalState()).isEqualTo(AgentRunState.SUCCEEDED);
            assertThat(outcome.stopReason()).isEqualTo(AgentStopReason.NONE);
            assertThat(outcome.cleanupCount()).isEqualTo(1);
            assertThat(app.activeStreamCount()).isZero();

            ConversationState state = fixture.store.find(sessionId, fixture.clock).state();
            assertThat(state.revision()).isEqualTo(1);
            assertThat(state.pendingIntent()).isEqualTo(PendingIntent.ELECTIVE_RETAKE_AFTER_FAILURE);
            assertThat(fixture.store.dirtyWrites.get()).isZero();
            assertThat(fixture.telemetry.dirtyWrites.get()).isZero();

            record(fixture, app.activeStreamCount());
            METRICS.firstEventLatencyMillis = firstEventLatencyMillis;
            METRICS.heartbeatsObserved = heartbeats;
        }
    }

    // ---------------------------------------------------------------- 场景 2

    @Test
    @Order(2)
    void abruptClientDisconnectCancelsStreamQuicklyWithZeroDirtyDbWrites() throws Exception {
        var fixture = new Fixture();
        try (var app = EmbeddedApp.start(fixture, new StreamingSettings(10_000, 80, 1_000, 4, 16))) {
            UUID sessionId = app.createSession();
            // 下游检索吞掉中断：断连后它仍会返回，并在同一工作线程上尝试补写待澄清字段。
            var gate = new CountDownLatch(1);
            fixture.finder.block(CourseType.PROFESSIONAL_ELECTIVE, gate, true, 0);
            rememberProbe(fixture, sessionId);

            try (var raw = RawStream.open(app.port(), sessionId, MESSAGE_PROFESSIONAL)) {
                raw.awaitAccepted(5_000);
                // 必须等作答真正进入慢下游后再断连，否则断连可能发生在调用检索之前，测不到"返回后迟到补写"。
                assertThat(fixture.finder.entered.await(5, TimeUnit.SECONDS)).isTrue();
                fixture.store.findCalls.set(0);
                long closedNanos = System.nanoTime();
                raw.abort();
                // 心跳（80ms）是断连的唯一探测通道：find 调用静默 300ms 说明心跳循环已随
                // STOP_REQUESTED 退出，即 Tomcat 侧已感知对端关闭。
                long disconnectReleaseMillis = awaitHeartbeatSilence(fixture, closedNanos, 2_500);
                assertThat(disconnectReleaseMillis).isLessThan(2_500L);

                gate.countDown();
                StreamRunOutcome outcome = app.awaitOutcome(sessionId, 5_000);
                assertThat(outcome.finalState()).isEqualTo(AgentRunState.CANCELLED);
                assertThat(outcome.stopReason()).isEqualTo(AgentStopReason.CLIENT_DISCONNECTED);
                assertThat(outcome.cleanupCount()).isEqualTo(1);
                assertThat(outcome.errorEventSent()).isFalse();
                assertThat(app.activeStreamCount()).isZero();

                assertThat(fixture.store.savePendingAttempts.get()).isEqualTo(1);
                assertThat(fixture.store.savePendingRejectedByGuard.get())
                        .as("断连后的迟到补写必须被运行守卫拒绝")
                        .isEqualTo(1);
                assertThat(fixture.store.dirtyWrites.get()).isZero();

                ConversationState state = fixture.store.find(sessionId, fixture.clock).state();
                assertThat(state.status()).isEqualTo(ConversationStatus.ACTIVE);
                assertThat(state.pendingIntent()).isNull();
                assertThat(state.revision()).isZero();

                assertThat(fixture.telemetry.writes.get()).isZero();
                assertThat(fixture.telemetry.dirtyWrites.get()).isZero();

                record(fixture, app.activeStreamCount());
                METRICS.disconnectReleaseMillis = disconnectReleaseMillis;
            }
        }
    }

    // ---------------------------------------------------------------- 场景 3

    @Test
    @Order(3)
    void explicitCancelEndpointStopsInFlightStreamEmitsStructuredErrorAndBlocksDirtyWrites() throws Exception {
        var fixture = new Fixture();
        try (var app = EmbeddedApp.start(fixture, new StreamingSettings(5_000, 5_000, 1_000, 4, 16))) {
            UUID sessionId = app.createSession();
            // 取消路径会中断工作线程：下游配合中断立即返回，从而让错误帧能被真实写出。
            var gate = new CountDownLatch(1);
            fixture.finder.block(CourseType.PROFESSIONAL_ELECTIVE, gate, false, 0);
            rememberProbe(fixture, sessionId);

            var exchange = app.openStream(sessionId, MESSAGE_PROFESSIONAL);
            assertThat(exchange.next(5_000).event()).isEqualTo("accepted");
            assertThat(fixture.finder.entered.await(5, TimeUnit.SECONDS)).isTrue();

            long cancelNanos = System.nanoTime();
            HttpResponse<String> cancel = app.cancel(sessionId);
            assertThat(cancel.statusCode()).isEqualTo(200);
            assertThat(JSON.readTree(cancel.body()).path("type").asText()).isEqualTo("SESSION_CANCELLED");

            Frame error = exchange.next(1_500);
            long cancelReleaseMillis = (error.nanos() - cancelNanos) / 1_000_000L;
            assertThat(error.event()).isEqualTo("error");
            JsonNode payload = JSON.readTree(error.data());
            assertThat(payload.path("errorCode").asText()).isEqualTo("STREAM_CANCELLED");
            assertThat(payload.path("stopReason").asText()).isEqualTo("USER_REQUEST");
            assertThat(payload.path("handoffRequired").asBoolean()).isTrue();

            exchange.awaitEof(1_500);
            exchange.close();

            StreamRunOutcome outcome = app.awaitOutcome(sessionId, 5_000);
            assertThat(outcome.finalState()).isEqualTo(AgentRunState.CANCELLED);
            assertThat(outcome.stopReason()).isEqualTo(AgentStopReason.USER_REQUEST);
            assertThat(outcome.cleanupCount()).isEqualTo(1);
            assertThat(app.activeStreamCount()).isZero();

            ConversationState state = fixture.store.find(sessionId, fixture.clock).state();
            assertThat(state.status()).isEqualTo(ConversationStatus.CANCELLED);
            assertThat(state.pendingIntent()).isNull();
            assertThat(state.revision()).isEqualTo(1);

            // 取消已把会话置为 CANCELLED，迟到补写可能先被运行守卫、也可能先被状态机拒绝；
            // 两者都是合法防线，验收只要求"没有一次写入真正落地"。
            assertThat(fixture.store.savePendingAttempts.get()).isEqualTo(1);
            assertThat(fixture.store.savePendingRejectedByGuard.get()
                    + fixture.store.savePendingRefused.get()).isGreaterThanOrEqualTo(1);
            assertThat(fixture.store.dirtyWrites.get()).isZero();
            assertThat(fixture.telemetry.writes.get()).isZero();
            assertThat(fixture.telemetry.dirtyWrites.get()).isZero();

            record(fixture, app.activeStreamCount());
            METRICS.cancelReleaseMillis = cancelReleaseMillis;
        }
    }

    // ---------------------------------------------------------------- 场景 4

    @Test
    @Order(4)
    void streamTimeoutEmitsStructuredErrorAndBlocksDirtyWrites() throws Exception {
        var fixture = new Fixture();
        try (var app = EmbeddedApp.start(fixture, new StreamingSettings(250, 80, 1_000, 4, 16))) {
            UUID sessionId = app.createSession();
            // 下游吞掉中断并持续 1,200ms：超时只能由服务端截止时间兜底，且返回后不得落库。
            int timeoutMillis = 250;
            var gate = new CountDownLatch(1);
            fixture.finder.block(CourseType.PROFESSIONAL_ELECTIVE, gate, true, 1_200);
            rememberProbe(fixture, sessionId);

            long startedNanos = System.nanoTime();
            var exchange = app.openStream(sessionId, MESSAGE_PROFESSIONAL);
            assertThat(exchange.next(5_000).event()).isEqualTo("accepted");
            assertThat(fixture.finder.entered.await(5, TimeUnit.SECONDS)).isTrue();

            List<Frame> beforeError = new ArrayList<>();
            Frame error = null;
            while (error == null) {
                Frame frame = exchange.next(5_000);
                if (frame.event().equals("error")) {
                    error = frame;
                } else {
                    beforeError.add(frame);
                }
            }
            long timeoutReleaseMillis = (error.nanos() - startedNanos) / 1_000_000L;
            int heartbeats = (int) beforeError.stream().filter(f -> f.event().equals("heartbeat")).count();

            assertThat(heartbeats).as("超时前必须仍能观察到心跳").isGreaterThanOrEqualTo(1);
            JsonNode payload = JSON.readTree(error.data());
            assertThat(payload.path("errorCode").asText()).isEqualTo("STREAM_TIMEOUT");
            assertThat(payload.path("stopReason").asText()).isEqualTo("SSE_TIMEOUT");
            assertThat(payload.path("handoffRequired").asBoolean()).isTrue();
            exchange.awaitEof(2_000);
            exchange.close();

            StreamRunOutcome outcome = app.awaitOutcome(sessionId, 5_000);
            assertThat(outcome.finalState()).isEqualTo(AgentRunState.CANCELLED);
            assertThat(outcome.stopReason()).isEqualTo(AgentStopReason.SSE_TIMEOUT);
            assertThat(outcome.cleanupCount()).isEqualTo(1);
            assertThat(app.activeStreamCount()).isZero();
            assertThat(timeoutReleaseMillis).isGreaterThanOrEqualTo(timeoutMillis);

            ConversationState state = fixture.store.find(sessionId, fixture.clock).state();
            assertThat(state.revision()).isZero();
            assertThat(state.pendingIntent()).isNull();
            assertThat(fixture.store.savePendingRejectedByGuard.get()).isEqualTo(1);
            assertThat(fixture.store.dirtyWrites.get()).isZero();
            assertThat(fixture.telemetry.writes.get()).isZero();
            assertThat(fixture.telemetry.dirtyWrites.get()).isZero();

            record(fixture, app.activeStreamCount());
            METRICS.timeoutReleaseMillis = timeoutReleaseMillis;
        }
    }

    // ---------------------------------------------------------------- 场景 5

    @Test
    @Order(5)
    void slowConsumerSendTimeoutAndBusinessFailureEmitSafeTerminationWithZeroLeaksAndZeroDirtyWrites() throws Exception {
        slowConsumerSendTimeoutReleasesWorker();
        businessFailureOverRealHttpUsesSafePayload();
    }

    /** 子场景 A：发送端吞掉中断并永久阻塞，单线程有界池必须靠发送超时归还槽位给后续任务复用。 */
    private void slowConsumerSendTimeoutReleasesWorker() throws Exception {
        var fixture = new Fixture();
        UUID sessionId = fixture.facade.createConversation().sessionId();
        var blocked = new CountDownLatch(1);
        var outcome = new CompletableFuture<StreamRunOutcome>();
        // 使用单线程有界池，直接验证发送阻塞未结束时工作槽位已归还并可服务新任务。
        ExecutorService singleWorker = new ThreadPoolExecutor(
                1, 1, 0L, TimeUnit.MILLISECONDS,
                new ArrayBlockingQueue<>(1),
                Thread.ofPlatform().name("zhku-slow-worker-", 0).factory(),
                new ThreadPoolExecutor.AbortPolicy());
        long startedNanos = System.nanoTime();
        try (var streamer = new SseConversationStreamer(
                fixture.processor(),
                singleWorker,
                10_000,
                10_000,
                150,
                (emitter, event) -> {
                    // 模拟慢消费者：忽略中断，永远不返回。
                    awaitIgnoringInterrupts(blocked);
                },
                outcome::complete)) {

            streamer.stream(sessionId, MESSAGE_CLARIFY);
            StreamRunOutcome ended = outcome.get(5, TimeUnit.SECONDS);
            long slowConsumerReleaseMillis = (System.nanoTime() - startedNanos) / 1_000_000L;

            assertThat(ended.finalState()).isEqualTo(AgentRunState.CANCELLED);
            assertThat(ended.stopReason()).isEqualTo(AgentStopReason.SEND_FAILURE);
            assertThat(ended.cleanupCount()).isEqualTo(1);
            assertThat(ended.errorEventSent()).isFalse();
            assertThat(streamer.activeStreamCount()).isZero();
            // 发送虚拟线程仍阻塞在 blocked 闩锁上，此时单线程有界池必须能立即接收并完成后续任务。
            assertThat(singleWorker.submit(() -> "slot-reused").get(2, TimeUnit.SECONDS))
                    .isEqualTo("slot-reused");
            assertThat(fixture.store.savePendingAttempts.get()).isZero();
            assertThat(fixture.store.dirtyWrites.get()).isZero();
            assertThat(fixture.telemetry.writes.get()).isZero();
            assertThat(fixture.telemetry.dirtyWrites.get()).isZero();
            record(fixture, streamer.activeStreamCount());
            METRICS.slowConsumerReleaseMillis = slowConsumerReleaseMillis;
        } finally {
            blocked.countDown();
            singleWorker.shutdownNow();
            singleWorker.awaitTermination(2, TimeUnit.SECONDS);
        }
    }

    /** 子场景 B：真实 HTTP 上业务异常只能以固定安全错误帧暴露，不得泄漏异常原文。 */
    private void businessFailureOverRealHttpUsesSafePayload() throws Exception {
        var fixture = new Fixture();
        fixture.finder.failure = new IllegalStateException("SECRET_DB_DETAIL");
        try (var app = EmbeddedApp.start(fixture, new StreamingSettings(5_000, 100, 1_000, 4, 16))) {
            UUID sessionId = app.createSession();
            var exchange = app.openStream(sessionId, MESSAGE_PROFESSIONAL);
            assertThat(exchange.next(5_000).event()).isEqualTo("accepted");

            Frame error = exchange.next(5_000);
            assertThat(error.event()).isEqualTo("error");
            JsonNode payload = JSON.readTree(error.data());
            assertThat(payload.path("errorCode").asText()).isEqualTo("STREAM_PROCESSING_FAILED");
            assertThat(payload.path("stopReason").asText()).isEqualTo("NONE");
            assertThat(payload.path("handoffRequired").asBoolean()).isTrue();
            assertThat(payload.path("message").asText()).doesNotContain("SECRET_DB_DETAIL");
            exchange.awaitEof(2_000);
            exchange.close();

            StreamRunOutcome outcome = app.awaitOutcome(sessionId, 5_000);
            assertThat(outcome.finalState()).isEqualTo(AgentRunState.FAILED);
            assertThat(outcome.stopReason()).isEqualTo(AgentStopReason.NONE);
            assertThat(outcome.cleanupCount()).isEqualTo(1);
            assertThat(app.activeStreamCount()).isZero();
            assertThat(fixture.store.dirtyWrites.get()).isZero();
            assertThat(fixture.telemetry.writes.get()).isZero();
            record(fixture, app.activeStreamCount());
        }
    }

    // ---------------------------------------------------------------- 场景 6

    @Test
    @Order(6)
    void concurrentBurstMixedOutcomesLeavesZeroActiveStreamsAndZeroDirtyWrites() throws Exception {
        var fixture = new Fixture();
        var settings = new StreamingSettings(1_200, 100, 1_000, 2, 16);
        try (var app = EmbeddedApp.start(fixture, settings)) {
            // 公共选修：超时会话阻塞 1,600ms（> 1,200ms 截止时间）。
            fixture.finder.block(CourseType.PUBLIC_ELECTIVE, new CountDownLatch(1), true, 1_600);

            List<UUID> normal = List.of(app.createSession(), app.createSession());
            List<UUID> disconnect = List.of(app.createSession(), app.createSession());
            List<UUID> cancel = List.of(app.createSession(), app.createSession());
            List<UUID> timeout = List.of(app.createSession(), app.createSession());
            List<UUID> all = new ArrayList<>();
            all.addAll(normal);
            all.addAll(disconnect);
            all.addAll(cancel);
            all.addAll(timeout);

            // 有界池只有 2 个槽位，而 SseEmitter 的响应头要等第一条帧写出才提交：
            // 因此按"正常 → 取消 → 断连 → 超时"分批推进，每条慢流各持独立闸门。
            // 否则前两条慢流会占满两个工作槽，后续请求连 accepted 都发不出来（表现为挂起）。
            for (UUID id : normal) {
                var exchange = app.openStream(id, MESSAGE_CLARIFY);
                assertThat(exchange.next(5_000).event()).isEqualTo("accepted");
                StreamRunOutcome outcome = app.awaitOutcome(id, 5_000);
                assertThat(outcome.finalState()).isEqualTo(AgentRunState.SUCCEEDED);
                exchange.awaitEof(2_000);
                exchange.close();
            }

            List<Exchange> cancelExchanges = new ArrayList<>();
            List<CountDownLatch> cancelGates = new ArrayList<>();
            for (UUID id : cancel) {
                var latch = new CountDownLatch(1);
                fixture.finder.enqueue(CourseType.PROFESSIONAL_ELECTIVE, latch, false);
                cancelGates.add(latch);
                var exchange = app.openStream(id, MESSAGE_PROFESSIONAL);
                assertThat(exchange.next(5_000).event()).isEqualTo("accepted");
                cancelExchanges.add(exchange);
            }
            for (UUID id : cancel) {
                assertThat(app.cancel(id).statusCode()).isEqualTo(200);
            }
            cancelGates.forEach(CountDownLatch::countDown);
            for (var exchange : cancelExchanges) {
                exchange.awaitEof(5_000);
                exchange.close();
            }
            for (UUID id : cancel) {
                assertThat(app.awaitOutcome(id, 10_000).stopReason()).isEqualTo(AgentStopReason.USER_REQUEST);
            }

            List<RawStream> rawStreams = new ArrayList<>();
            List<CountDownLatch> disconnectGates = new ArrayList<>();
            for (UUID id : disconnect) {
                var latch = new CountDownLatch(1);
                fixture.finder.enqueue(CourseType.PROFESSIONAL_ELECTIVE, latch, true);
                disconnectGates.add(latch);
                var raw = RawStream.open(app.port(), id, MESSAGE_PROFESSIONAL);
                raw.awaitAccepted(5_000);
                rawStreams.add(raw);
            }
            for (var raw : rawStreams) {
                raw.abort();
            }
            // 给 Tomcat 一个心跳周期感知 RST；之后放行下游，让"迟到作答"走传输失败路径收尾。
            Thread.sleep(200);
            disconnectGates.forEach(CountDownLatch::countDown);
            for (UUID id : disconnect) {
                assertThat(app.awaitOutcome(id, 10_000).stopReason())
                        .isEqualTo(AgentStopReason.CLIENT_DISCONNECTED);
            }

            List<Exchange> timeoutExchanges = new ArrayList<>();
            for (UUID id : timeout) {
                var exchange = app.openStream(id, MESSAGE_PUBLIC);
                assertThat(exchange.next(5_000).event()).isEqualTo("accepted");
                timeoutExchanges.add(exchange);
            }

            for (UUID id : all) {
                assertThat(app.awaitOutcome(id, 10_000).cleanupCount())
                        .as("每条流只能有一次清理")
                        .isEqualTo(1);
            }
            for (var exchange : timeoutExchanges) {
                exchange.awaitEof(5_000);
                exchange.close();
            }

            assertThat(app.outcomeCount()).as("每条流只允许登记一个终态").isEqualTo(8);
            assertThat(app.activeStreamCount()).isZero();
            assertThat(fixture.doubleCleanups()).isZero();

            for (UUID id : normal) {
                ConversationState state = fixture.store.find(id, fixture.clock).state();
                assertThat(state.revision()).isEqualTo(1);
                assertThat(state.pendingIntent()).isEqualTo(PendingIntent.ELECTIVE_RETAKE_AFTER_FAILURE);
            }
            for (UUID id : disconnect) {
                assertThat(fixture.store.find(id, fixture.clock).state().pendingIntent()).isNull();
            }
            for (UUID id : cancel) {
                ConversationState state = fixture.store.find(id, fixture.clock).state();
                assertThat(state.status()).isEqualTo(ConversationStatus.CANCELLED);
                assertThat(state.pendingIntent()).isNull();
            }
            for (UUID id : timeout) {
                ConversationState state = fixture.store.find(id, fixture.clock).state();
                assertThat(state.revision()).isZero();
                assertThat(state.pendingIntent()).isNull();
            }

            assertThat(fixture.store.dirtyWrites.get()).isZero();
            assertThat(fixture.telemetry.dirtyWrites.get()).isZero();
            assertThat(fixture.telemetry.writes.get()).as("只有两条正常流允许记遥测").isEqualTo(2);

            record(fixture, app.activeStreamCount());
            METRICS.burstTotal = all.size();
            METRICS.burstConverged = app.outcomeCount();
        }
    }

    /** 把已完成场景的实测值累加进汇总行，避免汇总数字来自常量或人工填写。 */
    private static void record(Fixture fixture, int activeStreams) {
        METRICS.dirtyDbWrites += fixture.store.dirtyWrites.get();
        METRICS.dirtyTelemetryWrites += fixture.telemetry.dirtyWrites.get();
        METRICS.leakedActiveStreams += activeStreams;
        METRICS.doubleCleanups += fixture.doubleCleanups();
    }

    @AfterAll
    static void printStructuredMetric() {
        System.out.println("P2_SSE_METRIC first_event_latency_ms=" + METRICS.firstEventLatencyMillis
                + " heartbeats_observed=" + METRICS.heartbeatsObserved
                + " disconnect_release_ms=" + METRICS.disconnectReleaseMillis
                + " cancel_release_ms=" + METRICS.cancelReleaseMillis
                + " timeout_release_ms=" + METRICS.timeoutReleaseMillis
                + " slow_consumer_release_ms=" + METRICS.slowConsumerReleaseMillis
                + " dirty_db_writes=" + METRICS.dirtyDbWrites
                + " dirty_telemetry_writes=" + METRICS.dirtyTelemetryWrites
                + " leaked_active_streams=" + METRICS.leakedActiveStreams
                + " double_cleanups=" + METRICS.doubleCleanups
                + " burst_total=" + METRICS.burstTotal
                + " burst_converged=" + METRICS.burstConverged);
    }

    // ---------------------------------------------------------------- 夹具

    /** 整个用例共享的可观测字段；{@link AfterAll} 只读取这里，避免重复测量。 */
    private static final class Metrics {
        volatile long firstEventLatencyMillis = -1;
        volatile int heartbeatsObserved = -1;
        volatile long disconnectReleaseMillis = -1;
        volatile long cancelReleaseMillis = -1;
        volatile long timeoutReleaseMillis = -1;
        volatile long slowConsumerReleaseMillis = -1;
        volatile int dirtyDbWrites;
        volatile int dirtyTelemetryWrites;
        volatile int leakedActiveStreams;
        volatile int doubleCleanups;
        volatile int burstTotal;
        volatile int burstConverged;
    }

    /** 单场景的可控下游 + 记录型存储/遥测。 */
    private static final class Fixture {
        final Clock clock = Clock.systemUTC();
        final RecordingConversationStore store = new RecordingConversationStore();
        final RecordingTelemetry telemetry = new RecordingTelemetry();
        final ControlledFinder finder = new ControlledFinder();
        final Map<UUID, List<StreamRunOutcome>> outcomes = new ConcurrentHashMap<>();
        final LocalPreviewConversationFacade facade;
        volatile StreamingSettings settings;
        volatile SseConversationStreamer streamer;

        Fixture() {
            var service = new ElectiveRetakeConversationService(store, finder, clock, SESSION_TTL);
            var router = new PublicElectiveConversationRouter(
                    store,
                    service,
                    new PublicElectiveCreditLimitService(() -> Optional.of(CREDIT_EVIDENCE)),
                    null,
                    clock);
            facade = new LocalPreviewConversationFacade(
                    store,
                    new LocalPreviewAnswerChain(store, router, null, null, clock),
                    clock,
                    SESSION_TTL,
                    null,
                    null,
                    telemetry);
        }

        ConversationStreamProcessor processor() {
            return new ConversationStreamProcessor(facade, store, clock);
        }

        void observe(StreamRunOutcome outcome) {
            outcomes.computeIfAbsent(outcome.sessionId(), ignored -> new CopyOnWriteArrayList<>())
                    .add(outcome);
        }

        int doubleCleanups() {
            int duplicates = 0;
            for (var list : outcomes.values()) {
                duplicates += Math.max(0, list.size() - 1);
            }
            return duplicates;
        }
    }

    /**
     * 记录写入尝试的存储包装器。
     *
     * <p>它不改变任何业务语义，只回答三个验收问题：谁尝试写、是否被运行守卫拒绝、
     * 有没有在已停止的运行里真正落库（脏写）。</p>
     */
    private static final class RecordingConversationStore implements ConversationStore {

        private final ConversationStore delegate = new InMemoryConversationStore();
        final AtomicInteger savePendingAttempts = new AtomicInteger();
        final AtomicInteger savePendingRefused = new AtomicInteger();
        final AtomicInteger savePendingRejectedByGuard = new AtomicInteger();
        final AtomicInteger clearPendingAttempts = new AtomicInteger();
        final AtomicInteger cancelAttempts = new AtomicInteger();
        final AtomicInteger dirtyWrites = new AtomicInteger();
        final AtomicInteger findCalls = new AtomicInteger();
        volatile Consumer<UUID> beforeSavePending = ignored -> { };

        @Override
        public StoreResult create(ConversationState initialState) {
            return delegate.create(initialState);
        }

        @Override
        public StoreResult find(UUID sessionId, Clock clock) {
            findCalls.incrementAndGet();
            return delegate.find(sessionId, clock);
        }

        @Override
        public StoreResult savePending(UUID sessionId, long expectedRevision, PendingIntent pendingIntent,
                PendingField pendingField, Instant nextExpiresAt, Clock clock) {
            savePendingAttempts.incrementAndGet();
            try {
                beforeSavePending.accept(sessionId);
            } catch (CancellationException stopped) {
                savePendingRejectedByGuard.incrementAndGet();
                savePendingRefused.incrementAndGet();
                throw stopped;
            }
            try {
                StoreResult result = delegate.savePending(
                        sessionId, expectedRevision, pendingIntent, pendingField, nextExpiresAt, clock);
                recordOutcome(result);
                return result;
            } catch (CancellationException rejected) {
                savePendingRejectedByGuard.incrementAndGet();
                savePendingRefused.incrementAndGet();
                throw rejected;
            }
        }

        @Override
        public StoreResult clearPending(UUID sessionId, long expectedRevision, Instant nextExpiresAt, Clock clock) {
            clearPendingAttempts.incrementAndGet();
            try {
                StoreResult result = delegate.clearPending(sessionId, expectedRevision, nextExpiresAt, clock);
                recordOutcome(result);
                return result;
            } catch (CancellationException rejected) {
                savePendingRejectedByGuard.incrementAndGet();
                savePendingRefused.incrementAndGet();
                throw rejected;
            }
        }

        @Override
        public StoreResult cancel(UUID sessionId, long expectedRevision, Clock clock) {
            cancelAttempts.incrementAndGet();
            return delegate.cancel(sessionId, expectedRevision, clock);
        }

        @Override
        public int clearExpired(Clock clock) {
            return delegate.clearExpired(clock);
        }

        private void recordOutcome(StoreResult result) {
            if (result.outcome() != StoreResult.Outcome.UPDATED) {
                savePendingRefused.incrementAndGet();
                return;
            }
            // 写入真的落地时再判断运行是否已被停止：这才是"脏写"。
            if (ConversationRunGuard.isCurrentRunStopped()) {
                dirtyWrites.incrementAndGet();
            }
        }
    }

    /** 记录遥测写入；只有已停止运行里的写入才算脏写。 */
    private static final class RecordingTelemetry implements TelemetryRecorder {
        final AtomicInteger writes = new AtomicInteger();
        final AtomicInteger dirtyWrites = new AtomicInteger();

        @Override
        public void record(Map<String, Object> fields) {
            writes.incrementAndGet();
            if (ConversationRunGuard.isCurrentRunStopped()) {
                dirtyWrites.incrementAndGet();
            }
        }
    }

    /** 可控证据检索器：闸门、定时阻塞、延迟以及"返回后迟到补写"探针。 */
    private static final class ControlledFinder implements ElectiveRetakeEvidenceFinder {
        final AtomicInteger invocations = new AtomicInteger();
        /** 每次 find 进入时计数，让用例确认"下游确实已经在跑"再触发断连/取消。 */
        final CountDownLatch entered = new CountDownLatch(1);
        final Map<CourseType, Block> blocks = new ConcurrentHashMap<>();
        /**
         * 按到达顺序发放的"逐流闸门"。
         *
         * <p>突发场景只有 2 个工作线程，若多条慢流共用一个闸门，放行前两条就会占满线程池，
         * 后面的流连 accepted 都写不出去。逐流闸门让用例能按"正常 → 取消 → 断连 → 超时"分批放行。</p>
         */
        final Map<CourseType, BlockingQueue<QueuedGate>> gateQueues = new ConcurrentHashMap<>();
        volatile RuntimeException failure;
        volatile Runnable afterBlock;

        void block(CourseType courseType, CountDownLatch latch, boolean ignoreInterrupts, long timedMillis) {
            blocks.put(courseType, new Block(latch, ignoreInterrupts, timedMillis));
        }

        void enqueue(CourseType courseType, CountDownLatch latch, boolean ignoreInterrupts) {
            gateQueues.computeIfAbsent(courseType, ignored -> new LinkedBlockingQueue<>())
                    .add(new QueuedGate(latch, ignoreInterrupts));
        }

        @Override
        public Optional<ElectiveRetakeEvidence> find(CourseType courseType) {
            invocations.incrementAndGet();
            entered.countDown();
            RuntimeException boom = failure;
            if (boom != null) {
                throw boom;
            }
            Block block = blocks.get(courseType);
            if (block != null) {
                block.await();
            }
            var queue = gateQueues.get(courseType);
            QueuedGate gate = queue == null ? null : queue.poll();
            if (gate != null) {
                gate.await(gate.ignoreInterrupts());
            }
            Runnable probe = afterBlock;
            if (probe != null) {
                afterBlock = null;
                probe.run();
            }
            return Optional.of(courseType == CourseType.PUBLIC_ELECTIVE ? PUBLIC_EVIDENCE : PROFESSIONAL_EVIDENCE);
        }

        private record QueuedGate(CountDownLatch latch, boolean ignoreInterrupts) {
            void await(boolean ignore) {
                if (ignore) {
                    awaitIgnoringInterrupts(latch);
                } else {
                    try {
                        latch.await();
                    } catch (InterruptedException interrupted) {
                        // 配合中断立即返回，交给上层守卫裁决。
                    }
                }
            }
        }

        private record Block(CountDownLatch latch, boolean ignoreInterrupts, long timedMillis) {
            void await() {
                if (timedMillis > 0) {
                    if (ignoreInterrupts) {
                        awaitIgnoringInterrupts(latch, timedMillis);
                    } else {
                        try {
                            latch.await(timedMillis, TimeUnit.MILLISECONDS);
                        } catch (InterruptedException interrupted) {
                            // 配合中断立即返回，交给上层守卫裁决。
                        }
                    }
                } else if (ignoreInterrupts) {
                    awaitIgnoringInterrupts(latch);
                } else {
                    try {
                        latch.await();
                    } catch (InterruptedException interrupted) {
                        // 同上。
                    }
                }
            }
        }
    }

    /** 场景 2/3/4 的迟到补写探针：返回后立刻尝试写，用来证明运行守卫拦住了脏写。 */
    private static void rememberProbe(Fixture fixture, UUID sessionId) {
        fixture.finder.afterBlock = () -> fixture.store.savePending(
                sessionId,
                0,
                PendingIntent.ELECTIVE_RETAKE_AFTER_FAILURE,
                PendingField.COURSE_TYPE,
                fixture.clock.instant().plus(SESSION_TTL),
                fixture.clock);
    }

    // ---------------------------------------------------------------- 内嵌 Tomcat

    private record StreamingSettings(long timeoutMillis, long heartbeatMillis, long sendTimeoutMillis,
            int workerThreads, int queueCapacity) {
    }

    // 刻意不加 @Configuration/@Component，避免被同在 com.zhku.knowledge.web 包下的应用测试误扫描；
    // 通过 SpringApplication(App.class) 显式作为轻量配置源加载 @Bean 与自动配置。
    @EnableAutoConfiguration(exclude = {
            DataSourceAutoConfiguration.class,
            SecurityAutoConfiguration.class,
            UserDetailsServiceAutoConfiguration.class
    })
    static class App {

        @Bean
        Clock clock(Fixture fixture) {
            return fixture.clock;
        }

        @Bean
        ConversationStore conversationStore(Fixture fixture) {
            return fixture.store;
        }

        @Bean
        LocalPreviewConversationFacade facade(Fixture fixture) {
            return fixture.facade;
        }

        @Bean
        ConversationStreamProcessor processor(Fixture fixture) {
            return fixture.processor();
        }

        @Bean(destroyMethod = "shutdown")
        ExecutorService streamingExecutor(Fixture fixture) {
            var settings = fixture.settings;
            return new ThreadPoolExecutor(
                    settings.workerThreads(),
                    settings.workerThreads(),
                    0,
                    TimeUnit.MILLISECONDS,
                    new ArrayBlockingQueue<>(settings.queueCapacity()),
                    Thread.ofPlatform().name("zhku-sse-", 0).factory(),
                    new ThreadPoolExecutor.AbortPolicy());
        }

        @Bean(destroyMethod = "close")
        SseConversationStreamer streamer(Fixture fixture, ConversationStreamProcessor processor,
                ExecutorService streamingExecutor) {
            var settings = fixture.settings;
            var streamer = new SseConversationStreamer(
                    processor,
                    streamingExecutor,
                    settings.timeoutMillis(),
                    settings.heartbeatMillis(),
                    settings.sendTimeoutMillis(),
                    (emitter, event) -> emitter.send(event),
                    fixture::observe);
            fixture.streamer = streamer;
            return streamer;
        }

        @Bean
        ZhkuLocalPreviewConversationController conversationController(
                LocalPreviewConversationFacade facade, SseConversationStreamer streamer) {
            return new ZhkuLocalPreviewConversationController(facade, providerOf(streamer));
        }

        @Bean
        WebMvcConfigurer streamingAsyncDispatchConfigurer() {
            return new WebMvcConfigurer() {
                @Override
                public void addInterceptors(InterceptorRegistry registry) {
                    registry.addInterceptor(SseConversationStreamer.asyncDispatchInterceptor())
                            .addPathPatterns("/zhku/local-preview/conversations/*/messages");
                }
            };
        }

        private static ObjectProvider<SseConversationStreamer> providerOf(SseConversationStreamer streamer) {
            return new ObjectProvider<>() {
                @Override
                public SseConversationStreamer getObject() {
                    return streamer;
                }

                @Override
                public SseConversationStreamer getObject(Object... arguments) {
                    return streamer;
                }
            };
        }
    }

    private static final class EmbeddedApp implements AutoCloseable {

        private final ConfigurableApplicationContext context;
        private final Fixture fixture;
        private final int port;
        private final HttpClient client;

        private EmbeddedApp(ConfigurableApplicationContext context, Fixture fixture, int port) {
            this.context = context;
            this.fixture = fixture;
            this.port = port;
            this.client = HttpClient.newBuilder()
                    .version(HttpClient.Version.HTTP_1_1)
                    .connectTimeout(Duration.ofSeconds(2))
                    .followRedirects(HttpClient.Redirect.NEVER)
                    .build();
        }

        static EmbeddedApp start(Fixture fixture, StreamingSettings settings) {
            fixture.settings = settings;
            var properties = new HashMap<String, Object>();
            properties.put("server.port", "0");
            properties.put("server.address", "127.0.0.1");
            properties.put("spring.main.banner-mode", "off");
            properties.put("spring.main.allow-bean-definition-overriding", "true");
            // 显式指向不存在的可选配置，避免误加载仓库里的 application*.yml（含数据库/模型开关）。
            properties.put("spring.config.location", "optional:classpath:/http-fixture-no-config.yml");
            properties.put("spring.main.log-startup-info", "false");
            var application = new SpringApplication(App.class);
            application.setDefaultProperties(properties);
            application.addInitializers(ctx -> ctx.getBeanFactory().registerSingleton("zhkuSseFixture", fixture));
            var context = application.run();
            int port = ((ServletWebServerApplicationContext) context).getWebServer().getPort();
            return new EmbeddedApp(context, fixture, port);
        }

        int port() {
            return port;
        }

        UUID createSession() throws Exception {
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port
                            + "/zhku/local-preview/conversations"))
                    .timeout(Duration.ofSeconds(5))
                    .POST(HttpRequest.BodyPublishers.noBody())
                    .build();
            var response = client.send(request, HttpResponse.BodyHandlers.ofString());
            assertThat(response.statusCode()).isEqualTo(200);
            return UUID.fromString(JSON.readTree(response.body()).path("sessionId").asText());
        }

        HttpRequest streamRequest(UUID sessionId, String message) throws Exception {
            return HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port
                            + "/zhku/local-preview/conversations/" + sessionId + "/messages"))
                    .header("Accept", "text/event-stream")
                    .header("Content-Type", "application/json")
                    .POST(HttpRequest.BodyPublishers.ofString(
                            JSON.writeValueAsString(Map.of("message", message)),
                            StandardCharsets.UTF_8))
                    .build();
        }

        Exchange openStream(UUID sessionId, String message) throws Exception {
            var response = client.send(streamRequest(sessionId, message),
                    HttpResponse.BodyHandlers.ofInputStream());
            assertThat(response.statusCode()).isEqualTo(200);
            assertThat(response.headers().firstValue("Content-Type").orElse(""))
                    .startsWith("text/event-stream");
            return new Exchange(response.body());
        }

        HttpResponse<String> cancel(UUID sessionId) throws Exception {
            var request = HttpRequest.newBuilder(URI.create("http://127.0.0.1:" + port
                            + "/zhku/local-preview/conversations/" + sessionId + "/cancel"))
                    .timeout(Duration.ofSeconds(5))
                    .POST(HttpRequest.BodyPublishers.noBody())
                    .build();
            return client.send(request, HttpResponse.BodyHandlers.ofString());
        }

        StreamRunOutcome awaitOutcome(UUID sessionId, long millis) throws InterruptedException {
            long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
            while (System.nanoTime() < deadline) {
                List<StreamRunOutcome> list = fixture.outcomes.get(sessionId);
                if (list != null && !list.isEmpty()) {
                    return list.get(0);
                }
                Thread.sleep(10);
            }
            throw new AssertionError("等待流终态超时：" + sessionId);
        }

        int outcomeCount() {
            return fixture.outcomes.values().stream().mapToInt(List::size).sum();
        }

        int activeStreamCount() {
            return fixture.streamer.activeStreamCount();
        }

        @Override
        public void close() {
            context.close();
        }
    }

    // ---------------------------------------------------------------- SSE 读取

    private record Frame(String event, String data, long nanos) {
    }

    private static final class Exchange implements AutoCloseable {

        private final InputStream body;
        private final BlockingQueue<Frame> frames = new LinkedBlockingQueue<>();
        private final CountDownLatch eof = new CountDownLatch(1);

        Exchange(InputStream body) {
            this.body = body;
            Thread.ofVirtual().name("sse-http-reader").start(() -> pump(body, frames, eof));
        }

        Frame next(long millis) throws InterruptedException {
            Frame frame = frames.poll(millis, TimeUnit.MILLISECONDS);
            if (frame == null) {
                throw new AssertionError("等待 SSE 事件超时（" + millis + "ms）");
            }
            return frame;
        }

        void awaitEof(long millis) throws InterruptedException {
            assertThat(eof.await(millis, TimeUnit.MILLISECONDS)).as("SSE 连接应在预算内关闭").isTrue();
        }

        @Override
        public void close() {
            try {
                body.close();
            } catch (IOException ignored) {
                // 已关闭或已断开的读取流无需再次处理。
            }
        }
    }

    /** 裸 Socket 通道：用于制造真实 TCP 中断（RST），验证服务端断连探测。 */
    private static final class RawStream implements AutoCloseable {

        private final Socket socket;
        private final InputStream in;
        private final StringBuilder received = new StringBuilder();

        private RawStream(Socket socket) throws IOException {
            this.socket = socket;
            this.in = socket.getInputStream();
        }

        static RawStream open(int port, UUID sessionId, String message) throws Exception {
            var socket = new Socket();
            socket.connect(new InetSocketAddress("127.0.0.1", port), 2_000);
            socket.setSoTimeout(5_000);
            byte[] payload = JSON.writeValueAsString(Map.of("message", message))
                    .getBytes(StandardCharsets.UTF_8);
            String head = "POST /zhku/local-preview/conversations/" + sessionId + "/messages HTTP/1.1\r\n"
                    + "Host: 127.0.0.1:" + port + "\r\n"
                    + "Accept: text/event-stream\r\n"
                    + "Content-Type: application/json\r\n"
                    + "Content-Length: " + payload.length + "\r\n"
                    + "\r\n";
            var out = socket.getOutputStream();
            out.write(head.getBytes(StandardCharsets.UTF_8));
            out.write(payload);
            out.flush();
            return new RawStream(socket);
        }

        void awaitAccepted(long millis) throws IOException {
            socket.setSoTimeout((int) millis);
            byte[] buffer = new byte[512];
            while (!received.toString().contains("event:accepted")) {
                int read = in.read(buffer);
                if (read < 0) {
                    throw new AssertionError("连接在 accepted 之前被关闭");
                }
                received.append(new String(buffer, 0, read, StandardCharsets.UTF_8));
            }
        }

        /** RST（SO_LINGER=0）而非优雅 FIN，模拟浏览器崩溃/断网这类突发中断。 */
        void abort() throws IOException {
            socket.setSoLinger(true, 0);
            socket.close();
        }

        @Override
        public void close() throws IOException {
            socket.close();
        }
    }

    private static void pump(InputStream body, BlockingQueue<Frame> frames, CountDownLatch eof) {
        try (var reader = new BufferedReader(new InputStreamReader(body, StandardCharsets.UTF_8))) {
            String name = null;
            StringBuilder data = null;
            String line;
            while ((line = reader.readLine()) != null) {
                if (line.isEmpty()) {
                    if (name != null) {
                        frames.offer(new Frame(name, data == null ? "" : data.toString(), System.nanoTime()));
                    }
                    name = null;
                    data = null;
                    continue;
                }
                if (line.startsWith("event:")) {
                    name = line.substring("event:".length()).strip();
                } else if (line.startsWith("data:")) {
                    if (data == null) {
                        data = new StringBuilder();
                    }
                    data.append(line.substring("data:".length()).stripLeading());
                }
            }
        } catch (IOException ignored) {
            // 主动关闭或断连都会走到这里，EOF 由锁存器统一表达。
        } finally {
            eof.countDown();
        }
    }

    // ---------------------------------------------------------------- 工具

    /**
     * 断连后等待心跳静默：心跳会周期性读取快照（{@code find}），停止请求后该循环退出，
     * 因此"静默"即为服务端已感知并受理断连的可观测信号。
     */
    private static long awaitHeartbeatSilence(Fixture fixture, long sinceNanos, long budgetMillis)
            throws InterruptedException {
        long deadline = sinceNanos + TimeUnit.MILLISECONDS.toNanos(budgetMillis);
        int lastCalls = fixture.store.findCalls.get();
        long quietSince = System.nanoTime();
        while (System.nanoTime() < deadline) {
            int current = fixture.store.findCalls.get();
            if (current != lastCalls) {
                lastCalls = current;
                quietSince = System.nanoTime();
            } else if (System.nanoTime() - quietSince > TimeUnit.MILLISECONDS.toNanos(300)) {
                return (System.nanoTime() - sinceNanos) / 1_000_000L;
            }
            Thread.sleep(20);
        }
        return (System.nanoTime() - sinceNanos) / 1_000_000L;
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            throw new CancellationException("会话运行已停止，拒绝写入");
        }
    }

    private static void awaitIgnoringInterrupts(CountDownLatch latch) {
        for (;;) {
            try {
                latch.await();
                return;
            } catch (InterruptedException ignored) {
                // 模拟不响应中断的下游。
            }
        }
    }

    private static void awaitIgnoringInterrupts(CountDownLatch latch, long millis) {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(millis);
        for (;;) {
            long remaining = deadline - System.nanoTime();
            if (remaining <= 0) {
                return;
            }
            try {
                if (!latch.await(remaining, TimeUnit.NANOSECONDS)) {
                    return;
                }
                return;
            } catch (InterruptedException ignored) {
                // 同上。
            }
        }
    }
}
