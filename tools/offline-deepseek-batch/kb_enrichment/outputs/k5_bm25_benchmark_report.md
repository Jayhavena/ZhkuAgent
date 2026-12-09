# K5 离线 BM25 检索扫参报告

- 生成时间：`2026-12-05T06:24:28Z`
- 脚本：`tools/offline-deepseek-batch/kb_enrichment/run_k5_offline_bm25_grid.py`
- 总耗时：90.83 秒
- 配置数：72
- 评测集：Set A 3106 条；Set B 149 对
- 验证级别：`LOCAL_OFFLINE_BM25`；未调用公网 API、未连接数据库、未使用向量模型。

## 1. 输入与隔离剔除

| 输入 | 路径 | SHA-256 前 16 位 |
| --- | --- | --- |
| 2025 切片 | `artifacts/deepseek-batch-20261204/inputs/chunks_2025.jsonl` | `e7caf564da0c5ee1` |
| 离线口语问法 | `artifacts/deepseek-batch-20261204/outputs/offline_retrieval_queries_2025.jsonl` | `2ae0a1ce46bcfb59` |
| 2C 强干扰对 | `artifacts/deepseek-batch-20261204/outputs/stage2_normalized_candidates.jsonl` | `b786fb033112935b` |
| 跨仓泄漏审计 | `artifacts/deepseek-batch-20261204/outputs/audit/cross_warehouse_leakage_v2.json` | `54b1505aae8829bd` |
| K1 同义词词典（已接入） | `artifacts/deepseek-batch-20261204/kb_enrichment/outputs/campus_synonym_lexicon_v1.json` | `b2b9e7bc511024f6` |
| K3 邻接图谱（已接入） | `artifacts/deepseek-batch-20261204/kb_enrichment/outputs/proviso_and_ref_adjacency_v1.json` | `9806bdd080b64280` |

报告候选条款：7 个，`clause-0302, clause-0303, clause-0304, clause-0305, clause-0306, clause-0308, clause-0309`；与审计预期 7 一致：True。

Set A 剔除：
- target 属于报告候选：12 条（涉及 4 个条款）；
- query 与 target 中文 2-gram Jaccard > 0.35：2 条（预期 2 条，一致：True）。
  - `qA-clause-0264-03`（clause-0264，Jaccard=0.469388）：各教学单位是不是要负责检查自己学院的监考和学生考试情况，并做考场管理的检查评估？
  - `qA-clause-0656-03`（clause-0656，Jaccard=0.384615）：入伍资助资金不够还国家助学贷款时，学生需要跟银行重新签还款计划吗？
- 剩余：3106 条。

Set B 剔除：
- target 或 distractor 属于报告候选：1 对；剩余 149 对。
  - `2C-stage2c-0040`（target=clause-0303，distractor=clause-0304）。

## 2. 实现与评测口径

- BM25：`idf = ln(1 + (N - df + 0.5) / (df + 0.5))`，`score = Σ idf * tf*(k1+1) / (tf + k1*(1 - b + b*dl/avgdl))`。
- 文档文本：优先 `text`，缺失时拼接 `sentences`；tie-break 按 chunkIndex 升序。
- Set A：Recall@1/5/10、MRR@10；目标不在 top-10 时 MRR 记 0。
- Set B：在 top-10 内 target 排名严格优于 distractor 才算成功；target 未召回或两者都未召回均记失败。
- 邻接扩展：BM25 top-10 作为种子，对 K3 的 `CHILD_PARENT`（父子，双向）与 `PROVISO_COMPANION`（但书，双向）companion 以 `seed_score * 0.5` 折扣插入；同一 companion 取最大贡献，同分时但书优先；已在 top-10 的文档不重复加分；仅一跳，不迭代传播。`CHILD_SIBLING` 与 `CROSS_REFERENCE` 不纳入默认轴。
- query 扩展：`k1_freq2` 使用 highConfidence 中 freq>=2 的条目，`k1_freq3` 使用 freq>=3 的子集；仅追加 formalTerm，不改写原问法。
- **jieba 不可用**：本机 import 失败，`jieba_plus_char2gram` 已优雅跳过；未执行 `pip install`。

## 3. 基线 vs 同义词扩展 vs 邻接扩展

参考点：`char_1_2gram`，k1=1.5，b=0.75。同一参考点下逐项开关，便于看净收益。

| 分词器 | k1 | b | query_expansion | adjacency | Set A Recall@5 | Set A MRR@10 | Set B TargetBeatsDistractorRate | Set B TargetRecall@5 | 单配置耗时(s) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| char_1_2gram | 1.5 | 0.75 | none | none | 0.8551 | 0.7149 | 0.5235 | 0.6779 | 2.23 |
| char_1_2gram | 1.5 | 0.75 | none | k3_adjacency | 0.8551 | 0.7149 | 0.5235 | 0.6779 | 2.27 |
| char_1_2gram | 1.5 | 0.75 | k1_freq2 | none | 0.8516 | 0.7111 | 0.5235 | 0.6779 | 2.11 |
| char_1_2gram | 1.5 | 0.75 | k1_freq2 | k3_adjacency | 0.8516 | 0.7111 | 0.5235 | 0.6779 | 2.14 |
| char_1_2gram | 1.5 | 0.75 | k1_freq3 | none | 0.8516 | 0.7129 | 0.5101 | 0.6711 | 2.22 |
| char_1_2gram | 1.5 | 0.75 | k1_freq3 | k3_adjacency | 0.8516 | 0.7129 | 0.5101 | 0.6711 | 2.25 |

邻接净变化（同参考点，none→k3_adjacency）：Set A Recall@5 +0.0000，MRR@10 +0.0000，Set B TargetBeatsDistractorRate +0.0000。
本次 K3 强制伴随以同条父子/但书块为主，BM25 词法上已高度重合；折扣插入主要影响 top-10 边缘，净收益很小甚至为零，这是实测结果而非正向假设。

## 4. 最优配置

| 目标 | 配置 | 指标值 |
| --- | --- | --- |
| Set A Recall@5 | `char_1_2gram__k1-1.5__b-0.75__qe-none__adj-k3_adjacency` | 0.8551 |
| Set A MRR@10 | `char_1_2gram__k1-1.2__b-0.75__qe-none__adj-k3_adjacency` | 0.7174 |
| Set B TargetBeatsDistractorRate | `char_1_2gram__k1-1.2__b-0.5__qe-k1_freq2__adj-k3_adjacency` | 0.5436 |
| Set B TargetRecall@5 | `char_1_2gram__k1-1.8__b-0.75__qe-k1_freq3__adj-k3_adjacency` | 0.6913 |

同值按 configId 字典序稳定取第一个；没有把 Set A 与 Set B 加权合并。

### Set A Recall@5 前 10 配置

| 分词器 | k1 | b | query_expansion | adjacency | Recall@5 | MRR@10 | Beats | TargetRecall@5 | 耗时(s) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| char_1_2gram | 1.5 | 0.75 | none | k3_adjacency | 0.8551 | 0.7149 | 0.5235 | 0.6779 | 2.27 |
| char_1_2gram | 1.5 | 0.75 | none | none | 0.8551 | 0.7149 | 0.5235 | 0.6779 | 2.23 |
| char_1_2gram | 1.8 | 0.75 | none | k3_adjacency | 0.8535 | 0.7120 | 0.5235 | 0.6913 | 2.16 |
| char_1_2gram | 1.8 | 0.75 | none | none | 0.8535 | 0.7119 | 0.5235 | 0.6913 | 2.13 |
| char_1_2gram | 1.2 | 0.75 | none | k3_adjacency | 0.8522 | 0.7174 | 0.5369 | 0.6779 | 2.03 |
| char_1_2gram | 1.2 | 0.75 | none | none | 0.8522 | 0.7174 | 0.5369 | 0.6779 | 2.00 |
| char_1_2gram | 1.5 | 0.75 | k1_freq2 | k3_adjacency | 0.8516 | 0.7111 | 0.5235 | 0.6779 | 2.14 |
| char_1_2gram | 1.5 | 0.75 | k1_freq2 | none | 0.8516 | 0.7111 | 0.5235 | 0.6779 | 2.11 |
| char_1_2gram | 1.5 | 0.75 | k1_freq3 | k3_adjacency | 0.8516 | 0.7129 | 0.5101 | 0.6711 | 2.25 |
| char_1_2gram | 1.5 | 0.75 | k1_freq3 | none | 0.8516 | 0.7129 | 0.5101 | 0.6711 | 2.22 |

### Set B TargetBeatsDistractorRate 前 10 配置

| 分词器 | k1 | b | query_expansion | adjacency | Recall@5 | MRR@10 | Beats | TargetRecall@5 | 耗时(s) |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| char_1_2gram | 1.2 | 0.5 | k1_freq2 | k3_adjacency | 0.8191 | 0.6736 | 0.5436 | 0.6644 | 2.08 |
| char_1_2gram | 1.2 | 0.5 | k1_freq2 | none | 0.8191 | 0.6736 | 0.5436 | 0.6644 | 2.04 |
| char_1_2gram | 1.2 | 0.75 | k1_freq2 | k3_adjacency | 0.8477 | 0.7148 | 0.5436 | 0.6711 | 2.06 |
| char_1_2gram | 1.2 | 0.75 | k1_freq2 | none | 0.8477 | 0.7148 | 0.5436 | 0.6711 | 2.03 |
| char_1_2gram | 1.5 | 0.5 | k1_freq2 | k3_adjacency | 0.8146 | 0.6673 | 0.5436 | 0.6779 | 2.16 |
| char_1_2gram | 1.5 | 0.5 | k1_freq2 | none | 0.8146 | 0.6673 | 0.5436 | 0.6779 | 2.12 |
| char_1_2gram | 1.8 | 0.5 | k1_freq2 | k3_adjacency | 0.8100 | 0.6607 | 0.5436 | 0.6711 | 2.24 |
| char_1_2gram | 1.8 | 0.5 | k1_freq2 | none | 0.8100 | 0.6607 | 0.5436 | 0.6711 | 2.17 |
| char_1_2gram | 1.2 | 0.75 | none | k3_adjacency | 0.8522 | 0.7174 | 0.5369 | 0.6779 | 2.03 |
| char_1_2gram | 1.2 | 0.75 | none | none | 0.8522 | 0.7174 | 0.5369 | 0.6779 | 2.00 |

### 分词器对比（参考点）

| 分词器 | Set A Recall@5 | Set A MRR@10 | Set B TargetBeatsDistractorRate | Set B TargetRecall@5 |
| --- | --- | --- | --- | --- |
| char_2gram | 0.8194 | 0.6769 | 0.5235 | 0.6644 |
| char_1_2gram | 0.8551 | 0.7149 | 0.5235 | 0.6779 |

## 5. 扩展生效统计

| query_expansion | 扩展 query 数 | 追加词次数 |
| --- | --- | --- |
| none | 0 | 0 |
| k1_freq2 | 517 | 629 |
| k1_freq3 | 225 | 246 |

K3 图谱默认轴只含 `CHILD_PARENT`（父子）与 `PROVISO_COMPANION`（但书），兄弟/跨引不纳入。源节点 188 个；关系内唯一有向边合计 422 条（父子 280 + 但书 142），跨关系重叠 136 条；合并去重后有向边 286 条、无向对 143 对；非法/越界 ID 0 个。

| relation | 源节点数 | 有向边数 | 无向对 | 触发 query 数 | 插入次数 | 不同插入 chunk 数 |
| --- | --- | --- | --- | --- | --- | --- |
| CHILD_PARENT（父子） | 188 | 280 | 140 | 2044 | 4 | 3 |
| PROVISO_COMPANION（但书） | 104 | 142 | 71 | 1501 | 11 | 6 |

参考点邻接汇总：有候选贡献 query 2044 个，最终插入 query 13 个，候选贡献 5075 次，实际插入 15 次，不同插入 chunk 9 个。
同分归因规则：同一 companion 同时被父子/但书边命中且折扣分相同时归但书，因此父子“插入次数”是去掉重叠后的净增量；触发 query 数按各 relation 实际贡献分别统计，可能重叠。

| adjacency | 有候选贡献 query | 最终插入 query | 候选贡献次数 | 实际插入次数 | 不同插入 chunk 数 |
| --- | --- | --- | --- | --- | --- |
| none | 0 | 0 | 0 | 0 | 0 |
| k3_adjacency | 2044 | 13 | 5075 | 15 | 9 |

## 6. 复现命令

```bash
python3 tools/offline-deepseek-batch/kb_enrichment/run_k5_offline_bm25_grid.py \
  --tokenizers char_2gram,char_1_2gram \
  --k1 1.2,1.5,1.8 \
  --b 0.5,0.75 \
  --query-expansions none,k1_freq2,k1_freq3 \
  --adjacencies none,k3_adjacency \
  --synonym-lexicon artifacts/deepseek-batch-20261204/kb_enrichment/outputs/campus_synonym_lexicon_v1.json \
  --adjacency-graph artifacts/deepseek-batch-20261204/kb_enrichment/outputs/proviso_and_ref_adjacency_v1.json
```

## 7. 诚实声明与未验证边界

- 本报告全部数字来自本机真实执行的纯本地 BM25 检索，未调用 DeepSeek 或任何在线 API。
- 未读写本地 PG16 数据库；未把任何检索结果写入业务库。
- 这是词法检索基线，不等价于向量检索或混合检索；同义词扩展只覆盖 K1 `highConfidence` 中已出现的口语词，未覆盖词典外表达。
- 邻接扩展只使用 K3 图谱的 `CHILD_PARENT`（父子）与 `PROVISO_COMPANION`（但书）一跳关系；兄弟/跨引未纳入默认轴，图谱缺失或边不全时扩展收益会被低估。
- jieba 未安装，本报告没有 jieba 分词结果；未执行任何安装命令。
- 报告候选条款已从 Set A/Set B 中隔离；若审计文件更新，需重跑并复核剔除计数。
