package com.zhku.knowledge.ruleagent;

import java.util.HashSet;
import java.util.Set;
import java.util.concurrent.CancellationException;

/** 每轮一棵停止树。分组停止只影响该子树，独立检索没有轮次时仍有分组。 */
final class RuleAgentStopScope {
    private static final ThreadLocal<Binding> CURRENT = new ThreadLocal<>();
    private final RuleAgentStopScope parent;
    // 只在登记、注销、窗口边界和投递时持锁。一个执行线程对应一个登记。
    private final Set<Binding> workers;
    private volatile boolean stopped;

    RuleAgentStopScope(RuleAgentStopScope parent) {
        this.parent = parent;
        workers = parent == null ? new HashSet<>() : parent.workers;
    }

    static RuleAgentStopScope child() {
        var current = CURRENT.get();
        return new RuleAgentStopScope(current == null ? null : current.scope);
    }

    static boolean stopping() {
        var current = CURRENT.get();
        return current != null && current.scope.cancelled();
    }

    private boolean cancelled() {
        return stopped || (parent != null && parent.cancelled());
    }

    Binding bind() {
        synchronized (workers) {
            if (cancelled()) throw new CancellationException("检索已停止");
            var binding = new Binding(this);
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
