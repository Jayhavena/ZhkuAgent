# 本机评测工作台离线验证

[ADR-032](../../adr/ADR-032-local-evaluation-dashboard.md) · 本机校园规则查证评测与历史版本盲评

2026-12-12 在独立工作区本地复验。基线为 ba545b7d，复用 [6 条归档轨迹](../../../agent/eval/chain/2026-11-08/report.json) 的既有判定。基线有 4 条通过、0 条失败、2 条无法评测。构建受控 JAR 后重新判定，6 条均符合预期。该结果只说明工程回放一致。

## 复现步骤

在仓库根目录使用 JDK 21、Python 3.11+ 和 Node 22.12+，把 Maven 加入 PATH，浏览器测试需安装 Playwright 与 Chromium。以下为等价命令。

```bash
bash ./mvnw -pl knowledge -am -Dlogging.level.synthetic-projection=INFO -Dlogging.level.com.zhku.knowledge.web.LocalPreviewConversationFacade=INFO -Dzhku.eval.sliceReportOut="$PWD/target/slice-eval-report.json" package
python3 knowledge/scripts/verify_core_regression.py --reports knowledge/target/surefire-reports --summary target/core-regression-summary.json
python3 knowledge/scripts/verify_offline_gate.py --agent-runtime-reports agent-runtime/target/surefire-reports --knowledge-reports knowledge/target/surefire-reports --min-agent-runtime 42 --min-knowledge 1700 --summary target/offline-gate-summary.json
python3 knowledge/scripts/verify_slice_eval_gate.py --report target/slice-eval-report.json --thresholds knowledge/src/test/resources/eval/slices/baseline-thresholds.json --summary target/slice-eval-gate-summary.json
python3 -m unittest discover -s knowledge/scripts/tests
python3 -m unittest discover -s tools/offline-deepseek-batch/tests
(cd agent/frontend && npm ci && node --test tests/*.test.mjs && npm run build && VITE_ENTRY_MODE=replay npm run build -- --outDir ../../target/frontend-replay-dist)
(cd tools/offline-deepseek-batch/review_ui/dashboard && npm ci && npm test && npm run build)
python3 tools/offline-deepseek-batch/review_ui/smoke_dashboard.py
```

## 记录与边界

- Java 首轮整套测试有 8 项日志断言失败。显式将两个记录器设为 INFO 后，原断言全部保留，运行时 42 项和知识模块 1,956 项通过。核心 350 项覆盖 21 条要求，切片门禁通过。CI 配置已同步日志级别，未在远端运行。
- Python 分别通过 232 和 36 项。学生前端 250 项通过，双入口构建通过。工作台两个 Node 测试文件和生产构建通过。
- Chromium 在 1440×900 和 390×844 检查无横向溢出。用合成回答完成 12 对评分，首题后刷新继续，锁定后查看对比，预检并启动工程回放，下载含无法评测记录的 Markdown。脚本评分只检查交互与持久化。
- 本轮未连接真实 PostgreSQL，模型调用为零。冻结集 48 题未在线执行，未验证真实费用、时延和回答质量变化。详见[操作说明](../../../../tools/offline-deepseek-batch/review_ui/README.md)。
