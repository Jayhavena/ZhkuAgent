# 第 1 讲：全局地图与“避坑扫盲”

> **对应基线**：`main` 分支（`d65ca06e`）。本讲先不急着抠某一行 SQL 或正则表达式，咱们先在白板上把整栋大楼的房间、门口保安和绝不能混叫的代号一次认全。

---

## 一、【大白话故事线】从一条学生提问看清 6 个核心角色

想象学校在教务大厅开了一间**“24 小时校规权威查证窗口”**。规矩就一条：**宁可查不到、客客气气请学生去问教务员，也绝不允许窗口工作人员为了凑答案瞎编半个数字。**

今天，一名 2023 级同学打开网页，在输入框里敲下一句话，点下提交：
> **“我是 2023 级学生，挂科两门还能拿到学位证吗？”**

这一问敲下去，大楼里真正干活的其实只有 **6 个核心角色**，剩下的都是后台仓管或者隔壁车间。咱们顺着问题走一圈：

### 1. 服务台窗口（学生端 `agent/frontend`）
学生看到的聊天框、转圈进度条、澄清按钮、右侧原文高亮面板，都归服务台窗口管（核心文件：[RuleCheckView.vue](../../agent/frontend/src/views/RuleCheckView.vue)、[rule-task-workflow.js](../../agent/frontend/src/state/rule-task-workflow.js)）。  
这个窗口有个特别执拗的质检员（[rule-agent-contract.js](../../agent/frontend/src/api/rule-agent-contract.js)）：后台递过来的结果单，必须严格符合 **3 号标准表格**（`RuleAgentContract.SCHEMA_VERSION = 3`），多一个字段、少一个字段、字符串里夹了半个乱码字符（孤立 UTF-16 代理对），当场拒收报错，绝不稀里糊涂端上桌给学生看。

### 2. 铁面门卫与开机安检（HTTP 入口与启动期 Fail-Closed）
学生点提交，请求发到 `/api/zhku/controlled-preview/v2/tasks`（控制器：[RuleAgentTaskController.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/web/RuleAgentTaskController.java)）。门口保安要查四件事：有没有登录、是不是学生角色（`TrustedActor.Role.USER`）、浏览器会话跟这个操作者是不是同一人（`Owner(actorId, sessionNonce)`）、请求体是不是规范 JSON 且没超 64KiB（[RuleAgentRequestLimitFilter.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/web/RuleAgentRequestLimitFilter.java)）。

更狠的是大楼**每天早上开门营业前的“闭门安检”**——也就是文档里反复提到的**启动期 Fail-Closed（失败即闭门）**（[RuleAgentControlledLaunchConfiguration.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/web/RuleAgentControlledLaunchConfiguration.java)、[RuleAgentOnlineHttpConfiguration.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/web/RuleAgentOnlineHttpConfiguration.java)、[RuleCheckPreviewConfiguration.java](../../knowledge/src/main/java/com/zhku/knowledge/rulecheck/web/RuleCheckPreviewConfiguration.java)）：
- 营业模式（`zhku.rule-agent-launch.executor`）必须在开机参数里白纸黑字写清楚是 **`SIMULATED`（模拟演练）** 还是 **`ONLINE`（真人真库真模型）**，没写或者写错字母，系统直接拒绝启动。
- **绝不允许“假冒真”**：模拟演练和在线模式互斥，万一同时打开，或者配置成了 `ONLINE` 却没配好在线工厂、没连上数据源，系统直接启动崩溃，绝不像某些老系统那样“哎呀在线配漏了，那我自动退回模拟演示模式凑合营业吧”。
- **绝不碰错数据库**：受控查证的数据库配置由 `Reviewed2025ControlledCatalogue.requireIsolatedDataSource` 校验真实 `HikariDataSource` 目标地址——只准连本机回环地址的专用库，禁止用共享演示库端口 `54329`，禁止把密码硬写在 URL 里，密码必须走环境变量注入。

> **比喻边界**：现实里保安最多把人拦在门外，门口照样开着；代码里的启动期 Fail-Closed 更绝——只要门卫发现配置有一点含糊，整栋 Spring Boot 大楼压根**起不来**（在 `BeanFactoryPostProcessor` 阶段就直接抛 `IllegalStateException` 停机），连第一条学生请求都不会接入。

### 3. 派单前台与工单账本（`RuleAgentTaskStore` + `JdbcRuleAgentTaskStateRepository`）
因为查手册加上让大模型组织语言要花好几秒，总不能让学生浏览器干转圈等 HTTP 连接超时。于是请求一进门，**派单前台**（[RuleAgentTaskStore.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentTaskStore.java)）先在 PostgreSQL 工单账本里记下一笔（[JdbcRuleAgentTaskStateRepository.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/JdbcRuleAgentTaskStateRepository.java)），立刻给前端回一个 `202 Accepted` 取餐小票（`Accepted(taskId, turnId, runId, version, duplicate)`），然后扔给虚拟线程执行器（[BoundedVirtualTaskExecutor.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/BoundedVirtualTaskExecutor.java)）去慢慢算。

### 4. 档案室找书员（`PgHybridRuleRetriever` + 重排器 + 冲突裁判）
后台接单后，找书员出场（[PgHybridRuleRetriever.java](../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/PgHybridRuleRetriever.java)）。它一手拿“意思相近的标签索引”（向量检索，调用百炼 Embedding），一手拿“精确关键词与条款号索引”（PG 原生词法检索），两路各翻 32 份卡片合并，把碎卡片拼回完整的一条条校规，再请高水平语义裁判（[DashScopeHttpRulePassageReranker.java](../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/DashScopeHttpRulePassageReranker.java)）挑出最相关的前 8 条。同时，旁边还蹲着一名“跨年级防串台裁判”（[RuleVersionConflictDetector.java](../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/RuleVersionConflictDetector.java)），专门盯防学生没说年级时不同入学年级的校规互相打架。

### 5. 起草员 + 逐字铁面审稿人（`HybridOnlineRuleAgentPipeline` + 句段索引 + `DeterministicCitationVerifier`）
找齐条文后，管线（[HybridOnlineRuleAgentPipeline.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridOnlineRuleAgentPipeline.java)）先把每条校规切成一个个带编号的小句段（`P1-S1`、`P1-S2`，见 [PassageSpanIndexer.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/PassageSpanIndexer.java)），递给 AI 起草员（`qwen-plus`，[DashScopeHttpRuleChatClient.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/DashScopeHttpRuleChatClient.java)），只准它做“填空选择”输出严格 JSON。  
AI 交稿后，立刻被纯 Java 写的**铁面审稿人**（[DeterministicCitationVerifier.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/DeterministicCitationVerifier.java)）拦住：你在句段 ID 白名单外乱填号没有？有没有把 2022 级的规定硬塞给 2023 级学生？你写的“第 24 条”在所选原文里到底存不存在？过不了审只给 1 次打回重写机会，再不过就直接锁死结论，只把原文摊在屏幕上让学生自己看（Fail-Safe）。

### 6. 通用跑腿规范手册（`agent-runtime/`）
大楼里不止这一个部门干活，所以把“单次跑腿从创建、干活、被叫停到结束怎么打卡记账”的通用动作，抽象成一本只有几十页、不依赖 Spring 的薄手册，叫 `agent-runtime`（核心类：[AgentRunContext.java](../../agent-runtime/src/main/java/com/zhku/agent/agent/runtime/AgentRunContext.java)、[AgentRunState.java](../../agent-runtime/src/main/java/com/zhku/agent/agent/runtime/AgentRunState.java)）。

---

### 顺手划清“门外路人”：刚开始学习千万别进错门！

仓库里目录很多，以下 4 类模块**不是当前学生查证主链路**，刚开始看源码时知道它们在哪就行，别一头扎进去迷路：
1. **`agent/` 目录**：这是一个独立的通用 ReAct/Tool-Calling Agent 实验室，里面有执行终端命令（`TerminalOperationTool`）、下载、读写本地文件等高风险工具。它和 `knowledge/` **没有任何编译依赖**，只是两边都借用了 `agent-runtime/` 这本跑腿状态手册。
2. **`knowledge/.../rag/` 与 `/rulecheck/`**：前者是早期通用 RAG 问答，后者是第一代回放与 `/rule-check` 老接口。咱们学生端现在走的是 `ruleagent/`。
3. **`knowledge/.../governance/`、`publication/`、`ingestion/`**：它们相当于“校规印刷厂和审稿入库后台”，负责把 PDF 手册洗干净、审核、打上年级标签和版本号写进数据库，平时不直接接学生的提问请求。
4. **`RuleAgentRunner` 与 `RuleAgentOnlineFactory`**：这是兼容老方案（`pipeline-mode=legacy`）的备用老产线，默认线上流量不走它。

---

## 二、用大白话拆穿 7 组最容易搞混的概念

接手这个仓库，前三天最容易踩的坑，全在这 7 组名字长得很像、其实风马牛不相及的概念里：

### 1. `RuleAgentRunner` ≠ 当前主链路
- **人话解释**：就像快餐店后厨改建过，老厨房还留着以防万一（`zhku.rule-agent.online.pipeline-mode=legacy`），但现在正常营业全走新厨房（`pipeline-mode=hybrid`，缺省默认就是它）。[RuleAgentOnlineHttpConfiguration.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/web/RuleAgentOnlineHttpConfiguration.java) 默认装配的是 `HybridOnlineRuleAgentFactory` → `HybridOnlineRuleAgentPipeline`。
- **源码更新提示**：当前 `main` 分支（`P0+P1+P2` 合流及 `ADR-012` 落地后），在线 HTTP 入口早已把 `hybrid` 设为默认（`matchIfMissing = true`），并且连同 `PersistentStudentTaskConfiguration.Online.Hybrid` 一起解除了对旧版环境变量授权额度的强绑定。

### 2. `knowledge/rag` ≠ `knowledge/ruleagent`
- **人话解释**：`rag` 是普通聊天客服，搜出几段话就往模型里塞；`ruleagent` 是带取号排队、断电重启自愈、3 号严格合同和毫秒级逐字抓包的“合规查证专窗”。学习主线要看 `ruleagent/` 和 `retrieval/structured/`，不要从 `rag/` 入门。

### 3. `TaskStatus`（五态）≠ `AgentRunState`（七态）
- **人话解释**：这俩就像**“病人总就诊单”**和**“单次抽血化验单”**的关系。
  - **总就诊单（`TaskStatus`）**只对学生展示 5 种大结果：`ACTIVE`（正在查，数据库里细分成了 `QUEUED` 排队和 `RUNNING` 在办）、`WAITING_USER`（大夫停下来等你补一句年级或课程类型）、`RESOLVED`（本次咨询正式结案）、`STOPPED`（你主动喊停或跑超时了）、`FAILED`（系统或核验翻车，没敢出结论）。
  - **单次化验单（`AgentRunState`）**记录的是**这一次后台执行**的细状态：`CREATED` → `RUNNING` → `STOP_REQUESTED` → 终态（`SUCCEEDED / INCOMPLETE / FAILED / CANCELLED`）。
  - **最反直觉的一幕**：学生问“校外租房能不能报销？”，检索后裁判打分太低，系统零模型调用直接礼貌拒答：“现有校规里没查到相关规定”。这时候对外快照里是 **`TaskStatus = RESOLVED` + `AgentRunState = INCOMPLETE`**！
- > **比喻边界**：现实去医院，总就诊单“已结案”通常意味着化验做完了；但代码里只要系统**负责任地给学生一个确定交代**（哪怕是不作答的礼貌拒答 `ABSTAIN`，或是只回答了复合问题里的前两问 `PARTIAL`），总任务就算 `RESOLVED`，而当次 run 因为没能产出完整答案，诚实记为 `AgentRunState.INCOMPLETE`（参见 [RuleAgentContract.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentContract.java) 第 142 行：`RESOLVED` 明确允许 `SUCCEEDED` 或 `INCOMPLETE`）。

### 4. `version`（dbVersion）≠ `snapshot_version`
- **人话解释**：这两家伙都叫“版本号”，但一个是**银行柜台内部叫号防撞改编号**，一个是**发给储户的存折第几页**。
  - `rule_agent_task.version`（代码里常叫 `dbVersion`）：每次数据库表里这条工单发生状态变化——比如后台线程抢到单（`QUEUED→RUNNING`）、租约超时被回收、后台把答案写回去、学生回复澄清重新入队——它就必须 `+1`。它是给数据库 CAS 乐观锁用的，学生根本看不见它。
  - `rule_agent_task.snapshot_version`（合同里叫 `TaskSnapshot.version`）：只有当系统**对外发布一份新快照**（比如第一次拿到答案、发起澄清提问、或学生回答澄清后重新入队开启新一轮、或者超时/取消终态）时才递增。前端点击“提交澄清”或“取消”时传上来的 `expectedVersion`，对的永远是这个**对外快照版本号**。
- > **比喻边界**：普通 CRUD 系统往往整个表只有一个 `@Version` 既当乐观锁又给前端传；ZhkuAgent 必须拆开，因为一次用户无感的后台故障重试（`RUNNING → QUEUED → RUNNING`）会让 `dbVersion` 连跳两次，但只要还没出新结论，学生端看到的 `snapshot_version` 必须稳如泰山。

### 5. `0.75 / 0.30` ≠ `0.90 / 0.75 / 0.20`
- **人话解释**：千万别把“进门安检线”和“抓架裁判尺”背串了！
  - **`0.75 / 0.30`（[HybridOnlinePipelineConfig.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridOnlinePipelineConfig.java)）是生成前的进门安检线**：重排打分出来后，如果连第一名都 `< 0.75`，说明这题根本不在手册里，整轮直接快拒，连大模型都不叫；如果第一名过关了，剩下的前 8 条逐条看，`< 0.30` 的凑数垃圾直接踢掉，免得喂给大模型凑字数添乱。
  - **`0.90 / 0.75 / 0.20`（[RuleVersionConflictDetector.java](../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/RuleVersionConflictDetector.java)）是抓“校规打架”的裁判尺**：当学生没报年级时，系统盯着前 5 条，看同族多版本文档是不是在头部贴身肉搏——主导那条至少得有全局最高分的 `0.90`（90%），它的异版本对手至少要有它分数的 `0.75`（75%），而且重排绝对分不能低于 `0.20`（否则就是两堆低分废纸互相撞车）。

### 6. `0.18` 和 `0.45` 都不是当前默认阈值
- **人话解释**：翻 `STATUS.md` 或早期 `ADR-013` 时会看到两个数字：`0.18`（最早期的实验对照线）和 `0.45`（上一轮测试过的逐条下限）。当前 `main` 源码里的真实默认常量是 **`DEFAULT_ABSTAIN_RERANK_THRESHOLD = 0.75`** 和 **`DEFAULT_MIN_PASSAGE_RERANK_SCORE = 0.30`**（为什么从 `0.45` 调回 `0.30`？因为独立测试集 Q24 里一条真实有用的重修流程条款只拿了 `0.3234` 分，`0.45` 一刀把它误杀了，第 3 讲会细讲）。

### 7. `/v2/tasks` ≠ 旧 `/rule-check`
- **人话解释**：学生现在用的是异步轮询+严格 3 号合同的 `/api/zhku/controlled-preview/v2/tasks`；仓库里留着的 `rulecheck/web/` 下的 `/rule-check` 是第一代同步/受控回放入口，不要找错 Controller。

---

## 三、【不这么写会出什么线上惨案】

### 惨案 1：如果开机时不搞 Fail-Closed，改成“缺配置就自动降级用模拟模式”会怎样？
假设某天运维发布新版本到线上，漏传了一个参数 `zhku.rule-agent-http.online-enabled=true`，或者把本地开发配置里的 `SIMULATED` 忘删了。如果系统“贴心地”帮你兜底退回 `RuleAgentSimulatedDemoFactory` 模拟模式：
- **线上惨案**：服务绿灯启动，学生打开页面一样能提问、几百毫秒就吐出带排版、带条款号的漂亮答案——但那全是从测试桩里拼出来的假演示规则！学生信以为真按假规则去选课、退选，直到教务系统里无法毕业才爆雷。更可怕的是，如果没做 `requireIsolatedDataSource` 校验，开发机一不小心把本地修改脚本连到了 `54329` 端口的共享演示库，全组演示数据瞬间污染。**在合规系统里，“优雅地启动并吐出假答案”远比“当场报错起不来”可怕一万倍。**

### 惨案 2：如果嫌麻烦，只保留一个 `version`，不用 `dbVersion + snapshot_version` 拆开会怎样？
假设 2023 级学生提交问题后，拿到 `version = 1`；后台刚抢单，节点突然重启，120 秒租约到期后，另一个实例的租约回收器把工单重置回 `QUEUED` 重跑了一遍——假如这期间公用一个 `version`，数据库里的版本号悄无声息变成了 `4`。
- **线上惨案**：
  1. 这一轮算完发起了“需要补充课程类型”的澄清追问，如果后端一不留神直接把内部 `dbVersion` 返回或混用，前端以为中间悄悄出过 3 版结果，或者前端记住的 `expectedVersion` 和表里不同步；
  2. 更常见的是，在多轮澄清前，学生点取消或回复澄清时，后台刚好经历过一次并发抢占或内部观察状态推进，只要后台内部动作不小心动到了对外比对的 `expectedVersion`，前端明明看的是最新页面，一点提交就疯狂吃 `409 TASK_CONFLICT` 报错死循环。拆开之后，后台哪怕内部重抢、重试十次，`snapshot_version` 在发布新快照前纹丝不动。

### 惨案 3：如果前端不做“精确字段数校验”，或者把 `RESOLVED + INCOMPLETE` 当报错会怎样？
- **线上惨案 A（宽容解析惹祸）**：假如前端偷懒，只取 `snapshot.result.items[0].claims` 渲染，后台哪天把 `unaddressedGaps` 或核验字段改了名、甚至少吐了 `evidenceRelations`（某条结论其实没有绑定原文！），前端照样把结论画在屏幕上，学生以为“有条文撑腰”，其实裸奔了。
- **线上惨案 B（状态混淆惹祸）**：很多开发习惯认为“任务完结 = 模型成功”。如果不区分 `TaskStatus` 和 `AgentRunState`，一旦把 `INCOMPLETE` 当成失败红框弹窗，结果学生问一句“校外租房能不能报学校补贴”，明明系统非常克制且正确地回答了“校规未覆盖该场景”（`RESOLVED + INCOMPLETE`），界面却给他甩一个大红叹号“系统异常请重试”，学生不停点重试白白刷流量。

---

## 四、【架构选型对比与代价权衡（Trade-offs）】

| 选型议题 | 本系统方案 | 常见替代方案 | 为什么选当前方案 | 付出的代价与未来瓶颈（流量涨 10 倍怎么改） |
|---|---|---|---|---|
| **1. 启动装配策略** | **强 Fail-Closed**：模式互斥、无默认值、唯一 Factory、专库回环+端口校验、RAG 缺 profile 拒启 | **宽松兜底**：缺配置默认走 Mock/H2 内存库，打印一行 `WARN` 日志继续启动 | 本项目是“防幻觉校规查证”+ 多人/AI 频繁改配置场景（T05 踩过“看似接线成功实则跑模拟”的坑），宁可起不来，绝不误导学生 | **代价**：本地随便拉起单服务门槛变高，少配一个开关就炸。**演进**：多环境部署时可提供标准化的 Helm/Compose Profile 模板，而非放松代码门禁。 |
| **2. 仓库与运行时隔离** | **共享轻量底座 `agent-runtime` + 业务物理分离**：`knowledge` 与通用 `agent` 模块无编译依赖 | **大一统单体**：把通用 `TerminalTool`/ReAct Agent 和校规查证全混在一个 Spring 包里 | `agent` 带终端和文件操作权限，放在校规服务 classpath 里会扩大安全攻击面，也会拖慢校规回归测试 | **代价**：公共状态机制（如 `AgentRunContext`）改动需同时顾及两个下游模块。**演进**：流量涨 10 倍可直接将 `knowledge` 独立打成微服务镜像部署，`agent-runtime` 作为二方库发 Maven 私服。 |
| **3. 领域合同约束方式** | **Java `record` 紧凑构造器硬不变量 + JS 端精确字段数校验**（`RuleAgentContract` ↔ `rule-agent-contract.js`） | **普通 POJO + Bean Validation + 前端“只取所需、忽略未知字段”** | 合同不变量（如 `CLAIM` 至少 1 条证据、`CONFLICT` 至少 2 条、UTF-16 偏移等于 `quote.length()`）是跨字段约束，必须在对象构造瞬间立住，且禁止前端把畸形/残缺快照渲染出来 | **代价**：双端强耦合！后端哪怕往 `TaskSnapshot` 加一个可空统计字段，前端不发版就会整包拒绝（`RuleAgentContractError`）。这也是为什么 `V26` 把可观测字段放在审计表和 `detail_json`，不碰 `v3` 合同；**演进**：未来大改版时，通过升级 `schemaVersion=4` 并做路由灰度，或用 OpenAPI/JSON Schema 单源生成双端代码。 |

---

## 五、【面试官三层连环追问（含高分回答与扣分点）】

### 追问组 A：合同分层与状态建模

- **L1（原理核实）：我看你们任务有 `TaskStatus` 五态，里面又嵌套了一个 `AgentRunState` 七态，为什么不合并成一套状态？还有，为什么 `TaskStatus = RESOLVED` 时 `AgentRunState` 可以是 `INCOMPLETE`？**
  - **面试官想听的核心点**：能不能分清“对外业务任务的生命周期”和“单次后台执行的生命周期”，理解拒答/部分回答的合同设计。
  - **高分口语化回答示范**：“因为一次查证任务（Task）可能跨越多轮澄清（Turn）甚至多次失败重试（Run）。`TaskStatus` 是面向学生和业务层看的，只有五态：`ACTIVE`（数据库里细分 `QUEUED` 和 `RUNNING`）、`WAITING_USER`、`RESOLVED`、`STOPPED`、`FAILED`。而 `AgentRunState` 是 `agent-runtime` 定义的**单次运行**生命线，从 `CREATED → RUNNING → STOP_REQUESTED` 到四个终态。至于 `RESOLVED + INCOMPLETE`，最典型就是快拒或模型 `ABSTAIN`（比如学生问校外租房补贴），站在学生视角，系统查完手册给了明确交代‘校规没覆盖、不瞎猜’，任务已经圆满闭环所以是 `RESOLVED`；但站在单次运行视角，它没产出完整结论而是优雅停在半路，所以 `RunState` 如实记为 `INCOMPLETE`。另外，部分子问有答案、部分有缺口（`Coverage.PARTIAL`）也是同理。”
  - **常见扣分雷区**：把 `INCOMPLETE` 说成“任务报错了/还没算完”，或者把数据库里 `rule_agent_task.status` 的六态（含 `QUEUED/RUNNING`）和对外 `v3` 合同的五态（合并为 `ACTIVE`）混为一谈。

- **L2（极端翻车施压）：那如果任务因为用户答完澄清进入第二轮，此时状态变回 `ACTIVE`，前端刚好来轮询快照，后台还没算完——旧结果还在不在？前端怎么防止把旧结果当成新一轮的最终答案？**
  - **面试官想听的核心点**：`RuleAgentContract.TaskSnapshot` 里 `ACTIVE` 对 `previousResult` 和 `publishedVersion < version` 的精准约束。
  - **高分口语化回答示范**：“这里看源码 `RuleAgentContract.TaskSnapshot` 的紧凑构造器（133～136 行）就特别清楚：当任务处于 `ACTIVE` 时，合同允许保留上一轮已经核验过的 `previousResult`（这样界面不会突然白屏），但**强制要求 `result.publishedVersion() < snapshot.version()`**！因为学生提交澄清恢复入队时，`snapshot_version` 就已经 `+1` 了，而旧 `ResultEnvelope` 里记录的 `publishedVersion` 还是上一轮的数字。这样前端和任何下游一看 `publishedVersion < version` 且 `terminated=false`，就知道这只是‘上次已核验的参考背景’，新一轮结果还没出炉，绝不会误判成新答案。”
  - **常见扣分雷区**：说“进入下一轮就把旧结果直接删了”（不对，数据库专门留了 `previous_result_json` 供 `ACTIVE` 态展示和回溯重验，直到新一轮 `completeExecution` 成功写回新快照时才置 `NULL`），或者答不上来怎么区分新旧结果。

- **L3（架构拷打与代价反问）：你们前端 `rule-agent-contract.js` 连 JSON 键的数量都要精确匹配，多一个字段就抛 `RuleAgentContractError`。这在真实业务迭代里耦合太重了！后端加个字段前端不升级全崩，为什么还要这么写？如果未来有 5 个前端/小程序接入怎么演进？**
  - **面试官想听的核心点**：承认强耦合代价，说明这是特定合规阶段“防契约静默漂移”的刻意取舍，并能给出分版本演进方案。
  - **高分口语化回答示范**：“确实，这种写法牺牲了后端单边敏捷性，换来的是**零静默契约漂移**。在校园规则这种高合规场景里，最怕后端重构少吐了一个字段或改了枚举名，前端宽容解析静默吞掉，结果把缺少引文约束的句子展示给学生。在当前单团队维护阶段，我们用同一个单元测试集盯死 Java `RuleAgentContract` 和 JS `validateRuleAgentSnapshot`，把后端监控/统计等易变字段全装进 `V26` 的 `task_audit_events.detail_json`，不去碰 `v3` 对外合同。如果未来接小程序、App 等多个独立迭代的端，我们会把 `schemaVersion` 升级到 `4`，服务端做多版本路由或网关适配，或者用一份 OpenAPI/JSON Schema 自动生成 Java 和 TypeScript 契约代码，同时在灰度期把前端未知字段从‘整包拒收’改成‘核心核验字段严格+扩展展示区可控降级’。”
  - **常见扣分雷区**：盲目吹捧“精确字段校验永远最好”，不敢承认它带来的前后端同步发版代价。

---

### 追问组 B：启动期 Fail-Closed 与多环境隔离

- **L1（原理核实）：你一直说启动期 Fail-Closed，具体到源码里，受控查证服务启动时到底设了哪几道卡？在哪一阶段拦截？**
  - **面试官想听的核心点**：点出 `BeanFactoryPostProcessor` 前置校验、模式互斥、唯一工厂检查、数据源隔离。
  - **高分口语化回答示范**：“主要靠三块配置在 Spring 上下文刷新阶段就拦死。第一块是 `RuleAgentControlledLaunchConfiguration`，它通过 `BeanFactoryPostProcessor` 在 Bean 定义阶段（甚至还没建数据库连接池、没读 API Key）就检查：双开关开了以后，`zhku.rule-agent-launch.executor` 必须是明确的 `SIMULATED` 或 `ONLINE`，不允许缺省；`SIMULATED` 和 `online-enabled=true` 不能同时开；`RuleAgentTaskStore.Factory` 在容器里**必须且只能有 1 个**，多了就报错，不准靠 `@Primary` 蒙混。第二块是 `RuleAgentOnlineHttpConfiguration.Hybrid`，如果走混合在线却既没有 `DataSource` 也没有外部注入 `RuleRetrievalPort`，直接启动失败。第三块是数据源和 RAG 门禁：`Reviewed2025ControlledCatalogue.requireIsolatedDataSource` 在 P0 统一接管真实 `HikariDataSource` 后，直接核查 JDBC URL，非本机回环、端口 `54329`、URL 里带明文密码的一律硬拒绝；`RagProviderConfiguration` 开启 RAG 但没配有效 active profile 也直接拒启。”
  - **常见扣分雷区**：把运行期异常当成启动期 Fail-Closed，或者漏掉“多工厂不能用 `@Primary` 覆盖而必须显式报错”这个细节。

- **L2（极端翻车施压）：我看 `RuleAgentControlledLaunchConfiguration` 注释里专门提到“为什么不给在线工厂加 `autowireCandidate=false`”，还说之前因为这个踩过坑，能讲讲这事吗？另外，既然 `legacy` 旧分支不用了，为什么不直接删代码，还留着它干嘛？**
  - **面试官想听的核心点**：考察是否真的读过源码注释里的工程细节和 `ADR-012` 的回退边界。
  - **高分口语化回答示范**：“先说第一个坑：`autowireCandidate=false` 不只是限制‘别的类顺手注入它’，Spring 对构造器参数注入同样认这个标记，一旦加在在线工厂 Bean 上，`ONLINE` 分支连自己需要装配的那个 `Factory` 都注入不进去，装配期直接失败。所以作者改成了在 `BeanFactoryPostProcessor` 里调用 `getBeanNamesForType` 显式做唯一性校验——既防了双工厂共存，又不破坏正常依赖注入。第二个问题，不直接删 `legacy` 是为了**保留可逆性和历史验收兼容**。`ADR-012` 专门写明，旧版 `RuleAgentOnlineFactory` 支撑着既有的 T06 受控租赁宿主和一大批回归测试，在它正式退役前，我们只把默认属性切换到 `pipeline-mode=hybrid`，留着 `pipeline-mode=legacy` 当应急秒级回退逃生通道，这样风险最低。”
  - **常见扣分雷区**：没读过源码现场编“是为了动态代理”或“不知道”，或者张口就说“旧代码留着是忘了删”。

- **L3（架构拷打与代价反问）：互联网架构平时都在追求高可用、优雅降级——哪怕配置缺了也能先起来服务一部分用户。你们动不动就让应用启动失败，在生产环境如果误改一个参数整个服务全挂，怎么解释这种取舍？**
  - **面试官想听的核心点**：区分“服务不可用（Availability）”和“合规错误（Correctness/Safety）”的业务权重，以及配置发布流水线的配合。
  - **高分口语化回答示范**：“这得分业务场景看权重。如果是电商首页推荐位配置丢了，降级出默认热门商品完全没问题，可用性大于一切；但 ZhkuAgent 面向学生解答学籍、学位、补考红线，一旦错误回退到 `SIMULATED` 模拟工厂或者连错演示库，用户会以为拿到了学校官方权威答复，这种‘带病高可用’带来的错误决策成本远大于服务短暂不可用。另外，因为检查全部前置在**启动阶段（Startup）**，这意味着只要你配滚动发布（Rolling Update）或蓝绿部署的 Readiness 探针，新实例配置错了根本过不了健康检查、流不进线上流量，旧实例还在正常顶着，正好在发布门禁上把问题第一时间暴露出来，反而保住了线上安全性。”
  - **常见扣分雷区**：只会生硬重复“老板要求这么写的”，没结合发布机制（蓝绿/滚动+探针）解释为什么启动期失败反而是生产更安全的做法。

---

## 六、【本讲 3 句人话总结 + 对应必看源码清单】

### 3 句大白话总结
1. 这套系统表面上是“查校规的 AI”，骨子里是**把 AI 关在工单、门控、逐字核验三道铁笼子里的合规系统**，宁可启动报错或礼貌拒答，也绝不吐假数据。
2. 读源码直奔 `ruleagent/`、`retrieval/structured/` 和前端合同，避开无关的 `agent/` 通用工具车间和 `rag/` 旧问答角。
3. 上手前先分清：**工单 5 态（`TaskStatus`）vs 单次执行 7 态（`AgentRunState`）**、**库内防撞版本号（`version`）vs 对外公示版本号（`snapshot_version`）**、**进门安检线（`0.75/0.30`）vs 冲突裁判尺（`0.90/0.75/0.20`）**。

### 本讲对应必看源码清单
1. **[RuleAgentContract.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentContract.java)**：先看第 11～48 行常量与 `DEFAULT_BUDGET` 预算表，再精读 `ResultEnvelope` 和 `TaskSnapshot` 的紧凑构造器（第 98～151 行），看透状态约束和闭合规则。
2. **[rule-agent-contract.js](../../agent/frontend/src/api/rule-agent-contract.js)**：对照 `RuleAgentContract.java` 看 `fields()` 和 `validateRuleAgentSnapshot()`（第 5～122 行），体会前后端是如何镜像死磕同一份 3 号合同的。
3. **[AgentRunContext.java](../../agent-runtime/src/main/java/com/zhku/agent/agent/runtime/AgentRunContext.java)** & **[AgentRunState.java](../../agent-runtime/src/main/java/com/zhku/agent/agent/runtime/AgentRunState.java)**：看懂单次 Run 的七态流转、`finishUnlessStopped()` 与 `termination` 信号。
4. **[RuleAgentControlledLaunchConfiguration.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/web/RuleAgentControlledLaunchConfiguration.java)**：精读 `ruleAgentLaunchModeGuard()` 和 `requireSingleFactory()`（第 59～98 行），看懂启动期 Fail-Closed 的第一道门。
5. **[RuleAgentOnlineHttpConfiguration.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/web/RuleAgentOnlineHttpConfiguration.java)**：看 `Hybrid` 与 `Legacy` 两个 `@ConditionalOnProperty` 内嵌配置类（第 59～150 行），分清当前默认主线和兼容回退路径。
