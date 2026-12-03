-- 支撑普通 QUEUED 孤儿任务按 updated_at 顺序的 FOR UPDATE SKIP LOCKED 补捞查询，避免随历史终态行增长退化为全表扫描。
-- 使用标准 B-Tree 复合索引（不依赖 partial index 语法），保证 PostgreSQL 16 与 H2 2.3 PostgreSQL 模式一致。
CREATE INDEX idx_rule_agent_task_queued_orphan
    ON rule_agent_task (status, cancel_requested_at, updated_at, task_id);
