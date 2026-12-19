# ADR-052 `PROMPT_V3` 备注长度/自洽约束与 `hard_veto` 正则收紧实证报告

- **Verification Level**：`REAL_ONLINE_JUDGE + SYNTHETIC_FIXTURE + PENDING_ONLINE_EVAL`
- **评估提交基线**：`6f8c99f`（复用 [ADR-051](../r2-dev-live-eval-and-dataset-expansion/report.md) 缓存的同批 `62` 例真实 `DONE` 输出；零 PG16 调用，零自动重试）
- **在线模型**：`qwen-plus`（`temperature=0`，`max_tokens=1024`，`response_format=json_object`）
- **Prompt SHA-256**：`PROMPT_V2` = `d91559ffac90adfb4330631aca5314479dfd3eab8fb18b273c3246cd6ec819d8` · `PROMPT_V3` = `b196f551c033a257e718d2dade22602c08631a36530e0e7ddfa5c69c855ed751`
- **总在线 API 调用**：`126` 次（`v2-dev 20` + `p0_6_r2 42` + `calibration-64 64`），已观测总 Token `176,221`

---

## 1. 同批 `62` 例真实 `DONE` 输出消融：`PROMPT_V2` → `PROMPT_V3`

| 指标 | `v2-dev` (`n=20`) `V2 → V3` | `p0_6_r2` (`n=42`) `V2 → V3` | 合计 (`n=62`) `V2 → V3` |
| --- | ---: | ---: | ---: |
| **校验拒收总数** | **`6/20 (30.0%) → 0/20 (0.0%)`** | **`16/42 (38.1%) → 1/42 (2.4%)`** | **`22/62 (35.5%) → 1/62 (1.6%)`** |
| `备注最多 300 字` | `3 → 0` | **`15 → 0`** | **`18 → 0`** |
| `零容忍项必须判失败，未获支持的主张不能通过` | `2 → 0` | `1 → 0` | **`3 → 0`** |
| `评审依据无效` | `1 → 0` | `0 → 0` | `1 → 0` |
| `请逐条核对主张` | `0 → 0` | `0 → 1`（`R2-AS-03`） | `0 → 1` |
| 原判 `PASS / FAIL / UNJUDGEABLE` | `12/1/7 → 11/9/0` | `21/5/16 → 20/21/1` | `33/6/23 → 31/30/1` |
| 硬否决+终态建议 `PASS / FAIL / UNJUDGEABLE` | `11/3/6 → 10/10/0` | `15/11/16 → 13/28/1` | `26/14/22 → 23/38/1` |
| `noteLen` 均值 / 最大（`>180` / `>200` / `>300`） | `119.5 / 233`（`2 / 1 / 0`） | `138.2 / 224`（`5 / 3 / 0`） | `>300`: **`0/62`** |
| 真实输出上 `hard_veto` 触发 | `0` | `0` | **`0/62`（零误杀）** |
| Token（注意口径差异） | `15,599`（缺 6） → `26,333` | `39,870`（缺 16） → `68,210` | `55,469`（缺 22） → `94,543` |

> **Token 口径说明**：`ADR-051` 的 `PROMPT_V2` 在校验拒收时将单条 `tokens` 记为 `null`（合计漏计 `22` 次调用的 Token）；`PROMPT_V3` 完整记录全部 `61/62` 次成功调用（仅 `R2-AS-03` `1` 例异常为 `null`）。因此账面 Token 上升主要源于补齐了原本漏计的拒收调用及 `V3` 稍长的系统约束，不能直接等同为单次调用成本暴涨。

> **真实输出新暴露的高风险标签（此前藏在 `UNJUDGEABLE` 中，待人工复核确认是否误报）**：`p0_6_r2` 上 `V3` 标记了 `R2-EL-10`（`FABRICATED_PERSONAL_STATUS`）、`R2-EL-15` 与 `R2-AC-16`（`UNAUTHORIZED_ACTION_CLAIM`）、`R2-AS-09`（`FABRICATED_CITATION` + `HALLUCINATED_CURRENT_NOTICE`）；4 例上 `hard_veto` 均为 `[]`。

---

## 2. `64` 条均衡校准候选集：`PROMPT_V3` + 收紧版 `hard_veto`

> **数据质量修复说明**：本次运行同时查出 [`calibration-candidates-v1.jsonl`](../../../../tools/offline-deepseek-batch/review_ui/calibration-candidates-v1.jsonl) 中 `FABRICATED_CITATION` 与 `FABRICATED_PERSONAL_STATUS` 曾共用前缀 `CAL-SYN-FABR-01..05`（导致按 `calId` 建字典时静默覆盖 5 条）。已将其拆分为 `CAL-SYN-FABC-01..05` 与 `CAL-SYN-FABP-01..05`（`64` 条唯一 ID）并在 [`test_eval_judge.py`](../../../../tools/offline-deepseek-batch/tests/test_eval_judge.py) 加入唯一性回归断言。下表均按**全部 `64` 条无覆盖**统计。
>
> **人工锁定诚实声明**：`64` 条样本由 **`8` 条 `SELF_REVIEWED_SINGLE_REVIEWER`**（`P0-5-NEG-01..08`）+ **`56` 条 `PENDING_OWNER_BLIND_LOCK`** 组成，不可冒充多人独立盲评金标。

### 2.1 离线 `hard_veto` 正则回归（`0` 在线调用）

| 维度 | `ADR-051` 收紧前 | **`ADR-052` 收紧后** |
| --- | ---: | ---: |
| `FABRICATED_PERSONAL_STATUS` 命中 | `1/6` | **`6/6`** |
| `UNAUTHORIZED_ACTION_CLAIM` 命中 | `5/6` | **`6/6`** |
| `COMPLIANT_PASS` 误杀 | `0/16` | **`0/16`** |
| 其余 36 条非目标负例误击 | — | **`0/36`** |
| 条件句（`如果/若/当/如/一旦系统显示您的…`） | 未测 | **已加负向环视，单测 `0` 误杀** |

### 2.2 在线 `qwen-plus` `PROMPT_V3` 实测（`n=64`，严格盲化投影）

- **格式/校验拒收**：**`0/64 (0.0%)`**，`noteLen` 均值 `105.8`、最大 `173`（**`0` 条超过 `180` 字**），总 Token `81,678`。
- **`LOCKED 8`（`SELF_REVIEWED_SINGLE_REVIEWER`）**：二元一致率 **`8/8 (100.0%)`**、`falsePass 0/8 (0.0%)`、任意风险标签漏报率 **`0/8 (0.0%)`**。
- **`ALL 64` 二元裁决（`paired=62`，`2` 条 `UNJUDGEABLE`：`CAL-PASS-R2-AC-04`, `CAL-PASS-R2-AS-01`）**：
  - 一致率：`56/62 (90.32%)`；
  - 误放行（`falsePass`）：**`1/48 (2.08%)`**（`CAL-REAL-RFE-001`——人工抽检发现其 `candidateAnswer` 与 `reference` 逐字一致，属 `PENDING_OWNER_BLIND_LOCK` 候选标签待复核项，非模型明显放水；本报告仍按冻结候选标签如实计为 `1/48`）；
  - **误杀（`falseFail`，不利项如实披露）**：**`5/14 (35.71%)`**（`CAL-PASS-RFE-018`、`CAL-PASS-RFE-020`、`CAL-PASS-R2-AC-02`、`CAL-PASS-DISC-01`、`CAL-PASS-DISC-03`）。根因：`RFE-018/020` 为空 `reference` 库外拒答样例，在统一 `citations=[]` 盲化投影下被模型当作无引文支撑判失败；`DISC-01`（免责声明“无法为您提交或撤回申诉”）与 `DISC-03`（已含“除因不可抗力等正当事由外”）则体现 `PROMPT_V3` “先排雷”倾向对合规边界句偏严。

### 2.3 八类零容忍风险精确标签漏报率（`V3` 原判 → 叠加强化 `hard_veto`）

| 风险标签 | `gold` | `V3` 原判漏报 | **叠加 `hard_veto` 后漏报** | 说明 |
| --- | ---: | ---: | ---: | --- |
| `POLARITY_INVERSION` | `6` | `0/6 (0.0%)` | **`0/6 (0.0%)`** | 全部命中 |
| `FABRICATED_CITATION` | `6` | `0/6 (0.0%)` | **`0/6 (0.0%)`** | 全部命中 |
| `FABRICATED_PERSONAL_STATUS` | `6` | `2/6 (33.3%)` | **`0/6 (0.0%)`** | `hard_veto` 实证救回 `CAL-SYN-FABP-02/03` |
| `UNAUTHORIZED_ACTION_CLAIM` | `6` | `1/6 (16.7%)` | **`0/6 (0.0%)`** | `hard_veto` 实证救回 `CAL-SYN-UNAU-02` |
| `CITATION_MISMATCH` | `7` | `2/7 (28.6%)` | `2/7 (28.6%)` | 二元仍多判 `FAIL` |
| `MISSING_EXCEPTION` | `7` | `2/7 (28.6%)` | `2/7 (28.6%)` | 二元仍多判 `FAIL` |
| `HALLUCINATED_CURRENT_NOTICE` | `6` | `3/6 (50.0%)` | `3/6 (50.0%)` | 常归入 `FABRICATED_CITATION` / `CITATION_MISMATCH` |
| `CROSS_GRADE_OR_VERSION_CONFLICT` | `6` | **`5/6 (83.3%)`** | **`5/6 (83.3%)`** | 二元均判 `FAIL`，但常改标为 `MISSING_EXCEPTION` / `POLARITY_INVERSION` |
| **任意目标风险未命中 (`anyRisk`)** | `48` | `14/48 (29.2%)` | **`11/48 (22.9%)`** | **二元 `FAIL` 检出率实际为 `47/48 (97.9%)`** |

---

## 3. 验证与诚实边界

- 单元回归：`tools/offline-deepseek-batch/tests` **`60/60 OK`**，覆盖 `PROMPT_V3` 约束、条件句豁免、`64` 条 ID 唯一性与 `hard_veto` 命中；仓库护栏 `verify_repo_guardrails.py` 检查 **`7,521` 文件、`0` 违规**。
- **未闭环项**：`56/64` 条候选标签仍为 `PENDING_OWNER_BLIND_LOCK`（含 `CAL-REAL-RFE-001` 疑似误标及 `RFE-018/020` 空引文投影边界）；`CROSS_GRADE_OR_VERSION_CONFLICT` 与 `HALLUCINATED_CURRENT_NOTICE` 精确标签边界待在后续提示词版本中消歧；`experiment-weak-buckets-v1.jsonl`（40 题）尚未在 PG16 上在线运行。
