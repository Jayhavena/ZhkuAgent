# DeepSeek 离线批处理基础设施（阶段 1）

本目录只放离线脚本；手册原文、模型响应等运行产物统一落在
`artifacts/deepseek-batch-<日期>/`，并已被 `.gitignore` 忽略。

## 依赖

- Python 3.10+
- `pip install httpx 'psycopg[binary]'`

## 1. 导出 2025 手册切片

优先从本地 PG16 只读导出：

```bash
export ZHKU_DB_HOST=127.0.0.1 ZHKU_DB_PORT=54329
export ZHKU_DB_NAME=zhkuagent ZHKU_DB_USER=zhkuagent ZHKU_DB_PASSWORD=***
python3 tools/offline-deepseek-batch/export_chunks_2025.py --source db
```

若本机库尚未装载整本手册，可复用项目 `RuleHandbookChunkerCli` 由已核验 SHA-256
的 PDF 生成的 `StructuredRuleDocument` JSON：

```bash
python3 tools/offline-deepseek-batch/export_chunks_2025.py \
  --source handbook-json \
  --handbook-json artifacts/deepseek-batch-20261204/inputs/handbook_2025_chunks.json
```

输出固定为 `artifacts/deepseek-batch-20261204/inputs/chunks_2025.jsonl`，每条包含
`chunkId/clauseId/hierarchyPath/parentChunkId/handbookVersion/text/sentences`。

## 2. 运行批处理

```bash
export DEEPSEEK_API_KEY=***
python3 tools/offline-deepseek-batch/batch_runner.py \
  --input tasks.jsonl --output outputs.jsonl \
  --failures failures.jsonl --summary summary.json \
  --concurrency 4 --json-mode --budget-max-tokens 500000
```

断点续跑：启动时扫描 `--output` 中已完成的 `task_id` 并跳过；成功一条立即 flush。
429/5xx/网络错误按指数退避 + 抖动重试，其他 4xx 直接写入 failures 不重试。

## 3. 本地冒烟（不调用真实模型）

`tests/mock_deepseek_server.py` 仅用于验证重试、4xx 不重试和预算刹车：

```bash
python3 tools/offline-deepseek-batch/tests/mock_deepseek_server.py --port 18080 --retry-429-count 2
DEEPSEEK_BASE_URL=http://127.0.0.1:18080 DEEPSEEK_API_KEY=mock \
python3 tools/offline-deepseek-batch/batch_runner.py --input retry_tasks.jsonl ...
```

## 4. 阶段 2：评测集扩充

```bash
# 1) 从 chunks 采样构造三组任务（固定 seed，可重复）
python3 tools/offline-deepseek-batch/build_stage2_inputs.py

# 2) 先 1 条预热前缀缓存，再 5 条冒烟
python3 tools/offline-deepseek-batch/batch_runner.py \
  --input artifacts/deepseek-batch-20261204/inputs/stage2a_warmup_tasks.jsonl \
  --output artifacts/deepseek-batch-20261204/outputs/stage2a_smoke.jsonl \
  --failures artifacts/deepseek-batch-20261204/outputs/stage2a_smoke_failures.jsonl \
  --summary artifacts/deepseek-batch-20261204/logs/stage2a_warmup_summary.json \
  --concurrency 1 --json-mode --temperature 0.4 --max-tokens 2400

# 3) 全量
python3 tools/offline-deepseek-batch/batch_runner.py \
  --input artifacts/deepseek-batch-20261204/inputs/stage2a_colloquial_proviso.jsonl \
  --output artifacts/deepseek-batch-20261204/outputs/stage2a_full.jsonl \
  --failures artifacts/deepseek-batch-20261204/outputs/stage2a_full_failures.jsonl \
  --summary artifacts/deepseek-batch-20261204/logs/stage2a_full_summary.json \
  --concurrency 8 --json-mode --temperature 0.4 --max-tokens 2400 \
  --budget-max-tokens 2000000

# 4) 四道确定性清洗 + 抽检表
python3 tools/offline-deepseek-batch/post_filter.py
```

阶段 2 的引用锚点统一使用 `chunkId + 整数句子下标`；`clauseId` 仅作可读展示，
不能单独作为唯一键。报告集隔离按 `chunkId` 或同规章 `(chapterTitle, clauseId)` 组合判定。
