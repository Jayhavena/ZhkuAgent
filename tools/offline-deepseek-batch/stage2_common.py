#!/usr/bin/env python3
"""阶段 2 共用常量与只读映射工具。

正式评测目录不在本脚本的写范围内；这里只读取阶段 1 导出的 chunks JSONL，
并把句子 ID、条款号与报告集隔离集合做成确定性映射，供构造输入和清洗共用。
"""

from __future__ import annotations

import json
from pathlib import Path
from typing import Any

ROOT = Path(__file__).resolve().parents[2]
CHUNKS_PATH = ROOT / "artifacts" / "deepseek-batch-20261204" / "inputs" / "chunks_2025.jsonl"
STAGE2_DIR = ROOT / "artifacts" / "deepseek-batch-20261204"
INPUT_DIR = STAGE2_DIR / "inputs"
OUTPUT_DIR = STAGE2_DIR / "outputs"
LOG_DIR = STAGE2_DIR / "logs"

# 2025 选修课程管理办法中，v2-dev（2,4,5,6,8,9,10,11,12,18）与
# 13 个报告候选（13,14,15,16,17,19,20）实际依赖的条款并集。
BLOCKED_REPORT_ARTICLES = frozenset({2, 4, 5, 6, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20})
ELECTIVE_REGULATION = "仲恺农业工程学院选修课程管理办法"


def load_chunks(path: Path = CHUNKS_PATH) -> list[dict[str, Any]]:
    if not path.is_file():
        raise FileNotFoundError(f"缺少阶段 1 切片文件：{path}")
    rows: list[dict[str, Any]] = []
    with path.open(encoding="utf-8") as handle:
        for line in handle:
            if line.strip():
                rows.append(json.loads(line))
    return rows


def sentence_id(chunk_id: str, index: int) -> str:
    """句子 ID 必须由 chunkId 派生，才能从引用反查真实切片。"""
    return f"{chunk_id}-s{index + 1:02d}"


def with_sentence_ids(chunk: dict[str, Any]) -> list[dict[str, str]]:
    return [
        {"sentenceId": sentence_id(chunk["chunkId"], index), "text": text}
        for index, text in enumerate(chunk.get("sentences") or [])
    ]


def build_maps(chunks: list[dict[str, Any]]):
    by_chunk = {chunk["chunkId"]: chunk for chunk in chunks}
    sentence_to_chunk: dict[str, str] = {}
    clause_to_chunks: dict[str, list[str]] = {}
    for chunk in chunks:
        for index in range(len(chunk.get("sentences") or [])):
            sentence_to_chunk[sentence_id(chunk["chunkId"], index)] = chunk["chunkId"]
        clause_id = chunk.get("clauseId")
        if clause_id:
            clause_to_chunks.setdefault(clause_id, []).append(chunk["chunkId"])
    return by_chunk, sentence_to_chunk, clause_to_chunks


_CN_DIGITS = {
    "零": 0, "〇": 0, "一": 1, "二": 2, "两": 2, "三": 3, "四": 4,
    "五": 5, "六": 6, "七": 7, "八": 8, "九": 9,
}
_CN_UNITS = {"十": 10, "百": 100, "千": 1000}


def chinese_number(text: str) -> int | None:
    """解析“第十二条”里的数字；只服务于隔离比对，不追求通用数字语法。"""
    text = text.strip()
    if not text:
        return None
    if text.isdigit():
        return int(text)
    total = 0
    current = 0
    for char in text:
        if char in _CN_DIGITS:
            current = _CN_DIGITS[char]
        elif char in _CN_UNITS:
            unit = _CN_UNITS[char]
            if current == 0:
                current = 1
            total += current * unit
            current = 0
        else:
            return None
    return total + current


def article_number(clause_id: str | None) -> int | None:
    if not clause_id or not clause_id.startswith("第") or not clause_id.endswith("条"):
        return None
    return chinese_number(clause_id[1:-1])


def regulation_of(chunk: dict[str, Any]) -> str:
    path = chunk.get("hierarchyPath") or ""
    return path.split(" > ", 1)[0]


def is_blocked_chunk(chunk: dict[str, Any]) -> bool:
    """只有“选修课程管理办法”的同一条款号才属于报告集/开发集交叉。"""
    if regulation_of(chunk) != ELECTIVE_REGULATION:
        return False
    return article_number(chunk.get("clauseId")) in BLOCKED_REPORT_ARTICLES


def blocked_chunk_ids(chunks: list[dict[str, Any]]) -> set[str]:
    return {chunk["chunkId"] for chunk in chunks if is_blocked_chunk(chunk)}


def blocked_clause_ids(chunks: list[dict[str, Any]]) -> set[str]:
    return {
        chunk["clauseId"]
        for chunk in chunks
        if is_blocked_chunk(chunk) and chunk.get("clauseId")
    }
