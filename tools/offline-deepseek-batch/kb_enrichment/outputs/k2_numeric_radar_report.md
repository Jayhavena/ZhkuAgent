# K2 数值硬事实与串台雷达报告

- 生成脚本：`tools/offline-deepseek-batch/kb_enrichment/validate_and_aggregate_kb.py`
- 生成时间：`未固定（确定性模式）`
- git HEAD：`5d3995a9`
- 复核状态：`AI_DRAFT_PENDING_HUMAN_REVIEW`

## 1. 总数与逐字校验

| 指标 | 实际值 |
| --- | ---: |
| 读取行数 | 339 |
| parsed_json 非空行数 | 339 |
| 非法 JSON 行数 | 0 |
| parsed_json 为空/形状不可识别行数 | 0 |
| 抽取数值条目数 | 1568 |
| sentenceIndex 非法/越界 | 0 |
| 未知 chunkId | 0 |
| 进入逐字校验的事实数 | 1561 |
| 逐字校验通过数 | 1533 |
| 逐字校验失败（幻觉/改写） | 28 |
| 逐字校验通过率 | 98.21% |
| 占全部抽取条目比例 | 97.77% |
| 幻觉数字拦截数 | 28 |
| 枚举字段非法但保留的事实数 | 0 |
| 去重后硬事实数 | 1532 |
| 重复事实去重数 | 1 |
| 同类指标串台对 | 14956 |
| HIGH / MEDIUM / LOW | 988 / 9953 / 4015 |

> 逐字口径：`rawValue` 去除全角/半角空白后，必须是 `sentences[sentenceIndex]` 的连续子串；`sentenceIndex` 按 `[S0]..[Sn]` 的 0 基下标校验。枚举非法的数值不被丢弃，只在事实中标记。

> 低风险对按指标限量：HIGH/MEDIUM 全量保留，LOW 每指标最多 500 对；本轮抑制 181221 对低风险笛卡尔对（见 JSON `groupingPolicy.pairCap`）。

## 2. S08 类“选修人数差异”显式判定

**命中状态：`HIT`**

命中：`clause-0295`（30 人，校内公选课）与 `clause-0315`（120 人，通识教育选修课程教学班）构成同指标不同口径，属于 S08 类“选修人数差异”高危串台。

- `K2P-000371` / HIGH：`clause-0295` 的 `30 人`（校内公选课） vs `clause-0315` 的 `120 人`（通识教育选修课程教学班）
- `K2P-000372` / HIGH：`clause-0295` 的 `30-150 人`（校内公选课） vs `clause-0315` 的 `120 人`（通识教育选修课程教学班）

## 3. 最典型 3 组串台雷区（按 HIGH→MEDIUM→LOW 排序）

### 3.1 [HIGH] `absence_ratio` / `K2P-000001`

- 相似度（subjectScope 中文 2-gram Jaccard）：`0.5000`
- 差异：阈值/数值不同：三分之一学时 vs 30%；单位不同：OTHER vs %；比较符不同：GTE vs GT；适用对象 2-gram Jaccard=0.5000

| 侧 | chunkId | 条款 | 句下标 | rawValue | 适用对象 | 来源 task |
| --- | --- | --- | ---: | --- | --- | --- |
| 左 | `clause-0281` | 第四十二条 | 0 | `三分之一学时` | 学生缺课 | `k2-0066` |
| 右 | `clause-0304` | 第十五条 | 2 | `30%` | 缺课学生 | `k2-0075` |

> 左原文（clause-0281 S0）：第四十二条 学生缺课达到三分之一学时或缺交、迟交作业达到三分之一的，任课教师应取消其课程考核资格。

> 右原文（clause-0304 S2）：学生缺课累计超过该门课程学期总学时数的 30% 时，其平时成绩评定为不及格，不允许参加课终考核，课程成绩按 0分登记。

### 3.2 [HIGH] `class_size_limit` / `K2P-000002`

- 相似度（subjectScope 中文 2-gram Jaccard）：`0.1667`
- 共享领域关键词：教学班、课程
- 差异：阈值/数值不同：50 人 vs 1名；比较符不同：LTE vs EQ；适用对象 2-gram Jaccard=0.1667；共享领域关键词：教学班、课程

| 侧 | chunkId | 条款 | 句下标 | rawValue | 适用对象 | 来源 task |
| --- | --- | --- | ---: | --- | --- | --- |
| 左 | `clause-0315` | 第六条 | 0 | `50 人` | 学科基础和专业课程教学班 | `k2-0076` |
| 右 | `clause-0533` | 第三条 | 1 | `1名` | 国际班学分课程外英语学科竞赛教学班级 | `k2-0183` |

> 左原文（clause-0315 S0）：第六条 为提高课堂教学质量，课堂教学应尽量采用小班教学，学科基础和专业课程一个教学班原则上不超过 50 人，通识教育必修课程一个教学班原则上不超过 90 人，通识教育选修课程一个教学班原则上不超过 120 人。

> 右原文（clause-0533 S1）：（一）国际班英语竞赛奖学金在学校组织的国际班学分课程外英语学科竞赛中，按教学班级评出一等奖 1名，二等奖 2名，三等奖 3名。

### 3.3 [HIGH] `class_size_limit` / `K2P-000003`

- 相似度（subjectScope 中文 2-gram Jaccard）：`0.1667`
- 共享领域关键词：教学班、课程
- 差异：阈值/数值不同：50 人 vs 2名；比较符不同：LTE vs EQ；适用对象 2-gram Jaccard=0.1667；共享领域关键词：教学班、课程

| 侧 | chunkId | 条款 | 句下标 | rawValue | 适用对象 | 来源 task |
| --- | --- | --- | ---: | --- | --- | --- |
| 左 | `clause-0315` | 第六条 | 0 | `50 人` | 学科基础和专业课程教学班 | `k2-0076` |
| 右 | `clause-0533` | 第三条 | 1 | `2名` | 国际班学分课程外英语学科竞赛教学班级 | `k2-0183` |

> 左原文（clause-0315 S0）：第六条 为提高课堂教学质量，课堂教学应尽量采用小班教学，学科基础和专业课程一个教学班原则上不超过 50 人，通识教育必修课程一个教学班原则上不超过 90 人，通识教育选修课程一个教学班原则上不超过 120 人。

> 右原文（clause-0533 S1）：（一）国际班英语竞赛奖学金在学校组织的国际班学分课程外英语学科竞赛中，按教学班级评出一等奖 1名，二等奖 2名，三等奖 3名。

## 4. 按 metricType 分布

| metricType | 事实数 | chunk 数 | 串台对 | HIGH | MEDIUM | LOW | 单位 | 单位敏感 |
| --- | ---: | ---: | ---: | ---: | ---: | ---: | --- | --- |
| `absence_ratio` | 7 | 6 | 19 | 1 | 3 | 15 | %、OTHER | True |
| `class_size_limit` | 5 | 2 | 6 | 6 | 0 | 0 | 人 | False |
| `credit_requirement` | 394 | 25 | 3679 | 332 | 2847 | 500 | OTHER、学分 | True |
| `deadline_days` | 126 | 85 | 1165 | 17 | 648 | 500 | OTHER、天 | True |
| `duration_limit` | 111 | 78 | 795 | 11 | 284 | 500 | OTHER、年 | True |
| `elective_headcount` | 4 | 3 | 5 | 5 | 0 | 0 | 人 | False |
| `fee_or_amount` | 47 | 22 | 630 | 15 | 115 | 500 | OTHER | False |
| `grade_or_gpa_threshold` | 171 | 37 | 2393 | 141 | 1752 | 500 | OTHER、分 | True |
| `headcount_limit` | 50 | 34 | 589 | 4 | 85 | 500 | OTHER、人 | True |
| `other` | 450 | 105 | 4248 | 349 | 3399 | 500 | %、OTHER、人、分、年、次 | True |
| `rank_percent` | 167 | 76 | 1427 | 107 | 820 | 500 | %、OTHER | True |

## 5. 校验拒绝原因

| 原因 | 数量 | 说明 |
| --- | ---: | --- |
| `raw_value_not_verbatim` | 28 | rawValue 不在原句（幻觉/改写） |
| `raw_value_non_numeric` | 7 | rawValue 不含数字 |

## 6. 生成元信息

| 输入 | 字节数 | 行数 | SHA-256 |
| --- | ---: | ---: | --- |
| `artifacts/deepseek-batch-20261204/kb_enrichment/outputs/k2_raw_01.jsonl` | 136699 | 85 | `cc946e30ff4eda048673805d9ee7d236a4419abbca8e04e48ad6834b3973f911` |
| `artifacts/deepseek-batch-20261204/kb_enrichment/outputs/k2_raw_02.jsonl` | 335014 | 85 | `ea16c4374f6a8bfe260c7ded790651b48f638e7ced582796cbda5e26b721ebc3` |
| `artifacts/deepseek-batch-20261204/kb_enrichment/outputs/k2_raw_03.jsonl` | 157838 | 85 | `8ad315ee97002e3bb8dd9e9c419e9208da4d8b6935ca5e8910088ee48c44c07a` |
| `artifacts/deepseek-batch-20261204/kb_enrichment/outputs/k2_raw_04.jsonl` | 349225 | 84 | `10743a3225b2b3bd526b4445b598b5ad68cedc3a860962f3c1f688342cddfb47` |

> `numeric_hard_facts_v1.jsonl` 仅包含逐字校验通过的事实；被拦截事实见本报告与雷达 JSON 的 `rejectedFacts`。
