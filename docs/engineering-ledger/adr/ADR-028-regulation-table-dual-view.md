# ADR-028 规章表格的检索摘要与可引用原文

## 1. Context & Constraints

规章表格需要支持口语问法、数值区间和课程代码召回，生成侧需要保留列名、单元格和可核对的原文坐标。沿用 WSL2 上现有 PG16/pgvector 镜像与索引服务，单人可维护，提取可离线运行，学生端仍使用既有可见性规则和 UTF-16 引用契约。PDF 解析为可选依赖，合规要求限制真实资料及凭证进入实证包。

## 2. Options Considered

| 方案 | 效果与能力 | 资源与延迟 | 运维与可逆性 |
| --- | --- | --- | --- |
| 单存 Markdown | 原文可复核，检索直接匹配原文 | 单视图，复用现有索引 | 实现简单，旧资料直接兼容 |
| Markdown 原文 + 确定性检索摘要 | 按列描述每行，保留数值和代码，原文可复核 | 本地字符串处理，增加摘要列与索引写入 | 沿用同库，可分批导入；旧行按空列回退 |
| Markdown 原文 + LLM 生成摘要 | 可补充同义表达，摘要可能误写数值 | 引入模型调用、耗时与费用 | 需要版本化提示词及额外审核，回退时需重建向量 |

## 3. Decision

使用只追加的 [V32](../../../knowledge/src/main/resources/db/migration/V32__add_table_chunk_role_and_dual_view.sql) 存储可空检索和生成视图。表格作为独立 `TABLE` 切片，原文与生成视图共用规范 Markdown 及校验和。向量输入及词法排序使用检索摘要，分词覆盖摘要与原文字段。摘要变化时复用键包含摘要指纹。

[离线提取器](../../../knowledge/scripts/extract_regulation_tables.py) 拼接满足页边界与表头证据条件的续表（提供可选 `hasHeader` 显式标注并在未知态区分新表头与数据续行），每个拆分片段重复表头并按行计算精确 `pageStart`/`pageEnd`。证据分段保留整行和原始 UTF-16 坐标（连续合并过短退化表至满足最小引文长度），证据打包强制保留表头与同行多句表格脚注。

## 4. Rejected Rationale

- 单存 Markdown 依赖查询与表格符号及局部文本的匹配，缺少明确的列值关系描述。
- LLM 摘要增加离线提取成本，数值漂移需要额外的验证与复核流程。

## 5. Revisit Trigger

真实表格评测出现反复的同列异表误拼接时，重新评估版面边界与章节约束。表格问题的独立召回评测显示摘要无法覆盖跨行关系时，比较按问题构造行级召回或受约束的语义增强。PG16 实测发现词法查询超过既定延迟预算时，检查摘要 GIN 的执行计划及写入成本。

## 6. Evidence Links

[离线复盘与一键复现命令](../evidence/step5-regulation-table-dual-view/report.md) · [指标](../evidence/step5-regulation-table-dual-view/metrics.json) · [用例](../evidence/step5-regulation-table-dual-view/cases.json)
