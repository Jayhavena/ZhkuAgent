# K3 邻接图谱摘要：但书 + 子块 + 跨条引用

- schema：`k3-adjacency-v1`
- 生成时间：`2026-12-05T13:10:42+08:00`；Git HEAD：`5d3995a9`
- 输入：`chunks_2025.jsonl` 1,281 条；`handbook_2025_clause_metadata.jsonl` 1,281 条
- 运行边界：纯 Python 标准库、零 API、零数据库；未调用 DeepSeek 或本地 PG16。

## 1. 结构强绑定

| 指标 | 数量 |
| --- | ---: |
| CHILD 子块 | 140 |
| 有子块的父块 | 48 |
| 父子绑定（双向） | 140 对 / 280 条有向邻接 |
| 兄弟边（同父两两） | 216 对 / 432 条有向邻接 |
| 邻接表覆盖 | 1,281 个 chunkId，非空 202，孤立 1079 |

说明：`chunkIndex` 是切片在手册中的全局顺序号；同一父块的子块依次占用后续序号，因此 ±1 邻接对父块常是相邻条/首个子块，对子块则是相邻兄弟。父子与兄弟关系按 `parentChunkId` 和子块序列确定，不靠数字猜测。

## 2. 但书防截断绑定

| 指标 | 数量 |
| --- | ---: |
| hasProviso=true | 326（PARENT 271 / CHILD 55） |
| 至少获得 1 个强制伴随 | 87（26.69%） |
| 明确无可靠伴随（空数组） | 239 |
| 伴随记录数 | 125 |
| 去重后的伴随对 | 71 对 / 142 条有向邻接 |

| 伴随关系 | 条数 |
| --- | ---: |
| `SAME_CLAUSE_PARENT` | 55 |
| `CHILD_FLAGGED_PROVISO` | 54 |
| `CHILD_CONTAINS_PROVISO_TRIGGER` | 13 |
| `SPLIT_CHILD_CONTINUATION_NEXT` | 3 |
| `SPLIT_CHILD_CONTINUATION_PREV` | 0 |
| `ADJACENT_CLAUSE_PROVISO` | 0 |
| `ADJACENT_ENUMERATION` | 0 |

置信度分布：HIGH 85、MEDIUM 2、LOW 239（LOW 表示无可靠伴随）。
空伴随原因：父块自含但书 239；父块有子块但无触发词复现 0。
同章 `chunkIndex±1` 检查：评估 548 个邻接对，其中真正 ±1 548 个，接受 0 个；±2 兜底评估 0 次、接受 0 个。
±2 触发条件：仅当 ±1 邻居与当前块 `chunkIndex` 相同（同条子块挡住、无法判断跨条）时才检查 ±2；本数据切片序号全局递增，故 ±2 未实际触发。

边界：父块自身已含但书全文时，不强行连接相邻无关条款；只有子块复现触发词、子块自身被 4A 标记、或跨块列举被截断时才建立伴随边。

## 3. 跨条引用静态解析

| 口径 | RESOLVED_EXACT | RESOLVED_AMBIGUOUS | UNRESOLVED_EXTERNAL | 合计 |
| --- | ---: | ---: | ---: | ---: |
| 引用条数 | 26 | 1 | 280 | 307 |
| 涉及行数（取该行最好结果） | 24 | 1 | 180 | 205 |

- 条级精确率：**8.47%**（26/307）；行级精确率：**11.71%**（24/205）。
- 若只统计真正带“第X条/第X章/本条”的引用：29 条中 EXACT 26 条，精确率 **89.66%**；其余 278 条是文档级/泛引用，按规范不猜目标。
- 行级同口径：27 行中 EXACT 24 行（88.89%）；其余 178 行只有文档级/泛引用。
- 有向跨引邻接边：23 条（26 条精确引用中，1 条自环不入邻接、2 组同 source→target 重复合并后为 23 条）。

主要未解析原因：

| 原因 | 条数 | 说明 |
| --- | ---: | --- |
| `EXTERNAL_DOCUMENT_LEVEL` | 136 | 外部法律、法规、政策文件级引用，无具体条款号 |
| `HANDBOOK_PART_DOCUMENT_LEVEL_NO_CLAUSE` | 77 | 本手册内规章的文档级引用，无具体条款号 |
| `GENERIC_REFERENCE_NO_CLAUSE` | 55 | “国家/学校有关规定”等泛引用 |
| `GENERIC_SELF_DOCUMENT_NO_CLAUSE` | 10 | “本办法/本规定”等本文档泛引用 |
| `TARGET_CLAUSE_NOT_FOUND_IN_SCOPE` | 2 | 同范围内无该条（如综合测评“第六条”缺号） |

典型未解析/边界样例：
- `clause-0001`：`《中华人民共和国教育法》` → `EXTERNAL_DOCUMENT_LEVEL`
- `clause-0164`：`《普通高等学校学生管理规定》（教育部令第 21 号）` → `HANDBOOK_PART_DOCUMENT_LEVEL_NO_CLAUSE`
- `clause-0026`：`党内法规` → `GENERIC_REFERENCE_NO_CLAUSE`
- `clause-0420`：`本办法` → `GENERIC_SELF_DOCUMENT_NO_CLAUSE`
- `clause-0481`：`第六条第四款` → `TARGET_CLAUSE_NOT_FOUND_IN_SCOPE`
- `clause-0759`：`第六章` → `CHAPTER_HAS_MULTIPLE_CHUNKS`，候选 7

## 4. 解析口径与已知边界

- 条号支持中文数字与阿拉伯数字；`本规定第四条`、`本《规定》第四十七条`、`第五条规定的基本条件` 等前缀/后缀均归一到“第 X 条”。
- `generatedAt` 取当前 Git HEAD 的提交时间（可用 `K3_GENERATED_AT` 覆盖），因此同一 HEAD 下重复运行输出字节一致。
- 同一子规章内命中同条时，父块 + 子块同时存在则优先解析到 `PARENT`，并把全部同条候选写入 `candidateChunkIds`。
- 章级引用若命中多个切片，标 `RESOLVED_AMBIGUOUS`、`targetChunkId=null`，不擅自选第一条；本数据中 `clause-0759` 的“第六章”命中 7 个父块。
- 外部法律、无条款号的文档级引用和泛引用不猜目标，统一 `UNRESOLVED_EXTERNAL`；这不是解析失败率，而是引用本身没有可落到 chunk 的条款号。
- `clause-0481`/`clause-0481-child-05` 的“第六条第四款”在同子规章内无第六条（条号从第五条跳到第七条），如实标未解析。
- 伴随边只使用可解释信号：同条父子、子块复现但书触发词、子块自身 hasProviso、跨块列举截断、严格相邻条强但书互补；未做同章全量连边。

## 5. 产物与复现

- JSON：`tools/offline-deepseek-batch/kb_enrichment/outputs/proviso_and_ref_adjacency_v1.json`（913,481 bytes，SHA-256 `9806bdd080b64280db4d860bb01dcf8340a75f1ccceccc887d53a18bf256a1d8`）
- 摘要：`tools/offline-deepseek-batch/kb_enrichment/outputs/k3_adjacency_summary.md`（SHA-256 见 `k3_stats.json`）
- 统计：`artifacts/deepseek-batch-20261204/kb_enrichment/logs/k3_stats.json`

```bash
python3 tools/offline-deepseek-batch/kb_enrichment/build_k3_adjacency_graph.py
python3 - <<'PY'
import hashlib
from pathlib import Path
a=Path('tools/offline-deepseek-batch/kb_enrichment/outputs/proviso_and_ref_adjacency_v1.json')
b=Path('artifacts/deepseek-batch-20261204/kb_enrichment/outputs/proviso_and_ref_adjacency_v1.json')
print(hashlib.sha256(a.read_bytes()).hexdigest())
print(hashlib.sha256(b.read_bytes()).hexdigest())
PY
```
