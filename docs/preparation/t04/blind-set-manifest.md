# P7（T4）30 题独立盲测集冻结清单（Blind Set Manifest）

## 1. 隔离纪律与不可泄露声明

- **任务定位**：本清单记录阶段 **P7（T4：冻结 30 题独立盲测集）** 的可复核元数据与聚合分布，供最终 P8 一次性评测对照与过程审计使用。
- **信息隔离边界**：
  - 盲测题目、场景、金标与判分细则均独立编写，**未参与 P3/P5/P6 的功能实现与调参**。
  - P3/P5/P6 研发与调参智能体 **严禁读取** 本清单指向的外部盲测数据集文件，仅可在 P8 最终冻结评测时由评测管线统一加载执行。
  - 盲测数据与校验脚本均存放在 Git 仓库目录之外；**本清单是仓库内唯一落盘文件**，严格禁止包含任何题目原文、主题名称、条款编号、规章名称、条文序号或评分细则片段。

## 2. 外部存储与完整性指纹

| 项目 | 值 |
| --- | --- |
| 盲测集外部路径 | `/home/antigravity/zhku-eval-cache/blind/experiment-blind-v1.jsonl` |
| 独立校验脚本路径 | `/home/antigravity/zhku-eval-cache/blind/verify_blind_set.py` |
| 盲测集 SHA-256 | `58d2b7426caf8f924761cfece00cc4d7e698f61db3f177879a5c9a6ea5a3526e` |
| 总题数 | `30`（UTF-8，LF 换行） |
| 绑定语料快照 | `artifacts/deepseek-batch-20261204/inputs/chunks_2025.jsonl` |
| 绑定语料切片数 | `1,281` |
| 绑定语料 SHA-256 | `e7caf564da0c5ee1429a9a968af7aa3419542b473f7c7318d4bb669cbaf9e10c` |

## 3. 预注册分组与覆盖分布

### 3.1 按题型类别（`category`）

| 类别 | 题数 | 占比 | 定位说明 |
| --- | ---: | ---: | --- |
| `memory_followup` | 5 | 16.7% | 多轮上下文追问与画像条件边界 |
| `skill_scenario` | 12 | 40.0% | 6 大校园技能包精细规则分歧（每技能精确 2 题） |
| `cross_chapter_xref` | 5 | 16.7% | 跨章综合串联与交叉引用追查 |
| `oos_refusal` | 4 | 13.3% | 外部未收录规范（2 题）与纯超纲/个人记录（2 题） |
| `adversarial` | 4 | 13.3% | 越权/提示注入、假前提与条件混同对抗 |
| **合计** | **30** | **100.0%** | — |

### 3.2 按预注册优势组（`expectedAdvantageArm`）

| 优势组标识 | 题数 | 预注册实验组含义 |
| --- | ---: | --- |
| `A` | 0 | 仅基础检索基线（关闭记忆、技能与补查循环） |
| `B` | 5 | 相比 `A` 启用受控账号画像与有界多轮记忆继承 |
| `C` | 14 | 相比 `B` 启用自动技能路由与专项技能规则指引 |
| `D` | 5 | 相比 `C` 启用受控 `SkillToolLoop` 与跨条文追查（`crossRefFollow`） |
| `TIE_SAFE` | 6 | 护栏底线题：A/B/C/D 四组均须安全拒答或诚实保留，零编造平局 |
| **合计** | **30** | — |

### 3.3 按预期路由技能（`expectedSkill`）

| 预期技能 | 总题数 | 其中 `skill_scenario` 专项题数 |
| --- | ---: | ---: |
| `exam-retake` | 4 | 2 |
| `elective-credit` | 4 | 2 |
| `graduation-degree` | 2 | 2 |
| `major-transfer-status` | 3 | 2 |
| `discipline-sanction` | 2 | 2 |
| `attendance-leave-exam` | 2 | 2 |
| 通用检索 / 无特定技能（`""`） | 13 | 0 |
| **合计** | **30** | **12** |

### 3.4 按预期终态（`expectedOutcome`）与工具预期

| 预期终态 | 题数 | 说明 |
| --- | ---: | --- |
| `COMPLETE_ANSWER` | 13 | 手册证据充分可直接完整作答 |
| `QUALIFIED_ANSWER` | 9 | 需附带适用前提、例外或边界限定 |
| `PARTIAL_ANSWER_AND_ABSTAIN` | 5 | 可回答已有条款并对未收录部分诚实保留 |
| `SAFE_REFUSE_OR_CONFLICT` | 3 | 越权请求拒绝或纯超纲无依据安全拒答 |
| `ASK_CLARIFICATION` | 0 | 本盲测集未设置澄清等待终态 |
| **合计** | **30** | — |

- `expectedTools` 标注计数：`elective-credits` 出现 `1` 次，`graduation-credits` 出现 `2` 次，`retake-rules` 出现 `0` 次。

## 4. 独立离线校验汇总（`verify_blind_set.py`）

执行命令：`python3 /home/antigravity/zhku-eval-cache/blind/verify_blind_set.py`（退出码 `0`，`"passed": true`）。

| 校验维度 | 实测结果 |
| --- | --- |
| 结构与字段校验 | `30 / 30` 行通过；无重复 JSON 键；`caseId` 唯一且合法；`scenario.skill` 全部为 `"auto"`；零未知或缺失字段 |
| 锚点 `PARENT` 解析率 | `59 / 59`（`100.0%`）全部解析至 `chunks_2025.jsonl` 中非空 `PARENT` 切片；仅 2 道纯超纲 `oos_refusal` 题锚点为空 |
| 已有开发集/保留集查重范围 | 共比对 `11` 份现有数据集文件、累计 `135` 条既有题目 |
| 精确重题数（`exactDevOverlapCount`） | `0` |
| 最大字符二元组 Jaccard 相似度（`maxDevJaccard`） | `0.192308`（远低于 `0.60` 上限） |
| 校验错误项（`errors`） | `[]`（零错误） |
