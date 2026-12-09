# 任务创建容量校验原子化与崩溃点恢复实证

2026-12-03，基线 `c86c7ac9`，伴随提交 `99506d8ed9904931d5f7ed9204ebebd11ec13e04`，Java 21，专用一次性 PostgreSQL 16（`pgvector/pgvector:0.8.6-pg16-bookworm`）与 H2 2.3（PostgreSQL 兼容模式）。旧 `createTask` 在 READ COMMITTED 下用无锁 `count(*)` 判容量，判断与插入之间可被并发穿透；新版 `V29` 建立 `rule_agent_capacity_lock`，固定按 `'GLOBAL'` → `'ACTOR:<uuid>'` → `rule_agent_task(task_id)` 顺序加锁，并在锁内按「清理过期幂等 → 重查幂等 → 判容量 → 插入任务/幂等/审计」执行，使满容量同键重试仍复用原任务。

**基线口径（Review P2 #4）**：本文只有 PG16 同库 `atomicCapacityLockEnabled=false` vs `true` 的容量对照属于 **measured baseline**（全局 `maxTasks=3`、主体 `maxTasksPerActor=2`）。H2/InMemory 对照、紧容量/跨动作设计推演、以及 Crash 1/2/3 与双宿主恢复历史风险都不是消融基线：H2/InMemory 用例始终启用锁与 `monitor`，崩溃恢复则依赖 Milestone 1 `ADR-018` 已加入 `RuleAgentTaskStore` 的孤儿补捞，未关闭恢复做对照。这些内容在 `cases.json` 分别标为 `hypothetical_failure_mode` 与 `pre_p0b1_failure_mode`。

| 验证组件 | 实测观测结果 |
| --- | --- |
| 容量消融（PG16，同库开关，measured baseline） | 全局 `maxTasks=3`、8 轮 × 10 线程栅栏并发：`atomicCapacityLockEnabled=false` 为 `baseline_global_oversub_rounds=8`（`8/8`）、`baseline_global_max_active=10`；`true` 为 `0/8`、`candidate_global_max_active=3`。主体 `maxTasksPerActor=2`：基线 `8/8`、峰值 `10`；候选 `0/8`、`candidate_actor_max_active=2`。 |
| 跨动作共享 `maxRequestKeys`（PG16） | `'GLOBAL'` 容量锁由 `createTask`、`submitClarification`、`recordCancelRequest` 共同持有，总锁序为 `rule_agent_capacity_lock('GLOBAL') -> rule_agent_capacity_lock('ACTOR:<uuid>') -> rule_agent_task(task_id)`。`createTask + recordCancelRequest` 与 `createTask + submitClarification` 各 5 轮同栅栏竞态：每轮严格 1 胜 1 败，`cross_action_key_oversub=0`，零 SQL 死锁。 |
| 紧容量幂等与失败拦截（PG16） | `maxTasks=1, maxTasksPerActor=1`、10 线程同键：`dup_at_cap_created=1`、`dup_at_cap_reused=9`、`0` 个误报 `CAPACITY`、DB 仅 `1` 条活动行；同键不同请求指纹抛 `Code.CONFLICT`。顺序正确性说明属于设计推演，未构造错误顺序对照组。 |
| 创建延迟（PG16，160 次加锁尝试） | 16 轮 × 10 线程的候选锁路径：`candidate_p50_ms=15`、`candidate_p95_ms=24`、`candidate_max_ms=27`。样本只统计 `V29` 路径，不含旧基线；因此本表只声明候选绝对延迟，不宣称相对旧路径的毫秒级净开销。 |
| 崩溃点 1/2/3（PG16） | Crash 1（提交 `QUEUED` 后、`schedule(...)` 前）`crash1_recovery_ms=122`；Crash 2（已入执行器但 `claimForExecution(...)` 前丢弃命令，正常 `kind=A` 夹具、无 raw SQL 改 `conditions_json`，`crash2DispatchedCount=1` 证明确实调用过 `schedule`）`crash2_recovery_ms=96`；Crash 3（Host A 抢占后租约过期，reaper 重置 `QUEUED` 并生成 retry `runId`，重派再失败，Host B 接管）`crash3_recovery_ms=112`。三者均收敛为 `RESOLVED`（其中 Crash 1 与 Crash 3 显式校验 `TASK_COMPLETED=1`，Crash 2 校验 `crash2DispatchedCount=1`、单次恢复与终态行状态）。Crash 3 在 Host B worker **仍持有 `RUNNING`** 时注入两类迟到写：仅 `runId` 错误（`staleRunId, currentDbVersion`）与仅 `dbVersion` 落后（`currentRunId, currentDbVersion-1`），两次均返回 `false`、状态保持 `RUNNING`、版本不推进，`TASK_STALE_WRITE_DISCARDED` 累计 2 条；最终 `RESOLVED` 前零 corrupted writes，终态后旧 `(runId_1, dbVersion=1)` 写入再被拒绝。 |
| 双宿主竞争（PG16） | 6 条无租约 `QUEUED` 由两套独立仓储/执行器并发巡检：`dual_host_batch_ms=145`、`dual_host_tasks=6`、`hostA_count=4`、`hostB_count=2`；每任务恰好执行 `1` 次、`TASK_COMPLETED=1`。首任务 worker 在 `RUNNING` 时同样注入仅 `runId` 错误与仅 `dbVersion` 落后两类迟到写，均被在途 CAS 拒绝，完成后迟到终态写继续被拒绝并记录 `TASK_STALE_WRITE_DISCARDED`。 |
| PG16 测试矩阵 | 独立 `RuleAgentTaskReliabilityTempDbTest` **19/19**（`durationMs=21833`、`cleanupConfirmed=true`，含 `V29` 迁移）；`--preset core` **4/4 类 25/25**（`KnowledgeSchemaTest` 1/`17566 ms`、`RetrievalSchemaTest` 1/`17093 ms`、`RuleAgentTaskReliabilityTempDbTest` 19/`22185 ms`、`RuleHybridRetrievalTempDbTest` 4/`18693 ms`，`cleanupConfirmed=true`）。 |
| 离线与门禁（`MOCK_OR_H2`） | 定向 7 类可靠性套件 **88/88**（`RuleAgentTaskReliabilityJdbcTest` 21、`RuleAgentTaskStoreTest` 26、`RuleAgentP0ReliabilityHttpTest` 1、`HybridOnlineRuleAgentPipelineTest` 14、`RuleAgentRunDeadlineTest` 6、`RuleAgentRunTraceTest` 11、`RuleAgentTaskObserverContractTest` 9，0 失败/错误/跳过）；清理后默认离线门禁 `agent-runtime` **42**（5 suites）+ `knowledge` **1,740**（225 suites）= **1,782**，0 失败/错误/跳过；核心回归**346 项 / 21 条**通过（`scope: OFFLINE_OR_LOOPBACK_NOT_MODEL_QUALITY`）。 |

## 净收益与代价

- **净收益**：在唯一 measured baseline（PG16 同库开关）中，全局与主体容量超发均从 `8/8` 轮降为 `0/8`，峰值从 `10` 收敛到 `3` 与 `2`；紧容量下同键重试保持 `1` 创建 + `9` 复用，跨动作竞态 `cross_action_key_oversub=0`，证明「先幂等后容量」与统一 `GLOBAL` 锁序没有牺牲去重或引入死锁。
- **代价**：每次创建增加 1–2 次按主键的行锁读（主体首次缺失时多一次插入）。候选 `p95=24 ms`、`max=27 ms` 是当前单机、10–12 线程突发下的绝对快照；本轮没有采集旧基线的创建延迟，因此不能据此声称锁带来的延迟增量具体是多少。
- **恢复语义**：三个崩溃点与双宿主竞争复用 ADR-018 的孤儿补捞与在途/终态双层 CAS 栅栏，没有新增第二套恢复路径；`V29` 只负责创建临界区。

## 未验证边界（诚实声明）

- 只在**单个 Docker PG16 实例**上验证，未覆盖多可用区、跨库分片或多区域 active-active；单 `'GLOBAL'` 行锁的吞吐上限未做长稳压测。
- 并发突发为 **10–12 线程**，受 Hikari 连接池上限（`12`）约束；更高线程数下的锁等待与排队形态未测。
- 三个崩溃点通过**可控时钟与虚拟崩溃（丢弃命令、停止重派）**模拟，不是对操作系统进程执行 `SIGKILL`；双宿主为**单 JVM 内两个独立 `RuleAgentTaskStore`/仓储实例**，不是两台真实主机。
- H2/InMemory 用例在锁/`monitor` 开启状态下运行，未关闭锁做同库消融，因此不能把其历史风险数值当作 measured baseline。
- 未调用公网大模型 API，在线问答质量、Token 与端到端延迟均标 **`PENDING_ONLINE_EVAL`**，不得由此推断在线收益。
- 未重跑全部纯 `tempdb` 类、未做长时间混沌压测、未在远端 GitHub Actions Runner 复跑。

## 复现

```bash
# 1. 定向离线 7 类可靠性套件（H2 PostgreSQL 模式 + InMemory + HTTP），实测 88/88
mvn -B -pl knowledge -am -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=RuleAgentTaskReliabilityJdbcTest,RuleAgentTaskStoreTest,RuleAgentP0ReliabilityHttpTest,HybridOnlineRuleAgentPipelineTest,RuleAgentRunDeadlineTest,RuleAgentRunTraceTest,RuleAgentTaskObserverContractTest test

# 2. 真实 PG16 一次性临时库（V1–V29 迁移 + 容量消融 + 三崩溃点 + 双宿主）
PYTHONDONTWRITEBYTECODE=1 python3 knowledge/scripts/run_tempdb_suite.py \
  --classes RuleAgentTaskReliabilityTempDbTest --summary target/tempdb-p0b2-summary.json
PYTHONDONTWRITEBYTECODE=1 python3 knowledge/scripts/run_tempdb_suite.py \
  --preset core --skip-compile --summary target/tempdb-p0b2-core-summary.json

# 3. ADR-017 默认离线门禁与核心回归（clean 后实测 42 + 1,740 = 1,782）
mvn -B -pl knowledge -am clean test
PYTHONDONTWRITEBYTECODE=1 python3 knowledge/scripts/verify_core_regression.py \
  --reports knowledge/target/surefire-reports --summary target/core-regression-summary.json
PYTHONDONTWRITEBYTECODE=1 python3 knowledge/scripts/verify_offline_gate.py \
  --agent-runtime-reports agent-runtime/target/surefire-reports \
  --knowledge-reports knowledge/target/surefire-reports \
  --min-agent-runtime 42 --min-knowledge 1700 --summary target/offline-gate-summary.json
```

`V29` 为只追加锁表迁移（`scope_key VARCHAR(80) PRIMARY KEY` + `'GLOBAL'` 种子）。回退应用层时可用包级开关 `atomicCapacityLockEnabled=false` 做同库对照，或常规 `git revert` 恢复应用提交；保留 `V29` 空表对既有任务表与查询无副作用。
