package com.zhku.knowledge.ruleagent;

import com.zhku.agent.agent.runtime.AgentRunContext;
import com.zhku.agent.agent.runtime.AgentStopReason;
import java.time.Duration;
import java.util.concurrent.CancellationException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.function.Function;

/** 单轮单调时钟预算。同步调用链共享同一截止点，避免重试或降级重置预算。 */
public final class RuleAgentRunDeadline implements AutoCloseable {
    static final Duration DEFAULT = Duration.ofMillis(RuleAgentContract.DEFAULT_BUDGET.maxRunMillis());
    private static final ThreadLocal<RuleAgentRunDeadline> CURRENT = new ThreadLocal<>();
    private static final ThreadLocal<Long> SUB_DEADLINE_NANOS = new ThreadLocal<>();
    private static final ScheduledThreadPoolExecutor TIMER = new ScheduledThreadPoolExecutor(
            1, Thread.ofPlatform().daemon().name("zhku-rule-agent-deadline").factory());

    static {
        TIMER.setRemoveOnCancelPolicy(true);
    }

    private final AgentRunContext context;
    private final long budgetNanos;
    private long deadlineNanos;
    private Thread worker;
    private RuleAgentRunDeadline previous;
    private boolean interrupted;
    private boolean inPreWorkRead;
    private boolean inAuditRead;
    private volatile boolean closed;
    private ScheduledFuture<?> timeout;

    RuleAgentRunDeadline(AgentRunContext context, Duration budget) {
        this.context = context;
        this.budgetNanos = validate(budget).toNanos();
    }

    static Duration validate(Duration budget) {
        if (budget.isNegative() || budget.isZero()) {
            throw new IllegalArgumentException("单轮执行预算必须大于 0");
        }
        budget.toNanos();
        return budget;
    }

    static boolean isBoundTo(AgentRunContext context) {
        RuleAgentRunDeadline active = CURRENT.get();
        return active != null && active.context == context;
    }

    synchronized RuleAgentRunDeadline start() {
        worker = Thread.currentThread();
        deadlineNanos = System.nanoTime() + budgetNanos;
        timeout = TIMER.schedule(this::expire, remainingNanos(), TimeUnit.NANOSECONDS);
        previous = CURRENT.get();
        CURRENT.set(this);
        return this;
    }

    private long remainingNanos() {
        return deadlineNanos - System.nanoTime();
    }

    private synchronized void expire() {
        if (worker != null && context.requestStop(AgentStopReason.RUN_TIMEOUT)) {
            interruptWorker();
        }
    }

    // 虚拟线程中断会关闭 PG 套接字。读事务期间只记录停止意图，返回后由租约检查和
    // checkActive 拦截执行。不能持锁做 JDBC，否则会堵住所有任务共用的计时线程。
    synchronized Window preWorkRead() {
        checkActive();
        inPreWorkRead = true;
        return () -> {
            synchronized (this) {
                inPreWorkRead = false;
            }
        };
    }

    synchronized void interruptWorker() {
        if (worker != null && !interrupted && !inPreWorkRead) {
            interrupted = true;
            if (!inAuditRead) {
                worker.interrupt();
            }
        }
    }

    // 终止审计早于事务 B，停止回调可能已中断虚拟线程，也可能在 JDBC 读取期间才送达。
    // 只推迟本轮工作线程的中断投递，停止意图不变；绝不持有计时器需要的锁执行 SQL。
    static Window terminalAuditRead() {
        var active = CURRENT.get();
        if (active != null) {
            synchronized (active) {
                if (active.worker == Thread.currentThread() && !active.inAuditRead) {
                    active.inAuditRead = true;
                    boolean pending = Thread.interrupted();
                    boolean alreadySent = active.interrupted;
                    return () -> {
                        synchronized (active) {
                            active.inAuditRead = false;
                            if (pending || (!alreadySent && active.interrupted)) {
                                Thread.currentThread().interrupt();
                            }
                        }
                    };
                }
            }
        }
        boolean pending = Thread.interrupted();
        return () -> {
            if (pending) Thread.currentThread().interrupt();
        };
    }

    boolean interruptedWorker() {
        return interrupted;
    }

    static long remainingMillis() {
        RuleAgentRunDeadline current = CURRENT.get();
        if (current == null) {
            return Long.MAX_VALUE;
        }
        if (Thread.currentThread().isInterrupted()
                || current.closed
                || current.context.isStopRequested()
                || current.context.state().isTerminal()) {
            return 0L;
        }
        // 可选阶段只读取余量，轮次停止仍由定时器和主动检查统一处理。
        return Math.max(0L, current.remainingNanos()) / 1_000_000L;
    }

    public static void checkActive() {
        remainingOrThrow();
    }

    public static final class SubBudgetExceededException extends RuntimeException {
        public SubBudgetExceededException(String message) {
            super(message);
        }
    }

    public interface Window extends AutoCloseable {
        @Override
        void close();
    }

    static Snapshot snapshot() {
        return new Snapshot(CURRENT.get(), SUB_DEADLINE_NANOS.get());
    }

    record Snapshot(RuleAgentRunDeadline deadline, Long subDeadlineNanos) {
        Window bind() {
            Snapshot previous = snapshot();
            install();
            return previous::install;
        }

        private void install() {
            // 子线程共享绝对截止点，只绑定引用，不能重启或关闭父线程的计时器。
            restore(CURRENT, deadline);
            restore(SUB_DEADLINE_NANOS, subDeadlineNanos);
        }

        private static <T> void restore(ThreadLocal<T> local, T value) {
            if (value == null) {
                local.remove();
            } else {
                local.set(value);
            }
        }
    }

    public static Window capWindow(Duration maxWindow) {
        long windowNanos = validate(maxWindow).toNanos();
        long now = System.nanoTime();
        Long previous = SUB_DEADLINE_NANOS.get();
        long deadline = previous == null ? now + windowNanos : now + Math.min(windowNanos, previous - now);
        SUB_DEADLINE_NANOS.set(deadline);
        return () -> {
            if (previous == null) {
                SUB_DEADLINE_NANOS.remove();
            } else {
                SUB_DEADLINE_NANOS.set(previous);
            }
        };
    }

    public static Duration limit(Duration configured) {
        long remaining = remainingOrThrow();
        Long subDeadline = SUB_DEADLINE_NANOS.get();
        if (subDeadline != null) {
            long subRemaining = subDeadline - System.nanoTime();
            // 可选检索耗时用尽时仍允许整轮用主证据生成。
            if (subRemaining <= 0) {
                throw new SubBudgetExceededException("检索子时间窗口已耗尽");
            }
            remaining = Math.min(remaining, subRemaining);
        }
        return configured.compareTo(Duration.ofNanos(remaining)) <= 0
                ? configured : Duration.ofNanos(remaining);
    }

    public static <T> T synchronizeAndLimit(Duration configured, Function<Duration, T> acquireAction) {
        RuleAgentRunDeadline active = CURRENT.get();
        if (active == null) {
            return acquireAction.apply(limit(configured));
        }
        // 与定时停止共用锁，避免超时线程在检查通过后、扣减额度前抢占。
        synchronized (active) {
            return acquireAction.apply(limit(configured));
        }
    }

    private static long remainingOrThrow() {
        RuleAgentRunDeadline current = CURRENT.get();
        long remaining = current == null ? Long.MAX_VALUE : current.remainingNanos();
        if (remaining <= 0) {
            current.expire();
            throw new CancellationException("单轮执行预算已耗尽");
        }
        if (Thread.currentThread().isInterrupted()
                || (current != null && (current.closed
                || current.context.isStopRequested()
                || current.context.state().isTerminal()))) {
            throw new CancellationException("单轮执行已中断");
        }
        return remaining;
    }

    @Override
    public synchronized void close() {
        // 与发送中断共用锁。离开业务区间后，迟到的停止信号不能打断事务 B，并阻断遗留子线程继续启动工作。
        closed = true;
        worker = null;
        timeout.cancel(false);
        if (previous == null) {
            CURRENT.remove();
        } else {
            CURRENT.set(previous);
            previous = null;
        }
    }
}
