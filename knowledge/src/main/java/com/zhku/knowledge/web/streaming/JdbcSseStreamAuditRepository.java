package com.zhku.knowledge.web.streaming;

import java.sql.Timestamp;
import java.sql.Types;
import java.util.List;
import java.util.Objects;
import java.util.UUID;
import javax.sql.DataSource;
import org.springframework.jdbc.core.JdbcTemplate;

/** 每次写入独立归还连接，避免审计故障影响会话状态。 */
public final class JdbcSseStreamAuditRepository implements SseStreamAuditRepository {
    private final JdbcTemplate jdbc;

    public JdbcSseStreamAuditRepository(DataSource dataSource) {
        jdbc = new JdbcTemplate(Objects.requireNonNull(dataSource));
        jdbc.setQueryTimeout(2);
    }

    @Override
    public void append(AuditEvent event) {
        jdbc.update("""
                INSERT INTO sse_stream_audit_events
                    (id, trace_id, conversation_id, ttft_ms, first_event_ms, total_duration_ms, terminal_status, created_at)
                VALUES (?, ?, ?, ?, ?, ?, ?, ?)
                """, ps -> {
            ps.setObject(1, event.id());
            ps.setString(2, event.traceId());
            ps.setString(3, event.conversationId());
            ps.setObject(4, event.ttftMs(), Types.BIGINT);
            ps.setObject(5, event.firstEventMs(), Types.BIGINT);
            ps.setLong(6, event.totalDurationMs());
            ps.setString(7, event.terminalStatus());
            ps.setTimestamp(8, Timestamp.from(event.createdAt()));
        });
    }

    @Override
    public List<AuditEvent> listByTraceId(String traceId) {
        return jdbc.query("""
                SELECT id, trace_id, conversation_id, ttft_ms, first_event_ms, total_duration_ms, terminal_status, created_at
                FROM sse_stream_audit_events WHERE trace_id = ? ORDER BY created_at, id
                """, (rs, rowNum) -> new AuditEvent(
                rs.getObject("id", UUID.class), rs.getString("trace_id"), rs.getString("conversation_id"),
                rs.getObject("ttft_ms", Long.class), rs.getObject("first_event_ms", Long.class),
                rs.getLong("total_duration_ms"), rs.getString("terminal_status"),
                rs.getTimestamp("created_at").toInstant()), traceId);
    }
}
