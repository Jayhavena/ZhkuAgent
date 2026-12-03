package com.zhku.knowledge.ruleagent;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.core.env.Environment;

/** 在线工厂共享的供应商 HTTP 外发额度。 */
public final class RuleAgentProviderCallBudget {
    private final ThreadLocal<SupplementaryScope> supplementaryScope = new ThreadLocal<>();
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

    private static final class SupplementaryScope {
        private final int minRemainingAfterAcquire;
        private final int maxCalls;
        private int used;

        private SupplementaryScope(int minRemainingAfterAcquire, int maxCalls) {
            this.minRemainingAfterAcquire = minRemainingAfterAcquire;
            this.maxCalls = maxCalls;
        }
    }

    Scope enterSupplementaryScope(int minRemainingAfterAcquire, int maxCallsInScope) {
        if (minRemainingAfterAcquire < 0 || maxCallsInScope < 0) {
            throw new IllegalArgumentException("补充检索调用预算不能为负数");
        }
        var previous = supplementaryScope.get();
        supplementaryScope.set(new SupplementaryScope(minRemainingAfterAcquire, maxCallsInScope));
        return () -> {
            if (previous == null) {
                supplementaryScope.remove();
            } else {
                supplementaryScope.set(previous);
            }
        };
    }

    public void acquire(String operation) {
        var scope = supplementaryScope.get();
        // 重试也受单次补检索上限约束，包括全局额度无上限的环境。
        if (scope != null && scope.used >= scope.maxCalls) {
            throw new ExhaustedException(operation, limit, snapshot().consumed(), rejected.incrementAndGet());
        }
        if (limit < 0) {
            consumed.incrementAndGet();
        } else {
            int floor = scope == null ? 0 : scope.minRemainingAfterAcquire;
            // 在同一次 CAS 内检查生成预留额度，避免并发扣减使预检查失效。
            int current;
            do {
                current = remaining.get();
                if (current <= floor) {
                    throw new ExhaustedException(operation, limit, limit - current, rejected.incrementAndGet());
                }
            } while (!remaining.compareAndSet(current, current - 1));
        }
        if (scope != null) {
            scope.used++;
        }
    }

    void refundUnused() {
        var scope = supplementaryScope.get();
        if (scope != null) {
            scope.used = Math.max(0, scope.used - 1);
        }
        // 有界额度从剩余量推导已用量，退还也只更新同一个原子值。
        if (limit >= 0) {
            remaining.updateAndGet(left -> left < limit ? left + 1 : left);
        } else {
            consumed.updateAndGet(used -> Math.max(0, used - 1));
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
