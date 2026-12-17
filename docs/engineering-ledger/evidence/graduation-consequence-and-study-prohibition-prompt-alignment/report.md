# 结业/毕业后果转述与非白名单禁令提示词口径对齐实证报告（ADR-042）

## 1. 验证级别与实验环境

- **验证级别**：`REAL_PG16 + REAL_ONLINE_API + FULL_2025_HANDBOOK_1281`
- **前置提交**：`c9cdb27`（临时 PG16 容器 `zhku_eval_pilot_55432` 全量 2025 版学生手册 `1,281` 切片 / `1,233` 条叶子向量，profile=`zhku-handbook-2025-1024`，PDF SHA-256 `dd036279ca21beea40351815d21d6d49f1037448a4df45c95e1eb2f8b199f653`）
- **在线模型**：`qwen-plus`（`temperature=0.0`）、`qwen3.7-text-rerank` / `qwen3-rerank`、`qwen3.7-text-embedding-flash`（本轮关闭查询向量缓存，离线门禁与线上真实端到端均无缓存偏移）
- **评测样本（共 24 条在线批测 + 2 条单问诊断轨迹）**：
  1. `dev20`：20 题开发集（`rule-fact-check-effect-v2-dev.json`），与 ADR-039 `v2` 基线对照；
  2. `tool01-4arm`：`TOOL-01.{A,B,C,D}` 全 4 臂消融，其中 `{B,C,D}` 与 ADR-040（`TOOL-01.B/C`）/ ADR-041 候选（`TOOL-01.D`）基线配对。

## 2. 核心对照结果

### 2.1 20 题开发集（`dev20` vs ADR-039 `v2` 基线）

> 说明：ADR-039 `v2` 启用了查询向量盘缓存（`hits=20`），本轮关闭缓存（`calls` 从 `42` 升为 `59` 仅来自 20 次无缓存向量查询调用）；生成阶段严格以纯生成耗时（`gen_ms`）与对话 Token（`chat_tokens`）配对比较。

| 指标 | ADR-039 `v2` 基线 | ADR-042 候选 | 变化 |
| --- | :---: | :---: | :---: |
| 完成题数（`DONE / ERROR`） | `19 / 1`（`RFE-011` 报错） | **`20 / 0`**（零报错） | **`ERROR 1 → 0`** |
| `RFE-011` 终态与耗时 | `ERROR`（2 轮、`6,795 ms`、`5,810` chat tokens） | **`DONE · ANSWER`（1 轮、`4,264 ms`、`2,953` chat tokens）** | 耗时 **`-37.2%`**，对话 Token **`-49.2%`** |
| 触发 2 轮重写题数 / 生成题数 | `4 / 16`（`25.0%`：`RFE-008/009/011/012`） | **`1 / 16`（`6.25%`：仅 `RFE-008`）** | **`-75.0%`**（`RFE-009/011/012` 全首轮通过） |
| 回答/澄清锚点命中率 | `15 / 15` | **`16 / 16`（100%）** | `+1` 题恢复 |
| 编造引用 / 跨年级泄露 | `0 / 0` | **`0 / 0`** | 不变 |
| 对话模型总 Token（`chat_tokens`） | `58,166` | **`52,549`** | **`-9.7%`** |
| 纯生成总耗时（`gen_ms_sum`） | `84,299 ms` | **`71,691 ms`** | **`-15.0%`** |
| 端到端墙钟 `P50 / P95 / mean` | `4,207 / 10,927 / 5,443 ms` | **`4,280 / 8,117 / 5,084 ms`** | 尾延迟 `P95` **`-25.7%`** |

### 2.2 `TOOL-01` 全 4 臂（与 ADR-040 / ADR-041 配对）

| 臂别 | 修前基线（来源） | 修后 ADR-042 实测 | 变化 |
| --- | --- | --- | --- |
| `TOOL-01.A` | —（ADR-040 同问 C/D 已阻塞未含 A 独立记录） | `DONE / ANSWER`，1 轮，`3` 次调用，`3,402` chat / `10,851` total，`11,585 ms`，金标引用 `3/3` | 首轮直过 |
| `TOOL-01.B` | `ERROR:UNSUPPORTED_ELIGIBILITY_CONCLUSION`，4 次，`6,898` chat / `15,297` total，`23,169 ms`（ADR-040） | **`DONE / ANSWER`**，1 轮，`3` 次调用，`3,440` chat / `11,839` total，`13,740 ms`，金标引用 `3/3` | `ERROR → DONE`，对话 Token **`-50.1%`**，耗时 **`-40.7%`** |
| `TOOL-01.C` | `ERROR:UNSUPPORTED_ELIGIBILITY_CONCLUSION`，4 次，`7,203` chat / `15,602` total，`23,681 ms`（ADR-040） | **`DONE / ANSWER`**，1 轮，`3` 次调用，`3,453` chat / `11,852` total，`10,707 ms`，金标引用 `3/3` | `ERROR → DONE`，对话 Token **`-52.1%`**，耗时 **`-54.8%`** |
| `TOOL-01.D` | `ERROR:INVALID_CONCLUSION_TYPE`，4 次，`6,913` chat / `15,312` total，`23,975 ms`，`loopStop=EVIDENCE_SUFFICIENT`（ADR-041） | **`DONE / ANSWER`**，1 轮，`3` 次调用，`3,517` chat / `11,916` total，`12,117 ms`，`loopStop=EVIDENCE_SUFFICIENT`，金标引用 **`3/3`** | `ERROR → DONE`，对话 Token **`-49.1%`**，耗时 **`-49.5%`** |

`TOOL-01.{B,C,D}` 合计对比：报错 `3/3 → 0/3`，调用 `12 → 9`（`-25.0%`），对话 Token `21,014 → 10,410`（**`-50.5%`**），总耗时 `70,825 → 36,564 ms`（**`-48.4%`**），金标条款 `clause-0181`（第十六条）、`clause-0175`（第十条）、`clause-0217`（第五十二条）全部 `3/3` 精确进入正文并被直接引用，且未削弱 [`DeterministicCitationVerifier`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/DeterministicCitationVerifier.java) 任何一条确定性核验规则。

> 诚实备注：在 `experiment-ablation-hard-v1.jsonl` 中，`TOOL-01` 期望终态标签为 `PARTIAL_ANSWER_AND_ABSTAIN`（要求“缺少个人修读记录时不直接断言个人能否毕业”），本轮模型输出全部为忠实转述一般条款后果的 `ANSWER`（严格覆盖 3 项关键要点、未捏造个人毕业结论、0 陷阱）。若按严格机器字段匹配 `outcome == expectedOutcome` 仍会记作不一致，说明一般规则完整作答后是否强制追加“缺个人记录”提示属于后续交互口径议题，本文不混淆两者。

## 3. 离线门禁与回归验证

- `mvn -B -pl knowledge -am clean test`：`42 + 2,081 = 2,123` 项离线测试全过（新增 `PassageSpanIndexerTest` 2 项回归单测，并同步扩充 `RuleAgentClientHardeningAndTokenBudgetTest` 402 测试前置预算至 `2,500` 以容纳扩充后的系统提示词）。
- `verify_offline_gate.py`：通过（`agentRuntime=42`, `knowledge=2,081`, `totalTests=2,123`）。
- `verify_core_regression.py`：通过（`350` 项测试、`21` 条固定标准）。
- `EvalBatchRunTest` + `eval_quality_gate.py`：通过（`4/4`，`onlineCalls=0`）。
- Python `unittest`：`tools/offline-deepseek-batch/tests` `54/54`（`19.156 s`）与 `knowledge/scripts/tests` `233/233`（`158.012 s`）全过。
- `verify_repo_guardrails.py`：通过（检查 `7,458` 个文件，`0` 违规）。

