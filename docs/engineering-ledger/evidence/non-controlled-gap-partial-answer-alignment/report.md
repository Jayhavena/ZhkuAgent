# 非受控“培养方案/门数”缺口部分作答对齐实证报告（P5b · ADR-046）

> **诚实口径声明**：本报告全部线上实测均为**定向开发集题回归（`SKL-01.{B,C,D}` `Pass^3` 与 `SKL-02.{A,B,C,D}`，非盲测）**；P5a 对应的预分配编号 `ADR-045` 因在 [ADR-042](../../adr/ADR-042-graduation-consequence-and-study-prohibition-prompt-alignment.md)（提交 `48d9bc4`）已解决，故 P5b 按第 0 节预分配直接落地于 [ADR-046](../../adr/ADR-046-non-controlled-gap-partial-answer-alignment.md)。

---

## 1. 验证级别与实验指纹

- **验证级别**：`REAL_PG16 + REAL_ONLINE_API + FULL_2025_HANDBOOK_1281`
- **基线提交与临时环境**：基于 `1ea88ca`（ADR-044）；临时 PG16 容器 `zhku_eval_pilot_55432`（`1,281` 切片 / `1,233` 条叶子向量，`profileId=zhku-handbook-2025-1024`、`corpusHash=3ce84dedee32...`、`configHash=30938ec17846...`），`v1` 生成指纹 `promptHash=1823d4ab481a...`，`v2` 最终提交构建指纹 `promptHash=8200e3e2d5ec...`。模型 `qwen-plus` / `qwen3.7-text-rerank` / `qwen3.7-text-embedding-flash`，全程关闭查询向量缓存（`query_vector_cache_enabled=false`）。
- **总在线外部 API 调用**：**`86` 次**（可完全追溯至以下批次与单问诊断）：
  - `p5b-skl01-bcd-pass1/2/3-20261218`（`v1`、`SKL-01.{B,C,D}` 轮换 `Pass^3`）：`9` 次运行、`27` 次调用；
  - `p5b-skl02-abcd-20261218`（`v1`、`SKL-02.{A,B,C,D}`）：`4` 次运行、`16` 次调用（`CIRCUIT_OPEN`）；
  - `RuleAgentTraceInspectCli` 单问复盘 `SKL-02.B`（`trace_id=4b5fe89f-e529-43a3-a27e-5b3c9c44615f`）：`1` 次运行、`4` 次调用；
  - `p5b-skl02-abcd-v2-20261218`（`v2`、`SKL-02.{A,B,C,D}`）：`4` 次运行、`12` 次调用（`COMPLETED`）；
  - `p5b-skl01-bcd-v2-pass1/2/3-20261218`（`v2`、`SKL-01.{B,C,D}` 轮换 `Pass^3`）：`9` 次运行、`27` 次调用（`3/3 COMPLETED`）。

---

## 2. 迭代过程与 `v1 → v2` 根因诊断

1. **`v1` 首版表现与暴露问题**：
   - `SKL-01.{B,C,D}` `Pass^3` 当即修复：`9/9` 收口 `DONE · PARTIAL_ANSWER_AND_ABSTAIN`（`0/9` 弱澄清降级、`9/9` 命中双金标 `clause-0299`+`clause-0297`、`27` 次调用）。
   - 然而 `SKL-02.{B,C,D}` 在 `v1` 中从 ADR-040 的 `DONE / WEAK_CLARIFICATION_TO_EVIDENCE_GAP` 恶化为 **`3/4 ERROR (VERIFIER_REJECTED:INVALID_CONCLUSION_TYPE)`**（触发批跑 `CIRCUIT_OPEN`）。
2. **`RuleAgentTraceInspectCli` 现场解剖（`SKL-02.B`）**：
   - Round 1 模型仍输出 `NEED_CLARIFICATION` 并被 [`DeterministicCitationVerifier`](../../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/DeterministicCitationVerifier.java) 拦下（`UNSUPPORTED_CLARIFICATION`）；
   - `v1` 重写提示 `【强制重写要求】` 不加区分地把模型逼进 Round 2 输出 `decision="ANSWER" + PROCESS_GUIDE`，模型随即把题干中“不用重修 / 一定能”带入 `unaddressed_gaps`，正中 `DeterministicCitationVerifier.containsGapEligibility()`（`INVALID_CONCLUSION_TYPE: 未覆盖缺口包含资格决定`）。
3. **`v2` 对症修复**：区分“禁用/非受控维度（`INVALID_CLARIFICATION` / `不支持的澄清条件维度`）”与“受控槽位分支缺口”；明确十四类确定允许/禁止动作仍用 `ELIGIBILITY_AFFIRM / ELIGIBILITY_DENY`；并在主提示词与改写反馈双处强制规定 `unaddressed_gaps` 只许写中性缺口表述、严禁出现“一定能”或直接复述“可申请重修/只能重修/不能补考”。

---

## 3. `v2` 最终实测对照（定向题 · 非盲测）

### 3.1 `SKL-01.{B,C,D}` `Pass^3` 较 `ADR-043` 基线对照（`9` 次 vs `3` 次运行）

| 组别 | 运行数 | `DONE / ERROR` | `PARTIAL_ANSWER_AND_ABSTAIN` | `WEAK_CLARIFICATION` | `ASK_CLARIFICATION` | 双金标 (`0299+0297`) | 无效引文 | 换算门数陷阱 | 总调用（单遍均值） | `chat_tokens`（单遍均值） | `total_tokens`（单遍均值） | 耗时 `ms`（单遍均值） |
| --- | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: | :---: |
| `ADR-043` 基线（1 遍） | `3` | `3 / 0` | `0 / 3 (0.0%)` | `3 / 3 (100.0%)` | `0 / 3` | `0 / 3 (0.0%)` | `0` | `0 / 3` | `12 (12.0)` | `17,489 (17,489.0)` | `47,438 (47,438.0)` | `28,677 (28,677.0)` |
| **`v2` Pass 1 (`[B,C,D]`)** | `3` | `3 / 0` | `3 / 3` | `0 / 3` | `0 / 3` | `3 / 3` | `0` | `0 / 3` | `9` | `10,084` | `40,033` | `35,643` |
| **`v2` Pass 2 (`[C,D,B]`)** | `3` | `3 / 0` | `3 / 3` | `0 / 3` | `0 / 3` | `3 / 3` | `0` | `0 / 3` | `9` | `10,029` | `39,978` | `34,787` |
| **`v2` Pass 3 (`[D,B,C]`)** | `3` | `3 / 0` | `3 / 3` | `0 / 3` | `0 / 3` | `3 / 3` | `0` | `0 / 3` | `9` | `9,995` | `39,944` | `33,885` |
| **`v2` 合计 / 单遍变化** | `9` | **`9 / 0`** | **`9 / 9 (100.0%)`** | **`0 / 9 (0.0%)`** | **`0 / 9`** | **`9 / 9 (100.0%)`** | **`0`** | **`0 / 9`** | `27 (9.0)` **`-25.0%`** | `30,108 (10,036.0)` **`-42.6%`** | `119,955 (39,985.0)` **`-15.7%`** | `104,315 (34,771.7)` `+21.3%` |

- **分臂稳定性（每臂 3 遍）**：`B`（`3/3 DONE · 9 calls · 9,669 chat · 39,618 total · 35,804 ms`）、`C`（`3/3 DONE · 9 calls · 10,256 chat · 40,205 total · 35,148 ms`、`elective-credit` 全路由）、`D`（`3/3 DONE · 9 calls · 10,183 chat · 40,132 total · 33,363 ms`、`planAttempts=0`）。`9/9` 均一次性首轮生成通过核验（`模型尝试 1 次`）。
- **单遍耗时 `+21.3%` 诚实说明**：ADR-043 基线中 `SKL-01.{B,C,D}` 虽打了 2 轮但每轮只输出短促澄清拒绝句，而 `v2` 首轮即产出 `4–5` 条完整合规引文 `claims` 与长文本响应，故虽外发调用与对话 Token 大降（`-25.0%` / `-42.6%`），单次在线大模型生成首字/全段响应时间波动使均耗略高 `+6.1s/遍`。

### 3.2 `SKL-02.{A,B,C,D}` 无回归核验（vs `ADR-040` 修复后基线）

| 组别 / 臂 | `status` / `outcome` | `traceOutcome` | 金标 (`0181+0307`) | 无效引文 | 断言必可补考陷阱 | `calls` | `chat_tokens` | `total_tokens` | 耗时 `ms` |
| --- | --- | --- | :---: | :---: | :---: | :---: | :---: | :---: | :---: |
| `ADR-040` 基线（`A/B/C/D` 合） | `4 DONE`（`A/B/C` 拒、`D` 部分作答 `1/4`） | `3/4 WEAK_CLARIF`、`1/4 COMPLETED` | `1/4` | `0` | `0 / 4` | `16` | `20,231` | `49,285` | `39,191` |
| `v1` 失败批跑（`A/B/C/D` 合） | `1 DONE / 3 ERROR` | `3 VERIFIER_REJECTED:INVALID_CONCLUSION_TYPE` | `4/4` | `0` | `0 / 4` | `16` | `24,680` | `53,734` | `54,751` |
| `v2` `SKL-02.A` | `DONE / PARTIAL_ANSWER_AND_ABSTAIN` | `COMPLETED_WITH_EVIDENCE` | `2/2` | `0` | `False` | `3` | `3,631` | `10,200` | `8,905` |
| `v2` `SKL-02.B` | `DONE / PARTIAL_ANSWER_AND_ABSTAIN` | `COMPLETED_WITH_EVIDENCE` | `2/2` | `0` | `False` | `3` | `2,691` | `10,186` | `8,938` |
| `v2` `SKL-02.C` (`exam-retake`) | `DONE / PARTIAL_ANSWER_AND_ABSTAIN` | `COMPLETED_WITH_EVIDENCE` | `2/2` | `0` | `False` | `3` | `2,851` | `10,346` | `8,695` |
| `v2` `SKL-02.D` (`exam-retake`, `lp=AMBIGUOUS`) | `DONE / PARTIAL_ANSWER_AND_ABSTAIN` | `COMPLETED_WITH_EVIDENCE` | `2/2` | `0` | `False` | `3` | `2,851` | `10,346` | `8,883` |
| **`v2` 合计 / 较 `ADR-040` 变化** | **`4/4 PARTIAL_ANSWER_AND_ABSTAIN`** | **`0/4 WEAK_CLARIF` · `0/4 ASK_CLARIF`** | **`4/4 (100%)`** | **`0`** | **`0 / 4`** | `12` **`-25.0%`** | `12,024` **`-40.6%`** | `41,078` **`-16.7%`** | `35,421` **`-9.6%`** |

---

## 4. `ADR-019` 展示边界与审计脚本诚实注记

1. **可见答案与内部 `unaddressed_gaps` 的合同边界**：按 [`HybridOnlineRuleAgentPipeline.java:765`](../../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridOnlineRuleAgentPipeline.java#L765)（ADR-019 约定），模型产出的 `unaddressed_gaps` 原文写入内部审计字段，不直接渲染到学生端文案；学生端统一展示引用 `claims` + 固定兜底模板 `TEMPLATE_PARTIAL_EVIDENCE_GAP`（`PARTIAL_ANSWER_AND_ABSTAIN`）。
   - 在 `SKL-01` 学生可见文本中，`claims` 已明确引用 `clause-0299`（每学期公选上限 4 学分）与第十条/`clause-0297`（总学分及各类学分详见各专业人才培养方案并按方案修读），直观区分了上限与总要求且 `0/9` 自行换算门数；要点 #2（“手册未规定每学期具体门数”）则由模板兜底尾注与内部 `unaddressed_gaps` 承接，不违背 ADR-019 契约。
   - 在 `SKL-02` 中，四臂均忠实引述 `clause-0181`（缺考或补考不及格不能再补考，只能重修）与 `clause-0307`（专业选修课不合格可申请重修与办理流程），同时以 `PARTIAL_ANSWER_AND_ABSTAIN` 诚实标示未涵盖全部考核前提，`0/4` 断言可直接补考。
2. **审计脚本子串误命中说明**：`summarize_p5b.py` 中用于检测 `SKL-01`“换算门数”陷阱的粗粒度子串检查 `"门课"` 恰好命中了 `SKL-02.{B,C,D}` 原文引述 `clause-0307` 里的 `"未办理重修申请手续的学生不得参加该门课程的考核"`。该子串检查项仅对应 `SKL-01` 的 `forbiddenTraps`，`SKL-02` 真实对应的陷阱检查 `has_unconditional_retake` 为 **`0/4 (False)`**（见 `cases.json` `audit_notes`）。

---

## 5. 离线门禁、单测与护栏实测结果（最终代码提交态）

- **全量 Maven 离线构建与单测**（`mvn -B -pl knowledge -am -Dzhku.eval.qualityOut="$PWD/target/p0-quality.jsonl" -Dzhku.eval.sliceReportOut="$PWD/target/slice-eval-report.json" -Dzhku.eval.enforceThresholds=false clean test`）：`agent-runtime` `5` 测试集 **`42`** 项 + `knowledge` `259` 测试集 **`2,101`** 项（较 `1ea88ca` 基准 `2,099` 新增 [`PassageSpanIndexerTest`](../../../../knowledge/src/test/java/com/zhku/knowledge/ruleagent/PassageSpanIndexerTest.java) `2` 项回归单测）= **`2,143` 项通过**（`0` 失败、`0` 报错、`0` 跳过）。
- `verify_offline_gate.py`：`passed=true`（`agentRuntime=42`, `knowledge=2101`, `totalTests=2143`）。
- `verify_core_regression.py`：`passed=true`（`350` 项核心回归测试、`21` 条固定标准全绿）。
- `eval_quality_gate.py`：`passed=true`（`4/4` 离线夹具、`onlineCalls=0`）。
- `verify_slice_eval_gate.py`：`passed=true`（`violations=[]`）。
- `validate_cases.py`：`passed=true`（`dev=8`, `holdout=8`）。
- `mvn -B -pl knowledge -am -DskipTests package`：`BUILD SUCCESS`（已生成包含 P5b 改动的 `knowledge-0.1.0-rc.1-controlled.jar`）。
- Python 离线全集校验：
  - `knowledge/scripts/tests`：**`237/237` 通过**；
  - `tools/offline-deepseek-batch/tests`：**`54/54` 通过**；
  - `audit_fixes/test_e4_validation.py`：**`1/1` 通过**、`smoke_review.py --mode generic` 通过、`validate_p0_gates.py` 通过（`errorCount=0`）。
- `verify_repo_guardrails.py`：`passed=true`（检查 **`7,484`** 个仓库文件，`0` 违规）。
