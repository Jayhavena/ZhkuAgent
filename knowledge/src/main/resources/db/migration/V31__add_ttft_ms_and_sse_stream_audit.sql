-- 旧审计行保留 NULL，避免把未采集的首响应时间计为零。
ALTER TABLE task_audit_events ADD COLUMN ttft_ms BIGINT CHECK (ttft_ms IS NULL OR ttft_ms >= 0);

-- 独立追加传输审计，取消或断连无需更新会话状态，也无需跨库外键。
CREATE TABLE sse_stream_audit_events (
    id UUID PRIMARY KEY,
    trace_id VARCHAR(64) NOT NULL,
    conversation_id VARCHAR(128),
    ttft_ms BIGINT CHECK (ttft_ms IS NULL OR ttft_ms >= 0),
    first_event_ms BIGINT CHECK (first_event_ms IS NULL OR first_event_ms >= 0),
    total_duration_ms BIGINT CHECK (total_duration_ms IS NULL OR total_duration_ms >= 0),
    terminal_status VARCHAR(32) NOT NULL,
    created_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP
);

CREATE INDEX idx_sse_stream_audit_trace_id ON sse_stream_audit_events (trace_id);
CREATE INDEX idx_sse_stream_audit_conv_created ON sse_stream_audit_events (conversation_id, created_at);
