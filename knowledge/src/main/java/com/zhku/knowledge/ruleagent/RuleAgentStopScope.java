package com.zhku.knowledge.ruleagent;

import java.time.Duration;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CancellationException;

/** 每轮一棵停止树。分组停止只影响该子树，独立检索没有轮次时仍有分组。 */
final class RuleAgentStopScope {
    private static final ThreadLocal<Binding> CURRENT = new ThreadLocal<>();
    private final RuleAgentStopScope parent;
    // 只在登记、注销、窗口边界和投递时持锁。一个执行线程对应一个登记。
    private final Set<Binding> workers;
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger(RuleAgentStopScope.class);
    // 业务绑定注销早于虚拟线程退出。保留真实线程，直到 isAlive/join 确认退出。
    private final Map<Thread, RuleAgentStopScope> children;
    private volatile boolean stopped;

    RuleAgentStopScope(RuleAgentStopScope parent) {
        this.parent = parent;
        children = parent == null ? new HashMap<>() : parent.children;
        workers = parent == null ? new HashSet<>() : parent.workers;
    }

    static RuleAgentStopScope child() {
        var current = CURRENT.get();
        return new RuleAgentStopScope(current == null ? null : current.scope);
    }

    // 与 stop() 排序的最后准入点。锁内只读单调时钟、原子状态与停止位，不执行派发。
    static boolean admit(long started, long requestNanos) {
        var binding = CURRENT.get();
        if (binding == null) return RuleAgentRunDeadline.dispatchOpen(started, requestNanos);
        synchronized (binding.scope.workers) {
            return !binding.scope.cancelled() && RuleAgentRunDeadline.dispatchOpen(started, requestNanos);
        }
    }

    static boolean stopping() {
        var current = CURRENT.get();
        return current != null && current.scope.cancelled();
    }

    private boolean cancelled() {
        return stopped || (parent != null && parent.cancelled());
    }

    void start(String name, Runnable task) {
        var thread = Thread.ofVirtual().name(name).unstarted(task);
        synchronized (workers) {
            if (cancelled()) throw new CancellationException("检索已停止");
            children.put(thread, this);
            thread.start();
        }
    }

    private boolean under(RuleAgentStopScope ancestor) {
        return this == ancestor || (parent != null && parent.under(ancestor));
    }

    private List<Thread> outstanding() {
        synchronized (workers) {
            children.keySet().removeIf(thread -> !thread.isAlive());
            return children.entrySet().stream().filter(entry -> entry.getValue().under(this))
                    .map(Map.Entry::getKey).toList();
        }
    }

    // 停止回调仅发信号。收尾方在所有锁与 JDBC 窗口之外共享一个绝对排空截止点。
    int drain(long until, String phase) {
        boolean interrupted = Thread.interrupted();
        try {
            for (var thread : outstanding()) {
                if (thread == Thread.currentThread()) continue;
                long left = until - System.nanoTime();
                if (left <= 0) break;
                try {
                    thread.join(Duration.ofNanos(left));
                } catch (InterruptedException stop) {
                    interrupted = true;
                    break;
                }
            }
            int count = outstanding().size();
            if (count > 0) LOG.warn("停止后子线程尚未排空 phase={} outstanding={}", phase, count);
            return count;
        } finally {
            if (interrupted) Thread.currentThread().interrupt();
        }
    }

    Binding bind() {
        synchronized (workers) {
            if (cancelled()) throw new CancellationException("检索已停止");
            var binding = new Binding(this);
            if (parent != null && binding.previous == null && binding.thread.isVirtual()) {
                children.putIfAbsent(binding.thread, this);
            }
            workers.add(binding);
            CURRENT.set(binding);
            return binding;
        }
    }

    void stop() {
        synchronized (workers) {
            if (stopped) return;
            stopped = true;
            for (var binding : workers) {
                if (binding.scope.cancelled() && !binding.signalled) {
                    binding.signalled = true;
                    if (binding.shield.depth == 0) binding.thread.interrupt();
                    else binding.shield.pending = true;
                }
            }
        }
    }

    static RuleAgentRunDeadline.Window protect(boolean cleanup) {
        var binding = CURRENT.get();
        if (binding == null) {
            if (!cleanup) RuleAgentRunDeadline.checkActive();
            boolean pending = cleanup && Thread.interrupted();
            return () -> {
                if (pending) Thread.currentThread().interrupt();
            };
        }
        if (!cleanup) RuleAgentRunDeadline.checkActive();
        synchronized (binding.scope.workers) {
            if (!cleanup && (binding.scope.cancelled() || binding.thread.isInterrupted())) {
                throw new CancellationException("检索已停止");
            }
            binding.shield.depth++;
            if (cleanup && Thread.interrupted()) binding.shield.pending = true;
        }
        return binding::leave;
    }

    // 同一轮中同步重入 wrap 时，外层登记与内层共用物理线程的保护深度。
    private static final class Shield {
        int depth;
        boolean pending;
    }

    static final class Binding implements RuleAgentRunDeadline.Window {
        final RuleAgentStopScope scope;
        private final Binding previous = CURRENT.get();
        private final Thread thread = Thread.currentThread();
        private final Shield shield;
        private volatile boolean signalled;

        Binding(RuleAgentStopScope scope) {
            this.scope = scope;
            shield = previous != null && previous.scope.workers == scope.workers
                    ? previous.shield : new Shield();
        }

        boolean signalled() { return signalled; }

        private void leave() {
            synchronized (scope.workers) {
                if (--shield.depth == 0 && shield.pending) {
                    shield.pending = false;
                    thread.interrupt();
                }
            }
        }

        @Override public void close() {
            synchronized (scope.workers) {
                scope.workers.remove(this);
                if (previous == null) CURRENT.remove();
                else CURRENT.set(previous);
            }
        }
    }
}
