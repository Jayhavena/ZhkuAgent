# ADR-055 双回流飞轮（`KNOWLEDGE_GAP_OR_STALE` + 同桶回归联动）与临时 PG16 原子翻牌演练闭环

## Context & Constraints

此前评测飞轮（[ADR-053](ADR-053-eval-closed-loop-poll-judge-and-stats.md)）仅覆盖 5 类信号，偏向“改 Prompt / 核验器 / 路由”，缺少两条在真实运营中同样关键的闭环能力（见 [第 5 讲 § 5.4](../../learning-guide/05-interview-tradeoffs-and-deep-dive.md#54-数据飞轮-20-叙事框架与双回流-tips2026-12-20)）：

1. **知识回流分流**：高频库外拒答（`SAFE_REFUSE_OR_CONFLICT`）或 `OUTDATED_RULE` / `MISSING_CLAUSE` 反馈未单列至 `knowledge_base` 队列（且必须保持“人工核实官方正式通知后走 [ADR-024](ADR-024-incremental-embedding-diff-and-atomic-publish-flip.md) 原子翻牌”，严禁把 AI 对话直接灌回知识库）；
2. **修单题必测同类任务**：[ADR-048](ADR-048-p8-blind-four-arm-eval-and-regression-loop.md) 中 `BLD-SKL-06` 曾出现“单题技能路由 `0/6→6/6` 但提示词互扰致 `DONE 12→8`”，飞轮待审队列尚未自动挂载同桶回归题 ID。

硬约束：不修改任何 Java/前端源码；临时 PG16 容器（`127.0.0.1:55432`，用毕即删）；严禁读取 `02-blind-eval-RESTRICTED/` 或向仓库写入盲测正文与凭证；本次演练通知必须显式标记为 **`SYNTHETIC_DEMO_NOTICE`（非真实校规）**。

## Options Considered

| 方案 | 收益 | 代价 / 风险 |
| --- | --- | --- |
| 方案 1：仅在文档口头补充“双回流”设想 | 零实现成本 | 无可运行脚本、无实库前后对照，无法证实新通知原子翻牌后不串旧年级 |
| **方案 2（采用）：扩展 `eval_flywheel.py` 第 6 信号与 `--registry` 同桶联动 + 在临时 PG16 跑通 4 探针 `before → COEXIST_BY_COHORT 入库 → after` 端到端演练** | 打通“反馈线索 → 人工审核分流 → 原子翻牌 → 年级隔离与零回归验证”最小实证闭环；同时暴露 `EvalCorpus.valid()` 与原始 CLI 字段边界 | 演练通知为合成测试通知；仅 `n=4` 探针验证机制，不代表线上真实流量统计显著性 |
| 方案 3：自动将高频拒答对话总结写入知识库 | 看似全自动 | 严重违反高校规章低容错红线，易引入二次幻觉污染权威知识底座 |

## Decision

采用**方案 2**：

1. **升级 [`eval_flywheel.py`](../../../tools/offline-deepseek-batch/review_ui/eval_flywheel.py)** 并接入 [`.github/workflows/nightly-eval-matrix.yml`](../../../.github/workflows/nightly-eval-matrix.yml)（`--registry tools/offline-deepseek-batch/review_ui/dataset-registry.json`）：
   - 新增第 6 信号 `KNOWLEDGE_GAP_OR_STALE`（命中 `feedbackReason` ∈ `{OUTDATED_RULE, MISSING_CLAUSE}` 或 `outcome == SAFE_REFUSE_OR_CONFLICT` 且 `category` ∈ `{oos_refusal, knowledge_gap, outdated_rule}`）；
   - `_suggested_target()` 支持三分流（`calibration` / `knowledge_base` / `regression`），所有入队项强制 `requiresHumanVerification: true`；
   - 新增 `find_peer_regression_ids()`，从注册表 `REGRESSION` / `CAPABILITY_WEAK_BUCKETS` / `DEV_SPECIALIZED` 层自动挂载最多 3 条同主题回归题（单测 [`test_eval_flywheel_registry.py`](../../../tools/offline-deepseek-batch/tests/test_eval_flywheel_registry.py) `3/3` 通过）。
2. **在全量 `1,281` 切片临时 PG16 上完成 4 探针双回流最小闭环**（`zhku-eval-pg16-tmp`，`qwen-plus-2025-12-01` + `qwen3.7-text-rerank` + `qwen3.7-text-embedding-flash`，共 `20` 次在线调用：`before=9` + `ingest=1` + `after=10`，用毕已销毁容器）：
   - 入库 `zhku_demo_innovation_offset_2025`（`2025.12-demo`，`SYNTHETIC_DEMO_NOTICE`，`applicable_cohorts={2025}`，`--version-mode COEXIST_BY_COHORT --skip-flyway`）：`total_chunks 1,281 → 1,282`、`indexed_entries 1,233 → 1,234`、`superseded=0`、`vector_dims=1024`，既有手册保持 `PUBLISHED / ACTIVE / {ALL}`；
   - **`DL-GAP-2025.C`**：`SAFE_REFUSE_OR_CONFLICT`（`citations=[]`）→ **`DONE / PARTIAL_ANSWER_AND_ABSTAIN`**，准确答出 `3.5` 个公共选修课学分与“第六学期第4周”提交期限；
   - **`DL-PEER-2024.C`**（年级隔离）：`SAFE_REFUSE_OR_CONFLICT` → **`SAFE_REFUSE_OR_CONFLICT`**（`contextKeys=[]`，**零跨年级泄露**）；
   - **`DL-PEER-OOS.C`**（纯库外回归）：`SAFE_REFUSE_OR_CONFLICT` → **`SAFE_REFUSE_OR_CONFLICT`**；
   - **`DL-PEER-EL.C`**（既有规则回归）：`ANSWER`（`clause-0307`, `valid=true`）→ **`ANSWER`**（`clause-0307`, `valid=true`, `errors=[]`）。
3. **如实记录 3 项真实发现的工程边界**：
   - 原始 `RuleAgentEvalBatchCli` 输出 `results.jsonl` 不带 `feedbackReason`/`category`，因此 `eval_flywheel.py` 直跑原始文件得 `selectedCount=0`，须关联反馈/清单后才产出 `2` 条 `knowledge_base` 队列（分别挂接 `WB-XREF-01..03` 与 `WB-OOS-01..03`）；
   - `EvalCorpus.valid(Evidence)`（评测器侧，非生产 `DeterministicCitationVerifier`）限定 `chunk.handbook()==true`（`zhku_student_handbook_2025`），导致 `DL-GAP-2025.C` 的 2 条逐字引文在离线评测汇总中被标 `CITATION_MISMATCH`；经 PG16 SQL 核验两段引文均 `verbatimInSyntheticNotice=true`，且生产侧返回 `status=DONE`；
   - `StructuredHandbookIngestCli` 未传 `--vector-cache-dir` 时打印 `apiBatches=0`，但库内实写 `1024` 维向量（`emb_text_len=12747`），故账本保守计为 `1` 次在线 Embedding 调用。

## Rejected Rationale

- **拒绝方案 1（仅写文档）**：无真实 PG16 前后对比与脚本单测无法验证隔离性。
- **拒绝方案 3（AI 对话自动回灌）**：破坏权威知识底座边界与合规性。

## Revisit Trigger

1. 若后续需用 `RuleAgentEvalBatchCli` 直接评测“手册 + 新增独立官方通知”多文档族语料，将 `EvalCorpus.valid(Evidence)` 放宽至允许已显式注册的 `ACTIVE` 通知文档族（仍保留 `checksum` / `revision` / 逐字偏移强校验）。
2. 当 `StructuredHandbookIngestCli` 在无磁盘缓存路径下需要精确计费审计时，补充统一 `apiBatches` 计数。
3. 待 [`owner-review-bundle-v1.md`](../../../tools/offline-deepseek-batch/review_ui/owner-review-bundle-v1.md) 完成集中人工审阅后，使用真实学校已发布官方通知替换本演练通知重复验证。

## Evidence Links

- [双回流原子翻牌演练报告](../evidence/dual-loop-knowledge-return-and-peer-regression/report.md)
- [聚合指标与飞轮结果](../evidence/dual-loop-knowledge-return-and-peer-regression/metrics.json)
- [8 条前后对照脱敏明细](../evidence/dual-loop-knowledge-return-and-peer-regression/cases.json)
