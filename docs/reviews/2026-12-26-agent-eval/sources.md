# 外部证据与适用边界

[回到主报告](README.md) · [验收设计](acceptance.md)

初检于 **2026-12-26 UTC**，12 月 27 日再次联网核对三个 arXiv 检索结果首页，提取文本无变化。通过 arXiv 按公告日期倒序检索 [enterprise agent evaluation](https://arxiv.org/search/?query=enterprise+agent+evaluation&searchtype=all&order=-announced_date_first&size=50)、[LLM judge calibration](https://arxiv.org/search/?query=LLM+judge+calibration&searchtype=all&order=-announced_date_first&size=50)、[RAG evaluation policy question answering](https://arxiv.org/search/?query=RAG+evaluation+policy+question+answering&searchtype=all&order=-announced_date_first&size=50)，查阅企业官网索引、案例、产品文档和法规原文。通用搜索页部分触发验证或无结果，未采用其摘要。论文部分核对了题名、版本日期与摘要，没有独立复现实验。下列是按本项目问题筛选的公开证据，最新纳入项提交于 12 月 24 日，不保证覆盖所有实时发布。动态文档以查阅日为准。未向外部网站提交项目题面、代码、手册或日志。

## 企业实际怎么做，哪些能沿用

| 一手资料 | 来源说明 | 对 ZhkuAgent 的具体取舍 |
| --- | --- | --- |
| [OpenAI × Thrive Holdings × Crete 税务 Agent](https://openai.com/index/building-self-improving-tax-agents-with-codex/) · 2026-05-27 | 工程团队自述试点处理 7,000 份税表，将会计人员字段纠正与原始材料、轨迹、预期申报值关联，重复问题转为专项及全量回归 | 最适合仿照的业务闭环。请教务修正“对象、门槛、时限、例外、依据”字段，记录纠正原因及重复次数。对误导严重但低频的事件直接升级，不等聚成高频簇。税务节时比例不外推 |
| [OpenAI 内部数据 Agent](https://openai.com/index/inside-our-in-house-data-agent/) · 2026-01-29 | 人工编写黄金 SQL，重视执行结果，开发期回归并在生产使用探针。检索遵守权限 | 允许不同措辞与等价路径，固定验证学生类别、适用版本、例外与下一步。探针使用隔离身份，不能访问真实学生记录 |
| [Anthropic 与 Descript、Bolt 的案例](https://www.anthropic.com/research/demystifying-evals-for-ai-agents) · 2026-01-09 | 区分能力探索与回归套件、轨迹与结果、至少一次及每次通过。Descript 由产品制定标准并定期人工校准 | 已有回归层和能力层，继续分开。未审 V2 只报探索结果。学生通常只看一次，优先看第一次有效指引和重复稳定性 |
| [阿里云百炼 Evolution 评测任务](https://help.aliyun.com/zh/model-studio/agenteval-evaluation-task) · [观测](https://help.aliyun.com/zh/model-studio/agenteval-observation) | 离线按发布版本跑，在线按 Trace 过滤和采样，结合人工标签。模型评测 Token 正常计费 | 与现有供应商最接近。先在本地实现采样配额、成本上限及停止条件，再评估是否需要托管。现有模型密钥不代表获准上传学生轨迹 |
| [AWS AgentCore Evaluations](https://docs.aws.amazon.com/bedrock-agentcore/latest/devguide/evaluations.html) · [在线配置](https://docs.aws.amazon.com/bedrock-agentcore/latest/devguide/online-evaluations.html) | 汇集跟踪数据，区分内置与自定义评估器，对自定义资源授权，在线配置明确数据源、评估器和参数 | 将运行、评分、复核、导出分权。每个分数记录数据源、量规、裁判版本和缺失原因，避免仅存 PASS |
| [Google ADK 评测准则](https://adk.dev/evaluate/criteria/) · [OpenAI 工作流评测](https://developers.openai.com/api/docs/guides/agent-evals) | 工具轨迹、答复、幻觉、多轮行为可分评。检查失败轨迹后将其固化为同记录前后对照 | 仅对有顺序约束的操作严格匹配。检索允许等价路径，跨版本、越权和重复调用单列。用固定上下文定位故障，另做端到端验证 |
| [LangSmith 评测概念](https://docs.langchain.com/langsmith/evaluation-concepts) | 离线可用参考答案，线上面向实际运行与会话，通常缺少参考 | 本地错题池增加会话层任务 ID 与抽样来源，线上代理信号经审阅才晋升金标。保留无反馈对照组 |

以上产品资料说明能做什么，并非第三方采购对比测试。依 [ADR-053](../../engineering-ledger/adr/ADR-053-eval-closed-loop-poll-judge-and-stats.md) 的单机和数据边界，建议继续使用现有工作台。只有审阅积压、多人权限隔离、跨环境追踪成为量化瓶颈，且数据处理条件通过审核后，再用同一组合成轨迹比较托管成本、可导出性、删除验证和判分一致性。

## 最新研究对本项目的挑战

| 日期与来源 | 可借鉴的发现 | 建议做的验证 |
| --- | --- | --- |
| 2026-12-24 [Audit Starvation](https://arxiv.org/abs/2612.41276) | 论文在三个环境、10,800 个标注决策上研究有限审阅预算。只按可疑分排序会让某些错误类型更少被审到 | 裁判一致 PASS 和未点踩也要随机抽。严重错误分类型报发现率，分别计算定向审阅和随机样本 |
| 2026-12-22 [The Ontology Bound](https://arxiv.org/abs/2612.40776) | 评测能发现什么受规则表示约束。论文还披露了评分器缺陷后的探索性重算 | 从校规构造单因素变体，分别删但书、换年级、改单位、换公示对象。对评分器做检出率回归 |
| 2026-12-21 [Testing the Test Oracles of Enterprise Agents](https://arxiv.org/abs/2612.35219) | 研究者审计 649 个公开任务，发现断言矛盾、重复记录也通过等问题。可通过的检查仍可能接受错误解 | 用正确答案、近似错答、证据不足三组独立测评分逻辑。保留旧判分和修订记录，禁止静默改分 |
| 2026-12-21 [The Ruler and the Judge](https://arxiv.org/abs/2612.34382) | 人工参考本身的分辨力限制了裁判排名，相关性可能掩盖幅度失真 | 在第二人独立审阅前保留“不足以区分”。该文主要研究有序评分，不能把它的阈值直接移植到二元门禁 |
| 2026-12-03 [Evaluating Enterprise Agents From the Traces They Leave](https://arxiv.org/abs/2612.05459) | 梳理 93 种框架，探索用已有可观测轨迹做事后业务评估并保留评分元数据 | 优先补归档中缺的阶段结果、清单关联和版本。没有粗排记录的历史样本应明确不可判 |
| 2026-11-26 [Scrutinizing the Scrutinizer](https://arxiv.org/abs/2611.36485) | 在特定训练实验中，大量照抄上下文可令忠实性代理分偏高，评分缺失也不均匀 | 设计“逐字引对却套错对象”和“长篇照抄未作答”对照。该文不证明本项目模型有意取巧 |
| 2026-11-24 [JAMN Bot 高校缓考助手](https://arxiv.org/abs/2611.32266) | 43 个问题覆盖缓考、隐私、排期、跨政策、对抗和库外问题。模型裁判与人工一致性随答复质量变化 | 场景最接近。把缓考拆成材料、窗口、排期、隐私边界，按答复质量分别看误放行。不同校规不可移用答案 |
| 2026-11-19 修订 [When Is Additional Retrieval Worthwhile?](https://arxiv.org/abs/2610.37358) | 额外检索的证据命中收益不一定带来答案收益，文章级聚簇区间未证实可靠效用优势 | 同测新增适用证据、最终答对、额外成本。其语料是论文问答，不能照搬路由阈值 |

### 方法与治理依据

- [τ-bench](https://arxiv.org/abs/2406.12045) 用会话结束时的目标状态衡量任务和重复稳定性。[RAGChecker](https://arxiv.org/abs/2408.08067) 拆解检索和生成。校规问答以可见答复、适用条件、原文和禁止副作用为目标状态，无须增加代办权限。
- [统计配对与聚簇](https://www.anthropic.com/research/statistical-approach-to-model-evals)及 [How to Correctly Report LLM-as-a-Judge Evaluations](https://arxiv.org/abs/2511.21140)（2026-05-31 修订）支持在比较中保留相关性、报告校准与测试两处不确定性。重采样不能修复选择偏差。
- [NIST AI 600-1](https://www.nist.gov/publications/artificial-intelligence-risk-management-framework-generative-artificial-intelligence) 是跨行业风险管理参考，可用于整理风险、责任、上线和复盘记录，不构成合规认证。
- 中国境内试点应核对[《个人信息保护法》](https://www.cac.gov.cn/2021-08/20/c_1631050028355286.htm)第 6、13、19、21、28、47、55 条，明确处理依据、最小范围、保存与删除、委托处理和影响评估条件。缓考原话可能包含医疗健康信息。[《生成式人工智能服务管理暂行办法》](https://www.cac.gov.cn/2023-07/13/c_1690898327029107.htm)第 2 条区分面向境内公众的服务与未面向公众的机构研发应用。由校方依据实际开放范围、处理角色和供应商流向确认适用性，不能仅凭校园登录直接推断豁免。这里是技术评审清单，未作法律认定。
