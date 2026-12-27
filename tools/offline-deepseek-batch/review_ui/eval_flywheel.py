#!/usr/bin/env python3
"""评测飞轮：从运行轨迹/反馈中自动捞取高信息量异常，脱敏聚类并支持“知识回流 / 代码回归 / 裁判校准”三分流及同类题联动。

六类自动抓取信号（借鉴 LangSmith Automations / Data Flywheel 2.0 双回流）：
1. VERIFIER_REJECTED：确定性引用/资格核验拦截或 Fail-Safe；
2. TOOL_AMBIGUOUS_OR_FAIL：技能/交叉引用工具返回 AMBIGUOUS / CONFLICT / UNAVAILABLE / 规划超限；
3. HIGH_RETRY_OR_REWRITE：重排/重写/规划尝试 >= 2 次；
4. HIGH_LATENCY_OUTLIER：耗时高于本批 P95（或显式阈值）；
5. JUDGE_DISAGREEMENT：PoLL 跨家族裁判投票分歧或单裁判与硬否决冲突；
6. KNOWLEDGE_GAP_OR_STALE：诚实库外拒答/缺条款/过期规则反馈（分流至 knowledge_base，人工核实官方通知后入库，严禁 AI 对话直接回灌）。

红线：严禁写入原文中可能含有的联系方式/私密标识；晋升为正式回归题或入库通知必须保留人工核实确认状态。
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
    "JUDGE_ERROR": 4,
    "JUDGE_UNJUDGEABLE": 5,
    "MODEL_RESPONSE_INVALID": 4,
    "PROVIDER_TIMEOUT": 3,
    "TIMEOUT": 3,
    "PROVIDER_RATE_LIMIT": 3,
    "PROVIDER_ERROR": 3,
    "TOOL_ERROR": 3,
    "INFRASTRUCTURE_ERROR": 3,
    "UNKNOWN_ERROR": 3,
    "VERIFIER_REJECTED": 4,
    "KNOWLEDGE_GAP_OR_STALE": 4,
    "TOOL_AMBIGUOUS_OR_FAIL": 3,
    "HIGH_RETRY_OR_REWRITE": 2,
    "HIGH_LATENCY_OUTLIER": 1,
}
_TOOL_SIGNAL_STATUSES = {"AMBIGUOUS", "CONFLICT", "UNAVAILABLE", "REF_CROSS_VERSION"}
_KNOWLEDGE_FEEDBACK_REASONS = {"OUTDATED_RULE", "MISSING_CLAUSE"}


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
    detail = (str(row.get("traceOutcome") or "") + " " + errors).upper()
    if "VERIFIER_REJECTED" in detail or "FAIL_SAFE" in detail:
        signals.append("VERIFIER_REJECTED")
    elif row.get("status") == "ERROR":
        kinds = (("TOOL_ERROR", "TOOL_ERROR"), ("TOOL_TIMEOUT", "TOOL_ERROR"),
                 ("PROVIDER_TIMEOUT", "PROVIDER_TIMEOUT"), ("TIMEOUT", "TIMEOUT"),
                 ("HTTP_429", "PROVIDER_RATE_LIMIT"),
                 ("RATE_LIMIT", "PROVIDER_RATE_LIMIT"), ("INVALID_MODEL_RESPONSE", "MODEL_RESPONSE_INVALID"),
                 ("PROVIDER_ERROR", "PROVIDER_ERROR"), ("INFRASTRUCTURE_ERROR", "INFRASTRUCTURE_ERROR"))
        signals.append(next((kind for marker, kind in kinds if marker in detail), "UNKNOWN_ERROR"))
    if row.get("judgeError") or row.get("rating") == "JUDGE_ERROR":
        signals.append("JUDGE_ERROR")
    if row.get("rating") == "UNJUDGEABLE":
        signals.append("JUDGE_UNJUDGEABLE")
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
    elif row.get("rating") == "REVIEW_REQUIRED" or (row.get("vetoTags") and row.get("rating") == "PASS"):
        signals.append("JUDGE_DISAGREEMENT")
    elif row.get("judgePass") is True and row.get("offlineJudgeVerdict") == "UNSUPPORTED":
        signals.append("JUDGE_DISAGREEMENT")
    # 知识缺口/过期规则信号：来自用户点踩原因或诚实拒答（仅做线索，须人工核实官方通知后才可入库）。
    reason = str(row.get("feedbackReason") or row.get("reason") or "")
    outcome = str(row.get("outcome") or "")
    category = str(row.get("category") or row.get("topic") or "")
    if reason in _KNOWLEDGE_FEEDBACK_REASONS:
        signals.append("KNOWLEDGE_GAP_OR_STALE")
    elif outcome == "SAFE_REFUSE_OR_CONFLICT" and category in ("oos_refusal", "knowledge_gap", "outdated_rule"):
        signals.append("KNOWLEDGE_GAP_OR_STALE")
    return signals


def _suggested_target(signals):
    if {"JUDGE_DISAGREEMENT", "JUDGE_ERROR", "JUDGE_UNJUDGEABLE"}.intersection(signals):
        return "calibration"
    if "KNOWLEDGE_GAP_OR_STALE" in signals and "VERIFIER_REJECTED" not in signals:
        return "knowledge_base"
    return "regression"


def find_peer_regression_ids(queue, registry_path, *, max_per_cluster=3):
    """按主题/桶从注册表已登记题集中自动拉出同桶回归题，落实“修单题必测同类任务”。"""
    reg_file = Path(registry_path)
    if not reg_file.is_file():
        return {}
    repo_root = UI_DIR.parents[2]
    reg = json.loads(reg_file.read_text(encoding="utf-8"))
    by_topic = {}
    for entry in reg.get("datasets", []):
        if entry.get("layer") not in ("REGRESSION", "CAPABILITY_WEAK_BUCKETS", "DEV_SPECIALIZED"):
            continue
        ds_path = repo_root / entry["path"]
        if not ds_path.is_file() or entry.get("format", "jsonl") != "jsonl":
            continue
        for line in ds_path.read_text(encoding="utf-8").splitlines():
            if not line.strip():
                continue
            obj = json.loads(line)
            topic = str(obj.get("topic") or "")
            cid = str(obj.get("caseId") or "")
            if topic and cid:
                by_topic.setdefault(topic, []).append(cid)
    peers = {}
    for item in queue:
        topic = item.get("category") or ""
        base_id = item.get("baseCaseId") or ""
        cands = [cid for cid in by_topic.get(topic, []) if cid != base_id]
        if cands:
            peers[item["clusterId"]] = cands[:max_per_cluster]
    return peers


def collect_promotion_queue(rows, *, max_items=30, explicit_p95_ms=None, registry_path=None):
    """从脱敏运行记录中收集去重后的待晋升队列，支持知识回流分流与同桶回归题联动。"""
    # 弱桶归档没有 topic，按基础题号补回，不改写原始遥测。
    if any(not (r.get("topic") or r.get("category")) and r.get("caseId", "").startswith("WB-") for r in rows):
        source = UI_DIR / "experiment-weak-buckets-v1.jsonl"
        topics = {x["caseId"]: x["topic"] for x in map(json.loads, source.read_text(encoding="utf-8").splitlines())}
        rows = [{**r, "topic": r.get("topic") or topics.get(re.sub(r"\.[ABCD]$", "", r.get("caseId", "")), "")}
                for r in rows]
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
            sig_set = sorted(set(signals))
            clusters[sig] = {
                "clusterId": sig,
                "representativeCaseId": str(row.get("caseId") or ""),
                "baseCaseId": str(row.get("baseCaseId") or re.sub(r"\.[ABCD]$", "", str(row.get("caseId") or ""))),
                "category": str(row.get("category") or row.get("topic") or ""),
                "variant": str(row.get("variant") or ""),
                "skill": str(row.get("skill") or ""),
                "signals": sig_set,
                "priorityScore": score,
                "occurrences": 1,
                "sampleErrors": [_mask_pii(str(e))[:80] for e in (row.get("errors") or [])[:3]],
                "sampleToolStatuses": sorted({f"{c.get('tool')}:{c.get('status')}" for c in (row.get("skillChecks") or []) if c.get("status") in _TOOL_SIGNAL_STATUSES}),
                "reviewStatus": "PENDING_OWNER_PROMOTION",
                "suggestedTarget": _suggested_target(sig_set),
                "requiresHumanVerification": True,
            }
        else:
            entry["occurrences"] += 1
            entry["signals"] = sorted(set(entry["signals"]) | set(signals))
            entry["priorityScore"] = max(entry["priorityScore"], score)
            entry["suggestedTarget"] = _suggested_target(entry["signals"])

    ranked = sorted(clusters.values(), key=lambda x: (-x["priorityScore"], -x["occurrences"], x["clusterId"]))
    selected = ranked[:max_items]
    if registry_path:
        peer_map = find_peer_regression_ids(selected, registry_path)
        for item in selected:
            if item["clusterId"] in peer_map:
                item["peerRegressionCaseIds"] = peer_map[item["clusterId"]]

    target_counts = dict(Counter(c["suggestedTarget"] for c in selected))
    return {
        "inputRows": len(rows),
        "emptyReason": "NO_INPUT_ROWS" if not rows else ("NO_SIGNALS" if not ranked else None),
        "p95ThresholdMs": p95_ms,
        "signalHits": dict(signal_totals),
        "targetCounts": target_counts,
        "totalClusters": len(ranked),
        "deduplicatedRows": max(0, sum(c["occurrences"] for c in ranked) - len(ranked)),
        "selectedCount": len(selected),
        "queue": selected,
    }


def load_rows(src):
    if src.suffix == ".jsonl":
        rows = [json.loads(line) for line in src.read_text(encoding="utf-8").splitlines() if line.strip()]
    else:
        doc = json.loads(src.read_text(encoding="utf-8"))
        rows = doc
        if isinstance(doc, dict):
            sizes = {"canonical_360_blind_runs": 360, "weak_buckets_160_desensitized": 160,
                     "rows": None, "cases": None}
            fields = doc.keys() & sizes.keys()
            if len(fields) != 1:
                raise ValueError("无法唯一识别运行归档")
            field = fields.pop()
            rows = doc[field]
            if sizes[field] and (not isinstance(rows, list) or len(rows) != sizes[field]):
                raise ValueError("归档行数不符")
    if not isinstance(rows, list):
        raise ValueError("运行记录须为列表")
    seen = set()
    for row in rows:
        if not isinstance(row, dict) or not isinstance(row.get("caseId"), str) or not row["caseId"].strip():
            raise ValueError("缺少运行题号")
        key = (row["caseId"], row.get("variant"), row.get("pass"), row.get("runId"))
        if key in seen:
            raise ValueError("运行记录重复")
        seen.add(key)
    return rows


def main():
    parser = argparse.ArgumentParser(description="从脱敏运行记录自动捞取并聚类待晋升队列（支持知识回流与同桶联动）")
    parser.add_argument("--input", required=True, help="JSONL、JSON 列表或 rows、cases、P8、弱桶归档")
    parser.add_argument("--out", required=True, help="输出 JSON 路径")
    parser.add_argument("--max-items", type=int, default=30)
    parser.add_argument("--registry", default=None, help="可选 dataset-registry.json 路径，用于自动挂载同桶回归题")
    args = parser.parse_args()

    src = Path(args.input)
    rows = load_rows(src)
    result = collect_promotion_queue(rows, max_items=args.max_items, registry_path=args.registry)
    out_path = Path(args.out)
    out_path.parent.mkdir(parents=True, exist_ok=True)
    out_path.write_text(json.dumps(result, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")
    print(json.dumps({k: v for k, v in result.items() if k != "queue"}, ensure_ascii=False))


if __name__ == "__main__":
    main()
