# 第 3 讲：系统怎么“翻书找条文”

> **对应基线**：`main` 分支（`d65ca06e`）。上一讲我们已经安全走出数据库事务、站到了查证起跑线上。这一讲咱们走进档案室，看系统怎么在 1,281+ 份全量校规手册里“又快又准地找到那一条”，以及搜出来不对劲时怎么当机立断拒答或追问。

---

## 一、【大白话故事线】图书馆老馆长找校规的 6 步神操作

现在轮到找书员 [PgHybridRuleRetriever.java](../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/PgHybridRuleRetriever.java) 帮这位同学翻手册了。咱们依然用**“我是 2023 级学生，挂科两门还能拿到学位证吗？”**为主线，并在关键岔路口演示“问偏了”、“两路都断网”以及“没报年级导致校规打架”三个变体。

### 第 0 步（入库前就做好的准备）：怎么切书才不会“断章取义”？
很多新手做 RAG，喜欢直接把 PDF 每 450 个字一刀切，前一段重叠 50 字（固定滑窗）。但在校规里这会出人命！  
举个例子，某条学位规定写着：“*……本科生在学期间累计不及格课程未超过规定门数且补考重修后达到要求者，授予学士学位。**但因考试作弊受到留校察看及以上处分、或累计未通过必修学分超过 X 学分者除外**。*”  
如果机械按 450 字一刀劈开，前半段说“可以拿学位证”进了切片 1，后半段“但……除外”被劈进了切片 2！学生问挂科两门能不能拿证，向量检索只找回切片 1，AI 看完直接告诉作弊的学生“可以拿证”！

所以入库切书员 [StructuredRuleChunker.java](../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/StructuredRuleChunker.java) 采用了**“父子切片 + 但书强绑定”**：
1. 先洗掉 PDF 目录页（`DOT_LEADER_LINE` 点引线）和高频重复的页眉页脚；
2. 严格按**“第 X 编 / 第 X 章 / 第 X 节 / 第 X 条”**切出完整一条规章，作为**父条款（`PARENT`）**完整保存；
3. 只有当这条父条款超过 `DEFAULT_MAX_CHILD_CHARS = 450` 个字符时，才把它拆成几个**子切片（`CHILD`）**用于检索定位。最关键的是，`mergeProvisosAndEnumerations()` 只要看到**“但 / 但是 / 其中 / 除外 / 前款 / 有下列情形 / （一） / 1、”**这些转折（“但书”）和列举项，就**死死把它们粘在前面的主句上**，绝不允许单独拆走！
4. 数据库 [V25 迁移](../../knowledge/src/main/resources/db/migration/V25__add_structured_rule_chunk_and_hybrid_retrieval.sql) 还规定：`PARENT` 不允许指向别的 `PARENT` 形成套娃，建向量只给**叶子切片**（有儿子的看儿子，没儿子的看整条父条款）建索引卡片。

### 第 1 步：兵分两路翻手册（向量路 + 词法路，各拿 32 张卡片）
提问进来，管线先在 `HybridSlotGapAnalyzer` 里提炼出条件 `cohort = "2023"`。注意，下面**第一条外调依旧在事务之外**：

1. **A 路：按意思找（向量检索 + `hnsw.iterative_scan`）**  
   系统先调百炼 Embedding 模型（`qwen3.7-text-embedding-flash`，[DashScopeHttpEmbeddingClient.java](../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/DashScopeHttpEmbeddingClient.java)），把“我是 2023 级学生，挂科两门还能拿到学位证吗？”变成一串 1024 维数字向量，而且在进门前会核对数据库 `embedding_profile` 表的状态必须是 `ACTIVE`、维度也必须是 `1024`。  
   接着开启一个**只读短事务**查 PostgreSQL 的 `retrieval_index_entry`（定维列 `embedding_1024 vector(1024)` 建了部分 HNSW 索引 `m=16, ef_construction=64`）。SQL 里直接带上**前置硬过滤**：档案和切片都必须是 `ACTIVE + PUBLISHED + STUDENT_VISIBLE`，而且适用年级数组必须包含 `ALL` 或 `2023`（`applicable_cohorts @> ARRAY['ALL'] OR applicable_cohorts @> ARRAY['2023']`）。  
   最核心的一句是开头那句开关：
   ```sql
   SET LOCAL hnsw.iterative_scan = relaxed_order;
   ```
   **为什么一定要开这个参数？**  
   打个比方，学校档案柜按“意思相近”用绳子串成了一张导航图（HNSW 图索引）。普通查找默认只顺着绳子看最像的前 40 张卡片（`ef_search=40`）就收工了。假如前面刚好有 50 张长得特别像的 **2021 级旧规定**或者**已废止条款**，保安硬过滤把这 40 张全扣下了，普通 HNSW 居然会给你返回 **0 条结果**（哪怕后面第 41 张就是 2023 级正解）！开启 `pgvector 0.8.6` 的**迭代扫描（`relaxed_order`）**，就像跟找书员说：“如果前 40 张都被年级保安扣下了，别收工！顺着图接着往下摸，直到凑够真正属于 2023 级的候选为止！”（代码先在内层拉 `max(64, 24)` 条，外层再按精确余弦距离 `cosine_distance ASC, chunk_id ASC` 排齐截断前 **32 条**）。

2. **B 路：按字面、条款号和绰号死磕（PG 原生词法检索）**  
   向量有时候对具体数字和专有名词“脸盲”（比如学生问“第二十四条”，或者只差一个字的“补考”和“重修”）。所以必须配一条词法路！  
   [AcademicLexicalTokenizer.java](../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/AcademicLexicalTokenizer.java) 在入库和查询时做三件事：① **条款号双向翻译**（把“第24条”和“第二十四条”互相补齐）；② **教务同义词词典**（比如“公选课” ↔ “公共选修课”，“GPA” ↔ “平均学分绩点”）；③ **中文双字切分（CJK Bigram）**（比如把“学位授予”拆成“学位 位授 授予”），写进 `lexical_tokens` 列，PostgreSQL 靠 `GENERATED ALWAYS AS (to_tsvector('simple'::regconfig, ...)) STORED` 自动算出词法索引。  
   查的时候开启短只读事务，设 `SET LOCAL pg_trgm.word_similarity_threshold = 0.25`，用**五重打分公式**在叶子切片里捞出前 **32 条**：
   - `clause_no` 精确对上条款号：**直接暴加 `+10.0`**；
   - 焦点术语全部命中（`focusAnd`）：**加 `+6.0`**；
   - 焦点术语部分命中（`focusOr` `ts_rank_cd`）：**`× 4.0`**；
   - 宽泛词命中（`broad` `ts_rank_cd`）：**`× 2.0`**；
   - 原文三元组局部相似度（`pg_trgm` `word_similarity`）：**`× 5.0`**。

> **比喻边界**：现实里图书馆找书可以两路人分头跑；在当前 Java 代码里，`retrieveVectorBranch` 和 `retrieveLexicalBranch` 其实是**顺序执行**的（先跑向量路再跑词法路，中间还会用 `RuleAgentRunDeadline.checkActive()` 检查 110 秒死线），并不是多线程并发查库。

### 第 2 步：两路汇合排座次 + 把碎卡片翻回完整条款（RRF 融合 + 父条款折叠）
向量路交来 32 个排名（余弦距离越小越靠前），词法路交来 32 个排名（词法分越高越靠前）。注意！**两条路的原始分数单位完全不同，绝对不能直接相加**。  
于是用工业界经典的**倒数排名融合 RRF（Reciprocal Rank Fusion）**，只看名次不看裸分（`DEFAULT_RRF_K = 60`）：
$$\text{RRF得分} = \frac{1}{60 + \text{向量名次}} + \frac{1}{60 + \text{词法名次}}$$
算完之后，调用 `loadLeafAndParentRows()`，把命中的子切片**全部折叠回它所属的完整 `PARENT` 父条款**。如果同一条超长父条款下面有 3 个子切片都上榜了，只保留 1 份完整父条款，取它们里面最高的 RRF 分、最优的单路名次、最小的余弦距离和最高的词法分，按 RRF 倒序截留前 `candidateLimit = 32` 条父条款。

### 第 3 步：请语义大裁判精排 + 主备故障三级降级链
光靠名次相加，有时还会把含常见高频词的条文排在精确门槛条款前面。于是在**无数据库事务**状态下，把这 32 条完整父条款（拼上 `[hierarchyPath]\n正文`）送给阿里云百炼重排模型 [DashScopeHttpRulePassageReranker.java](../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/DashScopeHttpRulePassageReranker.java)，并附带一段教务专属提示 `instruct`（优先排高资格条件、学分数值门槛、精确条款号和“但/除外”例外），请它打分并挑出前 **`topK = 8` 条**！

为了防重排 API 掉链子，这里做了精细的**三级降级链**：
- **第 1 档**：主模型 `qwen3.7-text-rerank`；
- **第 2 档**：一旦主模型返回 `403/404/429/5xx/超时/空结果`，立刻自动切给备选模型 `qwen3-rerank`；而且如果是 **`403`（额度耗尽）或 `404`（模型下线）**这种短期好不了的错，直接用 `AtomicReference<Instant>` 给主模型贴上 **`PRIMARY_COOLDOWN = 5 分钟`**冷却牌，接下来 5 分钟的请求直接找备选模型，省得每次都要白等一次失败往返；
- **第 3 档**：要是备选模型也挂了（或者压根没配 `DASHSCOPE_API_KEY`），系统不崩！优雅降级直接取刚才融合好的 **RRF Top-8** 继续往下走，但在结果和审计里老老实实标上 `rerankApplied = false`、`rerankDegraded = true` 和具体的 `rerankFallbackReason`。

---

### 高潮来了：两个检索阶段的“翻车兜底”名场面！

#### 翻车高潮 3：搜出来的条文分全都很低，或者向量+词法两路全挂了，怎么办？
这里有两条截然不同的路线，千万别搞混：
1. **变体 A（搜出东西了，但全是歪的）**：假设这位 2023 级同学改问了一句“**学校帮我报销校外租房的水电费吗？**”。手册里根本没写校外租房，但强行检索肯定也能捞出 32 条含“学校”“费用”的字眼。重排模型一看打分：
   - **第一道安检线（`0.75` 整轮快拒）**：只要重排生效（`rerankApplied = true`），且排名第 1 的分数 `< 0.75`（`DEFAULT_ABSTAIN_RERANK_THRESHOLD`），`HybridOnlineRuleAgentPipeline` 直接拍板：**`FAST_ABSTAIN_LOW_RERANK`！** 零大模型对话调用，直接返回 `TaskStatus.RESOLVED + AgentRunState.INCOMPLETE`（“未见与您所问情境高相关匹配的明确条款”）。一分钱生成 Token 都不浪费！
   - **第二道安检线（`0.30` 逐条淘汰）**：假如第一名过了 `0.75`，那剩下的 2～8 名还要逐条体检：分数 **`>= 0.30` 才留**（含等号），`< 0.30` 的低分尾巴统统踢掉！*(小故事：之前这个门槛试过 `0.45`，结果在独立测试题 Q24 里把一条得分 `0.3234`、写着重修申请时间和系统的关键真条文给错杀了！于是拍板改回 `0.30`，既保住 `0.3234` 又能踢掉 `<0.30` 噪声，见 `ADR-013`)*。如果踢完后一条不剩，同样零模型调用走 `FAST_ABSTAIN_EMPTY`。
   - **特别注意**：如果刚才重排挂了、降级回了纯 RRF，RRF 的小数分数跟重排 `0..1` 相关性分完全不是一个量纲，所以代码里**严格写明只在 `rerankApplied == true` 时才套用 `0.75 / 0.30`**，RRF 降级绝对不能乱套这两道阈值！
2. **变体 B（两路检索全挂了）**：万一数据库抽风或者向量和词法两路同时 `available = false`（`retrievalResult.fullyDegraded() == true`），管线走 **`RETRIEVAL_FULLY_DEGRADED`**，任务直接判 **`TaskStatus.FAILED`（`ReasonCode.RETRIEVAL_UNAVAILABLE`）**！哪怕一万个急着看结果，系统也**死活不能返回“校规没有规定”**——“找不到”是通道健康但真没查到（`NO_MATCH -> RESOLVED`），“通道断了”是故障（`UNAVAILABLE -> FAILED`），绝不允许拿故障冒充校规允许或未规定！

#### 翻车高潮 4：2022 级和 2024 级校规打架，而学生又没说自己是哪一级的！
假设学生没报“我是 2023 级”，只问了一句：**“公共选修课单学期最多能选几学分？”**  
恰巧手册里 2022 级写的是“上限 20 学分”，2024 级改成了“上限 24 学分”，两个版本都在数据库里处于生效态。  
这时候，[RuleVersionConflictDetector.java](../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/RuleVersionConflictDetector.java) 上场了。记住它的工作规矩（`DetectionPolicy.DEFAULT`）：
1. 必须满足前提 `request.cohort() == null`（已经报了年级就不会误判，而且当开启逐条 `0.30` 截断时，必须等把 `< 0.30` 的垃圾踢完之后再检测，免得被低分噪声骗出误报）；
2. **只盯核心竞争窗口**：只看前 **`maxWindowSize = 5`** 席；引发冲突的那个文档族，必须至少有一条种子冲到前 **`maxLeadRank = 2`** 席（领跑席位）；
3. **贴身肉搏才算打架**：
   - 在重排模式下：主导条文的分数至少得是全场最高分的 **`0.90`（90%）**，而同族另一适用年级的竞争对手分数也得达到种子分数的 **`0.75`（75%）**，并且两者绝对分都得 **`>= 0.20`**（*注：在 RRF 降级模式下，对应的比例尺是 `0.85 / 0.85`*）；
   - 光分数近还不行，还得真是同一件事在打架！要么两条款号归一化后相等（都是第 12 条），要么剥掉条款号和年级字样后，正文的中文二元词 **Dice 主题重合度 `>= 0.35`**！
4. **抓包后零 LLM 追问 + 下一轮强制重检**：一旦抓出真冲突，管线**一次对话模型都不调**（省钱且防模型自己瞎选一个年级回答），直接用 `EvidenceRole.CONFLICT` 绑定至少 2 条不同版本的冲突原文，把任务转成 **`TaskStatus.WAITING_USER`** 问学生：“请问您是哪一年级入学的本科生？”。  
   等学生回复“2023级”开启下一轮时，管线触发 **`reRetrieved = true`**（`input.version() >= 3 && !input.userConditions().isEmpty()`）：**强行把“2023级”拼进查询串，同时在 SQL `WHERE` 里注入 `applicable_cohorts` 硬过滤，从头重新跑一遍混合检索和重排！绝不允许复用上一轮的旧候选列表！** 并在审计表留一笔 `RE_RETRIEVE`。

---

## 二、【不这么写会出什么线上惨案】

### 惨案 1：如果切分文档时直接用“450 字定长滑动窗口”替代父子切片
- **线上惨案**：这在项目里真真实实做过真实 PG16 消融实验（见 `ADR-005` 的 `E0` 基线组）。结果是**5 道带“但书”的探针题，完整召回率直接摔成 `0.0000`（0/5）**，跨年级串台次数高达 **24 次**！因为定长切分或按 `一、/二、` 硬劈，必然把条文末尾的“但下列情形除外”切丢。大模型拿到半截规定，自信满满把禁止事项回答成“允许”。

### 惨案 2：如果在 PG16 里开启了严格年级前置 `WHERE` 过滤，却忘了开 `hnsw.iterative_scan = relaxed_order`
- **线上惨案**：这在 `ADR-004` 里也跑过真库对比（`E2` 关闭 vs `E3` 开启）。在库里塞入 240 条高相似度的历史 `2021` 级条款干扰项后，如果关掉迭代扫描，HNSW 图遍历摸完前 40 个最像的节点全被 `WHERE applicable_cohorts` 过滤光了，**Category 4 跨年级精准题的 Recall@5 直接暴跌到 `0.0000`（直接返回空集！）**。哪怕你把外层 `LIMIT` 放大也没用，因为图搜索根本停在了第 40 个节点。打开 `relaxed_order` 后，Recall@5 瞬间恢复到 **`1.0000`**，P50 耗时仅 `3.52ms`。

### 惨案 3：如果不把 `candidateLimit=32` 尾部噪声挡在冲突检测外，或者把“双路全挂”当成 `NO_MATCH`
- **线上惨案 A**：早期代码（`857af33a` 之前）曾对着全量粗召回池跑版本冲突检测，结果导致 `E1` 误报 4 次、`E4` 误报 8 次（全集准确率掉到 `0.6190`）——学生明明问得清清楚楚，系统动不动跳出来问“请问您是哪一级？”，体验稀碎。收紧到“重排后前 5 席 + 前 2 席主导 + `0.90/0.75/0.20` + 主题 Dice `0.35`”后，真实误报清零。
- **线上惨案 B**：如果数据库/向量模型同时故障，你返回一个“没有查到相关规定（`NO_MATCH`）”，学生会以为“学校没有限制可以随便选课”，后果不堪设想；必须返回 `FAILED + RETRIEVAL_UNAVAILABLE`。

---

## 三、【架构选型对比与代价权衡（Trade-offs）】

| 选型议题 | 本系统方案 | 常见替代方案 | 为什么选当前方案 | 付出的代价与未来瓶颈（流量涨 10 倍怎么改） |
|---|---|---|---|---|
| **1. 中文词法检索** | **PG16 原生 `pg_trgm` + Java 侧 `AcademicLexicalTokenizer` + `'simple'` `tsvector` GIN** | **自编译 `zhparser`/`pg_jieba` 镜像** 或 **独立 Elasticsearch + IK** | 官方 `pgvector:0.8.6-pg16-bookworm` 镜像无中文 C 扩展；通用分词器也懂不了“第24条↔第二十四条”和“公选课”缩写；复用 PG 单库能在同事务内保证年份/生效状态一致，零 ES 1–2GB 常驻内存 | **代价**：依赖 Java 侧维护教务同义词表与 Bigram，`lexical_tokens` 冗余存储；`ts_rank_cd` 无全局 IDF 文档长度归一。**演进**（`ADR-003`）：有效切片超 **100,000 条**且词法路 P95 > `80ms`，或扩展全校海量长新闻导致 MRR 跌超 10% 时，再拆出独立 BM25/ES 引擎。 |
| **2. 精排方案** | **先双路 RRF(k=60) 折叠去重，再外调百炼 `qwen3.7-text-rerank` API（带 5min 主备冷却 + RRF 降级）** | **WSL2 本地跑 BGE-Reranker ONNX/PyTorch** 或 **纯 RRF 不重排** | 纯 RRF 在实测中精确条款号 `Recall@1` 只有 `0.2500`（`E4_real` 整体距 E5 差 `+0.2000`）；而本地部署模型会吃掉 1.5–4GB 内存且缺 `instruct` 指令偏置能力。API + 冷却降级实测 35 题 `Recall@1=1.0000`、`P50=323ms` | **代价**：引入百炼公网 HTTP 延迟（约 300–400ms）与单次精排 Token 成本；降级回 RRF 时 `0.75/0.30` 门控失效（因无语义打分）。**演进**（`ADR-006`）：若要求全内网离线断网部署，用本地 GPU 节点实现 `RulePassageReranker` 接口无痛替换。 |
| **3. 文档切分与治理** | **编/章/节/条父子切片护但书 + 离线 GitOps CLI Diff 入库** | **450 字定长滑窗** + **自研在线 PDF 审批后台 UI** | 定长滑窗但书完整率为 0；学校手册一年只修订一两次，Git CLI + SHA-256 指纹已提供强审计，省下数周前后端审核页面开发面 | **代价**：非技术人员（教务老师）无法直接在浏览器里上传 PDF 预览 Diff；调整切片逻辑需递增 `chunking_version` 重建索引。**演进**（`ADR-005`）：未来需要每周高频发动态通知时，在现有 `governance/` 表上加轻量审批 UI。 |

---

## 四、【面试官三层连环追问（含高分回答与扣分点）】

### 追问组 A：PG16 混合召回、HNSW 过滤塌陷与降级语义

- **L1（原理核实）：从收到用户问题开始，到最终拿到 Top-8 父条款准备交给大模型，中间具体经历了哪几步？为什么不直接把向量和词法搜出来的片段拿去重排，非要在中间插一道 RRF（`k=60`）？**
  - **面试官想听的核心点**：清晰说出外调算向量、双路各自硬过滤取 32、RRF 消除量纲差异 + 父条款折叠降成本，再送重排取 8。
  - **高分口语化回答示范**：“第一步在事务外调百炼 Embedding 模型把问题转成 1024 维向量，并核对数据库 `embedding_profile` 为 `ACTIVE`。第二步分别走两个只读短事务查 PG16：向量路带全套生效/可见/年级硬过滤加上 `SET LOCAL hnsw.iterative_scan = relaxed_order` 拿 Top-32；词法路靠 Java 提前算好的条款号归一化、教务同义词、CJK Bigram `tsvector('simple')` 加 `pg_trgm` 五重打分拿 Top-32。第三步用 `1/(60+rank)` 做 RRF，并把命中的子切片折叠回完整 `PARENT` 父条款，取综合前 32。第四步再送去事务外的百炼 Cross-Encoder 重排精排到 Top-8。  
    中间必须插 RRF 的原因有三个：**一，余弦距离和词法分根本不是一个单位**，没法直接相加，RRF 用名次倒数把两路互补召回公平融合；**二，去重折叠省钱省时**，同一条父条款下的 3 个子切片只折叠成 1 条完整父条款送去重排，把重排模型那宝贵的上下文和延迟压死在最多 32 条以内；**三，重排是精排器不是召回器**，RRF 给重排兜了最后一道可随时退回的排名底线。”
  - **常见扣分雷区**：把 RRF 说成是把余弦相似度和 `ts_rank_cd` 直接加权平均；或者说拿**子切片**直接喂给重排模型和大模型（错，喂给重排和生成的一定是折叠回溯后的完整 `PARENT` 父条款）。

- **L2（极端翻车施压）：如果“2025 级新增某个特殊学院条款”在全库只占不到 1%，HNSW 怎么保证过滤后不返回空？另外，假设在线上运行中：1）向量路报错了；2）重排主模型突然返回 403；3）向量路和词法路一起挂了——这三种故障下系统分别怎么走、状态和审计怎么记？**
  - **面试官想听的核心点**：`relaxed_order` 的作用机制，以及精确区分三种降级/失败边界（不撒谎、不阻塞）。
  - **高分口语化回答示范**：“当某年级或特定文档族占比极低时，传统 HNSW 默认扫完 `ef_search=40` 个邻居被前置 `WHERE` 过滤光就直接停工，会漏召回。我们依靠 `pgvector 0.8.6` 的 `SET LOCAL hnsw.iterative_scan = relaxed_order`，允许图引擎在过滤结果不够数时自动沿着图继续迭代扫描（内层先放宽捞 `max(candidateLimit*2, 24)`，外层再做精确余弦排序）。  
    三种故障的兜底完全不同：**第一种，向量路挂了（比如 Embedding 超时或维度不符）**，`vectorAvailable=false`，系统直接拿着词法路结果继续往下走，正常进 RRF 和重排。**第二种，重排主模型 `qwen3.7-text-rerank` 返回 403**，因为 403 属于额度或权限问题短期不会自愈，适配器立刻用 `AtomicReference` 给主模型设 **5 分钟冷却期**，同时切到备选模型 `qwen3-rerank`；要是备选也失败，就退回 RRF Top-8 并标 `rerankApplied=false, rerankDegraded=true`，跳开需要语义分的 `0.75/0.30` 门控。**第三种，向量和词法两路全挂**，触发 `RETRIEVAL_FULLY_DEGRADED`，任务直接转成 **`TaskStatus.FAILED` + `RETRIEVAL_UNAVAILABLE`**，绝不能糊弄成 ‘学校没有这条规定’。”
  - **常见扣分雷区**：说重排挂了直接跳过检索或者报错 500（其实会优雅回退 RRF），或者把“两路都挂”误说成返回 `ABSTAIN / RESOLVED`。

- **L3（架构拷打与代价反问）：你们把 1024 维 HNSW 向量索引、`tsvector` GIN 索引、`pg_trgm` GIN 索引全塞进同一台 PostgreSQL 16，如果全校所有学院、几百份培养方案全导入，切片突破 10 万条、QPS 涨 10 倍，你最先担心哪里崩？怎么重构？**
  - **面试官想听的核心点**：看到“单库重写入+多 GIN/HNSW 维护开销”和“`pg_trgm` 泛化回表 / 极稀疏 HNSW `max_scan_tuples` 截断”的真实瓶颈。
  - **高分口语化回答示范**：“如果突破 10 万条且并发翻十倍，我最先担心三个地方：**第一，极稀疏过滤下的 HNSW 迭代扫描退化**（如 `ADR-004` 写的，若某条件占比低于 `1%`，`relaxed_order` 会扫到 `hnsw.max_scan_tuples` 上限甚至退化出几十毫秒高延迟）；**第二，词法路 `pg_trgm` 在大基数表上的高计算量**（特别是长查询触发 `word_similarity` 全候选重算）；**第三，主库读压力与写入锁争抢**（同时要扛检索和异步任务状态机高频更新）。  
    演进上分三步走，不用一上来推倒重写：**第一步最便宜**，把**任务状态库和规则知识库物理拆池/读写分离**，规则库几乎只读，给 PG 开只读从库分担检索，按 `doc_family_id` 或学院做表分区和局部 HNSW 索引；**第二步**，如果词法 `pg_trgm` P95 真的突破 80ms（`ADR-003` 触发线），就把全文检索和 BM25 拆进专用 Elasticsearch/OpenSearch，在 PG 事务通过后用事件异步同步；**第三步**，再考虑把向量单独拆进 Qdrant/Milvus 等专用向量库。”
  - **常见扣分雷区**：盲目回答“加个 Redis 缓存就够了”（校规问法千变万化，自然语言 query 缓存命中率极低，必须能分析到数据库索引与过滤扫描的本质瓶颈）。

---

### 追问组 B：`0.75 / 0.30` 门控与 `0.90 / 0.75 / 0.20` 冲突检测

- **L1（原理核实）：`0.75 / 0.30` 和 `0.90 / 0.75 / 0.20` 这两套阈值各自在什么时候生效？能不能讲清楚，为什么逐条淘汰线当初从 `0.45` 调回到了 `0.30`？**
  - **面试官想听的核心点**：门控顺序（先 Top1 `0.75` 整轮拒答 → 再逐条 `0.30` 淘汰 → 再做冲突检测），以及 `ADR-013` Q24 案例。
  - **高分口语化回答示范**：“这两套完全干不同的活。**`0.75 / 0.30` 是生成前的两级安检门**（只在 `rerankApplied == true` 时生效）：拿到重排后的 Top-8，先看第 1 名，如果 `< 0.75`，整轮直接 `FAST_ABSTAIN_LOW_RERANK` 快拒，连大模型都不叫；第 1 名过了 `0.75` 之后，再拿 **`0.30`** 对剩下候选逐条筛，`>= 0.30` 保留，筛光了走 `FAST_ABSTAIN_EMPTY`。当初试过 `0.45`，但在独立测试题 Q24 里，主条款分数高，而补充‘重修申请第 2 周在教务系统办’的那条程序条款重排只给了 `0.3234` 分——`0.45` 一刀把它误删了，导致答不全流程！调回 `0.30` 后既完美捞回了这条证据，又能挡住低于 `0.30` 的尾部杂音。  
    **`0.90 / 0.75 / 0.20` 则是紧接着在冲突检测器里用的**：仅当学生**没报年级**时生效（而且如果开了 `0.30` 过滤，会推迟到过滤之后再用剩下干净证据查冲突），看前 5 席里有没有同一文档族的多版本贴身竞争——种子必须进前 2 席且达到全局最高分的 `0.90`，异版本对手达到种子分的 `0.75`，且两者绝对分都不低于 `0.20`。”
  - **常见扣分雷区**：把 `0.20` 和历史对照值 `0.18` 搞混；或者忘了“逐条 `0.30` 筛完后才做冲突检测（`deferRerankedConflicts`）”。

- **L2（极端翻车施压）：假设学生没说年级，问了个跨课程问题，重排后第 1 名是通用规则（适用 `ALL`），得分 `0.95`；第 2 名是 2022 版某条款，得分 `0.70`；第 3 名是 2024 版同条款，得分 `0.65`。请问系统会追问学生年级吗？另外，一旦系统追问了，学生回复“2023 级”，为什么下一轮不能省点时间直接从刚才第 2、3 名里挑 2023 级的作答？**
  - **面试官想听的核心点**：算出 `0.70 < 0.95 * 0.90 = 0.855` 不会触发过度追问；以及澄清恢复必须 `reRetrieved=true` 强制重检（可能根本没进上一轮前 8）。
  - **高分口语化回答示范**：“第一个问题：**不会误追问！** 这正是 `0.90` 这个领跑比值（`minRerankLeadRatio`）的价值所在。全局最高分是第 1 名的 `0.95`，按照规则，多版本族里的主导种子必须达到 `0.95 × 0.90 = 0.855` 以上，才能算‘核心领跑冲突’。第 2 名的 `0.70` 连 `0.855` 都不到，说明真正回答学生问题的是第 1 名那个全年级通用的条款，2、3 名只是次要陪跑背景，所以不能让次要文档族反客为主打断学生去追问年级。  
    第二个问题：**必须彻底重新检索，绝对不能复用旧列表！** 一来，上轮没加年级硬过滤时，全库各年级条文挤在一起，真正属于 2023 级的那个细分条款可能被排在第 35 名、根本没进前 8；二来，用户补的澄清信息（比如不仅补了年级，还补了‘公共选修课’）必须拼进查询语句去改变向量和词法召回分布。所以我们源码里只要 `input.version() >= 3 && !input.userConditions().isEmpty()`，就会强制设 `reRetrieved = true`，注入年级 SQL 硬过滤重写查询重排，并记录 `RE_RETRIEVE` 审计事件。”
  - **常见扣分雷区**：不会算 `0.95 * 0.90`，或者说“可以缓存上轮 32 条过滤一下就够了”。

- **L3（架构拷打与代价反问）：你们的 `0.75` 和 `0.30` 是针对 `qwen3.7-text-rerank` 校准出来的硬阈值。那如果主模型挂了自动切到备选 `qwen3-rerank`，或者明年百炼升级了重排模型版本，不同模型的打分分布漂移了（比如普遍低了 0.1），你的门控岂不是一夜之间大规模误杀正常提问？这怎么监控和应对？**
  - **面试官想听的核心点**：承认硬阈值对模型打分分布的敏感性（`ADR-013` Revisit Trigger 已显式预警），并给出观测指标 + 动态配置/校准机制。
  - **高分口语化回答示范**：“这个问题一针见血！不同 Cross-Encoder 模型的分数校准度（Calibration）本来就不一样，`ADR-013` 的 Revisit Trigger 里也专门预警了‘**备选模型生效时已知可答题异常快拒**’的风险。目前我们做了三道防线缓冲：第一，`0.75` 和 `0.30` 全部配置化（`zhku.rule-agent.online.*` 属性覆盖），甚至逐条线随时可以配置成 `0` 秒关，不需要改代码重新发版；第二，全量可观测性日志 `V26` 的 `detail_json` 里同时记录了**当次实际生效的 `rerank_model`**、**`top1_rerank_score`**、`top_k_candidates` 每条分数和 `intercept_stage`——只要运维后台按 `rerank_model` 分组统计 `FAST_ABSTAIN_LOW_RERANK` 的比例和 `top1` 分位数，模型一旦换代或切备选引发分数漂移，一眼就能抓出来；第三，长期来看，如果想彻底摆脱绝对分值漂移，可以给备选模型维护一套独立校准后的阈值映射（按 modelId 读取不同阈值），或者定期用那套 25～38 题冻结黄金集跑回归重校分位点。”
  - **常见扣分雷区**：没意识到换备选模型会导致分数分布变化，甚至以为所有模型打出来的 `0.75` 含义完全相同。

---

## 六、【本讲 3 句人话总结 + 对应必看源码清单】

### 3 句大白话总结
1. 切书不能一刀切死，要按**“编/章/节/条”保留完整父条款**，超长再拆子切片，而且**“但……除外”必须死死粘在主句身上**。
2. 找书走“**意思（向量 + `hnsw.iterative_scan`）+ 字面/条款号（PG `simple tsvector` + `pg_trgm`）**”双路召回，用 **RRF 拼名次并折叠回完整父条款**，最后交给**主备可降级的重排模型**精排到 Top-8。
3. 出门前过三关：**Top1 `< 0.75` 快拒、单条 `< 0.30` 剔除、双路全挂直接报 `FAILED`**；没报年级时用 **`0.90/0.75/0.20` 抓真打架**，补完条件**强制重检不吃剩饭**。

### 本讲对应必看源码清单
1. **[StructuredRuleChunker.java](../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/StructuredRuleChunker.java)**：看 `DEFAULT_MAX_CHILD_CHARS = 450`、`PROVISO_OR_CONTINUATION` 正则与父子切分、PDF 去目录/页眉逻辑。
2. **[AcademicLexicalTokenizer.java](../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/AcademicLexicalTokenizer.java)**：看条款号双向归一化（`第24条` ⇄ `第二十四条`）、教务同义词表与 `toFocusTsQuery*` 分层检索表达式。
3. **[PgHybridRuleRetriever.java](../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/PgHybridRuleRetriever.java)**：精读 `retrieveWithTelemetry`、`retrieveVectorBranch`（`SET LOCAL hnsw.iterative_scan`）、`retrieveLexicalBranch`（五项评分）和 `fuseAndBacktrackParents`。
4. **[DashScopeHttpRulePassageReranker.java](../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/DashScopeHttpRulePassageReranker.java)**：重点看 `rerankWithUsage` 里的 5 分钟 `PRIMARY_COOLDOWN`、主备切换条件和 RRF 降级链路。
5. **[RuleVersionConflictDetector.java](../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/RuleVersionConflictDetector.java)**：对照 `DetectionPolicy.DEFAULT`（`5 / 2 / 0.85 / 0.85 / 0.90 / 0.75 / 0.20 / 0.35`）通读 `detect()`，再看 [V25 迁移 SQL](../../knowledge/src/main/resources/db/migration/V25__add_structured_rule_chunk_and_hybrid_retrieval.sql)。
