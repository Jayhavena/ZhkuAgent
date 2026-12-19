#!/usr/bin/env python3
"""评测飞轮：从运行轨迹/批测日志中自动捞取高信息量异常（不只靠用户点踩），脱敏、聚类去重并产出待晋升队列。

五类自动抓取信号（借鉴 LangSmith Automations / Arize Data Flywheel / Active Learning）：
1. VERIFIER_REJECTED：确定性引用/资格核验拦截或 Fail-Safe；
2. TOOL_AMBIGUOUS_OR_FAIL：技能/交叉引用工具返回 AMBIGUOUS / CONFLICT / UNAVAILABLE / 规划超限；
3. HIGH_RETRY_OR_REWRITE：重排/重写/规划尝试 >= 2 次；
4. HIGH_LATENCY_OUTLIER：耗时高于本批 P95（或显式阈值）；
5. JUDGE_DISAGREEMENT：PoLL 跨家族裁判投票分歧或单裁判与硬否决冲突。

红线：严禁写入原文中可能含有的联系方式/私密标识；晋升为正式回归题必须保留人工确认状态。
"""
import argparse
from collections import Counter
import hashlib
import json
from math import ceil
from pathlib import Path
import re
import sys

UI_DIR = Path(__file__).resolve().parent
if str(UI_DIR) not in sys.path:
    sys.path.insert(0, str(UI_DIR))
from eval_imports import CONTACT, PRIVATE  # noqa: E402

_SIGNAL_PRIORITY = {
    "JUDGE_DISAGREEMENT": 5,
    "VERIFIER_REJECTED": 4,
    "TOOL_AMBIGUOUS_OR_FAIL": 3,
    "HIGH_RETRY_OR_REWRITE": 2,
    "HIGH_LATENCY_OUTLIER": 1,
}
_TOOL_SIGNAL_STATUSES = {"AMBIGUOUS", "CONFLICT", "UNAVAILABLE", "REF_CROSS_VERSION"}


def _mask_pii(text):
    if not isinstance(text, str):
        return ""
    masked = CONTACT.sub("[REDACTED_CONTACT]", text)
    masked = PRIVATE.sub("[REDACTED_PRIVATE]", masked)
    return masked


def _signature(row, signals):
    # 按“规范化题干或 caseId 前缀 + 主信号 + 技能/错误类别”聚类去重，防止重复刷爆待审队列。
    base_id = row.get("baseCaseId") or re.sub(r"\.[ABCD]$", "", str(row.get("caseId") or ""))
    err_kind = ",".join(sorted({str(e).split(":")[0][:32] for e in (row.get("errors") or [])}))
    primary = max(signals, key=lambda s: _SIGNAL_PRIORITY.get(s, 0))
    raw = f"{base_id}|{primary}|{row.get('skill') or ''}|{err_kind}"
    return hashlib.sha256(raw.encode("utf-8")).hexdigest()[:12]


def _signals_for_row(row, p95_ms):
    signals = []
    errors = " ".join(str(e) for e in (row.get("errors") or []))
    if row.get("status") == "ERROR" or "VERIFIER_REJECTED" in errors or "FAIL_SAFE" in errors:
        signals.append("VERIFIER_REJECTED")
    checks = row.get("skillChecks") or []
    if any((c.get("status") in _TOOL_SIGNAL_STATUSES) for c in checks):
        signals.append("TOOL_AMBIGUOUS_OR_FAIL")
    if (row.get("planAttempts") or 0) >= 2 or (row.get("retries") or 0) >= 2 or (row.get("rewrites") or 0) >= 2:
        signals.append("HIGH_RETRY_OR_REWRITE")
    lat = row.get("latencyMs")
    if lat is None and isinstance(row.get("metrics"), dict):
        lat = row["metrics"].get("latencyMs")
    if isinstance(lat, (int, float)) and p95_ms is not None and lat > p95_ms:
        signals.append("HIGH_LATENCY_OUTLIER")
    if row.get("disagreement") is True or row.get("judgeDisagreement") is True:
        signals.append("JUDGE_DISAGREEMENT")
    elif row.get("vetoTags") and row.get("rating") == "PASS":
        signals.append("JUDGE_DISAGREEMENT")
    elif row.get("judgePass") is True and row.get("offlineJudgeVerdict") == "UNSUPPORTED":
        signals.append("JUDGE_DISAGREEMENT")
    return signals


def collect_promotion_queue(rows, *, max_items=30, explicit_p95_ms=None):
    """从脱敏运行记录中收集去重后的待晋升回归队列，按信息量优先级排序。"""
    lats = sorted(
        (r.get("latencyMs") if r.get("latencyMs") is not None else (r.get("metrics") or {}).get("latencyMs"))
        for r in rows
        if isinstance(r.get("latencyMs") if r.get("latencyMs") is not None else (r.get("metrics") or {}).get("latencyMs"), (int, float))
    )
    p95_ms = explicit_p95_ms if explicit_p95_ms is not None else (lats[ceil(0.95 * len(lats)) - 1] if len(lats) >= 5 else None)
    clusters = {}
    signal_totals = Counter()

    for row in rows:
        signals = _signals_for_row(row, p95_ms)
        if not signals:
            continue
        for s in signals:
            signal_totals[s] += 1
        sig = _signature(row, signals)
        score = sum(_SIGNAL_PRIORITY.get(s, 1) for s in signals)
        entry = clusters.get(sig)
        if entry is None:
            clusters[sig] = {
                "clusterId": sig,
                "representativeCaseId": str(row.get("caseId") or ""),
                "baseCaseId": str(row.get("baseCaseId") or re.sub(r"\.[ABCD]$", "", str(row.get("caseId") or ""))),
                "category": str(row.get("category") or row.get("topic") or ""),
                "variant": str(row.get("variant") or ""),
                "skill": str(row.get("skill") or ""),
                "signals": sorted(set(signals)),
                "priorityScore": score,
                "occurrences": 1,
                "sampleErrors": [_mask_pii(str(e))[:80] for e in (row.get("errors") or [])[:3]],
                "sampleToolStatuses": sorted({f"{c.get('tool')}:{c.get('status')}" for c in (row.get("skillChecks") or []) if c.get("status") in _TOOL_SIGNAL_STATUSES}),
                "reviewStatus": "PENDING_OWNER_PROMOTION",
                "suggestedTarget": "calibration" if "JUDGE_DISAGREEMENT" in signals else "regression",
            }
        else:
            entry["occurrences"] += 1
            entry["signals"] = sorted(set(entry["signals"]) | set(signals))
            entry["priorityScore"] = max(entry["priorityScore"], score)

    ranked = sorted(clusters.values(), key=lambda x: (-x["priorityScore"], -x["occurrences"], x["clusterId"]))
    selected = ranked[:max_items]
    return {
        "inputRows": len(rows),
        "p95ThresholdMs": p95_ms,
        "signalHits": dict(signal_totals),
        "totalClusters": len(ranked),
        "deduplicatedRows": max(0, sum(c["occurrences"] for c in ranked) - len(ranked)),
        "selectedCount": len(selected),
        "queue": selected,
    }


def main():
    parser = argparse.ArgumentParser(description="从脱敏运行记录自动捞取并聚类待晋升回归队列")
    parser.add_argument("--input", required=True, help="JSONL 或包含 rows/canonical_360_blind_runs 的 JSON")
    parser.add_argument("--out", required=True, help="输出 JSON 路径")
    parser.add_argument("--max-items", type=int, default=30)
    args = parser.parse_args()

    src = Path(args.input)
    text = src.read_text(encoding="utf-8")
    if src.suffix == ".jsonl":
        rows = [json.loads(line) for line in text.splitlines() if line.strip()]
    else:
        doc = json.loads(text)
        if isinstance(doc, list):
            rows = doc
        else:
            rows = doc.get("canonical_360_blind_runs") or doc.get("rows") or doc.get("cases") or []
    result = collect_promotion_queue(rows, max_items=args.max_items)
    out_path = Path(args.out)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps({k: v for k, v in result.items() if k != "queue"}, ensure_ascii=False))


if __name__ == "__main__":
    main()
