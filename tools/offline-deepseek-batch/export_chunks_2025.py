#!/usr/bin/env python3
"""只读导出 2025 版本科生手册切片，供 DeepSeek 离线批处理使用。

两种输入来源：

1. ``--source db``（默认）：以只读事务连接本地 PG16，按 2025 手册范围查询
   ``knowledge_chunk`` 与 ``knowledge_source``。脚本只执行 SELECT，并且连接级
   ``default_transaction_read_only=on`` 会把任何误写挡在数据库侧。
2. ``--source handbook-json``：读取项目 ``RuleHandbookChunkerCli`` 生成的
   ``StructuredRuleDocument`` JSON。该文件来自已核验 SHA-256 的手册 PDF，是
   1,281 切片的确定性离线产物；当本机 PG16 尚未装载整本手册时用它兜底，
   避免为了导出而向共享库写入数据。

为什么句子级字段要在这里派生：
数据库表没有独立的 ``sentences`` 列，而下游批处理需要稳定的句子边界。这里复刻
``StructuredRuleChunker.extractSentencesAndLines`` 的规则（按行，再按 。！？ 切分），
保证同一份手册文本在不同机器上得到相同句子列表，而不是依赖模型或运行环境。
"""

from __future__ import annotations

import argparse
import hashlib
import json
import os
import sys
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Iterable

ROOT = Path(__file__).resolve().parents[2]
DEFAULT_OUTPUT = ROOT / "artifacts" / "deepseek-batch-20261204" / "inputs" / "chunks_2025.jsonl"
DEFAULT_MANIFEST = ROOT / "artifacts" / "deepseek-batch-20261204" / "logs" / "export_manifest.json"
DEFAULT_HANDBOOK_JSON = (
    ROOT / "artifacts" / "deepseek-batch-20261204" / "inputs" / "handbook_2025_chunks.json"
)
EXPECTED_HANDBOOK_SHA256 = "dd036279ca21beea40351815d21d6d49f1037448a4df45c95e1eb2f8b199f653"

# 数据库字段在不同迁移版本里可能缺失；只要求最核心的 id/content，其余按存在情况投影。
REQUIRED_CHUNK_COLUMNS = ("id", "content")
OPTIONAL_CHUNK_COLUMNS = (
    "source_id",
    "clause_no",
    "hierarchy_path",
    "parent_chunk_id",
    "doc_version",
    "chunk_role",
    "chunk_index",
    "source_locator",
    "section_title",
    "page_number",
    "content_checksum",
)
OPTIONAL_SOURCE_COLUMNS = ("title", "source_version", "doc_version")


class ExportError(RuntimeError):
    """固定错误，不把口令或连接串带进日志。"""


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for block in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def split_sentences(text: str) -> list[str]:
    """与 Java 切分器保持一致的句子边界：先按行，再按中文句末标点。"""
    sentences: list[str] = []
    for line in text.splitlines():
        trimmed = line.strip()
        if not trimmed:
            continue
        start = 0
        for index, char in enumerate(trimmed):
            if char in "。！？":
                piece = trimmed[start:index + 1].strip()
                if piece:
                    sentences.append(piece)
                start = index + 1
        tail = trimmed[start:].strip()
        if tail:
            sentences.append(tail)
    return sentences


def normalize_row(row: dict[str, Any]) -> dict[str, Any]:
    text = row.get("text")
    if not isinstance(text, str) or not text.strip():
        raise ExportError(f"切片 {row.get('chunkId')} 正文为空，停止导出")
    row["sentences"] = split_sentences(text)
    if not row["sentences"]:
        raise ExportError(f"切片 {row.get('chunkId')} 句子切分为空，停止导出")
    return row


def load_handbook_json(path: Path) -> tuple[list[dict[str, Any]], dict[str, Any]]:
    if not path.is_file():
        raise ExportError(f"缺少手册 JSON：{path}")
    with path.open(encoding="utf-8") as handle:
        document = json.load(handle)
    if not isinstance(document, dict) or not isinstance(document.get("chunks"), list):
        raise ExportError("手册 JSON 结构不符合 StructuredRuleDocument")
    source_sha = str(document.get("sourceSha256", "")).lower()
    if source_sha != EXPECTED_HANDBOOK_SHA256:
        raise ExportError(
            "手册 JSON 的 sourceSha256 与已核验 PDF 不一致，拒绝导出：" + (source_sha or "<empty>")
        )

    version = document.get("docVersion")
    rows: list[dict[str, Any]] = []
    for chunk in document["chunks"]:
        rows.append(normalize_row({
            "chunkId": chunk.get("chunkKey"),
            "clauseId": chunk.get("clauseNo"),
            "hierarchyPath": chunk.get("hierarchyPath"),
            "parentChunkId": chunk.get("parentChunkKey"),
            "handbookVersion": version,
            "text": chunk.get("content"),
            "chunkRole": chunk.get("chunkRole"),
            "chunkIndex": chunk.get("chunkIndex"),
            "partTitle": chunk.get("partTitle"),
            "chapterTitle": chunk.get("chapterTitle"),
            "sectionTitle": chunk.get("sectionTitle"),
            "sourceLocator": chunk.get("sourceLocator"),
            "pageStart": chunk.get("pageStart"),
            "pageEnd": chunk.get("pageEnd"),
            "contentChecksum": chunk.get("contentChecksum"),
        }))
    return rows, {
        "sourceType": "handbook-json",
        "sourcePath": str(path),
        "sourceSha256": source_sha,
        "docFamilyId": document.get("docFamilyId"),
        "docVersion": version,
        "chunkingVersion": document.get("chunkingVersion"),
        "sourceFileName": document.get("sourceFileName"),
    }


def db_connect():
    try:
        import psycopg  # type: ignore
    except ImportError as exc:  # pragma: no cover - 运行环境缺失时给出可操作提示
        raise ExportError("缺少 psycopg：请先安装 `pip install 'psycopg[binary]'`") from exc

    host = os.environ.get("ZHKU_DB_HOST", "127.0.0.1")
    port = os.environ.get("ZHKU_DB_PORT", "54329")
    name = os.environ.get("ZHKU_DB_NAME", "zhkuagent")
    user = os.environ.get("ZHKU_DB_USER", "zhkuagent")
    password = os.environ.get("ZHKU_DB_PASSWORD")
    if not password:
        raise ExportError(
            "缺少 ZHKU_DB_PASSWORD；请在本机环境变量中配置后再导出。"
            "本次未连接数据库。"
        )
    # 只读由连接参数和事务双重保证；即使 SQL 写错也不会改动共享库。
    return psycopg.connect(
        host=host,
        port=port,
        dbname=name,
        user=user,
        password=password,
        connect_timeout=5,
        options="-c default_transaction_read_only=on",
    )


def table_columns(conn, table: str) -> set[str]:
    with conn.cursor() as cur:
        cur.execute(
            "SELECT column_name FROM information_schema.columns "
            "WHERE table_schema = 'public' AND table_name = %s",
            (table,),
        )
        return {row[0] for row in cur.fetchall()}


def load_db_rows() -> tuple[list[dict[str, Any]], dict[str, Any]]:
    conn = db_connect()
    try:
        with conn:
            # 显式只读事务，与连接级 default_transaction_read_only 互为兜底。
            with conn.cursor() as cur:
                cur.execute("SET TRANSACTION READ ONLY")
            chunk_columns = table_columns(conn, "knowledge_chunk")
            source_columns = table_columns(conn, "knowledge_source")
            missing = [name for name in REQUIRED_CHUNK_COLUMNS if name not in chunk_columns]
            if missing:
                raise ExportError("knowledge_chunk 缺少必要列：" + ", ".join(missing))

            chunk_select = ["c." + name for name in REQUIRED_CHUNK_COLUMNS]
            chunk_select += [
                "c." + name for name in OPTIONAL_CHUNK_COLUMNS
                if name in chunk_columns and name not in REQUIRED_CHUNK_COLUMNS
            ]
            source_select = [
                "s." + name for name in OPTIONAL_SOURCE_COLUMNS if name in source_columns
            ]
            where = ["(s.title LIKE '%%2025%%' OR s.source_version LIKE '%%2025%%')"]
            if "doc_version" in chunk_columns:
                where.append("c.doc_version LIKE '2025%%'")
            sql = (
                "SELECT " + ", ".join(chunk_select + source_select)
                + " FROM knowledge_chunk c JOIN knowledge_source s ON s.id = c.source_id"
                + " WHERE (" + " OR ".join(where) + ")"
                + " ORDER BY c.source_id, c.chunk_index"
            )
            with conn.cursor() as cur:
                cur.execute(sql)
                names = [item.name for item in cur.description]
                raw_rows = [dict(zip(names, values)) for values in cur.fetchall()]
    finally:
        conn.close()

    rows: list[dict[str, Any]] = []
    for raw in raw_rows:
        parent = raw.get("parent_chunk_id")
        rows.append(normalize_row({
            "chunkId": str(raw.get("id")),
            "clauseId": raw.get("clause_no"),
            "hierarchyPath": raw.get("hierarchy_path"),
            "parentChunkId": str(parent) if parent is not None else None,
            "handbookVersion": raw.get("doc_version") or raw.get("source_version"),
            "text": raw.get("content"),
            "chunkRole": raw.get("chunk_role"),
            "chunkIndex": raw.get("chunk_index"),
            "sourceId": str(raw.get("source_id")) if raw.get("source_id") is not None else None,
            "sourceTitle": raw.get("title"),
            "sourceVersion": raw.get("source_version"),
            "sectionTitle": raw.get("section_title"),
            "sourceLocator": raw.get("source_locator"),
            "pageNumber": raw.get("page_number"),
            "contentChecksum": raw.get("content_checksum"),
        }))
    return rows, {
        "sourceType": "postgres-read-only",
        "database": os.environ.get("ZHKU_DB_NAME", "zhkuagent"),
        "host": os.environ.get("ZHKU_DB_HOST", "127.0.0.1"),
        "port": os.environ.get("ZHKU_DB_PORT", "54329"),
    }


def write_jsonl(path: Path, rows: Iterable[dict[str, Any]]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    temp = path.with_suffix(path.suffix + ".tmp")
    with temp.open("w", encoding="utf-8", newline="\n") as handle:
        for row in rows:
            handle.write(json.dumps(row, ensure_ascii=False, separators=(",", ":")) + "\n")
    os.replace(temp, path)


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="只读导出 2025 手册切片")
    parser.add_argument("--source", choices=("db", "handbook-json"), default="db")
    parser.add_argument("--handbook-json", type=Path, default=DEFAULT_HANDBOOK_JSON)
    parser.add_argument("--output", type=Path, default=DEFAULT_OUTPUT)
    parser.add_argument("--manifest", type=Path, default=DEFAULT_MANIFEST)
    parser.add_argument("--expected-count", type=int, default=1281)
    parser.add_argument("--allow-count-mismatch", action="store_true")
    args = parser.parse_args(argv)

    try:
        if args.source == "db":
            rows, source_meta = load_db_rows()
        else:
            rows, source_meta = load_handbook_json(args.handbook_json)
    except ExportError as exc:
        print(f"[export] 失败：{exc}", file=sys.stderr)
        return 2

    if len(rows) != args.expected_count and not args.allow_count_mismatch:
        print(
            f"[export] 失败：期望 {args.expected_count} 条切片，实际 {len(rows)} 条。"
            "请确认数据源是否已装载整本 2025 手册；本轮不写出文件，避免下游误用不完整数据。",
            file=sys.stderr,
        )
        return 3

    seen: set[str] = set()
    duplicates: set[str] = set()
    empty_text = 0
    for row in rows:
        chunk_id = str(row.get("chunkId"))
        if chunk_id in seen:
            duplicates.add(chunk_id)
        seen.add(chunk_id)
        if not str(row.get("text", "")).strip():
            empty_text += 1
    if duplicates:
        print(f"[export] 失败：chunkId 重复 {len(duplicates)} 个", file=sys.stderr)
        return 4
    if empty_text:
        print(f"[export] 失败：空正文切片 {empty_text} 条", file=sys.stderr)
        return 5

    write_jsonl(args.output, rows)
    counts: dict[str, int] = {}
    for row in rows:
        role = str(row.get("chunkRole") or "UNKNOWN")
        counts[role] = counts.get(role, 0) + 1

    manifest = {
        "generatedAt": datetime.now(timezone.utc).isoformat().replace("+00:00", "Z"),
        "generator": "tools/offline-deepseek-batch/export_chunks_2025.py",
        **source_meta,
        "expectedCount": args.expected_count,
        "rowCount": len(rows),
        "roleCounts": counts,
        "emptyTextCount": empty_text,
        "duplicateChunkIdCount": len(duplicates),
        "outputPath": str(args.output),
        "outputSha256": sha256_file(args.output),
        "outputBytes": args.output.stat().st_size,
        "sentenceRule": "split-lines-then-CJK-sentence-endings-v1",
    }
    args.manifest.parent.mkdir(parents=True, exist_ok=True)
    args.manifest.write_text(
        json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )

    print(f"[export] 写出 {len(rows)} 条 -> {args.output}")
    print(f"[export] 角色分布 {counts}，空正文 {empty_text} 条")
    print(f"[export] SHA256 {manifest['outputSha256']}")
    print(f"[export] 清单 -> {args.manifest}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
