# PR 2 混合检索真实 PG16 消融实证报告

- **验证级别**：`REAL_PG16 + SYNTHETIC_VECTOR`（`pgvector/pgvector:0.8.6-pg16-bookworm` 临时容器，V1–V25 全量迁移）
- **向量模式**：`DETERMINISTIC_OFFLINE_TOPIC_VECTOR_1024`（1024 维；重排器离线阶段使用 `NoOpRulePassageReranker`）
- **语料规模**：7 份文档 → PR 2 共切分 265 个父条款 + 5 个子切片（入库 268 条叶子检索向量，含 240 条 2021 级 HNSW 干扰向量）
- **探针数量**：21 条固定探针（覆盖 5 类场景；Real 2025 手册精选条款 + 高干扰/多版本对照条款）
- **HNSW 计划核验**：`true`（真实命中 `idx_retrieval_index_entry_embedding_1024_hnsw`）

## 1. 同库同数据横向消融总表

| 实验组 | Recall@1 | Recall@5 | MRR | 但书完整率 | 跨年级串台数 | 冲突正例召回 | 全集冲突准确率(误报数) | Cat5冲突组准确率 | P50 (ms) | P95 (ms) |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `E0_legacy_baseline` | 0.3810 | 0.6667 | 0.4841 | 0.0000 | 23 | 0.0000 | 0.9048 (0) | 0.5000 | 8.88 | 10.97 |
| `E1_structured_lexical_only` | 0.8095 | 1.0000 | 0.8905 | 1.0000 | 0 | 1.0000 | 0.8095 (4) | 1.0000 | 5.45 | 14.60 |
| `E2_structured_vector_no_iterative` | 0.4286 | 0.6190 | 0.5159 | 0.8000 | 0 | 1.0000 | 0.6190 (8) | 1.0000 | 3.21 | 4.21 |
| `E3_structured_vector_iterative` | 0.6190 | 0.8095 | 0.7063 | 0.8000 | 0 | 1.0000 | 0.6190 (8) | 1.0000 | 3.17 | 3.87 |
| `E4_structured_hybrid_rrf_parent` | 0.8095 | 1.0000 | 0.8746 | 1.0000 | 0 | 1.0000 | 0.6190 (8) | 1.0000 | 7.29 | 17.41 |
| `E5_hybrid_plus_rerank_online` | `PENDING_ONLINE_EVAL` | `PENDING_ONLINE_EVAL` | `PENDING_ONLINE_EVAL` | `PENDING_ONLINE_EVAL` | `PENDING_ONLINE_EVAL` | `PENDING_ONLINE_EVAL` | `PENDING_ONLINE_EVAL` | `PENDING_ONLINE_EVAL` | - | - |

## 2. 分类别 Recall@5 与串台拆解

| 探针类别 | 样本数 | E0 Recall@5 | E1 仅词法 | E2 关迭代向量 | E3 开迭代向量 | E4 完整混合 | E0 串台 | E4 串台 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `exact_clause_number` | 4 | 0.2500 | 1.0000 | 0.2500 | 0.2500 | 1.0000 | 0 | 0 |
| `confusable_academic_terms` | 5 | 1.0000 | 1.0000 | 1.0000 | 1.0000 | 1.0000 | 0 | 0 |
| `long_clause_proviso_integrity` | 4 | 1.0000 | 1.0000 | 0.7500 | 0.7500 | 1.0000 | 0 | 0 |
| `filtered_hnsw_high_interference` | 4 | 0.0000 | 1.0000 | 0.0000 | 1.0000 | 1.0000 | 20 | 0 |
| `cohort_isolation_and_conflict` | 4 | 1.0000 | 1.0000 | 1.0000 | 1.0000 | 1.0000 | 3 | 0 |

## 3. 各选型组件净收益拆解

1. **PG16 原生词法 + 条款号双向归一化（E4 vs E3）**：在精确条款号与术语混用场景下，`exact_clause_number` 组 Recall@5 从 `E3=0.2500` 提升至 `E4=1.0000`，补足纯向量对孤立条款号不敏感的盲区。
2. **`pgvector 0.8.6` `hnsw.iterative_scan=relaxed_order`（E3 vs E2）**：在 240 条 2021 级高相似度干扰项过滤下，`filtered_hnsw_high_interference` 组 Recall@5 从 `E2=0.0000` 恢复至 `E3=1.0000`，实证关闭迭代扫描会触发 HNSW 前置过滤漏召回。
3. **父子切片保护但书 + 回溯（E4 vs E0）**：`FactAwareChunker` 按 `一、/二、` 机械拆块导致但书完整率仅 `0.0000`；`StructuredRuleChunker` 保护但书并通过 `parent_chunk_id` 回溯完整父条款，但书完整率提升至 `1.0000`。
4. **适用年级硬过滤 + 多版本冲突检测（E4 vs E0）**：跨年级串台数由 `E0=23` 降至 `E4=0`；冲突正例召回率由 `E0=0.0000` 提升至 `E4=1.0000`（Category 5 冲突专题准确率 `1.0000`）。同时消融真实暴露出 PR 2 现行实现的一个可量化工程边界：`PgHybridRuleRetriever.retrieve()` 在 `candidateLimit=20` 粗召回池而非 `topK=5` 上运行 `RuleVersionConflictDetector`，导致在全库多文档并存时，未声明年级的非冲突探针（`P01`–`P13`）中有 `8` 条因尾部第 6–20 名偶发命中不同年级学分条款而产生冲突误报（全集 21 题准确率 `E4=0.6190` vs `E0=0.9048`）。该实证发现已记录至 `ADR-005` 的 `Revisit Trigger`，留待 PR 3 收敛冲突检测作用域至 `topK` 或显著分数阈值。

## 4. 典型对照快照摘要

- **`P01`**（`exact_clause_number`）：第10条规定了什么 → 归因：`[CLAUSE_NO_BIDIRECTIONAL_NORMALIZATION, LEXICAL_BOOST_OVER_DENSE_BLIND_SPOT]`
- **`P03`**（`exact_clause_number`）：第24条关于必修和专选重修缓考有哪些除外情形 → 归因：`[CLAUSE_NO_BIDIRECTIONAL_NORMALIZATION, LEXICAL_BOOST_OVER_DENSE_BLIND_SPOT, PROVISO_DETACHED_IN_E0_RECOVERED_BY_PARENT_BACKTRACK]`
- **`P05`**（`confusable_academic_terms`）：公共选修课挂科能不能重修或办理缓考 → 归因：`[ACADEMIC_GLOSSARY_AND_HYBRID_RRF]`
- **`P10`**（`long_clause_proviso_integrity`）：毕业班最后一学期只缺少量专业选修学分有没有重修替代考核的例外 → 归因：`[PROVISO_DETACHED_IN_E0_RECOVERED_BY_PARENT_BACKTRACK]`
- **`P11`**（`long_clause_proviso_integrity`）：缺课超过三分之一取消考试资格有没有免听或竞赛请假的例外 → 归因：`[PROVISO_DETACHED_IN_E0_RECOVERED_BY_PARENT_BACKTRACK]`
- **`P14`**（`filtered_hnsw_high_interference`）：2024级卓越农林实验班双导师和产教融合学分要求 → 归因：`[HNSW_UNDER_RECALL_RECOVERED_BY_ITERATIVE_SCAN]`
- **`P16`**（`filtered_hnsw_high_interference`）：2024级想去外校交流一学期，至少要修够多少分 → 归因：`[HNSW_UNDER_RECALL_RECOVERED_BY_ITERATIVE_SCAN, PARAPHRASE_GAP_BRIDGED_BY_VECTOR]`
- **`P20`**（`cohort_isolation_and_conflict`）：本科生每学期总修读学分上限是多少 → 归因：`[COHORTLESS_MULTI_VERSION_CONFLICT_INTERCEPTED]`

详见完整 Top-3 对比数据：[cases.json](cases.json)、[metrics.json](metrics.json) 与 [probe_queries.json](probe_queries.json)。

## 5. 未验证边界声明（诚实披露）

- 本次实测的 1024 维向量由 `DETERMINISTIC_OFFLINE_TOPIC_VECTOR_1024` 确定性生成，未调用公网 DashScope Embedding API。
- `E5_hybrid_plus_rerank_online`（`qwen3.7-text-rerank`）保持 `PENDING_ONLINE_EVAL`：代码适配与超时/429/缺密钥降级已通过本地回环 HTTP 合同测试，公网精排增益需在 PR 3 凭 `DASHSCOPE_API_KEY` 实测补录。
- 为在 ~260 条切片规模下强制触发 PG16 走入 `idx_retrieval_index_entry_embedding_1024_hnsw`（而非小表顺序扫或 B-tree + Sort），`E2`–`E4` 向量路在消融测试中开启了 `enable_seqscan=off` / `enable_bitmapscan=off` / `enable_sort=off`，生产默认配置保持 `forceHnswIndexPlan=false`。

## 6. 一键复现命令

```bash
# 1. 启动一次性 PG16 临时容器（避开 54329 演示库，使用随机端口与环境密码）
TEMP_PW=$(cat /proc/sys/kernel/random/uuid)
docker run -d --name zhku-ablation-pg16 -p 127.0.0.1:55438:5432 \
  -e POSTGRES_USER=zhkuagent -e POSTGRES_DB=zhkuagent_rulecheck_e2e \
  -e POSTGRES_PASSWORD="$TEMP_PW" pgvector/pgvector:0.8.6-pg16-bookworm

# 2. 运行真实 PG16 消融评测并刷新账本证据包（不传 -Dzhku.ablation.writeLedger=true 时写入 knowledge/target/ablation-evidence，避免污染 Git 账本）
ZHKU_DB_PASSWORD="$TEMP_PW" ./mvnw -pl knowledge \
  -Dmaven.repo.local=/mnt/c/Users/nangua/.m2/repository -o test \
  -Dzhku.db.url=jdbc:postgresql://127.0.0.1:55438/zhkuagent_rulecheck_e2e \
  -Dzhku.ablation.writeLedger=true \
  -Dtest=RuleHybridRetrievalAblationTempDbTest

# 3. 清理临时容器
docker rm -f zhku-ablation-pg16
```
