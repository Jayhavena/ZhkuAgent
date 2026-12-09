# Step 6 分层离线评测与答案反馈实证

本轮在 `f6395f43` 上新增评测防劣化门禁和可复核反馈入口。基线有 42 项 Runtime、1,903 项 Knowledge 离线测试，缺少同口径分片报告。新阈值是固定夹具的回归下限，尚无同题线上准确率和延迟对照。

- **评测**　Dev 和 Holdout 各 8 题，分表格数值、必拒答、精确条款、多条件四类。两集单独检查 8 个分片，分别使用检索和引用期望条款。固定回放各适用指标为 1.0。把 Holdout 精确条款的上下文精度调至 0.75，Python 门禁以退出码 1 记录低于 0.85。测试另外覆盖了检索得分正常但引用期望变化，以及答案数值符号与原引文不一致。
- **校准**　离线 Judge → CSV 盲审 → κ 的 CLI 烟测匹配 2 对合成标签，κ 为 1.0。23 对非对称样本的 κ 与手算值 `199/337` 一致。退化边际、标签来源冲突及模拟 Judge 的在线待验标记均有单测。
- **反馈**　受控入口按会话和运行校验，等待澄清时返回 409。首次评价按任务、运行及主体摘要保存。周报保留每次回答的最早报错，共用 trace 的不同回答仍各自保留。PG16 覆盖 V33 约束、半开时间区间查询和并发重复提交。

## 验收

- 洁净 Maven 离线门禁 `42 + 1,922 = 1,964`，核心回归 25 类、349 项测试和 21 条要求，均通过。
- Python `212/212`，前端 `238/238`，双入口构建和 Replay CSS 隔离通过。回放 CSS 为 6,685 字节，共享 CSS 逐字节一致。
- PG16 临时库 6/6 类，`32/32` 通过，`cleanupConfirmed=true`。其中答案反馈 `3/3`。逐类计数与回放指标见 [metrics.json](metrics.json)，关键负例见 [cases.json](cases.json)。

## 审查裁决

首轮 8 项全部采纳。周报 SQL 补评分字段，导出校验保留值并拦截带凭证的 URL。反馈由服务端查询运行追踪标识，按回答与主体幂等并返回首次落库评分。数值必须同时匹配结论和引用原句，Dev/Holdout 独立汇总，Python 门禁负责生成并上传回归摘要。

复核的 5 项全部采纳。引用指标改用独立金标，数值匹配包含正负号，校准拒绝矛盾的人工来源声明并保留在线待验标记，澄清轮禁评，周报按任务和运行去重。

## 复现

在仓库根目录使用 WSL、Java 21、Maven、Python 3 和已安装的前端依赖。跑 PG16 前先在 Windows 执行 `knowledge\scripts\ensure-zhku-postgres.cmd -DockerOnly`。临时库脚本为每类生成独立容器和一次性口令。

```bash
set -e
out=$(mktemp -d)
PYTHONDONTWRITEBYTECODE=1 python3 -m unittest discover -s knowledge/scripts/tests -p 'test_*.py'
python3 knowledge/scripts/validate_cases.py --slices-dir knowledge/src/test/resources/eval/slices --summary "$out/slice-validation-summary.json"
mvn -o -B -pl knowledge -am -Dzhku.eval.sliceReportOut="$out/slice-eval-report.json" -Dzhku.eval.enforceThresholds=false clean test
python3 knowledge/scripts/verify_core_regression.py --reports knowledge/target/surefire-reports --summary "$out/core-regression-summary.json"
python3 knowledge/scripts/verify_offline_gate.py --agent-runtime-reports agent-runtime/target/surefire-reports --knowledge-reports knowledge/target/surefire-reports --min-agent-runtime 42 --min-knowledge 1700 --summary "$out/offline-gate-summary.json"
python3 knowledge/scripts/verify_slice_eval_gate.py --report "$out/slice-eval-report.json" --thresholds knowledge/src/test/resources/eval/slices/baseline-thresholds.json --summary "$out/slice-eval-gate-summary.json"
python3 knowledge/scripts/run_tempdb_suite.py --skip-compile --classes AnswerFeedbackTempDbTest,TableDualViewRetrievalTempDbTest,KnowledgeSchemaTest,RetrievalSchemaTest,RuleHybridRetrievalTempDbTest,RuleAgentTaskReliabilityTempDbTest --summary "$out/tempdb-summary.json"
(cd agent/frontend && node --test tests/*.test.mjs && npm run build -- --outDir "$out/frontend-student-dist" && VITE_ENTRY_MODE=replay npm run build -- --outDir "$out/frontend-replay-dist")
python3 knowledge/scripts/verify_replay_css.py --student-dist "$out/frontend-student-dist" --replay-dist "$out/frontend-replay-dist" --summary "$out/replay-css-summary.json"
```

## 待补的真实在线评测与人工盲审

`PENDING_ONLINE_EVAL` 覆盖 DashScope 实际评分、真实人评、对真实检索与答案质量的同题比较，以及先前步骤的公网模型收益和原 PDF 效果。远端 Actions Runner 和周报 `psql` 的真实数据库输入仍待验。周报 SQL 投影、非空结果及脱敏解析已使用模拟 `psql` 验证。

采集线上单问检索和完整回答可复用 [只读诊断 CLI 启动命令](../../../../STATUS.md#在线-rag-单问只读诊断-cli)。批次受控调用沿用 [现有在线探针流程](../../../agent/eval/chain/README.md)。

将实跑候选保存为 `target/eval/candidates.jsonl`，每行包含唯一 `candidateId`、`question`、`answer` 与 `evidence`。同一题有多个策略臂时共用 `caseId`，为每条回答保留独立 `candidateId`，并分别保存 Dev 和 Holdout 产物。先导出盲审文件并填写 `blind.csv` 的 `human_label`。执行在线调用前确认当前 WSL 进程已继承 `DASHSCOPE_API_KEY`。

```bash
python3 knowledge/scripts/offline_llm_judge.py export-blind --input target/eval/candidates.jsonl --csv-out target/eval/blind.csv --jsonl-out target/eval/blind.jsonl --key-out target/eval/blind-key.json
python3 knowledge/scripts/offline_llm_judge.py judge --mode online --model qwen-plus --input target/eval/candidates.jsonl --output target/eval/judge-online.json
python3 knowledge/scripts/offline_llm_judge.py calibrate --judge target/eval/judge-online.json --human target/eval/blind.csv --key target/eval/blind-key.json --human-source human --human-verified --output target/eval/kappa.json
```
