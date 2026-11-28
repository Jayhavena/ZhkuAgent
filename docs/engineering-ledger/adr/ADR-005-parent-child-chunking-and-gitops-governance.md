# ADR-005: 按“编/章/节/条”父子切片（保护但书）与 GitOps 离线规则治理

- **状态**：Accepted（PR 2 已落地）
- **日期**：2026-11-28
- **关联代码与迁移**：`StructuredRuleChunker.java`、`StructuredRuleDocument.java`、`RuleHandbookChunkerCli.java`、`JdbcStructuredRuleIngestor.java`、`RuleVersionConflictDetector.java`、`V25__add_structured_rule_chunk_and_hybrid_retrieval.sql`

## 1. Context & Constraints

- **业务目标**：高校学生手册和培养方案存在大量“先陈述一般规定，末尾以‘但……除外’‘有下列情形之一的除外’逆转结论”的长条款；同时存在按入学年级隔离（如 2022 级 20 学分上限 vs 2024 级 24 学分上限）与全族废止替代（`SUPERSEDED`）的复杂版本治理需求。
- **硬约束**：
  1. 校规问答属于高风险合规场景，**严禁仅返回被截断的正文或跳过“但书”条件**，也不能把未经人工核对的 OCR 原文直接暴露给学生；
  2. 项目处于单兵维护阶段，现阶段没有人力建设并维护重型在线 PDF Diff Web 审批后台（HITL UI）；
  3. 入库与检索必须保持 `V1`–`V24` 已审核资料与 `schemaVersion=3` 合同零破坏。

## 2. Options Considered

| 候选方案 | 但书完整性与防串台能力 | 工程与审核成本 | 运维复杂度 | 可逆性 |
| --- | --- | --- | --- | --- |
| **方案 A（选型）：按“编/章/节/条”父子切片（保护但书）+ `COEXIST_BY_COHORT`/`SUPERSEDE` + GitOps 离线 CLI Diff + 冲突信号拦截** | 真实 PG16 消融：但书完整率 `1.0000`（vs `E0=0.0000`）；跨年级串台 `0`（vs `E0=24`）；全集冲突准确率 `1.0000`（误报 `8→0`，Cat5 `1.0000`） | 复用 `git diff` + SHA-256 指纹核对，无新增前端工程 | **极低**：纯离线 CLI（JSON/Markdown）+ PG 单事务入库 | **高**：`chunking_version` 隔离，支持并存与回滚 |
| **方案 B（弃选）：定长滑动窗口切片（或纯按条/段机械切分）** | 机械滑窗及 `FactAwareChunker` 按 `一、/二、` 拆块会切碎主句与“但……除外”分支（实测 `E0` 但书完整率 `0.0000`） | 实现最简单，但把纠错负担全部推给下游大模型幻觉 | **低**：无需结构化解析器 | **高**：需递增 `chunking_version` 重建索引 |
| **方案 C（弃选）：建设在线 PDF 上传、Diff 与人工审批后台（HITL Web UI）** | 业务人员可直接浏览器操作 | 需额外开发富文本/PDF 对比前端、多级权限审批流与状态机，工期长且引入大量非核心 UI 维护面 | **高**：前后端界面、文件存储与鉴权扩展维护成本高 | **中**：一旦形成后台状态依赖较难精简回退 |

## 3. Decision

采用 **方案 A**：

1. **父子条款切片与但书保护**（[`knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/StructuredRuleChunker.java`](../../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/StructuredRuleChunker.java)）：
   - 按 `第X编 / 第X章 / 第X节 / 第X条` 确定性解析完整条款作为 `PARENT`（写入 `hierarchy_path`、`clause_no`、`source_locator`、`content_checksum`）；
   - 仅当条款正文超过 `maxChildChars`（默认 450）时拆分为 `CHILD` 检索单元，`mergeProvisosAndEnumerations()` 强制将 `但/但是/其中/除外/有下列情形/（一）/一、` 等但书与列举项粘合到同一子切片，绝不拆离主句；
   - `JdbcStructuredRuleIngestor` 仅对叶子检索单元建立向量（`V25` 约束父条款不允许自环嵌套），`PgHybridRuleRetriever.loadLeafAndParentRows()` 命中子切片后按 `parent_chunk_id` 回溯并去重折叠回完整 `PARENT` 正文喂给重排器和上层推理。
2. **GitOps 离线 CLI 与事务级版本治理**（[`knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/RuleHandbookChunkerCli.java`](../../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/RuleHandbookChunkerCli.java)、[`knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/JdbcStructuredRuleIngestor.java`](../../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/JdbcStructuredRuleIngestor.java)）：
   - 离线 CLI 将 PDF/文本确定性导出带原件 SHA-256 的 JSON + Markdown，供 `git diff` 审阅；
   - 入库在事务外算完所有叶子向量，单事务内按 `COEXIST_BY_COHORT`（多年级并存）或 `SUPERSEDE_PREVIOUS_IN_FAMILY`（整族替代旧版为 `SUPERSEDED` + `INTERNAL_ONLY`）原子落盘。
3. **未声明年级冲突拦截与竞争力门控**（[`knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/RuleVersionConflictDetector.java`](../../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/RuleVersionConflictDetector.java)、[`knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/PgHybridRuleRetriever.java`](../../../knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/PgHybridRuleRetriever.java)）：
   - `PgHybridRuleRetriever.retrieve()` 在 `reranker.rerank()` 之后（`topK < 2` 时回退融合排序）执行冲突检测，避免对 `candidateLimit=20` 粗召回尾部噪声全量报警；
   - 当 `request.cohort() == null` 时，`DetectionPolicy.DEFAULT` 仅在核心窗口（前 5 席）内检查进入前 2 席主导位、满足相对分差比（RRF `0.85` / Rerank `0.75` 且 `>= 0.20`），且条款号归一相等或内容词元 Dice `>= 0.35` 的同族多版本集群，产出 `VersionConflict` 交由上层状态机转入 `WAITING_USER` 追问年级。

## 4. Rejected Rationale

- **为什么否决固定字数滑窗与旧版扁平切分**：`FactAwareChunker` 与机械滑窗在 `一、/二、` 处切断，导致“但有下列情形之一的除外”与具体例外条件分处不同 chunk；实测 `E0` 基线 5 道含但书探针的完整召回率只有 `0.0000`（0/5）。
- **为什么否决在线审批后台**：当前团队与项目周期聚焦于高可靠检索和查证引擎（PR 1–PR 3）；学生手册与培养方案每年仅集中修订一两次，GitOps 离线 CLI + `git diff` + SHA-256 校验已能提供强可审计性与零运维开销。

## 5. Revisit Trigger

当发生以下任一情况时重新评估或调优 `DetectionPolicy` 参数与治理流程：

1. **尾部误报收敛验证记录（已解决）**：早期提交 `857af33a` 在 `candidateLimit=20` 粗召回池上全族聚合曾导致 `E1` `4` 次、`E4` `8` 次非冲突误报（全集准确率 `0.6190`）；经将冲突检测后移至重排视图并引入窗口/席位/分差/主题相关性门控后，真实 PG16 消融中 `E1` 与 `E4` 误报均收敛为 `0`（全集冲突准确率 `1.0000`、`Cat5` `1.0000`）。后续在 PR 3 跑通真实在线 Embedding 与 `qwen3.7-text-rerank`（`E5`）时，若出现真实多版本漏报（Recall < `1.0000`）或重排分差过近引起的新增误报，应基于在线评测集微调 `DetectionPolicy` 的窗口/比值阈值；
2. 校方教务部门非技术人员需要每周高频自助发布动态通知且无法使用 Git CLI 时，再考虑在现有治理表之上加一层轻量受控审核 UI。

## 6. Evidence Links

- PR 2 消融实证（含但书完整率、串台清零与冲突误报发现）：[`docs/engineering-ledger/evidence/pr02-hybrid-retrieval/report.md`](../evidence/pr02-hybrid-retrieval/report.md)、[`docs/engineering-ledger/evidence/pr02-hybrid-retrieval/cases.json`](../evidence/pr02-hybrid-retrieval/cases.json)
- 结构化切片与冲突测试复现命令：
  ```bash
  ./mvnw -pl knowledge -Dmaven.repo.local=/mnt/c/Users/nangua/.m2/repository -o test \
    -Dtest=StructuredRuleChunkerTest,RuleHybridFusionAndConflictTest
  ```
