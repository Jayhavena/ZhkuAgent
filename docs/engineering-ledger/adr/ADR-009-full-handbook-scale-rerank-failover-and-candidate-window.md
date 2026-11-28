# ADR-009: 全量 1,281 切片规模下的精排故障切换、候选窗放宽与冲突门控校准

- **状态**：Accepted（PR 4 已完成 339 页 2025 版学生手册全量 1,281 切片 + 9 条跨年级补充切片在真实 PG16 + 百炼三模型上的压测调优及真实 HTTP 全链路端到端验证）
- **日期**：2026-11-28
- **关联代码**：[`DashScopeRerankConfig.java`](../../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/DashScopeRerankConfig.java)、[`DashScopeHttpRulePassageReranker.java`](../../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/DashScopeHttpRulePassageReranker.java)、[`HybridOnlinePipelineConfig.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridOnlinePipelineConfig.java)、[`HybridOnlineRuleAgentPipeline.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridOnlineRuleAgentPipeline.java)、[`RuleVersionConflictDetector.java`](../../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/RuleVersionConflictDetector.java)、[`AcademicLexicalTokenizer.java`](../../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/AcademicLexicalTokenizer.java)、[`HybridSlotGapAnalyzer.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridSlotGapAnalyzer.java)、[`DeterministicCitationVerifier.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/DeterministicCitationVerifier.java)

## 1. Context & Constraints

- **业务目标**：将 PR 3 在受控 7 文档（268 向量）上验证通过的在线混合 RAG 与澄清闭环，推进到完整 339 页《2025 版学生手册》（1,281 切片：1,141 PARENT + 140 CHILD / 1,233 叶子向量，叠加 9 条跨年级对照补充切片共 1,290 切片 / 1,242 索引向量），在不失真、不串台的前提下暴露并修复真实噪声规模下的路由、召回、精排与契约瓶颈。
- **调优前全量基线暴露的 4 类通用瓶颈**（32 题压测基线：`Pass@1=0.8750`、`Layer B=0.7500`、`Routing=0.9688`、`Rerank Degraded=20/32`）：
  1. **主重排模型额度耗尽触发大面积 RRF 降级**：`qwen3.7-text-rerank` 在第 13 题起持续返回 `HTTP 403`，导致 20/32 题直接退回纯 RRF（`X02`/`X04`/`X07` 跨章多条款全命中滑落）；
  2. **1,281 切片规模下 `candidateLimit=20` / `topK=5` 挤压多条款复合题**：跨章高密度相似条款增多，`X02`/`X04`/`X08` 等第 2–3 条互补规章易被截断在 Top-5 之外；
  3. **真实手册表述与原词表偏差及部分覆盖幻觉压力**：手册正文多用“按缺考处理”“学业警示”“留校查看”而非单一字面词，导致 `S03` 未触发澄清；复合问句缺少未覆盖声明引导时易出现 `MISSING_CITATIONS`；
  4. **全量语义重排下多版本冲突误触发风险**：当核心首条已由另一文档族显著领跑时，排在 #2/#3 的次级多版本族不能抢占前置版本冲突拦截。
- **硬约束**：
  - P0 红线不可突破：`fabricated_citation_count == 0`、`cross_cohort_leak_count == 0`；
  - 严格保持 `schemaVersion=3` 封闭契约（`maxEvidenceFragments=8`），严禁针对具体压测题干做任何特判或硬编码；
  - 大模型与外调重排继续完全处于数据库事务外，`HikariPoolMXBean.getActiveConnections() == 0`；控制单兵维护复杂度与端到端 Token/延迟预算。

## 2. Options Considered

| 候选方案 | 跨章多条款召回与精排稳定性 | 路由与防幻觉效果 | 延迟与 Token 成本 | 可逆性与运维复杂度 |
| --- | --- | --- | --- | --- |
| **方案 A（选型）：主→备重排故障切换（5 分钟冷却）+ `candidateLimit=32` / `topK=topN=8` + 重排冲突领跑比 `0.90` + 通用词表/未覆盖声明校准** | `Rerank Degraded` 从 `20` 降至 `0`（32/32 由 `qwen3-rerank` 接管）；`All-Hit@8` 升至 `0.8462`（vs `All-Hit@5=0.7692`）；`Pass@1` 从 `0.8750` 升至 `0.9063`（`Layer B: 0.7500 → 0.8333`） | `Routing=1.0000`、`Over-Clarification=0.0000`、`Version Conflict FP=0`、`Fabricated=0`、`CohortLeaks=0` | `P50: 5822.47 → 5507.14 ms`、`P95: 12856.25 → 12448.72 ms`；Chat 总 Token `60,558 → 76,249`（仍在预算内） | **极高**：全部配置集中在 Config Record 与常量阈值，无需新增中间件 |
| **方案 B（弃选）：维持 PR 3 默认参数（`candidateLimit=20`、`topK=5`、无备选重排模型、`minRerankLeadRatio=0.75`）** | 主模型 `403` 时直接退回纯 RRF（20/32 降级），`Layer B Pass@1` 仅 `0.7500` | `S03` 漏澄清（`Routing=0.9688`），多处跨章题失分 | 虽单轮 Prompt 较短（`60,558` tokens），但有效查全不足且仍因重排空转导致 `P95=12,856.25 ms` | **高**，但无法满足全量噪声稳定性 |
| **方案 C（弃选）：激进放大单轮上下文（`topK=12–16`）或每题强制多跳 Agentic 子查询拆解** | 理论上可继续提升多条款覆盖 | 上下文膨胀会破坏 `schemaVersion=3` `maxEvidenceFragments=8` 契约并提高多条款混淆风险 | 当前 `topK=8` 下 `llm_p95` 已达 `11,319 ms`，继续翻倍上下文或增加串行拆解轮次将使 `P95` 远超可接受上限且 Token 翻倍 | **低**：需要改写前端证据上限或引入多跳状态机 |

## 3. Decision

采用 **方案 A**，在保持 `schemaVersion=3` 契约和零事务占用边界不变的前提下，完成以下通用生产调优：

1. **精排主→备自动切换与冷却防抖**（[`DashScopeRerankConfig.java`](../../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/DashScopeRerankConfig.java)、[`DashScopeHttpRulePassageReranker.java`](../../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/DashScopeHttpRulePassageReranker.java)）：
   - 增加 `DEFAULT_FALLBACK_MODEL = "qwen3-rerank"`，保持 `9` 参构造向后兼容；
   - 主模型遇到 `403`/`404`/`429`/`5xx`/`TIMEOUT`/`EMPTY_RESULTS` 时自动切换备选模型；对短期不可自愈的 `403`/`404` 设置 `5` 分钟 `AtomicReference<Instant>` 冷却窗（`PRIMARY_COOLDOWN`），避免后续每次请求重复承受无效 HTTP 往返；仅当主备均不可用时才记录告警并降级回 RRF。
2. **全量噪声候选池与证据上限校准**（[`HybridOnlinePipelineConfig.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridOnlinePipelineConfig.java)、[`HybridOnlineRuleAgentPipeline.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridOnlineRuleAgentPipeline.java)）：
   - 将 `DEFAULT_CANDIDATE_LIMIT` 由 `20` 放宽至 `32`，并将 `DEFAULT_TOP_K` / `DashScopeRerankConfig.DEFAULT_TOP_N` 由 `5` 放宽至 `8`（严守前端合同 `evidence` 最多 8 条的上限），同时在 `labelPassages()` 中支持 `P1..P8`；
   - 在生成提示词与 [`DeterministicCitationVerifier.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/DeterministicCitationVerifier.java) 核验重试反馈中明确：仅基于片段作答、未覆盖子问简明写入 `unaddressed_gaps` 而禁止输出空 `citations`、并要求逐字复制连续原句（取消易诱发删改的硬性字数压缩指令）。
3. **重排模式冲突门控防反客为主**（[`RuleVersionConflictDetector.java`](../../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/RuleVersionConflictDetector.java)）：
   - 将 `DetectionPolicy.DEFAULT` 的 `minRerankLeadRatio` 由 `0.75` 收紧至 `0.90`：在全量手册重排模式下，仅当多版本文档族自身领跑或接近并列 #1（分数至少达到全局 #1 的 `90%`）时才触发前置冲突拦截。
4. **通用教务词表与缺考澄清对齐**（[`AcademicLexicalTokenizer.java`](../../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/AcademicLexicalTokenizer.java)、[`HybridSlotGapAnalyzer.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridSlotGapAnalyzer.java)）：
   - 词表补充 `学业警示`、`奖学金`、`助学金`、`缺考`、`评优` 与查询侧同义映射（`缺考<->旷考`、`学业警示<->学籍预警`、`留校察看<->留校查看`）；
   - `HybridSlotGapAnalyzer` 在检测未声明 `assessmentStatus` 的缺考分叉时，同步识别手册高频表述“按缺考处理”“不参加课程学习和考核”，并在 `RE_RETRIEVE` 条件展开中同步拼入 `旷考 缺考`。

## 4. Rejected Rationale

- **为什么否决维持 PR 3 默认参数（方案 B）**：真实 1,281 切片基线已证伪该假设——`qwen3.7-text-rerank` 一旦遇 403 即退回纯 RRF，导致 20/32 题失去交叉编码重排支撑、`Layer B` 跌至 `0.7500`；`topK=5` 会直接把 `X08` 等第 3 个互补条款（如 `第二十一条` 排第 7 位）挤出生成上下文。
- **为什么否决 `topK=12–16` 或默认多跳拆解（方案 C）**：会直接打破 `schemaVersion=3` 每快照最多 8 条证据的硬上限，且当前仅 `topK=8` 下 `qwen-plus` 的 `llm_p95` 已达到 `11,319 ms`，继续扩上下文将使端到端 P95 延迟不可控恶化。

## 5. Revisit Trigger

当满足任一条件时重新评估本决策：

1. **端到端 P95 超 10s 触发优化**（当前全集实测 `Wall P95 = 12,448.72 ms`，主要受 `X05` 触发 1 次重写 `25,589.75 ms` 与 `Layer B P95 = 25,589.75 ms` 拉高；`Layer A P95 = 8,952.68 ms`）：若生产 SLA 严格要求全场景 `P95 <= 10,000 ms`，应评估更快的推理模型档位、流式分段响应或更精简的候选片段裁剪；
2. **多跳跨章复合题占比显著提升**（当前 `Multi-Clause All-Hit@8 = 0.8462`，`X05`/`X07` 仍有第 2/3 个远距离条款未进 Top-8）：若实际学生提问中 3 子问跨章复合题占比超过 **20%**，可在检索前增加按子问拆分的并行检索合并器（保持对外 `schemaVersion=3` 不变）；
3. **主重排模型额度恢复**：一旦账号恢复 `qwen3.7-text-rerank` 配额，须重跑对比其与 `qwen3-rerank` 在 1,281 切片上的 `All-Hit@8` 与 `rerank_p95` 差异。

## 6. Evidence Links

- 全量 1,281 切片压测与真实 HTTP 联合实证包（`Pass@1=0.9063`、`Routing=1.0000`、`Recall@5=1.0000`、`All-Hit@8=0.8462`、`Over-Clarification=0.0000`、`Fabricated=0`、`CohortLeaks=0`、`Rerank Degraded=0`、HTTP E2E + JS v3 `4/4` + Hikari 静默窗口 `0` 活跃连接）：
  [`metrics.json`](../evidence/pr04-full-handbook-stress/metrics.json)、[`cases.json`](../evidence/pr04-full-handbook-stress/cases.json)、[`stress_queries.json`](../evidence/pr04-full-handbook-stress/stress_queries.json)、[`report.md`](../evidence/pr04-full-handbook-stress/report.md)
- 离线单元测试：
  [`DashScopeHttpRulePassageRerankerTest.java`](../../../knowledge/src/test/java/com/zhku/knowledge/retrieval/structured/DashScopeHttpRulePassageRerankerTest.java)、[`RuleHybridFusionAndConflictTest.java`](../../../knowledge/src/test/java/com/zhku/knowledge/retrieval/structured/RuleHybridFusionAndConflictTest.java)、[`HybridOnlineRuleAgentPipelineTest.java`](../../../knowledge/src/test/java/com/zhku/knowledge/ruleagent/HybridOnlineRuleAgentPipelineTest.java)
- 真实 PG16 压测与 HTTP E2E 测试类：
  [`RuleAgentFullHandbookStressTempDbTest.java`](../../../knowledge/src/test/java/com/zhku/knowledge/ruleagent/RuleAgentFullHandbookStressTempDbTest.java)、[`RuleAgentOnlineFullHandbookHttpTempDbTest.java`](../../../knowledge/src/test/java/com/zhku/knowledge/ruleagent/web/RuleAgentOnlineFullHandbookHttpTempDbTest.java)
- 一键复现命令：
  ```bash
  # 离线受保护单元测试
  ./mvnw -pl knowledge -Dmaven.repo.local=/mnt/c/Users/nangua/.m2/repository -o test \
    -Dtest=DashScopeHttpRulePassageRerankerTest,RuleHybridFusionAndConflictTest,HybridOnlineRuleAgentPipelineTest

  # 全量 1,281 切片压测与 HTTP E2E（需临时 PG16 容器与 DASHSCOPE_API_KEY）
  DASHSCOPE_API_KEY="$YOUR_KEY" ZHKU_DB_PASSWORD="$TEMP_PW" ./mvnw -pl knowledge \
    -Dmaven.repo.local=/mnt/c/Users/nangua/.m2/repository -o test \
    -Dzhku.online.eval=true -Dzhku.ablation.writeLedger=true \
    -Dzhku.db.url=jdbc:postgresql://127.0.0.1:55444/zhkuagent_rulecheck_e2e \
    -Dtest=RuleAgentFullHandbookStressTempDbTest

  DASHSCOPE_API_KEY="$YOUR_KEY" ZHKU_DB_PASSWORD="$TEMP_PW" ./mvnw -pl knowledge \
    -Dmaven.repo.local=/mnt/c/Users/nangua/.m2/repository -o test \
    -Dzhku.online.eval=true \
    -Dzhku.db.url=jdbc:postgresql://127.0.0.1:55445/zhkuagent_rulecheck_e2e \
    -Dtest=RuleAgentOnlineFullHandbookHttpTempDbTest
  ```
