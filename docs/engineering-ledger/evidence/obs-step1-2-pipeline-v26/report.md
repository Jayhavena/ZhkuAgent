# 后端可观测性（第 1+2 步）实证复盘报告

- **验证级别**：`REAL_PG16 + MOCK_OR_H2 + LOOPBACK_CONTRACT + PENDING_ONLINE_EVAL`
- **关联 ADR**：[ADR-012](../../adr/ADR-012-online-hybrid-alignment-and-v26-observability.md)
- **核心目标**：受控在线 HTTP 入口默认对齐 PR 3/4 `HybridOnlineRuleAgentPipeline`（保留 `legacy` 配置回退），补齐全链路检索得分/子阶段耗时/拦截阶段/三模型无重复 Token 账本，并通过只追加迁移 `V26` 打通单 SQL 聚合。

## 1. 组件净收益拆解

| 维度 | 改造前基线 | 改造后实测 | 实证来源 |
| --- | --- | --- | --- |
| **受控在线装配入口** | 默认旧版 `RuleAgentOnlineFactory`（与评测双轨分裂） | 默认 `HybridOnlineRuleAgentFactory`；设 `zhku.rule-agent.online.pipeline-mode=legacy` 无缝切回旧版，装配期零密钥读取与零外发 | `RuleAgentLaunchCompatibilityTest` (10/10)、`PersistentStudentTaskConfigurationTest` (6/6)、`RuleAgentTaskToolsRegistryTest` (9/9) |
| **检索原始得分与细分耗时** | 仅记 `retrieval_ms`/`rerank_ms` 与 `top1_rerank_score` | SQL `ResultSet` 读取 `cosine_distance` 与 `lexical_score`；拆分 `embedding_ms`、`vector_sql_ms`、`lexical_sql_ms`、`rrf_parent_ms`、`conflict_detect_ms`、`slot_analyze_ms` 与三路候选数 | `RuleHybridRetrievalTempDbTest` (4/4 真实 PG16)、`HybridOnlineRuleAgentPipelineTest` (9/9) |
| **拦截阶段与安全白名单** | 短路拒答、LLM 拒答与正常回答混在 `RESOLVED` | 全分支显式落库 `intercept_stage`（`FAST_ABSTAIN_EMPTY` / `FAST_ABSTAIN_LOW_RERANK` / `RETRIEVAL_FULLY_DEGRADED` / `PRE_LLM_VERSION_CONFLICT` / `SLOT_GAP_CLARIFICATION` / `MODEL_CLARIFICATION` / `LLM_ABSTAIN` / `COMPLETED_WITH_EVIDENCE` / `FAIL_SAFE_DEGRADED` / `CANCELLED`）；`top_k_candidates` 仅含白名单元数据，严禁条款正文 | `HybridOnlineRuleAgentPipelineTest` (9/9) |
| **三模型 Token 与去重** | 重写/Fail-Safe 重复落库累计 Chat Token；缺 Embedding/Rerank Token 与实际生效模型名 | `VERIFICATION_RETRY` 仅记单次增量（`scope=attempt_delta`）；`FAIL_SAFE_DEGRADED` 不重复记 Token；轮次终态/等待写 `scope=turn_summary` + `calls[]`；Rerank 提取 `usage` 与故障切换后实际模型 `qwen3-rerank` | `DashScopeHttpRulePassageRerankerTest` (5/5)、`HybridOnlineRuleAgentPipelineTest` (9/9)、`RuleAgentTaskReliabilityTempDbTest` (6/6) |
| **`V26` 轮次串联与单 SQL 聚合** | 缺 `turn_id`/`run_id`/`started_at`/`finished_at`/`final_coverage`；`TASK_CLAIMED` 硬编码 `0L` | 真实 PG16 `V1`–`V26` 全量落盘；`TASK_CLAIMED` 记录真实排队等待耗时（H2 验证 `2500ms`/`1200ms`，PG16 验证 `P50=400ms`/`P95=760ms`）；单条 SQL 一次聚齐覆盖度占比、分阶段 P50/P95、三模型无重复总 Token（`540+55+320=915`）与 `intercept_stage` 分布 | `RuleAgentTaskReliabilityJdbcTest` (6/6)、`RuleAgentP0ReliabilityHttpTest` (1/1)、`RuleAgentTaskReliabilityTempDbTest` (6/6 真实 PG16) |
| **对外 v3 契约兼容性** | `schemaVersion=3` | `RuleAgentContract.java`、`agent/frontend/`、`knowledge/pom.xml`、`V1`–`V25` 零修改；`RuleAgentContractTest` (7/7) 与 5 态前端 v3 序列化校验全通过 | `RuleAgentContractTest` (7/7)、`HybridOnlineRuleAgentPipelineTest` (9/9) |

## 2. 未验证边界声明（诚实披露）

- 当前会话未注入公网 `DASHSCOPE_API_KEY`，因此 `RuleAgentOnlineGoldenEvalTempDbTest`（38 题黄金集）与 `RuleAgentFullHandbookStressTempDbTest`（32 题全量压测）已完成消费口径升级（直接读取 DB `top_k_candidates` 与三模型 Token 明细）并通过编译，但尚未执行真实公网 API 复跑，标记为 **`PENDING_ONLINE_EVAL`**。
- 真实 PG16 集成测试使用一次性临时容器（`pgvector/pgvector:0.8.6-pg16-bookworm` 独立回环端口 `55477`/`55478`），测完立即销毁，未触碰 54329 演示库。

## 3. 一键复现命令

```bash
# 1. 离线单测 / H2 / 装配切换 / 契约与回环重排测试（91 项）
mkdir -p knowledge/target/test-evidence-dir
./mvnw -pl knowledge -o test -Dzhku.rulecheck.evidenceDir=target/test-evidence-dir \
  -Dtest="HybridOnlineRuleAgentPipelineTest,RuleAgentTaskReliabilityJdbcTest,RuleAgentP0ReliabilityHttpTest,RuleAgentLaunchCompatibilityTest,PersistentStudentTaskConfigurationTest,RuleAgentTaskToolsRegistryTest,DashScopeHttpRulePassageRerankerTest,DashScopeHttpRuleChatClientTest,DashScopeHttpEmbeddingClientTest,RuleHybridFusionAndConflictTest,RuleAgentTaskStoreTest,RuleAgentContractTest"

# 2. 真实 PG16 临时库迁移（V1-V26）与单 SQL 聚合 / 检索遥测集成测试（6 + 4 项）
TEMP_PW=$(cat /proc/sys/kernel/random/uuid)
docker run -d --name zhku-obs-pg16-rel -p 127.0.0.1:55477:5432 \
  -e POSTGRES_USER=zhkuagent -e POSTGRES_DB=zhkuagent_rulecheck_e2e \
  -e POSTGRES_PASSWORD="$TEMP_PW" pgvector/pgvector:0.8.6-pg16-bookworm
ZHKU_DB_PASSWORD="$TEMP_PW" ./mvnw -pl knowledge -o test \
  -Dzhku.db.url=jdbc:postgresql://127.0.0.1:55477/zhkuagent_rulecheck_e2e \
  -Dtest=RuleAgentTaskReliabilityTempDbTest
docker rm -f zhku-obs-pg16-rel

docker run -d --name zhku-obs-pg16-ret -p 127.0.0.1:55478:5432 \
  -e POSTGRES_USER=zhkuagent -e POSTGRES_DB=zhkuagent_rulecheck_e2e \
  -e POSTGRES_PASSWORD="$TEMP_PW" pgvector/pgvector:0.8.6-pg16-bookworm
ZHKU_DB_PASSWORD="$TEMP_PW" ./mvnw -pl knowledge -o test \
  -Dzhku.db.url=jdbc:postgresql://127.0.0.1:55478/zhkuagent_rulecheck_e2e \
  -Dtest=RuleHybridRetrievalTempDbTest
docker rm -f zhku-obs-pg16-ret
```
