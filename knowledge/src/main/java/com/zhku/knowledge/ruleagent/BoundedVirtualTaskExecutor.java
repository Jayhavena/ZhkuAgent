package com.zhku.knowledge.ruleagent;

import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.AbstractExecutorService;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import org.slf4j.MDC;

/**
 * 基于 Java 21 虚拟线程与双层 {@link Semaphore} 的有界异步执行器，并支持跨线程 MDC 传递。
 *
 * <p>为什么同时设置 {@code admissionSlots} 与 {@code concurrencyPermits}：
 * 虚拟线程本身创建代价极低，若直接使用无界 {@code newVirtualThreadPerTaskExecutor()}，突发流量或下游
 * 慢响应会造成大量在途任务堆积与连接/内存耗尽；通过入队总容量信号量拒绝过载请求（触发显式失败而非无界排队），
 * 再由并发信号量限制同时执行的重任务数量，同时满足高 I/O 等待效率与严格有界资源上限。</p>
 */
public final class BoundedVirtualTaskExecutor extends AbstractExecutorService {

    public static final int DEFAULT_MAX_CONCURRENT = 8;
    public static final int DEFAULT_MAX_QUEUED = 16;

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
        Map<String, String> capturedMdc = MDC.getCopyOfContextMap();
        try {
            delegate.execute(() -> {
                boolean acquiredConcurrency = false;
                try (var ignored = RuleAgentTraceContext.bindSnapshot(capturedMdc)) {
                    concurrencyPermits.acquire();
                    acquiredConcurrency = true;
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
            // 若提交与 shutdown 发生竞态导致 delegate 拒绝，必须立刻归还入队名额防止泄漏。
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
