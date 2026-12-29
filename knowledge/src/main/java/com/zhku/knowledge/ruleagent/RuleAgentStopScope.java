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
                    if (binding.depth == 0) binding.thread.interrupt();
                    else binding.pending = true;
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
            binding.depth++;
            if (cleanup && Thread.interrupted()) binding.pending = true;
        }
        return binding::leave;
    }

    static final class Binding implements RuleAgentRunDeadline.Window {
        final RuleAgentStopScope scope;
        private final Binding previous = CURRENT.get();
        private final Thread thread = Thread.currentThread();
        private int depth;
        private boolean pending;
        private volatile boolean signalled;

        Binding(RuleAgentStopScope scope) {
            this.scope = scope;
        }

        boolean signalled() { return signalled; }

        private void leave() {
            synchronized (scope.workers) {
                if (--depth == 0 && pending) {
                    pending = false;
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
