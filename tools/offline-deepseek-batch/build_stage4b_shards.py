#!/usr/bin/env python3
"""构造阶段 4B 有效 PARENT 条款的“学生口语检索问法”任务分片。

过滤口径与阶段 2 的 parent_pool 保持一致：chunkRole 为 PARENT、clauseId
非空、去空白后的正文至少 40 字。有效条款按手册顺序均匀切成 6 片，
同一片共用完全相同的 system_prompt，便于 DeepSeek 前缀缓存命中。
"""

from __future__ import annotations

import argparse
import hashlib
import json
from pathlib import Path
from typing import Any

ROOT = Path(__file__).resolve().parents[2]
DEFAULT_CHUNKS = ROOT / "artifacts" / "deepseek-batch-20261204" / "inputs" / "chunks_2025.jsonl"
DEFAULT_PROMPT = Path(__file__).resolve().parent / "prompts" / "gen_retrieval_queries.txt"
DEFAULT_OUT_DIR = ROOT / "artifacts" / "deepseek-batch-20261204" / "inputs"
DEFAULT_MANIFEST = ROOT / "artifacts" / "deepseek-batch-20261204" / "logs" / "stage4b_manifest.json"

SHARD_COUNT = 6
MIN_TEXT_LENGTH = 40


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
        raise SystemExit(f"缺少输入切片文件：{path}")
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


def read_prompt(path: Path) -> str:
    text = path.read_text(encoding="utf-8").strip()
    if not text:
        raise SystemExit(f"空 Prompt：{path}")
    if "JSON" not in text:
        # DeepSeek JSON mode 要求提示词中明确出现 JSON，否则接口会拒绝请求。
        raise SystemExit(f"Prompt 未显式要求 JSON，JSON mode 会失败：{path}")
    return text


def is_valid_parent(chunk: dict[str, Any]) -> bool:
    return (
        chunk.get("chunkRole") == "PARENT"
        and bool(chunk.get("clauseId"))
        and len((chunk.get("text") or "").strip()) >= MIN_TEXT_LENGTH
    )


def regulation_of(chunk: dict[str, Any]) -> str:
    return (chunk.get("hierarchyPath") or "").split(" > ", 1)[0]


def render_user_prompt(chunk: dict[str, Any]) -> str:
    sentences = chunk.get("sentences") or [chunk.get("text") or ""]
    sentence_lines = "\n".join(
        f"[S{index}] {text}" for index, text in enumerate(sentences)
    )
    return (
        "请为下面这一条真实条款生成 3 条学生口语检索问法。\n"
        "只能依据该条款；问法要像学生真的会问的话，不要连续照抄原文超过 4 个汉字，"
        "也不要编造日期、比例、流程、网址等条款外信息。\n\n"
        f"chunkId: {chunk['chunkId']}\n"
        f"clauseId: {chunk.get('clauseId')}\n"
        f"chapterTitle: {chunk.get('chapterTitle')}\n"
        f"sourceLocator: {chunk.get('sourceLocator')}\n"
        f"句子数: {len(sentences)}\n"
        "条文句子：\n"
        f"{sentence_lines}\n\n"
        "只输出 JSON，格式为 "
        '{"chunkId":"输入中的真实 chunkId","queries":["问法1","问法2","问法3"]}。'
    )


def split_even(items: list[dict[str, Any]], parts: int) -> list[list[dict[str, Any]]]:
    """按数量尽量均匀地连续切分；余数优先给前几片，保证总条数不丢不重。"""
    if parts < 1:
        raise SystemExit("分片数必须 >= 1")
    base, extra = divmod(len(items), parts)
    shards: list[list[dict[str, Any]]] = []
    start = 0
    for index in range(parts):
        size = base + (1 if index < extra else 0)
        shards.append(items[start:start + size])
        start += size
    return shards


def write_jsonl(path: Path, rows: list[dict[str, Any]]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("w", encoding="utf-8", newline="\n") as handle:
        for row in rows:
            handle.write(json.dumps(row, ensure_ascii=False, separators=(",", ":")) + "\n")


def build_tasks(valid: list[dict[str, Any]], system_prompt: str) -> list[dict[str, Any]]:
    tasks: list[dict[str, Any]] = []
    for index, chunk in enumerate(valid, start=1):
        tasks.append({
            "task_id": f"stage4b-{index:04d}",
            "system_prompt": system_prompt,
            "user_prompt": render_user_prompt(chunk),
            "meta": {
                "stage": "4B",
                "chunkId": chunk["chunkId"],
                "clauseId": chunk.get("clauseId"),
                "chapterTitle": chunk.get("chapterTitle"),
                "sourceLocator": chunk.get("sourceLocator"),
                "regulation": regulation_of(chunk),
                "sentenceCount": len(chunk.get("sentences") or []),
            },
        })
    return tasks


def main() -> int:
    parser = argparse.ArgumentParser(description="构造阶段 4B PARENT 口语检索问法分片")
    parser.add_argument("--chunks", type=Path, default=DEFAULT_CHUNKS)
    parser.add_argument("--prompt", type=Path, default=DEFAULT_PROMPT)
    parser.add_argument("--out-dir", type=Path, default=DEFAULT_OUT_DIR)
    parser.add_argument("--manifest", type=Path, default=DEFAULT_MANIFEST)
    parser.add_argument("--shards", type=int, default=SHARD_COUNT)
    args = parser.parse_args()

    chunks = read_jsonl(args.chunks)
    system_prompt = read_prompt(args.prompt)

    parent_rows = [chunk for chunk in chunks if chunk.get("chunkRole") == "PARENT"]
    valid = [chunk for chunk in parent_rows if is_valid_parent(chunk)]
    if not valid:
        raise SystemExit("过滤后没有有效 PARENT 条款")
    chunk_ids = [chunk["chunkId"] for chunk in valid]
    if len(chunk_ids) != len(set(chunk_ids)):
        raise SystemExit("有效 PARENT 中存在重复 chunkId，锚点不唯一")

    tasks = build_tasks(valid, system_prompt)
    shard_tasks = split_even(tasks, args.shards)

    shard_records: list[dict[str, Any]] = []
    seen_ids: set[str] = set()
    for index, rows in enumerate(shard_tasks, start=1):
        if not rows:
            raise SystemExit(f"stage4b_shard_{index:02d} 为空，请减少分片数")
        path = args.out_dir / f"stage4b_shard_{index:02d}.jsonl"
        write_jsonl(path, rows)
        written = read_jsonl(path)
        if len(written) != len(rows):
            raise SystemExit(f"{path} 行数校验失败：期望 {len(rows)}，实际 {len(written)}")
        for row in written:
            if row["task_id"] in seen_ids:
                raise SystemExit(f"task_id 跨片重复：{row['task_id']}")
            seen_ids.add(row["task_id"])
            if row["system_prompt"] != system_prompt:
                raise SystemExit(f"{path} 中 system_prompt 与统一 Prompt 不一致")
        shard_records.append({
            "path": str(path),
            "lineCount": len(rows),
            "taskIdRange": [rows[0]["task_id"], rows[-1]["task_id"]],
            "sha256": sha256_file(path),
        })

    if len(seen_ids) != len(tasks):
        raise SystemExit(f"分片总条数校验失败：期望 {len(tasks)}，实际 {len(seen_ids)}")

    manifest = {
        "generatedAt": "2026-12-04",
        "sourceChunks": str(args.chunks),
        "sourceChunksSha256": sha256_file(args.chunks),
        "promptPath": str(args.prompt),
        "promptFileSha256": sha256_file(args.prompt),
        "systemPromptSha256": sha256_bytes(system_prompt.encode("utf-8")),
        "filter": {
            "totalRows": len(chunks),
            "minTextLength": MIN_TEXT_LENGTH,
            "parentRows": len(parent_rows),
            "excludedNonParentRows": len(chunks) - len(parent_rows),
            "excludedParentClauseIdNull": sum(1 for chunk in parent_rows if not chunk.get("clauseId")),
            "excludedParentShortText": sum(
                1 for chunk in parent_rows
                if chunk.get("clauseId")
                and len((chunk.get("text") or "").strip()) < MIN_TEXT_LENGTH
            ),
            "validParentCount": len(valid),
        },
        "shardCount": len(shard_records),
        "totalTasks": len(tasks),
        "shards": shard_records,
    }
    args.manifest.parent.mkdir(parents=True, exist_ok=True)
    args.manifest.write_text(
        json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )

    print(f"[stage4b] valid_parent={len(valid)} shards={len(shard_records)} total={len(tasks)}")
    for record in shard_records:
        print(f"[stage4b] {Path(record['path']).name}: {record['lineCount']} rows")
    print(f"[stage4b] manifest -> {args.manifest}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
