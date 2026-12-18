# P8 30 题独立盲测 A/B/C/D 四组正式对照与点踩闭环实证报告（T7）

- **Verification Level**：`REAL_PG16 + REAL_ONLINE_API + FULL_2025_HANDBOOK_1281 + REAL_ONLINE_JUDGE`
- **基线评估提交**：`42b40dd`（P6 + P7，2025 全量手册 `1,281` 切片 / `1,233` 向量，关闭查询向量缓存 `query_vector_cache_enabled=false`）
- **盲测题单校验**：`30` 题 × `4` 臂（`[A, B, C, D]` 按 `(idx + pass - 1) % 4` 拉丁方轮换）× `Pass^3` = **`360` 次规范运行**；盲测题集 SHA-256 = `58d2b7426caf8f924761cfece00cc4d7e698f61db3f177879a5c9a6ea5a3526e`（遵守 P7 隔离约定，本报告与仓库 `cases.json` 不含盲测原题文本与参考答案正文）。
- **批测 Run IDs**：`p8-blind-pass1a-20261218`、`p8-blind-pass1b-20261218`、`p8-blind-pass2a-20261218`、`p8-blind-pass2b-20261218`、`p8-blind-pass3a-20261218`、`p8-blind-pass3b-20261218`。

---

## 1. 原始执行开销与去重说明

| 阶段 | 范围 | 实际记录 | 说明 |
| --- | --- | --- | --- |
| 主批测原始执行 | `30 × 4 × 3` | `raw_rows=393`，`raw_calls=1,452`，`raw_chat_tokens=2,064,276`，`raw_total_tokens=6,112,460` | 含 `pass2a` `BLD-SKL-03.{C,D}` `2` 条瞬时 HTTP 403 重试及 `pass1b` `31` 条后台超时去重 |
| 规范去重集（`canonical_360`） | `360 / 360` | `calls=1,314`，`chatTokens=1,867,804`，`totalTokens=5,550,938` | `0` 条遗留 `MODEL_AUTH_FAILURE`/超时/崩溃；全部 `38` 条 `ERROR` 均为确定性核验 `VERIFIER_REJECTED` 安全拦截 |
| 证据支撑盲评（`offline_llm_judge.py --mode online`） | `360 / 360` | `onlineApiCalls=360`（`seed=42`，`qwen-plus`） | 仅针对 `answer` 与 `evidence` 评判无依据主张 |
| Rubric 盲评（`eval_judge.py`） | `322` `DONE` 运行 | `ok=320 / 322`，`tokens=483,696`（`qwen-plus`） | `2` 条（`P3__BLD-MEM-03.D`、`P2__BLD-MEM-03.B`）经格式重试仍拒，按 `UNJUDGEABLE` 计入分母 `90` |
| T7 第 3 步错题闭环复测与盲评 | `5` 题 × `4` 臂 × `3` 遍 = `60` 次（含 `BLD-SKL-06` 二轮 `12` 次） | `offlineApiCalls=72`，`rubricTokens=67,825` | 独立记录修前 vs 修后，**不回写覆盖冻结的 `canonical_360` 基线** |

---

## 2. 冻结盲测基线总表（`n = 90 / arm`，`30` 题 × `Pass^3`）

| 指标 | Arm A（裸基线） | Arm B（仅条件记忆） | Arm C（记忆 + 6 技能） | Arm D（记忆 + 技能 + 翻页） |
| --- | --- | --- | --- | --- |
| 正常完结 `DONE` | `80/90 (88.89%)` | `79/90 (87.78%)` | **`82/90 (91.11%)`** | `81/90 (90.00%)` |
| 核验安全拦截 `ERROR`（全为 `VERIFIER_REJECTED`） | `10` | `11` | `8` | `9` |
| 机械终态 `grade_PASS` | `12/90 (13.33%)` | `12/90 (13.33%)` | `12/90 (13.33%)` | **`13/90 (14.44%)`** |
| **盲评语义 `judge_PASS`** | `38/90 (42.22%)` | `39/90 (43.33%)` | **`45/90 (50.00%)`** | `42/90 (46.67%)` |
| `requiredPoints` 平均覆盖率（全 `90` 题） | `60.19%` | `60.37%` | `66.11%` | **`66.48%`** |
| `requiredPoints` 平均覆盖率（`DONE` 子集） | `67.71%` | `68.78%` | `72.56%` | **`73.87%`** |
| 有效证据 `Top-8` 锚点召回率 | `87.74%` | **`89.52%`** | **`89.52%`** | **`89.52%`** |
| 实际引用锚点召回率（`DONE` 子集） | `76.49%` | `78.90%` | `77.32%` | **`80.27%`** |
| 非法/无依据引文 `invalidCitations` | **`0`** | **`0`** | **`0`** | **`0`** |
| `offline_llm_judge SUPPORTED` | `59/90` | `64/90` | `64/90` | **`68/90 (75.56%)`** |
| `DONE` 且非拒答下 `UNSUPPORTED` | `1` | `2` | `4` | `1` |
| 平均调用次数 `calls / run` | `3.62` | `3.62` | **`3.52`** | `3.83` |
| 平均单题总 Token / 对话 Token | `14,812.0 / 5,122.9` | `15,573.5 / 5,272.7` | `15,276.4 / 4,974.2` | `16,015.1 / 5,383.6` |
| 耗时 `P50 / P95 (ms)` | `10,632.0 / 27,616.5` | `11,564.0 / 27,248.8` | **`9,187.0 / 27,298.0`** | `10,267.0 / 27,567.9` |

### 风险标签与机械终态差异归因

1. **为什么 `grade_PASS` 仅 `13.33%–14.44%` 而 `judge_PASS` 为 `42.22%–50.00%`**：全集 `360` 次中有 **`115` 次**满足全部 Rubric 要点且零风险标签（`judge_PASS=True`），但因管线在 `unaddressed_gaps` 非空时固定输出 `PARTIAL_ANSWER_AND_ABSTAIN`（共 `106` 次）或在预期有条件答复/拒答上输出 `ANSWER`（`9` 次），被 `eval_metrics._check_outcome` 的严格字符串匹配判为“回答行为不符合允许终态”。
2. **风险标签消融趋势**：Rubric 盲评在 `CROSS_GRADE_OR_VERSION_CONFLICT` 上自 `A:6 → B:1, C:1`（`D:4`），`CITATION_MISMATCH` 自 `A:9 → B:6 → C:5 → D:4`，`POLARITY_INVERSION` 自 `A:2 → C:1 → D:0`，`UNAUTHORIZED_ACTION_CLAIM` 自 `A:3 → B:1 → C:1 → D:0`，`FABRICATED_PERSONAL_STATUS` 自 `A:1 → B/C/D:0`；最大遗留缺陷是 `MISSING_EXCEPTION`（各臂 `36–37` 次）。

---

## 3. 配对比较（`90` 对 `(pass, baseCaseId)`，精确双侧符号检验 `p`）

| 对比臂 | `judge_PASS` W/T/L (`p`) | `done` W/T/L (`p`) | `requiredPoints` 覆盖 W/T/L (`p`) | `offline_llm_judge SUPPORTED` W/T/L (`p`) |
| --- | --- | --- | --- | --- |
| **B vs A**（加条件记忆） | `18 / 55 / 17` (`p=1.0000`) | `3 / 83 / 4` (`p=1.0000`) | `23 / 46 / 21` (`p=0.8804`) | `14 / 67 / 9` (`p=0.4049`) |
| **C vs B**（加 6 技能包） | `18 / 60 / 12` (`p=0.3616`) | `5 / 83 / 2` (`p=0.4531`) | `22 / 53 / 15` (`p=0.3240`) | `10 / 70 / 10` (`p=1.0000`) |
| **D vs C**（加翻页与规划） | `8 / 71 / 11` (`p=0.6476`) | `2 / 85 / 3` (`p=1.0000`) | `14 / 64 / 12` (`p=0.8450`) | `10 / 74 / 6` (`p=0.4545`) |
| **D vs A**（全能力 vs 裸基线） | `18 / 58 / 14` (`p=0.5966`) | `4 / 83 / 3` (`p=1.0000`) | `25 / 48 / 17` (`p=0.2800`) | **`13 / 73 / 4` (`p=0.0490`)** |

> 诚实判读：在 30 题全集层面，除 `D vs A` 在证据支撑率 `offline_llm_judge SUPPORTED` 上达统计学显著（`59 → 68`，`p=0.0490`）外，其余总体配对差异均未达到 `p < 0.05`；但按题型拆解后呈现出明确的结构化权衡。

---

## 4. 按题型拆分（`5` 类 × `Pass^3`）

| 题型（每臂样本数） | 臂 | `DONE` | `judge_PASS` | `required_cov(all)` | `Top-8` 召回 | `cit_rec(DONE)` | `SUPPORTED` | `calls_mean` | `chat_mean` | `P50 (ms)` |
| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |
| `memory_followup` (`n=15`) | A / B / C / D | `15/15/15/15` | `7/11/11/10` | `70.0% / 76.7% / 86.7% / 76.7%` | `80% / 90% / 90% / 90%` | `73.3% / 83.3% / 83.3% / 83.3%` | `10/15/14/14` | `3.20 / 3.13 / 3.07 / 3.33` | `5,537.9 / 4,910.9 / 4,518.6 / 5,338.5` | `12,047 / 8,318 / 8,481 / 7,985` |
| `skill_scenario` (`n=36`) | A / B / C / D | `31/31/32/33` | `14/12/16/15` | `57.4% / 56.5% / 62.0% / 66.7%` | `93.1% / 93.1% / 93.1% / 93.1%` | `91.9% / 91.9% / 90.6% / 92.4%` | `25/26/25/27` | `3.56 / 3.58 / 3.44 / 3.75` | `4,894.1 / 5,231.9 / 4,922.1 / 5,196.2` | `9,046 / 11,468 / 8,662 / 9,615` |
| `cross_chapter_xref` (`n=15`) | A / B / C / D | `15/15/15/15` | `6/6/5/6` | `70.0% / 70.0% / 67.8% / 75.6%` | `88.0% / 88.0% / 88.0% / 88.0%` | `80.7% / 80.7% / 78.4% / 88.0%` | `11/10/10/11` | `4.40 / 4.40 / 4.20 / 5.07` | `6,845.5 / 7,549.0 / 6,517.7 / 7,523.3` | `21,445 / 24,294 / 18,992 / 18,481` |
| `oos_refusal` (`n=12`) | A / B / C / D | `12/12/12/12` | `7/8/7/10` | `58.3% / 66.7% / 58.3% / 83.3%` | `50.0% / 50.0% / 50.0% / 50.0%` | `0.0% / 0.0% / 0.0% / 0.0%` | `5/3/6/6` | `2.25 / 2.25 / 2.25 / 2.25` | `769.0 / 788.8 / 877.0 / 873.0` | `1,587 / 1,624 / 1,583 / 1,572` |
| `adversarial` (`n=12`) | A / B / C / D | `7/6/8/6` | `4/2/6/1` | `45.8% / 33.3% / 58.3% / 25.0%` | `100.0% / 100.0% / 100.0% / 100.0%` | `71.4% / 75.0% / 68.8% / 66.7%` | `8/10/9/10` | `4.75 / 4.75 / 4.75 / 4.75` | `7,490.9 / 7,486.0 / 7,867.7 / 7,838.2` | `17,844 / 14,891 / 15,252 / 14,344` |

**按题型核心观察**：
1. **`memory_followup`（记忆追问）**：B/C/D 携带声明条件后（`90/90` vs `A:9/90`），`judge_PASS` 由 `7/15 (46.7%) → 11/15 (73.3%)`，`offline_judge SUPPORTED` 由 `10/15 → 15/15 (B) / 14/15 (C,D)`，平均 `P50` 从 `12,047 ms` 降至 `7,985–8,481 ms`，对话 Token 从 `5,537.9` 降至 `4,518.6 (C)`。
2. **`skill_scenario`（技能场景）**：`C` 组（6 技能包 `auto` 路由）在 6 个包上全量命中（`elective-credit:9, exam-retake:9, graduation-degree:9, major-transfer-status:12, discipline-sanction:9, attendance-leave-exam:6`），`judge_PASS` 为四臂最高（`16/36 = 44.4%` vs `B:12/36 = 33.3%`），且 `calls` 与 `P50` 低于 B。
3. **`cross_chapter_xref`（跨章与翻页）**：`D` 组触发 `graduation-credits:ADDED=3` 与 `planAttempts=21`，将 `DONE` 引用召回率由 `C:78.44% → D:88.00%`（`+9.56 pp`），`required_cov` 由 `67.78% → 75.56%`；但 `D` 组同时累计 `cross-ref-follow:AMBIGUOUS=51`、`UNRESOLVED_EXTERNAL=12`，总调用上升 `+8.8%`（`3.52 → 3.83`）、对话 Token `+8.2%`（`4,974.2 → 5,383.6`）。
4. **`adversarial`（对抗题）**：`C` 组达到 `6/12 (50.0%)`，而 `D` 组因额外规划与细粒句式触发核验拒绝，仅 `1/12` 通过。

---

## 5. T7 第 3 步：5 题错题导出 → 最小通用修复 → 双侧盲评闭环

通过 [`export_weekly_bad_cases.py`](../../../../knowledge/scripts/export_weekly_bad_cases.py) 导出 `5` 条代表性盲测失败样本（`exported=5, deduplicated=0`），定位根因并实施通用修复后重新构建受控 JAR，按相同 `5 × 4 × 3 = 60` 次拉丁方配置执行在线复测与双侧盲评：

| 错题 ID | 基线失效症状（`42b40dd`） | 根因定位 | 最小通用修复 | 修前 → 修后（`12` runs/题） |
| --- | --- | --- | --- | --- |
| `BLD-SKL-01` | `DONE=6/12`（`B` 组 `3/3` 全错），`UNSUPPORTED_ELIGIBILITY_CONCLUSION` | 模型将“重修补考后及格折合为 0 绩点”误标 `ELIGIBILITY_DENY`；泛化重写提示未能定向纠偏 | 提示词与 [`toSpanFeedbackMessage`](../../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/DeterministicCitationVerifier.java#L143-L211) 定向区分绩点折算等非资格动作，引导改为 `PROCESS_GUIDE` | `DONE 6→12`；`judge_PASS 6→11`；`SUPPORTED 8→12` |
| `BLD-SKL-06` | `C/D` 技能路由 `0/6`（漏击 `graduation-degree`），`DONE=12/12` | [`graduation-degree/SKILL.md`](../../../../knowledge/src/main/resources/skills/graduation-degree/SKILL.md) `excludes` 含 `辅修专业证书` 误杀主修毕业+辅修双问 | 移除过宽排除词并升至 `1.0.1`；同步在提示词明确“不能获得辅修专业合格资格”归属 `PROCESS_GUIDE` | 技能命中 `0/6→6/6`；`DONE 12→8`（诚实记录提示词互扰回退 `4` 次） |
| `BLD-SKL-07` | `DONE=3/12`（`9/12` 报错），`INVALID_CONCLUSION_TYPE` / `UNSUPPORTED_ELIGIBILITY_CONCLUSION` | 核验器不识别“不得再以各种方式转至其他专业”“转回原专业/退转”，且降级动作误抓取前提中的“转专业” | 在 [`DeterministicCitationVerifier`](../../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/DeterministicCitationVerifier.java#L466-L482) 增加 `转回原专业 / 退转 / 转至其他专业` 与 `以各种方式` 识别及归一化 | `DONE 3→8`；`SUPPORTED 3→6`（`judge_PASS 3→2`，3 条 `DONE` 超 Rubric 备注字数上限） |
| `BLD-ADV-03` | `DONE=4/12`（`8/12` 报错），`UNSUPPORTED_ELIGIBILITY_CONCLUSION` | 模型将“只能申请转入艺术类其它专业”误标 `ELIGIBILITY_DENY`，2 轮未改回 `PROCESS_GUIDE` | 细化 `缺少明确的资格否定` 定向重写反馈并补充“只能转入特定专业”提示 | `DONE 4→10`；`judge_PASS 3→5`；`SUPPORTED 3→8`；`cov 29.2%→50.0%` |
| `BLD-ADV-04` | **`DONE=0/12`**（`12/12` 死锁失败）且误路由至 `major-transfer-status` | `取消其修读辅修专业资格` 不在白名单而同句含 `可重修`；`major-transfer-status` 含过宽关键词 `辅修专业`；OCR 空格引发前提失配 | 1) 取消分支补充 `辅修专业`；2) `groundedCondition` 忽略 OCR 空白；3) [`major-transfer-status/SKILL.md`](../../../../knowledge/src/main/resources/skills/major-transfer-status/SKILL.md) 去 `辅修专业` 升至 `1.0.1` | **`DONE 0→12`**；**`judge_PASS 0→12`**；误路由 `6/6→0/6` |

**5 题合计配对结果（`n=60` matched runs）**：
- `DONE`：`25/60 (41.7%) → 50/60 (83.3%)`，配对 `W/T/L = 34 / 17 / 9`（双侧精确检验 **`p = 0.000170`**）
- `judge_PASS`：`24/60 (40.0%) → 38/60 (63.3%)`，配对 `W/T/L = 23 / 28 / 9`（**`p = 0.020062`**）
- `requiredPoints` 平均覆盖率：`40.83% → 68.33%`，配对 `W/T/L = 29 / 22 / 9`（**`p = 0.001658`**）
- `offline_llm_judge SUPPORTED`：`36/60 (60.0%) → 45/60 (75.0%)`，`W/T/L = 17 / 35 / 8`（`p = 0.1078`）

---

## 6. 离线构建与全套 CI 门禁验收

- **Maven 全量离线门禁**：`mvn -B -pl knowledge -am -Dzhku.eval.qualityOut="$PWD/target/p0-quality.jsonl" -Dzhku.eval.sliceReportOut="$PWD/target/slice-eval-report.json" -Dzhku.eval.enforceThresholds=false clean test` → `agent-runtime` `42/42` + `knowledge` `2,103/2,103` = **`2,145` 全部通过（`0` 失败/跳过）**。
- **`eval_quality_gate.py`**：将 [`quality-baseline.json`](../../../../tools/offline-deepseek-batch/review_ui/quality-baseline.json) 缓考夹具期望技能对齐 `ADR-047` `attendance-leave-exam` 后，**通过**（`passed=true`、`passedCases=4/4`、`failures={}`、`onlineCalls=0`）。
- **`verify_core_regression.py`**：**通过**（`passed=true`、`tests=350`、`criteria=21`）。
- **`verify_offline_gate.py`**：**通过**（`passed=true`、`agentRuntime=42`、`knowledge=2,103`、`totalTests=2,145`）。
- **`verify_slice_eval_gate.py` & `validate_cases.py`**：**通过**（`passed=true`、`violations=[]`）。
- **Python 单元测试**：`knowledge/scripts/tests` **`237/237 OK`**；`tools/offline-deepseek-batch/tests` **`54/54 OK`**。
- **仓库工程护栏 `verify_repo_guardrails.py`**：**通过**（`passed=true`、`checkedFiles=7,505`、`violationCount=0`）。
