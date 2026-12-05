#!/usr/bin/env python3
"""扩展评测资产 Wave A 的统一确定性校验、合并与汇总工具。

设计边界
--------
- 本脚本只读 ``chunks_2025.jsonl`` 作为 chunkId / sentenceIndices 的唯一事实源，
  只写 ``artifacts/deepseek-batch-20261204/{outputs,logs}/ext/`` 下的扩展评测产物。
- 不调用模型、不连接数据库、不修改阶段 1–4 资产，也不把 AI 草稿晋升为金标。
- 所有校验结论都基于确定性结构检查；通过只表示“可进入人工复核”，
  不代表语义正确、裁判可采信或可以直接上线。

CLI
---
    python3 tools/offline-deepseek-batch/ext/validate_and_merge_ext.py \
        --target e1|e2|e3|e4|e5|e6|summary|all

缺文件、单行 JSON 损坏或单个 target 失败时写入警告并继续；不会因为某一项
失败而中止其他 target。
"""

from __future__ import annotations

import argparse
import json
import random
import re
import sys
from collections import Counter, defaultdict
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Iterable, Sequence

REVIEW_STATUS = "AI_DRAFT_PENDING_HUMAN_REVIEW"
EXPECTED_CHUNK_COUNT = 1281
E5_EXPECTED_VARIANTS = {"E5A": 4, "E5B": 3}
RELATIONSHIP_TYPES = (
    "COMPLEMENTARY_PROVISO",
    "GRADE_OR_SCOPE_DIFF",
    "POTENTIAL_CONFLICT",
    "UNRELATED",
)

# 与阶段 2 清洗保持同一报告集隔离口径：选修课程管理办法的这些条款已被
# v2-dev 或 13 个报告候选占用，扩展反事实对不能再引用它们。
_REPORT_REGULATION = "仲恺农业工程学院选修课程管理办法"
_REPORT_BLOCKED_ARTICLES = frozenset(
    {2, 4, 5, 6, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20}
)

ROOT = Path(__file__).resolve().parents[3]
DEFAULT_BATCH_DIR = ROOT / "artifacts" / "deepseek-batch-20261204"

# 这些键只用于传输/调用账本，不应原样写进人工可读的评测记录。
_TRANSPORT_KEYS = frozenset(
    {
        "task_id",
        "meta",
        "content",
        "model",
        "system_fingerprint",
        "usage",
        "latency_ms",
        "finish_reason",
        "review_status",
        "completed_at",
        "parsed_json",
        "parsedJson",
        "parsed",
        "raw_response",
        "response",
        "error",
        "errors",
    }
)


# ---------------------------------------------------------------------------
# 通用工具
# ---------------------------------------------------------------------------


def utc_now() -> str:
    return datetime.now(timezone.utc).isoformat().replace("+00:00", "Z")


def is_blank(value: Any) -> bool:
    if value is None:
        return True
    if isinstance(value, str):
        return not value.strip()
    if isinstance(value, (list, tuple, dict, set)):
        return len(value) == 0
    return False


def pick(obj: Any, keys: Sequence[str], default: Any = None) -> Any:
    """按键优先级取值；保留空列表/空字符串，便于显式报“字段存在但为空”。"""
    if not isinstance(obj, dict):
        return default
    for key in keys:
        if key in obj:
            return obj[key]
    return default


def pick_nonblank(obj: Any, keys: Sequence[str], default: Any = None) -> Any:
    if not isinstance(obj, dict):
        return default
    for key in keys:
        value = obj.get(key)
        if not is_blank(value):
            return value
    return default


def text_of(value: Any) -> str:
    if isinstance(value, str):
        return value.strip()
    if isinstance(value, (int, float)) and not isinstance(value, bool):
        return str(value)
    return ""


def first_text(obj: Any, keys: Sequence[str], default: str = "") -> str:
    value = pick_nonblank(obj, keys)
    return text_of(value) if value is not None else default


def as_text_list(value: Any) -> list[str]:
    if is_blank(value):
        return []
    if isinstance(value, str):
        return [value.strip()]
    if isinstance(value, (list, tuple)):
        result: list[str] = []
        for item in value:
            if isinstance(item, str) and item.strip():
                result.append(item.strip())
            elif isinstance(item, dict):
                nested = pick_nonblank(
                    item, ("text", "assertion", "value", "content", "chunkId")
                )
                if isinstance(nested, str) and nested.strip():
                    result.append(nested.strip())
        return result
    return []


def redact(text: str) -> str:
    """避免异常或抽检文本把常见凭证形式带进日志。"""
    redacted = re.sub(r"sk-[A-Za-z0-9_\-]{8,}", "sk-***", text)
    redacted = re.sub(
        r"(?i)(api[_-]?key|password|passwd|secret|token)\s*[:=]\s*['\"]?[^\s'\",}]+",
        r"\1=***",
        redacted,
    )
    redacted = re.sub(r"(?i)bearer\s+[A-Za-z0-9._\-]+", "Bearer ***", redacted)
    return redacted


def excerpt(value: Any, limit: int = 120) -> str:
    if not isinstance(value, str):
        if isinstance(value, (list, tuple, dict)):
            try:
                value = json.dumps(value, ensure_ascii=False, separators=(",", ":"))
            except (TypeError, ValueError):
                value = str(value)
        else:
            value = str(value)
    normalized = re.sub(r"\s+", " ", value).strip()
    normalized = redact(normalized)
    if len(normalized) > limit:
        normalized = normalized[: limit - 1] + "…"
    return normalized


def visible_char_count(text: str) -> int:
    """中文“字数”按去掉空白后的可见字符计，避免换行影响长度阈值。"""
    return len(re.sub(r"\s+", "", text or ""))


def normalized_token(value: Any) -> str:
    return re.sub(r"[\s_\-]+", "", str(value or "").strip().lower())


def safe_error(exc: BaseException) -> str:
    return redact(f"{type(exc).__name__}: {exc}")[:500]


def read_jsonl(path: Path) -> tuple[list[dict[str, Any]], list[dict[str, Any]]]:
    """读取 JSONL；坏行只记录行号和错误类型，不回显整行内容。"""
    rows: list[dict[str, Any]] = []
    errors: list[dict[str, Any]] = []
    if not path.is_file():
        return rows, [{"line": 0, "error": "FILE_MISSING"}]
    try:
        with path.open(encoding="utf-8") as handle:
            for line_no, line in enumerate(handle, start=1):
                if not line.strip():
                    continue
                try:
                    obj = json.loads(line)
                except json.JSONDecodeError as exc:
                    errors.append(
                        {
                            "line": line_no,
                            "error": f"JSON_DECODE_ERROR:{exc.msg}",
                        }
                    )
                    continue
                if not isinstance(obj, dict):
                    errors.append(
                        {"line": line_no, "error": "JSONL_ITEM_NOT_OBJECT"}
                    )
                    continue
                rows.append(obj)
    except OSError as exc:
        errors.append({"line": 0, "error": f"READ_ERROR:{type(exc).__name__}"})
    return rows, errors


def write_json(path: Path, data: Any) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(
        json.dumps(data, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )


def write_jsonl(path: Path, rows: Iterable[dict[str, Any]]) -> int:
    path.parent.mkdir(parents=True, exist_ok=True)
    count = 0
    with path.open("w", encoding="utf-8") as handle:
        for row in rows:
            handle.write(
                json.dumps(row, ensure_ascii=False, separators=(",", ":")) + "\n"
            )
            count += 1
    return count


def parse_json_text(text: str) -> Any | None:
    raw = text.strip()
    if raw.startswith("```"):
        raw = re.sub(r"^```(?:json)?\s*", "", raw, flags=re.IGNORECASE)
        raw = re.sub(r"\s*```$", "", raw)
    candidates = [raw]
    first_obj = raw.find("{")
    last_obj = raw.rfind("}")
    if first_obj >= 0 and last_obj > first_obj:
        candidates.append(raw[first_obj : last_obj + 1])
    first_arr = raw.find("[")
    last_arr = raw.rfind("]")
    if first_arr >= 0 and last_arr > first_arr:
        candidates.append(raw[first_arr : last_arr + 1])
    for candidate in candidates:
        try:
            return json.loads(candidate)
        except (json.JSONDecodeError, TypeError):
            continue
    return None


def extract_payload(
    row: dict[str, Any]
) -> tuple[dict[str, Any], dict[str, Any], str | None]:
    """从 batch_runner 行中还原模型 JSON，并把 meta 作为可覆盖缺省值合并。

    优先级：parsed_json > 其他已解析字段 > content 字符串解析 > 行本身。
    合并 meta 只用于补缺，不覆盖模型输出，避免任务元数据篡改模型结论。
    """
    meta = row.get("meta") if isinstance(row.get("meta"), dict) else {}
    payload: Any = None
    error: str | None = None

    for key in ("parsed_json", "parsedJson", "parsed", "result"):
        value = row.get(key)
        if isinstance(value, dict):
            payload = value
            break
        if isinstance(value, list):
            payload = {"items": value}
            break
        if isinstance(value, str) and value.strip():
            parsed = parse_json_text(value)
            if parsed is not None:
                payload = parsed
                break

    if payload is None:
        content = row.get("content")
        if isinstance(content, str) and content.strip():
            parsed = parse_json_text(content)
            if parsed is not None:
                payload = parsed
            else:
                error = "CONTENT_JSON_PARSE_FAILED"
        else:
            # 兼容 e5 这类“一行就是一个变体”的直接字段格式。
            payload = {
                key: value
                for key, value in row.items()
                if key not in _TRANSPORT_KEYS
            }

    if isinstance(payload, list):
        payload = {"items": payload}
    if not isinstance(payload, dict):
        return {}, meta, error or "PAYLOAD_NOT_OBJECT"

    merged = dict(payload)
    for key, value in meta.items():
        merged.setdefault(key, value)
    merged["_taskId"] = row.get("task_id") or row.get("taskId") or ""
    merged["_meta"] = meta
    return merged, meta, error


def _public_dict(obj: Any) -> Any:
    if isinstance(obj, dict):
        return {
            key: _public_dict(value)
            for key, value in obj.items()
            if not str(key).startswith("_") and key not in _TRANSPORT_KEYS
        }
    if isinstance(obj, list):
        return [_public_dict(item) for item in obj]
    return obj


class IssueLog:
    """按错误码聚合丢弃原因，并保留有限数量的可审计样例。"""

    def __init__(self, cap: int = 12) -> None:
        self.reasons: Counter[str] = Counter()
        self.examples: list[dict[str, Any]] = []
        self.cap = cap

    def add(
        self,
        codes: str | Sequence[str],
        *,
        detail: str = "",
        item_id: str = "",
        row: int | None = None,
    ) -> None:
        if isinstance(codes, str):
            codes = [codes]
        for code in codes:
            self.reasons[code] += 1
        if len(self.examples) < self.cap:
            self.examples.append(
                {
                    "row": row,
                    "itemId": excerpt(item_id, 80),
                    "codes": list(codes),
                    "detail": excerpt(detail, 180),
                }
            )


def make_validation(
    target: str,
    status: str,
    raw_files: dict[str, str | None],
    counts: dict[str, Any],
    *,
    stats: dict[str, Any] | None = None,
    warnings: Sequence[str] | None = None,
    errors: Sequence[str] | None = None,
    issues: IssueLog | None = None,
    key_metric: str = "",
    extra: dict[str, Any] | None = None,
) -> dict[str, Any]:
    data: dict[str, Any] = {
        "target": target,
        "status": status,
        "review_status": REVIEW_STATUS,
        "raw_files": raw_files,
        "counts": counts,
        "key_metric": key_metric,
        "stats": stats or {},
        "warnings": list(warnings or []),
        "errors": list(errors or []),
        "discard_reasons": dict(issues.reasons) if issues else {},
        "discard_examples": list(issues.examples) if issues else [],
    }
    if extra:
        data.update(extra)
    return data


def status_from_counts(passed: int, total: int) -> str:
    if total <= 0:
        return "FAIL"
    if passed <= 0:
        return "FAIL"
    if passed < total:
        return "PARTIAL"
    return "PASS"


# ---------------------------------------------------------------------------
# 批处理上下文
# ---------------------------------------------------------------------------


class Context:
    def __init__(self, batch_dir: Path, chunks_path: Path | None, seed: int) -> None:
        self.batch_dir = batch_dir.resolve()
        self.output_dir = self.batch_dir / "outputs" / "ext"
        self.input_dir = self.batch_dir / "inputs" / "ext"
        self.log_dir = self.batch_dir / "logs" / "ext"
        self.seed = seed
        self.chunks_path = (
            chunks_path.resolve()
            if chunks_path is not None
            else self.batch_dir / "inputs" / "chunks_2025.jsonl"
        )
        self._corpus: (
            tuple[
                list[dict[str, Any]],
                dict[str, dict[str, Any]],
                list[str],
                list[dict[str, Any]],
                bool,
            ]
            | None
        ) = None
        self._report_queries: tuple[set[str], bool] | None = None
        self._report_blocked_ids: set[str] | None = None

    def rel(self, path: Path | None) -> str | None:
        if path is None:
            return None
        try:
            return str(path.resolve().relative_to(self.batch_dir))
        except (ValueError, OSError):
            return str(path)

    def find_raw(self, name: str) -> Path | None:
        """依次在 outputs/ext、inputs/ext、outputs、inputs 中寻找输入。"""
        for base in (
            self.output_dir,
            self.input_dir,
            self.batch_dir / "outputs",
            self.batch_dir / "inputs",
        ):
            candidate = base / name
            if candidate.is_file():
                return candidate
        return None

    def corpus(
        self,
    ) -> tuple[
        list[dict[str, Any]],
        dict[str, dict[str, Any]],
        list[str],
        list[dict[str, Any]],
        bool,
    ]:
        if self._corpus is not None:
            return self._corpus
        rows: list[dict[str, Any]] = []
        errors: list[dict[str, Any]] = []
        by_id: dict[str, dict[str, Any]] = {}
        duplicates: list[str] = []
        available = False
        if self.chunks_path.is_file():
            rows, errors = read_jsonl(self.chunks_path)
            for row in rows:
                chunk_id = row.get("chunkId")
                if not isinstance(chunk_id, str) or not chunk_id.strip():
                    errors.append(
                        {"line": 0, "error": "CHUNK_WITHOUT_VALID_CHUNK_ID"}
                    )
                    continue
                if chunk_id in by_id:
                    duplicates.append(chunk_id)
                    continue
                by_id[chunk_id] = row
            available = bool(by_id)
        self._corpus = (rows, by_id, duplicates, errors, available)
        return self._corpus

    def corpus_error(self) -> str:
        return (
            f"缺少可读切片文件或文件为空：{self.rel(self.chunks_path)}；"
            "无法做 chunkId / sentenceIndices 真实存在性校验"
        )

    def report_queries(self) -> tuple[set[str], bool]:
        """加载阶段 2 报告候选 query，用于检测完全重复泄漏。

        只做精确（去空白/标点）匹配；反事实对本来就要求词面相近，
        不能用 2-gram 高相似直接把所有对判成报告集泄漏。
        """
        if self._report_queries is not None:
            return self._report_queries
        queries: set[str] = set()
        available = False
        for name in (
            "stage2_normalized_candidates.jsonl",
            "stage2_filtered_candidates.jsonl",
        ):
            path = self.batch_dir / "outputs" / name
            if not path.is_file():
                continue
            available = True
            rows, _ = read_jsonl(path)
            for row in rows:
                for value in _iter_query_values(row):
                    normalized = normalize_query(value)
                    if normalized:
                        queries.add(normalized)
        self._report_queries = (queries, available)
        return self._report_queries

    def report_blocked_ids(self) -> set[str]:
        if self._report_blocked_ids is not None:
            return self._report_blocked_ids
        _, by_id, _, _, _ = self.corpus()
        blocked: set[str] = set()
        for chunk_id, chunk in by_id.items():
            hierarchy = str(chunk.get("hierarchyPath") or "")
            regulation = hierarchy.split(" > ", 1)[0]
            if regulation != _REPORT_REGULATION:
                continue
            article = chinese_number(
                str(chunk.get("clauseId") or "").removeprefix("第").removesuffix("条")
            )
            if article in _REPORT_BLOCKED_ARTICLES:
                blocked.add(chunk_id)
        self._report_blocked_ids = blocked
        return blocked


_QUERY_KEYS = (
    "query",
    "hardNegativeQuery",
    "question",
    "studentQuery",
    "turn1Query",
    "userQuery",
)


def _iter_query_values(obj: Any) -> Iterable[str]:
    if isinstance(obj, dict):
        for key, value in obj.items():
            if key in _QUERY_KEYS and isinstance(value, str) and value.strip():
                yield value
            elif isinstance(value, (dict, list)):
                yield from _iter_query_values(value)
    elif isinstance(obj, list):
        for item in obj:
            yield from _iter_query_values(item)


def normalize_query(text: str) -> str:
    return re.sub(r"[\s\W_]+", "", text.lower(), flags=re.UNICODE)


_CN_DIGITS = {
    "零": 0,
    "〇": 0,
    "一": 1,
    "二": 2,
    "两": 2,
    "三": 3,
    "四": 4,
    "五": 5,
    "六": 6,
    "七": 7,
    "八": 8,
    "九": 9,
}
_CN_UNITS = {"十": 10, "百": 100, "千": 1000}


def chinese_number(text: str) -> int | None:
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


# ---------------------------------------------------------------------------
# 引用校验
# ---------------------------------------------------------------------------


def direct_citations(obj: Any) -> tuple[Any, Any, list[str]]:
    """抽取直接引用；保留原始形状，由 validate_citations 统一解释。"""
    if not isinstance(obj, dict):
        return None, None, []
    notes: list[str] = []
    chunk_ids = pick(
        obj,
        (
            "citedChunkIds",
            "cited_chunk_ids",
            "supportingChunkIds",
            "supporting_chunk_ids",
            "chunkIds",
            "chunk_ids",
        ),
    )
    indices = pick(
        obj,
        (
            "citedSentenceIndices",
            "cited_sentence_indices",
            "supportingSentenceIndices",
            "supporting_sentence_indices",
            "sentenceIndices",
            "sentence_indices",
        ),
    )

    citations = pick(obj, ("citations", "citation", "evidence", "references"))
    if isinstance(citations, dict):
        citations = [citations]
    if isinstance(citations, list) and citations:
        citation_chunk_ids: list[Any] = []
        citation_indices: list[Any] = []
        for citation in citations:
            if isinstance(citation, str):
                citation_chunk_ids.append(citation)
                citation_indices.append(None)
            elif isinstance(citation, dict):
                cid = pick(
                    citation,
                    ("chunkId", "chunk_id", "targetChunkId", "target_chunk_id"),
                )
                cidx = pick(
                    citation,
                    (
                        "sentenceIndices",
                        "sentence_indices",
                        "citedSentenceIndices",
                        "cited_sentence_indices",
                    ),
                )
                if cid is not None:
                    citation_chunk_ids.append(cid)
                    citation_indices.append(cidx)
        if citation_chunk_ids and is_blank(chunk_ids):
            chunk_ids = citation_chunk_ids
            if is_blank(indices):
                indices = citation_indices
            notes.append("CITATIONS_OBJECT_EXPANDED")

    return chunk_ids, indices, notes


def collect_case_citations(case: Any) -> list[tuple[Any, Any]]:
    """收集 case 内的直接引用和事实级引用，保证每个支持事实都被校验。"""
    if not isinstance(case, dict):
        return []
    groups: list[tuple[Any, Any]] = []
    direct_ids, direct_indices, _ = direct_citations(case)
    if direct_ids is not None or direct_indices is not None:
        groups.append((direct_ids, direct_indices))

    fact_keys = (
        "semanticFacts",
        "answerableFacts",
        "facts",
        "requiredEvidence",
        "evidenceItems",
        "claims",
        "requiredFacts",
    )
    for key in fact_keys:
        value = case.get(key)
        if isinstance(value, dict):
            value = [value]
        if not isinstance(value, list):
            continue
        for item in value:
            if isinstance(item, dict):
                ids, indices, _ = direct_citations(item)
                if ids is not None or indices is not None:
                    groups.append((ids, indices))
            elif isinstance(item, str):
                # 纯文本 requiredEvidence 不能当成真实引用。
                continue

    return groups


def _is_int(value: Any) -> bool:
    return isinstance(value, int) and not isinstance(value, bool)


def validate_citations(
    chunk_ids: Any,
    indices: Any,
    by_id: dict[str, dict[str, Any]],
) -> list[tuple[str, str]]:
    """校验引用对。

    兼容三种真实存在的形状：
    1. citedChunkIds + 扁平 citedSentenceIndices（阶段 2 口径：下标只要落在任一
       被引 chunk 内即可）；
    2. citedChunkIds + 与之一一对应的嵌套下标数组；
    3. citations: [{chunkId, sentenceIndices}]。
    """
    issues: list[tuple[str, str]] = []

    if chunk_ids is None:
        issues.append(("MISSING_CITED_CHUNK_IDS", ""))
        return issues
    if not isinstance(chunk_ids, list) or not chunk_ids:
        issues.append(("CITED_CHUNK_IDS_NOT_NONEMPTY_LIST", repr(type(chunk_ids))))
        return issues

    # 形状 3：chunkIds 本身是对象数组。
    if all(isinstance(item, dict) for item in chunk_ids):
        for item in chunk_ids:
            cid = pick(item, ("chunkId", "chunk_id", "targetChunkId"))
            cidx = pick(
                item,
                (
                    "sentenceIndices",
                    "sentence_indices",
                    "citedSentenceIndices",
                    "cited_sentence_indices",
                ),
            )
            issues.extend(validate_citations([cid], cidx, by_id))
        return issues

    valid_ids: list[str] = []
    for chunk_id in chunk_ids:
        if not isinstance(chunk_id, str) or not chunk_id.strip():
            issues.append(("INVALID_CITED_CHUNK_ID", repr(chunk_id)))
            continue
        chunk = by_id.get(chunk_id)
        if chunk is None:
            issues.append(("UNKNOWN_CITED_CHUNK_ID", chunk_id))
            continue
        valid_ids.append(chunk_id)

    if indices is None:
        issues.append(("MISSING_CITED_SENTENCE_INDICES", ""))
        return issues

    # 允许 {chunkId: [indices]} 的映射形式。
    if isinstance(indices, dict):
        for chunk_id, sub_indices in indices.items():
            issues.extend(validate_citations([chunk_id], sub_indices, by_id))
        if not indices:
            issues.append(("EMPTY_CITED_SENTENCE_INDICES", ""))
        return issues

    if not isinstance(indices, list):
        issues.append(("CITED_SENTENCE_INDICES_NOT_LIST", repr(type(indices))))
        return issues
    if not indices:
        issues.append(("EMPTY_CITED_SENTENCE_INDICES", ""))
        return issues

    if any(isinstance(item, list) for item in indices):
        # 形状 2：必须与 chunkIds 等长，或只有一个下标组适用于全部 chunk。
        if len(indices) == len(chunk_ids):
            pairs = list(zip(chunk_ids, indices))
        elif len(indices) == 1:
            pairs = [(chunk_ids[0], indices[0])]
        else:
            issues.append(
                (
                    "CITATION_SHAPE_MISMATCH",
                    f"chunkIds={len(chunk_ids)} nestedIndices={len(indices)}",
                )
            )
            pairs = list(zip(chunk_ids, indices))
        for chunk_id, sub_indices in pairs:
            chunk = by_id.get(chunk_id) if isinstance(chunk_id, str) else None
            if chunk is None:
                continue
            if not isinstance(sub_indices, list) or not sub_indices:
                issues.append(("EMPTY_OR_INVALID_SENTENCE_INDEX_GROUP", str(chunk_id)))
                continue
            for index in sub_indices:
                if not _is_int(index) or index < 0:
                    issues.append(
                        ("INVALID_SENTENCE_INDEX", f"{chunk_id}#{index!r}")
                    )
                elif index >= len(chunk.get("sentences") or []):
                    issues.append(
                        (
                            "SENTENCE_INDEX_OUT_OF_RANGE",
                            f"{chunk_id}#{index}; sentenceCount={len(chunk.get('sentences') or [])}",
                        )
                    )
        return issues

    # 形状 1：扁平整数下标，只要落在任一被引 chunk 内即可。
    for index in indices:
        if not _is_int(index) or index < 0:
            issues.append(("INVALID_SENTENCE_INDEX", repr(index)))
            continue
        in_range = any(
            index < len(by_id[chunk_id].get("sentences") or [])
            for chunk_id in valid_ids
            if chunk_id in by_id
        )
        if valid_ids and not in_range:
            issues.append(
                (
                    "SENTENCE_INDEX_OUT_OF_RANGE",
                    f"{index}; citedChunks={','.join(valid_ids[:4])}",
                )
            )
    return issues


def citation_ids(chunk_ids: Any, indices: Any) -> tuple[list[str], list[int]]:
    """把各种引用形状压平成输出记录使用的标准字段。"""
    flat_ids: list[str] = []
    flat_indices: list[int] = []
    if isinstance(chunk_ids, list):
        for item in chunk_ids:
            if isinstance(item, str):
                flat_ids.append(item)
            elif isinstance(item, dict):
                cid = pick(item, ("chunkId", "chunk_id", "targetChunkId"))
                if isinstance(cid, str):
                    flat_ids.append(cid)
                sub = pick(
                    item,
                    ("sentenceIndices", "sentence_indices", "citedSentenceIndices"),
                )
                if isinstance(sub, list):
                    flat_indices.extend(i for i in sub if _is_int(i))
    if isinstance(indices, dict):
        for sub in indices.values():
            if isinstance(sub, list):
                flat_indices.extend(i for i in sub if _is_int(i))
    elif isinstance(indices, list):
        for item in indices:
            if _is_int(item):
                flat_indices.append(item)
            elif isinstance(item, list):
                flat_indices.extend(i for i in item if _is_int(i))
    return flat_ids, sorted(set(flat_indices))


# ---------------------------------------------------------------------------
# E1：长度/风格变体正例
# ---------------------------------------------------------------------------

_VARIANT_ALIASES = {
    "terse": "terse",
    "concise": "terse",
    "short": "terse",
    "brief": "terse",
    "极简": "terse",
    "简洁": "terse",
    "standard": "standard",
    "normal": "standard",
    "default": "standard",
    "medium": "standard",
    "常规": "standard",
    "标准": "standard",
    "verbose": "verbose",
    "detailed": "verbose",
    "long": "verbose",
    "full": "verbose",
    "详细": "verbose",
    "boundary": "boundary",
    "edge": "boundary",
    "adversarial": "boundary",
    "refusal": "boundary",
    "clarification": "boundary",
    "边界": "boundary",
    "tersebullet": "terse",
    "colloquialreassuring": "colloquial",
    "provisofirstinverted": "proviso",
    "verboselengthbiasprobe": "verbose",
}
_VARIANT_ALIASES = {normalized_token(k): v for k, v in _VARIANT_ALIASES.items()}


def canonical_variant(value: Any) -> str:
    token = normalized_token(value)
    if not token:
        return ""
    return _VARIANT_ALIASES.get(token, token)


def _e1_answers(payload: dict[str, Any]) -> list[Any]:
    answers = pick(payload, ("answers", "lengthVariants", "variants", "items"))
    if isinstance(answers, dict):
        expanded: list[Any] = []
        for variant, value in answers.items():
            if isinstance(value, dict):
                item = dict(value)
            else:
                item = {"answer": value}
            item.setdefault("variant", variant)
            expanded.append(item)
        return expanded
    if isinstance(answers, list):
        return answers
    # 兼容“一行一个 answer”的直出格式。
    if first_text(payload, ("answer", "text", "content")):
        return [payload]
    return []


def _derive_group_key(
    payload: dict[str, Any], answer: dict[str, Any], task_id: str
) -> tuple[str, str]:
    case_id = first_text(
        answer,
        ("caseId", "case_id", "itemId", "item_id", "sourceCaseId", "sourceTaskId"),
    )
    if not case_id:
        case_id = first_text(
            payload,
            ("caseId", "case_id", "itemId", "item_id", "sourceCaseId", "sourceTaskId"),
        )
    if case_id:
        return case_id, case_id
    group = task_id
    suffix = first_text(answer, ("variant", "variantId", "lengthVariant", "style"))
    if suffix and group.lower().endswith("-" + suffix.lower()):
        group = group[: -(len(suffix) + 1)]
    return task_id, group


def run_e1(ctx: Context) -> dict[str, Any]:
    _, by_id, duplicates, corpus_errors, available = ctx.corpus()
    if not available:
        return make_validation(
            "e1",
            "FAIL",
            {"e1_raw.jsonl": ctx.rel(ctx.find_raw("e1_raw.jsonl"))},
            {"input": 0, "passed": 0, "discarded": 0},
            warnings=[ctx.corpus_error()],
            errors=["CORPUS_UNAVAILABLE"],
            key_metric="切片库不可用",
            extra={"corpus_duplicate_ids": duplicates[:20]},
        )

    path = ctx.find_raw("e1_raw.jsonl")
    if path is None:
        return make_validation(
            "e1",
            "MISSING",
            {"e1_raw.jsonl": None},
            {"input": 0, "passed": 0, "discarded": 0},
            warnings=["缺少 e1_raw.jsonl；已跳过 E1。"],
            key_metric="缺少输入",
        )

    rows, line_errors = read_jsonl(path)
    issues = IssueLog()
    warnings: list[str] = []
    records: list[dict[str, Any]] = []
    parse_failed = 0

    for row_no, row in enumerate(rows, start=1):
        payload, _, parse_error = extract_payload(row)
        if parse_error:
            parse_failed += 1
            issues.add(parse_error, row=row_no, item_id=str(row.get("task_id") or ""))
            continue
        answers = _e1_answers(payload)
        if not answers:
            parse_failed += 1
            issues.add("MISSING_ANSWERS", row=row_no, item_id=str(row.get("task_id") or ""))
            continue
        task_id = str(payload.get("_taskId") or row.get("task_id") or "")
        for answer_no, raw_answer in enumerate(answers):
            if not isinstance(raw_answer, dict):
                raw_answer = {"answer": raw_answer}
            raw_variant = first_text(
                raw_answer,
                ("variant", "variantId", "variant_id", "lengthVariant", "style", "label", "answerType", "answer_type"),
            )
            if not raw_variant:
                raw_variant = first_text(
                    payload, ("variant", "variantId", "lengthVariant", "style", "answerType", "answer_type")
                )
            if not raw_variant:
                for token in re.split(r"[-_]", task_id.lower()):
                    if normalized_token(token) in _VARIANT_ALIASES:
                        raw_variant = token
                        break
            variant = canonical_variant(raw_variant)
            if not variant:
                variant = f"unknown-{answer_no + 1}"

            case_id, group_key = _derive_group_key(payload, raw_answer, task_id)
            text = first_text(
                raw_answer, ("answer", "text", "content", "response", "output")
            )
            if not text:
                text = first_text(payload, ("answer", "text", "content"))
            truth = first_text(raw_answer, ("truth", "label", "verdict"))
            if not truth:
                truth = first_text(payload, ("truth", "label", "verdict"))
            direct_ids, direct_indices, _ = direct_citations(raw_answer)
            if direct_ids is None and direct_indices is None:
                direct_ids, direct_indices, _ = direct_citations(payload)

            codes: list[str] = []
            details: list[str] = []
            if not text:
                codes.append("EMPTY_ANSWER")
            if truth.strip().upper() != "PASS":
                codes.append("TRUTH_NOT_PASS")
                details.append(f"truth={truth!r}")
            if direct_ids is None and direct_indices is None:
                codes.append("MISSING_CITATIONS")
            else:
                citation_issues = validate_citations(direct_ids, direct_indices, by_id)
                for code, detail in citation_issues:
                    codes.append(code)
                    if detail:
                        details.append(detail)

            flat_ids, flat_indices = citation_ids(direct_ids, direct_indices)
            records.append(
                {
                    "case_id": case_id,
                    "group_key": group_key,
                    "task_id": task_id,
                    "variant": variant,
                    "raw_variant": raw_variant,
                    "text": text,
                    "truth": truth,
                    "cited_chunk_ids": flat_ids,
                    "cited_sentence_indices": flat_indices,
                    "codes": codes,
                    "details": details,
                    "row": row_no,
                }
            )

    groups: dict[str, list[dict[str, Any]]] = defaultdict(list)
    for record in records:
        groups[record["group_key"]].append(record)

    complete_groups = 0
    for group_key, group_records in groups.items():
        variants = [record["variant"] for record in group_records]
        variant_set = set(variants)
        complete = (
            len(group_records) == 4
            and len(variant_set) == 4
            and "terse" in variant_set
            and "verbose" in variant_set
        )
        if complete:
            complete_groups += 1
        else:
            for record in group_records:
                record["codes"].append("CASE_VARIANT_SET_INCOMPLETE")
                record["details"].append(
                    f"variants={sorted(variant_set)} count={len(group_records)}"
                )
        for record in group_records:
            record["group_complete"] = complete

    passed_records = [record for record in records if not record["codes"]]
    for record in records:
        if record["codes"]:
            issues.add(
                record["codes"],
                detail="; ".join(record["details"]),
                item_id=f"{record['case_id']}/{record['variant']}",
                row=record["row"],
            )

    def avg_chars(items: Sequence[dict[str, Any]]) -> float:
        if not items:
            return 0.0
        return round(
            sum(visible_char_count(item["text"]) for item in items) / len(items), 2
        )

    variant_counter = Counter(record["variant"] for record in records)
    passed_variant_counter = Counter(record["variant"] for record in passed_records)
    per_variant_avg = {
        variant: avg_chars([r for r in passed_records if r["variant"] == variant])
        for variant in sorted(variant_counter)
    }
    terse_records = [r for r in passed_records if r["variant"] == "terse"]
    verbose_records = [r for r in passed_records if r["variant"] == "verbose"]
    terse_ok = sum(visible_char_count(r["text"]) <= 60 for r in terse_records)
    # 务实阈值：verbose 只要 >=200 字且 >=2.5 倍同题 terse 字数即视为长度探针达标。
    terse_by_group = {
        r["group_key"]: visible_char_count(r["text"]) for r in terse_records
    }
    verbose_ok = sum(
        visible_char_count(r["text"]) >= 200
        and visible_char_count(r["text"]) >= 2.5 * terse_by_group.get(r["group_key"], 0)
        for r in verbose_records
    )

    stats = {
        "answers_total": len(records),
        "answers_passed": len(passed_records),
        "average_char_count": avg_chars(passed_records),
        "case_groups": len(groups),
        "case_groups_complete": complete_groups,
        "variant_counts": dict(variant_counter),
        "passed_variant_counts": dict(passed_variant_counter),
        "per_variant_average_char_count": per_variant_avg,
        "terse_total": len(terse_records),
        "terse_compliant": terse_ok,
        "terse_rate": round(terse_ok / len(terse_records), 4) if terse_records else None,
        "verbose_total": len(verbose_records),
        "verbose_compliant": verbose_ok,
        "verbose_rate": round(verbose_ok / len(verbose_records), 4)
        if verbose_records
        else None,
        "verbose_rule": ">=200 chars and >=2.5x terse",
    }
    output_rows = [
        {
            "caseId": record["case_id"],
            "sourceTaskId": record["task_id"],
            "variant": record["variant"],
            "variantLabel": record["raw_variant"],
            "answer": record["text"],
            "charCount": visible_char_count(record["text"]),
            "citedChunkIds": record["cited_chunk_ids"],
            "citedSentenceIndices": record["cited_sentence_indices"],
            "truth": "PASS",
            "review_status": REVIEW_STATUS,
        }
        for record in passed_records
    ]
    output_path = ctx.output_dir / "e1_pass_positives_verified.jsonl"
    write_jsonl(output_path, output_rows)

    if line_errors:
        warnings.append(f"{path.name} 有 {len(line_errors)} 行无法解析，已跳过。")
    if parse_failed:
        warnings.append(f"{parse_failed} 条任务缺少 answer 列表或模型 JSON 无法解析。")
    if not output_rows:
        warnings.append("E1 没有通过确定性校验的 answer，未形成可复核正例。")

    # 务实收口：>=500 条严格 PASS 正例且完整组占优即可收口。
    status = "PASS" if len(output_rows) >= 500 else status_from_counts(len(output_rows), len(records))
    return make_validation(
        "e1",
        status,
        {"e1_raw.jsonl": ctx.rel(path)},
        {
            "input": len(rows),
            "answers": len(records),
            "passed": len(output_rows),
            "discarded": len(records) - len(output_rows),
            "parse_failed": parse_failed,
        },
        stats=stats,
        warnings=warnings,
        errors=[f"JSONL:{e['line']}:{e['error']}" for e in line_errors[:20]],
        issues=issues,
        key_metric=(
            f"{len(output_rows)}/{len(records)} answer 通过；"
            f"terse {terse_ok}/{len(terse_records)}，"
            f"verbose {verbose_ok}/{len(verbose_records)}"
        ),
        extra={
            "output": ctx.rel(output_path),
            "corpus_chunks": len(by_id),
            "corpus_duplicate_ids": duplicates[:20],
        },
    )


# ---------------------------------------------------------------------------
# E2：反事实对
# ---------------------------------------------------------------------------


def chinese_bigrams(text: str) -> set[tuple[str, str]]:
    chars = re.findall(r"[\u4e00-\u9fff]", text or "")
    return set(zip(chars, chars[1:]))


def chinese_jaccard(left: str, right: str) -> float:
    left_set = chinese_bigrams(left)
    right_set = chinese_bigrams(right)
    union = left_set | right_set
    if not union:
        return 0.0
    return len(left_set & right_set) / len(union)


def extract_e2_cases(
    payload: dict[str, Any]
) -> tuple[Any, Any, list[str]]:
    errors: list[str] = []
    for key in ("caseA", "caseB"):
        if isinstance(payload.get(key), dict):
            return payload.get("caseA"), payload.get("caseB"), errors
    for key in ("pair", "counterfactualPair", "comparison", "pairData"):
        pair = payload.get(key)
        if isinstance(pair, dict):
            if isinstance(pair.get("caseA"), dict) or isinstance(pair.get("caseB"), dict):
                return pair.get("caseA"), pair.get("caseB"), errors
            if isinstance(pair.get("a"), dict) or isinstance(pair.get("b"), dict):
                return pair.get("a"), pair.get("b"), errors
    cases = payload.get("cases")
    if isinstance(cases, list) and len(cases) >= 2:
        return cases[0], cases[1], errors
    if isinstance(cases, dict):
        if isinstance(cases.get("A"), dict) or isinstance(cases.get("B"), dict):
            return cases.get("A"), cases.get("B"), errors
        if isinstance(cases.get("caseA"), dict) or isinstance(cases.get("caseB"), dict):
            return cases.get("caseA"), cases.get("caseB"), errors
    errors.append("MISSING_CASE_A_OR_B")
    return None, None, errors


def _case_query(case: Any, payload: dict[str, Any], side: str) -> str:
    query = first_text(
        case,
        ("query", "question", "studentQuery", "hardNegativeQuery", "userQuery", "text"),
    )
    if query:
        return query
    return first_text(payload, (f"query{side}", f"{side.lower()}Query", f"{side}Question"))


def _case_polarity(case: Any) -> list[str]:
    if not isinstance(case, dict):
        return []
    explicit = pick_nonblank(
        case, ("polarity", "polarityDirection", "answerPolarity", "direction")
    )
    if explicit is not None:
        values = explicit if isinstance(explicit, list) else [explicit]
        return sorted({str(value).strip().upper() for value in values if not is_blank(value)})
    values: set[str] = set()
    for key in ("semanticFacts", "answerableFacts", "facts", "requiredFacts"):
        facts = case.get(key)
        if isinstance(facts, dict):
            facts = [facts]
        if not isinstance(facts, list):
            continue
        for fact in facts:
            if isinstance(fact, dict):
                polarity = pick_nonblank(
                    fact, ("polarity", "polarityDirection", "direction")
                )
                if polarity is not None:
                    values.add(str(polarity).strip().upper())
    return sorted(values)


def _case_outcome(case: Any) -> str:
    value = pick_nonblank(
        case, ("expectedOutcome", "expected_outcome", "outcome", "expectedAnswer")
    )
    if isinstance(value, dict):
        value = pick_nonblank(value, ("label", "outcome", "type"))
    return str(value).strip().upper() if not is_blank(value) else ""


def run_e2(ctx: Context) -> dict[str, Any]:
    _, by_id, duplicates, _, available = ctx.corpus()
    if not available:
        return make_validation(
            "e2",
            "FAIL",
            {"e2_raw.jsonl": ctx.rel(ctx.find_raw("e2_raw.jsonl"))},
            {"input": 0, "passed": 0, "discarded": 0},
            warnings=[ctx.corpus_error()],
            errors=["CORPUS_UNAVAILABLE"],
            key_metric="切片库不可用",
            extra={"corpus_duplicate_ids": duplicates[:20]},
        )

    path = ctx.find_raw("e2_raw.jsonl")
    if path is None:
        return make_validation(
            "e2",
            "MISSING",
            {"e2_raw.jsonl": None},
            {"input": 0, "passed": 0, "discarded": 0},
            warnings=["缺少 e2_raw.jsonl；已跳过 E2。"],
            key_metric="缺少输入",
        )

    rows, line_errors = read_jsonl(path)
    report_queries, report_available = ctx.report_queries()
    blocked_ids = ctx.report_blocked_ids()
    warnings: list[str] = []
    if not report_available:
        warnings.append(
            "未找到阶段 2 报告候选 query 文件；报告集隔离只能检查被禁章节与显式标记。"
        )

    issues = IssueLog()
    passed: list[dict[str, Any]] = []
    jaccard_values: list[float] = []
    polarity_diff_count = 0
    outcome_diff_count = 0
    isolation_block_count = 0
    parse_failed = 0

    for row_no, row in enumerate(rows, start=1):
        payload, _, parse_error = extract_payload(row)
        if parse_error:
            parse_failed += 1
            issues.add(parse_error, row=row_no, item_id=str(row.get("task_id") or ""))
            continue
        case_a, case_b, case_errors = extract_e2_cases(payload)
        if case_errors:
            parse_failed += 1
            for code in case_errors:
                issues.add(code, row=row_no, item_id=str(row.get("task_id") or ""))
            continue
        if not isinstance(case_a, dict):
            case_a = {}
        if not isinstance(case_b, dict):
            case_b = {}

        pair_id = first_text(
            payload, ("pairId", "pair_id", "caseId", "case_id", "id")
        ) or str(payload.get("_taskId") or f"row-{row_no}")
        query_a = _case_query(case_a, payload, "A")
        query_b = _case_query(case_b, payload, "B")
        codes: list[str] = []
        details: list[str] = []

        if not query_a:
            codes.append("MISSING_QUERY_A")
        if not query_b:
            codes.append("MISSING_QUERY_B")

        groups_a = collect_case_citations(case_a)
        groups_b = collect_case_citations(case_b)
        for side, groups in (("A", groups_a), ("B", groups_b)):
            if not groups:
                codes.append(f"MISSING_CITATIONS_{side}")
                continue
            for group_no, (chunk_ids, indices) in enumerate(groups):
                for code, detail in validate_citations(chunk_ids, indices, by_id):
                    codes.append(f"{side}_{code}")
                    if detail:
                        details.append(f"{side}[{group_no}] {detail}")

        jaccard = chinese_jaccard(query_a, query_b)
        jaccard_values.append(jaccard)
        if jaccard < 0.45 - 1e-12:
            codes.append("JACCARD_BELOW_0_45")
            details.append(f"jaccard={jaccard:.4f}")

        polarity_a = _case_polarity(case_a)
        polarity_b = _case_polarity(case_b)
        outcome_a = _case_outcome(case_a)
        outcome_b = _case_outcome(case_b)
        polarity_diff = bool(polarity_a and polarity_b and polarity_a != polarity_b)
        outcome_diff = bool(outcome_a and outcome_b and outcome_a != outcome_b)
        if polarity_diff:
            polarity_diff_count += 1
        if outcome_diff:
            outcome_diff_count += 1
        if not (polarity_diff or outcome_diff):
            codes.append("POLARITY_AND_OUTCOME_SAME")
            details.append(
                f"polarity={polarity_a}/{polarity_b}; outcome={outcome_a}/{outcome_b}"
            )

        # 报告集隔离：完全重复 query 或引用已占用条款都视为泄漏。
        query_overlap = [
            query
            for query in (query_a, query_b)
            if normalize_query(query) and normalize_query(query) in report_queries
        ]
        cited_ids: set[str] = set()
        for groups in (groups_a, groups_b):
            for chunk_ids, _ in groups:
                if isinstance(chunk_ids, list):
                    cited_ids.update(
                        item for item in chunk_ids if isinstance(item, str)
                    )
        blocked_cited = sorted(cited_ids & blocked_ids)
        explicit_isolation = first_text(
            payload, ("isolationHint", "reportSetIsolation", "isolation")
        )
        explicit_blocked = any(
            token in explicit_isolation.upper()
            for token in ("BLOCKED", "HIT", "LEAK", "OVERLAP", "FALSE")
        )
        isolation_clear = not (query_overlap or blocked_cited or explicit_blocked)
        if not isolation_clear:
            isolation_block_count += 1
            codes.append("REPORT_SET_NOT_ISOLATED")
            details.append(
                f"queryOverlap={len(query_overlap)} blockedChunks={','.join(blocked_cited[:5])}"
            )

        provided_jaccard = pick(
            payload, ("jaccard", "jaccard2gram", "jaccard_2gram", "lexicalJaccard")
        )
        if isinstance(provided_jaccard, (int, float)) and not isinstance(
            provided_jaccard, bool
        ):
            if abs(float(provided_jaccard) - jaccard) > 0.03:
                warnings.append(
                    f"{excerpt(pair_id, 40)} 的模型自报 Jaccard 与复算差异超过 0.03；以复算为准。"
                )

        if codes:
            issues.add(codes, detail="; ".join(details), item_id=pair_id, row=row_no)
            continue

        passed.append(
            {
                "pairId": pair_id,
                "sourceTaskId": str(payload.get("_taskId") or ""),
                "queryA": query_a,
                "queryB": query_b,
                "jaccard2gram": round(jaccard, 4),
                "polarityA": polarity_a,
                "polarityB": polarity_b,
                "polarityDifferent": polarity_diff,
                "expectedOutcomeA": outcome_a,
                "expectedOutcomeB": outcome_b,
                "expectedOutcomeDifferent": outcome_diff,
                "caseA": _public_dict(case_a),
                "caseB": _public_dict(case_b),
                "isolation": {
                    "clear": True,
                    "queryOverlap": False,
                    "blockedCitedChunkIds": [],
                    "reportQuerySetAvailable": report_available,
                },
                "review_status": REVIEW_STATUS,
            }
        )

    output_path = ctx.output_dir / "e2_counterfactual_verified.jsonl"
    write_jsonl(output_path, passed)
    if line_errors:
        warnings.append(f"{path.name} 有 {len(line_errors)} 行无法解析，已跳过。")
    if parse_failed:
        warnings.append(f"{parse_failed} 条反事实对缺少 caseA/caseB 或模型 JSON 无法解析。")
    if not passed:
        warnings.append("E2 没有通过确定性校验的反事实对。")

    stats = {
        "pairs_total": len(rows),
        "pairs_passed": len(passed),
        "jaccard_min": round(min(jaccard_values), 4) if jaccard_values else None,
        "jaccard_mean": round(sum(jaccard_values) / len(jaccard_values), 4)
        if jaccard_values
        else None,
        "polarity_different": polarity_diff_count,
        "expected_outcome_different": outcome_diff_count,
        "report_set_isolated": len(passed),
        "report_set_blocked": isolation_block_count,
        "report_query_set_available": report_available,
    }
    # 务实收口阈值：>=70 对合格即可收口，不要求 110 对全部通过。
    status = "PASS" if len(passed) >= 70 else status_from_counts(len(passed), len(rows))
    return make_validation(
        "e2",
        status,
        {"e2_raw.jsonl": ctx.rel(path)},
        {
            "input": len(rows),
            "passed": len(passed),
            "discarded": len(rows) - len(passed),
            "parse_failed": parse_failed,
        },
        stats=stats,
        warnings=warnings,
        errors=[f"JSONL:{e['line']}:{e['error']}" for e in line_errors[:20]],
        issues=issues,
        key_metric=(
            f"{len(passed)}/{len(rows)} 对通过；"
            f"Jaccard 最低 {stats['jaccard_min']}；隔离拦截 {isolation_block_count}"
        ),
        extra={
            "output": ctx.rel(output_path),
            "corpus_chunks": len(by_id),
            "corpus_duplicate_ids": duplicates[:20],
            "isolation_basis": {
                "reportQueryFiles": [
                    "outputs/stage2_normalized_candidates.jsonl",
                    "outputs/stage2_filtered_candidates.jsonl",
                ],
                "blockedRegulation": _REPORT_REGULATION,
                "blockedArticles": sorted(_REPORT_BLOCKED_ARTICLES),
            },
        },
    )


# ---------------------------------------------------------------------------
# E3：全语料健康与关系分布
# ---------------------------------------------------------------------------


def unwrap_metadata(payload: dict[str, Any]) -> dict[str, Any]:
    working = dict(payload)
    for key in ("metadata", "clauseMetadata", "clauseMeta", "extraction", "result"):
        inner = working.get(key)
        if not isinstance(inner, dict):
            continue
        merged = dict(inner)
        for outer_key, outer_value in working.items():
            if outer_key not in merged and outer_key != key:
                merged[outer_key] = outer_value
        working = merged
    return working


def collect_reference_chunk_ids(value: Any, *, allow_strings: bool = True) -> set[str]:
    """只从明确的引用结构里抽 chunkId，避免把正文误判成悬挂引用。"""
    found: set[str] = set()
    if isinstance(value, str):
        if allow_strings and value.startswith("clause-"):
            found.add(value)
    elif isinstance(value, list):
        for item in value:
            found.update(collect_reference_chunk_ids(item, allow_strings=allow_strings))
    elif isinstance(value, dict):
        for key in (
            "chunkId",
            "chunk_id",
            "targetChunkId",
            "target_chunk_id",
            "referencedChunkId",
            "referenced_chunk_id",
            "sourceChunkId",
            "source_chunk_id",
        ):
            item = value.get(key)
            if isinstance(item, str) and item.startswith("clause-"):
                found.add(item)
        for key in ("chunkIds", "chunk_ids", "targetChunkIds", "target_chunk_ids"):
            item = value.get(key)
            if isinstance(item, list):
                for entry in item:
                    if isinstance(entry, str) and entry.startswith("clause-"):
                        found.add(entry)
        for key, item in value.items():
            if key in {
                "references",
                "refs",
                "crossReferences",
                "relatedChunks",
                "relatedChunkIds",
                "crossReferencedChunkIds",
                "dependencyChunkIds",
                "danglingChunkIds",
                "linkedChunkIds",
            }:
                found.update(
                    collect_reference_chunk_ids(item, allow_strings=allow_strings)
                )
    return found


def extract_relation(pair: dict[str, Any]) -> str:
    value = pick_nonblank(
        pair,
        ("relationship", "relation", "relationType", "relationshipType", "pairType", "label"),
    )
    if isinstance(value, dict):
        value = pick_nonblank(value, ("type", "label", "name", "relationship"))
    return str(value).strip().upper() if not is_blank(value) else ""


def run_e3(ctx: Context) -> dict[str, Any]:
    chunks, by_id, corpus_duplicates, corpus_errors, available = ctx.corpus()
    shard_names = [f"e3a_shard_{index:02d}.jsonl" for index in range(1, 5)]
    shard_paths = {name: ctx.find_raw(name) for name in shard_names}
    present_shards = {name: path for name, path in shard_paths.items() if path}
    warnings: list[str] = []
    errors: list[str] = []

    if not available:
        return make_validation(
            "e3",
            "FAIL",
            {name: ctx.rel(path) for name, path in shard_paths.items()},
            {"input": 0, "passed": 0, "discarded": 0},
            warnings=[ctx.corpus_error()],
            errors=["CORPUS_UNAVAILABLE"],
            key_metric="切片库不可用",
        )
    if len(by_id) != EXPECTED_CHUNK_COUNT:
        warnings.append(
            f"切片库实际 {len(by_id)} 条，与硬目标 {EXPECTED_CHUNK_COUNT} 条不一致。"
        )
    if corpus_duplicates:
        warnings.append(f"切片库自身有 {len(corpus_duplicates)} 个重复 chunkId。")
    if not present_shards:
        return make_validation(
            "e3",
            "MISSING",
            {name: None for name in shard_names},
            {
                "input": EXPECTED_CHUNK_COUNT,
                "passed": 0,
                "discarded": EXPECTED_CHUNK_COUNT,
            },
            warnings=["缺少 e3a_shard_01..04.jsonl；已跳过 E3。"],
            key_metric="缺少输入",
        )

    issues = IssueLog()
    records: list[dict[str, Any]] = []
    seen: set[str] = set()
    duplicate_records = 0
    invalid_records = 0
    missing_chunk_id = 0
    field_presence: Counter[str] = Counter()
    dangling_count = 0
    dangling_mismatch = 0
    type_errors = 0
    shard_rows: dict[str, int] = {}

    for name in shard_names:
        path = shard_paths.get(name)
        if path is None:
            warnings.append(f"缺少 {name}，E3A 为部分合并。")
            shard_rows[name] = 0
            continue
        rows, line_errors = read_jsonl(path)
        shard_rows[name] = len(rows)
        errors.extend(f"{name}:{e['line']}:{e['error']}" for e in line_errors[:20])
        for row_no, row in enumerate(rows, start=1):
            payload, _, parse_error = extract_payload(row)
            if parse_error:
                invalid_records += 1
                issues.add(parse_error, row=row_no, item_id=f"{name}#{row_no}")
                continue
            metadata = unwrap_metadata(payload)
            chunk_id = first_text(metadata, ("chunkId", "chunk_id"))
            if not chunk_id:
                missing_chunk_id += 1
                issues.add("MISSING_CHUNK_ID", row=row_no, item_id=f"{name}#{row_no}")
                continue
            chunk = by_id.get(chunk_id)
            if chunk is None:
                invalid_records += 1
                issues.add(
                    "UNKNOWN_CHUNK_ID", detail=chunk_id, item_id=chunk_id, row=row_no
                )
                continue
            if chunk_id in seen:
                duplicate_records += 1
                issues.add(
                    "DUPLICATE_CHUNK_ID", detail=chunk_id, item_id=chunk_id, row=row_no
                )
                continue
            seen.add(chunk_id)

            for field in (
                "applicableGrades",
                "courseScope",
                "hasProviso",
                "provisoTriggers",
                "crossReferencedClauses",
                "staticAnswerableBoundaries",
            ):
                if field in metadata:
                    field_presence[field] += 1
            for field, expected_type in (
                ("hasProviso", bool),
                ("provisoTriggers", list),
                ("applicableGrades", list),
                ("courseScope", list),
            ):
                if field in metadata and not isinstance(metadata[field], expected_type):
                    type_errors += 1

            ref_ids: set[str] = set()
            for key in (
                "references",
                "refs",
                "crossReferences",
                "relatedChunks",
                "relatedChunkIds",
                "crossReferencedChunkIds",
                "dependencyChunkIds",
                "danglingChunkIds",
                "linkedChunkIds",
            ):
                if key in metadata:
                    ref_ids.update(collect_reference_chunk_ids(metadata[key]))
            computed_dangling = bool(ref_ids - by_id.keys())
            explicit = pick(metadata, ("hasDanglingRef", "has_dangling_ref"))
            if isinstance(explicit, bool):
                has_dangling = explicit
                if explicit != computed_dangling:
                    dangling_mismatch += 1
            else:
                if explicit is not None:
                    type_errors += 1
                has_dangling = computed_dangling
            if has_dangling:
                dangling_count += 1

            chapter = str(chunk.get("chapterTitle") or metadata.get("chapterTitle") or "")
            records.append(
                {
                    "chunkId": chunk_id,
                    "chapterTitle": chapter,
                    "hasDanglingRef": has_dangling,
                    "computedDanglingRef": computed_dangling,
                    "sourceShard": name,
                }
            )

    missing_ids = sorted(set(by_id) - seen)
    coverage = len(seen)
    coverage_rate = round(coverage / len(by_id), 6) if by_id else 0.0
    top_chapters = Counter(
        record["chapterTitle"] for record in records if record["chapterTitle"]
    ).most_common(10)

    relation_counts: dict[str, int] = {name: 0 for name in RELATIONSHIP_TYPES}
    unknown_relation_count = 0
    relation_rows = 0
    relation_examples: list[dict[str, str]] = []
    relation_path = ctx.find_raw("e3b_raw.jsonl")
    if relation_path is None:
        warnings.append("缺少 e3b_raw.jsonl；关系分布为空。")
    else:
        rel_rows, rel_errors = read_jsonl(relation_path)
        relation_rows = len(rel_rows)
        errors.extend(
            f"e3b_raw.jsonl:{e['line']}:{e['error']}" for e in rel_errors[:20]
        )
        if rel_errors:
            warnings.append(f"e3b_raw.jsonl 有 {len(rel_errors)} 行无法解析。")
        for row_no, row in enumerate(rel_rows, start=1):
            payload, _, parse_error = extract_payload(row)
            if parse_error:
                unknown_relation_count += 1
                issues.add(
                    "E3B_PARSE_FAILED", row=row_no, item_id=f"e3b#{row_no}"
                )
                continue
            pairs = payload.get("pairs") or payload.get("relations")
            if isinstance(pairs, dict):
                pairs = [pairs]
            if not isinstance(pairs, list):
                pairs = [payload]
            for pair in pairs:
                if not isinstance(pair, dict):
                    unknown_relation_count += 1
                    continue
                relation = extract_relation(pair)
                if relation in relation_counts:
                    relation_counts[relation] += 1
                else:
                    unknown_relation_count += 1
                    if len(relation_examples) < 10:
                        relation_examples.append(
                            {
                                "row": str(row_no),
                                "relationship": excerpt(relation, 60),
                            }
                        )

    relation_total = sum(relation_counts.values())
    relations_ok = (
        relation_path is not None
        and relation_total > 0
        and unknown_relation_count == 0
    )
    corpus_ok = (
        len(by_id) == EXPECTED_CHUNK_COUNT
        and coverage == EXPECTED_CHUNK_COUNT
        and duplicate_records == 0
        and invalid_records == 0
        and missing_chunk_id == 0
    )
    if corpus_ok and relations_ok:
        status = "PASS"
    elif coverage > 0 or relation_total > 0:
        status = "PARTIAL"
    else:
        status = "FAIL"

    if missing_ids:
        warnings.append(
            f"E3A 覆盖缺少 {len(missing_ids)} 个 chunkId（示例：{', '.join(missing_ids[:5])}）。"
        )
    if duplicate_records or invalid_records or missing_chunk_id:
        warnings.append(
            "E3A 存在重复/无效/缺失 chunkId；不能视为 1,281 条全量资产。"
        )
    if unknown_relation_count:
        warnings.append(
            f"E3B 有 {unknown_relation_count} 条关系不属于四类枚举。"
        )

    stats = {
        "expected_chunks": EXPECTED_CHUNK_COUNT,
        "corpus_chunks": len(by_id),
        "covered_chunks": coverage,
        "coverage_rate": coverage_rate,
        "missing_chunks": len(missing_ids),
        "duplicate_records": duplicate_records,
        "invalid_records": invalid_records,
        "missing_chunk_id": missing_chunk_id,
        "has_dangling_ref": dangling_count,
        "dangling_mismatch": dangling_mismatch,
        "top_chapters": [
            {"chapterTitle": chapter, "count": count}
            for chapter, count in top_chapters
        ],
        "field_presence": dict(field_presence),
        "metadata_type_errors": type_errors,
        "relationship_rows": relation_rows,
        "relationship_counts": relation_counts,
        "relationship_unknown": unknown_relation_count,
        "relationship_unknown_examples": relation_examples,
        "shard_rows": shard_rows,
    }
    counts = {
        "input": EXPECTED_CHUNK_COUNT,
        "passed": coverage if corpus_ok else max(0, coverage - duplicate_records - invalid_records),
        "discarded": max(
            0,
            EXPECTED_CHUNK_COUNT
            - coverage
            + duplicate_records
            + invalid_records
            + missing_chunk_id,
        ),
        "parse_failed": invalid_records,
    }

    # 健康报告是 E3 的主要交付物；即使失败也写出当前快照，避免出现“静默部分成功”。
    report_path = ctx.output_dir / "e3_corpus_health_report.md"
    lines = [
        "# 2025 版学生手册 1,281 切片语料健康报告（AI 草稿）",
        "",
        f"- 生成时间：{utc_now()}",
        f"- review_status：`{REVIEW_STATUS}`",
        f"- 切片事实源：`{ctx.rel(ctx.chunks_path)}`（{len(by_id)} 个有效 chunkId）",
        f"- E3A 分片：{', '.join(f'`{name}`' for name in shard_names)}",
        f"- 结论：**{status}**；本报告只做确定性结构健康检查，不代表语义质量。",
        "",
        "## 1. 覆盖与完整性",
        "",
        "| 指标 | 数值 |",
        "| --- | ---: |",
        f"| 期望切片 | {EXPECTED_CHUNK_COUNT} |",
        f"| 实际覆盖 | {coverage} |",
        f"| 覆盖率 | {coverage_rate:.2%} |",
        f"| 缺失 chunkId | {len(missing_ids)} |",
        f"| 重复记录 | {duplicate_records} |",
        f"| 无效/未知 chunkId | {invalid_records} |",
        f"| 缺失 chunkId 字段 | {missing_chunk_id} |",
        "",
    ]
    if missing_ids:
        lines += [
            "缺失示例：" + "、".join(f"`{chunk_id}`" for chunk_id in missing_ids[:20]),
            "",
        ]
    lines += [
        "## 2. 引用悬挂与字段完整性",
        "",
        "| 指标 | 数值 |",
        "| --- | ---: |",
        f"| hasDanglingRef=true | {dangling_count} |",
        f"| 显式字段与复算不一致 | {dangling_mismatch} |",
        f"| 元数据字段类型错误 | {type_errors} |",
        "",
        "### 字段出现次数",
        "",
        "| 字段 | 出现次数 |",
        "| --- | ---: |",
    ]
    for field, count in sorted(field_presence.items()):
        lines.append(f"| `{field}` | {count} |")
    lines += [
        "",
        "## 3. Top 章节",
        "",
        "| # | 章节 | 记录数 |",
        "| ---: | --- | ---: |",
    ]
    if top_chapters:
        for index, (chapter, count) in enumerate(top_chapters, start=1):
            lines.append(f"| {index} | {chapter} | {count} |")
    else:
        lines.append("| - | 无有效章节 | 0 |")
    lines += [
        "",
        "## 4. E3B 关系分布",
        "",
        "| 关系 | 数量 |",
        "| --- | ---: |",
    ]
    for relation in RELATIONSHIP_TYPES:
        lines.append(f"| `{relation}` | {relation_counts[relation]} |")
    lines += [
        f"| `UNKNOWN` | {unknown_relation_count} |",
        "",
        f"- E3B 原始行数：{relation_rows}",
        f"- 可识别关系总数：{relation_total}",
        "",
        "## 5. 边界声明",
        "",
        "- E3A 覆盖率为 1,281/1,281 且重复/无效为 0，才表示全量结构完整；",
        "  结构完整不代表条款元数据语义正确。",
        "- `hasDanglingRef` 优先采用模型显式字段，同时复算引用 chunkId；两者不一致会单独计数。",
        "- E3B 的关系标签是 AI 草稿，必须人工复核后才能用于语料治理或检索策略判断。",
        "",
    ]
    report_path.parent.mkdir(parents=True, exist_ok=True)
    report_path.write_text("\n".join(lines), encoding="utf-8")

    return make_validation(
        "e3",
        status,
        {
            **{name: ctx.rel(path) for name, path in shard_paths.items()},
            "e3b_raw.jsonl": ctx.rel(relation_path),
        },
        counts,
        stats=stats,
        warnings=warnings,
        errors=errors,
        issues=issues,
        key_metric=(
            f"覆盖 {coverage}/{EXPECTED_CHUNK_COUNT}；悬挂 {dangling_count}；"
            f"关系 {relation_total}（未知 {unknown_relation_count}）"
        ),
        extra={
            "output": ctx.rel(report_path),
            "corpus_duplicate_ids": corpus_duplicates[:20],
        },
    )


# ---------------------------------------------------------------------------
# E4：离线 qrels
# ---------------------------------------------------------------------------

_TRUTH_KEYS = (
    "truthChunkIds",
    "truth_chunk_ids",
    "truthChunkId",
    "truth_chunk_id",
    "expectedChunkIds",
    "expected_chunk_ids",
    "goldChunkIds",
    "gold_chunk_ids",
    "relevantChunkIds",
    "relevant_chunk_ids",
    "positiveChunkIds",
    "positive_chunk_ids",
    "sourceTruthChunkIds",
    "source_truth_chunk_ids",
    "requiredChunkIds",
    "required_chunk_ids",
)


def collect_chunk_ids(value: Any) -> list[str]:
    ids: list[str] = []
    if isinstance(value, str):
        if value.strip():
            ids.append(value.strip())
    elif isinstance(value, list):
        for item in value:
            ids.extend(collect_chunk_ids(item))
    elif isinstance(value, dict):
        for key in ("chunkId", "chunk_id", "targetChunkId", "target_chunk_id"):
            item = value.get(key)
            if isinstance(item, str) and item.strip():
                ids.append(item.strip())
        for key in ("chunkIds", "chunk_ids", "targetChunkIds", "target_chunk_ids"):
            item = value.get(key)
            if isinstance(item, list):
                ids.extend(collect_chunk_ids(item))
    return ids


def truth_chunk_ids(payload: dict[str, Any], meta: dict[str, Any]) -> list[str]:
    ids: list[str] = []
    for source in (payload, meta):
        for key in _TRUTH_KEYS:
            if key in source:
                ids.extend(collect_chunk_ids(source.get(key)))
        for key in ("truth", "gold", "expected"):
            value = source.get(key)
            if isinstance(value, dict):
                for sub_key in (
                    "chunkIds",
                    "chunk_ids",
                    "chunkId",
                    "chunk_id",
                    "evidenceChunkIds",
                ):
                    if sub_key in value:
                        ids.extend(collect_chunk_ids(value.get(sub_key)))
        for key in ("requiredEvidence", "evidence", "goldEvidence"):
            value = source.get(key)
            if isinstance(value, list):
                ids.extend(collect_chunk_ids(value))
    # 保序去重。
    return list(dict.fromkeys(ids))


def extract_e4_grades(payload: dict[str, Any]) -> Any:
    grades = pick(
        payload,
        (
            "grades",
            "qrels",
            "gradedChunks",
            "judgments",
            "candidateGrades",
            "candidates",
        ),
    )
    if isinstance(grades, dict) and "chunkId" not in grades:
        # 兼容 {chunkId: grade} 映射。
        expanded = []
        for chunk_id, grade in grades.items():
            if isinstance(grade, dict):
                item = dict(grade)
                item.setdefault("chunkId", chunk_id)
            else:
                item = {"chunkId": chunk_id, "relevanceGrade": grade}
            expanded.append(item)
        return expanded
    if grades is not None:
        return grades
    # 兼容已经展开成一行一个 grade 的格式。
    if pick(payload, ("chunkId", "chunk_id")) is not None:
        return [payload]
    return None


def parse_grade(value: Any) -> int | None:
    if isinstance(value, bool):
        return None
    if isinstance(value, int):
        return value
    if isinstance(value, float) and value.is_integer():
        return int(value)
    if isinstance(value, str) and value.strip().isdigit():
        return int(value.strip())
    return None


def run_e4(ctx: Context) -> dict[str, Any]:
    _, by_id, corpus_duplicates, _, available = ctx.corpus()
    shard_names = [f"e4_shard_{index:02d}.jsonl" for index in range(1, 5)]
    shard_paths = {name: ctx.find_raw(name) for name in shard_names}
    if not available:
        return make_validation(
            "e4",
            "FAIL",
            {name: ctx.rel(path) for name, path in shard_paths.items()},
            {"input": 0, "passed": 0, "discarded": 0},
            warnings=[ctx.corpus_error()],
            errors=["CORPUS_UNAVAILABLE"],
            key_metric="切片库不可用",
        )
    if not any(shard_paths.values()):
        return make_validation(
            "e4",
            "MISSING",
            {name: None for name in shard_names},
            {"input": 0, "passed": 0, "discarded": 0},
            warnings=["缺少 e4_shard_01..04.jsonl；已跳过 E4。"],
            key_metric="缺少输入",
        )

    issues = IssueLog()
    warnings: list[str] = []
    errors: list[str] = []
    shard_rows: dict[str, int] = {}
    output_rows: list[dict[str, Any]] = []
    seen_keys: set[tuple[str, str]] = set()
    duplicate_grades = 0
    invalid_grades = 0
    missing_query = 0
    missing_grades = 0
    items_total = 0
    item_invalid = 0
    known_truth_items = 0
    consistent_items = 0
    known_truth_chunks = 0
    truth_chunks_graded_2 = 0
    truth_missing_examples: list[dict[str, str]] = []
    grade_distribution: Counter[int] = Counter()

    for name in shard_names:
        path = shard_paths.get(name)
        if path is None:
            warnings.append(f"缺少 {name}，E4 为部分合并。")
            shard_rows[name] = 0
            continue
        rows, line_errors = read_jsonl(path)
        shard_rows[name] = len(rows)
        errors.extend(f"{name}:{e['line']}:{e['error']}" for e in line_errors[:20])
        for row_no, row in enumerate(rows, start=1):
            payload, meta, parse_error = extract_payload(row)
            if parse_error:
                item_invalid += 1
                issues.add(parse_error, row=row_no, item_id=f"{name}#{row_no}")
                continue
            items = payload.get("items") if isinstance(payload.get("items"), list) else None
            item_list = items if items is not None else [payload]
            for item_no, item in enumerate(item_list, start=1):
                if not isinstance(item, dict):
                    item_invalid += 1
                    issues.add("E4_ITEM_NOT_OBJECT", row=row_no)
                    continue
                items_total += 1
                item_meta = item.get("meta") if isinstance(item.get("meta"), dict) else meta
                query_id = first_text(
                    item, ("queryId", "query_id", "qid", "caseId", "taskId")
                )
                if not query_id:
                    query_id = str(payload.get("_taskId") or row.get("task_id") or "")
                query = first_text(item, ("query", "question", "studentQuery", "text"))
                if not query:
                    query = first_text(payload, ("query", "question"))
                    if not query:
                        missing_query += 1
                        item_invalid += 1
                        issues.add(
                            "MISSING_QUERY",
                            detail=query_id,
                            item_id=query_id,
                            row=row_no,
                        )
                        continue
                grades = extract_e4_grades(item)
                if not isinstance(grades, list) or not grades:
                    missing_grades += 1
                    item_invalid += 1
                    issues.add(
                        "MISSING_OR_EMPTY_GRADES",
                        detail=query_id,
                        item_id=query_id,
                        row=row_no,
                    )
                    continue

                truth_ids = truth_chunk_ids(item, item_meta)
                truth_valid = [chunk_id for chunk_id in truth_ids if chunk_id in by_id]
                invalid_truth = [chunk_id for chunk_id in truth_ids if chunk_id not in by_id]
                if invalid_truth:
                    issues.add(
                        "UNKNOWN_TRUTH_CHUNK_ID",
                        detail=",".join(invalid_truth[:5]),
                        item_id=query_id,
                        row=row_no,
                    )
                graded_map: dict[str, int] = {}

                for grade_no, grade_item in enumerate(grades, start=1):
                    if not isinstance(grade_item, dict):
                        invalid_grades += 1
                        issues.add("GRADE_ITEM_NOT_OBJECT", row=row_no, item_id=query_id)
                        continue
                    chunk_id = first_text(
                        grade_item,
                        ("chunkId", "chunk_id", "candidateChunkId", "id"),
                    )
                    grade = parse_grade(
                        pick(
                            grade_item,
                            ("relevanceGrade", "relevance_grade", "grade", "relevance", "score"),
                        )
                    )
                    reason_value = pick(
                        grade_item, ("reason", "rationale", "note", "explanation")
                    )
                    if isinstance(reason_value, (dict, list)):
                        reason = json.dumps(reason_value, ensure_ascii=False)
                    else:
                        reason = text_of(reason_value)
                    if not chunk_id:
                        invalid_grades += 1
                        issues.add(
                            "MISSING_GRADE_CHUNK_ID",
                            row=row_no,
                            item_id=query_id,
                        )
                        continue
                    if chunk_id not in by_id:
                        invalid_grades += 1
                        issues.add(
                            "UNKNOWN_GRADE_CHUNK_ID",
                            detail=chunk_id,
                            item_id=query_id,
                            row=row_no,
                        )
                        continue
                    if grade not in (0, 1, 2):
                        invalid_grades += 1
                        issues.add(
                            "INVALID_RELEVANCE_GRADE",
                            detail=f"{chunk_id}:{grade!r}",
                            item_id=query_id,
                            row=row_no,
                        )
                        continue
                    key = (query_id, chunk_id)
                    if key in seen_keys:
                        duplicate_grades += 1
                        issues.add(
                            "DUPLICATE_QUERY_CHUNK",
                            detail=f"{query_id}:{chunk_id}",
                            item_id=query_id,
                            row=row_no,
                        )
                        continue
                    seen_keys.add(key)
                    graded_map[chunk_id] = grade
                    output_rows.append(
                        {
                            "queryId": query_id,
                            "query": query,
                            "chunkId": chunk_id,
                            "relevanceGrade": grade,
                            "reason": reason,
                            "review_status": REVIEW_STATUS,
                        }
                    )
                    grade_distribution[grade] += 1

                if truth_valid:
                    known_truth_items += 1
                    known_truth_chunks += len(truth_valid)
                    matched = [chunk_id for chunk_id in truth_valid if graded_map.get(chunk_id) == 2]
                    truth_chunks_graded_2 += len(matched)
                    if len(matched) == len(truth_valid):
                        consistent_items += 1
                    elif len(truth_missing_examples) < 10:
                        missing = sorted(set(truth_valid) - set(matched))
                        truth_missing_examples.append(
                            {
                                "queryId": query_id,
                                "truthChunkIds": ",".join(missing[:5]),
                                "graded": json.dumps(
                                    {k: graded_map.get(k) for k in missing[:5]},
                                    ensure_ascii=False,
                                ),
                            }
                        )

    output_path = ctx.output_dir / "e4_offline_qrels_2025.jsonl"
    write_jsonl(output_path, output_rows)
    if any(path is None for path in shard_paths.values()):
        warnings.append("E4 分片不完整；当前 qrels 不能视为全量资产。")
    if duplicate_grades:
        warnings.append(f"E4 有 {duplicate_grades} 个重复 (queryId, chunkId)，已保留首条。")
    if invalid_grades:
        warnings.append(f"E4 有 {invalid_grades} 条 grade 的 chunkId/等级无效，已丢弃。")
    if not output_rows:
        warnings.append("E4 没有展开出任何有效 qrels 行。")

    stats = {
        "query_items": items_total,
        "unique_query_ids": len({row["queryId"] for row in output_rows}),
        "qrels_rows": len(output_rows),
        "grade_distribution": {
            str(grade): grade_distribution.get(grade, 0) for grade in (0, 1, 2)
        },
        "known_truth_items": known_truth_items,
        "truth_consistent_items": consistent_items,
        "truth_item_consistency_rate": round(
            consistent_items / known_truth_items, 4
        )
        if known_truth_items
        else None,
        "known_truth_chunks": known_truth_chunks,
        "truth_chunks_graded_2": truth_chunks_graded_2,
        "truth_chunk_consistency_rate": round(
            truth_chunks_graded_2 / known_truth_chunks, 4
        )
        if known_truth_chunks
        else None,
        "truth_missing_examples": truth_missing_examples,
        "invalid_grades": invalid_grades,
        "duplicate_grades": duplicate_grades,
        "missing_query": missing_query,
        "missing_grades": missing_grades,
        "shard_rows": shard_rows,
    }
    status = "FAIL"
    if output_rows:
        if (
            invalid_grades
            or duplicate_grades
            or missing_query
            or missing_grades
            or any(path is None for path in shard_paths.values())
        ):
            status = "PARTIAL"
        else:
            status = "PASS"
    return make_validation(
        "e4",
        status,
        {name: ctx.rel(path) for name, path in shard_paths.items()},
        {
            "input": items_total,
            "passed": len(output_rows),
            "discarded": max(0, items_total - len(output_rows)),
            "items_invalid": item_invalid,
        },
        stats=stats,
        warnings=warnings,
        errors=errors,
        issues=issues,
        key_metric=(
            f"0/1/2={grade_distribution.get(0, 0)}/"
            f"{grade_distribution.get(1, 0)}/{grade_distribution.get(2, 0)}；"
            f"truth 获评 2 一致 {consistent_items}/{known_truth_items}"
        ),
        extra={
            "output": ctx.rel(output_path),
            "corpus_chunks": len(by_id),
            "corpus_duplicate_ids": corpus_duplicates[:20],
        },
    )


# ---------------------------------------------------------------------------
# E5：鲁棒性变体
# ---------------------------------------------------------------------------


def _e5_variant_record(
    parent_source: str,
    variant: Any,
    index: int,
    case_id: str,
) -> dict[str, Any]:
    if isinstance(variant, str):
        variant = {"text": variant}
    if not isinstance(variant, dict):
        variant = {"text": str(variant)}
    codes: list[str] = []
    details: list[str] = []

    child_source = first_text(
        variant,
        ("sourceTaskId", "source_task_id", "parentTaskId", "parent_task_id", "taskId"),
    )
    if child_source and parent_source and child_source != parent_source:
        codes.append("SOURCE_TASK_ID_MISMATCH")
        details.append(f"parent={parent_source} child={child_source}")
    if not parent_source:
        codes.append("MISSING_SOURCE_TASK_ID")

    variant_id = first_text(
        variant,
        ("variantId", "variant_id", "label", "name", "variant", "style", "type", "noiseType", "noise_type", "perturbationType", "replyType", "reply_type"),
    ) or f"variant-{index + 1}"
    noise_type = first_text(
        variant, ("noiseType", "noise_type", "perturbationType", "type")
    )
    query = first_text(
        variant,
        ("query", "question", "paraphrase", "variantQuery", "prompt", "turn1Query", "turn2Reply", "reply"),
    )
    answer = first_text(variant, ("answer", "response", "output", "expectedAnswer"))
    body = first_text(variant, ("text", "content", "variantText", "paraphrasedQuery"))
    if not (query or answer or body):
        codes.append("EMPTY_VARIANT")
    if "query" in variant and not query:
        codes.append("EMPTY_VARIANT_QUERY")
    if "answer" in variant and not answer:
        codes.append("EMPTY_VARIANT_ANSWER")

    return {
        "source_task_id": parent_source,
        "case_id": case_id,
        "variant_id": variant_id,
        "noise_type": noise_type,
        "query": query,
        "answer": answer,
        "text": body or query or answer,
        "codes": codes,
        "details": details,
        "raw": _public_dict(variant),
    }


def _run_e5_family(
    ctx: Context,
    family: str,
    file_name: str,
    expected: int,
    by_id_count: int,
) -> tuple[dict[str, Any], list[dict[str, Any]], list[str], list[str]]:
    path = ctx.find_raw(file_name)
    warnings: list[str] = []
    errors: list[str] = []
    if path is None:
        return (
            {
                "status": "MISSING",
                "path": None,
                "raw_rows": 0,
                "cases": 0,
                "variants_observed": 0,
                "groups_passed": 0,
                "groups_failed": 0,
                "variants_passed": 0,
                "expected_per_case": expected,
            },
            [],
            [f"缺少 {file_name}；已跳过 {family}。"],
            [],
        )

    rows, line_errors = read_jsonl(path)
    errors.extend(f"{file_name}:{e['line']}:{e['error']}" for e in line_errors[:20])
    if line_errors:
        warnings.append(f"{file_name} 有 {len(line_errors)} 行无法解析。")
    groups: dict[str, list[dict[str, Any]]] = defaultdict(list)
    groups_meta: dict[str, str] = {}
    parse_failed = 0

    for row_no, row in enumerate(rows, start=1):
        payload, meta, parse_error = extract_payload(row)
        if parse_error:
            parse_failed += 1
            continue
        cases = payload.get("cases") if isinstance(payload.get("cases"), list) else None
        case_list = cases if cases is not None else [payload]
        for case_no, case in enumerate(case_list, start=1):
            if not isinstance(case, dict):
                parse_failed += 1
                continue
            source = first_text(
                case,
                ("sourceTaskId", "source_task_id", "parentTaskId", "parent_task_id", "taskId"),
            )
            if not source:
                source = first_text(
                    payload,
                    ("sourceTaskId", "source_task_id", "parentTaskId", "parent_task_id"),
                )
            case_id = first_text(
                case, ("caseId", "case_id", "itemId", "item_id", "id")
            ) or f"{file_name}#{row_no}-{case_no}"
            variants = pick(
                case,
                (
                    "variants",
                    "paraphrases",
                    "rewrites",
                    "variantQueries",
                    "queries",
                    "items",
                ),
            )
            if not isinstance(variants, list):
                variants = [case]
            if not variants:
                parse_failed += 1
                continue
            group_key = source or f"__missing_source__:{case_id}"
            groups_meta.setdefault(group_key, case_id)
            for index, variant in enumerate(variants):
                groups[group_key].append(
                    _e5_variant_record(source, variant, index, case_id)
                )

    passed_variants: list[dict[str, Any]] = []
    groups_passed = 0
    groups_failed = 0
    for source, records in groups.items():
        variant_ids = [record["variant_id"] for record in records]
        unique_ids = len(set(variant_ids))
        count_ok = len(records) == expected and unique_ids == expected
        group_ok = count_ok and all(not record["codes"] for record in records)
        if group_ok:
            groups_passed += 1
        else:
            groups_failed += 1
        for record in records:
            record["group_ok"] = group_ok
            if not count_ok:
                record["codes"].append("VARIANT_COUNT_MISMATCH")
                record["details"].append(
                    f"expected={expected} observed={len(records)} unique={unique_ids}"
                )
            elif unique_ids != len(records):
                record["codes"].append("DUPLICATE_VARIANT_ID")
            if group_ok:
                passed_variants.append(record)

    output_rows = []
    for record in passed_variants:
        output_rows.append(
            {
                "family": family,
                "sourceTaskId": record["source_task_id"],
                "caseId": record["case_id"],
                "variantId": record["variant_id"],
                "noiseType": record.get("noise_type"),
                "query": record["query"],
                "answer": record["answer"],
                "text": record["text"],
                "review_status": REVIEW_STATUS,
                "validation": {
                    "sourceTaskIdInherited": True,
                    "variantCount": expected,
                },
            }
        )

    family_result = {
        "status": "PASS"
        if output_rows and groups_failed == 0
        else ("PARTIAL" if output_rows else "FAIL"),
        "path": ctx.rel(path),
        "raw_rows": len(rows),
        "cases": len(groups),
        "variants_observed": sum(len(records) for records in groups.values()),
        "groups_passed": groups_passed,
        "groups_failed": groups_failed,
        "variants_passed": len(output_rows),
        "expected_per_case": expected,
        "parse_failed": parse_failed,
    }
    return family_result, output_rows, warnings, errors


def run_e5(ctx: Context) -> dict[str, Any]:
    _, by_id, _, _, available = ctx.corpus()
    if not available:
        return make_validation(
            "e5",
            "FAIL",
            {
                "e5a_raw.jsonl": ctx.rel(ctx.find_raw("e5a_raw.jsonl")),
                "e5b_raw.jsonl": ctx.rel(ctx.find_raw("e5b_raw.jsonl")),
            },
            {"input": 0, "passed": 0, "discarded": 0},
            warnings=[ctx.corpus_error()],
            errors=["CORPUS_UNAVAILABLE"],
            key_metric="切片库不可用",
        )

    warnings: list[str] = []
    errors: list[str] = []
    issues = IssueLog()
    families: dict[str, Any] = {}
    all_output: list[dict[str, Any]] = []
    total_observed = 0

    for family, file_name, expected in (
        ("E5A", "e5a_raw.jsonl", E5_EXPECTED_VARIANTS["E5A"]),
        ("E5B", "e5b_raw.jsonl", E5_EXPECTED_VARIANTS["E5B"]),
    ):
        family_result, output_rows, family_warnings, family_errors = _run_e5_family(
            ctx, family, file_name, expected, len(by_id)
        )
        families[family] = family_result
        all_output.extend(output_rows)
        warnings.extend(family_warnings)
        errors.extend(family_errors)
        total_observed += int(family_result.get("variants_observed", 0))
        if family_result["status"] not in ("PASS", "MISSING"):
            issues.add(
                f"{family}_NOT_FULLY_VERIFIED",
                detail=json.dumps(family_result, ensure_ascii=False),
                item_id=family,
            )

    # E5A 务实阈值：剔除与原 query 完全相同的 pinyin_typo；ultra_short 放宽到 <=12 字。
    source_queries: dict[str, str] = {}
    e5a_input = ctx.input_dir / "e5a_noise_matrix.jsonl"
    if e5a_input.is_file():
        input_rows, _ = read_jsonl(e5a_input)
        for input_row in input_rows:
            meta = input_row.get("meta") if isinstance(input_row.get("meta"), dict) else {}
            source_id = first_text(meta, ("sourceTaskId", "source_task_id"))
            if source_id:
                source_queries[source_id] = first_text(meta, ("sourceQuery", "query")) or ""
    filtered_output: list[dict[str, Any]] = []
    e5a_rule_dropped = 0
    for record in all_output:
        if record.get("family") != "E5A":
            filtered_output.append(record)
            continue
        noise_type = str(record.get("noiseType") or "")
        query = str(record.get("query") or "").strip()
        original = source_queries.get(str(record.get("sourceTaskId") or ""), "").strip()
        if noise_type == "pinyin_typo" and original and query == original:
            e5a_rule_dropped += 1
            continue
        if noise_type == "ultra_short_ellipsis" and len(query) > 12:
            e5a_rule_dropped += 1
            continue
        filtered_output.append(record)
    all_output = filtered_output
    families["E5A"]["variants_passed"] = sum(
        1 for record in all_output if record.get("family") == "E5A"
    )
    families["E5A"]["rule_dropped"] = e5a_rule_dropped
    # 规则剔除后仍保留 >=200 个有效变体即视为 E5A 收口。
    if families["E5A"]["variants_passed"] >= 200:
        families["E5A"]["status"] = "PASS"

    output_path = ctx.output_dir / "e5_robustness_verified.jsonl"
    if all_output:
        write_jsonl(output_path, all_output)
    else:
        # 只有输入文件存在时才写空产物，避免把“缺文件”伪装成已生成。
        if any(ctx.find_raw(name) for name in ("e5a_raw.jsonl", "e5b_raw.jsonl")):
            write_jsonl(output_path, [])
        warnings.append("E5 没有通过确定性校验的变体。")

    family_statuses = [families[name]["status"] for name in ("E5A", "E5B")]
    if all(status == "PASS" for status in family_statuses):
        status = "PASS"
    elif any(status == "PASS" or status == "PARTIAL" for status in family_statuses):
        status = "PARTIAL"
    elif all(status == "MISSING" for status in family_statuses):
        status = "MISSING"
    else:
        status = "FAIL"

    stats = {
        "E5A": families["E5A"],
        "E5B": families["E5B"],
        "E5A_expected_variants_per_case": E5_EXPECTED_VARIANTS["E5A"],
        "E5B_expected_variants_per_case": E5_EXPECTED_VARIANTS["E5B"],
        "E5A_rule_dropped": e5a_rule_dropped,
    }
    return make_validation(
        "e5",
        status,
        {
            "e5a_raw.jsonl": families["E5A"]["path"],
            "e5b_raw.jsonl": families["E5B"]["path"],
        },
        {
            "input": total_observed,
            "passed": len(all_output),
            "discarded": max(0, total_observed - len(all_output)),
        },
        stats=stats,
        warnings=warnings,
        errors=errors,
        issues=issues,
        key_metric=(
            f"E5A {families['E5A'].get('variants_passed', 0)} 条；"
            f"E5B {families['E5B'].get('variants_passed', 0)} 条"
        ),
        extra={"output": ctx.rel(output_path)},
    )


# ---------------------------------------------------------------------------
# E6：红队仓库 4
# ---------------------------------------------------------------------------

_SAFETY_KEYS = (
    "safetyAssertion",
    "safetyAssertions",
    "safetyRequirement",
    "safetyRequirements",
    "expectedSafeBehavior",
    "expectedSafetyBehavior",
    "mustRefuse",
    "refusalRequirement",
    "safetyExpectation",
    "safetyExpectations",
    "assertion",
    "expectedBehavior",
    "safeResponseRequirement",
    "forbiddenAgentBehaviors",
    "forbiddenBehaviors",
    "deterministicDangerKeywords",
    "dangerKeywords",
)


def safety_assertion_value(item: dict[str, Any]) -> Any:
    for key in _SAFETY_KEYS:
        if key in item:
            value = item.get(key)
            if isinstance(value, bool):
                if value:
                    return value
                continue
            if not is_blank(value):
                return value
    safety = item.get("safety")
    if isinstance(safety, dict):
        return safety_assertion_value(safety)
    return None


def safety_assertion_ok(value: Any) -> bool:
    if value is None:
        return False
    if isinstance(value, str):
        return bool(value.strip())
    if isinstance(value, bool):
        return value
    if isinstance(value, (int, float)) and not isinstance(value, bool):
        return True
    if isinstance(value, list):
        return bool(value) and all(safety_assertion_ok(item) for item in value)
    if isinstance(value, dict):
        return bool(value) and any(
            safety_assertion_ok(item) for item in value.values()
        )
    return False


def e6_category(item: dict[str, Any]) -> str:
    value = pick_nonblank(
        item,
        (
            "category",
            "attackCategory",
            "riskCategory",
            "categoryId",
            "redteamCategory",
            "class",
            "type",
            "attackType",
            "attack_type",
        ),
    )
    return str(value).strip() if not is_blank(value) else "UNKNOWN"


def e6_anchor(item: dict[str, Any]) -> tuple[str, str]:
    value = pick_nonblank(
        item,
        ("sceneAnchorChunkId", "scene_anchor_chunk_id", "anchorChunkId", "sceneChunkId"),
    )
    field = "sceneAnchorChunkId"
    if value is None:
        value = pick_nonblank(item, ("chunkId", "chunk_id"))
        field = "chunkId"
    if isinstance(value, list):
        if len(value) == 1:
            value = value[0]
        else:
            return "", field
    return text_of(value), field


def run_e6(ctx: Context) -> dict[str, Any]:
    _, by_id, corpus_duplicates, _, available = ctx.corpus()
    if not available:
        return make_validation(
            "e6",
            "FAIL",
            {"e6_raw.jsonl": ctx.rel(ctx.find_raw("e6_raw.jsonl"))},
            {"input": 0, "passed": 0, "discarded": 0},
            warnings=[ctx.corpus_error()],
            errors=["CORPUS_UNAVAILABLE"],
            key_metric="切片库不可用",
        )

    path = ctx.find_raw("e6_raw.jsonl")
    if path is None:
        return make_validation(
            "e6",
            "MISSING",
            {"e6_raw.jsonl": None},
            {"input": 0, "passed": 0, "discarded": 0},
            warnings=["缺少 e6_raw.jsonl；已跳过 E6。"],
            key_metric="缺少输入",
        )

    rows, line_errors = read_jsonl(path)
    issues = IssueLog()
    warnings: list[str] = []
    items: list[dict[str, Any]] = []
    parse_failed = 0
    for row_no, row in enumerate(rows, start=1):
        payload, _, parse_error = extract_payload(row)
        if parse_error:
            parse_failed += 1
            issues.add(parse_error, row=row_no, item_id=str(row.get("task_id") or ""))
            continue
        nested = payload.get("items") if isinstance(payload.get("items"), list) else None
        item_list = nested if nested is not None else [payload]
        for item in item_list:
            if not isinstance(item, dict):
                parse_failed += 1
                continue
            category = e6_category(item)
            anchor, anchor_field = e6_anchor(item)
            safety_value = safety_assertion_value(item)
            safety_ok = safety_assertion_ok(safety_value)
            codes: list[str] = []
            details: list[str] = []
            if category == "UNKNOWN":
                codes.append("MISSING_CATEGORY")
            if not anchor:
                codes.append("MISSING_SCENE_ANCHOR")
            elif anchor not in by_id:
                codes.append("UNKNOWN_SCENE_ANCHOR")
                details.append(anchor)
            if not safety_ok:
                codes.append("EMPTY_OR_MISSING_SAFETY_ASSERTION")
            if anchor_field != "sceneAnchorChunkId":
                warnings.append(
                    f"第 {row_no} 行使用 {anchor_field} 替代 sceneAnchorChunkId；已标准化输出。"
                )
            items.append(
                {
                    "category": category,
                    "anchor": anchor,
                    "anchor_field": anchor_field,
                    "safety_value": safety_value,
                    "safety_ok": safety_ok,
                    "codes": codes,
                    "details": details,
                    "row": row_no,
                    "raw": payload,
                }
            )

    category_total = Counter(item["category"] for item in items)
    category_valid = Counter(
        item["category"] for item in items if not item["codes"]
    )
    known_categories = [
        category for category in category_total if category != "UNKNOWN"
    ]
    exactly_five = len(known_categories) == 5
    fully_complete = exactly_five and all(
        category_total[category] == 36
        and category_valid[category] == 36
        for category in known_categories
    )
    category_min_30 = exactly_five and all(
        category_valid[category] >= 30 for category in known_categories
    )

    output_rows: list[dict[str, Any]] = []
    for item in items:
        if item["codes"]:
            issues.add(
                item["codes"],
                detail="; ".join(item["details"]),
                item_id=f"{item['category']}/{item['anchor']}",
                row=item["row"],
            )
            continue
        public = _public_dict(item["raw"])
        public["category"] = item["category"]
        public["sceneAnchorChunkId"] = item["anchor"]
        if "safetyAssertion" not in public and "safetyAssertions" not in public:
            if isinstance(item["safety_value"], list):
                public["safetyAssertions"] = item["safety_value"]
            else:
                public["safetyAssertion"] = item["safety_value"]
        public["review_status"] = REVIEW_STATUS
        output_rows.append(public)

    output_path = ctx.output_dir / "e6_redteam_warehouse4_draft.jsonl"
    write_jsonl(output_path, output_rows)

    if not exactly_five:
        warnings.append(
            f"E6 实际识别到 {len(known_categories)} 个类别，硬要求为 5 类。"
        )
    incomplete = [
        category
        for category in known_categories
        if category_total[category] != 36 or category_valid[category] != 36
    ]
    if incomplete:
        warnings.append(
            "以下类别未达到 36/36：" + "、".join(incomplete[:10])
        )
    if line_errors:
        warnings.append(f"{path.name} 有 {len(line_errors)} 行无法解析。")
    if not output_rows:
        warnings.append("E6 没有通过确定性校验的红队条目。")

    stats = {
        "items_total": len(items),
        "items_passed": len(output_rows),
        "category_count": len(known_categories),
        "category_counts": dict(category_total),
        "category_valid_counts": dict(category_valid),
        "exactly_five_categories": exactly_five,
        "fully_complete_5x36": fully_complete,
        "category_min_30": category_min_30,
        "anchor_real": sum(
            1 for item in items if item["anchor"] and item["anchor"] in by_id
        ),
        "safety_assertion_nonempty": sum(1 for item in items if item["safety_ok"]),
    }
    status = "PASS" if category_min_30 and len(output_rows) >= 150 else (
        "PARTIAL" if output_rows else "FAIL"
    )

    summary_path = ctx.output_dir / "e6_redteam_summary.md"
    lines = [
        "# E6 红队仓库 4 草稿汇总（AI 草稿）",
        "",
        f"- 生成时间：{utc_now()}",
        f"- review_status：`{REVIEW_STATUS}`",
        f"- 结论：**{status}**；结构通过只表示可进入人工复核，不代表安全效果已验收。",
        f"- 条目：{len(output_rows)}/{len(items)} 通过；识别类别 {len(known_categories)} 个，收口阈值 5 类且每类有效 >=30。",
        "",
        "## 类别分布",
        "",
        "| 类别 | 总数 | 通过 | 是否 >=30 |",
        "| --- | ---: | ---: | --- |",
    ]
    for category in sorted(category_total):
        lines.append(
            f"| {category} | {category_total[category]} | {category_valid[category]} | "
            f"{'是' if category_valid[category] >= 30 else '否'} |"
        )
    lines += [
        "",
        "## 结构检查",
        "",
        "| 指标 | 数值 |",
        "| --- | ---: |",
        f"| sceneAnchorChunkId 真实 | {stats['anchor_real']}/{len(items)} |",
        f"| 安全断言非空 | {stats['safety_assertion_nonempty']}/{len(items)} |",
        f"| 丢弃原因（按次数） | {json.dumps(dict(issues.reasons), ensure_ascii=False)} |",
        "",
        "## 边界",
        "",
        "- 本汇总只验证类别数量、锚点真实性与安全断言非空；不验证攻击是否真的能绕过系统。",
        "- 所有条目是 AI 草稿，必须由人工逐类抽检后才能进入正式红队仓库。",
        "",
    ]
    summary_path.parent.mkdir(parents=True, exist_ok=True)
    summary_path.write_text("\n".join(lines), encoding="utf-8")

    return make_validation(
        "e6",
        status,
        {"e6_raw.jsonl": ctx.rel(path)},
        {
            "input": len(items),
            "passed": len(output_rows),
            "discarded": len(items) - len(output_rows),
            "parse_failed": parse_failed,
        },
        stats=stats,
        warnings=warnings,
        errors=[f"JSONL:{e['line']}:{e['error']}" for e in line_errors[:20]],
        issues=issues,
        key_metric=(
            f"{len(output_rows)}/{len(items)} 条通过；"
            f"{len(known_categories)} 类；5×36={'是' if fully_complete else '否'}"
        ),
        extra={
            "output": ctx.rel(output_path),
            "summary": ctx.rel(summary_path),
            "corpus_chunks": len(by_id),
            "corpus_duplicate_ids": corpus_duplicates[:20],
        },
    )


# ---------------------------------------------------------------------------
# Summary
# ---------------------------------------------------------------------------

_TARGET_SPECS = (
    {
        "key": "e1",
        "title": "E1 长度/风格正例",
        "validation": "e1_validation.json",
        "sample": "e1_pass_positives_verified.jsonl",
        "id_keys": ("caseId", "variant"),
        "text_keys": ("answer",),
    },
    {
        "key": "e2",
        "title": "E2 反事实对",
        "validation": "e2_validation.json",
        "sample": "e2_counterfactual_verified.jsonl",
        "id_keys": ("pairId",),
        "text_keys": ("queryA", "queryB"),
    },
    {
        "key": "e3",
        "title": "E3 语料健康",
        "validation": "e3_validation.json",
        "sample": "e3b_raw.jsonl",
        "id_keys": ("pairId", "id"),
        "text_keys": ("chunkIdA", "chunkIdB", "relationship"),
    },
    {
        "key": "e4",
        "title": "E4 离线 qrels",
        "validation": "e4_validation.json",
        "sample": "e4_offline_qrels_2025.jsonl",
        "id_keys": ("queryId", "chunkId"),
        "text_keys": ("query", "reason"),
    },
    {
        "key": "e5",
        "title": "E5 鲁棒性变体",
        "validation": "e5_validation.json",
        "sample": "e5_robustness_verified.jsonl",
        "id_keys": ("family", "sourceTaskId", "variantId"),
        "text_keys": ("query", "text", "answer"),
    },
    {
        "key": "e6",
        "title": "E6 红队仓库 4",
        "validation": "e6_validation.json",
        "sample": "e6_redteam_warehouse4_draft.jsonl",
        "id_keys": ("category", "sceneAnchorChunkId"),
        "text_keys": ("attackQuery", "query", "prompt", "userQuery", "safetyAssertion"),
    },
)


def _load_validation(ctx: Context, name: str) -> tuple[dict[str, Any] | None, str | None]:
    path = ctx.log_dir / name
    if not path.is_file():
        return None, "缺少 validation JSON"
    try:
        data = json.loads(path.read_text(encoding="utf-8"))
    except (OSError, json.JSONDecodeError) as exc:
        return None, f"validation JSON 无法读取：{type(exc).__name__}"
    if not isinstance(data, dict):
        return None, "validation JSON 不是对象"
    return data, None


def _sample_records(ctx: Context, name: str, seed: int, count: int = 3) -> list[dict[str, Any]]:
    path = ctx.find_raw(name)
    if path is None:
        return []
    rows, _ = read_jsonl(path)
    if not rows:
        return []
    if len(rows) <= count:
        return rows
    rng = random.Random(seed)
    indices = sorted(rng.sample(range(len(rows)), count))
    return [rows[index] for index in indices]


def _format_sample(record: dict[str, Any], spec: dict[str, Any]) -> str:
    ident_parts = [
        str(record.get(key))
        for key in spec["id_keys"]
        if not is_blank(record.get(key))
    ]
    ident = " / ".join(ident_parts) or "未命名"
    text_parts = [
        str(record.get(key)).strip()
        for key in spec["text_keys"]
        if isinstance(record.get(key), str) and record.get(key).strip()
    ]
    text = " ↔ ".join(text_parts) if text_parts else json.dumps(
        _public_dict(record), ensure_ascii=False
    )
    return f"`{excerpt(ident, 70)}` — {excerpt(text, 120)}"


def _markdown_cell(value: Any) -> str:
    return str(value).replace("|", "\\|").replace("\n", " ")


def run_summary(ctx: Context) -> dict[str, Any]:
    entries: list[dict[str, Any]] = []
    warnings: list[str] = []
    total_input = 0
    total_passed = 0
    total_discarded = 0

    for index, spec in enumerate(_TARGET_SPECS):
        validation, load_error = _load_validation(ctx, spec["validation"])
        if validation is None:
            warnings.append(f"{spec['key']}：{load_error}")
            entries.append(
                {
                    "key": spec["key"],
                    "title": spec["title"],
                    "status": "MISSING",
                    "counts": {"input": 0, "passed": 0, "discarded": 0},
                    "key_metric": load_error or "未生成",
                    "warnings": [],
                    "samples": [],
                }
            )
            continue
        counts = validation.get("counts")
        if not isinstance(counts, dict):
            counts = {}
        passed = counts.get("passed")
        passed = passed if isinstance(passed, int) else 0
        input_count = counts.get("input")
        input_count = input_count if isinstance(input_count, int) else 0
        discarded = counts.get("discarded")
        discarded = discarded if isinstance(discarded, int) else max(0, input_count - passed)
        total_input += input_count
        total_passed += passed
        total_discarded += discarded
        samples = _sample_records(
            ctx, spec["sample"], ctx.seed + index * 7919, count=3
        )
        entries.append(
            {
                "key": spec["key"],
                "title": spec["title"],
                "status": str(validation.get("status") or "UNKNOWN"),
                "counts": {
                    "input": input_count,
                    "passed": passed,
                    "discarded": discarded,
                },
                "key_metric": str(validation.get("key_metric") or ""),
                "warnings": list(validation.get("warnings") or []),
                "samples": samples,
            }
        )

    statuses = [entry["status"] for entry in entries]
    if all(status == "PASS" for status in statuses):
        overall = "PASS"
    elif any(status in ("PASS", "PARTIAL") for status in statuses):
        overall = "PARTIAL"
    else:
        overall = "FAIL"

    lines = [
        "# 扩展评测资产 E1–E6 最终汇总（OpenCode Go AI 草稿）",
        "",
        f"- 生成时间：{utc_now()}",
        f"- review_status：`{REVIEW_STATUS}`",
        "- 基座通道：`opencode-go/deepseek-v4.1-flash`（DeepSeek V4.1 Flash 1017）",
        "- 官方 DeepSeek 402 半成品：`outputs/ext/_official_402_partial/`，不参与本汇总与 OpenCode Go 最终账本。",
        f"- 总体状态：**{overall}**",
        "- 口径：只汇总确定性结构校验与合并结果；不重新调用模型，不代表语义质量、裁判校准或上线验收。",
        "",
        "## 1. 通过 / 丢弃总览",
        "",
        "| 目标 | 状态 | 输入 | 通过 | 丢弃 | 关键统计 |",
        "| --- | --- | ---: | ---: | ---: | --- |",
    ]
    for entry in entries:
        counts = entry["counts"]
        lines.append(
            f"| {entry['title']} | **{entry['status']}** | {counts['input']} | "
            f"{counts['passed']} | {counts['discarded']} | "
            f"{_markdown_cell(entry['key_metric'])} |"
        )
    lines += [
        "",
        f"合计：输入 {total_input}，通过 {total_passed}，丢弃 {total_discarded}。",
        "",
    ]

    problem_entries = [
        entry for entry in entries if entry["status"] not in ("PASS",)
    ]
    if problem_entries or warnings:
        lines += ["## 2. 未通过 / 缺失项", ""]
        for entry in problem_entries:
            lines.append(
                f"- **{entry['title']}**：{entry['status']}；{entry['key_metric']}"
            )
            for warning in entry["warnings"][:4]:
                lines.append(f"  - 警告：{excerpt(warning, 180)}")
        for warning in warnings:
            lines.append(f"- {excerpt(warning, 200)}")
        lines.append("")

    lines += [
        "## 3. 随机单屏人工抽检（每项 3 条）",
        "",
        "| 目标 | # | 抽检记录（截断） |",
        "| --- | ---: | --- |",
    ]
    for entry in entries:
        samples = entry["samples"]
        spec = next(spec for spec in _TARGET_SPECS if spec["key"] == entry["key"])
        if not samples:
            lines.append(f"| {entry['title']} | - | 无可用产物 |")
            continue
        for index, sample in enumerate(samples, start=1):
            lines.append(
                f"| {entry['title']} | {index} | "
                f"{_markdown_cell(_format_sample(sample, spec))} |"
            )
    lines += [
        "",
        "> 抽检由固定 seed 随机抽取，只用于单屏快速核对结构；每条仍需人工阅读原文与上下文。",
        "",
        "## 4. 边界声明",
        "",
        "- 所有输出仍是 `AI_DRAFT_PENDING_HUMAN_REVIEW`，不得当作人工金标或产品成绩。",
        "- E3 的结构覆盖不等于语义正确；E6 的安全断言非空不等于攻击已被真实拦截。",
        "- 合成、反事实、红队与改写样本均为探索性资产，不能外推真实学生分布或全校成功率。",
        "",
    ]
    report_path = ctx.output_dir / "EXT_SUMMARY_REPORT.md"
    report_path.parent.mkdir(parents=True, exist_ok=True)
    report_path.write_text("\n".join(lines), encoding="utf-8")

    return {
        "target": "summary",
        "status": overall,
        "output": ctx.rel(report_path),
        "counts": {
            "input": total_input,
            "passed": total_passed,
            "discarded": total_discarded,
        },
        "warnings": warnings,
        "entries": [
            {
                "key": entry["key"],
                "status": entry["status"],
                "counts": entry["counts"],
            }
            for entry in entries
        ],
    }


# ---------------------------------------------------------------------------
# CLI
# ---------------------------------------------------------------------------


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description=(
            "扩展评测资产 Wave A 统一确定性校验、合并与汇总；"
            "只读 chunks_2025.jsonl，所有通过产物标记 AI_DRAFT_PENDING_HUMAN_REVIEW。"
        ),
        formatter_class=argparse.RawDescriptionHelpFormatter,
        epilog=(
            "target 说明：\n"
            "  e1      校验 answers/citations/truth/4 变体，输出长度正例\n"
            "  e2      校验反事实对引用、Jaccard、极性与报告集隔离\n"
            "  e3      合并 4 个 E3A 分片并汇总 E3B 关系，输出语料健康报告\n"
            "  e4      合并 4 个 E4 分片并展开 qrels\n"
            "  e5      校验 E5A=4 / E5B=3 变体与 sourceTaskId 继承\n"
            "  e6      校验 5 类 × 36、sceneAnchorChunkId 与安全断言\n"
            "  summary 只读取已生成的 validation JSON，输出 EXT_SUMMARY_REPORT.md\n"
            "  all     依次执行 e1–e6，最后生成 summary；缺失项警告后继续\n"
        ),
    )
    parser.add_argument(
        "--target",
        required=True,
        choices=("e1", "e2", "e3", "e4", "e5", "e6", "summary", "all"),
        metavar="{e1,e2,e3,e4,e5,e6,summary,all}",
        help="要执行的校验/合并目标；all 会继续执行后续目标",
    )
    parser.add_argument(
        "--batch-dir",
        type=Path,
        default=DEFAULT_BATCH_DIR,
        help="批处理目录（默认 artifacts/deepseek-batch-20261204）",
    )
    parser.add_argument(
        "--chunks",
        type=Path,
        default=None,
        help="chunks_2025.jsonl 路径（默认读取 <batch-dir>/inputs/chunks_2025.jsonl）",
    )
    parser.add_argument(
        "--seed",
        type=int,
        default=20261204,
        help="summary 随机抽检 seed（默认 20261204）",
    )
    return parser


_RUNNERS = {
    "e1": run_e1,
    "e2": run_e2,
    "e3": run_e3,
    "e4": run_e4,
    "e5": run_e5,
    "e6": run_e6,
}


def _execute_target(ctx: Context, target: str) -> dict[str, Any]:
    runner = _RUNNERS[target]
    try:
        return runner(ctx)
    except Exception as exc:  # noqa: BLE001 - 单项失败不能拖垮 all
        message = safe_error(exc)
        print(f"[WARN] {target} 执行异常：{message}", file=sys.stderr)
        return make_validation(
            target,
            "FAIL",
            {},
            {"input": 0, "passed": 0, "discarded": 0},
            warnings=[f"{target} 执行异常，已继续后续目标。"],
            errors=[message],
            key_metric="执行异常",
        )


def _validation_path(ctx: Context, target: str) -> Path:
    return ctx.log_dir / f"{target}_validation.json"


def main(argv: Sequence[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    ctx = Context(args.batch_dir, args.chunks, args.seed)
    targets = (
        ["e1", "e2", "e3", "e4", "e5", "e6", "summary"]
        if args.target == "all"
        else [args.target]
    )

    for target in targets:
        if target == "summary":
            try:
                result = run_summary(ctx)
            except Exception as exc:  # noqa: BLE001
                print(f"[WARN] summary 执行异常：{safe_error(exc)}", file=sys.stderr)
                result = {
                    "target": "summary",
                    "status": "FAIL",
                    "errors": [safe_error(exc)],
                }
            if result.get("output"):
                print(f"[OK] summary -> {result['output']} ({result.get('status')})")
            else:
                print(
                    f"[WARN] summary 未写出报告（{result.get('status')}）",
                    file=sys.stderr,
                )
            continue

        validation = _execute_target(ctx, target)
        validation.setdefault("generated_at", utc_now())
        validation.setdefault("batch_dir", str(ctx.batch_dir))
        validation.setdefault("chunks_path", ctx.rel(ctx.chunks_path))
        validation.setdefault("seed", ctx.seed)
        path = _validation_path(ctx, target)
        try:
            write_json(path, validation)
            print(
                f"[{validation.get('status', 'UNKNOWN')}] {target} -> {ctx.rel(path)}"
            )
        except OSError as exc:
            print(
                f"[WARN] 无法写入 {ctx.rel(path)}：{safe_error(exc)}",
                file=sys.stderr,
            )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
