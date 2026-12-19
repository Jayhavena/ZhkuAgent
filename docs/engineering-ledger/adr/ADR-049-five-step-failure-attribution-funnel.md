# ADR-049 评测工作台“错在哪一步”五步归因漏斗（T6）

## Context & Constraints

原有 [`eval_metrics.py`](../../../tools/offline-deepseek-batch/review_ui/eval_metrics.py) 仅通过 `_cause()` 给单条失败用例打上自由中文线索（如 `召回缺失`、`重排遗漏`、`回答生成`），缺少统一的五步结构化归因聚合、前端漏斗图可视化及 Markdown 报告摘要，导致批量评测与四组对照后难以一眼定位最大失败来源。

硬约束：
1. 保持既有 `row["cause"]` 输出语义不变（兼容现有单测）；
2. 将基础设施超时/崩溃与 `VERIFIER_REJECTED` 业务核验拦截严格分开，前者不混入五步失败分母；
3. 导出报告与前端漏斗表严禁泄漏题面原文、回答正文或评审备注；
4. 不改动 `knowledge/src/` 与 `agent/frontend/`，完全离线可验证（`onlineApiCalls=0`）。

## Options Considered

| 方案 | 收益 | 代价 / 风险 |
| --- | --- | --- |
| 方案 1：保留现有自由文本 `_cause()`，仅在前端按中文字符串分组 | 改动极小 | 无法识别技能/工具错选、条件继承错误与 `VERIFIER_REJECTED` 拦截，且前后端紧耦合文案 |
| **方案 2（采用）：在 `eval_metrics.py` 新增互斥五步 `FUNNEL_STEPS` 与 `failure_funnel()`，透传至 `summarize()`、`eval_experiment.measure()`、`export_report()` 及 Vue 工作台** | 口径唯一可测、支持筛选与导出且严守隐私红线，不破坏旧 `cause` 断言 | 历史聚合文件（如 P8 `cases.json`）缺原始 `retrieved` 列表，回放时需声明 Top-8 投影边界 |
| 方案 3：调用在线 LLM 对每条失败用例做归因分类 | 能处理复杂自然语言失败原因 | 引入额外 Token 成本、模型波动与外发风险，且无法确定性复现 |

## Decision

采用**方案 2**：

1. 在 [`eval_metrics.py`](../../../tools/offline-deepseek-batch/review_ui/eval_metrics.py) 定义 `FUNNEL_STEPS`（`RETRIEVAL_MISS` / `RERANK_OR_CUTOFF_DROP` / `SKILL_OR_TOOL_ERROR` / `CONDITION_OR_CLARIFICATION` / `GENERATION_OR_VERIFICATION`），实现互斥的首因分类函数 `_funnel_step()` 与聚合函数 `failure_funnel()`，写入 `grade()["funnelStep"]` 与 `summarize()["funnel"]`；保留基础设施超时/崩溃于 `unattributedErrors`。
2. 在 [`eval_experiment.py`](../../../tools/offline-deepseek-batch/review_ui/eval_experiment.py) 的 `measure()` 增加各组五步计数字典 `funnel`。
3. 在 [`eval_server.py`](../../../tools/offline-deepseek-batch/review_ui/eval_server.py) 的 `export_report()` 新增 `## 五步归因漏斗` 汇总表与逐题 `归因阶段` 列（仅含脱敏 `caseId`）。
4. 在评测工作台前端（[`model.js`](../../../tools/offline-deepseek-batch/review_ui/dashboard/src/model.js)、[`Summary.vue`](../../../tools/offline-deepseek-batch/review_ui/dashboard/src/Summary.vue)、[`RunDetail.vue`](../../../tools/offline-deepseek-batch/review_ui/dashboard/src/RunDetail.vue)）增加横向柱状漏斗图、点击跳转明细表与归因阶段筛选器。

## Rejected Rationale

- **拒绝方案 1（纯前端文案分组）**：缺少工具规划与条件/澄清维度，且容易因文案微调导致统计静默归零。
- **拒绝方案 3（在线 LLM 归因）**：工程定位漏斗应优先利用结构化检索/工具/条件/核验遥测做到 100% 确定性可复现，零成本运行。

## Revisit Trigger

1. 若后续 P8/线上运行导出完整 `retrieved` 列表及 `expectedSkill`/`expectedTools`，即可在历史回放中进一步拆分 `RETRIEVAL_MISS` 与 `RERANK_OR_CUTOFF_DROP` 以及显式 `SKILL_OR_TOOL_ERROR`。
2. 若需对 `GENERATION_OR_VERIFICATION`（目前在 P8 回放中占比最大：`33–43/arm`）做细化子桶（漏但书 vs 极性反转 vs 核验正则误杀），可在保留五步主干前提下增加二级子分类。

## Evidence Links

- [五步归因漏斗实证报告](../evidence/five-step-failure-attribution-funnel/report.md)
- [聚合指标](../evidence/five-step-failure-attribution-funnel/metrics.json)
- [演示与 P8 脱敏回放明细](../evidence/five-step-failure-attribution-funnel/cases.json)
