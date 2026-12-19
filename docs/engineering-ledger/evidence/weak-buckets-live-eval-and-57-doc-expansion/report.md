# ADR-054 `weak-buckets 40×4` PG16 在线四组对照与 `57/57` 全规章题集扩充报告

- **Verification Level**：`REAL_PG16 + REAL_ONLINE_API + FULL_2025_HANDBOOK_1281 + REAL_ONLINE_JUDGE`
- **评估提交基线**：`97bd89e`（临时 PG16 `pgvector:0.8.6-pg16-bookworm`，Flyway `v35`，全量 `1,281` 切片 / `1,233` 预计算缓存向量，`cacheHits=1233 / apiBatches=0`；任务结束已销毁容器）
- **在线调用统计**：管线 `624` 次（`2,300,864` 总 Token）+ `PROMPT_V4` 评审 `148` 次（`279,124` Token）+ 跨家族扩题生成核验 `304` 次（`199,062` Token）= **`1,076` 次调用**（Embedding 重算 `0` 次）

---

## 1. `experiment-weak-buckets-v1.jsonl`（40 题 × 4 组 = `160` 次）PG16 在线实测

> `weak-buckets-40` 与 `p0_6_r2` 冻结集 **`0` 锚点重叠**；分批执行仅补跑未触碰用例，**零重试已出错行**。裁判使用固定快照 `qwen-plus-2025-12-01` + `PROMPT_V4`（`RG≈` 仅用待锁评 `cal64` 暂定 `TPR=15/16, TNR=43/47` 演示校正方向，**非最终权威值**）。

| 指标 | Arm A（裸基线） | Arm B（加记忆） | Arm C（加 6 技能） | Arm D（加翻页规划） |
| --- | ---: | ---: | ---: | ---: |
| 正常完结 `DONE` | **`38/40`** | `37/40` | `37/40` | `36/40` |
| `ERROR`（全为 `INVALID_MODEL_RESPONSE`） | `2` | `3` | `3` | `4` |
| `recallAt5` / `citationValidity` / `citationRecall` | `95.8% / 100.0% / 98.2%` | **`98.8%`** `/ 100.0% / 96.3%` | `97.5% / 100.0% / 92.6%` | `97.4% / 100.0% / 98.1%` |
| **`judgePASS`（`PROMPT_V4`）** | `29/40 (72.5%)` | `28/40 (70.0%)` | `30/40 (75.0%)` | **`31/40 (77.5%)`** |
| 暂定 Rogan-Gladen 校正参考 | `75.1%` | `72.1%` | `78.0%` | `80.9%` |
| `strictPASS` / **`semanticPASS`** | `22/40` / `26/40` | `19/40` / `25/40` | **`23/40`** / **`29/40`** | `22/40` / **`29/40`** |
| 裁判格式拒收 `judgeErrors` | `0` | `0` | `2` | `1`（合计 `3/148=2.0%`） |
| 调用数 / 平均总 Token / `P50 (ms)` | `155 / 14,112 / 12,122` | `154 / 14,217 / 10,262` | **`153`** `/ 14,506 / 10,569` | `162 / 14,686 /` **`10,149`** |
| **`POLARITY_INVERSION`** | `5` | `2` | `3` | **`0`** |
| **`CROSS_GRADE_OR_VERSION_CONFLICT`** | `2` | `1` | **`0`** | **`0`** |
| **`MISSING_EXCEPTION`** | `6` | `6` | **`4`** | **`4`** |
| `CITATION_MISMATCH` | `1` | `2` | `2` | `1` |

- **按桶 `judgePASS`（各 `n=10`）**：
  - `adversarial`：`A:7 / B:9 / C:5 / D:7`（`DONE` 却呈 `A/B:10 → C:9 → D:8`，再度印证额外规划会放大对抗题核验拒绝）；
  - `cross_chapter_xref`：`A:7 / B:4 / C:8 / D:8`；
  - `memory_followup`：`A:5 / B:6 / C:7 / D:6`；
  - `oos_refusal`：**`A:10 / B:9 / C:10 / D:10`**（`39/40` 诚实拒答）。
- **复现 P4/P8 交叉引用规律**：`Arm D` `cross-ref-follow` 累计 **`AMBIGUOUS=19`、`UNRESOLVED_EXTERNAL=2`、`ADDED=0`**（首轮混合检索在 `recallAt5=97.4%` 下已覆盖目标条文）。
- **诚实统计显著性**：`n=40` 时 `MDE≈±24.2 pp`，所有配对 McNemar 检验均未达 `p < 0.05`（`C vs B` `semPASS W=6/L=2 p=0.2891`、`D vs A` `judgePASS W=4/L=2 p=0.6875`、`B vs A p=1.0000`）。
- **飞轮实测**：[`eval_flywheel.py`](../../../../tools/offline-deepseek-batch/review_ui/eval_flywheel.py) 从 `160` 条运行自动捞出 `TOOL_AMBIGUOUS_OR_FAIL=17`、`VERIFIER_REJECTED=12`、`HIGH_LATENCY_OUTLIER=8`（`>31,714 ms`），聚成 **`27` 个待晋升簇**。

---

## 2. 题集扩充 v2 与统一注册表强检（`57/57` 全规章覆盖）

- **两步法跨家族生成核验**：`qwen-plus-2025-12-01` 出题 → `kimi-k2.5` 独立 grounding 核验 → 字符 3-gram 余弦去重（`0.65`）→ `eval_experiment.prepare()` Schema 强检。`155` 个任务入池 **`151` 题**（`4` 个因超时/HTTP/JSON 异常丢弃；诚实说明 `kimi-k2.5` 对通过生成端的候选核验较宽松，**因此全量标注为 `AUTO_VERIFIED_CANDIDATE`**，并在抽样中发现个别休学题 `expectedSkill` 被标成 `attendance-leave-exam` 及 1 道 `live_canary` 需人工复核）。
- **分桶与四层拆分**：
  - 分桶：`reg_coverage=32`、`proviso_negation=22`、`adversarial=22`、`cross_chapter_xref=17`、`numeric_detail=14`、`colloquial_ocr=14`、`memory_followup=14`、`oos_refusal=10`、`live_canary=6`；
  - 四层：`DEV_CANDIDATE=32`、`HELDOUT_V2_CANDIDATE=88`、`REGRESSION_CANDIDATE=25`、`LIVE_CANARY=6`；
  - 难度（`kimi` 初标）：`EASY=6`、`MEDIUM=139`、`HARD=6`。
- **统一注册表 [`eval_registry.py`](../../../../tools/offline-deepseek-batch/review_ui/eval_registry.py) 实测结果**：
  - **`passed: true`、`violationCount: 0`**；
  - 注册 **`7` 个数据集**（`20 + 48 + 9 + 12 + 40 + 151 = 280` 道仓内真题/候选 + `64` 条校准集；另加仓外隔离盲测 `30` 题 = 核心池 **`310` 题**）；
  - **2025 手册顶层规章覆盖率：`24/57 (42.1%) → 57/57 (100.0%)`**，覆盖唯一切片 **`287 / 1,281`**；
  - 五对 `disjointAnchorPairs` 跨集锚点重叠 **`0`**、全局 ID 重复 **`0`**、重题 **`0`**。
- **集中人工审阅入口**：[`owner-review-bundle-v1.md`](../../../../tools/offline-deepseek-batch/review_ui/owner-review-bundle-v1.md)（`5` 道争议校准题 + `56` 条待锁评校准候选 + `36` 道高价值扩题抽检 + `10` 个飞轮异常簇）。
