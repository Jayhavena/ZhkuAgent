# ADR-054 `weak-buckets 40×4` PG16 在线对照、全规章 `57/57` 扩题与统一注册表护栏

## Context & Constraints

[ADR-051](ADR-051-r2-dev-live-eval-and-dataset-expansion.md) 遗留两大核心缺口：`experiment-weak-buckets-v1.jsonl`（40 题）尚未在真实 PG16 + 在线大模型上执行；且全量 2025 手册 `57` 部顶层规章中仍有 `33` 部为零题空白，现有题集也缺乏跨文件 ID/锚点/重题统一注册表护栏（如 `ADR-052` 才手工抓出 `CAL-SYN-FABR` 撞名）。

硬约束：一次性临时 PG16 容器（端口 `55432`，用毕即删）；严禁读取 `02-blind-eval-RESTRICTED/`；严禁重试已出错用例刷分；新扩题必须诚实标记 `AUTO_VERIFIED_CANDIDATE` 并经跨家族独立核验与跨集零重叠校验。

## Options Considered

| 方案 | 收益 | 代价 / 风险 |
| --- | --- | --- |
| 方案 1：仅跑完 `weak-buckets 40`，不补空白规章与注册表 | 在线开销更低 | 33 部规章仍零覆盖、`n=30/40` 下 `MDE` 达 `±24–28 pp` 且后续扩题继续面临静默撞名风险 |
| **方案 2（采用）：临时 PG16 跑通 `weak-buckets 40×4 (160)` + `qwen-plus-2025-12-01` 出题 / `kimi-k2.5` 独立核验扩充 `151` 题覆盖 `57/57` 规章 + `eval_registry.py` 接入 CI** | 一次性补齐薄弱桶真值、全手册盲区和防撞防污染护栏；将待人工审阅压缩为 `owner-review-bundle-v1.md` | 自动化扩题仍含个别技能标签偏差（如休学题预标 `attendance-leave-exam`），须在晋升 `HELDOUT_V2` 前人工抽检 |
| 方案 3：单模型一次生成 500 题直接标为金标 | 题量大 | 同源幻觉、严重注水且违背项目“诚实标尺”红线 |

## Decision

采用**方案 2**：

1. **完成 `experiment-weak-buckets-v1.jsonl`（40 题 × 4 臂 = `160` 次）全量 `1,281` 切片 PG16 在线对照**（`cacheHits=1233, apiBatches=0`，`624` 次管线调用 + `148` 次 `PROMPT_V4` 盲评，用毕销毁容器）：
   - 全臂 `citationValidity=100.0%`（`0` 无效引文）；`DONE` 为 `A:38 / B:37 / C:37 / D:36`（`12` 例 `ERROR` 全为 `INVALID_MODEL_RESPONSE`）；
   - `judgePASS` 为 `A:29/40 (72.5%) / B:28/40 (70.0%) / C:30/40 (75.0%) / D:31/40 (77.5%)`（`C/D` `semPASS` 均为 `29/40`）；风险标签明显收敛：`POLARITY_INVERSION A:5 → D:0`、`CROSS_GRADE_OR_VERSION_CONFLICT A:2 → C/D:0`、`MISSING_EXCEPTION A/B:6 → C/D:4`；
   - 再度复现 `P4/P8` 规律：`Arm D` `cross-ref-follow` **`ADDED=0, AMBIGUOUS=19, UNRESOLVED_EXTERNAL=2`**，对抗 `DONE` `10→8`；`n=40` 配对检验全未达 `p<0.05`（`MDE≈±24.2 pp`）。
2. **两步法跨家族扩充 `151` 道高信号候选真题** [`experiment-expanded-v2-candidates.jsonl`](../../../tools/offline-deepseek-batch/review_ui/experiment-expanded-v2-candidates.jsonl)（`DEV:32 / HELDOUT_V2:88 / REGRESSION:25 / LIVE_CANARY:6`，全标 `AUTO_VERIFIED_CANDIDATE`），并产出 [`owner-review-bundle-v1.md`](../../../tools/offline-deepseek-batch/review_ui/owner-review-bundle-v1.md) 集中审阅清单。
3. **上线统一注册表与防撞护栏** [`dataset-registry.json`](../../../tools/offline-deepseek-batch/review_ui/dataset-registry.json) / [`eval_registry.py`](../../../tools/offline-deepseek-batch/review_ui/eval_registry.py) 并接入 [`.github/workflows/agent-eval-chain.yml`](../../../.github/workflows/agent-eval-chain.yml)：实测 **`passed: true, violationCount: 0`**、**顶层规章覆盖率 `24/57 → 57/57 (100%)`**、`287` 个唯一切片、五对跨集锚点 `0` 重叠。

## Rejected Rationale

- **拒绝方案 1（止步 40 题）**：无法解决 33 部规章空白、样本量不足及跨文件 ID 撞名隐患。
- **拒绝方案 3（批量注水冒充金标）**：违背诚实红线与高信噪比评测原则。

## Revisit Trigger

1. **完成 [`owner-review-bundle-v1.md`](../../../tools/offline-deepseek-batch/review_ui/owner-review-bundle-v1.md) 一次性集中人工审阅**（锁评 `56` 条校准样本 + 抽检晋升 `36` 条高价值扩题 + 核对休学/保留入学资格题的 `expectedSkill`）。
2. **在 `HELDOUT_V2`（`≥88` 题）上执行下一次 PG16 四组对照**，把 `MDE` 压至 `±15 pp` 以内，检验 `C` 与 `D` 是否达到统计学显著。
3. 针对 `ADR-044 / ADR-048 / ADR-054` 三次复现的 `cross-ref-follow ADDED=0, AMBIGUOUS 高发` 现象，评估收紧交叉引用触发门槛或默认关闭非显式翻页规划。

## Evidence Links

- [实测与扩题报告](../evidence/weak-buckets-live-eval-and-57-doc-expansion/report.md)
- [聚合指标与注册表快照](../evidence/weak-buckets-live-eval-and-57-doc-expansion/metrics.json)
- [160 条脱敏明细](../evidence/weak-buckets-live-eval-and-57-doc-expansion/cases.json)
