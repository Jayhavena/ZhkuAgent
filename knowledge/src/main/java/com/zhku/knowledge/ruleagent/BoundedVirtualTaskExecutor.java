package com.zhku.knowledge.ruleagent;

import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import org.slf4j.MDC;

/**
 * 基于 Java 21 虚拟线程与双层 {@link Semaphore} 的有界异步执行器，并支持跨线程 MDC 传递。
 *
 * <p>为什么同时设置 {@code admissionSlots} 与 {@code concurrencyPermits}：
 * 虚拟线程本身创建代价极低，若直接使用无界 {@code newVirtualThreadPerTaskExecutor()}，突发流量或下游
 * 慢响应会造成大量在途任务堆积与连接/内存耗尽；通过入队总容量信号量拒绝过载请求（触发显式失败而非无界排队），
 * 再由并发信号量限制同时执行的重任务数量，同时满足高 I/O 等待效率与严格有界资源上限。</p>
 */
public final class BoundedVirtualTaskExecutor extends AbstractExecutorService
        implements RuleAgentTaskStore.PermitAwareExecutor {

    public static final int DEFAULT_MAX_CONCURRENT = 8;
    public static final int DEFAULT_MAX_QUEUED = 16;

    /**
     * 为孤儿任务补捞或重试预留的实际执行许可令牌：同时持有 {@code concurrencyPermits} 与 {@code admissionSlots}。
     * 未消费前由 {@link #close()} 同步归还两层信号量；一旦通过 {@link #executeReserved} 消费，
     * 释放责任便安全移交给异步执行槽的 {@code finally} 块，确保前台任务无法插队抢占已预留执行槽且绝不重复释放。
     */
    public static final class AdmissionPermit implements RuleAgentTaskStore.ExecutionPermit {
        private final BoundedVirtualTaskExecutor owner;
        private final AtomicBoolean active = new AtomicBoolean(true);

        private AdmissionPermit(BoundedVirtualTaskExecutor owner) {
            this.owner = owner;
        }

        boolean consume(BoundedVirtualTaskExecutor expectedOwner) {
            return owner == expectedOwner && active.compareAndSet(true, false);
        }

        @Override
        public void close() {
            if (active.compareAndSet(true, false)) {
                owner.concurrencyPermits.release();
                owner.admissionSlots.release();
            }
        }
    }

    private final int maxConcurrent;
    private final int maxAdmission;
    private final Semaphore admissionSlots;
    private final Semaphore concurrencyPermits;
    private final ExecutorService delegate;

    public BoundedVirtualTaskExecutor() {
        this(DEFAULT_MAX_CONCURRENT, DEFAULT_MAX_QUEUED);
    }

    public BoundedVirtualTaskExecutor(int maxConcurrent, int maxQueued) {
        if (maxConcurrent < 1 || maxConcurrent > 256) {
            throw new IllegalArgumentException("并发执行上限必须位于 1..256");
        }
        if (maxQueued < 0 || maxQueued > 1024) {
            throw new IllegalArgumentException("排队容量必须位于 0..1024");
        }
        this.maxConcurrent = maxConcurrent;
        this.maxAdmission = Math.addExact(maxConcurrent, maxQueued);
        this.admissionSlots = new Semaphore(this.maxAdmission);
        this.concurrencyPermits = new Semaphore(maxConcurrent);
        this.delegate = Executors.newThreadPerTaskExecutor(
                Thread.ofVirtual().name("zhku-rule-agent-vt-", 0).factory());
    }

    @Override
    public void execute(Runnable command) {
        Objects.requireNonNull(command, "command 不能为空");
        if (delegate.isShutdown()) {
            throw new RejectedExecutionException("异步任务执行器已关闭");
        }
        if (!admissionSlots.tryAcquire()) {
            throw new RejectedExecutionException("异步任务队列已满，触发有界并发背压");
        }
        submitWithAcquiredSlot(command, false);
    }

    /**
     * 消费预留的 {@link RuleAgentTaskStore.ExecutionPermit} 提交任务，供 Reaper 与重试路径在“先锁实际执行槽再捞 DB”后安全派发。
     */
    @Override
    public void executeReserved(RuleAgentTaskStore.ExecutionPermit permit, Runnable command) {
        Objects.requireNonNull(permit, "permit 不能为空");
        Objects.requireNonNull(command, "command 不能为空");
        if (!(permit instanceof AdmissionPermit owned) || !owned.consume(this)) {
            throw new IllegalStateException("预留许可无效、已消费或不属于当前执行器");
        }
        if (delegate.isShutdown()) {
            concurrencyPermits.release();
            admissionSlots.release();
            throw new RejectedExecutionException("异步任务执行器已关闭");
        }
        submitWithAcquiredSlot(command, true);
    }

    /**
     * 为后台补捞或重试预先同时锁定 {@code concurrencyPermits} 与 {@code admissionSlots}。
     *
     * <p>为什么必须同时锁住两层信号量而非只占 {@code admissionSlots}：
     * 若只占 {@code admissionSlots}，已提交待派发的前台任务即可先抢走 {@code concurrencyPermits}，
     * 导致数据库已被标为 {@code RUNNING} 的孤儿任务在本地执行器排队超时并引发租约回收重复执行；
     * 同时仍校验总占用不超过 {@code maxConcurrent}，避免在有排队等待任务时提前抢光缓冲区。</p>
     */
    @Override
    public List<AdmissionPermit> tryReserveExecutionPermits(int maxCount) {
        if (maxCount <= 0 || delegate.isShutdown()) {
            return List.of();
        }
        int target = Math.min(maxCount, availableExecutionHeadroom());
        if (target <= 0) {
            return List.of();
        }
        List<AdmissionPermit> permits = new ArrayList<>(target);
        for (int i = 0; i < target; i++) {
            if (delegate.isShutdown() || !concurrencyPermits.tryAcquire()) {
                break;
            }
            if (!admissionSlots.tryAcquire()) {
                concurrencyPermits.release();
                break;
            }
            if (maxAdmission - admissionSlots.availablePermits() > maxConcurrent) {
                admissionSlots.release();
                concurrencyPermits.release();
                break;
            }
            permits.add(new AdmissionPermit(this));
        }
        if (delegate.isShutdown()) {
            permits.forEach(AdmissionPermit::close);
            return List.of();
        }
        return List.copyOf(permits);
    }

    private void submitWithAcquiredSlot(Runnable command, boolean concurrencyPreAcquired) {
        Map<String, String> capturedMdc = MDC.getCopyOfContextMap();
        try {
            delegate.execute(() -> {
                boolean acquiredConcurrency = concurrencyPreAcquired;
                try (var ignored = RuleAgentTraceContext.bindSnapshot(capturedMdc)) {
                    if (!acquiredConcurrency) {
                        concurrencyPermits.acquire();
                        acquiredConcurrency = true;
                    }
                    command.run();
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                } finally {
                    if (acquiredConcurrency) {
                        concurrencyPermits.release();
                    }
                    admissionSlots.release();
                }
            });
        } catch (RuntimeException | Error rejected) {
            // 若提交与 shutdown 发生竞态导致 delegate 拒绝，必须立刻归还已持有信号量防止泄漏。
            if (concurrencyPreAcquired) {
                concurrencyPermits.release();
            }
            admissionSlots.release();
            throw rejected;
        }
    }

    public int maxConcurrent() {
        return maxConcurrent;
    }

    public int activePermits() {
        return maxConcurrent - concurrencyPermits.availablePermits();
    }

    public int availableConcurrencyPermits() {
        return concurrencyPermits.availablePermits();
    }

    /** 当前在不侵占排队缓冲区且保有实际并发许可前提下可用于后台补捞/重试的执行余量。 */
    public int availableExecutionHeadroom() {
        int occupiedSlots = maxAdmission - admissionSlots.availablePermits();
        return Math.min(concurrencyPermits.availablePermits(), Math.max(0, maxConcurrent - occupiedSlots));
    }

    public int availableAdmissionSlots() {
        return admissionSlots.availablePermits();
    }

    @Override
    public void shutdown() {
        delegate.shutdown();
    }

    @Override
    public List<Runnable> shutdownNow() {
        return delegate.shutdownNow();
    }

    @Override
    public boolean isShutdown() {
        return delegate.isShutdown();
    }

    @Override
    public boolean isTerminated() {
        return delegate.isTerminated();
    }

    @Override
    public boolean awaitTermination(long timeout, TimeUnit unit) throws InterruptedException {
        return delegate.awaitTermination(timeout, unit);
    }
}
