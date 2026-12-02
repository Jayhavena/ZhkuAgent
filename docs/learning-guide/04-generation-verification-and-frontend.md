# 第 4 讲：怎么不让 AI 胡说，前端怎么不误导学生

> **读完你能回答**：① AI 为什么只填“句子编号”，不自己抄原文？② 程序审稿人具体查什么、查不出什么？③ 断网、换账号、校规被撤回时，页面怎么保证不误导学生？
>
> **建议时间**：45 分钟。

---

## 0. 30 秒速览

经过第 3 讲，手里已经有最多 8 条通过门控的完整条文。接下来对 AI 的态度只有一个词：**不信任**。

```mermaid
flowchart TD
    P["8 条完整条文"] --> I["① 给每句话编号<br/>P1-S1、P1-S2 ..."]
    I --> A["② AI 只能选：能答 / 拒答 / 追问<br/>引用时只填编号"]
    A --> B["③ 程序按编号回填原文"]
    B --> V{"④ 程序审稿<br/>编号真实？年级对？条款号有根据？"}
    V -->|通过| OK["结果交给第 2 讲的短事务 B"]
    V -->|不通过| RW{"已经重写过吗？"}
    RW -->|没有| A
    RW -->|重写过了| FS["Fail-Safe：不给结论<br/>只摆最多 3 条原文"]
```

3 句话记住本讲：

1. **AI 只选编号，原文由程序填**，避免 AI 抄漏字。
2. **审稿人是普通 Java 代码**，毫秒级查编号、年级、条款号；查不过只给一次重写机会。
3. **前端逐字段验收**；断网时**不自动重发**；每次刷新都重新核对原文是否还有效。

---

## 1. 【大白话故事线】从“闭卷填空”到“带高亮的答案”

主线问题：

> **“我是 2023 级学生，挂科两门还能拿到学位证吗？”**

---

### 第 1 步：给原文的每句话贴编号

> **和旧文档不一样的地方**（`ADR-016` 阶段一，实现提交 `c0d9b654`）：旧版让 AI 在 JSON 里自己逐字抄写原文 `quote`。现在改成 AI 只填编号。阶段一已于 2026-12-02 用真实 DashScope 与一次性 PG16.15 完成配对实测（提交 `1393d202`），生产按此口径运行。

**为什么要改**：真实在线测试时（比如 Q14 这种长条文），AI 经常“知道是哪句，但抄的时候漏了一个‘的’字或吞了一个换行”。结果明明没错，却被判为“引文不在原文中”（`QUOTE_NOT_IN_PASSAGE`），白白重写甚至降级。

**在线实测（`1393d202`，真实 DashScope + 一次性 PG16.15）**：Q14 三次首轮通过 **1/3 → 3/3**，生成调用 **5 → 3**，重写 **2 → 0**，Fail-Safe **0 → 0**；五对（Q14 ×3 + Q15 + Q24）总 Token **21,800 → 13,949**，生成耗时 **84,708 → 27,259 ms**。数据库侧只读回放（`transaction_read_only=on`），`rule_agent_task` 与 `task_audit_events` 前后均 **0 → 0**。

**怎么做**（[PassageSpanIndexer.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/PassageSpanIndexer.java)）：发给 AI 之前，程序按中文句末标点（`。！？；`）和编号项（`（一）`、`1、`）把每条原文切成带编号的句子：

```text
[P1-S1] 第二十四条 本科生在校期间累计不及格课程未超过……
[P1-S2] 但因考试作弊受到留校察看及以上处分者，不授予学士学位。
```

**一个贴心细节**：如果某句太短（非空白字符不足 8 个，`MIN_QUOTE_CHARS = 8`），会自动并入相邻句子。这样保证：

- 所有句子拼起来**和原文完全一样**，一个字都不改；
- 单独选中任何一句，都不会因为“引文太短”被拒。

---

### 第 2 步：让 AI 做“结构化选择题”

调用 [DashScopeHttpRuleChatClient.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/DashScopeHttpRuleChatClient.java)：

| 设置 | 值 | 为什么 |
|---|---|---|
| 模型 | `qwen-plus` | — |
| `temperature` | `0.0` | 尽量让输出稳定 |
| `response_format` | `json_object` | 只能输出 JSON |
| 单次超时 | 20 秒 | 还受整轮 110 秒约束 |
| 最多输出 | 1024 tokens | 控制成本 |

`SYSTEM_PROMPT` 要求 AI 只能从三种状态里选一种：

| 状态 | 什么时候用 | 要求 |
|---|---|---|
| `ANSWER`（能答） | 条文能回答问题 | 每条结论只填 `"spanIds": ["P1-S1", "P1-S2"]`，**不准**输出旧的 `citations / quote / clause_no`；多个子问题中没查到的部分，写进 `unaddressed_gaps`，不许硬编 |
| `ABSTAIN`（拒答） | 手册没写，比如问个人实时成绩、研究生规定 | `claims` 留空 |
| `NEED_CLARIFICATION`（追问） | 读完发现“不同课程性质结论相反” | 只能发 1 个追问，给出 2～32 个明确选项，不准重复问已知条件 |

---

### 第 3 步：程序审稿——五项检查

AI 交稿后，**不交给另一个 AI 检查**，而是交给普通 Java 代码 [DeterministicCitationVerifier.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/DeterministicCitationVerifier.java) 的 `verifyWithSpans(...)`。实测平均只要 **0.08 毫秒**（`ADR-008`）。

**什么是“确定性核验”**：同样的输入，永远得到同样的结果。不靠猜，靠逐字比对和规则。

| # | 检查什么 | 抓到时的错误码 | 例子 |
|---|---|---|---|
| 1 | 格式对不对、编号存不存在 | `INVALID_SPAN_CITATIONS`、`UNKNOWN_SPAN_ID` | AI 还在输出旧字段；或编了一个 `P1-S99` |
| 2 | 程序回填原文 | — | 把相邻编号合并（`mergeAdjacent`），截取真实原文，算出精确位置（UTF-16 偏移） |
| 3 | 年级有没有串 | `CROSS_COHORT_PASSAGE`、`CLAIM_COHORT_CONTAMINATION` | 学生是 2023 级，却引用了 2022 级专用条文；或结论里写了“2022 级除外”，但引用的原文里根本没有“2022级”这几个字 |
| 4 | 条款号有没有根据 | `UNGROUNDED_CLAUSE_REFERENCE` | 结论写“根据第十八条”，但引用的原文里找不到“第十八条” |
| 5 | 回填后再逐字复查 | — | 原文匹配、最少 8 个字符、最多 4096 字符 |

**第 2 项的两条合并规则**：

- 单段最长 4096 字符（`MAX_QUOTE_CHARS = 4096`）。
- **跨条款、或中间隔着没选的句子，绝不强行拼接**。比如选了 `P1-S1` 和 `P1-S3`，会生成两段独立的引文，不会把 `P1-S2` 夹进去。

> **比喻边界**：人类审稿人不仅查页码，还能看出“你引对了原文，但理解反了”。代码做不到这一点。
>
> 例子：原文说“**补考**仍不及格者不得再申请补考”，AI 正确引用了这句，却总结成“**首次**挂科也不能补考”。编号是真的、条款号是对的、年级也没串，程序全部放行。
>
> 这正是 `ADR-016` 阶段二（`RuleAgentApplicabilityExperimentTest`）专门研究的边界：程序核验能把“编造引用、位置错误、条款号幻觉、年级污染”清零，但“引用全对、推理把适用条件搞反”只能靠 Prompt 约束或以后的语义审校。2026-12-02 的真实在线 9 对（18 次）对照给出的结论是 **`NO-GO`**：加适用性约束后错误肯定 **2/9 → 3/9**、错误否定 **2/9 → 3/9**、明确可答项误拒 **0/9 → 0/9**、有据细节漏答 **0/9 → 1/9**，首轮通过 **9/9 → 8/9**，总 Token **17,472 → 20,766**，生成耗时 **35,597 → 39,302 ms**。因此生产继续用阶段一的 Prompt，约束只保留为诊断臂。

---

### 第 4 步：审稿不过怎么办？

**① 一次重写机会**（`DEFAULT_MAX_REWRITE_ATTEMPTS = 1`）

首轮不通过（或者 AI 重复追问已知条件、超过 2 轮追问预算），记一笔 `VERIFICATION_RETRY`，把具体错误码（如 `[UNGROUNDED_CLAUSE_REFERENCE] ...`）写进修改提示，用**完全相同的条文和编号**让 AI 重写一次。

**② 还不过，或者 AI 调用本身失败 → Fail-Safe**

第二次仍然不通过，或者调用超时、被限流（429）、鉴权失败（401）、断网，就触发 `FAIL_SAFE_DEGRADED`：

| 项目 | 值 |
|---|---|
| 工单状态 | `TaskStatus.FAILED` + `AgentRunState.FAILED` |
| 覆盖度 | `Coverage.NONE` |
| 结论 | 空（`claims = []`） |
| 给学生看什么 | 从检索结果里挑最多 **3 条**原文，作为 `EvidenceRole.SCOPE`，提示“自动总结没通过安全核验，请直接对照下面的原文” |

原文用 `safeExcerpt()` 截取（最多 800 字，不会把一个汉字的编码劈成两半）。

**千万别混淆这两种情况**：

| | `LLM_ABSTAIN`（AI 拒答） | `FAIL_SAFE`（安全降级） |
|---|---|---|
| 意思 | AI 读完觉得“手册没写这件事” | 系统或核验出了问题，不敢下结论 |
| 工单状态 | `RESOLVED` | `FAILED` |
| 运行状态 | `INCOMPLETE` | `FAILED` |
| 原文 | 无 | 附最多 3 条 `SCOPE` 原文 |

---

### 第 5 步：记账——别把 Token 算重

生成结束后，结果交给第 2 讲的短事务 B 写库。这里有两个可观测性细节（`ADR-012`，[V26 迁移](../../knowledge/src/main/resources/db/migration/V26__add_rule_agent_observability_columns.sql)）：

**① 审计里不存条文正文**

`task_audit_events.detail_json` 记录：在哪一步退出（`intercept_stage`）、各阶段耗时、前 8 条候选（`top_k_candidates`）。但候选**只存元数据**（`chunkId`、条款号、各种分数、是否采用），不存正文。原因：控制体积，也守住原文授权边界。

**② Token 账本不重复计算**

一轮可能有：向量 + 重排 + 第 1 次 AI + 核验失败 + 第 2 次 AI。如果每个事件都写一次“累计 Token”，以后 `SUM()` 会把第 1 次算好几遍。

规则是：

| 事件 | 写什么 |
|---|---|
| `VERIFICATION_RETRY` | 只写这一次的增量，`scope = "attempt_delta"` |
| `FAIL_SAFE_DEGRADED` | 不写 Token（`null`） |
| 终态事件（`TASK_COMPLETED / TASK_WAITING_USER / TASK_FAILED`） | 写**唯一一份**汇总，`scope = "turn_summary"`：向量、重排、AI 输入、AI 输出、总计，以及每次调用的明细 `calls[]` |

---

### 第 6 步：最后一公里——前端和读接口

结果写进数据库了。现在看浏览器（[rule-task-workflow.js](../../agent/frontend/src/state/rule-task-workflow.js)、[rule-agent-contract.js](../../agent/frontend/src/api/rule-agent-contract.js)）和后端读接口（[RuleAgentTaskController.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/web/RuleAgentTaskController.java)）怎么守住最后一道线。

#### ① 逐字段验收

每次收到快照，`validateRuleAgentSnapshot` 都逐层核对字段数量和名称，以及一系列规则：

- `modelAttemptCount` 在 0～5，`toolStepCount` 在 0～6；
- 证据最多 8 条、总共不超过 32768 字节；
- 每个结论至少绑 1 条证据，每个冲突至少绑 2 条。

不符合就抛 `RuleAgentContractError`，不显示。

#### ② 轮询不能“倒退”

前端每 800ms 轮询一次，最长 15 分钟。每次检查：

- `taskId / runId / turnId` 必须一致；
- `version` 不能变小；
- 已经结束的任务，不能在同一版本又变回“未结束”。

#### ③ 提交时断网：不自动重发

```mermaid
stateDiagram-v2
    [*] --> Normal
    state "正常" as Normal
    state "结果未知（pending）" as Pending
    state "已放弃（abandoned）" as Abandoned
    Normal --> Pending: 提交时断网，没收到 202
    Pending --> Normal: 点“查询原请求”recover()，按原编号查回小票
    Pending --> Abandoned: 点“放弃”abandonPending()
    Abandoned --> Normal: 用新编号提新问题（旧编号仍可查）
```

- **为什么不能自动重发**：前端不知道服务器“没收到”还是“收到了只是回执丢了”。如果其实收到了，重发就会生成两张工单。
- **怎么做**：把请求锁进 `state.pending = { action, clientRequestId }`，提示“受理结果尚未确认，请按原请求查询”。
- **恢复**：`recover()` 用**原来的编号**查 `GET /requests/{action}/{requestId}`，把小票找回来。
- **放弃**：`abandonPending()` 把旧请求移到 `state.abandonedRequest`（以后仍能按原编号查到），清空 `pending`，学生可以用新编号提新问题。

#### ④ 换账号、多窗口不串台

- 登录状态里的 `session.state.epoch` 一变（登出或换账号），前端立刻 `reset()` 清空现场。
- 点右侧原文时有一个递增计数 `originalGeneration`。慢回来的旧请求对不上当前计数，直接丢弃，不会覆盖新内容。

#### ⑤ 校规被撤回时，旧结论立刻收回

**场景**：学生 10:00 查完，页面没关。10:05 教务处发现某条校规录错了，把它撤回。10:06 学生刷新页面（`GET /{taskId}`）或点开原文（`GET /{taskId}/originals/{token}`）。

**后端做什么**：每次读取都把快照里的**每一条证据**交给 `currentEvidence()` 重新查库，核对 `sourceId`、`chunkId`、`revision`、`checksum`（SHA-256）、起止位置、引文文本，必须和库里**当前有效且学生可见**的原文完全一致。点原文时还会验证 `originalToken` 确实属于自己这份快照（猜出别人的 token 也看不了）。

**发现原文已撤回或改版**：返回 `409 TASK_EXPIRED`。

**前端收到 404 或 409**：删除本地历史记录、清空旧答案、设置 `evidenceUnavailable = true`，提示“任务或依据已过期，旧结果已撤回，请重新查证”。

> **注意区分**：普通网络抖动**不会**清空结果，只提示稍后重试；只有 404 / 409 才被当作“撤回信号”。

#### ⑥ 离线回放页的样式边界由 CI 死守

学生端（`RuleCheckView.vue`）和离线回放页（`RuleCheckReplayView.vue`，`VITE_ENTRY_MODE=replay`）各有独立视图，但共享部分组件与基础样式，一旦串包回放就不再等价于线上。CI（[agent-eval-chain.yml](../../.github/workflows/agent-eval-chain.yml) + [verify_replay_css.py](../../knowledge/scripts/verify_replay_css.py)）每次都**分别构建两个入口**，然后校验四件事：

- 回放包构建产物 `RuleCheckReplayView-*.css` 必须恰好 1 个常规文件、大小 **6,685 字节**且原始字节 SHA-256 与登记值一致（防止样式被悄悄改动或混入同名目录）；
- 学生包 `assets/` 里必须恰好存在 1 个 `RuleCheckView-*.css` 常规文件（缺失、重复或同名目录报 `STUDENT_VIEW_CSS_MISSING_OR_DUPLICATE`）；
- 学生包 `assets/` 里**不允许**出现任何 `RuleCheckReplayView-*.css`（含同名目录，入口隔离被破坏就直接阻断）；
- 两端共用的 `index-*.css` 必须各恰好 1 个且**逐字节一致**（否则渲染基线已经分叉）。

通过时输出字节数与摘要哈希；失败时只回 `passed: false` 与固定错误码（如 `REPLAY_CSS_SIZE_DRIFT`、`STUDENT_VIEW_CSS_MISSING_OR_DUPLICATE`、`REPLAY_CSS_LEAKED_TO_STUDENT`、`SHARED_INDEX_CSS_MISMATCH`），不输出样式正文或路径细节。

---

## 2. 【不这么写会出什么线上惨案】

### 惨案 1：继续让 AI 抄原文，再用另一个 AI 来检查

| | |
|---|---|
| **偷懒写法** | AI 自己抄 `quote`；再调一次大模型判断“有没有幻觉”（LLM-as-a-Judge） |
| **问题 ①：抄写必然出错** | 长条文两三百字，AI 会把全角逗号抄成半角、把“第（二）款”缩写成省略号。大量正确答案因此重写或降级 |
| **问题 ②：AI 检查 AI 不可靠** | 每次多花约 3.5 秒和一倍 Token（`ADR-008`）；同类模型有相同盲区；它也给不出精确的字符位置，前端没法高亮 |
| **现在怎么挡** | 编号 + 程序回填 + 程序核验 |

### 惨案 2：每个事件都写累计 Token

| | |
|---|---|
| **偷懒写法** | `VERIFICATION_RETRY`、`FAIL_SAFE_DEGRADED`、`TASK_FAILED` 都写当前累计值 |
| **算一笔账** | 第 1 次 800 tokens，第 2 次 900 tokens。三个事件分别写 800、1700、1700 |
| **会发生什么** | 月底 `SUM(total_tokens)` 得到 `4200`，实际只有 `1700`，成本虚高一倍多 |
| **现在怎么挡** | 过程事件只写增量，终态事件写唯一一份汇总 |

### 惨案 3：`GET /{taskId}` 直接返回存好的快照，不重新核对

| | |
|---|---|
| **偷懒写法** | 快照存进 `snapshot_json` 后，每次读取原样返回 |
| **会发生什么** | 学校废止了旧手册，或撤回了含错误的征求意见稿。学生刷新页面，还是看到旧的“肯定答复”。就像网站发了撤稿通知，缓存页还在继续误导 |
| **现在怎么挡** | 每次读取都重新核对 `checksum / revision / 位置`，撤回了就返回 409 |

---

## 3. 【架构选型对比与代价权衡】

| 议题 | 本系统怎么做 | 常见替代做法 | 为什么选当前做法 | 代价 / 以后怎么演进 |
|---|---|---|---|---|
| **引用与防幻觉** | 句子编号（`spanIds`）+ 程序回填 + 程序核验（0.08ms）+ 1 次重写 + `SCOPE` Fail-Safe | AI 抄 `quote` + 模糊匹配放宽；或 AI 检查 AI | 抄写必然漏字；模糊匹配会漏掉关键数字被改；AI 互检又贵又慢（+3.5 秒），也给不出精确高亮位置 | **代价**：程序只能保证“字面忠实 + 年级和条款号不乱”，**保证不了推理正确**（比如把“补考不及格”外推到“首次不及格”）；句子切分对奇怪标点敏感。**演进**：适用性约束已完成真实在线 9 对复核（`ADR-016` 阶段二判 **`NO-GO`**：错误肯定/否定都从 `2/9` 升到 `3/9`），生产保持阶段一 Prompt，须待 §5 反事实用例满足“错误肯定与错误否定归零、明确可答项无误拒，且引用核验与生成预算可接受”再重评；以后有“跨多条推算”需求时，保留程序核验不动，在后面加低频的异步 AI 二审 |
| **前端合同与防过期** | 逐字段校验 + 每次读取重新核对证据 + 断网不重发 | 忽略未知字段 + 信任缓存 + 断网自动重试 POST | 自动重发会产生重复工单；忽略字段会让残缺数据上屏；不重新核对会让撤回的条文继续显示 | **代价**：每 800ms 轮询一次，只要快照里有结果，就要对最多 8 条证据查库核对。并发涨 10 倍时读库压力明显上升。**演进**：给条文的版本和撤回状态加 3～5 秒短缓存，或撤回时广播清缓存，读库压力可降低约 90%，仍能及时撤回 |
| **可观测性** | `V26` 给任务表加 3 列，审计表加 `turn_id / run_id`，Token 分 `attempt_delta / turn_summary` 两层 | Prometheus + OpenTelemetry + 多张宽表 | 不加依赖、不加中间件；一条 SQL 就能按 `task_id / turn_id` 对账三种模型的 Token、延迟和候选分数 | **代价**：`detail_json` 是文本 JSON，表到几百万行时聚合统计会慢。**演进**（`ADR-012`）：审计表超过 500 万行时改用 `JSONB` + GIN 索引并按冷热分区，再接 Actuator / Prometheus 做实时告警 |

---

## 4. 【面试官三层连环追问】

> 先按骨架自己说，再展开对照口语示范。

### 追问组 A：程序核验与它的盲区

#### L1 原理：核验器查哪几项？为什么改成只填编号？改了之后核验器还要吗？

**考点**：`ADR-016` 的动机；回填后核验依然必须完整执行。

**答题骨架**：
1. 改编号的原因：AI 抄长条文会漏字，导致正确答案被误判。
2. 做法：`PassageSpanIndexer` 切句编号（太短的并入邻句）→ AI 只填编号 → `mergeAdjacent` 回填原文和偏移。
3. 核验器**更不能删**，五项：格式与编号 → 条款号一致 → 年级污染 → 条款号有根据 → 长度与位置复查。
4. 首次不过给 1 次重写，再不过就 Fail-Safe。

<details>
<summary>展开：口语示范</summary>

“早期是让模型抄原文 `quote`，但长条款容易漏字、丢换行，造成无谓重写。所以现在的 `main` 先用 `PassageSpanIndexer` 在门控后把原文按句末标点和编号项切成 `P1-S1`、`P1-S2`，不足 8 个非空白字符的碎片并入邻句。模型只返回 `spanIds`，服务端用 `mergeAdjacent` 把连续句子拼起来，回填真实原文和 UTF-16 偏移。

核验器不但不能删，还得更严。`verifyWithSpans` 做五件事：第一，抓格式和编造，吐旧字段报 `INVALID_SPAN_CITATIONS`，乱编编号报 `UNKNOWN_SPAN_ID`；第二，条款号一致性 `CLAUSE_NO_MISMATCH`；第三，年级污染，既查引用片段的适用年级，又扫结论正文里有没有原文中没出现的年级字样；第四，条款号必须有根据，结论里每个‘第 X 条’都要在所引原文中出现，否则 `UNGROUNDED_CLAUSE_REFERENCE`；第五，复查长度和精确区间。首次不过给 1 次带错误码的重写，再不过转 `FAIL_SAFE_DEGRADED`。”

</details>

**扣分雷区**：还说“AI 自己抄 `quote`”（没看最新代码）；以为改成编号后就不需要核验器了。

#### L2 施压：原文“补考仍不及格者不得再申请补考”，AI 选对了编号，却总结成“首次挂科也不能补考”。能拦住吗？`LLM_ABSTAIN` 和 `FAIL_SAFE` 有什么区别？

**考点**：坦诚承认盲区（`ADR-016` 阶段二的 Q15 / Q24 对照与 `NO-GO` 结论）；准确区分两种结果。

**答题骨架**：
1. **拦不住**。编号真实、条款号对、年级没串，字面完全合格，错在逻辑外推。
2. 应对：`ADR-016` 阶段二在测试桩里试过“考核状态适用性”约束（区分首次不及格、取消资格、补考不及格、缺考；没有直接规定就写进 `unaddressed_gaps`），但 2026-12-02 真实在线 9 对（18 次）复核判为 **`NO-GO`**：错误肯定与错误否定都从 `2/9` 升到 `3/9`，还多出一次重写、总 Token 从 `17,472` 涨到 `20,766`。所以生产 Prompt 不采用，须等 `ADR-016` §5 的反事实用例满足“错误肯定/否定归零、明确可答项无误拒，且引用核验与生成预算可接受”后再评。
3. `LLM_ABSTAIN`：正常结案，`RESOLVED + INCOMPLETE`，无证据。
4. `FAIL_SAFE`：故障拦截，`FAILED + FAILED`，`coverage = NONE`，附最多 3 条 `SCOPE` 原文。

<details>
<summary>展开：口语示范</summary>

“实话说，纯代码核验拦不住这一个。它选的编号是真的、条款号是对的、也没有年级字样污染，字面忠实度完全合格，但逻辑上把‘补考不及格’的禁止规定外推到了‘首次不及格’。这正是我们在 `ADR-016` 里用 Q15、Q24 做对照实验发现的问题。阶段二在测试桩里加了考核状态适用性约束，明确区分首次不及格、取消资格、补考不及格和缺考，缺乏直接规定时写进 `unaddressed_gaps`。但 2026-12-02 用真实在线 9 对、18 次运行做了成对复核，结论是 **`NO-GO`**：错误肯定和错误否定都从 `2/9` 变成 `3/9`，明确可答项误拒虽然还是 `0/9`，却新出现 `1/9` 有据细节漏答，首轮通过从 `9/9` 掉到 `8/9`，总 Token 从 17,472 涨到 20,766，耗时从 35,597 ms 涨到 39,302 ms。所以生产继续用阶段一的 Prompt，这个约束只留在实验测试里做诊断；要重启得按 ADR §5 的复议条件，先用不同检索结果和多轮重检的反事实用例把错误肯定、错误否定都压到零，同时保证明确可答项无误拒且引用核验与生成预算可接受。

第二问区别很大。`LLM_ABSTAIN` 是正常结案的礼貌拒答：模型核对条文后确认手册没覆盖，返回 `RESOLVED + INCOMPLETE`，证据为空，引导学生去问教务处。`FAIL_SAFE_DEGRADED` 是执行或核验失败，比如模型超时、429，或者两次核验不过，状态是 `FAILED + FAILED`、`coverage=NONE`，但会用 `EvidenceRole.SCOPE` 附最多 3 条原文让学生自己对照，绝不输出未经证实的结论。”

</details>

**扣分雷区**：吹“我们的核验器什么幻觉都能拦”；把 `ABSTAIN` 说成 `FAILED`。

#### L3 拷打：以后要支持“学分自动加减”“跨多条综合推理”，零 AI 裁判的架构还撑得住吗？怎么演进才不让延迟和成本翻倍？

**考点**：程序核验作为底座不可替代；分层、旁路、按需加语义检查。

**答题骨架**：
1. 程序核验永远是底座：引文是否来自白名单、位置对不对、条款号有没有编，都该用 0.08ms 的代码查，不该花钱让 AI 猜。
2. 不要全量串行再加一个 AI（每题延迟翻倍）。分三步：
   - 把高频高危的适用条件做成结构化槽位和 Prompt 约束；
   - 数值计算让 AI 输出表达式，由 Java 算；
   - 只对高风险的小部分请求（如约 10%），旁路触发轻量 NLI 或小模型做蕴含检查。

<details>
<summary>展开：口语示范</summary>

“确定性核验永远是基座。不管上面加什么推理，‘引文是不是出自白名单、偏移对不对、条款号有没有瞎编’都应该用 0.08 毫秒的代码算，不该花钱让大模型猜。至于跨条款计算或前提外推，我不会一上来全量串行再挂一个 `qwen-plus`，那样每题耗时都翻倍。可以分三步：第一，把高频高危的适用前提，比如 Q15/Q24 的四种考核状态、课程类型，做进结构化槽位和 Prompt 约束先防住；第二，数值加减类规则让模型输出运算表达式，由 Java 代码核算；第三，只对命中高风险关键词、跨多条证据或处于边界条件的小部分请求，比如 10%，在发布前或旁路触发一次轻量 NLI 或专门小模型做蕴含检查。这样既控住延迟和成本，又补上语义防线。”

</details>

**扣分雷区**：主张“全部改成 AI 审 AI”；或者坚持“用正则写死所有中文语义推理”。

---

### 追问组 B：前端安全、断网恢复与实时撤回

#### L1 原理：提交时断网，为什么前端不能自动重试？`pending`、`abandonedRequest`、`recover()` 怎么设计的？

**考点**：编号在提交前就生成；区分“确定没受理”和“结果未知”。

**答题骨架**：
1. 提交前 `keyFactory()` 已生成固定的 `clientRequestId`。
2. 断网时不知道服务器收没收到。换新编号重试会重复建单；原编号盲目重发也可能撞上并发窗口。
3. 原则：**结果未知 = 可能已受理**。记进 `state.pending`，提示按原请求查询。
4. `recover()`：调只读的 `GET /tasks/requests/{action}/{requestId}`，找回原小票。
5. `abandonPending()`：旧请求移到 `abandonedRequest`（仍可查），清空 `pending`，用新编号提新问题。

<details>
<summary>展开：口语示范</summary>

“发 POST 之前，`rule-task-workflow.js` 已经用 `keyFactory()` 生成了固定的 `clientRequestId`。断网或收到没有状态码的 `NETWORK_UNAVAILABLE / BAD_RESPONSE` 时，前端不知道服务器是根本没收到，还是已经建单了只是回执丢了。如果换新编号重试会建出重复工单；即使带原编号盲目重发，也可能刚好撞上网络恢复的并发窗口。

所以原则是把‘结果未知’当成‘可能已受理’：把动作和原编号记进 `state.pending`，界面提示‘受理结果尚未确认，请按原请求查询’。之后点重试触发 `recover()`，调只读的 `GET /tasks/requests/{action}/{requestId}`，把防重表里存好的那张受理单取回来接上轮询。如果用户不想等了要问新问题，点放弃调 `abandonPending()`，把这笔请求移到 `state.abandonedRequest`，原编号还能随时查，然后清空 `pending`，用新编号开新任务。”

</details>

**扣分雷区**：以为断网后重新调 `POST /tasks` 就行。实际上 `pending` 存在时 `mutate()` 会锁住，不重发，只走只读查询。

#### L2 施压：页面开着时校规被撤回，会怎样？同时另一个标签页登出了，或者连点两条原文、第一个响应慢回来呢？

**考点**：读接口的全量证据核对、409 触发清理、`epoch` 清场、`originalGeneration` 防乱序。

**答题骨架**：
1. **撤回**：刷新、轮询或点原文时，`currentEvidence()` 逐条核对 → 返回 `409 TASK_EXPIRED` → 前端清历史、`reset()`、`evidenceUnavailable = true`。
2. **登出 / 换账号**：每次请求都过 `PreviewIdentityRepository.requireCurrent` 和 `Owner` 校验；前端监听 `session.state.epoch`，变化就 `reset()`，`LOGOUT / IDENTITY_CHANGED` 时清空本地历史。
3. **乱序**：每次点原文 `originalGeneration` +1，回来时对不上就丢弃。

<details>
<summary>展开：口语示范</summary>

“三个场景都有防线。第一，资料被撤回：只要学生刷新、轮询 `GET /{taskId}`，或者点开原文 `GET /{taskId}/originals/{token}`，控制器都在锁外逐条调 `currentEvidence()`，和库里最新记录比对 `sourceId、chunkId、revision、checksum`、起止位置和引文。原件已撤回，校验失败就返回 `409 TASK_EXPIRED`；前端 `refresh()` 或 `openOriginal()` 一收到 404/409，马上清除历史、`reset()` 清空旧结论，设 `evidenceUnavailable = true`。

第二，另一个标签页登出或换账号：每次请求都经过 `PreviewIdentityRepository.requireCurrent` 并校验 Session 里的 `Owner(actorId, sessionNonce)`；前端 `watch(() => session.state.epoch)` 发现身份代际变化，就同步 `reset()`，把面板和内存里的预览一起清掉，`LOGOUT / IDENTITY_CHANGED` 时还会清空本地历史。

第三，连点两条原文乱序返回：每次 `openOriginal` 都递增 `originalGeneration`，请求回来如果编号对不上当前值，就当过期响应丢掉，不会把慢回来的第一条盖到第二条上。”

</details>

**扣分雷区**：以为只有点原文才会触发 409（其实 `GET /{taskId}` 也会核对全部证据）；没注意前端对 404 / 409 和普通网络错误的**区别处理**（普通网络错误保留旧结果）。

#### L3 拷打：前端每 800ms 轮询，每次都要核对最多 8 条证据，并发涨 10 倍不是把读库拖垮了吗？

**考点**：看到读放大风险，给出低风险优化。

**答题骨架**：
1. 承认：只要 `snapshot.result() != null` 就会核对，第二轮运行期间（`ACTIVE` 带着旧结果）每 800ms 都查一次。单机演示没问题，几百人同时在线就明显浪费。
2. 优化一：8 条证据合并成一次批量查询（`WHERE chunk.id = ANY(?)`），消除 N+1。
3. 优化二：发布和撤回是极低频事件，维护一个全局“知识库版本水印”或按 `sourceId` 加 1～3 秒短缓存，撤回时更新水印或广播清缓存。水印不变就放行，变了就回到实时核对。

<details>
<summary>展开：口语示范</summary>

“这个问题很真实。控制器确实每次 `GET /{taskId}` 只要 `snapshot.result() != null` 就会遍历最多 8 条证据调 `currentEvidence()`。第二轮澄清运行期间，`ACTIVE` 状态带着上轮的 `previousResult`，每 800ms 轮询都会查库。单机演示没压力，但几百人同时在线、并发涨十倍，这部分重复读库会很多。

优化很简单，有两步低风险的做法：第一，`OriginalReader` 把多个 `chunkId` 合并成一次 `WHERE chunk.id = ANY(?)` 批量查询，避免循环 8 次；第二，校规发布和撤回一天最多一两次，完全可以维护一个全局单调递增的知识库版本水印，或者按 `sourceId` 做 1～3 秒的短缓存，后台一撤回就更新水印或发一条清缓存事件。水印没变就直接放行，变了就回到实时查库，1 秒内照样能返回 409。这样能砍掉绝大部分读库压力，同时守住撤回红线。”

</details>

**扣分雷区**：死守“绝对不能用缓存”；或者说“那就只在第一次核对，以后不查了”（破坏撤回一致性）。

---

## 5. 【3 句人话总结 + 必看源码清单】

### 3 句话

1. **`PassageSpanIndexer` 给原文编号，AI 只选编号**，原文由程序回填；再用 **`DeterministicCitationVerifier.verifyWithSpans`（0.08ms）** 盯住假编号、无根据的条款号和年级污染。
2. 核验不过**只给 1 次重写**；再不过或调用出错就 **Fail-Safe（`FAILED`，只附最多 3 条原文）**；分清 **AI 拒答（`RESOLVED`）** 和安全降级；Token 用 **`attempt_delta / turn_summary`** 防重复计算。
3. 前端**逐字段验收**；断网用 **`pending / recover()` 按原编号查询，不重发**；每次读取都**重新核对原文**，撤回了就 **409 收回旧结论**。

### 必看源码（按顺序）

| 顺序 | 文件 | 先看什么 |
|---|---|---|
| 1 | [PassageSpanIndexer.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/PassageSpanIndexer.java) | 只有约 80 行：`index()` 的短句合并、`mergeAdjacent()` 的相邻合并 |
| 2 | [DeterministicCitationVerifier.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/DeterministicCitationVerifier.java) | `verifyWithSpans`、`backfillCitations` 和五项检查 |
| 3 | [HybridOnlineRuleAgentPipeline.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridOnlineRuleAgentPipeline.java) | 顺着 `runWithinDeadline` 走完：检索 → 门控 → 生成 → 核验 → 重写 → Fail-Safe；再看 `buildTurnSummaryTokenUsageJson` |
| 4 | [RuleAgentTaskController.java](../../knowledge/src/main/java/com/zhku/knowledge/ruleagent/web/RuleAgentTaskController.java) | `snapshot()`、`original()`、`currentEvidence()`：发布时有效 ≠ 现在仍可展示 |
| 5 | [rule-task-workflow.js](../../agent/frontend/src/state/rule-task-workflow.js) | `refresh()`、`mutate()`、`recover()`、`abandonPending()`、`openOriginal()` |

---

## 6. 闭卷自测

<details>
<summary>1. AI 选了 P1-S1 和 P1-S3（没选 P1-S2），最终会生成几段引文？</summary>

两段。`mergeAdjacent` 只合并相邻且同一条款的句子，中间隔着没选的句子就不拼接。两段证据都可以绑到同一个结论上。

</details>

<details>
<summary>2. 结论里写了“根据第十八条”，但引用的原文里没有“第十八条”，会怎样？</summary>

核验报 `UNGROUNDED_CLAUSE_REFERENCE`。首次会带着错误码让 AI 重写一次；再不过就 Fail-Safe。

</details>

<details>
<summary>3. 页面上前端收到普通网络错误和收到 409，处理有什么不同？</summary>

普通网络错误：保留旧结果，提示稍后重试。409（或 404）：视为撤回信号，清空历史和旧答案，设 `evidenceUnavailable = true`。

</details>
