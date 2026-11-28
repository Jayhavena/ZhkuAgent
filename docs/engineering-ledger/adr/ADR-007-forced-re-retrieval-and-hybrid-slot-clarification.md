# ADR-007: 强制 `RE_RETRIEVE` 二次检索与混合槽位澄清路由

- **状态**：Accepted（PR 3 已在真实 PG16 + 百炼三模型环境完成闭环实测与持久化审计）
- **日期**：2026-11-28
- **关联代码**：[`HybridOnlineRuleAgentPipeline.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridOnlineRuleAgentPipeline.java)、[`HybridSlotGapAnalyzer.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridSlotGapAnalyzer.java)、[`RuleAgentTaskStore.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentTaskStore.java)、[`JdbcRuleAgentTaskStateRepository.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/JdbcRuleAgentTaskStateRepository.java)

## 1. Context & Constraints

- **业务目标**：高校教务规则问答存在大量缺省关键适用前提（入学年级 `cohort`、课程性质 `courseType`、考核状态 `assessmentStatus`）的口语提问。若在条件缺失或存在跨年级活跃版本冲突时强行概括回答，极易给出错误结论或触发过度追问；而在用户通过 `POST /messages` 补充澄清条件后，必须确保系统不再复用首轮残留检索片段，而是带着新条件强制重新召回与重排。
- **硬约束**：
  1. 严格遵守 PR 1 确立的 `REQUIRES_NEW` 短事务与并发状态机契约：检索、重排与百炼对话 API 全部在 `RuleAgentTaskStore` 无事务执行层完成，`RE_RETRIEVE` 与耗时拆解需原子落盘到 `task_audit_events`；
  2. 严格维持封闭的 `schemaVersion=3` API 契约（含 `WAITING_USER`、`Clarification` 最多 1 题、`EvidenceRole.CONFLICT` 至少 2 条证据等），不得改动前端协议；
  3. 控制单兵可维护性与公网费用：不能为了澄清而每问必经 LLM 判别（造成高延迟与过度追问），也不能写死脆弱的自然语言规则树导致正常明确问句被误拦（例如首版在线评测即暴露出“能不能办理缓考”被误提取为 `已办缓考`、以及逗号分隔单一主体口语问句漏提取引发 `G02` 漏追问与 `G09` 过度追问，需通过通用语义边界修复）。

## 2. Options Considered

| 候选方案 | 分流准确度与防过度追问能力 | 澄清恢复证据新鲜度与成本 | 运维复杂度与确定性 | 可逆性 |
| --- | --- | --- | --- | --- |
| **方案 A（选型）：三段混合路由（前置版本冲突 0-LLM 硬拦截 + 槽位词典/证据分叉双门控）+ 澄清恢复强制 `RE_RETRIEVE`** | 高：`cohort` 冲突 100% 零 LLM 拦截；槽位词典与 Top-4 片段文本分叉联合触发，38 题实测 `clarification_routing_accuracy=1.0000`、`over_clarification_rate=0.0000` | 每次澄清恢复强制拼接已声明条件与 `cohort` SQL 硬过滤并全链路重检重排（`re_retrieve_execution_rate=1.0000`），避免旧 passage 污染且无首轮无效 LLM 费用 | **低**：纯 Java 确定性路由 + `task_audit_events` 可审计事件流，不增加额外模型调用 | **高**：规则/阈值集中于 `HybridSlotGapAnalyzer` 与 `HybridOnlinePipelineConfig`，随时可调可退 |
| **方案 B（弃选）：全量依赖大模型 Prompt 自主决定是否 `NEED_CLARIFICATION` 并复用首轮历史上下文续答** | 不可控：模型常对未明确年级的通用问题直接“两种都答”或反复追问已声明条件 | 易直接基于首轮粗召回 Top-K 续答，若用户选择的年级/课程类别在首轮被截断，将直接产生残缺或串台结论 | **中**：Prompt 脆弱，跨轮一致性受随机性影响更大，且每轮均付 LLM 首轮成本 | **高**：可直接在 `HybridOnlineRuleAgentPipeline` 切换策略 |
| **方案 C（弃选）：静态正则/关键字决断树单靠首问文本触发追问（不看检索证据分叉）** | 过度追问严重：只要句中缺某些关键词即拦停，哪怕检索到的规定本身对所有类别一视同仁（不发生分叉） | 即便无需澄清也会频繁中断，用户体验差 | **低**，但规则膨胀后极难维护互斥边界 | **高** |

## 3. Decision

采用 **方案 A**，在 [`HybridOnlineRuleAgentPipeline.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridOnlineRuleAgentPipeline.java) 与 [`HybridSlotGapAnalyzer.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridSlotGapAnalyzer.java) 落地四重门控与审计闭环：

1. **条件声明合并与防误提取防线**：
   - `HybridSlotGapAnalyzer.extract()` 提取 `cohort`、`courseType`、`educationLevel`、`assessmentStatus`，同时记录显式比较意图（`comparativeSlots`）以避免“区别/比较”类问句被误拦截；
   - 对“能不能办理缓考”等可行性询问不误提取为 `assessmentStatus=DEFERRED`；仅在明确状态表达或澄清答复（`已办缓考`/`缓考`/`急病住院`/`三甲医院`）时写入状态；
   - 对逗号分隔但单一主体清晰且无否定/第三方/竞争课程词的口语单问补充安全的 `courseType` 提取；在恢复轮严格保证 `input.userConditions()` 覆盖首问推测；
2. **强制 `RE_RETRIEVE` 执行与审计落盘**：
   - 当 `input.version() >= 3 && !input.userConditions().isEmpty()` 时，通过 `buildEffectiveQuery()` 拼装明确中文条件后缀并注入 `cohort` SQL 硬过滤，重新调用 [`RuleRetrievalPort`](../../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/RuleRetrievalPort.java)（PG16 混合检索 + `qwen3.7-text-rerank` 重排）；
   - 通过 [`RuleAgentRunner.SupplementaryAudit`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentRunner.java) 与 [`JdbcRuleAgentTaskStateRepository.java`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/JdbcRuleAgentTaskStateRepository.java) 在 Transaction B CAS 胜出提交终态前同事务写入 `RE_RETRIEVE` 审计事件（记录 `effectiveQuery`、`cohortFilter`、`top1Clause` 与延迟）；
3. **冲突前置 0-LLM 硬拦截**：当未声明 `cohort` 且 `RuleRetrievalResult.hasVersionConflict()` 为真时，直接跳过大模型构造符合 `schemaVersion=3` 合同的 `WAITING_USER` 快照（绑定至少 2 条 `EvidenceRole.CONFLICT` 证据与 `IssueKind.CONFLICT`）；
4. **混合槽位分支澄清与低相关快速拒答**：若 Top-1 重排分 `< 0.18`（或双路全空）直接进入 `COVERAGE=NONE` 快速拒答（0 LLM）；否则仅当核心窗口 Top-4 片段围绕缺失维度出现实际条款分叉（如 `公共选修课` vs `专业选修课/必修课`、`旷考` vs `缓考/补考`）才触发 `WAITING_USER`。

## 4. Rejected Rationale

- **为什么否决“全靠 LLM 判断澄清 + 复用首轮检索”**：多轮真实公网评测表明，如果不经前置 `VersionConflict` 拦截与强制 `RE_RETRIEVE`，LLM 面对多版本并行条文倾向于“折中并列作答”或因首轮 Top-K 已被高分条款挤占而拿不到澄清分支的目标原文；同时每次追问多付 ~1,000+ Token 与 ~3.5s 延迟。
- **为什么否决纯静态关键字追问树**：静态规则无法区分“条款本身不分课程类型（如第二十三条旷考零分）”与“条款实际产生分叉（如第十八条公选不重修 vs 专选可重修）”，必然带来大量过度追问（Over-clarification）。

## 5. Revisit Trigger

当满足任一条件时重新评估澄清路由与阈值策略：

1. 新增校规文档出现除了当前 4 个标准槽位（`cohort`/`courseType`/`educationLevel`/`assessmentStatus`）之外的高频前提维度（如“转专业类别/休学原因/辅修学位”）导致澄清召回漏斗下降（`clarification_routing_accuracy < 0.90`）时，在 `HybridSlotGapAnalyzer` 中扩展标准槽位并校验前端展示词表；
2. 模型稳定性测试 `Pass^3` 在澄清多轮任务上的非零抖动扩大（当前 20 核心题中 `G02` 出现 1 次第 3 轮波动导致 `missing_condition_clarification` 子集 `Pass^3=0.7500`，全集 `Pass^3=0.9500`）时，优先收紧澄清后检索词重写或评估更高稳定性的推理模型档位；
3. 当完整 339 页 2025 版学生手册入库后，须重测 `abstainRerankThreshold=0.18` 与 Top-4 分叉窗口在更大语料上的 `over_clarification_rate`。

## 6. Evidence Links

- 在线 38 题分层黄金集实证包（含修复前发现 `G02`/`G09` 缺陷与修复后复测全通过实录：澄清分流准确率 `1.0000`、`over_clarification_rate=0.0000`、`pre_llm_conflict_interception_rate=1.0000`、`re_retrieve_execution_rate=1.0000`、`Pass@1=1.0000`、`Pass^3=0.9500`）：
  [`metrics.json`](../evidence/pr03-online-eval/metrics.json)、[`cases.json`](../evidence/pr03-online-eval/cases.json)、[`report.md`](../evidence/pr03-online-eval/report.md)、[`regression_diff.json`](../evidence/pr03-online-eval/regression_diff.json)
- 离线状态机与对抗单元测试（7/7 通过 + H2 V24 + JS v3 5/5 契约通过）：
  [`HybridOnlineRuleAgentPipelineTest.java`](../../../knowledge/src/test/java/com/zhku/knowledge/ruleagent/HybridOnlineRuleAgentPipelineTest.java)
- 一键复现命令：
  ```bash
  # 离线状态机与前置拦截/RE_RETRIEVE/槽位分叉单元测试
  ./mvnw -pl knowledge -Dmaven.repo.local=/mnt/c/Users/nangua/.m2/repository -o test \
    -Dtest=HybridOnlineRuleAgentPipelineTest,RuleAgentTaskStoreTest

  # 在线 PG16 + 百炼三模型黄金集全量闭环评测（需临时 PG16 容器与环境变量 DASHSCOPE_API_KEY）
  DASHSCOPE_API_KEY="$YOUR_KEY" ZHKU_DB_PASSWORD="$TEMP_PW" ./mvnw -pl knowledge \
    -Dmaven.repo.local=/mnt/c/Users/nangua/.m2/repository -o test \
    -Dzhku.online.eval=true -Dzhku.ablation.writeLedger=true \
    -Dzhku.db.url=jdbc:postgresql://127.0.0.1:55442/zhkuagent_rulecheck_e2e \
    -Dtest=RuleAgentOnlineGoldenEvalTempDbTest
  ```
