# T6 评测工作台五步归因漏斗实证报告

- **Verification Level**：`SYNTHETIC_FIXTURE + LOCAL_FRONTEND_BUILD`
- **基线提交**：`8388525`
- **在线调用次数**：`0`（纯离线确定性归因与脱敏遥测回放）

## 1. 五步归因口径

| 顺序 | 枚举标识 | 中文标签 | 判定依据（互斥，按首因优先级） |
| ---: | --- | --- | --- |
| 1 | `RETRIEVAL_MISS` | 首检漏召回 | 必需锚点未进入 `retrieved`（若同时存在工具错误且含预期/实际工具记录，则改归步骤 3） |
| 2 | `RERANK_OR_CUTOFF_DROP` | 重排/截尾误裁 | 必需锚点未进入 `effectiveTop8`（无则看 `reranked[:5]`）或 `contextKeys` |
| 3 | `SKILL_OR_TOOL_ERROR` | 漏补查/错选工具 | 工具返回 `CONFLICT`/`UNAVAILABLE`/`REF_CROSS_VERSION`、规划异常终止，或 C/D 组错选技能、D 组漏/错工具 |
| 4 | `CONDITION_OR_CLARIFICATION` | 条件与澄清失误 | 生效条件与 `expectedConditions` 不符、命中 `CROSS_GRADE_OR_VERSION_CONFLICT`、应澄清未澄清或过度澄清 |
| 5 | `GENERATION_OR_VERIFICATION` | 生成总结失真 | 漏但书、极性反转、引用错配、终态不符或 `VERIFIER_REJECTED` / `FAIL_SAFE` 拦截；基础设施超时/崩溃单列为 `unattributedErrors` |

## 2. 演示样例与 P8 脱敏遥测回放

### 2.1 内置 `demo` 样例（`n = 12 / variant`）

| 版本 | 总题数 | PASS | FAIL | UNJUDGEABLE | 已归因失败 | 未归因异常 | ① 首检漏召回 | ② 重排/截尾误裁 | ③ 漏补查/错选工具 | ④ 条件与澄清失误 | ⑤ 生成总结失真 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| `baseline` | 12 | 7 | 4 | 1 | 4 | 0 | 1 (`DEMO-010`) | 0 | 0 | 1 (`DEMO-013`) | 2 (`DEMO-002`, `DEMO-005`) |
| `candidate` | 12 | 9 | 2 | 1 | 2 | 0 | 0 | 0 | 0 | 0 | 2 (`DEMO-005`, `DEMO-006`) |

### 2.2 P8 `canonical_360` 脱敏遥测回放（`n = 90 / arm`，`360` 次规范运行）

> 诚实边界：`docs/engineering-ledger/evidence/p8-blind-four-arm-ablation/cases.json` 未保存原始 `retrieved` 列表、`expectedSkill` 与 `expectedTools`，因此召回不足 `100%` 的样本按已有 `top8Recall < 1.0` 字段归入 `RERANK_OR_CUTOFF_DROP`（真实工作台实时运行具备完整 `retrieved`/`reranked`/`contextKeys`）。

| 臂 | 样本数 | `FAIL` | `ERROR`（全为 `VERIFIER_REJECTED`） | 已归因合计 | 未归因异常 | ① 首检漏召回 | ② 重排/截尾/Top-8 缺失 | ③ 漏补查/错选工具 | ④ 条件与澄清失误 | ⑤ 生成总结失真 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |
| Arm A | 90 | 42 | 10 | 52 | 0 | 0 | 14 | 0 | 5 | 33 |
| Arm B | 90 | 40 | 11 | 51 | 0 | 0 | 7 | 0 | 1 | 43 |
| Arm C | 90 | 37 | 8 | 45 | 0 | 0 | 8 | 0 | 1 | 36 |
| Arm D | 90 | 39 | 9 | 48 | 0 | 0 | 7 | 0 | 4 | 37 |

## 3. 隐私与回归验收

- **导出防泄漏**：`eval_server.export_report()` 仅输出步骤名、计数、占比与脱敏 `caseId`，单测验证不包含任何 `question` 原文。
- **测试与构建**：
  - `python3 -B -m unittest discover -s tools/offline-deepseek-batch/tests -p "test_*.py"`：**59/59 OK**（新增 `FunnelTest` 覆盖五桶互斥与基础设施异常分离）；
  - `python3 -B -m unittest discover -s knowledge/scripts/tests -p "test_*.py"`：**237/237 OK**；
  - `tools/offline-deepseek-batch/review_ui/dashboard`：`npm test` **8/8 pass**，`npm run build` 成功。
