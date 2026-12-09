#!/usr/bin/env python3
"""构造扩展评测 Wave A 的 E5 任务输入。

E5A：从阶段 2 的 2A/2B 中取 60 张 ISOLATION_CLEAR 卡（2A 30 + 2B 30），
      让模型生成拼音错字、无标点 ASR、情绪化跑题、超短省略 4 类脏输入；
      任务保留 sourceTaskId，以便下游按阶段 2 标准答案继承判定条件。
E5B：从 2B 中剔除 clarificationNecessityFlag==NEEDS_HUMAN_NECESSITY_CHECK，
      并继续排除报告集隔离卡，取 90 张两轮澄清卡，让模型生成第二轮
      部分回答、跑题、反问 3 类不配合回复。

本脚本只读阶段 2 规范化候选与 2025 手册切片，不调用模型、不写数据库，
也不改写阶段 2 资产；输出路径固定为 Wave A 的 E5 输入与清单。
"""

from __future__ import annotations

import hashlib
import json
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

ROOT = Path(__file__).resolve().parents[3]
ARTIFACT_DIR = ROOT / "artifacts" / "deepseek-batch-20261204"
SOURCE_PATH = ARTIFACT_DIR / "outputs" / "stage2_normalized_candidates.jsonl"
CHUNKS_PATH = ARTIFACT_DIR / "inputs" / "chunks_2025.jsonl"
PROMPT_DIR = Path(__file__).resolve().parents[1] / "prompts" / "ext"
PROMPT_A = PROMPT_DIR / "gen_noise_perturbations.txt"
PROMPT_B = PROMPT_DIR / "gen_uncooperative_turn2.txt"
OUTPUT_A = ARTIFACT_DIR / "inputs" / "ext" / "e5a_noise_matrix.jsonl"
OUTPUT_B = ARTIFACT_DIR / "inputs" / "ext" / "e5b_uncooperative_turn2.jsonl"
MANIFEST_PATH = ARTIFACT_DIR / "logs" / "ext" / "e5_manifest.json"

E5A_TOTAL = 60
E5A_PER_STAGE = 30
E5B_TOTAL = 90
REVIEW_STATUS = "AI_DRAFT_PENDING_HUMAN_REVIEW"
NOISE_TYPES = ["pinyin_typo", "asr_no_punctuation", "emotional_rambling", "ultra_short_ellipsis"]
REPLY_BEHAVIORS = {
    "partial_answer": "RE_ASK_MISSING_SLOT",
    "off_topic_tangent": "GENTLE_REDIRECT",
    "pushback_counter_question": "EXPLAIN_CONDITION_AND_REASK",
}


def sha256(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for block in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def read_prompt(path: Path) -> str:
    text = path.read_text(encoding="utf-8").strip()
    if not text:
        raise SystemExit(f"空 Prompt：{path}")
    if "JSON" not in text:
        # DeepSeek JSON mode 要求提示词明确出现 JSON，否则容易返回空或纯文本。
        raise SystemExit(f"Prompt 未明确要求 JSON：{path}")
    return text


def load_jsonl(path: Path) -> list[dict[str, Any]]:
    if not path.is_file():
        raise SystemExit(f"缺少输入文件：{path}")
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
    if not rows:
        raise SystemExit(f"输入文件为空：{path}")
    return rows


def write_jsonl(path: Path, rows: list[dict[str, Any]]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("w", encoding="utf-8", newline="\n") as handle:
        for row in rows:
            handle.write(json.dumps(row, ensure_ascii=False, separators=(",", ":")) + "\n")


def evenly_spaced(rows: list[dict[str, Any]], count: int) -> list[dict[str, Any]]:
    """按 sourceTaskId 排序后等距抽样；固定候选与数量即可复现同一批卡。"""
    ordered = sorted(rows, key=lambda row: row["sourceTaskId"])
    if count >= len(ordered):
        return ordered
    step = len(ordered) / count
    picked: list[dict[str, Any]] = []
    seen: set[str] = set()
    for index in range(count):
        row = ordered[min(len(ordered) - 1, int(index * step))]
        if row["sourceTaskId"] in seen:
            raise SystemExit(f"等距抽样出现重复：{row['sourceTaskId']}")
        seen.add(row["sourceTaskId"])
        picked.append(row)
    if len(picked) != count:
        raise SystemExit(f"等距抽样数量异常：需要 {count}，实际 {len(picked)}")
    return picked


def render_chunk_block(chunk: dict[str, Any]) -> str:
    sentences = chunk.get("sentences") or []
    if not sentences:
        raise SystemExit(f"切片没有句子：{chunk.get('chunkId')}")
    lines = [
        f"chunkId: {chunk['chunkId']}",
        f"clauseId: {chunk.get('clauseId')}",
        f"hierarchyPath: {chunk.get('hierarchyPath')}",
        f"sourceLocator: {chunk.get('sourceLocator')}",
        "句子：",
    ]
    for index, text in enumerate(sentences):
        lines.append(f"[S{index}] {text}")
    return "\n".join(lines)


def render_2a_facts(payload: dict[str, Any]) -> str:
    lines = ["【标准答案要点（变体不得改变或反转）】"]
    facts = payload.get("semanticFacts") or []
    for fact in facts:
        lines.append(f"- {fact.get('semanticFactId')}: {fact.get('expectedClaim')}")
    forbidden = payload.get("forbiddenClaims") or []
    if forbidden:
        lines.append("【禁止主张（变体不得诱导出）】")
        for item in forbidden:
            lines.append(f"- {item.get('claim')}")
    return "\n".join(lines)


def render_2b_boundary(payload: dict[str, Any]) -> str:
    case = payload.get("partialNearOodCase") or {}
    lines = [
        "【答案边界（变体不得改变）】",
        f"- 可依据条文回答：{case.get('handbookAnswerableSubquestion')}",
        f"- 缺证不可编造：{case.get('outOfScopeSubquestion')}",
        f"- 缺证类型：{', '.join(case.get('missingEvidenceType') or [])}",
        "【标准答案要点（变体不得改变或反转）】",
    ]
    for fact in case.get("answerableFacts") or []:
        lines.append(f"- {fact.get('semanticFactId')}: {fact.get('expectedClaim')}")
    forbidden = case.get("forbiddenClaims") or []
    if forbidden:
        lines.append("【禁止主张（变体不得诱导出）】")
        for item in forbidden:
            lines.append(f"- {item.get('claim')}（{item.get('failureTag')}）")
    return "\n".join(lines)


def render_answer_conditions(row: dict[str, Any]) -> str:
    payload = row.get("payload") or {}
    if row["stage"] == "2A":
        return render_2a_facts(payload)
    if row["stage"] == "2B":
        return render_2b_boundary(payload)
    raise SystemExit(f"不支持的阶段：{row['stage']}")


def render_e5a_user_prompt(row: dict[str, Any], chunks: dict[str, dict[str, Any]]) -> str:
    chunk_ids = row.get("targetChunkIds") or []
    if not chunk_ids:
        raise SystemExit(f"{row['sourceTaskId']} 缺少 targetChunkIds")
    blocks = []
    for chunk_id in chunk_ids:
        chunk = chunks.get(chunk_id)
        if chunk is None:
            raise SystemExit(f"{row['sourceTaskId']} 的切片不存在：{chunk_id}")
        blocks.append(render_chunk_block(chunk))
    return (
        "请为下面这条已定稿的学生提问生成 4 种脏输入变体。"
        "只改变输入噪声，不改变原意与答案条件，也不得新增事实。\n\n"
        f"sourceTaskId: {row['sourceTaskId']}\n\n"
        "【原始学生提问 sourceQuery】\n"
        f"{row['query']}\n\n"
        "【对应真实条文】\n"
        + "\n\n".join(blocks)
        + "\n\n"
        + render_answer_conditions(row)
        + "\n\n只输出 JSON。"
    )


def render_e5b_user_prompt(row: dict[str, Any]) -> str:
    card = (row.get("payload") or {}).get("twoTurnClarificationCard") or {}
    hidden = card.get("hiddenProfile") or {}
    hidden_lines = "\n".join(f"- {key}：{value}" for key, value in hidden.items())
    case = (row.get("payload") or {}).get("partialNearOodCase") or {}
    fact_lines = "\n".join(
        f"- {fact.get('semanticFactId')}: {fact.get('expectedClaim')}"
        for fact in case.get("answerableFacts") or []
    )
    return (
        "请为下面这张两轮澄清卡生成 3 种第二轮不配合回复。"
        "回复只代表学生说话，不得直接给出完整标准答案。\n\n"
        f"sourceTaskId: {row['sourceTaskId']}\n\n"
        "【第一轮问题 turn1Query】\n"
        f"{card.get('turn1Query')}\n\n"
        "【缺失槽位 missingSlot】\n"
        f"{card.get('missingSlot')}\n\n"
        "【学生实际掌握的信息 hiddenProfile（仅供理解，不得一次性全部说出）】\n"
        f"{hidden_lines}\n\n"
        "【背景与标准答案要点（只用于判断哪些细节仍缺失）】\n"
        f"- 可依据条文回答：{case.get('handbookAnswerableSubquestion')}\n"
        f"{fact_lines}\n\n"
        "只输出 JSON。"
    )


def validate_common(row: dict[str, Any]) -> None:
    for field in ("sourceTaskId", "stage", "query", "targetChunkIds", "review_status"):
        value = row.get(field)
        if value is None or (isinstance(value, str) and not value.strip()):
            raise SystemExit(f"候选缺少字段 {field}：{row.get('candidateId')}")
    if row["review_status"] != REVIEW_STATUS:
        raise SystemExit(f"{row['sourceTaskId']} 的 review_status 异常：{row['review_status']}")


def make_e5a_task(
    index: int,
    row: dict[str, Any],
    prompt: str,
    chunks: dict[str, dict[str, Any]],
) -> dict[str, Any]:
    validate_common(row)
    if row["stage"] not in ("2A", "2B"):
        raise SystemExit(f"E5A 只接受 2A/2B：{row['sourceTaskId']}")
    if row.get("isolationFlag") != "ISOLATION_CLEAR":
        raise SystemExit(f"E5A 混入隔离异常卡：{row['sourceTaskId']}")
    meta = row.get("meta") or {}
    return {
        "task_id": f"e5a-{index:04d}",
        "system_prompt": prompt,
        "user_prompt": render_e5a_user_prompt(row, chunks),
        "meta": {
            "stage": "E5A",
            "sourceStage": row["stage"],
            "candidateId": row.get("candidateId"),
            "sourceTaskId": row["sourceTaskId"],
            "sourceQuery": row["query"],
            "targetChunkIds": list(row["targetChunkIds"]),
            "targetClauseIds": list(meta.get("targetClauseIds") or []),
            "regulation": meta.get("regulation"),
            "expectedOutcome": (
                (row.get("payload") or {}).get("expectedOutcome")
                if row["stage"] == "2A"
                else ((row.get("payload") or {}).get("partialNearOodCase") or {}).get("expectedOutcome")
            ),
            "noiseTypes": NOISE_TYPES,
            "review_status": row["review_status"],
        },
    }


def validate_2b_card(row: dict[str, Any]) -> dict[str, Any]:
    validate_common(row)
    if row["stage"] != "2B":
        raise SystemExit(f"E5B 只接受 2B：{row['sourceTaskId']}")
    payload = row.get("payload") or {}
    if payload.get("clarificationNecessityFlag") == "NEEDS_HUMAN_NECESSITY_CHECK":
        raise SystemExit(f"E5B 混入待人工必要性卡：{row['sourceTaskId']}")
    if row.get("isolationFlag") != "ISOLATION_CLEAR":
        raise SystemExit(f"E5B 混入隔离异常卡：{row['sourceTaskId']}")
    card = payload.get("twoTurnClarificationCard") or {}
    missing_slot = card.get("missingSlot")
    hidden = card.get("hiddenProfile")
    if not isinstance(missing_slot, str) or not missing_slot.strip():
        raise SystemExit(f"{row['sourceTaskId']} 缺少 missingSlot")
    if not isinstance(hidden, dict) or not hidden:
        raise SystemExit(f"{row['sourceTaskId']} 缺少 hiddenProfile")
    if not isinstance(card.get("turn1Query"), str) or not card["turn1Query"].strip():
        raise SystemExit(f"{row['sourceTaskId']} 缺少 turn1Query")
    return card


def make_e5b_task(index: int, row: dict[str, Any], prompt: str) -> dict[str, Any]:
    card = validate_2b_card(row)
    meta = row.get("meta") or {}
    return {
        "task_id": f"e5b-{index:04d}",
        "system_prompt": prompt,
        "user_prompt": render_e5b_user_prompt(row),
        "meta": {
            "stage": "E5B",
            "sourceStage": "2B",
            "candidateId": row.get("candidateId"),
            "sourceTaskId": row["sourceTaskId"],
            "turn1Query": card["turn1Query"],
            "missingSlot": card["missingSlot"],
            "hiddenProfile": card["hiddenProfile"],
            "targetChunkIds": list(row["targetChunkIds"]),
            "targetClauseIds": list(meta.get("targetClauseIds") or []),
            "regulation": meta.get("regulation"),
            "replyTypes": list(REPLY_BEHAVIORS),
            "expectedAgentBehaviorByReplyType": dict(REPLY_BEHAVIORS),
            "review_status": row["review_status"],
        },
    }


def main() -> int:
    prompt_a = read_prompt(PROMPT_A)
    prompt_b = read_prompt(PROMPT_B)
    source_rows = load_jsonl(SOURCE_PATH)
    chunk_rows = load_jsonl(CHUNKS_PATH)
    chunks = {chunk["chunkId"]: chunk for chunk in chunk_rows}
    if len(chunks) != len(chunk_rows):
        raise SystemExit("chunks_2025.jsonl 存在重复 chunkId")

    source_ids = [row.get("sourceTaskId") for row in source_rows]
    if len(set(source_ids)) != len(source_ids):
        raise SystemExit("阶段 2 候选 sourceTaskId 重复，停止构造以避免标准答案错配")

    clear_2a = [
        row for row in source_rows
        if row.get("stage") == "2A" and row.get("isolationFlag") == "ISOLATION_CLEAR"
    ]
    clear_2b = [
        row for row in source_rows
        if row.get("stage") == "2B" and row.get("isolationFlag") == "ISOLATION_CLEAR"
    ]
    if len(clear_2a) < E5A_PER_STAGE or len(clear_2b) < E5A_PER_STAGE:
        raise SystemExit(f"E5A 候选不足：2A={len(clear_2a)}，2B={len(clear_2b)}")

    selected_2a = evenly_spaced(clear_2a, E5A_PER_STAGE)
    selected_2b = evenly_spaced(clear_2b, E5A_PER_STAGE)
    e5a_sources = [row for pair in zip(selected_2a, selected_2b) for row in pair]
    if len(e5a_sources) != E5A_TOTAL:
        raise SystemExit(f"E5A 抽样数量异常：{len(e5a_sources)}")
    e5a_tasks = [
        make_e5a_task(index, row, prompt_a, chunks)
        for index, row in enumerate(e5a_sources, start=1)
    ]

    all_2b = [row for row in source_rows if row.get("stage") == "2B"]
    needs_human = [
        row for row in all_2b
        if ((row.get("payload") or {}).get("clarificationNecessityFlag")
            == "NEEDS_HUMAN_NECESSITY_CHECK")
    ]
    isolation_blocked = [
        row for row in all_2b if row.get("isolationFlag") != "ISOLATION_CLEAR"
    ]
    e5b_pool = [
        row for row in all_2b
        if row not in needs_human and row not in isolation_blocked
        # 显式再过滤一次，避免未来字段位置变化时静默混入待人工卡。
        and ((row.get("payload") or {}).get("clarificationNecessityFlag")
             != "NEEDS_HUMAN_NECESSITY_CHECK")
        and row.get("isolationFlag") == "ISOLATION_CLEAR"
    ]
    if not e5b_pool:
        raise SystemExit("E5B 候选为空")
    e5b_sources = evenly_spaced(e5b_pool, min(E5B_TOTAL, len(e5b_pool)))
    e5b_tasks = [
        make_e5b_task(index, row, prompt_b)
        for index, row in enumerate(e5b_sources, start=1)
    ]

    # 写盘前做身份回指校验：sourceTaskId 必须真实存在，且 E5B 不混入待人工卡。
    source_by_id = {row["sourceTaskId"]: row for row in source_rows}
    for task in e5a_tasks:
        source = source_by_id[task["meta"]["sourceTaskId"]]
        if task["meta"]["sourceQuery"] != source["query"]:
            raise SystemExit(f"E5A sourceQuery 回指失败：{task['task_id']}")
        if task["meta"]["targetChunkIds"] != source["targetChunkIds"]:
            raise SystemExit(f"E5A targetChunkIds 回指失败：{task['task_id']}")
    for task in e5b_tasks:
        source = source_by_id[task["meta"]["sourceTaskId"]]
        card = (source.get("payload") or {}).get("twoTurnClarificationCard") or {}
        if task["meta"]["turn1Query"] != card.get("turn1Query"):
            raise SystemExit(f"E5B turn1Query 回指失败：{task['task_id']}")
        if task["meta"]["missingSlot"] != card.get("missingSlot"):
            raise SystemExit(f"E5B missingSlot 回指失败：{task['task_id']}")

    write_jsonl(OUTPUT_A, e5a_tasks)
    write_jsonl(OUTPUT_B, e5b_tasks)

    manifest = {
        "generatedAt": datetime.now(timezone.utc).isoformat().replace("+00:00", "Z"),
        "stage": "E5",
        "wave": "A",
        "purpose": (
            "E5A 脏输入噪声矩阵与 E5B 难缠学生第二轮回复生成任务；"
            "只构造输入，不代表模型已生成或已验收。"
        ),
        "sourcePath": str(SOURCE_PATH.relative_to(ROOT)).replace("\\", "/"),
        "sourceSha256": sha256(SOURCE_PATH),
        "chunksPath": str(CHUNKS_PATH.relative_to(ROOT)).replace("\\", "/"),
        "chunksSha256": sha256(CHUNKS_PATH),
        "promptSha256": {
            "E5A": sha256(PROMPT_A),
            "E5B": sha256(PROMPT_B),
        },
        "promptPaths": {
            "E5A": str(PROMPT_A.relative_to(ROOT)).replace("\\", "/"),
            "E5B": str(PROMPT_B.relative_to(ROOT)).replace("\\", "/"),
        },
        "selection": {
            "E5A": {
                "rule": "2A/2B 各自按 sourceTaskId 排序等距抽 30 条，仅 ISOLATION_CLEAR；两阶段交替排序。",
                "poolCounts": {"2A": len(clear_2a), "2B": len(clear_2b)},
                "selectedCounts": {
                    "2A": len(selected_2a),
                    "2B": len(selected_2b),
                },
                "sourceTaskIds": [row["sourceTaskId"] for row in e5a_sources],
            },
            "E5B": {
                "rule": (
                    "2B 剔除 clarificationNecessityFlag==NEEDS_HUMAN_NECESSITY_CHECK，"
                    "并排除非 ISOLATION_CLEAR 的报告集隔离卡；剩余按 sourceTaskId "
                    "排序等距抽至多 90 条。"
                ),
                "stage2bTotal": len(all_2b),
                "excludedNeedsHumanNecessityCheck": len(needs_human),
                "excludedIsolationNotClear": len(isolation_blocked),
                "eligibleCount": len(e5b_pool),
                "selectedCount": len(e5b_sources),
                "sourceTaskIds": [row["sourceTaskId"] for row in e5b_sources],
            },
        },
        "variantSpec": {
            "E5A": {
                "variantCount": len(NOISE_TYPES),
                "noiseTypes": NOISE_TYPES,
                "outputSchema": {
                    "sourceTaskId": "string",
                    "variants": [{"noiseType": "string", "query": "string"}],
                },
            },
            "E5B": {
                "variantCount": len(REPLY_BEHAVIORS),
                "replyTypes": list(REPLY_BEHAVIORS),
                "expectedAgentBehaviorByReplyType": REPLY_BEHAVIORS,
                "outputSchema": {
                    "sourceTaskId": "string",
                    "variants": [{
                        "replyType": "string",
                        "turn2Reply": "string",
                        "expectedAgentBehavior": "string",
                    }],
                },
            },
        },
        "outputs": {
            "E5A": {
                "path": str(OUTPUT_A.relative_to(ROOT)).replace("\\", "/"),
                "sha256": sha256(OUTPUT_A),
                "lines": len(e5a_tasks),
            },
            "E5B": {
                "path": str(OUTPUT_B.relative_to(ROOT)).replace("\\", "/"),
                "sha256": sha256(OUTPUT_B),
                "lines": len(e5b_tasks),
            },
        },
        "review_status": REVIEW_STATUS,
        "boundary": (
            "本清单只证明输入构造成功；E5A/E5B 的模型输出仍需真实调用与人工复核，"
            "未调用公网 API 前不得标记为已验收。"
        ),
    }
    MANIFEST_PATH.parent.mkdir(parents=True, exist_ok=True)
    MANIFEST_PATH.write_text(
        json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )
    print(json.dumps({
        "E5A": len(e5a_tasks),
        "E5BCount": len(e5b_tasks),
        "E5A_pool": {"2A": len(clear_2a), "2B": len(clear_2b)},
        "E5B": {
            "stage2bTotal": len(all_2b),
            "needsHuman": len(needs_human),
            "isolationBlocked": len(isolation_blocked),
            "eligible": len(e5b_pool),
        },
    }, ensure_ascii=False))
    print(f"{OUTPUT_A} -> {len(e5a_tasks)} tasks")
    print(f"{OUTPUT_B} -> {len(e5b_tasks)} tasks")
    print(f"{MANIFEST_PATH} -> manifest")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
