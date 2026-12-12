# 账号记忆与 Skills 验证

基线提交 `ba545b7d101fa9ef5abe652ff4e8004b330daac4`。2026-12-12 使用 JDK 21、Maven 3.9.9、Node 24 和临时 PG16。没有使用真实学生数据或公网模型。

## 同库对照

运行 `HybridOnlineRuleAgentPipelineTest.skillsAndDefaultsStaySeparateFromEvidenceAndSurviveJdbcReload`，读取两个 MEMORY_SKILL 输出。用 H2、固定检索结果与固定模型响应交替执行同一道合成题，分别预热一次，每组再运行 10 次。统计从提交到读取已核验快照的本地时间。P50 采用排序后第 5 项。

| 配置 | 返回预期来源 | 追问 | 本地输入 token 估算 | 本地 P50 |
| --- | --- | --- | --- | --- |
| 关闭 | 10/10 | 0 | 1140 | 12.452 ms |
| 2025 级全日制本科与自动技能 | 10/10 | 0 | 1257 | 13.399 ms |

单例对照只说明提示预算开销和处理流程。固定检索结果无法验证真实检索准确率，实网耗时、实际计费 token 与追问改善尚待在线评测。另将输入预算收紧至低于含技能的提示估算值 1 token，确认原文保留、指引退出、核验通过。

## 回归

- 原基线默认测试出现 9 个日志捕获断言失败。基线和候选都使用下方相同的测试日志参数，未改变应用日志级别。基线 42 + 1948、候选 42 + 1950 项全部通过。补充临界预算断言后复跑该测试类 22 项通过。核心清单 350 项和 ADR-017 门禁通过。
- 使用 `python3 knowledge/scripts/run_tempdb_suite.py --classes ControlledPilotDockerServerTempDbTest` 验证临时 PG16。3 项通过，清理已确认。覆盖同库账号读写、跨会话与隔离、双库迁移建表以及原文查证。
- 前端 252 项通过。学生端和回放端构建及 CSS 隔离校验通过。Chromium 使用模拟 HTTP 和 V3 快照在 1440×900、390×844 验证保存、逐项取消、技能选择、展开与清空。
- 复现 Java 离线测试使用以下命令。

```sh
mvn -B -pl knowledge -am -Dlogging.level.synthetic-projection=INFO -Dlogging.level.com.zhku.knowledge.web=INFO -Dlogging.level.com.zhku.knowledge.governance.web=INFO test
```
