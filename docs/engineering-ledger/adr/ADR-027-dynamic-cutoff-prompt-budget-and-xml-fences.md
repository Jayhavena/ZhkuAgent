# ADR-027 动态重排与 RRF 截尾、U 形证据排布、Prompt Token 账本与 XML 注入围栏

## 1. Context & Constraints

- **业务目标**：在全量 1,281 切片（`topK=8`）混合检索与多轮结构化重写场景下，消除无意义弱尾噪声、缓解长上下文“中间丢失”（Lost-in-the-Middle）注意力衰减、防止多轮历史/多段证据静默超窗截断，并隔离用户输入与检索原文中的 Prompt 注入载荷。
- **问题证据**：
  1. 原在线管线在通过 `abstainRerankThreshold=0.75` 与 `minPassageRerankScore=0.30` 后仍将全部 `P1..P8` 喂给大模型，无论高分领跑者（如 `0.92`）与弱尾（如 `0.34`）差距多大；而在重排降级回 RRF 时未做相对地板与条数上限裁剪。
  2. 证据直接按 `P1..Pn` 线性拼接，次强或关键对照条款（如 `P2`）落在中间注意力低谷；且 `EvidenceContextPacker` 只裁剪 `spans` 字符数，未对 `system + query + history + evidence + verification_feedback` 总输入与模型 `max_tokens` 输出预留建立统一 token 账本。
  3. 用户问题、已确认条件、历史轮次、重写反馈及检索原文未用 XML 边界标签转义分隔，易受 `</student_question>` 或规则正文中的 `<`、`>`、`&` 符号干扰；诊断预览还可能泄露超预算或被淘汰段落信息。
- **硬约束**：
  - 不新增 Redis/Caffeine/MQ、不做在线 NLI、不新增数据库迁移表/列，继续复用 `V1`–`V31` 与 `task_audit_events.detail_json`；
  - 严禁削弱 `ADR-013`（`0.75 / 0.30`）、`ADR-016`（`P1-S1` UTF-16 句段坐标与零修改正文回填）及 `RuleAgentContract` `schemaVersion=3` 契约；
  - U 形重排与 XML 转义只作用于展示/模型请求副本，`RulePassage.content()` 与 `PassageSpanIndexer.Span` UTF-16 区间保持原样；保留运行期系统属性/Spring 配置回退能力。

## 2. Options Considered

| 候选方案 | 效果与能力 | 资源、延迟与契约影响 | 运维复杂度与可逆性 |
| --- | --- | --- | --- |
| **方案 A（弃选）**：继续固定 `minPassageRerankScore=0.30` + 线性拼接 + 超窗时按字符硬截断 `userPrompt` 末尾 | 实现简单，但不随 `top1` 动态收紧弱尾，RRF 降级无裁剪；硬截字符串会破坏 `[Pn-Sm]` 与句子语义边界，导致引文核验必败或错答 | 零新类，但长 Prompt 下输出 `max_tokens` 空间无保障且 Fail-Safe 可能发布被丢弃段落 | 低开发量但线上退化与注入风险高 |
| **方案 B（弃选）**：引入外部 tokenizer 服务并在进 Prompt 前直接改写 `RulePassage.content()` 做 XML 转义或重编号 `P1..Pn` | 可获得严格供应商精确 BPE 计数，但需外部网络/JNI 依赖；改写原文或重编号 `Pn` 会破坏 UTF-16 偏移与审计排名对齐 | 破坏 `DeterministicCitationVerifier` 字节对照与 `top_k_candidates` 排名一致性 | 耦合度高、排障困难 |
| **方案 C（选型）**：动态双模式截尾（Rerank Dropoff `0.39` + RRF Fallback `0.50`/上限 `8`，1-ULP 容差）+ 澄清前保留 RRF 冲突窗口 + Lost-in-the-Middle 仅重排展示顺序 + 统一单位 `PromptTokenBudget` 账本 + XML 数据围栏转义与属性全绑定 | 1) 高相关性时收紧弱尾并兼容 `0.75/0.30`（`0.75*0.39=0.2925`）；2) RRF `cap` 不截断版本冲突检测与支持证据；3) `P1,P3,P5..P4,P2` U 形排布保留 `[Pn-Sm]` 原标签；4) 未舍入 1/4 token 单位精确累加（先淘汰最早历史再淘汰最弱尾段，保留 `P1`，超限 `PROMPT_BUDGET_EXCEEDED` 且 `reservedOutputTokens >= chatClient.maxOutputTokens()`）；5) XML 转义零改原文与 UTF-16 坐标，Fail-Safe 仅公布保留段落且阻塞重写不覆盖首轮已发送审计 | 零新 DB 迁移；零额外网络 I/O；HTTP 配置与 `RuleAgentTraceInspectCli` 全量绑定 5 个 Step 4 属性，设 `0` 可复现旧候选集 | 高可逆：每个开关均支持属性/环境覆盖；`EvidencePromptAssembler` 与 `PromptTokenBudget` 纯内存无状态 |

## 3. Decision

采用 **方案 C**：

1. **动态重排截尾与 RRF 回退截尾（[HybridOnlinePipelineConfig.java](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridOnlinePipelineConfig.java)、[HybridOnlineRuleAgentPipeline.java](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridOnlineRuleAgentPipeline.java)）**：
   - 新增 `rerankRelativeDropRatio=0.39`、`rrfFallbackRelativeFloor=0.50` 与 `rrfFallbackMaxPassages=8`；采用 `score >= Math.nextDown(topScore * ratio)` 容忍浮点 1-ULP 舍入误差（保障 `0.80 * 0.39 = 0.312`、`0.75 * 0.40 = 0.30` 平手不误杀）。
   - RRF 路径在 `cutPassages` 中区分 `conflictWindow`（分数地板后、条数上限前）与 `kept`（条数上限后）：主检索与补充检索均在冲突澄清门控（`tryBuildConflictWaitingOutcome`）后再应用条数上限，避免 `cap=1` 误吞同族异年级对照条款。
   - 当相对截尾/绝对下限删减候选时自动重算版本冲突；审计记录 `cutoff_mode`、`passages_before_cutoff`、`passages_after_cutoff`、`dropped_by_cutoff_count` 及 `supplementary_cutoffs`。
2. **统一单位 Prompt 预算账本与输出预留护栏（[PromptTokenBudget.java](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/PromptTokenBudget.java)、[RuleChatClient.java](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleChatClient.java)、[DashScopeHttpRuleChatClient.java](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/DashScopeHttpRuleChatClient.java)）**：
   - 默认 `maxTotalPromptTokens=12000`、`reservedOutputTokens=1500`；`HybridOnlineRuleAgentPipeline` 构造期校验当 `chatClient.maxOutputTokens() > 0`（如 `DashScopeHttpRuleChatClient` 返回 `config.maxTokens()=1200`）时，禁止 `reservedOutputTokens < maxOutputTokens()`。
   - 按 UTF-16 码点计算 1/4 token 单位（ASCII 字母数字空白 `+1`、ASCII 标点与 BMP 非 ASCII `+4`、增补平面如 `𠮷` `+8`），通过 `fitUnits(...)` 先按单条消息合计再向上取整，消除多区块分别取整带来的临界超限漂移。
   - 超限时先逐轮淘汰最早整轮历史（历史全部淘汰后扣减 `<conversation_history>` 围栏），再逐段淘汰最弱尾部证据（保留 `P1`，绝不半截截断正文或句段）；固定输入与 `P1` 仍超限时触发 `PROMPT_BUDGET_EXCEEDED` Fail-Safe（生成调用 `0` 次），且所有生成后 Fail-Safe / 核验失败兜底路径仅公布当前 Prompt 实际保留的段落（`postAssemblyFailSafePassages`）。
   - 记录逐轮账本 `prompt_budget_rounds`；重写轮超限阻塞时不覆盖首轮已实际提交的 `context_chars` 与 `evidence_prompt_order`。
3. **U 形排布、XML 围栏与全入口配置绑定（[EvidencePromptAssembler.java](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/EvidencePromptAssembler.java)、[RuleAgentOnlineHttpConfiguration.java](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/web/RuleAgentOnlineHttpConfiguration.java)、[RuleAgentTraceInspectCli.java](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentTraceInspectCli.java)、[RuleAgentTraceInspection.java](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentTraceInspection.java)）**：
   - `reorderLostInTheMiddle` 将保留段落重排为 `[P1, P3, P5, ..., P4, P2]`（`P1`/`P2` 分居首尾），同时保持 `labeledPassages`、`spans`、`Pn-Sm` ID 与原文 UTF-16 偏移完全不变。
   - `systemPrompt` 增加数据围栏指令，`userPrompt` 对 `<student_question>`、`<declared_conditions>`、`<conversation_history>`、`<rule_evidence>` 与 `<verification_feedback>` 内部文本执行 XML 字符转义（`&`、`<`、`>`），核验与引文回填仍读未转义原文。
   - HTTP 在线装配与 `RuleAgentTraceInspectCli.resolvePipelineConfig` 统一绑定 5 个 Step 4 属性；`RuleAgentTraceInspection` 仅检索预览输出 `prompt_budget_estimated_tokens` 与 `prompt_budget_over_limit`。

## 4. Rejected Rationale

- 方案 A/B 分别存在“破坏句段核验或漏截 RRF/强差弱尾”及“引入外部 tokenizer 依赖或污染 UTF-16 坐标”的缺陷，已否决。
- **Independent Review 8 项全部采纳**：本轮 Codex 独立静态审查提出的 8 项意见（#1 RRF `cap` 截断冲突窗口、#2 Fail-Safe 公布已淘汰段落、#3 `reservedOutputTokens` 与客户端 `max_tokens` 一致性校验、#4 HTTP/CLI 未绑定相对截尾等 5 个新属性导致无法按开关回退、#5 双精度乘法 1-ULP 误杀平手分数、#6 逐块取整与整条消息估分差 1 token、#7 被拦截重写覆盖首轮审计及 `retrieval-only` 漏印超限标志、#8 RRF 地板/上限与增补字符非零 UTF-16 跨度测试加强）全部具备具体复现路径并已在提交前修复及补充回归单测。

## 5. Revisit Trigger

- 当线上引入真正的流式生成或切换更大上下文窗口模型（需针对 `qwen-plus` 实际返回 `prompt_tokens` 重校准 1/4 token 系数或调整 `12,000 / 1,500` 默认配额），或需要启用多轮真实 `conversation_history` 注入时，再开启专项校准与 ADR 复议。

## 6. Evidence Links

- 实证指标与用例：[metrics.json](../evidence/step4-cutoff-budget-and-xml-fences/metrics.json) · [cases.json](../evidence/step4-cutoff-budget-and-xml-fences/cases.json) · [report.md](../evidence/step4-cutoff-budget-and-xml-fences/report.md)
- 复现命令：
  - `mvn -B -pl knowledge -am -Dtest=EvidencePromptAssemblerAndBudgetTest,RuleAgentCutoffAndPromptHardeningTest,HybridOnlineRuleAgentPipelineTest,RuleAgentBudgetedRetrievalAndPackingTest,RuleAgentTraceInspectCliTest,RuleAgentReviewPayloadBudgetTest,RuleAgentOnlineFactoryTest -Dsurefire.failIfNoSpecifiedTests=false test`
  - `rm -rf agent-runtime/target/surefire-reports knowledge/target/surefire-reports && mvn -B -pl knowledge -am test`
  - `python3 knowledge/scripts/verify_core_regression.py --reports knowledge/target/surefire-reports`
  - `python3 knowledge/scripts/verify_offline_gate.py --agent-runtime-reports agent-runtime/target/surefire-reports --knowledge-reports knowledge/target/surefire-reports --min-agent-runtime 42 --min-knowledge 1700`
