# Eval-S1 本机校园评测验收

[ADR-032](../../adr/ADR-032-local-evaluation-dashboard.md) · [工作台操作与复现](../../../../tools/offline-deepseek-batch/review_ui/README.md)

2026-12-12 在独立评测分支上验证。基线为 `6efc1226d32e99cbd78ab0bed11108ef3772e437`。验证级别 `TEMP_PG16 + LOOPBACK_MOCK + PENDING_ONLINE_EVAL` 仅适用于下表开发集实测。公网模型调用为 0。所有模拟回答仍需人工判定，不能用来宣称优化后回答更准确。

## 临时数据库与回环

使用 `pgvector/pgvector:0.8.6-pg16-bookworm`，绑定 127.0.0.1 随机端口。Flyway 迁至 V34。导入器使用 1024 维确定性离线向量，真实引文来自 B03 已核验条款。预检读取只读会话与索引。三个回环 HTTP 端点仅用于验证实际的检索、重排、生成、引文核验和统计处理。

| 验收项 | 实测结果 |
| --- | --- |
| 原文与预检 | B03 开发集 10 条原文，10 条索引。CLI 退出码 0，工作台通过，20 题 10 个不同锚点全部绑定。语料摘要 `43d7e749f93c65c795d0e8f7aa779af53d613b5edd8a377304c054f0607a577a` |
| 开发集首轮 | RFE-001、003、005 全部 DONE，终态评分均为 PENDING。4 次 Embedding、4 次重排、4 次 Chat。RFE-003 首次返回无效区间，核验器触发重写，第二次引用有效，无熔断 |
| 磁盘缓存 | 第二轮新 JVM 命中 4 次，未命中 0 次，Embedding 请求 4 → 0。重排 4 次，Chat 3 次。两轮 Chat 次数差异来自仅首轮注入错误 |
| 续跑 | 2 次调用上限后保留第 1 题，调整为 90 次后只执行剩余 2 题。子批 5 次，累计 7 次、105 个模拟 Token |
| 导入和清理 | 一条脱敏点踩确认根因后加入回归集。临时库停止并自动删除，最后 docker ps -a 仅有表头 |

执行命令为 `python3 -B tools/offline-deepseek-batch/tests/eval_pg16_smoke.py --dev-only`，需先使用 JDK 21 完成 Maven package 和 EvalBatchRunTest。第一次验收脚本错误地要求生产管线重写成功后仍判 FAIL，且容器自动删除期间立即检查。修正为检查两次核验、最终引用有效和轮询清理完成后重新实跑。独立 Java 测试另外覆盖 DONE 含引用错误仍执行全批。

## 尚未通过的全手册验收

本机缺少与 P0 清单绑定的 `chunks_2025.jsonl`，也没有可用于重建的本地原始 PDF。冻结题集文件 SHA-256 为 `e26467050cde02b6257820d969252b9f75ab647176795734e026c42e02e2ffaf`。P0 校验通过，静态读取 48 题，三个主题各 16 题，去重锚点 68 个。工作台冻结集预检在缺少切片时返回 `ready=false`，未进入 Java。冻结集 68 个锚点绑定与三题跨主题全栈实测均未验证。

复验时将 `ZHKU_EVAL_CHUNKS` 指向 SHA-256 等于 `e7caf564da0c5ee1429a9a968af7aa3419542b473f7c7318d4bb669cbaf9e10c` 的 1,281 行原件，执行 `python3 -B tools/offline-deepseek-batch/tests/eval_pg16_smoke.py`。该入口强制校验清单和摘要，不自动切换开发集。

## 本地门禁

```bash
bash ./mvnw -B -pl knowledge -am -Dzhku.eval.sliceReportOut="$PWD/target/slice-eval-report.json" clean test
python3 -B knowledge/scripts/verify_offline_gate.py --agent-runtime-reports agent-runtime/target/surefire-reports --knowledge-reports knowledge/target/surefire-reports
python3 -B knowledge/scripts/verify_core_regression.py --reports knowledge/target/surefire-reports
python3 -B knowledge/scripts/verify_slice_eval_gate.py --report target/slice-eval-report.json --thresholds knowledge/src/test/resources/eval/slices/baseline-thresholds.json --summary target/slice-eval-gate-summary.json
python3 -B knowledge/scripts/verify_repo_guardrails.py
python3 -B -m unittest discover -s knowledge/scripts/tests -v
python3 -B -m unittest discover -s tools/offline-deepseek-batch/tests -p 'test_*.py' -v
(cd tools/offline-deepseek-batch/review_ui/dashboard && npm ci && npm test && npm run build)
python3 -B tools/offline-deepseek-batch/review_ui/smoke_dashboard.py
```

Python 两套分别通过 232 和 38 项。工作台 6 项 Node 测试与构建通过。Chromium 复核桌面和窄屏的 12 对合成评分、刷新恢复、锁定、回放和下载。另以临时目录检查浏览器导入点踩、录入根因、加入回归和 CLI 导入后跳转详情。

首次全量测试中，同键澄清并发用例遇到一次 CONFLICT。在 READ COMMITTED 下，两次读取之间另一线程可以提交同一请求。冲突分支追加同一所有者、动作、幂等键与请求摘要复查，保留测试与原有拒绝条件。重新 clean test 后，运行时 42 项和知识模块 1,976 项全部通过，包括 ArchUnit 7 项、JDBC 可靠性 21 项。核心回归 350 项覆盖 21 条标准，离线、切片、P0 与仓库护栏均通过。
