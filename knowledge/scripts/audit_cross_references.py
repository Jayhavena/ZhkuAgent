#!/usr/bin/env python3
"""只读审计 2025 手册切片中的条文交叉引用分布与增量价值，支撑 T2 Go/No-Go 决策。

完全离线执行：不连接数据库，不调用模型 API；缺失切片文件时直接返回退出码 2。
"""

from __future__ import annotations

import argparse
from collections import Counter, defaultdict
from dataclasses import dataclass
import hashlib
import json
import os
from pathlib import Path
import re
import sys
from typing import Any

REPO_ROOT = Path(__file__).resolve().parents[2]
DEFAULT_CHUNKS_PATH = REPO_ROOT / "artifacts" / "deepseek-batch-20261204" / "inputs" / "chunks_2025.jsonl"
DEFAULT_DOC_FAMILY_ID = "zhku_student_handbook_2025"

CATEGORY_A = "A"
CATEGORY_B = "B"
CATEGORY_C = "C"
CATEGORY_D = "D"

REGULATION_TITLE_KEYWORDS = (
    "规定",
    "办法",
    "细则",
    "条例",
    "章程",
    "准则",
    "规则",
    "制度",
    "方案",
    "意见",
    "法",
)
FORM_ENDINGS = ("表", "书", "单", "证", "证明", "名单", "汇总表", "审批表", "申请表", "登记表")
SELF_BOOK_ALIASES = {"规定", "办法", "细则", "章程", "条例", "制度", "实施方案"}

BOOK_AND_CLAUSE_RE = re.compile(
    r"(?:(?:按(?:照)?|参照|依据|根据|依照|见|参见|详见|符合|违反|属于|对应)[^。\n；;《”’\"“、，,（）()]{0,12})?"
    r"《([^》]{2,80})》\s*(?:(?:相关|有关)?规定|中)?\s*(第\s*[一二三四五六七八九十百零\d]+\s*条)"
)
CHAPTER_REF_RE = re.compile(
    r"(?:按(?:照)?|参照|依据|根据|依照|见|参见|详见)[^。\n；;，,]{0,10}(第\s*[一二三四五六七八九十百零\d]+\s*章)"
)
MULTI_ITEM_CLAUSE_RE = re.compile(
    r"(?:按(?:照)?|以上|已经获得过)\s*(第\s*\d+(?:\s*[、,，]\s*\d+)+\s*条)"
)
SELF_CLAUSE_RE = re.compile(
    r"(?:按(?:照)?|参照|依据|根据|依照|见|参见|详见|符合|违反|达到|属于|视为|具备|存在|出现|证明|上述|以)"
    r"\s*(?:本\s*《?(?:办法|规定|细则|章程|条例|制度|实施方案)》?\s*)?"
    r"(第\s*[一二三四五六七八九十百零\d]+\s*条)"
)
BOOK_ONLY_RE = re.compile(
    r"(?:(?:按(?:照)?|参照|依据|根据|依照|见|参见|详见|遵守|结合|以及|及|和|与)\s*|(?<=》)\s*)"
    r"《([^》]{2,80})》"
    r"(?:\s*(?:有关规定|相关规定|的规定|规定|办法|细则|执行|处理|办理|认定|管理))?"
)
SENTENCE_REF_CUES = ("按", "照", "参照", "依据", "根据", "依照", "见", "参见", "详见", "遵守", "结合")

ENUM_MARKER_RE = re.compile(r"(?:（[一二三四五六七八九十\d]+）|[一二三四五六七八九十]+、|\b\d+\.)")
RULE_THRESHOLD_RE = re.compile(r"\d+(?:\.\d+)?\s*(?:个工作日|天|日|周|个月|年|学分|分|%|小时|节|次|倍)")
ACTION_KEYWORDS = (
    "登录",
    "申请",
    "审批",
    "审核",
    "复核",
    "提交",
    "填写",
    "不得",
    "不予",
    "禁止",
    "严禁",
    "取消",
    "退学",
    "休学",
    "复学",
    "免修",
    "重修",
    "补考",
    "缓考",
    "结业",
    "处分",
    "申诉",
    "暂停",
    "扣除",
    "给予",
)


class AuditInputError(RuntimeError):
    """切片文件缺失或格式非法。"""


@dataclass(frozen=True)
class IndexedClause:
    chunk_id: str
    doc_family_id: str
    doc_title: str
    clause_no: str
    hierarchy_path: str
    text: str
    all_chunk_ids: tuple[str, ...]


def normalize_doc_title(title: str) -> str:
    cleaned = re.sub(r"\s+", "", title or "")
    cleaned = re.sub(r"（[^）]*）|\([^)]*\)", "", cleaned)
    cleaned = cleaned.replace("“", "").replace("”", "").replace('"', "")
    return cleaned


def normalize_clause_no(clause_no: str) -> str:
    return re.sub(r"\s+", "", clause_no or "")


def derive_doc_title(row: dict[str, Any], default_doc_family_id: str) -> str:
    """导出切片缺少分册级 docFamilyId，须从 partTitle / hierarchyPath 还原所属规章边界。"""
    part_title = str(row.get("partTitle") or "").strip()
    if part_title:
        return part_title
    hierarchy = str(row.get("hierarchyPath") or "").strip()
    if hierarchy:
        root = hierarchy.split(" > ")[0].strip()
        if re.match(r"^第[一二三四五六七八九十百零\d]+章\b", root):
            return "仲恺农业工程学院章程"
        if root:
            return root
    source_title = str(row.get("sourceTitle") or "").strip()
    if source_title:
        return source_title
    return str(row.get("docFamilyId") or "").strip() or default_doc_family_id


def looks_like_regulation_title(title: str) -> bool:
    stripped = title.strip()
    if not stripped or stripped in SELF_BOOK_ALIASES:
        return False
    if any(stripped.endswith(suffix) for suffix in FORM_ENDINGS) and not any(
        kw in stripped for kw in ("规定", "办法", "细则", "条例", "章程")
    ):
        return False
    return any(kw in stripped for kw in REGULATION_TITLE_KEYWORDS)


def _strip_leading_clause_header(text: str, clause_no: str) -> tuple[str, int]:
    """剥离正文首部自身条款号，避免把“第十条 ...”自身标题误计为引用。"""
    if not clause_no:
        return text, 0
    leading = len(text) - len(text.lstrip())
    trimmed = text.lstrip()
    if trimmed.startswith(clause_no):
        offset = leading + len(clause_no)
        return text[offset:], offset
    norm_prefix = normalize_clause_no(clause_no)
    match = re.match(r"^\s*第\s*[一二三四五六七八九十百零\d]+\s*条", text)
    if match and normalize_clause_no(match.group(0)) == norm_prefix:
        offset = match.end()
        return text[offset:], offset
    return text, 0


def _char_bigrams(text: str) -> set[str]:
    compact = re.sub(r"[\s，。；：、“”‘’（）()《》\-—]+", "", text)
    if len(compact) < 2:
        return {compact} if compact else set()
    return {compact[i : i + 2] for i in range(len(compact) - 1)}


def evaluate_substantive_increment(source_text: str, target_text: str) -> tuple[bool, list[str]]:
    """启发式判断被引条款是否提供源条款未包含的新增实质规则。"""
    reasons: list[str] = []
    if len(target_text.strip()) < 25:
        return False, ["target_too_short"]

    src_enums = set(ENUM_MARKER_RE.findall(source_text))
    tgt_enums = set(ENUM_MARKER_RE.findall(target_text))
    if len(tgt_enums - src_enums) >= 2:
        reasons.append("new_enumerated_conditions")

    src_nums = set(RULE_THRESHOLD_RE.findall(source_text))
    tgt_nums = set(RULE_THRESHOLD_RE.findall(target_text))
    if tgt_nums - src_nums:
        reasons.append("new_thresholds_or_deadlines")

    src_actions = {kw for kw in ACTION_KEYWORDS if kw in source_text}
    tgt_actions = {kw for kw in ACTION_KEYWORDS if kw in target_text}
    if len(tgt_actions - src_actions) >= 2:
        reasons.append("new_rule_actions_or_constraints")

    src_bg = _char_bigrams(source_text)
    tgt_bg = _char_bigrams(target_text)
    novel_ratio = len(tgt_bg - src_bg) / max(1, len(tgt_bg))
    if novel_ratio >= 0.45 and len(target_text.strip()) >= 40:
        reasons.append(f"novel_bigram_ratio={novel_ratio:.2f}")

    return bool(reasons), reasons


def load_chunks_jsonl(path: Path) -> tuple[list[dict[str, Any]], str]:
    if not path.is_file():
        raise AuditInputError(f"CROSS_REF_INPUT_MISSING: {path}")
    digest = hashlib.sha256()
    raw_lines: list[str] = []
    with path.open("rb") as handle:
        for block in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(block)
    with path.open(encoding="utf-8") as handle:
        for line_no, raw in enumerate(handle, start=1):
            stripped = raw.strip()
            if not stripped:
                continue
            try:
                raw_lines.append(stripped)
            except ValueError as exc:
                raise AuditInputError(f"CROSS_REF_INPUT_INVALID_LINE_{line_no}") from exc
    rows: list[dict[str, Any]] = []
    for line_no, line in enumerate(raw_lines, start=1):
        try:
            row = json.loads(line)
        except json.JSONDecodeError as exc:
            raise AuditInputError(f"CROSS_REF_INPUT_INVALID_JSON_LINE_{line_no}") from exc
        if not isinstance(row, dict) or not row.get("chunkId") or not isinstance(row.get("text"), str):
            raise AuditInputError(f"CROSS_REF_INPUT_INVALID_ROW_LINE_{line_no}")
        rows.append(row)
    return rows, digest.hexdigest()


def build_corpus_index(
    rows: list[dict[str, Any]],
    default_doc_family_id: str = DEFAULT_DOC_FAMILY_ID,
) -> tuple[
    list[IndexedClause],
    dict[tuple[str, str], list[IndexedClause]],
    dict[str, list[tuple[str, str]]],
]:
    parents = [row for row in rows if row.get("parentChunkId") is None]
    children_by_parent: dict[str, list[str]] = defaultdict(list)
    for row in rows:
        parent_id = row.get("parentChunkId")
        if parent_id:
            children_by_parent[str(parent_id)].append(str(row["chunkId"]))

    indexed_parents: list[IndexedClause] = []
    by_doc_clause: dict[tuple[str, str], list[IndexedClause]] = defaultdict(list)
    norm_title_map: dict[str, set[tuple[str, str]]] = defaultdict(set)

    for row in parents:
        chunk_id = str(row["chunkId"])
        doc_family_id = str(row.get("docFamilyId") or "").strip() or default_doc_family_id
        doc_title = derive_doc_title(row, default_doc_family_id)
        clause_no = normalize_clause_no(str(row.get("clauseId") or ""))
        hierarchy_path = str(row.get("hierarchyPath") or "").strip()
        all_ids = tuple([chunk_id] + sorted(children_by_parent.get(chunk_id, [])))
        item = IndexedClause(
            chunk_id=chunk_id,
            doc_family_id=doc_family_id,
            doc_title=doc_title,
            clause_no=clause_no,
            hierarchy_path=hierarchy_path,
            text=row["text"],
            all_chunk_ids=all_ids,
        )
        indexed_parents.append(item)
        doc_key = f"{doc_family_id}::{doc_title}"
        if clause_no:
            by_doc_clause[(doc_key, clause_no)].append(item)
        norm_title = normalize_doc_title(doc_title)
        if norm_title:
            norm_title_map[norm_title].add((doc_family_id, doc_title))

    resolved_titles = {k: sorted(v) for k, v in norm_title_map.items()}
    return indexed_parents, by_doc_clause, resolved_titles


def _match_in_corpus_doc(
    book_title: str,
    source: IndexedClause,
    norm_title_map: dict[str, list[tuple[str, str]]],
) -> tuple[str, tuple[str, str] | None]:
    """返回 ('SELF'|'IN_CORPUS'|'EXTERNAL'|'AMBIGUOUS', (doc_family_id, doc_title)|None)。"""
    raw = book_title.strip()
    if raw in SELF_BOOK_ALIASES:
        return "SELF", (source.doc_family_id, source.doc_title)
    norm_ref = normalize_doc_title(raw)
    if not norm_ref:
        return "EXTERNAL", None

    norm_src = normalize_doc_title(source.doc_title)
    if norm_ref == norm_src or (len(norm_ref) >= 8 and (norm_ref in norm_src or norm_src in norm_ref)):
        return "SELF", (source.doc_family_id, source.doc_title)

    exact = norm_title_map.get(norm_ref)
    if exact:
        if len(exact) == 1:
            return "IN_CORPUS", exact[0]
        return "AMBIGUOUS", None

    fuzzy: list[tuple[str, str]] = []
    for cand_norm, docs in norm_title_map.items():
        if len(norm_ref) >= 8 and (norm_ref in cand_norm or cand_norm in norm_ref):
            fuzzy.extend(docs)
    unique_fuzzy = sorted(set(fuzzy))
    if len(unique_fuzzy) == 1:
        target = unique_fuzzy[0]
        if target == (source.doc_family_id, source.doc_title):
            return "SELF", target
        return "IN_CORPUS", target
    if len(unique_fuzzy) > 1:
        return "AMBIGUOUS", None
    return "EXTERNAL", None


def _is_repeal_notice(body: str, start: int, end: int) -> bool:
    before = body[max(0, start - 6) : start]
    after = body[end : min(len(body), end + 35)]
    return "原" in before and "废止" in after


def _extract_raw_matches(parent: IndexedClause) -> list[dict[str, Any]]:
    body, body_offset = _strip_leading_clause_header(parent.text, parent.clause_no)
    candidates: list[tuple[int, int, str, str, str | None, str | None]] = []

    for m in BOOK_AND_CLAUSE_RE.finditer(body):
        if _is_repeal_notice(body, m.start(), m.end()):
            continue
        candidates.append((m.start(), m.end(), "book_and_clause", m.group(0), m.group(1), normalize_clause_no(m.group(2))))

    for m in CHAPTER_REF_RE.finditer(body):
        candidates.append((m.start(), m.end(), "chapter_ref", m.group(0), None, normalize_clause_no(m.group(1))))

    for m in MULTI_ITEM_CLAUSE_RE.finditer(body):
        candidates.append((m.start(), m.end(), "multi_item_clause", m.group(0), None, normalize_clause_no(m.group(1))))

    for m in SELF_CLAUSE_RE.finditer(body):
        candidates.append((m.start(), m.end(), "self_clause", m.group(0), None, normalize_clause_no(m.group(1))))

    for m in BOOK_ONLY_RE.finditer(body):
        if _is_repeal_notice(body, m.start(), m.end()):
            continue
        sent_start = max(body.rfind(sep, 0, m.start()) for sep in ("。", "；", "\n")) + 1
        if not any(cue in body[sent_start : m.start() + 4] for cue in SENTENCE_REF_CUES):
            continue
        title = m.group(1).strip()
        if not looks_like_regulation_title(title):
            continue
        candidates.append((m.start(), m.end(), "book_only", m.group(0), title, None))

    # 同位置区间冲突时优先保留跨度更长、且自带书名/条款号的更精确匹配。
    priority = {"book_and_clause": 5, "chapter_ref": 4, "multi_item_clause": 4, "self_clause": 3, "book_only": 2}
    candidates.sort(key=lambda item: (-(item[1] - item[0]), -priority[item[2]], item[0]))
    accepted: list[tuple[int, int, str, str, str | None, str | None]] = []
    for cand in candidates:
        s, e = cand[0], cand[1]
        if any(not (e <= as_ or s >= ae) for as_, ae, *_ in accepted):
            continue
        accepted.append(cand)
    accepted.sort(key=lambda item: item[0])

    results: list[dict[str, Any]] = []
    for s, e, kind, ref_text, book_title, clause_no in accepted:
        excerpt_start = max(0, body_offset + s - 12)
        excerpt_end = min(len(parent.text), body_offset + e + 18)
        excerpt = re.sub(r"\s+", " ", parent.text[excerpt_start:excerpt_end]).strip()
        results.append(
            {
                "kind": kind,
                "refText": re.sub(r"\s+", " ", ref_text).strip(),
                "bookTitle": book_title,
                "clauseNo": clause_no,
                "excerpt": excerpt,
            }
        )
    return results


def audit_cross_references(
    rows: list[dict[str, Any]],
    *,
    corpus_sha256: str = "",
    default_doc_family_id: str = DEFAULT_DOC_FAMILY_ID,
) -> dict[str, Any]:
    parents, by_doc_clause, norm_title_map = build_corpus_index(rows, default_doc_family_id)
    records: list[dict[str, Any]] = []
    candidates: list[dict[str, Any]] = []

    for parent in parents:
        for match in _extract_raw_matches(parent):
            kind = match["kind"]
            book_title = match["bookTitle"]
            clause_no = match["clauseNo"]

            if kind in ("chapter_ref", "multi_item_clause"):
                records.append(
                    {
                        "category": CATEGORY_D,
                        "subReason": "chapter_only" if kind == "chapter_ref" else "intra_clause_subitems",
                        "sourceChunkId": parent.chunk_id,
                        "sourceDocTitle": parent.doc_title,
                        "sourceClauseNo": parent.clause_no,
                        "refText": match["refText"],
                        "excerpt": match["excerpt"],
                        "targetDocFamilyId": None,
                        "targetDocTitle": None,
                        "targetClauseNo": clause_no,
                        "targetChunkIds": [],
                    }
                )
                continue

            if book_title is not None:
                scope, resolved_doc = _match_in_corpus_doc(book_title, parent, norm_title_map)
                if scope == "EXTERNAL":
                    records.append(
                        {
                            "category": CATEGORY_C,
                            "subReason": "external_regulation",
                            "sourceChunkId": parent.chunk_id,
                            "sourceDocTitle": parent.doc_title,
                            "sourceClauseNo": parent.clause_no,
                            "refText": match["refText"],
                            "excerpt": match["excerpt"],
                            "targetDocFamilyId": None,
                            "targetDocTitle": book_title,
                            "targetClauseNo": clause_no,
                            "targetChunkIds": [],
                        }
                    )
                    continue
                if scope == "AMBIGUOUS" or resolved_doc is None:
                    records.append(
                        {
                            "category": CATEGORY_D,
                            "subReason": "ambiguous_title",
                            "sourceChunkId": parent.chunk_id,
                            "sourceDocTitle": parent.doc_title,
                            "sourceClauseNo": parent.clause_no,
                            "refText": match["refText"],
                            "excerpt": match["excerpt"],
                            "targetDocFamilyId": None,
                            "targetDocTitle": book_title,
                            "targetClauseNo": clause_no,
                            "targetChunkIds": [],
                        }
                    )
                    continue
                target_family, target_title = resolved_doc
                if scope == "SELF" and not clause_no:
                    # “本《办法》/本规定”不带具体条款号属于本文件泛指，不纳入跨条跳转。
                    continue
                if not clause_no:
                    records.append(
                        {
                            "category": CATEGORY_D,
                            "subReason": "in_corpus_doc_without_clause",
                            "sourceChunkId": parent.chunk_id,
                            "sourceDocTitle": parent.doc_title,
                            "sourceClauseNo": parent.clause_no,
                            "refText": match["refText"],
                            "excerpt": match["excerpt"],
                            "targetDocFamilyId": target_family,
                            "targetDocTitle": target_title,
                            "targetClauseNo": None,
                            "targetChunkIds": [],
                        }
                    )
                    continue
                category = CATEGORY_A if scope == "SELF" else CATEGORY_B
            else:
                target_family, target_title = parent.doc_family_id, parent.doc_title
                category = CATEGORY_A

            doc_key = f"{target_family}::{target_title}"
            targets = by_doc_clause.get((doc_key, clause_no or ""), [])
            if len(targets) != 1:
                records.append(
                    {
                        "category": CATEGORY_D,
                        "subReason": "duplicate_target_clause" if len(targets) > 1 else "target_clause_missing_in_doc",
                        "sourceChunkId": parent.chunk_id,
                        "sourceDocTitle": parent.doc_title,
                        "sourceClauseNo": parent.clause_no,
                        "refText": match["refText"],
                        "excerpt": match["excerpt"],
                        "targetDocFamilyId": target_family,
                        "targetDocTitle": target_title,
                        "targetClauseNo": clause_no,
                        "targetChunkIds": [],
                    }
                )
                continue

            target = targets[0]
            if target.chunk_id == parent.chunk_id:
                continue

            substantive, inc_reasons = evaluate_substantive_increment(parent.text, target.text)
            record = {
                "category": category,
                "subReason": "resolved_unique",
                "sourceChunkId": parent.chunk_id,
                "sourceDocTitle": parent.doc_title,
                "sourceClauseNo": parent.clause_no,
                "refText": match["refText"],
                "excerpt": match["excerpt"],
                "targetDocFamilyId": target.doc_family_id,
                "targetDocTitle": target.doc_title,
                "targetClauseNo": target.clause_no,
                "targetChunkIds": list(target.all_chunk_ids),
                "targetHierarchyPath": target.hierarchy_path,
                "substantiveIncrement": substantive,
                "incrementReasons": inc_reasons,
            }
            records.append(record)
            candidates.append(
                {
                    "sourceChunkId": parent.chunk_id,
                    "sourceClauseNo": parent.clause_no,
                    "refText": match["refText"],
                    "targetDocFamilyId": target.doc_family_id,
                    "targetClauseNo": target.clause_no,
                    "targetChunkIds": list(target.all_chunk_ids),
                    "category": category,
                    "sourceDocTitle": parent.doc_title,
                    "targetDocTitle": target.doc_title,
                    "targetHierarchyPath": target.hierarchy_path,
                    "substantiveIncrement": substantive,
                    "incrementReasons": inc_reasons,
                }
            )

    cat_counts = Counter(r["category"] for r in records)
    d_reasons = Counter(r["subReason"] for r in records if r["category"] == CATEGORY_D)
    distinct_targets = {(c["targetDocTitle"], c["targetClauseNo"]) for c in candidates}
    substantive_targets = {(c["targetDocTitle"], c["targetClauseNo"]) for c in candidates if c["substantiveIncrement"]}
    go_decision = "GO" if len(substantive_targets) >= 8 else "NO_GO"

    return {
        "schemaVersion": 1,
        "corpusSha256": corpus_sha256,
        "totalChunks": len(rows),
        "parentChunks": len(parents),
        "childChunks": len(rows) - len(parents),
        "regulationDocCount": len({p.doc_title for p in parents}),
        "totalMatches": len(records),
        "categoryCounts": {
            CATEGORY_A: cat_counts.get(CATEGORY_A, 0),
            CATEGORY_B: cat_counts.get(CATEGORY_B, 0),
            CATEGORY_C: cat_counts.get(CATEGORY_C, 0),
            CATEGORY_D: cat_counts.get(CATEGORY_D, 0),
        },
        "classDSubReasons": dict(sorted(d_reasons.items())),
        "distinctResolvedTargetsAB": len(distinct_targets),
        "distinctSubstantiveTargetsAB": len(substantive_targets),
        "goThreshold": 8,
        "goDecision": go_decision,
        "records": records,
        "candidates": candidates,
    }


def _resolve_default_input() -> Path:
    env_path = os.environ.get("ZHKU_EVAL_CHUNKS", "").strip()
    if env_path:
        return Path(env_path)
    return DEFAULT_CHUNKS_PATH


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="只读统计 2025 手册切片中的条文交叉引用。")
    parser.add_argument("--input", type=Path, default=_resolve_default_input(), help="chunks_2025.jsonl 路径")
    parser.add_argument("--candidates-out", type=Path, default=None, help="A/B 候选集 JSON 输出路径")
    parser.add_argument("--summary-out", type=Path, default=None, help="全量审计汇总 JSON 输出路径")
    parser.add_argument("--doc-family-id", default=DEFAULT_DOC_FAMILY_ID, help="当切片缺省 docFamilyId 时的回退标识")
    return parser.parse_args(argv)


def main(argv: list[str] | None = None) -> int:
    args = parse_args(argv)
    try:
        rows, sha256 = load_chunks_jsonl(args.input)
    except AuditInputError as exc:
        print(str(exc), file=sys.stderr)
        return 2

    result = audit_cross_references(rows, corpus_sha256=sha256, default_doc_family_id=args.doc_family_id)
    if args.candidates_out is not None:
        args.candidates_out.parent.mkdir(parents=True, exist_ok=True)
        args.candidates_out.write_text(
            json.dumps(result["candidates"], ensure_ascii=False, indent=2) + "\n",
            encoding="utf-8",
        )
    if args.summary_out is not None:
        args.summary_out.parent.mkdir(parents=True, exist_ok=True)
        args.summary_out.write_text(
            json.dumps(result, ensure_ascii=False, indent=2) + "\n",
            encoding="utf-8",
        )

    summary_stdout = {k: v for k, v in result.items() if k not in ("records", "candidates")}
    print(json.dumps(summary_stdout, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
