# 第 2 讲：一个提问怎么“下单 → 抢单 → 交卷”

> **读完你能回答**：① 为什么数据库操作要拆成很多个“短事务”？② 服务器断电了，单子怎么不丢、不乱？③ 学生点了取消，后台刚好算完，听谁的？
>
> **建议时间**：45 分钟。这是全套最“绕”的一讲，建议先看图，再看文字。

---

## 0. 30 秒速览

**核心思想只有一句**：

> **数据库只负责几毫秒的“记账”，所有慢活（检索、调 AI）都在数据库外面做。**

一次查证分 5 步：

```mermaid
sequenceDiagram
    autonumber
    participant S as 学生浏览器
    participant C as 前台（TaskStore）
    participant DB as 数据库账本
    participant W as 后台工人（虚拟线程）
    participant AI as 检索 + AI

    S->>C: 提交问题（带防重编号）
    C->>DB: 记账：新建工单 QUEUED
    C-->>S: 202 取餐小票
    C->>W: 交给后台
    W->>DB: 短事务 A：抢单 QUEUED→RUNNING，签 120 秒租约
    Note over W,AI: 数据库连接已归还<br/>最多 110 秒
    W->>AI: 检索、打分、生成、核验
    AI-->>W: 结果
    W->>DB: 短事务 B：对暗号后交卷
    S->>C: 每 800ms 问一次“好了没”
    C-->>S: 最新结果
```

记住 3 个“暗号”，后面所有防错都靠它们：

| 暗号 | 一句人话 | 防什么 |
|---|---|---|
| `version` | 这一行数据的内部版本 | 两个线程同时改同一行 |
| `run_id` | 这一次干活的工号 | 上一次的“迟到工人”回来乱写 |
| `snapshot_version` | 给学生看的结果版本 | 后台重试打乱前端 |

---

## 1. 【大白话故事线】一份“学位证查证单”的旅程

还是这位 2023 级同学：

> **“我是 2023 级学生，挂科两门还能拿到学位证吗？”**

他按下提交。后台像一个高峰期的外卖调度中心：单子多、厨房小，但绝不能丢单或送错。

---

### 第 1 步：下单——防止手抖点两次

**要解决的问题**：网慢时，学生可能连点两次提交。不能因此生成两张工单。

**做法**：

1. 前端提交前就生成一个唯一编号 `clientRequestId`（也可以放在 `Idempotency-Key` 请求头里）。
2. 后端先把问题按分号最多拆成 4 个子问题，并尝试提取条件（比如识别出 `cohort = "2023"`）。
3. 开一个很短的独立事务（`REQUIRES_NEW`）做三件事：

| 步骤 | 做什么 | 关键表 |
|---|---|---|
| 查旧票 | 同一个学生、同一个动作、同一个编号，以前下过单吗？下过就直接返回原小票 | `rule_agent_task_idempotency`（防重表） |
| 查容量 | 总在途不超过 128；每个学生不超过 8；防重记录不超过 512 | — |
| 真下单 | 插入工单（`QUEUED`、`version = 0`、`snapshot_version = 1`），插入防重记录（含请求内容指纹 `request_sha256`），记一条审计 `TASK_CREATED` | `rule_agent_task`、`task_audit_events` |

**两次点击同时到达怎么办？**

两个线程可能同时通过“查旧票”，同时插入防重记录。这时：

1. 数据库唯一约束 `uq_rule_agent_task_idempotency` 只让一个成功。
2. 慢的那个收到 `DuplicateKeyException`（SQLSTATE `23505`），回滚自己的事务。
3. 它**重新开一个只读事务**，把赢家的记录读出来，返回同一张小票，并标 `duplicate = true`。
4. 如果同一个编号但问题内容变了（指纹对不上），返回 `409 TASK_CONFLICT`。

> **什么是 `REQUIRES_NEW`？** 不管外面有没有事务在进行，都单独开一个新事务，办完立刻提交、归还连接。
>
> **比喻边界**：银行取号机连按两下可能出两张票。这里靠数据库唯一约束 + “失败后重开只读事务再读一次”，保证并发重复提交**不产生脏数据、不报 500，而且返回完全相同的小票**。

---

### 第 2 步：排队——两道闸门防止被挤爆

下单成功后，任务被交给 [BoundedVirtualTaskExecutor.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/BoundedVirtualTaskExecutor.java)。

**为什么用虚拟线程**：查证大部分时间在“等”——等数据库、等向量模型、等重排模型、等 AI。Java 21 虚拟线程在等待时几乎不占资源，非常适合。

**为什么还要闸门**：虚拟线程虽然便宜，但如果 1000 个请求同时冲去调数据库和 AI，连接池和 API 额度会瞬间被打穿。

所以设了两道闸门（两个信号量）：

```text
        ┌─────────── 餐厅最多 24 人（admissionSlots）──────────┐
请求 →  │  椅子上等 16 人   →   灶台前干活 8 人（concurrencyPermits） │
        └──────────────────────────────────────────────────────┘
第 25 人 → 直接拒绝 → 工单收口为 TASK_EXECUTION_UNAVAILABLE
```

| 闸门 | 默认值 | 拿不到会怎样 |
|---|---|---|
| 进门名额 `admissionSlots` | `8 + 16 = 24` | 立刻拒绝（`RejectedExecutionException`），工单标为失败，**不会变成“受理了却没人管”的僵尸单** |
| 干活名额 `concurrencyPermits` | `8` | 在椅子上排队等待 |

两个小细节：

- 提交前把当前请求的 `trace_id` 复制进虚拟线程（`MDC.getCopyOfContextMap()`、`RuleAgentTraceContext.bindSnapshot()`），日志能串起来。
- 干完活在 `finally` 里**一定**归还两种名额。

---

### 第 3 步：短事务 A——抢单并签 120 秒租约

工人拿到干活名额后，先不调 AI，而是去账本上“抢单”。

**什么是 CAS（对暗号再改）**：改数据前先确认“它还是我以为的那个样子吗”，是才改，不是就放弃。

```sql
UPDATE rule_agent_task
SET status = 'RUNNING',
    lease_expires_at = ?,      -- 现在 + 120 秒
    version = version + 1,     -- 内部暗号 +1
    ...
WHERE task_id = ?
  AND run_id  = ?              -- 暗号①：派给我的就是这次运行
  AND status  = 'QUEUED'       -- 暗号②：还在排队，没被别人抢
  AND version = ?              -- 暗号③：版本没被别人改过
```

- 只有返回“更新了 1 行”的线程才算抢到。
- 顺便用抢单前的 `updated_at` 算出真实排队时间 `queueWaitMs`，记审计 `TASK_CLAIMED`。
- **几毫秒内提交事务，归还数据库连接。**

**什么是租约**：抢到单子时签一个“120 秒内交卷”的承诺（`lease_expires_at`）。过期没交，别的机器可以收回重派。

---

### 第 4 步：在数据库外面干重活，带着 110 秒闹钟

现在工人手里拿着“抢单凭证”（`ClaimedExecution`：`runId`、`claimedDbVersion`、`leaseExpiresAt`），在**没有任何数据库事务**的情况下运行 `HybridOnlineRuleAgentPipeline.run(...)`。

**为什么需要 110 秒闹钟**（[RuleAgentRunDeadline.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentRunDeadline.java)，`ADR-014`）：

一轮查证要经过：向量（几百毫秒）→ 重排（可能主备切换，几秒）→ AI 生成（单次最多 20 秒）→ 可能再重写 1 次。如果每次 HTTP 调用各算各的超时，加起来可能拖到一百多秒，一直占着干活名额。

**做法**：

1. 整轮共享一个 110 秒的截止时间（单调时钟，不受系统时间调整影响）。
2. 所有网络调用都通过 [DashScopeHttpTransport.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/DashScopeHttpTransport.java)，按“剩余时间”限时——**连读完整个响应体的时间也算在内**。
3. 时间一到：标记停止原因 `RUN_TIMEOUT`，中断工作线程，取消正在进行的 HTTP 请求（`exchange.cancel(true)`）。

---

### 第 5 步：短事务 B——对暗号后交卷

**交卷前的一个小坑**：如果工人被 110 秒闹钟中断过，线程身上会带一个“被中断”标记。带着这个标记去拿数据库连接，JDBC 驱动会直接报错。

所以进事务 B 之前有一行：

```java
boolean restoreInterrupt = Thread.interrupted() && !deadline.interruptedWorker();
```

意思是：

- 如果是**自己的闹钟**打断的 → 清掉标记，正常交卷。
- 如果是**外部**（比如 JVM 关停）打断的 → 先清掉，等事务 B 写完再恢复标记。

然后执行交卷 SQL：

```sql
UPDATE rule_agent_task
SET status = ?, snapshot_version = ?, snapshot_json = ?,
    lease_expires_at = NULL, cancel_requested_at = NULL,
    version = version + 1, ...
WHERE task_id = ?
  AND run_id  = ?                         -- 暗号①：还是我这次运行
  AND status  = 'RUNNING'                 -- 暗号②：还在运行中
  AND version = ?                         -- 暗号③：抢单后没被别人改过
  AND (cancel_requested_at IS NULL OR ?)  -- 暗号④：没人要求取消，或者我交的就是“已取消”
```

写成功后，在**同一个事务里**按顺序写审计：先写过程事件（`RE_RETRIEVE`、`VERIFICATION_RETRY`、`FAIL_SAFE_DEGRADED`），再写终态事件（`TASK_COMPLETED`、`TASK_WAITING_USER`、`TASK_FAILED`、`TASK_STOPPED`）。

### 工单状态全景图

```mermaid
stateDiagram-v2
    [*] --> QUEUED: 下单
    QUEUED --> RUNNING: 短事务 A 抢单
    RUNNING --> RESOLVED: 短事务 B 交卷
    RUNNING --> WAITING_USER: 需要追问学生
    RUNNING --> FAILED: 出错或核验失败
    RUNNING --> STOPPED: 取消或超时
    RUNNING --> QUEUED: 租约过期，换新 run_id 重跑
    WAITING_USER --> QUEUED: 学生回复，换新 turn_id 和 run_id
    QUEUED --> STOPPED: 排队时被取消
```

---

### 翻车场景 1：算到一半，服务器断电（或卡死 130 秒）

更阴险的版本：服务器没死，只是 Full GC 卡了 130 秒。醒来后它以为自己没事，准备去交卷。

系统靠 **租约 + 回收器**（[RuleAgentLeaseReaper.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentLeaseReaper.java)）处理：

```mermaid
sequenceDiagram
    participant A as 实例 1（卡住）
    participant DB as 数据库
    participant R as 实例 2 的回收器

    A->>DB: 抢单，租约 120 秒
    Note over A: Full GC 卡住 130 秒
    R->>DB: 每 15 秒扫一次过期租约（SKIP LOCKED）
    R->>DB: 改回 QUEUED，换新 run_id，retry+1，version+1
    R->>R: 事务提交后，再重新派单
    A->>DB: 醒来交卷（旧 run_id、旧 version）
    DB-->>A: 更新 0 行
    A->>DB: 记审计 TASK_STALE_WRITE_DISCARDED，安静退出
```

**分步讲**：

1. **租约过期**：没人续约，120 秒后这张单子变成“过期”。
2. **回收器巡检**：每台活着的机器每 15 秒扫一次，每批最多 32 条。先扫“排队中但已被要求取消”的单子，再扫“运行中但租约过期”的单子。
3. **处理**：
   - 还有重试机会（默认最多 2 次）→ 改回 `QUEUED`，**分配新的 `run_id`**，`retry_count + 1`，`version + 1`，记 `LEASE_REAPED_RETRY`。**事务提交之后**才重新派单。
   - 重试用完 → 收口为 `FAILED / LEASE_EXPIRED_MAX_RETRIES`。
4. **老工人醒来**：带着旧的 `run_id` 和旧 `version` 去交卷，`WHERE` 条件对不上，更新 0 行。系统记 `TASK_STALE_WRITE_DISCARDED`，丢弃迟到的结果。内存里也会比对 `activeContext == context`，老工人碰不到新的运行状态。

**什么是 `FOR UPDATE SKIP LOCKED`？**

两个保洁员同时清理过期储物柜：

- 普通加锁：第二个保洁员站在被锁的柜子前干等。
- `SKIP LOCKED`：看到柜子被别人锁了，直接跳过去处理下一个。

所以多台机器同时巡检，**互不阻塞，每张过期单子只被一台机器处理一次**。

> **比喻边界**：现实里换了骑手，老骑手送到门口用户也可能签收。代码里不会：交卷 SQL 用 `run_id + version` 锁住了门，迟到的结果**不可能写进去**。
>
> **诚实补充**（`ADR-015` 已记录）：如果回收器刚提交“改回 QUEUED”，还没来得及在内存里重新派单，这台机器也断电了，就会留下一张没人执行的 `QUEUED` 单子。目前靠任务 15 分钟总有效期兜底，以后做跨进程公共队列时再彻底解决。

---

### 翻车场景 2：学生点了取消，后台刚好算完，而且取消请求打到了另一台机器

**设定**：有 A、B 两台机器。任务在 A 上运行。学生点取消，负载均衡把请求发到了 B。B 的内存里没有这个任务的句柄。更巧的是，同一毫秒 A 刚算完准备交卷。

**解决办法**：把“取消意图”写进数据库（`V27` 新增的 `cancel_requested_at` 列），大家在**同一把行锁**上排队。

**分步讲**：

1. **B 记录取消意图**（`recordCancelRequest`）：
   - `SELECT ... FOR UPDATE` 锁住这一行。**取消、交卷、回收全都在这把锁上排队。**
   - 确认状态还是 `QUEUED / RUNNING`，前端传来的 `runId` 和 `snapshotVersion` 都对得上。
   - 写入 `cancel_requested_at = 现在`，写防重记录，记 `TASK_CANCEL_REQUESTED`。
   - **故意不改 `status`、`run_id`、`version`**（原因见下方面试题，这是本讲最精妙的设计）。
2. **如果取消请求落在 A 上**：事务提交成功后，才调用本地的 `context.requestStop(USER_REQUEST)` 加速打断。**先落库、后通知**，防止落库失败却误杀了线程。
3. **如果落在 B 上**：B 没法打断 A。但学生轮询时，只要数据库里 `cancel_requested_at` 不为空，对外就显示 `STOP_REQUESTED`。
4. **A 交卷时被拦下**：交卷 SQL 的暗号④ `cancel_requested_at IS NULL` 不成立，更新 0 行。系统发现是“被取消拦住”而不是“被别人抢走”，**不会**记成陈旧写回，而是立刻用**原来的 `run_id` 和 `version`** 再交一次，这次交的是 `STOPPED + CANCELLED`。
5. **更极端的情况**：A 正好撞上 110 秒超时（本来要交 `BUDGET_EXCEEDED`），或者执行出错（本来要交失败）。只要撞上了已落盘的取消意图，`completeWithFailure()` 也会改交 `STOPPED / CANCELLED`。**学生的取消永远优先。**

---

### 顺带：需要追问学生时，线程直接下班

如果需要问学生“你是哪一级的”：

1. 事务 B 把状态改成 `WAITING_USER`，生成一次性钥匙 `continuationToken`，设置 5 分钟等待期限（`waiting_expires_at`）。
2. **当前线程直接结束，归还名额**。绝不会在内存里干等学生 5 分钟。
3. 学生回复（`POST /messages`）后，依次检查：

| 检查 | 失败时 |
|---|---|
| 是本人、没过期、钥匙和 `expectedVersion` 都对 | `409` |
| **在事务外**重新确认上次展示的原文还有效（`work.revalidate`） | `409 EXPIRED` |
| 工单预算没超：最多 3 次运行、12 次模型调用、2 轮追问 | 拒绝 |

4. 全部通过后，短事务 CAS 把状态改回 `QUEUED`，**分配新的 `turnId` 和 `runId`**，`snapshot_version + 1`，清掉旧钥匙，记 `TASK_CLARIFICATION_RESUMED`，重新排队。

---

## 2. 【不这么写会出什么线上惨案】

### 惨案 1：图省事，用一个大 `@Transactional` 包住整个流程

| | |
|---|---|
| **偷懒写法** | 在 Service 方法上加 `@Transactional`，从抢单到交卷全在一个事务里 |
| **会发生什么** | 主连接池只有 `8 + 2 = 10` 个连接。一次查证 5～20 秒。同时来 10 个提问，10 个连接全部被占住十几秒。新提问进不来，连登录、轮询 `GET /tasks/{taskId}` 都卡住。全站 10 秒内瘫痪 |
| **现在怎么挡** | 拆成几毫秒的短事务；`PgHybridRuleRetriever` 和 AI 客户端入口直接检查，发现处于事务中就抛 `IllegalStateException` |

### 惨案 2：取消只改内存，不写数据库

| | |
|---|---|
| **偷懒写法** | 取消时只调用 `context.requestStop()` |
| **会发生什么 ①** | 两台机器时，取消请求打到没有句柄的那台，要么报“找不到任务”，要么假装成功 |
| **会发生什么 ②** | 即使单机，线程可能刚好离开业务代码、正要交卷，`requestStop()` 已经来不及。前端刚收到“取消已受理”，100 毫秒后却刷出“已完成”的正常答案 |
| **现在怎么挡** | 取消意图写进 `cancel_requested_at`，交卷 SQL 把它当第四个暗号 |

### 惨案 3：回收器用普通 `SELECT` 而不是 `SKIP LOCKED`

| | |
|---|---|
| **偷懒写法 ①** | 普通 `SELECT` 查出过期单子，再逐条 CAS |
| **会发生什么** | 两台机器选出**完全相同**的 32 条。CAS 虽然能防重复修改，但第二台机器 32 次全是白跑 |
| **偷懒写法 ②** | 用 `FOR UPDATE` 但不加 `SKIP LOCKED` |
| **会发生什么** | 第一台锁住 32 条，第二台被卡住等它整批提交。如果某一行刚好被其他事务锁着，整批扫描都跟着卡 |
| **现在怎么挡** | `SKIP LOCKED`：被锁的行直接跳过，各台机器自动错开 |

---

## 3. 【架构选型对比与代价权衡】

| 议题 | 本系统怎么做 | 常见替代做法 | 为什么选当前做法 | 代价 / 以后怎么演进 |
|---|---|---|---|---|
| **任务队列** | PostgreSQL 表 + 短事务 CAS + `SKIP LOCKED` 巡检 | RabbitMQ / Kafka + Redis 分布式锁 | 单机 / WSL2 轻量部署。一张表一个事务就能同时搞定状态、防重、审计，不用维护中间件，也没有“数据库和 MQ 状态不一致”的问题 | **代价**：数据库承担额外更新和 15 秒巡检；跨机器排队单的取消和重派要等巡检。**演进**（`ADR-001`）：日均超过 5 万单或排队持续超过 1000 时，引入独立 MQ 或多 Worker 拉取模型 |
| **并发执行** | 虚拟线程 + 两道信号量（24 / 8） | 固定平台线程池；或不设上限的虚拟线程 | 查证是典型的“长时间等网络”任务。平台线程占内存多；不设上限会打爆连接池和 API 限额 | **代价**：超过 24 个直接拒绝，需要前端引导重试。**演进**：多实例水平扩展，或接 MQ 削峰 |
| **超时控制** | 整轮共享 110 秒截止时间 + HTTP 响应体也限时 + 120 秒租约兜底 | 每个 HTTP 客户端各自设 `readTimeout`，靠租约兜底 | 各自超时叠加起来远超预期，长期占着名额；共享截止时间让所有步骤共用一份预算 | **代价**：接近 110 秒时，哪怕再等 2 秒就有结果也会被截断成 `BUDGET_EXCEEDED`；跨机器取消时，没有句柄的机器仍要等当次 HTTP 返回或 110 秒到期。**演进**：JDBC 阻塞多时补语句级超时；需要毫秒级跨机取消时加 Redis Pub/Sub |

---

## 4. 【面试官三层连环追问】

> 先按骨架自己说，再展开对照口语示范。

### 追问组 A：短事务、CAS 与租约回收

#### L1 原理：为什么拆这么多短事务？三个编号各防什么？

**考点**：保护有限的连接池；三个编号的分工。

**答题骨架**：
1. 连接池只有 `8 + 2 = 10` 个，外部调用要几秒到十几秒，不能带着事务等。
2. 流程：前置事务（下单）→ 短事务 A（抢单 + 租约）→ 无事务执行 → 短事务 B（交卷）。都用 `REQUIRES_NEW`，每次几毫秒。
3. `version`：防并发改同一行，每次状态变化 +1。
4. `run_id`：每次运行的身份，重试或新一轮就换新的，防迟到工人回写。
5. `snapshot_version`：给前端看，只有发布新结果才 +1，后台重试不影响前端。

<details>
<summary>展开：口语示范</summary>

“拆短事务的核心原因就一个：我们主连接池默认才 8+2=10 个连接，但检索和调百炼要好几秒，绝对不能带着事务去等 HTTP。所以用 `TransactionTemplate(PROPAGATION_REQUIRES_NEW)` 把数据库操作压成几毫秒：前置事务把任务和防重记录落盘；工人拿到名额后做短事务 A，`claimForExecution` 用 CAS 把 `QUEUED` 改成 `RUNNING` 并签 120 秒租约；然后在没有事务的环境里跑检索和模型；算完再开短事务 B，`completeExecution` 写回快照和审计。

三个编号：`version` 是数据库内部的 CAS 暗号，抢单、交卷、回收、追问恢复都 +1；`run_id` 是这一次运行的身份，租约重试或开新一轮就换，防止上一次迟到的线程污染新一轮；`snapshot_version` 是前端看的版本号，只有发布对外快照才 +1，前端传的 `expectedVersion` 对的就是它，所以后台重试不会打扰前端。”

</details>

**扣分雷区**：说 `REQUIRES_NEW` 只是习惯写法；说 `version` 和 `snapshot_version` 一样、每次重试都会改 `snapshot_version`。

#### L2 施压：实例 1 抢到单后卡了 130 秒，期间发生了什么？它醒来交卷怎么办？实例 2、3 同时在扫呢？

**考点**：租约过期 → `SKIP LOCKED` → 先提交再重派 → 暗号拦截迟到写回。

**答题骨架**：
1. 120 秒后租约过期，实例 2、3 的回收器（15 秒一次、每批 32 条）都会看到它。
2. `SKIP LOCKED`：实例 2 锁住后，实例 3 直接跳过，不等待也不冲突。
3. 实例 2 在同一事务内：改回 `QUEUED`、`retry_count + 1`、`version + 1`、**新 `run_id`**，记 `LEASE_REAPED_RETRY`。**事务提交后**才重新派单。
4. 实例 1 醒来带着旧 `run_id` 和旧 `version` 交卷 → 更新 0 行 → 记 `TASK_STALE_WRITE_DISCARDED`，丢弃。

<details>
<summary>展开：口语示范</summary>

“租约默认 120 秒。实例 1 卡过 120 秒后，实例 2 和 3 上的 `RuleAgentLeaseReaper` 每 15 秒扫一次、每批 32 条，会盯上这条 `RUNNING` 且 `lease_expires_at < now` 的行。因为 SQL 用的是 `FOR UPDATE SKIP LOCKED`，实例 2 锁住这行后，实例 3 直接跳过，不会干等也不会撞车。实例 2 发现没被取消、还有重试额度（默认 2 次），就在同一个短事务里改回 `QUEUED`、`retry_count + 1`、`version + 1`，生成新的 `run_id`，记 `LEASE_REAPED_RETRY`。事务提交后才重新派单。

第 130 秒实例 1 醒了，算完去交卷，它带的是旧 `run_id` 和旧 `claimedDbVersion`，`WHERE` 条件命中 0 行。仓储查一下发现不是被取消拦住的，就写一条 `TASK_STALE_WRITE_DISCARDED`，安全丢弃迟到结果。内存里 `RuntimeSlot.rememberWork` 也会比对 `activeContext`，不会污染新一轮。”

</details>

**扣分雷区**：以为分布式锁能“远程杀死”卡住的线程；说不清重派是在事务提交**前**还是**后**（答案：**取锁和改状态在同一事务，重派在提交后**）。

#### L3 拷打：都多实例了，为什么不用 MQ + Redis？PG 当队列的上限在哪？涨 10 倍怎么办？

**考点**：轻量部署下的成本收益；PG 队列的真实瓶颈；`ADR-001` 的翻案条件。

**答题骨架**：
1. 引入 MQ + Redis 后，会有“PG 任务表、MQ 消息、Redis 锁”三份真相，要做 Outbox、死信补偿，复杂度大增。
2. 当前并发本来有限（单实例 8 并发、总在途 128），PG 一个事务就能原子搞定状态、防重、取消、审计。
3. 瓶颈：写放大（每单至少 2 次主表更新 + 多次审计插入）、15 秒轮询、MVCC 死元组和 Vacuum 压力；重启后没有内存调度器主动拉取普通 `QUEUED` 单。
4. 翻案条件：日均 5 万单或排队持续上千。仓储已经是接口（`RuleAgentTaskStateRepository`），可以平滑拆出独立队列层。

<details>
<summary>展开：口语示范</summary>

“选 PG 一表扛到底，是用工程复杂度换稳定性。引入 MQ + Redis，马上就要面对‘PG 任务表、MQ 投递、Redis 锁’三份真相怎么一致，得上 Outbox 本地消息表、死信补偿。而我们并发本来就有限，单实例 8 并发、总在途 128。用 PG 行锁加 `SKIP LOCKED`，一个 ACID 事务就把状态、防重、取消意图、审计原子搞定，没有额外中间件，单人维护也轻松。

瓶颈也很清楚：写放大和轮询空耗。每个任务至少 2 次主表更新加多次审计插入，还有 15 秒一次的扫描。如果日均 5 万单、常驻排队上千条，也就是 `ADR-001` 写的翻案点，MVCC 死元组和 Vacuum 压力会上来，而且重启后没有调度器主动拉普通 `QUEUED` 任务。到那时，因为 `RuleAgentTaskStateRepository` 已经是接口，可以拆出独立队列层，比如 RabbitMQ 或无状态 Worker 池按 `SKIP LOCKED` 主动拉取，让 PG 只存核心状态。”

</details>

**扣分雷区**：硬说“PG 和 Redis/MQ 一样快”；看不到高频 `UPDATE` 带来的死元组膨胀和轮询延迟。

---

### 追问组 B：跨实例取消与 110 秒中断

#### L1 原理：取消打到没有句柄的机器，怎么既返回成功、又拦住另一台机器的正常结果？为什么写取消意图时故意不改 `version`？

**考点**：同一行锁排队 + 第四个暗号 + 不改 `version` 让原工人自己收尾。

**答题骨架**：
1. B 在短事务里 `SELECT ... FOR UPDATE` 锁行，检查状态和 `runId`、`snapshotVersion`，写 `cancel_requested_at`，记审计。
2. 不改 `version` 和 `run_id`：如果改了，A 的暗号全部对不上，**连“已取消”都交不了**，只能等 120 秒租约过期让回收器收尸。
3. 不改的话：A 交卷时被 `cancel_requested_at IS NULL` 拦下，然后**用原暗号立刻补交 `STOPPED / CANCELLED`**，秒级收口。

<details>
<summary>展开：口语示范</summary>

“B 收到 `POST /cancel` 后，在 `recordCancelRequest` 短事务里先用 `SELECT ... FOR UPDATE` 锁住任务行，确认状态是 `QUEUED/RUNNING`、`runId` 和 `snapshotVersion` 匹配，然后写防重表、把当前时间写进 `cancel_requested_at`、记 `TASK_CANCEL_REQUESTED`。

为什么故意不改 `version` 和 `run_id`？因为一旦 `version + 1`，A 上的线程就再也没法用自己的 `claimedDbVersion` 写回了，只能等 120 秒租约过期让回收器收尸。保持不变的话，A 跑完进事务 B，最后一个条件 `cancel_requested_at IS NULL OR isCancellationCompletion` 会挡住正常答案；接着 `TaskStore` 发现有取消意图，当场用原来的 `run_id` 和 `claimedDbVersion` 补交一份 `STOPPED / CANCELLED`，秒级干净收口。”

</details>

**扣分雷区**：回答“取消接口直接把 `status` 改成 `STOPPED`”——这样正在运行的线程变成无主状态，也没法由工人自己写完整的取消快照。

#### L2 施压：A 刚好 110 秒超时（想交 `BUDGET_EXCEEDED`），同一毫秒 B 写入了取消意图。谁赢？A 被中断后为什么 JDBC 不报错？

**考点**：`completeWithFailure` 的补偿逻辑；进事务 B 前清中断标记。

**答题骨架**：
1. A 想交 `BUDGET_EXCEEDED`，不是“取消终态”，被暗号④拦下。
2. `completeWithFailure` 接着调用 `isCancellationRequested(claimed)` 复查，发现有取消意图 → 用原暗号补交 `CANCELLED`。**取消赢。**
3. 中断标记：离开业务区间、进事务 B 前执行 `Thread.interrupted()` 清掉标记；如果是外部中断，事务 B 提交后在 `finally` 里恢复。

<details>
<summary>展开：口语示范</summary>

“第一，A 因为 110 秒超时走 `completeWithFailure`，打算写 `BUDGET_EXCEEDED`。这不是用户取消，所以 `isCancellationCompletion == false`，被 `cancel_requested_at IS NULL` 拦下返回 false。接着 `completeWithFailure` 调用 `isCancellationRequested(claimed)` 复查，发现库里已经有取消意图，就用原 `runId + claimedDbVersion` 补交一次 `ReasonCode.CANCELLED`。最终一定是用户的取消赢，不会卡在 `RUNNING`。

第二，中断标记。`AgentRunTask.createScoped` 把中断限制在业务区间里。离开业务区间、进事务 B 之前，`TaskStore` 执行 `Thread.interrupted() && !deadline.interruptedWorker()` 把标记清掉，所以拿 Hikari 连接和执行 SQL 时是干净线程。如果是外部系统发来的中断，不是我们自己闹钟发的，就等事务 B 提交后在 `finally` 里恢复。”

</details>

**扣分雷区**：说“Java 中断不影响 JDBC”；答反了胜负，让超时覆盖了用户的取消。

#### L3 拷打：B 没有 A 的句柄，A 正在调的 AI 请求不会立刻停，这不是白浪费 Token 吗？

**考点**：`ADR-015` 的取舍——正确性零妥协，接受罕见情况下的少量算力浪费。

**答题骨架**：
1. 承认：跨机器无句柄时，那次在途调用可能白跑完，然后被拦下丢弃。
2. 底线守住了：取消后的结果**绝不会**展示给学生。
3. 浪费有上限：单次模型最长 20 秒、整轮 110 秒；“提交后秒取消”本来就少，而且取消请求大概率落在同一台机器（有句柄就能立刻停）。
4. 为这点浪费引入 Redis Pub/Sub 或跨机 RPC 不划算。
5. 翻案条件：单次执行变成几分钟的昂贵长任务，或跨机取消比例明显上升，就在取消落库后加一条异步广播。

<details>
<summary>展开：口语示范</summary>

“您算得没错，这是我们刻意接受的代价。跨节点没有句柄时，本地没法立刻取消远端的 `HttpClient` Future，那次在途调用可能白跑完，然后被事务 B 的取消条件拦下。我们接受它，是因为首先要守住的底线是‘绝不把取消后的结果给学生’，这已经靠行锁加第四个暗号保证了。其次，单次模型请求最长 20 秒、整轮 110 秒，提交后又秒取消本身是低频事件，而且取消请求大概率落在同一个实例上，有本地句柄就能立刻停。为了这点小概率浪费上一套 Redis Pub/Sub 或跨节点 RPC，对单人维护的轻量架构不划算。`ADR-015` 里也留了触发条件：如果以后单次执行变成几分钟的昂贵长任务，或者跨节点取消比例明显上升，就在取消提交后挂一条轻量异步广播去唤醒远端。”

</details>

**扣分雷区**：嘴硬说“不会浪费”；不知道无句柄的机器只能靠数据库拦截，无法远程打断在途 HTTP。

---

## 5. 【3 句人话总结 + 必看源码清单】

### 3 句话

1. 所有可靠性设计归结为一句：**数据库连接绝不陪 AI 一起等**。下单、抢单、交卷各是几毫秒的短事务，慢活在外面做，还戴着 110 秒的紧箍咒。
2. **`version` 防同时改，`run_id` 认工号，`snapshot_version` 管前端显示**；断电靠 120 秒租约 + 15 秒 `SKIP LOCKED` 巡检换新工号重跑，迟到的老工人一律拦在门外。
3. **取消意图写进数据库，作为交卷的第四个暗号**；故意不改 `version`，让原工人能自己交“已取消”；无论正常完成还是超时，撞上取消都以取消为准。

### 必看源码（按顺序）

| 顺序 | 文件 | 先看什么 |
|---|---|---|
| 1 | [BoundedVirtualTaskExecutor.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/BoundedVirtualTaskExecutor.java) | 只有约 120 行，最好入门：两个 `Semaphore` 和 MDC 传递 |
| 2 | [JdbcRuleAgentTaskStateRepository.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/JdbcRuleAgentTaskStateRepository.java) | `createTask`、`claimForExecution`（A）、`completeExecution`（B）、`recordCancelRequest`、`reapExpiredLeases` |
| 3 | [RuleAgentTaskStore.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentTaskStore.java) | `create`、`message`、`cancel`、`execute`（注意清中断标记那一行）、`completeOutcome`、`completeWithFailure` |
| 4 | [RuleAgentRunDeadline.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentRunDeadline.java)、[DashScopeHttpTransport.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/DashScopeHttpTransport.java) | 两个文件合计不到 170 行：共享截止时间怎么限制完整响应体 |
| 5 | [V24 迁移](../../knowledge/src/main/resources/db/migration/V24__create_rule_agent_task_reliability_tables.sql)、[V27 迁移](../../knowledge/src/main/resources/db/migration/V27__persist_rule_agent_cancel_intent.sql) | 三张核心表、唯一约束、`cancel_requested_at` |

---

## 6. 闭卷自测

<details>
<summary>1. 交卷 SQL 的 WHERE 里有哪 4 个条件？分别防什么？</summary>

- `run_id = ?`：防上一次运行的迟到工人。
- `status = 'RUNNING'`：防已经结束或被改回排队的单子被覆盖。
- `version = ?`：防抢单后被别人改过。
- `cancel_requested_at IS NULL OR 我交的就是取消`：防取消后还写入正常结果。

</details>

<details>
<summary>2. 回收器是在事务提交前还是提交后重新派单？为什么？</summary>

提交后。如果提交前就派单，事务万一回滚，就会有一个线程在跑一张数据库里并不存在的新运行，造成状态不一致。

</details>

<details>
<summary>3. 需要追问学生时，为什么线程要直接结束，而不是等学生回复？</summary>

干活名额只有 8 个。学生可能几分钟后才回复，线程干等会占满名额，其他人的提问都进不来。所以发布追问后立即归还名额，学生回复时再分配新的 `turnId` 和 `runId` 重新排队。

</details>
