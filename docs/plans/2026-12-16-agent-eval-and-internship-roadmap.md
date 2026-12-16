# 2026-12-16 下一阶段开发与实习求职路线图（T1–T8）

> 更新日期：2026-12-16 · 基准：`main@7f0463c`（完成遗留临时数据库测试清理与状态文档同步）

## 一、背景与核心目标

当前仓库在“工程底座”（异步短事务调度、混合检索、句段编号回填、确定性核验、前端安全撤回）上已具备扎实实证（`ADR-001`–`031`），但面向**AI Agent / Java 后端实习求职**与**真实校园查证闭环**，仍存在三项必须补齐的短板：

1. **有豪华评测跑道，缺真实大模型成绩单**：[ADR-032](../engineering-ledger/adr/ADR-032-local-evaluation-dashboard.md)–[ADR-038](../engineering-ledger/adr/ADR-038-judge-quality-gates.md) 落地了本机评测工作台、账号记忆、技能补查、四组对照和自动评审，但当前全部基于本机模拟替身（`online_api_calls = 0`）和 1–2 道合成示例题，尚未沉淀真实大模型的准确率、延迟和裁判一致性对比数字。
2. **智能体“手脚”偏少且查询固定**：目前 [`skills/`](../../knowledge/src/main/resources/skills) 仅有 2 个技能包，[`SkillTool.java`](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/SkillTool.java) 仅有 3 个写死固定搜索词的无参工具，缺少学位授予、转专业/学籍异动、处分解除、考勤缓考等高频场景，也不支持遇到“按第 X 条执行”时顺着条款号翻页追查。
3. **求职叙事停留在旧基线**：[面试实战手册](../learning-guide/05-interview-tradeoffs-and-deep-dive.md) 仍停在 `ADR-017`，尚未把“记忆 + 技能补查循环 + 四组对照 + 裁判校准”整合为可直接面试复述和演示的交付物。

---

## 二、两条执行路线选择

| 路线 | 任务序列 | 预计周期 | 适用场景 |
| --- | --- | --- | --- |
| **路线 1：王牌完整版（推荐）** | `T1 → T2 → T3 → T4 → T5 → T6 → T7 → T8` | 约 1.5–2 周 | 同时补齐智能体多场景/真工具能力与真实评测成绩单，最适合冲大厂 AI Agent / Java AI 工程岗 |
| **路线 2：极速投递版** | `T4 → T5 → T6 → T7 → T8` | 约 3–5 天 | 马上投递简历或约面试，先用现有能力跑通真实大模型四组对照、裁判校准与简历交付物 |

---

## 三、总览清单

| 编号 | 任务名称 | 所属阶段 | 核心改动模块 | 验收硬标准 | 求职 / 简历产出 |
| --- | --- | --- | --- | --- | --- |
| `T1` | 扩充 4 个校园高频技能包与多技能冲突处理 | 阶段一：能力扩充 | `knowledge/src/main/resources/skills/`、`StudentSkills.java`、`StudentSkillPack.java`、`docs/student-memory-skills.md` | 6 个技能路由用例全过、零误触发；双技能命中可按主意图或关联组合处理；同步落盘 ADR 与实证包 | 从“2 技能演示”升级为覆盖全校核心规章的技能系统 |
| `T2` | 升级受限补查工具（按条款号翻页追查 + 专题工具） | 阶段一：能力扩充 | `SkillTool.java`、`SkillToolLoop.java`、`HybridOnlineRuleAgentPipeline.java` | 新增受控条款交叉引用追查与专题工具；同题消融对比通过；越权参数/重复调用/超预算 100% 确定性拦截；落盘 ADR 与实证包 | 真正可解释的“多步受控工具规划（Plan-and-Retrieve）” |
| `T3` | 正文条款 + 规章表格混合补查与核验加固 | 阶段一：能力扩充 | `knowledge/.../retrieval/structured/`、`knowledge/.../ruleagent/` | 跨“正文 + 附表行”复合补查时 `PromptTokenBudget` 与 UTF-16 引文保留表头及但书注释；离线与 PG16 测试全绿 | 解决复杂“条件表 + 正文规则”联合查证难题 |
| `T4` | 精选并冻结 60 道全场景真题集 | 阶段二：评测封口 | `tools/offline-deepseek-batch/review_ui/`、`audit_cross_warehouse_leakage.py` | 30 道开发集 + 30 道独立盲测报告集，覆盖 5 类典型题型；60/60 锚点绑定通过；防跨仓污染 0 违规 | 可审计、可配对比较的高信噪比黄金真题集 |
| `T5` | AI 自动裁判准头校准（压降误放行率） | 阶段二：评测封口 | `tools/offline-deepseek-batch/review_ui/eval_judge.py`、`docs/engineering-ledger/` | 先人工盲评锁定开发集（标注 `SELF_REVIEWED_SINGLE_REVIEWER`），再跑在线预评统计一致率与误放行率，针对漏判收紧规则 | 面试必杀技：“如何防 LLM-as-a-Judge 自己胡判”真实校准数据 |
| `T6` | 评测工作台增加“错在哪一步”五步漏斗自动分锅表 | 阶段二：评测封口 | `eval_metrics.py`、`review_ui/dashboard/src/`、`test_eval_metrics.py` | 自动将失败归因至 5 个环节；Python 与前端单测全过；导出报告可读漏斗统计 | 工程化 Bad-Case 定位漏斗，支撑数据驱动迭代 |
| `T7` | 跑通 A/B/C/D 四组真实大模型对照与点踩回归闭环 | 阶段二：评测封口 | `docs/engineering-ledger/evidence/`、`INDEX.md`、`STATUS.md` | 挂载全量 1,281 切片 PG16 + 真实百炼 Key 完成盲测集四组同批对比与盲评锁定；3–5 条错题走完点踩→冻结金标→双侧回归；关闭 `PENDING_ONLINE_EVAL` | 写入简历的核心量化成果（准确率/覆盖率/耗时/花费/零瞎编） |
| `T8` | 更新面试实战手册、演示剧本与双岗位简历 | 阶段三：求职打包 | `docs/learning-guide/00-README.md`、`05-*.md`、新增第 6 讲 | 补齐记忆/补查/四层评测口述稿；固化 4 个 3 分钟现场演示剧本；完成 AI Agent / Java 后端（AI 工程）两版简历 | 拿来即用的面试逐字稿、演示流程与双版本简历 |

---

## 四、分任务拆解明细

### 阶段一：智能体能力扩充

#### T1：扩充 4 个校园高频技能包与多技能冲突处理
- **要做什么**：
  1. 在 [`knowledge/src/main/resources/skills/`](../../knowledge/src/main/resources/skills) 新增 4 个校园高频且规则最复杂的技能目录（每套包含 `SKILL.md`、`references/` 与 `evals/routing.json`）：
     - `graduation-degree`（毕业与学位授予条件、学位绩点/挂科/处分联动门槛）；
     - `major-transfer-status`（转专业条件与休学/复学/退学红线）；
     - `discipline-sanction`（违纪处分种类、申诉期与处分解除条件）；
     - `attendance-leave-exam`（请假考勤红线、缓考申请与旷考后果）。
  2. 改进 [`StudentSkills.java`](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/StudentSkills.java) 的自动路由规则：遇到一句话同时命中两个关联意图（例如“处分未解除影响拿学位吗？”）时，支持按优先级选定主技能并关联备查工具，而不是一概放弃技能退回普通搜索；若确实超出组合上限再安全回退。
  3. 同步更新 [`docs/student-memory-skills.md`](../student-memory-skills.md)。
- **验收标准**：6 个技能路由集全部通过，负例零误触发；新增技能单测纳入默认离线门禁；按 [AGENTS.md](../../AGENTS.md) 落盘架构决策 ADR 与实证包。

#### T2：升级受限补查工具（支持按条文编号顺藤摸瓜翻页追查 + 6 大场景专题补查）
- **要做什么**：
  1. 扩展 [`SkillTool.java`](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/SkillTool.java) 与 [`SkillToolLoop.java`](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/SkillToolLoop.java)：
     - **受控交叉引用翻页工具**：当首轮检出的条文出现“按第 X 条执行”“参照第 Y 条规定”时，允许模型仅在严格白名单格式（例如标准化条款编号/章节索引）下提交单次只读翻页，精确拉回对应父条款，禁止模型自由拼写 SQL 或开放式搜索短语；
     - **6 大场景专题补查工具**：补齐学位条件、处分解除、学籍保留、考勤红线等专题只读查询。
  2. 保持全部原有硬护栏：单轮最多补查 2 次、同工具/同条款号防重、共享 [`RuleAgentProviderCallBudget`](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentProviderCallBudget.java) 与耗时死线、补查结果与状态（`ADDED` / `NO_NEW_EVIDENCE` / `CONFLICT` / `UNAVAILABLE`）全程审计落盘。
- **验收标准**：在临时 PG16 上完成“仅固定词补查 vs 允许交叉引用追查”同题开关消融；越权条款号、非法字符、重复翻页、超预算均被确定性拦截；落盘 ADR 与实证包。

#### T3：正文条款 + 规章表格混合补查与引用核验加固
- **要做什么**：
  1. 针对学分上限表、绩点折算表、处分解除期限表等双视图表格切片（见 [ADR-028](../engineering-ledger/adr/ADR-028-regulation-table-dual-view.md)），验证在多步补查命中“正文条款 + 附表行”时的 `PromptTokenBudget` 证据打包策略。
  2. 核验 `DeterministicCitationVerifier` 与 `PassageSpanIndexer` 在正文条款与表格行混排时的句段编号与 UTF-16 原文逐行引用回填，确保不会因压缩预算裁掉表头、脚注或“但……除外”条件。
- **验收标准**：新增“正文 + 附表联合补查”离线单测与临时 PG16 实库用例全绿，零引用错位。

---

### 阶段二：评测体系封口与真实跑分

#### T4：精选并冻结 60 道全场景真题集（30 道开发集 + 30 道独立盲测集）
- **要做什么**：
  1. 从 `tools/offline-deepseek-batch/` 已有 460 条待审候选池与 6 大场景手工精选 60 道高价值真题：30 道用于开发调参（Dev），30 道严格隔离作为最终报告集（Test / Frozen）。
  2. 题型分布兼顾五类典型挑战：单条直查、末尾“但书/除外”反转、不同年级规定打架、带个人资料与上一题追问、跨条款交叉引用补查。
  3. 逐题人工核对 `anchorKeys`（绑定 2025 手册原文切片）、`expectedOutcome`、`expectedConditions`、`expectedSkill`、`expectedTools`、评分要点与常见陷阱。
- **验收标准**：工作台预检 60/60 锚点全部绑定成功；运行跨仓防泄漏审计 [`audit_cross_warehouse_leakage.py`](../../tools/offline-deepseek-batch/audit_fixes/audit_cross_warehouse_leakage.py) 与全量 Python 单测 0 违规。

#### T5：AI 自动裁判准头校准（压降误放行率）
- **要做什么**：
  1. 先对 30 道开发集实际输出完成个人盲评锁定（记录为 `SELF_REVIEWED_SINGLE_REVIEWER`，严守单人不冒充双人独立金标原则）。
  2. 调用 [`eval_judge.py`](../../tools/offline-deepseek-batch/review_ui/eval_judge.py) 跑在线模型预评，对比“机器原判 vs 人工锁定裁决”，量化统计一致率、**误放行率**（人工判失败但机器判通过的比例）以及八类零容忍风险标签漏报率。
  3. 针对误放行样本调整裁判提示词检查顺序或程序硬否决兜底规则，复跑并记录校准前后对比。
- **验收标准**：在盲测集上验证校准后的裁判一致率与误放行率下降幅度，按规则落盘 ADR / 实证报告。

#### T6：评测工作台增加“错在哪一步”五步漏斗自动分锅表
- **要做什么**：
  1. 在 [`eval_metrics.py`](../../tools/offline-deepseek-batch/review_ui/eval_metrics.py) 新增五步归因聚合函数，根据已记录的检索候选、重排保留列表、`skill_checks`、澄清状态与最终回答/引用情况，把失败用例自动分到五个桶：
     - ① 首检漏召回（必需条款未进候选池）；
     - ② 重排/截尾误裁（首检进池但在精排或阈值截断被刷掉）；
     - ③ 漏补查/错选工具（复合问题未触发有效补查或选错工具）；
     - ④ 条件与澄清失误（年级/培养层次继承错误、该追问未追问或过度追问）；
     - ⑤ 生成总结失真（依据找对但漏了但书、极性反转或结论越界触发 Fail-Safe）。
  2. 在 `tools/offline-deepseek-batch/review_ui/dashboard/` 页面展示五步漏斗柱状/明细分布，并在导出报告中加入归因摘要（不泄漏题面原文）。
- **验收标准**：`tools/offline-deepseek-batch/tests` 与工作台前端构建测试全部通过，演示样例和真实运行均能准确输出五步分锅计数。

#### T7：跑通 A/B/C/D 四组真实大模型对照实验与点踩错题回归闭环
- **要做什么**：
  1. 在本机起好挂载全量 1,281 切片的受控 PostgreSQL 16 + `DASHSCOPE_API_KEY`（严格设定每次批测 `--max-calls`、`--max-tokens` 与熔断上限），在 **30 道独立盲测集**上按同批轮换执行：
     - **A 组**：纯基础混合检索；
     - **B 组**：加入账号记忆与显式追问条件；
     - **C 组**：加入 6 大技能包路由与回答指引；
     - **D 组**：开启受限交叉引用与专题工具补查循环。
  2. 完成盲评锁定，导出真实可比指标：完整/有条件通过率、必要引文覆盖率、前 8 召回率、无依据主张数（守住 0）、平均调用次数、P50/P95 端到端耗时、平均单题 Token 消耗。
  3. 挑选 3–5 道真实失败样本，走完一次完整回归闭环：`export_weekly_bad_cases.py` 脱敏导出点踩线索 → 人工确认根因并入集冻结金标 → 修复并重跑 → 双侧盲评锁定确认基线失败、新版通过。
  4. 按实测结果更新 [`docs/engineering-ledger/INDEX.md`](../engineering-ledger/INDEX.md) 与 [`STATUS.md`](../../STATUS.md)，正式关闭对应实验的 `PENDING_ONLINE_EVAL` 占位。
- **验收标准**：所有指标来自真实带 Key 运行并落盘为 `metrics.json` / `cases.json` / `report.md`（若无公网 Key 环境严禁估算填数）。

---

### 阶段三：实习求职交付包装

#### T8：更新面试实战手册、4 个现场演示剧本与双岗位简历
- **要做什么**：
  1. 更新 [`docs/learning-guide/00-README.md`](../learning-guide/00-README.md) 与 [`05-interview-tradeoffs-and-deep-dive.md`](../learning-guide/05-interview-tradeoffs-and-deep-dive.md)，并补充新章节涵盖：`ADR-018`–`038` 核心架构（短事务容量原子锁、SSE 心跳反脏写、增量索引翻牌、表格双视图、记忆/技能/工具补查循环、四层评测与裁判校准）及最新真实对比数据。
  2. 固化 4 个能在 3 分钟内现场展示的演示剧本：
     - 剧本 1：多轮年级冲突追问 + 强制带条件重检；
     - 剧本 2：跨条文顺藤摸瓜补查（展示只读补查记录与句段 `spanIds` 高亮）；
     - 剧本 3：恶意跳过或撤回旧条文时的确定性 `409` 实时收回与 Fail-Safe 保护；
     - 剧本 4：评测工作台打开 A/B/C/D 四组对比、五步归因漏斗与点踩错题回归记录。
  3. 提炼两套面向简历的 STAR 写法与量化成果：**版本 A（AI Agent / LLM 应用开发实习）**、**版本 B（Java 后端 / AI 工程方向实习）**。
- **验收标准**：所有简历数字与工程账本 `docs/engineering-ledger/` 实测记录一一对应、经得起面试官逐行追问源码与测试。

---

## 五、三不做边界（防跑偏红线）

1. **不做微服务拆分、消息队列集群与复杂多租户**：保住单机部署把并发、短事务、隔离和可观测做到极致的辨识度。
2. **不做花哨全网工具或无关功能**：聚焦高校严谨规章领域“零瞎编 + 可控多步检索 + 可量化评测”，不加天气、闲聊或无审核写操作工具。
3. **不用海量未审注水题充数**：优先把 60 道精校真题、裁判校准、四组对照和五步分锅漏斗做透。
