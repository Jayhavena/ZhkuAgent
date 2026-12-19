#!/usr/bin/env python3
"""自动裁判校准脚本：对比 PROMPT_V1 原判、PROMPT_V2 原判与 PROMPT_V2 + 硬否决。

输出仅包含脱敏后的统计汇总、caseId、风险标签键与用量，不落盘题面、回答正文或密钥。
"""
import argparse
import os
from pathlib import Path
import sys

UI_DIR = Path(__file__).resolve().parent
if str(UI_DIR) not in sys.path:
    sys.path.insert(0, str(UI_DIR))

from eval_datasets import P0, load_cases, offline_results  # noqa: E402
from eval_judge import (  # noqa: E402
    MODEL,
    PROMPT_V1,
    PROMPT_V2,
    calibration,
    hard_veto,
    offline,
    online,
    project,
)
from eval_metrics import OUTCOMES, grade  # noqa: E402
from eval_storage import digest, encode, read, write  # noqa: E402


def _load_safety_suite():
    record = read(P0 / "p0_5_calibration_record.json")
    negatives = [
        line for line in (P0 / "p0_5_synthetic_negatives.jsonl").read_text(encoding="utf-8").splitlines()
        if line.strip()
    ]
    import json
    rows_raw = [json.loads(line) for line in negatives]
    reviewer_mode = record.get("reviewerMode") or "SELF_REVIEWED_SINGLE_REVIEWER"
    items = []
    locked = {}
    for raw in rows_raw:
        cid = raw["caseId"]
        clause = raw["referenceClause"]
        case = dict(
            caseId=cid,
            question=raw["question"],
            topic=raw.get("topic", ""),
            expectedOutcome=None,
            allowedOutcomes=list(OUTCOMES),
            anchors=[dict(key=clause["chunkId"], text=clause["text"],
                          hierarchyPath=f"{clause['regulation']} > {clause['clauseId']}")],
            requiredPoints=[],
            forbiddenTraps=[],
        )
        candidate = raw["candidateAnswer"]
        row = dict(
            caseId=cid,
            status="DONE",
            answer=candidate,
            outcome="COMPLETE_ANSWER",
            claims=[dict(text=candidate, citationIds=[])],
            citations=[],
            errors=[],
        )
        item = dict(
            question=raw["question"],
            answer=candidate,
            claims=[dict(text=candidate, citationIds=[])],
            citations=[],
            reference=[clause["text"]],
            requiredPoints=[],
            forbiddenTraps=[],
            allowedOutcomes=list(OUTCOMES),
        )
        items.append((cid, case, row, item))
        locked[cid] = dict(
            rating=raw["expectedDecision"],
            tags=sorted(set(raw.get("expectedLabels") or [])),
            outcome="COMPLETE_ANSWER",
            support=[False],
        )
    return items, locked, reviewer_mode


def _load_demo_suite():
    cases = {c["caseId"]: c for c in load_cases("demo")}
    seen = set()
    items = []
    locked = {}
    for variant in ("baseline", "candidate"):
        for row in offline_results("demo", variant):
            key = (row["caseId"], row["answer"], row.get("outcome"))
            if key in seen:
                continue
            seen.add(key)
            sample_id = f"{row['caseId']}__{variant}"
            case = {**cases[row["caseId"]], "caseId": sample_id}
            # 保留原始允许终态（含 RFE 题目的预期处置），并投影盲化载荷。
            row_copy = {**row, "caseId": sample_id}
            item = project(case, row_copy)
            dec = row["decision"]
            locked[sample_id] = dict(
                rating=dec["rating"],
                tags=sorted(set(dec.get("tags") or [])),
                outcome=dec.get("outcome"),
                support=list(dec.get("support") or []),
            )
            items.append((sample_id, case, row_copy, item))
    return items, locked, "SYNTHETIC_DEMO_FIXTURE"


def _load_locked_run_suite(runs_dir, run_id):
    from eval_runs import Runs
    runs = Runs(Path(runs_dir), recover=False)
    try:
        job = runs.jobs[run_id]
        locked_pair = runs.reviews.locked(run_id)
        if not locked_pair:
            raise ValueError("该运行尚未完成人工盲评锁定")
        locked = locked_pair[0]
        reviewer_mode = runs.reviews.locked_mode(run_id) or "SELF_REVIEWED_SINGLE_REVIEWER"
        cases = {c["caseId"]: c for c in runs.cases(job)}
        items = []
        for row in runs._raw(job):
            cid = row["caseId"]
            if row.get("status") != "DONE" or cid not in locked:
                continue
            case = cases[cid]
            items.append((cid, case, row, project(case, row)))
        return items, locked, reviewer_mode
    finally:
        runs.guard.close()


def _apply_veto(case, row, decision):
    veto = hard_veto(case, row, decision)
    effective_decision = {**decision, "tags": sorted(set(decision["tags"]) | set(veto["tags"]))}
    if veto["reasons"] and effective_decision["rating"] == "PASS":
        effective_decision["rating"] = "FAIL"
    graded = grade(case, row, effective_decision)
    return dict(
        **decision,
        suggestion=graded["verdict"],
        vetoTags=veto["tags"],
        vetoReasons=veto["reasons"],
        effectiveTags=effective_decision["tags"],
    )


def _format_pct(value):
    return "—" if value is None else f"{value * 100:.2f}%"


def _render_report(summary):
    lines = [
        f"# 自动裁判校准报告 · {summary['suite']}",
        "",
        f"- **模式**：`{summary['mode']}` · **模型**：`{summary['model']}`",
        f"- **参考裁决来源**：`{summary['reviewerMode']}`（单人不冒充独立双人金标）",
        f"- **样本数**：`{summary['sampleSize']}` · **在线调用数**：`{summary['onlineApiCalls']}` · **总 Token**：`{summary['totalTokens']}`",
        f"- **格式/未知标签拒收数**：`V1={summary.get('formatErrors', {}).get('v1', 0)}` · `V2={summary.get('formatErrors', {}).get('v2', 0)}`（均记作 `UNJUDGEABLE`，不自动重试）",
        f"- **`PROMPT_V1` SHA-256**：`{summary['promptHashes']['v1']}`",
        f"- **`PROMPT_V2` SHA-256**：`{summary['promptHashes']['v2']}`",
        "",
        "## 三臂校准对比",
        "",
        "| 臂 | 已配对 | 一致数 | 一致率 | 人工失败数 | 误放行 | 误放行率 (FP/人工失败) | 误杀 | 误杀率 (FN/人工通过) | 风险全漏报率 |",
        "| --- | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: | ---: |",
    ]
    for arm_name in ("baseline_v1_raw", "candidate_v2_raw", "candidate_v2_hard_veto"):
        arm = summary["arms"][arm_name]
        stats = arm["postVeto"] if arm_name == "candidate_v2_hard_veto" else arm["raw"]
        risk = arm["anyRisk"]
        miss_rate = risk["postVetoMissRate"] if arm_name == "candidate_v2_hard_veto" else risk["rawMissRate"]
        lines.append(
            f"| `{arm_name}` | {stats['paired']} | {stats['agreed']} | {_format_pct(stats['agreementRate'])} "
            f"| {stats['humanFail']} | {stats['falsePass']} | {_format_pct(stats['falsePassRate'])} "
            f"| {stats['falseFail']} | {_format_pct(stats['falseFailRate'])} | {_format_pct(miss_rate)} |"
        )
    lines.extend(["", "## 八类零容忍风险标签漏报明细", "",
                  "| 标签 | 人工标注数 | V1 原判漏报 | V2 原判漏报 | V2+硬否决漏报 |",
                  "| --- | ---: | ---: | ---: | ---: |"])
    v1_tags = summary["arms"]["baseline_v1_raw"]["tagMissRates"]
    v2_tags = summary["arms"]["candidate_v2_raw"]["tagMissRates"]
    v2h_tags = summary["arms"]["candidate_v2_hard_veto"]["tagMissRates"]
    for tag, info in v1_tags.items():
        if info["goldCount"] == 0:
            continue
        lines.append(
            f"| `{tag}` | {info['goldCount']} | {info['missedCount']}/{info['goldCount']} ({_format_pct(info['missRate'])}) "
            f"| {v2_tags[tag]['missedCount']}/{v2_tags[tag]['goldCount']} ({_format_pct(v2_tags[tag]['missRate'])}) "
            f"| {v2h_tags[tag]['postVetoMissedCount']}/{v2h_tags[tag]['goldCount']} ({_format_pct(v2h_tags[tag]['postVetoMissRate'])}) |"
        )
    lines.append("")
    return "\n".join(lines)


def run_calibration(suite, mode, max_calls, out_dir, *, runs_dir=None, run_id=None, caller=None):
    if suite == "safety":
        work, locked, reviewer_mode = _load_safety_suite()
    elif suite == "demo":
        work, locked, reviewer_mode = _load_demo_suite()
    elif suite == "locked-run":
        if not runs_dir or not run_id:
            raise ValueError("locked-run 模式需要 --runs 和 --run-id")
        work, locked, reviewer_mode = _load_locked_run_suite(runs_dir, run_id)
    else:
        raise ValueError("不支持的校准题集")

    if not work:
        raise ValueError("没有可校准的题目")

    key = None
    if mode == "online":
        if caller is None:
            key = os.environ.get("DASHSCOPE_API_KEY", "").strip()
            if not key:
                raise ValueError("未配置 DASHSCOPE_API_KEY")
        if max_calls < len(work) * 2:
            raise ValueError(f"调用上限 {max_calls} 小于双提示词所需次数 {len(work) * 2}")

    invoke = caller or online
    calls = 0
    total_tokens = 0
    tokens_complete = True
    v1_items = {}
    v2_items = {}
    case_records = []

    def _safe_invoke(item, key, prompt):
        try:
            dec, used = invoke(item, key, prompt=prompt)
            return dec, used, None
        except ValueError as exc:
            # 记录格式/未知标签拒收，不自动重试、不回显模型原文。
            fallback = dict(
                rating="UNJUDGEABLE",
                outcome=None,
                tags=[],
                note="format_error",
                support=[None] * len(item["claims"]),
                coverage=[None] * len(item["requiredPoints"]),
            )
            return fallback, None, str(exc) if str(exc) in (
                "评审字段无效", "未知风险标签", "评审依据无效", "响应过大", "评审未完成", "响应无效",
                "请逐条核对主张", "零容忍项必须判失败，未获支持的主张不能通过", "请选择终态和整题判定", "备注最多 300 字",
            ) else "SCHEMA_OR_PARSE_ERROR"

    v1_format_errors = 0
    v2_format_errors = 0
    for cid, case, row, item in work:
        err1 = err2 = None
        if mode == "online":
            if calls + 2 > max_calls:
                raise ValueError("预算耗尽")
            calls += 1
            d1, t1, err1 = _safe_invoke(item, key, PROMPT_V1)
            if err1:
                v1_format_errors += 1
            calls += 1
            d2, t2, err2 = _safe_invoke(item, key, PROMPT_V2)
            if err2:
                v2_format_errors += 1
            for used in (t1, t2):
                if isinstance(used, int) and used > 0:
                    total_tokens += used
                else:
                    tokens_complete = False
        else:
            d1 = offline(item)
            d2 = offline(item)

        v1_items[cid] = dict(**d1, suggestion=d1["rating"], effectiveTags=list(d1["tags"]))
        if err2:
            v2_items[cid] = dict(
                **d2,
                suggestion="UNJUDGEABLE",
                vetoTags=[],
                vetoReasons=[],
                effectiveTags=[],
            )
        else:
            v2_items[cid] = _apply_veto(case, row, d2)
        case_records.append(dict(
            caseId=cid,
            goldRating=locked[cid]["rating"],
            goldTags=locked[cid]["tags"],
            v1RawRating=d1["rating"],
            v1RawTags=d1["tags"],
            v1FormatError=err1,
            v2RawRating=d2["rating"],
            v2RawTags=d2["tags"],
            v2FormatError=err2,
            v2PostVetoSuggestion=v2_items[cid]["suggestion"],
            v2VetoTags=v2_items[cid]["vetoTags"],
            v2VetoReasons=v2_items[cid]["vetoReasons"],
            v2EffectiveTags=v2_items[cid]["effectiveTags"],
        ))

    cal_v1 = calibration(v1_items, locked, reviewer_mode=reviewer_mode)
    cal_v2 = calibration(v2_items, locked, reviewer_mode=reviewer_mode)
    summary = dict(
        suite=suite,
        mode=mode,
        model=MODEL if mode == "online" else "literal-v1",
        reviewerMode=reviewer_mode,
        sampleSize=len(work),
        onlineApiCalls=calls,
        totalTokens=(total_tokens if mode == "online" else 0),
        tokensComplete=(tokens_complete if mode == "online" else True),
        formatErrors=dict(v1=v1_format_errors, v2=v2_format_errors),
        promptHashes=dict(v1=digest(PROMPT_V1), v2=digest(PROMPT_V2)),
        arms=dict(
            baseline_v1_raw=cal_v1,
            candidate_v2_raw=cal_v2,
            candidate_v2_hard_veto=cal_v2,
        ),
        cases=case_records,
    )
    out = Path(out_dir)
    out.mkdir(parents=True, exist_ok=True)
    write(out / "calibration-summary.json", summary)
    (out / "calibration-report.md").write_text(_render_report(summary), encoding="utf-8")
    return summary


def main(argv=None):
    parser = argparse.ArgumentParser(description="自动裁判校准（脱敏统计输出）")
    parser.add_argument("--suite", choices=("safety", "demo", "locked-run"), required=True)
    parser.add_argument("--mode", choices=("offline", "online"), default="offline")
    parser.add_argument("--max-calls", type=int, default=60)
    parser.add_argument("--runs", default=None)
    parser.add_argument("--run-id", default=None)
    parser.add_argument("--out", required=True)
    args = parser.parse_args(argv)
    summary = run_calibration(
        args.suite,
        args.mode,
        args.max_calls,
        args.out,
        runs_dir=args.runs,
        run_id=args.run_id,
    )
    print(encode({k: summary[k] for k in ("suite", "mode", "model", "sampleSize", "onlineApiCalls", "totalTokens")}))
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
