-- 并发创建任务时通过全局锁行与主体锁行串行化容量校验，避免 READ COMMITTED 下 count(*) 竞态超发。
CREATE TABLE rule_agent_capacity_lock (
    scope_key VARCHAR(80) PRIMARY KEY
);

INSERT INTO rule_agent_capacity_lock (scope_key) VALUES ('GLOBAL');
