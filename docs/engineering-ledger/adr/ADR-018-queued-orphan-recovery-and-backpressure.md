# ADR-018 普通 QUEUED 孤儿任务数据库补捞与执行器反压保护

## 1. Context & Constraints

- **业务目标**：在 [ADR-015](ADR-015-multi-instance-lease-and-cancel.md) 多实例租约回收与持久化取消的基础上，补齐「任务首次提交或租约重置为普通 `QUEUED`（`cancel_requested_at IS NULL`、`lease_expires_at IS NULL`）并落库后，但在本地 `schedule` / `execute` 启动前进程崩溃或因背压延期未入队」的恢复与终态收敛窗口，避免任务永久滞留 `QUEUED` 或长期占用容量配额。
- **硬约束**：
  - 严禁重构无关模块，严禁修改前端、通用 `agent` 模块、MCP、`schemaVersion=3` 契约或已生效历史迁移 `V1`–`V27`；
  - 必须在向数据库拾取普通 `QUEUED` 行之前先锁定本地实际执行许可（含 `concurrencyPermits` 与 `admissionSlots`），禁止未实现许可预留契约的自定义执行器参与后台补捞，也禁止先无界捞取再丢进内存排队槽造成前台插队或资源超卖；
  - 保持现有幂等去重、持久化取消优先、`runId + version` 迟到写入拦截以及任务有效期配额语义，同时兼容 PostgreSQL 16 与 H2 2.3 PostgreSQL 模式。

## 2. Options Considered

| 候选方案 | 效果与恢复能力 | 资源与延迟影响 | 运维复杂度与可逆性 |
| --- | --- | --- | --- |
| **方案 A（选型）**：`PermitAwareExecutor` 契约（`BoundedVirtualTaskExecutor.ExecutionPermit` 同步锁定 `concurrencyPermits` + `admissionSlots`）+ 短事务 `FOR UPDATE SKIP LOCKED` 推进 `RUNNING` + 开跑前/工厂异常/复查失败 `LEASE_LOST` 与外层 `finally` 清槽排空（含 `<=` 对齐）+ `lifecycleLock`/`RuntimeSlot` 锁串行停机与 `dbVersion` 高水位 + 澄清回复保真 + 派发失败 CAS 回退 `QUEUED` | 先锁定真实并发执行槽再按需 lock & claim，阻断前台插队与自定义执行器绕过；`close()` 与孤儿/重试激活派发共用 `lifecycleLock`，`cancel`/`reap`/`close` 与清槽共用 `RuntimeSlot` 锁，`activeDbVersion` 无条件按高水位单调递增，`executeClaimed` 外层 `finally` 兜底覆盖 `Error` 与复查异常零观察器泄漏，`RETRY` 重派遇到非 `RejectedExecutionException` 抛错或返回 `false` 时也先清未启动上下文与观察器名额再传播；两仓储与开跑检查统一 `<=` 边界即时收敛 | 新增 1 条复合 B-Tree 索引 `V28`，按 `orphanQueueGracePeriod`（默认 `5s`）避免与同进程正常 `schedule` 争抢，PG16 实测单任务恢复耗时 `97–199 ms`（6 并发 `952 ms`、反压分级 `170 ms`） | 仅在 `ruleagent` 增加接口与增量索引 `V28`，无外部中间件；回退只需 Git revert 应用层（保留 `V28` 索引无副作用） |
| **方案 B（弃选）**：仅预留入队名额 `admissionSlots` 或允许普通 `Executor` 绕过预留 | 前台提交可抢走 `concurrencyPermits`，导致已被标 `RUNNING` 的孤儿任务在本地排队超时被回收后仍重复进入 `Work.run`；未实现预留的执行器会按 `reaperBatchSize` 无界捞取 | 易触发单机超卖、重复外调与无界积压 | 中，无法从根源保证多机协同与反压 |
| **方案 C（弃选）**：引入 Redis / RabbitMQ 外部延迟队列或独立调度中间件 | 可做跨进程投递，但与当前「以 PG16 状态表为唯一真相」架构分裂 | 增加常驻进程、网络序列化与 DB/MQ 双写一致性治理成本，违反单机轻量运维约束 | 高，不符合单人维护约束 |

## 3. Decision

采用 **方案 A**：

1. **增量索引**：新增 [V28__add_rule_agent_orphan_queued_index.sql](../../../knowledge/src/main/resources/db/migration/V28__add_rule_agent_orphan_queued_index.sql)，为 `rule_agent_task` 建立标准 B-Tree 复合索引 `idx_rule_agent_task_queued_orphan (status, cancel_requested_at, updated_at, task_id)`，兼顾 PG16 与 H2 2.3。
2. **双层信号量预留与安全门禁**：在 [RuleAgentTaskStore.java](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentTaskStore.java) 定义 `ExecutionPermit` 与 `PermitAwareExecutor` 契约，并在 [BoundedVirtualTaskExecutor.java](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/BoundedVirtualTaskExecutor.java) 实现 `tryReserveExecutionPermits(int)` 与 `executeReserved(...)`：预留时同时获取 `concurrencyPermits` 与 `admissionSlots` 且总占用不超过 `maxConcurrent`（前台队列缓冲保持独立），确保前台提交无法插队抢走预留执行槽；未消费或提交失败时幂等同步释放两层信号量。未实现 `PermitAwareExecutor` 的自定义执行器跳过后台孤儿补捞。
3. **短事务原子拾取、派发回退、TTL 防旁路与过期配额回收**：
   - 在 [RuleAgentTaskStateRepository.java](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentTaskStateRepository.java)、[JdbcRuleAgentTaskStateRepository.java](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/JdbcRuleAgentTaskStateRepository.java) 与 [InMemoryRuleAgentTaskStateRepository.java](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/InMemoryRuleAgentTaskStateRepository.java) 扩展 `ReliabilityConfig.orphanQueueGracePeriod`（默认 `5s`，支持 HTTP 配置属性 `zhku.rule-agent-http.orphan-queue-grace-ms`），实现 `claimOrphanQueuedTasks`（`FOR UPDATE SKIP LOCKED` + 同事务 CAS 推进 `RUNNING` 并记录 `recoveredOrphan=true` 的 `TASK_CLAIMED` 审计）与 `releaseClaimedExecutionToQueued`（派发失败 CAS 回退 `QUEUED`，不消耗 `retry_count` 且保留并发取消意图，记录 `TASK_DISPATCH_RELEASED` 审计）。
   - `claimForExecution` 与 `claimOrphanQueuedTasks` 的 `WHERE` / CAS 均强制校验 `expires_at > now`，且 `reapExpiredLeases` 对 `QUEUED` 与 `RUNNING` 统一采用 `lease_expires_at <= now OR expires_at <= now`（即 `!now.isBefore(...)`），与开跑前检查完全对齐：一旦租约到期或超过总有效期即当拍回收（超期 `RUNNING` 直接收敛为 `FAILED / TASK_EXPIRED` 并记 `TASK_EXPIRED_FAILED`），防止超期任务被重排回 `QUEUED` 或在 `RUNNING` 滞留占配额。
4. **Reaper 顺序、生命周期关闭同步、句柄高水位与观察器零泄漏**：[RuleAgentTaskStore.java](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentTaskStore.java) 与 [RuleAgentLeaseReaper.java](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentLeaseReaper.java) 先按预留许可补捞既有超期普通 `QUEUED` 孤儿，再回收已取消排队、已过期排队与过期/超 TTL `RUNNING` 租约；`lifecycleLock` 将 `close()` 与 `claimAndDispatchOrphans`（激活与本地派发）及 `RETRY` 重派严格串行（DB `releaseClaimedExecutionToQueued` 回退置于锁外），确保 `close()` 后不再激活槽位或触发工厂；`Ticket` 直接携带 `RuntimeSlot`，`cancel`、`reapExpiredLeases`、`close` 与 `abandonUnstartedContext`/`abandonIfActiveOrStopped` 共用槽位锁消除停机/清槽竞态；`RuntimeSlot.activate` 无条件校验 `dbVersion > activeDbVersion` 防止高水位倒退；`executeClaimed` 外层 `try/finally` 在 `factory.open` 抛出 `RuntimeException`/`Error` 及后续 `checkPreWorkState` 复查异常等全部退出路径上兜底清槽并幂等终止发布 `RUN_TERMINATED`，防止 `AgentRunObservationDispatcher` 32 名额泄漏；`ensureTurnRecorded(..., true)` 保留晚到 `message()` 的真实用户回复。`reapExpiredLeases()` 将已提交的 `reaped` 批次拆为两遍：Pass 1 先向全部过期/已停/失败旧本地上下文发停止通知并记录终态，Pass 2 在 `lifecycleLock` 内逐任务重派 `RETRY`，单条派发异常以抑制异常链保留并继续处理后续行；Pass 2 同时独立跟踪 `VirtualMachineError vmFailure`，即使 `enableSuppression=false` 时先抛出的非 VM 异常（如 `RuleAgentTaskStore.Failure`）也不会吞掉后续 `OutOfMemoryError`/VM 错误；自定义执行器抛出非 `RejectedExecutionException` 异常（如 `IllegalStateException`）或返回 `false` 时，先在 `lifecycleLock` 内 `targetSlot.abandonUnstartedContext(nextContext)` 并按需终止，再链式传播，避免首条重派异常跳过同批次后续行的停机与重排，也避免活跃句柄与 `AgentRunObservationDispatcher` 32 名额泄漏。`RuleAgentLeaseReaper.safeSweep()` 同时捕获 `Throwable`（仅当直接或抑制异常为 `VirtualMachineError` 时重抛）并记录非 VM 错误，防止瞬时孤儿派发 `AssertionError` 等永久取消 `ScheduledExecutorService.scheduleWithFixedDelay`，使周期巡检在下一拍继续补捞。

## 4. Rejected Rationale

- **方案 B** 只锁排队槽或放开非 `PermitAwareExecutor` 执行器会导致前台插队抢占并发许可、旧线程重复进入 `Work.run` 以及自定义执行器在满载时持续抢占数据库任务。
- **方案 C** 在已经持久化到 `rule_agent_task` 的基础上额外引入分布式队列与双写一致问题，超出单兵运维边界。

## 5. Revisit Trigger

- 若后续需将多宿主平均孤儿发现延迟从默认轮询+宽限期级别压缩到百毫秒内，评估 `LISTEN/NOTIFY` 或自适应退避轮询；
- 若单表历史终态行数长期增长导致复合索引扫描膨胀，再评估 PG 分区或冷热归档（届时可引入部分索引 `WHERE status = 'QUEUED' AND cancel_requested_at IS NULL` 并评估与 H2 测试兼容方案）。

## 6. Evidence Links

- [实证报告](../evidence/queued-orphan-recovery/report.md) · [指标 JSON](../evidence/queued-orphan-recovery/metrics.json) · [用例对照](../evidence/queued-orphan-recovery/cases.json)
