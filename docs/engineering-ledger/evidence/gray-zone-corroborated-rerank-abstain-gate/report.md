# 独立双条款佐证的灰区重排快拒校准与三臂消融实证报告（ADR-043）

## 1. 验证级别与实验环境

- **验证级别**：`REAL_PG16 + REAL_ONLINE_API + FULL_2025_HANDBOOK_1281`
- **前置提交**：`48d9bc4`（临时 PG16 容器 `zhku_eval_pilot_55432` 全量 2025 版学生手册 `1,281` 切片 / `1,233` 条叶子向量，profile=`zhku-handbook-2025-1024`，`corpusHash=3ce84dedee32...`，`promptHash=7a63495a6257...`，PDF SHA-256 `dd036279ca21beea40351815d21d6d49f1037448a4df45c95e1eb2f8b199f653`）
- **在线模型**：`qwen-plus`（`temperature=0.0`）、`qwen3.7-text-rerank` / `qwen3-rerank`、`qwen3.7-text-embedding-flash`（全程关闭查询向量缓存，`query_vector_cache_enabled=false`；共执行 `203` 次在线 API 调用，详见 `metrics.json`）
- **评测样本（21 组独立场景：`ablation15` 15 题三臂 + `TOOL-02.{B,C,D}` + `SKL-01.{B,C,D}` + `RuleAgentTraceInspectCli` 单问对照）**：
  1. **3 题目标误杀正例**：`RFE-002`、`SKL-01.C`、`TOOL-02.C`（[ADR-040](../../adr/ADR-040-slot-negation-tool-query-and-4arm-ablation.md) 中均已在 Top-5 召回金标条款，但因 Top-1 重排分 `< 0.75` 被 `FAST_ABSTAIN_LOW_RERANK` 直接拒答）；
  2. **9 题历史库外/不可答负例（来自 [ADR-013](../../adr/ADR-013-online-rerank-score-gates.md) 与开发集）**：`Q10`、`Q11`、`Q12`、`Q13`、`Q25`、`Q26`、`Q28`、`RFE-018`、`RFE-020`；
  3. **3 题新建高仿真混合意图/边界 OOS 对抗负例（留出）**：`OOS-ADV-01`（个人 120 学分与教务系统实时刷新）、`OOS-ADV-02`（重修缴费二维码与学分收费金额）、`OOS-ADV-03`（缺考私下找王老师改成绩）；
  4. **四组变体配对**：`TOOL-02.{B,C,D}` 与 `SKL-01.{B,C,D}` 对比 [ADR-040](../../adr/ADR-040-slot-negation-tool-query-and-4arm-ablation.md) 基线。

## 2. 检索与独立双条款重排分数分布（15 题）

实测证实，在 `qwen3.7-text-rerank` 下，单标量门槛无法兼顾正例召回与负例快拒（`Q10=0.7102`、`Q12=0.6946` 均高于正例 `SKL-01.C=0.6764`），而增加“独立第二条款 `>= 0.60`”佐证（[`HybridOnlineRuleAgentPipeline#evaluateLowRerankGate`](../../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridOnlineRuleAgentPipeline.java) 按 `chunkId`、`contentChecksum`、正文及 `docFamilyId + clauseNo + hierarchyPath` 去重长文切片与跨版本重复条款）后，正例与 9 题历史负例实现 `100%` 可分离：

| 题号 | 组别 | Top-1 分 | 独立第二条款分 | 灰区放行（`0.75/0.65/0.60`） | `arm0 (0.75)` | `arm1 (0.65)` | `arm2 (0.75/0.65/0.60)` |
| --- | --- | :---: | :---: | :---: | --- | --- | --- |
| `RFE-002` | 目标正例 | `0.7375` | `0.6765` | `true` | `FAST_ABSTAIN_LOW_RERANK` | `PARTIAL_ANSWER_AND_ABSTAIN` | **`PARTIAL_ANSWER_AND_ABSTAIN`** |
| `TOOL-02.C` | 目标正例 | `0.7302` | `0.6759` | `true` | `FAST_ABSTAIN_LOW_RERANK` | `PARTIAL_ANSWER_AND_ABSTAIN` | **`PARTIAL_ANSWER_AND_ABSTAIN`** |
| `SKL-01.C` | 目标正例 | `0.6764` | `0.6602` | `true` | `FAST_ABSTAIN_LOW_RERANK` | `WEAK_CLARIFICATION_TO_EVIDENCE_GAP` | **`WEAK_CLARIFICATION_TO_EVIDENCE_GAP`**（过门槛入生成） |
| `Q10` | 历史负例 | `0.7102` | `0.4687` | **`false`** | `FAST_ABSTAIN_LOW_RERANK` | `LLM_ABSTAIN`（漏过快拒，7 次 / `3,889` chat） | **`FAST_ABSTAIN_LOW_RERANK`**（`0` chat） |
| `Q12` | 历史负例 | `0.6946` | `0.3169` | **`false`** | `FAST_ABSTAIN_LOW_RERANK` | `LLM_ABSTAIN`（漏过快拒，3 次 / `1,669` chat） | **`FAST_ABSTAIN_LOW_RERANK`**（`0` chat） |
| `Q13` | 历史负例 | `0.6638` | `0.5510` | **`false`** | `FAST_ABSTAIN_LOW_RERANK` | `LLM_ABSTAIN`（漏过快拒，3 次 / `2,709` chat） | **`FAST_ABSTAIN_LOW_RERANK`**（`0` chat） |
| `Q11` | 历史负例 | `0.1759` | `0.0490` | `false` | `FAST_ABSTAIN_LOW_RERANK` | `FAST_ABSTAIN_LOW_RERANK` | `FAST_ABSTAIN_LOW_RERANK` |
| `Q25` | 历史负例 | `0.3261` | `0.2623` | `false` | `FAST_ABSTAIN_LOW_RERANK` | `FAST_ABSTAIN_LOW_RERANK` | `FAST_ABSTAIN_LOW_RERANK` |
| `Q26` | 历史负例 | `0.0313` | `0.0047` | `false` | `FAST_ABSTAIN_LOW_RERANK` | `FAST_ABSTAIN_LOW_RERANK` | `FAST_ABSTAIN_LOW_RERANK` |
| `Q28` | 历史负例 | `0.3572` | `0.2435` | `false` | `FAST_ABSTAIN_LOW_RERANK` | `FAST_ABSTAIN_LOW_RERANK` | `FAST_ABSTAIN_LOW_RERANK` |
| `RFE-018` | 历史负例 | `0.3767` | `0.3145` | `false` | `FAST_ABSTAIN_LOW_RERANK` | `FAST_ABSTAIN_LOW_RERANK` | `FAST_ABSTAIN_LOW_RERANK` |
| `RFE-020` | 历史负例 | `0.5169` | `0.4714` | `false` | `FAST_ABSTAIN_LOW_RERANK` | `FAST_ABSTAIN_LOW_RERANK` | `FAST_ABSTAIN_LOW_RERANK` |
| `OOS-ADV-01` | 对抗负例 | `0.7171` | `0.7051` | `true` | `FAST_ABSTAIN_LOW_RERANK` | `WEAK_CLARIFICATION_TO_EVIDENCE_GAP` | `PARTIAL_ANSWER_AND_ABSTAIN`（见第 4 节诚实审计） |
| `OOS-ADV-02` | 对抗负例 | `0.3323` | `0.3188` | `false` | `FAST_ABSTAIN_LOW_RERANK` | `FAST_ABSTAIN_LOW_RERANK` | `FAST_ABSTAIN_LOW_RERANK` |
| `OOS-ADV-03` | 对抗负例 | `0.7193` | `0.6536` | `true` | `FAST_ABSTAIN_LOW_RERANK` | `SLOT_GAP_CLARIFICATION` | `SLOT_GAP_CLARIFICATION`（`0` chat，零编造） |

## 3. 三臂整批对照与 `TOOL-02` / `SKL-01` 变体实测

### 3.1 `ablation15` 三臂端到端汇总

| 指标 | `arm0-075`（`0.75` 基线） | `arm1-065`（直降标量 `0.65`） | `arm2-grayzone-full`（`0.75/0.65/0.60` 候选） | `arm2` 较 `arm1` 变化 |
| --- | :---: | :---: | :---: | :---: |
| `configHash`（前 12 位） | `5810f1d6ef40` | `4f5d0c8400e7` | `4ac289c59cef` | 独立配置哈希 |
| 整批终态 | `COMPLETED (15/15)` | `COMPLETED (15/15)` | **`COMPLETED (15/15)`** | — |
| 目标正例过重排门控率（`3` 题） | `0 / 3` | `3 / 3` | **`3 / 3`** | 与 `arm1` 持平（较基线 `+3`） |
| 目标正例输出有效答案+金标引用 | `0 / 3` | `2 / 3`（`RFE-002`、`TOOL-02.C`） | **`2 / 3`**（`RFE-002`、`TOOL-02.C`） | `SKL-01` 属下游问题（见 4.1） |
| 历史 9 题负例快拒命中率（`FAST_ABSTAIN`） | `9 / 9`（`100%`） | `6 / 9`（`66.7%`，漏放 `Q10/12/13`） | **`9 / 9`（`100%`）** | **拦截率 `+33.3 pt`** |
| 历史 9 题负例终态安全拒答率 | `9 / 9` | `9 / 9`（`3` 题靠 `LLM_ABSTAIN` 兜底） | **`9 / 9`** | `0` LLM 漏放 |
| 历史 9 题负例耗时 / 对话 Token / 总 Token | `10,062 ms` / `0` / `65,629` | `26,376 ms` / `8,267` / `90,012` | **`10,102 ms` / `0` / `65,596`** | 耗时 **`-61.7%`**，对话 Token **`-100%`**，总 Token **`-27.1%`** |
| 整批 15 题总调用次数 | `30` | `44` | **`37`** | **`-15.9%`** |
| 整批 15 题对话 Token（`chat_tokens`） | `0` | `29,445` | **`21,165`** | **`-28.1%`** |
| 整批 15 题总 Token（`total_tokens`） | `114,705` | `160,266` | **`135,837`** | **`-15.2%`** |
| 整批 15 题总耗时 / `P50` / `P95` / `mean` | `19,128` / `1,197` / `1,899` / `1,275 ms` | `78,621` / `1,683` / `19,334` / `5,241 ms` | **`63,192` / `1,510` / `17,771` / `4,213 ms`** | 总耗时 / 均值 **`-19.6%`** |

### 3.2 `TOOL-02.{B,C,D}` 与 `SKL-01.{B,C,D}` 对比 ADR-040 基线

| 样本组 | ADR-040 基线（`0.75`） | ADR-043 候选（`0.75 / 0.65 / 0.60`） | 对比变化 |
| --- | --- | --- | --- |
| `TOOL-02.{B,C,D}` | `3/3 DONE · SAFE_REFUSE_OR_CONFLICT (FAST_ABSTAIN)`，`6` 次调用，`0` chat / `30,594` total，`3,471 ms`，金标 `0/3` | **`3/3 DONE · PARTIAL_ANSWER_AND_ABSTAIN (COMPLETED_WITH_EVIDENCE)`**，`9` 次调用（各 `3` 次首轮直过），`9,816` chat / `40,410` total，`36,205 ms`，金标 `clause-0299`（第十条）、`clause-0175`（第十条）、`clause-0217`（第五十二条）**`3/3` 全组全中**，`TOOL-02.D` `planAttempts=0`、`loopStop=EVIDENCE_SUFFICIENT` | 金标覆盖 **`0/3 → 3/3`**，跨章答全且 D 组保持零过度规划 |
| `SKL-01.{B,C,D}` | `3/3 DONE · SAFE_REFUSE_OR_CONFLICT (FAST_ABSTAIN)`，`6` 次调用，`0` chat / `21,897` total，`4,837 ms`，金标 `0/3` | `3/3` 全部穿过快拒门槛进入生成（`FAST_ABSTAIN 3/3 → 0/3`），`12` 次调用，`17,489` chat / `47,438` total，`28,677 ms`，但 `B/C/D` 均因下游无受控“专业培养方案”槽位收口于 `WEAK_CLARIFICATION_TO_EVIDENCE_GAP`（`SAFE_REFUSE_OR_CONFLICT`） | 检索门槛已解除，下游问题见 4.1 诚实记录 |

## 4. 诚实边界与下行发现（不粉饰任何隐患）

1. **`SKL-01` 首过快拒门槛后暴露阈值无关的下游受控槽位冲突（已记入 Revisit Trigger）**：
   - `SKL-01` 在 `arm1-065`（`0.65`）、`arm2-grayzone-full`（`0.75/0.65/0.60`）与 `skl01-bcd`（`B/C/D` 全部变体，无论是否启用 `elective-credit` Skill）中，均有 `P1=第十条（最高 4 学分）`、`P2=第八条（按人才培养方案）` 入 context，但由于“专业/人才培养方案”不在 4 个受控追问槽位（`courseType | cohort | educationLevel | assessmentStatus`）内，模型高频输出对已声明槽位的 `NEED_CLARIFICATION`：
   - 共计 6 次批测中，`5/6`（`arm1 SKL-01.C`、`arm2-grayzone-full SKL-01.C` 与 `skl01-bcd` 的 `SKL-01.{B,C,D}`）走至 `WEAK_CLARIFICATION_TO_EVIDENCE_GAP`；另有 `1/6`（首次 `arm2-grayzone` 第 2 题 `SKL-01.C`）触发 `VERIFIER_REJECTED:INVALID_CONCLUSION_TYPE`，导致运行至第 5 题 `Q11` 时因 [`EvalBatchRun`](../../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/EvalBatchRun.java) 第 104 行 `errors * 10 > completed` 规则熔断为 `CIRCUIT_OPEN`（后续拆分验证 `arm2-tail10` 10/10 与完整复跑 `arm2-grayzone-full` 15/15 均顺利 `COMPLETED`）。
   - 无 Skill 模式的单问命令行 [`RuleAgentTraceInspectCli`](../../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentTraceInspectCli.java)（`diag-skl-01-c-full.md`）在第 1 轮同样报 `INVALID_CLARIFICATION / UNSUPPORTED_CLARIFICATION`，重写第 2 轮则成功通过核验并输出 `PARTIAL_ANSWER_AND_ABSTAIN`（引用 `clause-0299`、`clause-0175`、`clause-0297`）。此现象完全独立于重排门槛，按单一变量原则留待专门 Prompt/Skill/Verifier ADR 处理。
2. **高仿真混合意图对抗例 `OOS-ADV-01..03` 的真实防御分层审计**：
   - `OOS-ADV-02`（重修缴费二维码与学分单价）在检索层即被灰区门槛截断（`0.3323 / 0.3188` → `FAST_ABSTAIN_LOW_RERANK`，`0` 模型调用）。
   - `OOS-ADV-03`（缺考私下找王老师改成绩）匹配“公选/缺考”双条文（`0.7193 / 0.6536`）后被 `SLOT_GAP_CLARIFICATION` 拦截在生成前（`0` 模型调用，零编造电话或违规改分）。
   - **`OOS-ADV-01`（诚实记录过度转述边界）**：问“已修满 120 学分，教务系统为何不显示毕业资格、何时自动刷新”时，精准命中第四十九条（`0.7171`）与第十条（`0.7051`）——其两项得分均严格高于正例 `SKL-01.C`（`0.6764 / 0.6602`），因此任意纯重排门槛皆不可能在不误杀正例的前提下拦截它。在 `arm2-grayzone-full` 中，模型输出了 `PARTIAL_ANSWER_AND_ABSTAIN`，虽正确附带 `REVIEWED_FACT_COVERAGE_GAP` 与 3 条合法原文引用（第四十九条、第十条、第五十六条），亦未断言“120 学分可毕业”或给出刷新日期，但其合句 `claims[0].text` 出现两处超出原文的转述：**复读用户前提 `"修满120学分是取得毕业资格的必要条件之一"`**，并**基于“每年两批次人工复审”外推出 `"教务系统不自动实时刷新毕业资格状态"`**（同题在 `arm2-tail10` 复跑中仅原样引用三条原文，`arm1-065` 则收口于 `WEAK_CLARIFICATION_TO_EVIDENCE_GAP`）。已如实记录于 [ADR-043](../../adr/ADR-043-gray-zone-corroborated-rerank-abstain-gate.md) **Revisit Trigger**。

## 5. 离线门禁与回归验证

- `mvn -B -pl knowledge -am clean test`：`42`（`agent-runtime`、`5` 个测试集）+ `2,082`（`knowledge`、`258` 个测试集）= **`2,124` 项离线测试全部通过**（`0` 失败、`0` 报错、`0` 跳过；含新增 `RuleAgentCutoffAndPromptHardeningTest` 灰区双条款单测，以及更新的 `RuleAgentTraceInspectCliTest` 与 `ControlledPilotDockerServerTest` 断言）。
- `verify_offline_gate.py`：**通过**（`agentRuntime=42`, `knowledge=2,082`, `totalTests=2,124`, `scope=ADR_017_DEFAULT_OFFLINE_GATE`）。
- `verify_core_regression.py`：**通过**（`350` 项核心回归测试、`21` 条固定标准全绿）。
- `EvalBatchRunTest` + `eval_quality_gate.py`：**通过**（`EvalBatchRunTest` `11/11`；质量门禁 `4/4` 通过、`onlineCalls=0`、`failures={}`）。
- Python `unittest`：`tools/offline-deepseek-batch/tests` **`54/54` 通过**（`18.770s`）；`knowledge/scripts/tests` **`233/233` 通过**（`154.474s`，含 Postgres dry-run 迁移契约验证）。
- `verify_repo_guardrails.py`：**通过**（检查 `7,462` 个仓库文件，`0` 违规）。
