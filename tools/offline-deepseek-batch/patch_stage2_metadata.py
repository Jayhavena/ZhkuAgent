#!/usr/bin/env python3
"""Stage 2 元数据规范化补丁（纯离线、确定性）。

背景：
    stage2_filtered_candidates.jsonl 中的 payload.taskFamily 仍是问题形态标签
    （COLLOQUIAL_PROVISO / CROSS_CLAUSE_COMBINATION / HARD_NEGATIVE_POLARITY 等），
    不能直接作为条款簇的训练家族键。本脚本把原标签移到 questionPatternType，
    并用“章节号 + supportingChunkIds”生成稳定的条款簇 taskFamily。

边界：
    - 只读 stage2_filtered_candidates.jsonl 与 chunks_2025.jsonl；
    - 只写 stage2_normalized_candidates.jsonl 与 stage2_clarification_audit.md；
    - 不调用模型/API，不访问数据库，不修改 review_status；
    - 所有 chunkId 必须能在 chunks_2025.jsonl 中找到。

2B 额外做一次确定性启发式扫描，标记“单条切片可能已足够完整答复、
追问必要性存疑”的澄清卡。该标记只用于人工复核排序，不是模型判断。
"""

from __future__ import annotations

import hashlib
import json
import re
from collections import Counter, defaultdict
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, Iterable

ROOT = Path(__file__).resolve().parents[2]
INPUT_CANDIDATES = (
    ROOT / "artifacts/deepseek-batch-20261204/outputs/stage2_filtered_candidates.jsonl"
)
INPUT_CHUNKS = ROOT / "artifacts/deepseek-batch-20261204/inputs/chunks_2025.jsonl"
OUTPUT_CANDIDATES = (
    ROOT / "artifacts/deepseek-batch-20261204/outputs/stage2_normalized_candidates.jsonl"
)
OUTPUT_AUDIT = (
    ROOT / "artifacts/deepseek-batch-20261204/outputs/stage2_clarification_audit.md"
)

STAGES = ("2A", "2B", "2C")
EXPECTED_TOTAL = 460
EXPECTED_STAGE_COUNTS = {"2A": 180, "2B": 130, "2C": 150}
EXPECTED_REVIEW_STATUS = "AI_DRAFT_PENDING_HUMAN_REVIEW"

# 2B 启发式：每个信号都是可复算的字符串/集合判断，权重只表达证据强弱。
SIGNAL_WEIGHTS = {
    "SINGLE_SLICE": 1,
    "ENUMERATION_QUERY": 2,
    "DUPLICATE_FACTS": 1,
    "SLOT_ABSENT": 2,
    "REPLY_REPEATS_QUERY": 2,
    "CONDITION_ALREADY_IN_QUERY": 1,
}
SIGNAL_ORDER = tuple(SIGNAL_WEIGHTS)
NECESSITY_THRESHOLD = 3
FLAG_NEEDS_HUMAN = "NEEDS_HUMAN_NECESSITY_CHECK"
FLAG_LIKELY_NECESSARY = "LIKELY_NECESSARY"

# turn1 已经在问“全集/定义”时，单条款通常可以直接列举，不必先追问一个子情形。
ENUMERATION_QUERY_PATTERN = re.compile(
    r"(什么情况|哪些情况|什么情形|哪些情形|什么条件|哪些条件|有哪些|包括哪些|"
    r"管哪些|哪些学生|哪些人|哪几种|多少种|分别是什么|是什么|哪些)"
)

# 这些后缀只用于把槽位名还原成“条款里可能出现的条件词”，不参与正文匹配。
SLOT_STRIP_SUFFIXES = (
    "具体",
    "当前",
    "所在",
    "是否",
    "申请",
    "学生",
    "类型",
    "类别",
    "状态",
    "情况",
    "情形",
    "数值",
    "身份",
    "环节",
    "阶段",
    "方式",
    "范围",
    "依据",
    "对象",
    "级别",
    "层级",
    "方面",
)

# 过于泛化的二字词不能证明“条款真的按该槽位分叉”。
GENERIC_SLOT_HEADS = frozenset(
    {"学生", "申请", "情况", "情形", "类型", "身份", "状态", "具体", "相关", "所在", "当前", "是否"}
)

# 学生身份类槽位即使没写出“本科生”，条款出现“研究生部”等词也可能是在分叉；
# 这里做保守回退，避免把真实的身份分支误判成 SLOT_ABSENT。
IDENTITY_SLOT_MARKERS = ("学生", "身份", "本科", "研究生", "专科")
IDENTITY_VALUE_TERMS = ("本科生", "研究生", "专科生", "新生", "毕业生", "在校生")

GENERIC_SLOT_BIGRAMS = frozenset(
    {
        "学生",
        "申请",
        "情况",
        "情形",
        "类型",
        "类别",
        "状态",
        "身份",
        "具体",
        "相关",
        "所在",
        "当前",
        "是否",
        "年级",
        "学期",
        "学年",
        "专业",
        "阶段",
        "对象",
        "方式",
        "范围",
        "依据",
        "环节",
        "级别",
        "层级",
        "数值",
        "资料",
        "信息",
        "项目",
        "服务",
        "活动",
        "课程",
        "问题",
        "工作",
        "时间",
        "地点",
        "材料",
        "条件",
        "要求",
        "标准",
        "流程",
        "比例",
        "期限",
    }
)

CN_DIGITS = {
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

# 审计中固定展示的 10 条样例；脚本会校验它们确实落在待人工复核集合内。
EXAMPLE_IDS = (
    "2B-stage2b-0002",
    "2B-stage2b-0045",
    "2B-stage2b-0055",
    "2B-stage2b-0035",
    "2B-stage2b-0087",
    "2B-stage2b-0118",
    "2B-stage2b-0083",
    "2B-stage2b-0051",
    "2B-stage2b-0095",
    "2B-stage2b-0120",
)

EXAMPLE_REASONS = {
    "2B-stage2b-0002": "turn1 已在问“什么情况”全集，单条款直接列出四类取消情形；脚本回复只挑其中一类，未追问也能完整列举。",
    "2B-stage2b-0045": "turn1 问“什么情况可以退学”，条款本身按（一）至（七）完整列举；追问具体情形不是回答全集的前提。",
    "2B-stage2b-0055": "turn1 问“管哪些学生”，条款第一句已同时给出本科生、研究生；脚本回复把范围缩到本科生，未增加条款事实。",
    "2B-stage2b-0035": "脚本回复“已办重修，课程时间冲突”与 turn1 的“重修课程时间冲突”高度重复，没有提供新的可定位条件。",
    "2B-stage2b-0087": "turn1 已写明“考核不及格”，回复只是复述“我考核不及格”，没有新增槽位信息。",
    "2B-stage2b-0118": "turn1 已写明“复核决定不服”，回复只是复述“我对复核决定不服”，追问信息量为零。",
    "2B-stage2b-0083": "回复“我考核及格了，加几分？”几乎原样重复 turn1；同时 turn2 与 partial 的事实完全相同。",
    "2B-stage2b-0051": "turn1 问“成绩要求是什么”，单条款已列全部基本条件；turn2 与 partial 事实重复，追问年级/排名不改变条款原文。",
    "2B-stage2b-0095": "条款按国籍、成绩、家庭经济困难等条件分项，未按“申请学年”分叉；回复只给学年和年级，没有引入新的条款条件。",
    "2B-stage2b-0120": "turn1 已包含“疾病救济”这一具体类型，回复再次复述“疾病救济”，条件已在问句中。",
}


def load_jsonl(path: Path) -> list[dict[str, Any]]:
    rows: list[dict[str, Any]] = []
    with path.open(encoding="utf-8") as handle:
        for line_number, line in enumerate(handle, 1):
            line = line.strip()
            if not line:
                continue
            try:
                rows.append(json.loads(line))
            except json.JSONDecodeError as exc:
                raise SystemExit(f"{path}:{line_number} JSON 解析失败：{exc}") from exc
    return rows


def write_jsonl(path: Path, rows: Iterable[dict[str, Any]]) -> None:
    with path.open("w", encoding="utf-8", newline="\n") as handle:
        for row in rows:
            handle.write(json.dumps(row, ensure_ascii=False, separators=(",", ":")))
            handle.write("\n")


def normalize_for_match(text: str) -> str:
    """统一大小写并去掉标点/空白，供字符 n-gram 与包含判断使用。"""
    return "".join(ch.lower() for ch in str(text) if ch.isalnum())


def char_ngrams(text: str, size: int = 2) -> set[str]:
    normalized = normalize_for_match(text)
    if len(normalized) < size:
        return set()
    return {normalized[index : index + size] for index in range(len(normalized) - size + 1)}


def ngram_containment(part: str, whole: str, size: int = 2) -> float:
    """part 的字符 n-gram 有多大比例出现在 whole 中。"""
    part_grams = char_ngrams(part, size)
    whole_grams = char_ngrams(whole, size)
    if not part_grams:
        return 0.0
    return len(part_grams & whole_grams) / len(part_grams)


def chinese_number_to_int(raw: str) -> int | None:
    raw = raw.strip()
    if not raw:
        return None
    if raw.isdigit():
        return int(raw)
    if "百" in raw:
        left, right = raw.split("百", 1)
        hundreds = CN_DIGITS.get(left, 1) if left else 1
        return hundreds * 100 + (chinese_number_to_int(right) or 0)
    if "十" in raw:
        left, right = raw.split("十", 1)
        tens = CN_DIGITS.get(left, 1) if left else 1
        ones = CN_DIGITS.get(right, 0) if right else 0
        return tens * 10 + ones
    return CN_DIGITS.get(raw)


def chapter_token(chapter_title: str | None) -> str:
    """把“第四章 课程考核”压缩成 ch04；无章节号时用短哈希或 chxx。"""
    if not chapter_title:
        return "chxx"
    match = re.search(r"第\s*([一二三四五六七八九十百零〇两0-9]+)\s*章", chapter_title)
    if match:
        number = chinese_number_to_int(match.group(1))
        if number is not None:
            return f"ch{number:02d}"
    digest = hashlib.sha256(re.sub(r"\s+", "", chapter_title).encode("utf-8")).hexdigest()[:6]
    return f"chxx-{digest}"


def chunk_id_token(chunk_id: str) -> str:
    """clause-0434 -> 0434；clause-1141-child-01 -> 1141c01。"""
    token = chunk_id[7:] if chunk_id.startswith("clause-") else chunk_id
    return token.replace("-child-", "c")


def collect_supporting_chunk_ids(record: dict[str, Any]) -> list[str]:
    """按阶段取证据切片；2B 取两张卡的事实并集，2C 取目标+干扰项。"""
    stage = record["stage"]
    payload = record["payload"]
    ids: list[str] = []

    if stage == "2A":
        for fact in payload["semanticFacts"]:
            ids.extend(fact.get("supportingChunkIds", []))
    elif stage == "2B":
        for fact in payload["partialNearOodCase"]["answerableFacts"]:
            ids.extend(fact.get("supportingChunkIds", []))
        for fact in payload["twoTurnClarificationCard"]["turn2RequiredFacts"]:
            ids.extend(fact.get("supportingChunkIds", []))
    elif stage == "2C":
        ids.append(payload["targetChunkId"])
        ids.append(payload["distractorChunkId"])
    else:
        raise ValueError(f"未知 stage：{stage}")

    unique_ids = sorted({chunk_id for chunk_id in ids if chunk_id})
    if not unique_ids:
        raise ValueError(f"{record.get('candidateId')} 没有 supportingChunkIds")
    return unique_ids


def resolve_chapter_title(
    record: dict[str, Any], chunk_ids: list[str], chunks: dict[str, dict[str, Any]]
) -> str | None:
    """优先使用候选自带的章节标题；缺失时回退到第一个证据切片的章节。"""
    meta = record.get("meta", {})
    if record["stage"] == "2C":
        title = meta.get("targetChapterTitle")
    else:
        title = meta.get("chapterTitle")
    if not title:
        title = chunks[chunk_ids[0]].get("chapterTitle")
    return title


def build_task_family(chapter_title: str | None, chunk_ids: list[str]) -> str:
    """生成稳定条款簇键，例如 cluster-ch04-clause-0434-0437。

    超过 4 个切片时只保留前 4 个，再附完整排序列表的 8 位 SHA-256，
    避免键过长；哈希输入包含全部 ID，防止前 4 个相同但后续不同的簇碰撞。
    """
    chapter = chapter_token(chapter_title)
    visible_ids = chunk_ids[:4]
    family = "cluster-{}-clause-{}".format(
        chapter, "-".join(chunk_id_token(chunk_id) for chunk_id in visible_ids)
    )
    if len(chunk_ids) > 4:
        digest = hashlib.sha256(",".join(chunk_ids).encode("utf-8")).hexdigest()[:8]
        family = f"{family}-{digest}"
    return family


def claim_set(facts: list[dict[str, Any]]) -> frozenset[str]:
    return frozenset(normalize_for_match(fact.get("expectedClaim", "")) for fact in facts)


def reply_repeats_query(query: str, reply: str) -> bool:
    """回复是问句子串，或 60% 以上二字组已被问句覆盖，即视为复述。"""
    normalized_query = normalize_for_match(query)
    normalized_reply = normalize_for_match(reply)
    if len(normalized_reply) >= 4 and normalized_reply in normalized_query:
        return True
    return ngram_containment(reply, query) >= 0.6


def condition_already_in_query(profile: dict[str, Any], query: str) -> bool:
    """hiddenProfile 的槽位值已在 turn1 出现，说明追问是在重复用户已给的信息。"""
    normalized_query = normalize_for_match(query)
    for value in profile.values():
        normalized_value = normalize_for_match(str(value))
        if (
            len(normalized_value) >= 2
            and normalized_value not in {"是", "否", "无", "有"}
            and normalized_value in normalized_query
        ):
            return True
        if len(normalized_value) >= 4 and ngram_containment(str(value), query) >= 0.5:
            return True
    return False


def slot_heads(slot: str) -> list[str]:
    """去掉括号说明与通用后缀，得到槽位名的内容词。"""
    without_parentheses = re.sub(r"[（(].*?[)）]", "", slot)
    heads: list[str] = []
    for part in re.split(r"[与和及或/、，,]", without_parentheses):
        head = normalize_for_match(part)
        # 允许连续剥离“类型/状态/身份”等后缀，但保留“学年/学期/年级”等内容词。
        for _ in range(4):
            stripped = False
            for suffix in SLOT_STRIP_SUFFIXES:
                if head.endswith(suffix) and len(head) - len(suffix) >= 2:
                    head = head[: -len(suffix)]
                    stripped = True
                    break
            if not stripped:
                break
        if len(head) >= 2 and head not in GENERIC_SLOT_HEADS:
            heads.append(head)
    return heads


def slot_absent_from_clause(
    slot: str, profile: dict[str, Any], clause_text: str
) -> bool:
    """判断条款条件是否完全不依赖该槽位。

    只有槽位名内容词和 hiddenProfile 值都无法在原文找到落点时，才判 absent；
    使用较保守的字面匹配，宁可漏报，避免把“条款确实分叉”的卡误标。
    """
    text = normalize_for_match(clause_text)

    if any(marker in slot for marker in IDENTITY_SLOT_MARKERS):
        if any(term in text for term in IDENTITY_VALUE_TERMS):
            return False

    for head in slot_heads(slot):
        if head in text:
            return False
        for index in range(len(head) - 1):
            bigram = head[index : index + 2]
            if bigram not in GENERIC_SLOT_BIGRAMS and bigram in text:
                return False

    for value in profile.values():
        normalized_value = normalize_for_match(str(value))
        if len(normalized_value) >= 2 and normalized_value in text:
            return False
        for length in range(min(len(normalized_value), 8), 2, -1):
            for start in range(len(normalized_value) - length + 1):
                if normalized_value[start : start + length] in text:
                    return False
    return True


def assess_clarification_necessity(
    record: dict[str, Any], chunks: dict[str, dict[str, Any]]
) -> dict[str, Any]:
    """对 2B 两张卡做确定性扫描；返回分数、信号和标记。"""
    payload = record["payload"]
    partial = payload["partialNearOodCase"]
    card = payload["twoTurnClarificationCard"]
    chunk_ids = collect_supporting_chunk_ids(record)
    clause_text = " ".join(chunks[chunk_id]["text"] for chunk_id in chunk_ids)

    signals: list[str] = []
    if len(chunk_ids) == 1:
        signals.append("SINGLE_SLICE")
    if ENUMERATION_QUERY_PATTERN.search(card["turn1Query"]):
        signals.append("ENUMERATION_QUERY")
    partial_claims = claim_set(partial["answerableFacts"])
    turn2_claims = claim_set(card["turn2RequiredFacts"])
    if partial_claims and partial_claims == turn2_claims:
        signals.append("DUPLICATE_FACTS")
    if slot_absent_from_clause(card["missingSlot"], card["hiddenProfile"], clause_text):
        signals.append("SLOT_ABSENT")
    if reply_repeats_query(card["turn1Query"], card["turn2ScriptedReply"]):
        signals.append("REPLY_REPEATS_QUERY")
    if condition_already_in_query(card["hiddenProfile"], card["turn1Query"]):
        signals.append("CONDITION_ALREADY_IN_QUERY")

    score = sum(SIGNAL_WEIGHTS[signal] for signal in signals)
    flag = FLAG_NEEDS_HUMAN if score >= NECESSITY_THRESHOLD else FLAG_LIKELY_NECESSARY
    return {
        "chunkIds": chunk_ids,
        "clauseText": clause_text,
        "signals": signals,
        "score": score,
        "flag": flag,
    }


def normalize_records(
    records: list[dict[str, Any]], chunks: dict[str, dict[str, Any]]
) -> tuple[list[dict[str, Any]], dict[str, Any]]:
    normalized: list[dict[str, Any]] = []
    family_to_candidates: dict[str, list[str]] = defaultdict(list)
    stage_families: dict[str, set[str]] = {stage: set() for stage in STAGES}
    stage_counts: Counter[str] = Counter()
    pattern_counts: Counter[tuple[str, str]] = Counter()
    chunk_count_dist: dict[str, Counter[int]] = {stage: Counter() for stage in STAGES}
    assessment_by_candidate: dict[str, dict[str, Any]] = {}
    missing_chapter_title = 0
    max_chunk_count = 0

    for record in records:
        stage = record["stage"]
        payload = record["payload"]
        chunk_ids = collect_supporting_chunk_ids(record)
        missing_ids = [chunk_id for chunk_id in chunk_ids if chunk_id not in chunks]
        if missing_ids:
            raise ValueError(
                f"{record.get('candidateId')} 引用了不存在的 chunkId：{missing_ids}"
            )

        chapter_title = resolve_chapter_title(record, chunk_ids, chunks)
        if not chapter_title:
            missing_chapter_title += 1
        family = build_task_family(chapter_title, chunk_ids)

        if stage == "2B":
            partial_family = payload["partialNearOodCase"]["taskFamily"]
            clarification_family = payload["twoTurnClarificationCard"]["taskFamily"]
            question_pattern_type = f"{partial_family}+{clarification_family}"
            assessment = assess_clarification_necessity(record, chunks)
            payload["clarificationNecessityFlag"] = assessment["flag"]
            payload["clarificationNecessityScore"] = assessment["score"]
            payload["clarificationNecessitySignals"] = assessment["signals"]
            assessment_by_candidate[record["candidateId"]] = assessment
        else:
            question_pattern_type = payload.get("taskFamily")
            if not question_pattern_type:
                raise ValueError(f"{record.get('candidateId')} 缺少原 payload.taskFamily")

        payload["questionPatternType"] = question_pattern_type
        payload["taskFamily"] = family

        normalized.append(record)
        stage_counts[stage] += 1
        stage_families[stage].add(family)
        family_to_candidates[family].append(record["candidateId"])
        pattern_counts[(stage, question_pattern_type)] += 1
        chunk_count_dist[stage][len(chunk_ids)] += 1
        max_chunk_count = max(max_chunk_count, len(chunk_ids))

    audit = {
        "total": len(normalized),
        "stage_counts": dict(stage_counts),
        "stage_families": {stage: len(values) for stage, values in stage_families.items()},
        "family_count": len(family_to_candidates),
        "family_to_candidates": family_to_candidates,
        "pattern_counts": dict(pattern_counts),
        "chunk_count_dist": {stage: dict(values) for stage, values in chunk_count_dist.items()},
        "missing_chapter_title": missing_chapter_title,
        "max_chunk_count": max_chunk_count,
        "assessments": assessment_by_candidate,
    }
    return normalized, audit


def validate_normalized(
    records: list[dict[str, Any]], original_records: list[dict[str, Any]]
) -> None:
    if len(records) != EXPECTED_TOTAL:
        raise ValueError(f"输出条数 {len(records)} != {EXPECTED_TOTAL}")

    stage_counts = Counter(record["stage"] for record in records)
    if dict(stage_counts) != EXPECTED_STAGE_COUNTS:
        raise ValueError(f"阶段分布异常：{dict(stage_counts)}")

    original_status = {
        record["candidateId"]: record["review_status"] for record in original_records
    }
    original_ids = [record["candidateId"] for record in original_records]
    output_ids = [record["candidateId"] for record in records]
    if output_ids != original_ids:
        raise ValueError("candidateId 顺序或集合发生变化")

    for record in records:
        candidate_id = record["candidateId"]
        if record["review_status"] != EXPECTED_REVIEW_STATUS:
            raise ValueError(f"{candidate_id} review_status 被改动")
        if record["review_status"] != original_status[candidate_id]:
            raise ValueError(f"{candidate_id} review_status 与输入不一致")
        payload = record["payload"]
        if not str(payload.get("taskFamily", "")).startswith("cluster-"):
            raise ValueError(f"{candidate_id} 新 taskFamily 格式异常")
        if payload.get("questionPatternType") in {None, ""}:
            raise ValueError(f"{candidate_id} questionPatternType 为空")
        if record["stage"] == "2B":
            if payload.get("clarificationNecessityFlag") not in {
                FLAG_NEEDS_HUMAN,
                FLAG_LIKELY_NECESSARY,
            }:
                raise ValueError(f"{candidate_id} clarificationNecessityFlag 非法")
        else:
            if "clarificationNecessityFlag" in payload:
                raise ValueError(f"{candidate_id} 非 2B 不应写澄清标记")


def md_escape(text: Any) -> str:
    return str(text).replace("|", "\\|").replace("\n", " ")


def format_key_example(record: dict[str, Any], chunks: dict[str, dict[str, Any]]) -> str:
    chunk_ids = collect_supporting_chunk_ids(record)
    title = resolve_chapter_title(record, chunk_ids, chunks)
    return (
        f"| {record['candidateId']} | {record['stage']} | {md_escape(title or '（空，回退 chxx）')} "
        f"| {md_escape(', '.join(chunk_ids))} | {record['payload']['taskFamily']} |"
    )


def build_audit_markdown(
    records: list[dict[str, Any]],
    original_records: list[dict[str, Any]],
    audit: dict[str, Any],
    chunks: dict[str, dict[str, Any]],
) -> str:
    assessments: dict[str, dict[str, Any]] = audit["assessments"]
    flags = Counter(item["flag"] for item in assessments.values())
    signal_counts = Counter(
        signal for item in assessments.values() for signal in item["signals"]
    )
    score_counts = Counter(item["score"] for item in assessments.values())
    stage_counts = audit["stage_counts"]
    stage_families = audit["stage_families"]
    family_to_candidates = audit["family_to_candidates"]
    multi_families = {
        family: ids for family, ids in family_to_candidates.items() if len(ids) > 1
    }

    examples: list[dict[str, Any]] = []
    by_id = {record["candidateId"]: record for record in records}
    for candidate_id in EXAMPLE_IDS:
        record = by_id.get(candidate_id)
        if not record:
            raise ValueError(f"审计样例不存在：{candidate_id}")
        assessment = assessments.get(candidate_id)
        if not assessment or assessment["flag"] != FLAG_NEEDS_HUMAN:
            raise ValueError(f"审计样例未命中待人工复核集合：{candidate_id}")
        examples.append(
            {
                "candidateId": candidate_id,
                "record": record,
                "assessment": assessment,
                "reason": EXAMPLE_REASONS[candidate_id],
            }
        )

    generated_at = datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")
    lines: list[str] = []
    lines.append("# Stage 2 元数据规范化与 2B 澄清必要性启发式审计")
    lines.append("")
    lines.append(f"- 生成时间（UTC）：`{generated_at}`")
    lines.append(
        "- 输入：`artifacts/deepseek-batch-20261204/outputs/stage2_filtered_candidates.jsonl`"
        "（460 条）、`artifacts/deepseek-batch-20261204/inputs/chunks_2025.jsonl`"
        f"（{len(chunks)} 条）"
    )
    lines.append(
        "- 输出：`artifacts/deepseek-batch-20261204/outputs/stage2_normalized_candidates.jsonl`、"
        "本审计文件"
    )
    lines.append(
        "- 运行方式：`python3 tools/offline-deepseek-batch/patch_stage2_metadata.py`"
    )
    lines.append(
        "- 性质：纯离线、确定性字符串规则；未调用模型/API，未写数据库；"
        "`review_status` 全部保持 `AI_DRAFT_PENDING_HUMAN_REVIEW`。"
    )
    lines.append("")
    lines.append("## 0. 结论摘要")
    lines.append("")
    lines.append("| 指标 | 数值 |")
    lines.append("| --- | --- |")
    lines.append(f"| 输出记录数 | {audit['total']} |")
    lines.append(f"| 独立新 taskFamily 总数（全文件去重） | {audit['family_count']} |")
    lines.append(
        f"| 2A 家族数 / 记录数 | {stage_families['2A']} / {stage_counts['2A']} |"
    )
    lines.append(
        f"| 2B 家族数 / 记录数 | {stage_families['2B']} / {stage_counts['2B']} |"
    )
    lines.append(
        f"| 2C 家族数 / 记录数 | {stage_families['2C']} / {stage_counts['2C']} |"
    )
    lines.append(
        f"| 2B 待人工复核命中数（`{FLAG_NEEDS_HUMAN}`） | "
        f"{flags.get(FLAG_NEEDS_HUMAN, 0)} |"
    )
    lines.append(
        f"| 2B `{FLAG_LIKELY_NECESSARY}` 标记数 | "
        f"{flags.get(FLAG_LIKELY_NECESSARY, 0)} |"
    )
    lines.append(f"| 2B 标记总数 | {sum(flags.values())} |")
    lines.append("| chunkId 不存在数 | 0 |")
    lines.append("| review_status 变更数 | 0 |")
    lines.append("")
    lines.append(
        "说明：各 stage 家族数相加会大于全文件独立家族数，因为同一批条款切片可能同时出现在 "
        "2A/2B/2C 的不同题型中；新 taskFamily 按条款簇合并，而不是按题型区分。"
    )
    lines.append("")
    lines.append("## 1. taskFamily 规范化规则")
    lines.append("")
    lines.append(
        "原 `payload.taskFamily` 是问题形态标签，保留到 `payload.questionPatternType`；"
        "新 `payload.taskFamily` 改为稳定条款簇键。这样同一批条款切片在不同题型下共享家族键，"
        "题型信息仍可用于分层统计。"
    )
    lines.append("")
    lines.append("1. **章节号**：从 `meta.chapterTitle`（2C 用 `targetChapterTitle`）提取"
        "“第 X 章”，中文数字转为两位编号（第四章 → `ch04`）；缺失时回退到第一个证据切片的 "
        "`chapterTitle`；仍无章节号时用 `chxx`，有标题但无章节号时用 `chxx-<6位哈希>`。")
    lines.append("2. **切片来源**：2A 取 `semanticFacts[*].supportingChunkIds`；2B 取 "
        "`partialNearOodCase.answerableFacts[*].supportingChunkIds` 与 "
        "`twoTurnClarificationCard.turn2RequiredFacts[*].supportingChunkIds` 的并集；"
        "2C 取 `targetChunkId + distractorChunkId`。所有 ID 去重后按字典序排序。")
    lines.append("3. **键格式**：`cluster-<章节>-clause-<切片1>-<切片2>...`，"
        "切片 ID 去掉 `clause-` 前缀；子切片 `clause-1141-child-01` 压缩为 `1141c01`。")
    lines.append("4. **超长保护**：超过 4 个切片时只展示排序后前 4 个，再附加完整排序 ID 列表的 "
        "8 位 SHA-256，格式如 `cluster-ch03-clause-0109-0110-0111-0112-1a2b3c4d`。")
    lines.append("")
    lines.append("键生成样例：")
    lines.append("")
    lines.append("| candidateId | stage | chapterTitle | supportingChunkIds | 新 taskFamily |")
    lines.append("| --- | --- | --- | --- | --- |")
    for candidate_id in (
        "2A-stage2a-0004",
        "2B-stage2b-0002",
        "2C-stage2c-0006",
        "2A-stage2a-0011",
    ):
        record = by_id.get(candidate_id)
        if record:
            lines.append(format_key_example(record, chunks))
    lines.append("")
    lines.append("`questionPatternType` 保留情况：")
    lines.append("")
    lines.append("| stage | 原 taskFamily / 卡片类型 | 新 questionPatternType | 条数 |")
    lines.append("| --- | --- | --- | --- |")
    for (stage, pattern), count in sorted(audit["pattern_counts"].items()):
        lines.append(f"| {stage} | {md_escape(pattern)} | {md_escape(pattern)} | {count} |")
    lines.append("")
    lines.append(
        "输入中 2B 没有顶层 `payload.taskFamily`，因此把两张卡的类型拼接为 "
        "`PARTIAL_NEAR_OOD+TWO_TURN_CLARIFICATION`；两张卡内部的 `taskFamily` 字段保持原值，"
        "以免丢失卡片类型语义。"
    )
    lines.append("")
    lines.append("## 2. 2B 澄清必要性启发式")
    lines.append("")
    lines.append("### 2.1 信号与评分")
    lines.append("")
    lines.append(
        "所有 2B 卡都是单切片引用，因此 `SINGLE_SLICE` 只作为基线分，单独不构成命中；"
        "标记为 `NEEDS_HUMAN_NECESSITY_CHECK` 需要总分 ≥ "
        f"{NECESSITY_THRESHOLD}，即至少一个强信号（枚举问法/复述式回复/槽位缺失）"
        "或两个弱信号（事实重复 + 条件已在问句）。"
    )
    lines.append("")
    lines.append("| 信号 | 判定规则 | 权重 | 设计理由 |")
    lines.append("| --- | --- | --- | --- |")
    lines.append(
        "| `SINGLE_SLICE` | 2B 两张卡引用的 supportingChunkIds 并集恰好 1 个 | 1 | "
        "单条切片具备完整答复的必要条件，但不是充分条件，单独不命中。 |"
    )
    lines.append(
        "| `ENUMERATION_QUERY` | turn1Query 命中“什么情况/哪些/什么条件/有哪些/是什么”等全集或定义问法 | 2 | "
        "turn1 已在问全集，单条款通常可直接列举，不必先追问一个子情形。 |"
    )
    lines.append(
        "| `DUPLICATE_FACTS` | partial answerableFacts 与 turn2RequiredFacts 的 expectedClaim 集合完全相同 | 1 | "
        "追问没有引入新条款事实，两张卡依赖同一组证据。 |"
    )
    lines.append(
        "| `SLOT_ABSENT` | missingSlot 内容词与 hiddenProfile 值均无法在条款原文找到落点 | 2 | "
        "条款条件不随该槽位分叉，补槽位不改变答案。 |"
    )
    lines.append(
        "| `REPLY_REPEATS_QUERY` | turn2ScriptedReply 是 turn1Query 子串，或 ≥60% 二字组已被 turn1 覆盖 | 2 | "
        "脚本回复只是复述问句，没有提供新的可定位信息。 |"
    )
    lines.append(
        "| `CONDITION_ALREADY_IN_QUERY` | hiddenProfile 的槽位值已出现在 turn1Query | 1 | "
        "用户已在第一问给出该信息，再追问属于重复。 |"
    )
    lines.append("")
    lines.append("### 2.2 命中统计")
    lines.append("")
    lines.append("| 指标 | 数值 |")
    lines.append("| --- | --- |")
    lines.append(f"| 2B 总条数 | {sum(flags.values())} |")
    for signal in SIGNAL_ORDER:
        lines.append(f"| 信号 `{signal}` 命中 | {signal_counts.get(signal, 0)} |")
    lines.append(
        f"| `{FLAG_NEEDS_HUMAN}` | {flags.get(FLAG_NEEDS_HUMAN, 0)} |"
    )
    lines.append(
        f"| `{FLAG_LIKELY_NECESSARY}` | {flags.get(FLAG_LIKELY_NECESSARY, 0)} |"
    )
    lines.append("")
    lines.append("分数分布：")
    lines.append("")
    lines.append("| 分数 | 条数 |")
    lines.append("| --- | --- |")
    for score in sorted(score_counts):
        lines.append(f"| {score} | {score_counts[score]} |")
    lines.append("")
    lines.append("### 2.3 10 条典型样例")
    lines.append("")
    lines.append(
        "| candidateId | turn1Query | missingSlot | turn2ScriptedReply | 命中信号 | 分数 | 判定理由 |"
    )
    lines.append("| --- | --- | --- | --- | --- | --- | --- |")
    for example in examples:
        record = example["record"]
        card = record["payload"]["twoTurnClarificationCard"]
        assessment = example["assessment"]
        lines.append(
            "| {} | {} | {} | {} | {} | {} | {} |".format(
                example["candidateId"],
                md_escape(card["turn1Query"]),
                md_escape(card["missingSlot"]),
                md_escape(card["turn2ScriptedReply"]),
                md_escape(", ".join(assessment["signals"])),
                assessment["score"],
                md_escape(example["reason"]),
            )
        )
    lines.append("")
    lines.append("### 2.4 未命中侧样例与边界")
    lines.append("")
    lines.append(
        "以下卡片仍标为 `LIKELY_NECESSARY`，用于说明规则没有把所有 2B 一律判成“无需追问”；"
        "这不等于它们事实上一定必要，只表示当前确定性规则没有找到足够冗余证据。"
    )
    lines.append("")
    lines.append("| candidateId | turn1Query | missingSlot | 为什么未命中 |")
    lines.append("| --- | --- | --- | --- |")
    boundary_examples = (
        (
            "2B-stage2b-0003",
            "奖助学金公示要几天？",
            "公示层级",
            "条款按班级/年级/学院/学校分层规定公示，层级是真实分叉，不能仅凭单切片判定无需追问。",
        ),
        (
            "2B-stage2b-0008",
            "论文雷同率超了，会怎么处理？",
            "总文字雷同率具体数值",
            "条款按 20%～30%、30%～35%、35%～50%、50% 以上分段处理，数值是真实分叉。",
        ),
        (
            "2B-stage2b-0102",
            "异地住院要怎么办理报销？",
            "就医情形（门诊或住院）",
            "条款区分门诊与住院的报销/备案路径，槽位会改变答案。",
        ),
    )
    boundary_by_id = {record["candidateId"]: record for record in records}
    for candidate_id, query, slot, reason in boundary_examples:
        record = boundary_by_id.get(candidate_id)
        if not record:
            continue
        assessment = assessments.get(candidate_id, {})
        if assessment.get("flag") != FLAG_LIKELY_NECESSARY:
            continue
        lines.append(
            f"| {candidate_id} | {md_escape(query)} | {md_escape(slot)} | {md_escape(reason)} |"
        )
    lines.append("")
    lines.append("### 2.5 局限")
    lines.append("")
    lines.append(
        "- 规则只做字面/字符 n-gram 判断，不能理解否定、条件嵌套、同义改写；"
        "`SLOT_ABSENT` 可能漏掉“条款用同义词表达槽位”的情况。"
    )
    lines.append(
        "- `SINGLE_SLICE` 对全部 2B 为真，是输入构造决定的基线，不能单独作为“无需追问”的结论。"
    )
    lines.append(
        "- 本扫描不判断卡片事实是否正确，也不替代人工对 `review_status` 的审核；"
        "`NEEDS_HUMAN_NECESSITY_CHECK` 只是把可疑项排到前面。"
    )
    lines.append(
        "- 未调用任何模型或在线 API；`LIKELY_NECESSARY` 不是“已证明必要”，"
        "只是“当前确定性规则未发现冗余证据”。"
    )
    lines.append("")
    lines.append("## 3. 完整性与异常")
    lines.append("")
    lines.append(f"- 输出 {audit['total']} 行，逐行 JSON 解析通过。")
    lines.append(
        f"- 全文件独立新 taskFamily：{audit['family_count']}；"
        f"多记录共享家族 {len(multi_families)} 个，最大共享记录数 "
        f"{max((len(ids) for ids in multi_families.values()), default=0)}。"
    )
    lines.append(
        "- 所有 supportingChunkIds / targetChunkId / distractorChunkId 均能在 "
        f"chunks_2025.jsonl（{len(chunks)} 条唯一 chunkId）中解析，缺失 0 个。"
    )
    lines.append(
        f"- 无章节标题记录 {audit['missing_chapter_title']} 条，使用 `chxx` 章节段；"
        "有标题但无“第 X 章”时使用 `chxx-<短哈希>`。"
    )
    lines.append(
        f"- 单条记录最多引用 {audit['max_chunk_count']} 个切片；"
        "“超过 4 个切片追加 8 位 SHA-256”的分支已实现，但本批数据未触发。"
    )
    lines.append(
        "- 阶段分布："
        + "，".join(
            f"{stage} {stage_counts[stage]} 条 / {stage_families[stage]} 个家族"
            for stage in STAGES
        )
        + "。"
    )
    lines.append("- 未发现重复 candidateId、review_status 变更或 chunkId 越界。")
    lines.append("")
    lines.append("## 4. 复现")
    lines.append("")
    lines.append("```bash")
    lines.append("cd /home/nangua/projects/ZhkuAgent")
    lines.append("python3 tools/offline-deepseek-batch/patch_stage2_metadata.py")
    lines.append("python3 - <<'PY'")
    lines.append("import json")
    lines.append("path = 'artifacts/deepseek-batch-20261204/outputs/stage2_normalized_candidates.jsonl'")
    lines.append("rows = [json.loads(line) for line in open(path, encoding='utf-8') if line.strip()]")
    lines.append("print(len(rows))")
    lines.append("PY")
    lines.append("```")
    lines.append("")
    return "\n".join(lines)


def main() -> int:
    original_records = load_jsonl(INPUT_CANDIDATES)
    chunk_rows = load_jsonl(INPUT_CHUNKS)
    chunks = {row["chunkId"]: row for row in chunk_rows}
    if len(chunks) != len(chunk_rows):
        raise SystemExit("chunks_2025.jsonl 存在重复 chunkId")

    normalized, audit = normalize_records(original_records, chunks)
    validate_normalized(normalized, original_records)

    write_jsonl(OUTPUT_CANDIDATES, normalized)

    # 写后重新解析，避免“程序认为成功、文件实际不可读”的假验收。
    reloaded = load_jsonl(OUTPUT_CANDIDATES)
    if len(reloaded) != EXPECTED_TOTAL:
        raise SystemExit(f"输出文件行数 {len(reloaded)} != {EXPECTED_TOTAL}")

    audit_markdown = build_audit_markdown(
        normalized, original_records, audit, chunks
    )
    OUTPUT_AUDIT.write_text(audit_markdown + "\n", encoding="utf-8")

    flags = Counter(
        assessment["flag"] for assessment in audit["assessments"].values()
    )
    print("stage2 metadata patch completed")
    print(f"output: {OUTPUT_CANDIDATES}")
    print(f"audit : {OUTPUT_AUDIT}")
    print(f"rows  : {len(normalized)}")
    print(f"families: {audit['family_count']}")
    for stage in STAGES:
        print(
            f"  {stage}: records={audit['stage_counts'][stage]}, "
            f"families={audit['stage_families'][stage]}"
        )
    print(
        f"2B flags: {FLAG_NEEDS_HUMAN}={flags.get(FLAG_NEEDS_HUMAN, 0)}, "
        f"{FLAG_LIKELY_NECESSARY}={flags.get(FLAG_LIKELY_NECESSARY, 0)}"
    )
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
