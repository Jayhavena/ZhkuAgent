# ZhkuAgent 学习指南：从这里开始

> 对齐基线：**`ADR-001`～`056`（共 `55` 份有效 ADR**，跳过预分配未使用的 `ADR-045`；Flyway 主迁移 `V1`–`V35` 共 `31` 个 SQL，另 `rulecheck-identity-migration` `V1`–`V3` 共 `3` 个；**6 个技能包**，`82/82` 路由用例；注册表 **`7` 集 `0` 违规、`57/57` 部规章覆盖**，`cal64` 已 `64/64` 单人锁评）。本目录只放学习文档，不改任何业务代码、配置、SQL、测试、Prompt 或阈值。  
> 配套交付：[双版简历与 4 个现场演示剧本](../preparation/t08/resumes-and-demo-scripts.md) · [可追溯口径账本](../preparation/t08/claims-ledger.md) · [ADR 与实证总账](../engineering-ledger/INDEX.md) · [锁评审计记录](../../tools/offline-deepseek-batch/review_ui/owner-review-lock-v1.json)。

---

## 一、先用一句话认识这个项目

**ZhkuAgent 是一个“查校规的 AI 窗口”。它最核心的规矩是：宁可说“没查到，请问教务处”，也绝不编一个字。**

整套系统都在为这句话服务：

| 系统要防的事 | 系统怎么防 | 在第几讲 |
|---|---|---|
| AI 算得慢，把数据库拖死 | 数据库只做几毫秒的“记账”，慢活全放到数据库外面做 | 第 2 讲 |
| 服务器断电、学生中途取消，状态乱掉 | 每次写库都对“暗号”，对不上就不准写 | 第 2 讲 |
| 找错条文、漏掉“但……除外” | 按“条”切书，两种方式一起找，再请裁判打分 | 第 3 讲 |
| 不同年级的规定串台 | 没说年级又发现规定打架时，先问学生是哪一级 | 第 3 讲 |
| AI 编条款号、编原文 | AI 只能“选编号”，原文由程序填，再用程序逐字检查 | 第 4 讲 |
| 旧结论在页面上误导学生 | 每次刷新都重新核对原文是否还有效 | 第 4 讲 |

---

## 二、三种读法，按你现在的状态选

### 读法 A：只有 15 分钟（比如在手机上）

1. 读完本页的“一张图”和“术语小词典”。
2. 打开任意一讲，只看开头的 **“30 秒速览”** 和结尾的 **“3 句人话总结”**。

### 读法 B：系统学习（建议 1 周，每天 1 讲）

按 01 → 02 → 03 → 04 → 05 顺序读。每讲只读到“架构选型对比”为止，**面试题先跳过**。读完做文末的“闭卷自测”，答不上来再回头看。

### 读法 C：面试前突击

直接读 [05-interview-tradeoffs-and-deep-dive.md](./05-interview-tradeoffs-and-deep-dive.md) 与 [双版简历及 4 个现场演示剧本](../preparation/t08/resumes-and-demo-scripts.md)。遇到不懂的词，回本页查“术语小词典”；查量化数字回 [口径账本](../preparation/t08/claims-ledger.md)。

| 文档 | 一句话说明 | 建议时间 |
|---|---|---|
| [01 全局地图](./01-global-map-and-pitfalls.md) | 6 个角色怎么接力；为什么配置错了宁可不开机 | 30 分钟 |
| [02 任务状态机](./02-task-state-machine-and-reliability.md) | 一个提问怎么“下单 → 抢单 → 交卷”；断电和取消怎么不出错 | 45 分钟 |
| [03 混合检索](./03-hybrid-retrieval-and-rerank.md) | 系统怎么找对条文；分数太低怎么拒答；年级打架怎么追问 | 45 分钟 |
| [04 生成与核验](./04-generation-verification-and-frontend.md) | 怎么不让 AI 编；前端怎么不误导学生 | 45 分钟 |
| [05 面试手册](./05-interview-tradeoffs-and-deep-dive.md) | 数据飞轮 2.0 介绍稿、选型代价总表、`ADR-018`～`055` 闭环复盘与追问剧本 | 45 分钟 |
| [双版简历与演示剧本](../preparation/t08/resumes-and-demo-scripts.md) | AI Agent / Java 后端双版 STAR 简历、数字溯源表与 4 个 3 分钟现场演示剧本 | 25 分钟 |
| [可追溯口径账本](../preparation/t08/claims-ledger.md) | 所有对外量化数字的分母、比较对象、来源行号与诚实短板 | 随查随用 |

> 每讲的结构都一样：**30 秒速览 → 故事线 → 线上惨案 → 选型对比 → 面试追问（答案默认折叠）→ 总结与源码清单 → 闭卷自测**。读累了随时停在“选型对比”之前，前半部分已经够你理解系统。

---

## 三、一张图看懂全局

先看简化版，只记住 5 个框：

```mermaid
flowchart TD
    A["① 学生网页<br/>提问、看答案、点原文"] -->|"提交问题"| B["② 门卫<br/>查登录、查大小、开机自检"]
    B --> C["③ 调度中心<br/>记账、排队、抢单、交卷"]
    C -->|"在数据库外面做慢活"| D["④ 查证流水线<br/>找条文 → 打分门控 → AI 起草 → 程序核验"]
    D -->|"结果交回"| C
    C -->|"前端轮询拿结果"| A
    E[("PostgreSQL 16<br/>任务账本 + 校规库")] --- C
    E --- D
```

需要对照源码时，再看详细版：

```text
① 学生网页（Vue 3）
   RuleCheckView.vue            页面
   rule-task-workflow.js        提交、轮询、断网恢复
   rule-agent-contract.js       逐字段检查后端结果（schemaVersion=3）

② 门卫
   RuleAgentTaskController      HTTP 入口 /api/zhku/controlled-preview/v2/tasks
   RuleAgentRequestLimitFilter  请求体上限 64KiB
   RuleAgentControlledLaunchConfiguration 等   开机自检（Fail-Closed）

③ 调度中心
   RuleAgentTaskStore           总调度
   JdbcRuleAgentTaskStateRepository   所有写库 SQL（短事务）
   BoundedVirtualTaskExecutor   虚拟线程 + 8 个干活名额 + 16 个排队名额
   RuleAgentRunDeadline         每轮最多 110 秒
   RuleAgentLeaseReaper         每 15 秒回收超时的单子

④ 查证流水线 HybridOnlineRuleAgentPipeline
   PgHybridRuleRetriever        向量 + 关键词两路找条文
   DashScopeHttpRulePassageReranker   打分裁判（可降级）
   RuleVersionConflictDetector  年级打架检测
   PassageSpanIndexer           给原文句子编号 P1-S1
   DashScopeHttpRuleChatClient  AI 起草（qwen-plus）
   DeterministicCitationVerifier 程序逐字核验

公共底座：agent-runtime/（AgentRunContext、AgentRunState）
```

> **初学先别进的门**：`agent/`（通用工具 Agent 实验室，和 `knowledge` 没有编译依赖）、`knowledge/.../rag/`（早期普通问答）、`/rule-check`（第一代老接口）、`RuleAgentRunner`（`pipeline-mode=legacy` 的备用老产线）。

---

## 四、术语小词典（看不懂就回来查）

每个词只给一句人话。详细解释在括号里标的那一讲。

| 术语 | 一句人话 | 详见 |
|---|---|---|
| Fail-Closed（失败即关门） | 拿不准就拒绝，而不是“先凑合着用” | 第 1 讲 |
| 事务 | 一组数据库操作，要么全成功，要么全撤销 | 第 2 讲 |
| 短事务 A / B | A = 抢单时记一笔，B = 交卷时记一笔，每次只占数据库几毫秒 | 第 2 讲 |
| `REQUIRES_NEW` | 不管外面在干什么，单独开一个新事务，办完立刻关 | 第 2 讲 |
| CAS / 乐观锁 | 改数据前先对暗号（“现在还是第 3 版吗？”），对上才改 | 第 2 讲 |
| `version` | 数据库内部的暗号，每次改这一行就 +1，学生看不到 | 第 2 讲 |
| `run_id` | “这一次干活”的工号，重跑就换新工号 | 第 2 讲 |
| `snapshot_version` | 给学生看的“第几版结果”，后台重试不会变 | 第 2 讲 |
| 租约（Lease） | 抢到单子时签的“120 秒内交卷”承诺，过期别人可以收回 | 第 2 讲 |
| `FOR UPDATE SKIP LOCKED` | 多台机器一起清理过期单子，被别人锁住的那行直接跳过 | 第 2 讲 |
| 幂等 | 同一个请求发两次，效果和发一次一样 | 第 2 讲 |
| 虚拟线程 | Java 21 的轻量线程，等网络时几乎不占资源 | 第 2 讲 |
| 信号量（Semaphore） | 一叠号牌，拿到号牌才能进门，用完归还 | 第 2 讲 |
| 父子切片 | 一整条校规是“父”，太长才切成几个“子”，但“但书”不准切走 | 第 3 讲 |
| 但书 | 条文里“但……除外”这类会反转结论的句子 | 第 3 讲 |
| 向量检索 | 按“意思像不像”找 | 第 3 讲 |
| 词法检索 | 按“字面、条款号对不对得上”找 | 第 3 讲 |
| HNSW | 向量索引，像一张“相似卡片互相连线”的地图 | 第 3 讲 |
| `hnsw.iterative_scan` | 过滤掉太多时，让索引继续往下找，别提前收工 | 第 3 讲 |
| RRF | 只按名次合并两份排行榜，不比原始分数 | 第 3 讲 |
| 重排（Rerank） | 请一个更懂语义的模型给候选条文重新打 0~1 分 | 第 3 讲 |
| 门控 | 分数线：不够线就不让进下一步 | 第 3 讲 |
| 三态 JSON | AI 只能回三种之一：能答 / 拒答 / 需要追问 | 第 4 讲 |
| `spanIds` | AI 只填句子编号（如 `P1-S2`），不自己抄原文 | 第 4 讲 |
| 确定性核验 | 用普通 Java 代码逐字检查，不用 AI 检查 AI | 第 4 讲 |
| Fail-Safe | 核验不过时，不给结论，只把原文摆出来让学生自己看 | 第 4 讲 |

---

## 五、7 组最容易搞混的概念

| # | 容易混的两个 | 一句话区分 |
|---|---|---|
| 1 | `RuleAgentRunner` vs `HybridOnlineRuleAgentPipeline` | 前者是备用老产线（`pipeline-mode=legacy`），后者是默认主产线 |
| 2 | `knowledge/rag` vs `knowledge/ruleagent` | `rag` 是普通问答；`ruleagent` 才是带工单、核验、严格合同的查证主线 |
| 3 | `TaskStatus`（5 态）vs `AgentRunState`（7 态） | 前者是“整张工单的结果”，后者是“这一次干活的结果” |
| 4 | `version` vs `snapshot_version` | 前者是数据库内部暗号；后者是给学生看的版本号 |
| 5 | `0.75 / [0.65,0.75)+>=0.60` vs `0.90 / 0.75 / 0.20` | 前者是“重排进门与灰区佐证分数线”（另含 `0.30` 绝对下限与 `0.39` 动态相对截尾）；后者是“判断年级规定是否打架的尺子” |
| 6 | `0.18`、`0.45`、纯 `0.75 / 0.30` | `0.18`、`0.45` 是早期历史值；纯单标量 `0.75 / 0.30` 已被 `ADR-027`（`0.39` 动态相对截尾）与 `ADR-043`（灰区双条款佐证）演进升级 |
| 7 | `/v2/tasks` vs `/rule-check` | 前者是当前主接口，后者是第一代老接口 |

---

## 六、数字速查卡

把散落在各讲里的数字集中在这里。**这些数字都来自当前源码默认值或 `1febd7e` 离线实测。**

| 数字 | 含义 | 源码位置 |
|---|---|---|
| `8` / `16` | 同时干活 8 个，排队 16 个，合计 24 个名额 | `BoundedVirtualTaskExecutor` |
| `120s` | 抢单后的租约时长 | `RuleAgentHttpConfiguration` |
| `15s` / `32` / `2` | 回收器每 15 秒扫一次，每批最多 32 条，最多重试 2 次 | `RuleAgentHttpConfiguration` / `ReliabilityConfig` |
| `110s` | 每一轮（run）的总时限 | `RuleAgentRunDeadline`、`DEFAULT_BUDGET.maxRunMillis` |
| `800ms` / `15min` | 前端轮询间隔 / 轮询最长时间 | `rule-task-workflow.js` |
| `450` | 一条校规超过 450 字才切成子块 | `StructuredRuleChunker.DEFAULT_MAX_CHILD_CHARS` |
| `32` → `8` | 两路各找 32 条，重排后留 8 条 | `HybridOnlinePipelineConfig` |
| `60` | RRF 公式里的常数 k | `PgHybridRuleRetriever.DEFAULT_RRF_K` |
| `0.25` | 词法相似度门槛 | `PgHybridRuleRetriever` |
| `5min` | 主重排模型出 403/404 后的冷却时间 | `DashScopeHttpRulePassageReranker.PRIMARY_COOLDOWN` |
| `0.75` / `0.65` / `0.60` | `>=0.75` 直接放行；`[0.65, 0.75)` 灰区须存在独立第二条款 `>=0.60` 佐证才放行 | `HybridOnlinePipelineConfig`（`ADR-043`） |
| `0.30` / `0.39` / `0.50` | 单条绝对下限 `0.30`；动态相对截尾系数 `0.39`；RRF 退回地板 `0.50`（上限 `8`） | `HybridOnlinePipelineConfig`（`ADR-027`） |
| `12,000` / `1,500` | `PromptTokenBudget` 总提示词上限 `12,000` / 预留输出 `1,500` | `HybridOnlinePipelineConfig` / `PromptTokenBudget` |
| `0.90` / `0.75` / `0.20` / `0.35` | 年级冲突检测的领跑比、双强门槛与主题重合度 | `RuleVersionConflictDetector.DetectionPolicy.DEFAULT` |
| `LIMIT 256` | PG16 受控交叉引用同版本父条款拉取上限（防 50 部规章截断） | `RuleAgentOnlineSupport`（`ADR-044`） |
| `6` / `82` | 6 个校园技能包，收尾后路由单测 `82/82` | `knowledge/src/main/resources/skills/`（`ADR-047/048`） |
| `8` / `4096` | 一段引文最少 8 个非空白字符、最多 4096 字符 | `DeterministicCitationVerifier` |
| `1` | 核验不过最多重写 1 次 | `HybridOnlinePipelineConfig` |
| `3` / `12` / `2` | 一张工单最多 3 次运行、12 次模型调用、2 轮追问 | `RuleAgentContract.DEFAULT_BUDGET` |
| `5` / `6` / `20s` | 一轮最多 5 次模型调用、6 个工具步骤，单次模型调用 20 秒 | `RuleAgentContract.DEFAULT_BUDGET` |

---

## 七、受保护红线（改代码前必看）

这些地方**不要随手改**，改了会破坏系统的安全承诺：

| 红线 | 当前值 | 乱改的后果 |
|---|---|---|
| 重排门控与动态截尾 | `0.75` 主线 + `[0.65, 0.75)` 灰区需独立第二条款 `>=0.60`；单条下限 `0.30`；动态相对截尾 `0.39`；RRF 地板 `0.50` / 上限 `8`（`ADR-027/043`） | 随意放宽会放进库外负例（`ADR-043` 中直降 `0.65` 漏放 `Q10/12/13`）；调高 `0.30` 会误删低分但书与重修流程条文 |
| 年级冲突策略 | 窗口 5、领跑前 2 名、`0.90 / 0.75 / 0.20`、主题重合度 `≥ 0.35` | 放宽会动不动追问年级；收紧会漏掉真冲突 |
| 前后端合同 | `schemaVersion = 3`，前端逐字段校验 | 后端多一个或少一个字段，前端整包拒收 |
| 预算上限 | 见上方数字速查卡（含 `PromptTokenBudget 12,000 / 1,500`） | 前端也校验其中几项，只改一边会出错 |
| Prompt 与引用协议 | 三态 JSON + `spanIds` + XML 数据围栏，`temperature = 0.0` | 未经真实在线验证，不能往生产 Prompt 加实验指令 |
| 切片规则 | 按“条”切，超过 450 字才拆，但书必须粘住；表格走 `V32` 双视图 | 改成定长切分，实测但书完整率变成 `0.0000` |
| 开机自检 | 必须显式写 `SIMULATED` 或 `ONLINE`，只连本机专用库，禁用端口 `54329` | 静默回退会把模拟数据当真实答案给学生 |
| 慢操作不进事务 | 向量、重排、AI 调用都不能在数据库事务里做 | 只有约 10 个数据库连接，几秒就会被占光 |
| 全量测试 | `ADR-017` 默认离线门禁：`mvn -B -pl knowledge -am clean test` 由 Maven Profile（`!test` 激活）排除 5 类外部依赖标签，当前 `1febd7e` 实测 `agent-runtime 42 + knowledge 2,103 = 2,145` 项离线测试（`0` 失败 / `0` 错误 / `0` 跳过） | 用 `-Dtest=...` 或 `-Ptest-all` 绕过默认排除，把需要临时库、在线模型或人工宿主的用例当成门禁，得到的“全绿”不可信 |

CI（`.github/workflows/agent-eval-chain.yml`）的 `trial-contracts` 任务跑这条默认离线门禁，并串联离线校验（括号内为 `1febd7e` 实测值）：

- `verify_core_regression.py`：`350` 项核心回归测试、`21` 条固定标准（`ADR-017` 初始为 `346/21`）。
- `verify_offline_gate.py`：执行量下限脚本参数为 `agent-runtime 42 / knowledge 1,700`；`1febd7e` 实测为 `42 + 2,103 = 2,145`。
- `eval_quality_gate.py`：`4/4` 离线夹具通过（`failures={}`、`onlineCalls=0`）。
- `verify_slice_eval_gate.py` & `validate_cases.py`：`violations=[]`。
- `eval_registry.py`（`ADR-054` 接入 PR CI）：`7` 集 `0` 违规、`57/57 (100%)` 规章覆盖、`287` 唯一切片。
- Python 单测：`knowledge/scripts/tests` `237/237` + `tools/offline-deepseek-batch/tests`（`1febd7e` `54/54` → **`ADR-055` `68/68`**）。
- `verify_repo_guardrails.py`：`1febd7e` 检查 `7,505` 个文件 `0` 违规（最新值随每次提交复检）。
- `verify_replay_css.py`：学生包与回放包双入口隔离，回放 CSS 固定 `6,685` 字节（P3 起未改前端，基线 `9597918` 实测前端 `271/271`）。

CI 刻意不配置数据库、模型或浏览器凭证，只验证离线契约与构建产物。真实 PG16（`-Ptest-tempdb`）、在线、外置资产、人工宿主与 `windows-only` 单层须在各自显式 Profile 和隔离环境下运行；另有解耦的 [`nightly-eval-matrix.yml`](../../.github/workflows/nightly-eval-matrix.yml)（已接 `--registry` 同桶联动）。

---

## 八、新增架构主线索引（`ADR-018`～`055`）

`01`～`04` 讲重点拆解了早期底座（`ADR-001`～`017`）；`ADR-018`～`055`（跳过 `ADR-045`）新增的架构主线索引如下，完整实证数字见 [INDEX.md](../engineering-ledger/INDEX.md) 与 [口径账本](../preparation/t08/claims-ledger.md)：

| 演进主线 | ADR 范围 | 关键迁移 / 核心类 | 一句话亮点与诚实状态 |
| --- | --- | --- | --- |
| **孤儿补捞、资格约束与原子名额锁** | `ADR-018`～`020` | `V28`、`V29` `rule_agent_capacity_lock`、`atomicCapacityLockEnabled` | 普通 `QUEUED` 孤儿补捞；14 类资格发布约束与弱澄清降级；`V29` 顺序行锁把全局/主体超发 `8/8 → 0/8`（`p50=15ms`） |
| **外调额度、证据打包与 SSE 反脏写** | `ADR-021`～`023` | `RuleAgentProviderCallBudget`、`ConversationRunGuard` | 429 消融 `72 → 6` HTTP；跨章补检索 `0/5 → 5/5`；SSE 心跳与线程级反脏写栅栏 `dirty_db_writes=0` |
| **增量向量翻牌、学术词法与并发检索** | `ADR-024`～`026` | `V30` `INDEXING`、`EmbeddingTextFormatter`、`AcademicLexicalTokenizer`、`V31` `ttft_ms` | 未变语料重跑 `embed()=0`、3 改 1 仅算 1；保护小数/条款号词元；虚拟线程双路并行检索与 TTFT 审计 |
| **动态截尾、预算账本、XML 围栏与表格双视图** | `ADR-027`～`028` | `PromptTokenBudget`、`V32` `TABLE` 双视图 | 动态相对截尾 `0.39`、`12,000`/`1,500` 预算、`51,891 → 39,287` 字符；表格保留表头/脚注与按行 UTF-16 引文 |
| **分层评测、反馈表、防呆加固与工作台** | `ADR-029`～`032` | `V33` `answer_feedback_events`、`V34` 配额表、ArchUnit | `402` 5m 冷却（`5 → 1` HTTP）、Token 预扣、ArchUnit `7/7`、本机评测工作台（`1,281` 条语料预检通过） |
| **跨轮记忆、6 技能包、受控补查与四层评测** | `ADR-033`～`038` | `V35` `student_memory`、`StudentSkills`、`SkillToolLoop`、`RuleAgentEvalBatchCli` | 显式设置记忆、直接上题声明、技能按需加载、同批拉丁方四组对照与双侧盲评框架 |
| **真实百炼提示词对齐与灰区重排门控** | `ADR-039`～`043` | `evaluateLowRerankGate`、`HybridOnlinePipelineConfig` | `dev20` 报错 `1 → 0`、`TOOL-01` `3/3` 恢复、`SKL-02` 误追问 `4/4 → 0/4`、早停降 Token `45.1%`；`0.75/[0.65,0.75)+>=0.60` 灰区救回 `TOOL-02` 且 `9/9` 负例秒拒 |
| **受控 `ref-k` 翻页（P4）** | `ADR-044` | `CrossReferenceCatalog`、`RuleAgentOnlineSupport` (`LIMIT 256`) | **诚实不利结论**：`108` 次消融中 `H1` 不成立（首轮已捞回 `24/24`，`ADDED=0`、净胜 `0 < 2`、chat Token `+14.4%`）；护栏 `0/294` 无效引文、库外 `0` 额外调用 |
| **非受控槽位对齐（P5b）与 6 技能耦合路由（P6）** | `ADR-046`～`047` | `StudentSkills`、`StudentCheckProjection` | `ADR-045` 因 `ADR-042` 已解决故跳过；`SKL-01` `0/3 → 9/9`；`6` 个技能包耦合消解路由 `35/80 → 80/80`（收尾后 **`82/82`**） |
| **30 题独立盲测与 5 题错题回归闭环（P8/T7）** | `ADR-048` | `eval_judge.py`、`offline_llm_judge.py`、`export_weekly_bad_cases.py` | `360` 次盲测全臂 `invalidCitations=0`、`C` 组综合最优（`judge_PASS 50.00%`）、`D vs A SUPPORTED` `p=0.0490`；5 题回归 `DONE 25 → 50`、`BLD-ADV-04 0 → 12`（诚实记录 `grade_PASS 13.33%–14.44%`、`MISSING_EXCEPTION 36–37`、`D` 对抗 `1/12`、`BLD-SKL-06 DONE 12 → 8`） |
| **五步漏斗 UI（T6）与裁判先排雷校准（T5）** | `ADR-049`～`052` | `FUNNEL_STEPS`、`PROMPT_V2/V3`、`hard_veto()` | P8 回放 `0` 未归因异常；`v2-dev (20) + p0_6_r2 (48)` 真题实测；`PROMPT_V3` 把真实拒收 **`22/62 (35.5%) → 1/62 (1.6%)`**；`64` 条校准集唯一 ID 修复 |
| **三家族 `PoLL`、统计引擎、`57/57` 扩题与注册表** | `ADR-053`～`054` | `eval_stats.py`、`eval_registry.py`、`dataset-registry.json` | 固定 `qwen-plus-2025-12-01` + `kimi-k2.5` + `deepseek-v4.1-flash-1214`（`64/64`、`κ=0.811`、`0/16` 误杀）；`semanticVerdict` 消 `109/115 (94.8%)` 假阴性；`weak-buckets 40×4` `citationValidity=100%`（复现 `Arm D ADDED=0`、`MDE≈±24.2pp`）；**`57/57` 规章覆盖**（`151` 候选待人工抽检） |
| **双回流飞轮与 PG16 原子翻牌演练** | `ADR-055` | `eval_flywheel.py` (`KNOWLEDGE_GAP_OR_STALE`、`--registry`) | 合成演练通知 `COEXIST_BY_COHORT` 入库（`1,281→1,282`、`superseded=0`）：`DL-GAP-2025.C` 拒答转答对、`DL-PEER-2024.C` 零泄露、`OOS`/`EL` 零回归；飞轮三分流 `knowledge_base` 并自动挂接同桶回归题（注：仍待 `owner-review-bundle-v1.md` 集中人工锁评） |

---

## 九、和早期指南不一样的地方（历史保留）

如果你手里有基于 `feat/multi-instance-lease-and-cancel` 写的旧笔记，以下几点以当前 **`ADR-055`** 为准：

1. **AI 不再自己抄原文，并已完成真实在线对照**：AI 只输出 `spanIds`，原文由服务端回填（`ADR-016`）；阶段二适用性 Prompt 在 9 对 Q15/Q24 上判 `NO-GO`，生产仍用阶段一方案。
2. **ADR 编号延续**：`ADR-014`～`017` 为早期底座，后续 `ADR-018`～`055`（共 **`54`** 份有效 ADR，跳过 `ADR-045`）见上表。
3. **新增 110 秒时限与统一连接池**：`RuleAgentRunDeadline` 管住整轮总时长（含 HTTP 响应体读取）；三个受控配置统一 `HikariDataSource`（主池 `8 + 2`）。
4. **超时撞上取消**：以“取消”为准，终态为 `STOPPED / CANCELLED`。
5. **重排门控与飞轮状态**：不再是旧的纯 `0.75 / 0.30`，现为 `0.75` 主线 + `[0.65, 0.75)` 灰区独立第二条款 `>= 0.60`（`ADR-043`）加 `0.39` 动态相对截尾（`ADR-027`）；**`T6` 五步漏斗（`ADR-049`）、`T5` 工具链与三家族 `PoLL`（`ADR-050/052/053`）、`57/57` 注册表（`ADR-054`）与双回流飞轮（`ADR-055`）均已落地**，当前待收尾的人工项集中在 [`owner-review-bundle-v1.md`](../../tools/offline-deepseek-batch/review_ui/owner-review-bundle-v1.md)（`56/64` 校准样本锁评 + `151` 候选扩题抽检）。
