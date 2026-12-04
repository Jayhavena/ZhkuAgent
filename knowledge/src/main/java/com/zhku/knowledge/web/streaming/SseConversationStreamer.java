package com.zhku.knowledge.web.streaming;

import com.zhku.agent.agent.runtime.AgentRunContext;
import com.zhku.agent.agent.runtime.AgentRunState;
import com.zhku.agent.agent.runtime.AgentRunTask;
import com.zhku.agent.agent.runtime.AgentStopReason;
import com.zhku.knowledge.conversation.ConversationRunGuard;
import com.zhku.knowledge.ruleagent.RuleAgentTraceContext;
import jakarta.servlet.DispatcherType;
import jakarta.servlet.http.HttpServletRequest;
import jakarta.servlet.http.HttpServletResponse;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.web.context.request.RequestContextHolder;
import org.springframework.web.context.request.ServletRequestAttributes;
import org.springframework.web.servlet.AsyncHandlerInterceptor;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;

import java.io.IOException;
import java.time.Instant;
import java.util.Objects;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.Executor;
import java.util.concurrent.FutureTask;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import java.util.concurrent.atomic.AtomicReference;
import java.util.concurrent.locks.Condition;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.Consumer;
import java.util.function.Supplier;

/** Spring MVC SSE 适配器，统一管理作答、心跳和传输的生命周期。 */
public final class SseConversationStreamer implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(SseConversationStreamer.class);
    public static final long DEFAULT_HEARTBEAT_INTERVAL_MILLIS = 10_000L;
    public static final long DEFAULT_SEND_TIMEOUT_MILLIS = 5_000L;
    private static final String ASYNC_DISPATCH_GATE_ATTRIBUTE =
            SseConversationStreamer.class.getName() + ".ASYNC_DISPATCH_GATE";

    private final ConversationStreamProcessor processor;
    private final Executor executor;
    private final long timeoutMillis;
    private final long heartbeatIntervalMillis;
    private final long sendTimeoutMillis;
    private final EventSender eventSender;
    private final Consumer<StreamRunOutcome> runObserver;
    private final SseStreamAuditRepository auditRepository;
    private final ThreadPoolExecutor auditExecutor;
    private final AtomicLong droppedAuditCount = new AtomicLong();
    private final ScheduledThreadPoolExecutor watchdogScheduler;
    private final ConcurrentHashMap<UUID, Set<StreamHandle>> activeStreams = new ConcurrentHashMap<>();
    private final Object lifecycleLock = new Object();
    private boolean closed;

    public SseConversationStreamer(ConversationStreamProcessor processor, Executor executor, long timeoutMillis) {
        this(processor, executor, timeoutMillis, DEFAULT_HEARTBEAT_INTERVAL_MILLIS, DEFAULT_SEND_TIMEOUT_MILLIS);
    }

    public SseConversationStreamer(ConversationStreamProcessor processor, Executor executor, long timeoutMillis,
            long heartbeatIntervalMillis, long sendTimeoutMillis) {
        this(processor, executor, timeoutMillis, heartbeatIntervalMillis, sendTimeoutMillis, null);
    }

    public SseConversationStreamer(ConversationStreamProcessor processor, Executor executor, long timeoutMillis,
            long heartbeatIntervalMillis, long sendTimeoutMillis, SseStreamAuditRepository auditRepository) {
        this(processor, executor, timeoutMillis, heartbeatIntervalMillis, sendTimeoutMillis,
                SseEmitter::send, null, auditRepository);
    }

    SseConversationStreamer(ConversationStreamProcessor processor, Executor executor, long timeoutMillis,
            long heartbeatIntervalMillis, long sendTimeoutMillis, EventSender eventSender,
            Consumer<StreamRunOutcome> runObserver) {
        this(processor, executor, timeoutMillis, heartbeatIntervalMillis, sendTimeoutMillis,
                eventSender, runObserver, null);
    }

    SseConversationStreamer(ConversationStreamProcessor processor, Executor executor, long timeoutMillis,
            long heartbeatIntervalMillis, long sendTimeoutMillis, EventSender eventSender,
            Consumer<StreamRunOutcome> runObserver, SseStreamAuditRepository auditRepository) {
        this.processor = Objects.requireNonNull(processor, "会话流处理器不能为空");
        this.executor = Objects.requireNonNull(executor, "流式执行器不能为空");
        this.eventSender = Objects.requireNonNull(eventSender, "事件发送器不能为空");
        if (timeoutMillis <= 0 || heartbeatIntervalMillis <= 0 || sendTimeoutMillis <= 0) {
            throw new IllegalArgumentException("流式超时、心跳间隔和发送超时必须为正数");
        }
        this.timeoutMillis = timeoutMillis;
        this.heartbeatIntervalMillis = heartbeatIntervalMillis;
        this.sendTimeoutMillis = sendTimeoutMillis;
        this.runObserver = runObserver;
        this.auditRepository = auditRepository;
        if (auditRepository == null) {
            this.auditExecutor = null;
        } else {
            this.auditExecutor = new ThreadPoolExecutor(
                    4,
                    4,
                    30L,
                    TimeUnit.SECONDS,
                    new ArrayBlockingQueue<>(64),
                    Thread.ofPlatform().daemon().name("zhku-sse-audit-", 0).factory(),
                    new ThreadPoolExecutor.AbortPolicy()
            );
            // 保持核心数与并发上限一致，才能让 4 路并发写作满后再进队列；同时允许空闲核心线程按 keepAlive 回收。
            this.auditExecutor.allowCoreThreadTimeOut(true);
        }
        watchdogScheduler = new ScheduledThreadPoolExecutor(1,
                Thread.ofPlatform().daemon().name("zhku-sse-watchdog").factory());
        watchdogScheduler.setRemoveOnCancelPolicy(true);
    }

    public SseEmitter stream(UUID sessionId, String message) {
        return stream(sessionId, message, RuleAgentTraceContext.currentOrGenerate());
    }

    public SseEmitter stream(UUID sessionId, String message, String traceId) {
        long started = System.nanoTime();
        StreamHandle handle;
        Runnable task;
        AsyncDispatchGate dispatchGate = currentAsyncDispatchGate();
        synchronized (lifecycleLock) {
            if (closed) {
                throw new IllegalStateException("会话流服务已关闭");
            }
            // 给应用层超时事件留出发送窗口，Servlet 超时只作为外层兜底。
            SseEmitter emitter = new SseEmitter(saturatingAdd(timeoutMillis, 1_000L));
            handle = new StreamHandle(Objects.requireNonNull(sessionId), AgentRunContext.create(message), emitter,
                    Thread.currentThread(), dispatchGate, RuleAgentTraceContext.resolveOrGenerate(traceId), started);
            task = AgentRunTask.create(handle.context, () -> runStream(handle, message));
            emitter.onCompletion(() -> transportEnded(handle, AgentStopReason.CLIENT_DISCONNECTED));
            emitter.onTimeout(() -> transportEnded(handle, AgentStopReason.SSE_TIMEOUT));
            emitter.onError(error -> transportEnded(handle, AgentStopReason.CLIENT_DISCONNECTED));
            activeStreams.compute(sessionId, (id, streams) -> {
                Set<StreamHandle> current = streams == null ? ConcurrentHashMap.newKeySet() : streams;
                current.add(handle);
                return current;
            });
            if (dispatchGate != null) {
                dispatchGate.attachAbort(() ->
                        markTransportBrokenAndStop(handle, AgentStopReason.SEND_FAILURE, "SSE_TRANSPORT_CLOSED"));
            }
            handle.heartbeat = watchdogScheduler.scheduleAtFixedRate(() -> dispatchHeartbeat(handle),
                    heartbeatIntervalMillis, heartbeatIntervalMillis, TimeUnit.MILLISECONDS);
            handle.deadline = watchdogScheduler.schedule(() -> {
                // complete 已写出后不再标记停止，避免竞态触发多余 error 帧。
                if (!handle.framesCompleted.get()) {
                    handle.context.requestStop(AgentStopReason.SSE_TIMEOUT);
                    handle.signalDispatch();
                }
            }, timeoutMillis, TimeUnit.MILLISECONDS);
        }

        // 同步执行器可能在 execute 返回前完成，回调和定时器必须已经登记。
        try {
            executor.execute(task);
        } catch (RejectedExecutionException | Error failure) {
            handle.context.finish(AgentRunState.FAILED);
            handle.signalDispatch();
            finishStream(handle);
            throw failure;
        }
        return handle.emitter;
    }

    private void runStream(StreamHandle handle, String message) {
        AgentRunContext context = handle.context;
        boolean succeeded = false;
        try (var ignored = ConversationRunGuard.bind(context);
             var ignoredTrace = RuleAgentTraceContext.bind(handle.traceId)) {
            if (context.start() && handle.awaitDispatch()) {
                processor.process(handle.sessionId, message,
                        (name, payload) -> writeFrame(handle, name, payload), context);
                succeeded = true;
            }
        } catch (Exception failure) {
            // 作答错误只在可写连接上通过固定事件对外表达，避免泄露下游异常。
        } finally {
            Thread.interrupted();
            boolean completed = handle.framesCompleted.get();
            boolean attemptedError = !completed && (!succeeded || context.isStopRequested());
            try {
                if (attemptedError) {
                    sendErrorEvent(handle);
                }
            } finally {
                Thread.interrupted();
                if (completed) {
                    // complete 已交付给客户端：禁止后续补发 error 帧，仅收敛上下文终态。
                    if (!context.finishUnlessStopped(AgentRunState.SUCCEEDED)) {
                        context.finish(AgentRunState.CANCELLED);
                    }
                } else {
                    boolean stoppedDuringTeardown =
                            !context.finishUnlessStopped(succeeded ? AgentRunState.SUCCEEDED : AgentRunState.FAILED);
                    if (stoppedDuringTeardown) {
                        context.finish(AgentRunState.CANCELLED);
                    }
                    try {
                        if (stoppedDuringTeardown && !attemptedError && !handle.framesCompleted.get()) {
                            sendErrorEvent(handle);
                        }
                    } finally {
                        Thread.interrupted();
                    }
                }
                finishStream(handle);
            }
        }
    }

    private void sendErrorEvent(StreamHandle handle) {
        if (!handle.canSendToEmitter()) {
            return;
        }
        AgentStopReason reason = handle.context.stopReason();
        String code;
        String message;
        switch (reason) {
            case SSE_TIMEOUT -> {
                code = "STREAM_TIMEOUT";
                message = "会话作答超时，请重试。";
            }
            case USER_REQUEST -> {
                code = "STREAM_CANCELLED";
                message = "会话作答已取消。";
            }
            case CLIENT_DISCONNECTED, SEND_FAILURE -> {
                return;
            }
            default -> {
                code = "STREAM_PROCESSING_FAILED";
                message = "会话暂时无法完成，请稍后重试。";
            }
        }
        try {
            writeFrame(handle, "error", () -> ConversationStreamEvent.error(handle.sessionId,
                    processor.currentStateOrNull(handle.sessionId), code, message, reason.name()));
        } catch (IOException ignored) {
            // 发送失败已进入传输收尾路径，错误帧只尝试一次。
        }
    }

    private void dispatchHeartbeat(StreamHandle handle) {
        if (!handle.accepted.get() || handle.framesCompleted.get() || handle.transportBroken.get() || handle.emitterClosed.get()
                || handle.context.state() != AgentRunState.RUNNING
                || !handle.heartbeatInFlight.compareAndSet(false, true)) {
            return;
        }
        // 快照读取和写出都可能阻塞，单线程计时器只派发且每条流最多保留一个心跳。
        Thread.ofVirtual().name("zhku-sse-hb-").start(() -> {
            try {
                sendWithTimeout(handle, "heartbeat", () -> ConversationStreamEvent.heartbeat(
                        handle.sessionId, processor.currentStateOrNull(handle.sessionId)));
            } catch (IOException ignored) {
                // 发送失败已通知运行上下文。
            } finally {
                handle.heartbeatInFlight.set(false);
            }
        });
    }

    private void writeFrame(StreamHandle handle, String name, ConversationStreamEvent payload) throws IOException {
        writeFrame(handle, name, () -> payload);
    }

    private void writeFrame(StreamHandle handle, String name, Supplier<ConversationStreamEvent> payloadSupplier)
            throws IOException {
        // Socket 即使忽略中断，作答工作线程也能按时退出，归还有界执行器的槽位。
        FutureTask<Void> send = new FutureTask<>(() -> {
            sendWithTimeout(handle, name, payloadSupplier);
            return null;
        });
        Thread.ofVirtual().name("zhku-sse-send-").start(send);
        try {
            send.get(saturatingAdd(sendTimeoutMillis, sendTimeoutMillis), TimeUnit.MILLISECONDS);
        } catch (InterruptedException interrupted) {
            // 已受理的业务停止仍可发错误帧，保留连接直到确认传输故障。
            if (handle.context.stopReason() == AgentStopReason.NONE) {
                markTransportBrokenAndStop(handle, AgentStopReason.SEND_FAILURE, "SSE_SEND_INTERRUPTED");
            }
            throw new IOException("SSE_SEND_INTERRUPTED");
        } catch (TimeoutException timeout) {
            markTransportBrokenAndStop(handle, AgentStopReason.SEND_FAILURE, "SSE_SEND_TIMEOUT");
            send.cancel(true);
            throw new IOException("SSE_SEND_TIMEOUT");
        } catch (ExecutionException failure) {
            if (failure.getCause() instanceof IOException io) {
                throw io;
            }
            if (failure.getCause() instanceof RuntimeException runtime) {
                throw runtime;
            }
            throw new IOException("SSE_SEND_FAILED", failure.getCause());
        }
    }

    private void sendWithTimeout(StreamHandle handle, String eventName,
            Supplier<ConversationStreamEvent> payloadSupplier) throws IOException {
        try {
            if (!handle.sendLock.tryLock(sendTimeoutMillis, TimeUnit.MILLISECONDS)) {
                throw new IOException("SSE_SEND_TIMEOUT");
            }
        } catch (IOException | InterruptedException failure) {
            markTransportBrokenAndStop(handle, AgentStopReason.SEND_FAILURE, "SSE_SEND_TIMEOUT");
            throw new IOException("SSE_SEND_TIMEOUT");
        }
        try {
            if (handle.emitterClosed.get() || handle.transportBroken.get()) {
                throw new IOException("SSE_TRANSPORT_CLOSED");
            }
            if (handle.framesCompleted.get()) {
                return;
            }
            if (!eventName.equals("error") && handle.context.state() != AgentRunState.RUNNING) {
                return;
            }

            Thread sendingThread = Thread.currentThread();
            AtomicBoolean sending = new AtomicBoolean(true);
            ScheduledFuture<?> sendDeadline;
            try {
                sendDeadline = watchdogScheduler.schedule(() -> {
                    if (sending.compareAndSet(true, false)) {
                        markTransportBrokenAndStop(handle, AgentStopReason.SEND_FAILURE, "SSE_SEND_TIMEOUT");
                        sendingThread.interrupt();
                    }
                }, sendTimeoutMillis, TimeUnit.MILLISECONDS);
            } catch (RejectedExecutionException closedScheduler) {
                markTransportBrokenAndStop(handle, AgentStopReason.SEND_FAILURE, "SSE_TRANSPORT_CLOSED");
                throw new IOException("SSE_TRANSPORT_CLOSED");
            }
            boolean sentInTime;
            try {
                // 状态快照读取与真实发送统一受发送超时看门狗约束，防止收尾查库长期卡住工作槽位。
                ConversationStreamEvent payload = payloadSupplier.get();
                // 快照查询若在看门狗超时后才返回，不得再向 emitter 发送迟到帧。
                if (!sending.get() || handle.transportBroken.get() || handle.emitterClosed.get()
                        || handle.framesCompleted.get()) {
                    throw new IOException("SSE_SEND_TIMEOUT");
                }
                eventSender.send(handle.emitter, SseEmitter.event().name(eventName).data(payload));
            } catch (IOException | IllegalStateException disconnect) {
                // Tomcat 等容器在 AsyncContext 已出错或回收时可能抛出 IllegalStateException，统一按断连收尾。
                markTransportBrokenAndStop(handle, AgentStopReason.CLIENT_DISCONNECTED, "SSE_CLIENT_DISCONNECTED");
                throw disconnect instanceof IOException io ? io : new IOException("SSE_CLIENT_DISCONNECTED", disconnect);
            } finally {
                sentInTime = sending.compareAndSet(true, false);
                sendDeadline.cancel(false);
            }
            if (!sentInTime || handle.transportBroken.get()) {
                throw new IOException("SSE_SEND_TIMEOUT");
            }
            // 只有看门狗确认发送成功后才计时，心跳或错误帧不能算作答案首帧。
            handle.recordFrame(eventName);
            switch (eventName) {
                case "accepted" -> handle.accepted.set(true);
                case "heartbeat" -> handle.heartbeatsSent.incrementAndGet();
                case "complete" -> {
                    // complete 已写出即视为响应终止，同步撤销定时器避免后续再触发停流。
                    handle.framesCompleted.set(true);
                    if (handle.deadline != null) {
                        handle.deadline.cancel(false);
                    }
                    if (handle.heartbeat != null) {
                        handle.heartbeat.cancel(false);
                    }
                }
                case "error" -> handle.errorEventSent.set(true);
                default -> { }
            }
        } finally {
            handle.sendLock.unlock();
        }
    }

    private void transportEnded(StreamHandle handle, AgentStopReason reason) {
        handle.emitterClosed.set(true);
        // 完整响应已发送后再关闭传输不应把成功运行改写为取消。
        if (!handle.framesCompleted.get()) {
            handle.context.requestStop(reason);
        }
    }

    private void markTransportBrokenAndStop(StreamHandle handle, AgentStopReason reason, String code) {
        // 先发布停止请求再置位 transportBroken，避免异步派发门闩醒来的工作线程误按非取消异常收尾。
        handle.context.requestStop(reason);
        handle.transportBroken.set(true);
        handle.signalDispatch();
        if (handle.emitterClosed.compareAndSet(false, true)) {
            // Spring 的收尾可能等待内部写锁，不能占用计时器或会话工作线程。
            Thread.ofVirtual().name("zhku-sse-close-")
                    .start(() -> {
                        try {
                            handle.emitter.completeWithError(new IOException(code));
                        } catch (IllegalStateException ignored) {
                            // 容器（如 Tomcat）可能已先调用 AsyncListener.onError 并回收 AsyncContext。
                        }
                    });
        }
    }

    private void finishStream(StreamHandle handle) {
        if (!handle.context.cleanupOnce(() -> {
            handle.cleanupCount.incrementAndGet();
            handle.heartbeat.cancel(false);
            handle.deadline.cancel(false);
            activeStreams.computeIfPresent(handle.sessionId, (id, streams) -> {
                streams.remove(handle);
                return streams.isEmpty() ? null : streams;
            });

            if (!handle.emitterClosed.get()) {
                finishEmitter(handle);
            }
        })) {
            return;
        }
        handle.context.signalTermination();
        handle.context.publishTermination();
        persistAudit(handle);
        if (runObserver != null) {
            runObserver.accept(new StreamRunOutcome(handle.sessionId, handle.context.runId(), handle.context.state(),
                    handle.context.stopReason(), handle.cleanupCount.get(), handle.heartbeatsSent.get(),
                    handle.errorEventSent.get()));
        }
    }

    private void persistAudit(StreamHandle handle) {
        if (auditExecutor == null) {
            return;
        }
        FrameTiming timing = handle.frameTiming.get();
        AgentStopReason stopReason = handle.context.stopReason();
        String terminalStatus = handle.framesCompleted.get() ? "COMPLETED"
                : stopReason != AgentStopReason.NONE ? stopReason.name() : handle.context.state().name();
        var event = new SseStreamAuditRepository.AuditEvent(handle.context.runId(), handle.traceId,
                handle.sessionId.toString(), timing.ttftMs(), timing.firstEventMs(), handle.elapsedMs(),
                terminalStatus, Instant.now());
        // 审计在传输收尾后通过有界队列异步写入，队列饱和或停机拒绝时计入丢弃指标而不阻塞流释放。
        try {
            auditExecutor.execute(() -> {
                try {
                    auditRepository.append(event);
                } catch (RuntimeException failure) {
                    LOG.warn("SSE 审计写入失败: trace_id={}, error={}",
                            handle.traceId, failure.getClass().getSimpleName());
                }
            });
        } catch (RejectedExecutionException rejected) {
            long dropped = droppedAuditCount.incrementAndGet();
            LOG.warn("SSE 审计队列已满或正在关闭: trace_id={}, dropped={}", handle.traceId, dropped);
        }
    }

    private void finishEmitter(StreamHandle handle) {
        try {
            if (handle.sendLock.tryLock(50, TimeUnit.MILLISECONDS)) {
                try {
                    if (handle.emitterClosed.compareAndSet(false, true)) {
                        try {
                            handle.emitter.complete();
                        } catch (IllegalStateException ignored) {
                            // 容器（如 Tomcat）可能已先回收 AsyncContext，收尾阶段无需重复抛出。
                        }
                    }
                    return;
                } finally {
                    handle.sendLock.unlock();
                }
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
        markTransportBrokenAndStop(handle, AgentStopReason.SEND_FAILURE, "SSE_TRANSPORT_CLOSED");
    }

    public boolean cancelSession(UUID sessionId, AgentStopReason reason) {
        Set<StreamHandle> streams = activeStreams.get(sessionId);
        boolean stopped = false;
        if (streams != null) {
            for (StreamHandle handle : streams) {
                if (!handle.framesCompleted.get()) {
                    stopped |= handle.context.requestStop(reason);
                    handle.signalDispatch();
                }
            }
        }
        return stopped;
    }

    /**
     * 在 {@code ResponseBodyEmitter.initialize(handler)} 完成后放行异步工作线程，
     * 防止首批帧进入 {@code earlySendAttempts} 并在正式写出前绕过发送超时看门狗。
     */
    public static AsyncHandlerInterceptor asyncDispatchInterceptor() {
        return new AsyncHandlerInterceptor() {
            @Override
            public boolean preHandle(HttpServletRequest request, HttpServletResponse response, Object handler) {
                if (request.getDispatcherType() != DispatcherType.ASYNC) {
                    request.setAttribute(ASYNC_DISPATCH_GATE_ATTRIBUTE, new AsyncDispatchGate());
                }
                return true;
            }

            @Override
            public void afterConcurrentHandlingStarted(HttpServletRequest request, HttpServletResponse response,
                    Object handler) {
                if (request.getAttribute(ASYNC_DISPATCH_GATE_ATTRIBUTE) instanceof AsyncDispatchGate gate) {
                    gate.markDispatched();
                }
            }

            @Override
            public void afterCompletion(HttpServletRequest request, HttpServletResponse response, Object handler,
                    Exception exception) {
                if (request.getAttribute(ASYNC_DISPATCH_GATE_ATTRIBUTE) instanceof AsyncDispatchGate gate) {
                    gate.completeWithoutDispatch();
                }
            }
        };
    }

    private static AsyncDispatchGate currentAsyncDispatchGate() {
        if (RequestContextHolder.getRequestAttributes() instanceof ServletRequestAttributes attributes) {
            HttpServletRequest request = attributes.getRequest();
            if (request.getAttribute(ASYNC_DISPATCH_GATE_ATTRIBUTE) instanceof AsyncDispatchGate gate) {
                return gate;
            }
        }
        return null;
    }

    public int activeStreamCount() {
        return activeStreams.values().stream().mapToInt(Set::size).sum();
    }

    public long droppedAuditCount() {
        return droppedAuditCount.get();
    }

    @Override
    public void close() {
        synchronized (lifecycleLock) {
            if (closed) {
                return;
            }
            closed = true;
            activeStreams.values().forEach(streams -> streams.forEach(handle ->
                    markTransportBrokenAndStop(handle, AgentStopReason.CLIENT_DISCONNECTED, "SSE_TRANSPORT_CLOSED")));
            watchdogScheduler.shutdown();
            if (auditExecutor != null) {
                auditExecutor.shutdown();
            }
        }
        // 锁外限时排空审计队列，确保数据源关闭前完成已提交事件落库。
        if (auditExecutor != null) {
            try {
                if (!auditExecutor.awaitTermination(2, TimeUnit.SECONDS)) {
                    auditExecutor.shutdownNow();
                }
            } catch (InterruptedException interrupted) {
                Thread.currentThread().interrupt();
                auditExecutor.shutdownNow();
            }
        }
    }

    private static long saturatingAdd(long left, long right) {
        return left > Long.MAX_VALUE - right ? Long.MAX_VALUE : left + right;
    }

    @FunctionalInterface
    interface EventSender {
        void send(SseEmitter emitter, SseEmitter.SseEventBuilder event) throws IOException;
    }

    record StreamRunOutcome(UUID sessionId, UUID runId, AgentRunState finalState, AgentStopReason stopReason,
            int cleanupCount, int heartbeatsSent, boolean errorEventSent) {
    }

    private static final class AsyncDispatchGate {
        private final ReentrantLock lock = new ReentrantLock();
        private final Condition changed = lock.newCondition();
        private boolean dispatched;
        private boolean aborting;
        private boolean aborted;
        private Runnable abortAction;

        void attachAbort(Runnable action) {
            boolean runImmediately = false;
            lock.lock();
            try {
                abortAction = action;
                if (aborted && !dispatched) {
                    runImmediately = true;
                }
            } finally {
                lock.unlock();
            }
            if (runImmediately) {
                action.run();
            }
        }

        void markDispatched() {
            lock.lock();
            try {
                dispatched = true;
                changed.signalAll();
            } finally {
                lock.unlock();
            }
        }

        void completeWithoutDispatch() {
            Runnable toRun;
            lock.lock();
            try {
                if (dispatched || aborted || aborting) {
                    return;
                }
                aborting = true;
                toRun = abortAction;
            } finally {
                lock.unlock();
            }
            try {
                // 先执行中止回调写入 SEND_FAILURE，再发布 aborted 并唤醒工作线程，消除终态竞争窗口。
                if (toRun != null) {
                    toRun.run();
                }
            } finally {
                lock.lock();
                try {
                    aborted = true;
                    aborting = false;
                    changed.signalAll();
                } finally {
                    lock.unlock();
                }
            }
        }

        void signalStateChange() {
            lock.lock();
            try {
                changed.signalAll();
            } finally {
                lock.unlock();
            }
        }

        boolean isDispatched() {
            lock.lock();
            try {
                return dispatched;
            } finally {
                lock.unlock();
            }
        }

        boolean awaitDispatched(StreamHandle handle) {
            lock.lock();
            try {
                while (!dispatched) {
                    if (aborted || handle.transportBroken.get() || handle.emitterClosed.get()
                            || handle.context.isStopRequested() || handle.context.state().isTerminal()
                            || Thread.currentThread().isInterrupted()) {
                        return false;
                    }
                    try {
                        changed.await();
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        return false;
                    }
                }
                return !aborted && !handle.transportBroken.get() && !handle.emitterClosed.get()
                        && !handle.context.isStopRequested() && !handle.context.state().isTerminal();
            } finally {
                lock.unlock();
            }
        }
    }

    private record FrameTiming(Long firstEventMs, Long ttftMs) {}

    private static final class StreamHandle {
        private final UUID sessionId;
        private final AgentRunContext context;
        private final SseEmitter emitter;
        private final String traceId;
        private final long started;
        private final AtomicReference<FrameTiming> frameTiming = new AtomicReference<>(new FrameTiming(null, null));
        private final Thread callerThread;
        private final AsyncDispatchGate dispatchGate;
        private final ReentrantLock sendLock = new ReentrantLock();
        private final AtomicBoolean accepted = new AtomicBoolean();
        private final AtomicBoolean framesCompleted = new AtomicBoolean();
        private final AtomicBoolean heartbeatInFlight = new AtomicBoolean();
        private final AtomicBoolean emitterClosed = new AtomicBoolean();
        private final AtomicBoolean transportBroken = new AtomicBoolean();
        private final AtomicInteger cleanupCount = new AtomicInteger();
        private final AtomicInteger heartbeatsSent = new AtomicInteger();
        private final AtomicBoolean errorEventSent = new AtomicBoolean();
        private ScheduledFuture<?> heartbeat;
        private ScheduledFuture<?> deadline;

        private StreamHandle(UUID sessionId, AgentRunContext context, SseEmitter emitter,
                Thread callerThread, AsyncDispatchGate dispatchGate, String traceId, long started) {
            this.traceId = traceId;
            this.started = started;
            this.sessionId = sessionId;
            this.context = context;
            this.emitter = emitter;
            this.callerThread = callerThread;
            this.dispatchGate = dispatchGate;
        }

        private long elapsedMs() {
            return TimeUnit.NANOSECONDS.toMillis(System.nanoTime() - started);
        }

        private void recordFrame(String name) {
            Long elapsed = elapsedMs();
            boolean content = switch (name) {
                case "reply", "answer", "content", "token", "delta" -> true;
                default -> false;
            };
            frameTiming.updateAndGet(timing -> new FrameTiming(
                    timing.firstEventMs() == null ? elapsed : timing.firstEventMs(),
                    content && timing.ttftMs() == null ? elapsed : timing.ttftMs()));
        }

        private boolean requiresDispatchBarrier() {
            return dispatchGate != null && Thread.currentThread() != callerThread;
        }

        private boolean awaitDispatch() {
            return !requiresDispatchBarrier() || dispatchGate.awaitDispatched(this);
        }

        private boolean canSendToEmitter() {
            return !framesCompleted.get() && !transportBroken.get() && !emitterClosed.get()
                    && (!requiresDispatchBarrier() || dispatchGate.isDispatched());
        }

        private void signalDispatch() {
            if (dispatchGate != null) {
                dispatchGate.signalStateChange();
            }
        }
    }
}
