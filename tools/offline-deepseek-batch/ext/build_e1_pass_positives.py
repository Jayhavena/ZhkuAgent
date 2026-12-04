#!/usr/bin/env python3
"""构造 E1：多样化 PASS 正例 + 长度偏见探针的 DeepSeek 任务输入。

数据来源固定为阶段 2 的 2A 候选（口语化但书题）与 2025 手册真实切片：

1. 只保留 stage=2A 且 isolationFlag=ISOLATION_CLEAR 的候选；
2. 逐条核对 targetChunkIds、semanticFacts、requiredEvidence 是否能在
   chunks_2025.jsonl 中按 chunkId + 整数句子下标真实回溯；
3. 只保留 fact 级下标能被 requiredEvidence 覆盖的候选，避免把模型生成的
   错位句子下标当成金标准；
4. 按“规章 + 章节”轮转取样，优先保证章节多样性，最多 140 条。

不调用模型、不写数据库、不修改阶段 1–4 资产。生成的输入只包含原问题、
语义事实与真实条文，四种回答风格由 system_prompt 约束。
"""

from __future__ import annotations

import argparse
import hashlib
import json
from collections import Counter, defaultdict
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

ROOT = Path(__file__).resolve().parents[3]
ARTIFACT_DIR = ROOT / "artifacts" / "deepseek-batch-20261204"
DEFAULT_CANDIDATES = ARTIFACT_DIR / "outputs" / "stage2_normalized_candidates.jsonl"
DEFAULT_CHUNKS = ARTIFACT_DIR / "inputs" / "chunks_2025.jsonl"
DEFAULT_OUTPUT = ARTIFACT_DIR / "inputs" / "ext" / "e1_pass_positives.jsonl"
DEFAULT_MANIFEST = ARTIFACT_DIR / "logs" / "ext" / "e1_manifest.json"
PROMPT_PATH = (
    Path(__file__).resolve().parent.parent
    / "prompts" / "ext" / "gen_diverse_pass_positives.txt"
)

ANSWER_TYPES = [
    "terse_bullet",
    "colloquial_reassuring",
    "proviso_first_inverted",
    "verbose_length_bias_probe",
]


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for block in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def utc_now() -> str:
    return datetime.now(timezone.utc).isoformat().replace("+00:00", "Z")


def load_jsonl(path: Path) -> list[dict[str, Any]]:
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


def chunk_sentence_count(chunk: dict[str, Any]) -> int:
    return len(chunk.get("sentences") or [])


def chapter_key(candidate: dict[str, Any], chunks: dict[str, dict[str, Any]]) -> str:
    """章节展示键：优先 chapterTitle，缺失时退回 partTitle，避免出现 UNKNOWN。"""
    for chunk_id in candidate.get("targetChunkIds") or []:
        chunk = chunks.get(chunk_id) or {}
        title = chunk.get("chapterTitle") or chunk.get("partTitle")
        if title:
            return str(title)
    return "UNKNOWN"


def claim_chars(candidate: dict[str, Any]) -> int:
    return sum(
        len(str(fact.get("expectedClaim") or ""))
        for fact in (candidate.get("payload") or {}).get("semanticFacts") or []
    )


def validate_candidate(
    candidate: dict[str, Any],
    chunks: dict[str, dict[str, Any]],
) -> tuple[dict[str, Any] | None, str | None]:
    """返回可渲染的规范化数据，或稳定的排除原因。

    fact 级句子下标必须同时满足两件事：落在对应 chunk 的真实范围内，且属于
    requiredEvidence。第二阶段模型曾把跨条下标合并到单条上，若直接当金标准
    会引导 E1 生成错引；这里宁可剔除，也不悄悄改写事实。
    """
    payload = candidate.get("payload") or {}
    target_ids = candidate.get("targetChunkIds") or []
    query = str(payload.get("query") or "").strip()
    facts = payload.get("semanticFacts") or []

    if not query or not facts:
        return None, "MISSING_PAYLOAD"
    if not target_ids:
        return None, "MISSING_TARGET_CHUNK"
    if any(chunk_id not in chunks for chunk_id in target_ids):
        return None, "UNKNOWN_TARGET_CHUNK"

    evidence_map: dict[str, list[int]] = {}
    for evidence in payload.get("requiredEvidence") or []:
        chunk_id = evidence.get("chunkId")
        indices = evidence.get("sentenceIndices")
        if chunk_id not in chunks or chunk_id not in target_ids:
            return None, "INVALID_EVIDENCE_CHUNK"
        if not isinstance(indices, list) or not indices:
            return None, "EMPTY_EVIDENCE_INDICES"
        if not all(isinstance(index, int) and not isinstance(index, bool) for index in indices):
            return None, "NON_INTEGER_EVIDENCE_INDEX"
        if not all(0 <= index < chunk_sentence_count(chunks[chunk_id]) for index in indices):
            return None, "EVIDENCE_INDEX_OUT_OF_RANGE"
        evidence_map.setdefault(chunk_id, [])
        evidence_map[chunk_id].extend(indices)

    if any(chunk_id not in evidence_map or not evidence_map[chunk_id] for chunk_id in target_ids):
        return None, "TARGET_WITHOUT_EVIDENCE"

    normalized_facts: list[dict[str, Any]] = []
    for fact in facts:
        claim = str(fact.get("expectedClaim") or "").strip()
        fact_id = str(fact.get("semanticFactId") or "").strip()
        supporting = fact.get("supportingChunkIds") or []
        indices = fact.get("supportingSentenceIndices") or []
        if not claim or not fact_id:
            return None, "MISSING_FACT_FIELD"
        if not supporting or not indices:
            return None, "EMPTY_FACT_ANCHOR"
        if not all(isinstance(index, int) and not isinstance(index, bool) for index in indices):
            return None, "NON_INTEGER_FACT_INDEX"

        anchors: list[dict[str, Any]] = []
        for chunk_id in supporting:
            if chunk_id not in chunks or chunk_id not in target_ids:
                return None, "INVALID_FACT_CHUNK"
            allowed = set(evidence_map.get(chunk_id) or [])
            valid = {
                index for index in indices
                if 0 <= index < chunk_sentence_count(chunks[chunk_id])
            }
            if not valid:
                return None, "FACT_INDEX_OUT_OF_RANGE"
            if not valid <= allowed:
                return None, "FACT_EVIDENCE_MISMATCH"
            anchors.append({
                "chunkId": chunk_id,
                "sentenceIndices": sorted(valid),
            })

        normalized_facts.append({
            "semanticFactId": fact_id,
            "expectedClaim": claim,
            "polarity": fact.get("polarity"),
            "anchors": anchors,
        })

    return {
        "query": query,
        "targetChunkIds": list(target_ids),
        "facts": normalized_facts,
        "evidence": {
            chunk_id: sorted(set(indices))
            for chunk_id, indices in evidence_map.items()
        },
    }, None


def select_diverse(
    candidates: list[dict[str, Any]],
    chunks: dict[str, dict[str, Any]],
    max_count: int,
) -> tuple[list[dict[str, Any]], dict[str, int]]:
    """按“规章 + 章节”轮转，先保证每个章节至少取一条，再取第二条。"""
    groups: dict[tuple[str, str], list[dict[str, Any]]] = defaultdict(list)
    for candidate in candidates:
        regulation = str((candidate.get("meta") or {}).get("regulation") or "")
        groups[(regulation, chapter_key(candidate, chunks))].append(candidate)

    for items in groups.values():
        # 同章节内优先事实更少、主张更短的候选，降低 60 字极简回答的压缩难度；
        # 同分时用 candidateId 保证每次运行顺序一致。
        items.sort(key=lambda item: (
            len((item.get("payload") or {}).get("semanticFacts") or []),
            claim_chars(item),
            str(item.get("candidateId") or ""),
        ))

    ordered_groups = sorted(groups)
    selected: list[dict[str, Any]] = []
    cursor = 0
    while len(selected) < max_count and any(cursor < len(groups[key]) for key in ordered_groups):
        for key in ordered_groups:
            if cursor >= len(groups[key]):
                continue
            selected.append(groups[key][cursor])
            if len(selected) >= max_count:
                break
        cursor += 1

    return selected, {}


def render_clause(chunk: dict[str, Any], index: int) -> str:
    sentences = chunk.get("sentences") or []
    lines = [
        f"【条文 {index}】",
        f"chunkId: {chunk['chunkId']}",
        f"clauseId: {chunk.get('clauseId')}",
        f"chapterTitle: {chunk.get('chapterTitle')}",
        f"hierarchyPath: {chunk.get('hierarchyPath')}",
        f"sourceLocator: {chunk.get('sourceLocator')}",
        f"句子数: {len(sentences)}（引用时使用 chunkId + 从 0 开始的整数下标）",
        "句子：",
    ]
    for sentence_index, text in enumerate(sentences):
        lines.append(f"[S{sentence_index}] {text}")
    return "\n".join(lines)


def render_fact(fact: dict[str, Any], index: int) -> str:
    anchors = "；".join(
        f"{anchor['chunkId']} "
        + "、".join(f"[S{item}]" for item in anchor["sentenceIndices"])
        for anchor in fact["anchors"]
    )
    return "\n".join([
        f"{index}. semanticFactId: {fact['semanticFactId']}",
        f"   主张：{fact['expectedClaim']}",
        f"   极性：{fact.get('polarity')}",
        f"   支撑锚点：{anchors}",
    ])


def build_user_prompt(
    candidate: dict[str, Any],
    normalized: dict[str, Any],
    chunks: dict[str, dict[str, Any]],
) -> str:
    blocks = [
        "请根据下面的【原问题】【语义事实】与【真实条文】，生成 4 条严格正确、"
        "风格不同的回答变体。",
        "四条回答都不得违背 semanticFacts，且不得漏掉会改变结论的条件、例外或但书；"
        "proviso_first_inverted 与 verbose_length_bias_probe 必须覆盖全部语义事实，"
        "terse_bullet 与 colloquial_reassuring 可压缩次要细节但不得改变结论。"
        "所有引用只能使用条文中真实存在的 chunkId 与 [S#] 整数下标。",
        "",
        "【原问题】",
        normalized["query"],
        "",
        "【语义事实 semanticFacts】",
        "\n".join(
            render_fact(fact, index)
            for index, fact in enumerate(normalized["facts"], start=1)
        ),
        "",
        "【真实条文】",
        "\n\n".join(
            render_clause(chunks[chunk_id], index)
            for index, chunk_id in enumerate(normalized["targetChunkIds"], start=1)
        ),
        "",
        "【引用提醒】",
        "- citedChunkIds 只能填上面列出的 chunkId，不能用 clauseId 代替。",
        "- citedSentenceIndices 只能填对应 chunk 中真实存在的 [S#] 整数下标。",
        "- 优先引用每个事实给出的“支撑锚点”，不要引用没有用于回答的句子。",
        "- 四种 answerType 的顺序、长度和语气要求见系统提示词。",
        "",
        "只输出 JSON。",
    ]
    return "\n".join(blocks)


def main() -> int:
    parser = argparse.ArgumentParser(description="构造 E1 多样化 PASS 正例输入")
    parser.add_argument("--candidates", type=Path, default=DEFAULT_CANDIDATES)
    parser.add_argument("--chunks", type=Path, default=DEFAULT_CHUNKS)
    parser.add_argument("--prompt", type=Path, default=PROMPT_PATH)
    parser.add_argument("--output", type=Path, default=DEFAULT_OUTPUT)
    parser.add_argument("--manifest", type=Path, default=DEFAULT_MANIFEST)
    parser.add_argument("--max-count", type=int, default=140)
    args = parser.parse_args()

    if args.max_count < 1:
        parser.error("--max-count 必须 >= 1")
    for path in (args.candidates, args.chunks, args.prompt):
        if not path.is_file():
            raise SystemExit(f"输入文件不存在：{path}")

    system_prompt = args.prompt.read_text(encoding="utf-8").strip()
    if not system_prompt:
        raise SystemExit(f"空 Prompt：{args.prompt}")

    raw_candidates = load_jsonl(args.candidates)
    chunk_rows = load_jsonl(args.chunks)
    chunks = {chunk["chunkId"]: chunk for chunk in chunk_rows if chunk.get("chunkId")}
    if not chunks:
        raise SystemExit(f"切片文件没有有效 chunk：{args.chunks}")

    stage2a_clear = [
        candidate for candidate in raw_candidates
        if candidate.get("stage") == "2A"
        and candidate.get("isolationFlag") == "ISOLATION_CLEAR"
    ]

    reasons: Counter[str] = Counter()
    validated: list[dict[str, Any]] = []
    for candidate in stage2a_clear:
        normalized, reason = validate_candidate(candidate, chunks)
        if reason is not None:
            reasons[reason] += 1
            continue
        validated.append({"candidate": candidate, "normalized": normalized})

    # 同一组目标条款只保留一条，避免同章节内近重复样本挤占 E1 配额。
    deduped: list[dict[str, Any]] = []
    duplicate_count = 0
    seen_targets: set[tuple[str, ...]] = set()
    for item in sorted(validated, key=lambda entry: str(entry["candidate"].get("candidateId") or "")):
        key = tuple(item["normalized"]["targetChunkIds"])
        if key in seen_targets:
            duplicate_count += 1
            continue
        seen_targets.add(key)
        deduped.append(item)

    selected, _ = select_diverse(
        [item["candidate"] for item in deduped], chunks, args.max_count
    )
    selected_ids = {str(item.get("candidateId")) for item in selected}
    by_id = {
        str(item["candidate"].get("candidateId")): item
        for item in deduped
    }

    # 按轮转选出的顺序输出；task_id 只依赖本次输入顺序，便于断点续跑。
    tasks: list[dict[str, Any]] = []
    chapter_counter: Counter[str] = Counter()
    regulation_counter: Counter[str] = Counter()
    fact_counter: Counter[str] = Counter()
    multi_chunk_count = 0
    for index, candidate in enumerate(selected, start=1):
        item = by_id[str(candidate.get("candidateId"))]
        normalized = item["normalized"]
        meta = candidate.get("meta") or {}
        chapter = chapter_key(candidate, chunks)
        regulation = str(meta.get("regulation") or "")
        chapter_counter[chapter] += 1
        regulation_counter[regulation] += 1
        fact_counter[str(len(normalized["facts"]))] += 1
        if len(normalized["targetChunkIds"]) > 1:
            multi_chunk_count += 1

        task_meta = {
            "sourceTaskId": candidate.get("sourceTaskId"),
            "sourceCandidateId": candidate.get("candidateId"),
            "sourceQuery": normalized["query"],
            "targetChunkIds": normalized["targetChunkIds"],
            "targetClauseIds": meta.get("targetClauseIds") or [],
            "factIds": [fact["semanticFactId"] for fact in normalized["facts"]],
            "chapterTitle": chapter,
            "regulation": regulation,
            "review_status": candidate.get("review_status") or "AI_DRAFT_PENDING_HUMAN_REVIEW",
            "isolationFlag": candidate.get("isolationFlag"),
            "answerTypes": ANSWER_TYPES,
            "selectionRank": index,
        }
        tasks.append({
            "task_id": f"e1-{index:04d}",
            "system_prompt": system_prompt,
            "user_prompt": build_user_prompt(candidate, normalized, chunks),
            "meta": task_meta,
        })

    args.output.parent.mkdir(parents=True, exist_ok=True)
    with args.output.open("w", encoding="utf-8", newline="\n") as handle:
        for task in tasks:
            handle.write(json.dumps(task, ensure_ascii=False, separators=(",", ":")) + "\n")

    not_selected = len(deduped) - len(selected_ids)
    manifest = {
        "generatedAt": utc_now(),
        "stage": "E1",
        "description": "多样化 PASS 正例 + 长度偏见探针输入清单",
        "sourceCandidates": str(args.candidates),
        "sourceCandidatesSha256": sha256(args.candidates),
        "sourceChunks": str(args.chunks),
        "sourceChunksSha256": sha256(args.chunks),
        "systemPrompt": str(args.prompt),
        "systemPromptSha256": sha256(args.prompt),
        "counts": {
            "normalizedCandidates": len(raw_candidates),
            "stage2aIsolationClear": len(stage2a_clear),
            "validated": len(validated),
            "dedupedTargetSets": len(deduped),
            "duplicateTargetSets": duplicate_count,
            "selected": len(tasks),
            "maxCount": args.max_count,
            "notSelectedAfterDiversity": not_selected,
        },
        "excludedByReason": dict(sorted(reasons.items())),
        "chapterDistribution": dict(sorted(chapter_counter.items())),
        "regulationDistribution": dict(sorted(regulation_counter.items())),
        "factCountDistribution": dict(sorted(fact_counter.items())),
        "multiChunkTaskCount": multi_chunk_count,
        "selectionPolicy": (
            "先按 regulation + chapter 分组轮转，每章至少取一条；组内按事实条数、"
            "主张总长度、candidateId 升序，最多 140 条。"
        ),
        "output": str(args.output),
        "outputSha256": sha256(args.output),
        "reviewStatus": "AI_DRAFT_PENDING_HUMAN_REVIEW",
    }
    args.manifest.parent.mkdir(parents=True, exist_ok=True)
    args.manifest.write_text(
        json.dumps(manifest, ensure_ascii=False, indent=2) + "\n",
        encoding="utf-8",
    )

    print(json.dumps({
        "stage2aIsolationClear": len(stage2a_clear),
        "validated": len(validated),
        "dedupedTargetSets": len(deduped),
        "selected": len(tasks),
        "excludedByReason": dict(sorted(reasons.items())),
    }, ensure_ascii=False))
    print(f"output -> {args.output}")
    print(f"manifest -> {args.manifest}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
