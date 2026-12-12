# ZhkuAgent 本机评测工作台

在同一份校园资料上比较两次真实运行，定位退步题，查看主张与引文，再做双侧人工盲评。默认监听本机，数据仅存于本地目录。学生端和旧版盲审入口保持独立。

## 启动

用 Linux 或 WSL2、Git、Python 3.11+、Node.js 22.12+ 和 npm。从 Git 工作区根目录执行以下命令。

```bash
cd tools/offline-deepseek-batch/review_ui
(cd dashboard && npm ci && npm run build)
python3 server.py --mode eval
```

打开 <http://127.0.0.1:8765>。再次启动只需在同一目录运行最后一行。可追加 `--port 8766`。按 Ctrl+C 停止。原有 `legacy` 与 `generic` 模式仍使用原入口。该工具依赖 POSIX 文件锁，在 Windows 上请使用 WSL2。

- **体验**　选择“加载示例”。两组 12 题的回答、分数、耗时与 Token 是合成数据。打开“版本对比”，点击“退步”和题目，查看双侧回答、引用及执行链路。
- **离线工程回放**　在“新建评测”中选择“工程回放”，完成预检并启动。有受控 JAR 和 Java 时重新判定归档轨迹，否则展示 2026-11-08 历史报告。符合预期包含预期不可评测的记录。
- **安全负例**　八条合成反例已有参考判定，用于核对风险分类。负例失败数不代表线上出错率。

## 真实评测

1. 先用项目既有导入流程准备已发布的 2025 版手册和 1024 维检索索引。评测只读 PostgreSQL，不执行数据库迁移。使用 JDK 21 在仓库根目录构建 `bash ./mvnw -pl knowledge -am -DskipTests package`。每次修改 Java、Prompt 或配置后重建，确保目标目录只有一个 `knowledge-*-controlled.jar`。
2. 在启动进程的环境中配置 `DASHSCOPE_API_KEY` 和 `ZHKU_DB_PASSWORD`，需要时设置 `ZHKU_DB_URL`、`ZHKU_DB_USER`、`ZHKU_RULE_AGENT_ONLINE_PROFILE_ID`。不要把密钥放进命令行或报告。改完环境变量后重启服务。
3. 选择开发集的 20 道待复核题。预检读取题集摘要、模型配置、只读数据库会话、索引与锚点，零模型调用。预检票据五分钟内单次有效，重新预检使上次票据失效。确认调用上限和时限后才启动。向量、重排、生成和重试共用单批上限，最多 500 次。达到 80% 时停止派发新题，额度耗尽或超时停止。展示调用次数和有记录的 Token 用量，实际费用以供应商账单为准。
4. 在运行详情设置历史基线。修改代码后重新构建并运行同一题集。“版本对比”核对题集、语料、评分器和量表摘要。不同时间的模型波动可能影响结果。每次比较仅说明当前样本的变化，不能代替交错试验或上线签核。
5. 选择“双侧盲评”，对每项主张标注支持性，核对实际回答行为、风险和整题结果。保存后可刷新继续。盲评锁定前，服务器隐藏其他运行接口。锁定后不可改分。题面可能曾被评审者看过，此流程只标记单人自核。机器可依据明确错误判失败，语义通过需要人工确认。
6. 在“错题与回归”确认开发集失败原因后加入回归集。先保留修复前的回归运行，标记已修复后执行新回归，同一题集两次运行完成盲评且新版通过时才标记回归通过。

**冻结集**包含三个主题各 16 题，限受控报告用途。需设置 `ZHKU_EVAL_CHUNKS` 指向与 P0 清单 SHA-256 完全一致的原始 `chunks_2025.jsonl`，默认使用 `artifacts/deepseek-batch-20261204/inputs/chunks_2025.jsonl`。不接受用 DB UUID 替代冻结条款编号。原件和导出未随仓库分发。题中个人背景随提问传入，期望判定、评分要点和陷阱不进入模型。追问按本轮行为判定。请勿用报告集调参或外推为真实学生分布。

**停止与恢复**只允许单个评测进程和一个在途任务。刷新不会终止任务。停止或中断后，在原运行详情选择续跑，重新预检并确认独立预算。保留已完成回答，在新目录重试错误和未执行题。版本、构建、配置或语料变化时须新建评测。运行进度只统计已写入记录，汇总含继承样本的用量。

## 批次额度与导入

- 在新建或续跑时调整本批调用次数（1–500）、秒数（30–14400）和可选对话 Token 上限。CLI 对应参数为 `--max-calls`、`--seconds`、`--max-tokens`。Token 未指定时取 `ZHKU_RULE_AGENT_TOKEN_ALLOWANCE`，均未设置时不限。对话预扣按实结算，缺失用量时保留预扣。累计数包含父批的异常尝试，每批独立限额。意外退出时尚未写入的用量需与账单核对。
- 配置 `ZHKU_VECTOR_CACHE_DIR` 或 CLI 的 `--vector-cache-dir` 可跨批复用查询向量。缓存请置于工作区外，生产与回环必须分目录。CLI 的 summary.json 提供 tokenBudget 和 embeddingCache。调用次数或时限达到 80% 时暂停派发。连续三题执行异常，或至少五题且异常率超过 10% 时熔断。已完成的引用质量错误只参与判分。
- 通过 `POST /api/eval/runs/preflight` 的可选 `caseIds` 可选取开发或冻结集子集。仅同一子集可比较，子集不能代表全集。
- 从“新建评测”底部选择“导入外部结果”。点踩接收 `export_weekly_bad_cases.py --include-details` 的单份 JSONL。导入时清理身份字段、拦截常见联系方式。请在上传前人工复核自由文本。点踩保留为待评，填写根因后才可进入回归集。
- 独立 CLI 选择对应题集，上传同目录的 results.jsonl 和可选 summary.json。只读所选文件内容，服务端不读浏览器指定的磁盘路径。服务端按题号匹配、重算指标，拒绝重复和未知题号。导入的引文有效性来自 CLI 的记录。导入之间可按同题子集配对盲评，不能独立证明语料一致，不与工作台真实运行混比。
- 本机同源 API 接收 JSON 对象。两个接口均用 `jsonl` 传入文本，可加 `label`，最大请求体 16 MiB。`POST /api/eval/imports/cli-run` 另需 `dataset`（dev、frozen 或 safety），可传 `summary`。`POST /api/eval/imports/bad-cases` 也接受 application/x-ndjson 正文。

## 存储与统计

`artifacts/eval-runs/` 由 Git 忽略。每个运行目录保存清单、指纹、题面、回答与评分摘要。盲评目录保存顺序和锁定记录。原文、模型回答和手工备注仅供受控本机使用，请保护工作目录；本机文件拥有者仍能读取映射。导出 Markdown 只含指纹、汇总、题号与风险，不导出题面、回答和备注。接口沿用 `/api/eval` 前缀，只允许本机同源写入。

- 全题通过率为 P/总题数（含执行异常和待评），已评通过率为 P/(P+F+U)，无法判定率为 U/(P+F+U)。空分母显示横线。旧 API 字段 passAll 和 passJudged 分别指向 passRateAll 和 passRateJudged。
- 版本净改善为（改善数减退步数）除以两侧都有通过或失败判定的题数。未配对结果单列。主张支撑由人工核对，引用定位正确仅说明原文可查。
- 检索诊断按必要条款集合统计，召回与重排取前五名。成本只统计已记录的实际用量，示例的模拟用量独立展示。安全拒答与完成直接回答分别计数。

## 验证

从仓库根目录运行。浏览器测试另外需要 Python Playwright 和 Chromium。

```bash
python3 -m unittest discover -s tools/offline-deepseek-batch/tests
(cd tools/offline-deepseek-batch/review_ui/dashboard && npm test && npm run build)
python3 tools/offline-deepseek-batch/review_ui/smoke_dashboard.py
```

独立 PG16 验收需先用 JDK 21 运行 `bash ./mvnw -pl knowledge -am clean package` 生成受控 JAR 和 Surefire 测试类路径。安装 Docker 并准备 `pgvector/pgvector:0.8.6-pg16-bookworm`。以下命令自动创建随机库、注入本机三端、使用一次性缓存并清理容器。全量模式需在环境中提供已核验的 `ZHKU_EVAL_CHUNKS`。仅开发集模式读取 B03 的 10 条原文，不会退化为冻结集验收。

```bash
python3 -B tools/offline-deepseek-batch/tests/eval_pg16_smoke.py --dev-only
python3 -B tools/offline-deepseek-batch/tests/eval_pg16_smoke.py
```
