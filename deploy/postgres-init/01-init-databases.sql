-- 单 PG16 容器同端口双库初始化：在 2C2G 内存约束下省去第二个 PostgreSQL 实例，
-- 同时保持规章库（zhkuagent_rulecheck_e2e）与持久身份库（zhkuagent_rulecheck_identity）物理隔离。
CREATE EXTENSION IF NOT EXISTS vector;
CREATE EXTENSION IF NOT EXISTS pg_trgm;

SELECT 'CREATE DATABASE zhkuagent_rulecheck_identity'
WHERE NOT EXISTS (
    SELECT 1 FROM pg_database WHERE datname = 'zhkuagent_rulecheck_identity'
)\gexec
