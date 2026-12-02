# 第 2 讲：跟着一个学生提问走完“接单、抢单、交卷”

> **对应基线**：`main` 分支（`d65ca06e`）。这一讲咱们不进大模型，专心看后台是怎么当好“铁面外卖调度中心”的：怎么接单防重、怎么靠两条极短数据库事务把长耗时 AI 隔离出去、服务器断电或者学生中途撤单时怎么不出错。

---

## 一、【大白话故事线】一份“学位证查证外卖单”的奇幻漂流

还是那位 2023 级同学，他在网页上写好**“我是 2023 级学生，挂科两门还能拿到学位证吗？”**，手指啪地按下“提交”。从这一毫秒开始，后台就像一家高峰期极忙、但绝对不许做丢单子或上错菜的外卖调度中心，带这道题跑完一套极其精密的接力流程。

### 第 1 步：取号台下单与“银行柜台防手抖”（幂等前置短事务）
请求刚到 [RuleAgentTaskController.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/web/RuleAgentTaskController.java)，前端在浏览器里早就生成了一个唯一流水号 `clientRequestId`，放在请求体或 `Idempotency-Key` 头里一起送过来。  
控制器校验身份与 64KiB 大小限制后，交给 [RuleAgentTaskStore.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentTaskStore.java) 的 `create()` 方法。`TaskStore` 先把问题按中英文分号最多拆成 4 个子问，再用 `RuleAgentQuestionConditions` 从首问里保守提取条件（比如看出 `cohort = "2023"`）。

接着，[JdbcRuleAgentTaskStateRepository.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/JdbcRuleAgentTaskStateRepository.java) 的 `createTask()` 开启一个极短的数据库独立新事务（`TransactionTemplate`，传播级别 `PROPAGATION_REQUIRES_NEW`——就像不管外面有没有在办其他事，我单独开一个几毫秒的小窗口，办完立刻关窗还连接）：
1. **查旧票据**：先在只读独立事务 `readTx` 里查一下 `rule_agent_task_idempotency`（幂等防重表），看同一个学生（`owner_actor_id + owner_session_nonce`）、同一个动作（`CREATE`）、同一个 `idempotency_key` 是不是已经下过单了。
2. **真下单**：如果是新单，开启 `writeTx` 检查容量红线（默认总在途不超 `maxTasks=128`、单学生不超 `8`、幂等键总数不超 `512`），往 `rule_agent_task` 插一条 `status = 'QUEUED'`、`version = 0`、`snapshot_version = 1` 的工单，往幂等表插一条带载荷指纹（`request_sha256`）的记录，再往审计流水表 `task_audit_events` 记一笔 `TASK_CREATED`。
3. **防手抖并发连点（唯一约束撞车收敛）**：假如学生网慢，1 毫秒内连续点两次提交（用同一个 `clientRequestId`），两个线程同时通过了只读查询，同时往幂等表插数据！PostgreSQL 的唯一约束 `uq_rule_agent_task_idempotency` 会把慢半拍的那个线程直接踢出局（抛出 `DuplicateKeyException` / SQLSTATE `23505`）。这时代码捕获异常，让那个失败的写事务回滚，再**重开一个全新的只读事务**把刚才赢家的那条记录读出来，返回 `duplicate = true` 的同一张受理小票！要是发现有人用同一个小票号却偷偷换了问题内容（`request_sha256` 对不上），直接甩出 `409 TASK_CONFLICT`。

> **比喻边界**：现实去银行取号，窗口连点两下可能直接出两张纸条；代码里靠数据库唯一约束加上“撞车回滚后开新只读事务重读”，能保证并发重放**零脏数据、零 500 报错**，而且绝对返回一模一样的受理号（`taskId + turnId + runId`）。

### 第 2 步：进大厅排队 + 进后厨拿锅（Java 21 虚拟线程与双层信号量背压）
下单成功拿到 `202 Accepted` 小票返回给学生浏览器后，`RuleAgentTaskStore.schedule()` 把真正的查证工作打包成 `AgentRunTask`，扔进 [BoundedVirtualTaskExecutor.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/BoundedVirtualTaskExecutor.java)。

为什么要专门写这个执行器？因为查规章大部分时间都在**等**（等数据库返回、等百炼 Embedding、等百炼 Rerank、等百炼 qwen-plus 吐 JSON）。Java 21 的虚拟线程非常适合这种高 I/O 等待，创建几乎零成本；但如果无脑用无界虚拟线程池，突然涌来 1000 个请求，1000 个虚拟线程一起去打数据库和大模型，瞬间就把连接池和 API 额度打穿了！

于是作者在这个执行器里设了**“前厅取号 + 后厨灶台”两道闸门（双层 `Semaphore` 信号量）**：
- **前厅总容量闸门（`admissionSlots`，默认 `8 + 16 = 24`）**：餐厅里最多坐 24 个人（8 个正在灶台炒菜，16 个在椅子上等）。第 25 个人推门进来，`admissionSlots.tryAcquire()` 直接返回失败，抛出 `RejectedExecutionException`！`TaskStore` 抓到拒绝异常后，会立刻把工单抢占收口为 `TASK_EXECUTION_UNAVAILABLE` 失败态，绝不让工单处于“受理了却永远没人理”的僵尸排队状态。
- **后厨灶台闸门（`concurrencyPermits`，默认 `8`）**：拿到前厅入场券的虚拟线程先在外面排队，必须拿到 8 个灶台许可之一（`concurrencyPermits.acquire()`）才开始真干活。同时，提交前用 `MDC.getCopyOfContextMap()` 和 `RuleAgentTraceContext.bindSnapshot()` 把当前请求的 `trace_id` 接力传进虚拟线程里，干完活在 `finally` 里严格先后归还灶台许可与入场名额。

### 第 3 步：短事务 A——外卖骑手“抢单并签下 120 秒配送契约”（CAS 抢占）
虚拟线程终于站到灶台前，它先不调模型，而是先找账本做**短事务 A（`claimForExecution`）**。  
就像外卖骑手抢单，必须在账本上按**乐观锁 CAS（Compare-And-Swap，比较并交换）**签字画押：
```sql
UPDATE rule_agent_task
SET status = 'RUNNING',
    started_at = COALESCE(started_at, ?),
    lease_expires_at = ?,   -- 现在 + 120 秒租约到期时间
    trace_id = ?,
    version = version + 1,  -- 内部防撞改版本号 +1
    updated_at = ?
WHERE task_id = ?
  AND run_id = ?            -- 必须对上派给我的这一轮运行编号
  AND status = 'QUEUED'     -- 必须还在排队，没被别人抢走
  AND version = ?           -- 必须对上派单时的内部版本号
```
你看，只有 `updated == 1` 的线程才算真正抢单成功！同时，事务 A 在更新前还顺手读了一把抢占前的 `updated_at`，算出真实排队等待时间 `queueWaitMs`（`V26` 改造，不再硬编码 `0`），记下 `TASK_CLAIMED` 审计事件，**几毫秒内提交事务并把数据库连接还给 Hikari 池**！

### 第 4 步：走出事务区干重活 + 挂上“110 秒死线闹钟”
现在数据库连接已经彻底还回去了，当前线程手握刚抢到的“运行门票”（`ClaimedExecution`，带着 `runId`、`claimedDbVersion`、`leaseExpiresAt`），开始在**完全没有数据库事务**的环境里执行 `HybridOnlineRuleAgentPipeline.run(...)`。

> **源码更新提示（P1 新增特性，`ADR-014`）**：在当前 `main` 分支里，一进入工作区间之前，`RuleAgentTaskStore` 就会给这个线程挂上一把**“110 秒单调时钟死线闹钟”**（[RuleAgentRunDeadline.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentRunDeadline.java)，默认 `110,000ms`，对应 `DEFAULT_BUDGET.maxRunMillis()`）。  
> 为什么要挂这把死线闹钟？因为一轮查证要经过 Embedding（几百毫秒）、重排主备切换（可能几秒）、大模型生成（最多 20 秒一次）加核验重写（最多 1 次）。如果每次 HTTP 调用各自算 20 秒超时，叠加上重试和备选切换，整轮能拖到一百多秒把信号量灶台死死占住！  
> 所以 `RuleAgentRunDeadline` 用一个共享后台定时器 `zhku-rule-agent-deadline`，所有网络调用通过 [DashScopeHttpTransport.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/DashScopeHttpTransport.java) 统一按 `RuleAgentRunDeadline.limit(readTimeout)` 取剩余预算——不仅限连接和响应头，连**完整响应体读完**也算在里面；一旦 110 秒到期，立刻 `context.requestStop(RUN_TIMEOUT)` 并中断工作线程、`exchange.cancel(true)` 掐断在途 HTTP Future。

### 第 5 步：短事务 B——带着“双重防伪章”交卷（双重栅栏 CAS 写回）
几十毫秒或几秒后，管线算出了 2023 级学位证查证结果。准备交卷前有一个极细的并发细节：**如果是 110 秒死线闹钟把线程打断过，Java 线程身上会带一个 `interrupted` 标志位；如果带着这个标志位进 JDBC 取数据库连接，驱动会直接报错打断！**  
所以 `RuleAgentTaskStore.execute()` 在进入事务 B 之前，专门有一句：
```java
boolean restoreInterrupt = Thread.interrupted() && !deadline.interruptedWorker();
```
如果是死线闹钟发的中断，当场清掉标志位由本次收尾消费；如果是外部 JVM 强行发的中断，记下来等事务 B 写完数据库再恢复回去！

接着进入**短事务 B（`completeExecution`）**，执行下面这条极其关键的 SQL：
```sql
UPDATE rule_agent_task
SET status = ?, snapshot_version = ?, snapshot_json = ?,
    lease_expires_at = NULL, cancel_requested_at = NULL,
    finished_at = ?, final_coverage = ?,
    version = version + 1, updated_at = ?
WHERE task_id = ?
  AND run_id = ?
  AND status = 'RUNNING'
  AND version = ?
  AND (cancel_requested_at IS NULL OR ?) -- 第二把栅栏：要么没取消意图，要么我提交的就是取消终态！
```
写成功后，在**同一个短事务里**先把补充审计（比如 `RE_RETRIEVE`、`VERIFICATION_RETRY`、`FAIL_SAFE_DEGRADED`）按顺序入账，再写终态审计（`TASK_COMPLETED / TASK_WAITING_USER / TASK_FAILED / TASK_STOPPED`）。

---

### 高潮来了：两个最惊心动魄的“翻车兜底”故事！

#### 翻车高潮 1：算到一半服务器突然断电重启了（或者节点 Full GC 卡死了 130 秒），怎么办？
2023 级学生的工单正处于 `RUNNING`，后台刚调用完百炼模型准备回来写库，机房突然断电重启！或者更阴险的场景：**老服务器没死，只是 Full GC 卡住了 130 秒，等它慢悠悠醒来，自以为自己算完了正准备去事务 B 交卷！**

系统靠**“租约（Lease）+ 多实例跳锁回收器（[RuleAgentLeaseReaper.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentLeaseReaper.java)）”**完美救场：
1. **120 秒租约到期**：刚才短事务 A 抢单时签了 120 秒租约（`lease_expires_at`）。服务器断电后没人给它续约，120 秒一到，这条工单在账本上就变成“过期僵尸”。
2. **每 15 秒跳锁批扫（`FOR UPDATE SKIP LOCKED`）**：集群里活着的实例每隔 `15,000ms` 派一个巡检员（`reapExpiredLeases`，每批最多 `32` 条）去扫账本。注意它用的 SQL 极其讲究：
   - 先扫 `WHERE status = 'QUEUED' AND cancel_requested_at IS NOT NULL ... FOR UPDATE SKIP LOCKED`（清理孤立的已取消排队任务）；
   - 剩下名额扫 `WHERE status = 'RUNNING' AND lease_expires_at < ? ... FOR UPDATE SKIP LOCKED`。
   - **什么是 `FOR UPDATE SKIP LOCKED`？** 好比两个保洁阿姨同时去清理过期的储物柜，普通锁会让第二个阿姨站在第一个阿姨锁住的柜子前干等；而 `SKIP LOCKED` 是“看到这行锁被别人拿走了，我直接跳过处理下一个柜子”！多台服务器同时巡检，**谁也不阻塞谁，每条过期单子只会被一个实例推进一次**。
3. **换新跑道重试 or 终态收尾**：
   - 如果没被取消，且 `retry_count < max_retries`（默认最多重试 `2` 次）：巡检员在同一个事务内把状态改回 `QUEUED`，**分配一个全新的 `run_id`**，`retry_count + 1`，`version + 1`，写一条 `LEASE_REAPED_RETRY` 审计；**等事务提交以后**，`TaskStore` 才会通知本地旧上下文停掉并把新工单派发给执行器重新算！（注意：如果这 2 次重试也全超时了，直接收敛成 `FAILED / LEASE_EXPIRED_MAX_RETRIES`，彻底死心）。
4. **老线程睡醒交卷被当场抓包**：假如刚才那台 Full GC 的老节点在 130 秒后醒来，拿着旧的 `run_id` 和旧 `claimedDbVersion` 兴冲冲去跑事务 B。数据库 `WHERE run_id = ? AND version = ?` 直接返回 `updated = 0`！仓储查一下发现工单早就被换了新 `run_id`，立刻在审计表写一笔 `TASK_STALE_WRITE_DISCARDED`（丢弃陈旧写回），同时内存里 `RuntimeSlot.rememberWork` 也对比了 `activeContext == context`，老线程连内存缓存都碰不着，安静退场！

> **比喻边界**：现实里外卖员超时换骑手，老骑手把菜送上门用户还是可能会签收错；但在代码里，因为事务 B 有 `run_id + version` 死锁着门，旧线程的延迟结果**物理上绝无可能写入主快照**。另外诚实补一句（见 `ADR-015` Revisit Trigger）：如果巡检员把任务重置回 `QUEUED` 提交了事务，**但在调用内存 `schedule()` 重派的那几微秒之间这台巡检节点恰好也断电了**，就会留下一条没有内存任务在跑的普通 `QUEUED` 工单——目前靠 `15 分钟` 任务总 TTL 过期兜底，等未来扩展到跨进程公共任务队列认领时再彻底消除。

#### 翻车高潮 2：学生刚点了“取消”，后台刚好把答案算出来了，甚至取消请求打到了另一台机器，听谁的？
假设服务器有 A、B 两台实例。2023 级学生的问题正在 **A 机器**上由大模型算得热火朝天；学生突然觉得问错了，点了一下“取消”，负载均衡偏偏把这个 `POST /cancel` 请求发到了**没有内存句柄的 B 机器**上！甚至更刺激——就在学生点取消的那一毫秒，A 机器刚好把答案算完，准备进事务 B 交卷！

系统用 **V27 持久化取消意图（[V27__persist_rule_agent_cancel_intent.sql](../../knowledge/src/main/resources/db/migration/V27__persist_rule_agent_cancel_intent.sql)）+ 行锁排队**解决：
1. **取消意图先落盘，不改 `run_id/version`**：B 机器收到 `POST /cancel`，调用 `recordCancelRequest`。它先用 `SELECT ... FOR UPDATE` 锁住 `rule_agent_task` 这一行（**所有取消、事务 B 写回、租约回收全在这同一把数据库行锁上排队，绝不混乱！**），核对还在 `QUEUED/RUNNING` 且前端传的 `runId + snapshotVersion` 都对得上，然后把当前时间写进 `cancel_requested_at` 列、写幂等回执、记 `TASK_CANCEL_REQUESTED`。注意：B 机器**故意不改 `status`、不改 `run_id`、不改 `version`**！
2. **如果取消请求落在有句柄的机器上**：只有在 DB 事务提交成功后，才顺手调用本地 `context.requestStop(USER_REQUEST)` 加速打断线程（不先通知再落库，防止落库失败线程却被误杀了）。如果是 B 机器，它本地没句柄，但学生端来轮询 `GET /{taskId}` 时，`RuleAgentTaskStore.snapshot()` 只要看到数据库 `cancel_requested_at != null`，就会对外把 `runState` 展示成 `STOP_REQUESTED`。
3. **交卷瞬间的世纪大对决（取消赢）**：A 机器算完答案跑进事务 B。SQL 里那句 `AND (cancel_requested_at IS NULL OR ?)` 直接把正常结果拦在门外（`updated = 0`）！仓储检查发现同一轮 `runId` 还在且只是因为 `cancel_requested_at` 非空被拦，**不会傻傻地记成 `TASK_STALE_WRITE_DISCARDED`**，而是让 `RuleAgentTaskStore` 立刻用**原本的 `run_id` 和 `claimedDbVersion`** 发起一次补偿写回，把终态收敛成 **`TaskStatus.STOPPED` + `AgentRunState.CANCELLED` + `ReasonCode.CANCELLED`**！
4. **更极限的 P1+P2 联合竞态**：哪怕 A 机器因为跑满 110 秒死线超时了（原本打算写 `BUDGET_EXCEEDED`），或者执行出了异常（原本打算写失败），只要进事务 B 时撞上了刚落盘的 `cancel_requested_at`，`RuleAgentTaskStore` 的 `completeWithFailure()` 也会自动察觉取消意图优先，补偿提交为 `STOPPED / CANCELLED`，绝不让任务卡在 `RUNNING` 里！

---

### 顺带看一眼：需要学生补充条件时的“澄清暂停（`WAITING_USER`）”
如果后台查到需要追问学生（比如学生没说自己是哪一年级，校规打架了）：
1. 事务 B 把状态改成 `WAITING_USER`，生成一把一次性的接力钥匙 `continuationToken`，设置 5 分钟等待过期时间（`waiting_expires_at`），发布带着唯一一条澄清提问的快照。**当前执行线程直接干脆利落地结束退场，归还信号量许可**——绝不会傻傻阻塞在内存里等学生发呆 5 分钟！
2. 40 秒后学生点了选项发 `POST /messages`：
   - 先在事务外查 `prepareClarification` 校验：`Owner`、未过期、且 `continuationToken` 和 `expectedVersion`（即 `snapshot_version`）全部匹配；
   - **在锁和数据库事务之外**，调用 `work.revalidate(previousResult)` 重新检查刚才给学生看的校规原文还在不在、没被教务处撤回（失效则 `409 EXPIRED`）；
   - 检查单任务预算上限（最多 `3` 次 run、`12` 次模型尝试、`2` 轮澄清）；
   - 进短事务 `submitClarification` 做 CAS：`WHERE status = 'WAITING_USER' AND version = ? AND snapshot_version = ? AND continuation_token = ?`，成功后改成 `QUEUED`，**分配全新的 `turnId` 和 `runId`，`snapshot_version + 1`**，清掉旧 `continuationToken`，记 `TASK_CLARIFICATION_RESUMED`，然后重新进执行器跑新一轮！

---

## 二、【不这么写会出什么线上惨案】

### 惨案 1：偷懒在 Service 上直接加一个大 `@Transactional` 包住全流程，省掉 A/B 短事务拆分
- **线上惨案**：在 `P0` 统一 `HikariDataSource`（[RuleCheckPreviewConfiguration.java](../../knowledge/src/main/java/com/zhku/knowledge/rulecheck/web/RuleCheckPreviewConfiguration.java)）里，主连接池容量一共才 `并发上限(8) + 2 = 10` 个连接！一次包含 Embedding + Rerank + 模型生成 + 核验重写的查证动辄 5～20 秒。如果用长事务包住，**只要同时进来 10 个提问，全部 10 个数据库连接立刻被 HTTP 外调死死占住十几秒**。不仅新提问进不来，连学生登录验身份、前端轮询 `GET /tasks/{taskId}` 都要阻塞报错，全站 10 秒内雪崩瘫痪！这就是为什么 `PgHybridRuleRetriever` 和百炼客户端入口第一行就写死了断言：检测到活跃事务直接抛 `IllegalStateException`。

### 惨案 2：取消只靠内存变量或 `context.requestStop()`，不落盘 `cancel_requested_at`
- **线上惨案**：
  1. 两台机器负载均衡，取消打到没句柄的 B 机器直接报错 404/找不到任务，或者回了个假成功；
  2. 更隐蔽的是：哪怕单机，线程刚离开工作区准备去事务 B 写结果，你调用 `requestStop()` 已经来不及打断业务代码。如果没有数据库里的 `cancel_requested_at` 栅栏和行锁串行化，前端明明刚刚收到 `202` 取消受理，结果 100 毫秒后刷出来的却是“任务已完成 `RESOLVED`”的正常回答——用户完全凌乱。

### 惨案 3：多实例巡检不用 `FOR UPDATE SKIP LOCKED`，而是普通 `SELECT` 出来逐条循环 CAS
- **线上惨案**：假设数据库里有 50 条过期租约，两台实例的 `RuleAgentLeaseReaper` 同时扫前 32 条。用普通 `SELECT` 时，两台机器选出来的**一模一样都是那前 32 条**！虽然 CAS 能挡住重复修改，但第二台机器这 32 次循环全都在打空枪做无用功；更糟的是如果改成普通悲观锁 `FOR UPDATE` 不加 `SKIP LOCKED`，第一台机器只要锁住前 32 条，第二台机器就会被硬生生卡住阻塞等待整批提交，甚至最早那一条如果刚好被别的事务锁住，整批有界扫描都要跟着卡死。加上 `SKIP LOCKED`，大家自动错峰认领不同行，互不打架。

---

## 三、【架构选型对比与代价权衡（Trade-offs）】

| 选型议题 | 本系统方案 | 常见替代方案 | 为什么选当前方案 | 付出的代价与未来瓶颈（流量涨 10 倍怎么改） |
|---|---|---|---|---|
| **1. 异步任务队列与状态机** | **PG16 任务表 + `REQUIRES_NEW` 短事务 CAS + `SKIP LOCKED` 租约巡检** | **RabbitMQ/Kafka + Redis 分布式锁** | WSL2 单机/轻量部署约束下，一张表一个 ACID 事务就能同时搞定状态流转、幂等唯一约束和审计，零中间件运维、无 PG 与 MQ 状态双写不一致 | **代价**：PG 承担额外行更新与 15s 巡检写入压力；多实例时跨节点 `QUEUED` 任务的取消/重派依赖 15s 巡检而非即时推送。**演进**（`ADR-001`）：日均超 `50,000` 单或排队持续超 `1,000` 时，引入独立 MQ 或改为多 Worker 数据库 `SKIP LOCKED` 拉取模型。 |
| **2. 并发执行器** | **Java 21 虚拟线程 + 双层信号量背压**（入队 `24` / 并发 `8`） | **传统固定平台线程池** 或 **无界虚拟线程池** | 查证是典型长 I/O 阻塞型任务，平台线程池 8 个线程占用栈内存多且扩展性差；无界虚拟线程又会瞬间打爆 DB 池和百炼 API 限流 | **代价**：超过 24 的突发并发直接拒绝（`429` 或 `TASK_EXECUTION_UNAVAILABLE`），需要前端引导重试而非无脑排队。**演进**：扩实例数水平分摊，或配合外部 MQ 削峰填谷。 |
| **3. 超时控制与中断** | **共享单调 `RuleAgentRunDeadline` (110s) + HTTP 全响应限时 + 租约 120s 兜底** | **仅靠各 HTTP 客户端独立 `readTimeout` + 租约巡检兜底** | 各客户端独立超时（Embedding + Rerank 主备 + Chat + 核验重写）叠加后远超预期，会长期霸占并发槽；110s 硬截止点让所有步骤共用总预算 | **代价**：整轮逼近 110s 时，即使后半段只需再等 2 秒出结果也会被强制截断成 `BUDGET_EXCEEDED`；且跨实例取消无本地句柄时仍等本次 HTTP 返回或 110s 截止。**演进**：若 JDBC 阻塞占比高再补语句级 timeout；跨节点需毫秒级取消可加 Redis Pub/Sub。 |

---

## 四、【面试官三层连环追问（含高分回答与扣分点）】

### 追问组 A：A/B 短事务、CAS 与多实例租约回收

- **L1（原理核实）：我看你把任务执行拆成了“前置短事务 → 短事务 A → 无事务执行 → 短事务 B”，还用了 `REQUIRES_NEW`。为什么要拆这么碎？表里的 `version`、`run_id`、`snapshot_version` 三个编号分别防什么？**
  - **面试官想听的核心点**：保护有限的 Hikari 连接池不跨外调 I/O，以及三个版本/身份标识各自的独占职责。
  - **高分口语化回答示范**：“拆成短事务的核心原因就一个：**我们的数据库 Hikari 主连接池默认才 8+2=10 个连接，但外部检索和调百炼大模型动辄要几秒到十几秒，绝对不能带着数据库事务去等外部 HTTP。** 所以必须用 `TransactionTemplate(PROPAGATION_REQUIRES_NEW)` 把数据库操作压成几毫秒的短事务：前置事务把任务和幂等记录落盘，还回连接；然后虚拟线程拿着许可进来做短事务 A（`claimForExecution`），CAS 把状态从 `QUEUED` 改成 `RUNNING` 并签 120 秒租约，还回连接；接着在完全无事务环境里跑检索和大模型；算完再开短事务 B（`completeExecution`）把快照写回并追加审计。  
    至于三个编号：**`version` 是数据库内部 CAS 锁**，防并发修改同一行（抢占、写回、租约回收、澄清恢复都 `+1`）；**`run_id` 是某一次执行动作的身份票据**，只要发生租约重试或用户澄清开启新轮就会换新 `run_id`，防止上一轮迟到的僵尸线程回写污染新轮；**`snapshot_version` 是给前端看的结果版本号**，只有真正发布对外快照或进入下一轮时才递增，前端传的 `expectedVersion` 对的是它，这样后台无感重试不会扰乱前端。”
  - **常见扣分雷区**：把 `REQUIRES_NEW` 说成只是习惯写法，或者说 `version` 和 `snapshot_version` 一样、每次重试都会改 `snapshot_version`。

- **L2（极端翻车施压）：假设实例 1 刚做完短事务 A 抢到单，还没进事务 B 呢，实例 1 突然发生一次 130 秒的 Full GC（或者干脆停顿卡死了）。这 130 秒里发生了什么？最后实例 1 醒了要提交答案怎么办？如果这时实例 2 和实例 3 同时在扫过期租约呢？**
  - **面试官想听的核心点**：租约过期 → `SKIP LOCKED` 防多实例撞车 → 先提交后重派 → `run_id + version` 拦截旧写回并记 `TASK_STALE_WRITE_DISCARDED`。
  - **高分口语化回答示范**：“我们租约默认 120 秒。实例 1 卡到 120 秒后，实例 2 和实例 3 上的 `RuleAgentLeaseReaper`（每 15 秒扫一次，每批 32 条）就会盯上这条 `RUNNING` 且 `lease_expires_at < now` 的行。因为 SQL 用的是 `FOR UPDATE SKIP LOCKED`，实例 2 锁住这一行时，实例 3 直接跳过它不会干等也不会撞车。实例 2 查看到还没取消且还有重试额度（默认 `maxRetries = 2`），就在同一个短事务里把状态回退成 `QUEUED`、`retry_count + 1`、`version + 1`，并生成**全新的 `run_id`**，记下 `LEASE_REAPED_RETRY` 审计。等事务提交后，再把新单重新派发执行。  
    等第 130 秒实例 1 醒了，算完去跑事务 B 时，它带的是**旧的 `run_id` 和旧的 `claimedDbVersion`**，SQL 的 `WHERE` 条件直接命中 0 行。仓储随后加载最新行发现不是被本地取消拦住的，就会安安静静写一条 `TASK_STALE_WRITE_DISCARDED` 审计，安全丢弃这份迟到产物，同时内存 `RuntimeSlot.rememberWork` 也会核对 `activeContext`，绝对不污染新一轮。”
  - **常见扣分雷区**：以为靠分布式锁能把卡死的线程“远程杀死”，或者答不出 `SKIP LOCKED` 是在哪一步锁、重派是在事务提交**前**还是提交**后**（切记：**取锁和改状态在同事务，重派必须在提交后**，见 `RuleAgentLeaseReaper` 注释）。

- **L3（架构拷打与代价反问）：既然你们都上了多实例，为什么不直接上 RabbitMQ/Kafka 做异步队列、Redis 做租约，非要用 PostgreSQL 表扛调度和巡检？PG 当队列吞吐天花板在哪，业务量涨 10 倍甚至日均 5 万单以上怎么演进？**
  - **面试官想听的核心点**：单兵维护/WSL2 约束下的成本收益比，明确 PG 队列的极限（行更新写放大、Vacuum 膨胀、扫描延迟），和 `ADR-001` 的演进触发器。
  - **高分口语化回答示范**：“选择 PG 一表扛到底，是典型的工程复杂度换稳定性。我们有严格的短事务和审计要求，如果引入 MQ + Redis，就会立刻面临‘PG 任务表、MQ 消息投递、Redis 锁状态’三份真相如何一致的问题——必须上 Outbox 本地消息表、死信补偿，而目前我们并发上限本来就有限（默认单实例 8 并发、总活跃任务 128）。用 PG 行锁+`SKIP LOCKED`，在一个 ACID 事务里就把状态跃迁、幂等唯一键、取消意图、审计表全部原子搞定，零额外中间件，单兵维护和 Docker 启停极轻。  
    但它的瓶颈也很明确：**写放大和轮询空耗**。每次任务至少 2 次主表更新+2 次审计插入，还有 15 秒一次的索引扫描；如果流量涨到日均 5 万单、常驻排队上千条（这就是我们 `ADR-001` 写明的翻案触发点），PG 的 MVCC 死元组和 Vacuum 压力会明显上来，且重启后没有内存调度器主动拉取普通 `QUEUED` 任务。真到那个体量时，因为 `RuleAgentTaskStateRepository` 已经接口隔离，我们会平滑拆出独立的队列层（RabbitMQ 或专门的无状态 Worker 池按 `SKIP LOCKED` 主动拉取 `QUEUED` 任务），让 PG 退回到只存核心持久化状态和冷热分离审计表。”
  - **常见扣分雷区**：硬说“PG 性能跟 Redis/MQ 一样快”，看不到高频 `UPDATE` 引发的 MVCC 死元组膨胀和 `15s` 轮询延迟问题。

---

### 追问组 B：跨实例取消竞态与 110s 中断边界

- **L1（原理核实）：如果学生取消请求打到了没有执行线程的 B 机器，怎么做到既返回成功、又能阻止正在 A 机器上跑的线程把正常答案写进库？为什么 `V27` 写 `cancel_requested_at` 时故意不把 `version` 加 1？**
  - **面试官想听的核心点**：同一行锁串行化 + `cancel_requested_at` 作为事务 B 第二把栅栏 + 不改 `version` 允许原运行自主提交取消终态的精妙设计。
  - **高分口语化回答示范**：“B 机器收到 `POST /cancel` 后，在 `recordCancelRequest` 短事务里先用 `SELECT ... FOR UPDATE` 锁住任务行，校验 `status` 在 `QUEUED/RUNNING`、且 `runId` 和 `snapshotVersion` 匹配，然后写幂等表，把当前时间戳写进 `cancel_requested_at`，记一条 `TASK_CANCEL_REQUESTED`。  
    **为什么故意不改 `version` 和 `run_id`？** 因为如果我们顺手把 `version + 1` 了，正在 A 机器上跑的那个线程就再也无法通过自己的 `claimedDbVersion` 写回数据库了，只能等着 120 秒租约超时让 reaper 来收尸！保持 `run_id` 和 `version` 不变，A 机器跑完进事务 B 时，SQL 的最后一关 `AND (cancel_requested_at IS NULL OR isCancellationCompletion)` 会挡住正常答案，然后 `TaskStore` 察觉到 `cancel_requested_at` 存在，**当场就可以用原本的 `run_id` 和 `claimedDbVersion` 补交一份 `STOPPED / CANCELLED` 终态**，秒级干净收口，不需要等 120 秒！”
  - **常见扣分雷区**：回答成“取消接口直接把数据库 `status` 改成 `STOPPED` 就完了”（错！那样跟执行线程没锁好，或者直接把还在跑的算力变成无主僵尸，且无法利用工作线程自己写完整取消快照和资源清理）。

- **L2（极端翻车施压）：那如果更极端一点：A 机器刚好触发了 110 秒的 `RuleAgentRunDeadline` 超时中断（打算写 `STOPPED / BUDGET_EXCEEDED`），同一毫秒 B 机器也成功写入了 `cancel_requested_at`（应该写 `STOPPED / CANCELLED`）。这两件事撞一起谁赢？还有，A 机器在被 110 秒闹钟 `interrupt()` 之后进事务 B 写库，为什么 JDBC 没被中断报错？**
  - **面试官想听的核心点**：`RuleAgentTaskStore` 的 `completeWithFailure` 对 P1+P2 竞态的补偿逻辑 + 进事务 B 前清理 `Thread.interrupted()`。
  - **高分口语化回答示范**：“这两个点在当前 `main` 分支的 P1+P2 整合里都有源码级兜底。第一，假设 A 机器因为 110 秒超时触发 `completeWithFailure` 打算写 `BUDGET_EXCEEDED`，进事务 B 时因为这不是用户取消（`isCancellationCompletion == false`），会被 SQL 的 `cancel_requested_at IS NULL` 栅栏拒绝并返回 `false`；接着 `completeWithFailure` 第 947 行立刻调用 `isCancellationRequested(claimed)` 复查，发现数据库里已经有用户取消意图了，就会自动用原 `runId + claimedDbVersion` **补偿再提交一次 `ReasonCode.CANCELLED`**，最终一定是用户的 `CANCELLED` 赢，不会滞留 `RUNNING`！  
    第二，关于线程中断位：我们的 `AgentRunTask.createScoped` 把中断严格限制在工作区间。一旦离开工作区间准备进事务 B 写库前（第 672 行），`TaskStore` 执行 `boolean restoreInterrupt = Thread.interrupted() && !deadline.interruptedWorker();` 把线程中断标记清掉！这样事务 B 调用 Hikari `getConnection()` 和执行 SQL 时就是个干净线程，绝对不会被之前的超时中断弄炸；如果是外部强行发来的系统级中断（不是我们自己 110 秒闹钟发的），等事务 B 安全提交完，在 `finally` 里再把中断位恢复回去。”
  - **常见扣分雷区**：没注意到 `Thread.interrupted()` 清理，直接说“Java 中断不影响 JDBC”，或者答反了竞态胜负（让超时覆盖了用户明确点击的取消）。

- **L3（架构拷打与代价反问）：我算了一下，因为 B 机器本地没有 A 机器的 `AgentRunContext` 句柄，A 机器正在调的那个大模型 HTTP 请求不会被立刻掐断，而是傻傻等它跑完几十秒或者撞到 110 秒才被丢弃——这不白白浪费了一笔大模型 Token 吗？你们为什么接受这个代价？**
  - **面试官想听的核心点**：精准命中 `ADR-015` 的取舍边界——“正确性与一致性零妥协，用罕见跨节点取消时的局部算力浪费，换取不引入 MQ/跨节点 RPC 的系统简洁性”。
  - **高分口语化回答示范**：“您算得非常准，这就是我们刻意接受的代价。跨节点无句柄时，本地没法立刻 `cancel` 远端机器上的 `HttpClient` Future，那一次在途的检索或 LLM 调用确实可能白跑完，然后被事务 B 的 `cancel_requested_at` 栅栏拦截丢弃。  
    我们为什么接受这个代价？因为首先要死守的是**业务底线——绝不把取消后的结果推给学生**，这个靠 DB 行锁 + 栅栏已经 100% 保证了。其次，单次大模型请求最长也就 20 秒、整个 run 才 110 秒，学生点了提交又秒点取消本来就是低频事件，且取消请求大概率还黏在同一个 Session/实例上（有本地句柄就能秒断）。为了消灭这极小概率的几分钱 Token 浪费去上一整套 Redis Pub/Sub 或者跨节点 RPC 广播取消，对单兵维护和 WSL2 轻量架构来说是得不偿失的。当然，我们在 `ADR-015` 里也留了触发器：一旦未来单次执行变成耗时几分钟的多步昂贵长任务、或者跨节点取消比例显著飙升，就在 `recordCancelRequest` 提交后外挂一条轻量异步广播通道去主动唤醒远端 `AgentRunContext`。”
  - **常见扣分雷区**：嘴硬说“不会浪费 Token”，或者不知道无句柄实例只能靠持久化拦截、无法远程打断在途 HTTP。

---

## 五、【本讲 3 句人话总结 + 对应必看源码清单】

### 3 句大白话总结
1. 所有花哨的异步可靠性，归根结底就是**“数据库长连接绝对不进 AI 大门”**：前置收单、短事务 A 抢单、事务外玩命算（戴着 110s 死线紧箍咒）、短事务 B 验明正身交卷。
2. **`version` 管账本防撞改，`run_id` 区分你是哪一届派工，`snapshot_version` 管前端显示第几版**；断电靠 120s 租约 + 15s 跳锁（`SKIP LOCKED`）换新 `run_id` 救活，旧线程醒来一律拦在门外。
3. **取消靠行锁排队落盘 `cancel_requested_at` 做第二把栅栏**，既不乱改 `version` 方便原线程自己收尾，又保证无论是正常跑完还是 110s 超时撞车，永远都是学生“取消”赢。

### 本讲对应必看源码清单
1. **[RuleAgentTaskStore.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentTaskStore.java)**：重点读 `create`、`message`、`cancel`、`execute`（第 618～686 行，注意清理中断位）、`completeOutcome` 与 `completeWithFailure`（第 700～951 行）。
2. **[JdbcRuleAgentTaskStateRepository.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/JdbcRuleAgentTaskStateRepository.java)**：精读 `claimForExecution`（事务 A）、`completeExecution`（事务 B）、`recordCancelRequest` 与 `reapExpiredLeases`（`FOR UPDATE SKIP LOCKED`）。
3. **[BoundedVirtualTaskExecutor.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/BoundedVirtualTaskExecutor.java)**：一共 121 行，看清双层 `Semaphore`（`admissionSlots` 与 `concurrencyPermits`）和虚拟线程 MDC 传递。
4. **[RuleAgentRunDeadline.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentRunDeadline.java)** & **[DashScopeHttpTransport.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/DashScopeHttpTransport.java)**：加起来不到 170 行，看清共享 110s 死线如何限制完整 HTTP 响应体。
5. **[V24](../../knowledge/src/main/resources/db/migration/V24__create_rule_agent_task_reliability_tables.sql)** & **[V27](../../knowledge/src/main/resources/db/migration/V27__persist_rule_agent_cancel_intent.sql)**：对照 SQL 看三张核心表结构、唯一约束和 `cancel_requested_at` 索引。
