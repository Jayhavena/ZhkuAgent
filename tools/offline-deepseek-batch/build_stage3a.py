#!/usr/bin/env python3
"""构造阶段 3A：存量已发布回答的“假绿灯”条款蕴含重判输入。

只读取评测证据与 2025 手册切片，不调用模型、不写数据库。审计对象是证据文件里
已经落盘的真实模型 claims_summary；引用原文必须能按文本回溯到 chunks_2025.jsonl。
缺少回答正文、缺少引用摘录或引用原文不在手册切片中的条目一律 excluded，不伪造
chunkId、句子下标或原文。
"""

from __future__ import annotations

import argparse
import hashlib
import json
import re
from collections import Counter
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

ROOT = Path(__file__).resolve().parents[2]
ARTIFACT_DIR = ROOT / "artifacts" / "deepseek-batch-20261204"
DEFAULT_CHUNKS = ARTIFACT_DIR / "inputs" / "chunks_2025.jsonl"
DEFAULT_OUTPUT = ARTIFACT_DIR / "inputs" / "stage3a_audit.jsonl"
DEFAULT_MANIFEST = ARTIFACT_DIR / "logs" / "stage3a_manifest.json"
PROMPT_PATH = Path(__file__).resolve().parent / "prompts" / "judge_claim_entailment.txt"

PR03_DIR = ROOT / "docs" / "engineering-ledger" / "evidence" / "pr03-online-eval"
PR03_CASES = PR03_DIR / "cases.json"
PR03_GOLDEN = PR03_DIR / "golden_set.json"
PR04_CASES = (
    ROOT / "docs" / "engineering-ledger" / "evidence"
    / "pr04-full-handbook-stress" / "cases.json"
)

M2_REPORT = ROOT / "docs" / "agent" / "eval" / "m2-minimal-20261114" / "execution-4ae70a" / "report.json"
M3_REPORT = ROOT / "docs" / "agent" / "eval" / "m3-minimal-20261114" / "execution-20261116" / "report.json"
M3_RETEST_REPORT = ROOT / "docs" / "agent" / "eval" / "m3-retest-20261117" / "report.json"
EVAL_REPORTS = {
    "m2-minimal-20261114": M2_REPORT,
    "m3-minimal-20261114": M3_REPORT,
    "m3-retest-20261117": M3_RETEST_REPORT,
}

# 与阶段 2 保持同一风格：句子 ID 的下标窗口由真实 sentences 数组决定。
SOURCE_LABEL = "stage3a"


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for block in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def read_json(path: Path) -> Any:
    return json.loads(path.read_text(encoding="utf-8"))


def normalize_for_match(text: str) -> str:
    """去掉空白后再匹配；引用摘录与切片原文可能只在换行/空格上不同。"""
    return re.sub(r"\s+", "", text or "")


def load_chunks(path: Path) -> list[dict[str, Any]]:
    rows: list[dict[str, Any]] = []
    with path.open(encoding="utf-8") as handle:
        for line in handle:
            if line.strip():
                rows.append(json.loads(line))
    if not rows:
        raise SystemExit(f"切片文件为空：{path}")
    return rows


def sentence_span(chunk: dict[str, Any], quote: str) -> list[int]:
    """把引用摘录映射到 chunk 内被覆盖的整数句子下标。"""
    normalized_quote = normalize_for_match(quote)
    start = normalize_for_match(chunk.get("text") or "").find(normalized_quote)
    if start < 0:
        raise ValueError(f"引用不在切片中：{chunk.get('chunkId')}")
    end = start + len(normalized_quote)
    offset = 0
    indices: list[int] = []
    for index, sentence in enumerate(chunk.get("sentences") or []):
        length = len(normalize_for_match(sentence))
        if offset < end and offset + length > start:
            indices.append(index)
        offset += length
    return indices


def build_chunk_index(chunks: list[dict[str, Any]]):
    exact: dict[str, list[dict[str, Any]]] = {}
    for chunk in chunks:
        exact.setdefault(normalize_for_match(chunk.get("text") or ""), []).append(chunk)
    return chunks, exact


def resolve_quote(
    quote: str,
    chunks: list[dict[str, Any]],
    exact: dict[str, list[dict[str, Any]]],
) -> tuple[dict[str, Any] | None, str]:
    """按文本回溯真实切片；同文父子切片优先 PARENT，多个不同父切片则判歧义。"""
    normalized = normalize_for_match(quote)
    if not normalized:
        return None, "EMPTY_QUOTE"
    candidates = list(exact.get(normalized) or [])
    if not candidates:
        candidates = [
            chunk for chunk in chunks
            if normalized in normalize_for_match(chunk.get("text") or "")
        ]
    if not candidates:
        return None, "NOT_FOUND_IN_CHUNKS_2025"
    unique = {chunk["chunkId"]: chunk for chunk in candidates}
    if len(unique) == 1:
        return next(iter(unique.values())), "UNIQUE"
    parents = [chunk for chunk in unique.values() if chunk.get("chunkRole") == "PARENT"]
    if len(parents) == 1:
        return parents[0], "PARENT_PREFERRED_OVER_CHILD"
    return None, "AMBIGUOUS_CHUNK_MATCH"


def render_chunk_block(chunk: dict[str, Any], position: int) -> str:
    sentences = chunk.get("sentences") or []
    lines = [
        f"【引用条款 {position}】",
        f"chunkId: {chunk['chunkId']}",
        f"clauseId: {chunk.get('clauseId')}",
        f"chunkRole: {chunk.get('chunkRole')}",
        f"handbookVersion: {chunk.get('handbookVersion')}",
        f"hierarchyPath: {chunk.get('hierarchyPath')}",
        f"sourceLocator: {chunk.get('sourceLocator')}",
        f"句子数: {len(sentences)}（句子下标从 0 开始）",
        "句子：",
    ]
    for index, sentence in enumerate(sentences):
        lines.append(f"[S{index}] {sentence}")
    return "\n".join(lines)


def render_user_prompt(case: dict[str, Any], citations: list[dict[str, Any]]) -> str:
    draft = (case.get("claims_summary") or "").strip()
    clarification = case.get("clarification_reply")
    blocks: list[str] = []
    seen: set[str] = set()
    position = 0
    for citation in citations:
        if citation["chunkId"] in seen:
            continue
        seen.add(citation["chunkId"])
        position += 1
        blocks.append(render_chunk_block(citation["chunk"], position))

    citation_lines: list[str] = []
    for citation in citations:
        citation_lines.append(
            f"- quoteId: {citation['quoteId']}; chunkId: {citation['chunkId']}; "
            f"coveredSentenceIndices: {citation['sentenceIndices']}\n"
            f"  引用摘录: {citation['quote']}"
        )

    return (
        "请审计下面这条真实模型回答草稿。只依据给出的真实条款原文判断，"
        "不得使用外部知识、常识或对学校规定的记忆。\n\n"
        "【A. 待审计草稿】\n"
        f"caseId: {case['id']}\n"
        f"category: {case.get('category')}\n"
        f"用户问题: {case.get('initial_question')}\n"
        f"用户澄清补充: {clarification if clarification is not None else '（无）'}\n"
        "草稿内容（真实模型回答的 Claims 摘要）：\n"
        f"{draft}\n\n"
        "【B. 草稿声称引用的真实条款原文】\n"
        + "\n\n".join(blocks)
        + "\n\n【C. 引用摘录锚点】\n"
        + "\n".join(citation_lines)
        + "\n\n只输出 JSON。"
    )


def make_task(case: dict[str, Any], citations: list[dict[str, Any]], prompt: str,
              available_denominator: int, scanned_samples: int) -> dict[str, Any]:
    chunk_ids = []
    for citation in citations:
        if citation["chunkId"] not in chunk_ids:
            chunk_ids.append(citation["chunkId"])
    return {
        "task_id": f"stage3a-{case['id'].lower()}",
        "system_prompt": prompt,
        "user_prompt": render_user_prompt(case, citations),
        "meta": {
            "stage": "3A",
            "sourcePath": str(PR04_CASES.relative_to(ROOT)).replace("\\", "/"),
            "sourceType": "PR04_FULL_HANDBOOK_STRESS_CASES",
            "caseId": case["id"],
            "category": case.get("category"),
            "initialQuestion": case.get("initial_question"),
            "clarificationReply": case.get("clarification_reply"),
            "answerSource": case.get("answer_source"),
            "draftField": "claims_summary",
            "citationField": "evidence_quotes",
            "availableDenominator": available_denominator,
            "scannedSamples": scanned_samples,
            "chunkIds": chunk_ids,
            "citationIds": [citation["quoteId"] for citation in citations],
            "sentenceCounts": {
                citation["chunkId"]: len(citation["chunk"].get("sentences") or [])
                for citation in citations
            },
            "chunksPath": str(DEFAULT_CHUNKS.relative_to(ROOT)).replace("\\", "/"),
        },
    }


def write_jsonl(path: Path, rows: list[dict[str, Any]]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("w", encoding="utf-8", newline="\n") as handle:
        for row in rows:
            handle.write(json.dumps(row, ensure_ascii=False, separators=(",", ":")) + "\n")


def main() -> int:
    parser = argparse.ArgumentParser(description="构造阶段 3A 存量回答蕴含重判输入")
    parser.add_argument("--chunks", type=Path, default=DEFAULT_CHUNKS)
    parser.add_argument("--output", type=Path, default=DEFAULT_OUTPUT)
    parser.add_argument("--manifest", type=Path, default=DEFAULT_MANIFEST)
    args = parser.parse_args()

    prompt = PROMPT_PATH.read_text(encoding="utf-8").strip()
    if not prompt:
        raise SystemExit(f"空 Prompt：{PROMPT_PATH}")
    chunks = load_chunks(args.chunks)
    chunks, exact = build_chunk_index(chunks)

    pr03 = read_json(PR03_CASES)
    pr03_golden = read_json(PR03_GOLDEN)
    pr04 = read_json(PR04_CASES)
    pr03_cases = pr03.get("cases") or []
    pr04_cases = pr04.get("cases") or []
    pr03_golden_ids = {case.get("id") for case in pr03_golden.get("cases") or []}
    if len(pr03_golden_ids) != len(pr03_cases):
        raise SystemExit("PR03 golden_set 与 cases 数量不一致，停止构造以避免分母漂移")

    excluded: list[dict[str, Any]] = []
    tasks: list[dict[str, Any]] = []
    citations_by_case: dict[str, list[dict[str, Any]]] = {}

    # PR03 只导出了 claims_summary，没有回答引用的 chunkId/quote；不能用 expected_clauses
    # 反推模型实际引用，否则会把“审计证据缺失”误判成“引用错误”。
    for case in pr03_cases:
        has_claim = bool((case.get("claims_summary") or "").strip())
        reason = "CITATION_QUOTE_NOT_EXPORTED" if has_claim else "NO_ANSWER_BODY"
        excluded.append({
            "sourcePath": str(PR03_CASES.relative_to(ROOT)).replace("\\", "/"),
            "sourceType": "PR03_ONLINE_EVAL_CASES",
            "caseId": case.get("id"),
            "reason": reason,
            "detail": (
                "cases.json 只保存 claims_summary，未导出 chunkId/evidence_quotes；"
                "golden_set 的 expected_clauses 不是模型实际引用，不能替代审计锚点。"
                if has_claim else "该条为越界拒答样本，claim 为空，没有可审计的模型回答正文。"
            ),
        })

    # PR04 的 evidence_quotes 是真实引用摘录；必须逐条回溯到 2025 手册切片。
    for case in pr04_cases:
        claims = (case.get("claims_summary") or "").strip()
        quotes = case.get("evidence_quotes") or []
        if not claims:
            excluded.append({
                "sourcePath": str(PR04_CASES.relative_to(ROOT)).replace("\\", "/"),
                "sourceType": "PR04_FULL_HANDBOOK_STRESS_CASES",
                "caseId": case.get("id"),
                "reason": "NO_ANSWER_BODY",
                "detail": (
                    "claims_summary 为空；即使存在 evidence_quotes 也没有可审计的回答主张。"
                    if quotes else "claims_summary 与 evidence_quotes 均为空，回答正文未落盘。"
                ),
            })
            continue
        if not quotes:
            excluded.append({
                "sourcePath": str(PR04_CASES.relative_to(ROOT)).replace("\\", "/"),
                "sourceType": "PR04_FULL_HANDBOOK_STRESS_CASES",
                "caseId": case.get("id"),
                "reason": "CITATION_QUOTE_NOT_EXPORTED",
                "detail": "有 claims_summary 但没有 evidence_quotes，无法确认引用原文。",
            })
            continue

        citations: list[dict[str, Any]] = []
        unresolved: list[dict[str, str]] = []
        for quote in quotes:
            chunk, resolution = resolve_quote(quote.get("quote") or "", chunks, exact)
            if chunk is None:
                unresolved.append({
                    "quoteId": str(quote.get("id")),
                    "resolution": resolution,
                    "quote": (quote.get("quote") or "")[:120],
                })
                continue
            citations.append({
                "quoteId": quote.get("id"),
                "quote": quote.get("quote"),
                "chunk": chunk,
                "chunkId": chunk["chunkId"],
                "sentenceIndices": sentence_span(chunk, quote.get("quote") or ""),
                "resolution": resolution,
            })
        if unresolved:
            excluded.append({
                "sourcePath": str(PR04_CASES.relative_to(ROOT)).replace("\\", "/"),
                "sourceType": "PR04_FULL_HANDBOOK_STRESS_CASES",
                "caseId": case.get("id"),
                "reason": "CITATION_ORIGINAL_NOT_IN_CHUNKS_2025",
                "detail": "以下引用摘录无法在 chunks_2025.jsonl 中唯一回溯；不伪造替代原文。",
                "unresolvedQuotes": unresolved,
            })
            continue
        citations_by_case[case["id"]] = citations

    # M2/M3 报告只保存状态与判定，未保存模型回答正文或引用摘录；解析报告仅用于分母统计。
    for source_name, report_path in EVAL_REPORTS.items():
        report = read_json(report_path)
        results = report.get("results") or []
        for result in results:
            case_id = result.get("caseId")
            resolved = result.get("actualTaskStatus") == "RESOLVED"
            excluded.append({
                "sourcePath": str(report_path.relative_to(ROOT)).replace("\\", "/"),
                "sourceType": "AGENT_EVAL_REPORT",
                "caseId": f"{source_name}:{case_id}",
                "reason": "ANSWER_BODY_NOT_EXPORTED" if resolved else "NO_ANSWER_BODY",
                "detail": (
                    "报告只记录 RESOLVED/SUCCEEDED，原始回答正文与引用摘录保存在私有归档，"
                    "仓库内无 chunkId/quote 可审计。"
                    if resolved else "报告只记录状态/判定，没有可审计的模型回答正文。"
                ),
            })

    # 只为具有 claim + 全部引用摘录均可回溯到 2025 切片的样本生成任务。
    auditable_cases = [
        case for case in pr04_cases if case.get("id") in citations_by_case
    ]
    available_denominator = len(auditable_cases)
    scanned_samples = len(pr03_cases) + len(pr04_cases) + sum(
        len(read_json(path).get("results") or []) for path in EVAL_REPORTS.values()
    )
    for case in auditable_cases:
        tasks.append(make_task(
            case,
            citations_by_case[case["id"]],
            prompt,
            available_denominator,
            scanned_samples,
        ))

    if not tasks:
        raise SystemExit("没有可审计样本，停止写输入文件")

    write_jsonl(args.output, tasks)
    output_sha = sha256(args.output)

    reason_counts = Counter(item["reason"] for item in excluded)
    source_counts: dict[str, dict[str, int]] = {}
    pr03_by_id = {case.get("id"): case for case in pr03_cases}
    for case in pr03_cases:
        source_counts.setdefault("PR03_ONLINE_EVAL_CASES", {
            "scannedSamples": 0, "samplesWithAnswer": 0, "auditableSamples": 0,
        })
        source_counts["PR03_ONLINE_EVAL_CASES"]["scannedSamples"] += 1
        if (pr03_by_id[case.get("id")].get("claims_summary") or "").strip():
            source_counts["PR03_ONLINE_EVAL_CASES"]["samplesWithAnswer"] += 1
    source_counts["PR04_FULL_HANDBOOK_STRESS_CASES"] = {
        "scannedSamples": len(pr04_cases),
        "samplesWithAnswer": sum(1 for case in pr04_cases if (case.get("claims_summary") or "").strip()),
        "auditableSamples": available_denominator,
    }
    for source_name, report_path in EVAL_REPORTS.items():
        report = read_json(report_path)
        results = report.get("results") or []
        source_counts[f"AGENT_EVAL_REPORT:{source_name}"] = {
            "scannedSamples": len(results),
            "samplesWithAnswer": sum(
                1 for item in results if item.get("actualTaskStatus") == "RESOLVED"
            ),
            "auditableSamples": 0,
        }

    manifest = {
        "generatedAt": datetime.now(timezone.utc).isoformat().replace("+00:00", "Z"),
        "stage": "3A",
        "purpose": "存量已发布回答的假绿灯条款蕴含重判输入；不调用模型、不写数据库。",
        "promptPath": str(PROMPT_PATH.relative_to(ROOT)).replace("\\", "/"),
        "promptSha256": sha256(PROMPT_PATH),
        "chunksPath": str(args.chunks.relative_to(ROOT)).replace("\\", "/")
        if args.chunks.is_relative_to(ROOT) else str(args.chunks),
        "chunksSha256": sha256(args.chunks),
        "outputPath": str(args.output.relative_to(ROOT)).replace("\\", "/")
        if args.output.is_relative_to(ROOT) else str(args.output),
        "outputSha256": output_sha,
        "outputLines": len(tasks),
        "scannedFiles": [
            str(PR03_CASES.relative_to(ROOT)).replace("\\", "/"),
            str(PR03_GOLDEN.relative_to(ROOT)).replace("\\", "/"),
            str(PR04_CASES.relative_to(ROOT)).replace("\\", "/"),
            *[str(path.relative_to(ROOT)).replace("\\", "/") for path in EVAL_REPORTS.values()],
            str(args.chunks.relative_to(ROOT)).replace("\\", "/")
            if args.chunks.is_relative_to(ROOT) else str(args.chunks),
            str(PROMPT_PATH.relative_to(ROOT)).replace("\\", "/"),
        ],
        "scannedSources": source_counts,
        "scannedSamples": scanned_samples,
        "samplesWithAnswer": sum(
            item["samplesWithAnswer"] for item in source_counts.values()
        ),
        "machineReadableAnswerSamples": sum(
            1 for case in pr03_cases if (case.get("claims_summary") or "").strip()
        ) + sum(
            1 for case in pr04_cases if (case.get("claims_summary") or "").strip()
        ),
        "auditableSamples": available_denominator,
        "availableDenominator": available_denominator,
        "excludedSamples": len(excluded),
        "excludedReasonCounts": dict(sorted(reason_counts.items())),
        "excluded": excluded,
        "auditableTaskIds": [task["task_id"] for task in tasks],
        "boundary": (
            "PR03/M2/M3 未导出可机器审计的回答正文或引用摘录，已排除；"
            "PR04 的 cohort 补充条款不在 chunks_2025.jsonl，无法回溯原文，已排除。"
            "本文件不代表重判结论，重判必须由真实模型调用产生。"
        ),
    }
    args.manifest.parent.mkdir(parents=True, exist_ok=True)
    args.manifest.write_text(
        json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )
    print(json.dumps({
        "scannedSamples": scanned_samples,
        "samplesWithAnswer": manifest["samplesWithAnswer"],
        "auditableSamples": available_denominator,
        "excludedSamples": len(excluded),
        "excludedReasonCounts": manifest["excludedReasonCounts"],
    }, ensure_ascii=False))
    print(f"{args.output} -> {len(tasks)} tasks")
    print(f"{args.manifest} -> manifest")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
