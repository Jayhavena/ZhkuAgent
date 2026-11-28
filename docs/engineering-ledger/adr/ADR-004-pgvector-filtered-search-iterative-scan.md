# ADR-004: pgvector 0.8.6 带硬过滤的向量召回采用 `hnsw.iterative_scan = relaxed_order`

- **状态**：Accepted（PR 2 已落地）
- **日期**：2026-11-28
- **关联代码与迁移**：`knowledge/src/main/resources/db/migration/V25__add_structured_rule_chunk_and_hybrid_retrieval.sql`、`PgHybridRuleRetriever.java`、`JdbcStructuredRuleIngestor.java`

## 1. Context & Constraints

- **业务目标**：规则问答必须按适用年级（`applicable_cohorts @> ARRAY['ALL'] OR applicable_cohorts @> ARRAY[cohort]`）、生效状态（`effective_status = 'ACTIVE'`）、文档族（`doc_family_id`）及学生可见权限做硬过滤，绝不允许召回其他年级或已废止规则充数。
- **硬约束**：
  1. 早期 `V9` 建表时 `retrieval_index_entry.embedding` 未声明固定维度（`vector`），无法直接建立 pgvector HNSW 索引（pgvector 要求固定维度列如 `vector(1024)`），且既有 `V9` 离线测试仍使用 3 维/多维度无约束向量，不能直接破坏旧列；
  2. HNSW 索引在 `pgvector < 0.8` 存在经典的 **Filtered HNSW Under-recall（过滤漏召回）** 缺陷：当 `WHERE` 选择率低且存在大量更高相似度的被过滤邻近节点时，图遍历到达 `ef_search`（默认 40）即终止，可能返回 0 条结果；
  3. 查询向量生成属于外部模型 HTTP I/O，不得放进 DB 事务；但 `hnsw.iterative_scan` GUC 必须在单次查询短只读事务内设置并自动还原。

## 2. Options Considered

| 候选方案 | 严苛过滤下召回能力 | 资源与查询延迟 | 运维复杂度 | 可逆性 |
| --- | --- | --- | --- | --- |
| **方案 A（选型）：`embedding_1024 vector(1024)` 部分 HNSW 索引 + SQL 前置硬过滤 + `SET LOCAL hnsw.iterative_scan = relaxed_order`** | 真实 PG16 240 条干扰项实测：Category 4 召回率从关闭迭代扫描时的 `0.0000` 恢复至 `1.0000`（零跨年级串台） | 近似图索引；`E3` 实测 P50=`3.52ms`、P95=`4.75ms` | **低**：`pgvector 0.8.6` 原生参数 + 单行 `SET LOCAL` | **极高**：`SET LOCAL` 事务级生效；旧 `embedding` 列完整保留 |
| **方案 B（弃选）：标准 HNSW Top-K 后置过滤（Post-filtering）** | 当 Top-40 均被其它年级或 `SUPERSEDED` 条款占据时，过滤后直接返回空集（实测 `E2` Category 4 Recall@5=`0.0000`） | 低延迟但召回严重失真；靠无脑调大 `ef_search=500` 会拖慢所有无过滤查询 | **低**：无需迭代扫描 | **高**：可随时切换 |
| **方案 C（弃选）：放弃向量索引，全量精确全表扫描（Exact SeqScan）** | 100% 精确近邻，无过滤漏召回 | 随切片数增长呈 $O(N \cdot d)$ 线性恶化；每新增一年级全套培养方案/通知，全库余弦扫描 CPU 占用成倍上升 | **极低**：不建 HNSW 索引 | **高**：随时补建索引 |

## 3. Decision

采用 **方案 A**：在 `V25` 增量保留原 `embedding` 列兼容性的同时，新增定维 `embedding_1024 vector(1024)` 与部分 HNSW 索引，并在 `PgHybridRuleRetriever` 向量查询短只读事务内开启 `pgvector 0.8.6` 迭代扫描：

- **增量 Schema 与部分索引**（[`knowledge/src/main/resources/db/migration/V25__add_structured_rule_chunk_and_hybrid_retrieval.sql`](../../../knowledge/src/main/resources/db/migration/V25__add_structured_rule_chunk_and_hybrid_retrieval.sql)）：
  - `retrieval_index_entry` 新增冗余过滤列（`doc_family_id`、`doc_version`、`applicable_cohorts`、`effective_status`）及 `embedding_1024 vector(1024)`；
  - 建立部分 HNSW 索引 `idx_retrieval_index_entry_embedding_1024_hnsw ON retrieval_index_entry USING hnsw (embedding_1024 vector_cosine_ops) WITH (m = 16, ef_construction = 64) WHERE embedding_1024 IS NOT NULL`。
- **事务外算向量 + 短事务迭代扫描**（[`knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/PgHybridRuleRetriever.java`](../../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/PgHybridRuleRetriever.java)）：
  - 在只读短事务外先调用 `EmbeddingClient.embed()`；
  - 事务内设置 `connection.setAutoCommit(false); connection.setReadOnly(true);` 并执行 `SET LOCAL hnsw.iterative_scan = relaxed_order;`；
  - 内层子查询先按前置硬过滤（`profile`、`COMPLETED`、`ACTIVE`、`STUDENT_VISIBLE`、`applicable_cohorts`）放宽拉取 `max(candidateLimit * 2, 24)` 个 HNSW 候选，外层再按精确 `cosine_distance ASC, chunk_id ASC` 重排截断至 `candidateLimit`（弥补 `relaxed_order` 允许微弱距离乱序的确定性尾差）。

## 4. Rejected Rationale

- **为什么否决常规 Top-K 后置过滤**：我们的真实 PG16 消融（`E2` 关闭迭代扫描 vs `E3` 开启迭代扫描）已实证：在 240 条高相似度 `2021` 级历史条款干扰下，`hnsw.iterative_scan = off` 在遍历 40 个被过滤节点后直接返回 0 条结果（Category 4 Recall@5=`0.0000`），且人工放大 `LIMIT` 也无法阻止 HNSW 停止扩展。
- **为什么否决放弃向量索引**：当前单校核心规章虽然只有数千条，但引入培养方案按学院/专业/年级拆分后向量行会迅速跨过万级门槛；提前在 `V25` 确立 `vector(1024)` HNSW + 迭代扫描机制，可保证未来多学院多版本并存时仍保持亚 10ms 级延迟。

## 5. Revisit Trigger

当出现以下任一情况时重新评估索引参数或过滤策略：

1. 单一 `applicable_cohort` 占比低于全库向量的 **1%**（极端稀疏过滤）导致 `relaxed_order` 仍触发 `hnsw.max_scan_tuples` 截断或扫描耗时突破 **50ms**——此时应评估把高选择率分区字段拆分为按 `doc_family_id` 或 `cohort` 的部分 HNSW 索引 / 表分区，或调优 `hnsw.scan_mem_multiplier`；
2. 更换非 1024 维的在线 Embedding 模型（需同步迁移新定维列并重建 HNSW）。

## 6. Evidence Links

- PR 2 消融报告与 HNSW EXPLAIN 核验：[`docs/engineering-ledger/evidence/pr02-hybrid-retrieval/report.md`](../evidence/pr02-hybrid-retrieval/report.md)、[`docs/engineering-ledger/evidence/pr02-hybrid-retrieval/metrics.json`](../evidence/pr02-hybrid-retrieval/metrics.json)
- HNSW 计划与迭代扫描防漏召回实测（`RuleHybridRetrievalTempDbTest` & `RuleHybridRetrievalAblationTempDbTest`；刷新账本证据时附加 `-Dzhku.ablation.writeLedger=true`，不传则写至 `knowledge/target/ablation-evidence/`）：
  ```bash
  ZHKU_DB_PASSWORD="$TEMP_PW" ./mvnw -pl knowledge -Dmaven.repo.local=/mnt/c/Users/nangua/.m2/repository -o test \
    -Dzhku.db.url=jdbc:postgresql://127.0.0.1:55438/zhkuagent_rulecheck_e2e \
    -Dzhku.ablation.writeLedger=true \
    -Dtest=RuleHybridRetrievalTempDbTest,RuleHybridRetrievalAblationTempDbTest
  ```
