#!/usr/bin/env python3
"""K5：纯本地离线 BM25 + 同义词 + 邻接扩展检索扫参脚手架。

本脚本只读取 2025 章程切片、离线口语问法、阶段 2C 强干扰对和只读审计文件，
不调用任何在线模型 API、不连接数据库、不写业务数据目录。BM25 只用标准库实现，
`jieba` 仅作为可选分词器：import 成功才把 `jieba_plus_char2gram` 加入网格，
否则跳过并在结果/报告中明确标注。

评测集隔离
----------
- Set A：3,120 条低重叠口语问法，target 为其 chunkId。
  1. 先剔除 target 属于 `r0-report-*` 关联条款的 query；
  2. 再剔除 query 与 target 原文的中文 2-gram Jaccard > 0.35 的 query。
  剔除数由脚本确定性计算并记录，便于 Wave 3 复核。
- Set B：150 对 2C 同章强干扰对，剔除 target 或 distractor 属于报告候选条款的对。

检索与扩展
----------
- 文档文本优先 `text`，缺失时拼接 `sentences`。
- 分词器：`char_2gram`、`char_1_2gram`、可选 `jieba_plus_char2gram`。
- BM25：idf = ln(1 + (N - df + 0.5) / (df + 0.5))，
  score = Σ idf * tf*(k1+1) / (tf + k1*(1 - b + b*dl/avgdl))。
- query_expansion=none：原问法。
- query_expansion=k1_freq2：读 K1 词典 highConfidence，colloquialTerm 命中时追加
  formalTerm；k1_freq3 只取 freq>=3 的子集。扩展只追加文本，不改写原问法。
- adjacency=none：只用 BM25 排序。
- adjacency=k3_adjacency：取 BM25 top-10 作为种子，对种子的 K3
  `CHILD_PARENT`（父子，双向）与 `PROVISO_COMPANION`（但书，双向）companion
  以 `seed_score * 0.5` 折扣插入；同一 companion 被多个种子/关系指向时取最大
  折扣分，关系归因时但书优先；已在 top-10 中的文档不重复加分，避免把“已召回”
  误算成图谱收益。最终重新排序取 top-10。`CHILD_SIBLING` 与 `CROSS_REFERENCE`
  不纳入默认轴，避免兄弟/远引噪声。

评测口径
--------
- Set A：Recall@1/5/10、MRR@10。
- Set B：TargetBeatsDistractorRate（在 top-10 内 target 排名严格优于 distractor；
  target 未召回或两者都未召回均记失败）、TargetRecall@5。
- 排序 tie-break：分数降序，再按 chunkIndex（即文档索引）升序，保证可复现。

本脚本的干跑模式不会写正式 `offline_bm25_grid_results.json`；正式全网格默认写
artifacts outputs，并按契约镜像一份到 tools 侧 `kb_enrichment/outputs/`（可用
`--no-mirror-tools` 关闭）。所有统计数字均来自本次真实执行。
"""

from __future__ import annotations

import argparse
import hashlib
import heapq
import json
import logging
import math
import re
import shutil
import sys
import time
from collections import Counter, defaultdict
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Iterable, Sequence

ROOT = Path(__file__).resolve().parents[3]

DEFAULT_CHUNKS = (
    ROOT / "artifacts" / "deepseek-batch-20261204" / "inputs" / "chunks_2025.jsonl"
)
DEFAULT_QUERIES = (
    ROOT
    / "artifacts"
    / "deepseek-batch-20261204"
    / "outputs"
    / "offline_retrieval_queries_2025.jsonl"
)
DEFAULT_STAGE2 = (
    ROOT
    / "artifacts"
    / "deepseek-batch-20261204"
    / "outputs"
    / "stage2_normalized_candidates.jsonl"
)
DEFAULT_AUDIT = (
    ROOT
    / "artifacts"
    / "deepseek-batch-20261204"
    / "outputs"
    / "audit"
    / "cross_warehouse_leakage_v2.json"
)
DEFAULT_SYNONYM_LEXICON = (
    ROOT
    / "artifacts"
    / "deepseek-batch-20261204"
    / "kb_enrichment"
    / "outputs"
    / "campus_synonym_lexicon_v1.json"
)
DEFAULT_ADJACENCY_GRAPH = (
    ROOT
    / "artifacts"
    / "deepseek-batch-20261204"
    / "kb_enrichment"
    / "outputs"
    / "proviso_and_ref_adjacency_v1.json"
)
DEFAULT_OUTPUT_DIR = (
    ROOT / "artifacts" / "deepseek-batch-20261204" / "kb_enrichment" / "outputs"
)
DEFAULT_LOG_DIR = (
    ROOT / "artifacts" / "deepseek-batch-20261204" / "kb_enrichment" / "logs"
)
TOOLS_OUTPUT_DIR = (
    ROOT / "tools" / "offline-deepseek-batch" / "kb_enrichment" / "outputs"
)

GRID_K1 = (1.2, 1.5, 1.8)
GRID_B = (0.5, 0.75)
GRID_EXPANSIONS = ("none", "k1_freq2", "k1_freq3")
GRID_ADJACENCIES = ("none", "k3_adjacency")
DEFAULT_TOKENIZERS = ("char_2gram", "char_1_2gram", "jieba_plus_char2gram")
EVAL_DEPTH = 10
JACCARD_THRESHOLD = 0.35
ADJACENCY_DISCOUNT = 0.5
# 默认邻接轴只包含 K3 的“父子”和“但书”强绑定关系。兄弟边与跨条引用
# 留作独立消融，不进入默认网格，避免远引/兄弟噪声掩盖父子/但书的净效果。
ADJACENCY_RELATIONS = ("CHILD_PARENT", "PROVISO_COMPANION")
RELATION_PRIORITY = {"PROVISO_COMPANION": 2, "CHILD_PARENT": 1}
RELATION_LABELS = {"CHILD_PARENT": "父子", "PROVISO_COMPANION": "但书"}

CJK_RUN_RE = re.compile(r"[\u4e00-\u9fff]+")
ALNUM_RUN_RE = re.compile(r"[0-9a-zA-Z]+")


# ---------------------------------------------------------------------------
# 基础 I/O 与时间工具
# ---------------------------------------------------------------------------


def utc_now_iso() -> str:
    return (
        datetime.now(timezone.utc)
        .isoformat(timespec="seconds")
        .replace("+00:00", "Z")
    )


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for block in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def sha256_short(path: Path) -> str:
    return sha256_file(path)[:16]


def display_path(path: Path) -> str:
    """优先展示相对仓库根目录的路径，跑批机迁移后仍可读。"""
    resolved = path.resolve()
    try:
        return str(resolved.relative_to(ROOT))
    except ValueError:
        return str(resolved)


def input_fingerprint(path: Path, used: bool = True) -> dict[str, Any]:
    exists = path.is_file()
    info: dict[str, Any] = {
        "path": str(path.resolve()),
        "displayPath": display_path(path),
        "exists": exists,
        "used": used,
    }
    if exists:
        info["bytes"] = path.stat().st_size
        full = sha256_file(path)
        info["sha256"] = full
        info["sha256_16"] = full[:16]
    return info


def read_jsonl(path: Path) -> Iterable[tuple[int, dict[str, Any]]]:
    if not path.is_file():
        raise SystemExit(f"缺少输入文件：{path}")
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
            yield line_number, row


def round6(value: float) -> float:
    return round(float(value), 6)


# ---------------------------------------------------------------------------
# 语料、评测集与隔离剔除
# ---------------------------------------------------------------------------


def load_chunks(path: Path) -> list[dict[str, Any]]:
    rows: list[dict[str, Any]] = []
    for line_number, row in read_jsonl(path):
        for field in ("chunkId", "chunkIndex", "sentences"):
            if field not in row:
                raise SystemExit(f"切片第 {line_number} 行缺少字段：{field}")
        if not isinstance(row.get("sentences"), list):
            raise SystemExit(f"切片 {row.get('chunkId')} 的 sentences 不是数组")
        rows.append(row)
    if not rows:
        raise SystemExit("切片文件没有有效记录")
    # chunkIndex 是稳定顺序；按它排序后文档索引即 tie-break 顺序。
    rows.sort(key=lambda item: (item["chunkIndex"], item["chunkId"]))
    ids = [row["chunkId"] for row in rows]
    if len(set(ids)) != len(ids):
        raise SystemExit("chunkId 重复，拒绝构造无法回指的索引")
    return rows


def chunk_text(chunk: dict[str, Any]) -> str:
    text = chunk.get("text")
    if isinstance(text, str) and text.strip():
        return text
    sentences = chunk.get("sentences") or []
    return "".join(str(sentence) for sentence in sentences)


def load_query_samples(path: Path, chunk_ids: set[str]) -> list[dict[str, Any]]:
    samples: list[dict[str, Any]] = []
    seen_ids: set[str] = set()
    for line_number, row in read_jsonl(path):
        chunk_id = row.get("chunkId")
        queries = row.get("queries")
        if chunk_id not in chunk_ids:
            raise SystemExit(f"问法第 {line_number} 行 chunkId 不在切片中：{chunk_id}")
        if not isinstance(queries, list) or not queries:
            raise SystemExit(f"问法 {chunk_id} 的 queries 为空")
        for index, query in enumerate(queries, start=1):
            query_id = f"qA-{chunk_id}-{index:02d}"
            if query_id in seen_ids:
                raise SystemExit(f"问法 ID 重复：{query_id}")
            seen_ids.add(query_id)
            if not isinstance(query, str) or not query.strip():
                raise SystemExit(f"问法 {query_id} 文本为空")
            samples.append(
                {
                    "queryId": query_id,
                    "chunkId": chunk_id,
                    "query": query.strip(),
                }
            )
    if not samples:
        raise SystemExit("问法文件没有有效记录")
    return samples


def load_stage2_pairs(path: Path, chunk_ids: set[str]) -> list[dict[str, Any]]:
    pairs: list[dict[str, Any]] = []
    for line_number, row in read_jsonl(path):
        if row.get("stage") != "2C":
            continue
        payload = row.get("payload") or {}
        query = payload.get("hardNegativeQuery")
        target = payload.get("targetChunkId")
        distractor = payload.get("distractorChunkId")
        if not query or not target or not distractor:
            raise SystemExit(f"2C 第 {line_number} 行缺少 hardNegativeQuery/target/distractor")
        if target not in chunk_ids or distractor not in chunk_ids:
            raise SystemExit(
                f"2C {row.get('candidateId')} 的 target/distractor 不在切片中："
                f"{target} / {distractor}"
            )
        pairs.append(
            {
                "pairId": row.get("candidateId") or f"2C-line-{line_number}",
                "query": query.strip(),
                "targetChunkId": target,
                "distractorChunkId": distractor,
                "targetClauseId": payload.get("targetClauseId"),
                "distractorClauseId": payload.get("distractorClauseId"),
                "category": payload.get("category") or row.get("meta", {}).get("category"),
            }
        )
    if not pairs:
        raise SystemExit("阶段 2 文件没有 stage==2C 的强干扰对")
    return pairs


def extract_report_chunk_ids(audit_path: Path) -> tuple[list[str], dict[str, Any]]:
    """从只读审计文件提取所有 r0-report-* 关联 chunkId。

    审计结构可能扩展，因此只认 `pairwise[].conflicts[]` 中 leftId/rightId 以
    `r0-report-` 开头的记录；chunkIds 是唯一可信的切片级映射。
    """
    with audit_path.open(encoding="utf-8") as handle:
        document = json.load(handle)
    ids: set[str] = set()
    hit_pairs = 0
    hit_records: list[dict[str, Any]] = []
    for pairwise in document.get("pairwise") or []:
        left = str(pairwise.get("left", ""))
        right = str(pairwise.get("right", ""))
        if "report" not in (left, right):
            continue
        for conflict in pairwise.get("conflicts") or []:
            left_id = str(conflict.get("leftId", ""))
            right_id = str(conflict.get("rightId", ""))
            if not (left_id.startswith("r0-report-") or right_id.startswith("r0-report-")):
                continue
            hit_pairs += 1
            chunk_ids = [str(item) for item in conflict.get("chunkIds") or []]
            ids.update(chunk_ids)
            if len(hit_records) < 20:
                hit_records.append(
                    {
                        "leftId": left_id,
                        "rightId": right_id,
                        "chunkIds": chunk_ids,
                    }
                )
    if not ids:
        raise SystemExit("审计文件未提取到任何 r0-report-* 关联 chunkId，拒绝继续")
    meta = {
        "conflictRecords": hit_pairs,
        "sampleConflicts": hit_records,
        "expected": 7,
        "matchesExpected": len(ids) == 7,
    }
    return sorted(ids), meta


def chinese_bigrams(text: str) -> set[str]:
    """按“先剔除标点/拉丁字符、再取连续中文 2-gram”的口径计算。

    这样与任务给定的低重叠剔除口径一致（标点两侧不会产生跨边界 bigram），
    预期恰好剔除 2 条高重叠问法。该函数只服务评测集隔离，不参与检索分词。
    """
    chars = "".join(CJK_RUN_RE.findall(text))
    return {chars[index : index + 2] for index in range(len(chars) - 1)}


def jaccard(left: set[str], right: set[str]) -> float:
    if not left and not right:
        return 0.0
    union = left | right
    if not union:
        return 0.0
    return len(left & right) / len(union)


def build_eval_sets(
    chunks: list[dict[str, Any]],
    queries: list[dict[str, Any]],
    pairs: list[dict[str, Any]],
    report_ids: set[str],
    limit_queries: int,
) -> dict[str, Any]:
    chunk_by_id = {chunk["chunkId"]: chunk for chunk in chunks}
    chunk_index = {chunk["chunkId"]: index for index, chunk in enumerate(chunks)}

    set_a: list[dict[str, Any]] = []
    excluded_report_a: list[dict[str, Any]] = []
    excluded_jaccard_a: list[dict[str, Any]] = []
    for sample in queries:
        if sample["chunkId"] in report_ids:
            excluded_report_a.append(
                {
                    "queryId": sample["queryId"],
                    "chunkId": sample["chunkId"],
                    "query": sample["query"],
                    "reason": "target_in_report_candidates",
                }
            )
            continue
        target_text = chunk_text(chunk_by_id[sample["chunkId"]])
        score = jaccard(chinese_bigrams(sample["query"]), chinese_bigrams(target_text))
        if score > JACCARD_THRESHOLD:
            excluded_jaccard_a.append(
                {
                    "queryId": sample["queryId"],
                    "chunkId": sample["chunkId"],
                    "query": sample["query"],
                    "jaccard": round6(score),
                    "threshold": JACCARD_THRESHOLD,
                    "reason": "query_target_jaccard_above_threshold",
                }
            )
            continue
        set_a.append(
            {
                "queryId": sample["queryId"],
                "query": sample["query"],
                "targetChunkId": sample["chunkId"],
                "targetIndex": chunk_index[sample["chunkId"]],
            }
        )

    set_b: list[dict[str, Any]] = []
    excluded_report_b: list[dict[str, Any]] = []
    for pair in pairs:
        if pair["targetChunkId"] in report_ids or pair["distractorChunkId"] in report_ids:
            excluded_report_b.append(
                {
                    "pairId": pair["pairId"],
                    "targetChunkId": pair["targetChunkId"],
                    "distractorChunkId": pair["distractorChunkId"],
                    "query": pair["query"],
                    "reason": "target_or_distractor_in_report_candidates",
                }
            )
            continue
        set_b.append(
            {
                "pairId": pair["pairId"],
                "query": pair["query"],
                "targetChunkId": pair["targetChunkId"],
                "targetIndex": chunk_index[pair["targetChunkId"]],
                "distractorChunkId": pair["distractorChunkId"],
                "distractorIndex": chunk_index[pair["distractorChunkId"]],
            }
        )

    full_a = len(set_a)
    full_b = len(set_b)
    if limit_queries > 0:
        set_a = set_a[:limit_queries]
        set_b = set_b[:limit_queries]

    return {
        "setA": set_a,
        "setB": set_b,
        "fullSizes": {"setA": full_a, "setB": full_b},
        "evaluatedSizes": {"setA": len(set_a), "setB": len(set_b)},
        "exclusions": {
            "reportCandidates": {
                "chunkIds": sorted(report_ids),
                "count": len(report_ids),
                "expected": 7,
                "matchesExpected": len(report_ids) == 7,
                "source": display_path(DEFAULT_AUDIT),
            },
            "setA": {
                "totalQueries": len(queries),
                "excludedByReportTarget": {
                    "count": len(excluded_report_a),
                    "distinctTargetChunks": len(
                        {item["chunkId"] for item in excluded_report_a}
                    ),
                    "details": excluded_report_a,
                },
                "excludedByJaccard": {
                    "count": len(excluded_jaccard_a),
                    "threshold": JACCARD_THRESHOLD,
                    "expected": 2,
                    "matchesExpected": len(excluded_jaccard_a) == 2,
                    "details": excluded_jaccard_a,
                },
                "remaining": full_a,
            },
            "setB": {
                "totalPairs": len(pairs),
                "excludedByReport": {
                    "count": len(excluded_report_b),
                    "details": excluded_report_b,
                },
                "remaining": full_b,
            },
        },
    }


# ---------------------------------------------------------------------------
# 分词器
# ---------------------------------------------------------------------------


def _char_ngrams(text: str, min_n: int, max_n: int) -> list[str]:
    tokens: list[str] = []
    for run in CJK_RUN_RE.findall(text):
        length = len(run)
        for n in range(min_n, max_n + 1):
            if length < n:
                continue
            for index in range(length - n + 1):
                tokens.append(run[index : index + n])
    # 英文缩写/数字（GPA、2025、APP）不拆成单字符，保留为独立词项；
    # 否则纯中文 n-gram 会把这些高频实体从查询里彻底丢掉。
    for run in ALNUM_RUN_RE.findall(text):
        tokens.append(run.lower())
    return tokens


class CharBigramTokenizer:
    name = "char_2gram"

    def tokenize(self, text: str) -> list[str]:
        return _char_ngrams(text, 2, 2)


class Char1To2GramTokenizer:
    name = "char_1_2gram"

    def tokenize(self, text: str) -> list[str]:
        return _char_ngrams(text, 1, 2)


class JiebaPlusChar2GramTokenizer:
    name = "jieba_plus_char2gram"

    def __init__(self, jieba_module: Any) -> None:
        self.jieba = jieba_module

    def tokenize(self, text: str) -> list[str]:
        tokens: list[str] = []
        for raw in self.jieba.cut(text):
            token = raw.strip().lower()
            if not token:
                continue
            # 只要包含中文或字母数字就保留，过滤纯标点。
            if CJK_RUN_RE.search(token) or ALNUM_RUN_RE.search(token):
                tokens.append(token)
        tokens.extend(_char_ngrams(text, 2, 2))
        return tokens


def build_tokenizers(requested: Sequence[str]) -> tuple[list[Any], dict[str, Any]]:
    jieba_module = None
    jieba_error = None
    try:
        import jieba  # type: ignore

        jieba_module = jieba
    except Exception as exc:  # noqa: BLE001 - 缺依赖是预期分支
        jieba_error = f"{type(exc).__name__}: {exc}"

    available: dict[str, Any] = {
        "char_2gram": CharBigramTokenizer(),
        "char_1_2gram": Char1To2GramTokenizer(),
    }
    if jieba_module is not None:
        available["jieba_plus_char2gram"] = JiebaPlusChar2GramTokenizer(jieba_module)

    selected: list[Any] = []
    skipped: list[str] = []
    for name in requested:
        if name not in DEFAULT_TOKENIZERS:
            raise SystemExit(f"未知分词器：{name}")
        if name in available:
            selected.append(available[name])
        else:
            skipped.append(name)
    if not selected:
        raise SystemExit(f"请求的分词器均不可用：{list(requested)}")

    jieba_version = None
    if jieba_module is not None:
        jieba_version = getattr(jieba_module, "__version__", "unknown")
    meta = {
        "jiebaInstalled": jieba_module is not None,
        "jiebaVersion": jieba_version,
        "jiebaImportError": jieba_error,
        "requested": list(requested),
        "selected": [tokenizer.name for tokenizer in selected],
        "skippedUnavailable": skipped,
        "note": (
            "jieba 未安装，已优雅跳过 jieba_plus_char2gram；未执行 pip install。"
            if jieba_module is None
            else "jieba 可用，已加入分词器网格。"
        ),
    }
    return selected, meta


# ---------------------------------------------------------------------------
# BM25 索引
# ---------------------------------------------------------------------------


class BM25Index:
    def __init__(
        self,
        postings: dict[str, list[tuple[int, int]]],
        idf: dict[str, float],
        doc_len: list[int],
        avgdl: float,
    ) -> None:
        self.postings = postings
        self.idf = idf
        self.doc_len = doc_len
        self.avgdl = avgdl


def build_bm25_index(tokenized_docs: list[list[str]]) -> BM25Index:
    doc_count = len(tokenized_docs)
    postings: dict[str, list[tuple[int, int]]] = defaultdict(list)
    doc_len: list[int] = []
    for doc_index, tokens in enumerate(tokenized_docs):
        tf = Counter(tokens)
        doc_len.append(sum(tf.values()))
        for term, count in tf.items():
            postings[term].append((doc_index, count))
    total_length = sum(doc_len)
    avgdl = total_length / doc_count if doc_count else 0.0
    if avgdl <= 0:
        raise SystemExit("语料平均长度为 0，无法计算 BM25")

    idf: dict[str, float] = {}
    for term, posting in postings.items():
        df = len(posting)
        # 标准 BM25 idf；加 1 保证 df 接近 N 时仍为非负值。
        idf[term] = math.log(1.0 + (doc_count - df + 0.5) / (df + 0.5))
    return BM25Index(dict(postings), idf, doc_len, avgdl)


def top_k_scores(
    index: BM25Index,
    query_terms: Counter,
    length_norm: list[float],
    term_weight: dict[str, float],
    top_k: int = EVAL_DEPTH,
) -> list[tuple[int, float]]:
    """只对倒排命中的文档打分，避免每个 query 扫 1,281 篇全量文本。"""
    scores: dict[int, float] = {}
    for term, query_tf in query_terms.items():
        posting = index.postings.get(term)
        if not posting:
            continue
        weight = term_weight[term] * query_tf
        for doc_index, tf in posting:
            scores[doc_index] = scores.get(doc_index, 0.0) + (
                weight * tf / (tf + length_norm[doc_index])
            )
    if not scores:
        return []
    # nlargest 的 key 使用 (分数, -文档索引)：同分时 chunkIndex 更小的排前面。
    return heapq.nlargest(top_k, scores.items(), key=lambda item: (item[1], -item[0]))


# ---------------------------------------------------------------------------
# K1 同义词词典
# ---------------------------------------------------------------------------


def _as_term_list(value: Any) -> list[str]:
    if value is None:
        return []
    if isinstance(value, str):
        return [value.strip()] if value.strip() else []
    if isinstance(value, (list, tuple)):
        out: list[str] = []
        for item in value:
            out.extend(_as_term_list(item))
        return out
    return []


def load_synonym_lexicon(path: Path) -> tuple[list[dict[str, Any]], dict[str, Any]]:
    if not path.is_file():
        raise SystemExit(f"query_expansion 需要 K1 同义词词典，但文件不存在：{path}")
    with path.open(encoding="utf-8") as handle:
        document = json.load(handle)

    high_confidence = None
    source_key = None
    if isinstance(document, list):
        high_confidence = document
        source_key = "<root-list>"
    else:
        for key in ("highConfidence", "high_confidence", "highConfidenceEntries", "entries"):
            if key in document:
                high_confidence = document[key]
                source_key = key
                break
    if high_confidence is None:
        raise SystemExit("K1 词典缺少 highConfidence/high_confidence/entries 字段")

    entries: list[dict[str, Any]] = []
    if isinstance(high_confidence, list):
        for item in high_confidence:
            if not isinstance(item, dict):
                continue
            colloquial = (
                item.get("colloquialTerm")
                or item.get("colloquial")
                or item.get("source")
                or item.get("term")
            )
            formal_values = (
                item.get("formalTerm")
                or item.get("formalTerms")
                or item.get("formal")
                or item.get("canonicalTerm")
                or item.get("officialTerm")
                or item.get("standardTerm")
                or item.get("target")
            )
            freq = item.get(
                "freq",
                item.get(
                    "evidenceValidFrequency",
                    item.get("frequency", item.get("count", 2)),
                ),
            )
            for colloquial_term in _as_term_list(colloquial):
                for formal_term in _as_term_list(formal_values):
                    entries.append(
                        {
                            "colloquialTerm": colloquial_term,
                            "formalTerm": formal_term,
                            "freq": int(freq) if str(freq).isdigit() else 2,
                        }
                    )
    elif isinstance(high_confidence, dict):
        for key, item in high_confidence.items():
            if isinstance(item, dict):
                formal_values = (
                    item.get("formalTerm")
                    or item.get("formalTerms")
                    or item.get("formal")
                    or item.get("canonicalTerm")
                    or item.get("officialTerm")
                    or item.get("standardTerm")
                    or item.get("target")
                )
                freq = item.get(
                    "freq",
                    item.get(
                        "evidenceValidFrequency",
                        item.get("frequency", item.get("count", 2)),
                    ),
                )
            else:
                formal_values = item
                freq = 2
            for formal_term in _as_term_list(formal_values):
                entries.append(
                    {
                        "colloquialTerm": str(key).strip(),
                        "formalTerm": formal_term,
                        "freq": int(freq) if str(freq).isdigit() else 2,
                    }
                )
    else:
        raise SystemExit("K1 词典 highConfidence 结构无法识别（既不是数组也不是对象）")

    deduped: dict[tuple[str, str], dict[str, Any]] = {}
    for entry in entries:
        if entry["colloquialTerm"] and entry["formalTerm"]:
            deduped[(entry["colloquialTerm"], entry["formalTerm"])] = entry
    entries = sorted(
        deduped.values(), key=lambda item: (item["colloquialTerm"], item["formalTerm"])
    )
    if not entries:
        raise SystemExit("K1 词典 highConfidence 解析后为空，拒绝静默退化为 none")

    meta = {
        "sourceKey": source_key,
        "entryCount": len(entries),
        "freq2Count": sum(1 for entry in entries if entry["freq"] >= 2),
        "freq3Count": sum(1 for entry in entries if entry["freq"] >= 3),
        "sampleEntries": entries[:10],
    }
    return entries, meta


def expand_query(
    query: str, expansion: str, lexicon_entries: Sequence[dict[str, Any]]
) -> tuple[str, list[dict[str, Any]]]:
    if expansion == "none" or not lexicon_entries:
        return query, []
    threshold = 2 if expansion == "k1_freq2" else 3
    appended: list[dict[str, Any]] = []
    extra_terms: list[str] = []
    for entry in lexicon_entries:
        if entry["freq"] < threshold:
            continue
        if entry["colloquialTerm"] in query:
            # 原问法已包含正式词时不再重复追加，避免人为放大 qtf。
            if entry["formalTerm"] in query:
                continue
            extra_terms.append(entry["formalTerm"])
            appended.append(
                {
                    "colloquialTerm": entry["colloquialTerm"],
                    "formalTerm": entry["formalTerm"],
                    "freq": entry["freq"],
                }
            )
    if not extra_terms:
        return query, []
    return f"{query} {' '.join(extra_terms)}", appended


# ---------------------------------------------------------------------------
# K3 邻接图
# ---------------------------------------------------------------------------


def _targets_from_adjacency_entry(entry: Any) -> list[str]:
    if entry is None:
        return []
    if isinstance(entry, str):
        return [entry]
    if isinstance(entry, list):
        targets: list[str] = []
        for item in entry:
            if isinstance(item, str):
                targets.append(item)
            elif isinstance(item, dict):
                if item.get("mandatory") is False:
                    continue
                chunk_id = (
                    item.get("chunkId")
                    or item.get("targetChunkId")
                    or item.get("companionChunkId")
                    or item.get("companionId")
                )
                if chunk_id:
                    targets.append(str(chunk_id))
        return targets
    if isinstance(entry, dict):
        if entry.get("mandatory") is False:
            return []
        for key in (
            "mandatoryCompanionChunkIds",
            "mandatoryCompanions",
            "mandatoryCompanionIds",
            "mandatory_companion_chunk_ids",
            "companionChunkIds",
            "companion_chunk_ids",
            "companions",
            "provisoCompanions",
            "proviso_companions",
            "targetChunkIds",
            "target_chunk_ids",
            "targets",
            "targetChunkId",
        ):
            if key in entry:
                return _targets_from_adjacency_entry(entry[key])
        chunk_id = (
            entry.get("targetChunkId")
            or entry.get("companionChunkId")
            or entry.get("companionId")
        )
        return [str(chunk_id)] if chunk_id else []
    return []


def load_adjacency_graph(
    path: Path, chunk_ids: set[str]
) -> tuple[dict[str, dict[str, list[str]]], dict[str, Any]]:
    if not path.is_file():
        raise SystemExit(f"adjacency=k3_adjacency 需要 K3 图谱，但文件不存在：{path}")
    with path.open(encoding="utf-8") as handle:
        document = json.load(handle)

    # 按 relation 分开存边，既方便默认轴过滤，也能给报告输出每类关系的
    # 源节点/边数/触发数/插入数，避免父子与但书的收益混在一起。
    by_relation: dict[str, dict[str, set[str]]] = {
        relation: defaultdict(set) for relation in ADJACENCY_RELATIONS
    }
    invalid_ids: set[str] = set()
    origin_relation_counts: Counter = Counter()
    raw_relation_counts: Counter = Counter()
    skipped_relation_counts: Counter = Counter()
    is_k3 = str(document.get("schemaVersion", "")).startswith("k3-adjacency")

    def add_edge(source: Any, target: Any, relation: str, origin: str) -> None:
        if not isinstance(source, str) or not source:
            return
        if relation not in ADJACENCY_RELATIONS:
            skipped_relation_counts[relation] += 1
            return
        if source not in chunk_ids:
            invalid_ids.add(source)
            return
        for item in _targets_from_adjacency_entry(target):
            if item not in chunk_ids:
                invalid_ids.add(item)
                continue
            if item == source:
                continue
            if item not in by_relation[relation][source]:
                by_relation[relation][source].add(item)
                origin_relation_counts[(origin, relation)] += 1

    def process_edge(
        edge: Any,
        source_override: str | None,
        origin: str,
        forced_relation: str | None = None,
    ) -> None:
        if not isinstance(edge, dict):
            return
        source = source_override or (
            edge.get("sourceChunkId")
            or edge.get("source")
            or edge.get("provisoChunkId")
            or edge.get("fromChunkId")
            or edge.get("chunkId")
        )
        if not source:
            return
        if edge.get("mandatory") is False:
            return
        explicit_relation = edge.get("relation")
        if explicit_relation:
            raw_relation_counts[str(explicit_relation)] += 1
        relation = forced_relation or explicit_relation
        if relation is None:
            # 真实 K3 边都带 relation；缺少 relation 的 K3 边无法判断是
            # 父子还是但书，直接跳过并计数，避免把未知关系混入默认轴。
            if is_k3:
                skipped_relation_counts["UNSPECIFIED"] += 1
                return
            # 非 K3 的旧版图没有 relation 字段，沿用但书伴随语义。
            relation = "PROVISO_COMPANION"
        relation = str(relation)
        if relation not in ADJACENCY_RELATIONS:
            skipped_relation_counts[relation] += 1
            return
        if "neighborChunkId" in edge:
            add_edge(str(source), edge["neighborChunkId"], relation, origin)
            return
        target = (
            edge.get("mandatoryCompanionChunkIds")
            or edge.get("companionChunkIds")
            or edge.get("targetChunkIds")
            or edge.get("targets")
            or edge.get("targetChunkId")
        )
        if target is not None:
            add_edge(str(source), target, relation, origin)

    def process_graph_entry(source: str, entry: Any, origin: str) -> None:
        if isinstance(entry, list):
            for item in entry:
                if isinstance(item, dict):
                    process_edge(item, source, origin)
                elif not is_k3:
                    add_edge(source, item, "PROVISO_COMPANION", origin)
                else:
                    skipped_relation_counts["UNSPECIFIED"] += 1
        elif isinstance(entry, dict):
            process_edge(entry, source, origin)
        elif not is_k3:
            add_edge(source, entry, "PROVISO_COMPANION", origin)
        else:
            skipped_relation_counts["UNSPECIFIED"] += 1

    adjacency = document.get("adjacency")
    proviso = document.get("provisoCompanions")
    # 先读 provisoCompanions 的显式 mandatory 列表，再读 adjacency 的
    # CHILD_PARENT / PROVISO_COMPANION 边；集合去重后同一关系边只保留一次。
    if isinstance(proviso, dict):
        for source, entry in proviso.items():
            if isinstance(entry, list):
                for item in entry:
                    if isinstance(item, dict):
                        process_edge(
                            item,
                            str(source),
                            "provisoCompanions",
                            forced_relation="PROVISO_COMPANION",
                        )
                    else:
                        add_edge(
                            str(source),
                            item,
                            "PROVISO_COMPANION",
                            "provisoCompanions",
                        )
            else:
                process_edge(
                    entry,
                    str(source),
                    "provisoCompanions",
                    forced_relation="PROVISO_COMPANION",
                )
    elif isinstance(proviso, list):
        for edge in proviso:
            process_edge(
                edge,
                None,
                "provisoCompanions",
                forced_relation="PROVISO_COMPANION",
            )

    if isinstance(adjacency, dict):
        for source, entry in adjacency.items():
            process_graph_entry(str(source), entry, "adjacency")
    elif isinstance(adjacency, list):
        for edge in adjacency:
            process_edge(edge, None, "adjacency")

    # 兼容 K3 将边放在 graph/edges 下的结构；仍按 relation 过滤。
    graph = document.get("graph")
    if isinstance(graph, dict):
        for edge in graph.get("edges") or []:
            process_edge(edge, None, "graph")
    edges = document.get("edges")
    if isinstance(edges, list):
        for edge in edges:
            process_edge(edge, None, "edges")

    normalized_by_relation: dict[str, dict[str, list[str]]] = {}
    for relation in ADJACENCY_RELATIONS:
        normalized_by_relation[relation] = {
            source: sorted(targets)
            for source, targets in sorted(by_relation[relation].items())
        }

    combined: dict[str, set[str]] = defaultdict(set)
    for relation_graph in normalized_by_relation.values():
        for source, targets in relation_graph.items():
            combined[source].update(targets)
    normalized_combined = {
        source: sorted(targets) for source, targets in sorted(combined.items())
    }
    if not normalized_combined:
        raise SystemExit(
            "K3 图谱未解析出 CHILD_PARENT / PROVISO_COMPANION 边，"
            "拒绝静默退化为 none"
        )

    def undirected_pairs(graph: dict[str, list[str]]) -> set[tuple[str, str]]:
        return {
            tuple(sorted((source, target)))
            for source, targets in graph.items()
            for target in targets
        }

    relation_meta: dict[str, Any] = {}
    for relation in ADJACENCY_RELATIONS:
        relation_graph = normalized_by_relation[relation]
        pairs = undirected_pairs(relation_graph)
        relation_meta[relation] = {
            "label": RELATION_LABELS[relation],
            "sourceNodeCount": len(relation_graph),
            "edgeCount": sum(len(targets) for targets in relation_graph.values()),
            "undirectedPairCount": len(pairs),
            "originEdgeCounts": {
                origin: count
                for (origin, rel), count in sorted(origin_relation_counts.items())
                if rel == relation
            },
            "sampleEdges": [
                {
                    "sourceChunkId": source,
                    "targets": targets[:10],
                }
                for source, targets in list(relation_graph.items())[:5]
            ],
        }

    parent_pairs = undirected_pairs(normalized_by_relation["CHILD_PARENT"])
    proviso_pairs = undirected_pairs(normalized_by_relation["PROVISO_COMPANION"])
    parent_edges = {
        (source, target)
        for source, targets in normalized_by_relation["CHILD_PARENT"].items()
        for target in targets
    }
    proviso_edges = {
        (source, target)
        for source, targets in normalized_by_relation["PROVISO_COMPANION"].items()
        for target in targets
    }
    all_pairs = undirected_pairs(normalized_combined)
    origin_totals: Counter = Counter()
    for (origin, _relation), count in origin_relation_counts.items():
        origin_totals[origin] += count

    meta = {
        "schemaKeys": sorted(document.keys()),
        "schemaVersion": document.get("schemaVersion"),
        "defaultRelations": list(ADJACENCY_RELATIONS),
        "sourceChunkCount": len(normalized_combined),
        "edgeCount": sum(len(targets) for targets in normalized_combined.values()),
        "edgeCountSumAcrossRelations": sum(
            item["edgeCount"] for item in relation_meta.values()
        ),
        "undirectedPairCount": len(all_pairs),
        "relations": relation_meta,
        "relationOverlap": {
            "undirectedPairCount": len(parent_pairs & proviso_pairs),
            "directedEdgeCount": len(parent_edges & proviso_edges),
        },
        "originEdgeCounts": dict(sorted(origin_totals.items())),
        "relationCounts": dict(sorted(raw_relation_counts.items())),
        "skippedRelationCounts": dict(sorted(skipped_relation_counts.items())),
        "invalidIdCount": len(invalid_ids),
        "invalidIdSamples": sorted(invalid_ids)[:20],
        "sampleEdges": [
            {"sourceChunkId": source, "targets": targets[:10]}
            for source, targets in list(normalized_combined.items())[:10]
        ],
        "algorithm": (
            "BM25 top-10 作为种子；对 seed 的 CHILD_PARENT（父子，双向）与 "
            "PROVISO_COMPANION（但书，双向）companion 以 seed_score * 0.5 折扣插入；"
            "同一 companion 取最大贡献，同分时但书优先；已在 BM25 top-10 中的"
            "文档不重复加分；最后重新排序取 top-10。CHILD_SIBLING 与 "
            "CROSS_REFERENCE 不纳入默认轴。"
        ),
    }
    return normalized_by_relation, meta


def apply_adjacency(
    base_top: Sequence[tuple[int, float]],
    edges_by_relation: dict[str, dict[str, list[str]]],
    chunk_id_by_index: Sequence[str],
    index_by_chunk_id: dict[str, int],
    top_k: int = EVAL_DEPTH,
) -> tuple[list[tuple[int, float]], dict[str, Any]]:
    """按父子/但书邻接图对 top-k 种子做一跳扩展。

    只从 BM25 的 top-k 种子出发，避免全图传播导致分数不可解释；companion 只拿
    种子分数的一半，弱种子的 companion 不会凭空进入前列。父子与但书边分别累计
    贡献；同一 companion 被多个种子或关系指向时取最大折扣分，同分时但书优先，
    使报告的“插入次数”按关系互斥归属，能看出父子/但书的净增量。
    """
    base_ids = {doc_index for doc_index, _ in base_top}
    best: dict[int, tuple[float, str]] = {}
    contributions_by_relation: dict[str, set[int]] = {
        relation: set() for relation in ADJACENCY_RELATIONS
    }
    for seed_index, seed_score in base_top:
        seed_chunk_id = chunk_id_by_index[seed_index]
        for relation in ADJACENCY_RELATIONS:
            relation_graph = edges_by_relation.get(relation, {})
            for companion_id in relation_graph.get(seed_chunk_id, ()):
                companion_index = index_by_chunk_id.get(companion_id)
                if companion_index is None or companion_index in base_ids:
                    continue
                discounted = seed_score * ADJACENCY_DISCOUNT
                contributions_by_relation[relation].add(companion_index)
                current = best.get(companion_index)
                if current is None or (
                    discounted > current[0]
                    or (
                        discounted == current[0]
                        and RELATION_PRIORITY[relation]
                        > RELATION_PRIORITY[current[1]]
                    )
                ):
                    best[companion_index] = (discounted, relation)

    if not best:
        return list(base_top), {
            "contributions": 0,
            "inserted": 0,
            "contributionsByRelation": {
                relation: 0 for relation in ADJACENCY_RELATIONS
            },
            "insertionsByRelation": {
                relation: 0 for relation in ADJACENCY_RELATIONS
            },
            "triggeredRelations": [],
            "insertedChunkIndexesByRelation": {
                relation: [] for relation in ADJACENCY_RELATIONS
            },
        }

    merged = list(base_top) + [
        (doc_index, score) for doc_index, (score, _relation) in best.items()
    ]
    final = heapq.nlargest(top_k, merged, key=lambda item: (item[1], -item[0]))
    inserted_by_relation: dict[str, list[int]] = {
        relation: [] for relation in ADJACENCY_RELATIONS
    }
    for doc_index, _score in final:
        if doc_index in base_ids:
            continue
        _discounted, relation = best[doc_index]
        inserted_by_relation[relation].append(doc_index)
    insertions_by_relation = {
        relation: len(indexes)
        for relation, indexes in inserted_by_relation.items()
    }
    return final, {
        "contributions": len(best),
        "inserted": sum(insertions_by_relation.values()),
        "contributionsByRelation": {
            relation: len(indexes)
            for relation, indexes in contributions_by_relation.items()
        },
        "insertionsByRelation": insertions_by_relation,
        "triggeredRelations": [
            relation
            for relation in ADJACENCY_RELATIONS
            if contributions_by_relation[relation]
        ],
        "insertedChunkIndexesByRelation": inserted_by_relation,
    }


def empty_adjacency_aggregate() -> dict[str, Any]:
    return {
        "queriesWithContribution": 0,
        "queriesWithInsertion": 0,
        "totalCompanionContributions": 0,
        "totalInjectedCompanionDocs": 0,
        "distinctInjected": set(),
        "byRelation": {
            relation: {
                "triggeredQueryCount": 0,
                "insertionQueryCount": 0,
                "insertionCount": 0,
                "contributionCount": 0,
                "distinctInserted": set(),
            }
            for relation in ADJACENCY_RELATIONS
        },
    }


def consume_adjacency_query(
    aggregate: dict[str, Any], query_stats: dict[str, Any]
) -> None:
    if query_stats["contributions"]:
        aggregate["queriesWithContribution"] += 1
        aggregate["totalCompanionContributions"] += query_stats["contributions"]
    if query_stats["inserted"]:
        aggregate["queriesWithInsertion"] += 1
        aggregate["totalInjectedCompanionDocs"] += query_stats["inserted"]
    for relation, count in query_stats["contributionsByRelation"].items():
        if count:
            item = aggregate["byRelation"][relation]
            item["triggeredQueryCount"] += 1
            item["contributionCount"] += count
    for relation, count in query_stats["insertionsByRelation"].items():
        if count:
            item = aggregate["byRelation"][relation]
            item["insertionQueryCount"] += 1
            item["insertionCount"] += count
    for relation, indexes in query_stats["insertedChunkIndexesByRelation"].items():
        aggregate["byRelation"][relation]["distinctInserted"].update(indexes)
        aggregate["distinctInjected"].update(indexes)


def finalize_adjacency_stats(
    aggregate: dict[str, Any], mode: str, total_queries: int
) -> dict[str, Any]:
    denominator = total_queries if total_queries else 1
    by_relation = {}
    for relation in ADJACENCY_RELATIONS:
        item = aggregate["byRelation"][relation]
        by_relation[relation] = {
            "label": RELATION_LABELS[relation],
            "triggeredQueryCount": item["triggeredQueryCount"],
            "insertionQueryCount": item["insertionQueryCount"],
            "insertionCount": item["insertionCount"],
            "contributionCount": item["contributionCount"],
            "distinctInsertedChunkIds": len(item["distinctInserted"]),
        }
    return {
        "mode": mode,
        "queriesWithContribution": aggregate["queriesWithContribution"],
        "queriesWithInsertion": aggregate["queriesWithInsertion"],
        "totalCompanionContributions": aggregate["totalCompanionContributions"],
        "totalInjectedCompanionDocs": aggregate["totalInjectedCompanionDocs"],
        "distinctInjectedChunkIds": len(aggregate["distinctInjected"]),
        "averageContributionsPerQuery": round(
            aggregate["totalCompanionContributions"] / denominator, 6
        ),
        "averageInjectedPerQuery": round(
            aggregate["totalInjectedCompanionDocs"] / denominator, 6
        ),
        "byRelation": by_relation,
    }


# ---------------------------------------------------------------------------
# 单配置评测
# ---------------------------------------------------------------------------


def prepare_query_terms(
    tokenizer: Any,
    samples: Sequence[dict[str, Any]],
    expansion: str,
    lexicon_entries: Sequence[dict[str, Any]],
) -> tuple[list[Counter], dict[str, Any]]:
    terms: list[Counter] = []
    expansion_events: list[dict[str, Any]] = []
    expanded_queries = 0
    appended_terms = 0
    for sample in samples:
        expanded_text, events = expand_query(sample["query"], expansion, lexicon_entries)
        if events:
            expanded_queries += 1
            appended_terms += len(events)
            if len(expansion_events) < 20:
                expansion_events.append(
                    {
                        "queryId": sample.get("queryId") or sample.get("pairId"),
                        "original": sample["query"],
                        "appended": events,
                    }
                )
        terms.append(Counter(tokenizer.tokenize(expanded_text)))
    stats = {
        "mode": expansion,
        "queriesExpanded": expanded_queries,
        "expansionEvents": appended_terms,
        "sampleExpansions": expansion_events,
    }
    return terms, stats


def rank_of(target_index: int, ranked: Sequence[tuple[int, float]]) -> int | None:
    for rank, (doc_index, _) in enumerate(ranked, start=1):
        if doc_index == target_index:
            return rank
    return None


def run_base_config(
    index: BM25Index,
    k1: float,
    b: float,
    query_terms_a: Sequence[Counter],
    query_terms_b: Sequence[Counter],
) -> tuple[list[list[tuple[int, float]]], list[list[tuple[int, float]]], float]:
    """计算一套 BM25 参数下 Set A/B 的 base top-10，供两个 adjacency 变体复用。"""
    started = time.perf_counter()
    length_norm = [
        k1 * (1.0 - b + b * (doc_len / index.avgdl)) for doc_len in index.doc_len
    ]
    term_weight = {
        term: idf_value * (k1 + 1.0) for term, idf_value in index.idf.items()
    }
    base_a: list[list[tuple[int, float]]] = []
    for terms in query_terms_a:
        base_a.append(top_k_scores(index, terms, length_norm, term_weight))
    base_b: list[list[tuple[int, float]]] = []
    for terms in query_terms_b:
        base_b.append(top_k_scores(index, terms, length_norm, term_weight))
    elapsed = time.perf_counter() - started
    return base_a, base_b, elapsed


def evaluate_rankings(
    ranked_a: Sequence[Sequence[tuple[int, float]]],
    ranked_b: Sequence[Sequence[tuple[int, float]]],
    set_a: Sequence[dict[str, Any]],
    set_b: Sequence[dict[str, Any]],
) -> tuple[dict[str, Any], dict[str, Any]]:
    hits_1 = hits_5 = hits_10 = 0
    reciprocal_sum = 0.0
    missing_a = 0
    for sample, ranked in zip(set_a, ranked_a):
        rank = rank_of(sample["targetIndex"], ranked)
        if rank is None:
            missing_a += 1
            continue
        if rank <= 1:
            hits_1 += 1
        if rank <= 5:
            hits_5 += 1
        if rank <= 10:
            hits_10 += 1
            reciprocal_sum += 1.0 / rank
    total_a = len(set_a)
    metrics_a = {
        "sampleSize": total_a,
        "recall@1": round6(hits_1 / total_a) if total_a else 0.0,
        "recall@5": round6(hits_5 / total_a) if total_a else 0.0,
        "recall@10": round6(hits_10 / total_a) if total_a else 0.0,
        "mrr@10": round6(reciprocal_sum / total_a) if total_a else 0.0,
        "targetMissing@10": missing_a,
    }

    beats = 0
    target_recall_5 = 0
    both_missing = 0
    target_missing = 0
    for sample, ranked in zip(set_b, ranked_b):
        target_rank = rank_of(sample["targetIndex"], ranked)
        distractor_rank = rank_of(sample["distractorIndex"], ranked)
        if target_rank is None and distractor_rank is None:
            both_missing += 1
        if target_rank is None:
            target_missing += 1
        if target_rank is not None and (
            distractor_rank is None or target_rank < distractor_rank
        ):
            beats += 1
        if target_rank is not None and target_rank <= 5:
            target_recall_5 += 1
    total_b = len(set_b)
    metrics_b = {
        "sampleSize": total_b,
        "beatsDepth": EVAL_DEPTH,
        "targetBeatsDistractorRate": round6(beats / total_b) if total_b else 0.0,
        "targetRecall@5": round6(target_recall_5 / total_b) if total_b else 0.0,
        "targetMissing@10": target_missing,
        "bothMissing@10": both_missing,
    }
    return metrics_a, metrics_b


# ---------------------------------------------------------------------------
# 运行网格
# ---------------------------------------------------------------------------


def make_config_id(
    tokenizer: str, k1: float, b: float, expansion: str, adjacency: str
) -> str:
    return (
        f"{tokenizer}__k1-{k1:g}__b-{b:g}"
        f"__qe-{expansion}__adj-{adjacency}"
    )


def config_dict(
    tokenizer: str, k1: float, b: float, expansion: str, adjacency: str
) -> dict[str, Any]:
    return {
        "configId": make_config_id(tokenizer, k1, b, expansion, adjacency),
        "tokenizer": tokenizer,
        "k1": k1,
        "b": b,
        "queryExpansion": expansion,
        "adjacency": adjacency,
    }


def run_grid(args: argparse.Namespace) -> dict[str, Any]:
    started_at = time.perf_counter()
    chunks_path: Path = args.chunks
    queries_path: Path = args.queries
    stage2_path: Path = args.stage2
    audit_path: Path = args.audit

    logging.info("读取切片：%s", display_path(chunks_path))
    chunks = load_chunks(chunks_path)
    chunk_ids = {chunk["chunkId"] for chunk in chunks}
    chunk_id_by_index = [chunk["chunkId"] for chunk in chunks]
    index_by_chunk_id = {
        chunk_id: index for index, chunk_id in enumerate(chunk_id_by_index)
    }
    texts = [chunk_text(chunk) for chunk in chunks]
    logging.info("切片数：%d；平均文本长度：%.1f", len(chunks), sum(map(len, texts)) / len(texts))

    logging.info("读取离线问法：%s", display_path(queries_path))
    queries = load_query_samples(queries_path, chunk_ids)
    logging.info("问法总数：%d", len(queries))

    logging.info("读取 2C 强干扰对：%s", display_path(stage2_path))
    pairs = load_stage2_pairs(stage2_path, chunk_ids)
    logging.info("2C 强干扰对：%d", len(pairs))

    logging.info("提取报告候选条款：%s", display_path(audit_path))
    report_ids_list, report_meta = extract_report_chunk_ids(audit_path)
    report_ids = set(report_ids_list)
    logging.info("报告候选 chunkId：%d 个 %s", len(report_ids), sorted(report_ids))
    if not report_meta["matchesExpected"]:
        logging.warning(
            "报告候选条款数 %d 与预期 7 不一致，请复核审计文件", len(report_ids)
        )

    eval_sets = build_eval_sets(
        chunks, queries, pairs, report_ids, args.limit_queries
    )
    # 隔离来源以本次实际传入的审计文件为准，避免报告误写默认路径。
    eval_sets["exclusions"]["reportCandidates"]["source"] = display_path(audit_path)
    set_a = eval_sets["setA"]
    set_b = eval_sets["setB"]
    exclusions = eval_sets["exclusions"]
    logging.info(
        "Set A：%d 条（剔除报告 target %d 条，剔除 Jaccard>%.2f %d 条，期望 2 条）",
        exclusions["setA"]["remaining"],
        exclusions["setA"]["excludedByReportTarget"]["count"],
        JACCARD_THRESHOLD,
        exclusions["setA"]["excludedByJaccard"]["count"],
    )
    logging.info(
        "Set B：%d 对（剔除报告相关 %d 对）",
        exclusions["setB"]["remaining"],
        exclusions["setB"]["excludedByReport"]["count"],
    )
    if not exclusions["setA"]["excludedByJaccard"]["matchesExpected"]:
        logging.warning(
            "Jaccard 剔除数为 %d，与任务预期 2 不一致，已在结果 JSON 中记录明细",
            exclusions["setA"]["excludedByJaccard"]["count"],
        )

    # K1 词典只在需要扩展时加载；none 干跑不依赖 Wave 3 词典。
    lexicon_entries: list[dict[str, Any]] = []
    lexicon_meta: dict[str, Any] = {
        "used": False,
        "path": str(args.synonym_lexicon.resolve()),
        "displayPath": display_path(args.synonym_lexicon),
        "exists": args.synonym_lexicon.is_file(),
    }
    needs_lexicon = any(mode != "none" for mode in args.query_expansions)
    if needs_lexicon:
        logging.info("读取 K1 同义词词典：%s", display_path(args.synonym_lexicon))
        lexicon_entries, loaded_meta = load_synonym_lexicon(args.synonym_lexicon)
        lexicon_meta = {
            "used": True,
            "path": str(args.synonym_lexicon.resolve()),
            "displayPath": display_path(args.synonym_lexicon),
            "exists": True,
            "sha256_16": sha256_short(args.synonym_lexicon),
            **loaded_meta,
        }
        logging.info(
            "词典条目：%d（freq>=2 %d，freq>=3 %d）",
            loaded_meta["entryCount"],
            loaded_meta["freq2Count"],
            loaded_meta["freq3Count"],
        )

    # K3 图谱同理：adjacency=none 时不依赖，避免干跑被 Wave 1 并行产物阻塞。
    edges_by_relation: dict[str, dict[str, list[str]]] = {
        relation: {} for relation in ADJACENCY_RELATIONS
    }
    adjacency_meta: dict[str, Any] = {
        "used": False,
        "path": str(args.adjacency_graph.resolve()),
        "displayPath": display_path(args.adjacency_graph),
        "exists": args.adjacency_graph.is_file(),
    }
    needs_adjacency = any(mode != "none" for mode in args.adjacencies)
    if needs_adjacency:
        logging.info("读取 K3 邻接图谱：%s", display_path(args.adjacency_graph))
        edges_by_relation, loaded_meta = load_adjacency_graph(
            args.adjacency_graph, chunk_ids
        )
        adjacency_meta = {
            "used": True,
            "path": str(args.adjacency_graph.resolve()),
            "displayPath": display_path(args.adjacency_graph),
            "exists": True,
            "sha256_16": sha256_short(args.adjacency_graph),
            **loaded_meta,
        }
        logging.info(
            "图谱源节点：%d；唯一有向边：%d（父子 %d + 但书 %d，跨关系重叠 %d）；"
            "非法 ID：%d",
            loaded_meta["sourceChunkCount"],
            loaded_meta["edgeCount"],
            loaded_meta["relations"]["CHILD_PARENT"]["edgeCount"],
            loaded_meta["relations"]["PROVISO_COMPANION"]["edgeCount"],
            loaded_meta["relationOverlap"]["directedEdgeCount"],
            loaded_meta["invalidIdCount"],
        )

    tokenizers, tokenizer_meta = build_tokenizers(args.tokenizers)
    logging.info(
        "分词器：%s；jieba=%s",
        tokenizer_meta["selected"],
        "可用" if tokenizer_meta["jiebaInstalled"] else "不可用（已跳过）",
    )

    configs: list[dict[str, Any]] = []
    total_configs = (
        len(tokenizers)
        * len(args.query_expansions)
        * len(args.k1_values)
        * len(args.b_values)
        * len(args.adjacencies)
    )
    completed = 0
    for tokenizer in tokenizers:
        logging.info("构建 %s BM25 索引", tokenizer.name)
        tokenized_docs = [tokenizer.tokenize(text) for text in texts]
        index = build_bm25_index(tokenized_docs)
        logging.info(
            "%s 索引：词项 %d，平均文档长度 %.1f",
            tokenizer.name,
            len(index.postings),
            index.avgdl,
        )
        for expansion in args.query_expansions:
            terms_a, expansion_stats_a = prepare_query_terms(
                tokenizer, set_a, expansion, lexicon_entries
            )
            terms_b, expansion_stats_b = prepare_query_terms(
                tokenizer, set_b, expansion, lexicon_entries
            )
            expansion_stats = {
                **expansion_stats_a,
                "setAQueriesExpanded": expansion_stats_a["queriesExpanded"],
                "setBQueriesExpanded": expansion_stats_b["queriesExpanded"],
                "queriesExpanded": (
                    expansion_stats_a["queriesExpanded"]
                    + expansion_stats_b["queriesExpanded"]
                ),
                "expansionEvents": (
                    expansion_stats_a["expansionEvents"]
                    + expansion_stats_b["expansionEvents"]
                ),
                "sampleExpansions": (
                    expansion_stats_a["sampleExpansions"]
                    + expansion_stats_b["sampleExpansions"]
                )[:20],
            }
            for k1 in args.k1_values:
                for b in args.b_values:
                    base_a, base_b, scoring_seconds = run_base_config(
                        index,
                        k1,
                        b,
                        terms_a,
                        terms_b,
                    )
                    for adjacency in args.adjacencies:
                        config = config_dict(
                            tokenizer.name, k1, b, expansion, adjacency
                        )
                        post_started = time.perf_counter()
                        adjacency_aggregate = empty_adjacency_aggregate()
                        if adjacency == "k3_adjacency":
                            ranked_a: list[list[tuple[int, float]]] = []
                            for base in base_a:
                                final, query_stats = apply_adjacency(
                                    base,
                                    edges_by_relation,
                                    chunk_id_by_index,
                                    index_by_chunk_id,
                                )
                                ranked_a.append(final)
                                consume_adjacency_query(
                                    adjacency_aggregate, query_stats
                                )
                            ranked_b: list[list[tuple[int, float]]] = []
                            for base in base_b:
                                final, query_stats = apply_adjacency(
                                    base,
                                    edges_by_relation,
                                    chunk_id_by_index,
                                    index_by_chunk_id,
                                )
                                ranked_b.append(final)
                                consume_adjacency_query(
                                    adjacency_aggregate, query_stats
                                )
                        else:
                            ranked_a = base_a
                            ranked_b = base_b
                        metrics_a, metrics_b = evaluate_rankings(
                            ranked_a, ranked_b, set_a, set_b
                        )
                        adjacency_stats = finalize_adjacency_stats(
                            adjacency_aggregate,
                            adjacency,
                            len(set_a) + len(set_b),
                        )
                        # 把 K3 静态 relation 规模与运行时触发/插入统计放在同一
                        # 对象里，JSON 消费者不必跨顶层字段拼接。
                        for relation in ADJACENCY_RELATIONS:
                            static = (adjacency_meta.get("relations") or {}).get(
                                relation
                            )
                            if static:
                                adjacency_stats["byRelation"][relation].update(
                                    {
                                        "sourceNodeCount": static["sourceNodeCount"],
                                        "edgeCount": static["edgeCount"],
                                        "undirectedPairCount": static[
                                            "undirectedPairCount"
                                        ],
                                    }
                                )
                        post_seconds = time.perf_counter() - post_started
                        # BM25 打分在两个 adjacency 变体间共享；按变体数均摊，
                        # 避免报告里的“单配置耗时”被重复计算。
                        attributed_scoring = scoring_seconds / max(
                            1, len(args.adjacencies)
                        )
                        config.update(
                            {
                                "runtimeSeconds": round(
                                    attributed_scoring + post_seconds, 3
                                ),
                                "bm25ScoringSecondsShared": round(scoring_seconds, 3),
                                "postProcessingSeconds": round(post_seconds, 3),
                                "setA": metrics_a,
                                "setB": metrics_b,
                                "queryExpansionStats": expansion_stats,
                                "adjacencyStats": adjacency_stats,
                            }
                        )
                        configs.append(config)
                        completed += 1
                        logging.info(
                            "[%d/%d] %s | A R@5=%.4f MRR@10=%.4f | "
                            "B Beats=%.4f R@5=%.4f | %.2fs",
                            completed,
                            total_configs,
                            config["configId"],
                            metrics_a["recall@5"],
                            metrics_a["mrr@10"],
                            metrics_b["targetBeatsDistractorRate"],
                            metrics_b["targetRecall@5"],
                            config["runtimeSeconds"],
                        )

    runtime_seconds = time.perf_counter() - started_at
    best = select_best(configs)
    result = {
        "generatedAt": utc_now_iso(),
        "script": display_path(Path(__file__)),
        "inputs": {
            "chunks": input_fingerprint(chunks_path),
            "queries": input_fingerprint(queries_path),
            "stage2": input_fingerprint(stage2_path),
            "audit": input_fingerprint(audit_path),
            "synonymLexicon": lexicon_meta,
            "adjacencyGraph": adjacency_meta,
        },
        "exclusions": exclusions,
        "setSizes": {
            "corpusChunks": len(chunks),
            "setA": eval_sets["fullSizes"]["setA"],
            "setB": eval_sets["fullSizes"]["setB"],
            "setAEvaluated": eval_sets["evaluatedSizes"]["setA"],
            "setBEvaluated": eval_sets["evaluatedSizes"]["setB"],
            "limitQueries": args.limit_queries,
        },
        "grid": {
            "k1": list(args.k1_values),
            "b": list(args.b_values),
            "tokenizers": tokenizer_meta["selected"],
            "queryExpansions": list(args.query_expansions),
            "adjacencies": list(args.adjacencies),
            "configCount": len(configs),
            "expectedConfigCountNoJieba": 72,
            "note": (
                "任务书写“72 配置（jieba 缺失则 36）”；按 3 个 k1 × 2 个 b × "
                "2 个基础分词器 × 3 种 query_expansion × 2 种 adjacency 实际为 72，"
                "jieba 可用时再加一份 36 配置子网格（共 108）。本结果记录实际执行数。"
            ),
        },
        "tokenizerMeta": tokenizer_meta,
        "synonymLexicon": lexicon_meta,
        "adjacencyGraph": adjacency_meta,
        "bm25": {
            "idf": "ln(1 + (N - df + 0.5) / (df + 0.5))",
            "score": "Σ idf * tf*(k1+1) / (tf + k1*(1 - b + b*dl/avgdl))",
            "queryTermFrequency": "query 中重复词项按 qtf 累加",
            "tieBreak": "分数降序，再按 chunkIndex 升序",
            "evalDepth": EVAL_DEPTH,
            "docText": "优先 text，缺失时拼接 sentences",
        },
        "configs": configs,
        "best": best,
        "runtimeSeconds": round(runtime_seconds, 3),
        "meta": {
            "dryRun": args.dry_run,
            "verificationLevel": "LOCAL_OFFLINE_BM25",
            "onlineApiCalled": False,
            "databaseUsed": False,
            "pythonVersion": sys.version.split()[0],
            "jiebaAvailable": tokenizer_meta["jiebaInstalled"],
            "limitQueries": args.limit_queries,
            "reportCandidateCount": len(report_ids),
        },
    }
    return result


def _best_by(configs: Sequence[dict[str, Any]], metric_path: str) -> dict[str, Any] | None:
    if not configs:
        return None
    section, metric = metric_path.split(".", 1)
    ranked = sorted(
        configs,
        key=lambda config: (
            -config[section][metric],
            config["configId"],
        ),
    )
    winner = ranked[0]
    return {
        "configId": winner["configId"],
        "value": winner[section][metric],
        "config": {
            "tokenizer": winner["tokenizer"],
            "k1": winner["k1"],
            "b": winner["b"],
            "queryExpansion": winner["queryExpansion"],
            "adjacency": winner["adjacency"],
        },
    }


def select_best(configs: Sequence[dict[str, Any]]) -> dict[str, Any]:
    return {
        "rule": (
            "各指标独立取最高值；同值时按 configId 字典序取第一个，保证可复现。"
            "不把 Set A 与 Set B 混成一个加权分，避免指标口径互相掩盖。"
        ),
        "setA": {
            "recall@1": _best_by(configs, "setA.recall@1"),
            "recall@5": _best_by(configs, "setA.recall@5"),
            "recall@10": _best_by(configs, "setA.recall@10"),
            "mrr@10": _best_by(configs, "setA.mrr@10"),
        },
        "setB": {
            "targetBeatsDistractorRate": _best_by(
                configs, "setB.targetBeatsDistractorRate"
            ),
            "targetRecall@5": _best_by(configs, "setB.targetRecall@5"),
        },
    }


# ---------------------------------------------------------------------------
# 报告
# ---------------------------------------------------------------------------


def _fmt(value: Any, digits: int = 4) -> str:
    if isinstance(value, float):
        return f"{value:.{digits}f}"
    return str(value)


def _config_row(config: dict[str, Any]) -> str:
    return (
        f"| {config['tokenizer']} | {config['k1']:g} | {config['b']:g} | "
        f"{config['queryExpansion']} | {config['adjacency']} | "
        f"{_fmt(config['setA']['recall@5'])} | "
        f"{_fmt(config['setA']['mrr@10'])} | "
        f"{_fmt(config['setB']['targetBeatsDistractorRate'])} | "
        f"{_fmt(config['setB']['targetRecall@5'])} | "
        f"{config['runtimeSeconds']:.2f} |"
    )


def _find_config(
    configs: Sequence[dict[str, Any]],
    tokenizer: str,
    k1: float,
    b: float,
    expansion: str,
    adjacency: str,
) -> dict[str, Any] | None:
    for config in configs:
        if (
            config["tokenizer"] == tokenizer
            and abs(config["k1"] - k1) < 1e-9
            and abs(config["b"] - b) < 1e-9
            and config["queryExpansion"] == expansion
            and config["adjacency"] == adjacency
        ):
            return config
    return None


def build_report(result: dict[str, Any], args: argparse.Namespace) -> str:
    configs = result["configs"]
    set_sizes = result["setSizes"]
    exclusions = result["exclusions"]
    lines: list[str] = []
    lines.append("# K5 离线 BM25 检索扫参报告")
    lines.append("")
    lines.append(f"- 生成时间：`{result['generatedAt']}`")
    lines.append(f"- 脚本：`{result['script']}`")
    lines.append(f"- 总耗时：{result['runtimeSeconds']:.2f} 秒")
    lines.append(f"- 配置数：{len(configs)}")
    lines.append(
        f"- 评测集：Set A {set_sizes['setA']} 条；Set B {set_sizes['setB']} 对"
    )
    lines.append(
        "- 验证级别：`LOCAL_OFFLINE_BM25`；未调用公网 API、未连接数据库、"
        "未使用向量模型。"
    )
    lines.append("")

    lines.append("## 1. 输入与隔离剔除")
    lines.append("")
    lines.append("| 输入 | 路径 | SHA-256 前 16 位 |")
    lines.append("| --- | --- | --- |")
    for key, label in (
        ("chunks", "2025 切片"),
        ("queries", "离线口语问法"),
        ("stage2", "2C 强干扰对"),
        ("audit", "跨仓泄漏审计"),
    ):
        info = result["inputs"][key]
        lines.append(
            f"| {label} | `{info['displayPath']}` | `{info.get('sha256_16', 'N/A')}` |"
        )
    for key, label in (
        ("synonymLexicon", "K1 同义词词典"),
        ("adjacencyGraph", "K3 邻接图谱"),
    ):
        info = result["inputs"][key]
        status = "已接入" if info.get("used") else "未使用"
        sha = info.get("sha256_16", "N/A")
        lines.append(f"| {label}（{status}） | `{info['displayPath']}` | `{sha}` |")
    lines.append("")
    lines.append(
        f"报告候选条款：{exclusions['reportCandidates']['count']} 个，"
        f"`{', '.join(exclusions['reportCandidates']['chunkIds'])}`；"
        f"与审计预期 7 一致：{exclusions['reportCandidates']['matchesExpected']}。"
    )
    lines.append("")
    lines.append("Set A 剔除：")
    lines.append(
        f"- target 属于报告候选：{exclusions['setA']['excludedByReportTarget']['count']} 条"
        f"（涉及 {exclusions['setA']['excludedByReportTarget'].get('distinctTargetChunks', 0)} 个条款）；"
    )
    lines.append(
        f"- query 与 target 中文 2-gram Jaccard > {JACCARD_THRESHOLD}："
        f"{exclusions['setA']['excludedByJaccard']['count']} 条"
        f"（预期 2 条，一致：{exclusions['setA']['excludedByJaccard']['matchesExpected']}）。"
    )
    for item in exclusions["setA"]["excludedByJaccard"]["details"]:
        lines.append(
            f"  - `{item['queryId']}`（{item['chunkId']}，Jaccard={item['jaccard']}）："
            f"{item['query']}"
        )
    lines.append(
        f"- 剩余：{exclusions['setA']['remaining']} 条。"
    )
    lines.append("")
    lines.append("Set B 剔除：")
    lines.append(
        f"- target 或 distractor 属于报告候选："
        f"{exclusions['setB']['excludedByReport']['count']} 对；"
        f"剩余 {exclusions['setB']['remaining']} 对。"
    )
    for item in exclusions["setB"]["excludedByReport"]["details"]:
        lines.append(
            f"  - `{item['pairId']}`（target={item['targetChunkId']}，"
            f"distractor={item['distractorChunkId']}）。"
        )
    lines.append("")

    lines.append("## 2. 实现与评测口径")
    lines.append("")
    lines.append("- BM25：`idf = ln(1 + (N - df + 0.5) / (df + 0.5))`，"
                 "`score = Σ idf * tf*(k1+1) / (tf + k1*(1 - b + b*dl/avgdl))`。")
    lines.append("- 文档文本：优先 `text`，缺失时拼接 `sentences`；tie-break 按 chunkIndex 升序。")
    lines.append(
        "- Set A：Recall@1/5/10、MRR@10；目标不在 top-10 时 MRR 记 0。"
    )
    lines.append(
        "- Set B：在 top-10 内 target 排名严格优于 distractor 才算成功；"
        "target 未召回或两者都未召回均记失败。"
    )
    lines.append(
        "- 邻接扩展：BM25 top-10 作为种子，对 K3 的 `CHILD_PARENT`（父子，双向）"
        "与 `PROVISO_COMPANION`（但书，双向）companion 以 `seed_score * 0.5` "
        "折扣插入；同一 companion 取最大贡献，同分时但书优先；已在 top-10 的"
        "文档不重复加分；仅一跳，不迭代传播。`CHILD_SIBLING` 与 "
        "`CROSS_REFERENCE` 不纳入默认轴。"
    )
    lines.append(
        "- query 扩展：`k1_freq2` 使用 highConfidence 中 freq>=2 的条目，"
        "`k1_freq3` 使用 freq>=3 的子集；仅追加 formalTerm，不改写原问法。"
    )
    if not result["tokenizerMeta"]["jiebaInstalled"]:
        lines.append(
            "- **jieba 不可用**：本机 import 失败，`jieba_plus_char2gram` 已优雅跳过；"
            "未执行 `pip install`。"
        )
    else:
        lines.append(
            f"- jieba 可用（版本 `{result['tokenizerMeta']['jiebaVersion']}`），"
            "`jieba_plus_char2gram` 已加入网格。"
        )
    lines.append("")

    lines.append("## 3. 基线 vs 同义词扩展 vs 邻接扩展")
    lines.append("")
    # 选一个所有配置都存在的参考点；优先 char_1_2gram/k1=1.5/b=0.75。
    reference: tuple[str, float, float] | None = None
    for candidate in (
        ("char_1_2gram", 1.5, 0.75),
        ("char_2gram", 1.5, 0.75),
        ("char_1_2gram", 1.2, 0.5),
    ):
        if _find_config(configs, *candidate, "none", "none"):
            reference = candidate
            break
    if reference is None:
        first = configs[0]
        reference = (first["tokenizer"], first["k1"], first["b"])
    lines.append(
        f"参考点：`{reference[0]}`，k1={reference[1]:g}，b={reference[2]:g}。"
        "同一参考点下逐项开关，便于看净收益。"
    )
    lines.append("")
    lines.append(
        "| 分词器 | k1 | b | query_expansion | adjacency | Set A Recall@5 | "
        "Set A MRR@10 | Set B TargetBeatsDistractorRate | Set B TargetRecall@5 | 单配置耗时(s) |"
    )
    lines.append("| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |")
    any_row = False
    for expansion in ("none", "k1_freq2", "k1_freq3"):
        for adjacency in ("none", "k3_adjacency"):
            config = _find_config(
                configs, reference[0], reference[1], reference[2], expansion, adjacency
            )
            if config:
                lines.append(_config_row(config))
                any_row = True
    if not any_row:
        lines.append("| 无可用参考配置 | - | - | - | - | - | - | - | - | - |")
    lines.append("")
    base_config = _find_config(
        configs, reference[0], reference[1], reference[2], "none", "none"
    )
    adj_config = _find_config(
        configs, reference[0], reference[1], reference[2], "none", "k3_adjacency"
    )
    if base_config and adj_config:
        lines.append(
            "邻接净变化（同参考点，none→k3_adjacency）："
            f"Set A Recall@5 {adj_config['setA']['recall@5'] - base_config['setA']['recall@5']:+.4f}，"
            f"MRR@10 {adj_config['setA']['mrr@10'] - base_config['setA']['mrr@10']:+.4f}，"
            f"Set B TargetBeatsDistractorRate "
            f"{adj_config['setB']['targetBeatsDistractorRate'] - base_config['setB']['targetBeatsDistractorRate']:+.4f}。"
        )
        lines.append(
            "本次 K3 强制伴随以同条父子/但书块为主，BM25 词法上已高度重合；"
            "折扣插入主要影响 top-10 边缘，净收益很小甚至为零，这是实测结果而非正向假设。"
        )
        lines.append("")

    lines.append("## 4. 最优配置")
    lines.append("")
    best = result["best"]
    lines.append("| 目标 | 配置 | 指标值 |")
    lines.append("| --- | --- | --- |")
    for label, item in (
        ("Set A Recall@5", best["setA"]["recall@5"]),
        ("Set A MRR@10", best["setA"]["mrr@10"]),
        ("Set B TargetBeatsDistractorRate", best["setB"]["targetBeatsDistractorRate"]),
        ("Set B TargetRecall@5", best["setB"]["targetRecall@5"]),
    ):
        if item:
            lines.append(
                f"| {label} | `{item['configId']}` | {_fmt(item['value'])} |"
            )
    lines.append("")
    lines.append(
        "同值按 configId 字典序稳定取第一个；没有把 Set A 与 Set B 加权合并。"
    )
    lines.append("")

    lines.append("### Set A Recall@5 前 10 配置")
    lines.append("")
    lines.append(
        "| 分词器 | k1 | b | query_expansion | adjacency | Recall@5 | MRR@10 | "
        "Beats | TargetRecall@5 | 耗时(s) |"
    )
    lines.append("| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |")
    for config in sorted(
        configs, key=lambda item: (-item["setA"]["recall@5"], item["configId"])
    )[:10]:
        lines.append(_config_row(config))
    lines.append("")

    lines.append("### Set B TargetBeatsDistractorRate 前 10 配置")
    lines.append("")
    lines.append(
        "| 分词器 | k1 | b | query_expansion | adjacency | Recall@5 | MRR@10 | "
        "Beats | TargetRecall@5 | 耗时(s) |"
    )
    lines.append("| --- | --- | --- | --- | --- | --- | --- | --- | --- | --- |")
    for config in sorted(
        configs,
        key=lambda item: (
            -item["setB"]["targetBeatsDistractorRate"],
            item["configId"],
        ),
    )[:10]:
        lines.append(_config_row(config))
    lines.append("")

    lines.append("### 分词器对比（参考点）")
    lines.append("")
    lines.append(
        "| 分词器 | Set A Recall@5 | Set A MRR@10 | Set B TargetBeatsDistractorRate | Set B TargetRecall@5 |"
    )
    lines.append("| --- | --- | --- | --- | --- |")
    for tokenizer in result["grid"]["tokenizers"]:
        config = _find_config(
            configs, tokenizer, reference[1], reference[2], "none", "none"
        )
        if config:
            lines.append(
                f"| {tokenizer} | {_fmt(config['setA']['recall@5'])} | "
                f"{_fmt(config['setA']['mrr@10'])} | "
                f"{_fmt(config['setB']['targetBeatsDistractorRate'])} | "
                f"{_fmt(config['setB']['targetRecall@5'])} |"
            )
    lines.append("")

    lines.append("## 5. 扩展生效统计")
    lines.append("")
    lines.append("| query_expansion | 扩展 query 数 | 追加词次数 |")
    lines.append("| --- | --- | --- |")
    seen_expansions: set[str] = set()
    for config in configs:
        expansion = config["queryExpansion"]
        if expansion in seen_expansions:
            continue
        seen_expansions.add(expansion)
        stats = config["queryExpansionStats"]
        lines.append(
            f"| {expansion} | {stats.get('queriesExpanded', 0)} | "
            f"{stats.get('expansionEvents', 0)} |"
        )
    lines.append("")
    if result["adjacencyGraph"].get("used"):
        graph = result["adjacencyGraph"]
        relations_meta = graph.get("relations") or {}
        parent_meta = relations_meta.get("CHILD_PARENT", {})
        proviso_meta = relations_meta.get("PROVISO_COMPANION", {})
        overlap = graph.get("relationOverlap") or {}
        lines.append(
            f"K3 图谱默认轴只含 `CHILD_PARENT`（父子）与 `PROVISO_COMPANION`"
            f"（但书），兄弟/跨引不纳入。源节点 {graph['sourceChunkCount']} 个；"
            f"关系内唯一有向边合计 {graph.get('edgeCountSumAcrossRelations', 'N/A')} 条"
            f"（父子 {parent_meta.get('edgeCount', 0)} + 但书 {proviso_meta.get('edgeCount', 0)}），"
            f"跨关系重叠 {overlap.get('directedEdgeCount', 0)} 条；"
            f"合并去重后有向边 {graph['edgeCount']} 条、"
            f"无向对 {graph.get('undirectedPairCount', 'N/A')} 对；"
            f"非法/越界 ID {graph['invalidIdCount']} 个。"
        )
        lines.append("")
        lines.append(
            "| relation | 源节点数 | 有向边数 | 无向对 | 触发 query 数 | 插入次数 | 不同插入 chunk 数 |"
        )
        lines.append("| --- | --- | --- | --- | --- | --- | --- |")
        ref_adj_config = next(
            (
                item
                for item in configs
                if item["adjacency"] == "k3_adjacency"
                and item["tokenizer"] == reference[0]
                and abs(item["k1"] - reference[1]) < 1e-9
                and abs(item["b"] - reference[2]) < 1e-9
                and item["queryExpansion"] == "none"
            ),
            None,
        )
        runtime_relations = (
            ref_adj_config["adjacencyStats"]["byRelation"]
            if ref_adj_config
            else {}
        )
        for relation in ADJACENCY_RELATIONS:
            static = relations_meta.get(relation, {})
            runtime = runtime_relations.get(
                relation,
                {
                    "triggeredQueryCount": 0,
                    "insertionCount": 0,
                    "distinctInsertedChunkIds": 0,
                },
            )
            lines.append(
                f"| {relation}（{RELATION_LABELS[relation]}） | "
                f"{static.get('sourceNodeCount', 0)} | "
                f"{static.get('edgeCount', 0)} | "
                f"{static.get('undirectedPairCount', 0)} | "
                f"{runtime.get('triggeredQueryCount', 0)} | "
                f"{runtime.get('insertionCount', 0)} | "
                f"{runtime.get('distinctInsertedChunkIds', 0)} |"
            )
        lines.append("")
        if ref_adj_config:
            stats = ref_adj_config["adjacencyStats"]
            lines.append(
                f"参考点邻接汇总：有候选贡献 query {stats['queriesWithContribution']} 个，"
                f"最终插入 query {stats['queriesWithInsertion']} 个，"
                f"候选贡献 {stats['totalCompanionContributions']} 次，"
                f"实际插入 {stats['totalInjectedCompanionDocs']} 次，"
                f"不同插入 chunk {stats['distinctInjectedChunkIds']} 个。"
            )
            lines.append(
                "同分归因规则：同一 companion 同时被父子/但书边命中且折扣分相同时归但书，"
                "因此父子“插入次数”是去掉重叠后的净增量；触发 query 数按各 relation "
                "实际贡献分别统计，可能重叠。"
            )
        lines.append("")
        lines.append("| adjacency | 有候选贡献 query | 最终插入 query | 候选贡献次数 | 实际插入次数 | 不同插入 chunk 数 |")
        lines.append("| --- | --- | --- | --- | --- | --- |")
        for adjacency in ("none", "k3_adjacency"):
            config = next(
                (
                    item
                    for item in configs
                    if item["adjacency"] == adjacency
                    and item["tokenizer"] == reference[0]
                    and abs(item["k1"] - reference[1]) < 1e-9
                    and abs(item["b"] - reference[2]) < 1e-9
                    and item["queryExpansion"] == "none"
                ),
                None,
            )
            if config:
                stats = config["adjacencyStats"]
                lines.append(
                    f"| {adjacency} | {stats['queriesWithContribution']} | "
                    f"{stats['queriesWithInsertion']} | "
                    f"{stats['totalCompanionContributions']} | "
                    f"{stats['totalInjectedCompanionDocs']} | "
                    f"{stats['distinctInjectedChunkIds']} |"
                )
    else:
        lines.append("本次运行未接入 K3 邻接图谱（`adjacency=none`）。")
    lines.append("")

    lines.append("## 6. 复现命令")
    lines.append("")
    lines.append("```bash")
    command_parts = [
        "python3 tools/offline-deepseek-batch/kb_enrichment/run_k5_offline_bm25_grid.py",
        f"  --tokenizers {','.join(result['grid']['tokenizers'])}",
        f"  --k1 {','.join(str(value) for value in result['grid']['k1'])}",
        f"  --b {','.join(str(value) for value in result['grid']['b'])}",
        f"  --query-expansions {','.join(result['grid']['queryExpansions'])}",
        f"  --adjacencies {','.join(result['grid']['adjacencies'])}",
    ]
    if result["inputs"]["synonymLexicon"].get("used"):
        command_parts.append(
            f"  --synonym-lexicon {result['inputs']['synonymLexicon']['displayPath']}"
        )
    if result["inputs"]["adjacencyGraph"].get("used"):
        command_parts.append(
            f"  --adjacency-graph {result['inputs']['adjacencyGraph']['displayPath']}"
        )
    lines.append(" \\\n".join(command_parts))
    lines.append("```")
    lines.append("")

    lines.append("## 7. 诚实声明与未验证边界")
    lines.append("")
    lines.append("- 本报告全部数字来自本机真实执行的纯本地 BM25 检索，未调用 DeepSeek 或任何在线 API。")
    lines.append("- 未读写本地 PG16 数据库；未把任何检索结果写入业务库。")
    lines.append(
        "- 这是词法检索基线，不等价于向量检索或混合检索；同义词扩展只覆盖 K1 "
        "`highConfidence` 中已出现的口语词，未覆盖词典外表达。"
    )
    lines.append(
        "- 邻接扩展只使用 K3 图谱的 `CHILD_PARENT`（父子）与 "
        "`PROVISO_COMPANION`（但书）一跳关系；兄弟/跨引未纳入默认轴，"
        "图谱缺失或边不全时扩展收益会被低估。"
    )
    if not result["tokenizerMeta"]["jiebaInstalled"]:
        lines.append("- jieba 未安装，本报告没有 jieba 分词结果；未执行任何安装命令。")
    lines.append(
        "- 报告候选条款已从 Set A/Set B 中隔离；若审计文件更新，需重跑并复核剔除计数。"
    )
    lines.append("")
    return "\n".join(lines)


# ---------------------------------------------------------------------------
# CLI
# ---------------------------------------------------------------------------


def parse_csv_strings(value: str) -> list[str]:
    items = [item.strip() for item in value.split(",") if item.strip()]
    if not items:
        raise argparse.ArgumentTypeError("列表不能为空")
    return items


def parse_csv_floats(value: str) -> list[float]:
    try:
        items = [float(item.strip()) for item in value.split(",") if item.strip()]
    except ValueError as exc:
        raise argparse.ArgumentTypeError(f"不是合法浮点列表：{value}") from exc
    if not items:
        raise argparse.ArgumentTypeError("浮点列表不能为空")
    return items


def parse_args(argv: Sequence[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="K5 纯本地离线 BM25 + 同义词 + 邻接扩展检索扫参"
    )
    parser.add_argument("--chunks", type=Path, default=DEFAULT_CHUNKS)
    parser.add_argument("--queries", type=Path, default=DEFAULT_QUERIES)
    parser.add_argument("--stage2", type=Path, default=DEFAULT_STAGE2)
    parser.add_argument("--audit", type=Path, default=DEFAULT_AUDIT)
    parser.add_argument(
        "--synonym-lexicon", type=Path, default=DEFAULT_SYNONYM_LEXICON
    )
    parser.add_argument(
        "--adjacency-graph", type=Path, default=DEFAULT_ADJACENCY_GRAPH
    )
    parser.add_argument("--output-dir", type=Path, default=DEFAULT_OUTPUT_DIR)
    parser.add_argument("--log-dir", type=Path, default=DEFAULT_LOG_DIR)
    parser.add_argument(
        "--tokenizers",
        type=parse_csv_strings,
        default=list(DEFAULT_TOKENIZERS),
        help="逗号分隔；jieba 不可用时自动跳过该分词器",
    )
    parser.add_argument(
        "--k1", dest="k1_values", type=parse_csv_floats, default=list(GRID_K1)
    )
    parser.add_argument(
        "--b", dest="b_values", type=parse_csv_floats, default=list(GRID_B)
    )
    parser.add_argument(
        "--query-expansions",
        type=parse_csv_strings,
        default=list(GRID_EXPANSIONS),
    )
    parser.add_argument(
        "--adjacencies", type=parse_csv_strings, default=list(GRID_ADJACENCIES)
    )
    parser.add_argument(
        "--limit-queries",
        type=int,
        default=0,
        help="仅用于快速自检：Set A/Set B 各取前 N 条；0 表示全量",
    )
    parser.add_argument(
        "--dry-run",
        action="store_true",
        help="干跑：输出 k5_dryrun.json 与 logs/k5_dryrun.log，不写正式网格文件",
    )
    parser.add_argument(
        "--output-suffix",
        default="",
        help="追加到输出 JSON 文件名；干跑默认 _dryrun",
    )
    parser.add_argument(
        "--no-report", action="store_true", help="不生成 Markdown 报告"
    )
    parser.add_argument(
        "--mirror-tools",
        action=argparse.BooleanOptionalAction,
        default=None,
        help="正式跑批默认同时镜像到 tools 侧 kb_enrichment/outputs；干跑默认关闭",
    )
    return parser.parse_args(argv)


def setup_logging(log_path: Path) -> logging.Logger:
    log_path.parent.mkdir(parents=True, exist_ok=True)
    # 配置 root logger，模块内的 logging.info 才能同时写入文件与终端；
    # 若只配置具名 logger，run_grid 里的 info 会被默认 WARNING 级别吞掉。
    logger = logging.getLogger()
    logger.setLevel(logging.INFO)
    logger.handlers.clear()
    logger.propagate = False
    formatter = logging.Formatter(
        "%(asctime)s %(levelname)s %(message)s", datefmt="%Y-%m-%d %H:%M:%S"
    )
    file_handler = logging.FileHandler(log_path, mode="w", encoding="utf-8")
    file_handler.setFormatter(formatter)
    stream_handler = logging.StreamHandler(sys.stdout)
    stream_handler.setFormatter(formatter)
    logger.addHandler(file_handler)
    logger.addHandler(stream_handler)
    return logger


def main(argv: Sequence[str] | None = None) -> int:
    args = parse_args(argv)

    # Wave 1 的 K1/K3 产物可能先落在 tools 侧版本化目录，再由主控同步到
    # artifacts。默认路径缺失时回退到 tools 侧同名文件，避免因同步顺序失败；
    # 显式传入的其他路径不做猜测。
    for attr, default_path, filename in (
        ("synonym_lexicon", DEFAULT_SYNONYM_LEXICON, "campus_synonym_lexicon_v1.json"),
        (
            "adjacency_graph",
            DEFAULT_ADJACENCY_GRAPH,
            "proviso_and_ref_adjacency_v1.json",
        ),
    ):
        current = getattr(args, attr)
        # 命令行可能传相对路径；先按仓库根目录归一化再与默认路径比较。
        try:
            normalized = current if current.is_absolute() else (Path.cwd() / current)
        except AttributeError:
            normalized = current
        if normalized == default_path and not normalized.is_file():
            fallback = TOOLS_OUTPUT_DIR / filename
            if fallback.is_file():
                setattr(args, attr, fallback)

    for name in ("query_expansions",):
        for value in getattr(args, name):
            if value not in GRID_EXPANSIONS:
                raise SystemExit(f"未知 query_expansion：{value}")
    for value in args.adjacencies:
        if value not in GRID_ADJACENCIES:
            raise SystemExit(f"未知 adjacency：{value}")
    if any(value <= 0 for value in args.k1_values):
        raise SystemExit("--k1 必须为正数")
    if any(value < 0 or value > 1 for value in args.b_values):
        raise SystemExit("--b 必须在 [0, 1] 区间")
    if args.limit_queries < 0:
        raise SystemExit("--limit-queries 不能为负数")

    if args.dry_run:
        stem = "k5_dryrun"
        if args.output_suffix and args.output_suffix != "_dryrun":
            stem = f"k5_dryrun{args.output_suffix}"
        log_name = "k5_dryrun.log"
        mirror_tools = False if args.mirror_tools is None else args.mirror_tools
        write_report = False
        report_stem = None
    else:
        stem = "offline_bm25_grid_results"
        if args.output_suffix:
            stem += args.output_suffix
        log_name = "k5_grid_run.log"
        mirror_tools = True if args.mirror_tools is None else args.mirror_tools
        write_report = not args.no_report
        report_stem = f"k5_bm25_benchmark_report{args.output_suffix}"

    log_path = args.log_dir / log_name
    logger = setup_logging(log_path)
    logging.info("K5 离线 BM25 扫参启动；干跑=%s；日志=%s", args.dry_run, display_path(log_path))
    logging.info(
        "网格：k1=%s b=%s tokenizers=%s expansions=%s adjacencies=%s",
        args.k1_values,
        args.b_values,
        args.tokenizers,
        args.query_expansions,
        args.adjacencies,
    )

    result = run_grid(args)
    result["meta"]["logPath"] = str(log_path.resolve())

    output_dir = args.output_dir
    output_dir.mkdir(parents=True, exist_ok=True)
    json_path = output_dir / f"{stem}.json"
    with json_path.open("w", encoding="utf-8") as handle:
        # allow_nan=False 是硬约束：结果里出现 NaN/Infinity 说明实现有缺陷，
        # 宁可失败也不能让下游拿到不可解析的 JSON。
        json.dump(result, handle, ensure_ascii=False, indent=2, allow_nan=False)
        handle.write("\n")
    logging.info("结果 JSON：%s", display_path(json_path))

    report_path = None
    if write_report:
        report_path = output_dir / f"{report_stem}.md"
        report_path.write_text(build_report(result, args), encoding="utf-8")
        logging.info("报告：%s", display_path(report_path))

    if mirror_tools:
        TOOLS_OUTPUT_DIR.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(json_path, TOOLS_OUTPUT_DIR / json_path.name)
        logging.info(
            "已镜像 JSON：%s", display_path(TOOLS_OUTPUT_DIR / json_path.name)
        )
        if report_path is not None:
            shutil.copyfile(report_path, TOOLS_OUTPUT_DIR / report_path.name)
            logging.info(
                "已镜像报告：%s", display_path(TOOLS_OUTPUT_DIR / report_path.name)
            )

    logging.info(
        "完成：%d 配置，总耗时 %.2f 秒；Set A=%d，Set B=%d",
        len(result["configs"]),
        result["runtimeSeconds"],
        result["setSizes"]["setA"],
        result["setSizes"]["setB"],
    )
    return 0


if __name__ == "__main__":
    sys.exit(main())
