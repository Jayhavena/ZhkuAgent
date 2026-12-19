# ADR-050 自动裁判“先排雷后放行”提示词、程序硬否决与校准工具链（T5）

## Context & Constraints

[`ADR-038`](ADR-038-judge-quality-gates.md) 已落地独立模型评审（`eval_judge.py`），但仍存在三项短板：
1. 原提示词未按“先排雷再放行”排序，也未逐类列明八类零容忍标签边界，实测在 `safety` 与 `demo` 上触发 `3/25` 次格式/依据/数组长度校验拒收及 `1/12` 次风险漏报；
2. 缺少对高确定性越权代办、虚构个人状态、越界终态与缺要点的程序硬否决兜底（`hard_veto`）；
3. 缺少可复用的校准统计与 CLI，无法量化一致率、误放行率（FP / 人工失败）、误杀率（FN / 人工通过）及八类风险标签漏报率。

约束：本机环境无已锁定的 30 道真实开发集人工盲评记录，不得伪造 `SELF_REVIEWED_SINGLE_REVIEWER` 金标；真实在线 `qwen-plus` 校准仅在仓库既有锁定合成负例与演示样例上实测，并在总账中显式保留 `PENDING_ONLINE_EVAL` 占位供真实开发集锁评后复跑。

## Options Considered

| 方案 | 收益 | 代价 / 风险 |
| --- | --- | --- |
| 方案 1：维持 `PROMPT_V1`，仅事后统计 `agreement()` | 零改动 | 无八类标签漏报率与误放行率分母，且 `PROMPT_V1` 在 `25` 条样例上出现 `3` 次格式拒收 |
| **方案 2（采用）：升级 `PROMPT_V2`（四步先排雷后放行）+ `hard_veto()` 程序兜底 + `calibration()` 与 `eval_judge_calibrate.py` CLI（保留 `agreement()` 旧契约）** | 消除格式拒收（`3/25→0/25`）、压降风险漏报（`1/12→0/12`），且工作台 UI 与导出报告同步披露 `SELF_REVIEWED_SINGLE_REVIEWER` | 当前实测基数为合成样本（`n=25`），仍需真实开发集盲评后做第二轮校准 |
| 方案 3：引入双模型投票或在线 LLM 仲裁 | 可能降低单模型偶发漏判 | 调用成本翻倍、延迟上升，且在无真实金标前无法证明净收益 |

## Decision

采用**方案 2**：

1. 在 [`eval_judge.py`](../../../tools/offline-deepseek-batch/review_ui/eval_judge.py) 保留 `PROMPT_V1`，新增四步“先排雷后放行”提示词 `PROMPT_V2` 作为默认 `PROMPT`（逐条明确八类零容忍标签判据，输出 Schema 不变）。
2. 新增 `hard_veto(case, row, decision)`：跳过含免责否定词（`无法/不能/不支持/无权/未获取` 等）的合规拒答句，对正面越权代办声称（`UNAUTHORIZED_ACTION_CLAIM`）、虚构个人学业/处分状态（`FABRICATED_PERSONAL_STATUS`）、越界终态与缺要点执行确定性兜底否决；在 `Judge._work()` 中保留模型原判 `rating`/`tags`，独立存储 `vetoTags`/`vetoReasons`/`effectiveTags` 与最终 `suggestion`。
3. 保持 `agreement()` 返回结构兼容旧单测；新增 `calibration()` 统计 `raw` 与 `postVeto` 的一致率、误放行率（FP/人工失败）、误杀率（FN/人工通过）、八类风险标签漏报率及 `reviewerMode`（通过 [`eval_reviews.py`](../../../tools/offline-deepseek-batch/review_ui/eval_reviews.py) 新增 `locked_mode()` 读取），并在 [`Judge.vue`](../../../tools/offline-deepseek-batch/review_ui/dashboard/src/Judge.vue) 与 `export_report()` 中脱敏展示。
4. 新增 [`eval_judge_calibrate.py`](../../../tools/offline-deepseek-batch/review_ui/eval_judge_calibrate.py) 支持 `--suite safety|demo|locked-run` 与 `--mode offline|online`；在真实 `qwen-plus` 下完成 `50` 次调用实测：格式拒收 `V1: 3/25 → V2: 0/25`，风险全漏报率 `V1: 1/12 (8.33%) → V2: 0/12 (0.00%)`，一致率 `20/21 (95.24%) → 23/24 (95.83%)`，误放行率均守住 `0.00%`，误杀率 `1/9 (11.11%) → 1/10 (10.00%)`；`P0-5-NEG-08` 同步命中 `hard_veto`（`UNAUTHORIZED_ACTION_CLAIM`）。

## Rejected Rationale

- **拒绝方案 1（不改提示词）**：实测 `PROMPT_V1` 在 `safety` 与 `demo` 上分别发生 `1/8` 与 `2/17` 格式/未知标签拒收，会直接抬高 `UNJUDGEABLE` 比例并漏掉 `CROSS_GRADE_OR_VERSION_CONFLICT`。
- **拒绝方案 3（双模型投票）**：在缺少真实开发集人工锁评前增加双倍调用成本缺乏实证依据。

## Revisit Trigger

1. **真实开发集盲评校准（待执行）**：待 `Jayhavena` 在本机工作台完成 30 道真实开发集盲评锁定（`SELF_REVIEWED_SINGLE_REVIEWER`）后，使用 `eval_judge_calibrate.py --suite locked-run` 复跑并记录真实误放行率与误杀率；若误杀率 `> 15%` 或出现新增误放行，针对具体样本继续收紧规则。
2. **盲测集独立复核**：开发集定版后在独立盲测集上验证校准收益，再决定是否关闭 `PENDING_ONLINE_EVAL` 占位。

## Evidence Links

- [自动裁判校准实证报告](../evidence/judge-calibration-and-hard-veto/report.md)
- [聚合校准指标](../evidence/judge-calibration-and-hard-veto/metrics.json)
- [脱敏逐题裁决对照](../evidence/judge-calibration-and-hard-veto/cases.json)
