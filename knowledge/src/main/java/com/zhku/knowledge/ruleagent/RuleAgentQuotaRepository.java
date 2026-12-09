package com.zhku.knowledge.ruleagent;

import java.time.Duration;
import java.time.Instant;
import java.time.LocalDate;
import java.time.ZoneId;
import java.util.UUID;

/**
 * 持久化日配额与单用户任务提交频控仓储。
 *
 * <p>为什么不复用内存 AtomicInteger 或只事后统计日志：进程重启会清零内存计数器，
 * 事后统计则无法在并发抢占瞬间拦住超额调用与高频建单；这里在短事务边界内原子预扣，
 * 失败或重复请求再显式归还。</p>
 */
public interface RuleAgentQuotaRepository {

    ZoneId DEFAULT_QUOTA_ZONE = ZoneId.of("Asia/Shanghai");

    record ProviderCallSnapshot(LocalDate quotaDate, int limit, int used, int remaining) {
    }

    enum TaskRejectionReason {
        DAILY_TASK_QUOTA_EXCEEDED,
        RATE_LIMIT_EXCEEDED
    }

    record TaskSubmissionReservation(LocalDate quotaDate, UUID actorId, UUID rateEventId) {
    }

    record TaskSubmissionDecision(
            boolean allowed,
            TaskRejectionReason rejectionReason,
            TaskSubmissionReservation reservation,
            int dailyUsed,
            int windowUsed
    ) {
        public static TaskSubmissionDecision allowed(
                TaskSubmissionReservation reservation,
                int dailyUsed,
                int windowUsed
        ) {
            return new TaskSubmissionDecision(true, null, reservation, dailyUsed, windowUsed);
        }

        public static TaskSubmissionDecision rejected(
                TaskRejectionReason reason,
                int dailyUsed,
                int windowUsed
        ) {
            return new TaskSubmissionDecision(false, reason, null, dailyUsed, windowUsed);
        }
    }

    boolean tryReserveDailyProviderCall(LocalDate quotaDate, int effectiveLimit, Instant now);

    void refundDailyProviderCall(LocalDate quotaDate, Instant now);

    ProviderCallSnapshot dailyProviderCallSnapshot(LocalDate quotaDate, int dailyLimit);

    TaskSubmissionDecision tryReserveActorTaskSubmission(
            LocalDate quotaDate,
            UUID actorId,
            int dailyLimit,
            int windowLimit,
            Duration window,
            Instant now);

    void releaseActorTaskSubmission(TaskSubmissionReservation reservation, Instant now);
}
