#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""K3：326 但书 + 140 子块 + 205 跨引的确定性邻接图谱构建。

设计约束（详见 docs/engineering-ledger 与任务契约）：
- 纯标准库、零 API、零数据库；同一输入与同一 Git HEAD 下重复运行应得到字节一致结果。
- CHILD/PARENT 与兄弟关系是结构事实，必须双向入邻接表；
- 但书伴随只连接可解释的“主规则—例外”关系，禁止把同章无关条款全量连边；
- 跨条引用只做静态、保守解析：同子规章内同条父块优先；章级引用多切片时如实标 AMBIGUOUS；
  外部法律、无条款号的泛引用一律标 UNRESOLVED_EXTERNAL，不猜目标。

产物：
- tools/offline-deepseek-batch/kb_enrichment/outputs/proviso_and_ref_adjacency_v1.json
- tools/offline-deepseek-batch/kb_enrichment/outputs/k3_adjacency_summary.md
- artifacts/deepseek-batch-20261204/kb_enrichment/outputs/ 下同名副本（字节一致）
- artifacts/deepseek-batch-20261204/kb_enrichment/logs/k3_stats.json
"""

from __future__ import annotations

import difflib
import hashlib
import json
import os
import re
import shutil
import subprocess
from collections import Counter, defaultdict
from itertools import combinations
from pathlib import Path

SCHEMA_VERSION = "k3-adjacency-v1"
STATS_SCHEMA_VERSION = "k3-adjacency-stats-v1"
SCRIPT_VERSION = "1.0.0"

REPO_ROOT = Path(__file__).resolve().parents[3]
TOOLS_DIR = Path(__file__).resolve().parent
TOOLS_OUTPUT_DIR = TOOLS_DIR / "outputs"
ARTIFACT_ROOT = REPO_ROOT / "artifacts" / "deepseek-batch-20261204" / "kb_enrichment"
ARTIFACT_OUTPUT_DIR = ARTIFACT_ROOT / "outputs"
ARTIFACT_LOG_DIR = ARTIFACT_ROOT / "logs"

CHUNKS_REL = "artifacts/deepseek-batch-20261204/inputs/chunks_2025.jsonl"
METADATA_REL = "artifacts/deepseek-batch-20261204/outputs/handbook_2025_clause_metadata.jsonl"
JSON_NAME = "proviso_and_ref_adjacency_v1.json"
SUMMARY_NAME = "k3_adjacency_summary.md"
STATS_NAME = "k3_stats.json"

CLAUSE_RE = re.compile(r"第\s*([0-9０-９零〇一二三四五六七八九十百两]+)\s*条")
CHAPTER_RE = re.compile(r"第\s*([0-9０-９零〇一二三四五六七八九十百两]+)\s*章")
TITLE_RE = re.compile(r"《([^》]+)》")
SELF_CLAUSE_RE = re.compile(r"本条(?![例文款])")
SELF_DOC_RE = re.compile(r"本(?:办法|规定|条例|细则|章程|评选办法|管理办法|《办法》|《规定》)")
QUALIFIER_RE = re.compile(
    r"第\s*(?:[（(]\s*)?([0-9０-９零〇一二三四五六七八九十百两]+)\s*(?:[）)])?\s*[款项]"
    r"|[（(]\s*([0-9０-９零〇一二三四五六七八九十百两]+)\s*[）)]"
)

DIGITS = {"零": 0, "〇": 0, "一": 1, "二": 2, "两": 2, "三": 3, "四": 4,
          "五": 5, "六": 6, "七": 7, "八": 8, "九": 9}
UNITS = {"十": 10, "百": 100, "千": 1000}

STRONG_PROVISO_RE = re.compile(
    r"但(?!书)|但是|除外|例外|另有规定|另行规定|由学校规定|"
    r"经.{0,30}(?:批准|同意)|未经|无正当理由|如遇特殊|因特殊原因|若|如果"
)
STRONG_START_RE = re.compile(
    r"^(?:但(?!书)|但是|除(?!非)|除外|例外|另有规定|另行规定|由学校规定|"
    r"如遇特殊|因特殊原因|若|如果)"
)
ENUM_START_RE = re.compile(r"^[（(]?[一二三四五六七八九十0-9]+[）)、.．]")

REL_ORDER = {
    "CHILD_PARENT": 0,
    "CHILD_SIBLING": 1,
    "PROVISO_COMPANION": 2,
    "CROSS_REFERENCE": 3,
}
CONF_RANK = {"HIGH": 3, "MEDIUM": 2, "LOW": 1, "NONE": 0}

BASIS_TEXT = {
    "SAME_CLAUSE_PARENT": "子块与父块同属{clause}；父块承载主规则，子块承载但书/例外，检索子块时必须同时返回父块。",
    "CHILD_FLAGGED_PROVISO": "父块但书在同一子块中复现或细化，且该子块自身被 4A 标记为 hasProviso=true。",
    "CHILD_CONTAINS_PROVISO_TRIGGER": "子块文本包含父块但书触发词：{triggers}；该子块是但书的具体落点。",
    "SPLIT_CHILD_CONTINUATION_NEXT": "当前子块以“{last}”结尾，下一同条子块继续同一列举，单独返回会截断句子。",
    "ADJACENT_CLAUSE_PROVISO": "相邻条（chunkIndex {diff:+d}）以强但书标记开头，且与当前块共享主题词，构成跨条原则—例外关系。",
    "ADJACENT_ENUMERATION": "当前块以冒号/“如下”收尾，相邻条以枚举项开头且共享主题词，构成跨块列举续写。",
}

EMPTY_REASON_TEXT = {
    "PARENT_PROVISO_SELF_CONTAINED": "父块自身已包含但书文本；同章 chunkIndex±1 邻条未发现强主规则—例外互补，不建立跨条误连。",
    "PARENT_PROVISO_NO_CHILD_MATCH": "父块虽有子块，但子块未被 4A 标记但书且未复现可用但书触发词；不建立弱关联。",
    "CHILD_NO_PARENT": "孤儿子块，无父块可绑定。",
}


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as fh:
        for block in iter(lambda: fh.read(1 << 20), b""):
            h.update(block)
    return h.hexdigest()


def load_jsonl(path: Path) -> list[dict]:
    rows = []
    with path.open("r", encoding="utf-8") as fh:
        for line_no, line in enumerate(fh, 1):
            line = line.strip()
            if not line:
                continue
            try:
                rows.append(json.loads(line))
            except json.JSONDecodeError as exc:
                raise SystemExit(f"{path}:{line_no} JSON 解析失败: {exc}") from exc
    return rows


def norm_text(text: str) -> str:
    text = re.sub(r"[\s\u3000]+", "", text or "")
    return (text.replace("（", "(").replace("）", ")")
                .replace("《", "").replace("》", ""))


def natural_key(value: str):
    """让 clause-0408-child-2 排在 child-10 之前，保证人工审计顺序稳定。"""
    parts = re.split(r"(\d+)", value or "")
    return tuple((0, int(part)) if part.isdigit() else (1, part) for part in parts)


def chunk_sort_key(chunk: dict):
    return natural_key(chunk["chunkId"])


def cn_numeral_to_int(raw: str) -> int | None:
    s = (raw or "").strip().replace(" ", "")
    s = s.translate(str.maketrans("０１２３４５６７８９", "0123456789"))
    if s.isdigit():
        return int(s)
    total, current = 0, 0
    for ch in s:
        if ch in DIGITS:
            current = DIGITS[ch]
        elif ch in UNITS:
            unit = UNITS[ch]
            if current == 0:
                current = 1
            total += current * unit
            current = 0
        else:
            return None
    return total + current


def clause_number(label: str | None) -> int | None:
    match = CLAUSE_RE.search(label or "")
    return cn_numeral_to_int(match.group(1)) if match else None


def chapter_number(label: str | None) -> int | None:
    match = CHAPTER_RE.search(label or "")
    return cn_numeral_to_int(match.group(1)) if match else None


def doc_core(name: str) -> str:
    """把校内规章名压成可比较的短核心，避免“学生/本科/办法”等通用词造成误配。"""
    text = norm_text(name)
    text = re.sub(r"\([^)]*\)", "", text)
    for token in ("仲恺农业工程学院", "仲恺农业技术学院", "本科生", "本科",
                  "全日制", "普通高等学校", "普通本科", "学生"):
        text = text.replace(token, "")
    text = re.sub(
        r"(工作管理规定|管理办法|实施办法|管理规定|实施细则|工作细则|"
        r"暂行规定|规定|办法|细则|条例|规则|章程)$",
        "", text,
    )
    return text


def extract_qualifiers(text: str) -> list[str]:
    found = []
    for match in QUALIFIER_RE.finditer(text or ""):
        raw = match.group(0).strip()
        if raw and raw not in found:
            found.append(raw)
    return found


class GraphBuilder:
    def __init__(self, chunks: list[dict], metadata_rows: list[dict]):
        self.chunks = chunks
        self.metadata = {row["chunkId"]: row for row in metadata_rows}
        self.by_id = {row["chunkId"]: row for row in chunks}
        self.index = {row["chunkId"]: i for i, row in enumerate(chunks)}
        self.parts = sorted({row["partTitle"] for row in chunks if row.get("partTitle")})
        self.part_norm_map = {norm_text(part): part for part in self.parts}
        self.doc_key = self._build_document_keys()
        self.children: dict[str, list[dict]] = defaultdict(list)
        for row in chunks:
            if row.get("chunkRole") == "CHILD":
                self.children[row["parentChunkId"]].append(row)
        for parent_id in self.children:
            self.children[parent_id].sort(key=chunk_sort_key)
        self.adjacency: dict[str, dict[tuple[str, str], dict]] = {
            row["chunkId"]: {} for row in chunks
        }
        self.adjacent_stats = {
            "pairsEvaluated": 0,
            "pairsWithIndexPlusMinus1": 0,
            "accepted": 0,
            "distance2FallbackEvaluated": 0,
            "distance2Accepted": 0,
        }

    def _build_document_keys(self) -> dict[str, str]:
        """partTitle 非空时直接作为文档；为空的连续区段再按条号重置/空条号切换切文档。"""
        result: dict[str, str] = {}
        null_doc_start = None
        prev = None
        for row in self.chunks:
            part = row.get("partTitle")
            if part:
                key = f"PART::{part}"
                null_doc_start = None
            else:
                starts_new = (
                    prev is None
                    or prev.get("partTitle") is not None
                    or null_doc_start is None
                )
                if not starts_new:
                    prev_clause = prev.get("clauseId")
                    cur_clause = row.get("clauseId")
                    if prev_clause is not None and cur_clause is None:
                        starts_new = True
                    elif prev_clause is None and cur_clause is not None:
                        starts_new = True
                    elif cur_clause == "第一条" and prev_clause != "第一条":
                        starts_new = True
                if starts_new:
                    null_doc_start = row["chunkId"]
                key = f"NULLDOC::{null_doc_start}"
            result[row["chunkId"]] = key
            prev = row
        return result

    def is_internal_doc_title(self, title: str) -> bool:
        normalized = norm_text(title)
        return normalized.startswith("仲恺农业工程学院") or normalized.startswith("仲恺农业技术学院")

    def exact_part_matches(self, titles: list[str]) -> list[str]:
        matches = []
        for title in titles:
            part = self.part_norm_map.get(norm_text(title))
            if part and part not in matches:
                matches.append(part)
        return matches

    def fuzzy_internal_part_matches(self, titles: list[str]) -> list[str]:
        """只对“仲恺…”校内规章名做模糊匹配；外部法律名绝不参与，防止把国家法规误配到校内制度。"""
        matches = []
        for title in titles:
            if not self.is_internal_doc_title(title):
                continue
            core = doc_core(title)
            if len(core) < 3:
                continue
            scored = []
            for part in self.parts:
                part_core = doc_core(part)
                if len(part_core) < 3:
                    continue
                if core == part_core:
                    score = 1.0
                elif core in part_core or part_core in core:
                    score = min(len(core), len(part_core)) / max(len(core), len(part_core))
                else:
                    score = difflib.SequenceMatcher(None, core, part_core).ratio()
                scored.append((score, part))
            scored.sort(key=lambda item: (-item[0], item[1]))
            if scored and scored[0][0] >= 0.90:
                best = scored[0][0]
                for score, part in scored:
                    if score >= max(0.90, best - 0.02) and part not in matches:
                        matches.append(part)
        return matches

    def resolve_doc_scope(self, titles: list[str]) -> tuple[list[str], str]:
        exact = self.exact_part_matches(titles)
        fuzzy = self.fuzzy_internal_part_matches(titles)
        merged = []
        for part in exact + fuzzy:
            if part not in merged:
                merged.append(part)
        if exact:
            return merged, "EXACT_PART_TITLE"
        if fuzzy:
            return merged, "FUZZY_INTERNAL_TITLE"
        if titles:
            return [], "UNMATCHED_TITLE"
        return [], "NO_TITLE"

    def candidates_for_clause(self, scope_part: str | None, doc_key: str | None, number: int) -> list[dict]:
        if scope_part:
            pool = [row for row in self.chunks if row.get("partTitle") == scope_part]
        elif doc_key:
            pool = [row for row in self.chunks if self.doc_key[row["chunkId"]] == doc_key]
        else:
            pool = []
        return [row for row in pool if clause_number(row.get("clauseId")) == number]

    def candidates_for_chapter(self, scope_part: str | None, doc_key: str | None, number: int) -> list[dict]:
        if scope_part:
            pool = [row for row in self.chunks if row.get("partTitle") == scope_part]
        elif doc_key:
            pool = [row for row in self.chunks if self.doc_key[row["chunkId"]] == doc_key]
        else:
            pool = []
        return [row for row in pool if chapter_number(row.get("chapterTitle")) == number]

    def parse_reference(self, source: dict, original: str, ref_index: int) -> dict:
        titles = TITLE_RE.findall(original)
        clause_match = CLAUSE_RE.search(original)
        chapter_match = CHAPTER_RE.search(original)
        scope_matches, scope_match_kind = self.resolve_doc_scope(titles)
        # 《规定》《办法》这类书名号内只有文种、没有具体规章名的写法，仍应按“本规定/本办法”处理，
        # 回退到来源子规章；否则会把本手册内部引用误判为外部文件。
        generic_title_only = bool(titles) and all(
            norm_text(title) in {"规定", "办法", "条例", "细则", "章程", "规则", "本规定", "本办法"}
            for title in titles
        )
        scope_part = None
        scope_doc_key = None
        if len(scope_matches) == 1:
            scope_part = scope_matches[0]
        elif len(scope_matches) > 1:
            scope_part = None
        elif titles and not generic_title_only:
            scope_part = None
        else:
            scope_part = source.get("partTitle")
            if not scope_part:
                scope_doc_key = self.doc_key[source["chunkId"]]
        if generic_title_only and not scope_matches:
            scope_match_kind = "GENERIC_TITLE_FALLBACK_SOURCE_PART"

        base = {
            "sourceChunkId": source["chunkId"],
            "sourceClauseId": source.get("clauseId"),
            "sourcePartTitle": source.get("partTitle"),
            "sourceChapterTitle": source.get("chapterTitle"),
            "refIndexInRow": ref_index,
            "original": original,
            "normalized": norm_text(original),
            "titles": titles,
            "scopeMatchKind": scope_match_kind,
            "matchedPartTitles": scope_matches,
            "resolvedScopePartTitle": scope_part,
            "parsedClauseNumber": None,
            "parsedClauseLabel": None,
            "parsedChapterNumber": None,
            "parsedChapterLabel": None,
            "qualifiers": extract_qualifiers(original),
            "referenceType": None,
            "candidateCount": 0,
            "candidateChunkIds": [],
            "targetChunkId": None,
            "targetType": None,
            "resolution": None,
            "confidence": "LOW",
            "reason": None,
            "reasonText": None,
            "documentLevel": False,
            "selfReference": False,
        }

        if SELF_CLAUSE_RE.search(original) and not clause_match and not chapter_match:
            target = source if source.get("chunkRole") == "PARENT" else self.by_id.get(source.get("parentChunkId"))
            base.update({
                "referenceType": "SELF_CLAUSE",
                "candidateCount": 1 if target else 0,
                "candidateChunkIds": [target["chunkId"]] if target else [],
                "targetChunkId": target["chunkId"] if target else None,
                "targetType": "SELF_CLAUSE_PARENT",
                "resolution": "RESOLVED_EXACT" if target else "UNRESOLVED_EXTERNAL",
                "confidence": "HIGH" if target else "LOW",
                "reason": "SELF_CLAUSE_REFERENCE" if target else "SELF_CLAUSE_PARENT_MISSING",
                "selfReference": True,
            })
            return base

        if clause_match:
            number = cn_numeral_to_int(clause_match.group(1))
            base.update({
                "referenceType": "CLAUSE",
                "parsedClauseNumber": number,
                "parsedClauseLabel": clause_match.group(0).strip(),
                "documentLevel": False,
            })
            if len(scope_matches) > 1:
                base.update({
                    "candidateCount": 0,
                    "resolution": "RESOLVED_AMBIGUOUS",
                    "confidence": "MEDIUM",
                    "reason": "AMBIGUOUS_DOCUMENT_SCOPE",
                })
                return base
            if titles and not scope_matches and not generic_title_only:
                base.update({
                    "resolution": "UNRESOLVED_EXTERNAL",
                    "confidence": "LOW",
                    "reason": "EXTERNAL_DOCUMENT_WITH_CLAUSE_REFERENCE",
                })
                return base
            candidates = self.candidates_for_clause(scope_part, scope_doc_key, number) if number is not None else []
            if chapter_match:
                cnum = cn_numeral_to_int(chapter_match.group(1))
                constrained = [row for row in candidates if chapter_number(row.get("chapterTitle")) == cnum]
                if constrained:
                    candidates = constrained
            parents = [row for row in candidates if row.get("chunkRole") == "PARENT"]
            candidate_ids = sorted([row["chunkId"] for row in candidates], key=natural_key)
            if len(parents) == 1:
                base.update({
                    "candidateCount": len(candidates),
                    "candidateChunkIds": candidate_ids,
                    "targetChunkId": parents[0]["chunkId"],
                    "targetType": "CLAUSE_PARENT",
                    "resolution": "RESOLVED_EXACT",
                    "confidence": "HIGH",
                    "reason": "SAME_SCOPE_CLAUSE_PARENT_PRIORITY",
                })
            elif len(parents) > 1:
                base.update({
                    "candidateCount": len(parents),
                    "candidateChunkIds": sorted([row["chunkId"] for row in parents], key=natural_key),
                    "resolution": "RESOLVED_AMBIGUOUS",
                    "confidence": "MEDIUM",
                    "reason": "MULTIPLE_PARENT_CANDIDATES",
                })
            elif len(candidates) == 1:
                base.update({
                    "candidateCount": 1,
                    "candidateChunkIds": candidate_ids,
                    "targetChunkId": candidates[0]["chunkId"],
                    "targetType": "CLAUSE_CHILD",
                    "resolution": "RESOLVED_EXACT",
                    "confidence": "MEDIUM",
                    "reason": "SAME_SCOPE_SINGLE_CHILD",
                })
            elif len(candidates) > 1:
                base.update({
                    "candidateCount": len(candidates),
                    "candidateChunkIds": candidate_ids,
                    "resolution": "RESOLVED_AMBIGUOUS",
                    "confidence": "MEDIUM",
                    "reason": "MULTIPLE_CHILD_CANDIDATES",
                })
            else:
                base.update({
                    "resolution": "UNRESOLVED_EXTERNAL",
                    "confidence": "LOW",
                    "reason": "TARGET_CLAUSE_NOT_FOUND_IN_SCOPE",
                })
            return base

        if chapter_match:
            number = cn_numeral_to_int(chapter_match.group(1))
            base.update({
                "referenceType": "CHAPTER",
                "parsedChapterNumber": number,
                "parsedChapterLabel": chapter_match.group(0).strip(),
            })
            if len(scope_matches) > 1:
                base.update({
                    "resolution": "RESOLVED_AMBIGUOUS",
                    "confidence": "MEDIUM",
                    "reason": "AMBIGUOUS_DOCUMENT_SCOPE",
                })
                return base
            if titles and not scope_matches and not generic_title_only:
                base.update({
                    "resolution": "UNRESOLVED_EXTERNAL",
                    "confidence": "LOW",
                    "reason": "EXTERNAL_DOCUMENT_WITH_CHAPTER_REFERENCE",
                })
                return base
            candidates = self.candidates_for_chapter(scope_part, scope_doc_key, number) if number is not None else []
            parents = [row for row in candidates if row.get("chunkRole") == "PARENT"]
            if len(parents) == 1:
                base.update({
                    "candidateCount": 1,
                    "candidateChunkIds": [parents[0]["chunkId"]],
                    "targetChunkId": parents[0]["chunkId"],
                    "targetType": "CHAPTER",
                    "resolution": "RESOLVED_EXACT",
                    "confidence": "MEDIUM",
                    "reason": "SINGLE_CHUNK_CHAPTER",
                })
            elif len(parents) > 1:
                base.update({
                    "candidateCount": len(parents),
                    "candidateChunkIds": sorted([row["chunkId"] for row in parents], key=natural_key),
                    "resolution": "RESOLVED_AMBIGUOUS",
                    "confidence": "MEDIUM",
                    "reason": "CHAPTER_HAS_MULTIPLE_CHUNKS",
                })
            else:
                base.update({
                    "resolution": "UNRESOLVED_EXTERNAL",
                    "confidence": "LOW",
                    "reason": "TARGET_CHAPTER_NOT_FOUND_IN_SCOPE",
                })
            return base

        if titles:
            base.update({
                "referenceType": "DOCUMENT",
                "documentLevel": True,
            })
            if scope_matches:
                base.update({
                    "resolution": "UNRESOLVED_EXTERNAL",
                    "confidence": "LOW",
                    "reason": "HANDBOOK_PART_DOCUMENT_LEVEL_NO_CLAUSE",
                })
            else:
                base.update({
                    "resolution": "UNRESOLVED_EXTERNAL",
                    "confidence": "LOW",
                    "reason": "EXTERNAL_DOCUMENT_LEVEL",
                })
            return base

        base.update({
            "referenceType": "GENERIC",
            "documentLevel": True,
            "resolution": "UNRESOLVED_EXTERNAL",
            "confidence": "LOW",
            "reason": "GENERIC_SELF_DOCUMENT_NO_CLAUSE" if SELF_DOC_RE.search(original) else "GENERIC_REFERENCE_NO_CLAUSE",
        })
        return base

    @staticmethod
    def strip_hierarchy_prefix(text: str) -> str:
        return re.sub(r"^\[[^\]]*\]\s*", "", (text or "").strip())

    @staticmethod
    def bigrams(text: str) -> set[str]:
        cleaned = re.sub(r"[^\u4e00-\u9fffA-Za-z0-9]+", "", text or "")
        return {cleaned[i:i + 2] for i in range(len(cleaned) - 1)} if len(cleaned) > 1 else set()

    def adjacent_companion(self, proviso: dict) -> list[dict]:
        """同章 chunkIndex±1 的严格互补检查；±2 仅在 ±1 被同条子块挡住时兜底。"""
        index = self.index[proviso["chunkId"]]
        doc_key = self.doc_key[proviso["chunkId"]]
        chapter = proviso.get("chapterTitle")
        accepted = []
        plus_minus_one_blocked = False
        for distance in (1, 2):
            if distance == 2:
                if not plus_minus_one_blocked:
                    continue
                self.adjacent_stats["distance2FallbackEvaluated"] += 1
            for direction in (-1, 1):
                neighbor_index = index + direction * distance
                if not (0 <= neighbor_index < len(self.chunks)):
                    continue
                neighbor = self.chunks[neighbor_index]
                if self.doc_key[neighbor["chunkId"]] != doc_key:
                    continue
                if neighbor.get("chapterTitle") != chapter:
                    continue
                if distance == 1:
                    self.adjacent_stats["pairsEvaluated"] += 1
                    if neighbor.get("chunkIndex") == proviso.get("chunkIndex"):
                        plus_minus_one_blocked = True
                    diff = (neighbor.get("chunkIndex") or 0) - (proviso.get("chunkIndex") or 0)
                    if abs(diff) != 1:
                        continue
                    self.adjacent_stats["pairsWithIndexPlusMinus1"] += 1
                else:
                    diff = (neighbor.get("chunkIndex") or 0) - (proviso.get("chunkIndex") or 0)
                    if abs(diff) != 1:
                        continue
                neighbor_text = self.strip_hierarchy_prefix(neighbor.get("text", ""))
                overlap = len(self.bigrams(proviso.get("text", "")) & self.bigrams(neighbor.get("text", "")))
                if overlap < 8:
                    continue
                relation = None
                if STRONG_START_RE.match(neighbor_text):
                    relation = "ADJACENT_CLAUSE_PROVISO"
                elif (proviso.get("text", "").rstrip().endswith(("：", ":", "如下"))
                      and ENUM_START_RE.match(neighbor_text)):
                    relation = "ADJACENT_ENUMERATION"
                if not relation:
                    continue
                accepted.append({
                    "chunkId": neighbor["chunkId"],
                    "role": neighbor.get("chunkRole"),
                    "relation": relation,
                    "confidence": "HIGH" if relation == "ADJACENT_CLAUSE_PROVISO" else "MEDIUM",
                    "basis": BASIS_TEXT[relation].format(diff=diff),
                    "sharedTriggers": [],
                    "distance": distance,
                })
                self.adjacent_stats["accepted" if distance == 1 else "distance2Accepted"] += 1
        return accepted

    def build_proviso_companions(self) -> list[dict]:
        entries = []
        for row in sorted(self.chunks, key=chunk_sort_key):
            meta = self.metadata.get(row["chunkId"], {})
            if not meta.get("hasProviso"):
                continue
            role = row.get("chunkRole")
            companions = []

            if role == "CHILD":
                parent = self.by_id.get(row.get("parentChunkId"))
                if parent:
                    companions.append({
                        "chunkId": parent["chunkId"],
                        "role": "PARENT",
                        "relation": "SAME_CLAUSE_PARENT",
                        "confidence": "HIGH",
                        "basis": BASIS_TEXT["SAME_CLAUSE_PARENT"].format(clause=row.get("clauseId") or "同一条"),
                        "sharedTriggers": [],
                        "distance": 0,
                    })
                siblings = self.children.get(row.get("parentChunkId"), [])
                position = next((i for i, item in enumerate(siblings) if item["chunkId"] == row["chunkId"]), -1)
                stripped = self.strip_hierarchy_prefix(row.get("text", ""))
                if position > 0:
                    previous = siblings[position - 1]
                    previous_tail = (previous.get("text") or "").rstrip()
                    if STRONG_START_RE.match(stripped) and previous_tail.endswith(("，", "；", "、", "：", ",", ";", ":")):
                        companions.append({
                            "chunkId": previous["chunkId"],
                            "role": "CHILD",
                            "relation": "SPLIT_CHILD_CONTINUATION_PREV",
                            "confidence": "MEDIUM",
                            "basis": "当前子块以强但书/条件词开头，上一同条子块以逗号或分号收尾，属于同一列举的跨块续写。",
                            "sharedTriggers": [],
                            "distance": 0,
                        })
                if position + 1 < len(siblings):
                    tail = (row.get("text") or "").rstrip()
                    if tail.endswith(("，", "；", "、", "：", ",", ";", ":")):
                        companions.append({
                            "chunkId": siblings[position + 1]["chunkId"],
                            "role": "CHILD",
                            "relation": "SPLIT_CHILD_CONTINUATION_NEXT",
                            "confidence": "HIGH",
                            "basis": BASIS_TEXT["SPLIT_CHILD_CONTINUATION_NEXT"].format(last=tail[-1]),
                            "sharedTriggers": [],
                            "distance": 0,
                        })
            elif role == "PARENT":
                kids = self.children.get(row["chunkId"], [])
                triggers = [t for t in meta.get("provisoTriggers", []) if len(norm_text(t)) >= 4 or STRONG_PROVISO_RE.search(t)]
                for kid in kids:
                    kid_meta = self.metadata.get(kid["chunkId"], {})
                    kid_norm = norm_text(kid.get("text", ""))
                    shared = [t for t in triggers if norm_text(t) and norm_text(t) in kid_norm]
                    if kid_meta.get("hasProviso"):
                        companions.append({
                            "chunkId": kid["chunkId"],
                            "role": "CHILD",
                            "relation": "CHILD_FLAGGED_PROVISO",
                            "confidence": "HIGH",
                            "basis": BASIS_TEXT["CHILD_FLAGGED_PROVISO"],
                            "sharedTriggers": shared[:5],
                            "distance": 0,
                        })
                    elif shared:
                        strong = any(STRONG_PROVISO_RE.search(t) for t in shared)
                        companions.append({
                            "chunkId": kid["chunkId"],
                            "role": "CHILD",
                            "relation": "CHILD_CONTAINS_PROVISO_TRIGGER",
                            "confidence": "HIGH" if strong else "MEDIUM",
                            "basis": BASIS_TEXT["CHILD_CONTAINS_PROVISO_TRIGGER"].format(
                                triggers="、".join(f"“{t}”" for t in shared[:3])
                            ),
                            "sharedTriggers": shared[:5],
                            "distance": 0,
                        })

            companions.extend(self.adjacent_companion(row))

            # 同一邻居只保留一条最高置信度记录，避免父/子双向重复计数。
            merged: dict[str, dict] = {}
            for comp in companions:
                old = merged.get(comp["chunkId"])
                if old is None or CONF_RANK[comp["confidence"]] > CONF_RANK[old["confidence"]]:
                    merged[comp["chunkId"]] = comp
                elif comp.get("sharedTriggers"):
                    old["sharedTriggers"] = sorted(set(old.get("sharedTriggers", [])) | set(comp["sharedTriggers"]))
            companions = sorted(merged.values(), key=lambda item: natural_key(item["chunkId"]))
            overall = "LOW"
            for comp in companions:
                if CONF_RANK[comp["confidence"]] > CONF_RANK[overall]:
                    overall = comp["confidence"]

            empty_reason = None
            if not companions:
                if role == "CHILD" and not row.get("parentChunkId"):
                    empty_reason = "CHILD_NO_PARENT"
                elif self.children.get(row["chunkId"]):
                    empty_reason = "PARENT_PROVISO_NO_CHILD_MATCH"
                else:
                    empty_reason = "PARENT_PROVISO_SELF_CONTAINED"

            entries.append({
                "chunkId": row["chunkId"],
                "role": role,
                "clauseId": row.get("clauseId"),
                "partTitle": row.get("partTitle"),
                "chapterTitle": row.get("chapterTitle"),
                "chunkIndex": row.get("chunkIndex"),
                "provisoTriggers": meta.get("provisoTriggers", []),
                "companions": companions,
                "mandatoryCompanionChunkIds": [comp["chunkId"] for comp in companions],
                "confidence": overall,
                "status": "BOUND" if companions else "NO_RELIABLE_COMPANION",
                "emptyReason": empty_reason,
                "emptyReasonText": EMPTY_REASON_TEXT.get(empty_reason) if empty_reason else None,
            })
        return entries

    def add_edge(self, source_id: str, neighbor_id: str, relation: str, source: str,
                 confidence: str, basis_code: str | None = None,
                 original_ref: str | None = None) -> None:
        if source_id == neighbor_id and relation != "CROSS_REFERENCE":
            return
        bucket = self.adjacency[source_id]
        key = (neighbor_id, relation)
        edge = bucket.get(key)
        if edge is None:
            edge = {
                "neighborChunkId": neighbor_id,
                "relation": relation,
                "source": source,
                "confidence": confidence,
            }
            bucket[key] = edge
        elif CONF_RANK[confidence] > CONF_RANK[edge["confidence"]]:
            edge["confidence"] = confidence
        if basis_code:
            codes = set(edge.get("basisCodes", []))
            codes.add(basis_code)
            edge["basisCodes"] = sorted(codes)
        if original_ref:
            refs = set(edge.get("originalRefs", []))
            refs.add(original_ref)
            edge["originalRefs"] = sorted(refs, key=lambda value: (natural_key(value), value))
            edge["refCount"] = len(refs)
            if CONF_RANK[confidence] > CONF_RANK[edge["confidence"]]:
                edge["confidence"] = confidence

    def build(self) -> dict:
        child_bindings = []
        sibling_groups = []

        # 1) 父子与兄弟：结构事实，双向入邻接表。
        for row in sorted(self.chunks, key=chunk_sort_key):
            if row.get("chunkRole") != "CHILD":
                continue
            parent_id = row.get("parentChunkId")
            parent = self.by_id.get(parent_id)
            if not parent:
                continue
            child_bindings.append({
                "childChunkId": row["chunkId"],
                "parentChunkId": parent_id,
                "clauseId": row.get("clauseId"),
                "partTitle": row.get("partTitle"),
                "chapterTitle": row.get("chapterTitle"),
                "relation": "CHILD_PARENT",
                "bidirectional": True,
                "source": "K3_STRUCTURE",
                "confidence": "HIGH",
            })
            self.add_edge(row["chunkId"], parent_id, "CHILD_PARENT", "K3_STRUCTURE", "HIGH")
            self.add_edge(parent_id, row["chunkId"], "CHILD_PARENT", "K3_STRUCTURE", "HIGH")

        for parent_id in sorted(self.children, key=natural_key):
            kids = self.children[parent_id]
            if len(kids) < 2:
                continue
            parent = self.by_id.get(parent_id, {})
            sibling_groups.append({
                "parentChunkId": parent_id,
                "clauseId": parent.get("clauseId"),
                "partTitle": parent.get("partTitle"),
                "chapterTitle": parent.get("chapterTitle"),
                "siblingChunkIds": [kid["chunkId"] for kid in kids],
                "siblingPairCount": len(kids) * (len(kids) - 1) // 2,
                "directedEdgeCount": len(kids) * (len(kids) - 1),
                "relation": "CHILD_SIBLING",
                "source": "K3_STRUCTURE",
                "confidence": "HIGH",
            })
            for left, right in combinations(kids, 2):
                self.add_edge(left["chunkId"], right["chunkId"], "CHILD_SIBLING", "K3_STRUCTURE", "HIGH")
                self.add_edge(right["chunkId"], left["chunkId"], "CHILD_SIBLING", "K3_STRUCTURE", "HIGH")

        # 2) 但书伴随：只连可解释的主规则—例外/续写关系。
        proviso_entries = self.build_proviso_companions()
        unique_proviso_pairs = set()
        for entry in proviso_entries:
            for comp in entry["companions"]:
                pair = tuple(sorted((entry["chunkId"], comp["chunkId"]), key=natural_key))
                unique_proviso_pairs.add(pair)
                self.add_edge(entry["chunkId"], comp["chunkId"], "PROVISO_COMPANION",
                              "K3_PROVISO", comp["confidence"], comp["relation"])
                self.add_edge(comp["chunkId"], entry["chunkId"], "PROVISO_COMPANION",
                              "K3_PROVISO", comp["confidence"], comp["relation"])

        # 3) 跨条引用：逐条解析，只给唯一确定的目标加有向边。
        cross_refs = []
        for meta_row in sorted(self.metadata.values(), key=lambda item: natural_key(item["chunkId"])):
            source = self.by_id[meta_row["chunkId"]]
            for ref_index, original in enumerate(meta_row.get("crossReferencedClauses") or []):
                parsed = self.parse_reference(source, original, ref_index)
                cross_refs.append(parsed)

        cross_ref_edges = set()
        cross_refs.sort(key=lambda ref: (
            natural_key(ref["sourceChunkId"]),
            natural_key(ref["original"]),
            ref["refIndexInRow"],
        ))
        for ref in cross_refs:
            if ref["resolution"] != "RESOLVED_EXACT" or not ref["targetChunkId"]:
                continue
            if ref["targetChunkId"] == ref["sourceChunkId"]:
                # 自环在邻接表里没有检索价值，但保留在 crossReferences 审计中。
                continue
            cross_ref_edges.add((ref["sourceChunkId"], ref["targetChunkId"]))
            self.add_edge(ref["sourceChunkId"], ref["targetChunkId"], "CROSS_REFERENCE",
                          "K3_CROSSREF", ref["confidence"], ref["reason"], ref["original"])

        adjacency = {}
        for chunk_id in sorted(self.adjacency, key=natural_key):
            edges = sorted(
                self.adjacency[chunk_id].values(),
                key=lambda edge: (REL_ORDER.get(edge["relation"], 99), natural_key(edge["neighborChunkId"])),
            )
            adjacency[chunk_id] = edges

        counts = self._build_counts(child_bindings, sibling_groups, proviso_entries,
                                   cross_refs, cross_ref_edges, adjacency)
        return {
            "schemaVersion": SCHEMA_VERSION,
            "generatedAt": generated_at(),
            "generator": {
                "script": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
                "version": SCRIPT_VERSION,
                "deterministic": True,
                "apiCalls": 0,
                "databaseCalls": 0,
            },
            "inputs": [
                {"path": CHUNKS_REL, "sha256": INPUT_HASHES[CHUNKS_REL], "rows": len(self.chunks)},
                {"path": METADATA_REL, "sha256": INPUT_HASHES[METADATA_REL], "rows": len(self.metadata)},
            ],
            "counts": counts,
            "adjacency": adjacency,
            "childParentBindings": child_bindings,
            "siblingGroups": sibling_groups,
            "provisoCompanions": proviso_entries,
            "crossReferences": cross_refs,
        }

    def _build_counts(self, child_bindings, sibling_groups, proviso_entries,
                      cross_refs, cross_ref_edges, adjacency) -> dict:
        ref_resolution = Counter(ref["resolution"] for ref in cross_refs)
        ref_types = Counter(ref["referenceType"] for ref in cross_refs)
        ref_reasons = Counter(ref["reason"] for ref in cross_refs)

        rows = defaultdict(list)
        for ref in cross_refs:
            rows[ref["sourceChunkId"]].append(ref)
        row_best = Counter()
        rows_with_exact = 0
        rows_with_ambiguous = 0
        rows_all_external = 0
        for refs in rows.values():
            if any(ref["resolution"] == "RESOLVED_EXACT" for ref in refs):
                row_best["RESOLVED_EXACT"] += 1
                rows_with_exact += 1
            elif any(ref["resolution"] == "RESOLVED_AMBIGUOUS" for ref in refs):
                row_best["RESOLVED_AMBIGUOUS"] += 1
            else:
                row_best["UNRESOLVED_EXTERNAL"] += 1
            if any(ref["resolution"] == "RESOLVED_AMBIGUOUS" for ref in refs):
                rows_with_ambiguous += 1
            if all(ref["resolution"] == "UNRESOLVED_EXTERNAL" for ref in refs):
                rows_all_external += 1

        relation_counts = Counter()
        for edges in adjacency.values():
            for edge in edges:
                relation_counts[edge["relation"]] += 1

        clause_bearing_types = {"CLAUSE", "SELF_CLAUSE", "CHAPTER"}
        clause_bearing_refs = [ref for ref in cross_refs if ref["referenceType"] in clause_bearing_types]
        clause_bearing_exact = sum(1 for ref in clause_bearing_refs if ref["resolution"] == "RESOLVED_EXACT")
        rows_with_clause = [cid for cid, refs in rows.items()
                            if any(ref["referenceType"] in clause_bearing_types for ref in refs)]
        rows_with_clause_exact = sum(
            1 for cid in rows_with_clause
            if any(ref["resolution"] == "RESOLVED_EXACT" for ref in rows[cid])
        )

        proviso_pairs = set()
        for entry in proviso_entries:
            for comp in entry["companions"]:
                proviso_pairs.add(tuple(sorted((entry["chunkId"], comp["chunkId"]), key=natural_key)))

        return {
            "chunksTotal": len(self.chunks),
            "children": len(child_bindings),
            "parentsWithChildren": len(self.children),
            "proviso": sum(1 for entry in proviso_entries),
            "provisoParent": sum(1 for entry in proviso_entries if entry["role"] == "PARENT"),
            "provisoChild": sum(1 for entry in proviso_entries if entry["role"] == "CHILD"),
            "provisoBound": sum(1 for entry in proviso_entries if entry["companions"]),
            "provisoWithoutCompanion": sum(1 for entry in proviso_entries if not entry["companions"]),
            "provisoCompanionRecords": sum(len(entry["companions"]) for entry in proviso_entries),
            "crossrefRows": len(rows),
            "crossrefRefs": len(cross_refs),
            "crossRef": {
                "refsByResolution": dict(sorted(ref_resolution.items())),
                "refsByType": dict(sorted(ref_types.items())),
                "refsByReason": dict(sorted(ref_reasons.items())),
                "rowsByBestResolution": dict(sorted(row_best.items())),
                "rowsWithAtLeastOneExact": rows_with_exact,
                "rowsWithAtLeastOneAmbiguous": rows_with_ambiguous,
                "rowsAllExternal": rows_all_external,
                "clauseBearingRefs": len(clause_bearing_refs),
                "clauseBearingExactRefs": clause_bearing_exact,
                "clauseBearingExactRate": round(clause_bearing_exact / len(clause_bearing_refs), 6) if clause_bearing_refs else 0.0,
                "documentOrGenericRefs": len(cross_refs) - len(clause_bearing_refs),
                "clauseBearingRows": len(rows_with_clause),
                "clauseBearingExactRows": rows_with_clause_exact,
                "clauseBearingExactRowRate": round(rows_with_clause_exact / len(rows_with_clause), 6) if rows_with_clause else 0.0,
                "documentOrGenericRows": len(rows) - len(rows_with_clause),
                "exactRefRate": round(ref_resolution.get("RESOLVED_EXACT", 0) / len(cross_refs), 6) if cross_refs else 0.0,
                "exactRowRate": round(rows_with_exact / len(rows), 6) if rows else 0.0,
            },
            "edges": {
                "childParentPairs": len(child_bindings),
                "childParentDirectedEdges": sum(1 for edges in adjacency.values() for edge in edges if edge["relation"] == "CHILD_PARENT"),
                "siblingPairs": sum(group["siblingPairCount"] for group in sibling_groups),
                "siblingDirectedEdges": sum(1 for edges in adjacency.values() for edge in edges if edge["relation"] == "CHILD_SIBLING"),
                "provisoCompanionPairs": len(proviso_pairs),
                "provisoCompanionDirectedEdges": sum(1 for edges in adjacency.values() for edge in edges if edge["relation"] == "PROVISO_COMPANION"),
                "crossRefDirectedEdges": len(cross_ref_edges),
                "totalDirectedEdges": sum(len(edges) for edges in adjacency.values()),
                "byRelation": dict(sorted(relation_counts.items())),
            },
            "adjacency": {
                "chunks": len(adjacency),
                "nonEmptyChunks": sum(1 for edges in adjacency.values() if edges),
                "isolatedChunks": sum(1 for edges in adjacency.values() if not edges),
            },
        }


def generated_at() -> str:
    """同一 Git HEAD 下保持字节稳定；允许用 K3_GENERATED_AT 显式覆盖。"""
    override = os.environ.get("K3_GENERATED_AT")
    if override:
        return override
    try:
        result = subprocess.run(
            ["git", "log", "-1", "--format=%cI", "HEAD"],
            cwd=REPO_ROOT, capture_output=True, text=True, encoding="utf-8", check=True,
        )
        value = result.stdout.strip()
        if value:
            return value
    except Exception:
        pass
    return "1970-01-01T00:00:00Z"


def git_head() -> tuple[str, str]:
    try:
        result = subprocess.run(
            ["git", "rev-parse", "HEAD"],
            cwd=REPO_ROOT, capture_output=True, text=True, encoding="utf-8", check=True,
        )
        full = result.stdout.strip()
        return full, full[:8]
    except Exception:
        return "UNKNOWN", "UNKNOWN"


def build_summary(payload: dict, stats: dict) -> str:
    counts = payload["counts"]
    edges = counts["edges"]
    cross = counts["crossRef"]
    refs = cross["refsByResolution"]
    rows = cross["rowsByBestResolution"]
    proviso_entries = payload["provisoCompanions"]
    bound = sum(1 for entry in proviso_entries if entry["companions"])
    empty = len(proviso_entries) - bound
    companion_records = sum(len(entry["companions"]) for entry in proviso_entries)
    proviso_pairs = edges["provisoCompanionPairs"]
    proviso_directed = edges["provisoCompanionDirectedEdges"]
    confidence = Counter(entry["confidence"] for entry in proviso_entries)
    relations = Counter(comp["relation"] for entry in proviso_entries for comp in entry["companions"])
    empty_reasons = Counter(entry["emptyReason"] for entry in proviso_entries if entry["emptyReason"])
    reasons = cross["refsByReason"]
    total_refs = counts["crossrefRefs"]
    total_rows = counts["crossrefRows"]
    exact_refs = refs.get("RESOLVED_EXACT", 0)
    ambiguous_refs = refs.get("RESOLVED_AMBIGUOUS", 0)
    external_refs = refs.get("UNRESOLVED_EXTERNAL", 0)
    exact_rows = rows.get("RESOLVED_EXACT", 0)
    ambiguous_rows = rows.get("RESOLVED_AMBIGUOUS", 0)
    external_rows = rows.get("UNRESOLVED_EXTERNAL", 0)
    exact_ref_rate = exact_refs / total_refs * 100 if total_refs else 0.0
    exact_row_rate = exact_rows / total_rows * 100 if total_rows else 0.0
    exact_self_loops = sum(
        1 for ref in payload["crossReferences"]
        if ref["resolution"] == "RESOLVED_EXACT" and ref["targetChunkId"] == ref["sourceChunkId"]
    )
    duplicate_reduction = exact_refs - exact_self_loops - edges["crossRefDirectedEdges"]

    lines = [
        "# K3 邻接图谱摘要：但书 + 子块 + 跨条引用",
        "",
        f"- schema：`{payload['schemaVersion']}`",
        f"- 生成时间：`{payload['generatedAt']}`；Git HEAD：`{stats['gitHeadShort']}`",
        f"- 输入：`chunks_2025.jsonl` {counts['chunksTotal']:,} 条；`handbook_2025_clause_metadata.jsonl` 1,281 条",
        "- 运行边界：纯 Python 标准库、零 API、零数据库；未调用 DeepSeek 或本地 PG16。",
        "",
        "## 1. 结构强绑定",
        "",
        "| 指标 | 数量 |",
        "| --- | ---: |",
        f"| CHILD 子块 | {counts['children']} |",
        f"| 有子块的父块 | {counts['parentsWithChildren']} |",
        f"| 父子绑定（双向） | {edges['childParentPairs']} 对 / {edges['childParentDirectedEdges']} 条有向邻接 |",
        f"| 兄弟边（同父两两） | {edges['siblingPairs']} 对 / {edges['siblingDirectedEdges']} 条有向邻接 |",
        f"| 邻接表覆盖 | {counts['adjacency']['chunks']:,} 个 chunkId，非空 {counts['adjacency']['nonEmptyChunks']}，孤立 {counts['adjacency']['isolatedChunks']} |",
        "",
        "说明：`chunkIndex` 是切片在手册中的全局顺序号；同一父块的子块依次占用后续序号，因此 ±1 邻接对父块常是相邻条/首个子块，对子块则是相邻兄弟。父子与兄弟关系按 `parentChunkId` 和子块序列确定，不靠数字猜测。",
        "",
        "## 2. 但书防截断绑定",
        "",
        "| 指标 | 数量 |",
        "| --- | ---: |",
        f"| hasProviso=true | {counts['proviso']}（PARENT {counts['provisoParent']} / CHILD {counts['provisoChild']}） |",
        f"| 至少获得 1 个强制伴随 | {bound}（{bound / counts['proviso'] * 100:.2f}%） |",
        f"| 明确无可靠伴随（空数组） | {empty} |",
        f"| 伴随记录数 | {companion_records} |",
        f"| 去重后的伴随对 | {proviso_pairs} 对 / {proviso_directed} 条有向邻接 |",
        "",
        "| 伴随关系 | 条数 |",
        "| --- | ---: |",
    ]
    for relation in ("SAME_CLAUSE_PARENT", "CHILD_FLAGGED_PROVISO", "CHILD_CONTAINS_PROVISO_TRIGGER",
                     "SPLIT_CHILD_CONTINUATION_NEXT", "SPLIT_CHILD_CONTINUATION_PREV",
                     "ADJACENT_CLAUSE_PROVISO", "ADJACENT_ENUMERATION"):
        lines.append(f"| `{relation}` | {relations.get(relation, 0)} |")

    lines += [
        "",
        f"置信度分布：HIGH {confidence.get('HIGH', 0)}、MEDIUM {confidence.get('MEDIUM', 0)}、LOW {confidence.get('LOW', 0)}（LOW 表示无可靠伴随）。",
        f"空伴随原因：父块自含但书 {empty_reasons.get('PARENT_PROVISO_SELF_CONTAINED', 0)}；父块有子块但无触发词复现 {empty_reasons.get('PARENT_PROVISO_NO_CHILD_MATCH', 0)}。",
        f"同章 `chunkIndex±1` 检查：评估 {stats['proviso']['adjacentCheck']['pairsEvaluated']} 个邻接对，其中真正 ±1 {stats['proviso']['adjacentCheck']['pairsWithIndexPlusMinus1']} 个，接受 {stats['proviso']['adjacentCheck']['accepted']} 个；±2 兜底评估 {stats['proviso']['adjacentCheck']['distance2FallbackEvaluated']} 次、接受 {stats['proviso']['adjacentCheck']['distance2Accepted']} 个。",
        "±2 触发条件：仅当 ±1 邻居与当前块 `chunkIndex` 相同（同条子块挡住、无法判断跨条）时才检查 ±2；本数据切片序号全局递增，故 ±2 未实际触发。",
        "",
        "边界：父块自身已含但书全文时，不强行连接相邻无关条款；只有子块复现触发词、子块自身被 4A 标记、或跨块列举被截断时才建立伴随边。",
        "",
        "## 3. 跨条引用静态解析",
        "",
        "| 口径 | RESOLVED_EXACT | RESOLVED_AMBIGUOUS | UNRESOLVED_EXTERNAL | 合计 |",
        "| --- | ---: | ---: | ---: | ---: |",
        f"| 引用条数 | {exact_refs} | {ambiguous_refs} | {external_refs} | {total_refs} |",
        f"| 涉及行数（取该行最好结果） | {exact_rows} | {ambiguous_rows} | {external_rows} | {total_rows} |",
        "",
        f"- 条级精确率：**{exact_ref_rate:.2f}%**（{exact_refs}/{total_refs}）；行级精确率：**{exact_row_rate:.2f}%**（{exact_rows}/{total_rows}）。",
        f"- 若只统计真正带“第X条/第X章/本条”的引用：{cross['clauseBearingRefs']} 条中 EXACT {cross['clauseBearingExactRefs']} 条，精确率 **{cross['clauseBearingExactRate'] * 100:.2f}%**；其余 {cross['documentOrGenericRefs']} 条是文档级/泛引用，按规范不猜目标。",
        f"- 行级同口径：{cross['clauseBearingRows']} 行中 EXACT {cross['clauseBearingExactRows']} 行（{cross['clauseBearingExactRowRate'] * 100:.2f}%）；其余 {cross['documentOrGenericRows']} 行只有文档级/泛引用。",
        f"- 有向跨引邻接边：{edges['crossRefDirectedEdges']} 条（{exact_refs} 条精确引用中，{exact_self_loops} 条自环不入邻接、{duplicate_reduction} 组同 source→target 重复合并后为 {edges['crossRefDirectedEdges']} 条）。",
        "",
        "主要未解析原因：",
        "",
        "| 原因 | 条数 | 说明 |",
        "| --- | ---: | --- |",
        f"| `EXTERNAL_DOCUMENT_LEVEL` | {reasons.get('EXTERNAL_DOCUMENT_LEVEL', 0)} | 外部法律、法规、政策文件级引用，无具体条款号 |",
        f"| `HANDBOOK_PART_DOCUMENT_LEVEL_NO_CLAUSE` | {reasons.get('HANDBOOK_PART_DOCUMENT_LEVEL_NO_CLAUSE', 0)} | 本手册内规章的文档级引用，无具体条款号 |",
        f"| `GENERIC_REFERENCE_NO_CLAUSE` | {reasons.get('GENERIC_REFERENCE_NO_CLAUSE', 0)} | “国家/学校有关规定”等泛引用 |",
        f"| `GENERIC_SELF_DOCUMENT_NO_CLAUSE` | {reasons.get('GENERIC_SELF_DOCUMENT_NO_CLAUSE', 0)} | “本办法/本规定”等本文档泛引用 |",
        f"| `TARGET_CLAUSE_NOT_FOUND_IN_SCOPE` | {reasons.get('TARGET_CLAUSE_NOT_FOUND_IN_SCOPE', 0)} | 同范围内无该条（如综合测评“第六条”缺号） |",
        "",
        "典型未解析/边界样例：",
    ]
    wanted_reasons = [
        "EXTERNAL_DOCUMENT_LEVEL",
        "HANDBOOK_PART_DOCUMENT_LEVEL_NO_CLAUSE",
        "GENERIC_REFERENCE_NO_CLAUSE",
        "GENERIC_SELF_DOCUMENT_NO_CLAUSE",
        "TARGET_CLAUSE_NOT_FOUND_IN_SCOPE",
        "CHAPTER_HAS_MULTIPLE_CHUNKS",
    ]
    for reason in wanted_reasons:
        ref = next((item for item in payload["crossReferences"] if item["reason"] == reason), None)
        if ref is None:
            continue
        extra = f"，候选 {ref['candidateCount']}" if ref["candidateCount"] else ""
        lines.append(f"- `{ref['sourceChunkId']}`：`{ref['original']}` → `{reason}`{extra}")
    lines += [
        "",
        "## 4. 解析口径与已知边界",
        "",
        "- 条号支持中文数字与阿拉伯数字；`本规定第四条`、`本《规定》第四十七条`、`第五条规定的基本条件` 等前缀/后缀均归一到“第 X 条”。",
        "- `generatedAt` 取当前 Git HEAD 的提交时间（可用 `K3_GENERATED_AT` 覆盖），因此同一 HEAD 下重复运行输出字节一致。",
        "- 同一子规章内命中同条时，父块 + 子块同时存在则优先解析到 `PARENT`，并把全部同条候选写入 `candidateChunkIds`。",
        "- 章级引用若命中多个切片，标 `RESOLVED_AMBIGUOUS`、`targetChunkId=null`，不擅自选第一条；本数据中 `clause-0759` 的“第六章”命中 7 个父块。",
        "- 外部法律、无条款号的文档级引用和泛引用不猜目标，统一 `UNRESOLVED_EXTERNAL`；这不是解析失败率，而是引用本身没有可落到 chunk 的条款号。",
        "- `clause-0481`/`clause-0481-child-05` 的“第六条第四款”在同子规章内无第六条（条号从第五条跳到第七条），如实标未解析。",
        "- 伴随边只使用可解释信号：同条父子、子块复现但书触发词、子块自身 hasProviso、跨块列举截断、严格相邻条强但书互补；未做同章全量连边。",
        "",
        "## 5. 产物与复现",
        "",
        f"- JSON：`{stats['outputs']['json']['path']}`（{stats['outputs']['json']['bytes']:,} bytes，SHA-256 `{stats['outputs']['json']['sha256']}`）",
        f"- 摘要：`tools/offline-deepseek-batch/kb_enrichment/outputs/{SUMMARY_NAME}`（SHA-256 见 `k3_stats.json`）",
        f"- 统计：`artifacts/deepseek-batch-20261204/kb_enrichment/logs/k3_stats.json`",
        "",
        "```bash",
        "python3 tools/offline-deepseek-batch/kb_enrichment/build_k3_adjacency_graph.py",
        "python3 - <<'PY'",
        "import hashlib",
        "from pathlib import Path",
        "a=Path('tools/offline-deepseek-batch/kb_enrichment/outputs/proviso_and_ref_adjacency_v1.json')",
        "b=Path('artifacts/deepseek-batch-20261204/kb_enrichment/outputs/proviso_and_ref_adjacency_v1.json')",
        "print(hashlib.sha256(a.read_bytes()).hexdigest())",
        "print(hashlib.sha256(b.read_bytes()).hexdigest())",
        "PY",
        "```",
        "",
    ]
    return "\n".join(lines)


def validate_payload(payload: dict, chunks: list[dict], metadata_rows: list[dict]) -> list[str]:
    errors = []
    adjacency = payload["adjacency"]
    child_bindings = payload["childParentBindings"]
    sibling_groups = payload["siblingGroups"]
    proviso = payload["provisoCompanions"]
    cross_refs = payload["crossReferences"]
    chunk_ids = {row["chunkId"] for row in chunks}

    if len(adjacency) != len(chunks):
        errors.append(f"adjacency keys {len(adjacency)} != chunks {len(chunks)}")
    if len(child_bindings) != 140:
        errors.append(f"childParentBindings {len(child_bindings)} != 140")
    if len(proviso) != 326:
        errors.append(f"provisoCompanions {len(proviso)} != 326")
    if len(cross_refs) != 307:
        errors.append(f"crossReferences {len(cross_refs)} != 307")
    if len({ref["sourceChunkId"] for ref in cross_refs}) != 205:
        errors.append("crossReferences source rows != 205")

    child_ids = {row["chunkId"] for row in chunks if row.get("chunkRole") == "CHILD"}
    bound_child_ids = {row["childChunkId"] for row in child_bindings}
    if child_ids != bound_child_ids:
        errors.append(f"CHILD binding mismatch: missing {len(child_ids - bound_child_ids)}, extra {len(bound_child_ids - child_ids)}")

    sibling_pair_total = 0
    for group in sibling_groups:
        n = len(group["siblingChunkIds"])
        sibling_pair_total += n * (n - 1) // 2
    if sibling_pair_total != 216:
        errors.append(f"sibling pair total {sibling_pair_total} != 216")

    proviso_ids = {row["chunkId"] for row in metadata_rows if row.get("hasProviso")}
    entry_ids = {row["chunkId"] for row in proviso}
    if proviso_ids != entry_ids:
        errors.append(f"proviso entry mismatch: missing {len(proviso_ids - entry_ids)}, extra {len(entry_ids - proviso_ids)}")

    cross_rows = {row["chunkId"] for row in metadata_rows if row.get("crossReferencedClauses")}
    ref_rows = {ref["sourceChunkId"] for ref in cross_refs}
    if cross_rows != ref_rows:
        errors.append(f"crossref row mismatch: missing {len(cross_rows - ref_rows)}, extra {len(ref_rows - cross_rows)}")

    for chunk_id, edges in adjacency.items():
        for edge in edges:
            if edge["neighborChunkId"] not in chunk_ids:
                errors.append(f"dangling neighbor {edge['neighborChunkId']} from {chunk_id}")
            if edge["relation"] in ("CHILD_PARENT", "CHILD_SIBLING", "PROVISO_COMPANION"):
                reverse = [item for item in adjacency.get(edge["neighborChunkId"], [])
                           if item["neighborChunkId"] == chunk_id and item["relation"] == edge["relation"]]
                if not reverse:
                    errors.append(f"missing reverse edge {chunk_id} -> {edge['neighborChunkId']} {edge['relation']}")
    for entry in proviso:
        if entry["chunkId"] not in chunk_ids:
            errors.append(f"proviso chunk missing {entry['chunkId']}")
        for comp in entry["companions"]:
            if comp["chunkId"] not in chunk_ids:
                errors.append(f"companion chunk missing {comp['chunkId']} from {entry['chunkId']}")
            if comp["chunkId"] == entry["chunkId"]:
                errors.append(f"self companion {entry['chunkId']}")
    for ref in cross_refs:
        if ref["targetChunkId"] and ref["targetChunkId"] not in chunk_ids:
            errors.append(f"crossref target missing {ref['targetChunkId']}")
    return errors


def main() -> int:
    chunks_path = REPO_ROOT / CHUNKS_REL
    metadata_path = REPO_ROOT / METADATA_REL
    for path in (chunks_path, metadata_path):
        if not path.exists():
            raise SystemExit(f"缺少只读输入: {path}")

    global INPUT_HASHES
    INPUT_HASHES = {
        CHUNKS_REL: sha256_file(chunks_path),
        METADATA_REL: sha256_file(metadata_path),
    }

    chunks = load_jsonl(chunks_path)
    metadata_rows = load_jsonl(metadata_path)
    if len(chunks) != 1281 or len(metadata_rows) != 1281:
        raise SystemExit(f"输入行数异常: chunks={len(chunks)}, metadata={len(metadata_rows)}")

    builder = GraphBuilder(chunks, metadata_rows)
    payload = builder.build()
    payload_text = json.dumps(payload, ensure_ascii=False, indent=2, allow_nan=False) + "\n"
    json.loads(payload_text)  # 写盘前先自检 JSON 可解析

    validation_errors = validate_payload(payload, chunks, metadata_rows)

    TOOLS_OUTPUT_DIR.mkdir(parents=True, exist_ok=True)
    ARTIFACT_OUTPUT_DIR.mkdir(parents=True, exist_ok=True)
    ARTIFACT_LOG_DIR.mkdir(parents=True, exist_ok=True)

    tools_json = TOOLS_OUTPUT_DIR / JSON_NAME
    artifact_json = ARTIFACT_OUTPUT_DIR / JSON_NAME
    tools_json.write_text(payload_text, encoding="utf-8", newline="\n")
    shutil.copyfile(tools_json, artifact_json)

    head_full, head_short = git_head()
    output_hashes = {
        "json": {
            "path": str(tools_json.relative_to(REPO_ROOT)),
            "artifactPath": str(artifact_json.relative_to(REPO_ROOT)),
            "bytes": tools_json.stat().st_size,
            "sha256": sha256_file(tools_json),
        },
        "summary": {},
    }

    # 跨引计数与行级口径在 payload.counts 中已算好；这里补充审计视角的统计。
    proviso_entries = payload["provisoCompanions"]
    relation_counts = Counter(comp["relation"] for entry in proviso_entries for comp in entry["companions"])
    empty_reasons = Counter(entry["emptyReason"] for entry in proviso_entries if entry["emptyReason"])
    confidence_counts = Counter(entry["confidence"] for entry in proviso_entries)
    unresolved_samples = []
    for ref in payload["crossReferences"]:
        if ref["resolution"] == "UNRESOLVED_EXTERNAL":
            unresolved_samples.append({
                "sourceChunkId": ref["sourceChunkId"],
                "sourcePartTitle": ref["sourcePartTitle"],
                "original": ref["original"],
                "referenceType": ref["referenceType"],
                "reason": ref["reason"],
                "parsedClauseNumber": ref["parsedClauseNumber"],
                "parsedChapterNumber": ref["parsedChapterNumber"],
            })
    # 每个原因最多取 2 条，避免统计文件被 280 条未解析引用淹没。
    by_reason = defaultdict(list)
    for sample in unresolved_samples:
        by_reason[sample["reason"]].append(sample)
    trimmed_samples = []
    for reason in sorted(by_reason):
        trimmed_samples.extend(by_reason[reason][:2])

    stats = {
        "schemaVersion": STATS_SCHEMA_VERSION,
        "generatedAt": payload["generatedAt"],
        "gitHead": head_full,
        "gitHeadShort": head_short,
        "script": {
            "path": str(Path(__file__).resolve().relative_to(REPO_ROOT)),
            "version": SCRIPT_VERSION,
            "sha256": sha256_file(Path(__file__).resolve()),
        },
        "inputs": payload["inputs"],
        "outputs": output_hashes,
        "counts": payload["counts"],
        "proviso": {
            "total": len(proviso_entries),
            "byRole": dict(sorted(Counter(entry["role"] for entry in proviso_entries).items())),
            "withAtLeastOneCompanion": sum(1 for entry in proviso_entries if entry["companions"]),
            "withoutCompanion": sum(1 for entry in proviso_entries if not entry["companions"]),
            "companionRecords": sum(len(entry["companions"]) for entry in proviso_entries),
            "uniqueCompanionPairs": payload["counts"]["edges"]["provisoCompanionPairs"],
            "directedCompanionEdges": payload["counts"]["edges"]["provisoCompanionDirectedEdges"],
            "byConfidence": dict(sorted(confidence_counts.items())),
            "byRelation": dict(sorted(relation_counts.items())),
            "emptyReasons": dict(sorted(empty_reasons.items())),
            "adjacentCheck": dict(builder.adjacent_stats),
        },
        "crossReferences": {
            "refs": payload["counts"]["crossrefRefs"],
            "rows": payload["counts"]["crossrefRows"],
            "refsByResolution": payload["counts"]["crossRef"]["refsByResolution"],
            "refsByType": payload["counts"]["crossRef"]["refsByType"],
            "refsByReason": payload["counts"]["crossRef"]["refsByReason"],
            "rowsByBestResolution": payload["counts"]["crossRef"]["rowsByBestResolution"],
            "rowsWithAtLeastOneExact": payload["counts"]["crossRef"]["rowsWithAtLeastOneExact"],
            "rowsWithAtLeastOneAmbiguous": payload["counts"]["crossRef"]["rowsWithAtLeastOneAmbiguous"],
            "rowsAllExternal": payload["counts"]["crossRef"]["rowsAllExternal"],
            "clauseBearingRefs": payload["counts"]["crossRef"]["clauseBearingRefs"],
            "clauseBearingExactRefs": payload["counts"]["crossRef"]["clauseBearingExactRefs"],
            "clauseBearingExactRate": payload["counts"]["crossRef"]["clauseBearingExactRate"],
            "documentOrGenericRefs": payload["counts"]["crossRef"]["documentOrGenericRefs"],
            "clauseBearingRows": payload["counts"]["crossRef"]["clauseBearingRows"],
            "clauseBearingExactRows": payload["counts"]["crossRef"]["clauseBearingExactRows"],
            "clauseBearingExactRowRate": payload["counts"]["crossRef"]["clauseBearingExactRowRate"],
            "documentOrGenericRows": payload["counts"]["crossRef"]["documentOrGenericRows"],
            "exactRefRate": payload["counts"]["crossRef"]["exactRefRate"],
            "exactRowRate": payload["counts"]["crossRef"]["exactRowRate"],
            "unresolvedSamples": trimmed_samples,
        },
        "validation": {
            "jsonParsed": True,
            "copiesByteIdentical": False,
            "errors": validation_errors,
            "passed": not validation_errors,
        },
    }

    summary_text = build_summary(payload, stats)
    tools_summary = TOOLS_OUTPUT_DIR / SUMMARY_NAME
    artifact_summary = ARTIFACT_OUTPUT_DIR / SUMMARY_NAME
    tools_summary.write_text(summary_text, encoding="utf-8", newline="\n")
    shutil.copyfile(tools_summary, artifact_summary)

    stats["outputs"]["summary"] = {
        "path": str(tools_summary.relative_to(REPO_ROOT)),
        "artifactPath": str(artifact_summary.relative_to(REPO_ROOT)),
        "bytes": tools_summary.stat().st_size,
        "sha256": sha256_file(tools_summary),
    }
    stats["validation"]["copiesByteIdentical"] = (
        tools_json.read_bytes() == artifact_json.read_bytes()
        and tools_summary.read_bytes() == artifact_summary.read_bytes()
    )
    if not stats["validation"]["copiesByteIdentical"]:
        stats["validation"]["errors"].append("tools/artifacts 副本字节不一致")
        stats["validation"]["passed"] = False

    stats_text = json.dumps(stats, ensure_ascii=False, indent=2, allow_nan=False) + "\n"
    json.loads(stats_text)
    stats_path = ARTIFACT_LOG_DIR / STATS_NAME
    stats_path.write_text(stats_text, encoding="utf-8", newline="\n")

    counts = payload["counts"]
    print("K3 邻接图谱构建完成")
    print(f"  JSON: {tools_json}")
    print(f"  副本: {artifact_json}")
    print(f"  摘要: {tools_summary}")
    print(f"  统计: {stats_path}")
    print(f"  SHA-256: {stats['outputs']['json']['sha256']}")
    print(f"  children={counts['children']} proviso={counts['proviso']} "
          f"crossrefRows={counts['crossrefRows']} crossrefRefs={counts['crossrefRefs']}")
    print(f"  edges: {counts['edges']['byRelation']}")
    print(f"  crossref: {counts['crossRef']['refsByResolution']} / rows {counts['crossRef']['rowsByBestResolution']}")
    print(f"  validation passed={stats['validation']['passed']} errors={len(stats['validation']['errors'])}")
    if stats["validation"]["errors"]:
        for error in stats["validation"]["errors"][:20]:
            print(f"  ERROR: {error}")
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
