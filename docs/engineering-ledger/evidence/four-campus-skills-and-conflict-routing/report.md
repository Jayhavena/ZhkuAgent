# P6（ADR-047）四套高频技能包扩充与多技能冲突消解实证报告

> **验证级别**：`SYNTHETIC_FIXTURE + MOCK_OR_H2 + PENDING_ONLINE_EVAL`（`online_api_calls = 0`；严格隔离未读取任何盲测集文件）。  
> **语料锚点**：基于 `2025版学生手册` 切片库 `chunks_2025.jsonl`（`1,281` 条，SHA-256 `e7caf564da0c5ee1429a9a968af7aa3419542b473f7c7318d4bb669cbaf9e10c`）核对条文结构，未调用公网大模型 API。

## 1. 交付范围与技能包盘点

1. **新增 4 个校园高频技能包**（位于 `knowledge/src/main/resources/skills/`）：
   - `graduation-degree`（`1.0.0`，`SKILL.md` 797 B，`references/degree-checks.md` 1,191 B，关联 `zhku-tools: "graduation-credits"`，`evals/routing.json` 13 条含 4 条空串负例）；
   - `major-transfer-status`（`1.0.0`，`SKILL.md` 673 B，`references/status-checks.md` 1,382 B，`evals/routing.json` 13 条含 4 条空串负例）；
   - `discipline-sanction`（`1.0.0`，`SKILL.md` 693 B，`references/sanction-checks.md` 1,239 B，`evals/routing.json` 15 条含 4 条空串负例）；
   - `attendance-leave-exam`（`1.0.0`，`SKILL.md` 709 B，`references/attendance-checks.md` 1,156 B，关联 `zhku-tools: "retake-rules"`，`evals/routing.json` 13 条含 4 条空串负例）。
2. **既有 2 个技能包向后兼容**：`exam-retake`（`2.0.0`）与 `elective-credit`（`2.0.0`）保持 `SKILL.md`、`references/` 与内容 SHA-256 不变；`exam-retake/evals/routing.json` 同步扩充至 14 条（含 4 条空串负例）并对齐新技能归口（缓考/缺考旷考/缺课1/3 → `attendance-leave-exam`，处分+学位证 → `graduation-degree`）。
3. **冲突消解与投影边界加固**：
   - [`StudentSkills.java`](../../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/StudentSkills.java)：将自动路由上限探查扩至 3 个命中包；单命中直出；**恰好 2 个且属于预设紧密耦合组合**（如 `discipline-sanction + graduation-degree`、`discipline-sanction + major-transfer-status`、`attendance-leave-exam + exam-retake` 等）按主意图优先级选定主技能并携带其 `zhku-tools`；无耦合双意图（如 `elective-credit + exam-retake`）及 **命中超过 2 个技能** 一律安全回退至普通检索（`ambiguous = true`）。
   - [`StudentCheckProjection.java`](../../../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/StudentCheckProjection.java)：将 `@skill` 投影校验从 `tools.isEmpty()` 改为校验 `@version` 与 `@digest`，确保无 `zhku-tools` 的技能包（如 `discipline-sanction`、`major-transfer-status`）也能正常投影 `cross-ref-follow` 核查记录。

## 2. 三路路由消融对照（80 条路由用例）

| 对照版本 | 技能包数 | 多技能冲突策略 | 总路由命中率 | 正例命中（56 题） | 负例/回退守住（24 题） | 误触发数 |
| --- | ---: | --- | ---: | ---: | ---: | ---: |
| 基线（`5f01e8f`） | 2 | 多命中一律回退 | `35 / 80 (43.75%)` | `15 / 56 (26.79%)` | `20 / 24`（另 4 题为无匹配旧负例） | `0` |
| 6 包无冲突消解 | 6 | 多命中一律回退 | `65 / 80 (81.25%)` | `41 / 56 (73.21%)` | `24 / 24 (100.0%)` | `0` |
| **P6 6 包 + 耦合优先级消解** | **6** | **双技能耦合择主 + 超 2 包回退** | **`80 / 80 (100.0%)`** | **`56 / 56 (100.0%)`** | **`24 / 24 (100.0%)`** | **`0`** |

- 双技能耦合救回明细：`15` 条双命中耦合样本全部按主意图精准路由（其中 `处分未解除影响拿学位吗？`、`挂科重修或受过处分，会影响拿学位证吗？` 路由至 `graduation-degree` 并携带 `graduation-credits` 工具；`必修课旷考没拿到学分，对毕业有什么影响？` 等延续归口 `exam-retake` 并保留既有 `SkillToolLoopTest` 行为）。
- 安全回退守住明细：`8` 条多技能混问（无耦合双意图如公选学分+补考、或命中 `>= 3` 技能超组合上限如“请假旷课被处分还能转专业或拿学位吗？”）与 `16` 条包外/排除词负例全部返回空串并标记 `ambiguous` 或无匹配，零误触发。

## 3. 离线测试与工程护栏核验

- 定向技能与管线回归（9 类 `94 / 94` 通过）：`StudentSkillsRoutingTest`（`SKILL_ROUTE packs=6 cases=80 correct=80`）、`StudentSkillsTest`（`8/8`）、`StudentSkillToolsTest`（`4/4`）、`StudentCheckProjectionTest`（`7/7`）、`SkillToolLoopTest`（`23/23`）、`CrossReferenceFollowTest`（`14/14`）、`EvalBatchRunTest`（`11/11`）、`EvalScenarioTest`（`3/3`）、`HybridOnlineRuleAgentPipelineTest`（`23/23`）。
- 全量离线 Maven 门禁：`mvn -B -pl knowledge -am clean test` 通过，`agent-runtime` `42/42` + `knowledge` `2,102/2,102` = **`2,144/2,144`**（零失败、零跳过，较 ADR-046 新增 1 项 `StudentSkillsTest` 单测）；仓库护栏 `python3 knowledge/scripts/verify_repo_guardrails.py --repo-root .` 通过（`7,485` 文件、`0` 违规）。
- 在线真实百炼模型效果（C vs B、D 组盲测）严格标注 `PENDING_ONLINE_EVAL`，留待 P8 独立盲测执行。
