#!/usr/bin/env python3
"""阶段 4 分片合并与硬校验。

4A 合并 8 个条款元数据分片，要求恰好覆盖 1,281 条 2025 手册切片；4B 合并 6 个
离线检索 query 分片，并用中文 2-gram Jaccard 暴露 query 与原文的词面泄漏。
脚本只读分片，只写合并输出与中文摘要，不触碰正式评测目录、数据库或索引。
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import sys
from collections import Counter
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Iterable

ROOT = Path(__file__).resolve().parents[2]
BATCH_DIR = ROOT / "artifacts" / "deepseek-batch-20261204"
EXPECTED_4A_COUNT = 1281
MIN_4B_TEXT_LENGTH = 40
JACCARD_THRESHOLD = 0.35
REVIEW_STATUS = "AI_DRAFT_PENDING_HUMAN_REVIEW"

TARGET_SPECS = {
    "4a": {
        "label": "4A",
        "shard_count": 8,
        "shard_template": "stage4a_shard_{index:02d}.jsonl",
        "output_name": "handbook_2025_clause_metadata.jsonl",
        "report_name": "stage4a_summary.md",
    },
    "4b": {
        "label": "4B",
        "shard_count": 6,
        "shard_template": "stage4b_shard_{index:02d}.jsonl",
        "output_name": "offline_retrieval_queries_2025.jsonl",
        "report_name": "stage4b_summary.md",
    },
}

# 模型输出可能直接落在顶层，也可能包在 metadata/result 等常见容器里；
# 只在有限层深内查找，避免误把业务数组里的同名字段当成顶层字段。
CONTAINER_KEYS = ("metadata", "clauseMetadata", "result", "data")
WRAPPER_KEYS = {
    "task_id", "meta", "content", "parsed_json", "model", "system_fingerprint",
    "usage", "latency_ms", "finish_reason", "review_status", "completed_at",
    "parse_error",
}
MISSING = object()


def utc_now() -> str:
    return datetime.now(timezone.utc).isoformat(timespec="seconds").replace("+00:00", "Z")


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for block in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def write_jsonl_atomic(path: Path, rows: Iterable[dict[str, Any]]) -> dict[str, Any]:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_name(path.name + ".tmp")
    with tmp.open("w", encoding="utf-8", newline="\n") as handle:
        for row in rows:
            handle.write(json.dumps(row, ensure_ascii=False, separators=(",", ":")) + "\n")
    os.replace(tmp, path)
    with path.open(encoding="utf-8") as handle:
        line_count = sum(1 for _ in handle)
    return {
        "path": str(path),
        "bytes": path.stat().st_size,
        "lines": line_count,
        "sha256": sha256_file(path),
    }


def load_chunks(path: Path) -> tuple[list[dict[str, Any]], dict[str, int]]:
    """读取并校验切片清单，chunkId 是后续所有硬校验的唯一锚点。"""
    if not path.is_file():
        raise SystemExit(f"缺少切片文件：{path}")
    chunks: list[dict[str, Any]] = []
    order: dict[str, int] = {}
    errors: list[str] = []
    with path.open(encoding="utf-8") as handle:
        for line_number, line in enumerate(handle, start=1):
            if not line.strip():
                continue
            try:
                row = json.loads(line)
            except json.JSONDecodeError as exc:
                errors.append(f"chunks 第 {line_number} 行 JSON 解析失败：{exc.msg}")
                continue
            if not isinstance(row, dict):
                errors.append(f"chunks 第 {line_number} 行不是对象")
                continue
            chunk_id = row.get("chunkId")
            if not isinstance(chunk_id, str) or not chunk_id.strip():
                errors.append(f"chunks 第 {line_number} 行缺少 chunkId")
                continue
            chunk_id = chunk_id.strip()
            if chunk_id in order:
                errors.append(f"chunks 存在重复 chunkId：{chunk_id}")
                continue
            order[chunk_id] = len(chunks)
            chunks.append(row)
    if errors:
        raise SystemExit("切片清单不可用：\n- " + "\n- ".join(errors[:20]))
    if not chunks:
        raise SystemExit(f"切片清单为空：{path}")
    return chunks, order


def iter_containers(payload: dict[str, Any], max_depth: int = 3) -> Iterable[dict[str, Any]]:
    queue: list[tuple[dict[str, Any], int]] = [(payload, 0)]
    seen: set[int] = set()
    while queue:
        current, depth = queue.pop(0)
        if not isinstance(current, dict):
            continue
        marker = id(current)
        if marker in seen:
            continue
        seen.add(marker)
        yield current
        if depth >= max_depth:
            continue
        for key in CONTAINER_KEYS:
            child = current.get(key)
            if isinstance(child, dict):
                queue.append((child, depth + 1))


def find_value(payload: dict[str, Any], keys: tuple[str, ...]) -> Any:
    for container in iter_containers(payload):
        for key in keys:
            if key in container:
                return container[key]
    return MISSING


def _single_chunk_id(container: dict[str, Any]) -> str | None:
    for key in ("chunkId", "chunk_id", "targetChunkId"):
        value = container.get(key)
        if isinstance(value, str) and value.strip():
            return value.strip()
    # 阶段 2 的 meta 使用 targetChunkIds；阶段 4 单条任务也应只有一个目标。
    for key in ("targetChunkIds", "chunkIds"):
        value = container.get(key)
        if (isinstance(value, list) and len(value) == 1
                and isinstance(value[0], str) and value[0].strip()):
            return value[0].strip()
    return None


def resolve_chunk_id(
    payload: dict[str, Any],
    record: dict[str, Any],
    from_wrapper: bool,
) -> tuple[str | None, str | None]:
    """解析 chunkId，并确认模型回填值与任务 meta 没有错位。

    只校验“ID 在切片清单里”不够：两条记录互换 chunkId 时仍可能通过覆盖率和
    去重检查，却把元数据挂到错误条款上，因此 batch_runner 包装记录必须比对 meta。
    """
    payload_id: str | None = None
    for container in iter_containers(payload):
        payload_id = _single_chunk_id(container)
        if payload_id:
            break
    meta_id = None
    meta = record.get("meta")
    if isinstance(meta, dict):
        meta_id = _single_chunk_id(meta)
    if from_wrapper and payload_id and meta_id and payload_id != meta_id:
        return payload_id, f"CHUNK_ID_MISMATCH: payload={payload_id} meta={meta_id}"
    return payload_id or meta_id, None


def extract_payload(record: Any) -> tuple[dict[str, Any] | None, bool, str | None]:
    """兼容 batch_runner 原始记录、已解析记录和直接落盘的 payload。"""
    if not isinstance(record, dict):
        return None, False, "SHARD_LINE_NOT_OBJECT"
    if "parsed_json" in record:
        parsed = record["parsed_json"]
        if isinstance(parsed, dict):
            return parsed, True, None
        if parsed is not None:
            return None, True, "PARSED_JSON_NOT_OBJECT"
        # parsed_json=None 通常表示模型输出不是合法 JSON，继续尝试 content。
    if "content" in record:
        content = record["content"]
        if isinstance(content, dict):
            return content, True, None
        if not isinstance(content, str):
            return None, True, "CONTENT_NOT_STRING_OR_OBJECT"
        if not content.strip():
            return None, True, "EMPTY_CONTENT"
        try:
            payload = json.loads(content)
        except json.JSONDecodeError as exc:
            return None, True, f"CONTENT_JSON_ERROR: {exc.msg}"
        if not isinstance(payload, dict):
            return None, True, "CONTENT_JSON_NOT_OBJECT"
        return payload, True, None
    return record, False, None


def read_shards(shard_dir: Path, spec: dict[str, Any]) -> dict[str, Any]:
    expected: list[str] = []
    present: list[str] = []
    missing: list[str] = []
    records: list[dict[str, Any]] = []
    parse_errors: list[dict[str, Any]] = []
    shard_stats: dict[str, dict[str, int]] = {}
    blank_lines = 0

    for index in range(1, spec["shard_count"] + 1):
        name = spec["shard_template"].format(index=index)
        expected.append(name)
        path = shard_dir / name
        if not path.is_file():
            missing.append(name)
            shard_stats[name] = {"lines": 0, "records": 0, "parse_errors": 0, "exists": 0}
            continue
        present.append(name)
        stats = {"lines": 0, "records": 0, "parse_errors": 0, "exists": 1}
        with path.open(encoding="utf-8") as handle:
            for line_number, line in enumerate(handle, start=1):
                stats["lines"] += 1
                if not line.strip():
                    blank_lines += 1
                    continue
                try:
                    record = json.loads(line)
                except json.JSONDecodeError as exc:
                    stats["parse_errors"] += 1
                    parse_errors.append({
                        "shard": name,
                        "line": line_number,
                        "error": f"JSON_DECODE_ERROR: {exc.msg}",
                    })
                    continue
                payload, from_wrapper, error = extract_payload(record)
                if error or payload is None:
                    stats["parse_errors"] += 1
                    parse_errors.append({
                        "shard": name,
                        "line": line_number,
                        "error": error or "PAYLOAD_UNAVAILABLE",
                    })
                    continue
                stats["records"] += 1
                records.append({
                    "shard": name,
                    "line": line_number,
                    "record": record,
                    "payload": payload,
                    "from_wrapper": from_wrapper,
                })
        shard_stats[name] = stats

    return {
        "expected": expected,
        "present": present,
        "missing": missing,
        "records": records,
        "parse_errors": parse_errors,
        "shard_stats": shard_stats,
        "blank_lines": blank_lines,
    }


def chinese_bigrams(text: str) -> set[str]:
    chars = [char for char in text if "\u4e00" <= char <= "\u9fff"]
    return {chars[index] + chars[index + 1] for index in range(len(chars) - 1)}


def jaccard(a: str, b: str) -> float:
    left, right = chinese_bigrams(a), chinese_bigrams(b)
    if not left or not right:
        return 0.0
    return len(left & right) / len(left | right)


def percentile(values: list[float], fraction: float) -> float:
    if not values:
        return 0.0
    ordered = sorted(values)
    if len(ordered) == 1:
        return ordered[0]
    rank = (len(ordered) - 1) * fraction
    lower = int(rank)
    upper = min(lower + 1, len(ordered) - 1)
    if lower == upper:
        return ordered[lower]
    return ordered[lower] + (ordered[upper] - ordered[lower]) * (rank - lower)


def grade_label(value: Any) -> str:
    if isinstance(value, str):
        return value.strip() or "<空字符串>"
    return json.dumps(value, ensure_ascii=False, sort_keys=True)


def collect_4a_stats(items: list[dict[str, Any]]) -> dict[str, Any]:
    has_true = has_false = has_missing = has_invalid = 0
    cross_nonempty = cross_empty = cross_missing = cross_invalid = 0
    cross_items = 0
    grade_combos: Counter[str] = Counter()
    grade_elements: Counter[str] = Counter()
    grade_missing = grade_invalid = grade_empty = 0

    for item in items:
        payload = item["payload"]

        proviso = find_value(payload, ("hasProviso", "has_proviso"))
        if proviso is MISSING:
            has_missing += 1
        elif proviso is True:
            has_true += 1
        elif proviso is False:
            has_false += 1
        else:
            has_invalid += 1

        cross = find_value(payload, ("crossReferencedClauses", "cross_referenced_clauses"))
        if cross is MISSING:
            cross_missing += 1
        elif isinstance(cross, list):
            cross_items += len(cross)
            if cross:
                cross_nonempty += 1
            else:
                cross_empty += 1
        elif isinstance(cross, str):
            values = [cross] if cross.strip() else []
            cross_items += len(values)
            if values:
                cross_nonempty += 1
            else:
                cross_empty += 1
        elif cross is None:
            cross_empty += 1
        else:
            cross_invalid += 1

        grades = find_value(payload, ("applicableGrades", "applicable_grades"))
        if grades is MISSING:
            grade_missing += 1
            continue
        if grades is None:
            grade_empty += 1
            continue
        if isinstance(grades, str):
            values = [grades] if grades.strip() else []
        elif isinstance(grades, list):
            values = grades
        else:
            grade_invalid += 1
            continue
        if not values:
            grade_empty += 1
            grade_combos["[]"] += 1
            continue
        # 分布同时保留“多值组合”和“单值出现次数”，避免只看组合表漏掉常见年级。
        combo_key = json.dumps(values, ensure_ascii=False, sort_keys=True)
        grade_combos[combo_key] += 1
        seen_labels: set[str] = set()
        for value in values:
            label = grade_label(value)
            if label in seen_labels:
                continue
            seen_labels.add(label)
            grade_elements[label] += 1

    return {
        "records": len(items),
        "hasProviso_true": has_true,
        "hasProviso_false": has_false,
        "hasProviso_missing": has_missing,
        "hasProviso_invalid": has_invalid,
        "cross_nonempty": cross_nonempty,
        "cross_empty": cross_empty,
        "cross_missing": cross_missing,
        "cross_invalid": cross_invalid,
        "cross_items": cross_items,
        "grade_combos": grade_combos,
        "grade_elements": grade_elements,
        "grade_missing": grade_missing,
        "grade_invalid": grade_invalid,
        "grade_empty": grade_empty,
    }


def build_output_record(item: dict[str, Any],
                        extra: dict[str, Any] | None = None) -> dict[str, Any]:
    payload = item["payload"]
    output: dict[str, Any] = {"chunkId": item["chunk_id"]}
    for key, value in payload.items():
        if key in ("chunkId", "chunk_id"):
            continue
        # 运行包装字段不进入正式合并资产；阶段 4 的生成字段不包含这些键。
        if key in WRAPPER_KEYS:
            continue
        output[key] = value
    if extra:
        output.update(extra)
    return output


def md_cell(value: Any) -> str:
    return str(value).replace("|", "\\|").replace("\n", " ")


def issue_table(issues: list[dict[str, Any]], limit: int = 30) -> list[str]:
    if not issues:
        return ["无。"]
    lines = [
        "| 来源 | 位置 | 原因 |",
        "| --- | --- | --- |",
    ]
    for issue in issues[:limit]:
        lines.append(
            f"| {md_cell(issue.get('shard', '-'))} | {md_cell(issue.get('line', '-'))} | "
            f"{md_cell(issue.get('error', '-'))} |"
        )
    if len(issues) > limit:
        lines.append(f"| … | … | 另有 {len(issues) - limit} 条未显示 |")
    return lines


def build_4a_summary(ctx: dict[str, Any]) -> str:
    shard_result = ctx["shard_result"]
    stats = ctx["stats"]
    checks: list[dict[str, str]] = ctx["checks"]
    lines: list[str] = [
        "# 阶段 4A 条款元数据合并报告",
        "",
        f"- 状态：`{ctx['status']}`",
        f"- 生成时间：{ctx['generated_at']}",
        f"- 批次目录：`{ctx['batch_dir']}`",
        f"- 切片来源：`{ctx['chunks_path']}`（SHA-256 `{ctx['chunks_sha']}`）",
        f"- 合并输出：`{ctx['output_path']}`" + (
            f"（{ctx['output_info']['bytes']} 字节，SHA-256 `{ctx['output_info']['sha256']}`）"
            if ctx["output_info"] else "（校验失败，未写出）"
        ),
        f"- 固定标签：`{REVIEW_STATUS}`",
        "",
        "## 1. 分片清单",
        "",
        "| 分片 | 存在 | 原始行数 | 可解析记录 | 解析错误 |",
        "| --- | --- | ---: | ---: | ---: |",
    ]
    for name in shard_result["expected"]:
        stat = shard_result["shard_stats"].get(name, {})
        exists = "是" if stat.get("exists") else "否"
        lines.append(
            f"| `{name}` | {exists} | {stat.get('lines', 0)} | "
            f"{stat.get('records', 0)} | {stat.get('parse_errors', 0)} |"
        )
    lines += [
        "",
        f"缺失分片：{'、'.join(shard_result['missing']) if shard_result['missing'] else '无'}。",
        f"空白行：{shard_result['blank_lines']}。",
        "",
        "## 2. 硬校验",
        "",
        "| 校验项 | 要求 | 实际 | 结果 | 说明 |",
        "| --- | --- | --- | --- | --- |",
    ]
    for check in checks:
        lines.append(
            f"| {md_cell(check['name'])} | {md_cell(check['requirement'])} | "
            f"{md_cell(check['actual'])} | `{check['result']}` | {md_cell(check.get('note', ''))} |"
        )
    lines += [
        "",
        "## 3. 字段统计",
        "",
        "| 字段 | 统计 |",
        "| --- | --- |",
        f"| `hasProviso=true` | {stats['hasProviso_true']} |",
        f"| `hasProviso=false` | {stats['hasProviso_false']} |",
        f"| `hasProviso` 缺失 / 类型异常 | {stats['hasProviso_missing']} / {stats['hasProviso_invalid']} |",
        f"| `crossReferencedClauses` 非空 | {stats['cross_nonempty']} |",
        f"| `crossReferencedClauses` 空 / 缺失 / 类型异常 | "
        f"{stats['cross_empty']} / {stats['cross_missing']} / {stats['cross_invalid']} |",
        f"| 交叉引用条目总数 | {stats['cross_items']} |",
        f"| `applicableGrades` 缺失 / 空 / 类型异常 | "
        f"{stats['grade_missing']} / {stats['grade_empty']} / {stats['grade_invalid']} |",
        "",
        "### applicableGrades 多值组合分布",
        "",
        "| 组合 | 条数 |",
        "| --- | ---: |",
    ]
    combo_items = stats["grade_combos"].most_common()
    if combo_items:
        for combo, count in combo_items:
            lines.append(f"| `{md_cell(combo)}` | {count} |")
    else:
        lines.append("| 无 | 0 |")
    lines += [
        "",
        "### applicableGrades 单值出现次数",
        "",
        "| 值 | 出现条数（同一条内去重） |",
        "| --- | ---: |",
    ]
    element_items = stats["grade_elements"].most_common(30)
    if element_items:
        for label, count in element_items:
            lines.append(f"| `{md_cell(label)}` | {count} |")
    else:
        lines.append("| 无 | 0 |")
    lines += [
        "",
        "## 4. 错误与警告",
        "",
        "### 致命错误",
        "",
    ]
    if ctx["fatal_errors"]:
        lines += [f"- {item}" for item in ctx["fatal_errors"][:30]]
        if len(ctx["fatal_errors"]) > 30:
            lines.append(f"- … 另有 {len(ctx['fatal_errors']) - 30} 条")
    else:
        lines.append("无。")
    lines += ["", "### 警告", ""]
    if ctx["warnings"]:
        lines += [f"- {item}" for item in ctx["warnings"][:30]]
        if len(ctx["warnings"]) > 30:
            lines.append(f"- … 另有 {len(ctx['warnings']) - 30} 条")
    else:
        lines.append("无。")
    lines += ["", "### 问题明细（最多 30 条）", ""]
    lines += issue_table(ctx["issues"])
    lines += [
        "",
        "## 5. 使用边界",
        "",
        "- 本报告只证明离线分片合并与确定性校验结果，不代表人工复核、语义正确或已写入正式评测资产。",
        "- `PARTIAL` 是显式允许的缺片合并，不是全量 1,281 条资产；补齐全部分片后必须重跑。",
        "- 字段缺失/类型异常目前只告警，不替代人工复核；进入正式资产前应逐项处理。",
        "",
    ]
    return "\n".join(lines)


def run_4a(args: argparse.Namespace, spec: dict[str, Any], chunks: list[dict[str, Any]],
          chunk_order: dict[str, int], chunks_path: Path, shards_dir: Path,
          output_path: Path, report_path: Path) -> int:
    shard_result = read_shards(shards_dir, spec)
    records: list[dict[str, Any]] = shard_result["records"]
    fatal_errors: list[str] = []
    warnings: list[str] = []
    issues: list[dict[str, Any]] = []

    for error in shard_result["parse_errors"]:
        issues.append(error)

    missing_ids: list[dict[str, Any]] = []
    invalid_ids: list[dict[str, Any]] = []
    duplicates: list[dict[str, Any]] = []
    mismatches: list[dict[str, Any]] = []
    seen: dict[str, dict[str, Any]] = {}

    for item in records:
        chunk_id, id_error = resolve_chunk_id(
            item["payload"], item["record"], item["from_wrapper"]
        )
        item["chunk_id"] = chunk_id
        if id_error:
            mismatches.append(item)
            issues.append({
                "shard": item["shard"], "line": item["line"], "error": id_error,
            })
            continue
        if not chunk_id:
            missing_ids.append(item)
            issues.append({
                "shard": item["shard"], "line": item["line"],
                "error": "MISSING_CHUNK_ID",
            })
            continue
        if chunk_id not in chunk_order:
            invalid_ids.append(item)
            issues.append({
                "shard": item["shard"], "line": item["line"],
                "error": f"UNKNOWN_CHUNK_ID: {chunk_id}",
            })
            continue
        if chunk_id in seen:
            duplicates.append(item)
            issues.append({
                "shard": item["shard"], "line": item["line"],
                "error": f"DUPLICATE_CHUNK_ID: {chunk_id}",
            })
            continue
        seen[chunk_id] = item

    if shard_result["missing"]:
        message = "缺少分片：" + "、".join(shard_result["missing"])
        if args.allow_partial:
            warnings.append(message + "；已按 --allow-partial 做部分合并")
        else:
            fatal_errors.append(message + "；如确需部分合并请显式加 --allow-partial")
    empty_shards = [
        name for name in shard_result["present"]
        if shard_result["shard_stats"].get(name, {}).get("records", 0) == 0
    ]
    if empty_shards:
        warnings.append("存在空分片：" + "、".join(empty_shards))
    if not records:
        fatal_errors.append("所有存在的分片都没有可解析记录")
    if len(records) > EXPECTED_4A_COUNT:
        fatal_errors.append(f"可解析记录数 {len(records)} 超过期望 {EXPECTED_4A_COUNT}")
    if not shard_result["missing"] and len(records) != EXPECTED_4A_COUNT:
        fatal_errors.append(
            f"分片齐全但可解析记录数为 {len(records)}，期望恰好 {EXPECTED_4A_COUNT}"
        )
    if missing_ids:
        fatal_errors.append(f"有 {len(missing_ids)} 行缺少唯一 chunkId")
    if invalid_ids:
        fatal_errors.append(f"有 {len(invalid_ids)} 行 chunkId 不在 chunks_2025.jsonl")
    if duplicates:
        fatal_errors.append(f"有 {len(duplicates)} 行 chunkId 重复")
    if mismatches:
        fatal_errors.append(f"有 {len(mismatches)} 行 chunkId 与任务 meta 不一致")
    if shard_result["parse_errors"]:
        fatal_errors.append(f"有 {len(shard_result['parse_errors'])} 条 JSON/包装解析错误")

    unique_items = list(seen.values())
    coverage_ok = len(seen) == EXPECTED_4A_COUNT
    if not shard_result["missing"] and not coverage_ok:
        fatal_errors.append(f"切片覆盖不完整：仅 {len(seen)}/{EXPECTED_4A_COUNT}")
    elif shard_result["missing"] and coverage_ok:
        warnings.append("分片缺失但覆盖数已达 1,281，请核对分片命名与重复情况")

    stats = collect_4a_stats(unique_items)
    if stats["hasProviso_missing"] or stats["hasProviso_invalid"]:
        warnings.append(
            f"hasProviso 缺失 {stats['hasProviso_missing']} 条、类型异常 "
            f"{stats['hasProviso_invalid']} 条"
        )
    if stats["cross_missing"] or stats["cross_invalid"]:
        warnings.append(
            f"crossReferencedClauses 缺失 {stats['cross_missing']} 条、类型异常 "
            f"{stats['cross_invalid']} 条"
        )
    if stats["grade_missing"] or stats["grade_invalid"] or stats["grade_empty"]:
        warnings.append(
            f"applicableGrades 缺失 {stats['grade_missing']} 条、空值 "
            f"{stats['grade_empty']} 条、类型异常 {stats['grade_invalid']} 条"
        )

    count_result = "PASS" if len(records) == EXPECTED_4A_COUNT else (
        "WARN" if (shard_result["missing"] and args.allow_partial) else "FAIL"
    )
    coverage_result = "PASS" if coverage_ok else (
        "WARN" if (shard_result["missing"] and args.allow_partial) else "FAIL"
    )
    checks = [
        {
            "name": "总行数", "requirement": f"{EXPECTED_4A_COUNT}",
            "actual": str(len(records)), "result": count_result,
            "note": "缺片且显式 --allow-partial 时降级为 WARN",
        },
        {
            "name": "重复 chunkId", "requirement": "0",
            "actual": str(len(duplicates)), "result": "PASS" if not duplicates else "FAIL",
            "note": "跨分片重复同样失败",
        },
        {
            "name": "无效 chunkId", "requirement": "0",
            "actual": str(len(missing_ids) + len(invalid_ids)),
            "result": "PASS" if not missing_ids and not invalid_ids else "FAIL",
            "note": "以 chunks_2025.jsonl 为唯一对照",
        },
        {
            "name": "chunkId 与任务 meta 一致", "requirement": "0 行错位",
            "actual": str(len(mismatches)),
            "result": "PASS" if not mismatches else "FAIL",
            "note": "防止两条记录互换 chunkId 后仍通过覆盖率检查",
        },
        {
            "name": "JSON 解析错误", "requirement": "0",
            "actual": str(len(shard_result["parse_errors"])),
            "result": "PASS" if not shard_result["parse_errors"] else "FAIL",
            "note": "含 model content 不是合法 JSON 对象",
        },
        {
            "name": "切片覆盖", "requirement": f"{EXPECTED_4A_COUNT}/{EXPECTED_4A_COUNT}",
            "actual": f"{len(seen)}/{EXPECTED_4A_COUNT}", "result": coverage_result,
            "note": "部分合并只作暂存，不得当全量资产",
        },
    ]

    status = "FAILED" if fatal_errors else ("PARTIAL" if shard_result["missing"] else "PASS")
    output_info: dict[str, Any] | None = None
    if not fatal_errors:
        ordered = sorted(unique_items, key=lambda item: chunk_order[item["chunk_id"]])
        output_info = write_jsonl_atomic(output_path, (build_output_record(item) for item in ordered))

    ctx = {
        "status": status,
        "generated_at": utc_now(),
        "batch_dir": str(args.batch_dir),
        "chunks_path": str(chunks_path),
        "chunks_sha": sha256_file(chunks_path),
        "output_path": str(output_path),
        "output_info": output_info,
        "shard_result": shard_result,
        "stats": stats,
        "checks": checks,
        "fatal_errors": fatal_errors,
        "warnings": warnings,
        "issues": issues,
    }
    report_path.parent.mkdir(parents=True, exist_ok=True)
    report_path.write_text(build_4a_summary(ctx) + "\n", encoding="utf-8")

    print(json.dumps({
        "target": "4a",
        "status": status,
        "output": str(output_path) if output_info else None,
        "report": str(report_path),
        "rows": len(records),
        "uniqueChunkIds": len(seen),
        "missingShards": shard_result["missing"],
        "parseErrors": len(shard_result["parse_errors"]),
        "duplicateChunkIds": len(duplicates),
        "invalidChunkIds": len(missing_ids) + len(invalid_ids),
        "chunkIdMismatches": len(mismatches),
        "hasProvisoTrue": stats["hasProviso_true"],
        "crossReferencedNonEmpty": stats["cross_nonempty"],
        "errors": len(fatal_errors),
    }, ensure_ascii=False, indent=2))
    if fatal_errors:
        print("4A 校验失败：\n- " + "\n- ".join(fatal_errors[:30]), file=sys.stderr)
        return 1
    return 0


def extract_queries(payload: dict[str, Any]) -> tuple[list[Any] | None, str | None]:
    value = find_value(payload, ("queries", "retrievalQueries", "retrieval_queries"))
    if value is MISSING:
        return None, "MISSING_QUERIES"
    if isinstance(value, str):
        return ([value], None) if value.strip() else (None, "EMPTY_QUERIES")
    if isinstance(value, dict):
        return [value], None
    if isinstance(value, list):
        return (value, None) if value else (None, "EMPTY_QUERIES")
    return None, "QUERIES_NOT_LIST_OR_STRING"


def query_text_of(entry: Any) -> str | None:
    if isinstance(entry, str):
        return entry.strip() or None
    return None


def valid_4b_chunk_ids(chunks: list[dict[str, Any]]) -> set[str]:
    """与 build_stage4b_shards.py 的 parent_pool 过滤口径保持一致。"""
    return {
        chunk["chunkId"]
        for chunk in chunks
        if chunk.get("chunkRole") == "PARENT"
        and chunk.get("clauseId")
        and len((chunk.get("text") or "").strip()) >= MIN_4B_TEXT_LENGTH
    }


def build_4b_summary(ctx: dict[str, Any]) -> str:
    shard_result = ctx["shard_result"]
    stats = ctx["stats"]
    checks: list[dict[str, str]] = ctx["checks"]
    lines: list[str] = [
        "# 阶段 4B 离线检索 Query 合并报告",
        "",
        f"- 状态：`{ctx['status']}`",
        f"- 生成时间：{ctx['generated_at']}",
        f"- 批次目录：`{ctx['batch_dir']}`",
        f"- 切片来源：`{ctx['chunks_path']}`（SHA-256 `{ctx['chunks_sha']}`）",
        f"- 合并输出：`{ctx['output_path']}`" + (
            f"（{ctx['output_info']['bytes']} 字节，SHA-256 `{ctx['output_info']['sha256']}`）"
            if ctx["output_info"] else "（校验失败，未写出）"
        ),
        f"- 词面阈值：中文 2-gram Jaccard `{JACCARD_THRESHOLD:.2f}`（与阶段 2 清洗保持一致）",
        f"- 固定标签：`{REVIEW_STATUS}`",
        "",
        "## 1. 分片清单",
        "",
        "| 分片 | 存在 | 原始行数 | 可解析记录 | 有效 query 数 | 解析错误 |",
        "| --- | --- | ---: | ---: | ---: | ---: |",
    ]
    for name in shard_result["expected"]:
        stat = shard_result["shard_stats"].get(name, {})
        exists = "是" if stat.get("exists") else "否"
        lines.append(
            f"| `{name}` | {exists} | {stat.get('lines', 0)} | "
            f"{stat.get('records', 0)} | {stat.get('queries', 0)} | "
            f"{stat.get('parse_errors', 0)} |"
        )
    lines += [
        "",
        f"缺失分片：{'、'.join(shard_result['missing']) if shard_result['missing'] else '无'}。"
        "缺失分片按设计只合并不存在的部分，但报告中的覆盖率不能当成全量。",
        "",
        "## 2. 硬校验",
        "",
        "| 校验项 | 要求 | 实际 | 结果 | 说明 |",
        "| --- | --- | --- | --- | --- |",
    ]
    for check in checks:
        lines.append(
            f"| {md_cell(check['name'])} | {md_cell(check['requirement'])} | "
            f"{md_cell(check['actual'])} | `{check['result']}` | {md_cell(check.get('note', ''))} |"
        )
    lines += [
        "",
        "## 3. Query 规模",
        "",
        "| 指标 | 值 |",
        "| --- | ---: |",
        f"| 全手册切片数 | {len(ctx['chunks'])} |",
        f"| 4B 有效目标数 | {stats['expected_chunks']} |",
        f"| 有效切片数 | {stats['covered_targets']} / {stats['expected_chunks']}"
        f"（输出 {stats['chunks']}，目标外 {stats['extra_chunks']}；"
        "PARENT + 非空 clauseId + 正文≥40 字） |",
        f"| query 总数 | {stats['total_queries']} |",
        f"| query 数不等于 3 的切片 | {stats['query_count_not_3']} |",
        f"| 每切片 query 数（min / 平均 / max） | "
        f"{stats['per_chunk_min']} / {stats['per_chunk_mean']:.2f} / {stats['per_chunk_max']} |",
        f"| 无中文 2-gram 的 query | {stats['empty_bigram_queries']} |",
        "",
        "## 4. Query 与原文的中文 2-gram Jaccard",
        "",
        "| 统计量 | Jaccard |",
        "| --- | ---: |",
        f"| min | {stats['overlap_min']:.4f} |",
        f"| P50 | {stats['overlap_p50']:.4f} |",
        f"| P90 | {stats['overlap_p90']:.4f} |",
        f"| P95 | {stats['overlap_p95']:.4f} |",
        f"| max | {stats['overlap_max']:.4f} |",
        f"| mean | {stats['overlap_mean']:.4f} |",
        "",
        "| 阈值区间 | 条数 | 占全部 query |",
        "| --- | ---: | ---: |",
        f"| ≤ {JACCARD_THRESHOLD:.2f} | {stats['le_threshold']} | {stats['le_threshold_share']:.2%} |",
        f"| > {JACCARD_THRESHOLD:.2f} | {stats['gt_threshold']} | "
        f"{stats['gt_threshold_share']:.2%} |",
        "",
        "## 5. 错误与警告",
        "",
        "### 致命错误",
        "",
    ]
    if ctx["fatal_errors"]:
        lines += [f"- {item}" for item in ctx["fatal_errors"][:30]]
        if len(ctx["fatal_errors"]) > 30:
            lines.append(f"- … 另有 {len(ctx['fatal_errors']) - 30} 条")
    else:
        lines.append("无。")
    lines += ["", "### 警告", ""]
    if ctx["warnings"]:
        lines += [f"- {item}" for item in ctx["warnings"][:30]]
        if len(ctx["warnings"]) > 30:
            lines.append(f"- … 另有 {len(ctx['warnings']) - 30} 条")
    else:
        lines.append("无。")
    lines += ["", "### 问题明细（最多 30 条）", ""]
    lines += issue_table(ctx["issues"])
    lines += [
        "",
        "## 6. 使用边界",
        "",
        "- 本报告只证明离线分片合并与确定性校验结果，不代表 query 的语义质量或检索效果。",
        "- Jaccard 只衡量中文字符 2-gram 的词面重叠，是泄漏提示而不是正确性判定；"
        f"阈值 `>{JACCARD_THRESHOLD:.2f}` 与阶段 2 清洗口径一致。",
        "- 所有 query 仍是 AI 草稿，必须经人工复核和盲评后才能进入正式评测资产。",
        "- 缺失分片时输出是部分资产，不得当作 1,281 条全量 query。",
        "",
    ]
    return "\n".join(lines)


def run_4b(args: argparse.Namespace, spec: dict[str, Any], chunks: list[dict[str, Any]],
          chunk_order: dict[str, int], chunks_path: Path, shards_dir: Path,
          output_path: Path, report_path: Path) -> int:
    shard_result = read_shards(shards_dir, spec)
    records: list[dict[str, Any]] = shard_result["records"]
    fatal_errors: list[str] = []
    warnings: list[str] = []
    issues: list[dict[str, Any]] = []
    shard_query_counts: Counter[str] = Counter()

    for error in shard_result["parse_errors"]:
        issues.append(error)

    missing_ids: list[dict[str, Any]] = []
    invalid_ids: list[dict[str, Any]] = []
    duplicates: list[dict[str, Any]] = []
    mismatches: list[dict[str, Any]] = []
    empty_queries: list[dict[str, Any]] = []
    invalid_query_entries = 0
    query_count_not_3 = 0
    seen: dict[str, dict[str, Any]] = {}

    for item in records:
        chunk_id, id_error = resolve_chunk_id(
            item["payload"], item["record"], item["from_wrapper"]
        )
        item["chunk_id"] = chunk_id
        if id_error:
            mismatches.append(item)
            issues.append({
                "shard": item["shard"], "line": item["line"], "error": id_error,
            })
            continue
        if not chunk_id:
            missing_ids.append(item)
            issues.append({
                "shard": item["shard"], "line": item["line"],
                "error": "MISSING_CHUNK_ID",
            })
            continue
        if chunk_id not in chunk_order:
            invalid_ids.append(item)
            issues.append({
                "shard": item["shard"], "line": item["line"],
                "error": f"UNKNOWN_CHUNK_ID: {chunk_id}",
            })
            continue
        if chunk_id in seen:
            duplicates.append(item)
            issues.append({
                "shard": item["shard"], "line": item["line"],
                "error": f"DUPLICATE_CHUNK_ID: {chunk_id}",
            })
            continue

        entries, query_error = extract_queries(item["payload"])
        if query_error or entries is None:
            empty_queries.append(item)
            issues.append({
                "shard": item["shard"], "line": item["line"],
                "error": query_error or "EMPTY_QUERIES",
            })
            continue
        texts: list[str] = []
        row_invalid = 0
        for index, entry in enumerate(entries):
            text = query_text_of(entry)
            if not text:
                row_invalid += 1
                issues.append({
                    "shard": item["shard"], "line": item["line"],
                    "error": f"INVALID_QUERY_ENTRY: index={index}",
                })
            else:
                texts.append(text)
        if row_invalid:
            invalid_query_entries += row_invalid
            continue
        item["queries"] = entries
        item["query_texts"] = texts
        if len(texts) != 3:
            query_count_not_3 += 1
        seen[chunk_id] = item
        shard_query_counts[item["shard"]] += len(texts)

    if not shard_result["present"]:
        fatal_errors.append("未找到任何 stage4b 分片")
    if not records:
        fatal_errors.append("所有存在的分片都没有可解析记录")
    if missing_ids:
        fatal_errors.append(f"有 {len(missing_ids)} 行缺少唯一 chunkId")
    if invalid_ids:
        fatal_errors.append(f"有 {len(invalid_ids)} 行 chunkId 不在 chunks_2025.jsonl")
    if duplicates:
        fatal_errors.append(f"有 {len(duplicates)} 行 chunkId 重复")
    if mismatches:
        fatal_errors.append(f"有 {len(mismatches)} 行 chunkId 与任务 meta 不一致")
    if empty_queries:
        fatal_errors.append(f"有 {len(empty_queries)} 行 queries 缺失或为空")
    if invalid_query_entries:
        fatal_errors.append(f"有 {invalid_query_entries} 个 query 条目不是非空字符串")
    if shard_result["parse_errors"]:
        fatal_errors.append(f"有 {len(shard_result['parse_errors'])} 条 JSON/包装解析错误")
    if shard_result["missing"]:
        warnings.append(
            "缺失分片：" + "、".join(shard_result["missing"]) +
            "；按 4B 设计只合并存在的分片，覆盖率不是全量"
        )
    empty_shards = [
        name for name in shard_result["present"]
        if shard_result["shard_stats"].get(name, {}).get("records", 0) == 0
    ]
    if empty_shards:
        warnings.append("存在空分片：" + "、".join(empty_shards))
    if query_count_not_3:
        warnings.append(
            f"有 {query_count_not_3} 条记录的 query 数不是 3（Prompt 要求 3 条），需人工复核"
        )

    expected_targets = valid_4b_chunk_ids(chunks)
    expected_count = len(expected_targets)
    if not expected_count:
        expected_count = len(seen)
        warnings.append("无法按 4B 过滤口径推断目标集，覆盖率暂按实际输出计算")
    unique_items = list(seen.values())
    missing_targets = [
        chunk_id for chunk_id in chunk_order
        if chunk_id in expected_targets and chunk_id not in seen
    ]
    covered_target_count = sum(1 for chunk_id in seen if chunk_id in expected_targets)
    extra_count = len(seen) - covered_target_count
    coverage_ok = covered_target_count == expected_count and extra_count == 0
    if not coverage_ok:
        warnings.append(
            f"有效 PARENT 覆盖 {covered_target_count}/{expected_count}，"
            f"缺 {len(missing_targets)} 条、目标外 {extra_count} 条（含缺片与失败行）"
        )

    overlaps: list[float] = []
    per_chunk_counts: list[int] = []
    empty_bigram_queries = 0
    for item in unique_items:
        chunk = chunks[chunk_order[item["chunk_id"]]]
        source_text = chunk.get("text")
        if not isinstance(source_text, str) or not source_text.strip():
            source_text = "\n".join(chunk.get("sentences") or [])
        per_chunk_counts.append(len(item["query_texts"]))
        for query in item["query_texts"]:
            if not chinese_bigrams(query):
                empty_bigram_queries += 1
            overlaps.append(jaccard(query, source_text))

    total_queries = len(overlaps)
    le_threshold = sum(1 for value in overlaps if value <= JACCARD_THRESHOLD)
    gt_threshold = total_queries - le_threshold
    stats = {
        "chunks": len(unique_items),
        "expected_chunks": expected_count,
        "covered_targets": covered_target_count,
        "extra_chunks": extra_count,
        "total_queries": total_queries,
        "query_count_not_3": query_count_not_3,
        "per_chunk_min": min(per_chunk_counts) if per_chunk_counts else 0,
        "per_chunk_mean": (sum(per_chunk_counts) / len(per_chunk_counts)) if per_chunk_counts else 0.0,
        "per_chunk_max": max(per_chunk_counts) if per_chunk_counts else 0,
        "empty_bigram_queries": empty_bigram_queries,
        "overlap_min": min(overlaps) if overlaps else 0.0,
        "overlap_p50": percentile(overlaps, 0.50),
        "overlap_p90": percentile(overlaps, 0.90),
        "overlap_p95": percentile(overlaps, 0.95),
        "overlap_max": max(overlaps) if overlaps else 0.0,
        "overlap_mean": (sum(overlaps) / total_queries) if total_queries else 0.0,
        "le_threshold": le_threshold,
        "gt_threshold": gt_threshold,
        "le_threshold_share": (le_threshold / total_queries) if total_queries else 0.0,
        "gt_threshold_share": (gt_threshold / total_queries) if total_queries else 0.0,
    }

    for name in shard_result["expected"]:
        shard_result["shard_stats"].setdefault(
            name, {"lines": 0, "records": 0, "parse_errors": 0, "exists": 0}
        )
        shard_result["shard_stats"][name]["queries"] = shard_query_counts.get(name, 0)

    checks = [
        {
            "name": "分片存在数", "requirement": "≥1",
            "actual": str(len(shard_result["present"])),
            "result": "PASS" if shard_result["present"] else "FAIL",
            "note": "缺失分片按设计跳过并报告",
        },
        {
            "name": "JSON 解析错误", "requirement": "0",
            "actual": str(len(shard_result["parse_errors"])),
            "result": "PASS" if not shard_result["parse_errors"] else "FAIL",
            "note": "含 model content 不是合法 JSON 对象",
        },
        {
            "name": "无效 chunkId", "requirement": "0",
            "actual": str(len(missing_ids) + len(invalid_ids)),
            "result": "PASS" if not missing_ids and not invalid_ids else "FAIL",
            "note": "以 chunks_2025.jsonl 为唯一对照",
        },
        {
            "name": "chunkId 与任务 meta 一致", "requirement": "0 行错位",
            "actual": str(len(mismatches)),
            "result": "PASS" if not mismatches else "FAIL",
            "note": "防止两条记录互换 chunkId 后仍通过覆盖率检查",
        },
        {
            "name": "重复 chunkId", "requirement": "0",
            "actual": str(len(duplicates)),
            "result": "PASS" if not duplicates else "FAIL",
            "note": "同一 chunk 只允许一条 query 记录",
        },
        {
            "name": "queries 非空", "requirement": "0 行空",
            "actual": f"{len(empty_queries)} 行空 / {invalid_query_entries} 条非法",
            "result": "PASS" if not empty_queries and not invalid_query_entries else "FAIL",
            "note": "每个条目必须是非空字符串",
        },
        {
            "name": "有效 PARENT 覆盖", "requirement": f"{expected_count}/{expected_count}",
            "actual": f"{covered_target_count}/{expected_count}（目标外 {extra_count}）",
            "result": "PASS" if coverage_ok else "WARN",
            "note": "按 PARENT + 非空 clauseId + 正文≥40 字过滤；缺片时覆盖不足属预期",
        },
    ]

    status = "FAILED" if fatal_errors else (
        "PARTIAL" if (shard_result["missing"] or empty_shards or not coverage_ok) else "PASS"
    )
    output_info: dict[str, Any] | None = None
    if not fatal_errors:
        ordered = sorted(unique_items, key=lambda item: chunk_order[item["chunk_id"]])
        output_info = write_jsonl_atomic(
            output_path,
            (build_output_record(item, {"queries": item["queries"]}) for item in ordered),
        )

    ctx = {
        "status": status,
        "generated_at": utc_now(),
        "batch_dir": str(args.batch_dir),
        "chunks": chunks,
        "chunks_path": str(chunks_path),
        "chunks_sha": sha256_file(chunks_path),
        "output_path": str(output_path),
        "output_info": output_info,
        "shard_result": shard_result,
        "stats": stats,
        "checks": checks,
        "fatal_errors": fatal_errors,
        "warnings": warnings,
        "issues": issues,
    }
    report_path.parent.mkdir(parents=True, exist_ok=True)
    report_path.write_text(build_4b_summary(ctx) + "\n", encoding="utf-8")

    print(json.dumps({
        "target": "4b",
        "status": status,
        "output": str(output_path) if output_info else None,
        "report": str(report_path),
        "rows": len(records),
        "chunks": len(seen),
        "expectedChunks": expected_count,
        "coveredTargets": covered_target_count,
        "extraChunks": extra_count,
        "queries": total_queries,
        "queryCountNot3": query_count_not_3,
        "missingShards": shard_result["missing"],
        "parseErrors": len(shard_result["parse_errors"]),
        "duplicateChunkIds": len(duplicates),
        "invalidChunkIds": len(missing_ids) + len(invalid_ids),
        "chunkIdMismatches": len(mismatches),
        "emptyQueryRows": len(empty_queries),
        "invalidQueryEntries": invalid_query_entries,
        "overlap": {
            "min": round(stats["overlap_min"], 4),
            "p50": round(stats["overlap_p50"], 4),
            "p90": round(stats["overlap_p90"], 4),
            "p95": round(stats["overlap_p95"], 4),
            "max": round(stats["overlap_max"], 4),
            "leThreshold": le_threshold,
            "gtThreshold": gt_threshold,
        },
    }, ensure_ascii=False, indent=2))
    if fatal_errors:
        print("4B 校验失败：\n- " + "\n- ".join(fatal_errors[:30]), file=sys.stderr)
        return 1
    return 0


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="阶段 4 分片合并与硬校验（4A 条款元数据 / 4B 离线检索 query）"
    )
    parser.add_argument(
        "--target", choices=("4a", "4b"), required=True,
        help="4a 合并条款元数据；4b 合并离线检索 query",
    )
    parser.add_argument(
        "--batch-dir", type=Path, default=BATCH_DIR,
        help=f"批次目录，默认 {BATCH_DIR}",
    )
    parser.add_argument(
        "--chunks", type=Path, default=None,
        help="切片对照文件，默认 <batch-dir>/inputs/chunks_2025.jsonl",
    )
    parser.add_argument(
        "--shards-dir", type=Path, default=None,
        help="分片目录，默认 <batch-dir>/outputs",
    )
    parser.add_argument(
        "--output", type=Path, default=None,
        help="合并输出路径；默认取 4A/4B 固定文件名",
    )
    parser.add_argument(
        "--report", type=Path, default=None,
        help="中文摘要路径；默认取 4A/4B 固定文件名",
    )
    parser.add_argument(
        "--allow-partial", action="store_true",
        help="仅 4A：允许缺失分片做部分合并；行数硬校验降级为 WARN，其余硬校验不放松",
    )
    args = parser.parse_args(argv)

    spec = TARGET_SPECS[args.target]
    args.batch_dir = args.batch_dir.resolve()
    chunks_path = (args.chunks or args.batch_dir / "inputs" / "chunks_2025.jsonl").resolve()
    shards_dir = (args.shards_dir or args.batch_dir / "outputs").resolve()
    output_path = (args.output or args.batch_dir / "outputs" / spec["output_name"]).resolve()
    report_path = (args.report or args.batch_dir / "outputs" / spec["report_name"]).resolve()

    chunks, chunk_order = load_chunks(chunks_path)
    if args.target == "4a":
        return run_4a(
            args, spec, chunks, chunk_order, chunks_path, shards_dir, output_path, report_path
        )
    return run_4b(
        args, spec, chunks, chunk_order, chunks_path, shards_dir, output_path, report_path
    )


if __name__ == "__main__":
    raise SystemExit(main())
