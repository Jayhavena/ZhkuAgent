# 第 4 讲：怎么防止 AI 胡说八道 + 前端防误导展示

> **对应基线**：`main` 分支（`d65ca06e`）。经过第 3 讲，我们手头已经攥着通过 `0.75 / 0.30` 安检且确认无跨年级打架的 Top-8 完整校规父条款。这一讲咱们走完最后两公里：怎么逼着大模型说人话但不许编、代码审稿人怎么毫秒级抓包，以及网页端怎么防止断网重发、旧结论撤回和越权偷看。

---

## 一、【大白话故事线】从“闭卷填空交稿”到“亮出带高亮的答案”

现在回到咱们的 2023 级学生提问：**“我是 2023 级学生，挂科两门还能拿到学位证吗？”**  
此时管线 [HybridOnlineRuleAgentPipeline.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridOnlineRuleAgentPipeline.java) 手里已经拿到了 `P1..P8` 最多 8 条属于 `2023` 级或 `ALL` 适用的完整父条款。接下来，管线对大模型采取的态度就一个词：**极度不信任**。

### 第 1 步：先把校规原文贴上“句段编号条”（`PassageSpanIndexer`）
> **源码更新提示（`ADR-016` 最新升级，提交 `c0d9b654`）**：如果你看过老文档，上面写的是“让大模型在 JSON 里逐字抄写原文 `quote`”。在当前 **`main`** 分支里，这个机制已经升级了！  
> 原因很简单：真在线上跑长条款（比如 Q14）时，大模型经常“心里知道是哪句话，手抄的时候却漏了个‘的’字或者吞了个换行”，导致明明没错却频繁撞上 `QUOTE_NOT_IN_PASSAGE` 误触发重写甚至 Fail-Safe 降级！

于是作者新增了 [PassageSpanIndexer.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/PassageSpanIndexer.java)。在发给大模型之前，服务端先把 `P1..Pn` 每条原文按中文句末标点（`。！？；`）和编号项边界（`（一）`、`1、`）确定性切成带编号的句段：
```text
[P1-S1] 第二十四条 本科生在校期间累计不及格课程未超过……
[P1-S2] 但因考试作弊受到留校察看及以上处分者，不授予学士学位。
```
注意一个非常贴心的细节：如果某个标题或尾巴太短，非空白字符不足 `MIN_QUOTE_CHARS = 8` 个字，切分器会自动把它并进相邻句段里，确保切出来的每个句段**合起来与原全文 100% 无损相等**、绝不改写一个字符，而且单独选中它也不会触发“引文太短”报错。

### 第 2 步：让 AI 做“结构化闭卷选择题”（`qwen-plus` + 三态 JSON）
接着管线在无数据库事务状态下调用 [DashScopeHttpRuleChatClient.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/DashScopeHttpRuleChatClient.java)（默认模型 `qwen-plus`，写死 `temperature = 0.0`、`response_format = json_object`，单次超时 20s，最多输出 1024 tokens，且受外层 110 秒共享死线约束）。

`SYSTEM_PROMPT` 强迫 AI 只能输出一个严格 JSON，必须从三种状态里选一个：
1. **`ANSWER`（能答）**：每一条结论 `statement` 后面**只能填 `"spanIds": ["P1-S1", "P1-S2"]`**（就像在考卷上只涂答题卡编号，**禁止模型自己输出旧的 `citations / quote / clause_no` 字段**）；如果多问里有一部分没查到，老实塞进 `unaddressed_gaps`，不许硬编；
2. **`ABSTAIN`（查不到/超纲，礼貌拒答）**：比如学生顺带问了个人实时成绩查询或研究生规定，手册没写就主动选 `ABSTAIN`，`claims` 留空；
3. **`NEED_CLARIFICATION`（条件还是缺了）**：如果前置门控没触发，AI 读完正文才发现“不同课程性质结论相反”，就只发一条 `clarification`（2..32 个明确候选值），不准重复追问已知条件。

---

### 高潮来了：防幻觉抓包 + 翻车兜底！

#### 翻车高潮 5：如果 AI 偷偷编了一个不存在的句段号、乱用 2022 级的条款、或者在总结里夹带私货“根据第 99 条”，怎么抓包？
AI 吐回 JSON 后，管线**绝对不让第二个大模型来当裁判**，而是交给纯 Java 写的铁面代码审稿人 [DeterministicCitationVerifier.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/DeterministicCitationVerifier.java) 调用 `verifyWithSpans(...)`，在 **不到 1 毫秒（`ADR-008` 实测均值 `0.08 ms`）** 内完成五重死磕核验：

1. **查格式与白名单（抓乱填号与旧格式）**：
   - 在 span 模式下，要是 AI 不听话还吐旧字段（`citations / passage_id / clause_no / quote`），或者 `spanIds` 不是合法非空数组，直接打上 **`INVALID_SPAN_CITATIONS`**；
   - 要是 AI 自己编了个 `[P1-S99]` 或 `[P9-S1]` 出来，对照刚才服务端编好的 `spans` 表一查没有，当场抓包 **`UNKNOWN_SPAN_ID`**！
2. **服务端拼装与精确区间回填（代替 AI 抄写）**：
   - 把 AI 选中的同一条父条款下相邻的 `spanIds` 用 `PassageSpanIndexer.mergeAdjacent(...)` 合并（遵守单段 `MAX_QUOTE_CHARS = 4096` 上限；**跨条款或者中间隔了未选句子绝不强行拼接**），然后直接从内存原文里截取真实字面量，并算出精确的 **UTF-16 字符偏移 `[startInclusive, endExclusive)`**！
3. **查年级隔离（防跨年级串话）**：
   - 既然学生声明了 `declaredCohort = "2023"`，核验器再复查一遍引用来源的 `applicableCohorts`，敢用非 `ALL` 非 `2023` 的片段直接记 **`CROSS_COHORT_PASSAGE`**；
   - 更绝的是，核验器会用正则 `(20[1-3][0-9])级` 扫描 AI 写的**总结结论 `statement` 正文**！假如引用的都是全校通用条文，AI 却自己凭记忆在总结里加了一句“2022 级同学除外”——因为所引原文里压根没出现“2022级”这几个字，直接判定 **`CLAIM_COHORT_CONTAMINATION`（跨年级污染）**！
4. **查条款号一致性与“无中生有条款号”**：
   - 核验器再用正则 `第(...条)` 扫描结论 `statement` 里的每一个条款号！如果 AI 总结里写了“根据第十八条规定可以拿学位证”，但这条主张绑定的原文碎片 `clauseNo` 和正文里根本找不到“第十八条”，立刻拦截 **`UNGROUNDED_CLAUSE_REFERENCE`（无根条款引用）**！
5. **查逐字区间对齐与长度**：回填后依然走 `verifyExactSpan()` 复验原文匹配、`MIN_QUOTE_CHARS = 8` 和 `4096` 上限，绝不因引入 `spanIds` 而削弱原有安全底线。

> **比喻边界**：现实里人类审稿人不但查你引的页码对不对，还能看出“你虽然引对了原文，但把人家说的‘补考没过不能再补考’歪曲成了‘首次挂科不能补考’”。但代码里的 `DeterministicCitationVerifier` **做不到逻辑推理纠偏**——这正是 `ADR-016` 阶段二 `RuleAgentApplicabilityExperimentTest` 专门实验和提醒的边界：纯代码核验能把“编造引用、错位偏移、条款号幻觉、跨年级污染”清成 **0**，但“引用全是真的，结论推理却把适用资格搞反了”需要靠 Prompt 适用性约束（尚在离线实验中，未盲目改生产 Prompt）或后续语义审校补位。

#### 抓包失败后怎么收场？（1 次补考机会 + Fail-Safe 安全降级）
1. **唯一的 1 次补考（`DEFAULT_MAX_REWRITE_ATTEMPTS = 1`）**：首轮核验没过（或者 AI 犯傻又追问了学生已经告诉它的条件 / 超过 2 轮澄清预算），管线记录一笔 **`VERIFICATION_RETRY`** 补充审计，把具体违规码（如 `[UNGROUNDED_CLAUSE_REFERENCE] ...`）拼接成修复提示，拿着**完全同一批 `labeledPassages` 和 `spanIds`** 让 AI 原地重写 1 次。
2. **重写再失败 / 模型挂了 → Fail-Safe 安全降级**：如果第 2 次还是核验不过，或者百炼接口抛了超时 / 429 限流 / 401 鉴权 / 断网异常，管线**绝不放行任何未经核验的总结**，当场触发 **`FAIL_SAFE_DEGRADED`**：
   - 任务状态变成 **`TaskStatus.FAILED` + `AgentRunState.FAILED`**，`coverage = Coverage.NONE`，`claims = []`；
   - **体面兜底**：系统不会只给学生看一个冷冰冰的“500 系统错误”，而是从刚才捞到的校规里挑最多 **3 条**，用 `safeExcerpt()`（从索引 0 截取最多 800 字且保护 UTF-16 高低代理对不被劈断）打包成 **`EvidenceRole.SCOPE`** 塞进结果里，告诉学生：“自动总结没通过安全核验，请直接对照下面关联校规原文自行核对”。
   - **千万区分 `LLM_ABSTAIN` vs `FAIL_SAFE`**：前者是 AI 看完觉得“手册没写这事”（正常结论，`TaskStatus.RESOLVED`，0 证据）；后者是“系统或核验翻车了不敢给你下结论”（故障拦截，`TaskStatus.FAILED`，附最多 3 条 `SCOPE` 原文）。

### 第 3 步：记好“三模型防重复账本”与 `V26` 可观测性
跑完生成，结果即将交给第 2 讲的短事务 B 落盘。这里有两个极易踩雷的可观测性细节（见 `ADR-012` 与 [V26 迁移](../../knowledge/src/main/resources/db/migration/V26__add_rule_agent_observability_columns.sql)）：
1. **审计与正文隔离**：`task_audit_events.detail_json` 会记下 `intercept_stage`（到底在哪一步退出）、检索/重排/LLM/核验各自毫秒耗时，以及 `top_k_candidates`——但 **`top_k_candidates` 严格只存白名单元数据**（`chunkId`、条款号、各种分数、`adopted` 是否采纳），**严禁把条文正文文本塞进审计表**（控制体积且守住原文授权边界）。
2. **三模型 Token 账本怎么防止“SQL `SUM()` 算重钱”？**  
   一轮请求可能经历了“Embedding + Rerank + 第1次Chat + 核验重试 + 第2次Chat”。如果每次写 `VERIFICATION_RETRY` 和 `FAIL_SAFE_DEGRADED` 都顺手记一次累计 Token，以后财务查表一跑 `SUM(total_tokens)` 直接把第 1 次调用算重两三遍！  
   所以代码规定得死死的：
   - `VERIFICATION_RETRY` 事件里的 `token_usage_json` 只记当次增量的 **`scope = "attempt_delta"`**（且不写总汇总字段）；
   - `FAIL_SAFE_DEGRADED` 事件**不再写 Token**（`null`）；
   - 最终的终态或等待事件（`TASK_COMPLETED / TASK_WAITING_USER / TASK_FAILED`）才统一写入唯一一份 **`scope = "turn_summary"`**，把 `embedding_tokens`、`rerank_tokens`、`chat_prompt_tokens`、`chat_completion_tokens`、`grand_total_tokens` 以及 `calls[]` 明细一次结清！

---

### 第 4 步：最后一公里——前端和读接口怎么防“断网重发”与“旧校规误导”？

结果落库了，现在看学生面前的浏览器（[rule-task-workflow.js](../../agent/frontend/src/state/rule-task-workflow.js)、[rule-agent-contract.js](../../agent/frontend/src/api/rule-agent-contract.js)）和后端读接口（[RuleAgentTaskController.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/web/RuleAgentTaskController.java)）是怎么守住最后一道防线的：

1. **合同死磕校验（`validateRuleAgentSnapshot`）**：每次收到后端快照，前端 `fields()` 都要逐层数清楚字段总数和字段名（包括 `modelAttemptCount 0..5`、`toolStepCount 0..6`、证据最多 8 条 / `32768` 字节、每条 `CLAIM` 至少连着 1 条证据、`CONFLICT` 至少连着 2 条证据），少一个或多一个字段立刻抛 `RuleAgentContractError` 拒收。
2. **轮询单调性保护**：前端 `refresh()` 轮询最长等 15 分钟（`900,000ms`），每次拿回快照都校验：`taskId / runId / turnId` 必须一致，**`version` 绝不能倒退**，已经 `terminated=true` 的任务绝不能在同版本变回未终止。
3. **点击提交突然断网了怎么办？（`pending` 与 `recover`，绝不自动重发！）**：
   - 学生在地铁里点“提交”，请求发出去了但因为隧道断网没收到 `202` 响应（`NETWORK_UNAVAILABLE` / 无 HTTP 状态码）。
   - 前端**绝对不能在后台帮用户静默重发**（万一服务器刚才其实收到了，重发就会搞成两次扣额度），而是把请求锁进 **`state.pending = { action, clientRequestId }`**，提示“受理结果尚未确认，请按原请求查询”。
   - 学生出隧道后点“查询原请求”，`recover()` 会拿着原本那个 `clientRequestId` 去查 `GET /requests/{action}/{requestId}` 把之前的受理小票捞回来！如果学生等烦了想放弃转去问新问题，点一下会触发 **`abandonPending()`**——它把旧请求放进 `state.abandonedRequest`（以后依然能按原键查到旧单子），同时腾空 `state.pending` 允许学生用全新 `clientRequestId` 问新问题！
4. **换账号、多窗口防串台**：只要登录态里的 `session.state.epoch` 一变（比如登出或切换账号），前端立刻同步执行 `reset()` 清空现场并销毁内存里的提问预览；点右侧原文详情时还有 `originalGeneration` 计数，防慢返回的旧原文覆盖掉学生刚点的新原文。
5. **杀手锏——“已撤回旧校规实时撤回防线”**：  
   假设学生上午 10:00 查完“挂科两门能拿学位证”，页面挂着还没关；上午 10:05 教务处发现某条校规录错了，在后台把它撤回或下架了。10:06 学生刷新页面（`GET /{taskId}`）或点开右侧原文框（`GET /{taskId}/originals/{token}`）：
   - 后端控制器在锁外实时把快照里的**每一条 `Evidence`** 丢给 `currentEvidence()` 重新查库验明正身——核对 `sourceId`、`chunkId`、`revision`、`checksum`（SHA-256）、`startInclusive/endExclusive` 和 `quote` 全都要和当前库里**依然有效且学生可见**的原文一字不差！点原文还会验 `originalToken` 确实在自己这份已授权快照里（猜出别人的 `token` 也看不了）；
   - 一旦发现原文已被撤回或改版，后端直接甩回 **`409 TASK_EXPIRED`**！
   - 前端一抓到 `404` 或 `409`，**立刻把本地历史记录删掉、清空旧答案、把 `evidenceUnavailable` 设为 `true`**，弹窗提示：“任务或依据已过期，旧结果已撤回，请重新查证”，绝不让作废校规在屏幕上多停留一秒！

---

## 二、【不这么写会出什么线上惨案】

### 惨案 1：如果还是让大模型手抄 `quote` 且用另一个大模型（LLM-as-a-Judge）去核验
- **线上惨案**：
  1. **手抄必抖，误杀好答案**：真实长条文动辄两三百字，模型自己抄着抄着就会把“全角逗号”抄成半角、把“第（二）款”缩写成省略号，导致大量完全正确的回答因为 `QUOTE_NOT_IN_PASSAGE` 白白多花一次重试钱甚至降级失败；
  2. **同源盲区 + 无法算字节偏移**：用大模型审大模型，不仅每次回答平白多花约 3.5 秒和翻倍 Token 钱（见 `ADR-008`），而且大模型根本**不具备毫秒级精确核对数字（“24 学分”写成“20 学分”）和返回真实 UTF-16 `[startInclusive, endExclusive)` 下标的能力**，导致前端点击原文无法精准高亮定位，还会放跑幻觉。

### 惨案 2：如果在 `VERIFICATION_RETRY` 和 `TASK_COMPLETED` 里都写全量累计 Token
- **线上惨案**：假设某题第 1 次生成花了 800 tokens，核验失败触发重写第 2 次花了 900 tokens。如果你在 `VERIFICATION_RETRY` 事件里写入了当前累计 800，然后又在 `FAIL_SAFE_DEGRADED` 和 `TASK_FAILED` 里各自写入了总计 1700——到了月底老板问“上个月校规查证一共烧了多少钱”，数据分析同学在 `task_audit_events` 上一跑 `SUM(total_tokens)`，算出来的账单直接变成 `800 + 1700 + 1700 = 4200` tokens，成本被虚高放大了两倍多！

### 惨案 3：如果 `GET /{taskId}` 只把数据库里存好的 `snapshot_json` 原封不动吐出去，不做实时 `OriginalReader` 核验
- **线上惨案**：一份已核验发布的快照一旦存进 `rule_agent_task.snapshot_json` 就像刻在石头上。假如几天后学校废止了旧手册、或者某份含错别字的征求意见稿被撤回（`SUPERSEDED / DRAFT`），在任务 15 分钟有效期或历史列表恢复期间，学生只要一刷新还是能看到旧快照给出的“肯定答复”，等于政府网站发了撤稿通知、缓存页却还在继续误导群众。每次 `GET` 实时重验 `checksum/revision/span`，彻底锁死“已撤回就立刻收回结论”。

---

## 三、【架构选型对比与代价权衡（Trade-offs）】

| 选型议题 | 本系统方案 | 常见替代方案 | 为什么选当前方案 | 付出的代价与未来瓶颈（流量涨 10 倍怎么改） |
|---|---|---|---|---|
| **1. 引用提取与防幻觉核验** | **句段稳定 ID（`spanIds`）服务端合并回填 + 纯 Java 代码四维确定性核验（`0.08ms`）+ 1 次重写 + `SCOPE` Fail-Safe** | **模型手抄 `quote` + 模糊相似度放宽** 或 **LLM-as-a-Judge 互检** | 手抄长句必然有概率漏字；放宽模糊匹配会漏掉关键数字篡改；LLM 互检既贵且慢（+3.5s）还算不出精确 UTF-16 高亮偏移 | **代价**：纯代码核验只守得住“词面忠实+年级/条款号不乱”，**守不住语义推理越界**（如把“补考挂科禁再补考”外推成“首次挂科不能补考”，需靠 `ADR-016` 适用性 Prompt 约束）；且服务端句段切分对奇葩标点敏感。**演进**：在线验证适用性约束后合并 Prompt；若未来新增“多条款数学推算”，保留 Layer-1 不动，在后面挂低频异步 LLM Layer-2 审计。 |
| **2. 前端契约与防陈旧** | **前端精确键数校验 + `GET` 每次实时重查 `Evidence` `checksum/revision` + 断网 `pending/recover` 绝不重发** | **前端忽略未知字段 + 信任历史缓存快照 + 断网自动重试 POST** | 断网自动重发新请求键会产生僵尸重复计费任务；忽略未知字段会让残缺数据结构静默上屏；不重查原文会让撤回文件继续展示 | **代价**：**每次前端轮询（每 800ms 一次）`GET /{taskId}` 只要快照里有 `result`，都要对至多 8 条证据调一次 `OriginalReader` 查库核对**，并发涨 10 倍时读库 QPS 会明显上升。**演进**：高并发下可给 `knowledge_source` / `knowledge_chunk` 版本号与撤回状态加一层极短 TTL（如 3～5 秒）内存/Redis 失效事件缓存，或用版本号广播清缓存，既保留实时撤回又能把 `OriginalReader` 读库压力降掉 90%。 |
| **3. 可观测性与审计落库** | **`V26` 单任务主表加 3 列 + `task_audit_events` 加 `turn_id/run_id` + 分层 `attempt_delta/turn_summary` JSON** | **全套 Micrometer/Prometheus + OTel + 独立多张检索/调用宽表** | 不改 `pom.xml` 无额外中间件依赖，一条 SQL 就能按 `task_id/turn_id` 精确对账三模型 Token、延迟分位数和 Top-K 分数 | **代价**：`detail_json` 靠文本 JSON 解析，表涨到数百万行时全表 JSON 聚合统计会变慢。**演进**（`ADR-012`）：`task_audit_events` 超 500 万行时迁 `JSONB` 建 GIN 索引与冷热分区归档，并叠加 Actuator/Prometheus 做实时大盘告警。 |

---

## 四、【面试官三层连环追问（含高分回答与扣分点）】

### 追问组 A：确定性核验、`spanIds` 升级与“语义盲区”

- **L1（原理核实）：`DeterministicCitationVerifier` 具体核验哪几条规则？我看最新代码让大模型只选 `spanIds` 不抄原文了，这是为什么？这样改完还需不需要保留核验器？**
  - **面试官想听的核心点**：`ADR-016` 为什么要引入 `PassageSpanIndexer` + `spanIds`；同时点明回填后依然必须全量跑原有的 4 大类确定性核验不变量。
  - **高分口语化回答示范**：“早期确实是让模型抄写原文 `quote`，但长条款容易漏字、丢换行引发无谓重写。所以在 `main` 分支最新代码里，我们先用 `PassageSpanIndexer` 在门控后把原文按句末标点和编号项切成可逆的 `P1-S1`、`P1-S2` 句段（小于 8 个非空白字符的碎片自动并进邻段），大模型只涂答题卡返回 `spanIds`，服务端再用 `mergeAdjacent` 把连续句段无损拼起来回填真实正文和 UTF-16 偏移。  
    **但核验器不仅不能删，还得更严格！** `verifyWithSpans` 干五件事：**第一**，抓格式和编造，吐旧字段报 `INVALID_SPAN_CITATIONS`，乱编 ID 报 `UNKNOWN_SPAN_ID`；**第二**，核对条款号一致（`CLAUSE_NO_MISMATCH`）；**第三**，年级防污染，既查引用片段的 `applicableCohorts`，又用正则扫 `statement` 正文有没有夹带原文没出现的异年级字样（`CROSS_COHORT_PASSAGE` / `CLAIM_COHORT_CONTAMINATION`）；**第四**，条款号归因，扫描结论正文里的所有‘第 X 条’，必须在所引原文里确实出现过（`UNGROUNDED_CLAUSE_REFERENCE`）；**第五**，复核长度和精确 UTF-16 区间。首次不通过给 1 次带具体错误码的重试，再不过直接转 `FAIL_SAFE_DEGRADED`。”
  - **常见扣分雷区**：回答成“大模型自己抄写 `quote`”（没看当前 `main` 最新代码 `PassageSpanIndexer`），或者以为改用 `spanIds` 之后就不用 `DeterministicCitationVerifier` 了（错，条款号归因、跨年级污染、非法 ID 全靠它抓）。

- **L2（极端翻车施压）：考你一个最毒的边界：假如有条校规写的是“补考仍不及格者，只能重修，不得再申请补考”，模型如实选对了这句的 `spanIds`，但在 `statement` 里总结成“首次期末挂科也不能申请补考”。你的 `DeterministicCitationVerifier` 能拦住这种胡说吗？另外，`LLM_ABSTAIN` 和 `FAIL_SAFE_DEGRADED` 在业务语义和任务状态上有什么不同？**
  - **面试官想听的核心点**：坦诚承认确定性核验的“适用前提外推盲区”（`ADR-016` Q15/Q24），并准确区分 `ABSTAIN`（`RESOLVED`）与 `FAIL_SAFE`（`FAILED`）。
  - **高分口语化回答示范**：“实话实说：**纯代码核验器拦不住这一个！** 因为它选的 `spanIds` 是真的、条款号是对的、也没有跨年级词面污染，词面忠实度 100% 合格，但逻辑上把‘补考不及格’的禁则越界外推到了‘首次不及格’上。这恰好就是我们最近在 `ADR-016` 里专门做 Q15/Q24 对照实验发现的问题——目前我们在测试桩里加了考核状态适用性约束提示（明确区分首次不及格、取消资格、补考不及格和缺考，缺乏直接规定时写进 `unaddressed_gaps`），等真实在线环境对比确认不会误杀正常可答题之后，再独立合入生产 `SYSTEM_PROMPT`。  
    至于第二个问题区别特别大：**`LLM_ABSTAIN` 是‘正常结案的礼貌拒答’**，模型核对检索条文后确认手册没覆盖这个诉求，系统返回 **`TaskStatus.RESOLVED` + `AgentRunState.INCOMPLETE`**，证据为空，给学生明确指引去教务处咨询；而 **`FAIL_SAFE_DEGRADED` 是‘执行或防幻觉拦截失败’**（模型超时/429、或者两次核验不过），任务状态是 **`TaskStatus.FAILED` + `AgentRunState.FAILED`**、`coverage=NONE`，但会用 `EvidenceRole.SCOPE` 最多附带 3 条检索到的校规原文给学生自己对照看，绝不吐未证实的自然语言结论。”
  - **常见扣分雷区**：吹牛说“我们的核验器什么幻觉都能拦住”；或者把 `ABSTAIN` 也说成 `FAILED`。

- **L3（架构拷打与代价反问）：既然纯规则挡不住“适用前提外推”，未来如果还要支持“学分自动加减计算、跨多条校规综合推理”，你觉得这套零 LLM 裁判的核验架构还撑得住吗？怎么演进才不会让延迟和成本翻倍？**
  - **面试官想听的核心点**：Layer-1（毫秒级硬核验）不可取代 + 旁路/分层/轻量专门验证器思路（NLI 小模型或条件式二层裁判）。
  - **高分口语化回答示范**：“Layer-1 确定性核验永远是基座，因为不管上面加什么推理，‘引文是不是出自白名单、UTF-16 偏移对不对、条款号有没有瞎编’永远应该用 0.08 毫秒确定性代码算，绝不该花钱找大模型猜。至于未来新增的**跨条款计算或前提推理越界**，我认为不能上来就全量串行挂第二个 `qwen-plus`（那样每题固定翻倍耗时），可以分三步走：**第一**，把高频高危的适用前提（像 Q15/Q24 的四种考核状态、课程类型）做进结构化槽位和 Prompt 约束里先防住；**第二**，数值加减类规则可以抽成结构化公式或让模型输出运算表达式，由 Java 代码算术核对；**第三**，只对‘命中高风险关键词、且跨了多条证据、或处于边界条件’的小部分请求（比如 10%），在异步发布前或旁路触发一次轻量 NLI（自然语言推理）或专门小模型做蕴含关系检查（Entailment Check），既控住了延迟和成本，又补齐了语义防线。”
  - **常见扣分雷区**：要么主张“全删了直接全用大模型审大模型”，要么坚持“只用正则硬写死所有中文语义推理”。

---

### 追问组 B：前端状态安全、幂等恢复与实时撤回

- **L1（原理核实）：学生在网页点下“提交”或“回复澄清”后突然断网，浏览器没收到结果，为什么前端不能自动重试提交？你们是怎么设计 `pending`、`abandonedRequest` 和 `recover()` 的？**
  - **面试官想听的核心点**：`clientRequestId` 在提交前就已经在前端生成好；区分“确定没受理”和“受理结果未知”，绝不制造重复任务。
  - **高分口语化回答示范**：“因为在发起 POST 请求前，前端 `rule-task-workflow.js` 就已经用 `keyFactory()` 生成了一个固定的 `clientRequestId`。断网或者收到无状态码的 `NETWORK_UNAVAILABLE / BAD_RESPONSE` 时，前端根本不知道服务端是**根本没收到**，还是**已经受理建单写进数据库了、只是回执丢在路上了**。如果自动换新键重试会创建重复工单；哪怕带原键盲目重复打 POST 也可能刚好撞在网络恢复的并发窗口里。  
    所以我们的原则是**把‘结果未知’当成可能已受理**：立刻把动作和原 `clientRequestId` 记进 `state.pending`，界面提示‘受理结果尚未确认，请按原请求查询’。之后点重试触发 `recover()`，去调只读的 `GET /tasks/requests/{action}/{requestId}`，直接把后端幂等表里已经存下的那张 `Accepted` 受理单取回来接上轮询！如果用户不想再等这笔未知的请求、想直接问别的新问题，点放弃时会调 `abandonPending()`，把这笔请求转移到 `state.abandonedRequest`（原请求键依然留着随时可查），清空 `pending` 让用户用新生成的 `clientRequestId` 开新任务。”
  - **常见扣分雷区**：以为断网重试直接重新调 `POST /tasks` 就行（如果重新生成 key 必然重复创建任务；且前端 `mutate()` 明确在 `pending` 存在时锁死不重发，只走 `lookup` 幂等查询）。

- **L2（极端翻车施压）：学生已经查完答案并且页面开着，后台发现某条校规有误刚把它撤回（`SUPERSEDED` 或撤稿）了。接下来会发生什么？如果这名学生还同时在另一个浏览器标签页登出了账号、或者点了两个不同的原文高亮按钮且第一个响应慢后返回呢？**
  - **面试官想听的核心点**：`GET /{taskId}` 与 `GET /{taskId}/originals/{token}` 的全量 `currentEvidence` 复核、`409 TASK_EXPIRED` 触发前端清理撤回、`session.state.epoch` 清场、`originalGeneration` 代际防串。
  - **高分口语化回答示范**：“这三个场景在控制器和前端状态机里都有精确防线：**第一，资料被撤回**：只要学生刷新、轮询 `GET /{taskId}`，或者点开右侧原文 `GET /{taskId}/originals/{token}`，控制器都在锁外遍历快照里的每一条 `Evidence` 调 `currentEvidence()`，跟库里最新记录比对 `sourceId、chunkId、revision、checksum、起止位置和引文文本`。因为原件已被撤回，校验失败立刻返回 `409 TASK_EXPIRED`；前端 `refresh()` 或 `openOriginal()` 一收到 `404/409`，马上清除 `history` 记录、`reset()` 清空旧结论，置 `evidenceUnavailable = true`，绝不继续展示已失效校规。  
    **第二，另开标签页切换/登出账号**：我们的认证每次请求都过 `PreviewIdentityRepository.requireCurrent` 并校验 Session 里的 `Owner(actorId, sessionNonce)`；前端 `watch(() => session.state.epoch)` 只要发现身份代际变化，会同步调用 `reset()` 把面板和内存里的原题预览 `WeakMap` 一并清空，`LOGOUT / IDENTITY_CHANGED` 时还会清空本地历史。  
    **第三，连续点两条原文发生乱序返回**：前端每次点 `openOriginal` 都会递增 `originalGeneration` 局部变量，等请求回来如果 `originalRound !== originalGeneration`，直接当成过期响应静默丢弃，不会把第一条慢回来的原文盖到第二条面板上。”
  - **常见扣分雷区**：漏掉 `GET /{taskId}` 本身也会检查全部 `Evidence`（以为只有点 `GET /originals/{token}` 才会触发 `409`）；或者没注意前端对 `404/409` 和普通网络错误的**差异化处理**（普通网络抖动只写 `originalError` 或提示继续查询，**保留**旧结果；只有 `404/409` 才当成**撤回信号**清空现场）。

- **L3（架构拷打与代价反问）：我算一笔账：现在前端每 800 毫秒轮询一次 `GET /{taskId}`，而 `GET /{taskId}` 每次如果快照有 `result`（比如 `ACTIVE` 带着上一轮旧结果或者终态刷新），都要把快照里所有 `Evidence` 拿去调一遍 `OriginalReader` 核对数据库。并发涨 10 倍，这岂不是把读库拖死了？**
  - **面试官想听的核心点**：看透 `ACTIVE` 带着 `previousResult` 时轮询触发 `currentEvidence` 的读库放大风险，给出合理的分级缓存或版本号比对优化。
  - **高分口语化回答示范**：“您指出的这个问题非常真实！目前控制器的确在每次 `GET /{taskId}` 时只要 `snapshot.result() != null` 就会遍历最多 8 条证据去调 `currentEvidence()`，而且在第二轮澄清跑的过程中（`ACTIVE` 态保留着上轮 `previousResult`），每 800ms 轮询一次都会查库复核，在单机演示阶段没压力，但如果同时几百人在线轮询、并发涨十倍，这部分的无效重复读库占比会很大。  
    演进上很好优化，有两步几乎零风险的解法：**第一步**，`OriginalReader` 在查询时把多条 `chunkId` 合并成单条批量 `WHERE chunk.id = ANY(?)` 查询（避免循环 8 次产生 N+1 查询）；**第二步**，校规的发布与撤回属于**极低频事件**（一天最多一两次），完全可以维护一个全局单调递增的“校规知识库版本水印”（或按 `sourceId` 在本地缓存 + 短 TTL 1～3 秒，或者后台一撤回资料立刻发送一条清理缓存的本地/Redis 事件），快照读写时只要水印没变就直接放行，一旦后台撤回资料更新了水印，1 秒内全集群立刻回到实时查库拦截 `409 TASK_EXPIRED`——这样能把 95% 以上的读库压力砍掉，同时照样守住撤回红线。”
  - **常见扣分雷区**：死咬“绝对不能用任何缓存”，或者干脆说“那就删掉 `GET /{taskId}` 的实时复核只查一次”（那样会破坏撤回一致性红线）。

---

## 五、【本讲 3 句人话总结 + 对应必看源码清单】

### 3 句大白话总结
1. 最新 `main` 分支靠 **`PassageSpanIndexer` 给原文编 `P<n>-S<n>` 句段号**，把“逐字抄写”从 AI 手里接回服务端，再用 **`DeterministicCitationVerifier.verifyWithSpans`（0.08ms）** 死死盯住非法 ID、条款号归因和跨年级污染。
2. 核验不过只给 **1 次重写机会**，再不过或调模型报错立刻走 **`FAIL_SAFE_DEGRADED`（任务 `FAILED`，只通过 `SCOPE` 附最多 3 条原文）**；同时严格区分 **`LLM_ABSTAIN`（`RESOLVED`）** 与故障降级，且用 `attempt_delta / turn_summary` 防止 Token 重复记账。
3. 前端拿 **`rule-agent-contract.js` 精确数键防漏字段**，断网用 **`pending / recover()` 按原键查询绝不重发**，后端每次读快照和原文都重验校验和与生效状态，**资料一撤回立刻 `409` 收回旧结论**。

### 本讲对应必看源码清单
1. **[PassageSpanIndexer.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/PassageSpanIndexer.java)**：全文件只有 81 行，精读 `index()` 的最小 8 字符防碎合并和 `mergeAdjacent()` 的相邻区间合并。
2. **[DeterministicCitationVerifier.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/DeterministicCitationVerifier.java)**：重点看 `verifyWithSpans`、`backfillCitations` 与 5 项校验（白名单/条款号/年级/`verifyExactSpan`/条款号归因），对照 `ADR-016` 理解其边界。
3. **[HybridOnlineRuleAgentPipeline.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridOnlineRuleAgentPipeline.java)**：顺着 `runWithinDeadline`（第 151～510 行）走完检索→门控→生成→核验重写→Fail-Safe，再看 `buildTurnSummaryTokenUsageJson`（第 1318 行）防止重复计费。
4. **[RuleAgentTaskController.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/web/RuleAgentTaskController.java)**：精读 `snapshot()`、`original()` 和 `currentEvidence()`（第 102～231 行），看透“发布有效不等于现在仍可展示”。
5. **[rule-task-workflow.js](../../agent/frontend/src/state/rule-task-workflow.js)**：重点看 `refresh()`、`mutate()`、`recover()`、`abandonPending()` 和 `openOriginal()`（第 63～130 行）。
