# Step 3 实证报告：混合与补查检索并发化及生产 TTFT 可观测性

2026-12-04，基于 Step 2 提交 `79ca0188` 完成 Step 3 工程加固。

## 改动清单

- 新增数据库迁移 [V31__add_ttft_ms_and_sse_stream_audit.sql](../../../knowledge/src/main/resources/db/migration/V31__add_ttft_ms_and_sse_stream_audit.sql)（`task_audit_events.ttft_ms` + `sse_stream_audit_events` 及索引、非负约束，PG16 与 H2 双兼容）。
- 新增生产代码 3 个文件：
  - [RuleAgentExecutionContext.java](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentExecutionContext.java)
  - [SseStreamAuditRepository.java](../../../knowledge/src/main/java/com/zhku/knowledge/web/streaming/SseStreamAuditRepository.java)、[JdbcSseStreamAuditRepository.java](../../../knowledge/src/main/java/com/zhku/knowledge/web/streaming/JdbcSseStreamAuditRepository.java)
- 修改生产代码 13 个文件：
  - 并发与截止/额度：`RuleAgentRunDeadline.java`、`RuleAgentProviderCallBudget.java`、`PgHybridRuleRetriever.java`、`RuleRetrievalResult.java`、`HybridOnlineRuleAgentPipeline.java`
  - 主链审计与诊断：`RuleAgentTaskStateRepository.java`、`JdbcRuleAgentTaskStateRepository.java`、`InMemoryRuleAgentTaskStateRepository.java`、`RuleAgentTraceInspection.java`
  - SSE 审计与预览装配：`SseConversationStreamer.java`、`ZhkuLocalPreviewStreamingConfiguration.java`、`ZhkuLocalPreviewConfiguration.java`、`ZhkuLocalPreviewConversationController.java`
- 新增与同步测试 7 个文件：
  - 新增 3 套验收：[RuleAgentConcurrentContextAndSubqueryTest.java](../../../knowledge/src/test/java/com/zhku/knowledge/ruleagent/RuleAgentConcurrentContextAndSubqueryTest.java)（9 项）、[SseTtftAndAuditPersistenceTest.java](../../../knowledge/src/test/java/com/zhku/knowledge/web/streaming/SseTtftAndAuditPersistenceTest.java)（5 项）、[PgHybridParallelRetrievalAndTtftTempDbTest.java](../../../knowledge/src/test/java/com/zhku/knowledge/retrieval/structured/PgHybridParallelRetrievalAndTtftTempDbTest.java)（5 项）
  - 既有 H2 迁移资源列表追加 `V31`：`RuleAgentP0ReliabilityHttpTest.java`、`RuleAgentProviderBudgetAndTailLatencyTest.java`、`RuleAgentTaskReliabilityJdbcTest.java`、`HybridOnlineRuleAgentPipelineTest.java`

## 验证结果

| 验证项 | 命令 | 结果与退出码 |
| --- | --- | --- |
| Step 3 定向离线（13 类） | `mvn -B -pl knowledge -am -Dtest=RuleAgentConcurrentContextAndSubqueryTest,SseTtftAndAuditPersistenceTest,... -Dsurefire.failIfNoSpecifiedTests=false test` | `101/101` 通过（0 失败/错误/跳过），退出码 `0` |
| 真实 PG16 临时库（5 类） | `python3 knowledge/scripts/run_tempdb_suite.py --classes PgHybridParallelRetrievalAndTtftTempDbTest,RuleHybridRetrievalTempDbTest,RuleAgentTaskReliabilityTempDbTest,KnowledgeSchemaTest,RetrievalSchemaTest` | `5/5` 类 `30/30` 通过（5 + 4 + 19 + 1 + 1），`cleanupConfirmed=true`，退出码 `0` |
| 默认离线全门禁 | `mvn -B -pl knowledge -am test` | `agent-runtime 42/42` + `knowledge 1,830/1,830` = `1,872/1,872`，退出码 `0` |
| 核心回归清单校验 | `python3 knowledge/scripts/verify_core_regression.py --reports knowledge/target/surefire-reports` | `25` 类 `348/348`、`21` 条固定要求全过，退出码 `0` |

## 独立 Review 裁决摘要（Codex `gpt-6.2-sol`）

- **采纳 7 项并补齐回归测试**：
  1. **High**：为不注册顶层 `DataSource` bean 的本地预览显式经 `LocalPreviewDatabase` 接入 SSE 审计仓储；
  2. **High**：并行补查波次在首个失败/`CALL_BUDGET_EXHAUSTED`/`TIMEOUT` 后保留已执行调用审计，但严格停止将后续同批结果合并进正文证据或冲突澄清；
  3. **Medium**：`RuleAgentRunDeadline` 增加 `closed`/终态校验，`PgHybridRuleRetriever` 增设 `phaseCancelled` 阻止吞中断子线程继续起外调；
  4. **Medium**：`loadLeafAndParentRows` 纳入 `inRecallTransaction` 与 `boundStatementTimeout` 约束；
  5. **Medium**：SSE 审计改为 `core=max=4`（允许核心闲置超时退出）+ 64 槽有界队列 + `close()` 锁外 2 秒排空 + `droppedAuditCount()` 计数（并在单测实测中抓出并修复了 `core=1` 会延迟并行直至队列满的线程池配置细节）；
  6. **Medium**：`RuleRetrievalResult` 新增 `lexicalFallbackReason`，传递 PG `57014`/词法超时为 `LEXICAL_TIMEOUT`；
  7. **Low**：加固新测试（直接断言 `RuleAgentTraceInspection.render` 含 `ttftMs=`、非空命中与双版本冲突一致、非合法 `X-Trace-Id` 剔除、本地预览配置实跑与 4 路并发队列排空）。
- **驳回 1 项（#7）**：维持既有用例 `preTables == 0` 干净建库防线，继续通过 `run_tempdb_suite.py` 每类独立一次性 PG16 容器保证物理隔离（符合 `ADR-017`）。

## 未验证边界（`PENDING_ONLINE_EVAL`）

- 本轮全部嵌入、重排与对话均使用确定性替身或受控延迟，公网 DashScope 多并发真实 RT 与端到端 TTFT 分布尚待实测（标 `PENDING_ONLINE_EVAL`）；
- 主链聊天模型当前为非流式接口，因此 `task_audit_events.ttft_ms` 诚实反映“调用生成至首次完整响应到达”的耗时；未修改共享演示库（`:54329`）。
