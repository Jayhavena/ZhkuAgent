# 普通 QUEUED 孤儿任务数据库补捞与反压保护实证

2026-12-03，基线 `466c9302`，Java 21，专用临时 PostgreSQL 16（`pgvector/pgvector:0.8.6-pg16-bookworm`）和 H2 2.3（PostgreSQL 兼容模式）。改动前普通 `QUEUED` 任务若在落库后、`schedule` 前崩溃或重派失败即无后续巡检入口；新版要求实现 `PermitAwareExecutor` 并在巡检入口同步锁定 `concurrencyPermits` 与 `admissionSlots` 许可，再用 `FOR UPDATE SKIP LOCKED` 推进为 `RUNNING` 异步执行、在 `Work.run` 前（含 `factory.open` 异常或复查异常与 `Error` 退出时）复核租约归属及 `leaseExpiresAt/expiresAt`、在 `lifecycleLock` 与 `RuntimeSlot` 锁内串行化关闭/停机/遗弃句柄并强制 `dbVersion` 高水位防倒退、保留晚到澄清回复、把已提交 `reaped` 批次拆成「先停机记终态、再逐任务重派」两遍且单条重派异常仍走抑制异常链继续处理后续行、`RuleAgentLeaseReaper.safeSweep()` 捕获 `Throwable` 使瞬时派发错误不再永久取消周期巡检，并于派发失败或关闭退让时回退 `QUEUED`、租约或总有效期到达（`<=`）时统一收敛释放配额。

| 验证组件 | 实测观测结果 |
| --- | --- |
| 场景 A（提交落库后崩溃恢复，PG16） | `+2s`（未满 `5s` 宽限期）`recovered=0`，行保持 `QUEUED/v0`；同步已取消 `QUEUED` 收尾为 `STOPPED` 且 `Work` 调用=0。`+6s` 后单轮 `recovered=1`，**实测恢复耗时 `199 ms`**（存档报告 `target/tempdb-p0-orphan-surefire.xml` `<system-out>` 记录），`WAITING_USER/v2/retry_count=0`，`TASK_CLAIMED` 含 `recoveredOrphan=true`，执行器全额 `20` 槽位无泄漏。 |
| 场景 B（租约过期重置后宕机恢复，PG16） | 过期重置 `runId2/QUEUED` 未重派后由 Host 2 接管：`+1s`（`<2s` 宽限期）不抢占，`+3s` 后单轮 `recovered=1`，**实测恢复耗时 `97 ms`**（`target/tempdb-p0-orphan-surefire.xml` `<system-out>` 记录）；旧运行 `(runId1, v1)` 迟到写回返回 `false` 并记入 `TASK_STALE_WRITE_DISCARDED`。 |
| 场景 C（双宿主并发补捞与防重栅栏，PG16） | 6 条超期孤儿 `QUEUED` 由两个独立 `RuleAgentTaskStore`+`BoundedVirtualTaskExecutor(4,4)` 并发巡检，一轮 `hostA=2, hostB=4`（合计 `6`），**总恢复耗时 `952 ms`**（`target/tempdb-p0-orphan-surefire.xml` `<system-out>` 记录）；每任务精确执行 1 次、审计 3 条且伪造写回被 CAS 拦截，双宿主执行器 `8/8` 槽位均完整归还。 |
| 场景 D（反压限流、自定义执行器防护与派发失败回退，PG16） | `BoundedVirtualTaskExecutor(2,2)` 被 2 条在途任务占满并发时，`availableExecutionHeadroom()=0`（仍留 2 个前台缓冲槽），巡检 `recovered=0` 且 3 条 `QUEUED` 行零抢占；释放后首轮按 `maxConcurrent=2` 限流拾取 `2` 条（DB 精确剩 1 条 `QUEUED`），次轮拾取最后 `1` 条，**分级恢复耗时 `170 ms`**（`target/tempdb-p0-orphan-surefire.xml` `<system-out>` 记录）。未实现 `PermitAwareExecutor` 的自定义执行器直接跳过补捞（行保持 `QUEUED/v0`）；实现 `PermitAwareExecutor` 的拒绝桩下保留许可计数归零（`0`）、CAS 回退 `QUEUED/v2/retry_count=0` 并记录 `TASK_DISPATCH_RELEASED`，随后健康宿主二次补捞完成。 |
| 关闭竞态、异常清槽排空与双线程 `CyclicBarrier` 并发交错（PG16 + H2 + 内存） | `lifecycleLock` 保证孤儿刚抢占后遇 `close()` 回退为 `QUEUED/v4`（`TASK_DISPATCH_RELEASED`）且 `0` 次调用 `factory.open`；Round 4 用例验证派发拒绝前后两顺序调用 `cancel()` 与 `scheduleRetry == false` 后取消，`Round 5` 进一步在 H2/InMemory 用 **40 轮（>32 名额）** 与在 PG16 用 **12 轮**双线程 `CyclicBarrier` 真并发压测 `cancel()` 与派发拒绝交错竞争 `RuntimeSlot`，均保持 `registeredCount=0`、`ticketCount=0`；`activeDbVersion` 高水位在清槽后仍拦住 `create(v0)` 倒退；`factory.open` 抛 `CancellationException` 后复查 `findTaskForExecution` 再抛异常以及 `factory.open` 直接抛 `AssertionError` 均由 `executeClaimed` 外层 `finally` 清槽排空（零 `TASK_STALE_WRITE_DISCARDED`、零 `activeJobs` 泄漏）；`message()` 晚到注册保真 `"A"` 与 `RESOLVED`；Round 6 进一步把 `reapExpiredLeases()` 的 `RETRY` 重派分支 `scheduleRetry(retryTicket)` 包进 `try/finally`，自定义执行器抛出非 `RejectedExecutionException` 的 `IllegalStateException` 或返回 `false` 时均先清 `targetSlot` 未启动上下文并按需终止再传播，两仓储测试探针同步收紧为断言 `((Future<?>)queuedProbeTask).get()` 与 `failProbe.get()==false`；两仓储 `RUNNING` 巡检统一对齐 `lease_expires_at <= now OR expires_at <= now`。最终轮进一步把已提交 `reaped` 批次拆为两遍：Pass 1 先向全部过期/已停/失败旧本地上下文发停止通知并记终态，Pass 2 在 `lifecycleLock` 内逐任务重派 `RETRY`，单条派发异常走抑制异常链，保证首条重派异常不再跳过后续行的停机与重排；`safeSweep()` 改为捕获 `Throwable`（仅当直接或抑制异常含 `VirtualMachineError` 时重抛）并记录非 VM 错误，使瞬时 `AssertionError` 等不会永久取消 `scheduleWithFixedDelay`。最终编辑进一步让 `reapExpiredLeases()` Pass 2 独立跟踪 `VirtualMachineError vmFailure`：即使 `enableSuppression=false` 时先抛出的非 VM 异常（如 `RuleAgentTaskStore.Failure`）也不会吞掉后续 `OutOfMemoryError`/VM 错误；对应周期巡检测试 `codexFinalOrphanDispatchErrorDoesNotDisablePeriodicReaper` 在推进时钟前先等待 `failedDispatchAttempts() >= 1` 且 `QUEUED` 回退已提交（`dbVersion > seeded.dbVersion()`），消除与 `releaseClaimedOrphan()` 的测试时钟竞态。 |
| 离线与 PG16 核心矩阵 + CI 门禁 | 真实 PG16 `RuleAgentTaskReliabilityTempDbTest` **17/17**（`durationMs=33,121`、`cleanupConfirmed=true`、含 `V28` 迁移与 `idx_rule_agent_task_queued_orphan` 核验）、`--preset core` **4/4 类 23/23**（`KnowledgeSchemaTest` 1/`24,019 ms`、`RetrievalSchemaTest` 1/`24,277 ms`、`RuleAgentTaskReliabilityTempDbTest` 17/`31,836 ms`、`RuleHybridRetrievalTempDbTest` 4/`27,727 ms`，均 `cleanupConfirmed=true`、零泄漏容器且共享 `zhkuagent-postgres` 未受触碰）；定向离线 7 类可靠性回归 **81/81**（`RuleAgentTaskReliabilityJdbcTest` 17、`RuleAgentTaskStoreTest` 26、`RuleAgentRunDeadlineTest` 6、`RuleAgentRunTraceTest` 11、`RuleAgentTaskObserverContractTest` 9、`RuleAgentP0ReliabilityHttpTest` 1、`HybridOnlineRuleAgentPipelineTest` 11，0 失败/错误/跳过）；清理后默认离线门禁 `agent-runtime` **42** + `knowledge` **1,721** = **1,763**（0 失败/错误/跳过，`verify_core_regression.py` `346 / 21` 通过、`verify_offline_gate.py` 通过，`knowledge.suites=225`、`agentRuntime.suites=5`）。 |

全部测试使用确定性工作替身与可控时钟，未调用公网大模型 API，标注 `PENDING_ONLINE_EVAL`；多宿主竞争在单 JVM 内双 `RuleAgentTaskStore`/`JdbcRuleAgentTaskStateRepository` 实例并发事务模拟，未做跨操作系统进程 `kill -9` 长时混沌压测，亦未重跑全部 `74` 个纯 `tempdb` 类与远端 GitHub Actions Runner。此外，`target/tempdb-*.json` 摘要仅记录类计数与容器总耗时，本轮实测的 `RuleAgentTaskReliabilityTempDbTest` 完整 17 项 XML（含场景 A/B/C/D 毫秒耗时及 `hostA/hostB` 分配 `<system-out>`）已归档于 `target/tempdb-p0-orphan-surefire.xml`。

## 复现

PG16 临时库命令使用独立一次性容器运行，严格避开端口 `54329` 与原共享演示库。

```bash
# 1. 定向离线 7 类可靠性套件（H2 PostgreSQL 模式 + InMemory + HTTP），实测 81/81
mvn -B -pl knowledge -am -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=RuleAgentTaskReliabilityJdbcTest,RuleAgentTaskStoreTest,RuleAgentRunDeadlineTest,RuleAgentRunTraceTest,RuleAgentTaskObserverContractTest,RuleAgentP0ReliabilityHttpTest,HybridOnlineRuleAgentPipelineTest test

# 2. 真实 PG16 专用临时库隔离运行并留存 Surefire XML（含 V1-V28 迁移、场景 A/B/C/D 及 Round 2-6 加固回归）
PYTHONDONTWRITEBYTECODE=1 python3 knowledge/scripts/run_tempdb_suite.py \
  --classes RuleAgentTaskReliabilityTempDbTest --summary target/tempdb-p0-orphan-summary.json
cp knowledge/target/surefire-reports/TEST-com.zhku.knowledge.ruleagent.RuleAgentTaskReliabilityTempDbTest.xml target/tempdb-p0-orphan-surefire.xml
PYTHONDONTWRITEBYTECODE=1 python3 knowledge/scripts/run_tempdb_suite.py \
  --preset core --skip-compile --summary target/tempdb-core-summary.json

# 3. ADR-017 默认离线 CI 门禁与校验器（clean 后实测 42 + 1,721 = 1,763）
mvn -B -pl knowledge -am clean test
PYTHONDONTWRITEBYTECODE=1 python3 knowledge/scripts/verify_core_regression.py --reports knowledge/target/surefire-reports --summary target/core-regression-summary.json
PYTHONDONTWRITEBYTECODE=1 python3 knowledge/scripts/verify_offline_gate.py --agent-runtime-reports agent-runtime/target/surefire-reports --knowledge-reports knowledge/target/surefire-reports --min-agent-runtime 42 --min-knowledge 1700 --summary target/offline-gate-summary.json
```

`V28` 为只追加索引迁移（`idx_rule_agent_task_queued_orphan`）。如需回退应用代码，使用常规 `git revert` 恢复应用层提交并可安全保留 `V28` 已建索引与历史记录。
