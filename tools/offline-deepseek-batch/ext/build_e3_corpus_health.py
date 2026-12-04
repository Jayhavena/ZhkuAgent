#!/usr/bin/env python3
"""构造扩展评测资产 E3：悬空指代扫描与跨章条款冲突体检。

E3-A：1,281 条切片按 chunkIndex 均匀切 4 片，逐条扫描“前款/上述情形/
本办法第X条/第X章/详见附件/另行规定”等外部指代是否在当前切片内缺失。
全部切片（含 CHILD）都必须进入分片，便于统计真实悬空率。

E3-B：从有效 PARENT 条款中，按 10 个核心实体词做确定性的跨章配对：
不同 chapterTitle、不同 chunk、clauseId 非空、正文至少 40 字。配对优先
同一部规章（partTitle 相同）且字符 bigram TF-IDF 余弦相近的条款，避免
只靠共享实体词随机拼对。最终固定输出 180 对，供逐对判定串台关系。

脚本只读取阶段 1 的 chunks_2025.jsonl，只写 E3 输入与 manifest，不写
数据库、不修改原文，也不调用模型。
"""

from __future__ import annotations

import argparse
import hashlib
import json
import math
import re
from collections import Counter, defaultdict
from datetime import datetime, timezone
from itertools import combinations
from pathlib import Path
from typing import Any

ROOT = Path(__file__).resolve().parents[3]
DEFAULT_CHUNKS = ROOT / "artifacts" / "deepseek-batch-20261204" / "inputs" / "chunks_2025.jsonl"
DEFAULT_OUT_DIR = ROOT / "artifacts" / "deepseek-batch-20261204" / "inputs" / "ext"
DEFAULT_LOG_DIR = ROOT / "artifacts" / "deepseek-batch-20261204" / "logs" / "ext"
PROMPT_DIR = Path(__file__).resolve().parent.parent / "prompts" / "ext"
DEFAULT_E3A_PROMPT = PROMPT_DIR / "scan_dangling_refs.txt"
DEFAULT_E3B_PROMPT = PROMPT_DIR / "scan_cross_chapter_conflicts.txt"

EXPECTED_CHUNK_COUNT = 1281
E3A_SHARD_COUNT = 4
PAIR_TARGET = 180
MIN_TEXT_LENGTH = 40

# 核心实体词及配额。配额按候选规模与业务覆盖面折中，合计 180；候选不足
# 时会在全局剩余池中补齐，并由脚本校验最终恰好 180 对。
CORE_TERMS = (
    "补考",
    "重修",
    "缓考",
    "休学",
    "退学",
    "转专业",
    "处分",
    "学分",
    "学位",
    "奖学金",
)
TERM_QUOTAS = {
    "补考": 3,
    "重修": 12,
    "缓考": 2,
    "休学": 20,
    "退学": 25,
    "转专业": 18,
    "处分": 30,
    "学分": 30,
    "学位": 22,
    "奖学金": 18,
}


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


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
    if not rows:
        raise SystemExit(f"{path} 没有有效记录")
    return rows


def write_jsonl(path: Path, rows: list[dict[str, Any]]) -> None:
    # 固定 UTF-8、LF 与紧凑分隔符，保证同一输入跨平台生成字节级一致的资产。
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("w", encoding="utf-8", newline="\n") as handle:
        for row in rows:
            handle.write(json.dumps(row, ensure_ascii=False, separators=(",", ":")) + "\n")


def read_prompt(path: Path) -> str:
    text = path.read_text(encoding="utf-8").strip()
    if not text:
        raise SystemExit(f"Prompt 为空：{path}")
    if "JSON" not in text:
        # DeepSeek JSON mode 要求提示词显式出现 JSON，否则请求会被拒绝。
        raise SystemExit(f"Prompt 未显式要求 JSON，JSON mode 会失败：{path}")
    return text


def validate_chunks(rows: list[dict[str, Any]]) -> None:
    if len(rows) != EXPECTED_CHUNK_COUNT:
        raise SystemExit(
            f"切片总数不是预期的 {EXPECTED_CHUNK_COUNT}：实际 {len(rows)}；"
            "拒绝构造无法与验收口径对应的资产"
        )
    seen_ids: set[str] = set()
    seen_indexes: set[int] = set()
    for position, row in enumerate(rows, start=1):
        for field in ("chunkId", "chunkRole", "chunkIndex", "sentences"):
            if field not in row:
                raise SystemExit(f"第 {position} 条缺少字段：{field}")
        chunk_id = row["chunkId"]
        if not isinstance(chunk_id, str) or not chunk_id:
            raise SystemExit(f"第 {position} 条 chunkId 非法")
        if chunk_id in seen_ids:
            raise SystemExit(f"chunkId 重复：{chunk_id}")
        seen_ids.add(chunk_id)
        if not isinstance(row["chunkIndex"], int):
            raise SystemExit(f"{chunk_id} 的 chunkIndex 不是整数")
        if row["chunkIndex"] in seen_indexes:
            raise SystemExit(f"chunkIndex 重复：{row['chunkIndex']}")
        seen_indexes.add(row["chunkIndex"])
        if row["chunkRole"] not in {"PARENT", "CHILD"}:
            raise SystemExit(f"{chunk_id} 的 chunkRole 非法：{row['chunkRole']}")
        if not isinstance(row["sentences"], list) or not row["sentences"]:
            raise SystemExit(f"{chunk_id} 的 sentences 为空")
        if not isinstance(row.get("text"), str) or not row["text"].strip():
            raise SystemExit(f"{chunk_id} 的 text 为空")


def split_evenly(rows: list[dict[str, Any]], shard_count: int) -> list[list[dict[str, Any]]]:
    if shard_count < 1:
        raise SystemExit("分片数必须 >= 1")
    base, remainder = divmod(len(rows), shard_count)
    shards: list[list[dict[str, Any]]] = []
    offset = 0
    for index in range(shard_count):
        size = base + (1 if index < remainder else 0)
        shards.append(rows[offset:offset + size])
        offset += size
    return shards


def display(value: Any) -> str:
    # 明确写出 null，避免模型把缺失的 clauseId/chapterTitle 当成空字符串。
    return "null" if value is None else str(value)


def render_e3a_user_prompt(chunk: dict[str, Any]) -> str:
    sentences = chunk["sentences"]
    sentence_lines = "\n".join(
        f"[S{index}] {text}" for index, text in enumerate(sentences)
    )
    return (
        "请逐句扫描以下切片，识别所有外部指代并判断被指代内容是否缺失。"
        "只输出一个 JSON 对象。\n\n"
        "【切片元数据】\n"
        f"chunkId: {chunk['chunkId']}\n"
        f"clauseId: {display(chunk.get('clauseId'))}\n"
        f"chunkRole: {display(chunk.get('chunkRole'))}\n"
        f"chapterTitle: {display(chunk.get('chapterTitle'))}\n"
        f"sourceLocator: {display(chunk.get('sourceLocator'))}\n"
        "【切片句子】\n"
        f"{sentence_lines}\n\n"
        "只输出 JSON，字段固定为 "
        '{"chunkId":"输入中的真实 chunkId","hasDanglingRef":false,'
        '"references":[{"phrase":"逐字原文","targetHint":"原文支持的指向或未明示",'
        '"missingInCurrentChunk":false,"needsCrossChapterLookup":false}]}。'
    )


def build_e3a(
    chunks: list[dict[str, Any]],
    system_prompt: str,
    out_dir: Path,
) -> tuple[list[dict[str, Any]], list[Path]]:
    rows = sorted(chunks, key=lambda item: item["chunkIndex"])
    parts = split_evenly(rows, E3A_SHARD_COUNT)

    shard_stats: list[dict[str, Any]] = []
    paths: list[Path] = []
    task_index = 0
    for shard_number, part in enumerate(parts, start=1):
        tasks: list[dict[str, Any]] = []
        for chunk in part:
            task_index += 1
            tasks.append({
                "task_id": f"e3a-{task_index:04d}",
                "system_prompt": system_prompt,
                "user_prompt": render_e3a_user_prompt(chunk),
                "meta": {
                    "stage": "E3-A",
                    "chunkId": chunk["chunkId"],
                    "chunkRole": chunk["chunkRole"],
                },
            })
        path = out_dir / f"e3a_shard_{shard_number:02d}.jsonl"
        write_jsonl(path, tasks)
        paths.append(path)
        shard_stats.append({
            "file": path.name,
            "path": str(path),
            "rows": len(tasks),
            "firstChunkId": part[0]["chunkId"],
            "lastChunkId": part[-1]["chunkId"],
            "chunkIndexRange": [part[0]["chunkIndex"], part[-1]["chunkIndex"]],
            "chunkRoleCounts": dict(sorted(Counter(
                chunk["chunkRole"] for chunk in part
            ).items())),
            "sha256": sha256_file(path),
        })
    return shard_stats, paths


def is_valid_parent(chunk: dict[str, Any]) -> bool:
    return (
        chunk.get("chunkRole") == "PARENT"
        and bool(chunk.get("clauseId"))
        and len((chunk.get("text") or "").strip()) >= MIN_TEXT_LENGTH
    )


def normalize_chinese(text: str) -> str:
    # 只保留汉字做 bigram，标点、数字、英文和空白会把同一表述拆成不同向量，
    # 反而稀释条款之间的实质相似度。
    return re.sub(r"[^\u4e00-\u9fff]", "", text)


def build_document_vectors(chunks: list[dict[str, Any]]) -> tuple[dict[str, dict[str, float]], dict[str, float]]:
    raw: dict[str, Counter[str]] = {}
    document_frequency: Counter[str] = Counter()
    for chunk in chunks:
        clean = normalize_chinese(chunk.get("text") or "")
        counts = Counter(clean[index:index + 2] for index in range(len(clean) - 1))
        raw[chunk["chunkId"]] = counts
        document_frequency.update(counts.keys())

    total_documents = len(chunks)
    vectors: dict[str, dict[str, float]] = {}
    norms: dict[str, float] = {}
    for chunk in chunks:
        chunk_id = chunk["chunkId"]
        counts = raw[chunk_id]
        vector: dict[str, float] = {}
        for bigram, count in counts.items():
            idf = math.log((total_documents + 1) / (document_frequency[bigram] + 1)) + 1.0
            vector[bigram] = (1.0 + math.log(count)) * idf
        norm = math.sqrt(sum(value * value for value in vector.values()))
        vectors[chunk_id] = vector
        norms[chunk_id] = norm
    return vectors, norms


def cosine_similarity(
    left_id: str,
    right_id: str,
    vectors: dict[str, dict[str, float]],
    norms: dict[str, float],
) -> float:
    if norms[left_id] == 0.0 or norms[right_id] == 0.0:
        return 0.0
    left = vectors[left_id]
    right = vectors[right_id]
    if len(left) > len(right):
        left, right = right, left
    dot = sum(value * right.get(bigram, 0.0) for bigram, value in left.items())
    return dot / (norms[left_id] * norms[right_id])


def build_pair_candidates(
    valid_parents: list[dict[str, Any]],
    vectors: dict[str, dict[str, float]],
    norms: dict[str, float],
) -> list[dict[str, Any]]:
    candidates: list[dict[str, Any]] = []
    seen_pairs: set[tuple[str, str]] = set()
    for term in CORE_TERMS:
        term_chunks = sorted(
            (chunk for chunk in valid_parents if term in chunk["text"]),
            key=lambda item: item["chunkIndex"],
        )
        for left, right in combinations(term_chunks, 2):
            if left["chunkId"] == right["chunkId"]:
                continue
            if left.get("chapterTitle") == right.get("chapterTitle"):
                continue
            key = (left["chunkId"], right["chunkId"])
            if key in seen_pairs:
                continue
            seen_pairs.add(key)
            same_document = bool(left.get("partTitle")) and left.get("partTitle") == right.get("partTitle")
            score = cosine_similarity(left["chunkId"], right["chunkId"], vectors, norms)
            candidates.append({
                "term": term,
                "left": left,
                "right": right,
                "sameDocument": same_document,
                "similarity": round(score, 6),
            })
    return candidates


def select_pairs(candidates: list[dict[str, Any]]) -> list[dict[str, Any]]:
    """按词配额选对；同一 chunk 最多复用 5 次，避免 30 对都围绕同一条款。"""
    by_term: dict[str, list[dict[str, Any]]] = defaultdict(list)
    for candidate in candidates:
        by_term[candidate["term"]].append(candidate)

    for term, items in by_term.items():
        items.sort(key=lambda item: (
            -int(item["sameDocument"]),
            -item["similarity"],
            item["left"]["chunkIndex"],
            item["right"]["chunkIndex"],
        ))

    usage: Counter[str] = Counter()
    used_pairs: set[tuple[str, str]] = set()
    selected: list[dict[str, Any]] = []

    def try_add(candidate: dict[str, Any], cap: int) -> bool:
        key = (candidate["left"]["chunkId"], candidate["right"]["chunkId"])
        if key in used_pairs:
            return False
        if usage[candidate["left"]["chunkId"]] >= cap or usage[candidate["right"]["chunkId"]] >= cap:
            return False
        used_pairs.add(key)
        usage[candidate["left"]["chunkId"]] += 1
        usage[candidate["right"]["chunkId"]] += 1
        selected.append(candidate)
        return True

    for term in CORE_TERMS:
        quota = TERM_QUOTAS[term]
        picked = 0
        for cap in (5, 8, 12, 20, 10_000):
            for candidate in by_term.get(term, []):
                if picked >= quota:
                    break
                if try_add(candidate, cap):
                    picked += 1
            if picked >= quota:
                break

    # 个别词候选被跨词去重或复用上限耗尽时，从全局剩余池按相关度补齐。
    if len(selected) < PAIR_TARGET:
        remaining = [
            candidate for candidate in candidates
            if (candidate["left"]["chunkId"], candidate["right"]["chunkId"]) not in used_pairs
        ]
        remaining.sort(key=lambda item: (
            -int(item["sameDocument"]),
            -item["similarity"],
            item["left"]["chunkIndex"],
            item["right"]["chunkIndex"],
        ))
        for cap in (5, 8, 12, 20, 10_000):
            for candidate in remaining:
                if len(selected) >= PAIR_TARGET:
                    break
                try_add(candidate, cap)
            if len(selected) >= PAIR_TARGET:
                break

    if len(selected) != PAIR_TARGET:
        raise SystemExit(f"配对不足：期望 {PAIR_TARGET}，实际 {len(selected)}；请检查候选池")

    selected.sort(key=lambda item: (item["left"]["chunkIndex"], item["right"]["chunkIndex"]))
    return selected


def render_e3b_user_prompt(pair: dict[str, Any]) -> str:
    left = pair["left"]
    right = pair["right"]

    def render_clause(label: str, chunk: dict[str, Any]) -> str:
        sentence_lines = "\n".join(
            f"[S{index}] {text}" for index, text in enumerate(chunk["sentences"])
        )
        return (
            f"【条款{label}】\n"
            f"chunkId: {chunk['chunkId']}\n"
            f"clauseId: {display(chunk.get('clauseId'))}\n"
            f"chapterTitle: {display(chunk.get('chapterTitle'))}\n"
            f"sourceLocator: {display(chunk.get('sourceLocator'))}\n"
            "句子：\n"
            f"{sentence_lines}"
        )

    return (
        "请对照以下两条来自不同章节的条款，判断关系并说明串台风险。"
        "只输出一个 JSON 对象。\n\n"
        f"pairId: {pair['pairId']}\n"
        f"核心实体词: {pair['term']}\n\n"
        f"{render_clause('A', left)}\n\n"
        f"{render_clause('B', right)}\n\n"
        "只输出 JSON，字段固定为 "
        '{"pairId":"输入中的真实 pairId","relation":"COMPLEMENTARY_PROVISO|'
        'GRADE_OR_SCOPE_DIFF|POTENTIAL_CONFLICT|UNRELATED",'
        '"riskPoint":"串台风险点","evidence":["chunkId#S索引: 原文逐字摘录"]}。'
    )


def build_e3b(
    valid_parents: list[dict[str, Any]],
    system_prompt: str,
    out_dir: Path,
) -> tuple[list[dict[str, Any]], Path, list[dict[str, Any]]]:
    vectors, norms = build_document_vectors(valid_parents)
    candidates = build_pair_candidates(valid_parents, vectors, norms)
    selected = select_pairs(candidates)

    tasks: list[dict[str, Any]] = []
    enriched: list[dict[str, Any]] = []
    for index, candidate in enumerate(selected, start=1):
        pair_id = f"e3b-{index:04d}"
        pair = dict(candidate)
        pair["pairId"] = pair_id
        enriched.append(pair)
        tasks.append({
            "task_id": pair_id,
            "system_prompt": system_prompt,
            "user_prompt": render_e3b_user_prompt(pair),
            "meta": {
                "stage": "E3-B",
                "pairId": pair_id,
                "term": candidate["term"],
                "chunkIds": [candidate["left"]["chunkId"], candidate["right"]["chunkId"]],
                "chapterTitles": [
                    candidate["left"].get("chapterTitle"),
                    candidate["right"].get("chapterTitle"),
                ],
            },
        })
    path = out_dir / "e3b_cross_conflicts.jsonl"
    write_jsonl(path, tasks)
    return tasks, path, enriched


def main() -> int:
    parser = argparse.ArgumentParser(description="构造 E3 悬空指代与跨章冲突评测资产")
    parser.add_argument("--chunks", type=Path, default=DEFAULT_CHUNKS)
    parser.add_argument("--e3a-prompt", type=Path, default=DEFAULT_E3A_PROMPT)
    parser.add_argument("--e3b-prompt", type=Path, default=DEFAULT_E3B_PROMPT)
    parser.add_argument("--out-dir", type=Path, default=DEFAULT_OUT_DIR)
    parser.add_argument("--log-dir", type=Path, default=DEFAULT_LOG_DIR)
    args = parser.parse_args()

    chunks = read_jsonl(args.chunks)
    validate_chunks(chunks)
    e3a_prompt = read_prompt(args.e3a_prompt)
    e3b_prompt = read_prompt(args.e3b_prompt)

    e3a_shards, e3a_paths = build_e3a(chunks, e3a_prompt, args.out_dir)

    # 写盘后回读，确认 4 片共用同一 system_prompt 且 1,281 条不重不漏。
    seen_chunk_ids: set[str] = set()
    system_prompts: set[str] = set()
    rows_on_disk = 0
    for path in e3a_paths:
        for task in read_jsonl(path):
            system_prompts.add(task["system_prompt"])
            rows_on_disk += 1
            chunk_id = task["meta"]["chunkId"]
            if chunk_id in seen_chunk_ids:
                raise SystemExit(f"E3-A chunkId 跨片重复：{chunk_id}")
            seen_chunk_ids.add(chunk_id)
    if rows_on_disk != len(chunks):
        raise SystemExit(f"E3-A 写盘行数 {rows_on_disk} 与切片总数 {len(chunks)} 不一致")
    if seen_chunk_ids != {chunk["chunkId"] for chunk in chunks}:
        raise SystemExit("E3-A 覆盖集合与输入切片不一致")
    if len(system_prompts) != 1:
        raise SystemExit(f"E3-A system_prompt 不一致：找到 {len(system_prompts)} 个变体")

    valid_parents = [chunk for chunk in chunks if is_valid_parent(chunk)]
    valid_with_chapter = [
        chunk for chunk in valid_parents
        if isinstance(chunk.get("chapterTitle"), str) and chunk["chapterTitle"].strip()
    ]
    e3b_tasks, e3b_path, selected = build_e3b(valid_with_chapter, e3b_prompt, args.out_dir)

    # 回读并逐对复核硬约束：不同章、不同 chunk、同词命中、条款有效。
    e3b_rows = read_jsonl(e3b_path)
    if len(e3b_rows) != PAIR_TARGET:
        raise SystemExit(f"E3-B 行数 {len(e3b_rows)} 不等于 {PAIR_TARGET}")
    pair_ids: set[str] = set()
    pair_keys: set[tuple[str, str]] = set()
    selected_by_id = {pair["pairId"]: pair for pair in selected}
    for index, task in enumerate(e3b_rows, start=1):
        pair_id = task["meta"]["pairId"]
        if pair_id != f"e3b-{index:04d}" or task["task_id"] != pair_id:
            raise SystemExit(f"E3-B pairId/task_id 不连续：{pair_id}")
        if pair_id in pair_ids:
            raise SystemExit(f"E3-B pairId 重复：{pair_id}")
        pair_ids.add(pair_id)
        pair = selected_by_id.get(pair_id)
        if pair is None:
            raise SystemExit(f"E3-B 找不到选中对：{pair_id}")
        left, right = pair["left"], pair["right"]
        if left["chunkId"] == right["chunkId"]:
            raise SystemExit(f"E3-B 同 chunk 配对：{pair_id}")
        if left.get("chapterTitle") == right.get("chapterTitle"):
            raise SystemExit(f"E3-B 同章配对：{pair_id}")
        if pair["term"] not in left["text"] or pair["term"] not in right["text"]:
            raise SystemExit(f"E3-B 核心词未同时命中：{pair_id}")
        if not is_valid_parent(left) or not is_valid_parent(right):
            raise SystemExit(f"E3-B 配对含无效 PARENT：{pair_id}")
        key = (left["chunkId"], right["chunkId"])
        if key in pair_keys:
            raise SystemExit(f"E3-B 重复配对：{pair_id}")
        pair_keys.add(key)

    term_counts = Counter(pair["term"] for pair in selected)
    same_document_count = sum(1 for pair in selected if pair["sameDocument"])
    distinct_chunks = {
        chunk_id
        for pair in selected
        for chunk_id in (pair["left"]["chunkId"], pair["right"]["chunkId"])
    }
    distinct_chapters = {
        str(chunk.get("chapterTitle"))
        for pair in selected
        for chunk in (pair["left"], pair["right"])
    }

    manifest = {
        "generatedAt": datetime.now(timezone.utc).isoformat().replace("+00:00", "Z"),
        "stage": "E3",
        "sourceChunks": str(args.chunks.resolve()),
        "sourceChunksSha256": sha256_file(args.chunks),
        "e3a": {
            "promptPath": str(args.e3a_prompt.resolve()),
            "promptFileSha256": sha256_file(args.e3a_prompt),
            "systemPromptSha256": sha256_bytes(e3a_prompt.encode("utf-8")),
            "systemPromptUniqueCount": len(system_prompts),
            "totalRows": len(chunks),
            "shardCount": len(e3a_shards),
            "rowsWritten": rows_on_disk,
            "uniqueChunkIds": len(seen_chunk_ids),
            "chunkRoleCounts": dict(sorted(Counter(
                chunk["chunkRole"] for chunk in chunks
            ).items())),
            "shards": e3a_shards,
        },
        "e3b": {
            "promptPath": str(args.e3b_prompt.resolve()),
            "promptFileSha256": sha256_file(args.e3b_prompt),
            "systemPromptSha256": sha256_bytes(e3b_prompt.encode("utf-8")),
            "file": e3b_path.name,
            "path": str(e3b_path),
            "sha256": sha256_file(e3b_path),
            "totalPairs": len(e3b_rows),
            "uniquePairIds": len(pair_ids),
            "uniqueChunkPairs": len(pair_keys),
            "distinctChunks": len(distinct_chunks),
            "distinctChapterTitles": len(distinct_chapters),
            "sameDocumentPairs": same_document_count,
            "crossDocumentPairs": len(selected) - same_document_count,
            "termCounts": {term: term_counts.get(term, 0) for term in CORE_TERMS},
            "filter": {
                "totalRows": len(chunks),
                "validParentRows": len(valid_parents),
                "excludedNonParentRows": len(chunks) - sum(
                    1 for chunk in chunks if chunk.get("chunkRole") == "PARENT"
                ),
                "excludedParentClauseIdNull": sum(
                    1 for chunk in chunks
                    if chunk.get("chunkRole") == "PARENT" and not chunk.get("clauseId")
                ),
                "excludedParentShortText": sum(
                    1 for chunk in chunks
                    if chunk.get("chunkRole") == "PARENT"
                    and chunk.get("clauseId")
                    and len((chunk.get("text") or "").strip()) < MIN_TEXT_LENGTH
                ),
                "excludedParentNoChapterTitle": len(valid_parents) - len(valid_with_chapter),
                "minTextLength": MIN_TEXT_LENGTH,
            },
            "similarity": {
                "method": "chinese-character-bigram-tfidf-cosine",
                "max": max(pair["similarity"] for pair in selected),
                "min": min(pair["similarity"] for pair in selected),
            },
        },
    }
    args.log_dir.mkdir(parents=True, exist_ok=True)
    manifest_path = args.log_dir / "e3_manifest.json"
    manifest_path.write_text(
        json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )

    for stat in e3a_shards:
        print(f"[E3-A] {stat['file']}: {stat['rows']} rows "
              f"({stat['firstChunkId']} .. {stat['lastChunkId']})")
    print(f"[E3-A] total={len(chunks)} shards={len(e3a_shards)} "
          f"systemPromptSha256={manifest['e3a']['systemPromptSha256']}")
    for term in CORE_TERMS:
        print(f"[E3-B] {term}: {term_counts.get(term, 0)} pairs")
    print(f"[E3-B] total={len(e3b_rows)} distinctChunks={len(distinct_chunks)} "
          f"sameDocument={same_document_count} crossDocument={len(selected) - same_document_count}")
    print(f"[E3-B] similarity min={manifest['e3b']['similarity']['min']} "
          f"max={manifest['e3b']['similarity']['max']}")
    print(f"manifest -> {manifest_path}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
