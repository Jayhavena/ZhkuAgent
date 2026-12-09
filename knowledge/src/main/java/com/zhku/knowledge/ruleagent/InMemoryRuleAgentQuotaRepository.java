package com.zhku.knowledge.ruleagent;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.List;
import java.util.Map;
import java.util.Objects;
import java.util.UUID;

/**
 * 内存态配额与频控仓储：与 {@link JdbcRuleAgentQuotaRepository} 保持完全等价的
 * 原子预扣、条件退还与滑动窗口裁剪语义，专供无数据库单元测试使用。
 */
public final class InMemoryRuleAgentQuotaRepository implements RuleAgentQuotaRepository {

    private record DailyKey(LocalDate quotaDate, String scopeType, String scopeKey) {
    }

    private record RateEvent(UUID id, Instant submittedAt) {
    }

    private static final String GLOBAL_PROVIDER_SCOPE = "GLOBAL_PROVIDER_CALL";
    private static final String ACTOR_DAILY_SCOPE = "ACTOR_DAILY_TASK";
    private static final String GLOBAL_KEY = "GLOBAL";

    private final Object monitor = new Object();
    private final Map<DailyKey, Integer> dailyUsage = new HashMap<>();
    private final Map<UUID, List<RateEvent>> rateEventsByActor = new HashMap<>();

    @Override
    public boolean tryReserveDailyProviderCall(LocalDate quotaDate, int effectiveLimit, Instant now) {
        Objects.requireNonNull(quotaDate, "quotaDate 不能为空");
        Objects.requireNonNull(now, "now 不能为空");
        if (effectiveLimit <= 0) {
            return false;
        }
        synchronized (monitor) {
            DailyKey key = new DailyKey(quotaDate, GLOBAL_PROVIDER_SCOPE, GLOBAL_KEY);
            int used = dailyUsage.getOrDefault(key, 0);
            if (used >= effectiveLimit) {
                return false;
            }
            dailyUsage.put(key, used + 1);
            return true;
        }
    }

    @Override
    public void refundDailyProviderCall(LocalDate quotaDate, Instant now) {
        Objects.requireNonNull(quotaDate, "quotaDate 不能为空");
        Objects.requireNonNull(now, "now 不能为空");
        synchronized (monitor) {
            DailyKey key = new DailyKey(quotaDate, GLOBAL_PROVIDER_SCOPE, GLOBAL_KEY);
            int used = dailyUsage.getOrDefault(key, 0);
            if (used > 0) {
                dailyUsage.put(key, used - 1);
            }
        }
    }

    @Override
    public ProviderCallSnapshot dailyProviderCallSnapshot(LocalDate quotaDate, int dailyLimit) {
        Objects.requireNonNull(quotaDate, "quotaDate 不能为空");
        synchronized (monitor) {
            int used = dailyUsage.getOrDefault(new DailyKey(quotaDate, GLOBAL_PROVIDER_SCOPE, GLOBAL_KEY), 0);
            int remaining = Math.max(0, dailyLimit - used);
            return new ProviderCallSnapshot(quotaDate, dailyLimit, used, remaining);
        }
    }

    @Override
    public TaskSubmissionDecision tryReserveActorTaskSubmission(
            LocalDate quotaDate,
            UUID actorId,
            int dailyLimit,
            int windowLimit,
            Duration window,
            Instant now
    ) {
        Objects.requireNonNull(quotaDate, "quotaDate 不能为空");
        Objects.requireNonNull(actorId, "actorId 不能为空");
        Objects.requireNonNull(window, "window 不能为空");
        Objects.requireNonNull(now, "now 不能为空");
        if (dailyLimit < 1 || windowLimit < 1 || window.isZero() || window.isNegative()) {
            throw new IllegalArgumentException("单用户配额或频控参数非法");
        }
        Instant windowCutoff = now.minus(window);
        synchronized (monitor) {
            DailyKey key = new DailyKey(quotaDate, ACTOR_DAILY_SCOPE, actorId.toString());
            int dailyUsed = dailyUsage.getOrDefault(key, 0);

            List<RateEvent> events = rateEventsByActor.computeIfAbsent(actorId, ignored -> new ArrayList<>());
            events.removeIf(event -> !event.submittedAt().isAfter(windowCutoff));
            int windowUsed = events.size();

            if (dailyUsed >= dailyLimit) {
                return TaskSubmissionDecision.rejected(
                        TaskRejectionReason.DAILY_TASK_QUOTA_EXCEEDED, dailyUsed, windowUsed);
            }
            if (windowUsed >= windowLimit) {
                return TaskSubmissionDecision.rejected(
                        TaskRejectionReason.RATE_LIMIT_EXCEEDED, dailyUsed, windowUsed);
            }

            UUID rateEventId = UUID.randomUUID();
            dailyUsage.put(key, dailyUsed + 1);
            events.add(new RateEvent(rateEventId, now));
            return TaskSubmissionDecision.allowed(
                    new TaskSubmissionReservation(quotaDate, actorId, rateEventId),
                    dailyUsed + 1,
                    windowUsed + 1);
        }
    }

    @Override
    public void releaseActorTaskSubmission(TaskSubmissionReservation reservation, Instant now) {
        if (reservation == null) {
            return;
        }
        Objects.requireNonNull(now, "now 不能为空");
        synchronized (monitor) {
            List<RateEvent> events = rateEventsByActor.get(reservation.actorId());
            if (events == null) {
                return;
            }
            boolean removed = false;
            Iterator<RateEvent> it = events.iterator();
            while (it.hasNext()) {
                if (it.next().id().equals(reservation.rateEventId())) {
                    it.remove();
                    removed = true;
                    break;
                }
            }
            if (!removed) {
                return;
            }
            DailyKey key = new DailyKey(reservation.quotaDate(), ACTOR_DAILY_SCOPE, reservation.actorId().toString());
            int used = dailyUsage.getOrDefault(key, 0);
            if (used > 0) {
                dailyUsage.put(key, used - 1);
            }
        }
    }
}
