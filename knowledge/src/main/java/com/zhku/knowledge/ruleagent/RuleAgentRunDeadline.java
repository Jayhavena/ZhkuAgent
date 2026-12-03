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

    synchronized void interruptWorker() {
        if (worker != null && !interrupted) {
            interrupted = true;
            worker.interrupt();
        }
    }

    boolean interruptedWorker() {
        return interrupted;
    }

    public static void checkActive() {
        remainingOrThrow();
    }

    public static Duration limit(Duration configured) {
        long remaining = remainingOrThrow();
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
        if (Thread.currentThread().isInterrupted() || (current != null && current.context.isStopRequested())) {
            throw new CancellationException("单轮执行已中断");
        }
        return remaining;
    }

    @Override
    public synchronized void close() {
        // 与发送中断共用锁。离开业务区间后，迟到的停止信号不能打断事务 B。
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
