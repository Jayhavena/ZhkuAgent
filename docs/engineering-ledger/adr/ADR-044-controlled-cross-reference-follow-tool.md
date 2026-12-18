# ADR-044 受控交叉引用翻页工具（P3 离线编码与 P4 预留消融）

## Context & Constraints

P1 离线语料摸底（[`cross-reference-audit.md`](../../preparation/t02/cross-reference-audit.md)）在 2025 版学生手册 `1,281` 条切片中命中 `119` 处交叉引用，其中 A 类（同规章分册内唯一解析）`18` 条覆盖 `15` 个实质新增规则的目标条款（人工复核 `15/15`、达到 `>= 8` 的 Go 门槛），C 类（库外法规）`54` 条，D 类（缺条款号等模糊引用）`47` 条；同一 `doc_family_id` 下共存 `50` 个规章单元，存在大量同号条款（如多部办法均含“第四条/第十条”）。P2 阶段已在实现前冻结 12 题预注册实验集（提交 `1be9ebf`，[`preregistration.md`](../../preparation/t02/preregistration.md)，`experiment-xref-v1.jsonl` SHA-256 `4dcbe0c8cb05f085f943264e5732aa3ba23d95554bcd5b063bb81dae1bd08335`），包含 8 道正例（`XREF-01`–`XREF-08`）与 4 道负例（`XREF-NEG-01`–`04`）。

架构与安全硬约束：
1. **延续 [ADR-035](ADR-035-skill-tool-loop.md) 封闭参数不变量**：调度模型绝不能输出自由条款号、自由检索词或 SQL 片段，只能从服务端白名单候选编号中选择；
2. **严守跨版本与库外边界**：禁止跨 `docVersion` 翻页；库外《书名》或缺失条款号的模糊引用只记录诊断原因，绝不触发数据库检索；
3. **单一变量与零耦合边界**：不修改 [`DeterministicCitationVerifier`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/DeterministicCitationVerifier.java) 资格动作白名单与 [ADR-043](ADR-043-gray-zone-corroborated-rerank-abstain-gate.md) 重排门槛，保持 [`ArchitectureBoundaryTest`](../../../knowledge/src/test/java/com/zhku/knowledge/ArchitectureBoundaryTest.java) 模块依赖隔离；
4. **同构建双开关消融**：P4 在线对照必须能够在同一受控包构建下分别以翻页“关 / 开”两臂运行并对比。

## Options Considered

| 方案 | 收益 | 代价 / 风险 |
| --- | --- | --- |
| 1. 允许调度模型直接生成 `docTitle + clauseNo` 或检索查询词 | 表单简单、理论上可跳任意法规 | 破坏 ADR-035“模型零自由传参”安全不变量，高概率发生同号条款串章（如误拉另一办法的第十条）、跨版本串用及无效/注入式检索 |
| 2. 生成前确定性预拉取证据中全部交叉引用条款 | 无需增加模型翻页动作，延迟确定 | 违背克制检索原则，`XREF-NEG-01/02` 类“源条款已答全（顺带提及其他条文）”负例会新增多余上下文与 Token 消耗 |
| 3. 服务端抽取并消解为受控 `ref-1..ref-k` 候选清单，模型仅选择 `{"action":"follow","ref":"ref-k"}` 触发同版本父条款拉取，叠加已覆盖剪枝与同构建消融开关 | 兼顾安全边界（仅可选预解析唯一 ID）、同版本精确翻页、单条已足时不乱翻页与同构建开/关消融验证 | 需在服务端维护规章根目录归属逻辑，并同步扩展前后端查证轨迹与离线回放契约 |

## Decision

采用**方案 3（服务端受控抽取消解 + 模型选 ID 翻页 + 确定性防重剪枝 + 同构建开关）**，完成 P3 离线实现与单测锁定：

1. **受控读取端口（[`CrossReferenceLookupPort`](../../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/CrossReferenceLookupPort.java) 与 [`RuleAgentOnlineSupport#jdbcCrossReferenceLookup`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentOnlineSupport.java)）**：
   - 新增只读端口接口（含 `ClauseLookupRequest`、`ClauseTarget`、`ClauseFetchRequest`、`listKnownRegulationRoots`、`NOOP`），将 PG16 只读查询隔离在组装层之外；
   - 按 `(doc_family_id, doc_version, clause_no, hierarchy_path)` 精确拉取被引父条款全部切片，禁止写库或越过版本过滤。
2. **服务端引用抽取与目录消解（[`CrossReferenceCatalog`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/CrossReferenceCatalog.java)）**：
   - 复用 P1 [`audit_cross_references.py`](../../../knowledge/scripts/audit_cross_references.py) 同一套正则口径（`BOOK_AND_CLAUSE`、`CHAPTER_REF`、`MULTI_ITEM_CLAUSE`、`SELF_CLAUSE`、`BOOK_ONLY`）与 `deriveRegulationRoot` 规章根目录识别；
   - 仅当目标在当前证据 `docVersion` 下唯一解析、尚未出现在既有证据中（确定性 `alreadyCovered` 剪枝）且未重复抽取时生成候选 `ref-1..ref-k`（上限 `MAX_CANDIDATES=6`，诊断上限 `MAX_DIAGNOSTICS=2`）；
   - 库外《书名》、模糊引用与跨版本命中分别记录为 `UNRESOLVED_EXTERNAL`、`AMBIGUOUS`、`REF_CROSS_VERSION` 并透传至查证记录，不触发检索。
3. **补查循环扩展与防失控预算（[`SkillToolLoop`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/SkillToolLoop.java) 与 [`HybridOnlineRuleAgentPipeline`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridOnlineRuleAgentPipeline.java)）**：
   - 调度决策新增 `{"action":"follow","ref":"ref-k"}`（`available_refs`），模型不能输出任何条款号、标题或文本；
   - 每轮最多成功执行 1 次翻页，复用既有调用留余与 Token 留余门槛（`finishWithoutPlanning()`、独立统计 `executedToolSteps`），新增拦截码 `REF_NOT_ALLOWED`、`REF_DUPLICATE`、`REF_CROSS_VERSION`；
   - 规划与审视视窗同步扩展双出处窗（`420`/`600`），并通过 `followCrossReference`、`mergeCrossRefPassages` 及管线侧二次版本校验防线防止跨版本切片混入证据。
4. **同构建消融开关与评测透传**：
   - [`HybridOnlinePipelineConfig`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridOnlinePipelineConfig.java) 新增 `CROSS_REF_FOLLOW_ENABLED_PROPERTY = "zhku.rule-agent.online.cross-ref-follow-enabled"`（默认 `true`）与 `withCrossRefFollow`；
   - [`ControlledPilotDockerServer`](../../../knowledge/src/main/java/com/zhku/knowledge/controlled/ControlledPilotDockerServer.java) 透传 `ZHKU_RULE_AGENT_ONLINE_CROSS_REF_FOLLOW_ENABLED`；
   - [`EvalScenario`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/EvalScenario.java)、[`EvalBatchCase`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/EvalBatchCase.java)、[`RuleAgentEvalBatchCli`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentEvalBatchCli.java) 与 [`RuleAgentTraceInspectCli`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentTraceInspectCli.java) 支持按 `scenario.crossRefFollow` 在 D 组切换开关（且不覆盖运维级总开关关闭）。
5. **学生端查证轨迹与离线观测对齐**：
   - [`RuleAgentTaskStore.StudentCheck`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentTaskStore.java) 扩展 4 参构造（`@JsonInclude(NON_NULL)` 向后兼容）、[`TaskOptions`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/TaskOptions.java) 为无技能常规模式默认挂载翻页开关（除非显式 `skill="off"`）、[`StudentCheckProjection`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/StudentCheckProjection.java) 校验 `cross-ref-follow` 并经 `sanitizeExternalBookLabel` 脱敏外部法规标题；
   - 前端 [`student-memory.js`](../../../agent/frontend/src/state/student-memory.js)、[`rule-task.js`](../../../agent/frontend/src/api/rule-task.js) 与 [`TaskContext.vue`](../../../agent/frontend/src/components/rule-check/TaskContext.vue) 在“本轮查证记录”渲染 `源条款 → 被引条款`，保持 Tailwind v3 与 `verify_replay_css.py` 零破坏；
   - Python 轨迹与实验评估脚本 [`feedback_trace.py`](../../../knowledge/scripts/feedback_trace.py) 与 [`eval_experiment.py`](../../../tools/offline-deepseek-batch/review_ui/eval_experiment.py) 同步兼容翻页工具轨迹事件与开关口径。

## Rejected Rationale

- **拒绝“模型自由传递条款号/查询词”**：同一 2025 手册下 `50` 部规章共用 `docFamilyId` 且条款号高度重名，自由传参极易在“第四条/第十条”等高频号上错拉他规章条款，并违背 ADR-035 对外暴露参数白名单的安全红线。
- **拒绝“命中即全量预拉取”**：P2 负例 `XREF-NEG-02` 已实证单条文本内附带“按本办法第十四条……”但不影响主问回答时，强制全量检索会白白增加调用与上下文噪声，必须交给带预算剪枝的 `follow` 动作按需决策。

## Revisit Trigger

1. **P4 在线同题消融回填（当前状态：`PENDING_ONLINE_EVAL`）**：在临时 PG16（`1,281` 切片）与无缓存真实百炼下运行 `experiment-xref-v1.jsonl`（`12` 题 × `3` 臂 × `Pass^3`），若按 [`preregistration.md`](../../preparation/t02/preregistration.md) 出现正例净胜 `< 2` 题、负例新增多余翻页或无依据主张 `> 0`，必须按“失败判据”触发复盘，禁止事后修改题集。
2. **仅 B 类“库内跨规章带条款号”扩增时**：若后续新增规章文件引入明确的库内跨文件带条款号引用（当前 P1 为 `0` 条），需在 P4 实证基础上单独评估跨规章标题模糊匹配的精确度。

## Evidence Links

- [离线工程验证报告](../evidence/cross-reference-follow-ablation/report.md)（P4 在线部分标为 `PENDING_ONLINE_EVAL`）
- [指标明细](../evidence/cross-reference-follow-ablation/metrics.json)
- [单测与契约用例清单](../evidence/cross-reference-follow-ablation/cases.json)
