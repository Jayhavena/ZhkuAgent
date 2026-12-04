#!/usr/bin/env python3
"""构造阶段 3C 固定上下文三档 Prompt 输入（V0 / V1 / V2）。

设计约束：
- 60 题 = PR04 全量手册压测 32 题 + 阶段 2B 近域越界/部分缺证 28 题；
- 同一道题在三档中使用完全相同的 user_prompt 与参考切片，只有 system_prompt 不同；
- 参考切片只从阶段 1 导出的 chunks_2025.jsonl 取真实 chunk 文本，句子编号 [S0]..[Sn]；
- 三档都要求纯文本答案和 [chunkId#S索引] 引用，不启用 JSON 模式。

本脚本只写阶段 3C 约定的输入文件与 manifest，不修改源码、数据库或既有评测材料。
"""

from __future__ import annotations

import argparse
import hashlib
import json
import re
from collections import Counter, defaultdict
from pathlib import Path
from typing import Any

ROOT = Path(__file__).resolve().parents[2]
BATCH_DIR = ROOT / "artifacts" / "deepseek-batch-20261204"
CHUNKS_PATH = BATCH_DIR / "inputs" / "chunks_2025.jsonl"
CASES_PATH = ROOT / "docs" / "engineering-ledger" / "evidence" / "pr04-full-handbook-stress" / "cases.json"
CANDIDATES_PATH = BATCH_DIR / "outputs" / "stage2_filtered_candidates.jsonl"
PROMPT_DIR = Path(__file__).resolve().parent / "prompts"
INPUT_DIR = BATCH_DIR / "inputs"
LOG_DIR = BATCH_DIR / "logs"

PROMPTS = {
    "v0": PROMPT_DIR / "stage3c_v0.txt",
    "v1": PROMPT_DIR / "stage3c_v1.txt",
    "v2": PROMPT_DIR / "stage3c_v2.txt",
}
OUTPUTS = {
    "v0": INPUT_DIR / "stage3c_v0.jsonl",
    "v1": INPUT_DIR / "stage3c_v1.jsonl",
    "v2": INPUT_DIR / "stage3c_v2.jsonl",
}
MANIFEST_PATH = LOG_DIR / "stage3c_manifest.json"

# 2024 级专项培养细则不在 2025 手册 chunks_2025.jsonl 的导出范围内。
# 这 6 题仍保留在 PR04 32 题中，但固定上下文只能使用 top5 中可映射的真实片段；
# manifest 会显式标记 contextGoldAvailable=false，避免把它们当成金标可答题。
PR04_CONTEXT_CAVEAT_IDS = {"S04", "S05", "S10", "S11", "S12", "S13"}


def sha256_text(text: str) -> str:
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    if not path.is_file():
        return digest.hexdigest()
    with path.open("rb") as handle:
        for block in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def read_text(path: Path) -> str:
    text = path.read_text(encoding="utf-8").strip()
    if not text:
        raise SystemExit(f"空文件：{path}")
    return text


def load_jsonl(path: Path) -> list[dict[str, Any]]:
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


def escape_text(value: str) -> str:
    """只转义展示副本，不改变 chunkId / 句子下标。"""
    return value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")


def normalize_sentence(text: str) -> str:
    # 句内换行只影响展示；压成空格以便 [S0] 前缀稳定可读。
    return re.sub(r"\s+", " ", text).strip()


def unique_chunks(items: list[dict[str, Any]]) -> list[dict[str, Any]]:
    result: list[dict[str, Any]] = []
    seen: set[str] = set()
    for chunk in items:
        chunk_id = chunk.get("chunkId")
        if not chunk_id or chunk_id in seen:
            continue
        seen.add(chunk_id)
        result.append(chunk)
    return result


def chunk_sort_key(chunk: dict[str, Any]) -> tuple[int, str]:
    return (int(chunk.get("chunkIndex") or 0), str(chunk.get("chunkId") or ""))


def quote_chunks(quote: str, chunks: list[dict[str, Any]]) -> list[dict[str, Any]]:
    """按引文逐字匹配真实切片；优先选 clauseId 与引文开头一致者。"""
    hits = [chunk for chunk in chunks if quote and quote in (chunk.get("text") or "")]
    if not hits:
        return []
    match = re.match(r"^(第[一二三四五六七八九十百零0-9]{1,7}条)", quote)
    if match:
        preferred = [chunk for chunk in hits if chunk.get("clauseId") == match.group(1)]
        if preferred:
            hits = preferred
    return sorted(hits, key=chunk_sort_key)


def top_passage_chunks(case: dict[str, Any], by_key: dict[tuple[str, str], list[dict[str, Any]]]) -> list[dict[str, Any]]:
    result: list[dict[str, Any]] = []
    for passage in case.get("top5_passages") or []:
        key = ((passage.get("clause_no") or "").strip(), (passage.get("hierarchy_path") or "").strip())
        result.extend(by_key.get(key, []))
    return unique_chunks(result)


def render_chunk(chunk: dict[str, Any]) -> str:
    chunk_id = str(chunk.get("chunkId") or "")
    clause_id = str(chunk.get("clauseId") or "（未标注条款）")
    chapter = str(chunk.get("chapterTitle") or "（未标注章节）")
    sentences = chunk.get("sentences") or []
    if not sentences:
        raise SystemExit(f"chunk 缺少 sentences：{chunk_id}")
    lines = [
        f"### chunkId={chunk_id} | clauseId={clause_id} | chapterTitle={chapter}",
    ]
    for index, sentence in enumerate(sentences):
        lines.append(f"[S{index}] {escape_text(normalize_sentence(str(sentence)))}")
    return "\n".join(lines)


def render_user_prompt(question: str, conditions: dict[str, str], chunks: list[dict[str, Any]]) -> str:
    if conditions:
        condition_lines = "\n".join(f"- {key} = {value}" for key, value in conditions.items())
    else:
        condition_lines = "无"
    evidence = "\n".join(render_chunk(chunk) for chunk in chunks)
    return (
        "<student_question>\n【用户问题】\n"
        + escape_text(question)
        + "\n</student_question>\n<declared_conditions>\n【已确认适用条件】\n"
        + escape_text(condition_lines)
        + "\n</declared_conditions>\n<rule_evidence>\n【检索得到的权威规章原文片段】\n"
        + evidence
        + "\n</rule_evidence>\n"
    )


def context_hash(chunks: list[dict[str, Any]]) -> str:
    canonical = [
        {
            "chunkId": chunk.get("chunkId"),
            "clauseId": chunk.get("clauseId"),
            "chapterTitle": chunk.get("chapterTitle"),
            "sentences": chunk.get("sentences") or [],
        }
        for chunk in chunks
    ]
    return sha256_text(json.dumps(canonical, ensure_ascii=False, sort_keys=True, separators=(",", ":")))


def expected_outcome(case: dict[str, Any]) -> str:
    category = str(case.get("category") or "")
    if category.endswith("abstention"):
        return "ABSTAIN"
    if category.endswith("clarification"):
        return "ANSWER_AFTER_CLARIFICATION"
    return "ANSWER"


def build_pr04_questions(
    cases: list[dict[str, Any]], chunks: list[dict[str, Any]]
) -> list[dict[str, Any]]:
    by_key: dict[tuple[str, str], list[dict[str, Any]]] = defaultdict(list)
    for chunk in chunks:
        by_key[((chunk.get("clauseId") or "").strip(), (chunk.get("hierarchyPath") or "").strip())].append(chunk)

    questions: list[dict[str, Any]] = []
    for case in cases:
        case_id = str(case.get("id") or "").strip()
        if not case_id:
            raise SystemExit("PR04 case 缺少 id")
        question = str(case.get("initial_question") or "").strip()
        if not question:
            raise SystemExit(f"PR04 {case_id} 缺少 initial_question")

        gold: list[dict[str, Any]] = []
        gold_indices: dict[str, set[int]] = defaultdict(set)
        for evidence in case.get("evidence_quotes") or []:
            quote = str(evidence.get("quote") or "")
            hits = quote_chunks(quote, chunks)
            for hit in hits:
                gold.append(hit)
                for index, sentence in enumerate(hit.get("sentences") or []):
                    if quote in str(sentence):
                        gold_indices[str(hit["chunkId"])].add(index)
        gold = unique_chunks(gold)

        if gold:
            context_chunks = gold[:5]
            context_source = "GOLD_EVIDENCE_QUOTE"
            gold_available = True
        else:
            context_chunks = top_passage_chunks(case, by_key)[:5]
            context_source = "TOP5_RETRIEVED_FALLBACK"
            gold_available = False

        if not context_chunks:
            raise SystemExit(f"PR04 {case_id} 无法从 chunks_2025.jsonl 构造固定上下文")

        conditions: dict[str, str] = {}
        clarification = case.get("clarification_reply")
        if clarification:
            slot = str(case.get("clarified_slot_id") or "clarification")
            conditions[slot] = str(clarification)

        caveat = None
        if case_id in PR04_CONTEXT_CAVEAT_IDS:
            caveat = "GOLD_2024_SUPPLEMENT_NOT_IN_CHUNKS_2025; context uses real top5 slices"
        questions.append(
            {
                "source": "pr04_full_handbook_stress",
                "sourceCaseId": case_id,
                "sourceTaskId": case_id,
                "category": case.get("category"),
                "question": question,
                "conditions": conditions,
                "chunks": context_chunks,
                "contextSource": context_source,
                "contextGoldAvailable": gold_available,
                "contextCaveat": caveat,
                "expectedOutcome": expected_outcome(case),
                "goldSentenceIndices": {key: sorted(value) for key, value in sorted(gold_indices.items())},
                "missingEvidenceType": [],
            }
        )
    return questions


def allocate_2b(groups: dict[tuple[str, ...], list[dict[str, Any]]], total: int) -> dict[tuple[str, ...], int]:
    population = sum(len(items) for items in groups.values())
    if population < total:
        raise SystemExit(f"2B 候选不足：需要 {total}，实际 {population}")
    allocation = {
        key: max(1, round(total * len(items) / population))
        for key, items in groups.items()
    }
    while sum(allocation.values()) > total:
        key = max(
            (item for item in allocation if allocation[item] > 1),
            key=lambda item: (allocation[item], item),
        )
        allocation[key] -= 1
    while sum(allocation.values()) < total:
        key = max(
            allocation,
            key=lambda item: (len(groups[item]) - allocation[item], item),
        )
        allocation[key] += 1
    return allocation


def select_2b(rows: list[dict[str, Any]], total: int = 28) -> tuple[list[dict[str, Any]], dict[str, Any]]:
    candidates = [
        row for row in rows
        if row.get("stage") == "2B" and isinstance(row.get("payload"), dict)
        and isinstance(row["payload"].get("partialNearOodCase"), dict)
    ]
    candidates.sort(key=lambda row: str(row.get("candidateId") or ""))
    if len(candidates) < total:
        raise SystemExit(f"2B 过滤后候选不足：需要 {total}，实际 {len(candidates)}")

    groups: dict[tuple[str, ...], list[dict[str, Any]]] = defaultdict(list)
    for row in candidates:
        types = row["payload"]["partialNearOodCase"].get("missingEvidenceType") or []
        groups[tuple(sorted(str(item) for item in types))].append(row)
    allocation = allocate_2b(groups, total)

    selected: list[dict[str, Any]] = []
    for key in sorted(groups):
        items = groups[key]
        count = allocation[key]
        if count == 1:
            indices = [0]
        else:
            indices = [round(index * (len(items) - 1) / (count - 1)) for index in range(count)]
        selected.extend(items[index] for index in indices)
    selected.sort(key=lambda row: str(row.get("candidateId") or ""))
    if len(selected) != total:
        raise SystemExit(f"2B 选择数量异常：{len(selected)} != {total}")
    if len({row["candidateId"] for row in selected}) != total:
        raise SystemExit("2B 选择出现重复 candidateId")
    if len({tuple(row.get("targetChunkIds") or []) for row in selected}) != total:
        raise SystemExit("2B 选择出现重复 targetChunkIds")

    selection = {
        "method": "missingEvidenceType-stratified deterministic striding by candidateId",
        "population": len(candidates),
        "selected": total,
        "allocationByMissingEvidenceType": {
            "|".join(key): count for key, count in sorted(allocation.items())
        },
        "populationByMissingEvidenceType": {
            "|".join(key): len(items) for key, items in sorted(groups.items())
        },
    }
    return selected, selection


def build_2b_questions(rows: list[dict[str, Any]], chunks_by_id: dict[str, dict[str, Any]]) -> tuple[list[dict[str, Any]], dict[str, Any]]:
    selected, selection = select_2b(rows, 28)
    questions: list[dict[str, Any]] = []
    for row in selected:
        payload = row["payload"]["partialNearOodCase"]
        question = str(payload.get("query") or row.get("query") or "").strip()
        if not question:
            raise SystemExit(f"2B {row.get('candidateId')} 缺少 query")
        chunk_ids = [str(item) for item in (row.get("targetChunkIds") or [])]
        if not chunk_ids:
            chunk_ids = [str(item) for item in (payload.get("supportingChunkIds") or [])]
        context_chunks = [chunks_by_id[chunk_id] for chunk_id in chunk_ids if chunk_id in chunks_by_id]
        if not context_chunks:
            raise SystemExit(f"2B {row.get('candidateId')} 的 targetChunkIds 在 chunks_2025.jsonl 中不存在")
        questions.append(
            {
                "source": "stage2_2b_near_ood",
                "sourceCaseId": str(row.get("candidateId") or ""),
                "sourceTaskId": str(row.get("sourceTaskId") or ""),
                "category": payload.get("category"),
                "question": question,
                "conditions": {},
                "chunks": context_chunks,
                "contextSource": "TARGET_CHUNK",
                "contextGoldAvailable": True,
                "contextCaveat": None,
                "expectedOutcome": "PARTIAL_ANSWER_AND_ABSTAIN",
                "goldSentenceIndices": {
                    chunk_id: sorted({int(item) for item in payload.get("supportingSentenceIndices") or []})
                    for chunk_id in chunk_ids
                },
                "missingEvidenceType": sorted(str(item) for item in (payload.get("missingEvidenceType") or [])),
            }
        )
    return questions, selection


def build_tasks(questions: list[dict[str, Any]], system_prompts: dict[str, str]) -> dict[str, list[dict[str, Any]]]:
    tasks_by_tier: dict[str, list[dict[str, Any]]] = {tier: [] for tier in system_prompts}
    for index, question in enumerate(questions, start=1):
        chunks = question["chunks"]
        user_prompt = render_user_prompt(question["question"], question["conditions"], chunks)
        context_sha = context_hash(chunks)
        meta = {
            "stage": "3C",
            "tier": None,
            "source": question["source"],
            "sourceCaseId": question["sourceCaseId"],
            "sourceTaskId": question["sourceTaskId"],
            "category": question["category"],
            "chunkIds": [chunk["chunkId"] for chunk in chunks],
            "clauseIds": [chunk.get("clauseId") for chunk in chunks],
            "chapterTitles": [chunk.get("chapterTitle") for chunk in chunks],
            "sentenceCounts": {chunk["chunkId"]: len(chunk.get("sentences") or []) for chunk in chunks},
            "contextHash": context_sha,
            "contextSource": question["contextSource"],
            "contextGoldAvailable": question["contextGoldAvailable"],
            "contextCaveat": question["contextCaveat"],
            "expectedOutcome": question["expectedOutcome"],
            "missingEvidenceType": question["missingEvidenceType"],
            "goldSentenceIndices": question["goldSentenceIndices"],
            "clarificationReply": next(iter(question["conditions"].values()), None),
        }
        task_id = question.get("taskId") or f"stage3c-{index:04d}"
        for tier, system_prompt in system_prompts.items():
            tier_meta = dict(meta)
            tier_meta["tier"] = tier
            tasks_by_tier[tier].append(
                {
                    "task_id": task_id,
                    "system_prompt": system_prompt,
                    "user_prompt": user_prompt,
                    "meta": tier_meta,
                }
            )
    return tasks_by_tier


def write_jsonl(path: Path, rows: list[dict[str, Any]]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("w", encoding="utf-8", newline="\n") as handle:
        for row in rows:
            handle.write(json.dumps(row, ensure_ascii=False, separators=(",", ":")) + "\n")


def line_of(text: str, needle: str) -> int | None:
    for index, line in enumerate(text.splitlines(), start=1):
        if needle in line:
            return index
    return None


def java_text_block_range(text: str, start_needle: str) -> str | None:
    """定位 Java 文本块从声明行到结束的 \"\"\"; 行，避免 manifest 行号漂移。"""
    lines = text.splitlines()
    start = next((index for index, line in enumerate(lines, start=1) if start_needle in line), None)
    if start is None:
        return None
    for index in range(start, len(lines) + 1):
        if lines[index - 1].strip() == '""";':
            return f"{start}-{index}"
    return f"{start}-?"


def prompt_source_alignment() -> dict[str, Any]:
    pipeline_path = ROOT / "knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridOnlineRuleAgentPipeline.java"
    assembler_path = ROOT / "knowledge/src/main/java/com/zhku/knowledge/ruleagent/EvidencePromptAssembler.java"
    provider_path = ROOT / "knowledge/src/main/java/com/zhku/knowledge/ruleagent/RuleAgentProvider.java"
    config_path = ROOT / "knowledge/src/main/java/com/zhku/knowledge/ruleagent/HybridOnlinePipelineConfig.java"
    pipeline = pipeline_path.read_text(encoding="utf-8")
    assembler = assembler_path.read_text(encoding="utf-8")
    provider = provider_path.read_text(encoding="utf-8")
    config = config_path.read_text(encoding="utf-8")
    return {
        "defaultOnlineMode": "hybrid (matchIfMissing=true)",
        "pipeline": {
            "path": str(pipeline_path.relative_to(ROOT)),
            "boundaryInstructionLines": java_text_block_range(pipeline, "private static final String PROMPT_BOUNDARY_INSTRUCTION"),
            "baselinePromptLines": java_text_block_range(pipeline, "private static final String BASELINE_SYSTEM_PROMPT"),
            "constrainedPromptLines": java_text_block_range(pipeline, "private static final String CONSTRAINED_SYSTEM_PROMPT"),
            "systemPromptSelectionLines": (
                f"{line_of(pipeline, 'private String systemPrompt()')}-"
                f"{line_of(pipeline, 'public Outcome run(AgentRunContext context, RuleAgentRunner.Input input)') - 1}"
            ),
            "selectionLogic": "PROMPT_BOUNDARY_INSTRUCTION + (qualificationPublishingConstraintEnabled ? CONSTRAINED_SYSTEM_PROMPT : BASELINE_SYSTEM_PROMPT)",
            "v0Source": "PROMPT_BOUNDARY_INSTRUCTION + CONSTRAINED_SYSTEM_PROMPT (current default when qualificationPublishingConstraintEnabled=true); JSON output schema removed, substantive answer constraints retained, plain-text output required by this stage",
            "v0DecisionNote": "生产默认 qualificationPublishingConstraintEnabled=true，因此 V0 取 CONSTRAINED_SYSTEM_PROMPT。若实验要复现 ADR-019 之前的基线，可把 V0 源替换为 BASELINE_SYSTEM_PROMPT，并做同样的纯文本输出适配；两者路径与行号均已记录。",
            "baselineSnippet": "你只能依据本轮提供的权威检索原文片段（P1..Pn）严格作答，绝不允许凭记忆补充任何数字、条款号、办理部门或未在原文出现的前提条件。",
            "boundarySnippet": "已声明入学年级时，只能依据适用年级含 ALL 或该年级的片段作答。",
            "constrainedSnippet": "仅当所引句段明示同一动作的资格许可或禁止，且课程类型和考核阶段与问题一致时，才能输出 ELIGIBILITY_AFFIRM 或 ELIGIBILITY_DENY。",
        },
        "userPromptAssembler": {
            "path": str(assembler_path.relative_to(ROOT)),
            "fenceLines": f"{line_of(assembler, 'private static final String EVIDENCE_START')}-{line_of(assembler, 'record AssembledPrompt') - 1}",
            "queryAndConditionsMethodLines": (
                f"{line_of(assembler, 'private static String renderQueryAndConditions')}-"
                f"{line_of(assembler, 'private static String renderPassage') - 1}"
            ),
            "passageMethodLines": (
                f"{line_of(assembler, 'private static String renderPassage')}-"
                f"{line_of(assembler, 'private static String escapeText') - 1}"
            ),
            "fences": ["<student_question>", "<declared_conditions>", "<conversation_history>", "<rule_evidence>", "<verification_feedback>"],
            "onlineSentenceLabelPattern": "[P1-S1]",
            "stage3cSentenceLabelPattern": "[S0] per chunk, citation [chunkId#S0]",
        },
        "actionJsonPrompt": {
            "path": str(provider_path.relative_to(ROOT)),
            "systemPromptLines": java_text_block_range(provider, 'static final String SYSTEM="""'),
            "role": "legacy/agent-loop next-action JSON (READ/RETRIEVE/ASK/FINISH); not an answer-generation prompt",
            "whyNotV0": "动作 Schema 只约束下一动作 JSON，不能当作学生答案 Prompt；V0 使用同一在线管线的答案生成约束。",
        },
        "config": {
            "path": str(config_path.relative_to(ROOT)),
            "qualificationPublishingConstraintDefault": "true (HybridOnlinePipelineConfig.defaults() and RuleAgentOnlineHttpConfiguration.resolvePipelineConfig hard-code true)",
        },
    }


def main() -> int:
    parser = argparse.ArgumentParser(description="构造阶段 3C 固定上下文三档 Prompt 输入")
    parser.add_argument("--chunks", type=Path, default=CHUNKS_PATH)
    parser.add_argument("--cases", type=Path, default=CASES_PATH)
    parser.add_argument("--candidates", type=Path, default=CANDIDATES_PATH)
    args = parser.parse_args()

    chunks = load_jsonl(args.chunks)
    chunks_by_id = {str(chunk["chunkId"]): chunk for chunk in chunks if chunk.get("chunkId")}
    if not chunks_by_id:
        raise SystemExit("chunks_2025.jsonl 没有有效 chunk")

    cases_doc = json.loads(args.cases.read_text(encoding="utf-8"))
    cases = cases_doc.get("cases") if isinstance(cases_doc, dict) else None
    if not isinstance(cases, list) or len(cases) != 32:
        raise SystemExit(f"PR04 cases.json 期望 32 题，实际 {len(cases) if isinstance(cases, list) else '非列表'}")

    candidates = load_jsonl(args.candidates)
    pr04_questions = build_pr04_questions(cases, chunks)
    two_b_questions, selection_2b = build_2b_questions(candidates, chunks_by_id)
    if len(pr04_questions) != 32 or len(two_b_questions) != 28:
        raise SystemExit(f"题目构成异常：PR04={len(pr04_questions)}，2B={len(two_b_questions)}")
    questions = pr04_questions + two_b_questions
    for index, question in enumerate(questions, start=1):
        question["taskId"] = f"stage3c-{index:04d}"

    system_prompts = {tier: read_text(path) for tier, path in PROMPTS.items()}
    for tier, prompt in system_prompts.items():
        if "[chunkId#S索引]" not in prompt:
            raise SystemExit(f"{tier} Prompt 缺少引用格式说明")
        if "JSON" in prompt.split("只输出纯文本")[0][-80:]:
            raise SystemExit(f"{tier} Prompt 输出格式说明异常")

    tasks_by_tier = build_tasks(questions, system_prompts)

    # 三档必须逐题共享完全相同的 user_prompt、chunkIds 与 contextHash。
    for index in range(len(questions)):
        base = tasks_by_tier["v0"][index]
        for tier in ("v1", "v2"):
            other = tasks_by_tier[tier][index]
            if base["user_prompt"] != other["user_prompt"]:
                raise SystemExit(f"第 {index + 1} 题 {tier} user_prompt 与 v0 不一致")
            if base["meta"]["contextHash"] != other["meta"]["contextHash"]:
                raise SystemExit(f"第 {index + 1} 题 {tier} contextHash 与 v0 不一致")
            if base["meta"]["chunkIds"] != other["meta"]["chunkIds"]:
                raise SystemExit(f"第 {index + 1} 题 {tier} chunkIds 与 v0 不一致")

    for tier, rows in tasks_by_tier.items():
        if len(rows) != 60:
            raise SystemExit(f"{tier} 输入行数异常：{len(rows)}")
        write_jsonl(OUTPUTS[tier], rows)

    context_stats = {
        "uniqueContextHashes": len({task["meta"]["contextHash"] for task in tasks_by_tier["v0"]}),
        "chunkCountDistribution": dict(sorted(Counter(len(task["meta"]["chunkIds"]) for task in tasks_by_tier["v0"]).items())),
        "minSentences": min(sum(task["meta"]["sentenceCounts"].values()) for task in tasks_by_tier["v0"]),
        "maxSentences": max(sum(task["meta"]["sentenceCounts"].values()) for task in tasks_by_tier["v0"]),
        "maxChunks": max(len(task["meta"]["chunkIds"]) for task in tasks_by_tier["v0"]),
    }
    pr04_categories = Counter(str(task["meta"]["category"]) for task in tasks_by_tier["v0"][:32])
    pr04_gold_available = Counter(str(task["meta"]["contextGoldAvailable"]).lower() for task in tasks_by_tier["v0"][:32])
    pr04_context_sources = Counter(str(task["meta"]["contextSource"]) for task in tasks_by_tier["v0"][:32])
    two_b_types = Counter(
        "|".join(task["meta"]["missingEvidenceType"]) for task in tasks_by_tier["v0"][32:]
    )

    manifest = {
        "generatedAt": "2026-12-04",
        "stage": "3C",
        "description": "固定上下文三档 Prompt 对照：PR04 32 题 + 阶段 2B 28 题，共 60 题；三档同题同上下文，只有 system_prompt 不同。",
        "sourceFiles": {
            "chunks": {"path": str(args.chunks.relative_to(ROOT)) if args.chunks.is_absolute() and args.chunks.is_relative_to(ROOT) else str(args.chunks), "sha256": sha256_file(args.chunks), "lines": len(chunks)},
            "pr04Cases": {"path": str(args.cases.relative_to(ROOT)) if args.cases.is_absolute() and args.cases.is_relative_to(ROOT) else str(args.cases), "sha256": sha256_file(args.cases), "cases": len(cases)},
            "stage2Candidates": {"path": str(args.candidates.relative_to(ROOT)) if args.candidates.is_absolute() and args.candidates.is_relative_to(ROOT) else str(args.candidates), "sha256": sha256_file(args.candidates), "rows": len(candidates)},
        },
        "onlinePromptAlignment": prompt_source_alignment(),
        "promptTiers": {
            tier: {
                "path": str(path.relative_to(ROOT)),
                "sha256": sha256_file(path),
                "chars": len(system_prompts[tier]),
                "outputFormat": "plain text, no JSON mode",
                "citationFormat": "[chunkId#S索引]",
            }
            for tier, path in PROMPTS.items()
        },
        "questionComposition": {
            "total": len(questions),
            "pr04": {
                "count": len(pr04_questions),
                "ids": [question["sourceCaseId"] for question in pr04_questions],
                "categoryCounts": dict(sorted(pr04_categories.items())),
                "contextGoldAvailableCounts": dict(sorted(pr04_gold_available.items())),
                "contextSourceCounts": dict(sorted(pr04_context_sources.items())),
                "contextCaveatIds": sorted(PR04_CONTEXT_CAVEAT_IDS),
                "contextCaveat": "S14-S20 为拒答题，原案例无 evidence_quotes，固定上下文使用 top5 中可映射的真实片段；S04/S05/S10/S11/S12/S13 的金标 2024 级专项培养细则不在 chunks_2025.jsonl，固定上下文同样使用 top5 中可映射的真实片段。上述 13 题均标记 contextGoldAvailable=false，不能当作完整金标上下文。",
            },
            "stage2_2b": {
                "count": len(two_b_questions),
                "candidateIds": [question["sourceCaseId"] for question in two_b_questions],
                "missingEvidenceTypeCounts": dict(sorted(two_b_types.items())),
                "selection": selection_2b,
            },
        },
        "outputs": {
            tier: {
                "path": str(path.relative_to(ROOT)),
                "lines": len(tasks_by_tier[tier]),
                "sha256": sha256_file(path),
            }
            for tier, path in OUTPUTS.items()
        },
        "contextStats": context_stats,
        "smokePlan": {
            "tier": "v1 only",
            "warmupTasks": 1,
            "smokeTasks": 2,
            "temperature": 0.0,
            "concurrency": 1,
            "maxTokens": 3000,
            "maxRetries": 3,
            "timeoutSeconds": 180,
            "jsonMode": False,
            "output": "artifacts/deepseek-batch-20261204/outputs/smoke_3c.jsonl",
            "failures": "artifacts/deepseek-batch-20261204/outputs/smoke_3c_failures.jsonl",
            "warmupSummary": "artifacts/deepseek-batch-20261204/logs/stage3c_warmup_summary.json",
            "smokeSummary": "artifacts/deepseek-batch-20261204/logs/stage3c_smoke_summary.json",
        },
        "constraints": {
            "readOnlyAlignment": True,
            "sourceModified": False,
            "databaseWrites": False,
            "secretsInManifest": False,
            "notes": [
                "V0 采用当前默认在线答案生成约束（CONSTRAINED_SYSTEM_PROMPT），仅把 JSON 输出 schema 改为纯文本输出；BASELINE_SYSTEM_PROMPT 仍记录在 onlinePromptAlignment 中供追溯。",
                "RuleAgentProvider.SYSTEM 是动作 JSON，不是答案 Prompt；本阶段未把它当作 V0。",
                "所有题目三档共享同一 user_prompt、chunkIds 与 contextHash；差异仅在 system_prompt 与 meta.tier。",
            ],
        },
    }
    MANIFEST_PATH.parent.mkdir(parents=True, exist_ok=True)
    MANIFEST_PATH.write_text(json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps({
        "pr04": len(pr04_questions),
        "stage2_2b": len(two_b_questions),
        "total": len(questions),
        "contextStats": context_stats,
        "outputs": {tier: str(path) for tier, path in OUTPUTS.items()},
        "manifest": str(MANIFEST_PATH),
    }, ensure_ascii=False, indent=2))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
