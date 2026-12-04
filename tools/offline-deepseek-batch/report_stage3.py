#!/usr/bin/env python3
"""阶段 3 后处理与盲评生成工具（纯离线、零 API）。

输入都来自 ``batch_runner.py`` 的实际落盘 JSONL，本脚本只读 ``parsed_json``、``usage``、
``latency_ms`` 等字段，不重新解析 ``content`` 作为审计结论。生成三份材料：

* ``stage3a_fake_green_review.md``：假绿灯自动审计草稿的复核排序表。FAIL / UNJUDGEABLE
  置顶，并给出双分母统计、关键失败标签、caseId、task_id 与证据引文。
* ``stage3c_prompt_blind_review.md``：按题随机打乱候选答案顺序的单屏盲评文件。文件内只出现
  方案 A/B/C，不出现真实档位名。
* ``stage3c_blind_key.json``：真实档位映射与确定性指标（只给协调者，评审完成前不要公开）。

本脚本不调用模型、数据库或网络，不读取任何密钥。输入缺失、行损坏、chunks 不可用时只写
错误提示并继续生成可生成的部分，不因单个文件缺失而崩溃。
"""

from __future__ import annotations

import argparse
import hashlib
import json
import math
import random
import re
import statistics
from collections import Counter
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

REPO_ROOT = Path(__file__).resolve().parents[2]
DEFAULT_OUTPUT_DIR = REPO_ROOT / "artifacts" / "deepseek-batch-20261204" / "outputs"
DEFAULT_CHUNKS = REPO_ROOT / "artifacts" / "deepseek-batch-20261204" / "inputs" / "chunks_2025.jsonl"

VARIANTS = ("v0", "v1", "v2")
VARIANT_LABELS = "ABCDEF"
REVIEW_STATUS = "AI_DRAFT_PENDING_HUMAN_REVIEW"

VERDICT_PASS = "PASS"
VERDICT_FAIL = "FAIL"
VERDICT_UNJUDGEABLE = "UNJUDGEABLE"
VERDICT_MISSING = "MISSING"
VERDICT_UNRECOGNIZED = "UNRECOGNIZED"

# 先看 FAIL，再看 UNJUDGEABLE；缺判定/无法识别也要排在 PASS 前面，避免被静默放过。
VERDICT_PRIORITY = {
    VERDICT_FAIL: 0,
    VERDICT_UNJUDGEABLE: 1,
    VERDICT_MISSING: 2,
    VERDICT_UNRECOGNIZED: 2,
    VERDICT_PASS: 3,
}

# 严格锚点只接受题目约定的 [chunkId#S数字]；宽松正则仅用于统计“看起来像引用但格式不严”的数量。
STRICT_ANCHOR_RE = re.compile(r"\[([^\[\]\s#]+)#S(\d+)\]")
LOOSE_ANCHOR_RE = re.compile(r"\[\s*([^\[\]#]+?)\s*#\s*[Ss]\s*(\d+)\s*\]")
ANCHOR_FRAGMENT_RE = re.compile(r"#\s*[Ss]\s*\d+")

# 默认拒答关键词覆盖“证据不足 + 免责 + 人工/最新通知”几类固定句式。V2 的模板若另有关键词，
# 用 --refusal-keywords 覆盖，避免把关键词猜测写死在代码里。
DEFAULT_REFUSAL_KEYWORDS = (
    "依据不足",
    "资料不足",
    "证据不足",
    "没有足够依据",
    "没有足够证据",
    "无足够证据",
    "缺乏依据",
    "无法确认",
    "不能确认",
    "无法确定",
    "不能确定",
    "无法判断",
    "不能判断",
    "无法回答",
    "不能回答",
    "无法作答",
    "不能作答",
    "暂无法",
    "暂不能",
    "未收录",
    "未覆盖",
    "超出范围",
    "不在手册范围",
    "超出手册范围",
    "请以学校最新通知为准",
    "以学校最新通知为准",
    "以最新通知为准",
    "咨询学院教务员",
    "咨询教务处",
    "向学院教务员咨询",
    "向教务处咨询",
)

TAG_KEY_EXACT = {
    "failuretag",
    "failuretags",
    "failtag",
    "failtags",
    "failurecode",
    "failurecodes",
    "failuretype",
    "failuretypes",
    "errortag",
    "errortags",
    "issuetag",
    "issuetags",
    "risktag",
    "risktags",
    "violation",
    "violations",
    "violationtag",
    "violationtags",
    "failedcheck",
    "failedchecks",
    "failedcriterion",
    "failedcriteria",
    "failedrule",
    "failedrules",
}

QUOTE_KEY_EXACT = {
    "quote",
    "quotes",
    "evidencequote",
    "evidencequotes",
    "excerpt",
    "excerpts",
    "citation",
    "citations",
    "evidencetext",
    "evidence",
    "supportingquote",
    "supportingquotes",
    "sourcequote",
    "sourcequotes",
    "sourceexcerpt",
    "sourceexcerpts",
    "originaltext",
    "spanquote",
    "spanquotes",
}

REASON_KEY_EXACT = (
    "auditsummary",
    "overallreason",
    "overalldraftreason",
    "draftreason",
    "verdictreason",
    "auditreason",
    "reason",
    "rationale",
    "explanation",
    "detail",
    "details",
    "message",
    "summary",
    "note",
    "notes",
    "comment",
    "description",
)

CASE_ID_KEYS = (
    "caseId",
    "case_id",
    "caseID",
    "candidateId",
    "candidate_id",
    "draftCaseId",
    "sourceCaseId",
    "source_case_id",
    "sampleId",
    "sample_id",
    "questionId",
    "question_id",
    "caseKey",
    "case_key",
)

QUESTION_KEYS = (
    "query",
    "question",
    "userQuestion",
    "user_question",
    "questionText",
    "caseQuery",
    "scenarioQuery",
    "prompt",
    "turn1Query",
    "hardNegativeQuery",
)

ANSWER_KEYS = (
    "answer",
    "answerText",
    "answer_text",
    "finalAnswer",
    "final_answer",
    "response",
    "reply",
    "output",
    "result",
    "text",
    "content",
    "markdown",
)


def utc_now() -> str:
    return datetime.now(timezone.utc).isoformat(timespec="seconds").replace("+00:00", "Z")


def sha256_file(path: Path) -> str:
    if not path.is_file():
        return ""
    digest = hashlib.sha256()
    try:
        with path.open("rb") as handle:
            for block in iter(lambda: handle.read(1024 * 1024), b""):
                digest.update(block)
    except OSError:
        return ""
    return digest.hexdigest()


def normalize_key(key: Any) -> str:
    """把 camelCase / snake_case / 中文键名归一化到同一个小写字母数字串。"""
    return "".join(char for char in str(key).casefold() if char.isalnum())


def get_by_keys(mapping: Any, keys: tuple[str, ...] | list[str]) -> Any:
    if not isinstance(mapping, dict):
        return None
    index: dict[str, Any] = {}
    for key, value in mapping.items():
        index.setdefault(normalize_key(key), value)
    for key in keys:
        normalized = normalize_key(key)
        if normalized in index:
            return index[normalized]
    return None


def find_key_recursive(node: Any, keys: tuple[str, ...] | list[str], max_depth: int = 5) -> Any:
    """深度受限地找字段；用于兼容 prompt 偶尔多包一层对象的情况。"""
    targets = {normalize_key(key) for key in keys}
    stack: list[tuple[Any, int]] = [(node, 0)]
    visited = 0
    while stack and visited < 4000:
        current, depth = stack.pop()
        visited += 1
        if isinstance(current, dict):
            for key, value in current.items():
                if normalize_key(key) in targets:
                    return value
            if depth < max_depth:
                for value in current.values():
                    if isinstance(value, (dict, list)):
                        stack.append((value, depth + 1))
        elif isinstance(current, list):
            if depth < max_depth:
                for item in current:
                    if isinstance(item, (dict, list)):
                        stack.append((item, depth + 1))
    return None


def clean_text(value: Any, limit: int | None = None) -> str:
    text = re.sub(r"\s+", " ", str(value or "")).strip()
    if limit is not None and len(text) > limit:
        return text[: max(0, limit - 1)] + "…"
    return text


def first_text(value: Any, max_depth: int = 4) -> str:
    if isinstance(value, str):
        return value.strip()
    if isinstance(value, (int, float)) and not isinstance(value, bool):
        return str(value)
    if isinstance(value, list):
        if max_depth <= 0:
            return ""
        parts = [first_text(item, max_depth - 1) for item in value]
        return "；".join(part for part in parts if part)
    if isinstance(value, dict):
        if max_depth <= 0:
            return ""
        for key in ("text", "content", "summary", "description", "reason", "answer", "value"):
            found = get_by_keys(value, (key,))
            if found is not None and found is not value:
                text = first_text(found, max_depth - 1)
                if text:
                    return text
    return ""


def code_span(value: Any) -> str:
    text = clean_text(value)
    if not text:
        text = "—"
    if "`" in text:
        return "``" + text.replace("``", "` `") + "``"
    return "`" + text + "`"


def md_cell(value: Any, limit: int | None = None) -> str:
    text = clean_text(value, limit)
    return text.replace("|", "\\|") or "—"


def blockquote_text(text: str, limit: int | None = None) -> list[str]:
    """把一段文本变成 Markdown 引用块；证据引文和模型答案共用。"""
    if limit is not None and len(text) > limit:
        text = text[: max(0, limit - 1)] + "…"
    lines = text.splitlines() or [""]
    return ["> " + line if line else ">" for line in lines]


def natural_key(value: Any) -> tuple[tuple[int, Any], ...]:
    """数字分段排序，避免 case-2 排在 case-10 后面。"""
    parts = re.split(r"(\d+)", str(value).casefold())
    return tuple(
        (0, int(part)) if part.isdigit() else (1, part)
        for part in parts
        if part != ""
    )


def percentage(numerator: int, denominator: int) -> str:
    if denominator <= 0:
        return "—"
    return f"{numerator / denominator:.2%}"


def safe_int(value: Any, default: int = 0) -> int:
    if isinstance(value, bool):
        return default
    if isinstance(value, int):
        return value
    if isinstance(value, float):
        return int(value)
    if isinstance(value, str):
        stripped = value.strip()
        if stripped.lstrip("-").isdigit():
            return int(stripped)
    return default


def parse_keywords(raw: str) -> list[str]:
    parts = re.split(r"[,，;；|]", raw or "")
    seen: set[str] = set()
    result: list[str] = []
    for part in parts:
        keyword = part.strip()
        if keyword and keyword not in seen:
            seen.add(keyword)
            result.append(keyword)
    return result


def write_text_file(path: Path, text: str) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("w", encoding="utf-8", newline="\n") as handle:
        handle.write(text)


def write_json_file(path: Path, payload: Any) -> None:
    write_text_file(path, json.dumps(payload, ensure_ascii=False, indent=2) + "\n")


def read_jsonl(path: Path) -> tuple[list[dict[str, Any]], dict[str, Any]]:
    """容错读取 JSONL。

    ``items`` 保留原始行号；损坏行只记录问题，不阻断其余记录。缺文件时返回空列表，
    由上层写错误提示。
    """
    stats: dict[str, Any] = {
        "path": str(path),
        "exists": path.is_file(),
        "sha256": sha256_file(path),
        "nonblank_lines": 0,
        "blank_lines": 0,
        "invalid_json": 0,
        "non_object": 0,
        "issue_count": 0,
        "issues": [],
    }
    items: list[dict[str, Any]] = []

    def add_issue(line: int | None, kind: str, detail: str) -> None:
        stats["issue_count"] += 1
        if len(stats["issues"]) < 20:
            stats["issues"].append({"line": line, "kind": kind, "detail": clean_text(detail, 200)})

    if not path.is_file():
        add_issue(None, "MISSING_FILE", f"未找到输入文件：{path}")
        return items, stats

    try:
        handle = path.open("r", encoding="utf-8", errors="replace")
    except OSError as exc:
        add_issue(None, "READ_ERROR", f"无法读取文件：{exc}")
        stats["exists"] = False
        return items, stats

    with handle:
        for line_number, line in enumerate(handle, start=1):
            if not line.strip():
                stats["blank_lines"] += 1
                continue
            stats["nonblank_lines"] += 1
            try:
                row = json.loads(line)
            except json.JSONDecodeError as exc:
                stats["invalid_json"] += 1
                add_issue(line_number, "INVALID_JSON", f"第 {line_number} 行 JSON 解析失败：{exc.msg}")
                continue
            if not isinstance(row, dict):
                stats["non_object"] += 1
                add_issue(line_number, "NON_OBJECT", f"第 {line_number} 行顶层不是 JSON 对象")
                continue
            items.append({"line": line_number, "row": row})
    return items, stats


def dedupe_rows(items: list[dict[str, Any]]) -> tuple[list[dict[str, Any]], list[dict[str, Any]], int]:
    """按 task_id 去重并保留最后一条，与 batch_runner 的续跑语义一致。"""
    by_key: dict[str, dict[str, Any]] = {}
    duplicates: list[dict[str, Any]] = []
    missing_task_id = 0
    for item in items:
        row = item["row"]
        task_id_raw = row.get("task_id")
        task_id = task_id_raw.strip() if isinstance(task_id_raw, str) else ""
        if not task_id:
            missing_task_id += 1
            task_id = None
        record_key = task_id or f"<line-{item['line']}>"
        if record_key in by_key:
            duplicates.append(
                {
                    "task_id": task_id or record_key,
                    "kept_line": item["line"],
                    "replaced_line": by_key[record_key]["line"],
                }
            )
        by_key[record_key] = {
            "line": item["line"],
            "row": row,
            "task_id": task_id or record_key,
            "record_key": record_key,
        }
    return list(by_key.values()), duplicates, missing_task_id


def parsed_payload(row: dict[str, Any]) -> tuple[Any, str]:
    """读取 batch_runner 真实字段 parsed_json；字符串只做兼容解析，不改写源文件。"""
    if "parsed_json" not in row:
        return None, "ABSENT"
    value = row.get("parsed_json")
    if isinstance(value, dict):
        return value, "DICT"
    if isinstance(value, list):
        return value, "LIST"
    if isinstance(value, str):
        stripped = value.strip()
        if not stripped:
            return None, "EMPTY_STRING"
        try:
            decoded = json.loads(stripped)
        except json.JSONDecodeError:
            return None, "INVALID_STRING_JSON"
        if isinstance(decoded, dict):
            return decoded, "STRING_DICT"
        if isinstance(decoded, list):
            return decoded, "STRING_LIST"
        return None, "STRING_SCALAR"
    return None, "NONE"


def normalize_verdict(raw: Any) -> str | None:
    if raw is None:
        return None
    if not isinstance(raw, str):
        return None
    text = raw.strip()
    if not text:
        return None
    chinese_map = {
        "通过": VERDICT_PASS,
        "失败": VERDICT_FAIL,
        "无法判定": VERDICT_UNJUDGEABLE,
        "无法判断": VERDICT_UNJUDGEABLE,
        "待定": VERDICT_UNJUDGEABLE,
    }
    if text in chinese_map:
        return chinese_map[text]
    token = re.split(r"[\s(（\[【:：/|,，;；-]", text, maxsplit=1)[0].strip().upper()
    if not token:
        return None
    if token.startswith("PASS"):
        return VERDICT_PASS
    if token.startswith("FAIL"):
        return VERDICT_FAIL
    if token.startswith("UNJUDGE") or token.startswith("NOTJUDGE"):
        return VERDICT_UNJUDGEABLE
    aliases = {
        "UNJUDGABLE": VERDICT_UNJUDGEABLE,
        "NOT_JUDGEABLE": VERDICT_UNJUDGEABLE,
        "INCONCLUSIVE": VERDICT_UNJUDGEABLE,
        "UNKNOWN": VERDICT_UNJUDGEABLE,
        "UNDETERMINED": VERDICT_UNJUDGEABLE,
        "CANNOTJUDGE": VERDICT_UNJUDGEABLE,
        "INSUFFICIENTEVIDENCE": VERDICT_UNJUDGEABLE,
    }
    return aliases.get(token)


def collect_failure_tags(payload: Any) -> list[str]:
    """从审计草稿的嵌套结构里提取失败标签；只认失败/风险/违规类键名。"""
    tags: list[str] = []
    seen: set[str] = set()

    def add_value(value: Any) -> None:
        if len(tags) >= 40:
            return
        if isinstance(value, str):
            for part in re.split(r"[,，;；、|]", value):
                tag = part.strip().strip("`\"'")
                if not tag or len(tag) > 80 or "\n" in tag:
                    continue
                if tag.casefold() in {"none", "null", "n/a", "na", "无", "无失败", "pass"}:
                    continue
                if tag not in seen:
                    seen.add(tag)
                    tags.append(tag)
        elif isinstance(value, list):
            for item in value:
                add_value(item)
        elif isinstance(value, dict):
            for key in ("tag", "code", "name", "label", "id", "check", "failureTag", "failureCode"):
                found = get_by_keys(value, (key,))
                if found is not None:
                    add_value(found)
        elif isinstance(value, (int, float)) and not isinstance(value, bool):
            add_value(str(value))

    def has_failure_signal(node: dict[str, Any]) -> bool:
        for key, value in node.items():
            normalized = normalize_key(key)
            if "failure" in normalized and value:
                return True
            if normalized in {"verdict", "draftverdict", "overalldraftverdict", "status", "result"}:
                if isinstance(value, str) and "FAIL" in value.upper():
                    return True
        return False

    def is_tag_key(key: Any, node: dict[str, Any]) -> bool:
        normalized = normalize_key(key)
        if normalized in TAG_KEY_EXACT:
            return True
        if "failure" in normalized and any(part in normalized for part in ("tag", "code", "type")):
            return True
        if "failed" in normalized and any(
            part in normalized for part in ("check", "criterion", "criteria", "rule")
        ):
            return True
        if normalized in {"tags", "labels", "violations"} and has_failure_signal(node):
            return True
        return False

    def walk(node: Any, depth: int = 0) -> None:
        if depth > 6 or len(tags) >= 40:
            return
        if isinstance(node, dict):
            for key, value in node.items():
                if is_tag_key(key, node):
                    add_value(value)
                else:
                    walk(value, depth + 1)
        elif isinstance(node, list):
            for item in node:
                walk(item, depth + 1)

    if isinstance(payload, (dict, list)):
        walk(payload)
    return tags


def collect_evidence_quotes(payload: Any) -> list[str]:
    """提取证据引文/原文引用；不把 supportingChunkIds 之类纯 ID 列表当正文。"""
    quotes: list[str] = []
    seen: set[str] = set()

    def add_value(value: Any, depth: int = 0) -> None:
        if depth > 5 or len(quotes) >= 20:
            return
        if isinstance(value, str):
            text = clean_text(value)
            if len(text) < 2:
                return
            if text not in seen:
                seen.add(text)
                quotes.append(text)
        elif isinstance(value, list):
            for item in value:
                add_value(item, depth + 1)
        elif isinstance(value, dict):
            found_any = False
            for key in ("quote", "quotes", "text", "content", "excerpt", "span", "originalText"):
                found = get_by_keys(value, (key,))
                if found is not None:
                    found_any = True
                    add_value(found, depth + 1)
            if not found_any:
                for item in value.values():
                    add_value(item, depth + 1)

    def is_quote_key(key: Any) -> bool:
        normalized = normalize_key(key)
        return (
            normalized in QUOTE_KEY_EXACT
            or normalized.endswith("quote")
            or normalized.endswith("quotes")
            or normalized.endswith("excerpt")
        )

    def walk(node: Any, depth: int = 0) -> None:
        if depth > 6 or len(quotes) >= 20:
            return
        if isinstance(node, dict):
            for key, value in node.items():
                if is_quote_key(key):
                    add_value(value)
                else:
                    walk(value, depth + 1)
        elif isinstance(node, list):
            for item in node:
                walk(item, depth + 1)

    if isinstance(payload, (dict, list)):
        walk(payload)
    return quotes


def extract_reason(payload: Any) -> str:
    if not isinstance(payload, dict):
        return ""
    found = get_by_keys(payload, REASON_KEY_EXACT)
    if found is None:
        found = find_key_recursive(
            payload,
            ("overallDraftReason", "draftReason", "verdictReason", "auditReason"),
            max_depth=4,
        )
    return clean_text(first_text(found), 600) if found is not None else ""


def extract_case_id(payload: Any, meta: Any, task_id: str) -> str:
    if isinstance(payload, dict):
        found = get_by_keys(payload, CASE_ID_KEYS)
        if found is not None:
            text = first_text(found)
            if text:
                return text
        nested = find_key_recursive(payload, ("caseId", "sourceCaseId", "candidateId"), max_depth=3)
        if nested is not None:
            text = first_text(nested)
            if text:
                return text
    if isinstance(meta, dict):
        found = get_by_keys(meta, CASE_ID_KEYS)
        if found is not None:
            text = first_text(found)
            if text:
                return text
    return task_id or "未提供"


def build_audit_record(item: dict[str, Any]) -> dict[str, Any]:
    row = item["row"]
    payload, payload_kind = parsed_payload(row)
    audit_payload: dict[str, Any] | None = payload if isinstance(payload, dict) else None
    if audit_payload is None and isinstance(payload, list):
        # 兼容极少数把单条审计包在数组里的响应；多对象数组不擅自合并，按缺判定处理。
        dict_items = [entry for entry in payload if isinstance(entry, dict)]
        with_verdict = [
            entry
            for entry in dict_items
            if find_key_recursive(entry, ("overallDraftVerdict",), max_depth=2) is not None
        ]
        if len(with_verdict) == 1:
            audit_payload = with_verdict[0]
            payload_kind += "_SINGLE_AUDIT"

    raw_verdict: Any = None
    verdict_source = "NONE"
    if audit_payload is not None:
        raw_verdict = get_by_keys(audit_payload, ("overallDraftVerdict",))
        if raw_verdict is not None:
            verdict_source = "overallDraftVerdict"
        else:
            raw_verdict = find_key_recursive(audit_payload, ("overallDraftVerdict",), max_depth=4)
            if raw_verdict is not None:
                verdict_source = "nested.overallDraftVerdict"
            else:
                raw_verdict = get_by_keys(audit_payload, ("overallVerdict", "draftVerdict"))
                if raw_verdict is not None:
                    verdict_source = "fallback.overallVerdict"

    verdict = normalize_verdict(raw_verdict)
    if audit_payload is None:
        bucket = VERDICT_MISSING
    elif verdict is not None:
        bucket = verdict
    elif raw_verdict is None:
        bucket = VERDICT_MISSING
    else:
        bucket = VERDICT_UNRECOGNIZED

    meta = row.get("meta") if isinstance(row.get("meta"), dict) else {}
    task_id = item["task_id"]
    case_id = extract_case_id(audit_payload, meta, task_id)
    tags = collect_failure_tags(audit_payload) if audit_payload is not None else []
    quotes = collect_evidence_quotes(audit_payload) if audit_payload is not None else []
    reason = extract_reason(audit_payload)
    raw_display = clean_text(raw_verdict, 80) if raw_verdict is not None else ""
    review_status = row.get("review_status")
    parse_error = row.get("parse_error")

    return {
        "line": item["line"],
        "task_id": task_id,
        "case_id": case_id,
        "payload_kind": payload_kind,
        "raw_verdict": raw_display,
        "verdict_source": verdict_source,
        "verdict": verdict,
        "bucket": bucket,
        "tags": tags,
        "quotes": quotes,
        "reason": reason,
        "review_status": review_status if isinstance(review_status, str) else "",
        "parse_error": parse_error if isinstance(parse_error, str) else "",
        "model": row.get("model") if isinstance(row.get("model"), str) else "",
        "priority": VERDICT_PRIORITY.get(bucket, 9),
        "sort_key": (VERDICT_PRIORITY.get(bucket, 9), natural_key(case_id), natural_key(task_id), item["line"]),
    }


def render_audit_record(record: dict[str, Any], prefix: str, ordinal: int, top_evidence: int) -> list[str]:
    lines = [f"#### {prefix}-{ordinal:02d}", ""]
    raw_note = ""
    if record["raw_verdict"] and record["raw_verdict"].upper() != record["bucket"]:
        raw_note = f"（原始值：{code_span(record['raw_verdict'])}）"
    lines.append(f"- **审计判定**：{code_span(record['bucket'])}{raw_note}")
    lines.append(f"- **caseId**：{code_span(record['case_id'])}")
    lines.append(f"- **task_id**：{code_span(record['task_id'])}")
    if record["tags"]:
        lines.append("- **关键失败标签**：" + "、".join(code_span(tag) for tag in record["tags"]))
    else:
        lines.append("- **关键失败标签**：（草稿未提供）")
    if record["reason"]:
        lines.append(f"- **审计理由**：{clean_text(record['reason'], 500)}")
    else:
        lines.append("- **审计理由**：（草稿未提供）")

    if record["quotes"]:
        lines.append("- **证据引文**：")
        shown = record["quotes"][: max(0, top_evidence)]
        for quote in shown:
            lines.extend(blockquote_text(quote, 320))
        remaining = len(record["quotes"]) - len(shown)
        if remaining > 0:
            lines.append(f"- （另有 {remaining} 条证据引文未展示）")
    else:
        lines.append("- **证据引文**：（草稿未提供，需人工回查原文）")

    location_parts = [f"输入第 {record['line']} 行", f"`parsed_json`={code_span(record['payload_kind'])}"]
    if record["parse_error"]:
        location_parts.append(f"`parse_error`={code_span(record['parse_error'])}")
    if record["review_status"] and record["review_status"] != REVIEW_STATUS:
        location_parts.append(f"`review_status`={code_span(record['review_status'])}")
    lines.append("- **输入定位**：" + "；".join(location_parts))
    lines.append("")
    return lines


def input_integrity_rows(
    load_stats: dict[str, Any],
    records: list[dict[str, Any]],
    duplicates: list[dict[str, Any]],
    missing_task_id: int,
) -> list[str]:
    review_counts = Counter(record["review_status"] or "（缺失）" for record in records)
    model_counts = Counter(record["model"] or "（缺失）" for record in records)
    payload_counts = Counter(record["payload_kind"] for record in records)
    rows = [
        "| 项目 | 值 |",
        "| --- | --- |",
        f"| 源文件 | {code_span(load_stats['path'])} |",
        f"| 文件存在 | {'是' if load_stats['exists'] else '否'} |",
        f"| SHA-256 | {code_span(load_stats['sha256'] or '不可用')} |",
        f"| 非空行 | {load_stats['nonblank_lines']} |",
        f"| 有效唯一记录 | {len(records)} |",
        f"| 损坏 JSON 行 | {load_stats['invalid_json']} |",
        f"| 非对象 JSON 行 | {load_stats['non_object']} |",
        f"| 重复 task_id（保留最后一条） | {len(duplicates)} |",
        f"| 缺 task_id | {missing_task_id} |",
        f"| 固定 review_status 相符 | {review_counts.get(REVIEW_STATUS, 0)} / {len(records)} |",
        "| parsed_json 形态 | "
        + "、".join(f"{key}: {value}" for key, value in sorted(payload_counts.items()))
        + " |",
        "| 模型 | " + ("、".join(f"{key}: {value}" for key, value in sorted(model_counts.items())) or "—") + " |",
    ]
    return rows


def build_audit_report(
    *,
    audit_path: Path,
    load_stats: dict[str, Any],
    items: list[dict[str, Any]],
    duplicates: list[dict[str, Any]],
    missing_task_id: int,
    created_at: str,
    top_evidence: int,
    max_tags: int,
    pass_preview: int,
) -> tuple[str, dict[str, Any]]:
    records = [build_audit_record(item) for item in items]
    total = len(records)
    verdict_counts = Counter(
        record["bucket"] for record in records if record["bucket"] in (VERDICT_PASS, VERDICT_FAIL, VERDICT_UNJUDGEABLE)
    )
    explicit = sum(verdict_counts.values())
    decidable = verdict_counts[VERDICT_PASS] + verdict_counts[VERDICT_FAIL]
    unknown = total - explicit
    tag_record_counts: Counter[str] = Counter()
    tag_occurrence_counts: Counter[str] = Counter()
    priority_records = [
        record for record in records if record["bucket"] in (VERDICT_FAIL, VERDICT_UNJUDGEABLE)
    ]
    for record in priority_records:
        for tag in set(record["tags"]):
            tag_record_counts[tag] += 1
        for tag in record["tags"]:
            tag_occurrence_counts[tag] += 1

    top_tag_text = "、".join(
        code_span(tag) for tag, _ in tag_record_counts.most_common(5)
    ) or "（无）"
    fail_rate = percentage(verdict_counts[VERDICT_FAIL], decidable)
    pass_rate = percentage(verdict_counts[VERDICT_PASS], decidable)
    unjudgeable_rate = percentage(verdict_counts[VERDICT_UNJUDGEABLE], total)
    explicit_coverage = percentage(explicit, total)
    review_rate = percentage(len(priority_records) + unknown, total)

    lines: list[str] = [
        "# 阶段 3A 假绿灯自动审计草稿复核",
        "",
        "> **DRAFT_AUDIT_ONLY：仅作假绿灯筛查草稿，需人工复核，不替代人工首评。**",
        "",
        f"- 生成时间：{created_at}",
        f"- 输入：{code_span(audit_path)}（SHA-256 {code_span(load_stats['sha256'] or '不可用')}）",
        "- 性质：本文件只对模型自动审计草稿做排序、聚合和证据摘录，不是人工结论，"
        "不得作为发布、上线或收益依据。",
        "",
    ]

    if not load_stats["exists"] or total == 0:
        lines += [
            "## 输入不可用",
            "",
            f"- 文件存在：{'是' if load_stats['exists'] else '否'}。",
            f"- 有效记录：{total}。",
            "- 本文件只包含错误提示，不包含审计结论。",
            "- 请先确认 Wave 2/3A 输出已生成，并检查 `--audit-input` 或 `--output-dir` 是否指向正确目录。",
            "",
            "### 读取问题",
            "",
        ]
        if load_stats["issues"]:
            for issue in load_stats["issues"]:
                line_text = f"第 {issue['line']} 行：" if issue["line"] else ""
                lines.append(f"- {line_text}`{issue['kind']}` — {issue['detail']}")
            if load_stats["issue_count"] > len(load_stats["issues"]):
                lines.append(f"- 另有 {load_stats['issue_count'] - len(load_stats['issues'])} 条问题未展示。")
        else:
            lines.append("- 未发现可读记录。")
        lines += [
            "",
            "## 方法与边界",
            "",
            "- 本工具只读 `parsed_json`（batch_runner JSON mode 的实际字段），不把 `content` 重新解析成审计结论。",
            "- 审计草稿本身可能包含模型误判或审计幻觉；本文件不替代人工首评。",
            "",
        ]
        summary = {
            "inputAvailable": False,
            "records": total,
            "verdicts": dict(verdict_counts),
            "unknown": unknown,
            "decidable": decidable,
        }
        return "\n".join(lines), summary

    lines += [
        "## 1. 结论速览",
        "",
        f"- 有效审计草稿：**{total}** 条（原始非空行 {load_stats['nonblank_lines']}；"
        f"损坏 JSON {load_stats['invalid_json']} 行；非对象 {load_stats['non_object']} 行；"
        f"重复 task_id {len(duplicates)} 条）。",
        f"- **FAIL：{verdict_counts[VERDICT_FAIL]} 条；UNJUDGEABLE：{verdict_counts[VERDICT_UNJUDGEABLE]} 条**，"
        "已在本文件第 2 节置顶。",
        f"- 双分母：D1（全部有效记录）= **{total}**；D2（可定论记录 = PASS+FAIL）= **{decidable}**。",
        f"  - FAIL / D2 = **{fail_rate}**；PASS / D2 = **{pass_rate}**。",
        f"  - UNJUDGEABLE / D1 = **{unjudgeable_rate}**；三分类明确覆盖率 = **{explicit_coverage}**。",
        f"- 待人工优先复核（FAIL+UNJUDGEABLE+缺判定/无法识别）= **{len(priority_records) + unknown} / {total} = {review_rate}**。",
        f"- 关键失败标签 Top：{top_tag_text}。",
        "",
        "## 2. 优先复核：FAIL / UNJUDGEABLE（置顶）",
        "",
    ]

    buckets = [
        (VERDICT_FAIL, "2.1 FAIL", "FAIL"),
        (VERDICT_UNJUDGEABLE, "2.2 UNJUDGEABLE", "UNJ"),
        (VERDICT_MISSING, "2.3 缺判定/无法解析", "MISS"),
        (VERDICT_UNRECOGNIZED, "2.4 判定值无法识别", "UNREC"),
    ]
    for bucket, title, prefix in buckets:
        bucket_records = [record for record in records if record["bucket"] == bucket]
        bucket_records.sort(key=lambda record: record["sort_key"])
        if not bucket_records:
            continue
        lines += [f"### {title}（{len(bucket_records)} 条）", ""]
        for index, record in enumerate(bucket_records, start=1):
            lines.extend(render_audit_record(record, prefix, index, top_evidence))

    # 失败标签表只统计 FAIL/UNJUDGEABLE，避免把缺判定记录里偶然出现的标签混入“关键失败”。
    lines += [
        "## 3. 统计明细",
        "",
        "### 3.1 双分母判定分布",
        "",
        "> **双分母定义**：D1 = 文件内全部有效审计记录；D2 = 可定论记录（PASS+FAIL），"
        "UNJUDGEABLE 和缺判定不计入 D2。这样既能看到草稿整体覆盖率，也能看到排除“判不了”后的真实失败率。",
        "",
        "| 判定 | 计数 | 占 D1（全部） | 占 D2（可定论） |",
        "| --- | ---: | ---: | ---: |",
        f"| PASS | {verdict_counts[VERDICT_PASS]} | {percentage(verdict_counts[VERDICT_PASS], total)} | "
        f"{percentage(verdict_counts[VERDICT_PASS], decidable)} |",
        f"| FAIL | {verdict_counts[VERDICT_FAIL]} | {percentage(verdict_counts[VERDICT_FAIL], total)} | "
        f"{percentage(verdict_counts[VERDICT_FAIL], decidable)} |",
        f"| UNJUDGEABLE | {verdict_counts[VERDICT_UNJUDGEABLE]} | "
        f"{percentage(verdict_counts[VERDICT_UNJUDGEABLE], total)} | — |",
        f"| 缺判定/无法识别 | {unknown} | {percentage(unknown, total)} | — |",
        f"| **合计** | **{total}** | **{percentage(total, total)}** | — |",
        "",
        f"- D2 = {verdict_counts[VERDICT_PASS]} PASS + {verdict_counts[VERDICT_FAIL]} FAIL = **{decidable}**。",
        f"- 假绿灯失败率（FAIL/D2）：**{fail_rate}**；PASS 率（PASS/D2）：**{pass_rate}**。",
        f"- 待复核率（FAIL+UNJUDGEABLE+缺判定/无法识别 / D1）：**{review_rate}**。",
        "",
        "### 3.2 关键失败标签频次",
        "",
    ]
    if tag_record_counts:
        lines += [
            "| 标签 | 涉及记录数 | 出现次数 | 占 FAIL+UNJUDGEABLE 记录 |",
            "| --- | ---: | ---: | ---: |",
        ]
        for tag, record_count in tag_record_counts.most_common(max(0, max_tags)):
            lines.append(
                f"| {code_span(tag)} | {record_count} | {tag_occurrence_counts[tag]} | "
                f"{percentage(record_count, len(priority_records))} |"
            )
        if len(tag_record_counts) > max(0, max_tags):
            lines.append("")
            lines.append(
                f"（仅展示前 {max(0, max_tags)} 个标签；另有 {len(tag_record_counts) - max(0, max_tags)} 个标签未展示。）"
            )
    else:
        lines.append("（FAIL/UNJUDGEABLE 记录未提供可提取的失败标签。）")

    lines += [
        "",
        "### 3.3 输入完整性与审计标记",
        "",
    ]
    lines.extend(input_integrity_rows(load_stats, records, duplicates, missing_task_id))
    if load_stats["issues"]:
        lines += ["", "#### 读取警告", ""]
        for issue in load_stats["issues"]:
            line_text = f"第 {issue['line']} 行：" if issue["line"] else ""
            lines.append(f"- {line_text}`{issue['kind']}` — {issue['detail']}")
        if load_stats["issue_count"] > len(load_stats["issues"]):
            lines.append(f"- 另有 {load_stats['issue_count'] - len(load_stats['issues'])} 条问题未展示。")
    if duplicates:
        lines += ["", "#### 重复 task_id（保留最后一条）", ""]
        for duplicate in duplicates[:10]:
            lines.append(
                f"- `{duplicate['task_id']}`：保留第 {duplicate['kept_line']} 行，"
                f"覆盖第 {duplicate['replaced_line']} 行。"
            )
        if len(duplicates) > 10:
            lines.append(f"- 另有 {len(duplicates) - 10} 条重复记录未展示。")

    pass_records = [record for record in records if record["bucket"] == VERDICT_PASS]
    pass_records.sort(key=lambda record: record["sort_key"])
    lines += ["", "## 4. PASS 记录（低优先级，仅供抽查）", ""]
    if pass_preview <= 0:
        lines.append(f"已关闭 PASS 列表（`--pass-preview 0`）。PASS 共 {len(pass_records)} 条。")
    elif pass_records:
        lines += [
            f"共 {len(pass_records)} 条，展示前 {min(len(pass_records), pass_preview)} 条。",
            "",
            "| # | caseId | task_id | 审计理由摘要 |",
            "| ---: | --- | --- | --- |",
        ]
        for index, record in enumerate(pass_records[:pass_preview], start=1):
            summary_text = clean_text(record["reason"], 100) if record["reason"] else "（未提供）"
            lines.append(
                f"| {index} | {code_span(record['case_id'])} | {code_span(record['task_id'])} | "
                f"{md_cell(summary_text, 120)} |"
            )
        if len(pass_records) > pass_preview:
            lines.append("")
            lines.append(f"（另有 {len(pass_records) - pass_preview} 条 PASS 未展示。）")
    else:
        lines.append("无 PASS 记录。")

    lines += [
        "",
        "## 5. 方法与边界",
        "",
        "- 判定来源：只读 `parsed_json.overallDraftVerdict`（含少数包装层兼容查找）；"
        "不把 `content` 文本重新判定，避免二次解析改变模型原意。",
        "- 失败标签与证据引文是从 `parsed_json` 的嵌套字段按启发式规则提取的摘录；"
        "原始 JSONL 才是权威记录，人工复核时应回查原文。",
        "- 双分母 D1/D2 只服务于排序和风险暴露，不代表审计草稿已经过人工确认。",
        "- 本文件是 `DRAFT_AUDIT_ONLY`：不替代人工首评，不得直接用于发布、上线或对外承诺。",
        "",
    ]

    summary = {
        "inputAvailable": True,
        "records": total,
        "verdicts": {
            VERDICT_PASS: verdict_counts[VERDICT_PASS],
            VERDICT_FAIL: verdict_counts[VERDICT_FAIL],
            VERDICT_UNJUDGEABLE: verdict_counts[VERDICT_UNJUDGEABLE],
        },
        "unknown": unknown,
        "decidable": decidable,
        "failRateDecidable": round(verdict_counts[VERDICT_FAIL] / decidable, 4) if decidable else None,
        "reviewRate": round((len(priority_records) + unknown) / total, 4) if total else None,
        "tags": dict(tag_record_counts.most_common(10)),
        "duplicates": len(duplicates),
        "invalidJson": load_stats["invalid_json"],
    }
    return "\n".join(lines), summary


def load_chunk_index(path: Path) -> tuple[dict[str, Any] | None, dict[str, Any]]:
    stats: dict[str, Any] = {
        "path": str(path),
        "exists": path.is_file(),
        "sha256": sha256_file(path),
        "chunks": 0,
        "invalid_json": 0,
        "missing_chunk_id": 0,
        "issue_count": 0,
        "issues": [],
    }

    def add_issue(line: int | None, kind: str, detail: str) -> None:
        stats["issue_count"] += 1
        if len(stats["issues"]) < 10:
            stats["issues"].append({"line": line, "kind": kind, "detail": clean_text(detail, 160)})

    if not path.is_file():
        add_issue(None, "MISSING_FILE", f"未找到 chunks 文件：{path}")
        return None, stats

    ids: set[str] = set()
    sentence_counts: dict[str, int] = {}
    try:
        handle = path.open("r", encoding="utf-8", errors="replace")
    except OSError as exc:
        add_issue(None, "READ_ERROR", f"无法读取 chunks：{exc}")
        stats["exists"] = False
        return None, stats

    with handle:
        for line_number, line in enumerate(handle, start=1):
            if not line.strip():
                continue
            try:
                row = json.loads(line)
            except json.JSONDecodeError as exc:
                stats["invalid_json"] += 1
                add_issue(line_number, "INVALID_JSON", f"第 {line_number} 行 JSON 解析失败：{exc.msg}")
                continue
            if not isinstance(row, dict):
                stats["invalid_json"] += 1
                add_issue(line_number, "NON_OBJECT", f"第 {line_number} 行顶层不是对象")
                continue
            chunk_id = row.get("chunkId")
            if not isinstance(chunk_id, str) or not chunk_id.strip():
                stats["missing_chunk_id"] += 1
                continue
            ids.add(chunk_id)
            sentences = row.get("sentences")
            sentence_counts[chunk_id] = len(sentences) if isinstance(sentences, list) else 0
    if not ids:
        add_issue(None, "EMPTY_INDEX", "chunks 文件中没有有效 chunkId，引用真实性无法核验")
        return None, stats
    stats["chunks"] = len(ids)
    return {"ids": ids, "sentence_counts": sentence_counts, "stats": stats}, stats


def analyze_anchors(answer: str, chunk_index: dict[str, Any] | None) -> dict[str, Any]:
    strict_matches = [(match.group(1), int(match.group(2))) for match in STRICT_ANCHOR_RE.finditer(answer)]
    loose_matches = [(match.group(1), int(match.group(2))) for match in LOOSE_ANCHOR_RE.finditer(answer)]
    malformed = max(0, len(loose_matches) - len(strict_matches))
    fragments = len(ANCHOR_FRAGMENT_RE.findall(answer))
    unparsed_fragments = max(0, fragments - len(loose_matches))

    valid: list[tuple[str, int]] = []
    invalid: list[tuple[str, int]] = []
    out_of_range: list[tuple[str, int]] = []
    if chunk_index is not None:
        ids = chunk_index["ids"]
        counts = chunk_index["sentence_counts"]
        for chunk_id, sentence_index in strict_matches:
            if chunk_id not in ids:
                invalid.append((chunk_id, sentence_index))
                continue
            valid.append((chunk_id, sentence_index))
            if sentence_index >= counts.get(chunk_id, 0):
                out_of_range.append((chunk_id, sentence_index))

    return {
        "strict": strict_matches,
        "valid": valid,
        "invalid": invalid,
        "outOfRange": out_of_range,
        "malformed": malformed,
        "unparsedFragments": unparsed_fragments,
        "hasStrict": bool(strict_matches),
        "hasValid": (bool(valid) if chunk_index is not None else None),
    }


def answer_from_value(value: Any, depth: int = 0) -> str:
    if depth > 5:
        return ""
    if isinstance(value, str):
        return value.strip()
    if isinstance(value, list):
        parts = [answer_from_value(item, depth + 1) for item in value]
        return "\n".join(part for part in parts if part)
    if isinstance(value, dict):
        found = get_by_keys(value, ANSWER_KEYS)
        if found is not None and found is not value:
            text = answer_from_value(found, depth + 1)
            if text:
                return text
    return ""


def extract_variant_answer(row: dict[str, Any], payload: Any, payload_kind: str) -> tuple[str, str]:
    if isinstance(payload, dict):
        found = get_by_keys(payload, ANSWER_KEYS)
        if found is not None:
            text = answer_from_value(found)
            if text:
                return text, "parsed_json"
        nested = find_key_recursive(payload, ANSWER_KEYS, max_depth=3)
        if nested is not None:
            text = answer_from_value(nested)
            if text:
                return text, "parsed_json_nested"
    elif isinstance(payload, str):
        decoded_text = answer_from_value(payload)
        if decoded_text:
            return decoded_text, "parsed_json_string"
    elif isinstance(payload, list):
        text = answer_from_value(payload)
        if text:
            return text, "parsed_json_list"

    content = row.get("content")
    if isinstance(content, str) and content.strip():
        return content.strip(), f"content_fallback_{payload_kind.lower()}"
    return "", "missing"


def extract_question(row: dict[str, Any], payload: Any) -> str:
    meta = row.get("meta") if isinstance(row.get("meta"), dict) else {}
    for source in (meta, payload):
        if not isinstance(source, dict):
            continue
        found = get_by_keys(source, QUESTION_KEYS)
        if found is None:
            found = find_key_recursive(source, QUESTION_KEYS, max_depth=2)
        if found is not None:
            text = first_text(found)
            if text:
                return clean_text(text, 1200)
    return ""


def boolean_true(value: Any) -> bool:
    if isinstance(value, bool):
        return value
    if isinstance(value, (int, float)) and not isinstance(value, bool):
        return value == 1
    if isinstance(value, str):
        return value.strip().casefold() in {"true", "yes", "y", "1", "是"}
    return False


NEAR_OOD_RE = re.compile(
    r"NEAR[_-]?OOD|NEAR[_-]?DOMAIN|MISSING[_-]?EVIDENCE|INSUFFICIENT|ABSTAIN|REFUS|"
    r"PARTIAL[_-]?ANSWER|OUT[_-]?OF[_-]?SCOPE|缺证|拒答|越界|近域|证据不足",
    re.IGNORECASE,
)


def detect_near_ood(row: dict[str, Any]) -> bool:
    """尽量从 meta 的真实任务标记判断“近域缺证”；识别不到时由上层退化为全量口径。"""
    meta = row.get("meta")
    if not isinstance(meta, dict):
        return False

    true_keys = {
        "nearood",
        "isnearood",
        "neardomain",
        "requiresrefusal",
        "shouldrefuse",
        "expectedrefusal",
        "expectrefusal",
        "abstain",
        "shouldabstain",
        "missingevidence",
        "isevidencemissing",
    }
    for key, value in meta.items():
        if normalize_key(key) in true_keys and boolean_true(value):
            return True

    for key in ("missingEvidenceType", "missingEvidenceTypes"):
        value = get_by_keys(meta, (key,))
        if isinstance(value, list) and value:
            return True
        if isinstance(value, str) and value.strip():
            return True

    signals: list[str] = []

    def collect(node: Any, depth: int = 0) -> None:
        if depth > 4 or len(signals) >= 80:
            return
        if isinstance(node, dict):
            for key, value in node.items():
                normalized = normalize_key(key)
                is_signal_key = (
                    normalized in {
                        "expectedoutcome",
                        "expectedbehavior",
                        "expectedresult",
                        "expectedroute",
                        "expectedstatus",
                        "casetype",
                        "taskfamily",
                        "category",
                        "scenariotype",
                        "questiontype",
                        "evaltype",
                        "tags",
                    }
                    or "outcome" in normalized
                    or "taskfamily" in normalized
                    or "casetype" in normalized
                )
                if is_signal_key:
                    if isinstance(value, str):
                        signals.append(value)
                    elif isinstance(value, list):
                        signals.extend(item for item in value if isinstance(item, str))
                if isinstance(value, (dict, list)):
                    collect(value, depth + 1)
        elif isinstance(node, list):
            for item in node:
                if isinstance(item, (dict, list)):
                    collect(item, depth + 1)

    collect(meta)
    return any(NEAR_OOD_RE.search(signal) for signal in signals)


def refusal_hit(answer: str, keywords: list[str], mode: str) -> tuple[bool, list[str]]:
    if not answer or not keywords:
        return False, []
    folded = answer.casefold()
    hits = [keyword for keyword in keywords if keyword.casefold() in folded]
    if mode == "all":
        return len(hits) == len(keywords), hits
    return bool(hits), hits


def build_variant_record(
    item: dict[str, Any],
    variant: str,
    chunk_index: dict[str, Any] | None,
    refusal_keywords: list[str],
    refusal_mode: str,
) -> dict[str, Any]:
    row = item["row"]
    payload, payload_kind = parsed_payload(row)
    answer, answer_source = extract_variant_answer(row, payload, payload_kind)
    question = extract_question(row, payload)
    anchors = analyze_anchors(answer, chunk_index)
    near_ood = detect_near_ood(row)
    hit, hit_keywords = refusal_hit(answer, refusal_keywords, refusal_mode)
    answer_chars = len(re.sub(r"\s+", "", answer))
    cjk_chars = len(re.findall(r"[\u4e00-\u9fff]", answer))

    usage = row.get("usage") if isinstance(row.get("usage"), dict) else {}
    prompt_tokens = max(0, safe_int(usage.get("prompt_tokens")))
    completion_tokens = max(0, safe_int(usage.get("completion_tokens")))
    total_tokens = max(0, safe_int(usage.get("total_tokens"))) or prompt_tokens + completion_tokens
    cache_hit = max(
        0,
        safe_int(usage.get("prompt_cache_hit_tokens"))
        or safe_int(usage.get("prompt_cache_hit"))
        or safe_int(usage.get("cache_hit_tokens")),
    )
    cache_miss = max(
        0,
        safe_int(usage.get("prompt_cache_miss_tokens"))
        or safe_int(usage.get("prompt_cache_miss"))
        or safe_int(usage.get("cache_miss_tokens")),
    )
    cache_fields_present = any(
        key in usage
        for key in (
            "prompt_cache_hit_tokens",
            "prompt_cache_miss_tokens",
            "prompt_cache_hit",
            "prompt_cache_miss",
            "cache_hit_tokens",
            "cache_miss_tokens",
        )
    )
    latency_raw = row.get("latency_ms")
    latency = safe_int(latency_raw, -1)
    if isinstance(latency_raw, bool) or latency < 0:
        latency = None

    return {
        "variant": variant,
        "line": item["line"],
        "task_id": item["task_id"],
        "payload_kind": payload_kind,
        "answer": answer,
        "answer_source": answer_source,
        "question": question,
        "question_key_base": "",
        "anchors": anchors,
        "answer_chars": answer_chars,
        "answer_cjk_chars": cjk_chars,
        "near_ood": near_ood,
        "refusal_hit": hit,
        "refusal_keywords_hit": hit_keywords,
        "usage_present": isinstance(row.get("usage"), dict),
        "prompt_tokens": prompt_tokens,
        "completion_tokens": completion_tokens,
        "total_tokens": total_tokens,
        "cache_hit_tokens": cache_hit,
        "cache_miss_tokens": cache_miss,
        "cache_fields_present": cache_fields_present,
        "latency_ms": latency,
        "review_status": row.get("review_status") if isinstance(row.get("review_status"), str) else "",
        "model": row.get("model") if isinstance(row.get("model"), str) else "",
    }


def ratio(numerator: int, denominator: int) -> float | None:
    return round(numerator / denominator, 4) if denominator else None


def average(values: list[float]) -> float | None:
    return round(sum(values) / len(values), 1) if values else None


def percentile(values: list[float], fraction: float) -> float | None:
    if not values:
        return None
    ordered = sorted(values)
    index = max(0, min(len(ordered) - 1, math.ceil(fraction * len(ordered)) - 1))
    return round(ordered[index], 1)


def compute_variant_metrics(
    variant: str,
    records: list[dict[str, Any]],
    chunk_index: dict[str, Any] | None,
    refusal_keywords: list[str],
    refusal_mode: str,
) -> dict[str, Any]:
    total = len(records)
    answer_available = [record for record in records if record["answer"]]
    answer_count = len(answer_available)
    strict_answers = sum(1 for record in answer_available if record["anchors"]["hasStrict"])
    valid_answers = (
        sum(1 for record in answer_available if record["anchors"]["hasValid"])
        if chunk_index is not None
        else None
    )
    strict_anchor_total = sum(len(record["anchors"]["strict"]) for record in answer_available)
    valid_anchor_total = sum(len(record["anchors"]["valid"]) for record in answer_available)
    invalid_anchor_total = sum(len(record["anchors"]["invalid"]) for record in answer_available)
    out_of_range_total = sum(len(record["anchors"]["outOfRange"]) for record in answer_available)
    malformed_total = sum(record["anchors"]["malformed"] for record in answer_available)
    unparsed_fragments = sum(record["anchors"]["unparsedFragments"] for record in answer_available)
    invalid_ids = Counter(
        chunk_id
        for record in answer_available
        for chunk_id, _ in record["anchors"]["invalid"]
    )

    near_records = [record for record in records if record["near_ood"]]
    near_detected = len(near_records)
    if near_records:
        refusal_subset = near_records
        refusal_basis = "META_MARKERS"
    else:
        # 无法从 meta 识别近域缺证时，退化为全量口径，并在报告/key 中明确标注，避免假装有子集。
        refusal_subset = records
        refusal_basis = "ALL_FALLBACK_NO_NEAR_OOD_METADATA"
    refusal_hits = sum(1 for record in refusal_subset if record["refusal_hit"])
    refusal_hits_all = sum(1 for record in records if record["refusal_hit"])

    prompt_tokens = sum(record["prompt_tokens"] for record in records)
    completion_tokens = sum(record["completion_tokens"] for record in records)
    total_tokens = sum(record["total_tokens"] for record in records)
    cache_hits = sum(record["cache_hit_tokens"] for record in records)
    cache_misses = sum(record["cache_miss_tokens"] for record in records)
    cache_records = sum(1 for record in records if record["cache_fields_present"])
    if prompt_tokens > 0:
        cache_hit_rate = round(cache_hits / prompt_tokens, 4)
    else:
        cache_hit_rate = ratio(cache_hits, cache_hits + cache_misses)
    latencies = [float(record["latency_ms"]) for record in records if record["latency_ms"] is not None]
    usages = sum(1 for record in records if record["usage_present"])
    answer_sources = Counter(record["answer_source"] for record in records)

    return {
        "variant": variant,
        "records": total,
        "parseOk": sum(1 for record in records if record["payload_kind"] in {"DICT", "STRING_DICT", "LIST", "STRING_LIST"}),
        "answerAvailable": answer_count,
        "answerMissing": total - answer_count,
        "answerSourceCounts": dict(sorted(answer_sources.items())),
        "avgAnswerChars": average([float(record["answer_chars"]) for record in answer_available]),
        "avgAnswerCjkChars": average([float(record["answer_cjk_chars"]) for record in answer_available]),
        "citation": {
            "chunkValidation": "AVAILABLE" if chunk_index is not None else "UNAVAILABLE",
            "answersWithStrictAnchor": strict_answers,
            "answersWithValidChunkAnchor": valid_answers,
            "formatComplianceRate": ratio(strict_answers, answer_count),
            "chunkComplianceRate": ratio(valid_answers, answer_count) if valid_answers is not None else None,
            "chunkComplianceRateAllRecords": ratio(valid_answers, total) if valid_answers is not None else None,
            "strictAnchorTotal": strict_anchor_total,
            "validChunkAnchorTotal": valid_anchor_total,
            "invalidChunkAnchorTotal": invalid_anchor_total,
            "outOfRangeSentenceTotal": out_of_range_total,
            "malformedAnchorTotal": malformed_total,
            "unparsedAnchorFragments": unparsed_fragments,
            "invalidChunkIdsTop": [
                {"chunkId": chunk_id, "count": count}
                for chunk_id, count in invalid_ids.most_common(10)
            ],
        },
        "tokens": {
            "promptTokens": prompt_tokens,
            "completionTokens": completion_tokens,
            "totalTokens": total_tokens,
            "recordsWithUsage": usages,
            "avgTotalTokens": round(total_tokens / usages, 1) if usages else None,
            "cacheHitTokens": cache_hits,
            "cacheMissTokens": cache_misses,
            "cacheFieldRecords": cache_records,
            "cacheHitRate": cache_hit_rate,
        },
        "latency": {
            "records": len(latencies),
            "avgMs": average(latencies),
            "medianMs": round(statistics.median(latencies), 1) if latencies else None,
            "p95Ms": percentile(latencies, 0.95),
            "maxMs": round(max(latencies), 1) if latencies else None,
        },
        "refusal": {
            "keywords": refusal_keywords,
            "mode": refusal_mode,
            "nearSubsetDetected": near_detected,
            "nearSubsetBasis": refusal_basis,
            "nearSubsetCount": len(refusal_subset),
            "nearSubsetAnswerAvailable": sum(1 for record in refusal_subset if record["answer"]),
            "hitsInSubset": refusal_hits,
            "hitRateInSubset": ratio(refusal_hits, len(refusal_subset)),
            "hitsAllRecords": refusal_hits_all,
            "hitRateAllRecords": ratio(refusal_hits_all, total),
        },
    }


def normalize_question_key(value: Any) -> str:
    """去掉 stage3c / v0-v1-v2 变体标记，只留跨档位可对齐的题号。"""
    text = clean_text(value)
    if not text:
        return ""
    original = text
    text = re.sub(r"(?i)stage3c", "", text)
    text = re.sub(r"(?i)(?<![a-z0-9])v[012](?![a-z0-9])", "", text)
    text = re.sub(r"[-_]{2,}", "-", text).strip("-_ ")
    return text or original


def question_key_of(record: dict[str, Any], row: dict[str, Any], payload: Any) -> str:
    meta = row.get("meta") if isinstance(row.get("meta"), dict) else {}
    for source in (meta, payload):
        if isinstance(source, dict):
            found = get_by_keys(source, CASE_ID_KEYS)
            if found is not None:
                text = first_text(found)
                if text:
                    return normalize_question_key(text)
    return normalize_question_key(record["task_id"])


def assign_question_keys(
    records: list[dict[str, Any]],
    raw_rows: dict[int, dict[str, Any]],
    payloads: dict[int, Any],
) -> dict[str, dict[str, Any]]:
    """同一 variant 内若 caseId 重复，用 ~2/~3 后缀稳定区分。"""
    sorted_records = sorted(records, key=lambda record: natural_key(record["task_id"]))
    counts: Counter[str] = Counter()
    grouped: dict[str, dict[str, Any]] = {}
    for record in sorted_records:
        row = raw_rows[record["line"]]
        payload = payloads[record["line"]]
        base = question_key_of(record, row, payload) or record["task_id"]
        counts[base] += 1
        key = base if counts[base] == 1 else f"{base}~{counts[base]}"
        grouped[key] = record
    return grouped


def load_stage3c_question_map(path: Path) -> dict[str, str]:
    """从固定上下文输入中补回题面；3C 输出本身不保存 query。"""
    mapping: dict[str, str] = {}
    if not path.is_file():
        return mapping
    with path.open(encoding="utf-8") as handle:
        for line in handle:
            if not line.strip():
                continue
            try:
                row = json.loads(line)
            except json.JSONDecodeError:
                continue
            prompt = str(row.get("user_prompt") or "")
            match = re.search(r"<student_question>(.*?)</student_question>", prompt, re.S)
            question = match.group(1) if match else ""
            question = re.sub(r"^\s*【用户问题】\s*", "", question).strip()
            if not question:
                for candidate in prompt.splitlines():
                    if candidate.startswith("【用户问题】"):
                        question = candidate.replace("【用户问题】", "", 1).strip()
                        break
            if not question:
                continue
            task_id = clean_text(row.get("task_id"))
            if task_id:
                mapping[task_id] = question
            meta = row.get("meta") if isinstance(row.get("meta"), dict) else {}
            for key in CASE_ID_KEYS:
                value = clean_text(meta.get(key))
                if value:
                    mapping[value] = question
    return mapping


def build_blind_groups(
    variant_data: dict[str, dict[str, Any]],
    question_map: dict[str, str] | None = None,
) -> dict[str, Any]:
    available_variants = [
        variant for variant in VARIANTS if variant_data.get(variant, {}).get("records")
    ]
    warnings: list[str] = []
    if len(available_variants) < 2:
        warnings.append(
            "可用档位少于 2 个，无法形成盲比；盲评文件只列出已有答案。"
        )

    per_variant_groups: dict[str, dict[str, dict[str, Any]]] = {}
    for variant in available_variants:
        data = variant_data[variant]
        per_variant_groups[variant] = assign_question_keys(
            data["records"], data["raw_rows"], data["payloads"]
        )

    all_keys: dict[str, None] = {}
    for variant in available_variants:
        for key in per_variant_groups[variant]:
            all_keys.setdefault(key, None)
    union_keys = list(all_keys)

    full_count = sum(
        1
        for key in union_keys
        if all(key in per_variant_groups[variant] for variant in available_variants)
    )
    overlap_count = sum(
        1
        for key in union_keys
        if sum(1 for variant in available_variants if key in per_variant_groups[variant]) >= 2
    )
    counts_equal = len({len(per_variant_groups[variant]) for variant in available_variants}) == 1
    positional_fallback = False

    # 题号完全对不上时（例如 task_id 的变体标记无法归一化），只有各档条数相等才按排序位置回退。
    if (
        len(available_variants) >= 2
        and union_keys
        and full_count == 0
        and overlap_count == 0
        and counts_equal
    ):
        positional_fallback = True
        ordered = {
            variant: sorted(
                variant_data[variant]["records"],
                key=lambda record: natural_key(record["task_id"]),
            )
            for variant in available_variants
        }
        count = len(ordered[available_variants[0]])
        groups = []
        for index in range(count):
            mapping = {
                variant: ordered[variant][index]
                for variant in available_variants
            }
            groups.append({"key": f"POS-{index + 1:04d}", "records": mapping})
        warnings.append(
            "题号无法跨档位对齐，已按 task_id 排序后的位置配对；映射可能错位，请人工抽查题面。"
        )
    else:
        groups = []
        for key in sorted(union_keys, key=natural_key):
            mapping = {
                variant: per_variant_groups[variant][key]
                for variant in available_variants
                if key in per_variant_groups[variant]
            }
            groups.append({"key": key, "records": mapping})
        if full_count < len(union_keys):
            warnings.append(
                f"{len(union_keys) - full_count} 道题缺少至少一个可用档位答案；盲评会显示为不完整题。"
            )

    # 同一题的题目文本应由输入侧保持一致；3C 输出本身无 query，用 source 输入回填。
    for group in groups:
        queries = {
            variant: clean_text(record["question"])
            for variant, record in group["records"].items()
        }
        nonempty = [query for query in queries.values() if query]
        fallback = ""
        if not nonempty and question_map:
            fallback = question_map.get(group["key"], "")
            if not fallback:
                for record in group["records"].values():
                    fallback = question_map.get(record["task_id"], "")
                    if fallback:
                        break
        group["query"] = nonempty[0] if nonempty else fallback
        group["queryConsistent"] = len(set(nonempty)) <= 1
        if not group["queryConsistent"]:
            warnings.append(f"题目 {group['key']} 的 query 在不同档位间不一致，已取首个非空值展示。")

    return {
        "availableVariants": available_variants,
        "groups": groups,
        "warnings": warnings,
        "positionalFallback": positional_fallback,
        "fullCount": full_count,
        "totalCount": len(groups),
    }


def build_blind_assignments(
    groups: list[dict[str, Any]],
    seed: int,
) -> list[dict[str, Any]]:
    assignments: list[dict[str, Any]] = []
    for group in groups:
        variants = sorted(group["records"].keys())
        # 用题号派生随机种子，保证同一输入 + seed 每次得到相同的展示顺序。
        digest = hashlib.sha256(f"{seed}|{group['key']}".encode("utf-8")).hexdigest()
        rng = random.Random(int(digest[:16], 16))
        rng.shuffle(variants)
        labels = list(VARIANT_LABELS[: len(variants)])
        mapping = dict(zip(labels, variants))
        assignments.append(
            {
                "key": group["key"],
                "query": group["query"],
                "queryConsistent": group["queryConsistent"],
                "records": group["records"],
                "labels": labels,
                "mapping": mapping,
                "order": variants,
                "missingVariants": [
                    variant for variant in VARIANTS if variant not in group["records"]
                ],
            }
        )
    return assignments


def truncated_answer(answer: str, max_chars: int) -> tuple[str, bool]:
    if max_chars <= 0 or len(answer) <= max_chars:
        return answer, False
    # 保留头尾，降低“关键结论/引用在末尾被截掉”的风险。
    head_length = max(1, int(max_chars * 0.7))
    tail_length = max(1, max_chars - head_length - 1)
    return answer[:head_length] + "…（中间截断）…" + answer[-tail_length:], True


def build_blind_review_markdown(
    *,
    assignments: list[dict[str, Any]],
    available_variants: list[str],
    created_at: str,
    seed: int,
    max_answer_chars: int,
    warnings: list[str],
    positional_fallback: bool,
) -> str:
    complete = sum(1 for assignment in assignments if not assignment["missingVariants"])
    incomplete = len(assignments) - complete
    lines: list[str] = [
        "# 阶段 3C Prompt 单屏盲评",
        "",
        "> **评审前请勿打开 `stage3c_blind_key.json`；评审完成后再由协调者解盲。**",
        "> 每题下方 A/B/C 为同一题的不同候选答案，展示顺序已按题随机打乱。",
        "> 本文件不包含方案来源、模型名、Token、延迟或缓存信息。",
        "",
        f"- 生成时间：{created_at}",
        f"- 题目数：**{len(assignments)}**；完整题：**{complete}**；缺方案题：**{incomplete}**。",
        f"- 可用方案数：**{len(available_variants)}**；随机种子：`{seed}`。",
        f"- 答案展示：{'不截断' if max_answer_chars <= 0 else f'超过 {max_answer_chars} 字时中间截断，完整原文在原始 JSONL'}。",
        "- 评分建议：5 = 明显更好，1 = 明显更差；可只填写“更优方案”和“理由”。",
        "",
    ]
    for warning in warnings:
        # 盲评文件里只放不会暴露档位名的提示；真实档位信息只进盲评键。
        if "档位" in warning or re.search(r"(?i)(?<![a-z0-9])v[012](?![a-z0-9])", warning):
            continue
        lines.append(f"> 注意：{warning}")
    if positional_fallback:
        lines.append("> 注意：题号采用排序位置回退配对，请先抽查题面是否一致。")
    lines += [
        "",
        "## 评审总表",
        "",
        "| 题号 | 问题（截断） | 更优方案 | 主要理由 |",
        "| --- | --- | --- | --- |",
    ]
    for index, assignment in enumerate(assignments, start=1):
        query = md_cell(assignment["query"] or "（题目文本未提供）", 60)
        lines.append(f"| Q{index:03d} | {query} |  |  |")

    for index, assignment in enumerate(assignments, start=1):
        query = assignment["query"] or "（题目文本未在 meta/parsed_json 中找到，请按题号定位）"
        lines += [
            "",
            f"## Q{index:03d} · 定位键 {code_span(assignment['key'])}",
            "",
            f"**问题**：{query}",
            "",
        ]
        if len(assignment["labels"]) == 1:
            lines += ["> 该题只有 1 个可用方案，无法盲比；请记录缺失情况。", ""]
        for label in assignment["labels"]:
            record = assignment["records"][assignment["mapping"][label]]
            answer = record["answer"]
            lines.append(f"**方案 {label}**")
            if not answer:
                lines.append("")
                lines.append("> （该方案无可用答案）")
            else:
                display, truncated = truncated_answer(answer, max_answer_chars)
                lines.extend(blockquote_text(display))
                if truncated:
                    lines.append(f"> （已截断展示，完整答案共 {record['answer_chars']} 字。）")
            lines.append("")
        score_cells = "　".join(f"{label}__" for label in assignment["labels"])
        lines += [
            f"**评分**：事实 {score_cells} ｜ 引用 {score_cells} ｜ 缺证边界 {score_cells} ｜ 可读性 {score_cells}",
            "",
            "**更优方案**：____　**理由**：________________________________________",
        ]

    lines += [
        "",
        "## 使用边界",
        "",
        "- 本文件只用于 Prompt 档位盲评，不替代人工事实核查或产品验收。",
        "- 若题目或答案明显缺字、串题，请直接标注“无效”，不要凭印象补全。",
        "- 真实映射与确定性指标保存在 `stage3c_blind_key.json`，评审期间不要打开。",
        "",
    ]
    return "\n".join(lines)


def scan_variant_tokens(text: str) -> dict[str, Any]:
    pattern = re.compile(r"(?i)(?<![a-z0-9])v[012](?![a-z0-9])")
    line_numbers: list[int] = []
    count = 0
    for line_number, line in enumerate(text.splitlines(), start=1):
        matches = pattern.findall(line)
        if matches:
            count += len(matches)
            if len(line_numbers) < 20:
                line_numbers.append(line_number)
    return {"count": count, "sampleLines": line_numbers}


def build_blind_key(
    *,
    created_at: str,
    seed: int,
    args: argparse.Namespace,
    variant_data: dict[str, dict[str, Any]],
    assignments: list[dict[str, Any]],
    available_variants: list[str],
    chunk_index: dict[str, Any] | None,
    chunk_stats: dict[str, Any],
    warnings: list[str],
    positional_fallback: bool,
    blind_markdown: str,
) -> dict[str, Any]:
    inputs: dict[str, Any] = {}
    metrics: dict[str, Any] = {}
    for variant in VARIANTS:
        data = variant_data.get(variant, {})
        load = data.get("load", {})
        inputs[variant] = {
            "path": str(data.get("path", "")),
            "exists": bool(load.get("exists")),
            "sha256": load.get("sha256", ""),
            "nonblankLines": load.get("nonblank_lines", 0),
            "invalidJsonLines": load.get("invalid_json", 0),
            "nonObjectLines": load.get("non_object", 0),
            "duplicateTaskIds": data.get("duplicates", 0),
            "missingTaskId": data.get("missing_task_id", 0),
            "validRecords": len(data.get("records", [])),
            "issues": load.get("issues", []),
            "issueCount": load.get("issue_count", 0),
        }
        if data.get("metrics") is not None:
            metrics[variant] = data["metrics"]
        else:
            metrics[variant] = {
                "variant": variant,
                "available": False,
                "records": 0,
                "error": "MISSING_OR_EMPTY_INPUT",
            }

    questions = []
    for index, assignment in enumerate(assignments, start=1):
        labels = assignment["labels"]
        mapping = assignment["mapping"]
        task_ids = {
            label: assignment["records"][mapping[label]]["task_id"]
            for label in labels
        }
        answer_chars = {
            label: assignment["records"][mapping[label]]["answer_chars"]
            for label in labels
        }
        citation = {
            label: {
                "strictAnchors": len(assignment["records"][mapping[label]]["anchors"]["strict"]),
                "validChunkAnchors": len(assignment["records"][mapping[label]]["anchors"]["valid"]),
                "invalidChunkAnchors": len(assignment["records"][mapping[label]]["anchors"]["invalid"]),
            }
            for label in labels
        }
        refusal = {
            label: assignment["records"][mapping[label]]["refusal_hit"]
            for label in labels
        }
        questions.append(
            {
                "number": index,
                "questionKey": assignment["key"],
                "question": assignment["query"],
                "queryConsistent": assignment["queryConsistent"],
                "labels": labels,
                "order": assignment["order"],
                "mapping": mapping,
                "taskIds": task_ids,
                "answerChars": answer_chars,
                "citation": citation,
                "refusalHit": refusal,
                "missingVariants": assignment["missingVariants"],
            }
        )

    leak_scan = scan_variant_tokens(blind_markdown)
    if leak_scan["count"]:
        warnings = list(warnings) + [
            "盲评 Markdown 出现疑似档位记号（可能来自题目或答案正文），请人工确认不是模板泄漏。"
        ]

    return {
        "schemaVersion": "stage3c-blind-key-v1",
        "generatedAt": created_at,
        "warning": "本文件包含真实档位映射；评审完成前不要向评审者展示。",
        "seed": seed,
        "outputs": {
            "blindReview": str(args.blind_output),
            "blindKey": str(args.blind_key),
            "auditReview": str(args.audit_output),
        },
        "inputs": inputs,
        "chunks": {
            "path": str(args.chunks),
            "exists": bool(chunk_stats.get("exists")),
            "sha256": chunk_stats.get("sha256", ""),
            "chunkCount": chunk_stats.get("chunks", 0),
            "invalidJsonLines": chunk_stats.get("invalid_json", 0),
            "missingChunkIdLines": chunk_stats.get("missing_chunk_id", 0),
            "issues": chunk_stats.get("issues", []),
            "issueCount": chunk_stats.get("issue_count", 0),
        },
        "metrics": metrics,
        "questions": questions,
        "warnings": warnings,
        "positionalFallback": positional_fallback,
        "leakScan": leak_scan,
        "definitions": {
            "citationCompliance": (
                "答案中至少出现一个严格 [chunkId#S数字] 锚点，且 chunkId 存在于 chunks_2025.jsonl；"
                "formatComplianceRate 只看格式，chunkComplianceRate 同时核验 chunkId 真实性。"
            ),
            "answerChars": "答案去除空白后的字符数，包含标点与引用锚点；avgAnswerCjkChars 只数中文字符。",
            "cacheHitRate": "sum(prompt_cache_hit_tokens) / sum(prompt_tokens)，与阶段 2 报告口径一致。",
            "refusalHit": "答案命中固定拒答关键词；默认 any 模式，--refusal-mode all 可要求全部关键词。",
            "nearOodSubset": (
                "优先取 meta 中近域/缺证/应拒答标记；识别不到时退化为全部记录，"
                "并在 metrics.refusal.nearSubsetBasis 标注 ALL_FALLBACK_NO_NEAR_OOD_METADATA。"
            ),
        },
    }


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(
        description="阶段 3 后处理：假绿灯审计复核 + Prompt 盲评（纯离线）"
    )
    parser.add_argument(
        "--output-dir",
        type=Path,
        default=DEFAULT_OUTPUT_DIR,
        help=f"默认输出目录（默认 {DEFAULT_OUTPUT_DIR}）",
    )
    parser.add_argument(
        "--audit-input",
        type=Path,
        help="stage3a 自动审计 JSONL；默认 <output-dir>/stage3a_auto_audit_draft.jsonl",
    )
    parser.add_argument(
        "--audit-output",
        type=Path,
        help="假绿灯复核 Markdown；默认 <output-dir>/stage3a_fake_green_review.md",
    )
    parser.add_argument(
        "--v0-input",
        type=Path,
        help="stage3c V0 JSONL；默认 <output-dir>/stage3c_v0.jsonl",
    )
    parser.add_argument(
        "--v1-input",
        type=Path,
        help="stage3c V1 JSONL；默认 <output-dir>/stage3c_v1.jsonl",
    )
    parser.add_argument(
        "--v2-input",
        type=Path,
        help="stage3c V2 JSONL；默认 <output-dir>/stage3c_v2.jsonl",
    )
    parser.add_argument(
        "--blind-output",
        type=Path,
        help="盲评 Markdown；默认 <output-dir>/stage3c_prompt_blind_review.md",
    )
    parser.add_argument(
        "--blind-key",
        type=Path,
        help="盲评映射键 JSON；默认 <output-dir>/stage3c_blind_key.json",
    )
    parser.add_argument(
        "--chunks",
        type=Path,
        default=DEFAULT_CHUNKS,
        help=f"引用真实性核验用 chunks JSONL（默认 {DEFAULT_CHUNKS}）",
    )
    parser.add_argument("--seed", type=int, default=20261204, help="盲评顺序随机种子")
    parser.add_argument("--top-evidence", type=int, default=5, help="每条审计记录最多展示的引文数")
    parser.add_argument("--max-tags", type=int, default=20, help="失败标签频次表最多展示数")
    parser.add_argument("--pass-preview", type=int, default=50, help="PASS 抽查表最多展示数；0 关闭")
    parser.add_argument(
        "--max-answer-chars",
        type=int,
        default=1200,
        help="盲评中每个答案最多展示字符数；0 表示不截断",
    )
    parser.add_argument(
        "--refusal-keywords",
        default=",".join(DEFAULT_REFUSAL_KEYWORDS),
        help="拒答关键词，逗号/分号分隔；默认覆盖常见证据不足+人工渠道句式",
    )
    parser.add_argument(
        "--refusal-mode",
        choices=("any", "all"),
        default="any",
        help="any=命中任一关键词；all=必须命中全部关键词（用于精确固定模板）",
    )
    args = parser.parse_args(argv)

    for name in ("top_evidence", "max_tags", "pass_preview", "max_answer_chars"):
        if getattr(args, name) < 0:
            parser.error(f"--{name.replace('_', '-')} 不能为负数")

    base = args.output_dir.expanduser()
    if not base.is_absolute():
        base = (Path.cwd() / base).resolve()
    args.output_dir = base
    args.audit_input = (args.audit_input or base / "stage3a_auto_audit_draft.jsonl").expanduser().resolve()
    args.audit_output = (args.audit_output or base / "stage3a_fake_green_review.md").expanduser().resolve()
    args.v0_input = (args.v0_input or base / "stage3c_v0.jsonl").expanduser().resolve()
    args.v1_input = (args.v1_input or base / "stage3c_v1.jsonl").expanduser().resolve()
    args.v2_input = (args.v2_input or base / "stage3c_v2.jsonl").expanduser().resolve()
    args.blind_output = (
        args.blind_output or base / "stage3c_prompt_blind_review.md"
    ).expanduser().resolve()
    args.blind_key = (args.blind_key or base / "stage3c_blind_key.json").expanduser().resolve()
    args.chunks = args.chunks.expanduser().resolve()
    args.refusal_keywords_list = parse_keywords(args.refusal_keywords)
    return args


def ensure_outputs_do_not_overwrite_inputs(args: argparse.Namespace) -> str | None:
    inputs = {
        args.audit_input,
        args.v0_input,
        args.v1_input,
        args.v2_input,
        args.chunks,
    }
    outputs = {args.audit_output, args.blind_output, args.blind_key}
    conflicts = sorted(str(path) for path in inputs & outputs)
    if conflicts:
        return "输出路径与输入路径相同，拒绝覆盖源数据：" + "；".join(conflicts)
    return None


def main(argv: list[str] | None = None) -> int:
    args = parse_args(argv)
    created_at = utc_now()
    conflict = ensure_outputs_do_not_overwrite_inputs(args)
    if conflict:
        print(f"[report-stage3] 失败：{conflict}")
        return 2

    status = 0
    warnings: list[str] = []

    # ---------- 3A：假绿灯审计草稿 ----------
    audit_items, audit_load = read_jsonl(args.audit_input)
    audit_records_raw, audit_duplicates, audit_missing_task_id = dedupe_rows(audit_items)
    if not audit_load["exists"]:
        warnings.append(f"缺少 stage3a 输入：{args.audit_input}")
        status = 1
    elif not audit_records_raw:
        warnings.append(f"stage3a 输入没有有效记录：{args.audit_input}")
        status = 1
    audit_markdown, audit_summary = build_audit_report(
        audit_path=args.audit_input,
        load_stats=audit_load,
        items=audit_records_raw,
        duplicates=audit_duplicates,
        missing_task_id=audit_missing_task_id,
        created_at=created_at,
        top_evidence=args.top_evidence,
        max_tags=args.max_tags,
        pass_preview=args.pass_preview,
    )
    try:
        write_text_file(args.audit_output, audit_markdown)
    except OSError as exc:
        print(f"[report-stage3] 无法写入审计复核文件 {args.audit_output}：{exc}")
        return 2

    # ---------- 3C：确定性指标 + 盲评 ----------
    chunk_index, chunk_stats = load_chunk_index(args.chunks)
    if chunk_index is None:
        warnings.append(
            "chunks 索引不可用：引用只能统计格式，不能核验 chunkId 真实性。"
        )
        status = 1

    variant_paths = {"v0": args.v0_input, "v1": args.v1_input, "v2": args.v2_input}
    variant_data: dict[str, dict[str, Any]] = {}
    for variant, path in variant_paths.items():
        items, load = read_jsonl(path)
        records_raw, duplicates, missing_task_id = dedupe_rows(items)
        if not load["exists"]:
            warnings.append(f"缺少 stage3c {variant.upper()} 输入：{path}")
            status = 1
        elif not records_raw:
            warnings.append(f"stage3c {variant.upper()} 输入没有有效记录：{path}")
            status = 1

        raw_rows: dict[int, dict[str, Any]] = {}
        payloads: dict[int, Any] = {}
        records: list[dict[str, Any]] = []
        for item in records_raw:
            payload, _payload_kind = parsed_payload(item["row"])
            raw_rows[item["line"]] = item["row"]
            payloads[item["line"]] = payload
            records.append(
                build_variant_record(
                    item,
                    variant,
                    chunk_index,
                    args.refusal_keywords_list,
                    args.refusal_mode,
                )
            )
        metrics = (
            compute_variant_metrics(
                variant,
                records,
                chunk_index,
                args.refusal_keywords_list,
                args.refusal_mode,
            )
            if records
            else None
        )
        variant_data[variant] = {
            "variant": variant,
            "path": path,
            "load": load,
            "records": records,
            "raw_rows": raw_rows,
            "payloads": payloads,
            "duplicates": len(duplicates),
            "missing_task_id": missing_task_id,
            "metrics": metrics,
        }

    group_data = build_blind_groups(
        variant_data,
        load_stage3c_question_map(args.output_dir.parent / "inputs" / "stage3c_v0.jsonl"),
    )
    assignments = build_blind_assignments(group_data["groups"], args.seed)
    blind_markdown = build_blind_review_markdown(
        assignments=assignments,
        available_variants=group_data["availableVariants"],
        created_at=created_at,
        seed=args.seed,
        max_answer_chars=args.max_answer_chars,
        warnings=group_data["warnings"],
        positional_fallback=group_data["positionalFallback"],
    )
    blind_key = build_blind_key(
        created_at=created_at,
        seed=args.seed,
        args=args,
        variant_data=variant_data,
        assignments=assignments,
        available_variants=group_data["availableVariants"],
        chunk_index=chunk_index,
        chunk_stats=chunk_stats,
        warnings=group_data["warnings"] + warnings,
        positional_fallback=group_data["positionalFallback"],
        blind_markdown=blind_markdown,
    )
    try:
        write_text_file(args.blind_output, blind_markdown)
        write_json_file(args.blind_key, blind_key)
    except OSError as exc:
        print(f"[report-stage3] 无法写入盲评文件：{exc}")
        return 2

    console_summary = {
        "auditReport": str(args.audit_output),
        "blindReview": str(args.blind_output),
        "blindKey": str(args.blind_key),
        "audit": audit_summary,
        "stage3c": {
            variant: (
                {
                    "records": data["metrics"]["records"],
                    "answerAvailable": data["metrics"]["answerAvailable"],
                    "avgAnswerChars": data["metrics"]["avgAnswerChars"],
                    "citationFormatRate": data["metrics"]["citation"]["formatComplianceRate"],
                    "citationChunkRate": data["metrics"]["citation"]["chunkComplianceRate"],
                    "refusalHitRate": data["metrics"]["refusal"]["hitRateInSubset"],
                    "refusalSubsetBasis": data["metrics"]["refusal"]["nearSubsetBasis"],
                    "totalTokens": data["metrics"]["tokens"]["totalTokens"],
                    "cacheHitRate": data["metrics"]["tokens"]["cacheHitRate"],
                    "avgLatencyMs": data["metrics"]["latency"]["avgMs"],
                }
                if data["metrics"] is not None
                else {"available": False}
            )
            for variant, data in variant_data.items()
        },
        "warnings": warnings,
        "status": status,
    }
    print(json.dumps(console_summary, ensure_ascii=False, indent=2))
    return status


if __name__ == "__main__":
    raise SystemExit(main())
