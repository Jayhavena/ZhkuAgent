#!/usr/bin/env python3
"""构造扩展评测资产 E2：最小反事实成对题输入。

选取口径是确定性的：先按阶段 2 的 PARENT / clauseId / 正文长度门槛取池，
再用 blocked_chunk_ids 剔除报告集交叉条款，最后按“条件分支、数值阈值、
课程性质、年级、审批前提、但书”信号打分，取分数最高的 110 条并按 chunkId
排序。这样重复执行不会因集合迭代顺序或随机种子产生漂移。
"""

from __future__ import annotations

import argparse
import hashlib
import json
import re
import sys
from collections import Counter
from pathlib import Path
from typing import Any

SCRIPT_DIR = Path(__file__).resolve().parent
BATCH_DIR = SCRIPT_DIR.parent
if str(BATCH_DIR) not in sys.path:
    # 直接执行 ext/ 下脚本时，保证能导入同目录的 stage2_common。
    sys.path.insert(0, str(BATCH_DIR))

from stage2_common import (  # noqa: E402
    CHUNKS_PATH,
    INPUT_DIR,
    LOG_DIR,
    blocked_chunk_ids,
    load_chunks,
    regulation_of,
)

PROMPT_PATH = BATCH_DIR / "prompts" / "ext" / "gen_counterfactual_pairs.txt"
DEFAULT_OUTPUT = INPUT_DIR / "ext" / "e2_counterfactual_pairs.jsonl"
DEFAULT_MANIFEST = LOG_DIR / "ext" / "e2_manifest.json"
REVIEW_STATUS = "AI_DRAFT_PENDING_HUMAN_REVIEW"

# 这些模式只用于“挑选值得做反事实的条款”，不参与答案判定。
# 数值阈值和但书权重更高，因为最容易构造“达到/不足”“原则/例外”的翻转。
SIGNAL_PATTERNS: dict[str, str] = {
    "threshold": (
        r"\d+|百分之[一二三四五六七八九十]+|"
        r"[一二三四五六七八九十百]+(?:分之[一二三四五六七八九十]+|"
        r"个?学分|门|学时|次|日|天|周|个月|年|周岁|人|%)"
    ),
    "condition": (
        r"如果|若|凡|符合|满足|达到|超过|不足|未|不能|不得|应当|须|需|"
        r"经[^，。；]{0,30}(?:批准|同意|审核|核准|备案)|批准|审批|同意|审核|核准"
    ),
    "proviso": r"但|除外|例外|另有规定|原则上|一般|特殊情况|下列情形|以下情形",
    "course": r"必修|选修|公选|课程性质|课程|学分|绩点|考试|考核|补考|重修|缓考|旷考|成绩",
    "grade": r"年级|新生|二年级|三年级|四年级|毕业班|入学|在校期间|学制",
    "approval": r"批准|审批|核准|同意|审核|备案|申请|报[^，。；]{0,20}(?:批|备案)",
}

SIGNAL_WEIGHTS = {
    "threshold": (3, 3),
    "condition": (2, 4),
    "proviso": (3, 2),
    "course": (2, 3),
    "grade": (2, 2),
    "approval": (2, 3),
}


def sha256_text(text: str) -> str:
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for block in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def read_prompt(path: Path) -> str:
    text = path.read_text(encoding="utf-8").strip()
    if not text:
        raise SystemExit(f"空 Prompt：{path}")
    return text


def parent_pool(chunks: list[dict[str, Any]]) -> list[dict[str, Any]]:
    return [
        chunk
        for chunk in chunks
        if chunk.get("chunkRole") == "PARENT"
        and chunk.get("clauseId")
        and len((chunk.get("text") or "").strip()) >= 40
    ]


def signal_hits(text: str) -> dict[str, int]:
    return {name: len(re.findall(pattern, text)) for name, pattern in SIGNAL_PATTERNS.items()}


def condition_score(text: str) -> tuple[int, list[str], dict[str, int]]:
    hits = signal_hits(text)
    present = sorted(name for name, count in hits.items() if count)
    score = sum(
        weight * min(hits[name], cap)
        for name, (weight, cap) in SIGNAL_WEIGHTS.items()
    )
    return score, present, hits


def candidate_clauses(
    chunks: list[dict[str, Any]],
) -> tuple[list[tuple[int, list[str], dict[str, int], dict[str, Any]]], dict[str, int]]:
    blocked = blocked_chunk_ids(chunks)
    parents = parent_pool(chunks)
    clean = [chunk for chunk in parents if chunk["chunkId"] not in blocked]

    rows: list[tuple[int, list[str], dict[str, int], dict[str, Any]]] = []
    for chunk in clean:
        score, present, hits = condition_score(chunk.get("text") or "")
        # 至少两个维度的明确信号，或至少两次数值门槛，才进入候选；
        # 单靠“申请”“应当”等泛化措辞的条款不足以稳定构造反事实。
        if len(present) >= 2 or hits["threshold"] >= 2:
            rows.append((score, present, hits, chunk))

    rows.sort(key=lambda row: (-row[0], row[3]["chunkId"]))
    funnel = {
        "totalChunks": len(chunks),
        "parentWithClauseAndMinLength": len(parents),
        "excludedByReportIsolation": len(parents) - len(clean),
        "cleanParentPool": len(clean),
        "conditionCandidates": len(rows),
    }
    return rows, funnel


def render_clause(chunk: dict[str, Any]) -> str:
    sentences = chunk.get("sentences") or []
    lines = [
        "【TargetClause】",
        f"chunkId: {chunk['chunkId']}",
        f"clauseId: {chunk.get('clauseId')}",
        f"chapterTitle: {chunk.get('chapterTitle')}",
        f"hierarchyPath: {chunk.get('hierarchyPath')}",
        f"sourceLocator: {chunk.get('sourceLocator')}",
        f"句子数: {len(sentences)}（supportingSentenceIndices 从 0 开始）",
        "句子：",
    ]
    for index, text in enumerate(sentences):
        lines.append(f"[S{index}] {text}")
    return "\n".join(lines)


def make_task(index: int, system_prompt: str, chunk: dict[str, Any], score: int, signals: list[str]) -> dict[str, Any]:
    user_prompt = (
        "请为下面这条真实条款生成一对最小反事实口语提问。"
        "两题只改一个关键事实变量，并让 polarity 或 expectedOutcome 实质翻转。"
        "所有引用只能来自该条款，禁止连续照抄原文超过 4 个汉字。只输出 JSON。\n\n"
        + render_clause(chunk)
    )
    return {
        "task_id": f"ext-e2-{index:04d}",
        "system_prompt": system_prompt,
        "user_prompt": user_prompt,
        "meta": {
            "targetChunkId": chunk["chunkId"],
            "clauseId": chunk.get("clauseId"),
            "chapterTitle": chunk.get("chapterTitle"),
            "review_status": REVIEW_STATUS,
            "regulation": regulation_of(chunk),
            "sourceLocator": chunk.get("sourceLocator"),
            "sentenceCount": len(chunk.get("sentences") or []),
            "selectionScore": score,
            "selectionSignals": signals,
        },
    }


def write_jsonl(path: Path, rows: list[dict[str, Any]]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("w", encoding="utf-8", newline="\n") as handle:
        for row in rows:
            handle.write(json.dumps(row, ensure_ascii=False, separators=(",", ":")) + "\n")


def main() -> int:
    parser = argparse.ArgumentParser(description="构造 E2 最小反事实成对题输入")
    parser.add_argument("--chunks", type=Path, default=CHUNKS_PATH)
    parser.add_argument("--output", type=Path, default=DEFAULT_OUTPUT)
    parser.add_argument("--manifest", type=Path, default=DEFAULT_MANIFEST)
    parser.add_argument("--count", type=int, default=110)
    args = parser.parse_args()

    chunks = load_chunks(args.chunks)
    system_prompt = read_prompt(PROMPT_PATH)
    rows, funnel = candidate_clauses(chunks)
    if len(rows) < args.count:
        raise SystemExit(f"E2 候选不足：需要 {args.count}，实际 {len(rows)}")

    selected = sorted(rows[: args.count], key=lambda row: row[3]["chunkId"])
    tasks = [
        make_task(index, system_prompt, chunk, score, signals)
        for index, (score, signals, _, chunk) in enumerate(selected, start=1)
    ]
    write_jsonl(args.output, tasks)

    chapter_counts = Counter(
        f"{regulation_of(chunk)} > {chunk.get('chapterTitle') or '（无章节）'}"
        for _, _, _, chunk in selected
    )
    regulation_counts = Counter(regulation_of(chunk) for _, _, _, chunk in selected)
    clause_id_counts = Counter(chunk.get("clauseId") for _, _, _, chunk in selected)
    regulation_clause_counts = Counter(
        f"{regulation_of(chunk)} > {chunk.get('clauseId')}"
        for _, _, _, chunk in selected
    )
    selected_audit = [
        {
            "chunkId": chunk["chunkId"],
            "clauseId": chunk.get("clauseId"),
            "chapterTitle": chunk.get("chapterTitle"),
            "regulation": regulation_of(chunk),
            "selectionScore": score,
            "selectionSignals": signals,
        }
        for score, signals, _, chunk in selected
    ]

    manifest = {
        "generatedAt": "2026-12-04",
        "asset": "E2_MINIMAL_COUNTERFACTUAL_PAIRS",
        "sourceChunks": str(args.chunks),
        "sourceChunksSha256": sha256_file(args.chunks),
        "promptPath": str(PROMPT_PATH),
        "promptFileSha256": sha256_file(PROMPT_PATH),
        "systemPromptSha256": sha256_text(system_prompt),
        "counts": {
            **funnel,
            "requested": args.count,
            "selected": len(tasks),
            "actualTasks": len(tasks),
            "uniqueChunks": len({chunk["chunkId"] for _, _, _, chunk in selected}),
        },
        "selectionRule": (
            "PARENT + clauseId + 正文>=40 字 + 排除报告集交叉；"
            "按条件/阈值/课程/年级/审批/但书信号加权，取最高分 110 条后按 chunkId 升序输出"
        ),
        "chapterDistribution": dict(sorted(chapter_counts.items())),
        "regulationDistribution": dict(sorted(regulation_counts.items())),
        "clauseIdCounts": dict(sorted((str(key), value) for key, value in clause_id_counts.items())),
        "regulationClauseCounts": dict(
            sorted((str(key), value) for key, value in regulation_clause_counts.items())
        ),
        "uniqueRegulationClauses": len(regulation_clause_counts),
        "selectedClauses": selected_audit,
        "output": str(args.output),
        "outputSha256": sha256_file(args.output),
        "outputLines": len(tasks),
        "reviewStatus": REVIEW_STATUS,
    }
    args.manifest.parent.mkdir(parents=True, exist_ok=True)
    args.manifest.write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")

    print(f"[e2] candidates={len(rows)} selected={len(tasks)}")
    print(f"[e2] output={args.output}")
    print(f"[e2] manifest={args.manifest}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
