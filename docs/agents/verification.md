# 按改动选择验收

先记录基线和可复现失败，再用同一输入验证修复。只跑受影响的契约，阶段末合并回归一次。下面的路径从仓库根目录开始，命令和完整 CI 参数以 [agent-eval-chain](../../.github/workflows/agent-eval-chain.yml) 为准。

|改动|最小验证|审查者确认|
|---|---|---|
|路由、过滤、鉴权|从实际页面或 HTTP 走合法、非法、缺条件、续答四种情况。覆盖首问、补查、生成前复核与原文回读。身份变更另验过期、撤销与并发恢复|不同入口权限一致。换同义表达、否定、第三人称及多个对象，防止靠题面硬编码命中。缺资料时拒答，缺条件时确认，不猜个人结果|
|发布、事务、异常恢复|隔离库验证草稿不可见、失败保旧、重复与并发、原子切换、撤回后缓存与旧引用。用管理员入口发布，再从学生入口读回|核对审计、原页和跨页整组，覆盖中途失败及重试。替身不能证明真实服务可用|
|测试分层与迁移|运行 KnowledgeTestLayerContractTest 和 `python3 knowledge/scripts/run_tempdb_suite.py --list`。迁移核对双库版本空间及 P0 指纹，再按需运行受影响的隔离库测试|发现清单不代表执行。直接或间接依赖真实 PG 标 tempdb，在线依赖另标 online。H2 与模拟配置按实际依赖判定|
|评测与证据|运行 validate_cases.py、verify_repo_guardrails.py 及对应脚本单测。检查全体、已判、未判、拒答与失败的计数及分母。原问、改写和续答分列|检查运行入口及后续轮是否依赖私有答案，确认留出集未用于调参、人工锁定记录可查。候选、替身、真人与真实模型分别报告|
|界面与入口|沿用 [DESIGN](../../DESIGN.md) 和受影响的前端契约测试。编译后从用户入口验证状态变化、重试和原文定位|记录浏览器与 HTTP 证据，截图脱敏。组件测试不能替代服务装配|

脚本位于 `knowledge/scripts/`。仓库检查用 `python3 knowledge/scripts/verify_repo_guardrails.py --repo-root .`。切片用 `python3 knowledge/scripts/validate_cases.py --slices-dir knowledge/src/test/resources/eval/slices`。脚本测试用 `python3 -B -m unittest discover -s knowledge/scripts/tests -p 'test_verify_repo_guardrails.py'`，按改动替换文件名。

显式 Maven `-Dtest` 会关闭默认分层排除，先确认所选类的依赖。完整离线 CI 继续用 verify_core_regression.py 与 verify_offline_gate.py 核对核心方法、数量与零跳过。局部报告不能替代全量结果。缺权限或环境时记录 BLOCKED 与尚未覆盖的路径，继续独立可验项。遵循[本地提交流程](../git-commit-workflow.md)，私有证据只留脱敏引用。

## 自动检查的边界

- 分层契约识别直接调用 ZhkuFlywayTestSupport.migrate，以及通过 flyway/flywayIn 链式或局部声明初始化后执行 migrate() 的测试。重赋值后停止跟踪，别名、间接包装与动态加载仍需审查。发现器保留 81 类的审计快照和关键类名，新增时先比对实际清单，再解释增减。知识库、身份库分别检查迁移版本。知识库 P0 指纹只收录根目录整数版本，分段或嵌套版本须同步更新采集器。
- ArchitectureBoundaryTest 检查ruleagent、rulecheck、notice 和 retrieval.structured 包及其子包对 eval 包的直接字节码依赖。同包离线 CLI 和评测辅助类按明确名单豁免。动态路径、私有资料来源、是否硬编码答案由人复核。
- 切片和台账（含 cases.json 外层对象与各行）中，显式候选记录、`labelStatus=CANDIDATE` 或 `status=CANDIDATE` 且 `reviewStatus=PENDING` 与 `humanGold=true` 冲突。缺少标签不能证明已人工审核。
- 台账可在 metrics.json 顶层、baseline、candidate 或 candidates 各项保留 eval_metrics.summarize 的原始结构。已判 judgedCount 等于 pass、fail、unknown 之和，全体 totalCount 再加 pendingCount、errorCount。passRateAll 和 passRateJudged 分别使用全体和已判分母。语义通过数 semanticPass 独立计数，passRateSemantic 使用全体分母。各比例分母为零时填 null。请保留未舍入的比例。仅识别到双计数而字段不全时发出警告。其他历史结构和人工证据由审查者核对。
