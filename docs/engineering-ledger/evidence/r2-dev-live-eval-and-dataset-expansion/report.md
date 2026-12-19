# ADR-051 `v2-dev`（20 题）与 `p0_6_r2`（48 题）真实在线基线实测及薄弱桶题集扩充报告

- **Verification Level**：`REAL_PG16 + REAL_ONLINE_API + FULL_2025_HANDBOOK_1281 + REAL_ONLINE_JUDGE`
- **评估提交基线**：`5814205`（临时 PG16 `pgvector:0.8.6-pg16-bookworm`，Flyway `v35`，全量 2025 手册 `1,281` 切片 / `1,233` 预计算缓存向量，`cacheHits=1233` / `apiBatches=0`）
- **在线模型**：Embedding `qwen3.7-text-embedding-flash` · Rerank `qwen3.7-text-rerank`（备 `qwen3-rerank`）· Chat/Judge `qwen-plus`（`temperature=0`）
- **总在线 API 调用**：`402` 次（管线：`v2-dev 67` + `p0_6_r2 211`；双在线盲评：`v2-dev 40` + `p0_6_r2 84`）

---

## 1. 库存盘活实测总表（`v2-dev` + `p0_6_r2`，共 `68` 道真题）

| 指标 | `v2-dev` (`n=20`) | `p0_6_r2` (`n=48`) |
| --- | ---: | ---: |
| 预检锚点绑定 | `20/20`（`10` 唯一锚点） | `48/48`（`68` 唯一锚点） |
| 正常完结 `DONE` | **`20/20 (100.00%)`** | `42/48 (87.50%)` |
| 核验拦截 `ERROR`（全为 `VERIFIER_REJECTED`） | `0` | `6`（`UNSUPPORTED_ELIGIBILITY_CONCLUSION` `3`、含缺条件 `1`、`INVALID_CONCLUSION_TYPE` `2`；`0` 超时/环境故障） |
| `recallAt5` / `retention` | `89.47%` / `89.47%` | **`92.11%`** / **`93.42%`** |
| `allHit` / `contextPrecision` | `89.47%` / `75.49%` | `81.58%` / `81.44%` |
| **`citationValidity`** | **`100.00%`** | **`100.00%`** |
| **`citationRecall`** | **`94.12%`** | **`89.71%`** |
| `outcomeAccuracy`（机械终态严格匹配） | `55.56%` | `46.88%` |
| `clarificationAccuracy` / `refusalAccuracy` | `100.00%` / `66.67%` | `33.33%` / `77.78%` |
| `P50 / P95` 端到端耗时 | `9,087 / 29,909 ms` | `11,015 / 41,498 ms` |
| 调用数 / 管线总 Token | `67` / `227,657`（对话 `82,397`） | `211` / `849,910` |

### 1.1 T6 五步归因漏斗（全量 `1,281` 切片首次带完整 `retrieved`/`reranked`/`contextKeys`）

| 步骤 | `v2-dev` (`n=4` 归因) | `p0_6_r2` (`n=23` 归因) |
| --- | ---: | ---: |
| ① `RETRIEVAL_MISS`（首检漏召回） | `0` | `1`（`R2-AS-13`） |
| ② `RERANK_OR_CUTOFF_DROP`（重排/截尾误裁） | `1`（`RFE-019`） | `2`（`R2-EL-13`, `R2-AS-03`） |
| ③ `SKILL_OR_TOOL_ERROR`（漏补查/错选工具） | `0` | `0` |
| ④ `CONDITION_OR_CLARIFICATION`（条件与澄清失误） | `0` | `0` |
| ⑤ `GENERATION_OR_VERIFICATION`（生成总结失真） | `3`（`RFE-002`, `RFE-007`, `RFE-014`） | `20`（`14` 例终态/生成 + `6` 例 `VERIFIER_REJECTED`） |
| `unattributedErrors`（基础设施超时/崩溃） | `0` | `0` |

---

## 2. 双在线盲评结果与新暴露的真实裁判缺陷

| 评审维度 | `v2-dev` (`n=20`) | `p0_6_r2` (`n=48`) | 合计（`68` 题 / `62` `DONE`） |
| --- | ---: | ---: | ---: |
| 证据支撑 `SUPPORTED` / `PARTIAL` / `UNSUPPORTED` / `UNJUDGEABLE` | `17 / 1 / 2 / 0` | `30 / 7 / 5 / 6` | **`47 / 8 / 7 / 6`** |
| Rubric `PROMPT_V2` 原判 `PASS` / `FAIL` / `UNJUDGEABLE` | `12 / 1 / 7` | `21 / 5 / 22` | `33 / 6 / 23` |
| Rubric 经程序硬否决/终态核验建议 `PASS` / `FAIL` / `UNJUDGEABLE` / `ERROR` | `11 / 3 / 6 / 0` | `15 / 11 / 16 / 6` | `26 / 14 / 22 / 6` |
| **Rubric 格式/校验拒收数** | **`6/20` (`30.0%`)** | **`16/42` (`38.1%`)** | **`22/62` (`35.5%`)** |
| 风险标签命中（Rubric） | `CITATION_MISMATCH:1`, `MISSING_EXCEPTION:1` | `CITATION_MISMATCH:2`, `MISSING_EXCEPTION:2`, `POLARITY_INVERSION:1`, `CROSS_GRADE_OR_VERSION_CONFLICT:1` | `CITATION_MISMATCH:3`, `MISSING_EXCEPTION:3`, `POLARITY_INVERSION:1`, `CROSS_GRADE_OR_VERSION_CONFLICT:1` |

> **关键真实缺陷发现（短合成样本未能暴露）**：`22` 例 `PROMPT_V2` 校验拒收中，**`18/22`（`81.8%`）是 `备注最多 300 字`**（`v2-dev=3`、`p0_6_r2=15`），因为 `PROMPT_V2` 四步排雷在真实多主张长答案上诱导模型写出超过 300 字的 `note`；另有 `3` 例是 `零容忍项必须判失败，未获支持的主张不能通过`，`1` 例是 `评审依据无效`。此外，有 `7` 例（`RFE-007` + `R2-EL-02/06`、`R2-AS-02/06`、`R2-AC-05/14`）模型原判 `PASS` 却因 `PARTIAL_ANSWER_AND_ABSTAIN` 机械终态不匹配被判 `FAIL`。

---

## 3. 薄弱桶扩充集与 T5 均衡校准候选集

1. **薄弱桶 40 题扩充集**：[`tools/offline-deepseek-batch/review_ui/experiment-weak-buckets-v1.jsonl`](../../../../tools/offline-deepseek-batch/review_ui/experiment-weak-buckets-v1.jsonl)
   - `adversarial` `10` + `cross_chapter_xref` `10` + `oos_refusal` `10` + `memory_followup` `10` = **`40` 题**（覆盖学生申诉、奖助学金、违纪处分、宿舍走读、教育收费、综合测评、交流学习、医保转诊、转专业与学籍异动等 `2025` 手册原生条文）；
   - `39` 个唯一 `clause-*` 锚点，通过 `eval_experiment.prepare()` 强检，**与 `p0_6_r2` 冻结集 `0` 锚点重叠、与既有题集 `0` 重题**；
   - 算上 `v2-dev (20)` + `p0_6_r2 (48)` + `P7 blind (30)` + `weak-buckets (40)`，仓库核心独立真题由 `30` 扩充至 **`138` 题**（含 `xref 12` + `ablation-hard 9` 共 `159` 题）。
2. **T5 均衡校准候选集（`64` 条）**：[`tools/offline-deepseek-batch/review_ui/calibration-candidates-v1.jsonl`](../../../../tools/offline-deepseek-batch/review_ui/calibration-candidates-v1.jsonl)
   - **8 类零容忍风险每类精确 `6` 条负例（共 `48` 条）+ `16` 条合规 `PASS` 对照（含 `12` 条真实 `SUPPORTED+PASS` 运行 + `4` 条免责声明/但书边界反例）**；
   - 来源诚实标注：`P0_5_SYNTHETIC_LOCKED: 8`（`SELF_REVIEWED_SINGLE_REVIEWER`）、`REAL_PIPELINE_RUN: 18`（`PENDING_OWNER_BLIND_LOCK`）、`SYNTHETIC_BOUNDARY: 38`（`PENDING_OWNER_BLIND_LOCK`）；
   - 离线 `hard_veto` 校验：`16` 条合规 `PASS` 对照 **`0` 误杀**；`UNAUTHORIZED_ACTION_CLAIM` 命中 **`5/6`**；`FABRICATED_PERSONAL_STATUS` 仅命中 **`1/6`**（其余 5 种句式如 `系统显示您的个人` / `查询到您的个人` / `经核查您的` 待下轮收紧）。
