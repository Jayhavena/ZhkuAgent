# 技能补查循环早停、主题预覆盖剪枝与证据可视窗口扩展实证报告（ADR-041）

## 1. 验证级别与实验设置

- **验证级别**：`REAL_PG16 + REAL_ONLINE_API + FULL_2025_HANDBOOK_1281`
- **基线提交**：`fe25a15`（全量 2025 版学生手册 PDF SHA-256 `dd036279ca21beea40351815d21d6d49f1037448a4df45c95e1eb2f8b199f653` 经 `StructuredHandbookIngestCli` 入库临时 PG16 `zhku_eval_pilot_55432`，共 `1,281` 切片 / `1,233` 条叶子向量，`profile=zhku-handbook-2025-1024`，并生成本地向量缓存 `124` 批）
- **在线模型与配对条件**：`qwen-plus`（生成/规划）、`qwen3.7-text-rerank`（重排，备选 `qwen3-rerank`）、`qwen3.7-text-embedding-flash`（向量）。修复前后均在同一临时 PG16 上执行、**关闭查询向量缓存**以保证公平冷启动对照。
- **配对运行分组**：
  - **Batch A（5 次运行）**：`DEMO-01.{C,D}`、`TOOL-03.{C,D}`、`DEMO-02.D`；
  - **Batch B（独立 1 次运行）**：`TOOL-01.D`（因其在生成阶段仍命中 ADR-040 遗留第 3 项 `VERIFIER_REJECTED:INVALID_CONCLUSION_TYPE`，独立隔离以避免触发批测 10% 异常熔断，用于准确观测量化规划调用次数与 `effectiveTop8` 召回变化）。

## 2. 同库同模型配对实测对比

### 2.1 三道目标 D 组用例汇总（`DEMO-01.D` + `TOOL-03.D` + `TOOL-01.D`）

| 汇总指标 | 基线（`fe25a15`） | 候选（ADR-041） | 变化 |
| --- | :---: | :---: | :---: |
| 规划 LLM 调用次数（`planAttempts`） | `6` | **`1`** | **-83.3%** |
| 工具补查执行次数（`skillChecks`） | `6` | **`1`** | **-83.3%** |
| 供应商外发总调用次数（`calls`） | `30` | **`15`** | **-50.0%** |
| 全链路总 Token（`totalTokens`） | `98,656` | **`54,185`** | **-45.1%** |
| 对话模型 Token（`chatTokens`） | `24,814` | **`21,080`** | **-15.0%** |
| 端到端总耗时（`latencyMs` 合计） | `56,240 ms` | **`52,527 ms`** | **-6.6%** |

### 2.2 逐题配对明细

| 用例 | 基线行为与用量 | 候选行为与用量 | 关键收益与诚实观察 |
| --- | --- | --- | --- |
| `TOOL-03.D` | `DONE / ANSWER`，`plan=2 (LIMIT)`，`checks=[retake-rules ADDED, graduation-credits ADDED]`，`10` calls，`33,493` total / `8,752` chat，`16,898 ms` | **`DONE / ANSWER`**，`plan=0`，`checks=[]`，**`4` calls**，**`15,861` total / `7,026` chat**，**`13,217 ms`** | 剥离“已修满毕业规定学分”背景后零规划直出，`calls -60.0%`、总 Token **`-52.6%`**、耗时 **`-3,681 ms`（`-21.8%`）**，精确对齐 `TOOL-03.C`（`15,850` Token / `13,133 ms`），金标 `clause-0285` 正常引用 |
| `DEMO-01.D` | `DONE / ANSWER`（退化），`plan=2 (LIMIT)`，`checks=[elective-credits ADDED, graduation-credits ADDED]`，`10` calls，`32,165` total / `7,546` chat，`13,121 ms` | **`DONE / PARTIAL_ANSWER_AND_ABSTAIN`（恢复）**，`plan=1 (EVIDENCE_SUFFICIENT)`，`checks=[elective-credits ADDED]`，**`7` calls**，**`23,012` total / `7,141` chat**，`15,335 ms`（同批 `DEMO-01.C` 为 `15,726 ms`） | 确定性剪枝 `graduation-credits` 后停止在 1 次规划；`calls -30.0%`、总 Token **`-28.5%`**，且消除冗余补查对终态的干扰，**恢复 `PARTIAL_ANSWER_AND_ABSTAIN`**；诚实观测 `plan_1` 仍调 1 次 `elective-credits` |
| `TOOL-01.D` | `ERROR (VERIFIER_REJECTED:INVALID_CONCLUSION_TYPE)`，`plan=2 (LIMIT)`，`checks=[graduation-credits ADDED, retake-rules NO_NEW_EVIDENCE]`，`10` calls，`32,998` total / `8,516` chat，`26,221 ms`，`effectiveTop8` 金标召回 **`2/3`**（`clause-0175` 被挤出） | `ERROR (VERIFIER_REJECTED:INVALID_CONCLUSION_TYPE)`，`plan=0 (EVIDENCE_SUFFICIENT)`，`checks=[]`，**`4` calls**，**`15,312` total / `6,913` chat**，**`23,975 ms`**，`effectiveTop8` 金标召回 **`3/3`** | 首轮已命中 `clause-0181`（第十六条）、`clause-0217`（第五十二条）与 `clause-0175`（第十条），双工具剪枝零规划早停：`calls -60.0%`、总 Token **`-53.6%`**、耗时 **`-2,246 ms`（`-8.6%`）**，且保住 `clause-0175` 不被重排合并挤出（`effectiveTop8` 召回 **`2/3 → 3/3`**） |
| `DEMO-02.D` | `DONE / ANSWER`，`plan=0`，`3` calls，`13,084` total / `2,099` chat，`3,926 ms` | **`DONE / ANSWER`**，`plan=0`，`3` calls，`13,084` total / `2,099` chat，`3,912 ms` | 非触发对照零回归，金标 `handbook-2025-article-8` 稳定引用 |
| `DEMO-01.C` / `TOOL-03.C` | `12,884` / `15,846` total，`4` calls | `12,929` / `15,850` total，`4` calls | 同批对照组行为与用量保持稳定 |

## 3. 离线门禁与回归验证

- `mvn -B -pl knowledge -am clean test`：通过（`42 + 2,079 = 2,121` 项，0 失败 / 0 错误 / 0 跳过，含 `SkillToolLoopTest` 23 项与 `StudentSkillToolsTest` 4 项）。
- `verify_offline_gate.py`：通过（`agentRuntime=42`，`knowledge=2,079`，`totalTests=2,121`）。
- `verify_core_regression.py`：通过（`350` 项测试、`21` 条固定标准）。
- `EvalBatchRunTest` + `eval_quality_gate.py`：通过（`4/4`，`onlineCalls=0`）。
- Python 单测：`tools/offline-deepseek-batch/tests`（`54/54`）与 `knowledge/scripts/tests`（`233/233`，含 `test_export_weekly_bad_cases.py` 锁定 `EVIDENCE_SUFFICIENT`）及 `validate_p0_gates.py --require-frozen` 全部通过。
- `verify_repo_guardrails.py`：通过（`0` 违规）。

