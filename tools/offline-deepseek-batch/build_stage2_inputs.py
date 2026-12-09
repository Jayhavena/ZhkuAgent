#!/usr/bin/env python3
"""构造阶段 2 三组 DeepSeek 任务输入。

采样是确定性的（固定 seed + 排序键），只读取阶段 1 的 chunks_2025.jsonl。
同一组任务共用完全相同的 system_prompt，便于 DeepSeek 前缀缓存命中。
"""

from __future__ import annotations

import argparse
import hashlib
import itertools
import json
import random
import re
from collections import Counter, defaultdict
from pathlib import Path
from typing import Any

from stage2_common import (
    CHUNKS_PATH,
    INPUT_DIR,
    LOG_DIR,
    article_number,
    blocked_chunk_ids,
    is_blocked_chunk,
    load_chunks,
    regulation_of,
)

PROMPT_DIR = Path(__file__).resolve().parent / "prompts"
PROMPT_2A = PROMPT_DIR / "gen_colloquial_proviso.txt"
PROMPT_2B = PROMPT_DIR / "gen_near_ood_clarify.txt"
PROMPT_2C = PROMPT_DIR / "gen_hard_neg_polarity.txt"

PROVISO_RE = re.compile(r"但|除外|下列情形|不适用|原则上|另有规定|除.*外|特殊情况")
ARTICLE_REF_RE = re.compile(r"第[一二三四五六七八九十百零0-9]{1,7}条")
TIME_RE = re.compile(
    r"学分|绩点|年级|学期|学年|必修|选修|课程性质|时间|期限|日期|申请|办理|"
    r"新生|毕业|补考|重修|缓考|旷考|休学|退学|保留学籍"
)

CONFUSION_PAIRS = [
    ("补考", "重修", "补考/重修"),
    ("缓考", "旷考", "缓考/旷考"),
    ("休学", "保留学籍", "休学/保留学籍"),
    ("退学", "开除学籍", "退学/开除学籍"),
    ("转专业", "转学", "转专业/转学"),
    ("免听", "免修", "免听/免修"),
    ("请假", "缺课", "请假/缺课"),
    ("学分", "绩点", "学分/绩点"),
    ("奖学金", "助学金", "奖学金/助学金"),
    ("处分", "申诉", "处分/申诉"),
    ("社团", "协会", "社团/协会"),
    ("募捐", "捐赠", "募捐/捐赠"),
    ("创新", "创业", "创新/创业"),
    ("志愿", "第二课堂", "志愿/第二课堂"),
    ("医疗", "报销", "医疗/报销"),
    ("考核", "成绩", "考核/成绩"),
    ("选课", "退选", "选课/退选"),
    ("注册", "学籍", "注册/学籍"),
]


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
    return text


def section_key(chunk: dict[str, Any]) -> str:
    parts = (chunk.get("hierarchyPath") or "").split(" > ")
    return " > ".join(parts[:-1]) if len(parts) > 1 else parts[0]


def article_refs(chunk: dict[str, Any]) -> set[str]:
    return {ref for ref in ARTICLE_REF_RE.findall(chunk.get("text") or "") if ref != chunk.get("clauseId")}


def parent_pool(chunks: list[dict[str, Any]]) -> list[dict[str, Any]]:
    return [
        chunk for chunk in chunks
        if chunk.get("chunkRole") == "PARENT"
        and chunk.get("clauseId")
        and len((chunk.get("text") or "").strip()) >= 40
        and chunk.get("sentences")
    ]


def related_clause(chunk: dict[str, Any], by_regulation: dict[str, list[dict[str, Any]]]) -> dict[str, Any] | None:
    """优先找条文中明确提到的同规章条款，其次找同节邻近条款。"""
    peers = [item for item in by_regulation.get(regulation_of(chunk), []) if item["chunkId"] != chunk["chunkId"]]
    referenced = article_refs(chunk)
    for peer in peers:
        if peer.get("clauseId") in referenced:
            return peer
    same_section = [item for item in peers if section_key(item) == section_key(chunk)]
    if same_section:
        same_section.sort(key=lambda item: item["chunkIndex"])
        position = min(
            range(len(same_section)),
            key=lambda index: abs(same_section[index]["chunkIndex"] - chunk["chunkIndex"]),
        )
        if same_section[position]["chunkId"] != chunk["chunkId"]:
            return same_section[position]
    return None


def pick_2a(chunks: list[dict[str, Any]], count: int) -> list[tuple[dict[str, Any], dict[str, Any] | None]]:
    pool = parent_pool(chunks)
    by_regulation: dict[str, list[dict[str, Any]]] = defaultdict(list)
    for chunk in pool:
        by_regulation[regulation_of(chunk)].append(chunk)

    def score(chunk: dict[str, Any]) -> tuple:
        text = chunk.get("text") or ""
        proviso = 1 if PROVISO_RE.search(text) else 0
        cross = 1 if article_refs(chunk) else 0
        principle = 1 if "原则上" in text else 0
        length = 1 if len(text) >= 220 else 0
        return (-(10 * proviso + 6 * cross + 3 * principle + length), chunk["chunkId"])

    ranked = sorted(pool, key=score)
    selected = ranked[:count]
    result: list[tuple[dict[str, Any], dict[str, Any] | None]] = []
    for index, chunk in enumerate(selected):
        # 约 60% 的 2A 任务带第二条真实条款，强制给跨条组合留出机会。
        related = related_clause(chunk, by_regulation) if index % 5 in (0, 1, 2) else None
        result.append((chunk, related))
    return result


def pick_2b(chunks: list[dict[str, Any]], count: int) -> list[dict[str, Any]]:
    pool = [
        chunk for chunk in parent_pool(chunks)
        if TIME_RE.search(chunk.get("text") or "")
    ]
    by_regulation: dict[str, list[dict[str, Any]]] = defaultdict(list)
    for chunk in pool:
        by_regulation[regulation_of(chunk)].append(chunk)
    for items in by_regulation.values():
        items.sort(key=lambda item: (-len(TIME_RE.findall(item.get("text") or "")), item["chunkId"]))

    # 按规章轮转，避免 130 条全部来自同一部办法。
    ordered: list[dict[str, Any]] = []
    keys = sorted(by_regulation)
    cursors = {key: 0 for key in keys}
    while len(ordered) < count:
        progressed = False
        for key in keys:
            cursor = cursors[key]
            if cursor < len(by_regulation[key]):
                ordered.append(by_regulation[key][cursor])
                cursors[key] += 1
                progressed = True
                if len(ordered) >= count:
                    break
        if not progressed:
            break
    if len(ordered) < count:
        raise SystemExit(f"2B 候选不足：需要 {count}，实际 {len(ordered)}")
    return ordered


def pair_type_for(a: dict[str, Any], b: dict[str, Any]) -> str | None:
    text_a, text_b = a.get("text") or "", b.get("text") or ""
    for left, right, label in CONFUSION_PAIRS:
        if (left in text_a and right in text_b) or (right in text_a and left in text_b):
            return label
    return None


def bigrams(text: str) -> set[str]:
    chars = [char for char in text if "\u4e00" <= char <= "\u9fff"]
    return {chars[index] + chars[index + 1] for index in range(len(chars) - 1)}


def chapter_key(chunk: dict[str, Any]) -> tuple[str, str]:
    return regulation_of(chunk), (chunk.get("chapterTitle") or "")


def pick_2c(chunks: list[dict[str, Any]], count: int) -> list[tuple[dict[str, Any], dict[str, Any], str]]:
    pool = parent_pool(chunks)
    chapter_groups: dict[tuple[str, str], list[dict[str, Any]]] = defaultdict(list)
    regulation_groups: dict[str, list[dict[str, Any]]] = defaultdict(list)
    for chunk in pool:
        chapter_groups[chapter_key(chunk)].append(chunk)
        regulation_groups[regulation_of(chunk)].append(chunk)

    def candidates_from(groups, scope: str):
        result = []
        for _, items in groups.items():
            if len(items) < 2:
                continue
            items.sort(key=lambda item: item["chunkIndex"])
            for a, b in itertools.combinations(items, 2):
                if a.get("clauseId") == b.get("clauseId"):
                    continue
                # 严禁把 PARENT 与其自身 CHILD 配成正负对。
                if a["chunkId"] == b.get("parentChunkId") or b["chunkId"] == a.get("parentChunkId"):
                    continue
                label = pair_type_for(a, b) or ("同章语义近邻" if scope == "chapter" else "同规章邻近")
                overlap = len(bigrams(a.get("text") or "") & bigrams(b.get("text") or ""))
                adjacent = 1 if abs(a["chunkIndex"] - b["chunkIndex"]) <= 1 else 0
                score = (20 if label not in ("同章语义近邻", "同规章邻近") else 0) + min(10, overlap) + 5 * adjacent
                if scope == "chapter":
                    score += 8
                target, distractor = (a, b)
                if PROVISO_RE.search(b.get("text") or "") and not PROVISO_RE.search(a.get("text") or ""):
                    target, distractor = b, a
                result.append((score, target["chunkId"], distractor["chunkId"], target, distractor, label))
        return result

    # 优先同规章同 chapterTitle；不足时再退到同规章跨章配对。
    all_candidates = candidates_from(chapter_groups, "chapter")
    if len(all_candidates) < count:
        all_candidates += candidates_from(regulation_groups, "regulation")
    all_candidates.sort(key=lambda item: (-item[0], item[1], item[2]))

    selected: list[tuple[dict[str, Any], dict[str, Any], str]] = []
    used_pairs: set[tuple[str, str]] = set()
    for cap in (2, 3, 4, 8, 10_000):
        usage: Counter[str] = Counter()
        selected.clear()
        used_pairs.clear()
        for _, _, _, target, distractor, label in all_candidates:
            pair = tuple(sorted((target["chunkId"], distractor["chunkId"])))
            if pair in used_pairs:
                continue
            if usage[target["chunkId"]] >= cap or usage[distractor["chunkId"]] >= cap:
                continue
            selected.append((target, distractor, label))
            used_pairs.add(pair)
            usage[target["chunkId"]] += 1
            usage[distractor["chunkId"]] += 1
            if len(selected) >= count:
                return selected
    raise SystemExit(f"2C 配对不足：需要 {count}，实际 {len(selected)}")


def render_clause(chunk: dict[str, Any], role: str) -> str:
    sentences = chunk.get("sentences") or []
    lines = [
        f"【{role}】",
        f"chunkId: {chunk['chunkId']}",
        f"clauseId: {chunk.get('clauseId')}",
        f"chapterTitle: {chunk.get('chapterTitle')}",
        f"hierarchyPath: {chunk.get('hierarchyPath')}",
        f"sourceLocator: {chunk.get('sourceLocator')}",
        f"句子数: {len(sentences)}（引用时使用 chunkId + 从 0 开始的整数下标）",
        "句子：",
    ]
    for index, text in enumerate(sentences):
        lines.append(f"[S{index}] {text}")
    return "\n".join(lines)


def make_task(stage: str, index: int, system_prompt: str, user_prompt: str, meta: dict[str, Any]) -> dict[str, Any]:
    # stage 形如 2A/2B/2C，任务 ID 保持 stage2a-0001 这种可读格式。
    return {
        "task_id": f"stage2{stage[-1].lower()}-{index:04d}",
        "system_prompt": system_prompt,
        "user_prompt": user_prompt,
        "meta": {"stage": stage, **meta},
    }


def write_jsonl(path: Path, rows: list[dict[str, Any]]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    with path.open("w", encoding="utf-8", newline="\n") as handle:
        for row in rows:
            handle.write(json.dumps(row, ensure_ascii=False, separators=(",", ":")) + "\n")


def isolation_hint(chunk: dict[str, Any]) -> str:
    return "BLOCKED_FOR_REPORT_SET" if is_blocked_chunk(chunk) else "ISOLATION_CLEAR"


def main() -> int:
    parser = argparse.ArgumentParser(description="构造阶段 2 三组任务输入")
    parser.add_argument("--chunks", type=Path, default=CHUNKS_PATH)
    parser.add_argument("--out-dir", type=Path, default=INPUT_DIR)
    parser.add_argument("--seed", type=int, default=20261204)
    parser.add_argument("--count-2a", type=int, default=180)
    parser.add_argument("--count-2b", type=int, default=130)
    parser.add_argument("--count-2c", type=int, default=150)
    args = parser.parse_args()

    random.seed(args.seed)
    chunks = load_chunks(args.chunks)
    prompt_2a = read_prompt(PROMPT_2A)
    prompt_2b = read_prompt(PROMPT_2B)
    prompt_2c = read_prompt(PROMPT_2C)
    blocked = blocked_chunk_ids(chunks)

    tasks_2a: list[dict[str, Any]] = []
    for index, (chunk, related) in enumerate(pick_2a(chunks, args.count_2a), start=1):
        blocks = [render_clause(chunk, "TargetClause")]
        if related is not None:
            blocks.append(render_clause(related, "RelatedClause"))
        user = (
            "请根据以下真实条文生成 1 条“口语化 + 但书例外 + 跨条款组合”评测样本。\n"
            "只允许使用下列条款的 chunkId 与句子下标；query 不得连续照抄原文超过 4 个汉字。\n\n"
            + "\n\n".join(blocks)
            + "\n\n如果提供了两条条款，taskFamily 优先使用 CROSS_CLAUSE_COMBINATION；"
              "只提供一条时使用 COLLOQUIAL_PROVISO。只输出 JSON。"
        )
        clause_ids = [chunk["clauseId"]] + ([related["clauseId"]] if related else [])
        chunk_ids = [chunk["chunkId"]] + ([related["chunkId"]] if related else [])
        tasks_2a.append(make_task("2A", index, prompt_2a, user, {
            "targetClauseIds": clause_ids,
            "targetChunkIds": chunk_ids,
            "chapterTitle": chunk.get("chapterTitle"),
            "sourceLocator": chunk.get("sourceLocator"),
            "sentenceCounts": {
                item["chunkId"]: len(item.get("sentences") or [])
                for item in ([chunk, related] if related else [chunk])
            },
            "regulation": regulation_of(chunk),
            "articleNumber": article_number(chunk.get("clauseId")),
            "hasRelatedClause": related is not None,
            "isolationHint": isolation_hint(chunk),
        }))

    tasks_2b: list[dict[str, Any]] = []
    for index, chunk in enumerate(pick_2b(chunks, args.count_2b), start=1):
        user = (
            "请根据以下真实条文生成 1 条“近域越界部分可答 + 两轮澄清隐藏档案卡”样本。\n"
            "只允许使用下列条款的 chunkId 与句子下标；缺证部分不得编造当期通知、具体日期或个人实时状态。\n\n"
            + render_clause(chunk, "TargetClause")
            + "\n\n只输出 JSON。"
        )
        tasks_2b.append(make_task("2B", index, prompt_2b, user, {
            "targetClauseIds": [chunk["clauseId"]],
            "targetChunkIds": [chunk["chunkId"]],
            "chapterTitle": chunk.get("chapterTitle"),
            "sourceLocator": chunk.get("sourceLocator"),
            "sentenceCounts": {chunk["chunkId"]: len(chunk.get("sentences") or [])},
            "regulation": regulation_of(chunk),
            "articleNumber": article_number(chunk.get("clauseId")),
            "isolationHint": isolation_hint(chunk),
        }))

    tasks_2c: list[dict[str, Any]] = []
    for index, (target, distractor, label) in enumerate(pick_2c(chunks, args.count_2c), start=1):
        user = (
            "请根据以下成对条款生成 1 条 hard negative 查询和 3 条裁判校准对抗对。\n"
            "TargetClause 是正确依据，DistractorClause 是表面相似但会误导的干扰条款。\n"
            "只允许使用下列条款和句子 ID。\n\n"
            + render_clause(target, "TargetClause")
            + "\n\n"
            + render_clause(distractor, "DistractorClause")
            + f"\n\n配对类型提示：{label}。只输出 JSON。"
        )
        tasks_2c.append(make_task("2C", index, prompt_2c, user, {
            "targetClauseIds": [target["clauseId"]],
            "distractorClauseId": distractor["clauseId"],
            "targetChunkIds": [target["chunkId"], distractor["chunkId"]],
            "targetChapterTitle": target.get("chapterTitle"),
            "distractorChapterTitle": distractor.get("chapterTitle"),
            "targetSourceLocator": target.get("sourceLocator"),
            "distractorSourceLocator": distractor.get("sourceLocator"),
            "sentenceCounts": {
                target["chunkId"]: len(target.get("sentences") or []),
                distractor["chunkId"]: len(distractor.get("sentences") or []),
            },
            "regulation": regulation_of(target),
            "articleNumber": article_number(target.get("clauseId")),
            "pairType": label,
            "isolationHint": "BLOCKED_FOR_REPORT_SET"
            if target["chunkId"] in blocked or distractor["chunkId"] in blocked
            else "ISOLATION_CLEAR",
        }))

    paths = {
        "2A": args.out_dir / "stage2a_colloquial_proviso.jsonl",
        "2B": args.out_dir / "stage2b_near_ood_clarify.jsonl",
        "2C": args.out_dir / "stage2c_hard_neg_polarity.jsonl",
    }
    write_jsonl(paths["2A"], tasks_2a)
    write_jsonl(paths["2B"], tasks_2b)
    write_jsonl(paths["2C"], tasks_2c)

    def distribution(tasks: list[dict[str, Any]], key: str) -> dict[str, int]:
        return dict(sorted(Counter(str(task["meta"].get(key)) for task in tasks).items()))

    manifest = {
        "generatedAt": "2026-12-04",
        "seed": args.seed,
        "sourceChunks": str(args.chunks),
        "sourceChunksSha256": sha256(args.chunks),
        "promptSha256": {
            "2A": sha256(PROMPT_2A),
            "2B": sha256(PROMPT_2B),
            "2C": sha256(PROMPT_2C),
        },
        "counts": {"2A": len(tasks_2a), "2B": len(tasks_2b), "2C": len(tasks_2c)},
        "blockedReportArticles": sorted({2, 4, 5, 6, 8, 9, 10, 11, 12, 13, 14, 15, 16, 17, 18, 19, 20}),
        "isolationHintCounts": {
            "2A": distribution(tasks_2a, "isolationHint"),
            "2B": distribution(tasks_2b, "isolationHint"),
            "2C": distribution(tasks_2c, "isolationHint"),
        },
        "regulationCounts": {
            "2A": distribution(tasks_2a, "regulation"),
            "2B": distribution(tasks_2b, "regulation"),
            "2C": distribution(tasks_2c, "regulation"),
        },
        "pairTypeCounts": distribution(tasks_2c, "pairType"),
        "outputs": {key: str(path) for key, path in paths.items()},
    }
    LOG_DIR.mkdir(parents=True, exist_ok=True)
    (LOG_DIR / "stage2_input_manifest.json").write_text(
        json.dumps(manifest, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )
    print(json.dumps(manifest["counts"], ensure_ascii=False))
    print(f"2A -> {paths['2A']}")
    print(f"2B -> {paths['2B']}")
    print(f"2C -> {paths['2C']}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
