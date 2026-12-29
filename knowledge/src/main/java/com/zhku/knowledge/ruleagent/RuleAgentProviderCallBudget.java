package com.zhku.knowledge.ruleagent;

import java.time.Clock;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.Map;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicInteger;
import org.springframework.core.env.Environment;

/**
 * 在线工厂共享的供应商 HTTP 外发额度。
 *
 * <p>为什么受控在线 HTTP 装配必须绑定持久化日配额且缺失时启动即失败：
 * 仅靠内存计数会在进程重启后清零，且静默回退 {@code unlimited()} 会导致受控试点外发失控；
 * {@link #unlimited()} 与 {@link #bounded(int)} 仅保留给离线单元测试或只读诊断 CLI 使用。</p>
 */
public final class RuleAgentProviderCallBudget {
    public static final String DAILY_PROVIDER_CALLS_PROPERTY = "zhku.rule-agent.quota.daily-provider-calls";
    public static final String DAILY_PROVIDER_CALLS_ENV = "ZHKU_RULE_AGENT_DAILY_PROVIDER_CALLS";
    public static final String CALL_ALLOWANCE_PROPERTY = "zhku.rule-agent.online.call-allowance";
    public static final String CALL_ALLOWANCE_ENV = "ZHKU_RULE_AGENT_CALL_ALLOWANCE";

    private static final ThreadLocal<SupplementaryScope> SUPPLEMENTARY_SCOPE = new ThreadLocal<>();
    private final int limit;
    private final AtomicInteger remaining;
    private final AtomicInteger consumed = new AtomicInteger();
    private final AtomicInteger rejected = new AtomicInteger();
    private final RuleAgentQuotaRepository quotaRepository;
    private final Clock clock;
    private final ZoneId quotaZone;
    private final ThreadLocal<LocalDate> lastReservedDate = new ThreadLocal<>();

    private RuleAgentProviderCallBudget(
            int limit,
            RuleAgentQuotaRepository quotaRepository,
            Clock clock,
            ZoneId quotaZone
    ) {
        this.limit = limit;
        this.remaining = new AtomicInteger(limit);
        this.quotaRepository = quotaRepository;
        this.clock = clock;
        this.quotaZone = quotaZone;
    }

    /** 仅限离线单元测试或只读诊断 CLI 使用；受控在线 HTTP 入口禁止使用无上限预算。 */
    public static RuleAgentProviderCallBudget unlimited() {
        return new RuleAgentProviderCallBudget(-1, null, null, null);
    }

    /** 仅限进程内无库单测使用的有界内存预算。 */
    public static RuleAgentProviderCallBudget bounded(int allowance) {
        if (allowance < 0) {
            throw new IllegalArgumentException("在线调用额度不能为负数");
        }
        return new RuleAgentProviderCallBudget(allowance, null, null, null);
    }

    public static RuleAgentProviderCallBudget persistentDaily(
            int dailyLimit,
            RuleAgentQuotaRepository quotaRepository,
            Clock clock
    ) {
        return persistentDaily(dailyLimit, quotaRepository, clock, RuleAgentQuotaRepository.DEFAULT_QUOTA_ZONE);
    }

    public static RuleAgentProviderCallBudget persistentDaily(
            int dailyLimit,
            RuleAgentQuotaRepository quotaRepository,
            Clock clock,
            ZoneId quotaZone
    ) {
        if (dailyLimit < 1) {
            throw new IllegalArgumentException("全站每日供应商调用上限必须大于 0");
        }
        return new RuleAgentProviderCallBudget(
                dailyLimit,
                Objects.requireNonNull(quotaRepository, "quotaRepository 不能为空"),
                Objects.requireNonNull(clock, "clock 不能为空"),
                Objects.requireNonNull(quotaZone, "quotaZone 不能为空"));
    }

    public static RuleAgentProviderCallBudget fromEnvironment(Environment env) {
        int dailyLimit = resolveDailyProviderCallLimit(env);
        RuleAgentTaskQuotaPolicy.resolveQuotaZone(env);
        return bounded(dailyLimit);
    }

    public static RuleAgentProviderCallBudget fromEnvironment(
            Environment env,
            RuleAgentQuotaRepository quotaRepository,
            Clock clock
    ) {
        Objects.requireNonNull(quotaRepository, "quotaRepository 不能为空");
        Objects.requireNonNull(clock, "clock 不能为空");
        int dailyLimit = resolveDailyProviderCallLimit(env);
        ZoneId zone = RuleAgentTaskQuotaPolicy.resolveQuotaZone(env);
        return persistentDaily(dailyLimit, quotaRepository, clock, zone);
    }

    private static int resolveDailyProviderCallLimit(Environment env) {
        Objects.requireNonNull(env, "env 不能为空");
        String raw = firstNonNull(
                env.getProperty(DAILY_PROVIDER_CALLS_PROPERTY),
                env.getProperty(DAILY_PROVIDER_CALLS_ENV),
                env.getProperty(CALL_ALLOWANCE_PROPERTY),
                env.getProperty(CALL_ALLOWANCE_ENV));
        if (raw == null || raw.isBlank()) {
            throw new IllegalArgumentException(
                    "受控在线模式必须显式配置全站每日供应商调用上限（"
                            + DAILY_PROVIDER_CALLS_PROPERTY + " / " + CALL_ALLOWANCE_PROPERTY + "），禁止静默无上限");
        }
        int parsed;
        try {
            parsed = Integer.parseInt(raw.strip());
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException("在线调用额度必须为正整数: " + raw, invalid);
        }
        if (parsed < 1) {
            throw new IllegalArgumentException("在线调用额度必须大于 0: " + parsed);
        }
        return parsed;
    }

    private static String firstNonNull(String... values) {
        for (String value : values) {
            if (value != null) {
                return value;
            }
        }
        return null;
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
        if (quotaRepository != null) {
            var now = clock.instant();
            LocalDate quotaDate = now.atZone(quotaZone).toLocalDate();
            int effectiveLimit = Math.max(0, limit - floor);
            if (!quotaRepository.tryReserveDailyProviderCall(quotaDate, effectiveLimit, now)) {
                if (scope != null) {
                    scope.releaseCall();
                }
                int used = quotaRepository.dailyProviderCallSnapshot(quotaDate, limit).used();
                throw new ExhaustedException(operation, limit, used, rejected.incrementAndGet());
            }
            lastReservedDate.set(quotaDate);
            return;
        }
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
        if (quotaRepository != null) {
            LocalDate reservedDate = lastReservedDate.get();
            lastReservedDate.remove();
            if (reservedDate != null) {
                quotaRepository.refundDailyProviderCall(reservedDate, clock.instant());
            }
        } else if (limit >= 0) {
            // 有界额度从剩余量推导已用量，退还也只更新同一个原子值。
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
        if (quotaRepository == null) return readSnapshot();
        try (var ignored = RuleAgentRunDeadline.jdbcWindow()) {
            return readSnapshot();
        }
    }

    private Snapshot readSnapshot() {
        if (quotaRepository != null) {
            LocalDate quotaDate = clock.instant().atZone(quotaZone).toLocalDate();
            var persisted = quotaRepository.dailyProviderCallSnapshot(quotaDate, limit);
            return new Snapshot(true, persisted.limit(), persisted.used(), persisted.remaining(), rejected.get());
        }
        int left = remaining.get();
        return new Snapshot(limit >= 0, limit, limit >= 0 ? limit - left : consumed.get(), left, rejected.get());
    }

    public Map<String, Object> toAuditMap() {
        Snapshot snapshot;
        try (var ignored = RuleAgentRunDeadline.terminalAuditRead()) {
            snapshot = readSnapshot();
        }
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
