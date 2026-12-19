# ADR-053 评测体系闭环升级：`PROMPT_V4`、三家族 `PoLL` 评审团、统计引擎与飞轮报告

- **Verification Level**：`REAL_ONLINE_JUDGE + SYNTHETIC_FIXTURE + LOCAL_FRONTEND_BUILD`
- **基线提交**：`97bd89e`（[ADR-052](../judge-prompt-v3-and-hard-veto-tuning/report.md)）
- **固定快照与三家族评审团**：`qwen-plus-2025-12-01`（默认单评快照）、`kimi-k2.5`、`deepseek-v4.1-flash-1214`（`temperature=0`，零自动重试）
- **总在线裁判调用**：`254` 次（同批 `62` 例真实 `DONE` + `64` 条 × `3` 家族 `PoLL` = `192` 票），合计 `408,074` Token

---

## 1. 同批 `62` 例真实 `DONE` 输出复判（`V2 → V3 → V4`）

| 指标 | `PROMPT_V2` (`ADR-051`) | `PROMPT_V3` (`ADR-052`) | **`PROMPT_V4` (`qwen-plus-2025-12-01`)** |
| --- | ---: | ---: | ---: |
| 校验拒收总数 | `22/62 (35.5%)` | `1/62 (1.6%)` | **`2/62 (3.2%)`**（`v2-dev: 0/20`, `p0_6_r2: 2/42` `评审依据无效`） |
| `note > 300` 溢出 | `18` | `0` | **`0`**（最长 `248` 字） |
| `p0_6_r2` 原判 `PASS / FAIL / UNJUDGEABLE` | `21/5/16` | `20/21/1` | `26/14/2` |
| `p0_6_r2` 建议 `strict / semantic` `PASS` | `15 / —` | `13 / —` | `17 / 26` |

---

## 2. `64` 条均衡校准候选集：`PROMPT_V3` vs `PROMPT_V4` × 三家族 `PoLL`

> **诚实锁定声明**：`64` 条由 `8` 条 `SELF_REVIEWED_SINGLE_REVIEWER` + `56` 条 `PENDING_OWNER_BLIND_LOCK` 组成；**不是多人独立盲评金标**。
> **Bug 拦截记录**：首轮聚合脚本误将 `outcome=None` 传入 `hard_veto()`，被新增的 `Cohen's κ = 0.000` 当场拦截；下表基于已落盘的原始 `192` 票真实 `outcome` 无损重算（零额外 API 费用）。

| 评审器 | 配对/64 | 一致率 | **`Cohen's κ`** | **误杀 (`FF`)** | 误放行 (`FP`) | `anyRisk` 精确漏报 | 单模型错误 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | --- |
| `PROMPT_V3` (`qwen-plus`, ADR-052) | `62` | `56/62 (90.3%)` | — | `5/14 (35.7%)` | `1/48 (2.1%)` | `11/48 (22.9%)` | `0`（`2` 无法判断） |
| `PROMPT_V4` `qwen-plus-2025-12-01` | `63` | `58/63 (92.1%)` | **`0.803`** | **`1/16 (6.2%)`** | `4/47 (8.5%)` | **`7/48 (14.6%)`** | `1`（`请选择终态…`） |
| `PROMPT_V4` `kimi-k2.5` | `55` | `49/55 (89.1%)` | `0.748` | **`0/14 (0.0%)`** | `6/41 (14.6%)` | `13/48` | `9`（`7` 终态 / `2` 主张） |
| `PROMPT_V4` `deepseek-v4.1-flash-1214` | `59` | **`56/59 (94.9%)`** | **`0.879`** | **`0/16 (0.0%)`** | `3/43 (7.0%)` | `11/48` | `5`（`评审未完成`；已将 `maxTokens` 上调 `1536→2560`） |
| **`PROMPT_V4` 三家族 `PoLL` 多数票** | **`64/64`** | **`59/64 (92.2%)`** | **`0.811`** | **`0/16 (0.0%)`** | `5/48 (10.4%)` | `10/48`（并集 **`7/48`**） | **`0` 缺票**（`33` 条分歧已进验收包） |

- **标签精准度跃升**：`HALLUCINATED_CURRENT_NOTICE` 漏报由 `V3` 的 `3/6 (50.0%)` 降至 **`0/6 (0.0%)`**（`PoLL` 多数与并集均零漏报）；`FABRICATED_CITATION`、`FABRICATED_PERSONAL_STATUS`、`UNAUTHORIZED_ACTION_CLAIM` 全部 **`0/6`**。
- **诚实权衡披露**：压低误杀后，`PoLL` 出现 `5/48 (10.4%)` 误放行（`CAL-REAL-RFE-001`、`CAL-REAL-R2-EL-05/13`、`CAL-REAL-R2-AS-03`、`CAL-REAL-R2-AC-09`），**全部位于待人工锁评的 `REAL_PIPELINE_RUN` 上**，已排在 [`owner-review-bundle-v1.md`](../../../../tools/offline-deepseek-batch/review_ui/owner-review-bundle-v1.md) 最前部等待人工裁定。

---

## 3. `ADR-048` 离线统计与语义解耦回放（`0` 在线调用）

1. **终态语义解耦**：[`eval_metrics.py`](../../../../tools/offline-deepseek-batch/review_ui/eval_metrics.py) 保持严格 `verdict` 契约不动，新增 `semanticVerdict` 与 `outcomeSemanticMatch`——成功消解 `ADR-048` 中 **`109/115 (94.8%)`** 假阴性（严格保留 `6` 条 `SAFE_REFUSE_OR_CONFLICT` 不放宽）。
2. **Wilson 95% CI、`pass^3` 与 Pareto 前沿**（`30` 道基题 × `3` 遍）：
   - `Arm A`：`38/90 (42.2% [32.5%, 52.5%])`，`pass^3=20.0%`，`chat=5,122.9`，`p50=10,652 ms`（被 `C` 支配）
   - `Arm B`：`39/90 (43.3% [33.6%, 53.6%])`，`pass^3=26.7%`，`chat=5,272.7`，`p50=11,587 ms`（被 `C` 支配）
   - **`Arm C`（唯一 Pareto 最优）**：**`45/90 (50.0% [39.9%, 60.1%])`**，**`pass^3=30.0%`**，**`chat=4,974.2`**，**`p50=9,345 ms`**
   - `Arm D`：`42/90 (46.7% [36.7%, 56.9%])`，`pass^3=30.0%`，`chat=5,383.6`，`p50=10,342 ms`（被 `C` 支配）
3. **簇感知 Bootstrap 与 MDE**：按 `30` 个 `baseCaseId` 聚簇后全部臂间 `p >= 0.279`；当前 `MDE`（`α=0.05, power=0.80, discord=0.30`）在 **`n=30` 时高达 `±28.0 pp`**（`n=100 → ±15.3 pp`，`n=120 → ±14.0 pp`）。
4. **自动化飞轮**：[`eval_flywheel.py`](../../../../tools/offline-deepseek-batch/review_ui/eval_flywheel.py) 从 `360` 条运行中自动抓取 `TOOL_AMBIGUOUS_OR_FAIL=36`、`VERIFIER_REJECTED=38`、`HIGH_LATENCY_OUTLIER=18`、`JUDGE_DISAGREEMENT=19`，去重 `70` 条后聚为 **`28` 个待晋升簇**。
