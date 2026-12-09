# 在线供应商调用统一额度与尾延迟可观测性实证

2026-12-03，Milestone 3（P1-A），Java 21、Spring Boot、H2 2.3（PostgreSQL 兼容模式）与专用一次性 PostgreSQL 16（`pgvector/pgvector:0.8.6-pg16-bookworm`）。在线混合管线会同时调用向量、重排、对话三个百炼 HTTP 客户端，旧装配的 `Options.allowance` 只约束 legacy 单工厂，hybrid 默认分支的三个客户端在 429 时仍可沿「重试 + 主备切换」放大外发。本包验证：应用级共享 `RuleAgentProviderCallBudget` 能否把放大压回固定额度，单调 `RuleAgentRunDeadline` 能否让超时/取消在预算点收口，以及外调期间是否始终不占 Hikari 连接。

**基线口径**：本文唯一 measured baseline 是同一 JVM、同一 `127.0.0.1` JDK `HttpServer`、同一 **12 个并发提交任务**下 `RuleAgentProviderCallBudget.unlimited()` vs `bounded(6)` 的消融。注意这 12 个是提交任务数，不是执行并发数；实际执行受 `BoundedVirtualTaskExecutor(4, 16)` 限制，即最多 **4 路并发执行 + 16 槽队列**。它不是真实 DashScope 公网基线，也不是多实例配额基线；其余慢下游、取消、H2 池压测与 PG16 回归均只声明候选观测，不冒充旧实现对照。

| 验证组件 | 实测观测结果 |
| --- | --- |
| 429 风暴消融（回环，measured baseline） | 12 个并发提交任务、`maxRetries=2`、重排备用模型开启、重排与对话均返回 429：`unlimited()` 为 `baseline_http_calls=72`、`baseline_degraded=12`；`bounded(6)` 为 `candidate_http_calls=6`（恰等于额度）、`candidate_rejected=16`、`candidate_budget_rejected_tasks=12`、`candidate_embedding_budget_degraded=8`，额度耗尽后零新增重试、零备用模型调用，12 个拒绝任务 `detail_json` 均含 `budget_rejected=true`、`call_budget` 与 `degradation_reason`。 |
| 嵌入额度降级契约（回环） | `bounded(0)` 嵌入额度：向量路返回 `vectorAvailable=false`、`vectorFallbackReason=CALL_BUDGET_EXHAUSTED`；即使词法 0 候选、重排被跳过，`detail_json` 仍落 `budget_rejected=true`、`timeout_rejected=false`、`degradation_reason=EMBEDDING_CALL_BUDGET_EXHAUSTED`、`intercept_stage=RETRIEVAL_FULLY_DEGRADED`，且实际 HTTP 请求=0、`budget.consumed=0`。 |
| 慢下游单调截止（回环） | `runBudget=300 ms`、服务端 sleep `1500 ms`：任务在预算点收敛为 `STOPPED`，`timeout_rejected=true`、`budget_rejected=false`、`degradation_reason=RUN_TIMEOUT`、issue 含 `BUDGET_EXCEEDED`，`chat` HTTP 请求=`1`、总请求=`1`、`budget.consumed=1`、`budget.rejected=0`，证明到期后没有再睡退避或重试烧额度。 |
| 在途取消（回环） | 对话 HTTP 被 gate 阻塞时下发 `Cancel`：`RUNNING` 期间按 trace 采样的 Hikari 活跃连接=`0`；在服务端仍未放行响应时，客户端必须先观测到任务收敛为 `STOPPED`（gate 仅在 `finally` 清理阶段释放，避免放行动作掩盖中断生效），`cancel_rejected=true`、issue 含 `CANCELLED`；随后以有界等待确认 `executor.activePermits()==0`，完成后 Hikari 活跃连接=`0`、`activeJobs=0`，审计含 `TASK_STOPPED`。 |
| H2 池竞争混合负载（H2 + 回环） | 16 个并发提交任务（8 正常 200、4 慢 900 ms、4 HTTP 429），Hikari `maximumPoolSize=4`、`BoundedVirtualTaskExecutor(4,16)`（最多 4 路并发执行 + 16 槽队列；16 为提交任务数而非执行并发数）、`runBudget=450 ms`：`throughput_tps=17.95`、`queue_wait_p50/p95=5/484 ms`、`exec_p50/p95/max=54/451/451 ms`、`budget_rejected_tasks=2`、`timeout_rejected_tasks=4`、`degraded_tasks=8`、`total_prompt/completion/total_tokens=960/240/1200`、`max_hikari_active_during_http=0`。 |
| 装配与环境解析（Mock 上下文） | hybrid 模式 + `call-allowance=6`：上下文只有 1 个 `RuleAgentProviderCallBudget`，`limit=6`，`HybridOnlineRuleAgentFactory.callBudget()` 与 Bean 同实例，无 legacy `Options`；环境变量回退 `6`、显式属性优先 `3`、负数抛 `IllegalArgumentException`。 |
| 离线门禁与核心回归（`MOCK_OR_H2` + 回环） | 定向 **9 类 140/140**（`RuleAgentProviderBudgetAndTailLatencyTest` 5、`PersistentStudentTaskConfigurationTest` 8、`RuleAgentRunDeadlineTest` 6、`RuleAgentTaskStoreTest` 26、`RuleAgentTaskReliabilityJdbcTest` 21、`HybridOnlineRuleAgentPipelineTest` 14、`RuleAgentOnlineFactoryTest` 46、`RuleAgentP0ReliabilityHttpTest` 1、`HybridRetrievalServiceTest` 13）；clean 后默认门禁 agent-runtime **42**（5 suites）+ knowledge **1,747**（226 suites）= **1,789**，0 失败/错误/跳过；核心回归 **348 项 / 21 条**通过（`scope: OFFLINE_OR_LOOPBACK_NOT_MODEL_QUALITY`）。 |
| PG16 `--preset core`（`REAL_PG16`） | **4/4 类 25/25**，`cleanupConfirmed=true`：`KnowledgeSchemaTest` 1/`17,707 ms`、`RetrievalSchemaTest` 1/`17,181 ms`、`RuleAgentTaskReliabilityTempDbTest` 19/`21,478 ms`、`RuleHybridRetrievalTempDbTest` 4/`18,449 ms`；`V1`–`V29` 全量迁移通过，`V30` 不存在，`schemaVersion=3` 不变。 |

## 改动清单（13 个生产文件 + 2 个测试文件）

生产文件：
`RuleAgentProviderCallBudget.java`（新增）、`DashScopeHttpTransport.java`、`RuleAgentRunDeadline.java`、`RuleChatClient.java`、`DashScopeHttpRuleChatClient.java`、`DashScopeHttpEmbeddingClient.java`、`DashScopeHttpRulePassageReranker.java`、`RuleRetrievalResult.java`、`PgHybridRuleRetriever.java`、`HybridOnlineRuleAgentPipeline.java`、`HybridOnlineRuleAgentFactory.java`、`RuleAgentTaskStore.java`、`RuleAgentOnlineHttpConfiguration.java`。

测试文件：
`RuleAgentProviderBudgetAndTailLatencyTest.java`（新增）、`PersistentStudentTaskConfigurationTest.java`。

## 加固的不变量

- **额度扣减与取消原子化**：`DashScopeHttpTransport` 把截止检查、`budget.acquire` 与请求构造放进 `RuleAgentRunDeadline.synchronizeAndLimit(...)`，与超时中断共用同一把锁；扣减后、`sendAsync` 前再次 `checkActive()`，被中断/已过期的任务在明确尚未外发时调用 `refundUnused()` 退还额度。因此取消或过期不会在 socket 派发前烧掉额度。
- **嵌入额度耗尽沿检索契约降级**：`PgHybridRuleRetriever` 在向量路捕获额度拒绝后，把 `vectorFallbackReason="CALL_BUDGET_EXHAUSTED"` 写入 `RuleRetrievalResult`，而不是抛穿管线；`HybridOnlineRuleAgentPipeline` 即使在词法检索返回 0 候选、重排被跳过时，仍据此置 `budget_rejected=true` 且 `degradation_reason=EMBEDDING_CALL_BUDGET_EXHAUSTED`（`embeddingBudgetExhaustionDegradesThroughPgRetrieverContractAndPersistsTypedAuditDetail`）。
- **超时与额度拒绝分离**：`RuleAgentTaskStore.completeWithFailure` 用 `context.stopReason()==RUN_TIMEOUT` 把 `RUN_TIMEOUT` 记为 `timeout_rejected=true`、`budget_rejected=false`；当取消赢得事务 B 时，保留管线已有的 `stage_durations_ms`、`call_budget`、`budget_rejected`、`timeout_rejected`、`degradation_reason`。
- **完整耗时归因**：`DashScopeHttpRuleChatClient` 以 `totalStartedNs` 覆盖前序尝试与退避，测量完整重试+退避的对话耗时；`HybridOnlineRuleAgentPipeline` 在检索被中断时仍先记录已发生的 retrieval elapsed。
- **取消证据先于放行**：在途取消用例只在 `finally` 释放服务端 gate，先断言 `STOPPED`，再以有界等待确认 `executor.activePermits()==0`。

## 可观测性口径（Codex P2 #6 修正）

- `max_hikari_active_during_http` **不是**对响应体读取全过程做异步 OS/内核级持续 profiling。它的真实口径是：仅对通过校验的 `X-Trace-Id` 采样，采样点固定为 **HTTP 处理器入口** 与 **写出 HTTP 响应之前** 两处边界；两处都观测到该任务自身 Hikari 活跃连接为 `0`。该字段只是边界快照最大值。
- `queue_wait_ms`、`claim_ms`、`exec_ms` 三个 V26 计时字段在压测中一律用 `hasNonNull(...)` 严格断言键与值存在，**禁止缺键时用 `asLong()` 静默归零**；任一缺失即测试失败。
- 429 风暴中出现的是 **12 个并发提交任务**，执行侧由 `BoundedVirtualTaskExecutor(4, 16)` 限制为 **最多 4 路并发执行 + 16 槽队列**；本文与 `metrics.json` / `cases.json` 均不把它称为「12 路执行并发」。

## 净收益与代价

- **净收益**：在唯一 measured baseline 中，12 个并发提交任务的 429 风暴外发从 `72` 次压到 `6` 次（恰等于额度），`budget_rejected_tasks=12` 且耗尽后零重试、零备用模型；16 任务混合池压测的 `exec_p95=exec_max=451 ms` 紧贴 `450 ms` 预算，说明慢下游在预算点收口而不是等满 `900 ms`；两处边界采样的 `max_hikari_active_during_http=0` 证明外调任务在入口与写响应前都不占连接。
- **代价**：每次外发多一次 CAS 与一次 `System.nanoTime()` 读取，均为纳秒级；`queue_wait_p95=484 ms` 表明在 4 路执行并发 + 4 连接池下排队长尾仍然存在，额度与截止只负责「不超过预算、不放大外发」，不承诺降低排队本身。
- **可回退性**：默认 `unlimited()` 或删除 `zhku.rule-agent.online.call-allowance` / `ZHKU_RULE_AGENT_CALL_ALLOWANCE` 即可恢复旧行为；`detail_json` 新增键是向后兼容的追加字段。

## 未验证边界（诚实声明）

- **本地回环 `HttpServer` vs 真实 DashScope WAN**：所有 429、慢响应、取消与池压测都只访问 `127.0.0.1` 的 JDK `HttpServer`，验证的是额度、单调截止与取消语义，不是公网 RTT、TLS 握手、DNS、供应商限流策略或真实模型质量。真实在线项统一标 **`PENDING_ONLINE_EVAL`**，不得据此推断线上 Token、P95/P99 或问答准确率。
- **H2 Hikari 压测 vs PG16 `--preset core` 范围**：16 任务池竞争跑在 H2 2.3 PostgreSQL 兼容模式 + 回环，不是 PG16 连接池；PG16 `--preset core` 只证明 `V1`–`V29` 迁移、Schema 与既有任务可靠性/混合检索仍通过，**没有在 PG16 上重跑 P1-A 回环压测**，也没有真实模型调用。两者不能互相替代。
- **Hikari 采样不是持续 profiling**：如前文所述，活跃连接数只在处理器入口与写响应前两个边界采样，不能据此声称覆盖响应体读取全程的内核态连接占用；此外被 450 ms deadline 提前截断的慢请求，其服务端处理器可能在客户端终态之后才结束休眠，因此响应前采样仅覆盖在客户端等待期间完成的请求；若嵌入重试最终耗尽额度抛出异常，`stage_durations_ms.embedding` 记为 `0`（完整耗时仍计入总 `retrieval_ms` 与 `exec_ms`）。
- **跨进程孤儿任务的 `queue_wait_ms` 边界**：`queue_wait_ms` 由进程内 `Ticket.enqueuedNanos` 到 `claimForExecution` 起点计算。ADR-018 的孤儿补捞由另一宿主重新 `prepareClaimedTicket` 时会生成新的进程内入队时间，**原进程崩溃到被重新领取的墙钟时间不会计入** `queue_wait_ms`；因此该字段只代表「本次进程内派发排队」，不是跨进程端到端等待，不能用它评估多实例故障恢复的排队成本。
- **并发与规模边界**：压测规模为 12–16 个提交任务、4 路执行并发、Hikari 池 4；更高并发、长稳压测、真实多实例 active-active 与按租户配额未覆盖。
- **截止/取消实现边界**：慢下游与取消通过回环 `sleep` 与 gate 模拟，不是对操作系统进程执行 `SIGKILL`；`RuleAgentRunDeadline` 的单轮预算语义已在 ADR-014 定义，本包只验证它与共享额度的组合顺序。
- 未做长时间混沌压测，未在远端 GitHub Actions Runner 复跑，未调用公网大模型 API。

## 复现

```bash
# 1. 定向离线/回环 9 类套件（实测 140/140）
mvn -B -pl knowledge -am -Dsurefire.failIfNoSpecifiedTests=false \
  -Dtest=RuleAgentProviderBudgetAndTailLatencyTest,PersistentStudentTaskConfigurationTest,RuleAgentRunDeadlineTest,RuleAgentTaskStoreTest,RuleAgentTaskReliabilityJdbcTest,HybridOnlineRuleAgentPipelineTest,RuleAgentOnlineFactoryTest,RuleAgentP0ReliabilityHttpTest,HybridRetrievalServiceTest test

# 2. 默认离线门禁与核心回归（clean 后实测 42 + 1,747 = 1,789）
mvn -B -pl knowledge,agent-runtime -am clean test
PYTHONDONTWRITEBYTECODE=1 python3 knowledge/scripts/verify_offline_gate.py \
  --agent-runtime-reports agent-runtime/target/surefire-reports \
  --knowledge-reports knowledge/target/surefire-reports \
  --min-agent-runtime 42 --min-knowledge 1747 --summary target/offline-gate-summary.json
PYTHONDONTWRITEBYTECODE=1 python3 knowledge/scripts/verify_core_regression.py \
  --reports knowledge/target/surefire-reports --summary target/core-regression-summary.json

# 3. 真实 PG16 一次性临时库（V1–V29，实测 4/4 类 25/25）
PYTHONDONTWRITEBYTECODE=1 python3 knowledge/scripts/run_tempdb_suite.py \
  --preset core --summary target/tempdb-adr021-core-summary.json
```

本包不含任何密钥、口令或隐私数据；回环测试使用合成 key 常量，PG16 使用一次性临时库并确认清理。
