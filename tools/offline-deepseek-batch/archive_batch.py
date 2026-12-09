#!/usr/bin/env python3
"""DeepSeek 离线批次归档：生成 ARCHIVE_MANIFEST.json 与 BATCH_HANDOFF.md。

只扫描 artifacts/deepseek-batch-<日期>/ 内的文件，输出相对路径、大小、行数和
SHA-256；token 账本来自 logs 下的 *summary*.json。清单不复制任何文件内容，
并按文件名跳过 .env/密钥类文件，避免把凭证写进归档。
"""

from __future__ import annotations

import argparse
import fnmatch
import hashlib
import json
import os
import re
import subprocess
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Iterable

ROOT = Path(__file__).resolve().parents[2]
BATCH_DIR = ROOT / "artifacts" / "deepseek-batch-20261204"
ISOLATION_POLICY = "STAGING_ONLY_NO_LIVE_INDEX_OR_FROZEN_SET_WRITE"
TOKEN_KEYS = (
    "prompt_tokens",
    "completion_tokens",
    "total_tokens",
    "prompt_cache_hit_tokens",
)
MAX_LINE_COUNT_BYTES = 10 * 1024 * 1024
SECRET_PATTERNS = (
    ".env", ".env.*", "*.env", "*.env.*", "*.pem", "*.key", "*.p12", "*.pfx", "*.jks",
    "*.keystore", "id_rsa*", "id_dsa*", "id_ecdsa*", "id_ed25519*",
    "*credential*", "*secret*", "*password*", "*passwd*", ".netrc", ".npmrc",
    "*.pgpass",
)
FINAL_STAGE4_FILES = {
    "outputs/handbook_2025_clause_metadata.jsonl",
    "outputs/stage4a_summary.md",
    "outputs/offline_retrieval_queries_2025.jsonl",
    "outputs/stage4b_summary.md",
}


def utc_now() -> str:
    return datetime.now(timezone.utc).isoformat(timespec="seconds").replace("+00:00", "Z")


def md_cell(value: Any) -> str:
    return str(value).replace("|", "\\|").replace("\n", " ")


def load_git_head(repo_root: Path) -> str:
    try:
        result = subprocess.run(
            ["git", "rev-parse", "--short", "HEAD"],
            cwd=repo_root,
            check=True,
            capture_output=True,
            text=True,
            timeout=10,
        )
    except (OSError, subprocess.SubprocessError) as exc:
        raise SystemExit(f"无法读取 git HEAD：{exc}") from exc
    head = result.stdout.strip()
    if not head:
        raise SystemExit("git rev-parse --short HEAD 返回空值")
    return head


def is_secret_like(name: str) -> bool:
    lowered = name.casefold()
    return any(fnmatch.fnmatch(lowered, pattern) for pattern in SECRET_PATTERNS)


def is_probably_binary(sample: bytes) -> bool:
    if not sample:
        return False
    if b"\x00" in sample:
        return True
    try:
        sample.decode("utf-8")
    except UnicodeDecodeError as exc:
        # 8 KiB 采样可能截断多字节字符，只把“非末尾”的解码失败当作二进制。
        if exc.start >= max(0, len(sample) - 3) and exc.reason == "unexpected end of data":
            return False
        return True
    control = sum(1 for byte in sample if byte < 9 or (13 < byte < 32))
    return (control / len(sample)) > 0.05


def inspect_file(path: Path, max_line_bytes: int) -> dict[str, Any]:
    size = path.stat().st_size
    digest = hashlib.sha256()
    count_lines = True
    newlines = 0
    last_byte = b""
    seen = 0

    with path.open("rb") as handle:
        sample = handle.read(8192)
        count_lines = (not is_probably_binary(sample)) and size <= max_line_bytes
        digest.update(sample)
        seen += len(sample)
        if count_lines:
            newlines += sample.count(b"\n")
            if sample:
                last_byte = sample[-1:]
        while True:
            chunk = handle.read(1024 * 1024)
            if not chunk:
                break
            digest.update(chunk)
            seen += len(chunk)
            if count_lines:
                newlines += chunk.count(b"\n")
                last_byte = chunk[-1:]
                if seen > max_line_bytes:
                    count_lines = False

    lines = None
    if count_lines:
        lines = newlines + (1 if last_byte and last_byte != b"\n" else 0)
    return {"bytes": size, "lines": lines, "sha256": digest.hexdigest()}


def collect_files(
    batch_dir: Path,
    excluded_paths: Iterable[Path],
    max_line_bytes: int,
) -> tuple[list[dict[str, Any]], dict[str, int]]:
    excluded = {path.resolve() for path in excluded_paths}
    files: list[dict[str, Any]] = []
    skipped_secret = 0
    skipped_symlink = 0
    line_count_skipped = 0

    for path in sorted(batch_dir.rglob("*")):
        if path.is_symlink():
            skipped_symlink += 1
            continue
        if not path.is_file():
            continue
        if path.resolve() in excluded:
            continue
        if is_secret_like(path.name):
            # 只统计跳过数量，不把疑似密钥文件名写进清单。
            skipped_secret += 1
            continue
        rel = path.relative_to(batch_dir).as_posix()
        info = inspect_file(path, max_line_bytes)
        if info["lines"] is None:
            line_count_skipped += 1
        files.append({
            "path": rel,
            "bytes": info["bytes"],
            "lines": info["lines"],
            "sha256": info["sha256"],
        })

    return files, {
        "skippedSecretLikeFiles": skipped_secret,
        "skippedSymlinks": skipped_symlink,
        "lineCountSkipped": line_count_skipped,
    }


def _as_int(value: Any) -> int:
    if isinstance(value, bool):
        return 0
    if isinstance(value, int):
        return value
    if isinstance(value, float):
        return int(value)
    if isinstance(value, str):
        try:
            return int(value)
        except ValueError:
            return 0
    return 0


def walk_usage(value: Any, found: list[dict[str, Any]]) -> None:
    if isinstance(value, dict):
        usage = value.get("usage_totals")
        if isinstance(usage, dict):
            found.append(usage)
        for key, child in value.items():
            if key != "usage_totals":
                walk_usage(child, found)
    elif isinstance(value, list):
        for child in value:
            walk_usage(child, found)


def summary_family(name: str) -> str:
    """把同一批次的 run1/retry 摘要归到同一家族，便于识别重复计入。"""
    stem = name[:-5] if name.endswith(".json") else name
    stem = re.sub(r"_run\d+$", "", stem)
    stem = re.sub(r"_retry$", "", stem)
    return stem


def is_aggregate_summary(name: str) -> bool:
    stem = name[:-5] if name.endswith(".json") else name
    return stem == "run_summary" or stem.endswith("_generation_summary")


EXT_FINAL_OUTPUTS = (
    "e1_raw.jsonl",
    "e2_raw.jsonl",
    "e3a_shard_01.jsonl",
    "e3a_shard_02.jsonl",
    "e3a_shard_03.jsonl",
    "e3a_shard_04.jsonl",
    "e3b_raw.jsonl",
    "e4_shard_01.jsonl",
    "e4_shard_02.jsonl",
    "e4_shard_03.jsonl",
    "e4_shard_04.jsonl",
    "e5a_raw.jsonl",
    "e5b_raw.jsonl",
    "e6_raw.jsonl",
)


def build_ext_output_ledger(batch_dir: Path) -> dict[str, int]:
    """从最终 E1–E6 输出行统计 OpenCode Go 实际成功调用的 Token。"""
    totals = {key: 0 for key in TOKEN_KEYS}
    output_dir = batch_dir / "outputs" / "ext"
    for name in EXT_FINAL_OUTPUTS:
        path = output_dir / name
        if not path.is_file():
            continue
        try:
            with path.open(encoding="utf-8") as handle:
                for line in handle:
                    if not line.strip():
                        continue
                    try:
                        row = json.loads(line)
                    except json.JSONDecodeError:
                        continue
                    usage = row.get("usage") if isinstance(row, dict) else None
                    if not isinstance(usage, dict):
                        continue
                    for key in TOKEN_KEYS:
                        totals[key] += _as_int(usage.get(key))
        except OSError:
            continue
    return totals


def summary_channel(rel: str) -> str:
    """区分官方 402 半成品、限流重试与 OpenCode Go 最终账本。"""
    lowered = rel.casefold()
    if "_official_402_partial" in lowered:
        return "official402Partial"
    if "_rate_limit_attempt" in lowered:
        return "rateLimitAttempts"
    if "/ext/" in lowered:
        return "opencodeGoFinal"
    return "stage1To4Legacy"


def build_token_ledger(log_dir: Path, batch_dir: Path) -> dict[str, Any]:
    totals = {key: 0 for key in TOKEN_KEYS}
    summary_files: list[dict[str, Any]] = []
    errors: list[dict[str, str]] = []
    entries: list[dict[str, Any]] = []

    if log_dir.is_dir():
        for path in sorted(log_dir.rglob("*summary*.json")):
            if not path.is_file() or path.is_symlink():
                continue
            rel = path.relative_to(batch_dir).as_posix()
            try:
                data = json.loads(path.read_text(encoding="utf-8"))
            except (OSError, UnicodeDecodeError, json.JSONDecodeError) as exc:
                errors.append({"path": rel, "error": type(exc).__name__})
                entry = {
                    "path": rel,
                    "usage_totals": {key: 0 for key in TOKEN_KEYS},
                    "usage_occurrences": 0,
                    "error": type(exc).__name__,
                    "family": summary_family(path.name),
                    "channel": summary_channel(rel),
                    "aggregateSnapshot": is_aggregate_summary(path.name),
                    "countedInDeduplicatedTotals": False,
                    "deduplicationReason": "PARSE_ERROR",
                }
                summary_files.append(entry)
                entries.append(entry)
                continue
            occurrences: list[dict[str, Any]] = []
            walk_usage(data, occurrences)
            usage = {
                key: sum(_as_int(item.get(key)) for item in occurrences)
                for key in TOKEN_KEYS
            }
            entry = {
                "path": rel,
                "usage_totals": usage,
                "usage_occurrences": len(occurrences),
                "family": summary_family(path.name),
                "channel": summary_channel(rel),
                "aggregateSnapshot": is_aggregate_summary(path.name),
            }
            if not occurrences:
                entry["note"] = "NO_USAGE_TOTALS"
            summary_files.append(entry)
            entries.append(entry)
            for key in TOKEN_KEYS:
                totals[key] += usage[key]

    # 字面累计（totals）满足“累计所有 summary 文件”的口径；去重口径排除聚合快照，
    # 并让同一家族（例如 full / full_run1 / full_retry）只取 token 最多的权威一次，
    # 因为最终摘要通常已经包含重试消耗，直接相加会把真实花费放大数倍。
    families: dict[str, list[dict[str, Any]]] = {}
    for entry in entries:
        if entry["aggregateSnapshot"] or entry.get("error"):
            entry["countedInDeduplicatedTotals"] = False
            entry["deduplicationReason"] = (
                "PARSE_ERROR" if entry.get("error") else "AGGREGATE_SNAPSHOT"
            )
            continue
        families.setdefault(entry["family"], []).append(entry)
    for family_entries in families.values():
        chosen = max(
            family_entries,
            key=lambda item: (item["usage_totals"]["total_tokens"], item["path"]),
        )
        for entry in family_entries:
            if entry is chosen:
                entry["countedInDeduplicatedTotals"] = True
            else:
                entry["countedInDeduplicatedTotals"] = False
                entry["deduplicationReason"] = f"SUPERSEDED_BY: {chosen['path']}"

    deduplicated_totals = {key: 0 for key in TOKEN_KEYS}
    for entry in entries:
        if entry.get("countedInDeduplicatedTotals"):
            for key in TOKEN_KEYS:
                deduplicated_totals[key] += entry["usage_totals"][key]

    by_channel: dict[str, dict[str, int]] = {}
    for entry in entries:
        channel = entry.get("channel", "unknown")
        bucket = by_channel.setdefault(channel, {key: 0 for key in TOKEN_KEYS})
        for key in TOKEN_KEYS:
            bucket[key] += entry["usage_totals"][key]

    # 最终账本以 E1–E6 输出行的 usage 为准：重试 summary 只覆盖最后一段，
    # 会把前几轮已成功落盘的 Token 漏掉。
    ext_output_totals = build_ext_output_ledger(batch_dir)
    if any(ext_output_totals.values()):
        by_channel["opencodeGoFinal"] = ext_output_totals

    note = (
        "totals 按 logs 下所有 *summary*.json 中出现的 usage_totals 字面累计；"
        "聚合快照（如 run_summary.json、stage2_generation_summary.json）"
        "和重试/最终摘要可能重复计入，审计时以 summaryFiles 明细为准。"
        "deduplicatedTotals 排除聚合快照，并按同一运行家族只取 total_tokens 最大的一次，"
        "作为实际花费的参考口径。"
    )
    return {
        "totals": totals,
        "deduplicatedTotals": deduplicated_totals,
        "byChannel": by_channel,
        "opencodeGoFinal": by_channel.get("opencodeGoFinal", {}),
        "official402Partial": by_channel.get("official402Partial", {}),
        "summaryFiles": summary_files,
        "errors": errors,
        "note": note,
    }


def stage_of(rel: str) -> int:
    lowered = rel.casefold()
    if "stage4" in lowered or rel in FINAL_STAGE4_FILES:
        return 4
    if "stage3" in lowered:
        return 3
    if "stage2" in lowered:
        return 2
    if ("stage1" in lowered or "smoke" in lowered or "run_summary" in lowered
            or "chunks_2025" in lowered or "handbook_2025_chunks" in lowered
            or "export_manifest" in lowered or "mock_server" in lowered):
        return 1
    return 0


def file_table(files: list[dict[str, Any]]) -> list[str]:
    if not files:
        return ["（无）"]
    lines = [
        "| 相对路径 | 字节 | 行数 | SHA-256（前 16 位） |",
        "| --- | ---: | ---: | --- |",
    ]
    for item in sorted(files, key=lambda row: row["path"]):
        line_count = "—" if item["lines"] is None else f"{item['lines']:,}"
        lines.append(
            f"| `{md_cell(item['path'])}` | {item['bytes']:,} | {line_count} | "
            f"`{item['sha256'][:16]}…` |"
        )
    return lines


def build_handoff(
    manifest: dict[str, Any],
    batch_dir: Path,
    manifest_path: Path,
    handoff_path: Path,
) -> str:
    files = manifest["files"]
    by_stage: dict[int, list[dict[str, Any]]] = {0: [], 1: [], 2: [], 3: [], 4: []}
    for item in files:
        by_stage[stage_of(item["path"])].append(item)

    try:
        batch_rel = batch_dir.relative_to(ROOT).as_posix()
    except ValueError:
        batch_rel = str(batch_dir)
    try:
        manifest_rel = manifest_path.relative_to(batch_dir).as_posix()
    except ValueError:
        manifest_rel = manifest_path.name
    try:
        handoff_rel = handoff_path.relative_to(batch_dir).as_posix()
    except ValueError:
        handoff_rel = handoff_path.name
    file_map = {item["path"]: item for item in files}

    lines: list[str] = [
        "# DeepSeek 离线批处理交付说明",
        "",
        f"- 批次：`{manifest['batchId']}`",
        f"- 归档时间：{manifest['archivedAt']}",
        f"- Git HEAD：`{manifest['gitHead']}`",
        f"- 隔离策略：`{manifest['isolationPolicy']}`",
        f"- 扫描统计：{manifest['scanSummary']['fileCount']} 个文件、"
        f"{manifest['scanSummary']['totalBytes']:,} 字节；跳过疑似密钥文件 "
        f"{manifest['scanSummary']['skippedSecretLikeFiles']} 个、符号链接 "
        f"{manifest['scanSummary']['skippedSymlinks']} 个。",
        "",
        "## 一句话目的",
        "",
        "在隔离的离线暂存区内，用 DeepSeek 批处理把 2025 版学生手册的 1,281 条"
        "切片加工为条款元数据与离线检索 query，并留下可审计的文件与 token 账本。",
        "",
        "## 阶段 1-4 产物清单",
        "",
        "| 阶段 | 文件数 | 字节数 |",
        "| --- | ---: | ---: |",
    ]
    for stage in (1, 2, 3, 4, 0):
        label = {1: "阶段 1：切片导出与批处理基础设施",
                 2: "阶段 2：评测集候选扩充与确定性清洗",
                 3: "阶段 3：Wave 3 产物",
                 4: "阶段 4：条款元数据与离线检索 query",
                 0: "其他/基础设施"}[stage]
        stage_files = by_stage[stage]
        lines.append(
            f"| {label} | {len(stage_files)} | {sum(item['bytes'] for item in stage_files):,} |"
        )

    stage_titles = {
        1: "### 阶段 1：切片导出与批处理基础设施",
        2: "### 阶段 2：评测集候选扩充与确定性清洗",
        3: "### 阶段 3：Wave 3 产物（以实际落盘文件为准）",
        4: "### 阶段 4：条款元数据与离线检索 query",
        0: "### 其他/基础设施",
    }
    for stage in (1, 2, 3, 4, 0):
        if stage == 0 and not by_stage[0]:
            continue
        lines += ["", stage_titles[stage], ""]
        if by_stage[stage]:
            lines += file_table(by_stage[stage])
        else:
            lines.append("（本阶段未发现文件；若为阶段 3/4，请先确认 Wave 3 是否已落盘。）")

    lines += [
        "",
        "## 如何复现关键命令",
        "",
        "```bash",
        "cd " + str(ROOT),
        "",
        "# 阶段 1：从已核验手册 JSON 导出 2025 切片（离线；不写 PG16）",
        "python3 tools/offline-deepseek-batch/export_chunks_2025.py \\",
        "  --source handbook-json \\",
        f"  --handbook-json {batch_rel}/inputs/handbook_2025_chunks.json",
        "",
        "# 阶段 2：构造任务、批处理、四道确定性清洗（2B/2C 同理替换前缀）",
        "python3 tools/offline-deepseek-batch/build_stage2_inputs.py",
        "# 运行 batch_runner 前由当前 shell 提供 DEEPSEEK_API_KEY，不写入本目录。",
        "python3 tools/offline-deepseek-batch/batch_runner.py \\",
        f"  --input {batch_rel}/inputs/stage2a_colloquial_proviso.jsonl \\",
        f"  --output {batch_rel}/outputs/stage2a_full.jsonl \\",
        f"  --failures {batch_rel}/outputs/stage2a_full_failures.jsonl \\",
        f"  --summary {batch_rel}/logs/stage2a_full_summary.json \\",
        "  --concurrency 8 --json-mode --temperature 0.4 --max-tokens 2400 \\",
        "  --budget-max-tokens 2000000",
        "python3 tools/offline-deepseek-batch/post_filter.py",
        "",
        "# 阶段 3/4：分片由 Wave 3 用 batch_runner.py 生成；4A/4B 输入分片可这样构造",
        "python3 tools/offline-deepseek-batch/build_stage4a_shards.py",
        "python3 tools/offline-deepseek-batch/build_stage4b_shards.py",
        "",
        "# 阶段 4：合并与硬校验",
        "python3 tools/offline-deepseek-batch/merge_stage4.py --target 4a",
        "python3 tools/offline-deepseek-batch/merge_stage4.py --target 4b",
        "",
        "# 归档：重建本说明与 ARCHIVE_MANIFEST.json",
        "python3 tools/offline-deepseek-batch/archive_batch.py",
        "",
        "# 语法自检",
        "python3 -m py_compile tools/offline-deepseek-batch/merge_stage4.py \\",
        "  tools/offline-deepseek-batch/archive_batch.py",
        "```",
        "",
        "## 已知边界",
        "",
        "- 所有模型产物仍是 AI 草稿，`review_status=AI_DRAFT_PENDING_HUMAN_REVIEW`；未经人工复核，不代表语义正确或可直接上线。",
        "- 本批只写 `artifacts/` 暂存区；没有写入正式仓的 `knowledge/src/`、`docs/product/`、`docs/agent/` 或 `docs/engineering-ledger/evidence/`。",
        "- 没有写入 PG16、没有建立 live index、没有修改 frozen set；"
        f"因此隔离策略固定为 `{ISOLATION_POLICY}`。",
        "- 阶段 4B 的中文 2-gram Jaccard 只是词面泄漏提示，不能替代语义判断；检索效果与盲评仍待人工。",
        "- `tokenLedger` 按 summary 文件字面累计；聚合快照和重试摘要可能重复计入，"
        "审计时请以 `summaryFiles` 逐文件明细为准。mock smoke 的 usage 也会被计入（若存在）。",
        "- 缺失分片时合并脚本会显式报 `PARTIAL`/缺失清单；部分合并不得当作 1,281 条全量资产。",
        "- 3B 最终聚类 9 条对应 7 个唯一题目：`PR4-S08/S08`、`PR4-X07/X07` 是同题不同失败侧面，不能按 9 个独立题目计算分母。",
        "- `tokenLedger.byChannel` 将官方 DeepSeek 402 半成品、限流重试和 OpenCode Go 最终账本分开列示；"
        "`opencodeGoFinal` 才是本轮 E1–E6 的最终账本。",
        "",
        "## 关键文件索引",
        "",
    ]

    key_files = [
        ("输入切片", "inputs/chunks_2025.jsonl"),
        ("导出清单", "logs/export_manifest.json"),
        ("阶段 2 清洗候选", "outputs/stage2_filtered_candidates.jsonl"),
        ("阶段 2 清洗报告", "outputs/stage2_filter_report.md"),
        ("阶段 4A 条款元数据", "outputs/handbook_2025_clause_metadata.jsonl"),
        ("阶段 4A 合并报告", "outputs/stage4a_summary.md"),
        ("阶段 4B 离线检索 Query", "outputs/offline_retrieval_queries_2025.jsonl"),
        ("阶段 4B 合并报告", "outputs/stage4b_summary.md"),
    ]
    lines += [
        "| 用途 | 相对路径 | 字节 | 行数 | SHA-256（前 16 位） |",
        "| --- | --- | ---: | ---: | --- |",
    ]
    for label, rel in key_files:
        item = file_map.get(rel)
        if item is None:
            continue
        line_count = "—" if item["lines"] is None else f"{item['lines']:,}"
        lines.append(
            f"| {label} | `{md_cell(rel)}` | {item['bytes']:,} | {line_count} | "
            f"`{item['sha256'][:16]}…` |"
        )
    manifest_sha = hashlib.sha256(manifest_path.read_bytes()).hexdigest() if manifest_path.is_file() else ""
    lines.append(
        f"| 归档清单 | `{manifest_rel}` | {manifest_path.stat().st_size:,} | — | "
        f"`{manifest_sha[:16]}…` |" if manifest_sha else
        f"| 归档清单 | `{manifest_rel}` | — | — | — |"
    )
    lines.append(f"| 交付说明 | `{handoff_rel}` | — | — | （本文件，不写入自身哈希） |")

    lines += [
        "",
        "## Token 账本（按 summary 文件字面累计）",
        "",
    ]
    ledger = manifest["tokenLedger"]
    summary_files = ledger.get("summaryFiles") or []
    if summary_files:
        by_channel = ledger.get("byChannel") or {}
        if by_channel:
            lines += [
                "### 分通道合计",
                "",
                "| 通道 | prompt_tokens | completion_tokens | total_tokens | prompt_cache_hit_tokens |",
                "| --- | ---: | ---: | ---: | ---: |",
            ]
            for channel in sorted(by_channel):
                usage = by_channel[channel]
                lines.append(
                    f"| `{channel}` | {usage.get('prompt_tokens', 0):,} | "
                    f"{usage.get('completion_tokens', 0):,} | {usage.get('total_tokens', 0):,} | "
                    f"{usage.get('prompt_cache_hit_tokens', 0):,} |"
                )
            lines += [""]
        lines += [
            "| Summary 文件 | prompt_tokens | completion_tokens | total_tokens | prompt_cache_hit_tokens |",
            "| --- | ---: | ---: | ---: | ---: |",
        ]
        for entry in summary_files:
            usage = entry.get("usage_totals") or {}
            lines.append(
                f"| `{md_cell(entry['path'])}` | {usage.get('prompt_tokens', 0):,} | "
                f"{usage.get('completion_tokens', 0):,} | {usage.get('total_tokens', 0):,} | "
                f"{usage.get('prompt_cache_hit_tokens', 0):,} |"
            )
        totals = ledger["totals"]
        lines.append(
            f"| **合计（字面累计）** | **{totals.get('prompt_tokens', 0):,}** | "
            f"**{totals.get('completion_tokens', 0):,}** | "
            f"**{totals.get('total_tokens', 0):,}** | "
            f"**{totals.get('prompt_cache_hit_tokens', 0):,}** |"
        )
        dedup = ledger.get("deduplicatedTotals") or {}
        lines += [
            "",
            f"> 去重参考合计：prompt_tokens={dedup.get('prompt_tokens', 0):,}、"
            f"completion_tokens={dedup.get('completion_tokens', 0):,}、"
            f"total_tokens={dedup.get('total_tokens', 0):,}、"
            f"prompt_cache_hit_tokens={dedup.get('prompt_cache_hit_tokens', 0):,}。"
            "该口径排除聚合快照，并按同一运行家族只取 total_tokens 最大的一次。",
        ]
    else:
        lines.append("（未发现 `logs/*summary*.json`。）")
    lines += [
        "",
        f"> 口径说明：{ledger.get('note', '')}",
        "",
        "---",
        "",
        f"本说明由 `tools/offline-deepseek-batch/archive_batch.py` 于 {manifest['archivedAt']} 生成；"
        f"文件级哈希与完整清单见 `{manifest_rel}`。",
        "",
    ]
    return "\n".join(lines)


def write_json_atomic(path: Path, payload: dict[str, Any]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_name(path.name + ".tmp")
    tmp.write_text(json.dumps(payload, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    os.replace(tmp, path)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(
        description="生成 DeepSeek 离线批次的 ARCHIVE_MANIFEST.json 与 BATCH_HANDOFF.md"
    )
    parser.add_argument(
        "--batch-dir", type=Path, default=BATCH_DIR,
        help=f"批次目录，默认 {BATCH_DIR}",
    )
    parser.add_argument(
        "--manifest", type=Path, default=None,
        help="归档清单路径，默认 <batch-dir>/ARCHIVE_MANIFEST.json",
    )
    parser.add_argument(
        "--handoff", type=Path, default=None,
        help="交付说明路径，默认 <batch-dir>/BATCH_HANDOFF.md",
    )
    parser.add_argument(
        "--batch-id", default=None,
        help="批次 ID，默认取批次目录名",
    )
    parser.add_argument(
        "--max-line-count-bytes", type=int, default=MAX_LINE_COUNT_BYTES,
        help=f"超过该字节数的文件 lines 记为 null，默认 {MAX_LINE_COUNT_BYTES}",
    )
    args = parser.parse_args(argv)

    batch_dir = args.batch_dir.resolve()
    if not batch_dir.is_dir():
        raise SystemExit(f"批次目录不存在：{batch_dir}")
    manifest_path = (args.manifest or batch_dir / "ARCHIVE_MANIFEST.json").resolve()
    handoff_path = (args.handoff or batch_dir / "BATCH_HANDOFF.md").resolve()

    files, scan_stats = collect_files(
        batch_dir,
        excluded_paths=(manifest_path, handoff_path),
        max_line_bytes=args.max_line_count_bytes,
    )
    token_ledger = build_token_ledger(batch_dir / "logs", batch_dir)
    git_head = load_git_head(ROOT)
    batch_id = args.batch_id or batch_dir.name

    manifest = {
        "batchId": batch_id,
        "archivedAt": utc_now(),
        "gitHead": git_head,
        "isolationPolicy": ISOLATION_POLICY,
        "files": files,
        "tokenLedger": token_ledger,
        "scanSummary": {
            "fileCount": len(files),
            "totalBytes": sum(item["bytes"] for item in files),
            **scan_stats,
        },
    }

    write_json_atomic(manifest_path, manifest)
    handoff_path.parent.mkdir(parents=True, exist_ok=True)
    handoff_path.write_text(
        build_handoff(manifest, batch_dir, manifest_path, handoff_path) + "\n",
        encoding="utf-8",
    )

    print(json.dumps({
        "batchId": batch_id,
        "gitHead": git_head,
        "manifest": str(manifest_path),
        "handoff": str(handoff_path),
        "files": len(files),
        "totalBytes": manifest["scanSummary"]["totalBytes"],
        "tokenTotals": token_ledger["totals"],
        "tokenDeduplicatedTotals": token_ledger["deduplicatedTotals"],
        "summaryFiles": len(token_ledger["summaryFiles"]),
    }, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
