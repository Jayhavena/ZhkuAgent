-- 与匿名导读反馈分表。事件仅追加，重试由回答运行与主体唯一约束保留首次写入。
CREATE TABLE answer_feedback_events (
    id UUID PRIMARY KEY,
    trace_id VARCHAR(64) NOT NULL,
    task_id UUID NOT NULL,
    run_id UUID NOT NULL,
    actor_hash CHAR(64) NOT NULL,
    rating VARCHAR(16) NOT NULL CHECK (rating IN ('HELPFUL', 'INACCURATE')),
    reason_code VARCHAR(32) CHECK (reason_code IS NULL OR reason_code IN (
        'WRONG_CONCLUSION', 'MISSING_CLAUSE', 'CITATION_MISMATCH',
        'OUTDATED_RULE', 'TABLE_NUMBER_ERROR', 'OTHER'
    )),
    created_at TIMESTAMPTZ NOT NULL DEFAULT CURRENT_TIMESTAMP,
    CHECK ((rating = 'HELPFUL' AND reason_code IS NULL) OR
           (rating = 'INACCURATE' AND reason_code IS NOT NULL)),
    CONSTRAINT uq_answer_feedback_task_run_actor UNIQUE (task_id, run_id, actor_hash)
);

CREATE INDEX idx_answer_feedback_trace_id ON answer_feedback_events (trace_id);
CREATE INDEX idx_answer_feedback_created_at ON answer_feedback_events (created_at);
CREATE INDEX idx_answer_feedback_rating_created_at ON answer_feedback_events (rating, created_at);
CREATE INDEX idx_answer_feedback_task_id ON answer_feedback_events (task_id);
