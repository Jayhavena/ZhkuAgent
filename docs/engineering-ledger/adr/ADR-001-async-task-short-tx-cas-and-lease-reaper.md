# ADR-001: 异步查证任务采用短事务 CAS + Java 21 虚拟线程双层信号量 + 租约回收器

- **状态**：Accepted（PR 1 已落地）
- **日期**：2026-11-28
- **关联代码与迁移**：`V24__create_rule_agent_task_reliability_tables.sql`、`RuleAgentTaskStore.java`、`JdbcRuleAgentTaskStateRepository.java`、`BoundedVirtualTaskExecutor.java`、`RuleAgentLeaseReaper.java`

## 1. Context & Constraints

- **业务目标**：规则查证任务从受理（`202 Accepted`）到检索/大模型多步推理通常持续数秒至数十秒，且用户可能发生双点重放、并发续答澄清、主动取消，或节点在任务执行途中异常中断（留下僵尸 `RUNNING` 任务）。需要保证零连接池打满、严格状态一致与故障自愈。
- **硬约束**：
  1. **严禁跨外部 I/O 持有数据库连接事务**：数据库默认 Hikari 连接池仅 8–12 个连接，任何外调检索或大模型 HTTP 等待一旦被包进 `@Transactional`，突发慢响应会在数秒内耗尽全部连接导致雪崩；
  2. 单兵维护与本地 WSL2 受控演示环境要求尽可能少引入外部基础中间件；
  3. 必须完整兼容既有前端与评测约定的 `schemaVersion=3` JSON 合同与单机 `InMemory` 快速测试模式。

## 2. Options Considered

| 候选方案 | 并发一致性与故障自愈 | 资源占用与延迟 | 运维复杂度 | 可逆性 |
| --- | --- | --- | --- | --- |
| **方案 A（选型）：短事务 CAS（`REQUIRES_NEW`）+ Java 21 虚拟线程双层信号量 + 租约回收器** | 执行期 DB 活跃连接=0；`version+runId` CAS 拦截迟到写回；租约到期自动重试或收敛 `FAILED` | 虚拟线程按需创建、`admissionSlots`/`concurrencyPermits` 有界背压；PG16 5 项压测共 4.603s | **低**：仅复用 PG16 + 单体内置 `ScheduledExecutorService` | **高**：状态仓储接口 `RuleAgentTaskStateRepository` 已抽象隔离 |
| **方案 B（弃选）：长 `@Transactional` 包裹任务执行周期（内含检索/LLM HTTP）** | 同行锁可串行化单任务，但极易产生长事务死锁和慢查询雪崩 | 10 个并发慢请求即可占满 10 连接的 Hikari 池，阻塞健康检查、登录与快照查询 | **极低**：代码最少 | **高**：但线上稳定性风险不可接受 |
| **方案 C（弃选）：引入独立 RabbitMQ / Redis 作为异步任务队列与分布式锁** | 成熟多实例调度与死信队列 | WSL2 单机增加 2 个常驻中间件容器与网络序列化开销 | **高**：需维护 MQ 投递与 PG 状态两套真相的一致性（Outbox/补偿） | **低**：重塑全链路基础设施 |

## 3. Decision

采用 **方案 A**：将每个异步任务的生命周期强制拆为“短事务 A 抢占 → 无事务虚拟线程执行 → 短事务 B 写回”三段，并辅以有界并发背压与定时租约回收：

1. **短事务边界与双事务隔离**（[`knowledge/src/main/java/com/zhku/knowledge/ruleagent/JdbcRuleAgentTaskStateRepository.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/JdbcRuleAgentTaskStateRepository.java)）：
   - 读写 `TransactionTemplate` 均显式使用 `PROPAGATION_REQUIRES_NEW`；
   - `claimForExecution()`（事务 A）仅执行 `WHERE task_id=? AND run_id=? AND status='QUEUED' AND version=?` 原子 CAS 更新为 `RUNNING` 并写入 `lease_expires_at`，立即提交释放数据库连接；
   - `completeExecution()`（事务 B）按 `WHERE task_id=? AND run_id=? AND status='RUNNING' AND version=?` 写回终态或 `WAITING_USER`，未命中时写入 `TASK_STALE_WRITE_DISCARDED` 审计并丢弃迟到产物；
   - 幂等防重依赖 PG 唯一约束 `uq_rule_agent_task_idempotency`（捕获 `DuplicateKeyException` / SQLSTATE `23505` 回滚后，在全新只读事务重读已提交结果并返回 `duplicate=true`）。
2. **虚拟线程双层信号量背压**（[`knowledge/src/main/java/com/zhku/knowledge/ruleagent/BoundedVirtualTaskExecutor.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/BoundedVirtualTaskExecutor.java)）：
   - `admissionSlots`（默认 8+16=24）拦截突发过载并直接抛出 `RejectedExecutionException`；
   - `concurrencyPermits`（默认 8）限制并发重任务数，并通过 `RuleAgentTraceContext.bindSnapshot()` 跨虚拟线程透传 MDC `trace_id`。
3. **僵尸租约回收**（[`knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentLeaseReaper.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentLeaseReaper.java)）：
   - 借助索引 `idx_rule_agent_task_reaper (status, lease_expires_at)` 扫描超时任务，`retry_count < max_retries` 回退 `QUEUED` 重跑（分配新 `run_id` 与递增 `version`），耗尽则收敛为 `FAILED`（`LEASE_EXPIRED_MAX_RETRIES`）。

## 4. Rejected Rationale

- **为什么否决长 `@Transactional`**：规则查证必须调用检索与外部 LLM HTTP 接口，将 HTTP 耗时纳入 DB 事务必然把数据库连接池拖垮，且无法在进程崩溃或超时后靠旧事务自愈。
- **为什么否决独立 RabbitMQ/Redis**：本项目当前为单实例部署形态且任务上限有界（默认并发 8、最大活跃任务 128）；用 PG16 行级 CAS + 租约索引即可在单一 ACID 事务内同时解决状态流转与幂等约束，避免引入额外的 MQ/Redis 运维与跨系统状态不一致问题。

## 5. Revisit Trigger

当满足任一条件时重新评估引入独立分布式任务队列（如 RabbitMQ / PG `SKIP LOCKED` 多 Worker 池）：

1. 应用扩展至 **多实例无状态水平扩容**（> 1 个后端 JVM 实例同时消费任务，需要跨进程抢占 `QUEUED` 任务而非内存 `Executor` 派发）；
2. 单日异步查证任务量超过 **50,000 次** 或长耗时任务排队持续超过 **1,000**，使 PG 行级租约巡检成为可见写入压力。

## 6. Evidence Links

- PR 1 实证报告与指标：[`docs/engineering-ledger/evidence/pr01-task-reliability/report.md`](../evidence/pr01-task-reliability/report.md)、[`docs/engineering-ledger/evidence/pr01-task-reliability/metrics.json`](../evidence/pr01-task-reliability/metrics.json)、[`docs/engineering-ledger/evidence/pr01-task-reliability/cases.json`](../evidence/pr01-task-reliability/cases.json)
- 核心迁移与实现：[`V24__create_rule_agent_task_reliability_tables.sql`](../../../knowledge/src/main/resources/db/migration/V24__create_rule_agent_task_reliability_tables.sql)、[`RuleAgentTaskStore.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentTaskStore.java)
- 真实 PG16 复现命令：
  ```bash
  ZHKU_DB_PASSWORD="$TEMP_PW" ./mvnw -pl knowledge -Dmaven.repo.local=/mnt/c/Users/nangua/.m2/repository -o test \
    -Dzhku.db.url=jdbc:postgresql://127.0.0.1:55436/zhkuagent_rulecheck_e2e \
    -Dtest=RuleAgentTaskReliabilityTempDbTest
  ```
