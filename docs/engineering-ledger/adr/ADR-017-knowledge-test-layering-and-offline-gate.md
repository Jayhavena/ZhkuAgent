# ADR-017 Knowledge 测试分层与默认离线门禁

## 1. Context & Constraints

`knowledge` 的默认 Maven 测试曾把离线合同、真实 PG16、审核原件、在线调用和人工浏览器租约一起发现。冻结基线在 WSL2 无外部环境配置时报告 29 项失败、344 项错误和 16 项跳过，其中也混有需要修复的 Trace 语义回归。单人维护需要一个不启动容器、不要求供应商密钥和审核原件的默认门禁，同时保持 Windows 现有 `-Dtest` 启动脚本和 CI 清单兼容。实库使用现有 PG16/pgvector 镜像和一次性数据库。在线批准、临时库目标断言、人工租约和证据防覆盖约束继续生效。

## 2. Options Considered

| 方案 | 能力 | 资源与延迟 | 运维与可逆性 |
| --- | --- | --- | --- |
| JUnit 标签和 Surefire 属性 Profile | 同一类可按方法分层并叠加依赖，精确选择器沿用 | 默认只运行离线层，验证工作留在既有 test 生命周期 | 一套测试源码和报告，命令行属性仍可覆盖 |
| Surefire/Failsafe 双生命周期，按文件命名拆分 | 能让集成测试走 verify 并分开报告，混合类需拆文件 | 额外执行阶段，涉及 package 和重打包 | 需迁移现有类名、脚本和 CI 证据读取，可逐批迁移 |
| 只保留 CI 类名白名单为默认入口 | 能运行已明确登记的合同，新增测试需登记后才进入门禁 | 选择范围小，运行成本低 | 配置简单，但要持续维护准入清单与外层执行方式 |

## 3. Decision

在 [Surefire 配置](../../../knowledge/pom.xml) 用 `!test` 激活默认排除列表，并用显式 Profile 选择测试层。`test-all` 以受护栏约束的非空占位符覆盖默认排除列表，保留 Maven 3.6.3 的属性覆盖行为。按实际依赖在类或方法上加标签。

- **离线诊断目录与调用方留档参数隔离**：POM 仅注入 `zhku.test.scratchEvidenceDir`（默认 `knowledge/target/surefire-evidence`）与 `zhku.repo.root`，不再默认注入 `zhku.rulecheck.evidenceDir`。离线层的 5 个诊断快照写入类通过 [TestEvidenceDirs](../../../knowledge/src/test/java/com/zhku/knowledge/testing/TestEvidenceDirs.java) 优先校验并创建显式传入的 `zhku.rulecheck.evidenceDir`（禁止空白路径），未传入时才落盘到 `zhku.test.scratchEvidenceDir`；从而完整保留 `JdbcCandidateRetrieverTest` 的可选 `CREATE_NEW` 导出开关及 `RuleAgentOnlineHttpHostTest` / `RuleAgentReviewedBrowserLeaseTest` 的 `requireNonNull` 留档守卫。
- **源码级契约护栏**：[测试层常量和护栏](../../../knowledge/src/test/java/com/zhku/knowledge/testing/KnowledgeTestLayerContractTest.java) 通过 `zhku.repo.root` 与类路径/工作目录祖先扫描定位仓库根，解析源码 AST 验证 CI 清单（含顶层类、嵌套 `@Nested` 类及全部方法）、矩阵方法、标签、`*TempDb*Test`、供应商启用条件，以及 `java.exe` 调用点所在条件表达式或分支的 `os.name` 系统判断，避免加载会连库的测试类。
- **叠加前置条件的多层 Windows 用例**：`SubmissionNginxHttpTest`（`tempdb + external-asset + windows-only`）与 `SubmissionBrowserSupplementTest`（`tempdb + external-asset + manual-host + windows-only`）因同时依赖多项外部条件，刻意不进入单层 Profile，准备前置条件后通过显式 `-Dtest=...` 运行。

## 4. Rejected Rationale

- 双生命周期会要求迁移复用同一类的离线和实环境方法，还会改变已有 `test` 脚本和 Surefire 报告入口。
- 类名白名单适合冻结 CI 业务合同，但无法保证新增离线测试默认执行，也无法表达同一测试同时依赖数据库和资产。

## 5. Revisit Trigger

当默认离线门禁连续超出 CI 的 15 分钟任务预算，评估按模块或包并行。若现实验收需要同一命令常态运行多个有状态的临时库测试类，优先引入每类重建实例的编排，再评估 Failsafe 或独立集成模块。

## 6. Evidence Links

从仓库根运行 `mvn -B -pl knowledge -am test` 复现默认离线门禁。

[中文复盘及复现命令](../evidence/knowledge-test-layering/report.md) · [指标](../evidence/knowledge-test-layering/metrics.json) · [典型用例](../evidence/knowledge-test-layering/cases.json)
