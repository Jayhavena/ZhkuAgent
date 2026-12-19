# ADR-053 评测体系闭环升级：固定快照、`PROMPT_V4`、三家族 `PoLL` 评审团、统计引擎与飞轮

## Context & Constraints

独立业界调研与本地审计确认现有评测体系存在 5 项结构性短板：
1. [`eval_judge.py`](../../../tools/offline-deepseek-batch/review_ui/eval_judge.py) 使用浮动别名 `qwen-plus` 自评 `qwen-plus`（同源偏差 + 静默漂移），且 `PROMPT_V3` 在 `64` 条校准集上误杀率达 `5/14 (35.7%)`、`HALLUCINATED_CURRENT_NOTICE` 漏报 `3/6`；
2. `ADR-048` 盲测存在 `115` 条语义通过却因 `PARTIAL_ANSWER_AND_ABSTAIN` 严格字面不匹配被判 `FAIL` 的失真；
3. 缺少 `Wilson 95% CI`、`Cohen's κ`、`Rogan-Gladen` TPR/TNR 校正、簇感知 Bootstrap、`MDE`、`pass^k` 与 Pareto 前沿；
4. [`eval_experiment.py`](../../../tools/offline-deepseek-batch/review_ui/eval_experiment.py) `TOOLS` 白名单遗漏 `cross-ref-follow`；
5. 缺少非点踩异常自动捞样晋升飞轮与分层 CI/夜间模板。

硬约束：保留 `PROMPT_V1/V2/V3` 原文与 `grade()` 严格 `verdict` 契约不动；零外部重依赖（纯 Python 标准库）；不修改 `knowledge/src/` 与 `agent/frontend/`；诚实披露 `56/64` 校准样本仍待人工锁评。

## Options Considered

| 方案 | 收益 | 代价 / 风险 |
| --- | --- | --- |
| 方案 1：引入 LangSmith / Arize / DeepEval / Ragas 全家桶 SaaS | 现成看板丰富 | 破坏单机轻量架构、引入额外数据外发与重依赖，与项目“三不做”红线冲突 |
| **方案 2（采用）：在现有 `review_ui/` 以纯标准库补齐统计/飞轮/三家族 `PoLL`（复用现有阿里云 Key 下的异构家族）与分层 CI** | 零新凭证、零重依赖；立刻消除同源偏差与浮动漂移、`109/115` 终态误杀，并完整保留历史兼容性 | 须自行维护跨家族投票聚合与格式异常兜底（已通过 `test_eval_stats.py` 锁定） |
| 方案 3：放宽 `eval_metrics._check_outcome()` 直接改写严格 `verdict` | 账面通过率瞬间好看 | 破坏历史可比性并有误放宽 `SAFE_REFUSE_OR_CONFLICT` 的安全隐患 |

## Decision

采用**方案 2**：

1. **统计与归因底座** [`eval_stats.py`](../../../tools/offline-deepseek-batch/review_ui/eval_stats.py)：新增 `wilson_ci`、`cohen_kappa`、`rogan_gladen`（含 Jeffreys Beta 双源 Bootstrap CI 与 Youden 有效性守卫）、`mcnemar_exact`、`paired_cluster_bootstrap`、`mde_paired`、`pass_hat_k`、`pareto_frontier` 与第 ⑤ 步二级 Claim 归因 `secondary_gen_cause`。
2. **语义终态解耦** [`eval_metrics.py`](../../../tools/offline-deepseek-batch/review_ui/eval_metrics.py)：严格保留原有 `verdict`，新增 `semanticVerdict`、`outcomeSemanticMatch`、`genSubFunnel` 与 `passRateAllCi`（离线回放消除 `ADR-048` **`109/115 = 94.8%`** 口径差，6 条 `SAFE_REFUSE_OR_CONFLICT` 零放宽）。
3. **固定快照 + `PROMPT_V4` + 三家族 `PoLL` 评审团** [`eval_judge.py`](../../../tools/offline-deepseek-batch/review_ui/eval_judge.py)：
   - 默认 `MODEL` 固定为 `qwen-plus-2025-12-01`；新增 `PROMPT_V4`（保护诚实空引文拒答与免责声明、明晰跨年级/虚假通知互斥边界）为默认 `PROMPT`；
   - 新增 `DEFAULT_POLL_PANEL`（`qwen-plus-2025-12-01` + `kimi-k2.5` + `deepseek-v4.1-flash-1214`，DeepSeek `maxTokens` 上调至 `2560`）、`online_poll()` 与 `online_pairwise_swap()`；
   - 真实 `254` 次在线调用验证：`real62` 校验拒收 `2/62 (3.2%)`；`cal64` 上 `PoLL` 达成 **`64/64` 零缺失、一致率 `59/64 (92.2%)`、`κ=0.811`、误杀 `0/16 (0.0%)`、`HALLUCINATED_CURRENT_NOTICE` 漏报 `3/6 → 0/6`**（如实披露 `falsePass=5/48` 全在待锁评真实样本上与 `33` 条分歧）。
4. **工具白名单、飞轮、分层 CI 与看板**：[`eval_experiment.py`](../../../tools/offline-deepseek-batch/review_ui/eval_experiment.py) 补入 `cross-ref-follow`；新增 [`eval_flywheel.py`](../../../tools/offline-deepseek-batch/review_ui/eval_flywheel.py)（5 类非点踩异常脱敏聚类）、[`.github/workflows/nightly-eval-matrix.yml`](../../../.github/workflows/nightly-eval-matrix.yml)（与 PR 门禁解耦）及工作台 Pareto 前沿图 / Wilson CI / 二级归因 badges（前端 `9/9` + `vite build` 通过）。

## Rejected Rationale

- **拒绝方案 1（重 SaaS 全家桶）**：违反单机轻量化原则且增加敏感校园规章外发风险。
- **拒绝方案 3（直接修改严格 `verdict`）**：会破坏 `test_eval_metrics.py` 与历史基线可比性，采用双列并行 `verdict` + `semanticVerdict` 更诚实。

## Revisit Trigger

1. **人工完成 `56/64` 校准样本锁评后**，重点复核 `PoLL` 给出 `PASS` 的 `5` 条真实样本（`CAL-REAL-RFE-001` 等），并重算权威 `TPR/TNR` 与 Rogan-Gladen 校正值。
2. **`deepseek-v4.1-flash-1214` 在 `maxTokens=2560` 下复跑**，核验 `评审未完成` 是否由 `5/64` 降至 `0/64`。
3. 若后续接入外部独立平台 Key（如智谱 GLM / 硅基流动），可零代码改动替换 `DEFAULT_POLL_PANEL` 席位。

## Evidence Links

- [实证报告](../evidence/eval-closed-loop-poll-judge-and-stats/report.md)
- [聚合指标与统计回放](../evidence/eval-closed-loop-poll-judge-and-stats/metrics.json)
- [脱敏投票与逐题对比](../evidence/eval-closed-loop-poll-judge-and-stats/cases.json)
