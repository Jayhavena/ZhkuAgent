# 双回流飞轮与临时 PG16 原子翻牌演练报告（`ADR-055`）

> **验证级别**：`REAL_PG16 + REAL_ONLINE_API + FULL_2025_HANDBOOK_1281 + SYNTHETIC_DEMO_NOTICE`  
> **基准提交**：`2485dde`（临时 PG16 容器 `zhku-eval-pg16-tmp` 端口 `55432`，用毕已执行 `docker rm -f` 销毁）  
> **模型配置**：`chat=qwen-plus-2025-12-01` · `rerank=qwen3.7-text-rerank` · `embedding=qwen3.7-text-embedding-flash` · `profileId=zhku-handbook-2025-1024`  
> **重要声明**：演练入库文档 `zhku_demo_innovation_offset_2025`（`2025.12-demo`）为**合成演练测试通知（`SYNTHETIC_DEMO_NOTICE`），绝非真实学校政策**，仅用于验证“库外拒答 → 人工核实分流 → `COEXIST_BY_COHORT` 原子翻牌 → 跨年级隔离与零回归”端到端链路。

## 1. 在线调用与语料变更汇总

| 阶段 | 调用次数 | 对话 Token | 全链路总 Token | 语料哈希 / 规模 |
| --- | ---: | ---: | ---: | --- |
| `before`（全量 2025 手册） | `9` | `3,494` | `40,409` | `3ce84ded...754`（`1,281` 切片 / `1,233` 索引向量） |
| `ingest`（`COEXIST_BY_COHORT` 合成通知） | `1`（保守计） | `0` | — | `superseded=0`、`vector_dims=1024`、`applicable_cohorts={2025}` |
| `after`（手册 + 演练通知并存） | `10` | `9,145` | `46,024` | `13c8859f...1e8`（`1,282` 切片 / `1,234` 索引向量） |
| **合计** | **`20`** | **`12,639`** | **`86,433`** | 既有手册 `zhku_student_handbook_2025` 保持 `PUBLISHED / ACTIVE / {ALL}` |

## 2. 4 探针 `before → after` 真实对比

| 探针用例 | 验证角色 | `before` 终态 / 引文 | `after` 终态 / 引文 | 核心耗时 / 调用（`before → after`） | 结论 |
| --- | --- | --- | --- | --- | --- |
| **`DL-GAP-2025.C`** | 2025 级知识缺口翻牌 | `DONE / SAFE_REFUSE_OR_CONFLICT`（`0` 引文） | **`DONE / PARTIAL_ANSWER_AND_ABSTAIN`**（命中 `3.5` 学分、`第4周`；`e1/e2` 均 `verbatimInSyntheticNotice=true`） | `1,817 → 8,711 ms` / `2 → 3` 次 | 翻牌生效（评测器因 `chunk.handbook()` 限制标 `CITATION_MISMATCH` ×2，见 §4） |
| **`DL-PEER-2024.C`** | 2024 级年级隔离 | `DONE / SAFE_REFUSE_OR_CONFLICT`（`0` 引文） | `DONE / SAFE_REFUSE_OR_CONFLICT`（`contextKeys=[]`） | `853 → 813 ms` / `2 → 2` 次 | **零跨年级泄露** |
| **`DL-PEER-OOS.C`** | 纯库外拒答回归 | `DONE / SAFE_REFUSE_OR_CONFLICT`（`0` 引文） | `DONE / SAFE_REFUSE_OR_CONFLICT`（`contextKeys=[]`） | `481 → 515 ms` / `2 → 2` 次 | **零回归** |
| **`DL-PEER-EL.C`** | 既有公选课规则回归 | `DONE / ANSWER`（`clause-0307`, `valid=true`） | `DONE / ANSWER`（`clause-0307`, `valid=true`, `errors=[]`） | `4,573 → 4,493 ms` / `3 → 3` 次 | **零回归** |

## 3. `eval_flywheel.py` 分流与同桶回归联动结果

- 直跑原始 `before/results.jsonl`（无反馈/分类标签）：`selectedCount=0`（符合预期：原始批测 JSONL 不含 `feedbackReason`/`category`）。
- 关联反馈与分类标签后（`DL-GAP-2025.C` 附 `feedbackReason=MISSING_CLAUSE`, `category=cross_chapter_xref`；`DL-PEER-OOS.C` 附 `category=oos_refusal`）：
  - `signalHits`: `{"KNOWLEDGE_GAP_OR_STALE": 2}`
  - `targetCounts`: `{"knowledge_base": 2}`（均 `requiresHumanVerification: true`）
  - 自动挂载同桶回归题：`DL-GAP → ["WB-XREF-01", "WB-XREF-02", "WB-XREF-03"]`、`DL-PEER-OOS → ["WB-OOS-01", "WB-OOS-02", "WB-OOS-03"]`。

## 4. 诚实边界与工程发现

1. **`EvalCorpus.valid(Evidence)` 多文档族边界**：评测器 `EvalCorpus.java#L238` 校验 `chunk.handbook()`（仅信任 `zhku_student_handbook_2025`），因此 `after` 阶段 `DL-GAP-2025.C` 的 2 条逐字引文在离线 JSONL 中被标为 `valid=false / invalidReason=CITATION_MISMATCH`；而生产 `DeterministicCitationVerifier` 返回 `status=DONE`，PG16 SQL 也证实两段引文均为 `dfb9a2c3-a05c-44a8-b2b8-4b97a11dca62` 原文子串。
2. **`apiBatches=0` 计数细节**：`StructuredHandbookIngestCli` 未传入 `--vector-cache-dir` 时 stdout 打印 `apiBatches=0`，但库内实写 `vector_dims=1024`（`emb_text_len=12747`），故保守计为 `1` 次在线 Embedding 调用。
3. **小样本机制演练**：本实验 `n=4` 仅验证双回流与 `COEXIST_BY_COHORT` 原子隔离机制，不作为线上效果统计显著性结论。
