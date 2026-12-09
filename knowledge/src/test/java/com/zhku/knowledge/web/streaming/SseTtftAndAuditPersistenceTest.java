package com.zhku.knowledge.web.streaming;

import com.zhku.agent.agent.runtime.AgentRunState;
import com.zhku.agent.agent.runtime.AgentStopReason;
import com.zhku.knowledge.conversation.InMemoryConversationStore;
import com.zhku.knowledge.conversation.elective.ElectiveRetakeReplyType;
import com.zhku.knowledge.routing.AnswerRoute;
import com.zhku.knowledge.telemetry.TelemetryRecorder;
import com.zhku.knowledge.web.LocalPreviewAnswerChain;
import com.zhku.knowledge.web.LocalPreviewConversationFacade;
import com.zhku.knowledge.web.ZhkuLocalPreviewConfiguration;
import com.zhku.knowledge.web.ZhkuLocalPreviewConversationController;
import com.zhku.knowledge.web.streaming.SseStreamAuditRepository.AuditEvent;
import java.time.Clock;
import java.time.Duration;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.Executor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.Timeout;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.http.MediaType;
import org.springframework.jdbc.datasource.DriverManagerDataSource;
import org.springframework.jdbc.datasource.init.ResourceDatabasePopulator;
import org.springframework.core.io.ClassPathResource;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.MvcResult;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * Step 3 SSE 首响应时间与传输审计持久化离线验收。
 *
 * <p>使用 H2 PostgreSQL 模式真实执行 {@code V31__add_ttft_ms_and_sse_stream_audit.sql}，
 * 经 {@link JdbcSseStreamAuditRepository} 回读，确保：
 * <ul>
 *   <li>成功流在答案首帧之后写入非空 {@code ttft_ms}，且 {@code ttft <= total_duration}；</li>
 *   <li>失败或取消在答案帧之前收尾时 {@code ttft_ms} 必须保持 NULL，不能用 0 冒充已采集；</li>
 *   <li>{@code X-Trace-Id} 由控制器透传或生成，并原样落到审计记录。</li>
 * </ul>
 */
@Timeout(120)
class SseTtftAndAuditPersistenceTest {

    private static final String MESSAGE = "公共选修课";
    private static final Duration SESSION_TTL = Duration.ofMinutes(10);

    private final Clock clock = Clock.systemUTC();
    private final InMemoryConversationStore store = new InMemoryConversationStore();
    private final LocalPreviewAnswerChain chain = mock(LocalPreviewAnswerChain.class);
    private final TelemetryRecorder telemetry = mock(TelemetryRecorder.class);
    private final LocalPreviewConversationFacade facade =
            new LocalPreviewConversationFacade(store, chain, clock, SESSION_TTL, null, null, telemetry);
    private final ConversationStreamProcessor processor =
            new ConversationStreamProcessor(facade, store, clock);
    private final Executor async = command -> Thread.ofVirtual().start(command);
    private final List<Frame> frames = new CopyOnWriteArrayList<>();
    private final CompletableFuture<SseConversationStreamer.StreamRunOutcome> outcome =
            new CompletableFuture<>();

    private DriverManagerDataSource dataSource;
    private JdbcSseStreamAuditRepository auditRepository;

    @BeforeEach
    void setUp() {
        String dbName = "zhku_step3_sse_" + UUID.randomUUID().toString().replace("-", "");
        dataSource = new DriverManagerDataSource(
                "jdbc:h2:mem:" + dbName
                        + ";MODE=PostgreSQL;DATABASE_TO_LOWER=TRUE;DEFAULT_NULL_ORDERING=HIGH;DB_CLOSE_DELAY=-1",
                "sa", "");
        new ResourceDatabasePopulator(
                new ClassPathResource("db/migration/V24__create_rule_agent_task_reliability_tables.sql"),
                new ClassPathResource("db/migration/V31__add_ttft_ms_and_sse_stream_audit.sql"))
                .execute(dataSource);
        auditRepository = new JdbcSseStreamAuditRepository(dataSource);
    }

    // ------------------------------------------------------------------ 1

    @Test
    void successfulStreamPersistsTtftAfterDelayedAnswerAndKeepsTerminalCompleted() throws Exception {
        when(chain.reply(sessionId(), MESSAGE)).thenAnswer(call -> {
            sleepQuietly(40L);
            return reply();
        });
        String traceId = "trace-sse-success-0001";

        try (var streamer = new SseConversationStreamer(
                processor, async, 10_000, 10_000, 1_000,
                (emitter, event) -> frames.add(frame(event)), outcome::complete, auditRepository)) {
            streamer.stream(sessionId(), MESSAGE, traceId);
            var ended = outcome.get(5, TimeUnit.SECONDS);
            assertThat(ended.finalState()).isEqualTo(AgentRunState.SUCCEEDED);
            assertThat(ended.stopReason()).isEqualTo(AgentStopReason.NONE);
            assertThat(ended.cleanupCount()).isEqualTo(1);
        }
        assertThat(frames).extracting(Frame::name).contains("accepted", "reply", "complete");

        AuditEvent event = awaitAudit(traceId);
        assertThat(event.traceId()).isEqualTo(traceId);
        assertThat(event.conversationId()).isEqualTo(sessionId().toString());
        assertThat(event.firstEventMs()).as("accepted 首帧时间必须已采集").isNotNull().isGreaterThanOrEqualTo(0L);
        assertThat(event.ttftMs())
                .as("答案首帧之前的受控 40ms 延迟必须体现在 TTFT")
                .isNotNull()
                .isGreaterThanOrEqualTo(20L);
        assertThat(event.ttftMs()).isLessThanOrEqualTo(event.totalDurationMs());
        assertThat(event.totalDurationMs()).isGreaterThanOrEqualTo(0L);
        assertThat(event.terminalStatus()).isEqualTo("COMPLETED");
    }

    // ------------------------------------------------------------------ 2

    @Test
    void failureBeforeAnswerKeepsTtftNullAndReportsFailedTerminalStatus() throws Exception {
        when(chain.reply(sessionId(), MESSAGE)).thenThrow(new IllegalStateException("下游失败"));
        String traceId = "trace-sse-failure-0001";

        try (var streamer = new SseConversationStreamer(
                processor, async, 10_000, 10_000, 1_000,
                (emitter, event) -> frames.add(frame(event)), outcome::complete, auditRepository)) {
            streamer.stream(sessionId(), MESSAGE, traceId);
            var ended = outcome.get(5, TimeUnit.SECONDS);
            assertThat(ended.finalState()).isEqualTo(AgentRunState.FAILED);
            assertThat(ended.stopReason()).isEqualTo(AgentStopReason.NONE);
        }

        AuditEvent event = awaitAudit(traceId);
        assertThat(event.ttftMs()).as("没有答案帧时 TTFT 必须为 NULL").isNull();
        assertThat(event.firstEventMs()).isNotNull().isGreaterThanOrEqualTo(0L);
        assertThat(event.totalDurationMs()).isGreaterThanOrEqualTo(0L);
        assertThat(event.terminalStatus()).isEqualTo("FAILED");
    }

    @Test
    void cancelBeforeAnswerKeepsTtftNullAndReportsUserRequestTerminalStatus() throws Exception {
        CountDownLatch entered = new CountDownLatch(1);
        CountDownLatch release = new CountDownLatch(1);
        when(chain.reply(sessionId(), MESSAGE)).thenAnswer(call -> {
            entered.countDown();
            awaitIgnoringInterrupts(release);
            return reply();
        });
        String traceId = "trace-sse-cancel-0001";

        try (var streamer = new SseConversationStreamer(
                processor, async, 10_000, 10_000, 1_000,
                (emitter, event) -> frames.add(frame(event)), outcome::complete, auditRepository)) {
            streamer.stream(sessionId(), MESSAGE, traceId);
            assertThat(entered.await(5, TimeUnit.SECONDS)).isTrue();
            assertThat(streamer.cancelSession(sessionId(), AgentStopReason.USER_REQUEST)).isTrue();
            release.countDown();
            var ended = outcome.get(5, TimeUnit.SECONDS);
            assertThat(ended.finalState()).isEqualTo(AgentRunState.CANCELLED);
            assertThat(ended.stopReason()).isEqualTo(AgentStopReason.USER_REQUEST);
        } finally {
            release.countDown();
        }

        AuditEvent event = awaitAudit(traceId);
        assertThat(event.ttftMs()).as("取消早于答案帧时 TTFT 必须为 NULL").isNull();
        assertThat(event.totalDurationMs()).isGreaterThanOrEqualTo(0L);
        assertThat(event.terminalStatus()).isEqualTo("USER_REQUEST");
    }

    // ------------------------------------------------------------------ 3

    @Test
    void controllerPropagatesClientTraceIdAndGeneratesOneWhenMissingThenPersistsExactTrace() throws Exception {
        when(chain.reply(any(), any())).thenAnswer(call -> reply());
        try (var streamer = new SseConversationStreamer(
                processor, Runnable::run, 5_000, 10_000, 1_000,
                (emitter, event) -> emitter.send(event), null, auditRepository)) {
            MockMvc mockMvc = MockMvcBuilders.standaloneSetup(controller(streamer)).build();

            UUID withHeaderSession = facade.createConversation().sessionId();
            String incomingTrace = "client-trace-step3-0001";
            MvcResult withHeader = mockMvc.perform(post(
                            "/zhku/local-preview/conversations/{sessionId}/messages", withHeaderSession)
                            .header("X-Trace-Id", incomingTrace)
                            .accept(MediaType.TEXT_EVENT_STREAM)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"message\":\"" + MESSAGE + "\"}"))
                    .andExpect(status().isOk())
                    .andReturn();
            assertThat(withHeader.getResponse().getHeader("X-Trace-Id")).isEqualTo(incomingTrace);
            assertThat(withHeader.getResponse().getContentAsString())
                    .contains("event:accepted", "event:reply", "event:complete");

            AuditEvent propagated = awaitAudit(incomingTrace);
            assertThat(propagated.conversationId()).isEqualTo(withHeaderSession.toString());
            assertThat(propagated.traceId()).isEqualTo(incomingTrace);

            UUID generatedSession = facade.createConversation().sessionId();
            MvcResult generated = mockMvc.perform(post(
                            "/zhku/local-preview/conversations/{sessionId}/messages", generatedSession)
                            .accept(MediaType.TEXT_EVENT_STREAM)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"message\":\"" + MESSAGE + "\"}"))
                    .andExpect(status().isOk())
                    .andReturn();
            String generatedTrace = generated.getResponse().getHeader("X-Trace-Id");
            assertThat(generatedTrace).as("缺失请求头时服务端必须回写生成的 X-Trace-Id").isNotBlank();
            assertThat(generatedTrace).matches("^[A-Za-z0-9._-]{8,64}$");

            AuditEvent generatedAudit = awaitAudit(generatedTrace);
            assertThat(generatedAudit.conversationId()).isEqualTo(generatedSession.toString());

            UUID malformedSession = facade.createConversation().sessionId();
            MvcResult malformed = mockMvc.perform(post(
                            "/zhku/local-preview/conversations/{sessionId}/messages", malformedSession)
                            .header("X-Trace-Id", "bad trace with space")
                            .accept(MediaType.TEXT_EVENT_STREAM)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"message\":\"" + MESSAGE + "\"}"))
                    .andExpect(status().isOk())
                    .andReturn();
            String sanitizedTrace = malformed.getResponse().getHeader("X-Trace-Id");
            assertThat(sanitizedTrace)
                    .isNotEqualTo("bad trace with space")
                    .matches("^[A-Za-z0-9._-]{8,64}$");
            assertThat(awaitAudit(sanitizedTrace).conversationId()).isEqualTo(malformedSession.toString());
        }
    }

    @Test
    void localPreviewDatabaseWiringPersistsAuditAndBoundedQueueDrainsAllBurstsOnClose() throws Exception {
        when(chain.reply(any(), any())).thenAnswer(call -> reply());

        // 1) 验证标准本地预览配置在没有全局 DataSource bean 时能通过 LocalPreviewDatabase 接线审计仓储。
        var streamingConfig = new ZhkuLocalPreviewStreamingConfiguration();
        var executor = streamingConfig.zhkuLocalPreviewStreamingExecutor(2, 16);
        try (var wiredStreamer = streamingConfig.zhkuLocalPreviewConversationStreamer(
                processor,
                executor,
                emptyProvider(),
                providerOf(new ZhkuLocalPreviewConfiguration.LocalPreviewDatabase(dataSource)),
                emptyProvider(),
                5_000L, 10_000L, 1_000L)) {
            UUID localSession = facade.createConversation().sessionId();
            String localTrace = "trace-local-preview-wired";
            MockMvc mockMvc = MockMvcBuilders.standaloneSetup(controller(wiredStreamer))
                    .addInterceptors(SseConversationStreamer.asyncDispatchInterceptor())
                    .build();
            mockMvc.perform(post("/zhku/local-preview/conversations/{sessionId}/messages", localSession)
                            .header("X-Trace-Id", localTrace)
                            .accept(MediaType.TEXT_EVENT_STREAM)
                            .contentType(MediaType.APPLICATION_JSON)
                            .content("{\"message\":\"" + MESSAGE + "\"}"))
                    .andExpect(status().isOk());
            AuditEvent persisted = awaitAudit(localTrace);
            assertThat(persisted.conversationId()).isEqualTo(localSession.toString());
            assertThat(persisted.terminalStatus()).isEqualTo("COMPLETED");
        } finally {
            executor.shutdownNow();
        }

        // 2) 验证 4 个并发写入阻塞期间第 5 条不会丢弃，且 close() 会在返回前限时排空队列。
        CountDownLatch fourInFlight = new CountDownLatch(4);
        CountDownLatch releaseWrites = new CountDownLatch(1);
        AtomicInteger writes = new AtomicInteger();
        SseStreamAuditRepository blockingRepo = new SseStreamAuditRepository() {
            @Override
            public void append(AuditEvent event) {
                if (writes.incrementAndGet() <= 4) {
                    fourInFlight.countDown();
                    awaitIgnoringInterrupts(releaseWrites);
                }
                auditRepository.append(event);
            }

            @Override
            public List<AuditEvent> listByTraceId(String traceId) {
                return auditRepository.listByTraceId(traceId);
            }
        };

        List<String> burstTraces = List.of(
                "trace-drain-01", "trace-drain-02", "trace-drain-03", "trace-drain-04", "trace-drain-05");
        var streamer = new SseConversationStreamer(
                processor, async, 5_000, 10_000, 1_000,
                (emitter, event) -> frames.add(frame(event)), null, blockingRepo);
        try {
            for (String burstTrace : burstTraces) {
                streamer.stream(facade.createConversation().sessionId(), MESSAGE, burstTrace);
            }
            assertThat(fourInFlight.await(5, TimeUnit.SECONDS)).isTrue();
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
            while (streamer.activeStreamCount() > 0 && System.nanoTime() < deadline) {
                Thread.sleep(10L);
            }
            assertThat(streamer.activeStreamCount()).isZero();
            releaseWrites.countDown();
            streamer.close();

            assertThat(streamer.droppedAuditCount()).isZero();
            for (String burstTrace : burstTraces) {
                assertThat(auditRepository.listByTraceId(burstTrace))
                        .as("排空关闭后每条审计都必须已完整落库: %s", burstTrace)
                        .hasSize(1);
            }
        } finally {
            releaseWrites.countDown();
            streamer.close();
        }
    }

    // ------------------------------------------------------------------ harness

    private static <T> ObjectProvider<T> emptyProvider() {
        return providerOf(null);
    }

    private static <T> ObjectProvider<T> providerOf(T instance) {
        return new ObjectProvider<>() {
            @Override
            public T getObject() {
                if (instance == null) {
                    throw new IllegalStateException("empty");
                }
                return instance;
            }

            @Override
            public T getObject(Object... arguments) {
                return getObject();
            }

            @Override
            public T getIfAvailable() {
                return instance;
            }
        };
    }

    private UUID sessionId() {
        return currentSessionId;
    }

    private final UUID currentSessionId = facade.createConversation().sessionId();

    private ZhkuLocalPreviewConversationController controller(SseConversationStreamer streamer) {
        ObjectProvider<SseConversationStreamer> provider = new ObjectProvider<>() {
            @Override
            public SseConversationStreamer getObject() {
                return streamer;
            }

            @Override
            public SseConversationStreamer getObject(Object... arguments) {
                return streamer;
            }
        };
        return new ZhkuLocalPreviewConversationController(facade, provider);
    }

    private AuditEvent awaitAudit(String traceId) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5);
        while (System.nanoTime() < deadline) {
            List<AuditEvent> events = auditRepository.listByTraceId(traceId);
            if (!events.isEmpty()) {
                return events.getLast();
            }
            Thread.sleep(10L);
        }
        throw new AssertionError("5 秒内未观察到 trace_id=" + traceId + " 的 SSE 审计记录");
    }

    private static Frame frame(SseEmitter.SseEventBuilder event) {
        var data = event.build().iterator();
        String name = data.next().getData().toString().lines().findFirst().orElseThrow()
                .substring("event:".length());
        return new Frame(name, (ConversationStreamEvent) data.next().getData());
    }

    private static LocalPreviewAnswerChain.RoutedReply reply() {
        return new LocalPreviewAnswerChain.RoutedReply(ElectiveRetakeReplyType.ANSWER, "回复", null,
                AnswerRoute.HIGH_RISK_RULE, false, List.of(), List.of());
    }

    private static void sleepQuietly(long millis) {
        try {
            Thread.sleep(millis);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }

    private static void awaitIgnoringInterrupts(CountDownLatch latch) {
        for (;;) {
            try {
                latch.await();
                return;
            } catch (InterruptedException ignored) {
                // 模拟吞掉中断的下游：取消必须依赖发送/收尾路径而不是协作式中断。
            }
        }
    }

    private record Frame(String name, ConversationStreamEvent payload) {
    }
}
