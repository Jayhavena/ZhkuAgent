# 从点踩定位到回归验证

基线为 `86ab91c`。同一条合成反馈分别交给该版本和本次周报脚本，两个版本各导出 1 条。旧版不含步骤与总 Token，新版保留 2 步和 42 Token。这些数值由夹具指定，用于检验字段传递。没有测量线上准确率或耗时改善。

## 离线复现

在仓库根目录执行以下命令，将输出文件导入评测工作台的“线上点踩（含详情）”。

```bash
python3 knowledge/scripts/export_weekly_bad_cases.py --include-details \
  --input-json docs/engineering-ledger/evidence/feedback-trace/cases.json \
  --since 2026-10-01T00:00:00Z --until 2026-10-08T00:00:00Z --out /tmp/feedback-demo.jsonl
```

## 隔离验证

- Java 21 执行 Maven 全量构建，2,113 项通过，含核心回归 350 项。SkillToolLoopTest 验证开启补查时有两次规划、一次工具调用，关闭时两者都不存在。
- 周报 10 项、评测工具 Python 46 项、工作台 Node 7 项通过。浏览器在桌面和 390 像素宽视口验证反馈导入、轨迹查看、金标填写和锁定。反例覆盖未确认金标、重复导入、错误运行编号、双侧均通过、续跑继承修复前结果。
- 完成 Maven package 后，运行 `python3 tools/offline-deepseek-batch/tests/eval_pg16_smoke.py --dev-only`。专用临时 PG16 完成迁移和开发集原文绑定。在独立测试反馈中混入其他运行、空运行、其他 Trace 和非终态事件，四条干扰记录均未被选中。导出命中指定的 19 毫秒和 42 Token。导入、入集、两次 D 组运行及模拟盲评后有 1 条 VERIFIED。退出时确认临时容器清理。
- 数据库中的反馈和审计由测试直接构造。Java 学生管线步骤、周报 SQL、工作台与本机模型替身分段验证。测试显式指定两侧判定，无真实学生数据、真实供应商调用或独立人工评审。
