# 第 5 讲：终极面试实战手册

> **对应基线**：`main` 分支（`d65ca06e`）。前四讲把每个模块拆成了大白话故事，这一讲专门帮你把这些珍珠串成一条在面试官面前“能开场、能扛压、能谈代价、能谈演进”的实战武器库。

---

## 一、自然口语化项目介绍稿（3 分钟主版本 + 60 秒快答版）

### 版本 A：3 分钟完整口语版（适合项目深挖开场）

> **（30 秒：痛点与定位）**  
> “我做的这个项目叫 ZhkuAgent，主要解决高校学生和教务场景下**高严谨校规查证**的问题。学校的学生手册、选课重修、学位授予规定非常琐碎——不仅‘第 24 条’和‘第二十四条’混用、经常在条款末尾藏着一句‘但……除外’彻底逆转结论，而且 2022 级、2023 级、2024 级不同入学年级的规定还经常打架。普通 RAG 套个大模型直接答，只要错一个学分数字或者串了一个年级，就会直接误导学生退选课甚至影响毕业，所以我们整个系统最核心的工程目标不是‘怎么调大模型’，而是**用确定性工程边界把 AI 的不确定性彻底关进笼子里**。”
>
> **（90 秒：核心架构与四大硬边界）**  
> “整个核心主链在 `knowledge` 模块下的 `ruleagent` 和 `retrieval/structured`，前后端用一套极其严格的 `schemaVersion=3` 合同死磕到底。具体拆成四道防线：  
> **第一道在异步任务调度层**：因为检索加上大模型推理动辄好几秒，我们绝不允许长耗时 HTTP 阻塞只有 8～12 个连接的 Hikari 数据库池。所以我把任务执行强行拆成**‘前置幂等短事务 → 短事务 A（CAS 抢占并签 120 秒租约）→ 无事务区虚拟线程执行（戴着 110 秒共享单调时钟死线）→ 短事务 B（带版本号、runId 和持久化取消意图的三重栅栏 CAS 写回）’**。并发上用 Java 21 虚拟线程配双层信号量做有界背压（默认 8 并发 + 16 排队），防突发打穿；多实例之间靠 PostgreSQL 16 的 `FOR UPDATE SKIP LOCKED` 每 15 秒跳锁巡检回收僵尸租约。  
> **第二道在混合检索与门控层**：入库时我们自己写了按‘编/章/节/条’切分的父子切片器，超 450 字才拆子块并把‘但书/列举’强制粘在主句上。检索时事务外算 1024 维向量，进只读短事务开 `pgvector 0.8.6` 的 `hnsw.iterative_scan = relaxed_order` 防严苛年级过滤下 HNSW 漏召回，再配 PG 原生 `simple tsvector + pg_trgm + Java 侧教务同义词/条款号归一化` 双路各自捞 32 条，用 RRF 融合并折叠回完整父条款，然后交百炼重排模型精排到 Top-8（带主备切换 5 分钟冷却与 RRF 降级）。生成前还有硬门控：**Top-1 低于 `0.75` 整轮零模型快拒，逐条低于 `0.30` 剔除，双路全挂直接判失败不撒谎**；学生没报年级且头部核心窗口触发 `0.90 / 0.75 / 0.20` 跨版本冲突时，零 LLM 直接发澄清追问年级，用户答完下一轮强制重检。  
> **第三道在生成与防幻觉核验层**：为了彻底干掉模型手抄长引文容易漏字误杀的问题，我们在门控后把原文预先切好带索引的 `P<n>-S<n>` 句段标签，让模型做三态 JSON 填表时**只输出 `spanIds`**，由服务端无缝合并拼回精确原文和 UTF-16 偏移，再用纯 Java 写的确定性核验器做白名单、条款号归因、跨年级词面污染复核——只给 1 次带错误码重写机会，再不过或上游超时立刻 `Fail-Safe` 截断，只附最多 3 条 `SCOPE` 原文不放行未证实结论。  
> **第四道在前端与读接口**：前端逐字段数清键值、断网不自动重发而用幂等键查 `recover`，每次 `GET` 查询还实时复核数据库校验和与生效状态，后台一撤回过时校规，前台立刻 `409` 收回旧结论。”
>
> **（45 秒：量化实测证据）**  
> “这套设计我们都在工程台账（Engineering Ledger）里跑过 Baseline-First 对照实测：在真实 PG16 消融里，打开 `hnsw.iterative_scan` 让严苛年级过滤题的 Recall@5 从 `0.0000` 恢复到 `1.0000`；父子切片护但书把但书完整率从滑窗的 `0.0000` 提到了 `1.0000`；接上重排后 35 题评测 `Recall@1` 和 `MRR` 都做到了 `1.0000`（P50 323ms）；而确定性核验平均只花 `0.08 毫秒`，38 题实测里虚假引用和跨年级泄露全部是 `0`。”
>
> **（15 秒：诚实披露与边界反思）**  
> “当然我也很清楚目前的边界：像最近刚合流主干的 `spanIds` 服务端回填以及‘不同考核状态是否越界外推’的适用性控制实验，在当前免密钥离线收尾环境下，线下单测和回环合同全过，但真实公网在线复跑与真实并发压测还在待实测清单里；而且纯代码核验只能保词面忠实和年级不串，挡不住逻辑上的资格外推，这也是下一步线上验证后重点推进的方向。”

---

### 版本 B：60 秒电梯压缩版（适合一面快问开场）

> “ZhkuAgent 是一个面向高校严谨校规查证的 Java 21 / Spring Boot + PostgreSQL 16 + Vue 3 系统。为了彻底解决大模型幻觉、多年级校规打架以及慢 AI 请求拖死数据库的问题，我重点做了三件事：  
> 第一，用**短事务 A/B + 乐观锁 `version/runId` + `SKIP LOCKED` 租约回收 + `V27` 持久化取消意图**，把外部检索和 LLM 全程隔离在 DB 事务外，保证断电、重启、跨节点取消都不会丢失或覆盖状态；  
> 第二，在单台 PG16 里落地**保护‘但书’的父子切片 + `hnsw.iterative_scan` 迭代向量检索 + `simple tsvector/pg_trgm` 词法混合召回**，接百炼精排后用 `0.75/0.30` 门控和 `0.90/0.75/0.20` 跨版本冲突检测把关；  
> 第三，引入**句段 ID（`spanIds`）服务端回填 + 0.08ms 纯代码确定性核验 + Fail-Safe 降级**，再配合前端严格合同和读时实时撤回核查。线下 189 项定向回归全过，PG16 真库消融关键题 Recall@1 达到 1.0000、虚假引用为 0。”

---

## 二、全局架构选型代价总表（8 大核心 Trade-offs 一览）

| 模块 | 本系统最终选型 | 直接带来的核心收益 | 刻意付出的代价与局限 | 什么条件下必须翻案重构（Revisit Trigger） |
|---|---|---|---|---|
| **1. 任务调度** | PG16 主表 + `REQUIRES_NEW` 短事务 CAS + `SKIP LOCKED` 巡检 | 零 MQ/Redis 中间件开销，单 ACID 事务锁死状态/幂等/审计三方一致 | PG 承担行更新与 15s 巡检写入压力；重启后普通孤立 `QUEUED` 依赖 TTL；跨实例取消不立即断网 | 日均任务 > 50,000 或积压持续 > 1,000，或需实时跨节点中断时引入 MQ / Worker 池 |
| **2. 并发执行** | Java 21 虚拟线程 + 双层信号量（8 并发 / 24 准入）+ 110s 共享死线 | 极低线程内存占用应对高 I/O 阻塞，严防突发流量打穿 DB 池与 API 限流 | 超过 24 准入直接拒单（429/Unavailable）；逼近 110s 时哪怕差 2 秒出结果也会被截断 | 多实例水平扩容分担，或改异步 MQ 削峰；JDBC 卡顿时补语句级取消 |
| **3. 词法检索** | PG16 原生 `pg_trgm` + Java 侧 `AcademicLexicalTokenizer` + `simple` GIN | 兼容官方 `pgvector` 标准镜像免编译 C 扩展；精准解决 `第24条↔第二十四条` 与同义词 | `lexical_tokens` 冗余存储，依赖 Java 端词典更新；`ts_rank_cd` 无全局 IDF 长度归一 | 有效切片 > 100,000 且词法 P95 > 80ms，或扩到百万长新闻导致 MRR 跌 > 10% 时上 ES |
| **4. 向量过滤** | `vector(1024)` 部分 HNSW + 前置硬过滤 + `SET LOCAL hnsw.iterative_scan=relaxed_order` | 消灭严苛年级过滤下 HNSW 漏召回（Recall@5 从 0 救回 1.0），P50 仅 3.5ms | 当某个过滤值占比极稀疏（< 1%）时，迭代扫描仍可能触达 `max_scan_tuples` 耗时上升 | 单一条件占比 < 1% 且耗时 > 50ms 时按 `doc_family_id`/年级拆分部分索引或表分区 |
| **5. 切片与入库** | “编/章/节/条”父子切片（450 字保但书）+ GitOps 离线 CLI Diff | 但书完整率 1.0000；复用 `git diff` + SHA-256 零后台开发成本 | 改切片须递增 `chunking_version` 重建；非技术人员不能在网页直接拖拽发规章 | 教务部门需每周高频自助发动态通知时，在 `governance/` 上加轻量 HITL Web UI |
| **6. 精排服务** | 百炼 `qwen3.7-text-rerank` API（5 分钟主备冷却 + RRF 降级）+ `0.75/0.30` 门控 | 零本地 GPU/内存，支持教务 `instruct`；`Recall@1` 从 0.80 提到 1.00（`E5` 实测） | 公网往返 ~320ms 延迟 + Token 费用；换模型或降级回 RRF 时需要校准/绕过静态分数线 | `0.75/0.30` 在切备选模型时出现异常误杀；或需完全断网内网部署时替换本地重排节点 |
| **7. 生成与核验** | `spanIds` 服务端回填 + 纯代码 5 项确定性核验 + 1 次重写 + `SCOPE` Fail-Safe | 0.08ms 毫秒级抓包，消灭手抄漏字与虚假条款号/跨年级词面泄露（0 捏造） | 纯代码挡不住“引用全对但适用前提外推错误”的逻辑幻觉；超长单段受 4096 限制 | 在线确认适用性 Prompt 有效后合入生产；引入数值推算/跨多条推理时加异步 NLI 二审 |
| **8. 契约与展示** | 前后端 `v3` 精确字段校验 + `V26` 审计隔离 + `GET` 实时复核撤回 | 零静默契约漂移；Token 账本防重计；后台撤回校规前端立刻收回旧结论 | 前后端发版强耦合；每次轮询 `GET /{taskId}` 多一次 `OriginalReader` 校验开销 | 接多端独立演进时升 `schemaVersion=4`；读库高并发时加批量校验或知识版本水印短缓存 |

---

## 三、5 条跨模块综合连环追问实战剧本

### 剧本 1：全链路一致性——“从点击提交到资料被撤回”
*跨越模块：`RuleAgentTaskController` → `RuleAgentTaskStore` → `JdbcRuleAgentTaskStateRepository` → `rule-task-workflow.js`*

- **L1（原理核实）：从学生点击提交问题开始，到后台撤回某份校规导致前端把已显示的旧答案收回去，这中间到底靠哪几把锁、哪几个检查保证了“不错乱、不重复、不留旧毒瘤”？**
  - **考察意图**：串起幂等键、Owner 隔离、`dbVersion/snapshotVersion` 和实时 `OriginalReader` 复核。
  - **高分回答**：“前端先生成唯一 `clientRequestId`，进门先过 `RuleAgentTaskController` 的角色、Session 绑定 `Owner(actorId, sessionNonce)` 和 `PreviewIdentityRepository` 校验；创建工单走 `uq_rule_agent_task_idempotency` 数据库唯一约束，并发撞车回滚后开新只读事务重读防重；执行层靠短事务 A/B 的 `version + runId` CAS 锁死写入；展示层前端用 `validateRuleAgentSnapshot` 精确验键，轮询检查 `version` 单调不回退；最关键的是最后一步撤回：哪怕结论已经存进 `snapshot_json`，只要前端刷新或轮询 `GET /{taskId}`，控制器都在锁外调用 `currentEvidence()` 重新查库对比每条证据的 `sourceId/chunkId/revision/checksum/起止偏移/引文`，后台一撤稿立刻返回 `409 TASK_EXPIRED`，前端收到 `404/409` 就清理历史记录和旧答案，置 `evidenceUnavailable=true`。”
  - **致命扣分点**：以为只在提交那一刻查一次权限和有效性，结果刷新旧任务时直接把 `snapshot_json` 吐出去。

- **L2（极端施压）：假设学生在“断网提交结果未知”的状态下点了一次“放弃等待”，然后又新提了一个问题；结果 1 分钟后网络通了，学生发现刚才那个旧问题其实已经在后台算完了。此时两个任务的数据、历史列表和前端本地状态怎么做到不打架？**
  - **考察意图**：`state.pending` vs `state.abandonedRequest` 的语义和原请求键隔离。
  - **高分回答**：“看 `rule-task-workflow.js` 第 105～108 行就很清楚：点‘放弃等待’调用 `abandonPending()` 时，它**不会丢弃旧的 `clientRequestId`**，而是把它挪进 `state.abandonedRequest`，然后把 `state.pending` 清空。这样新问题可以使用一个**全新的 `clientRequestId`** 合法提交创建新任务，互不冲突；如果用户回心转意想找回断网那笔单子，点查询依然可以用 `abandonedRequest` 里的老键调 `GET /requests/{action}/{requestId}` 把老 `taskId` 查回来恢复，前端的 `history` 和 `state.ticket` 都用 `taskId` 隔离，新老任务完全井水不犯河水。而且如果在切任务或切换登录态时，前端还有 `generation` 和 `session.state.epoch` 两个代数锁，旧异步回调回来只要对不上当前代数就直接扔掉。”
  - **致命扣分点**：说不清 `abandonPending()` 和直接 `reset()` 的区别，误以为放弃等待会删掉服务端任务或导致无法用原键查回。

- **L3（架构拷打）：如果要求所有正在看旧答案的浏览器页面在教务处撤回校规后 **3 秒内被动自动收起结论**（不用等用户自己刷新或点原文），现有架构差在哪里，怎么最低成本改出来？**
  - **考察意图**：识别“短轮询只发生在 `ACTIVE` 态，终态后停止轮询”的现有机制，给出 SSE/WebSocket 或轻量版本心跳方案。
  - **高分回答**：“目前前端只要任务进入 `RESOLVED / FAILED` 等终态，就会 `stopPolling()` 停掉轮询，所以用户不动页面或不去点原文，确实不会立刻感知到后台撤稿。最低成本的改法有两条：如果允许极低频保底，可以给展示中的终态结果加一个后台低频版本水印检查（或每次切回标签页触发 `visibilitychange` 调一次 `GET /{taskId}`）；如果真要求 3 秒内强推送，就在网关层加一条基于 `doc_family_id` / `source_id` 的轻量 SSE 失效广播通道，前端订阅自己当前快照引用的 `sourceId` 列表，后台一撤回发个失效事件，前端收到就顺手调一次 `refresh()` 触发标准的 `409` 撤回流程，不破坏任何现有的 v3 合同。”
  - **致命扣分点**：瞎吹现在已经用 WebSocket 实时推了（实际源码全走短轮询 `queuePoll(800)`）。

---

### 剧本 2：高并发与慢上游雪崩防护——“百炼接口突然卡成 30 秒”
*跨越模块：`RuleCheckPreviewConfiguration` (Hikari) → `BoundedVirtualTaskExecutor` → `RuleAgentRunDeadline` → `DashScopeHttpRulePassageReranker` → `RuleAgentLeaseReaper`*

- **L1（原理核实）：某天晚上全校抢选修课，学生蜂拥进来问规则，同时阿里云百炼的 Rerank 和 Chat 接口开始狂抖——部分请求 429 限流、部分请求卡住 30 秒不返回响应体。请按请求流向，说出系统里一共有哪 5 道防雪崩机制按先后顺序顶住这波压力？**
  - **考察意图**：串联起背压、死线、连接池、冷却与租约回收五道防线。
  - **高分回答**：“第一道是**前端限流与入队背压**：`BoundedVirtualTaskExecutor` 的 `admissionSlots` 总容量只有 `8+16=24`，第 25 个直接快速失败抛 `RejectedExecutionException` 转 `TASK_EXECUTION_UNAVAILABLE`，而 `concurrencyPermits=8` 限制了最多只有 8 个重任务同时往外发 HTTP；第二道是**数据库连接池绝对保护**：P0 统一配置了 10 连接左右的 `HikariDataSource`（建连/读/取消仅 `1/2/1s`），且所有检索与百炼客户端全部在事务外运行、入口显式断言无活跃事务，所以百炼卡 30 秒期间 DB 活跃连接始终接近 0，快照查询和登录绝不跟着死；第三道是**重排主备切换与 5 分钟冷却**：主重排模型超时或 429 后切备选 `qwen3-rerank`，遇 403/404 直接设 5 分钟冷却少走冤枉路，备选也挂了秒级降级回 RRF；第四道是**110 秒共享死线 + 完整响应体限时**：`RuleAgentRunDeadline` 约束整轮累计耗时不超过 110 秒，`DashScopeHttpTransport` 连完整响应体读取一并限时并在超时时 `exchange.cancel(true)` 掐断在途流，到点释放信号量许可；第五道是**120 秒租约 + 15 秒跳锁巡检**：万一某台实例彻底卡死或 OOM，活着的节点 120 秒后抢回重跑或收敛失败。”
  - **致命扣分点**：漏掉 `DashScopeHttpTransport` 既限制响应头也限制**完整响应体**，或者说不清为什么 P0 要把 DB 池和外调分离。

- **L2（极端施压）：在上面那个场景里，假如有一个虚拟线程在调 `DashScopeHttpRuleChatClient` 时卡了 109.9 秒，刚好在它收到百炼返回的 `200 OK` JSON 准备解析的时候，110 秒的 `RuleAgentRunDeadline` 闹钟响了并打断了它。请问接下来这 1 秒内这个线程发生了什么？最后信号量会不会泄漏、数据库里会落成什么状态？**
  - **考察意图**：`RuleAgentRunDeadline.checkActive()` 检查点、异常捕获转 `completeWithFailure`、清理中断位进事务 B、`finally` 归还信号量。
  - **高分回答**：“就算第 109.9 秒拿到了响应，管线在调用核验器之前和进入 `finalizeContext` 之前都会密集调 `RuleAgentRunDeadline.checkActive()`，此时直接检测到超时且 `context.stopReason() == RUN_TIMEOUT`，抛出 `CancellationException` 并终止当前运行，绝对不会发布超时的结论。接着退出 `deadline.start()` 的 `try` 块，先经过 `finally { jobs.decrementAndGet(); }`。进入事务 B 前，`RuleAgentTaskStore` 第 672 行先调用 `Thread.interrupted()` 把自己那 110 秒闹钟打上的中断位清掉，保证事务 B 拿 Hikari 连接写库不报错。随后在 `completeWithFailure` 里根据 `stopCode(context)` 判定是 `RUN_TIMEOUT -> BUDGET_EXCEEDED`，通过事务 B 原子落盘 **`TaskStatus.STOPPED` + `AgentRunState.CANCELLED`（或依据合同 `STOPPED` 允许状态）+ `ReasonCode.BUDGET_EXCEEDED`**。最后整个 `Runnable` 退出，外层 `BoundedVirtualTaskExecutor` 在 `finally` 块里确保归还 `concurrencyPermits` 和 `admissionSlots`，**零信号量泄漏、零连接泄漏**。”
  - **致命扣分点**：以为被中断了就会直接丢异常退出，从而把信号量或状态永久卡在 `RUNNING`。

- **L3（架构拷打）：仔细看你的配置：单个任务虚拟线程跑得再快，默认并发只有 `8`（排队 `16`），而单轮死线却放到了 `110 秒`。这意味着如果上游百炼真的持续变慢到每轮跑 100 秒，你每台机器每分钟吞吐量才不到 5 个请求！别人一压测就全吃 429，这个参数设计是不是太保守了？**
  - **考察意图**：理解 8 并发背后的真实约束（WSL2 单机资源 + P0 连接池 `8+2` 配比 + 正常平均延时 1～3s），以及高负载下的差异化调优策略。
  - **高分回答**：“这个数字是严格算过硬件账的！首先默认 `8` 并发是跟 P0 的 Hikari 主连接池（`并发上限 + 2 = 10`）、以及阿里云百炼单账号 RPM/TPM 限流配齐的；正常百炼健康时一轮端到端也就 1.5～4 秒，8 并发每分钟能扛 120～300 轮，足够校园受控场景。而之所以给死线留到 `110 秒`（`120 秒`租约内），是因为合同预算里单 run 最多允许 5 次模型尝试 × 20 秒 + 检索重排余量，主要用来兜住极端重试而不是常态耗时。如果真的遇到上游大面积慢到百秒级的故障，靠调大并发到 200 反而会彻底打爆百炼 API 触发全站 429 雪崩；正确的应对是**在 `DashScopeHttp*` 层缩短单次超时并加断路器（Circuit Breaker）快速降级 Fail-Safe**，而不是无限放宽并发占用池。”
  - **致命扣分点**：直接答“那我把 `DEFAULT_MAX_CONCURRENT` 改成 500 就行了”（违背 `BoundedVirtualTaskExecutor` 上限 256 且瞬间打爆 DB 池与百炼额度）。

---

### 剧本 3：检索精度、拒答边界与防幻觉的三道联动防线
*跨越模块：`StructuredRuleChunker` → `PgHybridRuleRetriever` → `HybridOnlineRuleAgentPipeline` → `PassageSpanIndexer` → `DeterministicCitationVerifier`*

- **L1（原理核实）：为什么你们不在入库时把 PDF 随便切切，或者在生成后直接让大模型顺便检查一遍有没有幻觉，非要在“切片—检索门控—生成核验”三个地方各加一套复杂逻辑？它们之间是怎么接力配合的？**
  - **考察意图**：看懂三道防线是“上游少喂垃圾，中游不硬答，下游兜死偏移与编造”，缺一不可。
  - **高分回答**：“因为这三环是串联放大的：**上游切错，神仙难救**——如果定长滑窗把‘但作弊除外’切丢了（实测完整率 `0.0000`），后续重排和核验再厉害，大模型也只能对着半句话做出错误肯定；**中游不挡，成本和胡说暴增**——如果没有 `0.75/0.30` 门控和冲突检测，库外问题全喂给大模型硬编，或者跨年级条文一起塞进 Prompt 让模型自己猜，Token 飞涨且必然串台；**下游不核验，最后一步破防**——就算前面捞回的 8 条父条款全对，大模型自己还是有概率张冠李戴条款号、或者把参考背景里的异年级数字写进结论。所以我们上游父子切片保完整，中游 `0.75/0.30` 与 `0.90/0.75/0.20` 挡杂音与打架，下游用 `spanIds` 服务端回填加 `0.08ms` 确定性核验死磕白名单、条款号归因和跨年级污染，三环相扣才压出了实测 0 捏造引用。”
  - **致命扣分点**：把三环孤立开讲，看不出前一步失真对后一步的毁灭性影响。

- **L2（极端施压）：有一名学生问了一个很长很绕的问题，包含三个子问（分号隔开），其中前两问在手册里有明确规定，第三问手册里根本没写；另外，检索返回的第 1 条条文很长（4500 字），大模型针对前两问只选了第 1 条里的前 4 个连续句段（合计 3800 字），又对第 2 问选了第 2 条里的 2 个不连续句段。请问这一轮最终怎么打包？会不会因为第 1 条总长 4500 字或者第三问没写，把整轮给 Fail-Safe 掉了？**
  - **考察意图**：考察对 `unaddressed_gaps`（`Coverage.PARTIAL`）、`mergeAdjacent` 4096 边界、`Evidence` 数量(8)和总字节(32KiB)上限、`buildSingleFocusSubquestions` 的精确认知。
  - **高分回答**：“不会整轮 Fail-Safe，具体拆解非常精细：**第一，关于 4500 字长条文**：因为第 1 问只选了前 4 个连续句段合计 3800 字，服务端 `PassageSpanIndexer.mergeAdjacent` 会把它们合并成 1 条 `Evidence`（`< 4096` 上限，完美通过！哪怕以后合并超 4096，它也会按句段拆开保证每段 `<= 4096`，只要总证据不超过 `8 条 / 32768 字节`就行）；**第二，关于第 2 条里 2 个不连续句段**：`mergeAdjacent` 发现 `current.end() != next.start()`，**绝不跨过中间没选的句子强行拼接**，而是拆成 2 条独立 `Evidence` 同时绑定给第 2 条 `Claim`；**第三，关于第三问手册没写**：AI 按规则把前两问写进 `claims`，把第三问的缺口写进 `unaddressed_gaps`，然后 `completeVerifiedAnswer` 生成 `Issue(REVIEWED_FACT_COVERAGE_GAP)`，于是整轮结果是 **`TaskStatus.RESOLVED`、`AgentRunState.INCOMPLETE`、`Coverage.PARTIAL`**。对了，顺便补一个源码里的真实边界细节：当前 `HybridOnlineRuleAgentPipeline` 在生成阶段还是把复合问题合并为单焦点主问，对于分号拆出的第 2、3 个子问结构，在 `buildSingleFocusSubquestions` 里会给后续子问挂一个提示结合主问或单独拆问的 `SCOPE_LIMIT` / `DATA_GAP` 占位 issue。”
  - **致命扣分点**：误以为第 1 条超 4096 就直接报错（选中的句段合并后未超 4096 即可），或者误以为不连续的两个句段会被拼成一条带省略号的引用（绝对禁止！），或不知道 `unaddressed_gaps` 会让结果变成 `RESOLVED + PARTIAL + INCOMPLETE`。

- **L3（架构拷打）：我注意到一个现象：`PassageSpanIndexer` 是按中文句号分号切的句段。那如果有两条信息跨句了——比如第 1 句说“学生申请重修”，第 3 句才说“不得超过 15 学分”，中间第 2 句是一大段废话。模型选了 `["P1-S1", "P1-S3"]` 绑定到同一条 `Claim` 上，这在你们合同和前端展示上行得通吗？**
  - **考察意图**：`EvidenceRelation` 一对多关系（1 条 Claim 可挂多条 Evidence）与前端引文定位展示逻辑。
  - **高分回答**：“完全行得通！这正是 `RuleAgentContract` 设计成 **Claim 与 Evidence 通过 `EvidenceRelation` 多对多关联**的原因。像你说的 `["P1-S1", "P1-S3"]` 不连续时，`mergeAdjacent` 会故意保留中间间隔，产出 `e1`（对应 S1）和 `e2`（对应 S3）两条独立的 `Evidence`，然后生成两条 `EvidenceRelation` 把 `e1`、`e2` 同时连到 `c1` 这条主张上。只要整轮总的 `Evidence` 不超 8 条、总字节不超 32KiB，核验器和合同全绿通过，前端右侧原文面板也会把这两段分别作为独立证据高亮展示，既不丢上下文，又不把中间无关废话混进引文里。”
  - **致命扣分点**：以为 1 条 `Claim` 只能有 1 条 `Evidence`（其实合同强制的是 `>= 1`，完全支持多条）。

---

### 剧本 4：多轮澄清的三端联动——“为什么暂停要关掉线程，还要带一把 `continuationToken`？”
*跨越模块：`RuleAgentTaskStore` → `JdbcRuleAgentTaskStateRepository` → `HybridOnlineRuleAgentPipeline` → `RuleAgentTaskController`*

- **L1（原理核实）：当系统发现需要问学生“你是哪一年级”时，为什么要先彻底结束当前工作线程，等学生回完消息再重新开一个新的 `turnId` 和 `runId`？`POST /messages` 进来后，又是怎么防重放、防旧版本覆盖和防依据失效的？**
  - **考察意图**：无状态异步等待不占并发槽、`continuationToken` + `expectedVersion` + `waiting_expires_at` + 事务外 `revalidate` + `reRetrieved=true`。
  - **高分回答**：“必须结束当前执行线程！因为我们的并发信号量只有 8 个，学生思考或者离开去吃饭可能 4 分钟后才回消息，让虚拟线程傻挂在那里白白占着并发槽位和 110 秒死线会瞬间耗尽算力。所以我们通过事务 B 把任务推进 `WAITING_USER`，生成一把 `continuationToken`、写下 5 分钟 `waiting_expires_at` 期限，发布带有唯一一条 `Clarification` 的快照后，**线程直接退场归还所有信号量**。  
    等学生选完年级发 `POST /messages` 进来，要过五关：**第一**，查幂等表（防手抖连点）；**第二**，`prepareClarification` 核对 `Owner`、状态是 `WAITING_USER`、`snapshot_version == expectedVersion`、`continuationToken` 相等且没超 5 分钟 TTL；**第三**，`resolve()` 只收白名单允许值或少数毫无歧义的明确表述（模糊回答抛 `422 NEEDS_CONFIRMATION`，想换问题抛 `422 NEW_TASK_REQUIRED`）；**第四**，**在事务之外**调 `work.revalidate(previousResult)` 复核上次那几条冲突原文现在还有效（失效直接 `409 EXPIRED`）；**第五**，核对单任务总预算（最多 `3` 次 run、`12` 次模型、`2` 轮澄清），然后短事务 CAS 把 `WAITING_USER` 改回 `QUEUED`，分配**全新 `turnId` 和 `runId`**、**`snapshot_version + 1`**、清空旧 token，记 `TASK_CLARIFICATION_RESUMED`，派发新一轮带硬年级过滤的全新检索！”
  - **致命扣分点**：把澄清回复当成“在原线程唤醒阻塞”（比如用 `CompletableFuture.get()` 等用户输入——绝对是架构大忌！），或者漏掉 `work.revalidate` 在事务外执行。

- **L2（极端施压）：假设一个学生问完问题进到 `WAITING_USER`（第 1 轮澄清），他打开了两个浏览器标签页 A 和 B。先在 A 标签页点了“2023 级”提交；10 秒后不小心切到 B 标签页（页面还是老快照），又点了“2024 级”提交。如果服务端已经把 A 的新任务算完甚至又进入第 2 轮澄清或已经 `RESOLVED` 了，B 这次提交会被怎么处理？另外，如果学生一共触发了 3 次需要澄清，第 3 次会发生什么？**
  - **考察意图**：双标签页抢消费 `continuationToken + expectedVersion` 抛 `409`；第 3 次追问被预算墙强制截断为 `STOPPED / BUDGET_EXCEEDED`。
  - **高分回答**：“两个坑都能完美兜住！第一个场景：A 提交成功时，短事务 `submitClarification` 已经用 CAS 把 `continuation_token` 置为 `NULL`、`snapshot_version + 1` 并改成了新状态。B 标签页带的是旧的 `continuationToken` 和旧 `expectedVersion`（且它用的也是一个新的 `clientRequestId`），不管是 `prepareClarification` 阶段直接查发现状态/版本/token 全对不上，还是极端并发下撞进 `submitClarification` 导致 CAS 更新 0 行，最终都会坚定地抛出 **`Code.CONFLICT`（HTTP 409 `TASK_CONFLICT`）**！前端收到 409 提示‘任务版本已更新，请查询最新状态’。  
    第二个场景：总澄清预算上限 `maxClarificationTurns = 2`。假如第 1 轮问完年级、第 2 轮又问了课程类型（`claimed.clarificationCount() == 2`），第 3 次运行如果还能直接给出答案，允许 `RESOLVED`；但万一管线在第 3 轮还是没算明白、还想再发一次 `WAITING_USER` 追问，**`RuleAgentTaskStore.completeOutcome` 第 724 行会直接拦截它**：绝不让它发出一个根本没有续答额度的新 `WAITING_USER`，而是当场把它转成 **`TaskStatus.STOPPED` + `ReasonCode.BUDGET_EXCEEDED`**（‘已达到必要澄清次数上限’），体面收口！”
  - **致命扣分点**：不知道第 3 轮只允许收尾回答、禁止再发起第 3 次澄清追问（`clarificationCount >= 2` 转 `STOPPED / BUDGET_EXCEEDED`）。

- **L3（架构拷打）：如果未来业务需求变成“允许学生在同一场对话里连续追问 5 轮、支持用户中途在当前任务里直接修改上一个条件（比如点错年级重选）”，你现有的 `RuleAgentContract` 和状态机哪里会最先卡脖子？**
  - **考察意图**：看透 `DEFAULT_BUDGET` 硬编码（`maxTaskRuns=3`, `maxClarificationTurns=2`）、双端合同只允许 1 条当前澄清和单任务单焦点模型。
  - **高分回答**：“首先卡在**预算和前端双端校验上**：后端 `RuleAgentContract.DEFAULT_BUDGET` 限制了 `maxTaskRuns=3`、`maxClarificationTurns=2`，前端虽然没硬卡 taskRun 次数但硬校验了 `modelAttemptCount` 等单轮指标。其次卡在**数据模型定位上**：我们这个 `RuleAgentTaskStore` 的抽象是‘**单次权威查证工单**’（最多 4 个子问、每轮只能提 1 个澄清、不允许改问 `NEW_TASK_REQUIRED`），它故意不做无限多轮自由闲聊。如果真要支持‘连续 5 轮对话 + 随时改条件重算’，应该在它外层由 `ConversationStore`（`conversation/` 模块）管理长会话历史和用户已选条件标签页，每次用户修改条件或发起新追问时，由会话层组装成完整的最新条件快照，往底层派发一个全新的 `RuleAgentTask` 工单——保持底层合规查证状态机简单、可靠、可审计，把多轮对话态留在会话层！”
  - **致命扣分点**：想着直接把 `maxTaskRuns` 改成 100 然后往 `ResultEnvelope` 里硬塞多轮聊天记录（直接炸掉 `schemaVersion=3` 合同）。

---

### 剧本 5：单兵工程化、可观测性与百倍扩容演进路线
*跨越模块：`V26` → `HybridOnlineRuleAgentPipeline` (`TurnTelemetry`) → `docs/engineering-ledger/` → 全架构演进*

- **L1（原理核实）：如果线上某道学生题突然报错或者回答得特别慢，你在没有接 Prometheus 和 ELK 的情况下，怎么靠现有的持久化手段把这道题当年经历了什么（排队多久、各模型花了多少钱、排第几的条文分数多少）一五一十还原出来？**
  - **考察意图**：`V26` 两表串联（`rule_agent_task` + `task_audit_events`）、`trace_id / turn_id / run_id`、`queueWaitMs`、分段耗时、`top_k_candidates` 与 `turn_summary` 账本。
  - **高分回答**：“靠 `V26` 打通的数据库级结构化追踪！拿到前端响应头里的 `X-Trace-Id` 或者工单 `task_id`，直接按 `task_id, turn_id, seq` 查 `task_audit_events` 联合 `rule_agent_task` 就能看到完整时间线：从 `TASK_CREATED` 到 `TASK_CLAIMED` 里精确记着真实排队等待 `queueWaitMs`；在终态事件（比如 `TASK_COMPLETED` / `TASK_FAILED`）的 `detail_json` 里，有 `intercept_stage` 一眼看出死在哪个门控、有 `slot_analyze_ms / embedding_ms / vector_sql_ms / lexical_sql_ms / rrf_parent_ms / rerank_ms / llm_ms / verify_ms` 精确到子步骤的耗时，还有 `top_k_candidates` 列出前 8 条的余弦距离、词法分、RRF 分、重排分以及有没有被最终采用；同时 `token_usage_json` 的 `scope="turn_summary"` 里明明白白拆出了 Embedding、Rerank、Chat 三模型各自实际生效的模型名（含降级切备选后的模型）和 `calls[]` 明细，以及不重复计费的 `grand_total_tokens`。”
  - **致命扣分点**：不知道 `detail_json` 严禁存条款正文（安全最小化边界），或者不知道 `queueWaitMs` 是用抢占前 `updated_at` 算的真值。

- **L2（极端施压）：你们怎么避免平时调优 RAG 参数（比如把 `0.45` 改成 `0.30`、或者加 `spanIds` 回填）变成“拍脑袋玄学调参”？假如今天你没法连公网大模型、也没法起真实 PG16 Docker，你凭什么敢证明你写的代码没把系统改崩？**
  - **考察意图**：考察对本项目“Engineering Ledger + Baseline-First + 诚实分级验证（`REAL_PG16` / `MOCK_OR_H2` / `DEFERRED_NO_LIVE_ENV`）”工程纪律的真实理解。
  - **高分回答**：“我们有一套硬规矩叫 **Baseline-First 工程账本（`docs/engineering-ledger/`）**：任何涉及检索、门控、状态机、Schema 的改动，必须先冻结老方案数据做同库对照消融，记下 ADR（目前已到 `ADR-016`）和三件套证据（`metrics.json / cases.json / report.md`）。就像从 `0.45` 调回 `0.30`，就是拿 15 题校准 + 10 题独立集冻结同一份重排数据复跑，白纸黑字看到 Q24 一条 `0.3234` 的重修流程条款被误杀才调的。  
    如果处于无公网模型、无真实 PG16 的离线环境，**第一原则是诚实标出边界**，把依赖真实模型和实库的项统一标注成 `DEFERRED_NO_LIVE_ENV` 或 `PENDING_ONLINE_EVAL`，绝不编造数字；**第二**，靠本地能跑的 H2 PostgreSQL 模式单测、Java/JS 双端契约测试、MockWebServer 回环 HTTP 合同测试（比如我们最近的 189 项定向回归）去证明状态机 CAS、死线中断、合同校验和核验器逻辑没退化——同时绝对不傻跑那 2,079 项带环境前置条件的全量测试去混水摸鱼。”
  - **致命扣分点**：吹牛说“全量 2000 多个测试跑通了”或者拿 H2 内存测试冒充真 PG16 向量性能验证。

- **L3（架构拷打）：最后一个大问题：现在这个架构围绕“单校、WSL2 单兵运维、单库 PG16”做了大量优雅的做减法。假如明天学校决定把它推广到全省 50 所高校（多租户隔离、切片暴涨 100 倍到 50 万条、高峰并发涨 100 倍），你打算怎么分阶段平滑拆分这套系统，又不会扔掉它最核心的“合规不变量”？**
  - **考察意图**：结合所有 ADR 的 Revisit Triggers，展现分阶段架构演进的大局观。
  - **高分回答**：“正是因为现在的接口边界和合同非常干净，其实扩起来不用推倒重来，我会分三个阶段渐进演化：  
    **阶段一（解耦存储与并发实例）**：先把 `rule_agent_task` 任务库和规则知识库物理拆库；知识库挂一主多从只读副本分担检索和 `OriginalReader` 校验（并给知识版本加 1～3 秒内存失效水印缓存消掉轮询读压力）；计算节点无状态水平扩成多实例，用外部队列（如 RabbitMQ）接管 `QUEUED` 派发，解决重派断电遗留与万级吞吐写放大，但**保留短事务 A/B + 事务 B 写回 CAS + `cancel_requested_at` 栅栏**。  
    **阶段二（多租户与检索引擎拆分）**：给 `knowledge_source / chunk / index_entry` 加上 `tenant_id`（学校 ID）作为强制前置分区键，按学校分区建独立部分 HNSW 索引（防跨校极稀疏过滤塌陷）；当切片过 10 万条且 `pg_trgm` P95 突破 80ms 时，把词法 BM25 切进独立 Elasticsearch 集群，甚至视情况将向量迁入专用向量库。  
    **阶段三（治理与审计体系升级）**：用独立 `governance` 审批工作台替掉 GitOps CLI 给 50 所学校教务处自己发通知；`task_audit_events` 按月分区归档并接入 Micrometer + Prometheus + OTel 实时大盘——**唯一死活不拆、一脉相承到底的**，就是 `RuleAgentContract`（按 `schemaVersion` 演化）、`0.75/0.30` 门控与跨校/跨年级硬隔离、以及不依赖 LLM 的 `DeterministicCitationVerifier + Fail-Safe` 底线。”
  - **致命扣分点**：脱离现有仓库强行背“K8s + 微服务全家桶”，或者破坏原有的短事务隔离和确定性核验边界。
