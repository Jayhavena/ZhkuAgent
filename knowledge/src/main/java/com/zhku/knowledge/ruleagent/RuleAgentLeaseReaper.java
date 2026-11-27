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
 * <p>定期扫描 {@code status = 'RUNNING' AND lease_expires_at < NOW()} 的超时任务，
 * 通过底层仓储的乐观锁 CAS 进行安全回退重跑或转入 {@code FAILED} 终态。</p>
 */
public final class RuleAgentLeaseReaper implements AutoCloseable {

    private static final Logger LOG = LoggerFactory.getLogger(RuleAgentLeaseReaper.class);

    public record ReapSummary(int retried, int failed) {
        public int total() {
            return retried + failed;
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
            return new ReapSummary(0, 0);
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
                LOG.info("租约回收巡检完成: retried={}, failed={}", summary.retried(), summary.failed());
            }
        } catch (RuntimeException failure) {
            LOG.warn("租约回收巡检发生异常，已跳过本轮: {}", failure.getMessage());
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
