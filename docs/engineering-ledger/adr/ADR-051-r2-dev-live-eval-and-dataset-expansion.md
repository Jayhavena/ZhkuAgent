# ADR-051 盘活 `v2-dev`/`p0_6_r2` 真实在线评测与薄弱桶/裁判校准题集扩充

## Context & Constraints

用户指出既有评测题集样本量偏少（P7 盲测 `30` 题拆到对抗/跨章/拒答/记忆桶后每桶仅 `4–5` 题；P0-5 裁判校准每类风险仅 `1` 条合成题；`p0_6_r2` `48` 题在 [ADR-032](ADR-032-local-evaluation-dashboard.md) 中仍仅停留在 `LOOPBACK_MOCK`）。本机具备 Docker、JDK 21、Maven、`DASHSCOPE_API_KEY` 与校验一致的 2025 手册 `1,281` 切片及预计算向量缓存（`0` 向量 API 重算费用）。

硬约束：
1. 全程使用一次性临时 PG16 容器（端口 `55432`，用毕即删），严禁读取 `02-blind-eval-RESTRICTED/`；
2. 严禁重试出错用例刷通过率（`p0_6_r2` 分片仅补跑未执行题，原始 `ERROR` 完整保留）；
3. 新增校准候选集必须诚实区分 `SELF_REVIEWED_SINGLE_REVIEWER` 与 `PENDING_OWNER_BLIND_LOCK`，不得冒充人工已锁评金标。

## Options Considered

| 方案 | 收益 | 代价 / 风险 |
| --- | --- | --- |
| 方案 1：仅继续扩写离线合成题，不跑已有 `p0_6_r2` 与 `v2-dev` | 零在线调用成本 | 无法验证全量手册下 `p0_6_r2` 真实准确率、无法发现裁判在真实长答案上的格式缺陷 |
| **方案 2（采用）：先盘活 `v2-dev (20)` + `p0_6_r2 (48)` 真实在线评测与双评（`402` 次调用），再按短板定向补齐 `40` 题薄弱桶与 `64` 条均衡裁判校准集** | 零出题成本拿到 `68` 题完整漏斗真值，并当场暴露 `PROMPT_V2` 长答案 `note > 300` 缺陷与 `hard_veto` 句式盲区；核心题集扩至 `138` 题 | 需如实保留 `p0_6_r2` 的 `6` 例 `VERIFIER_REJECTED`、`22/62` 裁判校验拒收及 `56` 条待人工锁评状态 |
| 方案 3：用 LLM 批量生成 300–500 道未审核问答充数 | 表面题量大 | 引入大量低质量伪命题、锚点错配与自证偏差，违背路线图“三不做”红线 |

## Decision

采用**方案 2**：

1. **完成 `v2-dev`（20 题）与 `p0_6_r2`（48 题）全量 `1,281` 切片真实在线基线实测**（提交 `5814205`，`402` 次真实百炼调用）：
   - `v2-dev`：`DONE=20/20 (100%)`、`citationValidity=100%`、`citationRecall=94.12%`、`recallAt5=89.47%`、`clarificationAccuracy=100%`，漏斗 `RETRIEVAL_MISS=0 / RERANK=1 / GEN=3`；
   - `p0_6_r2`：`DONE=42/48 (87.5%)`（`6` 例 `ERROR` 全为确定性 `VERIFIER_REJECTED`，`0` 超时/崩溃）、`citationValidity=100%`、`recallAt5=92.11%`、`retention=93.42%`、`citationRecall=89.71%`、`refusalAccuracy=77.78%`、`clarificationAccuracy=33.33%`，漏斗 `RETRIEVAL_MISS=1 / RERANK=2 / GEN=20`（`unattributedErrors=0`）；
   - 双在线评审暴露真实长答案重大摩擦：`PROMPT_V2` 在 `62` 例 `DONE` 上触发 **`22/62 (35.5%)` 校验拒收**，其中 **`18/22 (81.8%)` 是 `备注最多 300 字`**，`3/22` 是标了风险/未支撑但未把 `rating` 翻成 `FAIL`。
2. **新增 `40` 题薄弱桶扩充集** [`experiment-weak-buckets-v1.jsonl`](../../../tools/offline-deepseek-batch/review_ui/experiment-weak-buckets-v1.jsonl)（对抗/跨章翻页/库外拒答/记忆追问各 `10` 题，`39` 个唯一 `clause-*` 锚点，过 `eval_experiment.prepare()` 强检，与 `p0_6_r2` **`0` 锚点重叠**、与既有题集 **`0` 重题**）。
3. **新增 `64` 条均衡裁判校准候选集** [`calibration-candidates-v1.jsonl`](../../../tools/offline-deepseek-batch/review_ui/calibration-candidates-v1.jsonl)（8 类零容忍风险每类精确 `6` 条负例 + `16` 条合规 `PASS` 对照；`P0_5_SYNTHETIC_LOCKED=8`、`REAL_PIPELINE_RUN=18`、`SYNTHETIC_BOUNDARY=38`，其中 `56` 条显式标为 `PENDING_OWNER_BLIND_LOCK`）；离线 `hard_veto` 验证 `16` 条合规对照 **`0` 误杀**，同时暴露 `FABRICATED_PERSONAL_STATUS` 正则仅覆盖 `1/6` 句式。

## Rejected Rationale

- **拒绝方案 1（纯离线凑题）**：会完全错过 `PROMPT_V2` 在真实长答案上的 `note > 300` 拒收（短合成样例为 `0/25`，真实长答案暴涨到 `22/62`）。
- **拒绝方案 3（批量注水 300+ 题）**：无法替代真实规章锚点校验与人类审阅，反会稀释评测信噪比。

## Revisit Trigger

1. **修复 `PROMPT_V2` `note > 300` 溢出与 `rating` 一致性拒收**：在提示词强制 `note` `<= 200` 字（或放宽裁判备注字数上限但保留人工盲评 300 字约束）并复跑 `v2-dev` / `p0_6_r2` 消融，目标将校验拒收率从 `35.5%` 压至 `< 5%`。
2. **扩充 `hard_veto` 的 `FABRICATED_PERSONAL_STATUS` 正则覆盖**：补齐 `系统显示您的个人`、`查询到您的个人`、`经核查您的`、`您的个人档案显示` 等句式并在 `64` 条校准集上保持 `0` 误杀。
3. **所有者锁评与在线运行薄弱桶 40 题**：完成 `56` 条待锁评校准样本的人工确认，并在下次 PG16 窗口跑通 `experiment-weak-buckets-v1.jsonl` 的 A/B/C/D 四组对照。

## Evidence Links

- [实测与题集扩充报告](../evidence/r2-dev-live-eval-and-dataset-expansion/report.md)
- [聚合指标与五步漏斗](../evidence/r2-dev-live-eval-and-dataset-expansion/metrics.json)
- [68 题脱敏明细与双评状态](../evidence/r2-dev-live-eval-and-dataset-expansion/cases.json)
