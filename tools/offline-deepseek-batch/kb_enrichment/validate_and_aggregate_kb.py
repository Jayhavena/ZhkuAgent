#!/usr/bin/env python3
# -*- coding: utf-8 -*-
"""K1/K2/K4 知识工程产物的确定性校验、去幻觉与聚合脚本。

设计约束（与会话 B 契约一致）：
- 只读输入；只写 --outputs-dir / --kb-dir/outputs 或 --fixture-out。
- 输出必须可重复：默认不写生成时间；只有显式 --timestamp/SOURCE_DATE_EPOCH 才写。
- 所有统计均来自实际扫描/校验，不做估算；无法验证的证据显式标 false。
- 不读取、不打印任何密钥；不执行 git 写操作（清单只读 git rev-parse）。

退出码：
  0  成功
  2  参数/输入错误（缺文件、JSONL 基线损坏等）
  3  输入可读但没有任何可用产物（全部被校验丢弃）
  1  未预期内部错误
"""

from __future__ import annotations

import argparse
import hashlib
import json
import math
import os
import re
import stat
import subprocess
import sys
import unicodedata
from collections import Counter, defaultdict
from datetime import datetime, timezone
from decimal import Decimal, InvalidOperation
from pathlib import Path
from typing import Any, Iterable, Sequence

# ---------------------------------------------------------------------------
# 路径与常量
# ---------------------------------------------------------------------------

SCRIPT_PATH = Path(__file__).resolve()
REPO_ROOT = SCRIPT_PATH.parents[3]
SCRIPT_REL = "tools/offline-deepseek-batch/kb_enrichment/validate_and_aggregate_kb.py"

DEFAULT_KB_DIR = REPO_ROOT / "tools" / "offline-deepseek-batch" / "kb_enrichment"
DEFAULT_PROMPTS_DIR = REPO_ROOT / "tools" / "offline-deepseek-batch" / "prompts" / "kb_enrichment"
DEFAULT_ARTIFACTS_DIR = REPO_ROOT / "artifacts" / "deepseek-batch-20261204" / "kb_enrichment"
DEFAULT_CHUNKS = REPO_ROOT / "artifacts" / "deepseek-batch-20261204" / "inputs" / "chunks_2025.jsonl"
DEFAULT_QUERIES = (
    REPO_ROOT / "artifacts" / "deepseek-batch-20261204" / "outputs" / "offline_retrieval_queries_2025.jsonl"
)

K1_OUTPUT_JSON = "campus_synonym_lexicon_v1.json"
K1_OUTPUT_MD = "k1_synonym_report.md"
K2_OUTPUT_JSONL = "numeric_hard_facts_v1.jsonl"
K2_OUTPUT_RADAR = "numeric_collision_radar.json"
K2_OUTPUT_MD = "k2_numeric_radar_report.md"
K4_OUTPUT_JSON = "dynamic_out_of_scope_taxonomy_v1.json"
K4_OUTPUT_MD = "k4_refusal_whitelist_spec.md"
MANIFEST_JSON = "KB_ENRICHMENT_MANIFEST.json"
MANIFEST_MD = "KB_ENRICHMENT_REPORT.md"

DEFAULT_GLOBS = {
    "k1": ["k1_raw*.jsonl"],
    "k2": ["k2_raw*.jsonl"],
    "k4": ["k4_raw*.jsonl"],
}
DEFAULT_INPUT_EXCLUDE_MARKERS = ("smoke", "fixture", "test", "probe", "dryrun", "dry_run")

REVIEW_STATUS = "AI_DRAFT_PENDING_HUMAN_REVIEW"
UNCATEGORIZED = "未分类"

# K1 字段别名：不同批次提示词可能使用 natural/snake/camel 命名，校验逻辑保持单一入口。
K1_ITEM_KEYS = ("mappings", "items", "pairs", "synonyms", "results", "entries", "terms", "data")
K1_FORMAL_KEYS = (
    "formalTerm", "formal_term", "formal", "standardTerm", "standard_term",
    "canonicalTerm", "canonical_term", "officialTerm", "official_term",
    "规范词", "正式术语", "标准术语",
)
K1_COLLOQUIAL_KEYS = (
    "colloquialTerm", "colloquial_term", "colloquial", "studentTerm", "student_term",
    "informalTerm", "informal_term", "口语", "口语说法", "学生说法", "俗称",
)
K1_EVIDENCE_CLAUSE_KEYS = (
    "evidenceInClause", "evidence_in_clause", "clauseEvidence", "clause_evidence",
    "evidenceClause", "quoteInClause", "quote_in_clause", "条款证据", "原文证据",
)
K1_EVIDENCE_QUERY_KEYS = (
    "evidenceInQuery", "evidence_in_query", "queryEvidence", "query_evidence",
    "evidenceQuery", "quoteInQuery", "quote_in_query", "问法证据", "问句证据",
)
K1_CATEGORY_KEYS = ("category", "categoryName", "category_name", "synonymType", "type", "类别", "大类")

# K2 字段别名。
K2_ITEM_KEYS = ("facts", "items", "numericFacts", "numeric_facts", "numbers", "results", "entries", "data")
K2_SENTENCE_INDEX_KEYS = ("sentenceIndex", "sentence_index", "sentenceIdx", "sentence_idx", "sentenceNo", "sentence_no")
K2_RAW_VALUE_KEYS = (
    "rawValue", "raw_value", "valueText", "value_text", "value", "number", "threshold",
    "原文数值", "数值", "阈值",
)
K2_FIELD_KEYS = ("field", "fieldName", "field_name", "metricLabel", "metric_label", "name", "字段", "指标名称")
K2_METRIC_KEYS = ("metricType", "metric_type", "metric", "metricKey", "metric_key", "指标", "指标类型")
K2_UNIT_KEYS = ("unit", "unitText", "unit_text", "单位")
K2_OPERATOR_KEYS = ("operator", "op", "comparison", "comparator", "比较符", "运算符")
K2_VALUE_TYPE_KEYS = ("valueType", "value_type", "limitType", "limit_type", "boundType", "bound_type", "类型")
K2_SCOPE_KEYS = (
    "subjectScope", "subject_scope", "applicableScope", "applicable_scope",
    "scope", "target", "适用对象", "适用范围",
)
K2_CONDITION_KEYS = (
    "conditionContext", "condition_context", "condition", "precondition",
    "触发前提", "适用条件", "条件",
)
K2_POLARITY_KEYS = ("polarity", "direction", "方向", "极性")

# K4 字段别名。
K4_CATEGORY_KEYS = (
    "category", "categoryName", "category_name", "categoryLabel", "category_label",
    "大类", "类别", "name", "label", "type",
)
K4_PHRASE_LIST_KEYS = (
    "studentTriggerPhrases", "student_trigger_phrases", "triggerPhrases", "trigger_phrases",
    "phrases", "studentQuestions", "student_questions", "triggers", "学生触发词", "学生问法",
)
K4_PHRASE_TEXT_KEYS = (
    "phrase", "text", "trigger", "studentTriggerPhrase", "student_trigger_phrase",
    "question", "value", "短语", "触发词",
)
K4_CHUNK_KEYS = ("chunkIds", "chunk_ids", "chunkId", "chunk_id", "chunks", "slices", "切片")
K4_REFUSAL_KEYS = (
    "refusalTemplates", "refusal_templates", "refusalExamples", "refusal_examples",
    "cannedRefusals", "canned_refusals", "拒答模板", "拒答话术",
)

# K2 枚举规范化。metricType 是开放词表，不做枚举拒绝；operator/unit/valueType/polarity 做标记。
OPERATOR_ALIASES = {
    "<=": "<=", "≤": "<=", "＜=": "<=", "不高于": "<=", "不超过": "<=", "不得超过": "<=",
    "至多": "<=", "最多": "<=", "上限": "<=", "以内": "<=",
    ">=": ">=", "≥": ">=", "＞=": ">=", "不低于": ">=", "不得低于": ">=", "不少于": ">=",
    "至少": ">=", "最低": ">=", "下限": ">=", "以上": ">=",
    "<": "<", "＜": "<", "低于": "<", "少于": "<", "小于": "<", "LT": "<",
    ">": ">", "＞": ">", "高于": ">", "多于": ">", "大于": ">", "GT": ">",
    "=": "=", "==": "=", "＝": "=", "等于": "=", "为": "=", "EQ": "=",
    "!=": "!=", "≠": "!=", "不等于": "!=",
    "BETWEEN": "BETWEEN", "RANGE": "BETWEEN", "~": "BETWEEN", "～": "BETWEEN",
    "-": "BETWEEN", "—": "BETWEEN", "–": "BETWEEN", "至": "BETWEEN", "到": "BETWEEN",
    "之间": "BETWEEN", "区间": "BETWEEN", "范围": "BETWEEN",
    "GTE": ">=", "LTE": "<=", "APPROX": "APPROX",
}
VALUE_TYPE_ALIASES = {
    "MAX": "MAX", "UPPER_BOUND": "MAX", "UPPER": "MAX", "上限": "MAX", "最高": "MAX",
    "不超过": "MAX", "至多": "MAX", "最多": "MAX", "最大": "MAX",
    "MIN": "MIN", "LOWER_BOUND": "MIN", "LOWER": "MIN", "下限": "MIN", "最低": "MIN",
    "不少于": "MIN", "至少": "MIN", "最小": "MIN",
    "RANGE": "RANGE", "BETWEEN": "RANGE", "区间": "RANGE", "范围": "RANGE",
    "EXACT": "EXACT", "EQUAL": "EXACT", "精确": "EXACT", "等于": "EXACT",
    "APPROX": "APPROX", "APPROXIMATE": "APPROX", "约": "APPROX", "大概": "APPROX",
}
UNIT_ALIASES = {
    "人": "人", "名": "人", "位": "人", "个人": "人",
    "学分": "学分", "分": "分", "学时": "学时", "小时": "小时", "h": "小时",
    "%": "%", "％": "%", "百分比": "%",
    "元": "元", "年": "年", "月": "月", "日": "日", "天": "天", "周": "周",
    "次": "次", "门": "门", "项": "项", "篇": "篇", "个": "个",
    "OTHER": "OTHER", "其他": "OTHER", "其它": "OTHER",
}
POLARITY_ALIASES = {
    "REQUIRED": "REQUIRED", "MUST": "REQUIRED", "必须": "REQUIRED", "应当": "REQUIRED",
    "FORBIDDEN": "FORBIDDEN", "MUST_NOT": "FORBIDDEN", "禁止": "FORBIDDEN", "不得": "FORBIDDEN",
    "ALLOWED": "ALLOWED", "MAY": "ALLOWED", "可以": "ALLOWED", "允许": "ALLOWED",
}

METRIC_ALIASES = {
    "elective_headcount": "elective_headcount",
    "elective_enrollment": "elective_headcount",
    "course_enrollment": "elective_headcount",
    "enrollment_headcount": "elective_headcount",
    "enrollment": "elective_headcount",
    "选修人数": "elective_headcount",
    "选课人数": "elective_headcount",
    "开课人数": "elective_headcount",
    "公选人数": "elective_headcount",
    "选课人数范围": "elective_headcount",
    "credit_limit": "credit_limit",
    "max_credits": "credit_limit",
    "credit_cap": "credit_limit",
    "semester_credit_limit": "credit_limit",
    "学分上限": "credit_limit",
    "选课学分上限": "credit_limit",
    "最高学分": "credit_limit",
    "teaching_hours": "teaching_hours",
    "class_hours": "teaching_hours",
    "学时": "teaching_hours",
    "授课学时": "teaching_hours",
    "class_size_limit": "class_size_limit",
    "class_size": "class_size_limit",
    "class_capacity": "class_size_limit",
    "班级人数": "class_size_limit",
    "教学班人数": "class_size_limit",
    "教学班规模": "class_size_limit",
}
ELECTIVE_METRICS = {"elective_headcount"}
ELECTIVE_SCOPE_HINTS = ("公选", "选修", "选课", "教学班", "课程")

DOMAIN_KEYWORDS = (
    "公共选修", "通识教育", "专业选修", "学科基础", "课程", "教学班", "选课", "选修", "必修",
    "公选", "人数", "开课", "学分", "学时", "成绩", "考试", "考核", "重修", "补考", "缓考",
    "毕业", "学位", "学籍", "转专业", "休学", "复学", "退学", "处分", "奖学金", "助学金",
    "贷款", "学费", "住宿", "实习", "论文", "答辩", "推免", "研究生", "本科生", "专科生",
)

RISK_ORDER = {"HIGH": 0, "MEDIUM": 1, "LOW": 2}
# 全量手册可能产生大量低风险笛卡尔对；HIGH/MEDIUM 全保留，LOW 每指标限量，避免产物无界。
LOW_RISK_PAIR_CAP_PER_METRIC = 500

INVALID_REASON_LABELS = {
    "empty_line": "空行",
    "invalid_json": "JSON 解析失败",
    "not_object": "行对象不是 JSON 对象",
    "parsed_json_empty": "parsed_json 为空",
    "parsed_json_not_object": "parsed_json 不是对象/数组",
    "unrecognized_shape": "无法识别 parsed_json 结构",
    "missing_task_id": "缺少 task_id",
    "missing_chunk_id": "缺少 chunkId",
    "unknown_chunk_id": "chunkId 不在 chunks_2025",
    "missing_formal_term": "缺少 formalTerm",
    "missing_colloquial_term": "缺少 colloquialTerm",
    "identity_mapping": "恒等映射（colloquialTerm == formalTerm）",
    "formal_term_not_in_clause": "formalTerm 不在条款原文（幻觉）",
    "sentence_index_invalid": "sentenceIndex 非法/越界",
    "raw_value_empty": "rawValue 为空",
    "raw_value_not_verbatim": "rawValue 不在原句（幻觉/改写）",
    "raw_value_non_numeric": "rawValue 不含数字",
    "unknown_chunk": "chunkId 不在 chunks_2025",
}


class InputError(Exception):
    """输入缺失或基线文件损坏；调用方应返回退出码 2。"""


class NoDataError(Exception):
    """输入可读但校验后无任何可用数据；调用方应返回退出码 3。"""


# ---------------------------------------------------------------------------
# 通用工具
# ---------------------------------------------------------------------------


def eprint(*args: Any) -> None:
    print(*args, file=sys.stderr)


def reject_json_constant(value: str) -> None:
    raise ValueError(f"non-finite JSON constant: {value}")


def strict_json_loads(text: str) -> Any:
    return json.loads(text, parse_constant=reject_json_constant)


def pretty_json(obj: Any) -> bytes:
    # allow_nan=False 与契约“不得写 NaN/Infinity”一致。
    return (json.dumps(obj, ensure_ascii=False, indent=2, allow_nan=False) + "\n").encode("utf-8")


def jsonl_line(obj: Any) -> bytes:
    return (
        json.dumps(obj, ensure_ascii=False, sort_keys=True, separators=(",", ":"), allow_nan=False) + "\n"
    ).encode("utf-8")


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as fh:
        for block in iter(lambda: fh.read(1024 * 1024), b""):
            h.update(block)
    return h.hexdigest()


def line_count_bytes(data: bytes) -> int:
    if not data:
        return 0
    return data.count(b"\n") + (0 if data.endswith(b"\n") else 1)


def rel_display(path: Path) -> str:
    try:
        return path.resolve().relative_to(REPO_ROOT).as_posix()
    except ValueError:
        return path.resolve().as_posix()


def file_info(path: Path) -> dict[str, Any]:
    data = path.read_bytes()
    return {
        "path": rel_display(path),
        "bytes": len(data),
        "lines": line_count_bytes(data),
        "sha256": sha256_bytes(data),
    }


def get_field(mapping: Any, names: Sequence[str], default: Any = None) -> Any:
    """按别名取字段，先精确后大小写不敏感；空字符串视为缺失。"""
    if not isinstance(mapping, dict):
        return default
    for name in names:
        if name in mapping:
            value = mapping[name]
            if value is not None and value != "":
                return value
    lowered = {str(k).lower(): v for k, v in mapping.items() if isinstance(k, str)}
    for name in names:
        value = lowered.get(name.lower())
        if value is not None and value != "":
            return value
    return default


def as_text(value: Any) -> str:
    if value is None or isinstance(value, bool):
        return ""
    if isinstance(value, float):
        if not math.isfinite(value):
            return ""
        if value.is_integer():
            return str(int(value))
        return format(value, ".15g")
    if isinstance(value, int):
        return str(value)
    if isinstance(value, str):
        return value.strip()
    return ""


def format_number(value: Any) -> str:
    return as_text(value)


def normalize_display(text: str) -> str:
    """NFKC + 折叠空白，仅用于分类/去重键，不用于条款逐字校验。"""
    text = unicodedata.normalize("NFKC", text)
    return re.sub(r"\s+", " ", text).strip()


def normalize_space(text: str) -> str:
    """只折叠空白，保留中文全角标点；用于短语/拒答模板的展示文本。"""
    return re.sub(r"\s+", " ", text).strip()


def normalize_ws(text: str) -> str:
    """忽略全角/半角空白（K2 rawValue 逐字校验口径）。"""
    return "".join(
        ch for ch in text
        if not ch.isspace() and ch not in ("\u200b", "\u200c", "\u200d", "\ufeff")
    )


def category_key(text: str) -> str:
    text = normalize_display(text).lower()
    return re.sub(r"[^\w\u4e00-\u9fff]+", "", text)


def md_escape(value: Any, max_len: int | None = None) -> str:
    text = "" if value is None else str(value)
    text = text.replace("\r", "").replace("\n", "<br>").replace("|", "\\|")
    if max_len is not None and len(text) > max_len:
        text = text[: max_len - 1] + "…"
    return text


def truncate(text: str, max_len: int) -> str:
    return text if len(text) <= max_len else text[: max_len - 1] + "…"


def pct(numerator: int, denominator: int) -> str:
    if denominator <= 0:
        return "n/a"
    return f"{numerator / denominator * 100:.2f}%"


def sorted_counter(counter: Counter) -> dict[str, int]:
    return {str(k): int(v) for k, v in sorted(counter.items(), key=lambda kv: (-kv[1], str(kv[0])))}


def serialize_stats(stats: Counter) -> dict[str, int | float]:
    """计数保持 int，比率保留浮点；不能一律 int()，否则覆盖率/通过率会被截断为 0。"""
    result: dict[str, int | float] = {}
    for key, value in sorted(stats.items()):
        if isinstance(value, float):
            result[key] = round(value, 6)
        else:
            result[key] = int(value)
    return result


def ensure_stat_keys(stats: Counter, keys: Sequence[str]) -> None:
    """把约定统计字段补 0，保证产物 schema 不因某类异常未出现而缺键。"""
    for key in keys:
        stats.setdefault(key, 0)


def resolve_timestamp(value: str | None) -> str | None:
    """默认返回 None 以保证同输入同输出；显式请求时才写时间。"""
    if value == "now":
        return datetime.now(timezone.utc).isoformat().replace("+00:00", "Z")
    if value:
        return value
    epoch = os.environ.get("SOURCE_DATE_EPOCH")
    if epoch:
        try:
            return datetime.fromtimestamp(int(epoch), tz=timezone.utc).isoformat().replace("+00:00", "Z")
        except (ValueError, OSError):
            return None
    return None


def read_git_head() -> tuple[str | None, bool]:
    try:
        proc = subprocess.run(
            ["git", "rev-parse", "--short", "HEAD"],
            cwd=str(REPO_ROOT),
            capture_output=True,
            text=True,
            timeout=5,
            check=False,
        )
        if proc.returncode == 0:
            return proc.stdout.strip(), True
        return None, False
    except (OSError, subprocess.SubprocessError):
        return None, False


def generation_block(
    target: str,
    input_files: Sequence[Path],
    timestamp: str | None,
    extra: dict[str, Any] | None = None,
) -> dict[str, Any]:
    git_head, git_available = read_git_head()
    block: dict[str, Any] = {
        "target": target,
        "generatedBy": SCRIPT_REL,
        "generatedAtUtc": timestamp,
        "timestampPolicy": "null unless --timestamp or SOURCE_DATE_EPOCH is provided",
        "gitHead": git_head,
        "gitHeadAvailable": git_available,
        "inputFiles": [file_info(path) for path in input_files],
        "reviewStatus": REVIEW_STATUS,
    }
    if extra:
        block["extra"] = extra
    return block


def load_jsonl_records(path: Path) -> tuple[list[tuple[int, dict[str, Any]]], list[dict[str, Any]]]:
    if not path.exists():
        raise InputError(f"输入文件不存在: {rel_display(path)}")
    records: list[tuple[int, dict[str, Any]]] = []
    bad: list[dict[str, Any]] = []
    with path.open("r", encoding="utf-8-sig") as fh:
        for line_no, line in enumerate(fh, 1):
            if not line.strip():
                bad.append({"line": line_no, "reason": "empty_line"})
                continue
            try:
                obj = strict_json_loads(line)
            except Exception:
                bad.append({"line": line_no, "reason": "invalid_json"})
                continue
            if not isinstance(obj, dict):
                bad.append({"line": line_no, "reason": "not_object"})
                continue
            records.append((line_no, obj))
    return records, bad


def load_chunks(path: Path) -> dict[str, dict[str, Any]]:
    records, bad = load_jsonl_records(path)
    if bad:
        raise InputError(
            f"基线 chunks 文件存在 {len(bad)} 条损坏行，首条行号 {bad[0]['line']}: {rel_display(path)}"
        )
    chunks: dict[str, dict[str, Any]] = {}
    for _, record in records:
        chunk_id = as_text(record.get("chunkId"))
        text = record.get("text")
        sentences = record.get("sentences")
        if not chunk_id or not isinstance(text, str) or not isinstance(sentences, list):
            raise InputError(f"基线 chunks 缺少 chunkId/text/sentences: {rel_display(path)}")
        chunks[chunk_id] = record
    if not chunks:
        raise InputError(f"基线 chunks 为空: {rel_display(path)}")
    return chunks


def load_queries(path: Path) -> dict[str, list[str]]:
    records, bad = load_jsonl_records(path)
    if bad:
        raise InputError(
            f"基线问法文件存在 {len(bad)} 条损坏行，首条行号 {bad[0]['line']}: {rel_display(path)}"
        )
    result: dict[str, list[str]] = {}
    for _, record in records:
        chunk_id = as_text(record.get("chunkId"))
        queries = record.get("queries")
        if not chunk_id or not isinstance(queries, list):
            raise InputError(f"基线问法缺少 chunkId/queries: {rel_display(path)}")
        result[chunk_id] = [as_text(q) for q in queries if as_text(q)]
    return result


def extract_named_items(
    root: Any,
    container_keys: Sequence[str],
    item_marker_keys: Sequence[str] = (),
) -> list[Any] | None:
    """从 parsed_json 常见外壳中提取条目；无法识别返回 None。"""
    if isinstance(root, list):
        return root
    if not isinstance(root, dict):
        return None
    if item_marker_keys and any(key in root for key in item_marker_keys):
        return [root]
    for key in container_keys:
        value = root.get(key)
        if isinstance(value, list):
            return value
        if isinstance(value, dict):
            for nested_key in container_keys:
                nested = value.get(nested_key)
                if isinstance(nested, list):
                    return nested
            list_values = [v for v in value.values() if isinstance(v, list)]
            if len(list_values) == 1:
                return list_values[0]
    return None


def task_id_of(record: dict[str, Any], source_file: Path, line_no: int) -> str:
    return as_text(record.get("task_id") or record.get("taskId")) or f"{source_file.stem}#L{line_no}"


def find_chunk_id(item: Any, root: Any, meta: Any, task_id: str) -> str:
    for container in (item, root, meta):
        if isinstance(container, dict):
            value = get_field(container, ("chunkId", "chunk_id", "chunkID", "chunk"))
            if as_text(value):
                return as_text(value)
    match = re.search(r"clause-\d{4}(?:-child-\d{2})?", task_id)
    return match.group(0) if match else ""


def parse_sentence_index(value: Any) -> int | None:
    if isinstance(value, bool) or value is None:
        return None
    if isinstance(value, int):
        return value
    if isinstance(value, float):
        return int(value) if math.isfinite(value) and value.is_integer() else None
    if isinstance(value, str):
        match = re.fullmatch(r"\s*\[?\s*[Ss]?(\d+)\s*\]?\s*", value)
        if match:
            return int(match.group(1))
    return None


def normalize_chunk_ids(value: Any) -> list[str]:
    result: list[str] = []
    if value is None:
        return result
    if isinstance(value, str):
        parts = re.split(r"[,，、;；\s]+", value.strip())
        result = [p for p in parts if p]
    elif isinstance(value, list):
        for item in value:
            if isinstance(item, dict):
                result.extend(normalize_chunk_ids(get_field(item, K4_CHUNK_KEYS)))
            else:
                result.append(as_text(item))
    elif isinstance(value, dict):
        result = [as_text(k) for k in value.keys()]
    return sorted({item for item in result if item})


def numeric_signature(raw: str) -> tuple[str, ...] | None:
    text = unicodedata.normalize("NFKC", raw)
    text = text.translate(str.maketrans("０１２３４５６７８９．", "0123456789."))
    text = re.sub(r"[～~—–−]", "-", text)
    tokens = re.findall(r"\d+(?:\.\d+)?", text)
    if not tokens:
        return None
    normalized: list[str] = []
    for token in tokens:
        try:
            normalized.append(str(Decimal(token).normalize()))
        except InvalidOperation:
            normalized.append(token)
    return tuple(normalized)


def values_equal(left: str, right: str) -> bool:
    left_sig = numeric_signature(left)
    right_sig = numeric_signature(right)
    if left_sig is None or right_sig is None:
        return normalize_ws(left) == normalize_ws(right)
    return left_sig == right_sig


def char_bigrams(text: str) -> set[str]:
    text = category_key(text)
    if len(text) < 2:
        return {text} if text else set()
    return {text[i : i + 2] for i in range(len(text) - 1)}


def jaccard_bigrams(left: str, right: str) -> float:
    a = char_bigrams(left)
    b = char_bigrams(right)
    if not a and not b:
        return 0.0
    union = a | b
    return len(a & b) / len(union) if union else 0.0


def shared_domain_keywords(left: str, right: str) -> list[str]:
    left_norm = normalize_display(left)
    right_norm = normalize_display(right)
    return sorted({kw for kw in DOMAIN_KEYWORDS if kw in left_norm and kw in right_norm}, key=lambda x: (-len(x), x))


def scope_contains(left: str, right: str) -> bool:
    a = category_key(left)
    b = category_key(right)
    if not a or not b:
        return False
    if len(a) >= 4 and a in b:
        return True
    if len(b) >= 4 and b in a:
        return True
    return False


def canonical_metric(value: Any, field: Any = None, subject_scope: str = "") -> str:
    raw = as_text(value) or as_text(field)
    if not raw:
        return "unclassified_metric"
    key = normalize_display(raw).lower().replace("-", "_").replace(" ", "_")
    if key in METRIC_ALIASES:
        return METRIC_ALIASES[key]
    if raw in METRIC_ALIASES:
        return METRIC_ALIASES[raw]
    # 实际 K2 提示词使用大写枚举（HEADCOUNT_LIMIT 等），人数类需按适用对象拆成
    # elective_headcount / class_size_limit / 通用 headcount_limit，否则会把
    # “校内公选 30-150 人”和“教学班 50 人”误当成同一口径。
    scope_text = normalize_display(subject_scope) + " " + normalize_display(as_text(field))
    if key == "headcount_limit":
        # 顺序很重要：通识“选修课程一个教学班”既是教学班又是选修，按 S08 口径归入选修人数，
        # 才能与“校内公选 30-150 人”同组比较；普通教学班/班级人数才归入 class_size_limit。
        if any(hint in scope_text for hint in ("公选", "选修", "选课", "开课")):
            return "elective_headcount"
        if "教学班" in scope_text:
            return "class_size_limit"
        if "班级" in scope_text and any(hint in scope_text for hint in ("人数", "规模", "上限", "不超过")):
            return "class_size_limit"
        return "headcount_limit"
    if key in {
        "credit_requirement", "absence_ratio", "deadline_days", "grade_or_gpa_threshold",
        "rank_percent", "fee_or_amount", "duration_limit", "other",
    }:
        return key
    # 中文指标名做保守关键词归并，避免把“课程人数”误并入“班级人数”以外的未知指标。
    if "选课人数" in raw or "选修人数" in raw or "公选人数" in raw:
        return "elective_headcount"
    if "学分" in raw and ("上限" in raw or "最高" in raw):
        return "credit_limit"
    if "学时" in raw:
        return "teaching_hours"
    if ("教学班" in raw or "班级" in raw) and "人数" in raw:
        return "class_size_limit"
    return key or "unclassified_metric"


def canonical_operator(value: Any) -> tuple[str | None, str | None]:
    raw = normalize_display(as_text(value))
    if not raw:
        return None, None
    upper = raw.upper()
    if upper in OPERATOR_ALIASES:
        return OPERATOR_ALIASES[upper], None
    if raw in OPERATOR_ALIASES:
        return OPERATOR_ALIASES[raw], None
    return raw, f"operator:unknown({raw})"


def canonical_value_type(value: Any) -> tuple[str | None, str | None]:
    raw = normalize_display(as_text(value))
    if not raw:
        return None, None
    upper = raw.upper()
    if upper in VALUE_TYPE_ALIASES:
        return VALUE_TYPE_ALIASES[upper], None
    if raw in VALUE_TYPE_ALIASES:
        return VALUE_TYPE_ALIASES[raw], None
    return raw, f"valueType:unknown({raw})"


def canonical_unit(value: Any) -> tuple[str | None, str | None]:
    raw = normalize_display(as_text(value))
    if not raw:
        return None, None
    if raw in UNIT_ALIASES:
        return UNIT_ALIASES[raw], None
    return raw, f"unit:unknown({raw})"


def canonical_polarity(value: Any) -> tuple[str | None, str | None]:
    raw = normalize_display(as_text(value))
    if not raw:
        return None, None
    upper = raw.upper()
    if upper in POLARITY_ALIASES:
        return POLARITY_ALIASES[upper], None
    if raw in POLARITY_ALIASES:
        return POLARITY_ALIASES[raw], None
    return raw, f"polarity:unknown({raw})"


def atomic_write(path: Path, data: bytes) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    tmp = path.with_name(f".{path.name}.tmp.{os.getpid()}")
    with tmp.open("wb") as fh:
        fh.write(data)
        fh.flush()
        os.fsync(fh.fileno())
    os.replace(tmp, path)


def output_roots(args: argparse.Namespace, manifest_mode: bool) -> list[Path]:
    if args.fixture_out is not None:
        return [
            args.fixture_out.resolve() / "artifacts_outputs",
            args.fixture_out.resolve() / "tools_outputs",
        ]
    if manifest_mode:
        return [args.kb_dir.resolve(), args.outputs_dir.resolve()]
    return [args.outputs_dir.resolve(), (args.kb_dir / "outputs").resolve()]


def write_bundle(
    files: Sequence[tuple[str, bytes]],
    args: argparse.Namespace,
    manifest_mode: bool = False,
) -> list[dict[str, Any]]:
    """同一份字节写所有目标根目录，并在写后复核副本一致。"""
    roots = output_roots(args, manifest_mode)
    unique_roots: list[Path] = []
    seen: set[str] = set()
    for root in roots:
        key = str(root)
        if key not in seen:
            seen.add(key)
            unique_roots.append(root)

    planned: list[dict[str, Any]] = []
    for name, data in files:
        digest = sha256_bytes(data)
        for root in unique_roots:
            planned.append(
                {
                    "path": rel_display(root / name),
                    "bytes": len(data),
                    "sha256": digest,
                    "dryRun": bool(args.dry_run),
                }
            )
    if args.dry_run:
        return planned

    for name, data in files:
        for root in unique_roots:
            atomic_write(root / name, data)

    # 写后复核：任何一份副本字节不一致都必须显式失败，不能用“同源写入”假定成功。
    for name, data in files:
        expected = sha256_bytes(data)
        for root in unique_roots:
            actual = sha256_file(root / name)
            if actual != expected:
                raise RuntimeError(f"输出副本校验失败: {rel_display(root / name)}")
    return planned


# ---------------------------------------------------------------------------
# K1：校园同义词词典
# ---------------------------------------------------------------------------


def k1_discard(
    reasons: Counter,
    examples: list[dict[str, Any]],
    reason: str,
    task_id: str,
    chunk_id: str,
    detail: str = "",
) -> None:
    reasons[reason] += 1
    if len(examples) < 40:
        examples.append(
            {
                "taskId": task_id,
                "chunkId": chunk_id,
                "reason": reason,
                "detail": detail[:200],
            }
        )


def run_k1(args: argparse.Namespace, input_files: list[Path]) -> dict[str, Any]:
    chunks = load_chunks(args.chunks)
    queries = load_queries(args.queries)

    stats: Counter = Counter()
    discard_reasons: Counter = Counter()
    discard_examples: list[dict[str, Any]] = []
    invalid_rows: list[dict[str, Any]] = []
    accepted: list[dict[str, Any]] = []
    seen_occurrences: set[tuple[str, str, str, str]] = set()
    hallucination_task_ids: set[str] = set()
    evidence_invalid_task_ids: set[str] = set()
    categories: Counter = Counter()
    covered_chunks: set[str] = set()
    covered_chunks_with_evidence: set[str] = set()

    for source_file in input_files:
        records, bad_lines = load_jsonl_records(source_file)
        stats["rowsRead"] += len(records) + len(bad_lines)
        for bad in bad_lines:
            reason = bad["reason"]
            stats["invalidJsonRows"] += 1
            discard_reasons[reason] += 1
            invalid_rows.append(
                {
                    "sourceFile": rel_display(source_file),
                    "line": bad["line"],
                    "taskId": None,
                    "reason": reason,
                    "reasonLabel": INVALID_REASON_LABELS.get(reason, reason),
                }
            )
        for line_no, record in records:
            task_id = task_id_of(record, source_file, line_no)
            parsed = record.get("parsed_json")
            if parsed is None:
                stats["invalidParsedJsonRows"] += 1
                discard_reasons["parsed_json_empty"] += 1
                invalid_rows.append(
                    {
                        "sourceFile": rel_display(source_file),
                        "line": line_no,
                        "taskId": task_id,
                        "reason": "parsed_json_empty",
                        "reasonLabel": INVALID_REASON_LABELS["parsed_json_empty"],
                    }
                )
                continue
            if isinstance(parsed, str):
                try:
                    parsed = strict_json_loads(parsed)
                except Exception:
                    stats["invalidParsedJsonRows"] += 1
                    discard_reasons["parsed_json_not_object"] += 1
                    invalid_rows.append(
                        {
                            "sourceFile": rel_display(source_file),
                            "line": line_no,
                            "taskId": task_id,
                            "reason": "parsed_json_not_object",
                            "reasonLabel": INVALID_REASON_LABELS["parsed_json_not_object"],
                        }
                    )
                    continue
            if not isinstance(parsed, (dict, list)):
                stats["invalidParsedJsonRows"] += 1
                discard_reasons["parsed_json_not_object"] += 1
                invalid_rows.append(
                    {
                        "sourceFile": rel_display(source_file),
                        "line": line_no,
                        "taskId": task_id,
                        "reason": "parsed_json_not_object",
                        "reasonLabel": INVALID_REASON_LABELS["parsed_json_not_object"],
                    }
                )
                continue

            stats["rowsWithParsedJson"] += 1
            root = parsed if isinstance(parsed, dict) else {}
            meta = record.get("meta") if isinstance(record.get("meta"), dict) else {}
            items = extract_named_items(parsed, K1_ITEM_KEYS, K1_FORMAL_KEYS + K1_COLLOQUIAL_KEYS)
            if items is None:
                stats["invalidParsedJsonRows"] += 1
                discard_reasons["unrecognized_shape"] += 1
                invalid_rows.append(
                    {
                        "sourceFile": rel_display(source_file),
                        "line": line_no,
                        "taskId": task_id,
                        "reason": "unrecognized_shape",
                        "reasonLabel": INVALID_REASON_LABELS["unrecognized_shape"],
                    }
                )
                continue

            for item_index, item in enumerate(items):
                stats["itemsExtracted"] += 1
                chunk_id = find_chunk_id(item, root, meta, task_id)
                if not isinstance(item, dict):
                    k1_discard(discard_reasons, discard_examples, "unrecognized_shape", task_id, chunk_id)
                    continue
                formal = as_text(get_field(item, K1_FORMAL_KEYS))
                colloquial = as_text(get_field(item, K1_COLLOQUIAL_KEYS))
                if not formal:
                    k1_discard(discard_reasons, discard_examples, "missing_formal_term", task_id, chunk_id)
                    continue
                if not colloquial:
                    k1_discard(discard_reasons, discard_examples, "missing_colloquial_term", task_id, chunk_id)
                    continue
                if colloquial == formal:
                    k1_discard(
                        discard_reasons, discard_examples, "identity_mapping", task_id, chunk_id,
                        f"{colloquial} == {formal}",
                    )
                    continue
                if not chunk_id:
                    k1_discard(discard_reasons, discard_examples, "missing_chunk_id", task_id, chunk_id)
                    continue
                chunk = chunks.get(chunk_id)
                if chunk is None:
                    k1_discard(discard_reasons, discard_examples, "unknown_chunk_id", task_id, chunk_id)
                    continue
                text = chunk["text"]
                if formal not in text:
                    stats["formalTermHallucinationDiscarded"] += 1
                    hallucination_task_ids.add(task_id)
                    k1_discard(
                        discard_reasons, discard_examples, "formal_term_not_in_clause", task_id, chunk_id,
                        formal,
                    )
                    continue

                evidence_clause = as_text(get_field(item, K1_EVIDENCE_CLAUSE_KEYS))
                evidence_query = as_text(get_field(item, K1_EVIDENCE_QUERY_KEYS))
                query_list = queries.get(chunk_id, [])
                evidence_clause_valid = bool(evidence_clause) and evidence_clause in text
                evidence_query_valid = bool(evidence_query) and any(evidence_query in query for query in query_list)
                evidence_valid = evidence_clause_valid and evidence_query_valid
                if not evidence_clause:
                    stats["evidenceClauseMissing"] += 1
                elif not evidence_clause_valid:
                    stats["evidenceClauseInvalid"] += 1
                if not evidence_query:
                    stats["evidenceQueryMissing"] += 1
                elif not evidence_query_valid:
                    stats["evidenceQueryInvalid"] += 1
                if not evidence_valid:
                    stats["evidenceInvalidOccurrences"] += 1
                    evidence_invalid_task_ids.add(task_id)

                # 同一任务内完全重复的条目不计频次，避免提示词重复输出放大“高频”。
                occurrence_key = (task_id, chunk_id, colloquial, formal)
                if occurrence_key in seen_occurrences:
                    stats["duplicateOccurrences"] += 1
                    continue
                seen_occurrences.add(occurrence_key)

                category = as_text(get_field(item, K1_CATEGORY_KEYS)) or "未标注"
                confidence = get_field(item, ("confidence", "score", "置信度"))
                occurrence = {
                    "chunkId": chunk_id,
                    "clauseId": chunk.get("clauseId"),
                    "taskId": task_id,
                    "sourceFile": rel_display(source_file),
                    "sourceLine": line_no,
                    "itemIndex": item_index,
                    "colloquialTerm": colloquial,
                    "formalTerm": formal,
                    "category": category,
                    "evidenceInClause": evidence_clause,
                    "evidenceInQuery": evidence_query,
                    "evidenceClauseValid": evidence_clause_valid,
                    "evidenceQueryValid": evidence_query_valid,
                    "evidenceValid": evidence_valid,
                }
                if isinstance(confidence, (int, float)) and not isinstance(confidence, bool) and math.isfinite(confidence):
                    occurrence["confidence"] = float(confidence)
                accepted.append(occurrence)
                categories[category] += 1
                covered_chunks.add(chunk_id)
                if evidence_valid:
                    covered_chunks_with_evidence.add(chunk_id)
                stats["acceptedMappingOccurrences"] += 1

    stats["invalidJsonRows"] = stats.get("invalidJsonRows", 0)
    stats["validMappingOccurrences"] = len(accepted)
    stats["chunkCoverageCount"] = len(covered_chunks)
    stats["chunkCoverageWithEvidenceCount"] = len(covered_chunks_with_evidence)
    stats["totalChunks"] = len(chunks)
    stats["chunksWithQueries"] = len(queries)
    stats["chunkCoverageRate"] = round(len(covered_chunks) / len(chunks), 6) if chunks else 0.0

    groups: dict[tuple[str, str], dict[str, Any]] = {}
    for occurrence in accepted:
        key = (occurrence["colloquialTerm"], occurrence["formalTerm"])
        entry = groups.get(key)
        if entry is None:
            entry = {
                "colloquialTerm": occurrence["colloquialTerm"],
                "formalTerm": occurrence["formalTerm"],
                "frequency": 0,
                "evidenceValidFrequency": 0,
                "chunkIds": set(),
                "taskIds": set(),
                "categories": Counter(),
                "examples": [],
            }
            groups[key] = entry
        entry["frequency"] += 1
        if occurrence["evidenceValid"]:
            entry["evidenceValidFrequency"] += 1
        entry["chunkIds"].add(occurrence["chunkId"])
        entry["taskIds"].add(occurrence["taskId"])
        entry["categories"][occurrence["category"]] += 1
        # 每个映射最多保留 5 条证据样例，避免产物无界膨胀。
        if len(entry["examples"]) < 5:
            entry["examples"].append(occurrence)

    all_candidates: list[dict[str, Any]] = []
    for (colloquial, formal), entry in groups.items():
        evidence_valid_frequency = entry["evidenceValidFrequency"]
        all_candidates.append(
            {
                "colloquialTerm": colloquial,
                "formalTerm": formal,
                "frequency": entry["frequency"],
                "evidenceValidFrequency": evidence_valid_frequency,
                "evidenceValid": evidence_valid_frequency > 0,
                "allEvidenceValid": evidence_valid_frequency == entry["frequency"],
                "chunkCount": len(entry["chunkIds"]),
                "chunkIds": sorted(entry["chunkIds"]),
                "taskCount": len(entry["taskIds"]),
                "taskIds": sorted(entry["taskIds"]),
                "categoryDistribution": [
                    {"category": category, "count": count}
                    for category, count in sorted(entry["categories"].items(), key=lambda kv: (-kv[1], kv[0]))
                ],
                "examples": [
                    {
                        "chunkId": ex["chunkId"],
                        "taskId": ex["taskId"],
                        "category": ex["category"],
                        "evidenceInClause": ex["evidenceInClause"],
                        "evidenceInQuery": ex["evidenceInQuery"],
                        "evidenceValid": ex["evidenceValid"],
                    }
                    for ex in entry["examples"]
                ],
            }
        )
    all_candidates.sort(key=lambda x: (-x["frequency"], x["colloquialTerm"], x["formalTerm"]))

    high_confidence = [
        dict(entry, confidenceTier="HIGH_FREQ_AND_EVIDENCE_VALID")
        for entry in all_candidates
        if entry["evidenceValidFrequency"] >= 2
    ]
    # 高置信已有 allCandidates 的结构，去掉冗余的完整 examples 之外内容保持不变。
    high_confidence.sort(key=lambda x: (-x["evidenceValidFrequency"], -x["frequency"], x["colloquialTerm"], x["formalTerm"]))

    stats["validUniqueMappings"] = len(all_candidates)
    stats["freqGe2Mappings"] = len(high_confidence)
    stats["highConfidenceMappings"] = len(high_confidence)
    stats["identityDiscarded"] = discard_reasons.get("identity_mapping", 0)
    stats["formalTermHallucinationDiscarded"] = stats.get("formalTermHallucinationDiscarded", 0)
    stats["evidenceInvalidOccurrences"] = stats.get("evidenceInvalidOccurrences", 0)
    stats["evidenceInvalidUniqueMappings"] = sum(1 for entry in all_candidates if not entry["allEvidenceValid"])
    stats["unknownChunkDiscarded"] = discard_reasons.get("unknown_chunk_id", 0)
    stats["invalidRows"] = len(invalid_rows)
    stats["discardTotal"] = sum(discard_reasons.values())

    if not accepted:
        raise NoDataError("K1 校验后没有任何有效映射（全部为非法行/恒等/幻觉/未知 chunk）")

    ensure_stat_keys(
        stats,
        (
            "rowsRead", "rowsWithParsedJson", "invalidJsonRows", "invalidParsedJsonRows",
            "itemsExtracted", "validMappingOccurrences", "validUniqueMappings", "identityDiscarded",
            "formalTermHallucinationDiscarded", "evidenceInvalidOccurrences", "evidenceInvalidUniqueMappings",
            "highConfidenceMappings", "chunkCoverageCount", "chunkCoverageWithEvidenceCount",
            "totalChunks", "chunksWithQueries", "duplicateOccurrences", "unknownChunkDiscarded",
            "invalidRows", "discardTotal", "evidenceClauseMissing", "evidenceClauseInvalid",
            "evidenceQueryMissing", "evidenceQueryInvalid",
        ),
    )
    stats_dict = serialize_stats(stats)
    generation = generation_block("k1", input_files, args.timestamp, extra={"chunks": file_info(args.chunks), "queries": file_info(args.queries)})

    payload = {
        "schemaVersion": 1,
        "artifact": "campus_synonym_lexicon_v1",
        "target": "k1",
        "generation": generation,
        "stats": stats_dict,
        "highConfidence": high_confidence,
        "allCandidates": all_candidates,
        "invalidRows": invalid_rows,
        "discardReasons": sorted_counter(discard_reasons),
        "discardExamples": discard_examples,
        "hallucinationTaskIds": sorted(hallucination_task_ids),
        "evidenceInvalidTaskIds": sorted(evidence_invalid_task_ids),
        "categoryDistribution": [
            {"category": category, "count": count}
            for category, count in sorted(categories.items(), key=lambda kv: (-kv[1], kv[0]))
        ],
        "reviewStatus": REVIEW_STATUS,
    }

    report = render_k1_report(payload, accepted)
    return {
        "payload": payload,
        "files": [(K1_OUTPUT_JSON, pretty_json(payload)), (K1_OUTPUT_MD, report.encode("utf-8"))],
        "result_stats": {
            "rowsRead": stats_dict.get("rowsRead", 0),
            "acceptedMappingOccurrences": stats_dict.get("validMappingOccurrences", 0),
            "validUniqueMappings": stats_dict.get("validUniqueMappings", 0),
            "highConfidenceMappings": stats_dict.get("highConfidenceMappings", 0),
            "identityDiscarded": stats_dict.get("identityDiscarded", 0),
            "formalTermHallucinationDiscarded": stats_dict.get("formalTermHallucinationDiscarded", 0),
            "evidenceInvalidOccurrences": stats_dict.get("evidenceInvalidOccurrences", 0),
            "chunkCoverageCount": stats_dict.get("chunkCoverageCount", 0),
        },
    }


def render_k1_report(payload: dict[str, Any], accepted: Sequence[dict[str, Any]]) -> str:
    stats = payload["stats"]
    lines: list[str] = []
    lines.append("# K1 校园同义词词典 v1 校验报告")
    lines.append("")
    lines.append(f"- 生成脚本：`{SCRIPT_REL}`")
    lines.append(f"- 生成时间：`{payload['generation']['generatedAtUtc'] or '未固定（确定性模式）'}`")
    lines.append(f"- git HEAD：`{payload['generation']['gitHead'] or 'n/a'}`")
    lines.append(f"- 输入分片：{len(payload['generation']['inputFiles'])} 个")
    lines.append(f"- 复核状态：`{REVIEW_STATUS}`")
    lines.append("")
    lines.append("## 1. 总览与硬校验")
    lines.append("")
    lines.append("| 指标 | 实际值 |")
    lines.append("| --- | ---: |")
    overview = [
        ("读取行数", stats.get("rowsRead", 0)),
        ("parsed_json 非空行数", stats.get("rowsWithParsedJson", 0)),
        ("非法 JSON 行数", stats.get("invalidJsonRows", 0)),
        ("parsed_json 为空/形状不可识别行数", stats.get("invalidParsedJsonRows", 0)),
        ("抽取候选条目数", stats.get("itemsExtracted", 0)),
        ("通过 formalTerm 硬校验的映射次数", stats.get("validMappingOccurrences", 0)),
        ("去重后有效映射数", stats.get("validUniqueMappings", 0)),
        ("恒等映射丢弃", stats.get("identityDiscarded", 0)),
        ("formalTerm 幻觉丢弃", stats.get("formalTermHallucinationDiscarded", 0)),
        ("证据无效的映射次数", stats.get("evidenceInvalidOccurrences", 0)),
        ("证据无效的唯一映射数", stats.get("evidenceInvalidUniqueMappings", 0)),
        ("freq>=2 且证据有效的高置信词条", stats.get("highConfidenceMappings", 0)),
        ("覆盖 chunk 数", f"{stats.get('chunkCoverageCount', 0)} / {stats.get('totalChunks', 0)}"),
        ("覆盖 chunk 比例", pct(stats.get("chunkCoverageCount", 0), stats.get("totalChunks", 0))),
    ]
    for label, value in overview:
        lines.append(f"| {md_escape(label)} | {md_escape(value)} |")
    lines.append("")
    lines.append("> 口径：`formalTerm` 必须逐字出现在对应 chunk 的 `text` 中；`colloquialTerm != formalTerm`。"
                 "证据无效的映射保留在 `allCandidates`（`evidenceValid=false`），但不计入 `highConfidence`。")
    lines.append("")

    lines.append("## 2. Top 40 高频映射")
    lines.append("")
    lines.append("| # | 口语说法 | 规范术语 | 频次 | 证据有效频次 | chunk 数 | 证据状态 | 主要类别 |")
    lines.append("| ---: | --- | --- | ---: | ---: | ---: | --- | --- |")
    top = payload["allCandidates"][:40]
    if not top:
        lines.append("| - | - | - | - | - | - | - | - |")
    for index, entry in enumerate(top, 1):
        main_category = entry["categoryDistribution"][0]["category"] if entry["categoryDistribution"] else "未标注"
        evidence_status = "全部有效" if entry["allEvidenceValid"] else ("部分有效" if entry["evidenceValid"] else "无效")
        lines.append(
            f"| {index} | {md_escape(entry['colloquialTerm'])} | {md_escape(entry['formalTerm'])} | "
            f"{entry['frequency']} | {entry['evidenceValidFrequency']} | {entry['chunkCount']} | "
            f"{evidence_status} | {md_escape(main_category)} |"
        )
    lines.append("")

    lines.append("## 3. Top 10 样例")
    lines.append("")
    # 高频映射优先，其次证据有效、chunk/task 稳定排序，保证报告可重复。
    pair_frequency = {(entry["colloquialTerm"], entry["formalTerm"]): entry["frequency"] for entry in payload["allCandidates"]}
    samples = sorted(
        accepted,
        key=lambda ex: (
            -pair_frequency.get((ex["colloquialTerm"], ex["formalTerm"]), 0),
            0 if ex["evidenceValid"] else 1,
            ex["chunkId"],
            ex["taskId"],
            ex["sourceLine"],
        ),
    )[:10]
    if not samples:
        lines.append("（无）")
    for index, ex in enumerate(samples, 1):
        lines.append(f"### 3.{index} `{md_escape(ex['colloquialTerm'])}` → `{md_escape(ex['formalTerm'])}`")
        lines.append("")
        lines.append(f"- 来源：`{ex['chunkId']}` / `{ex.get('clauseId') or 'n/a'}` / task `{ex['taskId']}`")
        lines.append(f"- 类别：{md_escape(ex['category'])}")
        lines.append(f"- 条款证据：{md_escape(ex['evidenceInClause'] or '（缺失）', 220)}")
        lines.append(f"- 问法证据：{md_escape(ex['evidenceInQuery'] or '（缺失）', 220)}")
        lines.append(
            f"- 证据校验：条款={ex['evidenceClauseValid']}，问法={ex['evidenceQueryValid']}，"
            f"整体={'有效' if ex['evidenceValid'] else '无效'}"
        )
        lines.append("")
    lines.append("")

    lines.append("## 4. 类别分布（通过硬校验的映射次数）")
    lines.append("")
    lines.append("| 类别 | 次数 |")
    lines.append("| --- | ---: |")
    for item in payload["categoryDistribution"]:
        lines.append(f"| {md_escape(item['category'])} | {item['count']} |")
    lines.append("")

    lines.append("## 5. 丢弃/非法原因分布")
    lines.append("")
    lines.append("| 原因 | 数量 | 说明 |")
    lines.append("| --- | ---: | --- |")
    for reason, count in payload["discardReasons"].items():
        lines.append(f"| `{md_escape(reason)}` | {count} | {md_escape(INVALID_REASON_LABELS.get(reason, reason))} |")
    lines.append("")
    if payload.get("hallucinationTaskIds"):
        lines.append(f"- formalTerm 幻觉 task_id（{len(payload['hallucinationTaskIds'])} 个）："
                     + "、".join(f"`{tid}`" for tid in payload["hallucinationTaskIds"][:20]))
        if len(payload["hallucinationTaskIds"]) > 20:
            lines.append(f"- 其余 {len(payload['hallucinationTaskIds']) - 20} 个见 JSON。")
        lines.append("")
    if payload.get("evidenceInvalidTaskIds"):
        lines.append(f"- 证据无效 task_id（{len(payload['evidenceInvalidTaskIds'])} 个）："
                     + "、".join(f"`{tid}`" for tid in payload["evidenceInvalidTaskIds"][:20]))
        lines.append("")
    lines.append("## 6. 生成元信息")
    lines.append("")
    lines.append("| 输入 | 字节数 | 行数 | SHA-256 |")
    lines.append("| --- | ---: | ---: | --- |")
    for info in payload["generation"]["inputFiles"]:
        lines.append(f"| `{md_escape(info['path'])}` | {info['bytes']} | {info['lines']} | `{info['sha256']}` |")
    lines.append("")
    lines.append("> 本报告与 `campus_synonym_lexicon_v1.json` 成对生成；artifacts 与 tools 副本字节一致。")
    lines.append("")
    return "\n".join(lines)


# ---------------------------------------------------------------------------
# K2：数值硬事实与串台雷达
# ---------------------------------------------------------------------------


def k2_reject(
    rejected: list[dict[str, Any]],
    reasons: Counter,
    *,
    task_id: str,
    chunk_id: str,
    source_file: Path,
    line_no: int,
    sentence_index_raw: Any,
    sentence_index: int | None,
    raw_value: str,
    reason: str,
    detail: str = "",
) -> None:
    reasons[reason] += 1
    rejected.append(
        {
            "taskId": task_id,
            "chunkId": chunk_id,
            "sourceFile": rel_display(source_file),
            "sourceLine": line_no,
            "sentenceIndexRaw": as_text(sentence_index_raw) if not isinstance(sentence_index_raw, (dict, list)) else None,
            "sentenceIndex": sentence_index,
            "rawValue": raw_value[:120],
            "reason": reason,
            "reasonLabel": INVALID_REASON_LABELS.get(reason, reason),
            "detail": detail[:200],
        }
    )


def run_k2(args: argparse.Namespace, input_files: list[Path]) -> dict[str, Any]:
    chunks = load_chunks(args.chunks)

    stats: Counter = Counter()
    reasons: Counter = Counter()
    enum_warnings: Counter = Counter()
    rejected: list[dict[str, Any]] = []
    invalid_rows: list[dict[str, Any]] = []
    facts: list[dict[str, Any]] = []

    for source_file in input_files:
        records, bad_lines = load_jsonl_records(source_file)
        stats["rowsRead"] += len(records) + len(bad_lines)
        for bad in bad_lines:
            stats["invalidJsonRows"] += 1
            reasons[bad["reason"]] += 1
            invalid_rows.append(
                {
                    "sourceFile": rel_display(source_file),
                    "line": bad["line"],
                    "taskId": None,
                    "reason": bad["reason"],
                    "reasonLabel": INVALID_REASON_LABELS.get(bad["reason"], bad["reason"]),
                }
            )
        for line_no, record in records:
            task_id = task_id_of(record, source_file, line_no)
            parsed = record.get("parsed_json")
            if parsed is None:
                stats["invalidParsedJsonRows"] += 1
                reasons["parsed_json_empty"] += 1
                invalid_rows.append(
                    {
                        "sourceFile": rel_display(source_file),
                        "line": line_no,
                        "taskId": task_id,
                        "reason": "parsed_json_empty",
                        "reasonLabel": INVALID_REASON_LABELS["parsed_json_empty"],
                    }
                )
                continue
            if isinstance(parsed, str):
                try:
                    parsed = strict_json_loads(parsed)
                except Exception:
                    stats["invalidParsedJsonRows"] += 1
                    reasons["parsed_json_not_object"] += 1
                    invalid_rows.append(
                        {
                            "sourceFile": rel_display(source_file),
                            "line": line_no,
                            "taskId": task_id,
                            "reason": "parsed_json_not_object",
                            "reasonLabel": INVALID_REASON_LABELS["parsed_json_not_object"],
                        }
                    )
                    continue
            if not isinstance(parsed, (dict, list)):
                stats["invalidParsedJsonRows"] += 1
                reasons["parsed_json_not_object"] += 1
                invalid_rows.append(
                    {
                        "sourceFile": rel_display(source_file),
                        "line": line_no,
                        "taskId": task_id,
                        "reason": "parsed_json_not_object",
                        "reasonLabel": INVALID_REASON_LABELS["parsed_json_not_object"],
                    }
                )
                continue

            stats["rowsWithParsedJson"] += 1
            root = parsed if isinstance(parsed, dict) else {}
            meta = record.get("meta") if isinstance(record.get("meta"), dict) else {}
            items = extract_named_items(
                parsed,
                K2_ITEM_KEYS,
                ("sentenceIndex", "sentence_index", "rawValue", "raw_value"),
            )
            if items is None:
                stats["invalidParsedJsonRows"] += 1
                reasons["unrecognized_shape"] += 1
                invalid_rows.append(
                    {
                        "sourceFile": rel_display(source_file),
                        "line": line_no,
                        "taskId": task_id,
                        "reason": "unrecognized_shape",
                        "reasonLabel": INVALID_REASON_LABELS["unrecognized_shape"],
                    }
                )
                continue

            for item in items:
                stats["itemsExtracted"] += 1
                if not isinstance(item, dict):
                    reasons["unrecognized_shape"] += 1
                    continue
                chunk_id = find_chunk_id(item, root, meta, task_id)
                raw_value = as_text(get_field(item, K2_RAW_VALUE_KEYS))
                sentence_index_raw = get_field(item, K2_SENTENCE_INDEX_KEYS)
                sentence_index = parse_sentence_index(sentence_index_raw)
                if not chunk_id:
                    k2_reject(
                        rejected, reasons, task_id=task_id, chunk_id=chunk_id,
                        source_file=source_file, line_no=line_no,
                        sentence_index_raw=sentence_index_raw, sentence_index=sentence_index,
                        raw_value=raw_value, reason="missing_chunk_id",
                    )
                    continue
                chunk = chunks.get(chunk_id)
                if chunk is None:
                    k2_reject(
                        rejected, reasons, task_id=task_id, chunk_id=chunk_id,
                        source_file=source_file, line_no=line_no,
                        sentence_index_raw=sentence_index_raw, sentence_index=sentence_index,
                        raw_value=raw_value, reason="unknown_chunk",
                    )
                    continue
                sentences = chunk.get("sentences") or []
                if sentence_index is None or sentence_index < 0 or sentence_index >= len(sentences):
                    k2_reject(
                        rejected, reasons, task_id=task_id, chunk_id=chunk_id,
                        source_file=source_file, line_no=line_no,
                        sentence_index_raw=sentence_index_raw, sentence_index=sentence_index,
                        raw_value=raw_value, reason="sentence_index_invalid",
                        detail=f"sentences_len={len(sentences)}",
                    )
                    continue
                if not raw_value:
                    k2_reject(
                        rejected, reasons, task_id=task_id, chunk_id=chunk_id,
                        source_file=source_file, line_no=line_no,
                        sentence_index_raw=sentence_index_raw, sentence_index=sentence_index,
                        raw_value=raw_value, reason="raw_value_empty",
                    )
                    continue
                if not re.search(r"[0-9０-９零〇一二三四五六七八九十百千万亿两半]", raw_value):
                    k2_reject(
                        rejected, reasons, task_id=task_id, chunk_id=chunk_id,
                        source_file=source_file, line_no=line_no,
                        sentence_index_raw=sentence_index_raw, sentence_index=sentence_index,
                        raw_value=raw_value, reason="raw_value_non_numeric",
                    )
                    continue
                sentence = as_text(sentences[sentence_index])
                # 通过率分母必须包含“进入逐字校验但失败”的事实，否则幻觉会被 100% 掩盖。
                stats["verbatimChecked"] += 1
                if normalize_ws(raw_value) not in normalize_ws(sentence):
                    # rawValue 在 K2 契约中就是数值/数量文本；任何逐字失败都计入拦截数，
                    # 避免中文数词（如“两周”）被 numeric_signature 判为 None 而漏计。
                    stats["hallucinatedNumericValues"] += 1
                    k2_reject(
                        rejected, reasons, task_id=task_id, chunk_id=chunk_id,
                        source_file=source_file, line_no=line_no,
                        sentence_index_raw=sentence_index_raw, sentence_index=sentence_index,
                        raw_value=raw_value, reason="raw_value_not_verbatim",
                        detail=sentence[:160],
                    )
                    continue
                stats["verbatimPassed"] += 1
                if numeric_signature(raw_value) is None:
                    stats["nonNumericRawValues"] += 1

                field_raw = as_text(get_field(item, K2_FIELD_KEYS))
                metric_raw = as_text(get_field(item, K2_METRIC_KEYS))
                unit_raw = as_text(get_field(item, K2_UNIT_KEYS))
                operator_raw = as_text(get_field(item, K2_OPERATOR_KEYS))
                value_type_raw = as_text(get_field(item, K2_VALUE_TYPE_KEYS))
                polarity_raw = as_text(get_field(item, K2_POLARITY_KEYS))
                subject_scope = as_text(get_field(item, K2_SCOPE_KEYS))
                condition_context = as_text(get_field(item, K2_CONDITION_KEYS))
                metric = canonical_metric(metric_raw, field_raw, subject_scope)

                unit_canonical, unit_warning = canonical_unit(unit_raw)
                operator_canonical, operator_warning = canonical_operator(operator_raw)
                value_type_canonical, value_type_warning = canonical_value_type(value_type_raw)
                polarity_canonical, polarity_warning = canonical_polarity(polarity_raw)
                warnings = [w for w in (unit_warning, operator_warning, value_type_warning, polarity_warning) if w]
                if not metric_raw and not field_raw:
                    warnings.append("metricType:missing")
                if not subject_scope:
                    warnings.append("subjectScope:missing")
                for warning in warnings:
                    enum_warnings[warning] += 1
                if warnings:
                    stats["enumInvalidFacts"] += 1

                # 纯数字 rawValue 若只是更长数字的子串（如 30 落在 130 内），保留但标记，便于后续人工复核。
                raw_norm = normalize_ws(raw_value)
                token_aligned = True
                if re.fullmatch(r"\d+(?:\.\d+)?", raw_norm):
                    sent_norm = normalize_ws(sentence)
                    start = sent_norm.find(raw_norm)
                    if start >= 0:
                        before = sent_norm[start - 1] if start > 0 else ""
                        after = sent_norm[start + len(raw_norm)] if start + len(raw_norm) < len(sent_norm) else ""
                        token_aligned = not before.isdigit() and not after.isdigit()

                fact = {
                    "chunkId": chunk_id,
                    "clauseId": chunk.get("clauseId"),
                    "sentenceIndex": sentence_index,
                    "sentence": sentence,
                    "field": field_raw or metric_raw or "未标注字段",
                    "metricType": metric,
                    "metricTypeRaw": metric_raw or field_raw or "",
                    "rawValue": raw_value,
                    "rawValueNormalized": raw_norm,
                    "valueSignature": list(numeric_signature(raw_value) or []),
                    "unit": unit_raw or None,
                    "unitCanonical": unit_canonical,
                    "operator": operator_raw or None,
                    "operatorCanonical": operator_canonical,
                    "valueType": value_type_raw or None,
                    "valueTypeCanonical": value_type_canonical,
                    "polarity": polarity_raw or None,
                    "polarityCanonical": polarity_canonical,
                    "subjectScope": subject_scope,
                    "conditionContext": condition_context or None,
                    "sourceTaskId": task_id,
                    "sourceFile": rel_display(source_file),
                    "sourceLine": line_no,
                    "enumValid": not warnings,
                    "enumWarnings": warnings,
                    "tokenAligned": token_aligned,
                }
                facts.append(fact)

    stats["verbatimMismatch"] = reasons.get("raw_value_not_verbatim", 0)
    stats["sentenceIndexInvalid"] = reasons.get("sentence_index_invalid", 0)
    stats["unknownChunk"] = reasons.get("unknown_chunk", 0)
    stats["acceptedFactsBeforeDedup"] = len(facts)

    # 去重：同一 chunk/句/指标/数值/适用范围/单位/比较符视为同一条事实；保留首条并记录重复 task。
    facts.sort(key=lambda f: (f["chunkId"], f["sentenceIndex"], f["metricType"], f["rawValueNormalized"], f["subjectScope"], f["sourceTaskId"], f["sourceFile"], f["sourceLine"]))
    deduped: list[dict[str, Any]] = []
    duplicate_sources: list[dict[str, Any]] = []
    seen: dict[tuple[Any, ...], dict[str, Any]] = {}
    for fact in facts:
        key = (
            fact["chunkId"], fact["sentenceIndex"], fact["metricType"], fact["rawValueNormalized"],
            normalize_display(fact["subjectScope"]), fact["unitCanonical"], fact["operatorCanonical"],
            normalize_display(fact.get("conditionContext") or ""),
        )
        if key in seen:
            stats["duplicateFacts"] += 1
            seen[key].setdefault("duplicateSourceTaskIds", []).append(fact["sourceTaskId"])
            duplicate_sources.append(
                {
                    "keptTaskId": seen[key]["sourceTaskId"],
                    "duplicateTaskId": fact["sourceTaskId"],
                    "chunkId": fact["chunkId"],
                    "sentenceIndex": fact["sentenceIndex"],
                    "metricType": fact["metricType"],
                    "rawValue": fact["rawValue"],
                }
            )
            continue
        seen[key] = fact
        deduped.append(fact)

    # 最终按 chunkId/句序/指标/数值排序并赋稳定 factId。
    deduped.sort(
        key=lambda f: (
            f["chunkId"], f["sentenceIndex"], f["metricType"], f["rawValueNormalized"],
            f["subjectScope"], f.get("conditionContext") or "", f["sourceTaskId"],
        )
    )
    for index, fact in enumerate(deduped, 1):
        fact["factId"] = f"K2F-{index:06d}"
    stats["acceptedFacts"] = len(deduped)
    stats["rejectedFacts"] = len(rejected)
    stats["verbatimPassRate"] = round(stats["verbatimPassed"] / stats["verbatimChecked"], 6) if stats["verbatimChecked"] else 0.0
    stats["verbatimPassRateOfExtracted"] = round(stats["verbatimPassed"] / stats["itemsExtracted"], 6) if stats["itemsExtracted"] else 0.0
    stats["invalidRows"] = len(invalid_rows)
    ensure_stat_keys(
        stats,
        (
            "rowsRead", "rowsWithParsedJson", "invalidJsonRows", "invalidParsedJsonRows",
            "itemsExtracted", "sentenceIndexInvalid", "unknownChunk", "verbatimChecked",
            "verbatimPassed", "verbatimMismatch", "hallucinatedNumericValues", "nonNumericRawValues",
            "enumInvalidFacts", "acceptedFactsBeforeDedup", "acceptedFacts", "duplicateFacts",
            "rejectedFacts", "invalidRows", "verbatimPassRate", "verbatimPassRateOfExtracted",
        ),
    )

    if not deduped:
        raise NoDataError("K2 校验后没有任何数值事实通过逐字校验")

    radar = build_collision_radar(deduped, stats, reasons, enum_warnings, rejected, invalid_rows, duplicate_sources)
    generation = generation_block("k2", input_files, args.timestamp, extra={"chunks": file_info(args.chunks)})
    radar["generation"] = generation

    # JSONL 每行一条事实；排序与 factId 已固定，重复运行字节一致。
    lines = b"".join(jsonl_line(fact) for fact in deduped)
    report = render_k2_report(radar, deduped)
    return {
        "payload": radar,
        "files": [
            (K2_OUTPUT_JSONL, lines),
            (K2_OUTPUT_RADAR, pretty_json(radar)),
            (K2_OUTPUT_MD, report.encode("utf-8")),
        ],
        "result_stats": {
            "rowsRead": stats.get("rowsRead", 0),
            "acceptedFacts": stats.get("acceptedFacts", 0),
            "verbatimPassRate": stats.get("verbatimPassRate", 0.0),
            "hallucinatedNumericValues": stats.get("hallucinatedNumericValues", 0),
            "collisionPairs": radar["stats"]["collisionPairs"],
            "highRiskPairs": radar["stats"]["highRiskPairs"],
            "s08Hit": radar["s08"]["hit"],
        },
    }


def fact_ref(fact: dict[str, Any]) -> dict[str, Any]:
    return {
        "factId": fact["factId"],
        "chunkId": fact["chunkId"],
        "clauseId": fact.get("clauseId"),
        "sentenceIndex": fact["sentenceIndex"],
        "rawValue": fact["rawValue"],
        "unit": fact.get("unit"),
        "operator": fact.get("operator"),
        "valueType": fact.get("valueType"),
        "subjectScope": fact.get("subjectScope"),
        "conditionContext": fact.get("conditionContext"),
        "sentence": fact["sentence"],
        "sourceTaskId": fact["sourceTaskId"],
        "metricTypeRaw": fact.get("metricTypeRaw"),
    }


def assess_pair(left: dict[str, Any], right: dict[str, Any]) -> dict[str, Any] | None:
    metric = left["metricType"]
    value_diff = not values_equal(left["rawValue"], right["rawValue"])
    unit_diff = (left.get("unitCanonical") or "") != (right.get("unitCanonical") or "")
    operator_diff = (left.get("operatorCanonical") or "") != (right.get("operatorCanonical") or "")
    if not (value_diff or unit_diff or operator_diff):
        return None

    similarity = jaccard_bigrams(left.get("subjectScope", ""), right.get("subjectScope", ""))
    shared = shared_domain_keywords(left.get("subjectScope", ""), right.get("subjectScope", ""))
    contained = scope_contains(left.get("subjectScope", ""), right.get("subjectScope", ""))

    risk = "LOW"
    reason_codes: list[str] = []
    if value_diff:
        reason_codes.append("DIFFERENT_VALUE")
    if unit_diff:
        reason_codes.append("DIFFERENT_UNIT")
    if operator_diff:
        reason_codes.append("DIFFERENT_OPERATOR")
    if metric in ELECTIVE_METRICS:
        reason_codes.append("ELECTIVE_HEADCOUNT")
        left_hint = any(hint in left.get("subjectScope", "") for hint in ELECTIVE_SCOPE_HINTS)
        right_hint = any(hint in right.get("subjectScope", "") for hint in ELECTIVE_SCOPE_HINTS)
        if value_diff and left_hint and right_hint:
            risk = "HIGH"
            reason_codes.append("COURSE_TYPE_SCOPE_VARIANT")
        elif value_diff or unit_diff or operator_diff:
            risk = "MEDIUM"
        if similarity >= 0.25 or shared or contained:
            risk = "HIGH"
            reason_codes.append("SIMILAR_SCOPE")
    else:
        if value_diff and (contained or similarity >= 0.5 or len(shared) >= 2):
            risk = "HIGH"
            reason_codes.append("SIMILAR_SCOPE")
        elif (value_diff and (similarity >= 0.2 or shared)) or ((unit_diff or operator_diff) and not value_diff):
            risk = "MEDIUM"
            reason_codes.append("PARTIALLY_SIMILAR_SCOPE")
        else:
            risk = "LOW"

    # 同一指标但数值/单位/比较符不同的低相似对仍保留为 LOW，便于人工排查跨章节口径。
    difference_parts: list[str] = []
    if value_diff:
        difference_parts.append(f"阈值/数值不同：{left['rawValue']} vs {right['rawValue']}")
    if unit_diff:
        difference_parts.append(f"单位不同：{left.get('unit') or '∅'} vs {right.get('unit') or '∅'}")
    if operator_diff:
        difference_parts.append(f"比较符不同：{left.get('operator') or '∅'} vs {right.get('operator') or '∅'}")
    difference_parts.append(f"适用对象 2-gram Jaccard={similarity:.4f}")
    if shared:
        difference_parts.append("共享领域关键词：" + "、".join(shared))
    if contained:
        difference_parts.append("适用范围存在包含关系")

    return {
        "metricType": metric,
        "riskLevel": risk,
        "similarity": round(similarity, 6),
        "similarityMethod": "subjectScope_chinese_bigram_jaccard",
        "sharedDomainKeywords": shared,
        "scopeContained": contained,
        "valueDifferent": value_diff,
        "unitDifferent": unit_diff,
        "operatorDifferent": operator_diff,
        "reasonCodes": reason_codes,
        "difference": "；".join(difference_parts),
        "left": fact_ref(left),
        "right": fact_ref(right),
    }


def build_collision_radar(
    facts: Sequence[dict[str, Any]],
    stats: Counter,
    reasons: Counter,
    enum_warnings: Counter,
    rejected: Sequence[dict[str, Any]],
    invalid_rows: Sequence[dict[str, Any]],
    duplicate_sources: Sequence[dict[str, Any]],
) -> dict[str, Any]:
    grouped: dict[str, list[dict[str, Any]]] = defaultdict(list)
    for fact in facts:
        grouped[fact["metricType"]].append(fact)

    pairs: list[dict[str, Any]] = []
    seen_pair_keys: set[tuple[Any, ...]] = set()
    for metric in sorted(grouped):
        group = grouped[metric]
        for i in range(len(group)):
            for j in range(i + 1, len(group)):
                left_raw = group[i]
                right_raw = group[j]
                if left_raw["chunkId"] == right_raw["chunkId"]:
                    continue
                # 统一左右顺序，保证同一无向对只出现一次。
                if (
                    left_raw["chunkId"], left_raw["sentenceIndex"], left_raw["rawValue"],
                    left_raw["subjectScope"], left_raw.get("conditionContext") or "",
                ) > (
                    right_raw["chunkId"], right_raw["sentenceIndex"], right_raw["rawValue"],
                    right_raw["subjectScope"], right_raw.get("conditionContext") or "",
                ):
                    left_raw, right_raw = right_raw, left_raw
                pair_key = (
                    left_raw["chunkId"], right_raw["chunkId"], left_raw["sentenceIndex"], right_raw["sentenceIndex"],
                    left_raw["rawValue"], right_raw["rawValue"], left_raw["subjectScope"], right_raw["subjectScope"],
                    left_raw.get("conditionContext") or "", right_raw.get("conditionContext") or "",
                    left_raw.get("unitCanonical"), right_raw.get("unitCanonical"),
                    left_raw.get("operatorCanonical"), right_raw.get("operatorCanonical"),
                )
                if pair_key in seen_pair_keys:
                    continue
                seen_pair_keys.add(pair_key)
                assessment = assess_pair(left_raw, right_raw)
                if assessment is None:
                    continue
                pairs.append(assessment)

    pairs.sort(
        key=lambda p: (
            RISK_ORDER.get(p["riskLevel"], 9),
            p["metricType"],
            p["left"]["chunkId"],
            p["left"]["sentenceIndex"],
            p["left"]["rawValue"],
            p["right"]["chunkId"],
            p["right"]["sentenceIndex"],
            p["right"]["rawValue"],
        )
    )
    pairs_before_cap = len(pairs)
    low_counts: Counter = Counter()
    suppressed_low: Counter = Counter()
    capped_pairs: list[dict[str, Any]] = []
    for pair in pairs:
        if pair["riskLevel"] == "LOW":
            if low_counts[pair["metricType"]] >= LOW_RISK_PAIR_CAP_PER_METRIC:
                suppressed_low[pair["metricType"]] += 1
                continue
            low_counts[pair["metricType"]] += 1
        capped_pairs.append(pair)
    pairs = capped_pairs
    for index, pair in enumerate(pairs, 1):
        pair["pairId"] = f"K2P-{index:06d}"

    risk_counts = Counter(pair["riskLevel"] for pair in pairs)
    by_metric: dict[str, dict[str, Any]] = {}
    for metric in sorted(grouped):
        metric_pairs = [p for p in pairs if p["metricType"] == metric]
        group = grouped[metric]
        by_metric[metric] = {
            "factCount": len(group),
            "chunkCount": len({f["chunkId"] for f in group}),
            "pairCount": len(metric_pairs),
            "highRiskPairs": sum(1 for p in metric_pairs if p["riskLevel"] == "HIGH"),
            "mediumRiskPairs": sum(1 for p in metric_pairs if p["riskLevel"] == "MEDIUM"),
            "lowRiskPairs": sum(1 for p in metric_pairs if p["riskLevel"] == "LOW"),
            "suppressedLowRiskPairs": suppressed_low.get(metric, 0),
            "units": sorted({f.get("unitCanonical") or f.get("unit") or "" for f in group}),
            "operators": sorted({f.get("operatorCanonical") or f.get("operator") or "" for f in group}),
            "unitSensitive": len({f.get("unitCanonical") or "" for f in group}) > 1,
        }

    elective_facts = [f for f in facts if f["metricType"] == "elective_headcount"]
    elective_pairs = [p for p in pairs if p["metricType"] == "elective_headcount"]
    s08_pairs = [
        p for p in elective_pairs
        if {p["left"]["chunkId"], p["right"]["chunkId"]} == {"clause-0295", "clause-0315"}
    ]
    if not s08_pairs:
        # 兜底：若正式输出使用了子切片 ID，按“校内公选 vs 通识教育选修”的适用对象特征识别。
        for pair in elective_pairs:
            left_scope = pair["left"].get("subjectScope") or ""
            right_scope = pair["right"].get("subjectScope") or ""
            left_public = ("校内公选" in left_scope or "公选课" in left_scope)
            right_public = ("校内公选" in right_scope or "公选课" in right_scope)
            left_general = ("通识教育选修" in left_scope or "通识选修" in left_scope)
            right_general = ("通识教育选修" in right_scope or "通识选修" in right_scope)
            if (left_public and right_general) or (right_public and left_general):
                s08_pairs.append(pair)
    s08_hit = bool(s08_pairs)
    if s08_hit:
        first = s08_pairs[0]
        s08_note = (
            f"命中：`{first['left']['chunkId']}`（{first['left']['rawValue']}，"
            f"{first['left'].get('subjectScope') or '未标注'}）与 "
            f"`{first['right']['chunkId']}`（{first['right']['rawValue']}，"
            f"{first['right'].get('subjectScope') or '未标注'}）构成同指标不同口径，"
            "属于 S08 类“选修人数差异”高危串台。"
        )
    elif elective_facts:
        s08_note = (
            f"未命中：已扫描 {len(elective_facts)} 条 elective_headcount 有效事实、"
            f"{len(elective_pairs)} 对同类指标，但未同时出现 clause-0295 与 clause-0315。"
        )
    else:
        s08_note = "未命中：本轮没有 elective_headcount 有效事实，无法判断 S08 类差异。"

    stats["collisionGroups"] = len(grouped)
    stats["collisionPairsBeforeCap"] = pairs_before_cap
    stats["collisionPairs"] = len(pairs)
    stats["suppressedLowRiskPairs"] = sum(suppressed_low.values())
    stats["highRiskPairs"] = risk_counts.get("HIGH", 0)
    stats["mediumRiskPairs"] = risk_counts.get("MEDIUM", 0)
    stats["lowRiskPairs"] = risk_counts.get("LOW", 0)
    stats["electiveHeadcountFacts"] = len(elective_facts)
    stats["electiveHeadcountPairs"] = len(elective_pairs)
    stats["s08Hit"] = 1 if s08_hit else 0

    return {
        "schemaVersion": 1,
        "artifact": "numeric_collision_radar",
        "target": "k2",
        "stats": serialize_stats(stats),
        "riskDistribution": {level: risk_counts.get(level, 0) for level in ("HIGH", "MEDIUM", "LOW")},
        "groupingPolicy": {
            "primary": "metricType",
            "withinPair": "unit/operator are compared explicitly; differing unit/operator is itself a signal",
            "pairScope": "different chunkId only; same chunkId facts are never paired",
            "pairCap": {
                "highAndMedium": "all retained",
                "lowPerMetric": LOW_RISK_PAIR_CAP_PER_METRIC,
                "suppressedLowRiskPairs": sum(suppressed_low.values()),
            },
        },
        "s08": {
            "hit": s08_hit,
            "expectedChunkIds": ["clause-0295", "clause-0315"],
            "details": s08_pairs,
            "note": s08_note,
        },
        "electiveHeadcount": {
            "metricType": "elective_headcount",
            "factCount": len(elective_facts),
            "chunkCount": len({f["chunkId"] for f in elective_facts}),
            "pairCount": len(elective_pairs),
            "highRiskPairCount": sum(1 for p in elective_pairs if p["riskLevel"] == "HIGH"),
            "pairIds": [p["pairId"] for p in elective_pairs],
            "s08PairIds": [p["pairId"] for p in s08_pairs],
            "pairs": elective_pairs,
            "facts": [
                {
                    "factId": f["factId"], "chunkId": f["chunkId"], "clauseId": f.get("clauseId"),
                    "sentenceIndex": f["sentenceIndex"], "rawValue": f["rawValue"],
                    "unit": f.get("unit"), "operator": f.get("operator"), "subjectScope": f.get("subjectScope"),
                }
                for f in elective_facts
            ],
        },
        "byMetricType": by_metric,
        "pairs": pairs,
        "validation": {
            "rowsRead": stats.get("rowsRead", 0),
            "parsedRows": stats.get("rowsWithParsedJson", 0),
            "invalidJsonRows": stats.get("invalidJsonRows", 0),
            "invalidParsedJsonRows": stats.get("invalidParsedJsonRows", 0),
            "itemsExtracted": stats.get("itemsExtracted", 0),
            "sentenceIndexInvalid": stats.get("sentenceIndexInvalid", 0),
            "unknownChunk": stats.get("unknownChunk", 0),
            "verbatimChecked": stats.get("verbatimChecked", 0),
            "verbatimPassed": stats.get("verbatimPassed", 0),
            "verbatimMismatch": stats.get("verbatimMismatch", 0),
            "verbatimPassRate": stats.get("verbatimPassRate", 0.0),
            "verbatimPassRateOfExtracted": stats.get("verbatimPassRateOfExtracted", 0.0),
            "hallucinatedNumericValues": stats.get("hallucinatedNumericValues", 0),
            "nonNumericRawValues": stats.get("nonNumericRawValues", 0),
            "enumInvalidFacts": stats.get("enumInvalidFacts", 0),
            "acceptedFactsBeforeDedup": stats.get("acceptedFactsBeforeDedup", 0),
            "acceptedFacts": stats.get("acceptedFacts", 0),
            "duplicateFacts": stats.get("duplicateFacts", 0),
            "rejectedFacts": len(rejected),
            "rejectionReasons": sorted_counter(reasons),
            "enumWarnings": sorted_counter(enum_warnings),
        },
        "rejectedFacts": list(rejected),
        "invalidRows": list(invalid_rows),
        "duplicateFacts": list(duplicate_sources),
        "reviewStatus": REVIEW_STATUS,
    }


def render_k2_report(radar: dict[str, Any], facts: Sequence[dict[str, Any]]) -> str:
    stats = radar["stats"]
    validation = radar["validation"]
    lines: list[str] = []
    lines.append("# K2 数值硬事实与串台雷达报告")
    lines.append("")
    lines.append(f"- 生成脚本：`{SCRIPT_REL}`")
    lines.append(f"- 生成时间：`{radar['generation']['generatedAtUtc'] or '未固定（确定性模式）'}`")
    lines.append(f"- git HEAD：`{radar['generation']['gitHead'] or 'n/a'}`")
    lines.append(f"- 复核状态：`{REVIEW_STATUS}`")
    lines.append("")
    lines.append("## 1. 总数与逐字校验")
    lines.append("")
    lines.append("| 指标 | 实际值 |")
    lines.append("| --- | ---: |")
    rows = [
        ("读取行数", validation["rowsRead"]),
        ("parsed_json 非空行数", validation["parsedRows"]),
        ("非法 JSON 行数", validation["invalidJsonRows"]),
        ("parsed_json 为空/形状不可识别行数", validation["invalidParsedJsonRows"]),
        ("抽取数值条目数", validation["itemsExtracted"]),
        ("sentenceIndex 非法/越界", validation["sentenceIndexInvalid"]),
        ("未知 chunkId", validation["unknownChunk"]),
        ("进入逐字校验的事实数", validation["verbatimChecked"]),
        ("逐字校验通过数", validation["verbatimPassed"]),
        ("逐字校验失败（幻觉/改写）", validation["verbatimMismatch"]),
        ("逐字校验通过率", pct(validation["verbatimPassed"], validation["verbatimChecked"])),
        ("占全部抽取条目比例", pct(validation["verbatimPassed"], validation["itemsExtracted"])),
        ("幻觉数字拦截数", validation["hallucinatedNumericValues"]),
        ("枚举字段非法但保留的事实数", validation["enumInvalidFacts"]),
        ("去重后硬事实数", validation["acceptedFacts"]),
        ("重复事实去重数", validation["duplicateFacts"]),
        ("同类指标串台对", stats.get("collisionPairs", 0)),
        ("HIGH / MEDIUM / LOW", f"{stats.get('highRiskPairs', 0)} / {stats.get('mediumRiskPairs', 0)} / {stats.get('lowRiskPairs', 0)}"),
    ]
    for label, value in rows:
        lines.append(f"| {md_escape(label)} | {md_escape(value)} |")
    lines.append("")
    lines.append("> 逐字口径：`rawValue` 去除全角/半角空白后，必须是 `sentences[sentenceIndex]` 的连续子串；"
                 "`sentenceIndex` 按 `[S0]..[Sn]` 的 0 基下标校验。枚举非法的数值不被丢弃，只在事实中标记。")
    if stats.get("suppressedLowRiskPairs", 0):
        lines.append("")
        lines.append(
            f"> 低风险对按指标限量：HIGH/MEDIUM 全量保留，LOW 每指标最多 "
            f"{radar['groupingPolicy']['pairCap']['lowPerMetric']} 对；本轮抑制 "
            f"{stats['suppressedLowRiskPairs']} 对低风险笛卡尔对（见 JSON `groupingPolicy.pairCap`）。"
        )
    lines.append("")

    lines.append("## 2. S08 类“选修人数差异”显式判定")
    lines.append("")
    s08 = radar["s08"]
    lines.append(f"**命中状态：`{'HIT' if s08['hit'] else 'NOT_HIT'}`**")
    lines.append("")
    lines.append(s08["note"])
    lines.append("")
    if s08["details"]:
        for detail in s08["details"]:
            lines.append(
                f"- `{detail['pairId']}` / {detail['riskLevel']}："
                f"`{detail['left']['chunkId']}` 的 `{detail['left']['rawValue']}`"
                f"（{detail['left'].get('subjectScope') or '未标注'}） vs "
                f"`{detail['right']['chunkId']}` 的 `{detail['right']['rawValue']}`"
                f"（{detail['right'].get('subjectScope') or '未标注'}）"
            )
        lines.append("")

    lines.append("## 3. 最典型 3 组串台雷区（按 HIGH→MEDIUM→LOW 排序）")
    lines.append("")
    focused = radar["pairs"][:3]
    if not focused:
        lines.append("（本轮未发现同指标不同数值/单位/比较符的串台对。）")
        lines.append("")
    for index, pair in enumerate(focused, 1):
        lines.append(f"### 3.{index} [{pair['riskLevel']}] `{pair['metricType']}` / `{pair['pairId']}`")
        lines.append("")
        lines.append(f"- 相似度（subjectScope 中文 2-gram Jaccard）：`{pair['similarity']:.4f}`")
        if pair["sharedDomainKeywords"]:
            lines.append(f"- 共享领域关键词：{'、'.join(pair['sharedDomainKeywords'])}")
        lines.append(f"- 差异：{md_escape(pair['difference'])}")
        lines.append("")
        lines.append("| 侧 | chunkId | 条款 | 句下标 | rawValue | 适用对象 | 来源 task |")
        lines.append("| --- | --- | --- | ---: | --- | --- | --- |")
        for side_name, side in (("左", pair["left"]), ("右", pair["right"])):
            lines.append(
                f"| {side_name} | `{md_escape(side['chunkId'])}` | {md_escape(side.get('clauseId') or 'n/a')} | "
                f"{side['sentenceIndex']} | `{md_escape(side['rawValue'])}` | "
                f"{md_escape(side.get('subjectScope') or '未标注', 80)} | `{md_escape(side['sourceTaskId'])}` |"
            )
        lines.append("")
        lines.append(f"> 左原文（{pair['left']['chunkId']} S{pair['left']['sentenceIndex']}）：{md_escape(pair['left']['sentence'], 260)}")
        lines.append("")
        lines.append(f"> 右原文（{pair['right']['chunkId']} S{pair['right']['sentenceIndex']}）：{md_escape(pair['right']['sentence'], 260)}")
        lines.append("")

    lines.append("## 4. 按 metricType 分布")
    lines.append("")
    lines.append("| metricType | 事实数 | chunk 数 | 串台对 | HIGH | MEDIUM | LOW | 单位 | 单位敏感 |")
    lines.append("| --- | ---: | ---: | ---: | ---: | ---: | ---: | --- | --- |")
    for metric, info in radar["byMetricType"].items():
        lines.append(
            f"| `{md_escape(metric)}` | {info['factCount']} | {info['chunkCount']} | {info['pairCount']} | "
            f"{info['highRiskPairs']} | {info['mediumRiskPairs']} | {info['lowRiskPairs']} | "
            f"{md_escape('、'.join(info['units']) or '∅')} | {info['unitSensitive']} |"
        )
    lines.append("")

    lines.append("## 5. 校验拒绝原因")
    lines.append("")
    lines.append("| 原因 | 数量 | 说明 |")
    lines.append("| --- | ---: | --- |")
    for reason, count in validation["rejectionReasons"].items():
        lines.append(f"| `{md_escape(reason)}` | {count} | {md_escape(INVALID_REASON_LABELS.get(reason, reason))} |")
    lines.append("")
    if validation["enumWarnings"]:
        lines.append("### 5.1 枚举警告（事实保留）")
        lines.append("")
        lines.append("| 警告 | 次数 |")
        lines.append("| --- | ---: |")
        for warning, count in validation["enumWarnings"].items():
            lines.append(f"| `{md_escape(warning)}` | {count} |")
        lines.append("")

    lines.append("## 6. 生成元信息")
    lines.append("")
    lines.append("| 输入 | 字节数 | 行数 | SHA-256 |")
    lines.append("| --- | ---: | ---: | --- |")
    for info in radar["generation"]["inputFiles"]:
        lines.append(f"| `{md_escape(info['path'])}` | {info['bytes']} | {info['lines']} | `{info['sha256']}` |")
    lines.append("")
    lines.append("> `numeric_hard_facts_v1.jsonl` 仅包含逐字校验通过的事实；被拦截事实见本报告与雷达 JSON 的 `rejectedFacts`。")
    lines.append("")
    return "\n".join(lines)


# ---------------------------------------------------------------------------
# K4：动态超纲分类与拒答白名单
# ---------------------------------------------------------------------------


class CategoryCatalog:
    """以规范大类 code（或 registry 名称）为准，别名只做保守归一，不静默合并未知类别。"""

    def __init__(self, names: Iterable[str], aliases: dict[str, str]):
        self.names = sorted({normalize_display(name) for name in names if normalize_display(name)})
        self.name_set = set(self.names)
        self.name_key_map = {category_key(name): name for name in self.names}
        self.alias_map: dict[str, str] = {}
        for alias, canonical in aliases.items():
            alias_key = category_key(alias)
            canonical_name = normalize_display(canonical)
            if alias_key and canonical_name in self.name_set:
                self.alias_map[alias_key] = canonical_name

    def resolve(self, label: str) -> tuple[str | None, str]:
        label = normalize_display(label)
        if not label:
            return None, "empty"
        if label in self.name_set:
            return label, "exact"
        key = category_key(label)
        if key in self.name_key_map:
            return self.name_key_map[key], "normalized_exact"
        if key in self.alias_map:
            return self.alias_map[key], "alias"
        # 仅当唯一包含关系时才归并，避免“课程”误吞“课程考核”等细分。
        matches = [
            name for name in self.names
            if category_key(name) and (category_key(name) in key or key in category_key(name))
        ]
        if len(matches) == 1:
            return matches[0], "substring"
        return None, "unmapped"


def k4_nodes(root: Any) -> list[Any] | None:
    """旧格式：categories/items 直接承载短语列表。实际批次格式由 parse_k4_row 处理。"""
    if isinstance(root, list):
        return root
    if not isinstance(root, dict):
        return None
    for key in ("categories", "categoryTaxonomy", "category_taxonomy", "taxonomy", "items", "results", "entries", "data"):
        value = root.get(key)
        if isinstance(value, list):
            return value
        if isinstance(value, dict):
            nodes: list[Any] = []
            for name, child in value.items():
                if isinstance(child, dict):
                    node = dict(child)
                    node.setdefault("name", name)
                    nodes.append(node)
                elif isinstance(child, list):
                    nodes.append({"name": name, "studentTriggerPhrases": child})
            if nodes:
                return nodes
    if any(key in root for key in K4_PHRASE_LIST_KEYS) or get_field(root, K4_CATEGORY_KEYS):
        return [root]
    return None


def collect_phrase_values(container: dict[str, Any]) -> list[Any]:
    values: list[Any] = []
    for key in K4_PHRASE_LIST_KEYS:
        value = container.get(key)
        if isinstance(value, list):
            values.extend(value)
        elif isinstance(value, str):
            values.append(value)
        elif isinstance(value, dict):
            # 旧格式可能是 {phrase: category}；若是 code -> [phrase]，展开列表。
            if any(isinstance(v, (list, dict)) for v in value.values()):
                for child in value.values():
                    if isinstance(child, list):
                        values.extend(child)
                    elif isinstance(child, str):
                        values.append(child)
            else:
                values.extend([str(k) for k in value.keys()])
    return values


def parse_k4_proposals(root: Any) -> list[dict[str, Any]] | None:
    """旧格式解析：类别对象内直接挂 studentTriggerPhrases/phrases。"""
    nodes = k4_nodes(root)
    if nodes is None:
        return None
    proposals: list[dict[str, Any]] = []

    def append_phrase(phrase_value: Any, inherited_category: str, inherited_chunks: list[str]) -> None:
        if isinstance(phrase_value, str):
            phrase = normalize_space(phrase_value)
            if phrase:
                proposals.append({"phrase": phrase, "category": inherited_category, "chunkIds": list(inherited_chunks)})
            return
        if not isinstance(phrase_value, dict):
            return
        phrase = normalize_space(as_text(get_field(phrase_value, K4_PHRASE_TEXT_KEYS)))
        if not phrase:
            return
        category = as_text(get_field(phrase_value, K4_CATEGORY_KEYS)) or inherited_category
        chunks = normalize_chunk_ids(get_field(phrase_value, K4_CHUNK_KEYS)) or inherited_chunks
        proposals.append({"phrase": phrase, "category": category, "chunkIds": list(chunks)})

    for node in nodes:
        if isinstance(node, str):
            append_phrase(node, "", [])
            continue
        if not isinstance(node, dict):
            continue
        category = as_text(get_field(node, K4_CATEGORY_KEYS))
        chunks = normalize_chunk_ids(get_field(node, K4_CHUNK_KEYS))
        phrase_values = collect_phrase_values(node)
        if phrase_values:
            for phrase_value in phrase_values:
                append_phrase(phrase_value, category, chunks)
            continue
        if as_text(get_field(node, K4_PHRASE_TEXT_KEYS)):
            append_phrase(node, category, chunks)
            continue
        nested = node.get("categories") or node.get("items")
        if isinstance(nested, list):
            for child in nested:
                if isinstance(child, dict):
                    child_category = as_text(get_field(child, K4_CATEGORY_KEYS)) or category
                    child_chunks = normalize_chunk_ids(get_field(child, K4_CHUNK_KEYS)) or chunks
                    for phrase_value in collect_phrase_values(child):
                        append_phrase(phrase_value, child_category, child_chunks)
    return proposals


def parse_k4_phrase_only(value: Any, inherited_category: str) -> list[dict[str, Any]]:
    if isinstance(value, str):
        phrase = normalize_space(value)
        return [{"phrase": phrase, "category": inherited_category, "chunkIds": []}] if phrase else []
    if not isinstance(value, dict):
        return []
    phrase = normalize_space(as_text(get_field(value, K4_PHRASE_TEXT_KEYS)))
    if not phrase:
        return []
    category = as_text(get_field(value, K4_CATEGORY_KEYS)) or inherited_category
    return [{"phrase": phrase, "category": category, "chunkIds": normalize_chunk_ids(get_field(value, K4_CHUNK_KEYS))}]


def extract_refusal_entries(root: Any) -> list[tuple[str, str | None]]:
    """返回 (模板, 大类 code/None)，兼容 list 与 code->template 字典。"""
    if not isinstance(root, dict):
        return []
    entries: list[tuple[str, str | None]] = []

    def append(value: Any, code: str | None = None) -> None:
        if isinstance(value, str):
            text = normalize_space(value)
            if text:
                entries.append((text, code))
        elif isinstance(value, dict):
            text = as_text(get_field(value, ("template", "text", "content", "refusal", "message", "answer", "模板")))
            if text:
                entries.append((normalize_space(text), code))

    for key in K4_REFUSAL_KEYS:
        value = root.get(key)
        if isinstance(value, str):
            append(value)
        elif isinstance(value, list):
            for item in value:
                append(item)
        elif isinstance(value, dict):
            for code, item in value.items():
                if isinstance(item, list):
                    for child in item:
                        append(child, as_text(code) or None)
                else:
                    append(item, as_text(code) or None)
    return entries


def extract_refusal_templates(root: Any) -> list[str]:
    return [text for text, _ in extract_refusal_entries(root)]


def registry_category_nodes(data: Any) -> list[Any]:
    if isinstance(data, list):
        return data
    if not isinstance(data, dict):
        return []
    value = (
        data.get("categories")
        or data.get("categoryTaxonomy")
        or data.get("category_taxonomy")
        or data.get("taxonomy")
        or data.get("outOfScopeCategories")
    )
    if isinstance(value, list):
        return value
    if isinstance(value, dict):
        nodes: list[Any] = []
        for name, child in value.items():
            if isinstance(child, dict):
                node = dict(child)
                node.setdefault("name", name)
                nodes.append(node)
            elif isinstance(child, list):
                nodes.append({"name": name, "studentTriggerPhrases": child})
        return nodes
    return []


def load_k4_registry(path: Path) -> dict[str, Any]:
    if not path.exists():
        raise InputError(f"K4 registry 不存在: {rel_display(path)}")
    try:
        data = strict_json_loads(path.read_text(encoding="utf-8-sig"))
    except Exception as exc:
        raise InputError(f"K4 registry 不是合法 JSON: {rel_display(path)} ({type(exc).__name__})") from exc

    categories: list[dict[str, Any]] = []
    aliases: dict[str, str] = {}
    category_seed_values: list[tuple[Any, str]] = []
    for node in registry_category_nodes(data):
        if isinstance(node, str):
            name = normalize_display(node)
            if name:
                categories.append({"name": name, "aliases": [], "description": ""})
            continue
        if not isinstance(node, dict):
            continue
        # 规范大类身份优先 code；旧 registry 使用 name。
        name = normalize_display(
            as_text(get_field(node, ("code", "name", "categoryName", "label", "category", "大类", "类别")))
        )
        if not name:
            continue
        alias_values: list[str] = []
        for key in ("aliases", "synonyms", "aka", "alias"):
            value = node.get(key)
            if isinstance(value, list):
                alias_values.extend(as_text(v) for v in value if as_text(v))
            elif isinstance(value, str):
                alias_values.append(value)
        label = normalize_space(as_text(get_field(node, ("label", "categoryName", "name", "大类"))))
        if label and label != name:
            alias_values.append(label)
        description = as_text(get_field(node, ("description", "desc", "definition", "说明", "定义")))
        categories.append({"name": name, "aliases": sorted(set(alias_values)), "description": description})
        for alias in alias_values:
            aliases[alias] = name
        for phrase_value in collect_phrase_values(node):
            category_seed_values.append((phrase_value, name))

    if isinstance(data, dict):
        alias_map = data.get("categoryAliases") or data.get("category_aliases")
        if isinstance(alias_map, dict):
            for alias, canonical in alias_map.items():
                aliases[as_text(alias)] = as_text(canonical)

    # registry 的 phrases 是逐条缺证短语，带 chunkIds；也兼容旧格式的触发词/短语列表。
    seeds: list[dict[str, Any]] = []
    if isinstance(data, dict) and isinstance(data.get("phrases"), list):
        for item in data["phrases"]:
            if isinstance(item, str):
                phrase = normalize_space(item)
                variants: list[str] = []
                chunks: list[str] = []
            elif isinstance(item, dict):
                phrase = normalize_space(as_text(get_field(item, ("phrase", "text", "trigger", "studentTriggerPhrase", "短语"))))
                variants = [
                    normalize_space(v) for v in (item.get("variants") or [])
                    if isinstance(v, str) and normalize_space(v)
                ]
                chunks = normalize_chunk_ids(get_field(item, K4_CHUNK_KEYS))
            else:
                continue
            if phrase:
                seeds.append({"phrase": phrase, "variants": sorted(set(variants)), "category": "", "chunkIds": chunks})
    else:
        for phrase_value in (collect_phrase_values(data) if isinstance(data, dict) else []):
            seeds.extend(parse_k4_phrase_only(phrase_value, ""))

    for phrase_value, category_name in category_seed_values:
        seeds.extend(parse_k4_phrase_only(phrase_value, category_name))

    # registry 内同一短语可能同时出现在类别节点与顶层列表；去重时合并 chunkIds/variants，
    # 不能简单丢弃后出现的条目，否则会丢切片关联。
    seed_map: dict[tuple[str, str], dict[str, Any]] = {}
    for seed in seeds:
        key = (category_key(seed.get("phrase", "")), category_key(seed.get("category", "")))
        existing = seed_map.get(key)
        if existing is None:
            seed_map[key] = {
                "phrase": seed["phrase"],
                "variants": list(seed.get("variants") or []),
                "category": seed.get("category", ""),
                "chunkIds": list(seed.get("chunkIds") or []),
            }
        else:
            existing["chunkIds"] = sorted(set(existing["chunkIds"]) | set(seed.get("chunkIds") or []))
            existing["variants"] = sorted(set(existing["variants"]) | set(seed.get("variants") or []))
    seeds = list(seed_map.values())

    refusal_entries = extract_refusal_entries(data)
    return {
        "data": data,
        "categories": categories,
        "aliases": aliases,
        "seedProposals": seeds,
        "refusalEntries": refusal_entries,
        "refusalTemplates": [text for text, _ in refusal_entries],
    }


def parse_k4_row(parsed: Any) -> dict[str, Any] | None:
    """解析单行 K4 输出。

    实际批次格式：{batchId,categories:[{code,label,definition}],assignments:[...],
    studentTriggerPhrases:{code:[...]},refusalTemplates:{code:"..."}}。
    旧/夹具格式：类别对象内直接挂 studentTriggerPhrases/phrases。
    """
    if not isinstance(parsed, (dict, list)):
        return None
    result: dict[str, Any] = {
        "categories": [],
        "sourceProposals": [],
        "triggerProposals": [],
        "refusalEntries": [],
    }
    if isinstance(parsed, dict):
        categories = parsed.get("categories")
        assignments = parsed.get("assignments")
        triggers = parsed.get("studentTriggerPhrases")
        actual_schema = (
            isinstance(assignments, list)
            or isinstance(triggers, dict)
            or (
                isinstance(categories, list)
                and any(isinstance(item, dict) and as_text(item.get("code")) for item in categories)
            )
        )
        if actual_schema:
            if isinstance(categories, list):
                for item in categories:
                    if not isinstance(item, dict):
                        continue
                    code = normalize_display(as_text(get_field(item, ("code", "name", "category", "大类"))))
                    if not code:
                        continue
                    label = normalize_space(as_text(get_field(item, ("label", "categoryName", "name", "大类")))) or code
                    definition = as_text(get_field(item, ("definition", "description", "desc", "定义", "说明")))
                    result["categories"].append({"code": code, "label": label, "definition": definition})
            if isinstance(assignments, list):
                for item in assignments:
                    if not isinstance(item, dict):
                        continue
                    phrase = normalize_space(as_text(get_field(item, K4_PHRASE_TEXT_KEYS)))
                    if not phrase:
                        continue
                    result["sourceProposals"].append(
                        {
                            "phrase": phrase,
                            "category": as_text(get_field(item, K4_CATEGORY_KEYS)),
                            "chunkIds": normalize_chunk_ids(get_field(item, K4_CHUNK_KEYS)),
                            "reason": as_text(get_field(item, ("reason", "理由", "说明"))),
                        }
                    )
            if isinstance(triggers, dict):
                for code, values in triggers.items():
                    if isinstance(values, str):
                        values = [values]
                    if not isinstance(values, list):
                        continue
                    for value in values:
                        if isinstance(value, str):
                            phrase = normalize_space(value)
                            chunks: list[str] = []
                        elif isinstance(value, dict):
                            phrase = normalize_space(as_text(get_field(value, K4_PHRASE_TEXT_KEYS)))
                            chunks = normalize_chunk_ids(get_field(value, K4_CHUNK_KEYS))
                        else:
                            continue
                        if phrase:
                            result["triggerProposals"].append(
                                {"phrase": phrase, "category": as_text(code), "chunkIds": chunks}
                            )
            elif isinstance(triggers, list):
                for value in triggers:
                    for proposal in parse_k4_phrase_only(value, ""):
                        result["triggerProposals"].append(proposal)
            result["refusalEntries"] = extract_refusal_entries(parsed)
            # 若 assignments 缺失但类别节点直接挂短语，仍兼容旧格式补充。
            if not result["sourceProposals"]:
                legacy = parse_k4_proposals(parsed)
                if legacy:
                    result["sourceProposals"].extend(legacy)
            return result

    legacy = parse_k4_proposals(parsed)
    if legacy is None:
        return None
    result["sourceProposals"] = legacy
    result["refusalEntries"] = extract_refusal_entries(parsed) if isinstance(parsed, dict) else []
    return result


def run_k4(args: argparse.Namespace, input_files: list[Path], registry_path: Path) -> dict[str, Any]:
    registry = load_k4_registry(registry_path)

    chunk_ids: set[str] | None = None
    chunk_warning = ""
    try:
        chunk_ids = set(load_chunks(args.chunks).keys())
    except InputError as exc:
        chunk_warning = f"未加载 chunks 进行 chunkId 交叉校验：{exc}"

    # registry 短语 -> chunkIds 查找：assignments 只给短语时回填切片关联。
    registry_chunks: dict[str, set[str]] = {}
    registry_seed_by_key: dict[str, dict[str, Any]] = {}
    for seed in registry["seedProposals"]:
        key = category_key(seed["phrase"])
        chunks = set(seed.get("chunkIds") or [])
        for variant in [seed["phrase"]] + list(seed.get("variants") or []):
            variant_key = category_key(variant)
            if variant_key:
                registry_chunks.setdefault(variant_key, set()).update(chunks)
        if key:
            existing = registry_seed_by_key.get(key)
            if existing is None:
                registry_seed_by_key[key] = {
                    "phrase": seed["phrase"],
                    "category": seed.get("category", ""),
                    "chunkIds": set(chunks),
                }
            else:
                existing["chunkIds"].update(chunks)

    stats: Counter = Counter()
    invalid_rows: list[dict[str, Any]] = []
    parsed_rows: list[tuple[str, Path, int, Any]] = []
    for source_file in input_files:
        records, bad_lines = load_jsonl_records(source_file)
        stats["rowsRead"] += len(records) + len(bad_lines)
        for bad in bad_lines:
            stats["invalidJsonRows"] += 1
            invalid_rows.append(
                {
                    "sourceFile": rel_display(source_file),
                    "line": bad["line"],
                    "taskId": None,
                    "reason": bad["reason"],
                    "reasonLabel": INVALID_REASON_LABELS.get(bad["reason"], bad["reason"]),
                }
            )
        for line_no, record in records:
            task_id = task_id_of(record, source_file, line_no)
            parsed = record.get("parsed_json")
            if parsed is None:
                stats["invalidParsedJsonRows"] += 1
                invalid_rows.append(
                    {
                        "sourceFile": rel_display(source_file),
                        "line": line_no,
                        "taskId": task_id,
                        "reason": "parsed_json_empty",
                        "reasonLabel": INVALID_REASON_LABELS["parsed_json_empty"],
                    }
                )
                continue
            if isinstance(parsed, str):
                try:
                    parsed = strict_json_loads(parsed)
                except Exception:
                    stats["invalidParsedJsonRows"] += 1
                    invalid_rows.append(
                        {
                            "sourceFile": rel_display(source_file),
                            "line": line_no,
                            "taskId": task_id,
                            "reason": "parsed_json_not_object",
                            "reasonLabel": INVALID_REASON_LABELS["parsed_json_not_object"],
                        }
                    )
                    continue
            if not isinstance(parsed, (dict, list)):
                stats["invalidParsedJsonRows"] += 1
                invalid_rows.append(
                    {
                        "sourceFile": rel_display(source_file),
                        "line": line_no,
                        "taskId": task_id,
                        "reason": "parsed_json_not_object",
                        "reasonLabel": INVALID_REASON_LABELS["parsed_json_not_object"],
                    }
                )
                continue
            stats["rowsWithParsedJson"] += 1
            parsed_rows.append((task_id, source_file, line_no, parsed))

    category_defs: dict[str, dict[str, Any]] = {}
    raw_source: list[dict[str, Any]] = []
    raw_trigger: list[dict[str, Any]] = []
    raw_refusals: list[tuple[str, str | None, str]] = []
    unmapped_categories: Counter = Counter()
    invalid_shape_rows: list[dict[str, Any]] = []

    for task_id, source_file, line_no, parsed in parsed_rows:
        parsed_row = parse_k4_row(parsed)
        if parsed_row is None:
            invalid_shape_rows.append(
                {
                    "sourceFile": rel_display(source_file),
                    "line": line_no,
                    "taskId": task_id,
                    "reason": "unrecognized_shape",
                    "reasonLabel": INVALID_REASON_LABELS["unrecognized_shape"],
                }
            )
            continue
        for category in parsed_row["categories"]:
            code = category["code"]
            info = category_defs.setdefault(code, {"labels": Counter(), "definitions": Counter()})
            info["labels"][category["label"]] += 1
            if category.get("definition"):
                info["definitions"][category["definition"]] += 1
        default_chunk_id = ""
        # 旧夹具把 chunkId 放在行 meta；实际 K4 批次通常没有，由 registry 短语回填。
        for candidate in (parsed if isinstance(parsed, dict) else {},):
            default_chunk_id = as_text(get_field(candidate, ("chunkId", "chunk_id")))
        for proposal in parsed_row["sourceProposals"]:
            raw_source.append({**proposal, "taskId": task_id, "sourceFile": rel_display(source_file), "sourceLine": line_no, "defaultChunkId": default_chunk_id})
        for proposal in parsed_row["triggerProposals"]:
            raw_trigger.append({**proposal, "taskId": task_id, "sourceFile": rel_display(source_file), "sourceLine": line_no})
        for template, code in parsed_row["refusalEntries"]:
            raw_refusals.append((template, code, task_id))

    stats["invalidParsedJsonRows"] += len(invalid_shape_rows)
    invalid_rows.extend(invalid_shape_rows)
    stats["sourceProposalsExtracted"] = len(raw_source)
    stats["triggerProposalsExtracted"] = len(raw_trigger)
    stats["parsedRows"] = stats.get("rowsWithParsedJson", 0)

    code_names = sorted(category_defs)
    code_labels: dict[str, str] = {}
    code_definitions: dict[str, str] = {}
    for code, info in category_defs.items():
        code_labels[code] = sorted(info["labels"].items(), key=lambda kv: (-kv[1], kv[0]))[0][0] if info["labels"] else code
        code_definitions[code] = sorted(info["definitions"].items(), key=lambda kv: (-kv[1], kv[0]))[0][0] if info["definitions"] else ""

    registry_names = [category["name"] for category in registry["categories"]]
    aliases = dict(registry["aliases"])
    if code_names:
        # 实际批次以稳定 code 为主键；中文 label 仅作别名，避免不同批次标签漂移拆分大类。
        catalog_names = code_names
        for code, info in category_defs.items():
            for label in info["labels"]:
                aliases[label] = code
        for registry_name in registry_names:
            registry_key = category_key(registry_name)
            matches = [
                code for code, label in code_labels.items()
                if category_key(code) == registry_key or category_key(label) == registry_key
            ]
            if len(matches) == 1:
                aliases[registry_name] = matches[0]
    else:
        catalog_names = registry_names
    catalog = CategoryCatalog(catalog_names, aliases)

    def resolve_category(label: str) -> tuple[str, str]:
        canonical, method = catalog.resolve(label)
        if canonical is None:
            if catalog.names:
                canonical = UNCATEGORIZED
                method = "unmapped"
                unmapped_categories[normalize_space(label) or "（空）"] += 1
            else:
                canonical = normalize_space(label) or UNCATEGORIZED
                method = "self"
        return canonical, method

    def display_of(canonical: str) -> tuple[str, str | None]:
        if canonical in code_labels:
            return code_labels[canonical], canonical
        return canonical, None

    # 同一 task 内同类型同类别同短语只计一次；不同 task 才累计频次。
    proposal_index: dict[tuple[str, str, str, str], dict[str, Any]] = {}
    for phrase_type, proposals in (("source", raw_source), ("student_trigger", raw_trigger)):
        for proposal in proposals:
            phrase = normalize_space(proposal.get("phrase", ""))
            if not phrase:
                continue
            canonical, method = resolve_category(proposal.get("category") or "")
            chunks = set(normalize_chunk_ids(proposal.get("chunkIds")))
            if phrase_type == "source":
                chunks.update(registry_chunks.get(category_key(phrase), set()))
                if not chunks and proposal.get("defaultChunkId"):
                    chunks.add(proposal["defaultChunkId"])
            key = (phrase_type, proposal["taskId"], canonical, category_key(phrase))
            entry = proposal_index.get(key)
            if entry is None:
                proposal_index[key] = {
                    "taskId": proposal["taskId"],
                    "phraseType": phrase_type,
                    "phraseKey": category_key(phrase),
                    "phrase": phrase,
                    "category": canonical,
                    "categoryMethod": method,
                    "categoryOriginal": normalize_space(proposal.get("category") or ""),
                    "chunkIds": set(chunks),
                    "sourceFiles": {proposal["sourceFile"]},
                }
            else:
                entry["chunkIds"].update(chunks)
                entry["sourceFiles"].add(proposal["sourceFile"])

    phrase_groups: dict[tuple[str, str], dict[str, Any]] = {}
    for entry in proposal_index.values():
        key = (entry["phraseType"], entry["phraseKey"])
        group = phrase_groups.get(key)
        if group is None:
            group = {
                "phraseType": entry["phraseType"],
                "phraseKey": entry["phraseKey"],
                "displayVariants": Counter(),
                "categoryVotes": Counter(),
                "chunkIds": set(),
                "taskIds": set(),
                "sourceFiles": set(),
                "categoryOriginalVotes": defaultdict(Counter),
            }
            phrase_groups[key] = group
        group["displayVariants"][entry["phrase"]] += 1
        group["categoryVotes"][entry["category"]] += 1
        group["categoryOriginalVotes"][entry["category"]][entry["categoryOriginal"] or "（空）"] += 1
        group["chunkIds"].update(entry["chunkIds"])
        group["taskIds"].add(entry["taskId"])
        group["sourceFiles"].update(entry["sourceFiles"])

    final_phrases: list[dict[str, Any]] = []
    conflicts: list[dict[str, Any]] = []
    for (phrase_type, phrase_key), group in phrase_groups.items():
        votes = group["categoryVotes"]
        max_count = max(votes.values()) if votes else 0
        tied = [cat for cat, count in votes.items() if count == max_count]
        winner = sorted(tied)[0] if tied else UNCATEGORIZED
        display = sorted(group["displayVariants"].items(), key=lambda kv: (-kv[1], kv[0]))[0][0]
        category_display, category_code = display_of(winner)
        category_votes = [
            {
                "category": display_of(cat)[0],
                "categoryCode": display_of(cat)[1],
                "count": count,
                "originalLabels": [
                    {"label": label, "count": c}
                    for label, c in sorted(group["categoryOriginalVotes"][cat].items(), key=lambda kv: (-kv[1], kv[0]))
                ],
            }
            for cat, count in sorted(votes.items(), key=lambda kv: (-kv[1], kv[0]))
        ]
        entry = {
            "phrase": display,
            "phraseKey": phrase_key,
            "phraseType": phrase_type,
            "category": category_display,
            "categoryCode": category_code,
            "count": sum(votes.values()),
            "taskCount": len(group["taskIds"]),
            "batchCount": len(group["sourceFiles"]),
            "chunkIds": sorted(group["chunkIds"]),
            "chunkCount": len(group["chunkIds"]),
            "categoryVotes": category_votes,
            "needsHumanReview": True,
            "seedOnly": False,
            "registryListed": False,
        }
        final_phrases.append(entry)
        if len(votes) > 1:
            conflicts.append(
                {
                    "phrase": display,
                    "phraseKey": phrase_key,
                    "phraseType": phrase_type,
                    "winnerCategory": category_display,
                    "winnerCategoryCode": category_code,
                    "tie": len(tied) > 1,
                    "votes": category_votes,
                    "resolution": "majority_count_then_lexicographic_category",
                    "chunkIds": sorted(group["chunkIds"]),
                    "taskIds": sorted(group["taskIds"]),
                }
            )

    # registry 种子短语：补全未观察到的 source 短语；已观察的只标记 registry 一致性，不参与权重。
    registry_seed_count = 0
    registry_category_mismatches: list[dict[str, Any]] = []
    observed_source = {entry["phraseKey"]: entry for entry in final_phrases if entry["phraseType"] == "source"}
    for phrase_key, seed in registry_seed_by_key.items():
        # 实际 registry 只登记缺证短语与 chunkIds，不含类别；此时不应误报“未分类冲突”。
        seed_label = as_text(seed.get("category"))
        if seed_label:
            seed_canonical, seed_method = resolve_category(seed_label)
        else:
            seed_canonical, seed_method = None, "registry_no_category"
        existing = observed_source.get(phrase_key)
        if existing is not None:
            existing["registryListed"] = True
            if seed_canonical is not None:
                existing["registryCategory"] = display_of(seed_canonical)[0]
                existing["registryCategoryCode"] = display_of(seed_canonical)[1]
                if existing["categoryCode"] != display_of(seed_canonical)[1] or existing["category"] != display_of(seed_canonical)[0]:
                    registry_category_mismatches.append(
                        {
                            "phrase": existing["phrase"],
                            "registryCategory": display_of(seed_canonical)[0],
                            "registryCategoryCode": display_of(seed_canonical)[1],
                            "winnerCategory": existing["category"],
                            "winnerCategoryCode": existing["categoryCode"],
                            "note": "registry 类别与 LLM 多数类别不一致；保留多数结果并标记人工复核",
                        }
                    )
            continue
        registry_seed_count += 1
        if seed_canonical is None:
            category_display, category_code = UNCATEGORIZED, None
        else:
            category_display, category_code = display_of(seed_canonical)
        final_phrases.append(
            {
                "phrase": seed["phrase"],
                "phraseKey": phrase_key,
                "phraseType": "source",
                "category": category_display,
                "categoryCode": category_code,
                "count": 0,
                "taskCount": 0,
                "batchCount": 0,
                "chunkIds": sorted(seed.get("chunkIds") or []),
                "chunkCount": len(set(seed.get("chunkIds") or [])),
                "categoryVotes": [],
                "needsHumanReview": True,
                "seedOnly": True,
                "registryListed": True,
                "registryCategory": category_display,
                "registryCategoryCode": category_code,
                "categoryMethod": seed_method,
            }
        )

    final_phrases.sort(
        key=lambda p: (-p["count"], 0 if p["phraseType"] == "source" else 1, p["phrase"], p["category"])
    )
    conflicts.sort(key=lambda c: (c["phraseType"], c["phraseKey"], c["winnerCategory"]))

    # 类别聚合按最终胜出类别计数；source 提供 chunkIds，trigger 提供触发词。
    category_map: dict[str, dict[str, Any]] = {}

    def ensure_category(canonical: str, description: str = "") -> dict[str, Any]:
        info = category_map.get(canonical)
        if info is None:
            display, code = display_of(canonical)
            info = {
                "category": display,
                "categoryCode": code,
                "description": description,
                "phrases": [],
                "sourcePhrases": [],
                "studentTriggerPhrases": [],
                "phraseCount": 0,
                "sourcePhraseCount": 0,
                "studentTriggerPhraseCount": 0,
                "occurrenceCount": 0,
                "chunkIds": set(),
            }
            category_map[canonical] = info
        elif description and not info["description"]:
            info["description"] = description
        return info

    for code in code_names:
        ensure_category(code, code_definitions.get(code, ""))
    for category in registry["categories"]:
        canonical, _ = catalog.resolve(category["name"])
        ensure_category(canonical or normalize_display(category["name"]), category.get("description", ""))

    for phrase in final_phrases:
        canonical = phrase["categoryCode"] or phrase["category"]
        info = ensure_category(canonical)
        info["phrases"].append(phrase["phrase"])
        info["phraseCount"] += 1
        info["occurrenceCount"] += phrase["count"]
        info["chunkIds"].update(phrase["chunkIds"])
        if phrase["phraseType"] == "source":
            info["sourcePhrases"].append(phrase["phrase"])
            info["sourcePhraseCount"] += 1
        else:
            info["studentTriggerPhrases"].append(phrase["phrase"])
            info["studentTriggerPhraseCount"] += 1

    categories_output: list[dict[str, Any]] = []
    for canonical in sorted(category_map, key=lambda c: (c == UNCATEGORIZED, display_of(c)[0], c)):
        info = category_map[canonical]
        categories_output.append(
            {
                "category": info["category"],
                "categoryCode": info["categoryCode"],
                "description": info["description"],
                "phraseCount": info["sourcePhraseCount"],
                "allPhraseCount": info["phraseCount"],
                "sourcePhraseCount": info["sourcePhraseCount"],
                "studentTriggerPhraseCount": info["studentTriggerPhraseCount"],
                "occurrenceCount": info["occurrenceCount"],
                "chunkCount": len(info["chunkIds"]),
                "chunkIds": sorted(info["chunkIds"]),
                "phrases": sorted(set(info["sourcePhrases"])),
                "allPhrases": sorted(set(info["phrases"])),
                "sourcePhrases": sorted(set(info["sourcePhrases"])),
                "studentTriggerPhrases": sorted(set(info["studentTriggerPhrases"])),
            }
        )

    # 拒答模板：LLM 输出 + registry 去重合并，按出现频次降序。
    refusal_counts: Counter = Counter()
    refusal_tasks: dict[str, set[str]] = defaultdict(set)
    refusal_codes: dict[str, set[str]] = defaultdict(set)
    refusal_sources: dict[str, set[str]] = defaultdict(set)
    for template, code, task_id in raw_refusals:
        template = normalize_space(template)
        if not template:
            continue
        refusal_counts[template] += 1
        refusal_tasks[template].add(task_id)
        refusal_sources[template].add("llm_output")
        if code:
            refusal_codes[template].add(as_text(code))
    for template, code in registry["refusalEntries"]:
        template = normalize_space(template)
        if not template:
            continue
        refusal_counts.setdefault(template, 0)
        refusal_tasks.setdefault(template, set())
        refusal_sources[template].add("registry")
        if code:
            refusal_codes[template].add(as_text(code))
    refusal_entries = [
        {
            "template": template,
            "count": refusal_counts[template],
            "taskCount": len(refusal_tasks.get(template, set())),
            "sources": sorted(refusal_sources.get(template, {"registry"})),
            "categoryCodes": sorted(refusal_codes.get(template, set())),
        }
        for template in sorted(refusal_counts, key=lambda t: (-refusal_counts[t], t))
    ]

    # 正则触发词优先来自 studentTriggerPhrases；旧格式无该字段时回退到 source 短语并显式标注。
    trigger_entries = [phrase for phrase in final_phrases if phrase["phraseType"] == "student_trigger"]
    regex_source = "studentTriggerPhrases"
    if not trigger_entries:
        trigger_entries = [phrase for phrase in final_phrases if phrase["phraseType"] == "source"]
        regex_source = "sourcePhrases_fallback"
    trigger_details: list[dict[str, Any]] = []
    seen_patterns: set[str] = set()
    for phrase in trigger_entries:
        pattern = re.escape(phrase["phrase"])
        if pattern in seen_patterns:
            continue
        seen_patterns.add(pattern)
        trigger_details.append(
            {
                "phrase": phrase["phrase"],
                "pattern": pattern,
                "category": phrase["category"],
                "categoryCode": phrase["categoryCode"],
                "count": phrase["count"],
                "chunkIds": phrase["chunkIds"],
                "needsHumanReview": True,
                "reviewNote": "自动生成，需人工复核是否过宽/过窄或与校区、培养方案冲突",
                "shortPhrase": len(phrase["phrase"]) <= 2,
            }
        )
    trigger_details.sort(key=lambda item: (-len(item["phrase"]), item["phrase"], item["pattern"]))
    regex_triggers = [item["pattern"] for item in trigger_details]
    for pattern in regex_triggers:
        try:
            re.compile(pattern)
        except re.error as exc:
            raise RuntimeError(f"生成的触发正则无法编译: {pattern} ({exc})") from exc

    global_chunk_ids = sorted({chunk for phrase in final_phrases for chunk in phrase["chunkIds"]})
    unknown_chunk_ids = sorted(
        chunk for chunk in global_chunk_ids
        if chunk_ids is not None and chunk not in chunk_ids
    )
    source_final = [p for p in final_phrases if p["phraseType"] == "source"]
    trigger_final = [p for p in final_phrases if p["phraseType"] == "student_trigger"]
    stats["categories"] = len(categories_output)
    # phrases 只统计超纲 source 短语；studentTriggerPhrases 单列，allPhrases 供合并消费。
    stats["phrases"] = len(source_final)
    stats["allPhrases"] = len(final_phrases)
    stats["sourcePhrases"] = len(source_final)
    stats["studentTriggerPhrases"] = len(trigger_final)
    stats["occurrences"] = sum(p["count"] for p in final_phrases)
    stats["seedOnlyPhrases"] = registry_seed_count
    stats["chunks"] = len(global_chunk_ids)
    stats["conflicts"] = len(conflicts)
    stats["regexTriggers"] = len(regex_triggers)
    stats["refusalTemplates"] = len(refusal_entries)
    stats["registryCategories"] = len(registry["categories"])
    stats["registrySeedPhrases"] = len(registry["seedProposals"])
    stats["registrySeedUniquePhrases"] = len(registry_seed_by_key)

    ensure_stat_keys(
        stats,
        (
            "rowsRead", "rowsWithParsedJson", "parsedRows", "invalidJsonRows", "invalidParsedJsonRows",
            "sourceProposalsExtracted", "triggerProposalsExtracted", "categories", "phrases", "allPhrases",
            "sourcePhrases", "studentTriggerPhrases", "occurrences", "chunks", "conflicts",
            "regexTriggers", "refusalTemplates", "seedOnlyPhrases", "registryCategories",
            "registrySeedPhrases", "registrySeedUniquePhrases",
        ),
    )
    if not final_phrases:
        raise NoDataError("K4 合并后没有任何短语（全部行非法或无 assignments/studentTriggerPhrases）")

    payload = {
        "schemaVersion": 1,
        "artifact": "dynamic_out_of_scope_taxonomy_v1",
        "target": "k4",
        "generation": generation_block(
            "k4",
            input_files,
            args.timestamp,
            extra={"registry": file_info(registry_path)},
        ),
        "stats": serialize_stats(stats),
        "categories": categories_output,
        "phrases": source_final,
        "sourcePhrases": source_final,
        "studentTriggerPhrases": trigger_final,
        "allPhrases": final_phrases,
        "chunkIds": global_chunk_ids,
        "counts": {
            "categories": len(categories_output),
            "phrases": len(source_final),
            "sourcePhrases": len(source_final),
            "studentTriggerPhrases": len(trigger_final),
            "allPhrases": len(final_phrases),
            "occurrences": sum(p["count"] for p in final_phrases),
            "chunks": len(global_chunk_ids),
            "conflicts": len(conflicts),
            "regexTriggers": len(regex_triggers),
            "refusalTemplates": len(refusal_entries),
        },
        "regexTriggers": regex_triggers,
        "regexTriggerDetails": trigger_details,
        "regexTriggerMetadata": {
            "derivedFrom": regex_source,
            "escaping": "re.escape",
            "sort": "phrase_length_desc_then_lexicographic",
            "manualReviewRequired": True,
        },
        "refusalTemplates": [entry["template"] for entry in refusal_entries],
        "refusalTemplateEntries": refusal_entries,
        "conflicts": conflicts,
        "registry": {
            "path": rel_display(registry_path),
            "categoryCount": len(registry["categories"]),
            "seedPhraseCount": len(registry["seedProposals"]),
            "seedUniquePhraseCount": len(registry_seed_by_key),
            "refusalTemplateCount": len(registry["refusalEntries"]),
        },
        "registryCategoryMismatches": registry_category_mismatches,
        "unmappedCategories": sorted_counter(unmapped_categories),
        "unknownChunkIds": unknown_chunk_ids,
        "chunkValidationWarning": chunk_warning,
        "invalidRows": invalid_rows,
        "reviewStatus": REVIEW_STATUS,
    }

    report = render_k4_report(payload)
    return {
        "payload": payload,
        "files": [(K4_OUTPUT_JSON, pretty_json(payload)), (K4_OUTPUT_MD, report.encode("utf-8"))],
        "result_stats": {
            "rowsRead": stats.get("rowsRead", 0),
            "categories": stats.get("categories", 0),
            "phrases": stats.get("phrases", 0),
            "allPhrases": stats.get("allPhrases", 0),
            "sourcePhrases": stats.get("sourcePhrases", 0),
            "studentTriggerPhrases": stats.get("studentTriggerPhrases", 0),
            "occurrences": stats.get("occurrences", 0),
            "chunks": stats.get("chunks", 0),
            "conflicts": stats.get("conflicts", 0),
            "regexTriggers": stats.get("regexTriggers", 0),
            "refusalTemplates": stats.get("refusalTemplates", 0),
            "seedOnlyPhrases": stats.get("seedOnlyPhrases", 0),
        },
    }


def render_k4_report(payload: dict[str, Any]) -> str:
    stats = payload["stats"]
    lines: list[str] = []
    lines.append("# K4 动态超纲分类与拒答白名单规范")
    lines.append("")
    lines.append(f"- 生成脚本：`{SCRIPT_REL}`")
    lines.append(f"- 生成时间：`{payload['generation']['generatedAtUtc'] or '未固定（确定性模式）'}`")
    lines.append(f"- git HEAD：`{payload['generation']['gitHead'] or 'n/a'}`")
    lines.append(f"- registry：`{payload['registry']['path']}`")
    lines.append(f"- 复核状态：`{REVIEW_STATUS}`")
    lines.append("")
    lines.append("## 1. 总览")
    lines.append("")
    lines.append("| 指标 | 实际值 |")
    lines.append("| --- | ---: |")
    for label, key in (
        ("读取行数", "rowsRead"),
        ("parsed_json 非空行数", "parsedRows"),
        ("非法 JSON 行数", "invalidJsonRows"),
        ("parsed_json 为空/形状不可识别行数", "invalidParsedJsonRows"),
        ("抽取 source 候选短语数", "sourceProposalsExtracted"),
        ("抽取 studentTrigger 候选短语数", "triggerProposalsExtracted"),
        ("规范大类数", "categories"),
        ("合并后 source 短语数", "phrases"),
        ("合并后全部短语数（source+trigger）", "allPhrases"),
        ("其中 studentTrigger 短语数", "studentTriggerPhrases"),
        ("短语出现总次数", "occurrences"),
        ("关联 chunk 数", "chunks"),
        ("多类别冲突短语数", "conflicts"),
        ("正则触发词数", "regexTriggers"),
        ("拒答白名单模板数", "refusalTemplates"),
        ("registry 独有种短语数", "seedOnlyPhrases"),
    ):
        lines.append(f"| {md_escape(label)} | {stats.get(key, 0)} |")
    lines.append("")
    lines.append("> 频次口径：同一 task 内同类型同类别同短语只计一次；不同 task 才累计。"
                 "多类别冲突按“票数降序、类别字典序”确定性裁决。实际批次以稳定 code 为身份，中文 label 仅作展示。"
                 "chunk 数来自 source 短语（registry 关联）；studentTrigger 为类别级口语触发词，不单独绑定切片。")
    lines.append("")

    lines.append("## 2. 规范大类聚合")
    lines.append("")
    lines.append("| 大类 | code | source 短语 | 触发短语 | 出现次数 | chunk 数 |")
    lines.append("| --- | --- | ---: | ---: | ---: | ---: |")
    for category in payload["categories"]:
        lines.append(
            f"| {md_escape(category['category'])} | `{md_escape(category.get('categoryCode') or '-')}` | "
            f"{category.get('sourcePhraseCount', 0)} | {category.get('studentTriggerPhraseCount', 0)} | "
            f"{category['occurrenceCount']} | {category['chunkCount']} |"
        )
    lines.append("")

    lines.append("## 3. 高频短语 Top 20")
    lines.append("")
    lines.append("| # | 短语 | 类型 | 大类 | 次数 | chunk 数 | 来源批次 | 人工复核 |")
    lines.append("| ---: | --- | --- | --- | ---: | ---: | ---: | --- |")
    top = payload["phrases"][:20]
    if not top:
        lines.append("| - | - | - | - | - | - | - | - |")
    for index, phrase in enumerate(top, 1):
        lines.append(
            f"| {index} | {md_escape(phrase['phrase'], 80)} | {md_escape(phrase['phraseType'])} | "
            f"{md_escape(phrase['category'])} | {phrase['count']} | {phrase['chunkCount']} | "
            f"{phrase['batchCount']} | 需复核 |"
        )
    lines.append("")

    lines.append("## 4. 多类别冲突记录")
    lines.append("")
    if not payload["conflicts"]:
        lines.append("（未发现同一短语落入多个规范大类的冲突。）")
        lines.append("")
    for conflict in payload["conflicts"]:
        lines.append(
            f"### [{conflict['phraseType']}] `{md_escape(conflict['phrase'])}` → "
            f"`{md_escape(conflict['winnerCategory'])}`"
            + ("（票数并列，按字典序裁决）" if conflict["tie"] else "")
        )
        lines.append("")
        lines.append("| 类别 | code | 票数 | 输出原始标签 |")
        lines.append("| --- | --- | ---: | --- |")
        for vote in conflict["votes"]:
            labels = "、".join(f"{item['label']}({item['count']})" for item in vote["originalLabels"])
            lines.append(
                f"| {md_escape(vote['category'])} | `{md_escape(vote.get('categoryCode') or '-')}` | "
                f"{vote['count']} | {md_escape(labels)} |"
            )
        lines.append("")
    if payload["registryCategoryMismatches"]:
        lines.append("### registry 类别不一致")
        lines.append("")
        lines.append("| 短语 | registry 类别 | 多数类别 |")
        lines.append("| --- | --- | --- |")
        for mismatch in payload["registryCategoryMismatches"]:
            lines.append(
                f"| {md_escape(mismatch['phrase'])} | {md_escape(mismatch['registryCategory'])} | "
                f"{md_escape(mismatch['winnerCategory'])} |"
            )
        lines.append("")

    lines.append("## 5. 确定性正则触发词")
    lines.append("")
    lines.append(f"- 共 {len(payload['regexTriggers'])} 条；来源：`{payload['regexTriggerMetadata']['derivedFrom']}`；"
                 "转义方式 `re.escape`；按短语长度降序、再字典序。")
    lines.append("- **全部触发词建议需人工复核**：自动生成只能保证确定性与可编译，不能保证语义边界正确。")
    lines.append("")
    shown = payload["regexTriggerDetails"][:60]
    if shown:
        lines.append("| # | 短语 | 正则 | 大类 | 次数 | 需复核 |")
        lines.append("| ---: | --- | --- | --- | ---: | --- |")
        for index, item in enumerate(shown, 1):
            lines.append(
                f"| {index} | {md_escape(item['phrase'], 60)} | `{md_escape(item['pattern'], 90)}` | "
                f"{md_escape(item['category'])} | {item['count']} | 是 |"
            )
        if len(payload["regexTriggers"]) > len(shown):
            lines.append("")
            lines.append(f"> 其余 {len(payload['regexTriggers']) - len(shown)} 条见 JSON `regexTriggerDetails`。")
    lines.append("")

    lines.append("## 6. 拒答白名单规范")
    lines.append("")
    lines.append("以下模板是唯一允许复用的拒答话术白名单（registry + LLM 输出去重合并）。")
    lines.append("")
    if payload["refusalTemplateEntries"]:
        lines.append("| # | 模板 | 出现次数 | 来源 | 关联大类 code | 需复核 |")
        lines.append("| ---: | --- | ---: | --- | --- | --- |")
        for index, entry in enumerate(payload["refusalTemplateEntries"], 1):
            codes = "、".join(entry.get("categoryCodes") or []) or "-"
            lines.append(
                f"| {index} | {md_escape(entry['template'], 180)} | {entry['count']} | "
                f"{md_escape('、'.join(entry['sources']))} | `{md_escape(codes)}` | 是 |"
            )
    else:
        lines.append("（无拒答模板；需要在正式跑批后补齐。）")
    lines.append("")
    lines.append("## 7. 边界与未验证项")
    lines.append("")
    if payload.get("unknownChunkIds"):
        lines.append(f"- 输出中存在 {len(payload['unknownChunkIds'])} 个不在 chunks_2025 的 chunkId："
                     + "、".join(f"`{cid}`" for cid in payload["unknownChunkIds"][:20]))
    if payload.get("unmappedCategories"):
        lines.append("- registry 未覆盖的原始类别（已归入 `未分类`）："
                     + "、".join(f"`{label}`×{count}" for label, count in payload["unmappedCategories"].items()))
    if payload.get("chunkValidationWarning"):
        lines.append(f"- {payload['chunkValidationWarning']}")
    if not payload.get("unknownChunkIds") and not payload.get("unmappedCategories") and not payload.get("chunkValidationWarning"):
        lines.append("- 本轮未发现未知 chunkId 或 registry 未覆盖类别。")
    lines.append("- 正则触发词与拒答模板均为 AI 草稿，发布前必须人工复核。")
    lines.append("")
    return "\n".join(lines)


# ---------------------------------------------------------------------------
# Manifest：独立清单
# ---------------------------------------------------------------------------


def should_exclude_manifest_path(path: Path) -> bool:
    parts = set(path.parts)
    if "__pycache__" in parts:
        return True
    if path.name in {MANIFEST_JSON, MANIFEST_MD}:
        return True
    if path.name.endswith((".pyc", ".pyo", ".tmp")):
        return True
    if path.name.startswith(".") and path.name.endswith(".tmp"):
        return True
    return False



def scan_directory(root: Path, root_label: str) -> list[dict[str, Any]]:
    if not root.exists():
        return []
    files: list[dict[str, Any]] = []
    for path in sorted(root.rglob("*"), key=lambda p: p.as_posix()):
        try:
            mode = path.lstat().st_mode
        except OSError:
            continue
        if not stat.S_ISREG(mode):
            continue
        if should_exclude_manifest_path(path):
            continue
        data = path.read_bytes()
        is_text = False
        lines: int | None = None
        if b"\x00" not in data:
            try:
                data.decode("utf-8")
                is_text = True
                lines = line_count_bytes(data)
            except UnicodeDecodeError:
                pass
        files.append(
            {
                "path": rel_display(path),
                "root": root_label,
                "bytes": len(data),
                "lines": lines,
                "text": is_text,
                "sha256": sha256_bytes(data),
                "extension": path.suffix.lower() or "(none)",
            }
        )
    return files


def infer_usage_target(name: str) -> str:
    lowered = name.lower()
    match = re.match(r"^(k[124])[_\-.]", lowered)
    if match:
        return match.group(1)
    # smoke_k1_summary 等前缀形式也要能识别 target，便于把冒烟量单列而不是混入 other。
    match = re.search(r"(?:^|[_\-])(k[124])(?:[_\-]|$)", lowered)
    if match:
        return match.group(1)
    for target in ("k1", "k2", "k4"):
        if lowered.startswith(target):
            return target
    return "other"


def safe_int(value: Any) -> int:
    if isinstance(value, bool):
        return 0
    if isinstance(value, int):
        return value
    if isinstance(value, float) and math.isfinite(value):
        return int(value)
    if isinstance(value, str) and re.fullmatch(r"\s*\d+\s*", value):
        return int(value)
    return 0


def empty_usage() -> dict[str, int]:
    return {
        "prompt_tokens": 0,
        "completion_tokens": 0,
        "total_tokens": 0,
        "prompt_cache_hit_tokens": 0,
        "prompt_cache_miss_tokens": 0,
    }


def add_usage(target: dict[str, int], usage: dict[str, Any]) -> None:
    target["prompt_tokens"] += safe_int(usage.get("prompt_tokens"))
    target["completion_tokens"] += safe_int(usage.get("completion_tokens"))
    target["total_tokens"] += safe_int(usage.get("total_tokens"))
    target["prompt_cache_hit_tokens"] += safe_int(usage.get("prompt_cache_hit_tokens"))
    target["prompt_cache_miss_tokens"] += safe_int(usage.get("prompt_cache_miss_tokens"))


def cache_rate(usage: dict[str, int]) -> float | None:
    denominator = usage["prompt_cache_hit_tokens"] + usage["prompt_cache_miss_tokens"]
    if denominator <= 0:
        return None
    return round(usage["prompt_cache_hit_tokens"] / denominator, 6)


AUX_SUMMARY_MARKERS = ("smoke", "probe", "fixture", "test", "dryrun", "dry_run", "warmup")


def load_usage_summaries(summaries_dir: Path) -> dict[str, Any]:
    by_target: dict[str, dict[str, int]] = {target: empty_usage() for target in ("k1", "k2", "k4")}
    smoke_by_target: dict[str, dict[str, int]] = {target: empty_usage() for target in ("k1", "k2", "k4")}
    other = empty_usage()
    all_totals = empty_usage()
    summaries: list[dict[str, Any]] = []
    if summaries_dir.exists():
        for path in sorted(summaries_dir.glob("*_summary.json"), key=lambda p: p.name):
            lowered = path.name.lower()
            is_aux = any(marker in lowered for marker in AUX_SUMMARY_MARKERS)
            try:
                data = strict_json_loads(path.read_text(encoding="utf-8-sig"))
            except Exception:
                summaries.append(
                    {
                        "path": rel_display(path),
                        "target": infer_usage_target(path.name),
                        "parseError": True,
                        "includedInTotals": False,
                        "exclusionReason": "parse_error",
                    }
                )
                continue
            if not isinstance(data, dict):
                summaries.append(
                    {
                        "path": rel_display(path),
                        "target": infer_usage_target(path.name),
                        "parseError": True,
                        "includedInTotals": False,
                        "exclusionReason": "not_object",
                    }
                )
                continue
            target = infer_usage_target(path.name)
            usage = data.get("usage_totals")
            if not isinstance(usage, dict):
                usage = data.get("usage") if isinstance(data.get("usage"), dict) else {}
            included = target in by_target and not is_aux
            if included:
                add_usage(by_target[target], usage)
            elif target in smoke_by_target and is_aux:
                add_usage(smoke_by_target[target], usage)
            else:
                add_usage(other, usage)
            add_usage(all_totals, usage)
            summaries.append(
                {
                    "path": rel_display(path),
                    "target": target,
                    "tasksTotal": safe_int(data.get("tasks_total")),
                    "succeededThisRun": safe_int(data.get("succeeded_this_run")),
                    "failedThisRun": safe_int(data.get("failed_this_run")),
                    "outputLinesTotal": safe_int(data.get("output_lines_total")),
                    "usage": {
                        "prompt_tokens": safe_int(usage.get("prompt_tokens")),
                        "completion_tokens": safe_int(usage.get("completion_tokens")),
                        "total_tokens": safe_int(usage.get("total_tokens")),
                        "prompt_cache_hit_tokens": safe_int(usage.get("prompt_cache_hit_tokens")),
                        "prompt_cache_miss_tokens": safe_int(usage.get("prompt_cache_miss_tokens")),
                    },
                    "includedInTotals": included,
                    "exclusionReason": None if included else ("auxiliary_smoke_or_probe" if is_aux else "non_k1_k2_k4"),
                }
            )
    k1k2k4 = empty_usage()
    for target in ("k1", "k2", "k4"):
        k1k2k4["prompt_tokens"] += by_target[target]["prompt_tokens"]
        k1k2k4["completion_tokens"] += by_target[target]["completion_tokens"]
        k1k2k4["total_tokens"] += by_target[target]["total_tokens"]
        k1k2k4["prompt_cache_hit_tokens"] += by_target[target]["prompt_cache_hit_tokens"]
        k1k2k4["prompt_cache_miss_tokens"] += by_target[target]["prompt_cache_miss_tokens"]
    formal_targets = {
        target for target in ("k1", "k2", "k4")
        if any(s.get("target") == target and s.get("includedInTotals") for s in summaries)
    }
    return {
        "summariesDir": rel_display(summaries_dir),
        "summaries": summaries,
        "byTarget": by_target,
        "smokeByTarget": smoke_by_target,
        "k1k2k4Totals": k1k2k4,
        "allSummariesTotals": all_totals,
        "otherTotals": other,
        "cacheHitRate": cache_rate(k1k2k4),
        "allCacheHitRate": cache_rate(all_totals),
        "missingTargets": [target for target in ("k1", "k2", "k4") if target not in formal_targets],
        "excludedSummaryCount": sum(1 for s in summaries if not s.get("includedInTotals")),
        "auxiliarySummaryCount": sum(1 for s in summaries if s.get("exclusionReason") == "auxiliary_smoke_or_probe"),
    }


def deliverable_checks(args: argparse.Namespace) -> list[dict[str, Any]]:
    names = [K1_OUTPUT_JSON, K1_OUTPUT_MD, K2_OUTPUT_JSONL, K2_OUTPUT_RADAR, K2_OUTPUT_MD, K4_OUTPUT_JSON, K4_OUTPUT_MD]
    checks: list[dict[str, Any]] = []
    for name in names:
        artifacts_path = (args.outputs_dir / name).resolve()
        tools_path = (args.kb_dir / "outputs" / name).resolve()
        artifacts_exists = artifacts_path.exists()
        tools_exists = tools_path.exists()
        artifacts_sha = sha256_file(artifacts_path) if artifacts_exists else None
        tools_sha = sha256_file(tools_path) if tools_exists else None
        if not artifacts_exists and not tools_exists:
            status = "MISSING"
        elif artifacts_exists and tools_exists and artifacts_sha == tools_sha:
            status = "OK"
        elif artifacts_exists and tools_exists:
            status = "MISMATCH"
        else:
            status = "PARTIAL"
        checks.append(
            {
                "name": name,
                "artifactsPath": rel_display(artifacts_path),
                "toolsPath": rel_display(tools_path),
                "artifactsExists": artifacts_exists,
                "toolsExists": tools_exists,
                "artifactsSha256": artifacts_sha,
                "toolsSha256": tools_sha,
                "copiesMatch": bool(artifacts_exists and tools_exists and artifacts_sha == tools_sha),
                "status": status,
            }
        )
    return checks


def run_manifest(args: argparse.Namespace) -> dict[str, Any]:
    roots = [
        (args.kb_dir.resolve(), "tools/kb_enrichment"),
        (args.prompts_dir.resolve(), "tools/prompts/kb_enrichment"),
        (args.artifacts_dir.resolve(), "artifacts/kb_enrichment"),
    ]
    files: list[dict[str, Any]] = []
    for root, label in roots:
        files.extend(scan_directory(root, label))
    files.sort(key=lambda item: item["path"])

    by_root: dict[str, dict[str, int]] = {}
    by_extension: dict[str, dict[str, int]] = {}
    total_bytes = 0
    total_lines = 0
    text_count = 0
    binary_count = 0
    for item in files:
        total_bytes += item["bytes"]
        if item["text"]:
            text_count += 1
            total_lines += int(item["lines"] or 0)
        else:
            binary_count += 1
        root_stats = by_root.setdefault(item["root"], {"files": 0, "bytes": 0, "lines": 0})
        root_stats["files"] += 1
        root_stats["bytes"] += item["bytes"]
        root_stats["lines"] += int(item["lines"] or 0) if item["text"] else 0
        ext_stats = by_extension.setdefault(item["extension"], {"files": 0, "bytes": 0})
        ext_stats["files"] += 1
        ext_stats["bytes"] += item["bytes"]

    git_head, git_available = read_git_head()
    usage = load_usage_summaries(args.artifacts_dir / "logs")
    deliverables = deliverable_checks(args)
    notes = [
        "清单只记录路径、字节数、行数、SHA-256 与 git HEAD，不读取/写入任何密钥值。",
        "为避免自引用与运行期噪声，排除 __pycache__、*.pyc/*.pyo、临时文件及清单自身两个文件名。",
        "行数按换行符计数；无末尾换行的非空文本按 1 行计；二进制文件行数为 null。",
        "usage 仅从 artifacts/.../logs/*_summary.json 的 usage_totals 汇总，缓存命中率 = hit/(hit+miss)。",
        "正式 K1/K2/K4 总量排除文件名含 smoke/probe/fixture/test/warmup 的 summary；明细仍保留并标注 includedInTotals=false。",
        "未发现对应正式 summary 的 target 会在 missingTargets 中列出，不做估算。",
        "根目录 ARCHIVE_MANIFEST.json 未被读取或修改。",
    ]
    if not git_available:
        notes.append("git rev-parse --short HEAD 不可用；gitHead 为 null，不推断 HEAD。")
    if usage["missingTargets"]:
        notes.append("缺少 K1/K2/K4 正式 summary：" + "、".join(usage["missingTargets"]) + "；缓存命中率可能不完整。")
    if not (args.artifacts_dir / "logs").exists():
        notes.append("artifacts logs 目录不存在，usage 全为 0。")

    payload = {
        "schemaVersion": 1,
        "artifact": "KB_ENRICHMENT_MANIFEST",
        "target": "manifest",
        "generatedAtUtc": args.timestamp,
        "timestampPolicy": "null unless --timestamp or SOURCE_DATE_EPOCH is provided",
        "git": {
            "head": git_head,
            "available": git_available,
            "command": "git rev-parse --short HEAD",
            "readOnly": True,
        },
        "scope": {
            "roots": [{"path": rel_display(root), "label": label} for root, label in roots],
            "exclusions": [
                "__pycache__/", "*.pyc", "*.pyo", "*.tmp", MANIFEST_JSON, MANIFEST_MD,
            ],
        },
        "fileCount": len(files),
        "textFileCount": text_count,
        "binaryFileCount": binary_count,
        "totalBytes": total_bytes,
        "totalLines": total_lines,
        "directorySummary": {
            "byRoot": {key: by_root[key] for key in sorted(by_root)},
            "byExtension": {key: by_extension[key] for key in sorted(by_extension, key=lambda e: (-by_extension[e]["files"], e))},
        },
        "files": files,
        "deliverables": deliverables,
        "usage": usage,
        "notes": notes,
        "reviewStatus": REVIEW_STATUS,
    }

    report = render_manifest_report(payload)
    return {
        "payload": payload,
        "files": [(MANIFEST_JSON, pretty_json(payload)), (MANIFEST_MD, report.encode("utf-8"))],
        "result_stats": {
            "files": len(files),
            "bytes": total_bytes,
            "lines": total_lines,
            "cacheHitRate": usage["cacheHitRate"],
            "missingTargets": usage["missingTargets"],
            "deliverableStatus": {item["name"]: item["status"] for item in deliverables},
        },
    }


def render_manifest_report(payload: dict[str, Any]) -> str:
    lines: list[str] = []
    lines.append("# KB Enrichment 清单报告")
    lines.append("")
    lines.append(f"- 生成脚本：`{SCRIPT_REL}`")
    lines.append(f"- 生成时间：`{payload['generatedAtUtc'] or '未固定（确定性模式）'}`")
    lines.append(f"- git HEAD：`{payload['git']['head'] or 'n/a'}`（只读 `git rev-parse --short HEAD`）")
    lines.append(f"- 复核状态：`{REVIEW_STATUS}`")
    lines.append("")
    lines.append("## 1. 扫描范围")
    lines.append("")
    lines.append("| 根目录 | 标签 |")
    lines.append("| --- | --- |")
    for root in payload["scope"]["roots"]:
        lines.append(f"| `{md_escape(root['path'])}` | {md_escape(root['label'])} |")
    lines.append("")
    lines.append("排除项：" + "、".join(f"`{item}`" for item in payload["scope"]["exclusions"]))
    lines.append("")
    lines.append("## 2. 文件统计")
    lines.append("")
    lines.append("| 指标 | 实际值 |")
    lines.append("| --- | ---: |")
    lines.append(f"| 文件总数 | {payload['fileCount']} |")
    lines.append(f"| 文本文件数 | {payload['textFileCount']} |")
    lines.append(f"| 二进制文件数 | {payload['binaryFileCount']} |")
    lines.append(f"| 总字节数 | {payload['totalBytes']} |")
    lines.append(f"| 文本总行数 | {payload['totalLines']} |")
    lines.append("")
    lines.append("### 2.1 按根目录")
    lines.append("")
    lines.append("| 根目录 | 文件数 | 字节数 | 文本行数 |")
    lines.append("| --- | ---: | ---: | ---: |")
    for root, info in payload["directorySummary"]["byRoot"].items():
        lines.append(f"| `{md_escape(root)}` | {info['files']} | {info['bytes']} | {info['lines']} |")
    lines.append("")
    lines.append("### 2.2 按扩展名（文件数降序）")
    lines.append("")
    lines.append("| 扩展名 | 文件数 | 字节数 |")
    lines.append("| --- | ---: | ---: |")
    for ext, info in payload["directorySummary"]["byExtension"].items():
        lines.append(f"| `{md_escape(ext)}` | {info['files']} | {info['bytes']} |")
    lines.append("")

    lines.append("## 3. 交付物双副本一致性")
    lines.append("")
    lines.append("| 文件 | artifacts | tools | 双副本一致 | 状态 |")
    lines.append("| --- | --- | --- | --- | --- |")
    for check in payload["deliverables"]:
        lines.append(
            f"| `{md_escape(check['name'])}` | {check['artifactsExists']} | {check['toolsExists']} | "
            f"{check['copiesMatch']} | `{check['status']}` |"
        )
    lines.append("")

    lines.append("## 4. K1/K2/K4 Token 用量与缓存")
    lines.append("")
    lines.append("| target | prompt | completion | total | cache hit | cache miss | 缓存命中率 |")
    lines.append("| --- | ---: | ---: | ---: | ---: | ---: | ---: |")
    for target in ("k1", "k2", "k4"):
        usage = payload["usage"]["byTarget"][target]
        rate = cache_rate(usage)
        lines.append(
            f"| {target} | {usage['prompt_tokens']} | {usage['completion_tokens']} | {usage['total_tokens']} | "
            f"{usage['prompt_cache_hit_tokens']} | {usage['prompt_cache_miss_tokens']} | "
            f"{'n/a' if rate is None else f'{rate * 100:.2f}%'} |"
        )
    totals = payload["usage"]["k1k2k4Totals"]
    total_rate = payload["usage"]["cacheHitRate"]
    total_rate_text = "n/a" if total_rate is None else f"{total_rate * 100:.2f}%"
    lines.append(
        f"| **K1+K2+K4** | **{totals['prompt_tokens']}** | **{totals['completion_tokens']}** | "
        f"**{totals['total_tokens']}** | **{totals['prompt_cache_hit_tokens']}** | "
        f"**{totals['prompt_cache_miss_tokens']}** | "
        f"**{total_rate_text}** |"
    )
    lines.append("")
    if payload["usage"]["summaries"]:
        lines.append("### 4.1 summary 明细")
        lines.append("")
        lines.append("| summary | target | tasks | 成功 | 失败 | 输出行 | total tokens | 计入正式汇总 | 排除原因 |")
        lines.append("| --- | --- | ---: | ---: | ---: | ---: | ---: | --- | --- |")
        for summary in payload["usage"]["summaries"]:
            usage = summary.get("usage", {})
            lines.append(
                f"| `{md_escape(Path(summary['path']).name)}` | {summary.get('target')} | "
                f"{summary.get('tasksTotal', '-')} | {summary.get('succeededThisRun', '-')} | "
                f"{summary.get('failedThisRun', '-')} | {summary.get('outputLinesTotal', '-')} | "
                f"{usage.get('total_tokens', '-')} | {summary.get('includedInTotals', False)} | "
                f"{md_escape(summary.get('exclusionReason') or '-')} |"
            )
        lines.append("")
    if payload["usage"].get("excludedSummaryCount"):
        lines.append(
            f"> 已从正式 K1/K2/K4 汇总排除 {payload['usage']['excludedSummaryCount']} 个 smoke/probe/非目标 summary；"
            "避免把冒烟结果冒充全量结果。"
        )
        lines.append("")
    if payload["usage"]["missingTargets"]:
        lines.append("> 缺少正式 summary 的 target：" + "、".join(payload["usage"]["missingTargets"]) + "（未估算）。")
        lines.append("")

    lines.append("## 5. 文件清单")
    lines.append("")
    lines.append("完整路径/字节/行数/SHA-256 见 `KB_ENRICHMENT_MANIFEST.json`；此处仅列文件。")
    lines.append("")
    for item in payload["files"]:
        lines.append(f"- `{item['path']}` ({item['bytes']} B)")
    lines.append("")
    lines.append("## 6. 说明与边界")
    lines.append("")
    for note in payload["notes"]:
        lines.append(f"- {note}")
    lines.append("")
    return "\n".join(lines)


# ---------------------------------------------------------------------------
# CLI
# ---------------------------------------------------------------------------


def build_parser() -> argparse.ArgumentParser:
    parser = argparse.ArgumentParser(
        description="K1/K2/K4 知识工程产物校验、去幻觉、冲突雷达与独立清单",
        epilog=(
            "退出码: 0=成功, 2=参数/输入错误, 3=无可用数据, 1=未预期错误。"
            "默认输出为 artifacts/.../kb_enrichment/outputs 与 tools/.../kb_enrichment/outputs；"
            "--fixture-out 时两份副本写到该目录下 artifacts_outputs/ 与 tools_outputs/，不触碰正式产物。"
        ),
    )
    parser.add_argument("--target", required=True, choices=["k1", "k2", "k4", "manifest"])
    parser.add_argument("--kb-dir", type=Path, default=DEFAULT_KB_DIR, help=f"默认 {rel_display(DEFAULT_KB_DIR)}")
    parser.add_argument(
        "--artifacts-dir", type=Path, default=DEFAULT_ARTIFACTS_DIR,
        help=f"默认 {rel_display(DEFAULT_ARTIFACTS_DIR)}",
    )
    parser.add_argument(
        "--outputs-dir", type=Path, default=None,
        help="默认 <artifacts-dir>/outputs；K1/K2/K4 的主输出目录",
    )
    parser.add_argument("--chunks", type=Path, default=DEFAULT_CHUNKS, help="chunks_2025.jsonl 只读基线")
    parser.add_argument("--queries", type=Path, default=DEFAULT_QUERIES, help="口语问法只读基线（K1 证据校验）")
    parser.add_argument("--registry", type=Path, default=None, help="K4 registry；默认在 outputs/kb inputs 自动发现")
    parser.add_argument(
        "--prompts-dir", type=Path, default=DEFAULT_PROMPTS_DIR,
        help=f"manifest 扫描的提示词目录，默认 {rel_display(DEFAULT_PROMPTS_DIR)}",
    )
    parser.add_argument(
        "--input-glob", action="append", default=None,
        help="覆盖输入发现；可重复。含路径分隔符时相对当前目录，否则相对 --outputs-dir。",
    )
    parser.add_argument("--fixture-out", type=Path, default=None, help="自测输出根；设置后不写正式 outputs/tools")
    parser.add_argument("--dry-run", action="store_true", help="只计算并打印统计，不写任何文件")
    parser.add_argument("--timestamp", default=None, help="写入生成时间；默认 null 以保证可重复。传 now 使用当前 UTC")
    return parser


def resolve_input_files(args: argparse.Namespace, target: str) -> list[Path]:
    patterns = args.input_glob or DEFAULT_GLOBS[target]
    files: list[Path] = []
    for pattern in patterns:
        candidate = Path(pattern)
        if candidate.is_absolute():
            matched = [candidate] if candidate.is_file() else []
        elif "/" in pattern or "\\" in pattern or pattern.startswith("."):
            matched = sorted(Path.cwd().glob(pattern))
        else:
            matched = sorted(args.outputs_dir.glob(pattern))
        for path in matched:
            if not path.is_file():
                continue
            if not args.input_glob and any(marker in path.name.lower() for marker in DEFAULT_INPUT_EXCLUDE_MARKERS):
                continue
            files.append(path.resolve())
    # 去重并按路径排序，确保分片顺序稳定。
    unique = sorted(set(files), key=lambda p: p.as_posix())
    if not unique:
        search_dir = args.outputs_dir if not args.input_glob else Path.cwd()
        raise InputError(
            f"未发现 {target.upper()} 输入文件；pattern={patterns}，搜索目录={search_dir}。"
            f"请先完成正式跑批或显式传 --input-glob。"
        )
    return unique


def resolve_registry(args: argparse.Namespace) -> Path:
    if args.registry is not None:
        path = args.registry.resolve()
        if not path.exists():
            raise InputError(f"--registry 不存在: {rel_display(path)}")
        return path
    candidates = [
        (args.outputs_dir / "k4_phrase_registry.json").resolve(),
        (args.kb_dir / "inputs" / "k4_phrase_registry.json").resolve(),
        (args.kb_dir / "k4_phrase_registry.json").resolve(),
    ]
    for path in candidates:
        if path.exists():
            return path
    raise InputError(
        "未找到 k4_phrase_registry.json；已查找: "
        + "、".join(rel_display(path) for path in candidates)
    )


def main(argv: Sequence[str] | None = None) -> int:
    parser = build_parser()
    args = parser.parse_args(argv)
    try:
        args.kb_dir = args.kb_dir.resolve()
        args.artifacts_dir = args.artifacts_dir.resolve()
        args.outputs_dir = (args.outputs_dir.resolve() if args.outputs_dir else args.artifacts_dir / "outputs")
        args.chunks = args.chunks.resolve()
        args.queries = args.queries.resolve()
        args.prompts_dir = args.prompts_dir.resolve()
        args.timestamp = resolve_timestamp(args.timestamp)
        if args.fixture_out is not None:
            args.fixture_out = args.fixture_out.resolve()

        if args.target == "manifest":
            outcome = run_manifest(args)
        else:
            input_files = resolve_input_files(args, args.target)
            if args.target == "k1":
                outcome = run_k1(args, input_files)
            elif args.target == "k2":
                outcome = run_k2(args, input_files)
            else:
                registry_path = resolve_registry(args)
                outcome = run_k4(args, input_files, registry_path)

        written = write_bundle(outcome["files"], args, manifest_mode=(args.target == "manifest"))
        result = {
            "target": args.target,
            "status": "ok",
            "dryRun": bool(args.dry_run),
            "stats": outcome["result_stats"],
            "outputs": written,
        }
        print(json.dumps(result, ensure_ascii=False, sort_keys=True))
        return 0
    except InputError as exc:
        eprint(f"ERROR [input]: {exc}")
        return 2
    except NoDataError as exc:
        eprint(f"ERROR [no-data]: {exc}")
        return 3
    except KeyboardInterrupt:
        eprint("ERROR [interrupted]")
        return 1
    except Exception as exc:  # noqa: BLE001 - CLI 边界统一转为稳定退出码
        eprint(f"ERROR [internal]: {type(exc).__name__}: {exc}")
        return 1


if __name__ == "__main__":
    sys.exit(main())
