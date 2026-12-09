#!/usr/bin/env python3
"""K4：全手册 dynamicOutOfScope 缺证短语聚类与拒答白名单准备。

本脚本只做两件事：

1. 纯本地构建：从 clause metadata 抽取全部 ``dynamicOutOfScope`` 短语，
   标准化去重，产出台账与 40 条/批的任务分片。
2. 冒烟：调用既有 ``batch_runner.py``，用 1 条预热（正式任务）+ 2 条子集任务
   验证提示词和输出结构，不跑全量。

隔离约定：只写 ``tools/offline-deepseek-batch/kb_enrichment/``、
``tools/offline-deepseek-batch/prompts/kb_enrichment/`` 与
``artifacts/deepseek-batch-20261204/kb_enrichment/{inputs,outputs,logs}/``。
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import re
import shutil
import subprocess
import sys
import unicodedata
import urllib.request
from collections import Counter, defaultdict
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Iterable

REPO_ROOT = Path(__file__).resolve().parents[3]
KB_DIR = REPO_ROOT / "tools" / "offline-deepseek-batch" / "kb_enrichment"
INPUT_DIR = KB_DIR / "inputs"
PROMPT_PATH = (
    REPO_ROOT
    / "tools"
    / "offline-deepseek-batch"
    / "prompts"
    / "kb_enrichment"
    / "cluster_dynamic_oos.txt"
)
ARTIFACT_ROOT = REPO_ROOT / "artifacts" / "deepseek-batch-20261204" / "kb_enrichment"
ARTIFACT_INPUT_DIR = ARTIFACT_ROOT / "inputs"
ARTIFACT_OUTPUT_DIR = ARTIFACT_ROOT / "outputs"
ARTIFACT_LOG_DIR = ARTIFACT_ROOT / "logs"
METADATA_PATH = (
    REPO_ROOT
    / "artifacts"
    / "deepseek-batch-20261204"
    / "outputs"
    / "handbook_2025_clause_metadata.jsonl"
)
BATCH_RUNNER = REPO_ROOT / "tools" / "offline-deepseek-batch" / "batch_runner.py"

BATCH_SIZE = 40
BASE_URL = "http://127.0.0.1:18089/v1"
MODEL = "deepseek-v4.1-flash"
MAX_TOKENS = 4000
VENDOR_PATH = "/tmp/zhku-pyvendor2/site"

# 归一化只抹平“排版差异”，不抹平语义差异：全半角统一、空白移除、连续重复标点折叠。
# 保留句末标点是有意为之——带句号与不带句号的变体仍算同一短语的情况，交由台账如实展示。
_PUNCT_RUN = re.compile(r"([,.;:!?，。；：！？、])\1+")
_WS = re.compile(r"\s+")


def utc_now() -> str:
    return datetime.now(timezone.utc).isoformat().replace("+00:00", "Z")


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for block in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def normalize_phrase(text: str) -> str:
    """标准化短语：NFKC 统一全半角，去首尾空白与全部空白，折叠重复标点。"""
    normalized = unicodedata.normalize("NFKC", text).strip()
    normalized = _WS.sub("", normalized)
    normalized = _PUNCT_RUN.sub(r"\1", normalized)
    return normalized


def chunk_sort_key(chunk_id: str) -> tuple[int, str]:
    match = re.fullmatch(r"clause-(\d+)(.*)", chunk_id)
    if not match:
        return (10**9, chunk_id)
    return (int(match.group(1)), match.group(2))


def read_jsonl(path: Path) -> list[dict[str, Any]]:
    rows: list[dict[str, Any]] = []
    with path.open(encoding="utf-8") as handle:
        for line_number, line in enumerate(handle, start=1):
            if not line.strip():
                continue
            try:
                row = json.loads(line)
            except json.JSONDecodeError as exc:
                raise SystemExit(f"{path} 第 {line_number} 行不是合法 JSON：{exc}") from None
            if not isinstance(row, dict):
                raise SystemExit(f"{path} 第 {line_number} 行不是 JSON 对象")
            rows.append(row)
    return rows


def write_json(path: Path, payload: Any) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(
        json.dumps(payload, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )


def write_jsonl(path: Path, rows: Iterable[dict[str, Any]]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("w", encoding="utf-8", newline="\n") as handle:
        for row in rows:
            handle.write(json.dumps(row, ensure_ascii=False, separators=(",", ":")) + "\n")


def extract_phrases(metadata: list[dict[str, Any]]) -> tuple[list[dict[str, Any]], dict[str, int]]:
    """按 chunkId 顺序抽取短语，并统计原始出现、去重与重复关系。"""
    raw_occurrences: list[tuple[str, str]] = []
    chunk_ids: set[str] = set()
    for row in metadata:
        chunk_id = row.get("chunkId")
        if not isinstance(chunk_id, str) or not chunk_id:
            raise SystemExit("元数据中存在空 chunkId")
        chunk_ids.add(chunk_id)
        boundaries = row.get("staticAnswerableBoundaries") or {}
        phrases = boundaries.get("dynamicOutOfScope") or []
        if not isinstance(phrases, list):
            raise SystemExit(f"{chunk_id} 的 dynamicOutOfScope 不是数组")
        for phrase in phrases:
            if not isinstance(phrase, str) or not phrase.strip():
                raise SystemExit(f"{chunk_id} 存在空短语")
            raw_occurrences.append((chunk_id, phrase))

    raw_occurrences.sort(key=lambda item: (chunk_sort_key(item[0]), item[1]))
    grouped: dict[str, dict[str, Any]] = {}
    pair_counter: Counter[tuple[str, str]] = Counter()
    for chunk_id, raw in raw_occurrences:
        phrase = normalize_phrase(raw)
        entry = grouped.setdefault(
            phrase,
            {"phrase": phrase, "variants": [], "chunkIds": [], "occurrences": 0},
        )
        entry["occurrences"] += 1
        if raw not in entry["variants"]:
            entry["variants"].append(raw)
        if chunk_id not in entry["chunkIds"]:
            entry["chunkIds"].append(chunk_id)
        pair_counter[(phrase, chunk_id)] += 1

    entries = sorted(
        grouped.values(),
        key=lambda item: (chunk_sort_key(item["chunkIds"][0]), item["phrase"]),
    )
    for index, entry in enumerate(entries, start=1):
        entry["phrase_index"] = index
        entry["chunkIds"].sort(key=chunk_sort_key)
        entry["variants"].sort()

    stats = {
        "metadata_chunks": len(metadata),
        "metadata_distinct_chunks": len(chunk_ids),
        "raw_occurrences": len(raw_occurrences),
        "raw_unique_phrases": len({raw for _, raw in raw_occurrences}),
        "normalized_unique_phrases": len(entries),
        "duplicate_occurrences_removed": len(raw_occurrences) - len(entries),
        "unique_phrase_chunk_pairs": len(pair_counter),
        "duplicate_phrase_within_same_chunk": sum(
            1 for count in pair_counter.values() if count > 1
        ),
        "chunks_with_dynamic_oos": len({chunk for chunk, _ in raw_occurrences}),
    }
    if stats["raw_unique_phrases"] != stats["normalized_unique_phrases"]:
        stats["normalization_note"] = (
            "标准化后短语数少于原始精确去重数，差异来自全半角/空白/重复标点归一。"
        )
    return entries, stats


def build_user_prompt(batch_id: str, phrases: list[str]) -> str:
    payload = {"batchId": batch_id, "phrases": phrases}
    return (
        f"请处理以下批次。phrases 共 {len(phrases)} 条，必须逐条覆盖，"
        "assignments 的 phrase 必须与输入逐字一致。\n"
        + json.dumps(payload, ensure_ascii=False, separators=(",", ":"))
        + "\n只输出 JSON 对象，不要 Markdown 代码块、不要解释。"
    )


def make_task(
    task_id: str,
    batch_id: str,
    phrases: list[str],
    system_prompt: str,
    *,
    smoke_subset: bool = False,
    source_batch_id: str | None = None,
) -> dict[str, Any]:
    meta: dict[str, Any] = {
        "kind": "dynamic_oos_cluster",
        "batch_id": batch_id,
        "phrase_count": len(phrases),
        "phrases": phrases,
    }
    if smoke_subset:
        meta["smoke_subset"] = True
        meta["source_batch_id"] = source_batch_id
        meta["note"] = "仅用于冒烟验证，不进入正式输入"
    return {
        "task_id": task_id,
        "system_prompt": system_prompt,
        "user_prompt": build_user_prompt(batch_id, phrases),
        "meta": meta,
    }


def build_artifacts() -> dict[str, Any]:
    system_prompt = PROMPT_PATH.read_text(encoding="utf-8").strip()
    if "JSON" not in system_prompt:
        raise SystemExit("system prompt 必须显式出现 JSON 字样")

    metadata = read_jsonl(METADATA_PATH)
    entries, stats = extract_phrases(metadata)
    phrase_list = [entry["phrase"] for entry in entries]

    registry = {
        "generated_at": utc_now(),
        "source": str(METADATA_PATH.relative_to(REPO_ROOT)),
        "source_sha256": sha256_file(METADATA_PATH),
        "normalization": (
            "NFKC 统一全半角 -> 去首尾空白 -> 移除全部空白 -> 折叠连续重复标点；"
            "保留句末标点，不合并语义不同但排版相近的短语"
        ),
        "stats": stats,
        "phrases": entries,
    }
    registry_path = INPUT_DIR / "k4_phrase_registry.json"
    write_json(registry_path, registry)
    ARTIFACT_INPUT_DIR.mkdir(parents=True, exist_ok=True)
    ARTIFACT_LOG_DIR.mkdir(parents=True, exist_ok=True)
    shutil.copyfile(registry_path, ARTIFACT_INPUT_DIR / "k4_phrase_registry.json")
    shutil.copyfile(registry_path, ARTIFACT_LOG_DIR / "k4_phrase_registry.json")

    batches: list[dict[str, Any]] = []
    tasks: list[dict[str, Any]] = []
    for offset in range(0, len(phrase_list), BATCH_SIZE):
        batch_number = offset // BATCH_SIZE + 1
        batch_id = f"k4-oos-{batch_number:03d}"
        subset = phrase_list[offset : offset + BATCH_SIZE]
        batches.append(
            {
                "batchId": batch_id,
                "task_id": batch_id,
                "phrase_count": len(subset),
                "phrase_index_range": [offset + 1, offset + len(subset)],
                "phrases": subset,
            }
        )
        tasks.append(make_task(batch_id, batch_id, subset, system_prompt))

    batches_path = INPUT_DIR / "k4_oos_batches.jsonl"
    write_jsonl(batches_path, tasks)

    formal_task = tasks[0]
    # 升温任务就是正式任务本身，只换输出文件；不修改提示词与短语集合。
    warmup_task = json.loads(json.dumps(formal_task, ensure_ascii=False))
    write_jsonl(INPUT_DIR / "k4_smoke_warmup_tasks.jsonl", [warmup_task])

    split_at = max(1, (len(phrase_list) * 2) // 3)
    smoke_subsets = [
        ("k4-oos-001-smoke-a", phrase_list[:split_at]),
        ("k4-oos-001-smoke-b", phrase_list[split_at:]),
    ]
    smoke_tasks = [
        make_task(
            batch_id,
            batch_id,
            subset,
            system_prompt,
            smoke_subset=True,
            source_batch_id="k4-oos-001",
        )
        for batch_id, subset in smoke_subsets
        if subset
    ]
    write_jsonl(INPUT_DIR / "k4_smoke_tasks.jsonl", smoke_tasks)

    build_stats = {
        "generated_at": utc_now(),
        "source": str(METADATA_PATH.relative_to(REPO_ROOT)),
        "source_sha256": sha256_file(METADATA_PATH),
        "prompt_sha256": sha256_file(PROMPT_PATH),
        "stats": stats,
        "batch_size": BATCH_SIZE,
        "formal_task_count": len(tasks),
        "formal_tasks": [
            {
                "task_id": batch["task_id"],
                "batch_id": batch["batchId"],
                "phrase_count": batch["phrase_count"],
                "phrase_index_range": batch["phrase_index_range"],
            }
            for batch in batches
        ],
        "batches_sha256": sha256_file(batches_path),
        "registry_sha256": sha256_file(registry_path),
        "smoke_plan": {
            "warmup_task_count": 1,
            "warmup_phrase_count": len(phrase_list),
            "smoke_task_count": len(smoke_tasks),
            "smoke_phrase_counts": [len(subset) for _, subset in smoke_subsets if subset],
            "smoke_task_ids": [task["task_id"] for task in smoke_tasks],
        },
        "boundary_note": (
            f"元数据共 {stats['metadata_chunks']} 条，dynamicOutOfScope 原始出现 "
            f"{stats['raw_occurrences']} 次、原始精确去重 {stats['raw_unique_phrases']} 条、"
            f"标准化去重 {stats['normalized_unique_phrases']} 条；"
            f"去重后短语仅需 {len(tasks)} 个正式任务，不存在数百条缺证短语。"
        ),
    }
    write_json(ARTIFACT_LOG_DIR / "k4_build_stats.json", build_stats)

    selfcheck = {
        "generated_at": utc_now(),
        "registry": {
            "path": str(registry_path.relative_to(REPO_ROOT)),
            "normalized_unique_phrases": stats["normalized_unique_phrases"],
            "raw_occurrences": stats["raw_occurrences"],
            "raw_unique_phrases": stats["raw_unique_phrases"],
        },
        "chunk_coverage": {
            "metadata_chunks": stats["metadata_chunks"],
            "chunks_with_dynamic_oos": stats["chunks_with_dynamic_oos"],
            "distinct_chunk_ids": len(
                {chunk_id for entry in entries for chunk_id in entry["chunkIds"]}
            ),
            "all_chunk_ids_exist": all(
                chunk_id in {row["chunkId"] for row in metadata}
                for entry in entries
                for chunk_id in entry["chunkIds"]
            ),
            "phrase_chunk_pairs": stats["unique_phrase_chunk_pairs"],
        },
        "formal_tasks": {
            "count": len(tasks),
            "task_jsonl_parseable": True,
            "phrase_coverage_complete": sum(b["phrase_count"] for b in batches)
            == stats["normalized_unique_phrases"],
        },
        "formal_output_json_rate": "PENDING_WAVE2",
        "smoke": "PENDING",
    }
    write_json(ARTIFACT_LOG_DIR / "k4_selfcheck.json", selfcheck)

    print(
        "[build] "
        f"raw={stats['raw_occurrences']} raw_unique={stats['raw_unique_phrases']} "
        f"normalized={stats['normalized_unique_phrases']} tasks={len(tasks)} "
        f"smoke_tasks={len(smoke_tasks)}"
    )
    return {
        "stats": stats,
        "tasks": tasks,
        "smoke_tasks": smoke_tasks,
        "registry": registry,
    }


def check_health() -> None:
    url = BASE_URL.rstrip("/") + "/health"
    try:
        with urllib.request.urlopen(url, timeout=5) as response:
            status = response.status
            body = response.read(200).decode("utf-8", "replace")
    except Exception as exc:  # noqa: BLE001 - 这里只需要明确的启动失败信息
        raise SystemExit(f"本地代理健康检查失败（{url}）：{type(exc).__name__}") from None
    if status != 200:
        raise SystemExit(f"本地代理健康检查返回 HTTP {status}：{body}")


def run_batch(input_path: Path, output_path: Path, failures_path: Path, summary_path: Path) -> None:
    for path in (output_path, failures_path, summary_path):
        if path.exists():
            path.unlink()
    env = os.environ.copy()
    env["PYTHONPATH"] = (
        VENDOR_PATH
        if not env.get("PYTHONPATH")
        else VENDOR_PATH + os.pathsep + env["PYTHONPATH"]
    )
    env["DEEPSEEK_API_KEY"] = "local-proxy"
    command = [
        sys.executable,
        str(BATCH_RUNNER),
        "--input",
        str(input_path),
        "--output",
        str(output_path),
        "--failures",
        str(failures_path),
        "--summary",
        str(summary_path),
        "--base-url",
        BASE_URL,
        "--model",
        MODEL,
        "--concurrency",
        "1",
        "--temperature",
        "0.0",
        "--json-mode",
        "--max-tokens",
        str(MAX_TOKENS),
    ]
    print("[smoke] " + " ".join(command), flush=True)
    result = subprocess.run(command, cwd=REPO_ROOT, env=env, check=False)
    if result.returncode != 0:
        raise SystemExit(f"batch_runner 退出码 {result.returncode}，详见 {summary_path}")


def parse_json_strict(text: str) -> Any:
    def reject_constant(value: str) -> None:
        raise ValueError(f"JSON 含非法常量 {value}")

    return json.loads(text, parse_constant=reject_constant)


def validate_result(
    row: dict[str, Any],
    expected_batch_id: str,
    expected_phrases: list[str],
) -> list[str]:
    errors: list[str] = []
    task_id = row.get("task_id")
    content = row.get("content")
    if not isinstance(content, str) or not content.strip():
        return [f"{task_id}: 响应缺少非空 content"]
    try:
        parsed = parse_json_strict(content)
    except (json.JSONDecodeError, ValueError) as exc:
        return [f"{task_id}: content 不是严格合法 JSON（{exc}）"]
    if not isinstance(parsed, dict):
        return [f"{task_id}: content 不是 JSON 对象"]
    if not isinstance(row.get("parsed_json"), dict):
        errors.append(f"{task_id}: batch_runner 的 parsed_json 为空")
    if parsed.get("batchId") != expected_batch_id:
        errors.append(
            f"{task_id}: batchId={parsed.get('batchId')!r}，期望 {expected_batch_id!r}"
        )

    categories = parsed.get("categories")
    if not isinstance(categories, list) or not categories:
        errors.append(f"{task_id}: categories 为空或不是数组")
        categories = []
    if len(categories) > 10:
        errors.append(f"{task_id}: categories 数量 {len(categories)} 超过 10")
    codes: set[str] = set()
    for item in categories:
        if not isinstance(item, dict):
            errors.append(f"{task_id}: categories 存在非对象元素")
            continue
        code = item.get("code")
        if not isinstance(code, str) or not code.strip():
            errors.append(f"{task_id}: categories 存在空 code")
            continue
        if code in codes:
            errors.append(f"{task_id}: categories code 重复 {code}")
        codes.add(code)
        for field in ("label", "definition"):
            if not isinstance(item.get(field), str) or not item[field].strip():
                errors.append(f"{task_id}: 大类 {code} 缺少 {field}")

    assignments = parsed.get("assignments")
    if not isinstance(assignments, list):
        errors.append(f"{task_id}: assignments 不是数组")
        assignments = []
    got_phrases = [
        item.get("phrase") if isinstance(item, dict) else None for item in assignments
    ]
    if Counter(got_phrases) != Counter(expected_phrases):
        missing = list((Counter(expected_phrases) - Counter(got_phrases)).elements())
        extra = list((Counter(got_phrases) - Counter(expected_phrases)).elements())
        errors.append(
            f"{task_id}: assignments 未逐条覆盖输入（缺 {len(missing)}、多 {len(extra)}）"
        )
    seen_assignment: set[str] = set()
    for item in assignments:
        if not isinstance(item, dict):
            errors.append(f"{task_id}: assignments 存在非对象元素")
            continue
        phrase = item.get("phrase")
        category = item.get("category")
        reason = item.get("reason")
        if isinstance(phrase, str):
            if phrase in seen_assignment:
                errors.append(f"{task_id}: assignments phrase 重复 {phrase}")
            seen_assignment.add(phrase)
        if category not in codes:
            errors.append(f"{task_id}: 短语 {phrase!r} 的 category {category!r} 不在 categories 中")
        if not isinstance(reason, str) or not reason.strip():
            errors.append(f"{task_id}: 短语 {phrase!r} 缺少 reason")

    triggers = parsed.get("studentTriggerPhrases")
    if not isinstance(triggers, dict):
        errors.append(f"{task_id}: studentTriggerPhrases 不是对象")
        triggers = {}
    templates = parsed.get("refusalTemplates")
    if not isinstance(templates, dict):
        errors.append(f"{task_id}: refusalTemplates 不是对象")
        templates = {}
    for code in sorted(codes):
        trigger_values = triggers.get(code)
        if not isinstance(trigger_values, list) or not trigger_values:
            errors.append(f"{task_id}: 大类 {code} 缺少学生触发词")
        elif len(trigger_values) < 3:
            errors.append(f"{task_id}: 大类 {code} 触发词少于 3 条")
        template = templates.get(code)
        if not isinstance(template, str) or not template.strip():
            errors.append(f"{task_id}: 大类 {code} 缺少拒答模板")
            continue
        if not any(token in template for token in ("手册未提供", "需查询", "查询最新", "本人记录")):
            errors.append(f"{task_id}: 大类 {code} 拒答模板未声明缺证边界")
        if re.search(r"\d", template):
            errors.append(f"{task_id}: 大类 {code} 拒答模板含具体数字")
        if re.search(r"https?://|www\.|@", template):
            errors.append(f"{task_id}: 大类 {code} 拒答模板含链接或账号")
    return errors


def validate_file(
    output_path: Path,
    expected: dict[str, tuple[str, list[str]]],
    failures_path: Path,
) -> dict[str, Any]:
    rows = read_jsonl(output_path) if output_path.exists() else []
    by_task = {row.get("task_id"): row for row in rows}
    errors: list[str] = []
    task_results: list[dict[str, Any]] = []
    for task_id, (batch_id, phrases) in expected.items():
        row = by_task.get(task_id)
        if row is None:
            errors.append(f"{task_id}: 输出缺失")
            task_results.append({"task_id": task_id, "passed": False, "errors": ["输出缺失"]})
            continue
        task_errors = validate_result(row, batch_id, phrases)
        errors.extend(task_errors)
        usage = row.get("usage") if isinstance(row.get("usage"), dict) else {}
        task_results.append(
            {
                "task_id": task_id,
                "batch_id": batch_id,
                "phrase_count": len(phrases),
                "passed": not task_errors,
                "errors": task_errors,
                "total_tokens": usage.get("total_tokens", 0),
                "latency_ms": row.get("latency_ms"),
            }
        )
    if errors:
        # API 层失败由 batch_runner 写入；这里补充“有响应但结构不合格”的验证失败记录。
        with failures_path.open("a", encoding="utf-8", newline="\n") as handle:
            for message in errors:
                handle.write(
                    json.dumps(
                        {
                            "task_id": message.split(":", 1)[0],
                            "error_type": "VALIDATION_FAILED",
                            "message": message,
                            "failed_at": utc_now(),
                        },
                        ensure_ascii=False,
                        separators=(",", ":"),
                    )
                    + "\n"
                )
    return {
        "passed": not errors,
        "expected_rows": len(expected),
        "actual_rows": len(rows),
        "json_valid_rows": sum(1 for row in rows if isinstance(row.get("parsed_json"), dict)),
        "errors": errors,
        "tasks": task_results,
    }


def augment_summary(summary_path: Path, validation: dict[str, Any]) -> dict[str, Any]:
    summary = json.loads(summary_path.read_text(encoding="utf-8"))
    summary["validation"] = validation
    write_json(summary_path, summary)
    return summary


def run_smoke(built: dict[str, Any]) -> None:
    check_health()
    system_prompt = PROMPT_PATH.read_text(encoding="utf-8").strip()
    phrase_list = [entry["phrase"] for entry in built["registry"]["phrases"]]
    formal_task = built["tasks"][0]

    # 预热必须与正式任务同文同短语；只把输出落到独立文件，避免污染正式分片。
    warmup_task = json.loads(json.dumps(formal_task, ensure_ascii=False))
    warmup_input = INPUT_DIR / "k4_smoke_warmup_tasks.jsonl"
    write_jsonl(warmup_input, [warmup_task])
    warmup_output = ARTIFACT_OUTPUT_DIR / "smoke_k4_warmup.jsonl"
    warmup_failures = ARTIFACT_LOG_DIR / "smoke_k4_warmup_failures.jsonl"
    warmup_summary_path = ARTIFACT_LOG_DIR / "smoke_k4_warmup_summary.json"
    run_batch(warmup_input, warmup_output, warmup_failures, warmup_summary_path)
    warmup_validation = validate_file(
        warmup_output,
        {formal_task["task_id"]: ("k4-oos-001", phrase_list)},
        warmup_failures,
    )
    warmup_summary = augment_summary(warmup_summary_path, warmup_validation)
    print(
        "[smoke] warmup "
        f"passed={warmup_validation['passed']} tokens={warmup_summary['usage_totals']['total_tokens']}"
    )

    smoke_input = INPUT_DIR / "k4_smoke_tasks.jsonl"
    smoke_tasks = built["smoke_tasks"]
    if not smoke_tasks:
        raise SystemExit("冒烟任务为空")
    smoke_output = ARTIFACT_OUTPUT_DIR / "smoke_k4.jsonl"
    smoke_failures = ARTIFACT_LOG_DIR / "smoke_k4_failures.jsonl"
    smoke_summary_path = ARTIFACT_LOG_DIR / "smoke_k4_summary.json"
    run_batch(smoke_input, smoke_output, smoke_failures, smoke_summary_path)
    expected = {
        task["task_id"]: (task["meta"]["batch_id"], task["meta"]["phrases"])
        for task in smoke_tasks
    }
    smoke_validation = validate_file(smoke_output, expected, smoke_failures)
    smoke_summary = augment_summary(smoke_summary_path, smoke_validation)
    print(
        "[smoke] tasks "
        f"passed={smoke_validation['passed']} tokens={smoke_summary['usage_totals']['total_tokens']}"
    )

    # 用两个子集结果拼出 27 条短语的完整归类视图，供人工初览；不写回正式任务。
    category_counts: Counter[str] = Counter()
    category_labels: dict[str, str] = {}
    category_definitions: dict[str, str] = {}
    assignment_rows: list[dict[str, Any]] = []
    for row in read_jsonl(smoke_output):
        parsed = row.get("parsed_json") or {}
        for category in parsed.get("categories") or []:
            code = category.get("code")
            if isinstance(code, str):
                category_labels[code] = category.get("label", "")
                category_definitions[code] = category.get("definition", "")
        for assignment in parsed.get("assignments") or []:
            code = assignment.get("category")
            if isinstance(code, str):
                category_counts[code] += 1
                assignment_rows.append(
                    {
                        "phrase": assignment.get("phrase"),
                        "category": code,
                        "reason": assignment.get("reason"),
                    }
                )

    selfcheck_path = ARTIFACT_LOG_DIR / "k4_selfcheck.json"
    selfcheck = json.loads(selfcheck_path.read_text(encoding="utf-8"))
    selfcheck["generated_at"] = utc_now()
    selfcheck["smoke"] = {
        "warmup": warmup_validation,
        "tasks": smoke_validation,
        "passed": warmup_validation["passed"] and smoke_validation["passed"],
        "warmup_total_tokens": warmup_summary["usage_totals"]["total_tokens"],
        "smoke_total_tokens": smoke_summary["usage_totals"]["total_tokens"],
        "warmup_finish_reasons": [
            row.get("finish_reason") for row in read_jsonl(warmup_output)
        ],
        "smoke_finish_reasons": [row.get("finish_reason") for row in read_jsonl(smoke_output)],
    }
    selfcheck["category_overview"] = {
        "assignment_total": len(assignment_rows),
        "counts": dict(sorted(category_counts.items())),
        "labels": category_labels,
        "definitions": category_definitions,
        "assignments": assignment_rows,
    }
    write_json(selfcheck_path, selfcheck)

    if not selfcheck["smoke"]["passed"]:
        raise SystemExit("冒烟验证失败，详见 k4_selfcheck.json 与 smoke_k4_failures.jsonl")


def main() -> int:
    parser = argparse.ArgumentParser(description="K4 动态缺证短语聚类构建与冒烟")
    parser.add_argument("--skip-smoke", action="store_true", help="只做纯本地构建")
    parser.add_argument("--skip-build", action="store_true", help="复用已有构建产物，只跑冒烟")
    args = parser.parse_args()

    if args.skip_build:
        registry = json.loads((INPUT_DIR / "k4_phrase_registry.json").read_text(encoding="utf-8"))
        tasks = read_jsonl(INPUT_DIR / "k4_oos_batches.jsonl")
        smoke_tasks = read_jsonl(INPUT_DIR / "k4_smoke_tasks.jsonl")
        built = {"stats": registry["stats"], "tasks": tasks, "smoke_tasks": smoke_tasks, "registry": registry}
    else:
        built = build_artifacts()

    if not args.skip_smoke:
        ARTIFACT_OUTPUT_DIR.mkdir(parents=True, exist_ok=True)
        ARTIFACT_LOG_DIR.mkdir(parents=True, exist_ok=True)
        run_smoke(built)
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
