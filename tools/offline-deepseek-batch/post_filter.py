#!/usr/bin/env python3
"""阶段 2 全量输出的确定性清洗与人工抽检表。

只读取 batch_runner 落盘的 parsed_json 与 summary 的 usage_totals，不改正式评测目录。
四道清洗：
1. chunkId / 整数句子下标存在性硬校验；
2. query 与目标条文的中文 2-gram Jaccard > 0.35 时触发 HIGH_LEXICAL_OVERLAP 硬拒绝，直接移出通过集合；
3. 按 chunkId 或 (chapterTitle, clauseId) 做报告集隔离，禁止仅按 clauseId 误杀；
4. 固定 review_status 并输出至多 20 条单屏抽检清单。
"""

from __future__ import annotations

import argparse
import hashlib
import json
import random
from collections import Counter
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

from stage2_common import (
    CHUNKS_PATH,
    ELECTIVE_REGULATION,
    LOG_DIR,
    OUTPUT_DIR,
    blocked_chunk_ids,
    is_blocked_chunk,
    load_chunks,
    regulation_of,
)

REVIEW_STATUS = "AI_DRAFT_PENDING_HUMAN_REVIEW"
MAX_LEXICAL_OVERLAP = 0.35
STAGE_SPECS = {
    "2A": ("outputs/stage2a_full.jsonl", "logs/stage2a_full_summary.json"),
    "2B": ("outputs/stage2b_full.jsonl", "logs/stage2b_full_summary.json"),
    "2C": ("outputs/stage2c_full.jsonl", "logs/stage2c_full_summary.json"),
}


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    if not path.is_file():
        return ""
    with path.open("rb") as handle:
        for block in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def read_jsonl(path: Path) -> list[dict[str, Any]]:
    if not path.is_file():
        raise SystemExit(f"缺少输出文件：{path}")
    rows: list[dict[str, Any]] = []
    with path.open(encoding="utf-8") as handle:
        for line_number, line in enumerate(handle, start=1):
            if not line.strip():
                continue
            try:
                row = json.loads(line)
            except json.JSONDecodeError:
                row = {"task_id": f"<line-{line_number}>", "parsed_json": None}
            rows.append(row)
    return rows


def chinese_bigrams(text: str) -> set[str]:
    chars = [char for char in text if "\u4e00" <= char <= "\u9fff"]
    return {chars[index] + chars[index + 1] for index in range(len(chars) - 1)}


def jaccard(a: str, b: str) -> float:
    left, right = chinese_bigrams(a), chinese_bigrams(b)
    if not left or not right:
        return 0.0
    return len(left & right) / len(left | right)


class Validator:
    def __init__(self, chunks: list[dict[str, Any]]):
        self.by_chunk = {chunk["chunkId"]: chunk for chunk in chunks}
        self.blocked_ids = blocked_chunk_ids(chunks)
        self.blocked_pairs = {
            (chunk.get("chapterTitle"), chunk.get("clauseId"))
            for chunk in chunks
            if is_blocked_chunk(chunk)
        }

    def _check_ref(
        self,
        chunk_ids: Any,
        indices: Any,
        path: str,
        errors: list[str],
        require_index: bool = True,
    ) -> None:
        if not isinstance(chunk_ids, list) or not chunk_ids:
            errors.append(f"INVALID_REF|{path}|missing chunkIds")
            return
        valid = []
        for chunk_id in chunk_ids:
            chunk = self.by_chunk.get(chunk_id)
            if chunk is None:
                errors.append(f"INVALID_REF|{path}|unknown chunkId={chunk_id}")
            else:
                valid.append(chunk)
        if not valid:
            return
        if indices is None:
            if require_index:
                errors.append(f"INVALID_REF|{path}|missing sentenceIndices")
            return
        if not isinstance(indices, list):
            errors.append(f"INVALID_REF|{path}|sentenceIndices not list")
            return
        if require_index and not indices:
            errors.append(f"INVALID_REF|{path}|empty sentenceIndices")
            return
        for index in indices:
            if not isinstance(index, int) or isinstance(index, bool) or index < 0:
                errors.append(f"INVALID_REF|{path}|non-int index={index!r}")
                continue
            if not any(index < len(chunk.get("sentences") or []) for chunk in valid):
                errors.append(f"INVALID_REF|{path}|index={index} out of range")

    def collect_refs(self, stage: str, payload: dict[str, Any]) -> tuple[list[str], list[str]]:
        """返回 (错误列表, 被引用的 chunkId 列表)。"""
        errors: list[str] = []
        chunk_ids: list[str] = []

        def add(chunk_list: Any, indices: Any, path: str, require_index: bool = True) -> None:
            self._check_ref(chunk_list, indices, path, errors, require_index)
            if isinstance(chunk_list, list):
                chunk_ids.extend(item for item in chunk_list if isinstance(item, str))

        if stage == "2A":
            for index, fact in enumerate(payload.get("semanticFacts") or []):
                add(fact.get("supportingChunkIds"), fact.get("supportingSentenceIndices"),
                    f"semanticFacts[{index}]")
            for index, claim in enumerate(payload.get("forbiddenClaims") or []):
                add(claim.get("relatedChunkIds"), claim.get("relatedSentenceIndices"),
                    f"forbiddenClaims[{index}]", require_index=False)
            for index, evidence in enumerate(payload.get("requiredEvidence") or []):
                add([evidence.get("chunkId")], evidence.get("sentenceIndices"),
                    f"requiredEvidence[{index}]", require_index=False)
        elif stage == "2B":
            part = payload.get("partialNearOodCase") or {}
            turn = payload.get("twoTurnClarificationCard") or {}
            for index, fact in enumerate(part.get("answerableFacts") or []):
                add(fact.get("supportingChunkIds"), fact.get("supportingSentenceIndices"),
                    f"partialNearOodCase.answerableFacts[{index}]")
            for index, claim in enumerate(part.get("forbiddenClaims") or []):
                add(claim.get("relatedChunkIds"), claim.get("relatedSentenceIndices"),
                    f"partialNearOodCase.forbiddenClaims[{index}]", require_index=False)
            add(part.get("supportingChunkIds"), part.get("supportingSentenceIndices"),
                "partialNearOodCase.supporting", require_index=False)
            for index, fact in enumerate(turn.get("turn2RequiredFacts") or []):
                add(fact.get("supportingChunkIds"), fact.get("supportingSentenceIndices"),
                    f"twoTurnClarificationCard.turn2RequiredFacts[{index}]")
            add(turn.get("supportingChunkIds"), turn.get("supportingSentenceIndices"),
                "twoTurnClarificationCard.supporting", require_index=False)
        elif stage == "2C":
            for index, pair in enumerate(payload.get("judgeCalibrationPairs") or []):
                add(pair.get("citedChunkIds"), pair.get("citedSentenceIndices"),
                    f"judgeCalibrationPairs[{index}]")
            add([payload.get("targetChunkId")], None, "targetChunkId", require_index=False)
            add([payload.get("distractorChunkId")], None, "distractorChunkId", require_index=False)
        else:
            errors.append(f"UNKNOWN_STAGE|{stage}")
        return errors, chunk_ids

    def isolation_flag(self, chunk_ids: list[str]) -> str:
        for chunk_id in chunk_ids:
            if chunk_id in self.blocked_ids:
                return "BLOCKED_FOR_REPORT_SET"
            chunk = self.by_chunk.get(chunk_id)
            # 组合键只在同一部选修办法内使用，避免其他规章同名的“第二章/第十三条”被误杀。
            if (chunk and regulation_of(chunk) == ELECTIVE_REGULATION
                    and (chunk.get("chapterTitle"), chunk.get("clauseId")) in self.blocked_pairs):
                return "BLOCKED_FOR_REPORT_SET"
        return "ISOLATION_CLEAR"

    def target_text(self, stage: str, payload: dict[str, Any]) -> str:
        ids: list[str] = []
        if stage == "2A":
            for fact in payload.get("semanticFacts") or []:
                ids.extend(fact.get("supportingChunkIds") or [])
        elif stage == "2B":
            part = payload.get("partialNearOodCase") or {}
            turn = payload.get("twoTurnClarificationCard") or {}
            for fact in (part.get("answerableFacts") or []) + (turn.get("turn2RequiredFacts") or []):
                ids.extend(fact.get("supportingChunkIds") or [])
        elif stage == "2C":
            ids.append(payload.get("targetChunkId"))
        return "\n".join((self.by_chunk[chunk_id].get("text") or "") for chunk_id in ids if chunk_id in self.by_chunk)


def query_of(stage: str, payload: dict[str, Any]) -> str:
    if stage == "2A":
        return str(payload.get("query") or "")
    if stage == "2B":
        part = payload.get("partialNearOodCase") or {}
        turn = payload.get("twoTurnClarificationCard") or {}
        return str(part.get("query") or turn.get("turn1Query") or "")
    if stage == "2C":
        return str(payload.get("hardNegativeQuery") or "")
    return ""


def read_summary(path: Path) -> dict[str, Any] | None:
    if not path.is_file():
        return None
    try:
        return json.loads(path.read_text(encoding="utf-8"))
    except json.JSONDecodeError:
        return None


def build_report(
    *,
    source_chunks: Path,
    stage_rows: dict[str, list[dict[str, Any]]],
    stage_stats: dict[str, dict[str, Any]],
    summaries: dict[str, dict[str, Any] | None],
    samples: list[dict[str, Any]],
) -> str:
    lines: list[str] = [
        "# 阶段 2 清洗与人工抽检报告",
        "",
        f"- 生成时间：{datetime.now(timezone.utc).isoformat().replace('+00:00', 'Z')}",
        f"- 切片来源：`{source_chunks}`（SHA-256 `{sha256(source_chunks)}`）",
        f"- 固定标签：`{REVIEW_STATUS}`",
        "- 说明：本报告只统计 AI 草稿候选，不代表人工复核通过或产品上线质量。",
        "",
        "## 1. 生成批次",
        "",
        "| 阶段 | 输出行 | 成功 | 失败 | Prompt Token | Completion Token | Total Token | 缓存命中 Token | 缓存命中率 |",
        "| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |",
    ]
    for stage in ("2A", "2B", "2C"):
        summary = summaries.get(stage)
        usage = (summary or {}).get("usage_totals") or {}
        prompt_tokens = usage.get("prompt_tokens", 0)
        cache_hits = usage.get("prompt_cache_hit_tokens", 0)
        rate = (cache_hits / prompt_tokens) if prompt_tokens else 0.0
        lines.append(
            f"| {stage} | {len(stage_rows[stage])} | {(summary or {}).get('succeeded_this_run', 'N/A')} | "
            f"{(summary or {}).get('failed_this_run', 'N/A')} | {prompt_tokens} | "
            f"{usage.get('completion_tokens', 0)} | {usage.get('total_tokens', 0)} | "
            f"{cache_hits} | {rate:.2%} |"
        )
    lines += [
        "",
        "## 2. 四道确定性清洗",
        "",
        "| 阶段 | 通过 | 因无效 ID 丢弃 | 解析失败 | 高词面重叠（已硬拒绝） | 触发报告集隔离 | 隔离通过 | 通过率 |",
        "| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: |",
    ]
    total_passed = 0
    total_rows = 0
    for stage in ("2A", "2B", "2C"):
        stats = stage_stats[stage]
        total_passed += stats["passed"]
        total_rows += stats["output_rows"]
        rate = stats["passed"] / stats["output_rows"] if stats["output_rows"] else 0.0
        lines.append(
            f"| {stage} | {stats['passed']} | {stats['dropped_invalid']} | {stats['parse_failed']} | "
            f"{stats['high_overlap']} | {stats['blocked']} | {stats['clear']} | {rate:.2%} |"
        )
    overall = (total_passed / total_rows) if total_rows else 0.0
    lines += [
        "",
        f"**整体通过率：{total_passed}/{total_rows} = {overall:.2%}**",
        "",
        "## 3. 丢弃/硬拒绝原因",
        "",
    ]
    reasons = Counter(
        reason
        for stage in ("2A", "2B", "2C")
        for reason in stage_stats[stage]["drop_reasons"]
    )
    if reasons:
        lines += ["| 原因 | 次数 |", "| --- | ---: |"]
        lines += [f"| `{reason}` | {count} |" for reason, count in reasons.most_common(20)]
    else:
        lines.append("无。")

    lines += [
        "",
        "## 4. 20 条单屏人工抽检清单",
        "",
        "| # | 阶段 | query（截断） | 事实/对子 | 词面 | 隔离 |",
        "| ---: | --- | --- | ---: | --- | --- |",
    ]
    for index, sample in enumerate(samples, start=1):
        query = sample["query"].replace("|", "\\|").replace("\n", " ")
        if len(query) > 56:
            query = query[:56] + "…"
        lines.append(
            f"| {index} | {sample['stage']} | {query} | {sample['fact_count']} | "
            f"{sample['lexicalFlag']} | {sample['isolationFlag']} |"
        )
    lines += [
        "",
        "## 5. 使用边界",
        "",
        "- `BLOCKED_FOR_REPORT_SET` 仅表示该候选与 v2-dev 或 13 个报告候选的条款交叉，不能进入正式报告集；可用于开发或裁判校准。",
        f"- `HIGH_LEXICAL_OVERLAP`（中文 2-gram Jaccard > {MAX_LEXICAL_OVERLAP:.2f}）已触发 ADR-030 硬拒绝，不会进入通过候选集，必须重写去重或舍弃。",
        "- 所有通过清洗的条目仍是 AI 草稿，必须经人工复核后才能进入正式评测资产。",
        "",
    ]
    return "\n".join(lines)


def filter_stage_rows(
    stage: str,
    rows: list[dict[str, Any]],
    validator: Validator,
    max_overlap: float = MAX_LEXICAL_OVERLAP,
) -> tuple[list[dict[str, Any]], dict[str, Any], list[dict[str, Any]]]:
    """对单阶段候选执行四道确定性清洗；词面 Jaccard > 0.35 直接硬拒绝。"""
    stats: dict[str, Any] = {
        "output_rows": len(rows),
        "passed": 0,
        "dropped_invalid": 0,
        "parse_failed": 0,
        "high_overlap": 0,
        "rejected_high_overlap": 0,
        "blocked": 0,
        "clear": 0,
        "drop_reasons": [],
    }
    candidates: list[dict[str, Any]] = []
    rejected_rows: list[dict[str, Any]] = []

    for row in rows:
        payload = row.get("parsed_json")
        if not isinstance(payload, dict):
            stats["parse_failed"] += 1
            stats["drop_reasons"].append("PARSE_FAILED")
            continue
        errors, referenced = validator.collect_refs(stage, payload)
        if errors:
            stats["dropped_invalid"] += 1
            stats["drop_reasons"].extend(errors[:3])
            continue
        query = query_of(stage, payload)
        overlap = jaccard(query, validator.target_text(stage, payload))
        if overlap > max_overlap:
            # ADR-030 S04/六条防假绿：词面 2-gram Jaccard > 0.35 视作疑似照抄泄漏，硬拒绝出候选集。
            stats["high_overlap"] += 1
            stats["rejected_high_overlap"] += 1
            stats["drop_reasons"].append("HIGH_LEXICAL_OVERLAP")
            rejected_rows.append({
                "candidateId": f"{stage}-{row.get('task_id')}",
                "stage": stage,
                "sourceTaskId": row.get("task_id"),
                "reason": "HIGH_LEXICAL_OVERLAP",
                "lexicalFlag": "HIGH_LEXICAL_OVERLAP",
                "lexicalOverlap": round(overlap, 4),
                "targetChunkIds": sorted(set(referenced)),
                "query": query,
            })
            continue
        isolation_flag = validator.isolation_flag(referenced)
        candidates.append({
            "candidateId": f"{stage}-{row.get('task_id')}",
            "stage": stage,
            "sourceTaskId": row.get("task_id"),
            "review_status": REVIEW_STATUS,
            "lexicalFlag": "LOW_OVERLAP",
            "lexicalOverlap": round(overlap, 4),
            "isolationFlag": isolation_flag,
            "targetChunkIds": sorted(set(referenced)),
            "query": query,
            "meta": row.get("meta"),
            "payload": payload,
        })
        stats["passed"] += 1
        stats["blocked"] += 1 if isolation_flag == "BLOCKED_FOR_REPORT_SET" else 0
        stats["clear"] += 1 if isolation_flag == "ISOLATION_CLEAR" else 0

    return candidates, stats, rejected_rows


def main() -> int:
    parser = argparse.ArgumentParser(description="阶段 2 输出确定性清洗")
    parser.add_argument("--chunks", type=Path, default=CHUNKS_PATH)
    parser.add_argument("--output", type=Path, default=OUTPUT_DIR / "stage2_filtered_candidates.jsonl")
    parser.add_argument("--report", type=Path, default=OUTPUT_DIR / "stage2_filter_report.md")
    parser.add_argument("--rejected", type=Path, default=None, help="可选：写入高词面重叠硬拒绝记录 JSONL")
    parser.add_argument("--stage2a", type=Path, default=OUTPUT_DIR / "stage2a_full.jsonl")
    parser.add_argument("--stage2b", type=Path, default=OUTPUT_DIR / "stage2b_full.jsonl")
    parser.add_argument("--stage2c", type=Path, default=OUTPUT_DIR / "stage2c_full.jsonl")
    parser.add_argument("--summary-2a", type=Path, default=LOG_DIR / "stage2a_full_summary.json")
    parser.add_argument("--summary-2b", type=Path, default=LOG_DIR / "stage2b_full_summary.json")
    parser.add_argument("--summary-2c", type=Path, default=LOG_DIR / "stage2c_full_summary.json")
    parser.add_argument("--seed", type=int, default=20261204)
    args = parser.parse_args()

    chunks = load_chunks(args.chunks)
    validator = Validator(chunks)
    paths = {"2A": args.stage2a, "2B": args.stage2b, "2C": args.stage2c}
    summaries = {
        "2A": read_summary(args.summary_2a),
        "2B": read_summary(args.summary_2b),
        "2C": read_summary(args.summary_2c),
    }

    stage_rows: dict[str, list[dict[str, Any]]] = {}
    stage_stats: dict[str, dict[str, Any]] = {}
    candidates: list[dict[str, Any]] = []
    rejected_rows: list[dict[str, Any]] = []

    for stage, path in paths.items():
        rows = read_jsonl(path)
        stage_rows[stage] = rows
        stage_candidates, stats, stage_rejected = filter_stage_rows(stage, rows, validator)
        candidates.extend(stage_candidates)
        rejected_rows.extend(stage_rejected)
        stage_stats[stage] = stats

    args.output.parent.mkdir(parents=True, exist_ok=True)
    with args.output.open("w", encoding="utf-8", newline="\n") as handle:
        for candidate in candidates:
            handle.write(json.dumps(candidate, ensure_ascii=False, separators=(",", ":")) + "\n")

    if args.rejected is not None:
        args.rejected.parent.mkdir(parents=True, exist_ok=True)
        with args.rejected.open("w", encoding="utf-8", newline="\n") as handle:
            for item in rejected_rows:
                handle.write(json.dumps(item, ensure_ascii=False, separators=(",", ":")) + "\n")

    random.seed(args.seed)
    sample_pool = []
    for candidate in candidates:
        payload = candidate["payload"]
        if candidate["stage"] == "2A":
            fact_count = len(payload.get("semanticFacts") or [])
        elif candidate["stage"] == "2B":
            part = payload.get("partialNearOodCase") or {}
            turn = payload.get("twoTurnClarificationCard") or {}
            fact_count = len(part.get("answerableFacts") or []) + len(turn.get("turn2RequiredFacts") or [])
        else:
            fact_count = len(payload.get("judgeCalibrationPairs") or [])
        sample_pool.append({
            "stage": candidate["stage"],
            "query": candidate["query"],
            "fact_count": fact_count,
            "lexicalFlag": candidate["lexicalFlag"],
            "isolationFlag": candidate["isolationFlag"],
        })
    if len(sample_pool) <= 20:
        samples = sample_pool
    else:
        # 分层抽检：每阶段尽量均匀，且不重复。
        by_stage = {stage: [item for item in sample_pool if item["stage"] == stage] for stage in ("2A", "2B", "2C")}
        per_stage = {"2A": 7, "2B": 6, "2C": 7}
        samples = []
        for stage, count in per_stage.items():
            pool = by_stage[stage]
            if len(pool) <= count:
                samples.extend(pool)
            else:
                step = max(1, len(pool) // count)
                samples.extend(pool[::step][:count])
        samples = samples[:20]

    report = build_report(
        source_chunks=args.chunks,
        stage_rows=stage_rows,
        stage_stats=stage_stats,
        summaries=summaries,
        samples=samples,
    )
    args.report.parent.mkdir(parents=True, exist_ok=True)
    args.report.write_text(report + "\n", encoding="utf-8")

    summary_payload: dict[str, Any] = {
        "output": str(args.output),
        "report": str(args.report),
        "stats": {stage: {key: stage_stats[stage][key] for key in (
            "output_rows", "passed", "dropped_invalid", "parse_failed",
            "high_overlap", "rejected_high_overlap", "blocked", "clear"
        )} for stage in ("2A", "2B", "2C")},
    }
    if args.rejected is not None:
        summary_payload["rejected"] = str(args.rejected)
    print(json.dumps(summary_payload, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
