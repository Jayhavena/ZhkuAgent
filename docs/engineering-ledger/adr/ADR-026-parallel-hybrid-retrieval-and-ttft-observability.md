# ADR-026 混合与补查检索并发化及生产 TTFT 可观测性

## 1. Context & Constraints

- **业务目标**：缩短双路混合检索（Dense + Lexical）与跨章补充检索（`SubquestionRetrievalPlanner` 多子问）的端到端尾延迟，并在主链非流式与本地 SSE 传输两条生产路径真实捕获并落库首响应延迟（TTFT / 首事件耗时）。
- **问题证据**：
  1. 改造前 `PgHybridRuleRetriever` 串行执行向量检索（Profile 校验 + 外调 Embedding + HNSW SQL）与词法 SQL；`HybridOnlineRuleAgentPipeline` 串行循环执行多子问补充检索。
  2. Java 21 虚拟线程不自动继承普通 `ThreadLocal`，若直接并发派发会丢失 `RuleAgentRunDeadline`、`SUB_DEADLINE_NANOS`、`RuleAgentProviderCallBudget` 补充作用域、`RuleAgentTraceContext` 与 SLF4J `MDC`；且原 `SupplementaryScope` 的非原子计数存在并发超发风险。
  3. 此前数据库缺乏 `task_audit_events.ttft_ms` 与 SSE 传输审计表，无法按 `trace_id` 审计生产 TTFT 及答案前终止场景。
- **硬约束**：
  - 不引入 Redis/Caffeine/MQ 等外部缓存与异步引擎，保持每分支独立只读 JDBC 短事务与外调 HTTP 零持锁隔离；
  - RRF `k=60`、`SET LOCAL hnsw.iterative_scan = relaxed_order`、父条款最大子片去重、`RuleAgentContract` `schemaVersion=3` 及 `ADR-021`/`ADR-022`/`ADR-023` 不变量零破坏；
  - 只追加 `V31`（兼容 PostgreSQL 16 与 H2 PostgreSQL 模式），不改写 `V1`–`V30`。

## 2. Options Considered

| 候选方案 | 效果与能力 | 资源、延迟与契约影响 | 运维复杂度与可逆性 |
| --- | --- | --- | --- |
| **方案 A（弃选）**：继续串行检索与串行补查，仅从应用文本日志解析 TTFT 估算 | 零线程上下文风险，但 Dense+Lexical 与多子问永远无法重叠等待外调 HTTP 与 SQL；文本日志按 `trace_id` 结构化查询脆弱 | 无法降低高并发下混合/跨章尾延迟；无持久化审计表与 CHECK 约束 | 低改动但未满足延迟与 TTFT 审计目标 |
| **方案 B（弃选）**：直接提交标准 `CompletableFuture.supplyAsync` + `InheritableThreadLocal`，并共享同一 JDBC `Connection` 或忽略子问失败停止边界 | 开发量小，但跨线程共享 PG `Connection` 违反线程安全；`InheritableThreadLocal` 对池化线程不安全；忽略首错即停会让后续子问改变澄清/证据结论 | 存在连接状态竞争、已取消子线程偷跑外调、以及 `57014` 词法超时归因丢失风险 | 并发缺陷隐蔽且难以通过 PG16 压测 |
| **方案 C（选型）**：显式 `RuleAgentExecutionContext` 快照传递 + 线程安全 `SupplementaryScope` CAS + `PgHybridRuleRetriever` 虚拟线程双路独立只读连接 + 补查波次遇错即停业务合并栅栏 + `V31` 与有界 SSE 审计落库 | 1) 虚拟线程严格继承/清理 deadline、`closed`/终态校验、`SupplementaryScope` CAS、trace 与 `MDC`；2) Dense 与 Lexical 各自持独立只读连接与超分路退避，`phaseCancelled` 阻止已取消子线程继续启动外调；3) 补查按子问索引合并，遇错保留全部已执行审计但停止后续业务合并；4) 主链 `task_audit_events.ttft_ms` 与 SSE `sse_stream_audit_events`（4 工作线程+64 队列+停机排空）双路径可按 `trace_id` 查询 | 仅追加 `V31`（两表各 1–2 个标准 SQL 索引，零 `V1`–`V30` 改动）；本地 `ZhkuLocalPreviewConfiguration.LocalPreviewDatabase` 显式接入审计仓储；单路/整轮 `TIMEOUT` 归因保留（含词法 `57014` `LEXICAL_TIMEOUT`）；`schemaVersion=3` 不变 | 高可逆：`parallelBranches` 与并发波次均有确定性串行对照与关闭开关；测试与生产共享同一合并与排序函数 |

## 3. Decision

采用 **方案 C**：

1. **虚拟线程上下文传播与 CAS 额度（[RuleAgentExecutionContext.java](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentExecutionContext.java)、[RuleAgentRunDeadline.java](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentRunDeadline.java)、[RuleAgentProviderCallBudget.java](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentProviderCallBudget.java)）**：
   - `RuleAgentExecutionContext` 捕获并 `finally` 还原外层/子窗口 `RuleAgentRunDeadline`、`SupplementaryScope`、`RuleAgentTraceContext` 与 `MDC`。
   - `RuleAgentRunDeadline` 增加 `closed` 与 `context.state().isTerminal()` 守卫；`SupplementaryScope` 使用 `AtomicInteger` CAS 防止多线程超发。
2. **双路并行为主与超分路优雅退避（[PgHybridRuleRetriever.java](../../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/PgHybridRuleRetriever.java)、[RuleRetrievalResult.java](../../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/RuleRetrievalResult.java)）**：
   - 默认在虚拟线程并行运行 Dense 与 Lexical（各持独立 `dataSource.getConnection()` 只读事务），`phaseCancelled` 在退场前阻断被 JDBC 吞中断的子线程继续起 Embedding 或 SQL；`loadLeafAndParentRows` 同走 `inRecallTransaction` + `boundStatementTimeout`。
   - 新增 `RuleRetrievalResult.lexicalFallbackReason`（保留 7/8 参构造兼容），识别 PG `57014`/SQL 超时/分路超时并传回 `LEXICAL_TIMEOUT` 与 `timeout_rejected=true`，而外层更短整轮截止点仍以 `CancellationException`（`RUN_TIMEOUT`）穿透。
3. **跨章并发补查（[HybridOnlineRuleAgentPipeline.java](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridOnlineRuleAgentPipeline.java)）**：
   - 仅并发派发额度足以支撑的子问波次（保留生成所需 1 次额度）；按原始子问索引归并（不按线程完成先后），并在遇到首个失败、`CALL_BUDGET_EXHAUSTED` 或 `TIMEOUT` 时记全已执行审计同时停止后续同批结果的业务合并与冲突检测。
4. **生产 TTFT 落库与 SSE 审计队列（[V31](../../../knowledge/src/main/resources/db/migration/V31__add_ttft_ms_and_sse_stream_audit.sql)、[JdbcRuleAgentTaskStateRepository.java](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/JdbcRuleAgentTaskStateRepository.java)、[RuleAgentTraceInspection.java](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentTraceInspection.java)、[SseConversationStreamer.java](../../../knowledge/src/main/java/com/zhku/knowledge/web/streaming/SseConversationStreamer.java)、[ZhkuLocalPreviewStreamingConfiguration.java](../../../knowledge/src/main/java/com/zhku/knowledge/web/streaming/ZhkuLocalPreviewStreamingConfiguration.java)、[ZhkuLocalPreviewConversationController.java](../../../knowledge/src/main/java/com/zhku/knowledge/web/ZhkuLocalPreviewConversationController.java)、[JdbcSseStreamAuditRepository.java](../../../knowledge/src/main/java/com/zhku/knowledge/web/streaming/JdbcSseStreamAuditRepository.java)）**：
   - `V31` 为 `task_audit_events` 增加非负可空 `ttft_ms` 列，新建 `sse_stream_audit_events` 表及 `trace_id`/`(conversation_id, created_at)` 索引。
   - **诚实口径**：主链非流式生成采集“调用生成开始至首条完整响应到达”的耗时写入 `ttft_ms`（诊断渲染显示 `ttftMs=...`）；SSE 记录“流启动至首事件”的 `first_event_ms` 与“至首条答案帧”的 `ttft_ms`（答案前失败/取消保留 `NULL`），由 4 核心守护线程池（核心闲置可超时回收、`ArrayBlockingQueue(64)`、`close()` 锁外 2s 排空、`droppedAuditCount()` 指标）异步写入，并通过 `LocalPreviewDatabase` 在本地预览入口实际接通。

## 4. Rejected Rationale

- 方案 A/B 分别存在“无并发增益/无结构化 TTFT 审计”或“跨线程连接/状态竞态、丢停止边界、丢词法超时归因”的实质性缺陷，已否决。
- **Independent Review 第 7 项驳回说明**：审校建议允许混合检索 TempDB 测试与既有用例共享未清空的同一 PG16 库。因既有 TempDB 用例存在 `ADR-017` 定义的 `preTables == 0` 干净迁移守卫，且 `knowledge/scripts/run_tempdb_suite.py` 已按类分配独立一次性 PG16 容器实现强隔离，维持原有干净建库不变量而不放宽防污染检查。其余 7 项审查意见（`LocalPreviewDatabase` 接线、波次遇错停合并、已闭/终态子线程守卫、父条款回溯语句超时、SSE 有界队列与排空、词法 `TIMEOUT` 归因及测试去重/去空/去假绿加固）均已采纳修复并验证。

## 5. Revisit Trigger

- 当主链聊天客户端升级为真正 Token 级流式输出并需区分“首 Token TTFT”与“完整 JSON 到达耗时”，或单实例 SSE 审计并发写库持续超过 4 路+64 槽并引发 `droppedAuditCount() > 0` 告警时，再评估流式主链 TTFT 拆分或批量审计攒批写入。

## 6. Evidence Links

- 实证指标与用例：[metrics.json](../evidence/step3-parallel-retrieval-and-ttft/metrics.json) · [cases.json](../evidence/step3-parallel-retrieval-and-ttft/cases.json) · [report.md](../evidence/step3-parallel-retrieval-and-ttft/report.md)
- 复现命令：
  - `mvn -B -pl knowledge -am -Dtest=RuleAgentConcurrentContextAndSubqueryTest,SseTtftAndAuditPersistenceTest,SseConversationStreamerLifecycleTest,SseConversationLifecycleHttpTest,ConversationStreamProcessorTest,ZhkuLocalPreviewStreamingConfigurationTest,RuleAgentRunDeadlineTest,RuleAgentProviderBudgetAndTailLatencyTest,RuleAgentTaskReliabilityJdbcTest,RuleAgentP0ReliabilityHttpTest,HybridOnlineRuleAgentPipelineTest,RuleAgentTraceInspectCliTest,RuleAgentBudgetedRetrievalAndPackingTest -Dsurefire.failIfNoSpecifiedTests=false test`
  - `python3 knowledge/scripts/run_tempdb_suite.py --classes PgHybridParallelRetrievalAndTtftTempDbTest,RuleHybridRetrievalTempDbTest,RuleAgentTaskReliabilityTempDbTest,KnowledgeSchemaTest,RetrievalSchemaTest`
  - `mvn -B -pl knowledge -am test`
  - `python3 knowledge/scripts/verify_core_regression.py --reports knowledge/target/surefire-reports`
