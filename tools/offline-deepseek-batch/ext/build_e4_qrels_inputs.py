#!/usr/bin/env python3
"""构造 E4 离线检索 qrels 的 LLM 评分输入。

流程：
1. 只读取阶段 1 切片、阶段 4B 离线 query、阶段 2 normalized 2A/2C 候选；
   用 stage2_common 的报告集条款并集剔除交叉 chunk。
2. 从 4B 与 2A/2C 中选 200 条低词面重叠口语问法（150 + 25 + 25），
   每条保留已知关联 chunkId。
3. 在内存中用中文字符 2-gram BM25 召回 Top 干扰切片，与已知 chunk 组成
   12 个候选；确定性打乱后拆成 2 个 6 候选评分包，共 400 条任务。
4. 按 query 轮转写入 4 个分片，每片 100 条；写盘后重新读取做结构校验。

本脚本不写数据库、不修改切片原文，也不把 LLM 分级结果当成人工金标；
所有任务统一标记 AI_DRAFT_PENDING_HUMAN_REVIEW。
"""

from __future__ import annotations

import argparse
import hashlib
import json
import math
import random
import re
import sys
from collections import Counter, defaultdict
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

SCRIPT_DIR = Path(__file__).resolve().parent
BATCH_DIR = SCRIPT_DIR.parent
ROOT = BATCH_DIR.parents[1]
sys.path.insert(0, str(BATCH_DIR))

from stage2_common import blocked_chunk_ids, load_chunks  # noqa: E402

DEFAULT_CHUNKS = ROOT / "artifacts" / "deepseek-batch-20261204" / "inputs" / "chunks_2025.jsonl"
DEFAULT_QUERIES = ROOT / "artifacts" / "deepseek-batch-20261204" / "outputs" / "offline_retrieval_queries_2025.jsonl"
DEFAULT_NORMALIZED = ROOT / "artifacts" / "deepseek-batch-20261204" / "outputs" / "stage2_normalized_candidates.jsonl"
DEFAULT_PROMPT = SCRIPT_DIR.parent / "prompts" / "ext" / "grade_qrels_batch.txt"
DEFAULT_INPUT_DIR = ROOT / "artifacts" / "deepseek-batch-20261204" / "inputs" / "ext"
DEFAULT_LOG_DIR = ROOT / "artifacts" / "deepseek-batch-20261204" / "logs" / "ext"

REVIEW_STATUS = "AI_DRAFT_PENDING_HUMAN_REVIEW"
SELECT_4B = 150
SELECT_2A = 25
SELECT_2C = 25
TOTAL_QUERIES = SELECT_4B + SELECT_2A + SELECT_2C
CANDIDATES_PER_QUERY = 12
CANDIDATES_PER_TASK = 6
TASKS_PER_QUERY = CANDIDATES_PER_QUERY // CANDIDATES_PER_TASK
SHARD_COUNT = 4

# 与阶段 2/4 的清洗口径保持一致的中文字符 2-gram Jaccard。
CJK_RE = re.compile(r"[\u4e00-\u9fff]")
ASCII_TOKEN_RE = re.compile(r"[a-z0-9]+")

# 这类问法只有“条文/规定”指代，脱离上下文无法定位条款；即使 Jaccard 很低也不适合做检索题。
GENERIC_QUERY_MARKERS = (
    "条文写的那个数",
    "条文说的那个数",
    "对这个规定有不明白",
    "对规定有不明白",
    "对这个办法有不明白",
)


def utc_now() -> str:
    return datetime.now(timezone.utc).isoformat().replace("+00:00", "Z")


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for block in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def read_jsonl(path: Path) -> list[dict[str, Any]]:
    if not path.is_file():
        raise SystemExit(f"缺少输入文件：{path}")
    rows: list[dict[str, Any]] = []
    with path.open(encoding="utf-8") as handle:
        for line_number, line in enumerate(handle, start=1):
            if not line.strip():
                continue
            try:
                row = json.loads(line)
            except json.JSONDecodeError as exc:
                raise SystemExit(f"{path} 第 {line_number} 行不是合法 JSON：{exc.msg}") from None
            if not isinstance(row, dict):
                raise SystemExit(f"{path} 第 {line_number} 行不是 JSON 对象")
            rows.append(row)
    return rows


def write_jsonl(path: Path, rows: list[dict[str, Any]]) -> None:
    # 固定 UTF-8 与紧凑分隔符，保证同一输入在不同平台得到相同字节。
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("w", encoding="utf-8", newline="\n") as handle:
        for row in rows:
            handle.write(json.dumps(row, ensure_ascii=False, separators=(",", ":")) + "\n")


def chinese_bigrams(text: str) -> set[str]:
    chars = CJK_RE.findall(text or "")
    return {chars[index] + chars[index + 1] for index in range(len(chars) - 1)}


def jaccard(a: str, b: str) -> float:
    left, right = chinese_bigrams(a), chinese_bigrams(b)
    if not left or not right:
        return 0.0
    return len(left & right) / len(left | right)


def normalize_text(text: str) -> str:
    return re.sub(r"\s+", "", text or "")


class BM25Index:
    """纯 Python 内存 BM25；只服务候选召回，不追求生产级检索性能。"""

    def __init__(self, chunks: list[dict[str, Any]], k1: float = 1.2, b: float = 0.75):
        self.chunks = chunks
        self.k1 = k1
        self.b = b
        self.term_freqs: list[Counter[str]] = []
        self.doc_lengths: list[int] = []
        document_freq: Counter[str] = Counter()
        for chunk in chunks:
            tokens = self.tokenize(chunk.get("text") or "\n".join(chunk.get("sentences") or []))
            term_freq = Counter(tokens)
            self.term_freqs.append(term_freq)
            self.doc_lengths.append(len(tokens))
            document_freq.update(term_freq.keys())
        self.total_docs = len(chunks)
        if not self.total_docs:
            raise SystemExit("BM25 语料为空")
        self.avg_doc_length = sum(self.doc_lengths) / self.total_docs
        self.idf = {
            term: math.log(1 + (self.total_docs - freq + 0.5) / (freq + 0.5))
            for term, freq in document_freq.items()
        }

    @staticmethod
    def tokenize(text: str) -> list[str]:
        # 中文用字符 2-gram；ASCII/数字串保留为词，避免 2025、ZHKU 等完全丢失。
        chars = CJK_RE.findall(text or "")
        tokens = [chars[index] + chars[index + 1] for index in range(len(chars) - 1)]
        tokens.extend(ASCII_TOKEN_RE.findall((text or "").lower()))
        return tokens

    def _score(self, query_terms: set[str], index: int) -> float:
        term_freq = self.term_freqs[index]
        doc_length = self.doc_lengths[index]
        score = 0.0
        for term in query_terms:
            freq = term_freq.get(term)
            if not freq:
                continue
            denominator = freq + self.k1 * (
                1 - self.b + self.b * doc_length / self.avg_doc_length
            )
            score += self.idf[term] * freq * (self.k1 + 1) / denominator
        return score

    def top(self, query: str, limit: int, exclude: set[str]) -> list[tuple[float, int, str]]:
        query_terms = set(self.tokenize(query))
        ranked: list[tuple[float, int, str]] = []
        for index, chunk in enumerate(self.chunks):
            chunk_id = chunk["chunkId"]
            if chunk_id in exclude:
                continue
            score = self._score(query_terms, index)
            ranked.append((score, chunk["chunkIndex"], chunk_id))
        ranked.sort(key=lambda item: (-item[0], item[1]))
        return ranked[:limit]


def validate_chunks(chunks: list[dict[str, Any]]) -> dict[str, dict[str, Any]]:
    if not chunks:
        raise SystemExit("切片文件没有有效记录")
    by_chunk: dict[str, dict[str, Any]] = {}
    for position, chunk in enumerate(chunks, start=1):
        for field in ("chunkId", "text", "sentences", "chunkIndex"):
            if field not in chunk:
                raise SystemExit(f"第 {position} 条切片缺少字段：{field}")
        chunk_id = chunk["chunkId"]
        if not isinstance(chunk_id, str) or not chunk_id:
            raise SystemExit(f"第 {position} 条切片 chunkId 非法")
        if chunk_id in by_chunk:
            raise SystemExit(f"chunkId 重复：{chunk_id}")
        if not isinstance(chunk["sentences"], list) or not chunk["sentences"]:
            raise SystemExit(f"切片 {chunk_id} 的 sentences 为空")
        by_chunk[chunk_id] = chunk
    return by_chunk


def select_4b_queries(
    rows: list[dict[str, Any]],
    by_chunk: dict[str, dict[str, Any]],
    blocked: set[str],
    count: int,
) -> tuple[list[dict[str, Any]], int]:
    """每个 chunk 只保留词面重叠最低的一条问法，避免同一原文重复选题。"""
    best: dict[str, tuple[tuple[float, int, str, int], str, int, float]] = {}
    seen_queries: set[str] = set()
    for row in rows:
        chunk_id = row.get("chunkId")
        chunk = by_chunk.get(chunk_id or "")
        if not chunk or chunk_id in blocked:
            continue
        queries = row.get("queries")
        if not isinstance(queries, list):
            continue
        for query_index, raw_query in enumerate(queries, start=1):
            query = str(raw_query).strip()
            # 过短问法容易变成“这是啥”式泛问，过长则常混入多个主题。
            if not 12 <= len(query) <= 50 or query in seen_queries:
                continue
            if any(marker in query for marker in GENERIC_QUERY_MARKERS):
                continue
            overlap = jaccard(query, chunk.get("text") or "")
            key = (overlap, -len(query), chunk_id, query_index)
            if chunk_id not in best or key < best[chunk_id][0]:
                best[chunk_id] = (key, query, query_index, overlap)
    entries = [
        {
            "source": "4B",
            "sourceId": chunk_id,
            "sourceQueryIndex": value[2],
            "query": value[1],
            "knownChunkIds": [chunk_id],
            "primaryKnownChunkId": chunk_id,
            "injectedDistractorChunkId": None,
            "lexicalJaccard": value[3],
            "chunkIndex": by_chunk[chunk_id]["chunkIndex"],
        }
        for chunk_id, value in best.items()
    ]
    entries.sort(key=lambda item: (
        item["lexicalJaccard"], -len(item["query"]), item["chunkIndex"], item["sourceId"]
    ))
    if len(entries) < count:
        raise SystemExit(f"4B 可用问法不足：需要 {count}，实际 {len(entries)}")
    return entries[:count], len(entries)


def stage_known_chunks(row: dict[str, Any]) -> list[str]:
    if row.get("stage") == "2C":
        # 2C 的 targetChunkIds 同时含硬负例，真正的关联切片只有 payload.targetChunkId。
        target = (row.get("payload") or {}).get("targetChunkId")
        return [target] if isinstance(target, str) and target else []
    targets = row.get("targetChunkIds")
    if not isinstance(targets, list):
        return []
    return list(dict.fromkeys(item for item in targets if isinstance(item, str) and item))


def stage_primary_chunk(row: dict[str, Any]) -> str | None:
    if row.get("stage") == "2C":
        target = (row.get("payload") or {}).get("targetChunkId")
        return target if isinstance(target, str) and target else None
    targets = row.get("targetChunkIds")
    return targets[0] if isinstance(targets, list) and targets else None


def select_stage2_queries(
    rows: list[dict[str, Any]],
    stage: str,
    by_chunk: dict[str, dict[str, Any]],
    blocked: set[str],
    count: int,
    used_primary: set[str],
) -> tuple[list[dict[str, Any]], int]:
    """2A/2C 每个主关联 chunk 只取一条；与 4B 已选 chunk 去重以扩大覆盖。"""
    best: dict[str, tuple[tuple[float, int, str], dict[str, Any], list[str], float]] = {}
    for row in rows:
        if row.get("stage") != stage or row.get("isolationFlag") != "ISOLATION_CLEAR":
            continue
        known = stage_known_chunks(row)
        primary = stage_primary_chunk(row)
        if not primary or not known or any(
            chunk_id not in by_chunk or chunk_id in blocked for chunk_id in known
        ):
            continue
        query = str(row.get("query") or "").strip()
        if not 15 <= len(query) <= 60:
            continue
        if any(marker in query for marker in GENERIC_QUERY_MARKERS):
            continue
        # 多关联切片时取最大 Jaccard，按最不利情况衡量词面泄漏。
        overlap = max(jaccard(query, by_chunk[chunk_id].get("text") or "") for chunk_id in known)
        key = (overlap, -len(query), str(row.get("candidateId") or ""))
        if primary not in best or key < best[primary][0]:
            best[primary] = (key, row, known, overlap)
    entries: list[dict[str, Any]] = []
    for primary, (_, row, known, overlap) in best.items():
        if primary in used_primary:
            continue
        payload = row.get("payload") or {}
        injected = payload.get("distractorChunkId") if stage == "2C" else None
        entries.append({
            "source": stage,
            "sourceId": str(row.get("candidateId") or ""),
            "sourceQueryIndex": None,
            "query": str(row["query"]).strip(),
            "knownChunkIds": known,
            "primaryKnownChunkId": primary,
            "injectedDistractorChunkId": injected if isinstance(injected, str) else None,
            "lexicalJaccard": overlap,
            "chunkIndex": by_chunk[primary]["chunkIndex"],
        })
    entries.sort(key=lambda item: (
        item["lexicalJaccard"], -len(item["query"]), item["chunkIndex"], item["sourceId"]
    ))
    if len(entries) < count:
        raise SystemExit(f"{stage} 可用问法不足：需要 {count}，实际 {len(entries)}")
    return entries[:count], len(entries)


def build_candidate_pool(
    entry: dict[str, Any],
    index: BM25Index,
    by_chunk: dict[str, dict[str, Any]],
    blocked: set[str],
) -> list[str]:
    known = list(dict.fromkeys(entry["knownChunkIds"]))
    excluded = set(known)
    seen_texts = {normalize_text(by_chunk[chunk_id].get("text") or "") for chunk_id in known}
    candidates: list[str] = []

    injected = entry.get("injectedDistractorChunkId")
    if injected and injected not in excluded and injected in by_chunk and injected not in blocked:
        candidates.append(injected)
        excluded.add(injected)
        seen_texts.add(normalize_text(by_chunk[injected].get("text") or ""))

    for _, _, chunk_id in index.top(entry["query"], 100, excluded):
        if chunk_id in excluded:
            continue
        text_key = normalize_text(by_chunk[chunk_id].get("text") or "")
        if text_key in seen_texts:
            continue
        candidates.append(chunk_id)
        excluded.add(chunk_id)
        seen_texts.add(text_key)
        if len(known) + len(candidates) >= CANDIDATES_PER_QUERY:
            break

    pool = known + candidates[: CANDIDATES_PER_QUERY - len(known)]
    if len(pool) != CANDIDATES_PER_QUERY or len(set(pool)) != CANDIDATES_PER_QUERY:
        raise SystemExit(
            f"候选池不完整：{entry['sourceId']} 只有 {len(pool)} 个唯一候选"
        )
    return pool


def split_into_packs(entry: dict[str, Any], pool: list[str]) -> list[list[str]]:
    """已知关联 chunk 先轮流分到两包，再用干扰 chunk 补足，避免正例全挤在一包。"""
    known = list(dict.fromkeys(entry["knownChunkIds"]))
    if len(known) > CANDIDATES_PER_TASK:
        raise SystemExit(f"{entry['sourceId']} 的已知 chunk 超过单包容量")
    packs: list[list[str]] = [[], []]
    for index, chunk_id in enumerate(known):
        packs[index % 2].append(chunk_id)
    for chunk_id in pool:
        if chunk_id in known:
            continue
        target = 0 if len(packs[0]) <= len(packs[1]) else 1
        packs[target].append(chunk_id)
    for pack_index, pack in enumerate(packs):
        if len(pack) != CANDIDATES_PER_TASK:
            raise SystemExit(
                f"{entry['sourceId']} 第 {pack_index + 1} 包候选数不是 6：{len(pack)}"
            )
        random.Random(f"E4|{entry['queryId']}|{pack_index}").shuffle(pack)
    return packs


def render_user_prompt(task_id: str, query_id: str, query: str,
                       candidate_ids: list[str], by_chunk: dict[str, dict[str, Any]]) -> str:
    lines = [
        f"taskId: {task_id}",
        f"queryId: {query_id}",
        "",
        "【检索问法】",
        query,
        "",
        f"【候选切片】共 {CANDIDATES_PER_TASK} 个，必须全部评级。",
    ]
    for position, chunk_id in enumerate(candidate_ids, start=1):
        chunk = by_chunk[chunk_id]
        lines.append(f"[候选 {position}/{CANDIDATES_PER_TASK}]")
        lines.append(f"chunkId: {chunk_id}")
        for sentence_index, sentence in enumerate(chunk.get("sentences") or []):
            lines.append(f"[S{sentence_index}] {sentence}")
        lines.append("")
    lines.append(
        "请输出严格 JSON：taskId、queryId 与上方一致，grades 正好 6 项且覆盖以上全部 chunkId。"
    )
    return "\n".join(lines)


def make_tasks(entry: dict[str, Any], packs: list[list[str]], system_prompt: str,
               by_chunk: dict[str, dict[str, Any]]) -> list[dict[str, Any]]:
    tasks: list[dict[str, Any]] = []
    for pack_index, pack in enumerate(packs, start=1):
        task_id = f"e4-q{entry['ordinal']:04d}-t{pack_index}"
        tasks.append({
            "task_id": task_id,
            "system_prompt": system_prompt,
            "user_prompt": render_user_prompt(
                task_id, entry["queryId"], entry["query"], pack, by_chunk
            ),
            "meta": {
                "stage": "E4",
                "queryId": entry["queryId"],
                "query": entry["query"],
                "knownChunkId": entry["primaryKnownChunkId"],
                "knownChunkIds": entry["knownChunkIds"],
                "candidateChunkIds": pack,
                "candidateCount": len(pack),
                "packIndex": pack_index,
                "source": entry["source"],
                "sourceId": entry["sourceId"],
                "sourceQueryIndex": entry["sourceQueryIndex"],
                "lexicalJaccard": round(entry["lexicalJaccard"], 6),
                "injectedDistractorChunkId": entry["injectedDistractorChunkId"],
                "review_status": REVIEW_STATUS,
            },
        })
    return tasks


def percentile(values: list[float], fraction: float) -> float:
    if not values:
        return 0.0
    ordered = sorted(values)
    if len(ordered) == 1:
        return ordered[0]
    rank = (len(ordered) - 1) * fraction
    lower = int(rank)
    upper = min(lower + 1, len(ordered) - 1)
    return ordered[lower] + (ordered[upper] - ordered[lower]) * (rank - lower)


def validate_written(
    paths: list[Path],
    expected_tasks: int,
    expected_queries: int,
    system_prompt: str,
    by_chunk: dict[str, dict[str, Any]],
    blocked: set[str],
) -> dict[str, Any]:
    tasks_by_id: dict[str, dict[str, Any]] = {}
    queries: dict[str, list[dict[str, Any]]] = defaultdict(list)
    rows_per_shard: dict[str, int] = {}
    for path in paths:
        rows = read_jsonl(path)
        rows_per_shard[path.name] = len(rows)
        for task in rows:
            task_id = task.get("task_id")
            if not isinstance(task_id, str) or task_id in tasks_by_id:
                raise SystemExit(f"task_id 非法或重复：{task_id}")
            if task.get("system_prompt") != system_prompt:
                raise SystemExit(f"{task_id} 的 system_prompt 与统一提示词不一致")
            meta = task.get("meta") or {}
            candidates = meta.get("candidateChunkIds")
            if not isinstance(candidates, list) or len(candidates) != CANDIDATES_PER_TASK:
                raise SystemExit(f"{task_id} 候选数不是 6")
            if len(set(candidates)) != CANDIDATES_PER_TASK:
                raise SystemExit(f"{task_id} 候选 chunkId 重复")
            if set(candidates) & blocked:
                raise SystemExit(f"{task_id} 混入报告集交叉 chunk")
            for chunk_id in candidates:
                if chunk_id not in by_chunk:
                    raise SystemExit(f"{task_id} 候选不存在：{chunk_id}")
                if f"chunkId: {chunk_id}" not in task["user_prompt"]:
                    raise SystemExit(f"{task_id} user_prompt 缺少候选：{chunk_id}")
                if "[S0]" not in task["user_prompt"]:
                    raise SystemExit(f"{task_id} user_prompt 缺少句子编号")
            for field in ("queryId", "query", "knownChunkId", "review_status"):
                if not meta.get(field):
                    raise SystemExit(f"{task_id} meta 缺少字段：{field}")
            tasks_by_id[task_id] = task
            queries[meta["queryId"]].append(task)

    if len(tasks_by_id) != expected_tasks:
        raise SystemExit(f"写盘任务数 {len(tasks_by_id)} 与预期 {expected_tasks} 不一致")
    if len(queries) != expected_queries:
        raise SystemExit(f"写盘 query 数 {len(queries)} 与预期 {expected_queries} 不一致")
    for query_id, query_tasks in queries.items():
        if len(query_tasks) != TASKS_PER_QUERY:
            raise SystemExit(f"{query_id} 任务数不是 {TASKS_PER_QUERY}")
        merged = [
            chunk_id
            for task in query_tasks
            for chunk_id in task["meta"]["candidateChunkIds"]
        ]
        if len(merged) != CANDIDATES_PER_QUERY or len(set(merged)) != CANDIDATES_PER_QUERY:
            raise SystemExit(f"{query_id} 两包合并后不是 12 个唯一候选")
        if not any(
            task["meta"]["knownChunkId"] in task["meta"]["candidateChunkIds"]
            for task in query_tasks
        ):
            raise SystemExit(f"{query_id} 两包都不含 knownChunkId")
    return {
        "totalTasks": len(tasks_by_id),
        "uniqueTaskIds": len(tasks_by_id),
        "totalQueries": len(queries),
        "tasksPerQuery": sorted({len(items) for items in queries.values()}),
        "rowsPerShard": rows_per_shard,
        "candidateCountPerTask": sorted({
            len(task["meta"]["candidateChunkIds"]) for task in tasks_by_id.values()
        }),
        "blockedCandidates": 0,
        "systemPromptUniqueCount": len({
            task["system_prompt"] for task in tasks_by_id.values()
        }),
    }


def main() -> int:
    parser = argparse.ArgumentParser(description="构造 E4 离线检索 qrels 评分输入")
    parser.add_argument("--chunks", type=Path, default=DEFAULT_CHUNKS)
    parser.add_argument("--queries", type=Path, default=DEFAULT_QUERIES)
    parser.add_argument("--normalized", type=Path, default=DEFAULT_NORMALIZED)
    parser.add_argument("--prompt", type=Path, default=DEFAULT_PROMPT)
    parser.add_argument("--out-dir", type=Path, default=DEFAULT_INPUT_DIR)
    parser.add_argument("--log-dir", type=Path, default=DEFAULT_LOG_DIR)
    args = parser.parse_args()

    system_prompt = args.prompt.read_text(encoding="utf-8").strip()
    if not system_prompt:
        raise SystemExit(f"Prompt 为空：{args.prompt}")
    if "relevanceGrade" not in system_prompt or "JSON" not in system_prompt:
        raise SystemExit("Prompt 未声明 relevanceGrade 或 JSON 输出约束")

    chunks = load_chunks(args.chunks)
    by_chunk = validate_chunks(chunks)
    blocked = blocked_chunk_ids(chunks)
    corpus = [chunk for chunk in chunks if chunk["chunkId"] not in blocked]
    index = BM25Index(corpus)

    offline_rows = read_jsonl(args.queries)
    selected_4b, eligible_4b = select_4b_queries(offline_rows, by_chunk, blocked, SELECT_4B)
    used_primary = {item["primaryKnownChunkId"] for item in selected_4b}
    normalized_rows = read_jsonl(args.normalized)
    selected_2a, eligible_2a = select_stage2_queries(
        normalized_rows, "2A", by_chunk, blocked, SELECT_2A, used_primary
    )
    used_primary |= {item["primaryKnownChunkId"] for item in selected_2a}
    selected_2c, eligible_2c = select_stage2_queries(
        normalized_rows, "2C", by_chunk, blocked, SELECT_2C, used_primary
    )

    entries = selected_4b + selected_2a + selected_2c
    if len(entries) != TOTAL_QUERIES:
        raise SystemExit(f"选中 query 数 {len(entries)} 与预期 {TOTAL_QUERIES} 不一致")

    for ordinal, entry in enumerate(entries, start=1):
        entry["ordinal"] = ordinal
        entry["queryId"] = f"E4Q{ordinal:04d}"

    all_tasks: list[list[dict[str, Any]]] = [[] for _ in range(SHARD_COUNT)]
    query_audit: list[dict[str, Any]] = []
    known_count_dist: Counter[int] = Counter()
    injected_count = 0
    candidate_role_counts: Counter[str] = Counter()
    for entry in entries:
        pool = build_candidate_pool(entry, index, by_chunk, blocked)
        packs = split_into_packs(entry, pool)
        tasks = make_tasks(entry, packs, system_prompt, by_chunk)
        shard_index = (entry["ordinal"] - 1) % SHARD_COUNT
        all_tasks[shard_index].extend(tasks)
        known_count_dist[len(entry["knownChunkIds"])] += 1
        if entry["injectedDistractorChunkId"]:
            injected_count += 1
        candidate_role_counts[entry["source"]] += len(pool)
        query_audit.append({
            "queryId": entry["queryId"],
            "source": entry["source"],
            "sourceId": entry["sourceId"],
            "sourceQueryIndex": entry["sourceQueryIndex"],
            "query": entry["query"],
            "knownChunkIds": entry["knownChunkIds"],
            "primaryKnownChunkId": entry["primaryKnownChunkId"],
            "injectedDistractorChunkId": entry["injectedDistractorChunkId"],
            "lexicalJaccard": round(entry["lexicalJaccard"], 6),
            "queryLength": len(entry["query"]),
            "shard": shard_index + 1,
            "taskIds": [task["task_id"] for task in tasks],
        })

    paths: list[Path] = []
    shard_stats: list[dict[str, Any]] = []
    for shard_number, tasks in enumerate(all_tasks, start=1):
        path = args.out_dir / f"e4_shard_{shard_number:02d}.jsonl"
        write_jsonl(path, tasks)
        paths.append(path)
        shard_queries = [item for item in query_audit if item["shard"] == shard_number]
        shard_stats.append({
            "file": path.name,
            "path": str(path),
            "rows": len(tasks),
            "queryCount": len(shard_queries),
            "sourceCounts": dict(sorted(Counter(item["source"] for item in shard_queries).items())),
            "taskIdFirst": tasks[0]["task_id"],
            "taskIdLast": tasks[-1]["task_id"],
            "uniqueCandidateCount": len({
                chunk_id
                for task in tasks
                for chunk_id in task["meta"]["candidateChunkIds"]
            }),
            "sha256": sha256_file(path),
        })

    validation = validate_written(
        paths, TOTAL_QUERIES * TASKS_PER_QUERY, TOTAL_QUERIES, system_prompt, by_chunk, blocked
    )

    smokes = {
        "warmupTaskId": next(
            task["task_id"] for task in all_tasks[0]
            if task["task_id"].startswith("e4-q0001-")
        ),
        "smokeTaskIds": [],
    }
    shard_one = all_tasks[0]
    # 冒烟覆盖三种 query 来源；不足时按分片顺序补齐。
    for source in ("4B", "2A", "2C"):
        for task in shard_one:
            if (
                task["meta"]["source"] == source
                and task["task_id"].endswith("-t1")
                and task["task_id"] != smokes["warmupTaskId"]
                and task["task_id"] not in smokes["smokeTaskIds"]
            ):
                smokes["smokeTaskIds"].append(task["task_id"])
                break
    for task in shard_one:
        if len(smokes["smokeTaskIds"]) >= 3:
            break
        if task["task_id"] not in smokes["smokeTaskIds"] and task["task_id"] != smokes["warmupTaskId"]:
            smokes["smokeTaskIds"].append(task["task_id"])
    if len(smokes["smokeTaskIds"]) != 3:
        raise SystemExit(f"冒烟任务不足：{smokes['smokeTaskIds']}")

    overlaps = [item["lexicalJaccard"] for item in query_audit]
    lengths = [item["queryLength"] for item in query_audit]
    manifest = {
        "generatedAt": utc_now(),
        "stage": "E4",
        "purpose": "离线检索 qrels 的 LLM 0/1/2 精标输入",
        "reviewStatus": REVIEW_STATUS,
        "sources": {
            "chunks": {
                "path": str(args.chunks.resolve()),
                "rows": len(chunks),
                "sha256": sha256_file(args.chunks),
            },
            "offlineRetrievalQueries": {
                "path": str(args.queries.resolve()),
                "rows": len(offline_rows),
                "sha256": sha256_file(args.queries),
            },
            "normalizedCandidates": {
                "path": str(args.normalized.resolve()),
                "rows": len(normalized_rows),
                "sha256": sha256_file(args.normalized),
            },
            "prompt": {
                "path": str(args.prompt.resolve()),
                "sha256": sha256_file(args.prompt),
            },
        },
        "reportSetIsolation": {
            "blockedChunkCount": len(blocked),
            "blockedChunkIds": sorted(blocked),
            "corpusChunkCount": len(corpus),
            "policy": "exclude report/dev overlap by article number in 选修课程管理办法",
        },
        "bm25": {
            "implementation": "pure-python in-memory",
            "tokenizer": "CJK char bigram + lowercased ASCII/alnum tokens",
            "k1": index.k1,
            "b": index.b,
            "documents": len(corpus),
            "avgDocumentLength": round(index.avg_doc_length, 4),
            "recallDepthForDistractors": 100,
        },
        "selection": {
            "targetQueries": TOTAL_QUERIES,
            "sourceCounts": dict(sorted(Counter(item["source"] for item in query_audit).items())),
            "pool": {
                "4B": {
                    "sourceRows": len(offline_rows),
                    "eligibleUniqueChunks": eligible_4b,
                    "selected": len(selected_4b),
                },
                "2A": {
                    "eligibleAfterExclusion": eligible_2a,
                    "selected": len(selected_2a),
                },
                "2C": {
                    "eligibleAfterExclusion": eligible_2c,
                    "selected": len(selected_2c),
                },
            },
            "lexicalJaccard": {
                "min": round(min(overlaps), 6),
                "p50": round(percentile(overlaps, 0.50), 6),
                "p90": round(percentile(overlaps, 0.90), 6),
                "max": round(max(overlaps), 6),
                "mean": round(sum(overlaps) / len(overlaps), 6),
            },
            "queryLength": {
                "min": min(lengths),
                "p50": percentile(lengths, 0.50),
                "max": max(lengths),
                "mean": round(sum(lengths) / len(lengths), 2),
            },
            "knownChunkCountDistribution": {
                str(key): value for key, value in sorted(known_count_dist.items())
            },
            "injected2CDistractorQueries": injected_count,
            "queries": query_audit,
        },
        "candidates": {
            "perQuery": CANDIDATES_PER_QUERY,
            "perTask": CANDIDATES_PER_TASK,
            "tasksPerQuery": TASKS_PER_QUERY,
            "candidateReferenceCountsBySource": dict(sorted(candidate_role_counts.items())),
            "strategy": "known chunks + optional 2C hard-negative distractor + BM25 top distractors",
        },
        "tasks": {
            "total": validation["totalTasks"],
            "uniqueTaskIds": validation["uniqueTaskIds"],
            "tasksPerQuery": validation["tasksPerQuery"],
            "systemPromptUniqueCount": validation["systemPromptUniqueCount"],
            "shardCount": SHARD_COUNT,
            "shards": shard_stats,
            "validation": validation,
        },
        "smokePlan": {
            **smokes,
            "settings": {
                "model": "deepseek-chat",
                "temperature": 0.0,
                "jsonMode": True,
                "concurrency": 1,
                "maxTokens": 1800,
                "maxRetries": 3,
                "timeoutSeconds": 180,
            },
        },
        "warnings": [
            "qrels 由 LLM 预标注，reviewStatus 为 AI_DRAFT_PENDING_HUMAN_REVIEW，不能直接当人工金标。",
            "BM25 候选池只用于构造待评切片，不代表检索系统最终召回。",
            "Jaccard 仅衡量中文字符 2-gram 词面重叠，不是语义正确性判定。",
            "每条 query 只有 12 个候选，属于抽样标注而非全库 qrels。",
        ],
    }
    args.log_dir.mkdir(parents=True, exist_ok=True)
    manifest_path = args.log_dir / "e4_manifest.json"
    manifest_path.write_text(
        json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )

    for stat in shard_stats:
        print(
            f"{stat['file']}: {stat['rows']} rows, {stat['queryCount']} queries, "
            f"{stat['sourceCounts']} ({stat['taskIdFirst']} .. {stat['taskIdLast']})"
        )
    print(f"queries={len(entries)} tasks={validation['totalTasks']} shards={SHARD_COUNT}")
    print(
        f"jaccard min/p50/max={min(overlaps):.4f}/{percentile(overlaps, 0.5):.4f}/{max(overlaps):.4f}"
    )
    print(f"warmup={smokes['warmupTaskId']} smoke={smokes['smokeTaskIds']}")
    print(f"manifest -> {manifest_path}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
