# ZhkuAgent 学习指南：从这里开始

> 对齐基线：`main`（源码 `2fc19737`），已对齐 `23eef008`（ADR-017 测试分层与默认离线门禁）、`1393d202`（ADR-016 真实在线闭环）、`2fbbd37e`（`CampusCreditAgentService` 重构）与 `2fc19737`（CI 离线全门禁及回放 CSS 校验）。本目录只放学习文档，不改任何业务代码、配置、SQL、测试、Prompt 或阈值。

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

直接读 [05-interview-tradeoffs-and-deep-dive.md](./05-interview-tradeoffs-and-deep-dive.md)。遇到不懂的词，回本页查“术语小词典”。

| 文档 | 一句话说明 | 建议时间 |
|---|---|---|
| [01 全局地图](./01-global-map-and-pitfalls.md) | 6 个角色怎么接力；为什么配置错了宁可不开机 | 30 分钟 |
| [02 任务状态机](./02-task-state-machine-and-reliability.md) | 一个提问怎么“下单 → 抢单 → 交卷”；断电和取消怎么不出错 | 45 分钟 |
| [03 混合检索](./03-hybrid-retrieval-and-rerank.md) | 系统怎么找对条文；分数太低怎么拒答；年级打架怎么追问 | 45 分钟 |
| [04 生成与核验](./04-generation-verification-and-frontend.md) | 怎么不让 AI 编；前端怎么不误导学生 | 45 分钟 |
| [05 面试手册](./05-interview-tradeoffs-and-deep-dive.md) | 项目介绍稿、选型代价总表、5 组综合追问 | 45 分钟 |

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
| 5 | `0.75 / 0.30` vs `0.90 / 0.75 / 0.20` | 前者是“进门分数线”；后者是“判断年级规定是否打架的尺子” |
| 6 | `0.18`、`0.45` vs `0.75 / 0.30` | `0.18`、`0.45` 都是历史数字，当前默认是 `0.75 / 0.30` |
| 7 | `/v2/tasks` vs `/rule-check` | 前者是当前主接口，后者是第一代老接口 |

---

## 六、数字速查卡

把散落在各讲里的数字集中在这里。**这些数字都来自当前源码默认值。**

| 数字 | 含义 | 源码位置 |
|---|---|---|
| `8` / `16` | 同时干活 8 个，排队 16 个，合计 24 个名额 | `BoundedVirtualTaskExecutor` |
| `120s` | 抢单后的租约时长 | `RuleAgentHttpConfiguration`、`RuleAgentTaskStateRepository.ReliabilityConfig` |
| `15s` / `32` / `2` | 回收器每 15 秒扫一次，每批最多 32 条，最多重试 2 次 | 同上 |
| `110s` | 每一轮（run）的总时限 | `RuleAgentRunDeadline`、`DEFAULT_BUDGET.maxRunMillis` |
| `800ms` / `15min` | 前端轮询间隔 / 轮询最长时间 | `rule-task-workflow.js` |
| `450` | 一条校规超过 450 字才切成子块 | `StructuredRuleChunker.DEFAULT_MAX_CHILD_CHARS` |
| `32` → `8` | 两路各找 32 条，重排后留 8 条 | `HybridOnlinePipelineConfig` |
| `60` | RRF 公式里的常数 k | `PgHybridRuleRetriever.DEFAULT_RRF_K` |
| `0.25` | 词法相似度门槛 | `PgHybridRuleRetriever` |
| `5min` | 主重排模型出 403/404 后的冷却时间 | `DashScopeHttpRulePassageReranker.PRIMARY_COOLDOWN` |
| `0.75` / `0.30` | 第 1 名低于 0.75 整轮拒答；单条低于 0.30 剔除 | `HybridOnlinePipelineConfig` |
| `0.90` / `0.75` / `0.20` | 年级冲突检测的三把尺子 | `RuleVersionConflictDetector.DetectionPolicy.DEFAULT` |
| `8` / `4096` | 一段引文最少 8 个非空白字符、最多 4096 字符 | `DeterministicCitationVerifier` |
| `1` | 核验不过最多重写 1 次 | `HybridOnlinePipelineConfig` |
| `3` / `12` / `2` | 一张工单最多 3 次运行、12 次模型调用、2 轮追问 | `RuleAgentContract.DEFAULT_BUDGET` |
| `5` / `6` / `20s` | 一轮最多 5 次模型调用、6 个工具步骤，单次模型调用 20 秒 | `RuleAgentContract.DEFAULT_BUDGET` |

---

## 七、受保护红线（改代码前必看）

这些地方**不要随手改**，改了会破坏系统的安全承诺：

| 红线 | 当前值 | 乱改的后果 |
|---|---|---|
| 重排门控 | `0.75 / 0.30`（只有 `0.30` 可以设成 `0` 关闭） | `0.30` 调高会误删有用条文（Q24 有一条只得 `0.3234`）；`0.75` 调低会放垃圾问题进 AI |
| 年级冲突策略 | 窗口 5、领跑前 2 名、`0.90 / 0.75 / 0.20`、主题重合度 `≥ 0.35` | 放宽会动不动追问年级；收紧会漏掉真冲突 |
| 前后端合同 | `schemaVersion = 3`，前端逐字段校验 | 后端多一个或少一个字段，前端整包拒收 |
| 预算上限 | 见上方数字速查卡 | 前端也校验其中几项，只改一边会出错 |
| Prompt 与引用协议 | 三态 JSON + `spanIds`，`temperature = 0.0` | 未经真实在线验证，不能往生产 Prompt 加实验指令 |
| 切片规则 | 按“条”切，超过 450 字才拆，但书必须粘住 | 改成定长切分，实测但书完整率变成 `0.0000` |
| 开机自检 | 必须显式写 `SIMULATED` 或 `ONLINE`，只连本机专用库，禁用端口 `54329` | 静默回退会把模拟数据当真实答案给学生 |
| 慢操作不进事务 | 向量、重排、AI 调用都不能在数据库事务里做 | 只有约 10 个数据库连接，几秒就会被占光 |
| 全量测试 | `ADR-017` 默认离线门禁：`mvn -B -pl knowledge -am test` 由 Maven Profile（`!test` 激活）配置 Surefire 自动排除 5 类外部依赖标签（`tempdb / online / external-asset / manual-host / windows-only`），当前基线跑 `agent-runtime` `42` + `knowledge` `1,712` = `1,754` 项离线测试（0 失败 / 0 错误 / 0 跳过） | 用 `-Dtest=...` 或 `-Ptest-all` 绕过默认排除，把需要临时库、在线模型或人工宿主的用例当成门禁，得到的“全绿”不可信 |

CI（`.github/workflows/agent-eval-chain.yml`）的 `trial-contracts` 任务就是跑这条默认离线门禁，并串联三道离线校验：

- `verify_core_regression.py`：25 个核心类 / 346 项测试 / 21 条固定要求，防止只挑少数类跑出的假绿。
- `verify_offline_gate.py`：执行量下限 `agent-runtime` `42` / `knowledge` `1,700`，报告缺失或数量不足都阻断。
- `verify_replay_css.py`：学生包与回放包双入口隔离，回放 CSS 固定 `6,685` 字节。

CI 刻意不配置数据库、模型或浏览器凭证，只验证离线契约与构建产物。另需注意：`-Dtest=...` 会让测试选择完全落到显式选择器上，`-Ptest-all` 也会覆盖默认排除列表，所以没有外部环境时不要拿未分层的 `-Ptest-all` 当回归门禁；真实 PG16（`-Ptest-tempdb`）、在线、外置资产、人工宿主与 `windows-only` 单层须在各自显式 Profile 和隔离环境（一次性库、环境变量密钥、已审核原件、真实宿主）下运行，而叠加多项外部依赖的 `SubmissionNginxHttpTest` 与 `SubmissionBrowserSupplementTest` 刻意排除在单层 Profile 之外，须备齐前置条件后用显式 `-Dtest=...` 运行。

---

## 八、和早期指南不一样的地方

如果你手里有基于 `feat/multi-instance-lease-and-cancel` 写的旧笔记，以下几点以当前 `main` 为准：

1. **AI 不再自己抄原文，并已完成真实在线对照**。旧版让 AI 输出 `citations[{passage_id, clause_no, quote}]`；现在 AI 只输出 `spanIds`，原文由服务端回填（`ADR-016`）。该 ADR 已于 `1393d202` 用真实 DashScope + 一次性 PG16.15 成对评测关闭：阶段一 `spanIds` 回填在线通过（Q14 三次配对首次通过 `1/3 → 3/3`、重写 `2 → 0`、五对总 Token `21,800 → 13,949`、生成 `84,708 → 27,259 ms`）；阶段二的适用性 Prompt 约束在 9 对 Q15/Q24 上判定 **`NO-GO`**，只保留为诊断实验，生产仍用阶段一方案。
2. **ADR 编号**：`ADR-014` 是 110 秒时限，`ADR-015` 是多实例租约与取消，`ADR-016` 是句子编号回填（含上述真实在线对照），`ADR-017`（`23eef008`）确立了测试分层与默认离线门禁（当时实测 `42 + 1,711`）；随 `1393d202` 新增 1 项离线测试后当前为 `42 + 1,712 = 1,754`，`2fc19737` 再把离线门禁与回放 CSS 的 `6,685` 字节边界接入 CI。
3. **新增 110 秒时限**：`RuleAgentRunDeadline` 管住整轮总时长，连 HTTP 响应体的读取时间也算在内。
4. **数据库连接池统一**：三个受控配置统一用 `HikariDataSource`，主池 `8 + 2` 个连接。
5. **超时撞上取消**：超时和学生取消同时发生时，以“取消”为准，最终是 `STOPPED / CANCELLED`。
