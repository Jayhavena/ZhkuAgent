# PR 1 异步任务状态机与并发可靠性实证报告

- **验证级别**：`REAL_PG16 + SIMULATED_REPLAY`（`pgvector/pgvector:0.8.6-pg16-bookworm` 临时容器，完整 `V1`–`V25` 迁移含 `V24` 三张可靠性表）
- **核心目标**：将规则查证异步任务从纯内存 `ConcurrentHashMap` 升级为 PostgreSQL 16 短事务乐观锁 CAS 状态机 + 幂等防重 + 租约回收 + 只追加审计日志，同时严格保持既有 `schemaVersion=3` 外部契约零破坏。

## 1. 实测验证结果汇总

| 验收套件 | 环境 | 用例数 | 结果 | 耗时 | 核心验证结论 |
| --- | --- | ---: | --- | ---: | --- |
| `RuleAgentTaskReliabilityTempDbTest` | 真实 PG16 临时库 | 5 | 5 Pass / 0 Fail | 4.603 s | V1–V25 迁移、执行期 Hikari 活跃连接=0、6 线程同键 23505 去重、6 线程异键 CAS 1 胜 5 冲突、僵尸回收与 `TASK_STALE_WRITE_DISCARDED` |
| `RuleAgentSimulatedChainTempDbHttpTest`（2 个直连 HTTP 方法） | 真实 PG16 临时库 + 已审核 2025 资料 | 2 | 2 Pass / 0 Fail | 13.40 s | 真实身份 + CSRF 403 + 413 超限 + 4 线程并发创建去重 + 取消后迟到结果保持 `STOPPED` + 跨主体 404（`SIMULATED_ENGINEERING_REPLAY`） |
| `RuleAgentTaskReliabilityJdbcTest` | H2 PostgreSQL 模式 + V24 | 5 | 5 Pass / 0 Fail | 0.747 s | 虚拟线程 MDC、`schemaVersion=3` 未知字段向后兼容、`BoundedVirtualTaskExecutor(2,1)` 第 4 个任务触发背压拒绝 |
| `RuleAgentP0ReliabilityHttpTest` | H2 PostgreSQL 模式 + V24 | 1 | 1 Pass / 0 Fail | 1.959 s | `Idempotency-Key` + `X-Trace-Id` 透传、4 线程并发续答去重/CAS、6 条按序审计事件与 400/401 边界 |

## 2. 关键可靠性组件实证拆解

1. **三段式短事务边界（`HikariPoolMXBean.getActiveConnections() == 0`）**：`RuleAgentTaskStore.execute()` 先通过 `PROPAGATION_REQUIRES_NEW` 短事务 A 完成 `QUEUED -> RUNNING` 抢占并立即提交释放连接；进入 `Work.run()` 时在真实 PG16 上实测 `HikariPoolMXBean.getActiveConnections() == 0` 且 `TransactionSynchronizationManager.isActualTransactionActive() == false`，确保后续外部检索/模型调用绝不占死连接池。
2. **双层并发防重与 CAS 栅栏**：
   - 同 `idempotency_key` 6 线程并发创建与续答：PostgreSQL 唯一约束 `uq_rule_agent_task_idempotency`（SQLSTATE `23505`）回滚后，在独立新只读事务重读获胜记录返回 `duplicate=true`，零 500；同键篡改载荷精准返回 `409 CONFLICT`。
   - 异键 6 线程并发续答同一等待澄清任务：`WHERE task_id=? AND status='WAITING_USER' AND version=? AND continuation_token=?` 乐观锁确保仅 1 胜、5 个 `CONFLICT`。
3. **僵尸任务租约回收与迟到写回拦截**：推进时钟超越 `lease_expires_at` 后，`RuleAgentLeaseReaper.reapOnce()` 将未超限任务回退 `QUEUED` 重跑；原僵死线程苏醒后尝试写回时被 `run_id + version` 双重 CAS 拦截并记入 `TASK_STALE_WRITE_DISCARDED`。达到 `max_retries=2` 后准确收敛至 `FAILED`（`LEASE_EXPIRED_MAX_RETRIES`）。

## 3. 未验证边界声明（诚实披露）

- `RuleAgentSimulatedChainTempDbHttpTest` 采用 `SIMULATED_ENGINEERING_REPLAY` 模式，`providerCalls=0`、`modelAttemptCount=0`，不代表公网在线大模型问答通过。
- 本轮运行 `RuleAgentSimulatedChainTempDbHttpTest` 覆盖了 2 个直连 HTTP 临时库用例；`sameChainThroughRepoNginxProxyWithActualProxiedResponses` 未在本次 `-Dtest` 过滤中重跑。
- 僵尸回收采用可控 `Clock` 与线程门闩确定性触发，未做长时跨进程 `kill -9` 混沌压测。

## 4. 一键复现命令

```bash
# 1. 离线快速回归（H2 PostgreSQL 模式 + V24 + HTTP 全链路）
./mvnw -pl knowledge -Dmaven.repo.local=/mnt/c/Users/nangua/.m2/repository -o test \
  -Dtest=RuleAgentTaskReliabilityJdbcTest,RuleAgentP0ReliabilityHttpTest

# 2. 真实 PG16 临时库复现（避开 54329 演示库）
TEMP_PW=$(cat /proc/sys/kernel/random/uuid)
docker run -d --name zhku-pr1-pg16 -p 127.0.0.1:55436:5432 \
  -e POSTGRES_USER=zhkuagent -e POSTGRES_DB=zhkuagent_rulecheck_e2e \
  -e POSTGRES_PASSWORD="$TEMP_PW" pgvector/pgvector:0.8.6-pg16-bookworm
ZHKU_DB_PASSWORD="$TEMP_PW" ./mvnw -pl knowledge \
  -Dmaven.repo.local=/mnt/c/Users/nangua/.m2/repository -o test \
  -Dzhku.db.url=jdbc:postgresql://127.0.0.1:55436/zhkuagent_rulecheck_e2e \
  -Dtest=RuleAgentTaskReliabilityTempDbTest
docker rm -f zhku-pr1-pg16
```
