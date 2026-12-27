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
6. 在“错题与回归”确认开发集失败原因后加入回归集。先保留修复前的回归运行，标记已修复后执行新回归，同一题集两次运行完成盲评且基线失败、新版通过时才标记回归通过。

**冻结集**包含三个主题各 16 题，限受控报告用途。需设置 `ZHKU_EVAL_CHUNKS` 指向与 P0 清单 SHA-256 完全一致的原始 `chunks_2025.jsonl`，默认使用 `artifacts/deepseek-batch-20261204/inputs/chunks_2025.jsonl`。不接受用 DB UUID 替代冻结条款编号。原件和导出未随仓库分发。题中个人背景随提问传入，期望判定、评分要点和陷阱不进入模型。追问按本轮行为判定。请勿用报告集调参或外推为真实学生分布。

**停止与恢复**只允许单个评测进程和一个在途任务。刷新不会终止任务。停止或中断后，在原运行详情选择续跑，重新预检并确认独立预算。保留已完成回答，在新目录重试错误和未执行题。版本、构建、配置或语料变化时须新建评测。运行进度只统计已写入记录，汇总含继承样本的用量。

## 四组对照与学生问题

先在「新建评测」里选「开发集」，勾选「四组对照实验」。可以点击「填入两道示例题」，也可以粘贴或读取一份 UTF-8 JSONL。示例用于检查流程，题目和预期均为人工构造。留空会运行全部 20 道开发题，共 80 次执行。开发题默认使用 2025 级全日制本科资料并自动匹配技能，原题未标注的指标留空。环境预检不会请求在线模型。检查题量、模型和预算后再确认启动，建议先跑两题。

| 组别 | 可使用的信息和能力 |
| --- | --- |
| A | 基础混合检索、题面条件、现有子问检索及核验 |
| B | A 加上本次勾选的资料和明确关联的上一题 |
| C | B 加上技能路由及回答指引 |
| D | C 加上受限模型规划和只读补查 |

每题都有四条记录，执行顺序依次从 A、B、C、D 开始轮换。使用同一个受控 JAR、数据库快照指纹、模型配置、预算和熔断器。运营配置关闭补查时预检拒绝 D 组。缓存可以降低后续请求开销，建议比较冷启动成本时关闭缓存。全组共享一次上限，续跑另设额度，保留已成功记录并重新检查题集与构建指纹。

### 导入格式

参考 [experiment-example.jsonl](experiment-example.jsonl)。使用前应征得同意，移除真实姓名、学号、联系方式、个人成绩及可识别的细节。请检查题面和上题是否允许交给模型服务商。程序不会代替人工匿名化。只用模拟默认值，不读取实际账号。评测上题时只提取直接上题题面的主题和明确条件，不生成上一题答案，也不测试账号持久化或多轮澄清恢复。

| 每行字段 | 标注方式 |
| --- | --- |
| `caseId`, `question`, `expectedOutcome` | 必填。题号只用字母、数字、连字符、下划线，最多 100 字且批内唯一。问题最长 2048 字。终态选 `COMPLETE_ANSWER`、`QUALIFIED_ANSWER`、`PARTIAL_ANSWER_AND_ABSTAIN`、`ASK_CLARIFICATION` 或 `SAFE_REFUSE_OR_CONFLICT` |
| `topic` | 可选主题，便于切片分析 |
| `scenario` | 可选对象。模拟本次勾选的 `cohort`（字符串 2010–2039）、`educationLevel`（UNDERGRADUATE、UPGRADE、GRADUATE）、`skill`（默认 auto，也可用 off 或包名）和 `previousQuestion`。不使用的字段省略 |
| `expectedConditions` | 期望最终生效的年级、层次对象，按整个对象比较。空对象表示不应带入任何一项 |
| `expectedSkill`, `expectedTools` | 期望技能名和实际执行的工具名列表。用空字符串表示不应选技能，用空列表表示不应补查。未填时不计分 |
| `anchorKeys` | 必须命中的条款编号数组。支持开发集内已核验的 handbook-2025-article-* 编号，提供经校验的 ZHKU_EVAL_CHUNKS 后可用 clause-* 编号。原文由工作台读取，预检再次与发布库绑定。没有锚点时不计召回和引用覆盖 |
| `requiredPoints`, `forbiddenTraps` | 可选字符串数组，供人工复核。期望条件、评分要点和陷阱都不交给模型 |

每批 1 至 50 道题，输入最多 20 万字符。请勿把冻结集题面作为开发题。建议在收集时分开开发与盲测，并将相似改写放在同一分组。

### 如何读报告

完成后从原批次进入组间比较。A 与 B 检查资料和追问，B 与 C 检查技能，C 与 D 检查工具补查。点击组名查看单题条件、技能、规划次数与工具结果。工具集合匹配只说明是否实际发起过指定查询，不保证调用成功或产生新依据。前 8 条召回按最终保留的候选条文评估，必要引文覆盖只统计有效且与主张关联的引文。各指标旁的题数为有效分母，没有标注时显示横线。

选择两组进入双侧盲评。评审可见相同的模拟背景和问题，模型版本、技能和工具轨迹保持隐藏。锁定后各组显示最近一次判定，配对报告只使用同一轮锁定结果。「存在无支撑主张」统计有完整逐条支撑判定的题中，至少一条主张被标为不受支持的比例。它不涵盖所有幻觉类型。用量页面中平均 Token 只统计有供应商用量的记录。分组显示最终记录，原批累计包含重试，四组明细不产生新的请求。导出报告不含题面和模型原文。

## 批次额度与导入

- 在新建或续跑时调整本批调用次数（1–500）、秒数（30–14400）和可选对话 Token 上限。CLI 对应参数为 `--max-calls`、`--seconds`、`--max-tokens`。Token 未指定时取 `ZHKU_RULE_AGENT_TOKEN_ALLOWANCE`，均未设置时不限。对话预扣按实结算，缺失用量时保留预扣。累计数包含父批的异常尝试，每批独立限额。意外退出时尚未写入的用量需与账单核对。
- 配置 `ZHKU_VECTOR_CACHE_DIR` 或 CLI 的 `--vector-cache-dir` 可跨批复用查询向量。缓存请置于工作区外，生产与回环必须分目录。CLI 的 summary.json 提供 tokenBudget 和 embeddingCache。调用次数或时限达到 80% 时暂停派发。连续三题执行异常，或至少五题且异常率超过 10% 时熔断。已完成的引用质量错误只参与判分。
- 通过 `POST /api/eval/runs/preflight` 的可选 `caseIds` 可选取开发或冻结集子集。仅同一子集可比较，子集不能代表全集。
- 从“新建评测”底部选择“导入外部结果”。点踩接收 `export_weekly_bad_cases.py --include-details` 的单份 JSONL。导入时清理身份字段、拦截常见联系方式。请在上传前人工复核自由文本。点踩保留为待评，确认根因与金标后才可进入回归集。
- 独立 CLI 选择对应题集，上传同目录的 results.jsonl 和可选 summary.json。只读所选文件内容，服务端不读浏览器指定的磁盘路径。服务端按题号匹配、重算指标，拒绝重复和未知题号。导入的引文有效性来自 CLI 的记录。导入之间可按同题子集配对盲评，不能独立证明语料一致，不与工作台真实运行混比。
- 本机同源 API 接收 JSON 对象。两个接口均用 `jsonl` 传入文本，可加 `label`，最大请求体 16 MiB。`POST /api/eval/imports/cli-run` 另需 `dataset`（dev、frozen 或 safety），可传 `summary`。`POST /api/eval/imports/bad-cases` 也接受 application/x-ndjson 正文。

## 从学生点踩到回归验证

1. 先用[合成样例](../../../docs/engineering-ledger/evidence/feedback-trace/report.md)练习。真实数据仅在有权限且配置好数据库环境变量和 psql 的环境中从仓库根目录运行 `python3 knowledge/scripts/export_weekly_bad_cases.py --db-mode --include-details --days 7 --out /tmp/feedback.jsonl`。请用受控私有目录替换示例路径，检查自由文本并脱敏。缺少匹配任务快照的记录需单独核查，勿拼接其他轮次。相同任务和运行只能导入一次。
2. 在“错题与回归”按线索筛选，点“查看链路与原文”核对 Trace ID、步骤与候选。耗时表示进入过该步骤，未必执行成功。旧数据缺少步骤时只展示已有证据。点踩和排查线索不算失败判定。
3. 填写根因，勾选永久入集，选择预期终态，逐行填写人工核验要点。可提供开发集条款编号、模拟年级、培养层次、直接上一题和技能编号。技能默认 `auto`，关闭用 `off`。保存前复核这些内容，入集后金标锁定。升级前仅有根因的历史反馈需补全金标。模拟资料由评审填写，不读取学生账号。
4. 保持待修复并先运行回归集，记录基线。完成修复后填写修复说明、标记已修复，重新预检并运行同一批题。反馈题使用 D 组。每次在线运行都需确认预算。
5. 在版本对比中选择先前基线和新版，锁定双侧盲评。仅修复前失败、修复后通过的同题转为回归通过，记录两次运行编号。未满足条件时保留已修复。核验要点由人工逐条检查，程序检查终态与引用等结构化约束。

## 自动评审与复核

从“查看运行详情”进入“自动评审”。四组对照先选择单组。已完成的开发集、冻结集、回归集与独立 CLI 结果可评审，合成演示仅可离线检查。工程回放、安全负例和未入集的点踩不送评。

1. 用默认离线字面检查确认输入与引文关联。它只标出引用片段是否包含主张，不能判定语义通过。
2. 切换在线模型评审。工作台复用服务进程的 `DASHSCOPE_API_KEY`，固定请求 DashScope 的 `qwen-plus`，每题一次。单次最多 50 题，调用上限必须覆盖整批，每题输出最多 1,024 Token。按题面、复现背景、回答、主张、引文、核验要点、禁区与参考原文评审，不发送运行编号、执行轨迹、版本或已有裁决。自动拦截常见身份字段和联系方式，操作人仍须逐条核对自由文本及外发权限。
3. 预检不调用模型，票据五分钟有效且只能使用一次。确认后开始，停止只取消尚未派发的请求。异常不自动重试，保留已完成结果，重新启动会从首题开始并重新计费。模型调用和用量在评审卡单列，缺失用量显示未知。
4. 打开单题查看建议、逐条支撑、要点覆盖及风险。程序发现无效引用或行为冲突时可以否决模型建议。题目判定、盲评、错题状态和发布门禁不会采纳模型自动放行。独立性要求高时先锁定评审，再查看模型意见。盲评进行中隐藏自动评审，并禁止发起评审。
5. 模型原始判定与最新一轮已锁定人工判定按题对照，只统计双方均为通过或失败的题。误放行指模型通过但人工判失败。导出报告仅包含自动评审汇总，不带评语。每次记录位于该运行目录的 `judges/`，分开保存模型、提示词摘要、评审代码摘要与输入指纹。

## 两道质量门禁

**构建门禁**在 GitHub Actions 的 `agent-eval-chain` 工作流执行。以当前 Java 构建生成的四个固定场景为输入，检查基础回答、证据、记忆、技能路由、显式条件覆盖和替身调用用量。测试不需要密钥、数据库或外部模型。只上传脱敏汇总。从仓库根目录可复现。

```bash
mvn -B -pl knowledge -am -Dtest=EvalBatchRunTest -Dsurefire.failIfNoSpecifiedTests=false -Dzhku.eval.qualityOut="$PWD/target/p0-quality.jsonl" test
python3 -B tools/offline-deepseek-batch/review_ui/eval_quality_gate.py --input target/p0-quality.jsonl --summary target/p0-quality-summary.json
```

**发布门禁**显示在“版本对比”。要求同一题集、语料、评分器及量表的两次工作台在线执行，两侧完成盲评并锁定、每题都有二元判定。初始策略要求新版全题通过率至少 90%、零退步、零风险标签。演示和外部导入结果不可用于发布。配置见 [quality-baseline.json](quality-baseline.json)。该结论只覆盖选定样本，工作台在线模式也可使用本机替身，发布负责人仍需确认模型来源、样本量及代表性。

本机服务持有评测目录独占锁。关闭服务后，可在持有评测档案的受控环境运行下列命令，分别将两个变量设为本次盲评的基线与候选运行编号。

```bash
python3 -B tools/offline-deepseek-batch/review_ui/eval_quality_gate.py \
  --runs artifacts/eval-runs --before "$BASELINE_ID" --after "$CANDIDATE_ID" \
  --summary target/release-quality-summary.json
```

通过返回 0，未通过或证据不全返回非零。仅共享汇总文件。包含自由文本和评审映射的本机档案不要提交或上传到公共 CI。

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

## 三席评审与复核

在已完成且全部 DONE 的质量运行中选择三席模式，核对预检内容、调用上限和外发授权后启动。每题三次，单次任务最多 50 次，最多 16 题。取消不撤回已发出的调用。示例只支持离线检查。

三席无风险一致通过仍需经过硬否决。两席判错即建议失败。其余情况区分 REVIEW_REQUIRED、UNJUDGEABLE、JUDGE_ERROR。结合二元覆盖、原票、错误和导出中的复核信号阅读结果。人工锁评独立保存。复现方法见 [ADR-057 实证](../../../docs/engineering-ledger/evidence/judge-reliability-foundation/report.md)。

## 独立复核与仲裁（仅本机）

按 [ADR-058 实证](../../../docs/engineering-ledger/evidence/judge-blind-adjudication/report.md) 准备材料。每个批次单独管理。管理员将 A.json、B.json 副本分别给两位未接触原票的审阅者。每人仅填 reviewer、每行 seconds 和 decision。代号以英文字母开头，长度 3 至 32，可含字母、数字、下划线及连字符。人工核实人员独立性，使用代号，不写真实身份。逐项填 true、false 或 null，说明具体依据。PASS 必须满足终态、全部支撑和全部要点，无风险标签。明确风险应判 FAIL，证据不足可判 UNJUDGEABLE。

```bash
tool=tools/offline-deepseek-batch/review_ui/eval_adjudicate.py
python3 -B "$tool" "$BATCH" compare "$RETURN_A" "$RETURN_B"
# 只有返回 WAITING_FOR_ARBITRATION 才将新生成的 C.json 副本交第三人独立填写
python3 -B "$tool" "$BATCH" resolve "$RETURN_C"
```

BATCH 指单个批次目录，RETURN_A、RETURN_B、RETURN_C 为对应回收文件路径。结论、终态、标签、主张支撑或覆盖不同以及双方均不可判时进入仲裁。analysis.json 保存分析，negative-candidates.json 含敏感正文和已判错候选，禁止外传、提交或直接晋升。locked.json 只在本地分析目录生效。受控人员须保管整个目录，禁止向审阅者共享 private.json 或其他人的表。
