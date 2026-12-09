package com.zhku.knowledge.ruleagent;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.core.env.Environment;

/** 在线工厂共享的供应商 HTTP 外发额度。 */
public final class RuleAgentProviderCallBudget {
    private static final ThreadLocal<SupplementaryScope> SUPPLEMENTARY_SCOPE = new ThreadLocal<>();
    private final int limit;
    private final AtomicInteger remaining;
    private final AtomicInteger consumed = new AtomicInteger();
    private final AtomicInteger rejected = new AtomicInteger();

    private RuleAgentProviderCallBudget(int limit) {
        this.limit = limit;
        this.remaining = new AtomicInteger(limit);
    }

    public static RuleAgentProviderCallBudget unlimited() {
        return new RuleAgentProviderCallBudget(-1);
    }

    public static RuleAgentProviderCallBudget bounded(int allowance) {
        if (allowance < 0) {
            throw new IllegalArgumentException("在线调用额度不能为负数");
        }
        return new RuleAgentProviderCallBudget(allowance);
    }

    public static RuleAgentProviderCallBudget fromEnvironment(Environment env) {
        String allowance = env.getProperty("zhku.rule-agent.online.call-allowance");
        if (allowance == null) {
            allowance = env.getProperty("ZHKU_RULE_AGENT_CALL_ALLOWANCE");
        }
        if (allowance == null || allowance.isBlank()) {
            return unlimited();
        }
        try {
            return bounded(Integer.parseInt(allowance.strip()));
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException("在线调用额度必须为整数");
        }
    }

    interface Scope extends AutoCloseable {
        @Override
        void close();
    }

    static final class SupplementaryScope {
        private final RuleAgentProviderCallBudget budget;
        private final SupplementaryScope previous;
        private final int minRemainingAfterAcquire;
        private final int maxCalls;
        private final AtomicInteger used = new AtomicInteger();

        private SupplementaryScope(RuleAgentProviderCallBudget budget, SupplementaryScope previous,
                                   int minRemainingAfterAcquire, int maxCalls) {
            this.budget = budget;
            this.previous = previous;
            this.minRemainingAfterAcquire = minRemainingAfterAcquire;
            this.maxCalls = maxCalls;
        }

        private boolean reserveCall() {
            int current;
            do {
                current = used.get();
                if (current >= maxCalls) {
                    return false;
                }
            } while (!used.compareAndSet(current, current + 1));
            return true;
        }

        private void releaseCall() {
            used.updateAndGet(current -> Math.max(0, current - 1));
        }
    }

    Scope enterSupplementaryScope(int minRemainingAfterAcquire, int maxCallsInScope) {
        if (minRemainingAfterAcquire < 0 || maxCallsInScope < 0) {
            throw new IllegalArgumentException("补充检索调用预算不能为负数");
        }
        return bindSupplementaryScope(new SupplementaryScope(
                this, snapshotSupplementaryScope(), minRemainingAfterAcquire, maxCallsInScope));
    }

    static SupplementaryScope snapshotSupplementaryScope() {
        return SUPPLEMENTARY_SCOPE.get();
    }

    static Scope bindSupplementaryScope(SupplementaryScope scope) {
        var previous = snapshotSupplementaryScope();
        restoreSupplementaryScope(scope);
        return () -> restoreSupplementaryScope(previous);
    }

    private static void restoreSupplementaryScope(SupplementaryScope scope) {
        if (scope == null) {
            SUPPLEMENTARY_SCOPE.remove();
        } else {
            SUPPLEMENTARY_SCOPE.set(scope);
        }
    }

    private SupplementaryScope currentScope() {
        var scope = snapshotSupplementaryScope();
        while (scope != null && scope.budget != this) {
            scope = scope.previous;
        }
        return scope;
    }

    public void acquire(String operation) {
        var scope = currentScope();
        // 先占用子额度，防止并发重试穿透单个补查上限；全局拒绝时归还这次占用。
        if (scope != null && !scope.reserveCall()) {
            throw new ExhaustedException(operation, limit, snapshot().consumed(), rejected.incrementAndGet());
        }
        if (limit < 0) {
            consumed.incrementAndGet();
            return;
        }
        int floor = scope == null ? 0 : scope.minRemainingAfterAcquire;
        int current;
        do {
            current = remaining.get();
            if (current <= floor) {
                if (scope != null) {
                    scope.releaseCall();
                }
                throw new ExhaustedException(operation, limit, limit - current, rejected.incrementAndGet());
            }
        } while (!remaining.compareAndSet(current, current - 1));
    }

    void refundUnused() {
        // 有界额度从剩余量推导已用量，退还也只更新同一个原子值。
        if (limit >= 0) {
            remaining.updateAndGet(left -> left < limit ? left + 1 : left);
        } else {
            consumed.updateAndGet(used -> Math.max(0, used - 1));
        }
        var scope = currentScope();
        if (scope != null) {
            scope.releaseCall();
        }
    }

    public static boolean isExhaustion(Throwable failure) {
        var visited = Collections.newSetFromMap(new IdentityHashMap<Throwable, Boolean>());
        for (Throwable cause = failure; cause != null && visited.add(cause); cause = cause.getCause()) {
            if (cause instanceof ExhaustedException
                    || (cause.getMessage() != null && cause.getMessage().contains("CALL_BUDGET_EXHAUSTED"))) {
                return true;
            }
        }
        return false;
    }

    public Snapshot snapshot() {
        int left = remaining.get();
        return new Snapshot(limit >= 0, limit, limit >= 0 ? limit - left : consumed.get(), left, rejected.get());
    }

    public Map<String, Object> toAuditMap() {
        Snapshot snapshot = snapshot();
        return Map.of("bounded", snapshot.bounded(), "limit", snapshot.limit(), "consumed", snapshot.consumed(),
                "remaining", snapshot.remaining(), "rejected", snapshot.rejected());
    }

    public record Snapshot(boolean bounded, int limit, int consumed, int remaining, int rejected) { }

    public static final class ExhaustedException extends RuntimeException {
        private final String operation;
        private final int limit;
        private final int consumed;
        private final int rejected;

        private ExhaustedException(String operation, int limit, int consumed, int rejected) {
            super("在线调用额度已耗尽，operation=" + operation + ", limit=" + limit);
            this.operation = operation;
            this.limit = limit;
            this.consumed = consumed;
            this.rejected = rejected;
        }

        public String operation() { return operation; }
        public int limit() { return limit; }
        public int consumed() { return consumed; }
        public int rejected() { return rejected; }
    }
}
