# Knowledge 测试分层实证

## 样本与组件结果

冻结基线提交 `de753e3b` 的原始命令是 `mvn -B -pl knowledge -am test -Dsurefire.failIfNoSpecifiedTests=false -Dmaven.test.failure.ignore=true`。`agent-runtime` 共 42 项，1 错误。`knowledge` 的 340 份 XML 报告共 2,079 项，29 失败、344 错误、16 跳过。归档中有 8 份 `@BeforeAll` 因外部条件退出的零测试报告，已包含在 340 份中。候选改动基于 `c3115c66`（`de753e3b..c3115c66` 仅含 `docs/learning-guide/` 文档提交，源码与配置指征共 144 个文件，摘要见 `metrics.json`）。前后执行集合不同，不能用差值衡量全套集成通过率。

- **分层选择**。五种正交标签在 Surefire 发现阶段排除实库、在线调用、外置资产、人工宿主及 Windows 专属路径。混合类保留离线方法。E02/E13 回环测试共同继承构包方法，修好 JDK 指纹后确认该路径还要读取外置审核手册，故只标记依赖构包的 6 个方法。叠加多条件的 Windows 集成类（`SubmissionNginxHttpTest` 与 `SubmissionBrowserSupplementTest`）刻意不进入单层 Profile，准备前置条件后使用 `-Dtest=...` 显式运行。
- **本机执行和证据目录**。Java 子进程使用当前 JDK 的平台可执行文件，`KnowledgeTestLayerContractTest` 在调用点检查条件分支中的 `os.name` 判断并支持任意工作目录定位仓库根。POM 仅注入 `zhku.test.scratchEvidenceDir`（默认 `knowledge/target/surefire-evidence`）与 `zhku.repo.root`，不再默认注入 `zhku.rulecheck.evidenceDir`；5 个离线诊断写盘类通过 `TestEvidenceDirs.resolveOfflineDiagnosticDir()` 校验显式路径（拒绝空白或非法路径）并在未设置时写入临时目录。`JdbcCandidateRetrieverTest` 的可选 `CREATE_NEW` 导出及 `RuleAgentOnlineHttpHostTest` / `RuleAgentReviewedBrowserLeaseTest` 的 `requireNonNull` 留档守卫继续保持调用方显式触发。
- **产品回归和脚本合同**。`completeWithFailure` 提交后的空运行轨迹必须标记异常，包括取消与兜底 `BUDGET_EXCEEDED` 路径，避免误计为正常结束；数据库 `TASK_STOPPED` 明细仍按 `!stopped` 保存 `exceptionalFailure=false`，并由 `RuleAgentRunTraceTest` 与 `RuleAgentRunDeadlineTest` 成对锁定。离线 PowerShell 文本合同验证参数化包、批次根、证据与启动日志的路径关系，`.gitattributes` 对 `RuleAgentRequestPathTest.java` 保留原生 CRLF 声明。

| 验证 | 实测 |
| --- | --- |
| Maven 3.6.3 有效 POM | 默认排除五个标签，`-Dtest=KnowledgeSchemaTest` 无默认过滤；`zhku.rulecheck.evidenceDir` 默认未注入；各选择 Profile 与 `test-all` 按预期生效 |
| 偏移工作目录与契约边界 | `-Dzhku.data-root=/tmp/zhku-moved-cwd -Dzhku.repo.root=""` 下 `RuleAgentRunDeadlineTest`（6/6）、`TestEvidenceDirsTest`（4/4）、`KnowledgeTestLayerContractTest`（5/5）共 15/15 全过 |
| 清理后离线构建、连续两次不清理的默认构建 | 每轮 `agent-runtime` 42 项、`knowledge` 1,711 项，均 0 失败、0 错误、0 跳过 |
| CI 显式选择器及归档回放 | 25 类 346 项，固定要求 21/21；显式目录生成 6 份证据；归档回放 6/6 |
| 真实 PG16 冒烟 | `JdbcCandidateRetrieverTest` 在同一临时库不清理连续跑两轮均 27/27（未误触发 `c04-internal-idf-control.json`）；按类新建实例后，单独 `-Dtest` 14/14、Profile 加选择器 9/9；同库组合按预期触发原有空库断言；累计 9 个一次性实例已清理 |

标签声明数为临时库 117、在线 10、外置资产 50、人工宿主 8、Windows 3。该计数包含类级和方法级标记，同一测试可以在多个标签中计数。

验证级别为 `MOCK_OR_H2 + LOOPBACK_CONTRACT + REAL_PG16 + SYNTHETIC_VECTOR + PENDING_ONLINE_EVAL`。实际 PG16 仅覆盖已点名的冒烟用例。Windows 启动器、外置资产完整验收、人工浏览器租约和在线供应商未执行。`test-tempdb` 负责发现测试层，测试过程中仍共享传入的库。部分测试要求不同库名、全新 schema 或两套实例。按夹具要求单独选择并给有状态组准备新库，全集成 Profile 未验证。

## 复现

用 Maven 3.6.3、JDK 21 从仓库根运行。人工宿主和 Windows 各有专用 Profile。显式 `-Dtest` 会关闭默认过滤，已有脚本按自己的前置条件运行。

```bash
mvn -B -pl knowledge help:effective-pom
mvn -B -pl knowledge help:effective-pom -Dtest=KnowledgeSchemaTest
for profile in test-tempdb test-online test-external-asset test-manual-host test-windows test-all; do
  mvn -B -pl knowledge help:effective-pom "-P$profile"
done

mvn -o -B -pl knowledge -am clean test
mvn -B -pl knowledge -am test
mvn -B -pl knowledge -am test

mkdir -p "$PWD/target/trial-evidence"
selector="$(python3 knowledge/scripts/verify_core_regression.py --selector)"
mvn -B -pl knowledge -am test -Dtest="$selector" -Dsurefire.failIfNoSpecifiedTests=false \
  -Dzhku.rulecheck.evidenceDir="$PWD/target/trial-evidence"
python3 knowledge/scripts/verify_core_regression.py --reports knowledge/target/surefire-reports \
  --summary target/core-regression-summary.json
mvn -B -pl knowledge -am -Dtest=AgentEvalChainRegressionTest -Dsurefire.failIfNoSpecifiedTests=false test
```

WSL2 的 TempDB 冒烟在 Windows 终端先执行 `knowledge\scripts\ensure-zhku-postgres.cmd -DockerOnly`。以下函数每次启动一个全新短生命周期实例，密码只经环境传给当前子进程。组合选择会复现迁移后的空库断言；逐类运行验证两种选择方式。

```bash
smoke() (
  set -e
  name="zhku-layer-smoke-$(cat /proc/sys/kernel/random/uuid)"
  trap 'docker rm -f "$name" >/dev/null 2>&1 || true' EXIT
  trap 'exit 130' INT
  trap 'exit 143' TERM
  password=$(openssl rand -hex 32)
  : "${password:?}"
  POSTGRES_PASSWORD="$password" docker run --rm -d --name "$name" \
    -p 127.0.0.1::5432 --tmpfs /var/lib/postgresql/data -e POSTGRES_PASSWORD \
    -e POSTGRES_USER=zhkuagent -e POSTGRES_DB=zhkuagent_rulecheck_e2e \
    pgvector/pgvector:0.8.6-pg16-bookworm >/dev/null
  ready=
  for attempt in {1..60}; do
    if docker exec "$name" pg_isready -h 127.0.0.1 -U zhkuagent -d zhkuagent_rulecheck_e2e >/dev/null 2>&1; then
      ready=yes
      break
    fi
    sleep 1
  done
  : "${ready:?}"
  address=$(docker port "$name" 5432/tcp)
  [[ "$address" =~ ^127\.0\.0\.1:[0-9]+$ ]]
  : "${password:?}"
  ZHKU_DB_PASSWORD="$password" mvn -B -pl knowledge -am test "$@" \
    -Dsurefire.failIfNoSpecifiedTests=false -Dzhku.db.user=zhkuagent \
    "-Dzhku.db.url=jdbc:postgresql://$address/zhkuagent_rulecheck_e2e"
)
# 观察同库组合触发空库断言。
smoke -Dtest=KnowledgeSchemaTest,RetrievalSchemaTest,RuleAgentTaskReliabilityTempDbTest,RuleHybridRetrievalTempDbTest
smoke -Ptest-tempdb -Dtest=KnowledgeSchemaTest,RuleAgentTaskReliabilityTempDbTest

# 各次调用独立建库，验证两种选择方式。
for class in KnowledgeSchemaTest RetrievalSchemaTest RuleAgentTaskReliabilityTempDbTest RuleHybridRetrievalTempDbTest; do
  smoke "-Dtest=$class"
done
for class in KnowledgeSchemaTest RuleAgentTaskReliabilityTempDbTest; do
  smoke -Ptest-tempdb "-Dtest=$class"
done

# 同一临时库不清理连跑两轮 JdbcCandidateRetrieverTest（不传 zhku.rulecheck.evidenceDir），确认可选导出不阻塞复跑。
# smoke -Dtest=JdbcCandidateRetrieverTest
# 多层叠加的 Windows 集成用例在满足外部前提后显式点名运行（不入单层 Profile）：
# -Dtest=SubmissionNginxHttpTest
# -Dtest=SubmissionBrowserSupplementTest
```

[指标和运行结果](metrics.json) · [五类根因](cases.json) · [ADR-017](../../adr/ADR-017-knowledge-test-layering-and-offline-gate.md)
