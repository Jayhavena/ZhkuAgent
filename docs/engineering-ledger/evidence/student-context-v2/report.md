# 学生资料和技能路由回归

2026-12-12 在 Java 21、Maven 3.9.9 下对比。先将最新远端主线与第一版账号记忆和技能合并，冻结提交 `8069ea5eaa76941700adf7a8600de8d8b9c94c87`。两侧使用同一批合成题。未调用公网模型，未读取真实学生资料。

| 检查 | 第一版 | 本版 |
| --- | --- | --- |
| 入学年级和培养层次均符合预期 | 5/12 | 12/12 |
| 自动匹配技能或正确回退 | 15/24 | 24/24 |

这是针对已知问题的开发回归集。多条题目参与了规则设计，不能据此推断真实用户问题的准确率或最终校规回答质量。

## 固定题对照

运行下面的测试，分别读取 `PROFILE_FILTER` 和 `SKILL_ROUTE`。重跑第一版时，在基线独立副本里仅补入本版同路径的 `StudentProfileRegressionTest.java`、`StudentSkillsRoutingTest.java` 和两个技能目录下的 `evals/routing.json`。保留基线的生产类和 SKILL.md。基线两项断言预期失败，日志列出错题。题集入口见 [cases.json](cases.json)。

```sh
mvn -B -pl knowledge -am -Dtest=StudentProfileRegressionTest,StudentSkillsRoutingTest -Dsurefire.failIfNoSpecifiedTests=false test
```

- 固定勾选 2025 级和专升本。「我不是2025级」和「我弟弟挂科」均不带入两项资料。「24级能参加补考吗」采用 2024。「2024届」不推断入学年。
- 「我公选课不及格了要重修怎么办」唯一命中补考与重修。「公共选修课选课调整怎么办理」回到通用查证。两个独立意图都命中时也回退。

## 独立验证

- H2 任务仓库与固定检索、模型响应验证了两轮查证。先问公选课能否重修，再问「那要交钱吗」，两次检索使用不同的合成条文。断言第二次请求带上重修主题与年级，模型提示排除上一题答案和原始自述，引用仍需本次核验。
- `StudentSkillsTest` 覆盖格式、同名包、引用目录、大小、摘要漂移和旧包兼容。公选课单题的输入预算估算为关闭选项 1140 token，启用年级、层次和技能 1350 token。收紧预算后保留原文，指引退出。此估算只反映本地组装开销。
- `python3 knowledge/scripts/run_tempdb_suite.py --classes ControlledPilotDockerServerTempDbTest` 在临时 PG16 实例运行 3 项，通过且已确认清理。通过真实 Spring HTTP、账号和任务仓库验证同会话追问、同账号另一会话拒绝访问、资料建议不会自动写入。模型侧使用测试替身。
- `mvn -B -pl knowledge -am test` 离线全量共 2081 项通过，其中共享运行时 42 项、knowledge 2039 项。核心回归清单 350 项和离线执行量门禁通过。Python 脚本测试 232 项通过。
- 在 `agent/frontend` 执行 `node --test --test-reporter=tap tests/*.test.mjs` 通过 267 项。学生端与回放端生产构建、CSS 隔离检查通过。Chromium 以模拟接口分别在 1440×900 和 390×844 验证资料确认与清除、切换技能、长说明、追问、恢复与独立提交。
- 全量之后补充两个边界，避免「那公选课呢」把公选课误拆成选课并丢失补考主题，同时阻止「2022级或者2024」成为澄清硬过滤。复跑相关 Java 测试 109 项通过。将技能目录单独打入 JAR，再从该 JAR 加载包和引用执行技能测试，8 项通过。
