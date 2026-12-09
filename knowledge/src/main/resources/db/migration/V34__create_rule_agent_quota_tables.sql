-- 受控试点持久化日配额与单用户任务提交滑动窗口事件表，防止进程重启清零与并发穿透。
CREATE TABLE rule_agent_daily_quota (
    quota_date DATE NOT NULL,
    scope_type VARCHAR(32) NOT NULL CHECK (scope_type IN ('GLOBAL_PROVIDER_CALL', 'ACTOR_DAILY_TASK')),
    scope_key VARCHAR(128) NOT NULL,
    used_count INTEGER NOT NULL DEFAULT 0 CHECK (used_count >= 0),
    updated_at TIMESTAMP WITH TIME ZONE NOT NULL DEFAULT CURRENT_TIMESTAMP,
    PRIMARY KEY (quota_date, scope_type, scope_key)
);

CREATE TABLE rule_agent_task_rate_event (
    id UUID PRIMARY KEY,
    actor_id UUID NOT NULL,
    submitted_at TIMESTAMP WITH TIME ZONE NOT NULL
);

CREATE INDEX idx_rule_agent_task_rate_actor_submitted
    ON rule_agent_task_rate_event (actor_id, submitted_at);
