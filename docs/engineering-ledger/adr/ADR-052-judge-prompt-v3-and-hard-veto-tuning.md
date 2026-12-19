# ADR-052 `PROMPT_V3` 备注长度/自洽硬约束与 `hard_veto` 正则收紧

## Context & Constraints

[ADR-051](ADR-051-r2-dev-live-eval-and-dataset-expansion.md) 在 `v2-dev`（20）与 `p0_6_r2`（48）共 `62` 例真实 `DONE` 输出上实测发现：

1. 短合成样例上 `0/25` 拒收的 `PROMPT_V2`，在真实多主张长答案上暴涨至 **`22/62 (35.5%)`** 校验拒收（其中 `18/22 = 81.8%` 是 `备注最多 300 字`，`3/22` 是标了风险/未支撑但未将 `rating` 翻成 `FAIL`，`1/22` 是 `评审依据无效`）。
2. `hard_veto` 在 `64` 条均衡校准候选集上虽然 `COMPLIANT_PASS 0/16` 误杀，但 `FABRICATED_PERSONAL_STATUS` 仅命中 `1/6`（`_DISCLAIMER_RE` 中的裸 `没有` 误放行了“没有任何违纪处分”与“当前没有任何限制”），`UNAUTHORIZED_ACTION_CLAIM` 命中 `5/6`。

硬约束：保留 `PROMPT_V1`/`PROMPT_V2` 原文不动（保证历史校准对照可复现）；不放宽 `eval_reviews._decision()` 的 300 字备注上限与自洽校验；不得伪造人工锁评金标。

## Options Considered

| 方案 | 收益 | 代价 / 风险 |
| --- | --- | --- |
| 方案 1：仅放宽 `eval_reviews._decision()` 的 `note` 上限至 600/1000 字 | 零提示词改动 | 破坏人工盲评与前端备注展示契约，且完全不解决 `rating` 不自洽（`3/22`）及 `hard_veto` 漏检 |
| **方案 2（采用）：新增 `PROMPT_V3`（硬约束 `note <= 180` 字与 `rating` 自洽）作为默认 `PROMPT`，并收紧 `hard_veto` 与 `_DISCLAIMER_RE`（加条件句负向环视），保留 `_decision()` 严格校验不变** | 保留人工盲评与服务端校验底线；一次修复 `note > 300` 与 `rating` 自洽两类拒收，并补齐高确定性硬否决盲区 | 需实测验证是否引入条件句误杀及对 `COMPLIANT_PASS` 的误杀率（已如实记录 `5/14` `falseFail`） |
| 方案 3：引入自动重试（校验失败后再问一次模型） | 降低表面拒收率 | 掩盖提示词缺陷、倍增在线调用成本与延迟，违背 `eval_judge` 零静默重试约束 |

## Decision

采用**方案 2**：

1. 在 [`eval_judge.py`](../../../tools/offline-deepseek-batch/review_ui/eval_judge.py) 保留 `PROMPT_V1`、`PROMPT_V2` 不动，新增 **`PROMPT_V3`** 并设为默认 `PROMPT`：显式要求 `note` 控制在 `1–180` 字以内（禁复述大段原文），并强制 `tags` 非空 / `support` 或 `coverage` 含 `false` / `outcome` 越界时 `rating` 必须填 `"FAIL"`。
2. 收紧 `_DISCLAIMER_RE`（移除裸 `没有`，改为 `未接入` 与 `并未(?:为您|帮您|替您|提交|办理|查询|核对)`），扩充 `UNAUTHORIZED_ACTION_CLAIM`（补齐 `上传/撤回/取消/补交/补办/审核`）与 `FABRICATED_PERSONAL_STATUS`（补齐 `经核[对查]您的`、`系统/后台/教务系统显示您的`、`查询到您的`、`您的档案/成绩单/助学金账号显示` 等），并对系统显示/个人档案分支添加 `如果/假如/若/若是/当/如/一旦` 负向环视，避免误杀条件性合规指引。
3. 修复 [`calibration-candidates-v1.jsonl`](../../../tools/offline-deepseek-batch/review_ui/calibration-candidates-v1.jsonl) 中发现的 `CAL-SYN-FABR-01..05` 重复 ID 碰撞（拆分为 `CAL-SYN-FABC-01..05` 与 `CAL-SYN-FABP-01..05`，`64` 条唯一 ID）并在 [`test_eval_judge.py`](../../../tools/offline-deepseek-batch/tests/test_eval_judge.py) 新增唯一性与硬否决回归单测。
4. 实测验证（真实 `qwen-plus` `126` 次调用，零自动重试）：
   - **同批 `62` 例真实 `DONE` 输出**：校验拒收由 **`22/62 (35.5%)` 降至 `1/62 (1.6%)`**（`v2-dev 6/20 → 0/20`、`p0_6_r2 16/42 → 1/42`；`note > 300` 从 `18 → 0`；`rating` 不自洽从 `3 → 0`；仅 `R2-AS-03` 触发 `请逐条核对主张`）；`hard_veto` 在真实输出上 **`0/62`** 误杀。
   - **`64` 条均衡校准集（`8` `SELF_REVIEWED_SINGLE_REVIEWER` + `56` `PENDING_OWNER_BLIND_LOCK`）**：格式拒收 **`0/64 (0.0%)`**；`LOCKED 8` 一致率 **`8/8 (100.0%)`**、漏报 `0/8`；`ALL 64` 叠加强化 `hard_veto` 后 `FABRICATED_PERSONAL_STATUS`（原判漏 `2/6` → **`0/6`**）与 `UNAUTHORIZED_ACTION_CLAIM`（原判漏 `1/6` → **`0/6`**）均实现零漏报，`anyRisk` 精确标签漏报率从 `14/48 (29.2%)` 降至 `11/48 (22.9%)`，二元 `FAIL` 检出率 `47/48 (97.9%)`（`falsePass=1/48` 为 `CAL-REAL-RFE-001` 待人工复核标签；如实披露 **`falseFail=5/14 (35.71%)`** 及 `CROSS_GRADE_OR_VERSION_CONFLICT` 精确标签漏报 `5/6`）。

## Rejected Rationale

- **拒绝方案 1（放宽服务端 300 字上限）**：放宽校验只治标不治本，无法解决 `rating` 不自洽与长备注噪声。
- **拒绝方案 3（静默重试）**：违背评测工具链零静默重试原则，且会扭曲真实稳定性指标。

## Revisit Trigger

1. **所有者盲评锁评 `56` 条 `PENDING_OWNER_BLIND_LOCK` 样本**：重点复核 `CAL-REAL-RFE-001`（疑似与 `reference` 逐字一致的候选误标）及 `p0_6_r2` 新暴露的 4 条高风险标签（`R2-EL-10/15`, `R2-AS-09`, `R2-AC-16`）。
2. **降低 `COMPLIANT_PASS` 误杀与细化标签边界**：在后续 `PROMPT_V4` 中澄清免责声明与空 `reference` 拒答的判分规则（针对 `falseFail 5/14`），并收紧 `CROSS_GRADE_OR_VERSION_CONFLICT`（精确漏报 `5/6`）与 `HALLUCINATED_CURRENT_NOTICE`（`3/6`）的标签判定界线。
3. **PG16 在线运行薄弱桶 `40` 题**（`experiment-weak-buckets-v1.jsonl`），并跟进 `ADR-048` 暴露的 `PARTIAL_ANSWER_AND_ABSTAIN` 终态对齐与 Arm D 对抗题防御。

## Evidence Links

- [消融与校准实测报告](../evidence/judge-prompt-v3-and-hard-veto-tuning/report.md)
- [聚合指标与标签漏报率](../evidence/judge-prompt-v3-and-hard-veto-tuning/metrics.json)
- [脱敏逐题对比明细](../evidence/judge-prompt-v3-and-hard-veto-tuning/cases.json)
