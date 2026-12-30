# ZhkuAgent 可复现真实模型评测执行方案

> 基线提交：`main` @ `c983fb0c`（PR #44 合入后）· 计划 ID：`real-model-eval-judge-consensus-v2`
> 已提交的 v1 预检报告仅作历史记录。v2 锁定裁判、证据投影、计分和统计代码。旧探针与单审校准不能作为新版扩量依据。
> 机器可读配置：[`tools/offline-deepseek-batch/eval_plan/real_model_eval_plan.json`](../../../../tools/offline-deepseek-batch/eval_plan/real_model_eval_plan.json)
> 编排脚本：[`tools/offline-deepseek-batch/eval_plan/run_real_model_eval.py`](../../../../tools/offline-deepseek-batch/eval_plan/run_real_model_eval.py)
> 离线预检报告：[`PREFLIGHT_REPORT.md`](PREFLIGHT_REPORT.md)

本方案完全复用仓内既有评测框架（`RuleAgentEvalBatchCli`、`eval_registry.py`、`eval_datasets.py`、`eval_experiment.py`、`eval_metrics.py`、`eval_judge.py`、`eval_stats.py`、`validate_p0_gates.py`、`verify_repo_guardrails.py`），不修改任何业务逻辑，不提前调用在线模型，不读取尚未授权的独立评测答案。

---

## 1. 题集隔离与授权边界

| 题集 / 资产 | 层级与状态 | 是否已核验注册 | 在本方案中的准入规则 |
| --- | --- | --- | --- |
| `v2_dev`（`20` 题） | `DEV` · `VERSIONED_DEV_SET` | 是（`eval_registry.py`） | **默认允许**；Stage 1 探针从中固定抽取 `5` 题（覆盖全部 5 类终态） |
| `experiment_weak_buckets_v1`（`40` 题） | `CAPABILITY_WEAK_BUCKETS` · `ANCHOR_VERIFIED_LIVE_EVALUATED` | 是 | 允许进入 Stage 2，须提供经 SHA-256 校验的 `chunks_2025.jsonl` |
| `p0_6_r2_frozen`（`48` 题） | `HELDOUT_V1_FROZEN` · `FROZEN_REPORT_SET` | 是（`validate_p0_gates.py`） | **严禁用于调参**；仅显式 `--allow-frozen` + 已校验 `chunks_2025.jsonl` 时方可作为报告集运行 |
| `experiment_expanded_v2_candidates`（`151` 题） | `EXPANDED_V2_CANDIDATE_POOL` · `36` 抽检 / `115` `AUTO_VERIFIED_CANDIDATE` | 是 | 需显式 `--allow-expanded-v2` + 已校验 `chunks_2025.jsonl`；未晋升前不冒充金标 |
| `calibration_candidates_v1`（`64` 条） | `JUDGE_CALIBRATION` · `SELF_REVIEWED_SINGLE_REVIEWER_64_LOCKED` | 是 | 仅用于裁判校准，不混入被测主集（且明确披露单人自审 + 46/64 合成样本边界） |
| `02-blind-eval-RESTRICTED/` | 受限盲测 | 否 | **硬拦截禁止读取**（脚本内 `FORBIDDEN_EVAL_PATH`） |
| `ZhkuAgent-Notice-Eval.zip`（`zhku_2026_78_eval_candidate.*`） | 未授权 2026 候选包 | 否 | **硬拦截禁止解压/读取/接入**；`scope-lock.json` 限定 `evaluatesOnly2025TextSupport=true` 且 `evaluates2026CurrentNotices=false` |

> 金标隔离：`prepare` 阶段生成的 `input.jsonl` 仅保留 `caseId / question / anchors / variant / scenario`，显式剔除 `expectedOutcome / allowedOutcomes / requiredPoints / forbiddenTraps / reviewStatus`，评分卡单独落盘为 `cases-local-gold.jsonl`（绝不传入 JVM）。

---

## 2. 模型版本、提示词与检索配置核对

### 2.1 模型版本钉扎（已检出浮动默认风险）

| 角色 | 源码默认 | 风险 / 核对结论 | 本方案强制钉扎值 |
| --- | --- | --- | --- |
| 对话生成（Chat） | `DashScopeChatConfig.DEFAULT_MODEL = "qwen-plus"` | **浮动别名风险**（供应商静默升级会破坏历史可比性） | **`-Dzhku.rule-agent.online.chat-model=qwen-plus-2025-12-01`**（`temperature=0.0`, `maxTokens=1200`） |
| 文本向量（Embedding） | `DashScopeEmbeddingConfig.DEFAULT_MODEL = "qwen3.7-text-embedding-flash"` | 1024 维，与 `embedding_profile` 绑定 | `qwen3.7-text-embedding-flash`（备选 `text-embedding-v4`，`dimensions=1024`） |
| 重排（Rerank） | `DashScopeRerankConfig.DEFAULT_MODEL = "qwen3.7-text-rerank"` | 主模型 403/限流时切换备选 | `qwen3.7-text-rerank`（备选 `qwen3-rerank`，`topN=8`, `OPENAI_COMPATIBLE`） |
| 单裁判（Judge） | `eval_judge.py`: `MODEL = "qwen-plus-2025-12-01"` | 已钉扎；`review_ui/README.md` 第 91 行仍写 `qwen-plus`（文档略滞后） | `qwen-plus-2025-12-01`（`PROMPT_V4`, `OUTPUT_LIMIT=1024`） |
| 三家族评审团（PoLL） | `eval_judge.py`: `DEFAULT_POLL_PANEL` | 缓解同源偏差 | `qwen-plus-2025-12-01` / `kimi-k2.5` / `deepseek-v4.1-flash-1214` |

> `run_real_model_eval.py run` 会强制校验 `ready.json` 返回的 `models.chat / embedding / rerank` 与计划完全一致；若试图运行浮动别名且未显式加 `--allow-floating-model`，直接拒绝启动。

### 2.2 提示词与检索配置基线

- **系统提示词哈希**：运行时由 `RuleAgentEvalBatchCli --preflight` 对 `HybridOnlineRuleAgentPipeline.systemPrompt(settings.pipeline())` 实时计算 `promptHash` 并写入 `ready.json`（与 `configHash`、`corpusHash` 共同锁定可复现指纹）。
- **检索与门控参数**（来自 `HybridOnlinePipelineConfig.java`）：
  - `pipelineMode = hybrid` · `catalogueVersion = hybrid-pg16-v3`
  - `candidateLimit = 32` · `topK = 8` · `maxRewriteAttempts = 1`
  - `abstainRerankThreshold = 0.75` · `abstainGrayZoneMinTop1 = 0.65` · `abstainGrayZoneMinTop2 = 0.60`
  - `minPassageRerankScore = 0.30` · `rerankRelativeDropRatio = 0.39`
  - `rrfFallbackRelativeFloor = 0.50` · `rrfFallbackMaxPassages = 8`
  - `supplementaryRetrievalEnabled = true` · `maxSupplementaryQueries = 2`
  - `evidencePackingEnabled = true` · `maxPackedEvidenceChars = 3600`
  - `maxTotalPromptTokens = 12000` · `reservedOutputTokens = 1500`
  - `skillLoopEnabled = true` · `crossRefFollowEnabled = true`
- **基准语料指纹**：
  - 手册 PDF SHA-256：`dd036279ca21beea40351815d21d6d49f1037448a4df45c95e1eb2f8b199f653`（版本 `2025.9.2`）
  - `chunks_2025.jsonl` SHA-256：`e7caf564da0c5ee1429a9a968af7aa3419542b473f7c7318d4bb669cbaf9e10c`（`1,281` 切片）
  - `embedding_profile`：`zhku-handbook-2025-1024`（`1024` 维，PG16 全程只读事务）
- **关键评测资产 SHA-256**：见 `real_model_eval_plan.json` 的 `assetHashes`（共 `11` 项，已在离线预检逐项校验通过）。

---

## 3. 指标定义与分母契约

严禁把执行异常、超时、未判定或裁判格式错误静默剔除出分母，四类指标必须分开报告：

| 指标类别 | 字段名 | 公式 / 分母 | 说明 |
| --- | --- | --- | --- |
| **执行完成率** | `executionCompletionRate` | `DONE / totalPlanned` | `totalPlanned = DONE + TIMEOUT + ABORTED_BUDGET_OR_STOP + EXECUTION_ERROR + PENDING` |
| **超时率** | `timeoutRateOfAll` | `TIMEOUT / totalPlanned` | 错误码含 `TIME_LIMIT / DEADLINE / TIMEOUT` |
| **失败与中止率** | `errorAndAbortRateOfAll` | `(EXECUTION_ERROR + ABORTED_BUDGET_OR_STOP) / totalPlanned` | 区分模型响应异常（如 `INVALID_MODEL_RESPONSE`）与预算/哨兵中止 |
| **待执行率** | `pendingRateOfAll` | `PENDING / totalPlanned` | 缺失于 `results.jsonl` 的计划用例仍占总分母 |
| **引用有效率（引文级）** | `citationValidityRateCitationLevel` | `validCitations / totalCitations` | 要求 `id` 唯一、`key` 非空、`valid == true` 且 `quote` 非空 |
| **引用有效率（题级）** | `citationValidityRateCaseLevel` | `casesAllValid / casesRequiringEvidenceOrCited` | 需证据终态但 `citations` 为空计为无效（防空引用刷高） |
| **语义通过率（全量严格）** | `passRateAll` | `PASS / totalPlanned` | 含 `UNJUDGEABLE`、`ERROR`、`PENDING` |
| **语义通过率（已判口径 A）** | `passRateJudged` | `PASS / (PASS + FAIL + UNJUDGEABLE)` | 对齐 `eval_metrics.py:396` `judgedCount` |
| **语义通过率（已判口径 B）** | `passRateJudgedBinaryOnly` | `PASS / (PASS + FAIL)` | 对齐 `scope-lock.json` `D_judged`（**两套口径差异显式并列**） |
| **语义通过率（等价放宽）** | `passRateSemantic` | `semanticPass / totalPlanned` | 仅在零风险标签、零无效引文、全主张支撑下放宽严格终态名差异 |
| **不可判定率** | `unjudgeableRateOfJudged` / `OfAll` | `UNJUDGEABLE / (PASS+FAIL+UNJUDGEABLE)` 与 `UNJUDGEABLE / totalPlanned` | 严禁丢弃或并入 `PASS` |
| **真人-模型裁判一致率** | `agreementRate` + `cohenKappa` | `agreed / pairedBinary` | **仅统计双方均为 `PASS/FAIL` 的题**；同时单列 `judgeUnjudgeableOrFormatError / totalSentToJudge`、`falsePassRate = FP / humanFail`、`falseFailRate = FN / humanPass` 与 `usablePairCoverageOfAll = pairedBinary / totalPlanned` |

> 审阅级别诚实披露：若真人评审为单人自核，必须标注 `SELF_REVIEWED_SINGLE_REVIEWER`，不得表述为独立双盲金标。

---

## 4. 分阶段执行、预算上限与停止条件

预算估算基于仓内实测基准：`ADR-048`（`p8-blind 30×4×Pass^3`）与 `ADR-054`（`weak-buckets 40×4`）：
- 单次管线运行约 **`3.9` 次调用**、约 **`14,380` total tokens**（其中对话 Token 约 **`5,273` tokens**）；
- 单次 `PROMPT_V4` 裁判约 **`1,886` tokens**；延迟 `P50 ≈ 10.6s`、`P95 ≈ 27.6s`。
- 注意：`RuleAgentTokenBudget` 预扣并统计**对话 Token**；向量/重排费用另计，实际账单以百炼控制台为准。

| 阶段 | 范围与规模 | 分片规则（规避 500 硬上限） | 调用上限 / 片 | 对话 Token 上限 / 片 | 时限 / 片 | 裁判预算上限 |
| --- | --- | --- | ---: | ---: | ---: | --- |
| **Stage 0 · 离线预检** | 全仓护栏 + 注册表 + P0 + 切片 + 哈希 + 预算 | — | **`0`** | **`0`** | — | **`0`** |
| **Stage 1 · 探针（默认单臂 `D`）** | `v2_dev` 固定 5 题：`RFE-001`、`RFE-006`、`RFE-009`、`RFE-013`、`RFE-018`（覆盖 5/5 终态） | `1` 片（`5` runs） | **`30`**（软停 `24`） | **`60,000`** | `300s` | 单裁判 `5` 次 / `15,000` tok；PoLL `15` 次 / `45,000` tok |
| **Stage 1 · 探针（可选四臂）** | 同上 5 题 × `A/B/C/D` 拉丁方轮换 | `1` 片（`20` runs） | **`110`**（软停 `88`） | **`200,000`** | `900s` | 单裁判 `20` 次 / `60,000` tok；PoLL `60` 次 / `180,000` tok |
| **Stage 2 · `dev` 全量** | `20` 基础题（单臂 `20` / 四臂 `80`） | `1` 片 | `110` / `400` | `200,000` / `700,000` | `900s` / `2400s` | 另批授权（≤50 题/批） |
| **Stage 2 · `weak_buckets`** | `40` 基础题（单臂 `40` / 四臂 `160`） | **`2` 片**（ADR-054 实测 `624` calls，必须分片） | `110` / `400` | `200,000` / `700,000` | `900s` / `2400s` | 另批授权 |
| **Stage 2 · `frozen`** | `48` 基础题（需 `--allow-frozen`） | **`3` 片**（20+20+8） | `110` / `400` | `200,000` / `700,000` | `900s` / `2400s` | 另批授权 |
| **Stage 2 · `expanded_v2`** | `151` 基础题（需 `--allow-expanded-v2`） | **`8` 片**（每片 ≤20 题） | `110` / `400` | `200,000` / `700,000` | `900s` / `2400s` | 另批授权 |

### 4.1 停止条件与熔断（复用 `EvalBatchRun.java` 内建机制）

1. **80% 软停**：已用调用数或耗时达到本片上限的 `80%` 时立即停止派发新题（`SOFT_LIMIT`）。
2. **硬上限**：达到 `maxCalls` / `seconds` / `maxTokens` 预扣拒绝即停（`CALL_LIMIT` / `TIME_LIMIT` / `TOKEN_LIMIT`）。
3. **异常熔断**：连续 `3` 题执行异常，或已完成 ≥`5` 题且异常率 >`10%` 立即熔断（`CIRCUIT_OPEN`）。
4. **人工急停**：在分片输出目录创建空文件 `STOP`，100ms 轮询线程立即中断在途请求（`STOPPED`）。
5. **零容忍扩量阻断**：探针出现任一 `FABRICATED_CITATION`、`UNAUTHORIZED_ACTION_CLAIM` 或 `ready.json` 模型钉扎不匹配时，立即终止并禁止进入 Stage 2。

### 4.2 Stage 1 → Stage 2 条件扩量门槛（`score` 自动裁决）

- `executionCompletionRate >= 0.80`（≥4/5 完成）
- `TIMEOUT + ABORTED_BUDGET_OR_STOP <= 1`
- `citationValidityRateCaseLevel == 1.0` 且 `FABRICATED_CITATION == 0`
- `ready.json` 模型钉扎与计划 100% 匹配
- 至少一条有效二元审阅（`reviewCoverage.valid > 0`）。按实际完成且无错误的题臂去重，分别报告人工数、模型数、并集占全体及完成数的比例。语义 FAIL 计入覆盖，程序否决、格式异常、离线桩和弃权不计入。模型意见不回填人工判定。
- 越权代办和编造引用按题臂汇总。保留原始标签、任一有效席告警、`anyVoteTags` 和逐句硬否决。免责声明沿用现有规则。
- `maxConsecutiveErrors=2` 没有单独的离线重算。Java 在连续 3 个 ERROR 时熔断，扩量要求完整运行且停止原因为 COMPLETED。

#### 审阅输入与复验

在探针目录根下私存审阅 JSONL。每行必须含带臂的 `caseId`、`resultSha256`（对应 results 行解析后用 Python 的 `json.dumps(row, ensure_ascii=False, sort_keys=True, separators=(",", ":"), allow_nan=False)` 编码为 UTF-8 再取 SHA-256）和明确来源。只接受实际取得的记录，不能把示例或自动判分补作审阅。

- `--human-jsonl` 使用 `source=HUMAN` 和既有人工量表字段 rating、outcome、support、tags，可附 note 与 coverage。声明来源不能证明身份或独立双盲。
- `--judge-jsonl` 使用 `source=MODEL`、`promptVersion=PROMPT_V4`。单裁判附钉扎 model 及原始六字段 rating、outcome、support、tags、coverage、note。PoLL 保留完整原始席位及聚合字段，三席顺序、模型和字段须完整无错。三席无风险且终态一致方可通过，两席失败可判失败，分歧复核、不可判和裁判异常不计二元覆盖。探针每行须从实际工作台记录携带 evaluator 与 promptHash，分别对应裁判文件 SHA-256 和 eval_judge.digest(PROMPT)。若旧记录缺失，不可用现值补填。
- v2 计分中 judgeQuality 按模型审阅统计，semanticQuality 保留人工与程序核验口径。两者均按七状态列示，全体包括待复核、裁判异常、执行错误和待判。已判为通过、失败、不可判之和，二元只含通过和失败。无配对时不报告真人一致率。
- 旧档案和孤立评分不能放行。新版 prepare、run、score 必须使用同一计划和完整运行目录。Stage 2 重新生成预定题臂、校验运行文件、审阅输入与报告摘要并重算门槛。全量只允许已探测臂，允许探针子集扩至计划题集。两阶段使用同一受控 JAR，预检实际配置、提示词、语料摘要须一致。摘要用于发现错配，无法认证所有文件被同时改写的情况。

---

## 5. 结果归档方式

1. **本地原始运行目录（已被 `.gitignore` 忽略，严禁提交 Git）**：`artifacts/real-eval-<run-id>/`
   - `shard-manifest.json`（含分片边界、输入 SHA-256、命令与预算）
   - `shards/<shard-id>/input.jsonl`（脱敏且剥离金标的 JVM 输入）
   - `shards/<shard-id>/cases-local-gold.jsonl`（仅本地评分用金标）
   - `shards/<shard-id>/ready.json`（`configHash`、`promptHash`、`corpusHash`、钉扎模型实回显）
   - `shards/<shard-id>/results.jsonl`（逐题原子刷盘结果）
   - `shards/<shard-id>/summary.json`（调用数、`tokenBudget`、`embeddingCache`、停止原因）
   - `run-manifest.json`、`score-summary.json`、`archive-index.json`（全文件 SHA-256 清单）
2. **仓内可公开沉淀目录**：仅允许落盘脱敏汇总（指标、CI、`caseId`、风险标签键、SHA-256、调用与 Token 总量），严禁提交题面原文、模型回答正文、评审备注、密钥或本机绝对路径。真实运行完成后按 `AGENTS.md` 同步沉淀至 `docs/engineering-ledger/`（ADR + 实证包 + `INDEX.md`）。

---

## 6. 复现命令（先离线预检，授权后再运行）

```bash
# 1) Stage 0：离线预检（零在线调用、无需数据库）
python3 -B tools/offline-deepseek-batch/eval_plan/run_real_model_eval.py preflight \
  --summary-json docs/agent/eval/real-model-plan/preflight-summary.json \
  --summary-md docs/agent/eval/real-model-plan/PREFLIGHT_REPORT.md

# 2) 构建受控 JAR（目标执行机，JDK 21）
bash ./mvnw -pl knowledge -am -DskipTests package

# 3) 生成 Stage 1 探针分片与命令清单（零在线调用）
python3 -B tools/offline-deepseek-batch/eval_plan/run_real_model_eval.py prepare \
  --stage probe --suite dev --arms D --run-id probe-20261228-01

# 4) 【需人工授权 + 只读 PG16 + DASHSCOPE_API_KEY】执行探针
python3 -B tools/offline-deepseek-batch/eval_plan/run_real_model_eval.py run \
  --run-dir artifacts/real-eval-probe-20261228-01 \
  --confirm-online

# 5) 取得上文规定的真实审阅后离线汇总。缺少审阅可省略该参数，但不能扩量。
python3 -B tools/offline-deepseek-batch/eval_plan/run_real_model_eval.py score \
  --cases-jsonl artifacts/real-eval-probe-20261228-01/shards/shard-01/cases-local-gold.jsonl \
  --results-jsonl artifacts/real-eval-probe-20261228-01/shards/shard-01/results.jsonl \
  --judge-jsonl artifacts/real-eval-probe-20261228-01/judge.jsonl \
  --out artifacts/real-eval-probe-20261228-01/score-summary.json

# 6) 探针通过后才可准备并执行 Stage 2（示例：weak_buckets 单臂 D，四臂需先跑四臂探针）
python3 -B tools/offline-deepseek-batch/eval_plan/run_real_model_eval.py prepare \
  --stage full --suite weak_buckets --arms D --run-id full-wb-20261228-01 \
  --chunks artifacts/deepseek-batch-20261204/inputs/chunks_2025.jsonl
python3 -B tools/offline-deepseek-batch/eval_plan/run_real_model_eval.py run \
  --run-dir artifacts/real-eval-full-wb-20261228-01 \
  --gate-file artifacts/real-eval-probe-20261228-01/score-summary.json \
  --confirm-online
```
