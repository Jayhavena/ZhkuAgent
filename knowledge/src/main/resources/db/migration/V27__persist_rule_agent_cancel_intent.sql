-- 取消与原运行共享版本栅栏。运行结束时清除意图，历史由回执和审计保留。
ALTER TABLE rule_agent_task ADD COLUMN cancel_requested_at TIMESTAMP WITH TIME ZONE;

-- 孤立的已取消排队任务没有租约，单独索引以便巡检收尾。
CREATE INDEX idx_rule_agent_task_queued_cancel ON rule_agent_task (status, cancel_requested_at, task_id);
