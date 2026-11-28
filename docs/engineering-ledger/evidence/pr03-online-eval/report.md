# PR 3 在线端到端闭环黄金集评测报告

- **验证级别**：`REAL_PG16 + REAL_ONLINE_API`（真实 PG16 + 真实百炼三模型）
- **模型配置**：Embedding=`qwen3.7-text-embedding-flash`（1024 维）、Rerank=`qwen3.7-text-rerank`、Chat=`qwen-plus`（`temperature=0`）
- **样本规模**：38 条 5 维分层黄金集（全量执行 `Pass@1`）+ 每类 4 条共计 20 条核心子集（3 次独立运行 `Pass^3`）
- **Token 成本（Pass@1 全集实测）**：Chat Prompt=`43667`，Completion=`5969`，Total=`49636`；Embedding 总消耗=`20177`

## 1. 四层漏斗指标与 P0 硬门槛

| 漏斗层 | 核心指标 | 实测值 | 门禁要求 | 结论 |
| --- | --- | ---: | ---: | --- |
| **Routing** | 澄清分流准确率 / 过度追问率 | 1.0000 / 0.0000 | ≥ 0.85 / 极低 | PASS |
| **Routing** | 冲突前置拦截零 LLM / `RE_RETRIEVE` 覆盖 | 1.0000 / 1.0000 | 1.0000 / 1.0000 | PASS |
| **Retrieval** | 规则题 Recall@5 / 多条款 All-Hit@5 | 1.0000 / 1.0000 | ≥ 0.90 / ≥ 0.85 | PASS |
| **Retrieval** | 回答但书保留率 / 跨年级串台数 | 1.0000 / **0** | 高保留 / **0 (P0)** | PASS |
| **Verification** | Layer-1 首次通过率 / 重写次数(修复率) | 1.0000 / 0 (1.0000) | 确定性拦截 | PASS |
| **Verification** | Fail-Safe 拦截次数 / 捏造引用数 | 0 / **0** | 有界兜底 / **0 (P0)** | PASS |
| **Decision** | 越界拒答 P / R / F1 | 1.0000 / 1.0000 / 1.0000 | 高拒答 F1 | PASS |
| **Decision** | **`Pass@1`（38题）/ `Pass^3`（20核心题）** | **1.0000 / 0.9500** | 稳定可信 | **PASS** |

## 2. 分层类别拆解与端到端延迟

- **端到端 Wall Latency**：`P50 = 4124.57 ms`，`P95 = 9460.15 ms`（均值拆分：Retrieval `182.26 ms` + Rerank `188.76 ms` + Chat LLM `3617.82 ms` + Layer-1 Verifier `0.08 ms`）

| 类别 | 样本数 | Pass@1 | 路由准确率 | Pass^3 子集数 | Pass^3 |
| --- | ---: | ---: | ---: | ---: | ---: |
| `missing_condition_clarification` | 8 | 1.0000 | 1.0000 | 4 | 0.7500 |
| `colloquial_paraphrase_qa` | 8 | 1.0000 | 1.0000 | 4 | 1.0000 |
| `multi_clause_and_proviso` | 8 | 1.0000 | 1.0000 | 4 | 1.0000 |
| `cohort_conflict_and_disambiguation` | 7 | 1.0000 | 1.0000 | 4 | 1.0000 |
| `out_of_scope_abstention` | 7 | 1.0000 | 1.0000 | 4 | 1.0000 |

## 3. 典型失败/重写/拦截归因摘要

- **`G06`**（`missing_condition_clarification`）：pass=true, retries=0, failSafe=0, reRetrieve=1, audit=[TASK_CREATED, TASK_CLAIMED, TASK_WAITING_USER, TASK_CLARIFICATION_RESUMED, TASK_CLAIMED, RE_RETRIEVE, TASK_COMPLETED]
- **`G07`**（`missing_condition_clarification`）：pass=true, retries=0, failSafe=0, reRetrieve=1, audit=[TASK_CREATED, TASK_CLAIMED, TASK_WAITING_USER, TASK_CLARIFICATION_RESUMED, TASK_CLAIMED, RE_RETRIEVE, TASK_COMPLETED]
- **`G25`**（`cohort_conflict_and_disambiguation`）：pass=true, retries=0, failSafe=0, reRetrieve=1, audit=[TASK_CREATED, TASK_CLAIMED, TASK_WAITING_USER, TASK_CLARIFICATION_RESUMED, TASK_CLAIMED, RE_RETRIEVE, TASK_COMPLETED]
- **`G26`**（`cohort_conflict_and_disambiguation`）：pass=true, retries=0, failSafe=0, reRetrieve=1, audit=[TASK_CREATED, TASK_CLAIMED, TASK_WAITING_USER, TASK_CLARIFICATION_RESUMED, TASK_CLAIMED, RE_RETRIEVE, TASK_COMPLETED]
- **`G27`**（`cohort_conflict_and_disambiguation`）：pass=true, retries=0, failSafe=0, reRetrieve=1, audit=[TASK_CREATED, TASK_CLAIMED, TASK_WAITING_USER, TASK_CLARIFICATION_RESUMED, TASK_CLAIMED, RE_RETRIEVE, TASK_COMPLETED]

## 4. 未验证边界声明（诚实披露）

- `Pass^3` 评测在 5 类每类各取 4 条的 20 条分层核心子集（见 `pass_hat_3_case_ids`）上执行 3 轮，未在全部 38 条上执行 3 轮全量重复以控制公网费用。
- 本评测知识库写入 7 份典型校规文档（265 父条款 + 240 条 2021 高干扰条款），尚未把 339 页整本 PDF 全部入库跑公网问答；PDF 切分质量审计已单独通过 CLI 在 `/tmp/pr3-handbook-audit/` 验证完毕。

## 5. 一键复现命令

```bash
TEMP_PW=$(cat /proc/sys/kernel/random/uuid)
docker run -d --name zhku-golden-pg16 -p 127.0.0.1:55442:5432 \
  -e POSTGRES_USER=zhkuagent -e POSTGRES_DB=zhkuagent_rulecheck_e2e \
  -e POSTGRES_PASSWORD="$TEMP_PW" pgvector/pgvector:0.8.6-pg16-bookworm

DASHSCOPE_API_KEY="$YOUR_KEY" ZHKU_DB_PASSWORD="$TEMP_PW" ./mvnw -pl knowledge \
  -Dmaven.repo.local=/mnt/c/Users/nangua/.m2/repository -o test \
  -Dzhku.online.eval=true -Dzhku.ablation.writeLedger=true \
  -Dzhku.db.url=jdbc:postgresql://127.0.0.1:55442/zhkuagent_rulecheck_e2e \
  -Dtest=RuleAgentOnlineGoldenEvalTempDbTest

docker rm -f zhku-golden-pg16
```
