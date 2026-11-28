# PR 2 混合检索真实 PG16 消融实证报告

- **验证级别**：`REAL_PG16 + SYNTHETIC_VECTOR`（`pgvector/pgvector:0.8.6-pg16-bookworm` 临时容器，V1–V25 全量迁移）
- **向量模式**：`DETERMINISTIC_OFFLINE_TOPIC_VECTOR_1024`（1024 维；重排器离线阶段使用 `NoOpRulePassageReranker`）
- **语料规模**：7 份文档 → PR 2 共切分 265 个父条款 + 5 个子切片（入库 268 条叶子检索向量，含 240 条 2021 级 HNSW 干扰向量）
- **探针数量**：21 条固定探针（覆盖 5 类场景；Real 2025 手册精选条款 + 高干扰/多版本对照条款）
- **HNSW 计划核验**：`true`（真实命中 `idx_retrieval_index_entry_embedding_1024_hnsw`）

## 1. 同库同数据横向消融总表

| 实验组 | Recall@1 | Recall@5 | MRR | 但书完整率 | 跨年级串台数 | 冲突正例召回 | 全集冲突准确率(误报数) | Cat5冲突组准确率 | P50 (ms) | P95 (ms) |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `E0_legacy_baseline` | 0.3810 | 0.6667 | 0.4841 | 0.0000 | 24 | 0.0000 | 0.9048 (0) | 0.5000 | 8.90 | 13.88 |
| `E1_structured_lexical_only` | 0.8095 | 1.0000 | 0.8905 | 1.0000 | 0 | 1.0000 | 1.0000 (0) | 1.0000 | 5.79 | 17.21 |
| `E2_structured_vector_no_iterative` | 0.4762 | 0.6190 | 0.5397 | 0.8000 | 0 | 1.0000 | 1.0000 (0) | 1.0000 | 3.46 | 4.38 |
| `E3_structured_vector_iterative` | 0.6667 | 0.8095 | 0.7302 | 0.8000 | 0 | 1.0000 | 1.0000 (0) | 1.0000 | 3.52 | 4.75 |
| `E4_structured_hybrid_rrf_parent` | 0.7619 | 1.0000 | 0.8468 | 1.0000 | 0 | 1.0000 | 1.0000 (0) | 1.0000 | 9.18 | 20.23 |
| `E5_hybrid_plus_rerank_online` | 1.0000 | 1.0000 | 1.0000 | 1.0000 | 0 | 1.0000 | 1.0000 (0) | 1.0000 | 316.42 | 410.15 |

## 2. 分类别 Recall@5 与串台拆解

| 探针类别 | 样本数 | E0 Recall@5 | E1 仅词法 | E2 关迭代向量 | E3 开迭代向量 | E4 完整混合 | E0 串台 | E4 串台 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `exact_clause_number` | 4 | 0.2500 | 1.0000 | 0.2500 | 0.2500 | 1.0000 | 0 | 0 |
| `confusable_academic_terms` | 5 | 1.0000 | 1.0000 | 1.0000 | 1.0000 | 1.0000 | 0 | 0 |
| `long_clause_proviso_integrity` | 4 | 1.0000 | 1.0000 | 0.7500 | 0.7500 | 1.0000 | 0 | 0 |
| `filtered_hnsw_high_interference` | 4 | 0.0000 | 1.0000 | 0.0000 | 1.0000 | 1.0000 | 20 | 0 |
| `cohort_isolation_and_conflict` | 4 | 1.0000 | 1.0000 | 1.0000 | 1.0000 | 1.0000 | 4 | 0 |

## 3. 各选型组件净收益拆解

1. **PG16 原生词法 + 条款号双向归一化（E4 vs E3）**：在精确条款号与术语混用场景下，`exact_clause_number` 组 Recall@5 从 `E3=0.2500` 提升至 `E4=1.0000`，补足纯向量对孤立条款号不敏感的盲区。
2. **`pgvector 0.8.6` `hnsw.iterative_scan=relaxed_order`（E3 vs E2）**：在 240 条 2021 级高相似度干扰项过滤下，`filtered_hnsw_high_interference` 组 Recall@5 从 `E2=0.0000` 恢复至 `E3=1.0000`，实证关闭迭代扫描会触发 HNSW 前置过滤漏召回。
3. **父子切片保护但书 + 回溯（E4 vs E0）**：`FactAwareChunker` 按 `一、/二、` 机械拆块导致但书完整率仅 `0.0000`；`StructuredRuleChunker` 保护但书并通过 `parent_chunk_id` 回溯完整父条款，但书完整率提升至 `1.0000`。
4. **适用年级硬过滤 + 冲突门控收敛（E4 vs E0 & 修复前后对照）**：跨年级串台数由 `E0=24` 降至 `E4=0`；冲突正例召回率由 `E0=0.0000` 提升至 `E4=1.0000`（Category 5 冲突专题准确率 `1.0000`）。同时通过将 `RuleVersionConflictDetector` 移至重排/Top-K 之后并引入核心竞争窗口（前 5 席）、主导席位（前 2 席）、RRF/Rerank 相对分差比及条款/主题相关性校验，全集误报数相对修复前（提交 `857af33a`：`E1=4`、`E4=8`、全集准确率 `0.6190`）收敛为 `E1=0`、`E4=0`，`E4` 全集冲突准确率提升至 `1.0000`（vs `E0=0.9048`），且未出现残余误报，过度追问（Over-clarification）风险在该数据集已清零。
5. **客观归因：为何当前离线消融中 `E4` MRR（`0.8468`）略低于纯词法 `E1`（`0.8905`）**：离线向量路采用 `DETERMINISTIC_OFFLINE_TOPIC_VECTOR_1024`（`SYNTHETIC_VECTOR`），语义信噪比显著低于真实在线 Embedding，且刻意不编码孤立条款号以暴露稠密向量对条款编号的盲区；叠加当前 21 条探针偏重手册标准术语与条款号，使 `E1` 在精确条款号排序占优。即便如此，`filtered_hnsw_high_interference` 类（含口语转述与 240 条 2021 干扰项）的 Recall@1 已由 `E1=0.5000` 提升至 `E4=0.7500`，证明双路混合对口语转述不可或缺。后续 PR 3 接入真实在线 Embedding 与 `qwen3.7-text-rerank`（`E5`）时，将补充更大比例的口语化/同义转述探针以实测 `E4`/`E5` 相对纯词法的真实语义净增量。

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

## 7. PR 3 在线实测回填（E4 真实向量 + E5 qwen3.7-text-rerank + 14 题口语转述扩展）

- **验证级别**：`REAL_PG16 + REAL_ONLINE_API`
- **实际 Embedding 模型**：`qwen3.7-text-embedding-flash`（`dimensions=1024`，累计消耗 Token=16099）
- **实际 Rerank 模型**：`qwen3.7-text-rerank`（35 题实测生效 `35/35`，降级 `0`）

### 7.1 PR 2 原 21 题真实公网回填对照

| 实验组 | Recall@1 | Recall@5 | MRR | 但书完整率 | 跨年级串台 | 冲突正例召回 | 全集冲突准确率(误报) | P50 (ms) | P95 (ms) |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `E4_real_embedding_hybrid` | 0.8095 | 1.0000 | 0.8968 | 1.0000 | 0 | 0.5000 | 0.9524 (0) | 152.39 | 181.99 |
| `E5_hybrid_plus_rerank_online` | 1.0000 | 1.0000 | 1.0000 | 1.0000 | 0 | 1.0000 | 1.0000 (0) | 316.42 | 410.15 |

### 7.2 新增 14 题口语转述扩展 & 35 题全集净增量（E1 仅词法 vs E4 真实向量 vs E5 在线重排）

| 数据范围 | 实验组 | Recall@1 | Recall@5 | MRR | 跨年级串台 | P50 (ms) | P95 (ms) |
| --- | --- | ---: | ---: | ---: | ---: | ---: | ---: |
| 14题口语转述 | `E1_colloquial_14` | 0.6429 | 0.9286 | 0.7619 | 0 | 8.17 | 22.43 |
| 14题口语转述 | `E4_colloquial_14` | 0.7857 | 1.0000 | 0.8810 | 0 | 141.92 | 161.72 |
| 14题口语转述 | `E5_colloquial_14` | 1.0000 | 1.0000 | 1.0000 | 0 | 326.25 | 382.34 |
| 35题合并全集 | `E1_all_35` | 0.7429 | 0.9714 | 0.8390 | 0 | 9.11 | 28.51 |
| 35题合并全集 | `E4_all_35` | 0.8000 | 1.0000 | 0.8905 | 0 | 149.17 | 181.99 |
| 35题合并全集 | `E5_all_35` | 1.0000 | 1.0000 | 1.0000 | 0 | 323.05 | 410.15 |

完整逐题 Top-3 与重排前后分数对比见 [online_ablation_cases.json](online_ablation_cases.json) 与 [metrics.json](metrics.json)。
