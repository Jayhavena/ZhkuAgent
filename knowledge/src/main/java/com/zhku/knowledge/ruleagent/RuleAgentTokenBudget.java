package com.zhku.knowledge.ruleagent;

import java.util.Collections;
import java.util.IdentityHashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import org.springframework.core.env.Environment;

/**
 * 规则查证在线对话 token 预扣/按实结算预算器。
 *
 * <p>为什么采用“请求前保守预扣 + 收到响应后按实结算（缺失 usage 或异常时保留预扣）”模型：
 * 若仅在响应返回后事后记账，并发长输入或慢响应会在短时间内击穿软上限；
 * 若上游超时却盲目全额退款，又会低估服务端已实际生成的计费 token。
 * {@link #fromEnvironment(Environment)} 未显式配置时默认返回 {@link #unlimited()}，
 * 确保未开启 token 软上限的既有 Spring 上下文行为完全向后兼容。</p>
 */
public final class RuleAgentTokenBudget {

    public static final String TOKEN_ALLOWANCE_PROPERTY = "zhku.rule-agent.online.token-allowance";
    public static final String TOKEN_ALLOWANCE_ENV = "ZHKU_RULE_AGENT_TOKEN_ALLOWANCE";

    private final Object lock = new Object();
    private final long limit;
    private long inflightReserved;
    private long consumed;
    private long rejected;

    private RuleAgentTokenBudget(long limit) {
        this.limit = limit;
    }

    public static RuleAgentTokenBudget unlimited() {
        return new RuleAgentTokenBudget(-1L);
    }

    public static RuleAgentTokenBudget bounded(long allowance) {
        if (allowance < 0L) {
            throw new IllegalArgumentException("在线 token 额度不能为负数");
        }
        return new RuleAgentTokenBudget(allowance);
    }

    public static RuleAgentTokenBudget fromEnvironment(Environment env) {
        if (env == null) {
            return unlimited();
        }
        String raw = env.getProperty(TOKEN_ALLOWANCE_PROPERTY);
        if (raw == null || raw.isBlank()) {
            raw = env.getProperty(TOKEN_ALLOWANCE_ENV);
        }
        if (raw == null || raw.isBlank()) {
            return unlimited();
        }
        long parsed;
        try {
            parsed = Long.parseLong(raw.strip());
        } catch (NumberFormatException invalid) {
            throw new IllegalArgumentException(
                    "在线 token 额度配置非法: value=" + raw, invalid);
        }
        return bounded(parsed);
    }

    /** 发送请求前按保守估算量预扣 token；额度不足时立即抛出 {@link ExhaustedException} 阻止外发。 */
    public Reservation reserve(String operation, long estimatedTokens) {
        String normalizedOp = operation == null || operation.isBlank() ? "chat" : operation;
        long required = Math.max(1L, estimatedTokens);
        synchronized (lock) {
            if (limit >= 0L) {
                long remaining = Math.max(0L, limit - consumed - inflightReserved);
                if (remaining < required) {
                    rejected++;
                    throw new ExhaustedException(normalizedOp, limit, consumed, inflightReserved, remaining, required, rejected);
                }
                inflightReserved += required;
            }
            return new Reservation(normalizedOp, required);
        }
    }

    /** 收到上游真实 total_tokens 时按实结算，若 usage 缺失或 <= 0 则保守保留全额预扣量。 */
    public void settle(Reservation reservation, Integer actualTotalTokens) {
        if (reservation == null) {
            return;
        }
        reservation.settle(actualTotalTokens);
    }

    /** 仅在明确未外发（如 callBudget 预检拒绝）时全额退还预扣，避免记虚高账。 */
    public void refundBeforeDispatch(Reservation reservation) {
        if (reservation == null) {
            return;
        }
        reservation.refundBeforeDispatch();
    }

    public static boolean isExhaustion(Throwable failure) {
        var visited = Collections.newSetFromMap(new IdentityHashMap<Throwable, Boolean>());
        for (Throwable cause = failure; cause != null && visited.add(cause); cause = cause.getCause()) {
            if (cause instanceof ExhaustedException
                    || (cause.getMessage() != null && cause.getMessage().contains("TOKEN_BUDGET_EXHAUSTED"))) {
                return true;
            }
        }
        return false;
    }

    public Snapshot snapshot() {
        synchronized (lock) {
            boolean bounded = limit >= 0L;
            long remaining = bounded ? Math.max(0L, limit - consumed - inflightReserved) : -1L;
            return new Snapshot(bounded, limit, consumed, inflightReserved, remaining, rejected);
        }
    }

    public Map<String, Object> toAuditMap() {
        Snapshot snap = snapshot();
        Map<String, Object> audit = new LinkedHashMap<>();
        audit.put("bounded", snap.bounded());
        audit.put("limit", snap.limit());
        audit.put("consumed", snap.consumed());
        audit.put("inflight_reserved", snap.inflightReserved());
        audit.put("remaining", snap.remaining());
        audit.put("rejected", snap.rejected());
        return Collections.unmodifiableMap(audit);
    }

    public record Snapshot(
            boolean bounded,
            long limit,
            long consumed,
            long inflightReserved,
            long remaining,
            long rejected
    ) { }

    public final class Reservation {
        private final String operation;
        private final long reservedTokens;
        private boolean finalized;

        private Reservation(String operation, long reservedTokens) {
            this.operation = operation;
            this.reservedTokens = reservedTokens;
        }

        public String operation() {
            return operation;
        }

        public long reservedTokens() {
            return reservedTokens;
        }

        /** 按上游真实消耗结算；为 null 或非正数时保守保留整笔预扣，幂等生效。 */
        public void settle(Integer actualTotalTokens) {
            long settledAmount = (actualTotalTokens != null && actualTotalTokens > 0)
                    ? actualTotalTokens
                    : reservedTokens;
            synchronized (lock) {
                if (finalized) {
                    return;
                }
                finalized = true;
                if (limit >= 0L) {
                    inflightReserved = Math.max(0L, inflightReserved - reservedTokens);
                }
                consumed += settledAmount;
            }
        }

        /** 仅限明确未调用 HTTP 发送前全额退还预扣，幂等生效。 */
        public void refundBeforeDispatch() {
            synchronized (lock) {
                if (finalized) {
                    return;
                }
                finalized = true;
                if (limit >= 0L) {
                    inflightReserved = Math.max(0L, inflightReserved - reservedTokens);
                }
            }
        }
    }

    public static final class ExhaustedException extends RuntimeException {
        private final String operation;
        private final long limit;
        private final long consumed;
        private final long inflightReserved;
        private final long remaining;
        private final long requestedTokens;
        private final long rejected;

        private ExhaustedException(
                String operation,
                long limit,
                long consumed,
                long inflightReserved,
                long remaining,
                long requestedTokens,
                long rejected
        ) {
            super("TOKEN_BUDGET_EXHAUSTED: 在线 token 额度不足, operation=" + operation
                    + ", limit=" + limit
                    + ", remaining=" + remaining
                    + ", requested=" + requestedTokens);
            this.operation = operation;
            this.limit = limit;
            this.consumed = consumed;
            this.inflightReserved = inflightReserved;
            this.remaining = remaining;
            this.requestedTokens = requestedTokens;
            this.rejected = rejected;
        }

        public String operation() { return operation; }
        public long limit() { return limit; }
        public long consumed() { return consumed; }
        public long inflightReserved() { return inflightReserved; }
        public long remaining() { return remaining; }
        public long requestedTokens() { return requestedTokens; }
        public long rejected() { return rejected; }
    }
}
