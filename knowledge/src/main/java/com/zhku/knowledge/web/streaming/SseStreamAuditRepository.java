package com.zhku.knowledge.web.streaming;

import java.time.Instant;
import java.util.List;
import java.util.UUID;

/** SSE 传输审计只追加元数据，独立于会话业务状态。 */
public interface SseStreamAuditRepository {
    void append(AuditEvent event);

    List<AuditEvent> listByTraceId(String traceId);

    record AuditEvent(UUID id, String traceId, String conversationId, Long ttftMs, Long firstEventMs,
                      long totalDurationMs, String terminalStatus, Instant createdAt) {}
}
