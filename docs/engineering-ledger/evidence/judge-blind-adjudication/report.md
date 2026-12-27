# 第二阶段本地复核与盲评准备

2026-12-27 UTC。只使用已保存文件，未连接数据库、未调用模型。基线 1b96c43e。工作台题目、输出、原票及三份历史输入在复核前冻结，完成后六份 SHA-256 均未变化。原始题面和手册不随本报告复制。见 [cases.json](cases.json) 与 [metrics.json](metrics.json)。

## RFE-001 的两处争议

只核对能还原的工作台投影。两条主张均可由第 76 页第四条对应引文推出。三席都对两条支撑填 true，第二要点也一致。另两项存在分歧。

| 要点 | Qwen | Kimi | DeepSeek | 本地证据检查，未锁评 |
| --- | --- | --- | --- | --- |
| 1 区分专业与公共选修 | 否 | 是 | 是 | 首句已列明两类。Qwen 同时报引文不匹配和漏例外，原档没有逐席理由，无法还原具体依据 |
| 3 说明 2025.9.2 历史文本 | 否 | 是 | 否 | 保存的回答未提版本，两条引文也未携带版本字段。仅凭这些材料无法支持 Kimi 的覆盖判定 |

按现有量表，回答缺少第 3 项，建议复核其完整性。不能据此断言校规分类有误。该题已用于定位提示问题，只作开发诊断。学生端那次只存了总票与计数，不能将同题另一轮原票移植过来。页面源码 RuleEvidence.vue 可在展开依据时显示版本，旧 EvalBatchCase 却丢弃该字段。新投影保留有效引文原有的 revision，不把版本号拼进答案。V5 是待验证的候选提示，工作台默认仍为 V4。

## 历史材料与边界

[原始任务说明](../../../evidence/rule-check-refactor/2026-10-26/three-question-online-prepare/batch-01/live-evaluation-review.md)已有初读记录。根据冻结计划的产品要求拆分逐轮要点，只核对可见回答、关联引文和上下文。E02 给出了原则学时与上限，是否直接回应 24 学时以及历史适用边界需复核。E04 首问追问课程类别，E04-PUBLIC 按补充条件续答。续答与首问匹配同一任务，复用已核对的同源条文，未验证续答独立取原文的权限。计划 necessaryEvidence 写第 16 条，实际归档引文及原文均指向第 18 条，保留差异供核对。E13 执行失败单列。

两批合计 4 轮、3 个可审任务，仅工作台一轮有同源三席票。历史批没有同源裁判票，禁止计算裁判准确率。所有样本都已见过，不是独立留出集。无新增人工金标。后续需要按任务、条款和题型排重后另外收集未参与调参的真实错误。分析文件不写生产门禁。

## 本地复现与交接

在仓库根目录运行，使用新建目录。第一条生成历史批，第二条需要保留原始运行目录和对应运行号。生成工作台批前关闭占用同一目录的工作台。第三条在两批空表生成后执行，与 cases.json 对照。

```bash
d=docs/engineering-ledger/evidence/judge-blind-adjudication
tool=tools/offline-deepseek-batch/review_ui/eval_adjudicate.py
python3 -B "$d/archive.py" "$BLIND/historical"
python3 -B "$tool" "$BLIND/workbench" prepare "$RUNS" "$RUN_ID"
python3 -B "$d/audit.py" "$BLIND" | cmp - "$d/cases.json"
```

A、B 各拿自己的两张空表副本。此次本机 A.zip、B.zip 中 batch-1 对应 workbench，batch-2 对应 historical。只交付各自文件，管理员保留映射、原档及本报告。回收方法见[工作台说明](../../../../tools/offline-deepseek-batch/review_ui/README.md)。代号不等同于实名身份验证。摘要只防止意外混批，不防有写权限的人同时改写文件和摘要。

## 已执行检查

核对两包盲号不相交、逐行材料一致、无既有判分与模型字段。对三条归档引文验证版本传递。隔离演练覆盖重复代号、材料改变、要点争议、第三人仲裁、无机器票、零分母和重复锁定。Python 工作台 71 项、JDK 21 EvalBatchRunTest 11 项通过。演练计时、判定和锁定均未写入真实批次。未验证新提示在线效果。
