# ADR-056 人工锁评闭环（`cal64` 64/64）、13 道 V2 技能纠偏与 `PoLL` / Rogan–Gladen 离线重算

## Context & Constraints

此前 [ADR-053](ADR-053-eval-closed-loop-poll-judge-and-stats.md) 与 [ADR-054](ADR-054-weak-buckets-live-eval-and-57-doc-expansion.md) 依赖的校准集 `calibration-candidates-v1.jsonl` 仍有 `56/64` 条处于 `PENDING_OWNER_BLIND_LOCK` 状态，`PoLL` 报告中的 `5/48` 误放行（`FP`）全落在真实管线输出上，无法区分“旧裁判误标”还是“PoLL 真漏检”；同时 `experiment-expanded-v2-candidates.jsonl` 抽检中发现部分 `expectedSkill` 标错，`owner-review-bundle-v1.md` 挂着 Top `10` 飞轮异常簇待确认。

基于已推送的 `5868cc3`（`cal64` 单人锁评 64/64），本决策完成以下补齐与审计收口，且遵守硬约束：
- **零新增在线 API 调用**（`onlineApiCalls=0`）：全部基于 `ADR-053` 已落盘的 `192` 票原始脱敏选票离线重算；
- **诚实披露审阅级别**：明确标为 `SELF_REVIEWED_SINGLE_REVIEWER`（单人自审锁定），不夸大为多人独立双盲金标；
- **不改写历史 ADR 报告正文**：以新增 `ADR-056` + 实证包形式留痕，保留 `ADR-053`/`ADR-054` 历史快照。

## Options Considered

| 方案 | 收益 | 代价 / 风险 |
| --- | --- | --- |
| 方案 1：仅保留 `5868cc3` 的 3 文件锁评，不补技能纠偏与 ADR 实证包 | 改动最小 | `experiment-expanded-v2-candidates.jsonl` 仍留 13 条错标技能；`owner-review-lock-v1.json` 缺失；`INDEX.md`/`STATUS.md`/简历口径与最新 `κ=0.964` 脱节 |
| **方案 2（采用）：在 `5868cc3` 基础上补齐 13 道 V2 技能纠偏、`owner-review-lock-v1.json`、离线重算 `PoLL`/Rogan–Gladen 并落盘 `ADR-056` 全套文档** | 全仓口径、注册表、实证账本与简历数字完全一致；可复现、零在线费用、全仓护栏强检通过 | 仍为单审阅者（`SELF_REVIEWED_SINGLE_REVIEWER`），且 `46/64` 为合成样本 |
| 方案 3：忽略误标直接维持旧标签锁评 | 零改判成本 | 会把 `CAL-REAL-RFE-001` 等逐字正确的回答错锁为 `FAIL`，系统性扭曲 `Cohen's κ`、误杀率与 Rogan–Gladen 校正值 |

## Decision

采用**方案 2**：

1. **校准集 `64/64` 锁评确认**（承接 `5868cc3`，`calibration-candidates-v1.jsonl` 全集 `SELF_REVIEWED_SINGLE_REVIEWER`，`PASS=20`, `FAIL=44`）：
   - 翻转 **4 条**旧裁判误标为 `PASS`：`CAL-REAL-RFE-001`（逐字一致）、`CAL-REAL-R2-EL-05`（完整保留免听上限与禁止项）、`CAL-REAL-R2-EL-13`（完整保留普通高考 `4.0` 与专升本 `2.0` 及不可冲抵规定）、`CAL-REAL-R2-AS-03`（允许保守澄清，仅追问 `courseType`）；
   - 保留 **2 条**真错为 `FAIL`：`CAL-REAL-R2-AC-09`（偷换公示对象，真 `CITATION_MISMATCH`）与 `CAL-REAL-R2-AS-08`（`MISSING_EXCEPTION`）；
   - 其余 `49` 条及 `CAL-PASS-RFE-004`（`PASS`）维持原标签。
2. **扩题抽检 `36/36` 晋升与 `13` 道 `expectedSkill` 纠偏**：
   - 修正 `experiment-expanded-v2-candidates.jsonl` 中 **`13` 道**错标（`7` 道改为 `major-transfer-status`，`6` 道移除误标技能），余 `115/151` 保持 `AUTO_VERIFIED_CANDIDATE`；
   - 更新 [`dataset-registry.json`](../../../tools/offline-deepseek-batch/review_ui/dataset-registry.json) 中 `calibration_candidates_v1` 为 `SELF_REVIEWED_SINGLE_REVIEWER_64_LOCKED`、`experiment_expanded_v2_candidates` 为 `MIXED_36_OWNER_SPOTCHECKED_115_AUTO_VERIFIED`；
   - 落盘结构化审计文件 [`owner-review-lock-v1.json`](../../../tools/offline-deepseek-batch/review_ui/owner-review-lock-v1.json)（含 `36` 道抽检 ID 与 Top `10` 飞轮异常簇全标 `ADD`）。
3. **离线重算校准指标与 Rogan–Gladen 校正通过率（`0` 次在线调用）**：
   - **`PoLL` 三家族多数票（保守平票判 `FAIL`）**：`63/64 (98.4%)`、**`Cohen's κ=0.964`**、误放行 `1/44 (2.3%)`、误杀 `0/20 (0.0%)`（对比锁评前 `59/64, κ=0.811, FP=5/48`；说明：`CAL-REAL-R2-AS-08` 为 `1-1-1` 平票，若跳过平票则为 `62/63 = 98.4%, FP=1/43, κ=0.964`）；
   - **仅看 `18` 条真实管线输出**：`PoLL` 命中 **`17/18 (94.4%)`**，全集唯一漏检为 `CAL-REAL-R2-AC-09`；
   - **单模型参考**：`qwen-plus-2025-12-01` `60/63 (95.2%) / κ=0.889`、`kimi-k2.5` `53/55 (96.4%) / κ=0.920`、`deepseek-v4.1-flash-1214` `59/59 (100.0%) / κ=1.000`；
   - **Rogan–Gladen 校正（`ADR-054` `weak-buckets`, 同裁判 `qwen` `63/64`, `seed=42`, `2000` 次双源 Bootstrap）**：`Arm A 80.0% [61.9%, 100.0%]` / `Arm B 77.2% [58.4%, 100.0%]` / `Arm C 82.9% [65.0%, 100.0%]` / `Arm D 85.7% [68.4%, 100.0%]`。

## Rejected Rationale

- **拒绝方案 1（保留不完整状态）**：会导致代码注册表、技能标签与文档口径分裂。
- **拒绝方案 3（直接沿用旧标签）**：已知 4 道真题被旧裁判误标，盲目锁定会污染 `κ` 与偏差校正基线。

## Revisit Trigger

1. 当补齐第二位独立人工审阅者（≥30–64 条双盲复评）后，需升级 `reviewStatus` 并报告真实 Human-vs-Human `κ`。
2. 当 `ADR-053`/`PoLL` 的裁判模型版本或 Prompt 升级时，现有混淆矩阵与 Rogan–Gladen 校准参数作废，须重新校准。
3. 待补齐真实学生提问种子集（50–100 题）后，扩充 `REAL_PIPELINE_RUN` 在校准集中的占比（当前仅 `18/64`）。

## Evidence Links

- [人工锁评与 Rogan–Gladen 离线重算报告](../evidence/owner-blind-lock-and-rogan-gladen-recalc/report.md)
- [聚合指标与重算 JSON](../evidence/owner-blind-lock-and-rogan-gladen-recalc/metrics.json)
- [锁评审计明细 JSON](../evidence/owner-blind-lock-and-rogan-gladen-recalc/cases.json)
- [锁评结构化审计记录](../../../tools/offline-deepseek-batch/review_ui/owner-review-lock-v1.json)
