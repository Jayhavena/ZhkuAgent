# 受控交叉引用翻页工具离线工程验收报告（ADR-044 / P3）

## 1. 验证级别与当前状态

- **验证级别**：`SYNTHETIC_FIXTURE + MOCK_OR_H2 + PENDING_ONLINE_EVAL`
- **前置基线提交**：`1be9ebf`（P2 已提交冻结题集 [`experiment-xref-v1.jsonl`](../../../../tools/offline-deepseek-batch/review_ui/experiment-xref-v1.jsonl)，SHA-256 `4dcbe0c8cb05f085f943264e5732aa3ba23d95554bcd5b063bb81dae1bd08335`；共 `12` 题：`XREF-01`–`08` + `XREF-NEG-01`–`04`）
- **在线模型调用**：`0` 次（P3 为纯离线编码与门禁验证；在临时 PG16 + 无缓存百炼下的三臂 `× Pass^3` 同题消融将在 **P4** 执行后回填本目录与 [ADR-044](../../adr/ADR-044-controlled-cross-reference-follow-tool.md)）

## 2. 受控翻页实现摘要与安全不变量核对

| 模块 / 组件 | 实现职责与约束 | 验证覆盖 |
| --- | --- | --- |
| [`CrossReferenceLookupPort`](../../../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/CrossReferenceLookupPort.java) 与 [`RuleAgentOnlineSupport#jdbcCrossReferenceLookup`](../../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentOnlineSupport.java) | 隔离 PG16 只读查询与 `listKnownRegulationRoots`，按 `(docFamilyId, docVersion, clauseNo, hierarchyPath)` 拉取同版本父条款全切片 | `ArchitectureBoundaryTest` `7/7` 全绿 |
| [`CrossReferenceCatalog`](../../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/CrossReferenceCatalog.java) | 复用 P1 [`audit_cross_references.py`](../../../../knowledge/scripts/audit_cross_references.py) 五类模式与 `deriveRegulationRoot`，仅将唯一解析且未在证据中的同版本引用编号为 `ref-1..ref-k`（上限 `6`）；库外/模糊/跨版本记 `UNRESOLVED_EXTERNAL` / `AMBIGUOUS` / `REF_CROSS_VERSION`（诊断上限 `2`），不检索 | `CrossReferenceFollowTest` `14/14`（正则覆盖 8 正 + 4 负、已覆盖剪枝、库外与模糊只记不查、跨版本拦截） |
| [`SkillToolLoop`](../../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/SkillToolLoop.java) 与 [`HybridOnlineRuleAgentPipeline`](../../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridOnlineRuleAgentPipeline.java) | 调度动作扩展 `{"action":"follow","ref":"ref-k"}`，禁止自由文本/条款号；每轮最多翻页 `1` 次，复用调用/Token 预算；拦截 `REF_NOT_ALLOWED` / `REF_DUPLICATE` / `REF_CROSS_VERSION`；双出处窗 `420/600` 与 `followCrossReference` / `mergeCrossRefPassages` 二次防跨版本校验 | `CrossReferenceFollowTest` `14/14` + `SkillToolLoopTest` `23/23` |
| [`HybridOnlinePipelineConfig`](../../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridOnlinePipelineConfig.java)、[`ControlledPilotDockerServer`](../../../../knowledge/src/main/java/com/zhku/knowledge/controlled/ControlledPilotDockerServer.java) 与评测入口 | `zhku.rule-agent.online.cross-ref-follow-enabled`（默认 `true`）、`ZHKU_RULE_AGENT_ONLINE_CROSS_REF_FOLLOW_ENABLED` 与 `scenario.crossRefFollow` 支持同构建开关（D 组有效且不可覆盖运维总开关禁用） | `EvalScenarioTest` `3/3`、`EvalBatchRunTest` `11/11`、`RuleAgentTraceInspectCliTest` `9/9`、`ControlledPilotDockerServerTest` `6/6` |
| [`RuleAgentTaskStore.StudentCheck`](../../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentTaskStore.java)、[`TaskOptions`](../../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/TaskOptions.java)、[`StudentCheckProjection`](../../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/StudentCheckProjection.java) 与前端 | 新增 `cross-ref-follow` 轨迹投影（`sanitizeExternalBookLabel` 脱敏）；前端在“本轮查证记录”渲染 `源条款 → 被引条款` | `StudentCheckProjectionTest` `7/7`、前端 `node --test` `271/271`、`verify_replay_css.py` 通过 |
| [`feedback_trace.py`](../../../../knowledge/scripts/feedback_trace.py) 与 [`eval_experiment.py`](../../../../tools/offline-deepseek-batch/review_ui/eval_experiment.py) | 同步识别翻页工具轨迹事件与开关口径 | `knowledge/scripts/tests` `237/237`、`tools/offline-deepseek-batch/tests` `54/54` |

## 3. 离线全量门禁与打包实测

- `mvn -B -pl knowledge -am -Dzhku.eval.qualityOut="$PWD/target/p0-quality.jsonl" -Dzhku.eval.sliceReportOut="$PWD/target/slice-eval-report.json" -Dzhku.eval.enforceThresholds=false clean test`：
  - `agent-runtime`：`5` 个测试集、`42` 项测试全部通过；
  - `knowledge`：`259` 个测试集、`2,099` 项测试全部通过（`0` 失败、`0` 报错、`0` 跳过）；合计 **`2,141` 项**。
- `verify_offline_gate.py`：**通过**（`agentRuntime=42`, `knowledge=2,099`, `totalTests=2,141`, `scope=ADR_017_DEFAULT_OFFLINE_GATE`）。
- `verify_core_regression.py`：**通过**（`350` 项核心回归测试、`21` 条固定标准全绿）。
- `eval_quality_gate.py`：**通过**（`4/4` 离线夹具全过，`onlineCalls=0`, `failures={}`）。
- `verify_slice_eval_gate.py`：**通过**（`violations=[]`）。
- `mvn -B -pl knowledge -am -DskipTests package`：**通过**（成功重新生成 `knowledge-0.1.0-rc.1-controlled.jar` 等全套部署产物）。
- 前端与回放 CSS 保护（`agent/frontend`）：`node --test tests/*.test.mjs` **`271/271` 通过**；生产构建、`VITE_ENTRY_MODE=replay` 构建及 `verify_replay_css.py` 全绿（`replayCssBytes=6685`、`sharedIndexCssBytes=10977`）。
- Python `unittest`：`knowledge/scripts/tests` **`237/237` 通过**（`156.310s`）；`tools/offline-deepseek-batch/tests` **`54/54` 通过**（`20.389s`）；`validate_cases.py`（`dev=8, holdout=8`）、`validate_p0_gates.py`、`test_e4_validation.py`、`smoke_review.py` 及 `AgentEvalChainRegressionTest`（`6/6`）全部通过。
- `verify_repo_guardrails.py`：**通过**（检查 `7,480` 个仓库文件，`0` 违规）。

## 4. P4 在线消融占位说明（`PENDING_ONLINE_EVAL`）

依据 [P2 预注册方案](../../../preparation/t02/preregistration.md)，P4 将使用本次构建产物 `knowledge-0.1.0-rc.1-controlled.jar` 在临时 PG16（`1,281` 切片、关闭查询向量缓存）与真实百炼模型上执行 `12 题 × 3 臂（C / D-翻页关 / D-翻页开）× 3 遍` 同批轮换消融，重点核验正例 `XREF-01`–`08` 被引金标召回净胜题数、负例 `XREF-NEG-01`–`04` 零多余检索与零编造护栏。
