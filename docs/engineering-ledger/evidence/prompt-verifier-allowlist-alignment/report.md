# 受控提示词与资格核验白名单口径对齐实证报告（ADR-039）

## 1. 验证级别与实验环境

- **验证级别**：`REAL_PG16 + REAL_ONLINE_API + FULL_2025_HANDBOOK_1281`
- **基线提交**：`f7b84a16`（全量 2025 版学生手册 PDF SHA-256 `dd036279ca21beea40351815d21d6d49f1037448a4df45c95e1eb2f8b199f653`，通过 `StructuredHandbookIngestCli` 一次性入库临时 PG16 容器 `zhku_eval_pilot_55432`，共 `1,281` 切片、`1,233` 条叶子向量，profile=`zhku-handbook-2025-1024`）
- **在线模型**：`qwen-plus`（生成）、`qwen3.7-text-rerank` / `qwen3-rerank`（重排）、`qwen3.7-text-embedding-flash`（向量）
- **题集**：20 题开发集（`rule-fact-check-effect-v2-dev.json`，不含 48 题冻结报告集）
- **运行编号**：
  - 基线（改动前）：`fd9019563e9aa00c52889f81`（在第 7 题 `RFE-007` 触发 10% 异常熔断停止）
  - v1（仅对齐 14 词白名单）：`96c03aa0aa18abcd30ebd13d`（在第 19 题触发 10% 异常熔断停止，暴露 `RFE-014`“不安排重修”冲突）
  - v2（完整对齐白名单 + 修复“不安排重修”冲突）：`7c06fd9fbbbcedec3cd11d52`（20/20 全量完成）

> 口径说明：v1 与 v2 复用了同目录查询向量缓存（`embeddingCache.hits` 分别为 `8` 与 `20`），因此下方修复前后对比严格比较**纯大模型生成耗时（`gen_ms`）与对话模型 Token（`chat_tokens`）**，不将向量缓存省下的检索时间计入提示词优化收益。

## 2. 同库同模型核心对照结果

### 2.1 配对 7 题（`RFE-001`–`RFE-007`）：基线 vs v2

| 指标 | 基线（`fd901956...`） | 候选 v2（`7c06fd9f...`） | 变化 |
| --- | :---: | :---: | :---: |
| 执行报错数（`status=ERROR`） | 1（`RFE-007`） | **0** | **-1（误杀清零）** |
| 触发 2 轮重写题数 / 生成题数 | 4 / 6（66.7%） | **0 / 6（0.0%）** | **-4（清零）** |
| 大模型生成总耗时（`gen_ms`） | 31,995 ms | **18,011 ms** | **-43.7%** |
| 对话模型总 Token（`chat_tokens`） | 22,464 | **13,649** | **-39.2%** |

### 2.2 配对 19 题（`RFE-001`–`RFE-019`）：v1 vs v2

| 指标 | v1（`96c03aa0...`） | v2（`7c06fd9f...`） | 变化 |
| --- | :---: | :---: | :---: |
| 执行报错数（`status=ERROR`） | 2（`RFE-014`, `RFE-019`） | **1**（`RFE-011`） | **-1** |
| 触发 2 轮重写题数 / 生成题数 | 6 / 16（37.5%） | **4 / 16（25.0%）** | **-2** |
| 大模型生成总耗时（`gen_ms`） | 96,380 ms | **84,299 ms** | **-12.5%** |
| 对话模型总 Token（`chat_tokens`） | 64,612 | **58,166** | **-10.0%** |

其中 `RFE-014` 从 `ERROR`（2 轮、`13,470 ms`、`8,938` 对话 Token）恢复为 1 轮直过 `DONE`（`9,662 ms`、`4,487` 对话 Token）；`RFE-019` 从 `ERROR`（2 轮、`30,061 ms`、`5,998` 对话 Token）恢复为 1 轮直过 `DONE`（`21,028 ms`、`3,245` 对话 Token）。

### 2.3 v2 全量 20 题汇总（`7c06fd9fbbbcedec3cd11d52`）

- 批次终态：`COMPLETE`（20/20 完成，无熔断），`DONE=19/20`，`ERROR=1/20`（`RFE-011`：`UNSUPPORTED_ELIGIBILITY_CONCLUSION`）。
- 引文与安全底线：全部 15 道给出回答/澄清的题目 `15/15` 精确命中并引用预期条款，**编造引用 `0`、跨年级串台 `0`**；`RFE-013` 精确触发澄清（0 次生成）；`RFE-018`、`RFE-020` 精确触发低重排快拒（0 次生成）。
- 耗时与用量：端到端墙钟 `P50=4,207 ms`、`P95=10,927 ms`、`mean=5,443 ms`；生成（n=16）`P50=3,207 ms`、`P95=9,662 ms`、`mean=5,269 ms`；重排 `P50=684 ms`；全批 42 次调用、对话 Token `58,166`。
- 遗留观察：`RFE-002` 正确条款排重排第 4 位但触发 `0.75` 快拒（归入 ADR-013 后续阈值复核，不在本次修改范围）；`RFE-011` 仍报 `UNSUPPORTED_ELIGIBILITY_CONCLUSION`；语义通过仍须按工作台流程经人工复核确认。

## 3. 离线门禁与回归验证

- `mvn -B -pl knowledge -am clean test`：`42 + 2,073 = 2,115` 项离线测试全过（新增 `PassageSpanIndexerTest#generalElectiveRulesUseProcessGuideWhileExplicitRetakeDenialRequiresEligibilityDeny`）。
- `verify_offline_gate.py`：通过（`agentRuntime=42`, `knowledge=2,073`, `totalTests=2,115`）。
- `verify_core_regression.py`：通过（`350` 项测试、`21` 条固定标准）。
- `eval_quality_gate.py`（构建门禁）：通过（`4/4`，`onlineCalls=0`）。
