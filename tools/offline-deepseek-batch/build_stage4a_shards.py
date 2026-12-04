#!/usr/bin/env python3
"""构造阶段 4A 全量切片元信息抽取分片。

1,281 条切片按 chunkIndex 顺序均分为 8 份（每份约 160 条）。所有分片共用
同一份 system_prompt，便于 DeepSeek 前缀缓存命中；user_prompt 只携带当前
切片原文和可回指元数据。manifest 记录每片行数、总数与 system_prompt SHA，
供后续全量批处理和抽查核对。

本脚本只读取阶段 1 的 chunks_2025.jsonl，不写数据库、不修改原文。
"""

from __future__ import annotations

import argparse
import hashlib
import json
from collections import Counter
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

ROOT = Path(__file__).resolve().parents[2]
DEFAULT_CHUNKS = ROOT / "artifacts" / "deepseek-batch-20261204" / "inputs" / "chunks_2025.jsonl"
DEFAULT_PROMPT = Path(__file__).resolve().parent / "prompts" / "extract_clause_meta.txt"
DEFAULT_INPUT_DIR = ROOT / "artifacts" / "deepseek-batch-20261204" / "inputs"
DEFAULT_LOG_DIR = ROOT / "artifacts" / "deepseek-batch-20261204" / "logs"


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for block in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def load_chunks(path: Path) -> list[dict[str, Any]]:
    if not path.is_file():
        raise SystemExit(f"缺少切片文件：{path}")
    rows: list[dict[str, Any]] = []
    with path.open(encoding="utf-8") as handle:
        for line_number, line in enumerate(handle, start=1):
            if not line.strip():
                continue
            try:
                row = json.loads(line)
            except json.JSONDecodeError as exc:
                raise SystemExit(f"第 {line_number} 行不是合法 JSON：{exc.msg}") from None
            if not isinstance(row, dict):
                raise SystemExit(f"第 {line_number} 行不是 JSON 对象")
            rows.append(row)

    if not rows:
        raise SystemExit("切片文件没有有效记录")

    # 分片依赖 chunkIndex 的稳定顺序；先排序再切片，避免输入追加顺序变化导致
    # 同一 chunkId 落到不同分片，破坏后续按片核对的确定性。
    for position, row in enumerate(rows, start=1):
        for field in ("chunkId", "chunkRole", "chunkIndex", "sentences"):
            if field not in row:
                raise SystemExit(f"第 {position} 条记录缺少字段：{field}")
        if not isinstance(row["chunkId"], str) or not row["chunkId"]:
            raise SystemExit(f"第 {position} 条记录 chunkId 非法")
        if not isinstance(row["chunkIndex"], int):
            raise SystemExit(f"第 {position} 条记录 chunkIndex 不是整数")
        if not isinstance(row["sentences"], list) or not row["sentences"]:
            raise SystemExit(f"第 {position} 条记录 sentences 为空")

    rows.sort(key=lambda item: item["chunkIndex"])
    chunk_ids = [row["chunkId"] for row in rows]
    if len(set(chunk_ids)) != len(chunk_ids):
        raise SystemExit("chunkId 存在重复，拒绝构造无法回指的分片")
    return rows


def split_evenly(rows: list[dict[str, Any]], shard_count: int) -> list[list[dict[str, Any]]]:
    if shard_count < 1:
        raise SystemExit("--shards 必须 >= 1")
    if len(rows) < shard_count:
        raise SystemExit(f"切片数 {len(rows)} 少于分片数 {shard_count}")
    # 余数优先分给前面的分片，使各片行数最多相差 1 行。
    base, remainder = divmod(len(rows), shard_count)
    shards: list[list[dict[str, Any]]] = []
    offset = 0
    for index in range(shard_count):
        size = base + (1 if index < remainder else 0)
        shards.append(rows[offset:offset + size])
        offset += size
    return shards


def render_user_prompt(chunk: dict[str, Any]) -> str:
    def display(value: Any) -> str:
        # 明确写出 null，避免把缺失的 clauseId/chapterTitle 误当成空字符串。
        return "null" if value is None else str(value)

    sentences = chunk.get("sentences") or []
    lines = [
        "请抽取以下切片的元信息，只输出一个 JSON 对象。",
        "",
        "【切片原文】",
        f"chunkId: {chunk['chunkId']}",
        f"clauseId: {display(chunk.get('clauseId'))}",
        f"chunkRole: {display(chunk.get('chunkRole'))}",
        f"chapterTitle: {display(chunk.get('chapterTitle'))}",
        f"sourceLocator: {display(chunk.get('sourceLocator'))}",
        "句子：",
    ]
    for index, text in enumerate(sentences):
        lines.append(f"[S{index}] {text}")
    return "\n".join(lines)


def make_task(task_index: int, chunk: dict[str, Any], system_prompt: str) -> dict[str, Any]:
    return {
        "task_id": f"stage4a-{task_index:04d}",
        "system_prompt": system_prompt,
        "user_prompt": render_user_prompt(chunk),
        "meta": {
            "stage": "4A",
            "chunkId": chunk["chunkId"],
            "chunkRole": chunk.get("chunkRole"),
            "clauseId": chunk.get("clauseId"),
            "chunkIndex": chunk["chunkIndex"],
        },
    }


def write_jsonl(path: Path, rows: list[dict[str, Any]]) -> None:
    # 固定 UTF-8 与紧凑分隔符，避免同一输入在不同平台产生字节级差异。
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("w", encoding="utf-8", newline="\n") as handle:
        for row in rows:
            handle.write(json.dumps(row, ensure_ascii=False, separators=(",", ":")) + "\n")


def main() -> int:
    parser = argparse.ArgumentParser(description="构造阶段 4A 全量切片元信息抽取分片")
    parser.add_argument("--chunks", type=Path, default=DEFAULT_CHUNKS)
    parser.add_argument("--prompt", type=Path, default=DEFAULT_PROMPT)
    parser.add_argument("--out-dir", type=Path, default=DEFAULT_INPUT_DIR)
    parser.add_argument("--log-dir", type=Path, default=DEFAULT_LOG_DIR)
    parser.add_argument("--shards", type=int, default=8)
    args = parser.parse_args()

    system_prompt = args.prompt.read_text(encoding="utf-8").strip()
    if not system_prompt:
        raise SystemExit(f"Prompt 为空：{args.prompt}")
    chunks = load_chunks(args.chunks)
    parts = split_evenly(chunks, args.shards)

    paths: list[Path] = []
    task_index = 0
    shard_stats: list[dict[str, Any]] = []
    for shard_number, part in enumerate(parts, start=1):
        tasks: list[dict[str, Any]] = []
        for chunk in part:
            task_index += 1
            tasks.append(make_task(task_index, chunk, system_prompt))
        path = args.out_dir / f"stage4a_shard_{shard_number:02d}.jsonl"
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
                str(chunk.get("chunkRole")) for chunk in part
            ).items())),
            "sha256": sha256_file(path),
        })

    # 写盘后重新读取，确认 8 片共用完全相同的 system_prompt 且行数未丢失。
    system_prompts: set[str] = set()
    rows_on_disk = 0
    for path in paths:
        with path.open(encoding="utf-8") as handle:
            for line in handle:
                if not line.strip():
                    continue
                task = json.loads(line)
                system_prompts.add(task["system_prompt"])
                rows_on_disk += 1
    if rows_on_disk != len(chunks):
        raise SystemExit(f"写盘行数 {rows_on_disk} 与切片总数 {len(chunks)} 不一致")
    if len(system_prompts) != 1:
        raise SystemExit(f"system_prompt 不一致：找到 {len(system_prompts)} 个变体")

    prompt_sha = sha256_file(args.prompt)
    manifest = {
        "generatedAt": datetime.now(timezone.utc).isoformat().replace("+00:00", "Z"),
        "stage": "4A",
        "sourceChunks": str(args.chunks.resolve()),
        "sourceChunksSha256": sha256_file(args.chunks),
        "promptPath": str(args.prompt.resolve()),
        "systemPromptSha256": prompt_sha,
        "systemPromptUniqueCount": len(system_prompts),
        "totalRows": len(chunks),
        "shardCount": len(parts),
        "rowsWritten": rows_on_disk,
        "chunkRoleCounts": dict(sorted(Counter(
            str(chunk.get("chunkRole")) for chunk in chunks
        ).items())),
        "clauseIdNullRows": sum(1 for chunk in chunks if chunk.get("clauseId") is None),
        "shards": shard_stats,
    }
    args.log_dir.mkdir(parents=True, exist_ok=True)
    manifest_path = args.log_dir / "stage4a_manifest.json"
    manifest_path.write_text(
        json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )

    for stat in shard_stats:
        print(f"{stat['file']}: {stat['rows']} rows ({stat['firstChunkId']} .. {stat['lastChunkId']})")
    print(f"total={len(chunks)} shards={len(parts)} systemPromptSha256={prompt_sha}")
    print(f"manifest -> {manifest_path}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
