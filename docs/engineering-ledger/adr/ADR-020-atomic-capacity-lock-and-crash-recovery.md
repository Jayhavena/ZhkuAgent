# ADR-020 任务创建容量校验原子化与崩溃点恢复

## 1. Context & Constraints

- **业务目标**：补齐 P0-B-2。`createTask` 在 READ COMMITTED 下先执行 `SELECT count(*)` 再 `INSERT`，两者之间没有任何行锁或谓词锁；N 个并发事务可以同时读到 `count < maxTasks`，随后各自插入，导致全局 `maxTasks` 与主体 `maxTasksPerActor` 被突破。本 ADR 在不改变幂等去重、`schemaVersion=3` 契约和既有状态机语义的前提下，把「容量判断 + 任务落库」收敛为单个短事务内的串行化临界区，并补测三个真实崩溃点与双宿主竞争。
- **问题证据**：真实 PG16 同库消融中，`atomicCapacityLockEnabled=false` 时全局上限 `3`、10 线程并发，旧路径 `8/8` 轮超发且活动行峰值 `10 > 3`；主体上限 `2`、10 线程并发同样 `8/8` 轮超发、峰值 `10 > 2`。这不是理论竞态，而是可稳定复现的配额击穿。该 PG16 同库开关对照是本 ADR 唯一的 measured baseline；其余 H2/InMemory 对照与崩溃恢复历史风险见第 4 节口径说明。
- **硬约束**：
  - **H2 2.3 + PG16 双栈同源**：默认离线门禁（ADR-017）在 H2 PostgreSQL 兼容模式运行同一套仓储测试，方案必须使用两种数据库都支持的标准 SQL，不能只在 PG 上通过；
  - **单节点部署**：当前没有跨进程/跨机事务协调需求，不引入 Redis、ZooKeeper 或外部调度器；
  - **语义不可回退**：满容量下的同 `requestIdempotencyKey` 重试必须先命中幂等返回原任务，不能误报 `CAPACITY`；同键不同请求指纹必须报 `CONFLICT`；
  - **可同库消融**：必须能在同一 PG16 数据库上用开关对比旧基线，避免跨库/跨提交比较污染数字；
  - **迁移纪律**：只追加 `V29`，不改 `V1`–`V28`、Java 公共契约、前端或 `STATUS.md`；在线模型调用不在本 ADR 范围内，标 `PENDING_ONLINE_EVAL`。

## 2. Options Considered

| 候选方案 | 超额发放拦截能力 | 资源、延迟与兼容影响 | 运维复杂度与可逆性 |
| --- | --- | --- | --- |
| **方案 A（选型）**：新增 ANSI 行锁表 `rule_agent_capacity_lock(scope_key PK)`，固定按 `'GLOBAL'` → `'ACTOR:<uuid>'` → `rule_agent_task(task_id)` 顺序 `SELECT ... FOR UPDATE`，锁内重查幂等再判容量 | PG16 与 H2 2.3 都支持普通 `SELECT ... FOR UPDATE`；8 轮 × 10 线程消融中全局与主体超发轮次均从 `8/8` 降为 `0/8`，活动峰值精确收敛到 `3` 与 `2`；`createTask`、`submitClarification`、`recordCancelRequest` 共享 `'GLOBAL'` 锁后，跨动作竞态 `cross_action_key_oversub=0`；紧容量同键 10 并发仍为 `1` 创建 + `9` 复用 | 每次创建多 2 次按主键的行锁读（主体行首次缺失时多 1 次插入）；160 次加锁创建实测 `p50=15 ms`、`p95=24 ms`、`max=27 ms`；无外部依赖 | 低：一条 6 行迁移 + 应用层一个私有方法；回退只需把构造器开关置 `false` 或 revert 应用提交，保留空表无副作用 |
| **方案 B（弃选）**：把 `createTask` 写事务提升为 `SERIALIZABLE`，捕获序列化失败后整事务重试 | 理论上可阻止幻读型超发，但需要正确识别 `40001`/死锁并重试整个事务（含幂等插入与审计写入）；重试次数与退避策略直接影响成功率 | 冲突时整事务回滚重试，创建延迟长尾不可控；H2 与 PG 的序列化失败码/行为差异需要额外分支与测试；与现有 `REQUIRES_NEW` 短事务叠加后调试成本高 | 中高：重试循环、幂等副作用、可观测性都要重做；失败模式从「超发」变成「偶发创建失败」 |
| **方案 C（弃选）**：使用 PG 专用 `pg_advisory_xact_lock(hashtext(...))` | PG16 上可精确串行化，且不占业务表行 | H2 2.3 无等价函数，默认离线门禁必须按数据库方言分支或跳过，直接破坏 ADR-017 的 H2/PG 同源回归；advisory key 碰撞与连接级语义也需额外治理 | 中：PG 侧简单，但双栈维护与门禁绕过风险高；一旦 H2 分支漏测，超发会重新潜伏 |
| **方案 D（弃选）**：仅在 JVM 内用 `synchronized`/单机锁包住容量检查 | 单进程内有效，但多实例或同库多连接池并发时完全失效；现有可靠性测试已用两个独立仓储实例模拟双宿主，无法通过 | 零数据库成本，但把正确性绑定到部署形态；扩容即失效 | 低实现、高隐性风险；不可作为持久化层不变量 |

## 3. Decision

采用 **方案 A**，并以伴随提交 `99506d8ed9904931d5f7ed9204ebebd11ec13e04`（`串行化规则 Agent 任务创建容量校验`）为应用层基线：

1. **迁移**：新增 [`V29__add_rule_agent_capacity_lock.sql`](../../../knowledge/src/main/resources/db/migration/V29__add_rule_agent_capacity_lock.sql)，建立 `rule_agent_capacity_lock(scope_key VARCHAR(80) PRIMARY KEY)` 并插入 `'GLOBAL'` 种子行。表只承载锁作用域，不存业务数据。
2. **统一锁序**：总锁序固定为 `rule_agent_capacity_lock('GLOBAL') -> rule_agent_capacity_lock('ACTOR:<uuid>') -> rule_agent_task(task_id)`。[`acquireGlobalCapacityLock()`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/JdbcRuleAgentTaskStateRepository.java)（第 1213–1219 行）先对 `'GLOBAL'` 执行 `SELECT ... FOR UPDATE`，由 [`createTask`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/JdbcRuleAgentTaskStateRepository.java)（第 128–129 行）、[`submitClarification`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/JdbcRuleAgentTaskStateRepository.java)（第 558–560 行）与 [`recordCancelRequest`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/JdbcRuleAgentTaskStateRepository.java)（第 664–667 行）共同持有。三者共享 `maxRequestKeys`，若任一写者绕过 `'GLOBAL'` 锁，就会与创建在最后一个键位上并发通过容量检查并超发。`createTask` 随后由 `acquireCreateCapacityLocks(Owner)` 对 `'ACTOR:' + actorId` 加锁；主体行不存在时在全局锁保护下 `INSERT`，避免两个事务同时插入主体行触发唯一约束。固定「先全局、后主体、再任务行」的顺序消除交叉死锁；`'GLOBAL'` 种子行缺失时直接抛 `IllegalStateException`，绝不静默退化为无锁 `count(*)`。
3. **锁内顺序（不可交换）**：`createTask` 在 `writeTx`（`REQUIRES_NEW`）内严格执行 **加锁 → `purgeExpiredIdempotency` → 重查幂等键 → `checkCapacityForCreate` → 插入任务/幂等/审计**。锁内重查幂等是紧容量正确性的关键：若先判容量，`maxTasks=1` 时第 2–10 个同键重试会被误报 `CAPACITY`；先判幂等则全部复用同一 `taskId`。事务外的快速幂等预读仍保留，仅作为热路径优化，不承担正确性。
4. **同库消融开关与基线口径**：新增包级三参构造器 `JdbcRuleAgentTaskStateRepository(DataSource, PlatformTransactionManager, boolean atomicCapacityLockEnabled)`（第 78–90 行），生产两参构造器默认 `true`（第 74–76 行）；测试用 `false` 构造旧基线，在同一 PG16 库、同一数据集上做 A/B。**`baseline` 一词严格限定为该 PG16 `atomicCapacityLockEnabled=false` vs `true`（全局上限 `3`、主体上限 `2`）的实测消融**；H2/InMemory 对照片段（`maxRequestKeys` 与紧容量去重）始终在锁/`monitor` 开启下运行，崩溃恢复则已由 Milestone 1 `ADR-018` 在 `RuleAgentTaskStore` 中加入孤儿补捞，二者都未关闭对应能力做对照，只能标记为 `hypothetical_failure_mode` / `pre_p0b1_failure_mode`，不得冒充 measured baseline。内存实现 [`InMemoryRuleAgentTaskStateRepository.createTask`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/InMemoryRuleAgentTaskStateRepository.java) 保持 `synchronized (monitor)` 下的同一顺序（清理 → 幂等 → 容量 → 写入），作为契约对齐而非生产路径。
5. **验证落点**：
   - [`RuleAgentTaskReliabilityJdbcTest.java`](../../../knowledge/src/test/java/com/zhku/knowledge/ruleagent/RuleAgentTaskReliabilityJdbcTest.java)：H2/InMemory 的全局与主体突发（第 2075 行）、紧容量同键去重与 `CONFLICT`（第 2149 行）、创建/取消/澄清共享 `maxRequestKeys` 的跨动作竞态（第 2210 行）、缺失 `'GLOBAL'` 种子显式失败（第 2287 行）。
   - [`RuleAgentTaskReliabilityTempDbTest.java`](../../../knowledge/src/test/java/com/zhku/knowledge/ruleagent/RuleAgentTaskReliabilityTempDbTest.java)：真实 PG16 同库消融、跨动作竞态与延迟采样（第 2611 行）、三个崩溃点 + 双宿主在途 CAS 栅栏（第 2856 行）。
6. **崩溃点与在途 CAS 加固**：
   - **Crash 1**：`createTask` 提交 `QUEUED` 后、`schedule(...)` 前崩溃，Host B 孤儿巡检接管，`crash1_recovery_ms=122`。
   - **Crash 2**：任务已交给执行器、命令在 `claimForExecution(...)` 前被丢弃；用正常 `kind=A` 夹具从首问文本补齐已声明条件，不再用 raw SQL 改 `conditions_json`，并以 `crash2DispatchedCount=1` 证明 `store.create` 确实调用过 `schedule(...)`，避免退化成 Crash 1。Host B 补捞后 `crash2_recovery_ms=96`。
   - **Crash 3**：Host A 抢占后僵死，租约回收把行重置为 `QUEUED` 并生成 retry `runId`，重派再次失败；Host B 接管并 `crash3_recovery_ms=112` 完成。在 Host B worker **仍持有 `RUNNING`** 时注入两类迟到写——仅 `runId` 错误（`staleRunId, currentDbVersion`）与仅 `dbVersion` 落后（`currentRunId, currentDbVersion - 1`）——两次 `completeExecution` 均返回 `false`、状态保持 `RUNNING`、`dbVersion` 不推进，`TASK_STALE_WRITE_DISCARDED` 累计 2 条；最终 `RESOLVED` 前零 corrupted writes，终态后旧 `(runId_1, dbVersion=1)` 写入再被拒绝。
   - **双宿主**：6 条无租约 `QUEUED` 由两套独立仓储/执行器并发 `reapOnce`，`dual_host_batch_ms=145`、`hostA_count=4`、`hostB_count=2`，每任务恰好执行 1 次；首任务同样在 `RUNNING` 中接受上述两类在途 CAS 探针并被拒绝。
7. **可观测口径**：测试仅向标准输出打印 `P0B2_CAPACITY_METRIC` 与 `P0B2_CRASH_METRIC` 两类结构化指标，不写入生产表，不包含任何凭证。

## 4. Rejected Rationale

- **否决方案 B（`SERIALIZABLE` + 重试）**：序列化冲突会在高并发下把「容量拒绝」放大成整事务回滚重试，`p95` 与尾延迟不可控，且重试边界要覆盖幂等插入与审计写入，正确性论证和排障成本远高于一把行锁。当前并发规模用行锁即可把 `p95` 控制在 `24 ms`，没有必要用隔离级别换取更复杂的失败模式。
- **否决方案 C（`pg_advisory_xact_lock`）**：它只在 PostgreSQL 成立。ADR-017 的默认离线门禁要求在 H2 2.3 上跑同一套仓储并发测试；一旦按方言分支，H2 分支要么退化为无锁（重新引入超发），要么被跳过（门禁失去意义）。双栈同源是硬约束，PG 专用函数不满足。
- **否决方案 D（JVM 内锁）**：单机 `synchronized` 无法约束多实例、多连接池或多进程对同一数据库的并发写入，也无法通过现有的双仓储实例竞争测试。容量配额是持久化层不变量，不能建立在部署拓扑假设上。
- **否决「锁整张任务表」或「`SELECT ... FOR UPDATE` 扫描活动任务」**：会给正常领取/完成路径引入不必要的行锁竞争，且 H2/PG 的锁范围差异更大；专用锁表把竞争面压缩到 1–2 行。
- **不把 H2/InMemory 或崩溃恢复历史风险当作基线**：这些场景要么锁/`monitor` 始终开启，要么依赖 ADR-018 已生效的孤儿补捞，缺少 `false` 对照；把它们写成 baseline 会夸大本 ADR 的净收益并违反 Baseline-First 纪律，因此只在 `cases.json` 中以 `hypothetical_failure_mode` / `pre_p0b1_failure_mode` 记录。

## 5. Revisit Trigger

- 当持续创建 QPS 使单一 `'GLOBAL'` 行锁成为吞吐瓶颈（判据应为实测：容量锁等待占比明显上升、`candidate_p95_ms` 相对当前 `24 ms` 显著抬升，而非预设一个拍脑袋的 QPS 数字）时，评估按主体分片或分层限流；在此之前不提前拆分。
- 当部署形态变为多区域 active-active 或需要跨库分片写入时，单库行锁不再覆盖全局配额，需重新评估分布式配额服务或按区域配额拆分。
- 当单个主体的 `'ACTOR:<uuid>'` 行成为热点（例如同一账号大规模并发建任务）时，评估主体级令牌桶或请求合并；当前主体行仅在首次创建时插入，后续只加锁读。
- 若未来 H2 退出默认门禁、且 PG 专用锁能带来可量化收益，可重新评估 advisory lock；必须以同库消融数据为前提。

## 6. Evidence Links

- [实证报告](../evidence/atomic-capacity-lock/report.md) · [指标 JSON](../evidence/atomic-capacity-lock/metrics.json) · [用例对照](../evidence/atomic-capacity-lock/cases.json)
- 一键复现（不涉及任何密钥；PG16 使用一次性临时容器，避开共享演示库）：

```bash
# 1. 定向离线可靠性套件（H2 PostgreSQL 模式 + InMemory），实测 88/88
mvn -B -pl knowledge -am -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=RuleAgentTaskReliabilityJdbcTest,RuleAgentTaskStoreTest,RuleAgentP0ReliabilityHttpTest,HybridOnlineRuleAgentPipelineTest,RuleAgentRunDeadlineTest,RuleAgentRunTraceTest,RuleAgentTaskObserverContractTest test

# 2. 真实 PG16 一次性临时库（V1–V29 全量迁移 + 容量消融 + 三崩溃点 + 双宿主）
PYTHONDONTWRITEBYTECODE=1 python3 knowledge/scripts/run_tempdb_suite.py \
  --classes RuleAgentTaskReliabilityTempDbTest --summary target/tempdb-p0b2-summary.json
PYTHONDONTWRITEBYTECODE=1 python3 knowledge/scripts/run_tempdb_suite.py \
  --preset core --skip-compile --summary target/tempdb-p0b2-core-summary.json

# 3. ADR-017 默认离线门禁与核心回归
mvn -B -pl knowledge -am clean test
PYTHONDONTWRITEBYTECODE=1 python3 knowledge/scripts/verify_core_regression.py \
  --reports knowledge/target/surefire-reports --summary target/core-regression-summary.json
PYTHONDONTWRITEBYTECODE=1 python3 knowledge/scripts/verify_offline_gate.py \
  --agent-runtime-reports agent-runtime/target/surefire-reports \
  --knowledge-reports knowledge/target/surefire-reports \
  --min-agent-runtime 42 --min-knowledge 1740 --summary target/offline-gate-summary.json
```

`V29` 为只追加锁表迁移。回退应用层提交时可用包级开关 `atomicCapacityLockEnabled=false` 做同库对照，或常规 `git revert` 恢复应用代码；保留 `V29` 空表对既有任务表与查询无副作用。
