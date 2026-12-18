# ADR-044 受控交叉引用翻页工具（P3 实现与 P4 实证裁定）

## Context & Constraints

P1 离线语料摸底（[`cross-reference-audit.md`](../../preparation/t02/cross-reference-audit.md)）在 2025 版学生手册 `1,281` 条切片中命中 `119` 处交叉引用，其中 A 类（同规章分册内唯一解析）`18` 条覆盖 `15` 个实质新增规则的目标条款（人工复核 `15/15`、达到 `>= 8` 的 Go 门槛），C 类（库外法规）`54` 条，D 类（缺条款号等模糊引用）`47` 条；同一 `doc_family_id` 下共存 `50` 个规章单元，存在大量同号条款（如第五条 `47` 行、第四条 `46` 行、第八条 `44` 行、第十一条 `40` 行）。P2 阶段已在实现前冻结 12 题预注册实验集（提交 `1be9ebf`，[`preregistration.md`](../../preparation/t02/preregistration.md)，`experiment-xref-v1.jsonl` SHA-256 `4dcbe0c8cb05f085f943264e5732aa3ba23d95554bcd5b063bb81dae1bd08335`），包含 8 道正例（`XREF-01`–`XREF-08`）与 4 道负例（`XREF-NEG-01`–`04`）。

架构与安全硬约束：
1. **延续 [ADR-035](ADR-035-skill-tool-loop.md) 封闭参数不变量**：调度模型绝不能输出自由条款号、自由检索词或 SQL 片段，只能从服务端白名单候选编号中选择；
2. **严守跨版本与库外边界**：禁止跨 `docVersion` 翻页；库外《书名》或缺失条款号的模糊引用只记录诊断原因，绝不触发数据库检索；
3. **单一变量与零耦合边界**：不修改 [`DeterministicCitationVerifier`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/DeterministicCitationVerifier.java) 资格动作白名单与 [ADR-043](ADR-043-gray-zone-corroborated-rerank-abstain-gate.md) 重排门槛，保持 [`ArchitectureBoundaryTest`](../../../knowledge/src/test/java/com/zhku/knowledge/ArchitectureBoundaryTest.java) 模块依赖隔离；
4. **同构建双开关消融**：P4 在线对照在同一受控包构建下以拉丁方轮换运行 `C` / `D_OFF`（`crossRefFollow=false`）/ `D_ON`（`crossRefFollow=true`）。

## Options Considered

| 方案 | 收益 | 代价 / 风险 |
| --- | --- | --- |
| 1. 允许调度模型直接生成 `docTitle + clauseNo` 或检索查询词 | 表单简单、理论上可跳任意法规 | 破坏 ADR-035“模型零自由传参”安全不变量，高概率发生同号条款串章（如误拉另一办法的第十条）、跨版本串用及无效/注入式检索 |
| 2. 生成前确定性预拉取证据中全部交叉引用条款 | 无需增加模型翻页动作，延迟确定 | 违背克制检索原则，`XREF-NEG-01/02` 类“源条款已答全（顺带提及其他条文）”负例会新增多余上下文与 Token 消耗 |
| 3. 服务端抽取并消解为受控 `ref-1..ref-k` 候选清单，模型仅选择 `{"action":"follow","ref":"ref-k"}` 触发同版本父条款拉取，叠加已覆盖剪枝与同构建消融开关 | 兼顾安全边界（仅可选预解析唯一 ID）、同版本精确翻页、单条已足时不乱翻页与同构建开/关消融验证 | 若首轮混合检索已召回目标但存在旁枝引用，仍可能唤醒 1 次 `FINISH` 规划，导致无净增场景的 Token 小幅上浮 |

## Decision

采用**方案 3（服务端受控抽取消解 + 模型选 ID 翻页 + 确定性防重剪枝 + 同构建开关）**，并在 P4 实证前补齐线上分册过滤上限：

1. **受控读取端口（[`CrossReferenceLookupPort`](../../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/CrossReferenceLookupPort.java) 与 [`RuleAgentOnlineSupport#jdbcCrossReferenceLookup`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentOnlineSupport.java#L106-L237)）**：
   - 新增只读端口接口（含 `ClauseLookupRequest`、`ClauseTarget`、`ClauseFetchRequest`、`listKnownRegulationRoots`、`NOOP`），将 PG16 只读查询隔离在组装层之外；
   - 按 `(doc_family_id, doc_version, clause_no, hierarchy_path)` 精确拉取被引父条款全部切片；P4 实测前发现 50 部规章共用 `doc_family_id` 致单条号在 `LIMIT 32` 下会在 Java 侧按规章根过滤前截断（最多达 47 行），将 `resolveTargets` 上限提高至 `LIMIT 256`。
2. **服务端引用抽取与目录消解（[`CrossReferenceCatalog`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/CrossReferenceCatalog.java)）**：
   - 复用 P1 [`audit_cross_references.py`](../../../knowledge/scripts/audit_cross_references.py) 五类模式与 `deriveRegulationRoot` 规章根目录识别；
   - 仅当目标在当前 `docVersion` 下唯一解析且不在既有证据中（`alreadyCovered` 剪枝）时生成 `ref-1..ref-k`（上限 `MAX_CANDIDATES=6`，诊断上限 `MAX_DIAGNOSTICS=2`）；库外/模糊/跨版本命中记录 `UNRESOLVED_EXTERNAL`、`AMBIGUOUS`、`REF_CROSS_VERSION`，不触发检索。
3. **补查循环扩展与防失控预算（[`SkillToolLoop`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/SkillToolLoop.java) 与 [`HybridOnlineRuleAgentPipeline`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridOnlineRuleAgentPipeline.java)）**：
   - 决策扩展 `{"action":"follow","ref":"ref-k"}`（`available_refs`），每轮最多翻页 `1` 次，拦截 `REF_NOT_ALLOWED`、`REF_DUPLICATE`、`REF_CROSS_VERSION`，双出处窗扩至 `420/600` 并做二次防跨版本校验。
4. **同构建消融开关与前后端观测**：
   - [`HybridOnlinePipelineConfig`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridOnlinePipelineConfig.java) 新增 `zhku.rule-agent.online.cross-ref-follow-enabled`（默认 `true`），透传 [`ControlledPilotDockerServer`](../../../knowledge/src/main/java/com/zhku/knowledge/controlled/ControlledPilotDockerServer.java)、[`EvalScenario`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/EvalScenario.java)、[`RuleAgentEvalBatchCli`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentEvalBatchCli.java) 与 [`RuleAgentTraceInspectCli`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentTraceInspectCli.java)；
   - 学生端 [`StudentCheckProjection`](../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/StudentCheckProjection.java)、前端 [`TaskContext.vue`](../../../agent/frontend/src/components/rule-check/TaskContext.vue) 与离线剧本工具同步展示 `源条款 → 被引条款`。

## P4 在线同题消融裁定（`REAL_PG16 + REAL_ONLINE_API + FULL_2025_HANDBOOK_1281`）

在临时 PG16（`1,281` 切片）与无缓存百炼下对 `experiment-xref-v1.jsonl`（`12` 题 × `3` 臂 × `3` 遍 = `108` 次运行、`341` 次在线调用：`p4-xref-pass1/2/3-20261218`）完成真实消融，严格对照 P2 预注册标准给出诚实裁定：

- **H1 主假设不成立（触发 P2 失败判据 1：净胜 `< 2` 题）**：Stage 1 混合检索 + 重排在首轮已将全部 `8/8` 正例（`24/24` 次运行）的被引目标条款直接召回至 `contextKeys`（`100%`），未留出检索缺口（`ADDED=0`）；三臂在正例上的目标条款引用均为 `21/24 (87.5%)`，`requiredPoints` 完整通过为 `D_ON 18/24` vs `D_OFF 19/24` vs `C 18/24`（均 `5/8` 题全过，`D_ON vs D_OFF` 题级 `0` 胜 `7` 平 `1` 负）。
- **安全与护栏严格有效**：全程 `0 / 294` 无效引文；`XREF-02/05/08` 在目标已入上下文时触发 `EVIDENCE_SUFFICIENT` 确定性剪枝（`9/9`、`0` 额外调用）；`XREF-NEG-03` 精确识别库外《书名》并记 `UNRESOLVED_EXTERNAL`（`0` 额外调用、`0` 编造）；`XREF-NEG-04` 在三臂全走 `FAST_ABSTAIN_LOW_RERANK`。
- **真实代价如实记账**：因 `XREF-04`/`06` 及 `XREF-NEG-02` 上下文中存在同条或旁枝未覆盖引用，虽模型均克制返回 `FINISH`（`0` 误翻页），但导致全批 `D_ON` 相比 `D_OFF` 总调用 `110 → 120`（`+9.1%`）、对话 Token `110,940 → 126,922`（`+14.4%`）。

## Rejected Rationale

- **拒绝“模型自由传递条款号/查询词”**：同一手册 `50` 部规章下“第四/五/八/十一条”各自存在 `40–47` 条重名条款，自由传参必将引入跨规章错拉与注入风险。
- **拒绝“命中即全量预拉取”**：P4 `XREF-NEG-02` 与 `XREF-02/05/08` 证明单条足够或同条内含无关他条引用非常普遍，强制全量预拉会扩大上下文噪声与 Token 损耗。

## Revisit Trigger

1. **盲测子集设计与触发收敛优化（v2）**：
   - **题集设计**：P4 证明当问题表面词与目标条款高度重合时，Stage 1 混杂检索即可直接召回目标（`100%`）；后续若需评测跨条翻页真实召回增益，须构建 **v2 增量检索盲测集**（问题仅锚定源条款情境而不泄露目标条款关键词，使 Stage 1 仅召回源条款）。
   - **规划防空耗**：P4 暴露当核心问题已覆盖、但同批切片存在旁枝引用（`XREF-04`/`06`/`NEG-02`）时，`D_ON` 会无收益唤醒 1 次 `FINISH` 规划（`+14.4%` chat Token）；后续若要默认线上全开，应考虑仅在源条款本身含跨条引用且目标缺失时、或主生成不足后再启用翻页规划。
2. **多条综合遗漏问题**：`XREF-04`（`clause-0413` 已入 `contextKeys` `9/9` 次，但三臂生成器均漏引）属多条款综合忠实性问题，独立于检索工具，后续可在生成/核验阶段专项考察。

## Evidence Links

- [P4 在线消融实证报告](../evidence/cross-reference-follow-ablation/report.md)
- [指标明细](../evidence/cross-reference-follow-ablation/metrics.json)
- [逐题 × Pass^3 明细记录](../evidence/cross-reference-follow-ablation/cases.json)
