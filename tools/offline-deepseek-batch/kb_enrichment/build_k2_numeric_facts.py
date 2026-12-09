#!/usr/bin/env python3
"""K2「全手册数值/比例/人数/天数硬事实」任务构建器（纯本地、确定性）。

设计目标
--------
1. 只把“正文中确实出现量化信号”的切片送入大模型，避免把 1,281 条全量
   任务无差别放大，既浪费预算，也会让模型在纯治理文本上产生空结果。
2. 显式剔除条款序号、日期年份、口号/固定搭配等“看起来有数字、实际无数值
   语义”的片段，并把这些剔除规则与命中数写进统计，保证筛选口径可复核。
3. 按 chunkId 确定性排序后均分 4 片，task_id 连续、每片行数差不超过 1。

筛选口径（任一命中即保留）
--------------------------
- 阿拉伯数字 + 量化单位（含百分号、真分数、比例式）；
- 中文数词 + 量化单位（含“三分之一”“十八周岁”等）；
- 独立百分数（30% / 百分之三十）；
- 真分数（1/3、2/3，且分子小于分母）；
- 带比例/推荐/名额等上下文的冒号比例（1：1）。

输出
----
- 4 个任务分片：tools/offline-deepseek-batch/kb_enrichment/inputs/k2_shard_0*.jsonl
- 统计：artifacts/deepseek-batch-20261204/kb_enrichment/logs/k2_build_stats.json

本脚本不访问网络、数据库或任何后台进程；所有结果仅由输入文件与正则决定。
"""

from __future__ import annotations

import argparse
import hashlib
import json
import re
import sys
from collections import Counter
from pathlib import Path
from typing import Any, Iterable

REPO_ROOT = Path(__file__).resolve().parents[3]
DEFAULT_INPUT = (
    REPO_ROOT / "artifacts/deepseek-batch-20261204/inputs/chunks_2025.jsonl"
)
DEFAULT_PROMPT = (
    REPO_ROOT
    / "tools/offline-deepseek-batch/prompts/kb_enrichment/extract_numeric_facts.txt"
)
DEFAULT_OUT_DIR = (
    REPO_ROOT / "tools/offline-deepseek-batch/kb_enrichment/inputs"
)
DEFAULT_STATS = (
    REPO_ROOT
    / "artifacts/deepseek-batch-20261204/kb_enrichment/logs/k2_build_stats.json"
)

TASK_FAMILY = "K2_NUMERIC_FACTS"
SHARD_COUNT = 4

# ---------------------------------------------------------------------------
# 1. 结构噪声与假阳性屏蔽规则
# ---------------------------------------------------------------------------
# 这些片段不携带“可执行数值规则”语义，先替换为空格再扫描。顺序有意义：
# 先去掉条款序号，再去日期，最后去口号/固定搭配，避免“第X条”里的中文数词
# 被后续“中文数词 + 单位”规则误吃。
MASK_RULES: list[tuple[str, str, str]] = [
    (
        "article_ref",
        r"第[〇零一二三四五六七八九十百千万两0-9]{1,8}(?:条|章|节|款|项|编|目|部分|分编)",
        "第X条/章/节/款/项等条款与章节序号",
    ),
    (
        "ordinal_ref",
        r"第[〇零一二三四五六七八九十百千万两0-9]{1,8}(?:、[〇零一二三四五六七八九十百千万两0-9]{1,8})*(?=次|年|学期|周|月|天|日|门|批|阶段|作者|完成人|单位|学年)",
        "第X次/年/学期/周等序数，以及“第七、八学期”这类序数并列",
    ),
    (
        "cn_enumeration",
        r"[（(][〇零一二三四五六七八九十百]{1,4}[）)]",
        "（一）（二）等中文列举编号",
    ),
    (
        "cn_list_marker",
        r"(?:^|(?<=[\n。；;]))\s*[〇零一二三四五六七八九十百]{1,4}、",
        "行首/句首“一、二、”列举编号",
    ),
    (
        "ar_list_marker",
        r"(?:^|(?<=[\n。；;]))\s*\d{1,2}[.、]",
        "行首“1. 2.”列举编号",
    ),
    (
        "date_year",
        r"(?:19|20)\d{2}\s*年(?:\s*\d{1,2}\s*月(?:\s*\d{1,2}\s*日)?)?",
        "公元年份及年月日",
    ),
    (
        "date_year_cn",
        r"[〇零一二三四五六七八九]{4}\s*年",
        "中文数字年份",
    ),
    (
        "date_cn_md",
        r"[〇零一二三四五六七八九十]{1,3}月[〇零一二三四五六七八九十]{1,3}日",
        "中文月日",
    ),
    (
        "date_month_ar",
        r"(?<!个)\d{1,2}\s*月份?",
        "阿拉伯数字月份本身（“3个月”因带“个”不会被命中）",
    ),
    (
        "slogan_false_friend",
        r"三个代表|四个意识|四个自信|两个维护|五育并举|三全育人|双一流|一带一路|一站式|一体化|一次性|一系列|进一步|一部分|一律|统一|一致|唯一|第一|一是|二是|三是|四是|五是|处分|身份|若干|百名优秀学子",
        "口号、固定搭配、项目专名及“一律/一部分/处分/身份”等无数值语义词",
    ),
]

MASK_COMPILED = [
    (label, re.compile(pattern, re.MULTILINE), description)
    for label, pattern, description in MASK_RULES
]

# ---------------------------------------------------------------------------
# 2. 量化信号正则
# ---------------------------------------------------------------------------
CN_DIGITS = r"[〇零一二三四五六七八九十百千万两半]"
CN_NUMBER = rf"{CN_DIGITS}+[余多]?"
# 单位按“长词优先”排列；周、年带边界，避免“周五”“一年级”误命中。
UNIT = (
    r"(?:学分|学时|个?小时|分钟|个?工作日|个?月|周岁|"
    r"个?周(?!一|二|三|四|五|六|日|天)|学期|学年|天|日|年(?!级)|"
    r"个?人|名|万元|元|次|门|倍|篇|台|间|公斤|千克|克|平方米|公里|"
    r"米|升|毫升)"
)
# “分”歧义大：只接受成绩/分值常见后续字，拒绝“十分重要”“一部分”等。
SCORE_AFTER = (
    r"(?=登|记|计|制|档|值|及|以|之|～|~|-|—|－|至|、|，|。|；|;|）|\)|\s|$)"
)

ARABIC_UNIT = re.compile(rf"(?<!\d)\d+(?:\.\d+)?\s*(?:{UNIT}|分{SCORE_AFTER}|字)")
CHINESE_UNIT = re.compile(rf"{CN_NUMBER}\s*(?:{UNIT}|分{SCORE_AFTER})")
PERCENT = re.compile(
    r"(?:\d+(?:\.\d+)?\s*[%％]|百分之[〇零一二三四五六七八九十百千万两\d.]+)"
)
FRACTION = re.compile(r"(?<![\d/／])(\d+)\s*[/／]\s*(\d+)(?![\d/／])")
COLON_RATIO = re.compile(r"(?<!\d)(\d+)\s*[:：]\s*(\d+)(?!\d)")
RATIO_CONTEXT = re.compile(r"比例|推荐|名额|男女|师生|录取|复试|面试|笔试")
NAIVE_NUMERAL = re.compile(r"[0-9〇零一二三四五六七八九十百千万两]")


def mask_structural_noise(text: str) -> tuple[str, Counter[str]]:
    """按固定顺序屏蔽结构噪声，返回清洗文本与各类屏蔽次数。"""
    counts: Counter[str] = Counter()
    cleaned = text
    for label, regex, _description in MASK_COMPILED:
        counts[label] += len(regex.findall(cleaned))
        cleaned = regex.sub(" ", cleaned)
    return cleaned, counts


def find_numeric_signals(text: str) -> list[tuple[str, str]]:
    """返回 [(信号名, 命中片段)]；只做确定性本地判断。"""
    cleaned, _ = mask_structural_noise(text)
    hits: list[tuple[str, str]] = []

    for match in ARABIC_UNIT.finditer(cleaned):
        hits.append(("arabic_numeral_with_unit", match.group(0)))
    for match in CHINESE_UNIT.finditer(cleaned):
        hits.append(("chinese_numeral_with_unit", match.group(0)))
    for match in PERCENT.finditer(cleaned):
        hits.append(("percent", match.group(0)))
    for match in FRACTION.finditer(cleaned):
        numerator, denominator = int(match.group(1)), int(match.group(2))
        if 0 < numerator < denominator:
            hits.append(("proper_fraction", match.group(0)))
    for match in COLON_RATIO.finditer(cleaned):
        context = cleaned[max(0, match.start() - 12) : match.end() + 12]
        if RATIO_CONTEXT.search(context):
            hits.append(("colon_ratio", match.group(0)))
    return hits


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as handle:
        for block in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def load_chunks(path: Path) -> list[dict[str, Any]]:
    rows: list[dict[str, Any]] = []
    seen: set[str] = set()
    with path.open(encoding="utf-8") as handle:
        for line_number, line in enumerate(handle, start=1):
            if not line.strip():
                continue
            try:
                row = json.loads(line)
            except json.JSONDecodeError as exc:
                raise SystemExit(f"{path} 第 {line_number} 行不是合法 JSON：{exc.msg}") from None
            chunk_id = row.get("chunkId")
            if not isinstance(chunk_id, str) or not chunk_id:
                raise SystemExit(f"{path} 第 {line_number} 行缺少 chunkId")
            if chunk_id in seen:
                raise SystemExit(f"chunkId 重复：{chunk_id}")
            sentences = row.get("sentences")
            if not isinstance(sentences, list) or not all(
                isinstance(sentence, str) for sentence in sentences
            ):
                raise SystemExit(f"{chunk_id} 的 sentences 不是字符串数组")
            seen.add(chunk_id)
            rows.append(row)
    if not rows:
        raise SystemExit(f"{path} 没有有效切片")
    return rows


def build_user_prompt(chunk: dict[str, Any]) -> str:
    chunk_id = chunk["chunkId"]
    clause_id = chunk.get("clauseId") or "未标注"
    chapter_title = chunk.get("chapterTitle") or "未标注"
    hierarchy_path = chunk.get("hierarchyPath") or "未标注"
    sentences: list[str] = chunk["sentences"]

    lines = [
        f"chunkId：{chunk_id}",
        f"clauseId：{clause_id}",
        f"chapterTitle：{chapter_title}",
        f"hierarchyPath：{hierarchy_path}",
        "",
        "以下为该切片全文，句子已按 [S0]..[Sn] 编号；sentenceIndex 必须使用方括号中的编号。",
        "",
    ]
    lines.extend(f"[S{index}] {sentence}" for index, sentence in enumerate(sentences))
    lines.extend(
        [
            "",
            "请从以上句子中抽取所有可执行的量化规则与硬阈值，并只输出一个 JSON 对象。",
            "rawValue 必须逐字取自对应 [S#] 原句，不得估算、换算或改写；没有量化事实时输出空数组 facts。",
            "不要输出 Markdown 代码块、解释或 JSON 之外的任何文字。",
        ]
    )
    return "\n".join(lines)


def balanced_shard_sizes(total: int, shards: int) -> list[int]:
    if total < shards:
        raise SystemExit(f"命中切片 {total} 少于分片数 {shards}，会产生空片")
    base, remainder = divmod(total, shards)
    return [base + (1 if index < remainder else 0) for index in range(shards)]


def excerpt_around(text: str, start: int, end: int, radius: int = 45) -> str:
    left = max(0, start - radius)
    right = min(len(text), end + radius)
    prefix = "…" if left > 0 else ""
    suffix = "…" if right < len(text) else ""
    return prefix + re.sub(r"\s+", " ", text[left:right]).strip() + suffix


def classify_exclusion(chunk: dict[str, Any]) -> tuple[list[str], list[dict[str, str]]]:
    """为未命中切片给出可解释的排除标签与证据片段。"""
    text = chunk["text"]
    labels: list[str] = []
    evidence: list[dict[str, str]] = []

    article_regex = MASK_COMPILED[0][1]
    article_match = article_regex.search(text)
    if article_match:
        labels.append("ARTICLE_OR_STRUCTURE_NUMBER_ONLY")
        evidence.append(
            {
                "label": "ARTICLE_OR_STRUCTURE_NUMBER_ONLY",
                "matched_text": article_match.group(0),
                "excerpt": excerpt_around(text, article_match.start(), article_match.end()),
            }
        )

    # 逐层屏蔽，保证后面的证据不会重复命中前面已经解释过的结构编号。
    after_article = article_regex.sub(" ", text)
    date_labels = {"date_year", "date_year_cn", "date_cn_md", "date_month_ar"}
    date_regexes = [
        regex for label, regex, _description in MASK_COMPILED if label in date_labels
    ]
    after_dates = after_article
    for regex in date_regexes:
        match = regex.search(after_dates)
        if match:
            labels.append("DATE_OR_YEAR_ONLY")
            evidence.append(
                {
                    "label": "DATE_OR_YEAR_ONLY",
                    "matched_text": match.group(0),
                    "excerpt": excerpt_around(after_dates, match.start(), match.end()),
                }
            )
            break
    for regex in date_regexes:
        after_dates = regex.sub(" ", after_dates)

    slogan_regex = MASK_COMPILED[-1][1]
    slogan_match = slogan_regex.search(after_dates)
    if slogan_match:
        labels.append("SLOGAN_OR_FALSE_FRIEND_ONLY")
        evidence.append(
            {
                "label": "SLOGAN_OR_FALSE_FRIEND_ONLY",
                "matched_text": slogan_match.group(0),
                "excerpt": excerpt_around(
                    after_dates, slogan_match.start(), slogan_match.end()
                ),
            }
        )

    # 在清洗后的文本上找“裸数词”：条款序号、日期、口号已去掉，仍残留数字
    # 却没有量化单位，说明只是“之一/周五/第七、八学期”这类无数值语义用法。
    cleaned, _ = mask_structural_noise(text)
    naive_match = NAIVE_NUMERAL.search(cleaned)
    if naive_match:
        labels.append("BARE_NUMERAL_WITHOUT_UNIT")
        evidence.append(
            {
                "label": "BARE_NUMERAL_WITHOUT_UNIT",
                "matched_text": naive_match.group(0),
                "excerpt": excerpt_around(
                    cleaned, naive_match.start(), naive_match.end()
                ),
            }
        )

    if not labels:
        labels.append("NO_NUMERIC_SIGNAL")
        evidence.append(
            {
                "label": "NO_NUMERIC_SIGNAL",
                "matched_text": "",
                "excerpt": re.sub(r"\s+", " ", text)[:90],
            }
        )
    return labels, evidence


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="K2 数值事实任务构建与 4 分片")
    parser.add_argument("--input", type=Path, default=DEFAULT_INPUT)
    parser.add_argument("--prompt", type=Path, default=DEFAULT_PROMPT)
    parser.add_argument("--out-dir", type=Path, default=DEFAULT_OUT_DIR)
    parser.add_argument("--stats", type=Path, default=DEFAULT_STATS)
    args = parser.parse_args(argv)

    if not args.input.is_file():
        raise SystemExit(f"输入文件不存在：{args.input}")
    if not args.prompt.is_file():
        raise SystemExit(f"system prompt 不存在：{args.prompt}")

    system_prompt = args.prompt.read_text(encoding="utf-8").strip()
    if "JSON" not in system_prompt:
        raise SystemExit("system prompt 必须显式出现 JSON 字样")
    if "只输出一个 JSON 对象" not in system_prompt:
        raise SystemExit("system prompt 缺少“只输出一个 JSON 对象”约束")

    chunks = load_chunks(args.input)
    chunks.sort(key=lambda row: row["chunkId"])  # 确定性排序，禁止依赖文件原顺序

    selected: list[dict[str, Any]] = []
    excluded: list[dict[str, Any]] = []
    signal_counter: Counter[str] = Counter()
    masked_counter: Counter[str] = Counter()

    for chunk in chunks:
        _cleaned, masked_counts = mask_structural_noise(chunk["text"])
        masked_counter.update(masked_counts)
        signals = find_numeric_signals(chunk["text"])
        if signals:
            selected.append(chunk)
            signal_counter.update(name for name, _ in signals)
        else:
            excluded.append(chunk)

    total = len(chunks)
    hit = len(selected)
    hit_rate = round(hit / total, 6)
    if hit == 0:
        raise SystemExit("没有命中任何切片，请检查正则")

    shard_sizes = balanced_shard_sizes(hit, SHARD_COUNT)
    args.out_dir.mkdir(parents=True, exist_ok=True)

    shard_records: list[dict[str, Any]] = []
    cursor = 0
    task_number = 1
    all_system_prompts: set[str] = set()

    for shard_index, size in enumerate(shard_sizes, start=1):
        shard_name = f"k2_shard_{shard_index:02d}"
        shard_path = args.out_dir / f"{shard_name}.jsonl"
        task_ids: list[str] = []

        with shard_path.open("w", encoding="utf-8", newline="\n") as handle:
            for chunk in selected[cursor : cursor + size]:
                task_id = f"k2-{task_number:04d}"
                task_number += 1
                task_ids.append(task_id)
                all_system_prompts.add(system_prompt)
                task = {
                    "task_id": task_id,
                    "system_prompt": system_prompt,
                    "user_prompt": build_user_prompt(chunk),
                    "meta": {
                        "chunkId": chunk["chunkId"],
                        "clauseId": chunk.get("clauseId"),
                        "chapterTitle": chunk.get("chapterTitle"),
                        "shard": shard_name,
                    },
                }
                handle.write(
                    json.dumps(task, ensure_ascii=False, separators=(",", ":")) + "\n"
                )

        shard_records.append(
            {
                "shard": shard_name,
                "path": str(shard_path.relative_to(REPO_ROOT)),
                "absolute_path": str(shard_path),
                "lines": size,
                "task_id_min": task_ids[0],
                "task_id_max": task_ids[-1],
                "sha256": sha256_file(shard_path),
            }
        )
        cursor += size

    if len(all_system_prompts) != 1:
        raise SystemExit("不同任务的 system_prompt 不一致")
    if cursor != hit:
        raise SystemExit(f"分片覆盖不全：{cursor} != {hit}")
    if max(shard_sizes) - min(shard_sizes) > 1:
        raise SystemExit(f"分片行数差超过 1：{shard_sizes}")

    # 典型假阳性样例：优先保留人工可读的已知案例，再用自动扫描补齐。
    preferred_ids = [
        "clause-0001",  # 只有“第一条”条款序号
        "clause-0089",  # “二字” + 1927 年
        "clause-0525",  # “百名优秀学子”项目专名
        "clause-0558",  # “处分”等假朋友
        "clause-0924",  # “周五/周四”星期与时间
        "clause-1099",  # “第七、八学期”序数并列
        "clause-0235",  # “5月/11月”日期
        "clause-0702",  # “数犯/累犯”无阿拉伯数字
    ]
    excluded_by_id = {chunk["chunkId"]: chunk for chunk in excluded}
    false_positive_samples: list[dict[str, Any]] = []
    used_ids: set[str] = set()
    used_reasons: Counter[str] = Counter()

    for chunk_id in preferred_ids:
        chunk = excluded_by_id.get(chunk_id)
        if not chunk:
            continue
        labels, evidence = classify_exclusion(chunk)
        reason = labels[0]
        false_positive_samples.append(
            {
                "chunkId": chunk_id,
                "reasons": labels,
                "evidence": evidence[:2],
                "excerpt": re.sub(r"\s+", " ", chunk["text"])[:120],
            }
        )
        used_ids.add(chunk_id)
        used_reasons.update(labels)
        if len(false_positive_samples) >= 8:
            break

    for chunk in excluded:
        if len(false_positive_samples) >= 12:
            break
        if chunk["chunkId"] in used_ids:
            continue
        labels, evidence = classify_exclusion(chunk)
        reason = labels[0]
        # “完全没有数字”不属于假阳性，只是普通未命中，不放进样例。
        if labels == ["NO_NUMERIC_SIGNAL"]:
            continue
        # 每种原因最多补 2 条，避免样例全是同一类
        if used_reasons[reason] >= 2:
            continue
        false_positive_samples.append(
            {
                "chunkId": chunk["chunkId"],
                "reasons": labels,
                "evidence": evidence[:2],
                "excerpt": re.sub(r"\s+", " ", chunk["text"])[:120],
            }
        )
        used_ids.add(chunk["chunkId"])
        used_reasons.update(labels)

    exclusion_reason_counter: Counter[str] = Counter()
    for chunk in excluded:
        labels, _evidence = classify_exclusion(chunk)
        exclusion_reason_counter.update(set(labels))

    stats = {
        "task_family": TASK_FAMILY,
        "schema_version": 1,
        "input_path": str(args.input.relative_to(REPO_ROOT)),
        "input_sha256": sha256_file(args.input),
        "input_total_chunks": total,
        "hit_chunks": hit,
        "excluded_chunks": total - hit,
        "hit_rate": hit_rate,
        "hit_rate_percent": round(hit_rate * 100, 2),
        "shard_count": SHARD_COUNT,
        "shard_sizes": shard_sizes,
        "shards": shard_records,
        "task_id_range": {
            "min": shard_records[0]["task_id_min"],
            "max": shard_records[-1]["task_id_max"],
        },
        "system_prompt_path": str(args.prompt.relative_to(REPO_ROOT)),
        "system_prompt_sha256": sha256_file(args.prompt),
        "selection_rule": (
            "先屏蔽条款/章节序号、序数、日期年份、口号与固定搭配，再扫描清洗后的正文；"
            "仅当出现“阿拉伯数字+量化单位”“中文数词+量化单位”“百分数”“真分数”"
            "或“带比例上下文的冒号比例”任一信号时保留。未使用全量切片。"
        ),
        "regexes": {
            "mask_rules": [
                {"label": label, "pattern": pattern, "description": description}
                for label, pattern, description in MASK_RULES
            ],
            "signals": {
                "arabic_numeral_with_unit": ARABIC_UNIT.pattern,
                "chinese_numeral_with_unit": CHINESE_UNIT.pattern,
                "percent": PERCENT.pattern,
                "proper_fraction": FRACTION.pattern,
                "colon_ratio": COLON_RATIO.pattern,
                "colon_ratio_context": RATIO_CONTEXT.pattern,
            },
        },
        "signal_match_counts": dict(sorted(signal_counter.items())),
        "masked_occurrences": dict(sorted(masked_counter.items())),
        "exclusion_reason_counts": dict(sorted(exclusion_reason_counter.items())),
        "exclusion_reason_note": "同一切片可命中多个排除标签，因此计数之和可能大于 excluded_chunks。",
        "false_positive_samples": false_positive_samples,
        "system_prompt_occurrences": len(all_system_prompts),
        "verification": {
            "shards_non_empty": all(size > 0 for size in shard_sizes),
            "shard_size_delta": max(shard_sizes) - min(shard_sizes),
            "covers_all_hits": cursor == hit,
            "task_ids_contiguous": task_number - 1 == hit,
            "system_prompt_verbatim": len(all_system_prompts) == 1,
        },
    }

    args.stats.parent.mkdir(parents=True, exist_ok=True)
    args.stats.write_text(
        json.dumps(stats, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
    )

    print(
        f"[k2] total={total} hit={hit} rate={stats['hit_rate_percent']}% "
        f"shards={shard_sizes}"
    )
    for record in shard_records:
        print(
            f"[k2] {record['shard']} lines={record['lines']} "
            f"{record['task_id_min']}..{record['task_id_max']} sha256={record['sha256'][:16]}"
        )
    print(f"[k2] stats -> {args.stats}")
    return 0


if __name__ == "__main__":
    sys.exit(main())
