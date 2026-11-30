-- 后端可观测性第 1+2 步（只追加）：打通审计事件轮次/运行串联与任务级覆盖度、起止时间聚合。
-- 说明：仅使用标准 SQL ALTER TABLE / CREATE INDEX 与可空列，确保 PostgreSQL 16 生产/临时库与 H2 PostgreSQL 模式测试完全兼容。

ALTER TABLE task_audit_events ADD COLUMN turn_id UUID;
ALTER TABLE task_audit_events ADD COLUMN run_id UUID;

CREATE INDEX idx_task_audit_events_task_turn_seq ON task_audit_events (task_id, turn_id, seq);

ALTER TABLE rule_agent_task ADD COLUMN started_at TIMESTAMP WITH TIME ZONE;
ALTER TABLE rule_agent_task ADD COLUMN finished_at TIMESTAMP WITH TIME ZONE;
ALTER TABLE rule_agent_task ADD COLUMN final_coverage VARCHAR(32);
