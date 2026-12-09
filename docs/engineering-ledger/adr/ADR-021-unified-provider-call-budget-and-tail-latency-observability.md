# ADR-021 在线供应商调用统一额度与尾延迟可观测性

## 1. Context & Constraints

- **业务目标**：补齐 P1-A。在线混合管线会同时调用向量、重排与对话三个百炼 HTTP 客户端，每个客户端各自持有 `maxRetries`，重排还会在主模型失败后切换备用模型。旧装配的 `RuleAgentOnlineHttpConfiguration.Options.allowance` 只属于 legacy 单工厂，无法约束 hybrid 分支的三个客户端；一次 429 风暴会沿「向量重试 + 重排主备切换 + 对话重试」被反复放大。本 ADR 在不改变 `RuleAgentContract` 公共契约、`schemaVersion=3` 与任务状态机语义的前提下，把「谁可以外发、还能外发多少次、超时后还能不能继续重试」收敛为应用级共享额度与共享单调截止点，并把拒绝原因写入既有 `V26` 审计明细。
- **问题证据**：同一回环 `HttpServer`、同一客户端配置下的实测消融（`RuleAgentProviderBudgetAndTailLatencyTest`，**12 个并发提交任务**、`maxRetries=2`、重排备用模型开启、服务端对重排与对话均返回 429）：`unlimited()` 基线 `baseline_http_calls=72`、`baseline_degraded=12`；仅把共享额度收紧为 `bounded(6)` 后 `candidate_http_calls=6`（恰好等于额度）、`candidate_rejected=16`、`candidate_budget_rejected_tasks=12`、`candidate_embedding_budget_degraded=8`，额度耗尽后零新增重试、零备用模型调用，且 `detail_json` 中 `budget_rejected=true`、`degradation_reason` 均存在。这 12 个是提交任务数，不是执行并发数：执行侧由 `BoundedVirtualTaskExecutor(4, 16)` 限制为最多 **4 路并发执行 + 16 槽队列**。这不是理论放大，而是同 harness 可重复观测的请求风暴。
- **硬约束**：
  - **H2 2.3 + PG16 双栈同源**：默认离线门禁（ADR-017）必须在 H2 PostgreSQL 兼容模式与 Mock/回环下运行，方案不能依赖 PG 专用语法或外部服务；
  - **单节点部署**：当前没有跨进程/跨机配额协调需求，不引入 Redis、ZooKeeper 或额外的配额微服务；
  - **短事务与不持连接**：外部 HTTP 必须在数据库事务之外执行，外调期间不得持有 Hikari 连接或行锁；额度与截止检查不能反过来把连接池拖入长事务；
  - **不新增 Schema**：只复用既有 `task_audit_events.detail_json`（`V24` 建表）与 `V26` 已追加的轮次/运行列，不新增 `V30`，不修改 `V1`–`V29`，`schemaVersion=3` 保持；
  - **截止语义不可被重试重置**：同一次执行的所有重试、退避与备用模型切换必须共享同一个单调时钟截止点，不能每跳重新获得完整预算；
  - **离线门禁零公网**：默认测试只允许 `127.0.0.1` 回环 `HttpServer`，不得读取真实 `DASHSCOPE_API_KEY`，真实供应商网络质量标 `PENDING_ONLINE_EVAL`。

## 2. Options Considered

| 候选方案 | 请求放大拦截能力 | 资源、延迟与兼容影响 | 运维复杂度与可逆性 |
| --- | --- | --- | --- |
| **方案 A（选型）**：应用级共享 `RuleAgentProviderCallBudget`（CAS 原子扣减）+ 单调 `RuleAgentRunDeadline`「先检查后扣减」+ 复用 `V26` `detail_json`，零 `V30` DDL | 三个客户端共用同一额度对象；`acquire()` 使用 `AtomicInteger.compareAndSet`，额度耗尽即抛 `ExhaustedException`，`acquire` 与截止检查在 `synchronizeAndLimit` 内严格先于 `sendAsync`，未外发时可 `refundUnused()`。回环消融把 12 个并发提交任务的 429 风暴从 `72` 次外发压到 `6` 次（恰等于 `allowance`），`budget_rejected_tasks=12`，耗尽后零重试、零备用模型 | 每次外发多一次 CAS 与一次 `System.nanoTime()` 读取，均为纳秒级；额度 Bean 由 Spring 单例注入，三个客户端与工厂共用；H2/PG16 均无新 SQL | 低：一个纯 Java 额度类 + 一个共享传输边界；可用 `unlimited()` 或环境变量缺省一键回退；无迁移、无外部依赖 |
| **方案 B（弃选）**：沿用 legacy `RuleAgentOnlineHttpConfiguration.Options.allowance`，每个在线工厂各自持有额度 | 只能约束单个 legacy 工厂；hybrid 分支的三个客户端根本不经过 `Options`，重试与备用模型可继续放大。若为每个客户端各建一个 `Options`，额度会被乘以客户端数量，风暴依旧 | 零新增类；但 hybrid/legacy 两套装配口径分裂，回归测试无法覆盖默认分支 | 低实现、高隐性风险；额度语义随装配路径漂移，无法作为统一不变量 |
| **方案 C（弃选）**：三个客户端各自维护独立计数器（embedding / rerank / chat 各一份） | 单客户端内部可封顶，但一次任务的最坏外发是三者之和再乘重试与主备切换；共享的 `maxRequestKeys` 语义被拆散，无法回答「本次任务总共还能调用几次」 | 每个客户端多一份状态，装配期需分别配置；审计只能看到三份互不相关的快照 | 中：三处状态、三套测试、三套环境变量；扩容或替换客户端时容易漏配 |
| **方案 D（弃选）**：Redis / 数据库持久化分布式配额（计数行或令牌桶） | 可支持多实例全局配额，但当前单节点部署没有跨进程协调需求；引入后还要处理网络分区、租约与计数漂移 | 每次外发多一次网络往返或数据库写，直接抬高 P95 尾延迟；H2 门禁还需模拟 Redis | 高：新增中间件、连接管理、故障降级与运维告警；可逆性差 |
| **方案 E（弃选）**：新增 `V30` 专用预算/尾延迟列或独立观测宽表 | 观测字段更「显式」，但不改变任何拦截能力；仍需应用层额度与截止逻辑 | 新增迁移、索引与写入路径，放大 schema 演进成本；`schemaVersion=3` 契约需要同步评审 | 高：迁移不可轻易回退，且与「只复用既有审计明细」的约束冲突 |

## 3. Decision

采用 **方案 A**，把共享额度、单调截止与既有审计明细组合为一条统一外发边界。

### 3.1 改动清单（13 个生产文件 + 2 个测试文件）

- **生产文件（13）**：
  1. [`RuleAgentProviderCallBudget.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentProviderCallBudget.java)（新增）
  2. [`DashScopeHttpTransport.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/DashScopeHttpTransport.java)
  3. [`RuleAgentRunDeadline.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentRunDeadline.java)
  4. [`RuleChatClient.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleChatClient.java)
  5. [`DashScopeHttpRuleChatClient.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/DashScopeHttpRuleChatClient.java)
  6. [`DashScopeHttpEmbeddingClient.java`](../../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/DashScopeHttpEmbeddingClient.java)
  7. [`DashScopeHttpRulePassageReranker.java`](../../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/DashScopeHttpRulePassageReranker.java)
  8. [`RuleRetrievalResult.java`](../../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/RuleRetrievalResult.java)
  9. [`PgHybridRuleRetriever.java`](../../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/PgHybridRuleRetriever.java)
  10. [`HybridOnlineRuleAgentPipeline.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridOnlineRuleAgentPipeline.java)
  11. [`HybridOnlineRuleAgentFactory.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridOnlineRuleAgentFactory.java)
  12. [`RuleAgentTaskStore.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentTaskStore.java)
  13. [`RuleAgentOnlineHttpConfiguration.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/web/RuleAgentOnlineHttpConfiguration.java)
- **测试文件（2）**：
  1. [`RuleAgentProviderBudgetAndTailLatencyTest.java`](../../../knowledge/src/test/java/com/zhku/knowledge/ruleagent/RuleAgentProviderBudgetAndTailLatencyTest.java)（新增）
  2. [`PersistentStudentTaskConfigurationTest.java`](../../../knowledge/src/test/java/com/zhku/knowledge/controlled/PersistentStudentTaskConfigurationTest.java)

### 3.2 统一额度对象与传输边界

1. **统一额度对象**：`RuleAgentProviderCallBudget` 提供 `unlimited()`、`bounded(int allowance)`、`fromEnvironment(Environment env)`、`acquire(String operation)`、`refundUnused()`、`snapshot()`、`toAuditMap()` 与 `ExhaustedException`。`fromEnvironment` 先读 `zhku.rule-agent.online.call-allowance`，再回退 `ZHKU_RULE_AGENT_CALL_ALLOWANCE`；缺省保持 `unlimited()` 以兼容既有部署。`acquire` 在 `remaining > 0` 时用 CAS 扣减，失败后重读，耗尽则抛 `ExhaustedException`，绝不在额度为零后继续外发。
2. **单一传输边界**：`DashScopeHttpTransport.send(...)` 统一定义外发顺序，三个客户端不得绕过：
   - **原子检查与扣减**：`RuleAgentRunDeadline.synchronizeAndLimit(readTimeout, timeout -> {...})` 在截止/超时线程共用的锁内依次执行「构造请求 → `checkActive()` → `budget.acquire(operation)`」，避免超时线程在检查通过后、扣减额度前抢占；
   - **未外发即退还**：扣减后、`sendAsync(...)` 之前再次 `checkActive()`；若此时已取消/过期，说明明确尚未外发，调用 `budget.refundUnused()` 退还额度，保证中断/过期任务不会在 socket 派发前烧掉 allowance；
   - **严格先扣后发**：`sendAsync(...)` 只在额度获取成功后调用，保证「额度耗尽 = 零新增请求」；
   - **完整响应限时**：`RuleAgentRunDeadline.limit(readTimeout)` 把本次等待压缩到剩余单调预算，并用原始 HTTP future `exchange.get(...)` 等完整响应体，避免派生 future 取消后真实交换仍在后台运行；
   - **返回前再检查**：响应到达后再次 `checkActive()`，迟到响应不得进入成功分支；
   - **超时/中断收口**：`TimeoutException` 转换为 `HttpTimeoutException` 并 `exchange.cancel(true)`；`InterruptedException`/`CancellationException` 取消交换后原样上抛；
   - **退避同样受限**：`backoff(Duration)` 先 `RuleAgentRunDeadline.limit(delay)` 再 `checkActive()`，预算到期后不再睡满退避。

### 3.3 三个客户端共用同一额度

- `DashScopeHttpEmbeddingClient` 以 `"embedding"` 为 operation，`ExhaustedException` 映射为 `RetrieverUnavailableException("CALL_BUDGET_EXHAUSTED:...")`；
- `DashScopeHttpRulePassageReranker` 以 `"rerank:" + targetModel` 为 operation；`shouldFailoverToSecondary` 对 `CALL_BUDGET_EXHAUSTED` 直接返回 `false`，避免主模型耗尽后再让备用模型重复撞额度；
- `DashScopeHttpRuleChatClient` 以 `"chat:" + config.model()` 为 operation，`ExhaustedException` 映射为 `RuleChatClient.ErrorKind.BUDGET_EXHAUSTED`；`RuleChatClient` 的错误枚举因此新增 `BUDGET_EXHAUSTED`。该客户端用 `totalStartedNs` 覆盖前序尝试与退避，测量的是完整重试+退避的对话耗时，而不是最后一次尝试的局部耗时。

### 3.4 检索降级契约（嵌入额度耗尽不穿透）

- `PgHybridRuleRetriever` 在向量路捕获额度拒绝时，不把异常抛穿管线，而是返回 `vectorAvailable=false` 且 `vectorFallbackReason="CALL_BUDGET_EXHAUSTED"` 的 `RuleRetrievalResult`（`RuleRetrievalResult` 因此新增 `vectorFallbackReason` 字段并保留旧构造器兼容）。
- `HybridOnlineRuleAgentPipeline` 读取该字段：即使词法检索返回 0 候选、重排因空候选被跳过，仍据此置 `budget_rejected=true` 与 `degradation_reason=EMBEDDING_CALL_BUDGET_EXHAUSTED`，并把 `vectorFallbackReason` 写入 `retrieval_availability`。用例 `embeddingBudgetExhaustionDegradesThroughPgRetrieverContractAndPersistsTypedAuditDetail` 覆盖该路径。
- 管线在检索调用抛出中断/异常时，仍先以本地单调时钟记录已发生的 retrieval elapsed，再向上抛出；对话调用失败或取消时同样补齐 `llm_ms`，避免终态审计丢失已经发生的耗时。

### 3.5 装配只创建一个额度 Bean

- `RuleAgentOnlineHttpConfiguration.Hybrid` 在 `@ConditionalOnMissingBean(RuleAgentProviderCallBudget.class)` 下创建应用级额度，并同时注入 `DashScopeHttpEmbeddingClient`、`DashScopeHttpRulePassageReranker`、`DashScopeHttpRuleChatClient` 与 `HybridOnlineRuleAgentFactory`。
- 工厂把同一额度传入 `HybridOnlineRuleAgentPipeline`，legacy 分支的 `Options` 保持原样，不被误当成 hybrid 的额度来源。

### 3.6 锁 / 截止 / 额度顺序（不可交换）

1. 事务 A `claimForExecution` 短事务提交并释放连接与行锁（`QUEUED -> RUNNING`）；
2. 无事务执行层进入 `RuleAgentRunDeadline` 作用域，`checkActive()` 判断轮次是否仍有效；
3. 在 `synchronizeAndLimit` 锁内 `budget.acquire(operation)` CAS 扣减共享额度（与截止检查原子化）；
4. `sendAsync` + 完整响应体限时；若扣减后、`sendAsync` 前已取消，则 `refundUnused()` 后退还；
5. 响应后 `checkActive()`，再解析业务 JSON；
6. 需要重试/换模时，`backoff` 仍受同一截止点约束，且重排额度耗尽不再切换备用模型；
7. 全部结束后才进入事务 B 写回状态与审计。

该顺序保证「HTTP 外调期间不持数据库连接/锁」与「过期/取消轮次不烧额度」同时成立；测试在 `maximumPoolSize=4` 的 Hikari 池上以 16 个并发提交任务（执行侧最多 4 路并发 + 16 槽队列）混合负载测得 `max_hikari_active_during_http=0`。

### 3.7 可观测口径与 Codex P2 修正

- `RuleAgentTaskStore` 的 `ClaimTiming.writeTo(...)` 写入 `queue_wait_ms`、`claim_ms`、`exec_ms`；事务 B 写回时以 `putIfAbsent` 兜底补齐 `timeout_rejected`、`cancel_rejected`、`budget_rejected`、`degradation_reason`，避免混合管线已写字段被覆盖。
- `completeWithFailure` 依据 `context.stopReason()==RUN_TIMEOUT` 把 `RUN_TIMEOUT` 记为 `timeout_rejected=true`、`budget_rejected=false`，与供应商额度耗尽（共用 `BUDGET_EXCEEDED` 结果码）严格区分；当取消赢得事务 B 时，先 `putAll(existingAuditDetail)` 保留管线已有的 `stage_durations_ms`、`call_budget`、`budget_rejected`、`timeout_rejected`、`degradation_reason`，再补写终态字段。
- `HybridOnlineRuleAgentPipeline.finalizeAuditDetail(...)` 写入 `slot_analyze_ms`、`llm_ms`、`verify_ms`、`stage_durations_ms`（含 `slot_analyze` / `retrieval` / `embedding` / `vector_sql` / `lexical_sql` / `rrf_parent` / `rerank` / `llm` / `verify`）、`call_budget`（`bounded/limit/consumed/remaining/rejected`）、`budget_rejected`、`timeout_rejected` 与 `degradation_reason`。
- **Hikari 采样口径（P2 #6）**：`max_hikari_active_during_http` 不是对响应体读取全过程做异步 OS/内核级持续 profiling；它只对通过校验的 `X-Trace-Id`，在 **HTTP 处理器入口** 与 **写出 HTTP 响应之前** 两个边界点采样，两处均观测到该任务自身活跃连接为 `0`，取的是边界快照最大值。
- **V26 计时字段（P2 #6）**：`queue_wait_ms`、`claim_ms`、`exec_ms` 一律用 `hasNonNull(...)` 严格断言键与值存在，禁止缺键时用 `asLong()` 静默归零。
- **并发口径（P2 #7）**：429 风暴是 **12 个并发提交任务**，执行侧由 `BoundedVirtualTaskExecutor(4, 16)` 限制为 **最多 4 路并发执行 + 16 槽队列**；任何材料都不把它称为「12 路执行并发」。

### 3.8 零 `V30` DDL 与 `schemaVersion=3` 保持

所有新观测字段写入既有 `task_audit_events.detail_json`（`V24` 的 `TEXT` 列），不新增表、不新增列，`V1`–`V29` 完全不动；`RuleAgentRunDeadline` 仍使用 `System.nanoTime()` 单调时钟，`RuleAgentContract` 的 `schemaVersion=3` 与公共记录类型不变。

### 3.9 验证落点

- [`RuleAgentProviderBudgetAndTailLatencyTest.java`](../../../knowledge/src/test/java/com/zhku/knowledge/ruleagent/RuleAgentProviderBudgetAndTailLatencyTest.java)（5 个用例）：
  - `baselineUnlimitedVsBoundedCallAllowanceStopsHttp429RetryAndFailoverStorm`（第 146 行）；
  - `embeddingBudgetExhaustionDegradesThroughPgRetrieverContractAndPersistsTypedAuditDetail`（第 230 行）；
  - `slowDownstreamRespectsMonotonicDeadlineWithoutPostExpiryBudgetBurn`（第 289 行）；
  - `midFlightCancelUnderSlowDownstreamInterruptsHttpAndReleasesPool`（第 340 行，先断言 `STOPPED` 再在 `finally` 释放服务端 latch，并以有界等待确认 `executor.activePermits()==0`）；
  - `hikariPoolContentionMixedWorkloadReportsThroughputP95AndZeroDbConnectionsInHttp`（第 395 行）。
- [`PersistentStudentTaskConfigurationTest.java`](../../../knowledge/src/test/java/com/zhku/knowledge/controlled/PersistentStudentTaskConfigurationTest.java)：`hybridModeWiresSingleSharedBoundedCallBudgetIntoFactory`（第 119 行）验证三个客户端与工厂共用同一个额度 Bean；`callAllowanceEnvironmentParsingHonorsEnvVarAndRejectsNegative`（第 135 行）验证显式属性优先、环境变量回退与负数拒绝。

## 4. Rejected Rationale

- **否决方案 B（legacy `Options.allowance` 单工厂额度）**：它绑定 legacy 装配路径，默认 hybrid 分支的三个客户端根本拿不到这把额度；即使给每个客户端各建一个 `Options`，额度也会被复制成三份，429 风暴仍可按客户端数量放大。统一额度必须位于客户端之上的应用级单例，而不是某个工厂的构造参数。
- **否决方案 C（三客户端各自计数）**：拆开后无法回答「一次任务总共还能调用几次」，重排主备切换与对话重试各自封顶但总和仍可放大；审计也只能看到三份互不相关的快照，排障时需要人工相加，违反可观测性的一致性。
- **否决方案 D（Redis / DB 分布式配额）**：当前是单节点部署，跨进程配额不是实际需求；每次外发多一次网络或数据库写会直接抬高尾延迟，且引入分区、租约与计数漂移等新失败模式。等出现多实例/多租户硬需求时再按第 5 节重新评估。
- **否决方案 E（新增 `V30` 专用列或宽表）**：新增迁移只改变字段可见性，不改变拦截能力，却要承担 schema 演进、索引与回滚成本，并与「复用既有 `detail_json`、保持 `schemaVersion=3`」的约束冲突。既有 `detail_json` 已能承载结构化快照，无需为此扩表。
- **不把回环压测冒充真实 WAN 指标**：所有 429/慢响应/取消场景都跑在 `127.0.0.1` 的 JDK `HttpServer` 上，验证的是额度、截止与取消语义，不是公网 RTT、TLS 握手或供应商限流策略；因此在线模型质量与真实网络尾延迟统一标 `PENDING_ONLINE_EVAL`。
- **不把边界采样冒充持续 profiling**：Hikari 活跃连接只在处理器入口与写响应前两处按 trace 采样，不能据此声称覆盖响应体读取全过程的 OS/内核态连接占用。

## 5. Revisit Trigger

- 当部署形态变为多实例 active-active，或需要按租户/用户拆分配额时，单 JVM 的 `AtomicInteger` 不再覆盖全局并发，应重新评估 Redis/数据库分布式配额或按实例预分配额度。
- 当单节点需要更细的公平性（例如同一租户的重试风暴挤占其他租户）时，评估分层令牌桶、按主体配额或请求合并；判据应是实测的 `candidate_rejected` 分布与 `queue_wait_p95_ms`，而非预设 QPS。
- 当真实 DashScope WAN 的 P95/P99 尾延迟显著高于回环观测，或供应商限流策略变化导致 `RERANK_CALL_BUDGET_EXHAUSTED` 长期偏高时，重新评估默认 `call-allowance`、重试次数与主备切换策略。
- 当需要跨进程/跨主机统计「原始入队到最终领取」的完整排队时间时，应把 `queue_wait_ms` 的起点从进程内 `Ticket.enqueuedNanos` 改为数据库持久化的入队时间戳，并单独评估该 Schema 变更。
- 若未来需要持续、全生命周期的连接占用画像，应引入独立的内核/连接池探针，而不是把当前两处边界采样扩展解释为持续 profiling。
- 若未来 H2 退出默认门禁，且新的配额实现能提供可量化收益，可重新评估更重的分布式方案；必须以同 harness 消融数据为前提。

## 6. Evidence Links

- [实证报告](../evidence/provider-call-budget-and-tail-latency/report.md) · [指标 JSON](../evidence/provider-call-budget-and-tail-latency/metrics.json) · [用例对照](../evidence/provider-call-budget-and-tail-latency/cases.json)
- 一键复现（不涉及任何密钥；全部 HTTP 压测只访问 `127.0.0.1` 回环，PG16 使用一次性临时库，避开共享演示库）：

```bash
# 1. 定向离线/回环 9 类套件（实测 140/140）
mvn -B -pl knowledge -am -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=RuleAgentProviderBudgetAndTailLatencyTest,PersistentStudentTaskConfigurationTest,RuleAgentRunDeadlineTest,RuleAgentTaskStoreTest,RuleAgentTaskReliabilityJdbcTest,HybridOnlineRuleAgentPipelineTest,RuleAgentOnlineFactoryTest,RuleAgentP0ReliabilityHttpTest,HybridRetrievalServiceTest test

# 2. ADR-017 默认离线门禁与核心回归（clean 后实测 42 + 1,747 = 1,789）
mvn -B -pl knowledge,agent-runtime -am clean test
PYTHONDONTWRITEBYTECODE=1 python3 knowledge/scripts/verify_offline_gate.py \
  --agent-runtime-reports agent-runtime/target/surefire-reports \
  --knowledge-reports knowledge/target/surefire-reports \
  --min-agent-runtime 42 --min-knowledge 1747 --summary target/offline-gate-summary.json
PYTHONDONTWRITEBYTECODE=1 python3 knowledge/scripts/verify_core_regression.py \
  --reports knowledge/target/surefire-reports --summary target/core-regression-summary.json

# 3. 真实 PG16 一次性临时库（V1–V29 迁移 + Schema/可靠性/混合检索，实测 4/4 类 25/25）
PYTHONDONTWRITEBYTECODE=1 python3 knowledge/scripts/run_tempdb_suite.py \
  --preset core --summary target/tempdb-adr021-core-summary.json
```

本 ADR 不新增迁移：`V30` 不存在，`V1`–`V29` 与 `schemaVersion=3` 均保持。回退应用层时可用 `RuleAgentProviderCallBudget.unlimited()` 或删除/留空 `zhku.rule-agent.online.call-allowance` 与 `ZHKU_RULE_AGENT_CALL_ALLOWANCE` 恢复旧行为；既有 `detail_json` 中多出的键对旧读取方是向后兼容的追加字段。
