# PR 4 整本 2025 版学生手册（1,281 切片）全量噪声压测与 HTTP 联调实证报告

- **验证级别**：`REAL_PG16 + REAL_ONLINE_API + FULL_2025_HANDBOOK_1281`（压测 32 题） / `REAL_PG16 + REAL_ONLINE_API + REAL_HTTP_E2E`（全链路 HTTP 联调 + 前端 `v3` JS 契约校验）
- **PostgreSQL 容器**：`pgvector/pgvector:0.8.6-pg16-bookworm`（PostgreSQL `16.15`）
- **模型配置**：Embedding=`qwen3.7-text-embedding-flash`（1024 维）、Rerank 主=`qwen3.7-text-rerank` / 备=`qwen3-rerank`（实际 32 题全部自动故障切换至 `qwen3-rerank`）、Chat=`qwen-plus`（`temperature=0.0`）
- **全量入库规模与存储实测**：
  - 2025 版学生手册（`sourceSha256=dd036279ca21beea40351815d21d6d49f1037448a4df45c95e1eb2f8b199f653`）共切分 **`1,281`** 条（`PARENT=1,141`、`CHILD=140`、叶子向量 **`1,233`**，覆盖 `49` 编、`173` 章、`200` 节，最长切片 `3,911` 字符），叠加 **`9`** 条跨年级补充切片，PG16 总计 **`1,290` 切片 / `1,242` 索引向量**；
  - 首次百炼全量向量化耗时 `189,519 ms`（`127` 批、`124,574` tokens），数据库入库耗时 `10,486 ms`；
  - PG16 存储体量：`knowledge_chunk` 总计 `15,450,112` B（表 `2,015,232` B、TSV GIN `3,760,128` B、TRGM GIN `6,602,752` B），`retrieval_index_entry` 总计 `24,748,032` B（表 `425,984` B、1024 维 HNSW 索引 `10,158,080` B）；真实 `EXPLAIN ANALYZE` 校验确认 `idx_retrieval_index_entry_embedding_1024_hnsw`（`1.218 ms`）、`idx_knowledge_chunk_lexical_tsv_gin`（`1.731 ms`）与 `idx_knowledge_chunk_content_trgm_gin`（`3.664 ms`）均命中索引。

---

## 1. 受控库 vs 全量 1,281 切片调优前后横向对比

| 维度 | 核心指标 | PR 3 受控库 (7 文档 / 268 向量) | PR 4 全量调优前 (339 页 / 1,281 切片) | PR 4 全量调优后 (339 页 / 1,281 切片) | 变化说明 |
| --- | --- | ---: | ---: | ---: | --- |
| **综合** | `Pass@1` | **1.0000** (38/38) | **0.8750** (28/32) | **0.9063** (29/32) | 调优后净增 `+0.0313`（修回 `S03`/`X02`/`X04`） |
| **分层** | `Layer A`（20 题） / `Layer B`（12 题）`Pass@1` | `-` | `0.9500` / `0.7500` | `0.9500` / `0.8333` | 跨章混淆难题提升 `+0.0833` |
| **路由** | Clarification Routing / Over-Clarification | `1.0000` / `0.0000` | `0.9688` / `0.0000` | **`1.0000` / `0.0000`** | 缺考词表扩展修复 `S03`，零过度澄清 |
| **路由** | 前置版本冲突误报 / `RE_RETRIEVE` 执行率 | `0` / `1.0000` | `0` / `0.8000` | **`0` / `1.0000`** | 领跑比收紧至 `0.90`，全量下零冲突误报 |
| **检索** | `Recall@5` / `Recall@K` (`K=8`) | `1.0000` / `-` | `1.0000` / `-` | **`1.0000` / `1.0000`** | 目标主条款稳定进入前列 |
| **检索** | 多条款 `All-Hit@5` / `All-Hit@8` | `1.0000` / `-` | `0.7692` / `-` | `0.7692` / **`0.8462`** | `topK` 放宽至 8 救回第 3 互补条款（如 `X08`） |
| **精排** | Rerank 降级回 RRF / 备选模型接管 | `0` / `0` | `20` / `0` | **`0` / `32`** | `403` 自动切换 `qwen3-rerank` + 5m 冷却 |
| **核验** | Layer-1 First-Pass Prec / 重写次数(Fail-Safe) | `1.0000` / `0` (`0`) | `0.9688` / `1` (`1`) | `0.9688` / `1` (`1`) | 唯一失败 `X05` 由 Fail-Safe 安全截断 |
| **P0 红线** | 捏造引用 / 跨年级串台 | **`0` / `0`** | **`0` / `0`** | **`0` / `0`** | 严格零幻觉、零串台 |
| **拒答** | Abstention Precision / Recall / F1 | `1.0000` | `1.0000` | **`1.0000`** | 7 题越界全部拒答，`FastAbstain=0` |
| **延迟** | Retrieval / Rerank / LLM / Verify 均值 (ms) | `182.26` / `188.76` / `3617.82` / `0.08` | `777.91` / `191.97` / `6382.56` / `2.75` | `620.34` / `282.56` / `6164.84` / `2.16` | Retrieval P50/P95=`612/841 ms`；Rerank P50/P95=`240/505 ms` |
| **端到端** | Wall `P50` / `P95` (ms) | `4124.57` / `9460.15` | `5822.47` / `12856.25` | `5507.14` / **`12448.72`** | `Layer A P95=8,952.68 ms`；`Layer B P95=25,589.75 ms` |
| **成本** | Chat Total Tokens / Query Embed Tokens | `49,636` / `-` | `60,558` / `2,670` | `76,249` (`67,471` in + `8,778` out) / `2,715` | 手册一次性入库向量消耗 `124,574` tokens |

---

## 2. 组件净收益拆解与典型 Case 归因

### 2.1 修复翻盘与收益验证
- **`S03`（`layer_a_regression_clarification`，基线失败 → 调优通过）**：手册原文《本科课程考核管理规定》及《学分制学籍管理规定》中多处采用“按缺考处理”“不参加课程学习和考核”，而非单一字面词“旷考”。`HybridSlotGapAnalyzer` 同步覆盖“旷考/缺考/不参加课程学习和考核”后，Turn-1 正确路由 `WAITING_USER`，用户补充“无故缺考”后触发 `RE_RETRIEVE` 并准确命中 `第四十五条` 与 `第四十八条`。
- **`X02`（`layer_b_cross_chapter_confusion`，基线失败 → 调优通过）**：基线因 `qwen3.7-text-rerank` `HTTP 403` 退回纯 RRF，丢失 `学分制学籍管理规定 > 第五十二条`（留校察看未解除按结业处理）；切换 `qwen3-rerank` + `candidateLimit=32` / `topK=8` 后，`第五十二条` 进入 Rank #2，耗时由 `9,794.94 ms` 降至 `6,624.06 ms`。
- **`X04`（`layer_b_cross_chapter_confusion`，基线失败 → 调优通过）**：基线在 RRF 降级下出现 `MISSING_CITATIONS` 并触发 Fail-Safe（`12,164.85 ms`）；调优后一次通过 Layer-1 核验（`retries=0`，`9,216.70 ms`），完整汇总处分期限及奖/助学金取消规则。
- **`X08`（`layer_b_cross_chapter_confusion`，`All-Hit@5=false` → `All-Hit@8=true`）**：`第二十一条`（重修及格按 0 绩点折算）在精排后位列第 7；将 `topK` 与 `topN` 由 5 放宽至 8 后，该条款稳定进入生成窗口。

### 2.2 残余 3 例未通过样本剖析（诚实记录）
1. **`S08`（`layer_a_regression_direct_qa`）**：检索 `All-Hit@8=true` 命中《选修课程管理办法》`第六条`（“选课人数一般要求 30-150 人”）与《课堂教学管理实施细则》`第六条`（“通识教育选修课程一个教学班原则上不超过 120 人”），`qwen-plus` 逐字引用了两条原文并作答上限 `120` 人，未捏造内容，但未命中压测脚本对 `150` 的关键字断言（反映跨条款数字口径差异）。
2. **`X05`（`layer_b_cross_chapter_confusion`）**：3 子问跨章复合题要求同时命中《国家奖助学金实施办法》`第六条`、`第七条`、`第二十四条`，其中`第二十四条`未进 Top-8（`All-Hit@8=false`），同时 `qwen-plus` 首轮与重写均触发 `CLAUSE_NO_MISMATCH`，由 Layer-1 Fail-Safe 安全截断为 `FAILED`（`claims=[]`、零捏造引用），单题耗时 `25,589.75 ms`，直接拉高整体 `Wall P95` 至 `12,448.72 ms`。
3. **`X07`（`layer_b_cross_chapter_confusion`）**：《学分制学籍管理规定》`第十六条`被 1,281 切片中的相近考核条款挤出 Top-8（`All-Hit@8=false`），生成模型未越权编造，仅据实回答 `第四十五条` 缓考与 0 分条款，故判为未覆盖“补考”子问。

---

## 3. 真实全量 HTTP 全链路 E2E 与前端 `schemaVersion=3` JS 契约校验

在独立 PG16 容器（`127.0.0.1:55445`，入库 `1,290` 切片 / `1,242` 索引向量，Flyway `V1`–`V25`）上运行 `RuleAgentOnlineFullHandbookHttpTempDbTest`（`mode=ONLINE`）：
- **安全与权限边界**：未登录访问 `/tasks/capabilities` 与 `POST /tasks` 均返回 `401`；缺 CSRF 返回 `403`；跨用户读取 `/tasks/{id}` 与 `/originals/{token}` 均返回 `404`。
- **完整业务路径（`4/4` 导出快照全部通过前端 `agent/frontend/src/api/rule-agent-contract.js#validateRuleAgentSnapshot` `schemaVersion=3` 校验，错误数 `0`）**：
  - 直答路径：`RESOLVED / SUCCEEDED / LIVE_AGENT / NOT_APPLICABLE`，`/originals/{token}` 返回 `200` 且原文校验匹配；
  - 澄清路径：`WAITING_USER` → `POST /messages`（`"我是2024级"`）→ `RE_RETRIEVE` → `RESOLVED / SUCCEEDED`（`24` 学分 / `155` 学分），PG `task_audit_events` 实测含 `RE_RETRIEVE` 与真实 Token 审计（`prompt_tokens=1,791`、`completion_tokens=155`、`total_tokens=1,946`）；
  - 越界拒答：`RESOLVED / INCOMPLETE / coverage=NONE / claims=[]`。
- **事务外执行与 Hikari 连接池零占用**：在路径 a 零并发 HTTP 轮询的静默外调窗口内对 `HikariPoolMXBean.getActiveConnections()` 连续采样 **`160`** 次，最大活跃连接数严格为 **`0`**；全部 **`3`** 次真实大模型 HTTP 调用线程的 `TransactionSynchronizationManager.isActualTransactionActive()` 违例数严格为 **`0`**。

---

## 4. 未验证边界声明（诚实披露）

1. **端到端 `Wall P95 = 12,448.72 ms` 超出 10 秒目标**：`Layer A P95 = 8,952.68 ms`（达标），PG16 检索 `P95 = 841 ms`、重排 `P95 = 505 ms`；超标根因是 `qwen-plus` 在 `Layer B` 长文本及 `X05` 触发 1 次重写时的推理时长（`llm_p95 = 11,319 ms`，`X05 = 25,589.75 ms`）。
2. **重排主模型额度受限**：当前账号下 `qwen3.7-text-rerank` 返回 `HTTP 403`（额度耗尽），调优后 32 题压测与 HTTP E2E 的精排阶段均由自动切换后的 `qwen3-rerank` 完成，待额度恢复后需补充主模型同规模对比。
3. **压测覆盖度与缓存边界**：全量 1,281 切片压测按成本边界仅运行单轮 `Pass@1`（32 题），未在其上执行 `Pass^3` 三轮全量重复；入库向量复用了同会话真实百炼 `qwen3.7-text-embedding-flash` 生成并落盘的缓存（清理阶段已删除临时缓存，查询向量与聊天/重排全程实时走公网 API）。

---

## 5. 一键复现命令

```bash
# 1) 启动隔离 PG16 容器并跑全量 1,281 切片 32 题压测（注意避开 54329 演示库）
TEMP_PW=$(cat /proc/sys/kernel/random/uuid)
docker run -d --rm --name zhku-pr4-stress-pg16 -p 127.0.0.1:55444:5432 \
  -e POSTGRES_USER=zhkuagent -e POSTGRES_DB=zhkuagent_rulecheck_e2e \
  -e POSTGRES_PASSWORD="$TEMP_PW" pgvector/pgvector:0.8.6-pg16-bookworm

DASHSCOPE_API_KEY="$YOUR_KEY" ZHKU_DB_PASSWORD="$TEMP_PW" ./mvnw -pl knowledge \
  -Dmaven.repo.local=/mnt/c/Users/nangua/.m2/repository -o test \
  -Dzhku.online.eval=true -Dzhku.ablation.writeLedger=true \
  -Dzhku.db.url=jdbc:postgresql://127.0.0.1:55444/zhkuagent_rulecheck_e2e \
  -Dtest=RuleAgentFullHandbookStressTempDbTest
docker rm -f zhku-pr4-stress-pg16

# 2) 全量手册在线 HTTP E2E + 前端 schemaVersion=3 JS 契约校验
TEMP_PW=$(cat /proc/sys/kernel/random/uuid)
docker run -d --rm --name zhku-pr4-http-pg16 -p 127.0.0.1:55445:5432 \
  -e POSTGRES_USER=zhkuagent -e POSTGRES_DB=zhkuagent_rulecheck_e2e \
  -e POSTGRES_PASSWORD="$TEMP_PW" pgvector/pgvector:0.8.6-pg16-bookworm

DASHSCOPE_API_KEY="$YOUR_KEY" ZHKU_DB_PASSWORD="$TEMP_PW" ./mvnw -pl knowledge \
  -Dmaven.repo.local=/mnt/c/Users/nangua/.m2/repository -o test \
  -Dzhku.online.eval=true \
  -Dzhku.db.url=jdbc:postgresql://127.0.0.1:55445/zhkuagent_rulecheck_e2e \
  -Dtest=RuleAgentOnlineFullHandbookHttpTempDbTest
docker rm -f zhku-pr4-http-pg16
```
