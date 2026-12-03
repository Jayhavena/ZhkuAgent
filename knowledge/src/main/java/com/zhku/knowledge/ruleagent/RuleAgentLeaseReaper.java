package com.zhku.knowledge.ruleagent;

import java.util.Objects;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 僵尸任务租约回收器（Lease Reaper）。
 *
 * <p>仓储在短事务内锁定一批候选并推进，提交后才重派。已取消的过期或孤立排队任务直接收敛为 {@code STOPPED}。</p>
 */
public final class RuleAgentLeaseReaper implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(RuleAgentLeaseReaper.class);

    public record ReapSummary(int retried, int failed, int stopped, int recovered) {
        public ReapSummary(int retried, int failed, int stopped) {
            this(retried, failed, stopped, 0);
        }

        public int total() {
            return retried + failed + stopped + recovered;
        }
    }

    private final RuleAgentTaskStore taskStore;
    private final ScheduledExecutorService scheduler;
    private final AtomicBoolean closed = new AtomicBoolean();

    public RuleAgentLeaseReaper(RuleAgentTaskStore taskStore, boolean enabled, long intervalMillis) {
        this.taskStore = Objects.requireNonNull(taskStore, "taskStore 不能为空");
        if (enabled && intervalMillis > 0) {
            this.scheduler = Executors.newSingleThreadScheduledExecutor(r -> {
                Thread thread = new Thread(r, "zhku-rule-agent-reaper");
                thread.setDaemon(true);
                return thread;
            });
            this.scheduler.scheduleWithFixedDelay(this::safeSweep, intervalMillis, intervalMillis, TimeUnit.MILLISECONDS);
        } else {
            this.scheduler = null;
        }
    }

    /** 显式触发一次租约巡检与回收（供后台定时及自动化测试直接同步验证）。 */
    public ReapSummary reapOnce() {
        if (closed.get()) {
            return new ReapSummary(0, 0, 0);
        }
        return taskStore.reapExpiredLeases();
    }

    private void safeSweep() {
        if (closed.get()) {
            return;
        }
        try {
            ReapSummary summary = taskStore.reapExpiredLeases();
            if (summary.total() > 0) {
                LOG.info("租约回收与孤儿补捞巡检完成: retried={}, failed={}, stopped={}, recovered={}",
                        summary.retried(), summary.failed(), summary.stopped(), summary.recovered());
            }
        } catch (Throwable failure) {
            // 周期任务一旦抛出异常，调度器就会取消后续巡检，因此在此拦截非虚拟机错误。
            if (failure instanceof VirtualMachineError vmError) {
                throw vmError;
            }
            // 批量重派可能将后续失败附到首个异常上，虚拟机错误仍须上抛。
            for (Throwable suppressed : failure.getSuppressed()) {
                if (suppressed instanceof VirtualMachineError vmError) {
                    throw vmError;
                }
            }
            LOG.warn("租约回收巡检发生异常，已跳过本轮: {}", failure.toString());
        }
    }

    @Override
    public void close() {
        if (!closed.compareAndSet(false, true) || scheduler == null) {
            return;
        }
        scheduler.shutdownNow();
        try {
            scheduler.awaitTermination(2, TimeUnit.SECONDS);
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
        }
    }
}
