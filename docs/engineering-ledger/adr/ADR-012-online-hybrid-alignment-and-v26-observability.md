# ADR-012: 受控在线 HTTP 默认对齐混合管线与 `V26` 全链路可观测性落库

- **状态**：Accepted（可观测性第 1+2 步已落地）
- **日期**：2026-11-30
- **关联代码与迁移**：`V26__add_rule_agent_observability_columns.sql`、`RuleAgentOnlineHttpConfiguration.java`、`PersistentStudentTaskConfiguration.java`、`PgHybridRuleRetriever.java`、`DashScopeHttpRulePassageReranker.java`、`DashScopeHttpRuleChatClient.java`、`HybridOnlineRuleAgentPipeline.java`、`JdbcRuleAgentTaskStateRepository.java`、`RuleAgentTaskStore.java`

## 1. Context & Constraints

- **业务目标**：
  1. 消除受控在线 HTTP 入口仍装配旧版 `RuleAgentOnlineFactory`、而黄金评测/全量压测运行 PR 3/4 `HybridOnlineRuleAgentPipeline` 的“线上与评测双轨分裂”问题；
  2. 在不破坏对外 `schemaVersion=3` 契约、不新增依赖（暂不引入 Actuator/Micrometer）且不触碰历史 `V1`–`V25` 迁移的前提下，打通单条 SQL 从 `rule_agent_task` + `task_audit_events` 聚合覆盖度分布、排队与各子阶段 P50/P95 延迟、三模型真实无重复 Token 账本及 `intercept_stage` 分布的能力。
- **硬约束**：
  1. `RuleAgentContract.java`、`agent/frontend/**`、`knowledge/pom.xml`、`V1`–`V25` 严格禁止修改；
  2. `task_audit_events.detail_json` 中 `top_k_candidates` 仅允许写入白名单元数据，严禁落库条款正文文本；
  3. 仅允许新增只追加迁移 `V26`，且 DDL 必须同时兼容真实 PostgreSQL 16 与 H2 `MODE=PostgreSQL` 单测；
  4. 仍须支持配置一键切回旧版 `RuleAgentOnlineFactory`（`zhku.rule-agent.online.pipeline-mode=legacy`），保留装配期零密钥读取与零外发护栏。

## 2. Options Considered

| 候选方案 | 可观测性与对齐能力 | 资源与延迟影响 | 运维与代码复杂度 | 可逆性 |
| --- | --- | --- | --- | --- |
| **方案 A（选型）：在线 HTTP 默认装配 `HybridOnlineRuleAgentFactory` + `pipeline-mode=legacy` 回退 + `V26` 可空列扩展 + 结构化 `detail_json`/`token_usage_json`（`attempt_delta` / `turn_summary`）** | 线上入口与 PR 3/4 评测同源；单 SQL 即可聚合覆盖度、真实排队耗时、检索/重排/LLM/核验分阶段耗时、三模型无重复 Token 与 `intercept_stage` | 仅在既有写事务中多写 5 个可空标量列与精简元数据 JSON，不增加外部依赖或额外网络调用；评测侧反而省去每题一次重复检索调用 | **低**：纯标准 SQL + 既有 JDBC 短事务 + Spring `@ConditionalOnProperty` 双分支 | **高**：改配置属性即可秒级切回 `legacy`；`V26` 全可空列不破坏旧查询 |
| **方案 B（弃选）：直接删除旧版 `RuleAgentOnlineFactory` 装配分支，并新建独立 `retrieval_trace` / `llm_call_log` 宽表** | 同样可做 SQL 聚合，但表结构分裂增加写入事务次数 | 每次执行需跨多张表写入，增加短事务写放大与历史 T06 回归测试破坏面 | **高**：需维护多表关联与额外清理/归档逻辑，破坏 T06 兼容回退 | **低**：无法通过单配置切回旧版 |
| **方案 C（弃选）：本轮直接引入 Micrometer / Prometheus + OpenTelemetry 埋点，不落库检索明细与 `V26` 列** | 仅适合实时时序监控，无法按 `task_id` / `turn_id` 事后复盘单题 Top-K 得分与三模型计费明细，且违背本轮禁止改 `pom.xml` 约束 | 需额外部署采集端（Prometheus/OTel Collector） | **高**：引入新依赖与外部基础设施 | **中**：但无法替代结构化审计对账 |

## 3. Decision

采用 **方案 A**：

1. **受控在线 HTTP 装配统一与可回退**：
   - [`RuleAgentOnlineHttpConfiguration.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/web/RuleAgentOnlineHttpConfiguration.java) 默认分支（`zhku.rule-agent.online.pipeline-mode=hybrid`，`matchIfMissing=true`）装配 `HybridOnlineRuleAgentFactory`、DB 现行有效性复验器、`OriginalReader` 与父子切片兼容 `RuleCheckOriginalEvidenceService`；显式配置 `pipeline-mode=legacy` 时完整回退 `RuleAgentTaskToolsRegistry` + `RuleAgentOnlineFactory`。
   - [`PersistentStudentTaskConfiguration.java`](../../../knowledge/src/main/java/com/zhku/knowledge/controlled/PersistentStudentTaskConfiguration.java) 同步区分 `Online.Hybrid` 与 `Online.Legacy`，避免默认混合模式强依赖旧版授权额度环境变量。
2. **检索原始得分与细分遥测**：
   - [`PgHybridRuleRetriever.java`](../../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/PgHybridRuleRetriever.java) 从 SQL `ResultSet` 读取 `cosine_distance` 与 `lexical_score`，调用 `DashScopeHttpEmbeddingClient.embedWithUsage()` 与 `DashScopeHttpRulePassageReranker.rerankWithUsage()`，在向后兼容的 `TimedRetrievalResult.RetrievalTelemetry` 中透传 `embeddingMs`、`vectorSqlMs`、`lexicalSqlMs`、`rrfParentMs`、`conflictDetectMs`、各路候选数、实际模型名与三模型 Token。
   - [`DashScopeHttpRulePassageReranker.java`](../../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/DashScopeHttpRulePassageReranker.java) 解析 `usage.total_tokens` / `input_tokens` / `output_tokens` 并返回当次实际生效模型（主模型或故障切换后的 `qwen3-rerank`）。
3. **审计明细与三模型无重复 Token 账本**：
   - [`HybridOnlineRuleAgentPipeline.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridOnlineRuleAgentPipeline.java) 在所有退出路径统一写入显式 `intercept_stage`、`slot_analyze_ms`、`retrieval_availability`、`top_k_candidates`（白名单元数据，严禁正文）、`context_chars`、`adopted_evidence_chars`、`coverage`、`issue_kinds`、`issue_reason_codes`。
   - `VERIFICATION_RETRY` 仅记录单次增量（`scope="attempt_delta"`，不写汇总键）；`FAIL_SAFE_DEGRADED` 不再重复写 Token；轮次终态/等待事件写入 `scope="turn_summary"`（兼容旧 `prompt_tokens`/`completion_tokens`/`total_tokens`，新增三模型分项、`grand_total_tokens` 与 `calls[]`），消除全表 `SUM` 重复计费。
4. **只追加迁移 `V26` 与全链路串联**：
   - 新增 [`V26__add_rule_agent_observability_columns.sql`](../../../knowledge/src/main/resources/db/migration/V26__add_rule_agent_observability_columns.sql)，为 `task_audit_events` 增加可空列 `turn_id`/`run_id` 及索引 `idx_task_audit_events_task_turn_seq`，为 `rule_agent_task` 增加 `started_at`/`finished_at`/`final_coverage`。
   - [`JdbcRuleAgentTaskStateRepository.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/JdbcRuleAgentTaskStateRepository.java) 与 [`RuleAgentTaskStore.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentTaskStore.java) 为全部审计事件填充 `turn_id`/`run_id`，用抢占前 `updated_at` 计算真实排队等待毫秒数替换 `TASK_CLAIMED` 硬编码 `0L`，并在首次抢占/终态落库时回填 `started_at`/`finished_at`/`final_coverage`。

## 4. Rejected Rationale

- **否决方案 B**：移除 `legacy` 会破坏既有 T06 受控租赁宿主及兼容回归测试，且拆多张审计宽表增加写事务开销，在当前单库轻量规模下无净收益。
- **否决方案 C**：本轮严禁修改 `pom.xml`，且指标系统无法替代单任务逐轮的检索候选得分与账单级 Token 溯源；Micrometer/Actuator 留待下一阶段叠加在结构化数据底座之上。

## 5. Revisit Trigger

当满足任一条件时重新评估：

1. 进入后端可观测性第 3 步需要对接实时 Prometheus / Grafana 告警大盘（届时引入 Actuator/Micrometer 并将本阶段采集的阶段耗时与 Token 计数直接桥接为 Timer/Counter）；
2. 单任务 `detail_json` 平均体积超过 16 KB 或 `task_audit_events` 行数超过 500 万行，需考虑 JSONB 原生列迁移或冷热分区归档；
3. 旧版 `RuleAgentOnlineFactory` 与 T06 租赁宿主正式退役，可移除 `pipeline-mode=legacy` 分支。

## 6. Evidence Links

- 实证数据包：[`metrics.json`](../evidence/obs-step1-2-pipeline-v26/metrics.json)、[`cases.json`](../evidence/obs-step1-2-pipeline-v26/cases.json)、[`report.md`](../evidence/obs-step1-2-pipeline-v26/report.md)
- 复现命令：
  ```bash
  ./mvnw -pl knowledge -o test -Dzhku.rulecheck.evidenceDir=target/test-evidence-dir \
    -Dtest="HybridOnlineRuleAgentPipelineTest,RuleAgentTaskReliabilityJdbcTest,RuleAgentP0ReliabilityHttpTest,RuleAgentLaunchCompatibilityTest,PersistentStudentTaskConfigurationTest,RuleAgentTaskToolsRegistryTest,DashScopeHttpRulePassageRerankerTest,DashScopeHttpRuleChatClientTest,DashScopeHttpEmbeddingClientTest,RuleHybridFusionAndConflictTest,RuleAgentTaskStoreTest,RuleAgentContractTest"
  ```
