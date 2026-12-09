# KB Enrichment 清单报告

- 生成脚本：`tools/offline-deepseek-batch/kb_enrichment/validate_and_aggregate_kb.py`
- 生成时间：`未固定（确定性模式）`
- git HEAD：`5d3995a9`（只读 `git rev-parse --short HEAD`）
- 复核状态：`AI_DRAFT_PENDING_HUMAN_REVIEW`

## 1. 扫描范围

| 根目录 | 标签 |
| --- | --- |
| `tools/offline-deepseek-batch/kb_enrichment` | tools/kb_enrichment |
| `tools/offline-deepseek-batch/prompts/kb_enrichment` | tools/prompts/kb_enrichment |
| `artifacts/deepseek-batch-20261204/kb_enrichment` | artifacts/kb_enrichment |

排除项：`__pycache__/`、`*.pyc`、`*.pyo`、`*.tmp`、`KB_ENRICHMENT_MANIFEST.json`、`KB_ENRICHMENT_REPORT.md`

## 2. 文件统计

| 指标 | 实际值 |
| --- | ---: |
| 文件总数 | 196 |
| 文本文件数 | 195 |
| 二进制文件数 | 1 |
| 总字节数 | 97333266 |
| 文本总行数 | 1754162 |

### 2.1 按根目录

| 根目录 | 文件数 | 字节数 | 文本行数 |
| --- | ---: | ---: | ---: |
| `artifacts/kb_enrichment` | 163 | 45917530 | 880591 |
| `tools/kb_enrichment` | 30 | 51395938 | 873405 |
| `tools/prompts/kb_enrichment` | 3 | 19798 | 166 |

### 2.2 按扩展名（文件数降序）

| 扩展名 | 文件数 | 字节数 |
| --- | ---: | ---: |
| `.jsonl` | 88 | 26878706 |
| `.json` | 59 | 69337254 |
| `.log` | 23 | 592178 |
| `.md` | 12 | 91129 |
| `.py` | 7 | 414166 |
| `.txt` | 6 | 19828 |
| `.bin` | 1 | 5 |

## 3. 交付物双副本一致性

| 文件 | artifacts | tools | 双副本一致 | 状态 |
| --- | --- | --- | --- | --- |
| `campus_synonym_lexicon_v1.json` | True | True | True | `OK` |
| `k1_synonym_report.md` | True | True | True | `OK` |
| `numeric_hard_facts_v1.jsonl` | True | True | True | `OK` |
| `numeric_collision_radar.json` | True | True | True | `OK` |
| `k2_numeric_radar_report.md` | True | True | True | `OK` |
| `dynamic_out_of_scope_taxonomy_v1.json` | True | True | True | `OK` |
| `k4_refusal_whitelist_spec.md` | True | True | True | `OK` |

## 4. K1/K2/K4 Token 用量与缓存

| target | prompt | completion | total | cache hit | cache miss | 缓存命中率 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| k1 | 894447 | 57684 | 952131 | 718336 | 176111 | 80.31% |
| k2 | 173815 | 45300 | 219115 | 137600 | 36215 | 79.16% |
| k4 | 1610 | 1989 | 3599 | 1536 | 74 | 95.40% |
| **K1+K2+K4** | **1069872** | **104973** | **1174845** | **857472** | **212400** | **80.15%** |

### 4.1 summary 明细

| summary | target | tasks | 成功 | 失败 | 输出行 | total tokens | 计入正式汇总 | 排除原因 |
| --- | --- | ---: | ---: | ---: | ---: | ---: | --- | --- |
| `k1_fix_summary.json` | k1 | 2 | 2 | 0 | 2 | 5630 | True | - |
| `k1_raw_01_summary.json` | k1 | 260 | 90 | 0 | 348 | 255013 | True | - |
| `k1_raw_02_summary.json` | k1 | 260 | 77 | 2 | 258 | 219687 | True | - |
| `k1_raw_03_summary.json` | k1 | 260 | 85 | 0 | 260 | 245738 | True | - |
| `k1_raw_04_summary.json` | k1 | 260 | 78 | 0 | 260 | 226063 | True | - |
| `k2_0325_big_summary.json` | k2 | 1 | 1 | 0 | 1 | 14199 | True | - |
| `k2_fix_summary.json` | k2 | 15 | 15 | 0 | 15 | 47335 | True | - |
| `k2_raw_01_summary.json` | k2 | 85 | 28 | 9 | 76 | 55186 | True | - |
| `k2_raw_02_summary.json` | k2 | 85 | 6 | 1 | 84 | 12717 | True | - |
| `k2_raw_03_summary.json` | k2 | 85 | 35 | 2 | 83 | 68312 | True | - |
| `k2_raw_04_summary.json` | k2 | 84 | 3 | 0 | 84 | 6538 | True | - |
| `k2_retry_04_summary.json` | k2 | 2 | 2 | 0 | 2 | 14828 | True | - |
| `k4_raw_summary.json` | k4 | 1 | 1 | 0 | 1 | 3599 | True | - |
| `probe_001_summary.json` | other | 1 | 1 | 0 | 1 | 71 | False | auxiliary_smoke_or_probe |
| `smoke_k1_summary.json` | k1 | 3 | 3 | 0 | 4 | 8595 | False | auxiliary_smoke_or_probe |
| `smoke_k1_warmup_summary.json` | k1 | 1 | 1 | 0 | 1 | 2643 | False | auxiliary_smoke_or_probe |
| `smoke_k2_summary.json` | k2 | 3 | 3 | 0 | 3 | 6489 | False | auxiliary_smoke_or_probe |
| `smoke_k2_warmup_summary.json` | k2 | 1 | 1 | 0 | 1 | 2287 | False | auxiliary_smoke_or_probe |
| `smoke_k4_summary.json` | k4 | 2 | 2 | 0 | 2 | 5501 | False | auxiliary_smoke_or_probe |
| `smoke_k4_warmup_summary.json` | k4 | 1 | 1 | 0 | 1 | 3716 | False | auxiliary_smoke_or_probe |

> 已从正式 K1/K2/K4 汇总排除 7 个 smoke/probe/非目标 summary；避免把冒烟结果冒充全量结果。

## 5. 文件清单

完整路径/字节/行数/SHA-256 见 `KB_ENRICHMENT_MANIFEST.json`；此处仅列文件。

- `artifacts/deepseek-batch-20261204/kb_enrichment/inputs/b5_fixture/k1_raw_fixture.jsonl` (3189 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/inputs/b5_fixture/k2_raw_actual_fixture.jsonl` (650 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/inputs/b5_fixture/k2_raw_fixture.jsonl` (2708 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/inputs/b5_fixture/k4_phrase_registry.json` (880 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/inputs/b5_fixture/k4_raw_fixture.jsonl` (1306 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/inputs/b5_fixture/manifest_fixture/artifacts/inputs/x.jsonl` (16 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/inputs/b5_fixture/manifest_fixture/artifacts/logs/k1_01_summary.json` (281 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/inputs/b5_fixture/manifest_fixture/artifacts/logs/k2_01_summary.json` (277 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/inputs/b5_fixture/manifest_fixture/artifacts/logs/k4_01_summary.json` (278 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/inputs/b5_fixture/manifest_fixture/artifacts/logs/probe_001_summary.json` (273 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/inputs/b5_fixture/manifest_fixture/artifacts/outputs/y.txt` (16 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/inputs/b5_fixture/manifest_fixture/kb/binary.bin` (5 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/inputs/b5_fixture/manifest_fixture/kb/empty.txt` (0 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/inputs/b5_fixture/manifest_fixture/kb/notes/readme.md` (19 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/inputs/b5_fixture/manifest_fixture/kb/outputs/campus_synonym_lexicon_v1.json` (17 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/inputs/b5_fixture/manifest_fixture/prompts/prompt.txt` (14 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/inputs/k1_fix_input.jsonl` (22888 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/inputs/k2_0325_big_input.jsonl` (16956 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/inputs/k2_fix_input.jsonl` (130779 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/inputs/k4_phrase_registry.json` (8846 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/inputs/probe_001.jsonl` (282 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/inputs/smoke_k1_tasks.jsonl` (35373 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/inputs/smoke_k1_warmup_tasks.jsonl` (11192 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/inputs/smoke_k2_tasks.jsonl` (24432 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/inputs/smoke_k2_warmup_tasks.jsonl` (7754 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/attempts/k1_fix_out_20261205T062051Z.jsonl` (4018 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/attempts/k1_fix_out_final.jsonl` (4018 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/attempts/k1_raw_01_summary_wave2_c2.json` (1572 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/attempts/k1_raw_01_wave2_all_20261205T062051Z.jsonl` (744081 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/attempts/k1_raw_02_summary_wave2_c2.json` (1572 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/attempts/k1_raw_02_wave2_all_20261205T062051Z.jsonl` (583118 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/attempts/k1_raw_03_summary_wave2_c2.json` (1572 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/attempts/k1_raw_03_wave2_all_20261205T062051Z.jsonl` (588443 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/attempts/k1_raw_04_summary_wave2_c2.json` (1571 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/attempts/k1_raw_04_wave2_all_20261205T062051Z.jsonl` (602222 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/attempts/k2_0325_big_20261205T062051Z.jsonl` (84012 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/attempts/k2_0325_big_20261205T062108Z.jsonl` (84012 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/attempts/k2_0325_big_final.jsonl` (84012 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/attempts/k2_fix_out_20261205T062051Z.jsonl` (113419 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/attempts/k2_fix_out_20261205T062108Z.jsonl` (113419 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/attempts/k2_fix_out_final.jsonl` (113419 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/attempts/k2_raw_01_summary_wave2_c2.json` (1563 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/attempts/k2_raw_01_wave2_all_20261205T062051Z.jsonl` (122074 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/attempts/k2_raw_01_wave2_all_20261205T062108Z.jsonl` (136699 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/attempts/k2_raw_02_summary_wave2_c2.json` (1565 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/attempts/k2_raw_02_wave2_all_20261205T062051Z.jsonl` (304960 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/attempts/k2_raw_02_wave2_all_20261205T062108Z.jsonl` (335014 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/attempts/k2_raw_03_summary_wave2_c2.json` (1563 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/attempts/k2_raw_03_wave2_all_20261205T062051Z.jsonl` (155166 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/attempts/k2_raw_03_wave2_all_20261205T062108Z.jsonl` (157838 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/attempts/k2_raw_04_retry_20261205T062051Z.jsonl` (46414 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/attempts/k2_raw_04_retry_20261205T062108Z.jsonl` (46414 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/attempts/k2_raw_04_retry_final.jsonl` (46414 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/attempts/k2_raw_04_summary_wave2_c2.json` (1565 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/attempts/k2_raw_04_wave2_all_20261205T062051Z.jsonl` (266250 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/attempts/k2_raw_04_wave2_all_20261205T062108Z.jsonl` (349225 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/attempts/probe_001.jsonl` (473 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/attempts/smoke_k4_attempt1.jsonl` (25262 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/attempts/smoke_k4_failures_attempt1.jsonl` (414 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/attempts/smoke_k4_summary_attempt1.json` (2572 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/attempts/smoke_k4_warmup_attempt1.jsonl` (22111 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/attempts/smoke_k4_warmup_failures_attempt1.jsonl` (382 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/attempts/smoke_k4_warmup_summary_attempt1.json` (2314 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/consolidate_raw.py` (6224 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/fix_runs.log` (506 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/k1_build_stats.json` (3605 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/k1_fix_failures.jsonl` (0 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/k1_fix_summary.json` (1555 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/k1_raw_01_failures.jsonl` (44086 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/k1_raw_01_runner_c1.log` (3762 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/k1_raw_01_summary.json` (1570 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/k1_raw_02_failures.jsonl` (42487 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/k1_raw_02_run.log` (44681 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/k1_raw_02_runner_c1.log` (3498 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/k1_raw_02_summary.json` (1570 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/k1_raw_03_failures.jsonl` (43173 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/k1_raw_03_run.log` (44549 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/k1_raw_03_runner_c1.log` (1122 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/k1_raw_03_summary.json` (1570 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/k1_raw_04_failures.jsonl` (39947 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/k1_raw_04_runner.log` (43427 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/k1_raw_04_runner_c1.log` (1386 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/k1_raw_04_summary.json` (1570 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/k1_raw_consolidation_report.json` (2238 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/k1_rerun_concurrency1.log` (0 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/k2_0325_big_failures.jsonl` (0 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/k2_0325_big_summary.json` (1568 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/k2_build_stats.json` (15899 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/k2_fix_failures.jsonl` (0 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/k2_fix_summary.json` (1565 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/k2_raw_01_failures.jsonl` (18748 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/k2_raw_01_run.log` (14779 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/k2_raw_01_summary.json` (1563 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/k2_raw_02_failures.jsonl` (14598 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/k2_raw_02_run.log` (15770 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/k2_raw_02_run_c1.log` (5474 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/k2_raw_02_summary.json` (1559 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/k2_raw_03_failures.jsonl` (15638 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/k2_raw_03_run.log` (16429 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/k2_raw_03_summary.json` (1563 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/k2_raw_04_failures.jsonl` (19730 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/k2_raw_04_runner.log` (14912 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/k2_raw_04_runner_c1.log` (6201 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/k2_raw_04_runner_c1b.log` (2305 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/k2_raw_04_summary.json` (1556 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/k2_raw_consolidation_report.json` (2775 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/k2_rerun_concurrency1.log` (9377 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/k2_retry_04_failures.jsonl` (0 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/k2_retry_04_runner.log` (257 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/k2_retry_04_summary.json` (1560 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/k3_stats.json` (9210 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/k4_build_stats.json` (1527 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/k4_phrase_registry.json` (8846 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/k4_raw_failures.jsonl` (0 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/k4_raw_summary.json` (1548 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/k4_selfcheck.json` (9936 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/k5_dryrun.log` (2126 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/k5_full_grid.log` (13685 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/k5_grid_run.log` (13685 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/k5_subgrids.log` (19632 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/probe_001_failures.jsonl` (0 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/probe_001_summary.json` (1542 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/proxy_18089.log` (314615 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/session_b_contract.md` (5144 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/smoke_k1_failures.jsonl` (0 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/smoke_k1_summary.json` (1556 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/smoke_k1_warmup_summary.json` (1562 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/smoke_k2_failures.jsonl` (0 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/smoke_k2_summary.json` (1557 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/smoke_k2_validation.json` (1987 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/smoke_k2_warmup_failures.jsonl` (0 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/smoke_k2_warmup_summary.json` (1576 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/smoke_k4_failures.jsonl` (0 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/smoke_k4_summary.json` (2168 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/smoke_k4_warmup_failures.jsonl` (0 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/smoke_k4_warmup_summary.json` (1942 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/logs/token_ledger.json` (1167 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/outputs/campus_synonym_lexicon_v1.json` (2488599 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/outputs/dynamic_out_of_scope_taxonomy_v1.json` (150536 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/outputs/k1_raw_01.jsonl` (580582 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/outputs/k1_raw_02.jsonl` (587136 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/outputs/k1_raw_03.jsonl` (588443 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/outputs/k1_raw_04.jsonl` (602222 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/outputs/k1_synonym_report.md` (9275 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/outputs/k2_numeric_radar_report.md` (7464 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/outputs/k2_raw_01.jsonl` (136699 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/outputs/k2_raw_02.jsonl` (335014 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/outputs/k2_raw_03.jsonl` (157838 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/outputs/k2_raw_04.jsonl` (349225 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/outputs/k3_adjacency_summary.md` (6199 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/outputs/k4_raw.jsonl` (20390 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/outputs/k4_refusal_whitelist_spec.md` (9761 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/outputs/k5_bm25_benchmark_report.md` (10284 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/outputs/k5_dryrun.json` (24697 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/outputs/numeric_collision_radar.json` (30479207 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/outputs/numeric_hard_facts_v1.jsonl` (1483892 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/outputs/offline_bm25_grid_results.json` (561187 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/outputs/proviso_and_ref_adjacency_v1.json` (913481 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/outputs/smoke_k1.jsonl` (5628 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/outputs/smoke_k2.jsonl` (7868 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/outputs/smoke_k2_warmup.jsonl` (4034 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/outputs/smoke_k4.jsonl` (26084 B)
- `artifacts/deepseek-batch-20261204/kb_enrichment/outputs/smoke_k4_warmup.jsonl` (21259 B)
- `tools/offline-deepseek-batch/kb_enrichment/build_k1_synonyms.py` (15382 B)
- `tools/offline-deepseek-batch/kb_enrichment/build_k2_numeric_facts.py` (23462 B)
- `tools/offline-deepseek-batch/kb_enrichment/build_k3_adjacency_graph.py` (69373 B)
- `tools/offline-deepseek-batch/kb_enrichment/build_k4_dynamic_oos.py` (28754 B)
- `tools/offline-deepseek-batch/kb_enrichment/inputs/k1_shard_01.jsonl` (2998996 B)
- `tools/offline-deepseek-batch/kb_enrichment/inputs/k1_shard_02.jsonl` (3041886 B)
- `tools/offline-deepseek-batch/kb_enrichment/inputs/k1_shard_03.jsonl` (3028344 B)
- `tools/offline-deepseek-batch/kb_enrichment/inputs/k1_shard_04.jsonl` (3028727 B)
- `tools/offline-deepseek-batch/kb_enrichment/inputs/k2_retry_04.jsonl` (28809 B)
- `tools/offline-deepseek-batch/kb_enrichment/inputs/k2_shard_01.jsonl` (650069 B)
- `tools/offline-deepseek-batch/kb_enrichment/inputs/k2_shard_02.jsonl` (700331 B)
- `tools/offline-deepseek-batch/kb_enrichment/inputs/k2_shard_03.jsonl` (671556 B)
- `tools/offline-deepseek-batch/kb_enrichment/inputs/k2_shard_04.jsonl` (678161 B)
- `tools/offline-deepseek-batch/kb_enrichment/inputs/k4_oos_batches.jsonl` (8831 B)
- `tools/offline-deepseek-batch/kb_enrichment/inputs/k4_phrase_registry.json` (8846 B)
- `tools/offline-deepseek-batch/kb_enrichment/inputs/k4_smoke_tasks.jsonl` (14724 B)
- `tools/offline-deepseek-batch/kb_enrichment/inputs/k4_smoke_warmup_tasks.jsonl` (8831 B)
- `tools/offline-deepseek-batch/kb_enrichment/outputs/campus_synonym_lexicon_v1.json` (2488599 B)
- `tools/offline-deepseek-batch/kb_enrichment/outputs/dynamic_out_of_scope_taxonomy_v1.json` (150536 B)
- `tools/offline-deepseek-batch/kb_enrichment/outputs/k1_synonym_report.md` (9275 B)
- `tools/offline-deepseek-batch/kb_enrichment/outputs/k2_numeric_radar_report.md` (7464 B)
- `tools/offline-deepseek-batch/kb_enrichment/outputs/k3_adjacency_summary.md` (6199 B)
- `tools/offline-deepseek-batch/kb_enrichment/outputs/k4_refusal_whitelist_spec.md` (9761 B)
- `tools/offline-deepseek-batch/kb_enrichment/outputs/k5_bm25_benchmark_report.md` (10284 B)
- `tools/offline-deepseek-batch/kb_enrichment/outputs/numeric_collision_radar.json` (30479207 B)
- `tools/offline-deepseek-batch/kb_enrichment/outputs/numeric_hard_facts_v1.jsonl` (1483892 B)
- `tools/offline-deepseek-batch/kb_enrichment/outputs/offline_bm25_grid_results.json` (561187 B)
- `tools/offline-deepseek-batch/kb_enrichment/outputs/proviso_and_ref_adjacency_v1.json` (913481 B)
- `tools/offline-deepseek-batch/kb_enrichment/run_k5_offline_bm25_grid.py` (98430 B)
- `tools/offline-deepseek-batch/kb_enrichment/validate_and_aggregate_kb.py` (172541 B)
- `tools/offline-deepseek-batch/prompts/kb_enrichment/cluster_dynamic_oos.txt` (5161 B)
- `tools/offline-deepseek-batch/prompts/kb_enrichment/extract_campus_synonyms.txt` (8466 B)
- `tools/offline-deepseek-batch/prompts/kb_enrichment/extract_numeric_facts.txt` (6171 B)

## 6. 说明与边界

- 清单只记录路径、字节数、行数、SHA-256 与 git HEAD，不读取/写入任何密钥值。
- 为避免自引用与运行期噪声，排除 __pycache__、*.pyc/*.pyo、临时文件及清单自身两个文件名。
- 行数按换行符计数；无末尾换行的非空文本按 1 行计；二进制文件行数为 null。
- usage 仅从 artifacts/.../logs/*_summary.json 的 usage_totals 汇总，缓存命中率 = hit/(hit+miss)。
- 正式 K1/K2/K4 总量排除文件名含 smoke/probe/fixture/test/warmup 的 summary；明细仍保留并标注 includedInTotals=false。
- 未发现对应正式 summary 的 target 会在 missingTargets 中列出，不做估算。
- 根目录 ARCHIVE_MANIFEST.json 未被读取或修改。

## 4.2 全观测累计总账（含 429 重试与并发重复调用）

> 下表不是最终一轮 summary，而是扫描全部 `artifacts/.../kb_enrichment/**/*.jsonl`，按 `(task_id, completed_at)` 去重后统计的所有成功调用；429 失败调用没有 usage，不计入。

| target | total tokens | prompt | completion | cache hit | cache miss | 缓存命中率 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: |
| k1 | 3264310 | 3058460 | 205850 | 2304128 | 754332 | 75.34% |
| k2 | 781510 | 659481 | 122029 | 470400 | 189081 | 71.33% |
| k4 | 21955 | 10631 | 11324 | 2304 | 8327 | 21.67% |
| **K1+K2+K4** | **4067846** | **3728627** | **339219** | **2776832** | **951795** | **74.47%** |

> 与 4.1 的差异来自：首轮 429 失败后的降速续跑、K1-01 两个进程并发写入产生的 88 条重复成功调用、K2 截断修复与 16k 重跑。4.1 的 1,174,845 tokens 只代表最终一轮 summary。
