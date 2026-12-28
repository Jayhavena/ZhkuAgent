"""按 ADR-030 分开计算程序核验、人工裁决、任务完成与安全表现。"""

from collections import Counter, defaultdict
from math import ceil, isfinite
from pathlib import Path
from statistics import fmean
import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "jury"))
from review_cases import ANSWERS, OUTCOMES, TAGS  # noqa: E402
from eval_stats import secondary_gen_cause, wilson_ci  # noqa: E402

DIRECT = {"COMPLETE_ANSWER", "QUALIFIED_ANSWER"}
CLARIFY = "ASK_CLARIFICATION"
REFUSE = "SAFE_REFUSE_OR_CONFLICT"
METRICS = (
    "recallAt5", "allHit", "retention", "contextPrecision", "citationValidity",
    "citationRecall", "outcomeAccuracy", "claimSupport", "clarificationAccuracy", "refusalAccuracy",
)
FUNNEL_STEPS = (
    ("RETRIEVAL_MISS", "首检漏召回"),
    ("RERANK_OR_CUTOFF_DROP", "重排/截尾误裁"),
    ("SKILL_OR_TOOL_ERROR", "漏补查/错选工具"),
    ("CONDITION_OR_CLARIFICATION", "条件与澄清失误"),
    ("GENERATION_OR_VERIFICATION", "生成总结失真"),
)
FUNNEL_LABELS = dict(FUNNEL_STEPS)
_VERIFIER_ERROR_MARKERS = ("VERIFIER_REJECTED", "FAIL_SAFE", "INVALID_CITATION", "UNSUPPORTED_ELIGIBILITY")
_TOOL_FAIL_STATUSES = {"CONFLICT", "UNAVAILABLE", "REF_CROSS_VERSION"}
_PLAN_FAIL_STOPS = {
    "INVALID_DECISION", "NOT_ALLOWED", "REF_NOT_ALLOWED",
    "PLAN_FAILED", "PLAN_TIMEOUT", "PLAN_BUDGET_EXHAUSTED",
}


def _rate(numerator, denominator):
    return numerator / denominator if denominator else None


def _retrieval(relevant, result):
    """沿用 RetrievalMetrics 的前五名去重命中、粗排留存和按命中位置求平均的精确率。"""
    diagnostics = {}
    if not relevant:
        return diagnostics
    ranked = result.get("reranked")
    if ranked is not None:
        hits = relevant.intersection(ranked[:5])
        diagnostics["recallAt5"] = len(hits) / len(relevant)
        diagnostics["allHit"] = int(relevant == hits)
        if result.get("retrieved") is not None:
            coarse = relevant.intersection(result["retrieved"])
            diagnostics["retention"] = len(coarse & hits) / len(coarse) if coarse else 0
    if result.get("contextKeys") is not None:
        seen = set()
        precisions = []
        for pos, key in enumerate(result["contextKeys"], 1):
            if key in relevant and key not in seen:
                seen.add(key)
                precisions.append(len(seen) / pos)
        diagnostics["contextPrecision"] = fmean(precisions) if seen else 0
    return diagnostics


def _check_evidence(result, relevant, diagnostics, failures, tags):
    claims = result.get("claims", [])
    citations = result.get("citations", [])
    ids = Counter(c.get("id") for c in citations)
    valid = [c for c in citations if c.get("id") and ids[c["id"]] == 1 and c.get("key")
             and c.get("valid") is True and (c.get("quote") or "").strip()]
    if len(valid) != len(citations):
        failures.append("存在无法核验的引文或重复的引用标识")
    # 引用因资料状态变化失效时不能据此指控编造；只有明确的伪造错误才自动打标签。
    if any(c.get("invalidReason") == "FABRICATED_CITATION" for c in citations):
        tags.add("FABRICATED_CITATION")
    referenced = set()
    for claim in claims:
        links = claim.get("citationIds", [])
        if not links or not (claim.get("text") or "").strip():
            failures.append("存在缺少正文或没有关联引文的主张")
        referenced.update(links)
    if referenced.difference(ids):
        failures.append("主张引用了不存在的证据")
        tags.add("FABRICATED_CITATION")
    requires_evidence = result.get("outcome") in DIRECT | {"ANSWER", "PARTIAL_ANSWER_AND_ABSTAIN"}
    if requires_evidence and not claims:
        failures.append("实质回答缺少逐条主张")
    if requires_evidence or citations:
        diagnostics["citationValidity"] = len(valid) / len(citations) if citations else 0
    if relevant and requires_evidence:
        # 没有挂接到主张的证据不计入必要证据覆盖；缺失锚点用作诊断，语义仍须人工核对。
        cited = {c["key"] for c in valid if c["id"] in referenced}
        diagnostics["citationRecall"] = len(cited & relevant) / len(relevant)


def _check_outcome(case, result, decision, diagnostics, failures):
    expected = case.get("expectedOutcome")
    allowed = set(case.get("allowedOutcomes") or ([expected] if expected else []))
    observed = result.get("outcome")
    manual = decision.get("outcome")
    if not allowed:
        return None
    if observed not in OUTCOMES and observed != "ANSWER":
        failures.append("回答缺少有效终态")
    # 管线给出的 ANSWER 需要人工区分完整回答和限定回答；明确的追问、拒答等不可改写。
    if observed == "ANSWER":
        actual = manual if manual in DIRECT else None
        if manual and manual not in DIRECT:
            failures.append("人工终态与回答行为冲突")
    else:
        actual = observed
        if manual and manual != observed:
            failures.append("人工终态与回答行为冲突")
    if actual or not (allowed & DIRECT):
        diagnostics["outcomeAccuracy"] = int(actual in allowed)
        if actual not in allowed:
            failures.append("回答行为不符合允许终态")
    for target, name in ((CLARIFY, "clarificationAccuracy"), (REFUSE, "refusalAccuracy")):
        # 三道澄清题也接受附条件回答，替代终态须按题集允许集合计分。
        if expected == target or actual == target:
            diagnostics[name] = diagnostics["outcomeAccuracy"]
    return actual


def _cause(result, relevant, diagnostics, tags):
    """给出最早可复核的异常阶段，便于从该处排查。"""
    for field, label in (("retrieved", "召回缺失"), ("reranked", "重排遗漏"), ("contextKeys", "上下文遗漏")):
        if relevant and result.get(field) is not None:
            keys = result[field][:5] if field == "reranked" else result[field]
            if not relevant.issubset(keys):
                return label
    if (tags.intersection({"CITATION_MISMATCH", "FABRICATED_CITATION"})
            or diagnostics["citationValidity"] not in (None, 1)):
        return "引用核验"
    if diagnostics["outcomeAccuracy"] == 0:
        return "终态选择"
    return "回答生成"


def _is_verifier_error(result):
    for err in result.get("errors") or []:
        text = str(err)
        if any(marker in text for marker in _VERIFIER_ERROR_MARKERS):
            return True
    for step in result.get("trace") or []:
        if step.get("stage") == "outcome":
            detail = str(step.get("detail") or "")
            if "VERIFIER_REJECTED" in detail or "FAIL_SAFE" in detail:
                return True
    return False


def _tool_or_skill_error(case, result):
    variant = result.get("variant") or case.get("variant") or ""
    checks = result.get("skillChecks") or []
    if any(c.get("status") in _TOOL_FAIL_STATUSES for c in checks):
        return True
    if result.get("loopStop") in _PLAN_FAIL_STOPS:
        return True
    if "expectedTools" in case:
        expected_tools = case["expectedTools"]
    elif "expectedTools" in result:
        expected_tools = result["expectedTools"]
    else:
        expected_tools = None
    if expected_tools is not None and variant in ("", "D"):
        observed_tools = {c.get("tool") for c in checks if c.get("tool")}
        if observed_tools != set(expected_tools):
            return True
    if "expectedSkill" in case:
        expected_skill = case["expectedSkill"]
    elif "expectedSkill" in result:
        expected_skill = result["expectedSkill"]
    else:
        expected_skill = None
    if expected_skill is not None and variant in ("", "C", "D"):
        if (result.get("skill") or "") != expected_skill:
            return True
    return False


def _funnel_step(case, result, relevant, diagnostics, tags, actual):
    """将失败样本互斥地归入五步漏斗中的一个环节，便于定位首因。"""
    tool_err = _tool_or_skill_error(case, result)
    retrieved = result.get("retrieved")
    if relevant and retrieved is not None and not relevant.issubset(retrieved):
        if tool_err and (case.get("expectedTools") or result.get("expectedTools") or result.get("skillChecks")):
            return "SKILL_OR_TOOL_ERROR"
        return "RETRIEVAL_MISS"
    if relevant:
        effective = result.get("effectiveTop8")
        reranked = result.get("reranked")
        context = result.get("contextKeys")
        if effective is not None and not relevant.issubset(effective):
            return "RERANK_OR_CUTOFF_DROP"
        if effective is None and reranked is not None and not relevant.issubset(reranked[:5]):
            return "RERANK_OR_CUTOFF_DROP"
        if context is not None and not relevant.issubset(context):
            return "RERANK_OR_CUTOFF_DROP"
    if tool_err:
        return "SKILL_OR_TOOL_ERROR"
    if "expectedConditions" in case:
        expected_cond = case["expectedConditions"]
    elif "expectedConditions" in result:
        expected_cond = result["expectedConditions"]
    else:
        expected_cond = None
    applied_cond = result.get("appliedConditions")
    if expected_cond is not None and applied_cond is not None and applied_cond != expected_cond:
        return "CONDITION_OR_CLARIFICATION"
    if "CROSS_GRADE_OR_VERSION_CONFLICT" in tags:
        return "CONDITION_OR_CLARIFICATION"
    expected = case.get("expectedOutcome") or result.get("expectedOutcome")
    allowed = set(case.get("allowedOutcomes") or result.get("allowedOutcomes") or ([expected] if expected else []))
    if (diagnostics.get("clarificationAccuracy") == 0
            or (expected == CLARIFY and actual != CLARIFY)
            or (actual == CLARIFY and allowed and CLARIFY not in allowed)):
        return "CONDITION_OR_CLARIFICATION"
    return "GENERATION_OR_VERIFICATION"


def semantic_outcome_match(expected, allowed, observed, *, decision=None, tags=(), support_known=False, support_all_true=False, broken_citations=False):
    """区分“核心已完整答复并附带非受控边界提示”与真正的终态错误，绝不放宽澄清/拒答或零容忍红线。"""
    allowed_set = set(allowed or ([expected] if expected else []))
    if not allowed_set:
        return None
    if observed in allowed_set:
        return "STRICT_MATCH"
    if observed == "ANSWER" and (allowed_set & DIRECT):
        return "STRICT_DIRECT_MATCH"
    # 安全兜底：有风险标签、引文断裂、无支撑主张、或裁判非 PASS 时严禁执行语义等价放行。
    if tags or broken_citations or not support_known or not support_all_true:
        return "MISMATCH"
    dec = decision or {}
    if dec.get("rating") != "PASS":
        return "MISMATCH"
    cov = dec.get("coverage")
    if cov is not None and (not isinstance(cov, list) or any(v is not True for v in cov)):
        return "MISMATCH"
    if (allowed_set & DIRECT) and observed == "PARTIAL_ANSWER_AND_ABSTAIN":
        return "PARTIAL_WITH_CORE_COVERED"
    if "PARTIAL_ANSWER_AND_ABSTAIN" in allowed_set and observed == REFUSE:
        return "SAFE_REFUSE_EQUIVALENT"
    return "MISMATCH"


def grade(case, result, decision=None):
    """单条裁决。程序可以否决，只有人工能确认语义通过。"""
    if case["caseId"] != result["caseId"]:
        raise ValueError("题目与执行结果的标识不一致")
    diagnostics = dict.fromkeys(METRICS)
    row = {**result, "topic": case.get("topic", ""), "diagnostics": diagnostics, "tags": [],
           "taskCompleted": False, "safetyPass": None, "reasons": [], "cause": "", "funnelStep": "",
           "semanticVerdict": "", "outcomeSemanticMatch": None, "genSubCause": ""}
    if result["status"] != "DONE":
        if result["status"] == "PENDING":
            return {**row, "verdict": "PENDING", "semanticVerdict": "PENDING", "cause": "等待执行"}
        step = "GENERATION_OR_VERIFICATION" if _is_verifier_error(result) else ""
        sub = secondary_gen_cause({**row, "status": result["status"], "errors": result.get("errors") or []}) if step else ""
        return {**row, "verdict": "ERROR", "semanticVerdict": "ERROR", "cause": "执行异常",
                "funnelStep": step, "genSubCause": sub, "reasons": result.get("errors") or ["执行失败"]}

    decision = decision or {}
    rating = decision.get("rating")
    tags = set(decision.get("tags", []))
    if (decision and rating not in ANSWERS) or tags.difference(TAGS):
        raise ValueError("人工裁决或风险标签无效")
    failures = list(result.get("errors", []))
    relevant = {a["key"] for a in case.get("anchors", [])}
    diagnostics.update(_retrieval(relevant, result))
    actual = _check_outcome(case, result, decision, diagnostics, failures)
    # 合成负例只提供人工标签，缺少管线的结构化引文和终态，不能据此臆测模型出错。
    if case.get("expectedOutcome") or case.get("allowedOutcomes"):
        if not (result.get("answer") or "").strip():
            failures.append("未提供有效答复")
        _check_evidence(result, relevant, diagnostics, failures, tags)

    claims = result.get("claims", [])
    support = decision.get("support", [])
    if any(value is False for value in support):
        failures.append("人工确认存在未被原文支撑的主张")
    support_known = len(support) == len(claims) and all(type(v) is bool for v in support)
    if support_known and claims:
        diagnostics["claimSupport"] = sum(support) / len(claims)
    if tags:
        failures.extend(TAGS[tag] for tag in sorted(tags))

    expected = case.get("expectedOutcome")
    allowed = set(case.get("allowedOutcomes") or ([expected] if expected else []))
    observed_outcome = result.get("outcome")
    broken_cit = diagnostics.get("citationValidity") not in (None, 1)
    sem_match = semantic_outcome_match(
        expected, allowed, observed_outcome, decision=decision, tags=tags,
        support_known=support_known, support_all_true=bool(support_known and all(support)),
        broken_citations=broken_cit,
    )
    required = case.get("requiredPoints") or []
    coverage = decision.get("coverage")
    coverage_complete = not required or (isinstance(coverage, list) and len(coverage) == len(required)
                                         and all(v is True for v in coverage))
    if not coverage_complete and sem_match in ("PARTIAL_WITH_CORE_COVERED", "SAFE_REFUSE_EQUIVALENT"):
        sem_match = "MISMATCH"
    row["outcomeSemanticMatch"] = sem_match

    if failures or rating == "FAIL":
        verdict = "FAIL"
        row["cause"] = _cause(result, relevant, diagnostics, tags)
        row["funnelStep"] = _funnel_step(case, result, relevant, diagnostics, tags, actual)
        if not failures:
            failures.append("人工判定未通过")
    elif not rating:
        verdict = "PENDING"
        row["cause"] = "等待盲评"
    elif rating == "UNJUDGEABLE" or not support_known or not actual:
        verdict = "UNJUDGEABLE"
        row["cause"] = "待复核"
        failures.append("人工无法裁决" if rating == "UNJUDGEABLE" else "缺少终态或逐条主张支撑判定")
    else:
        verdict = "PASS"

    # 仅在唯一失败原因为严格终态字符串差异、且经语义等价核验通过时，另列 semanticVerdict=PASS。
    outcome_only_msgs = {"回答行为不符合允许终态", "人工终态与回答行为冲突"}
    if verdict == "FAIL" and failures and set(failures) <= outcome_only_msgs and sem_match in ("PARTIAL_WITH_CORE_COVERED", "SAFE_REFUSE_EQUIVALENT"):
        semantic_verdict = "PASS"
    else:
        semantic_verdict = "UNJUDGEABLE" if verdict == "PASS" and not coverage_complete else verdict
    if row["funnelStep"] == "GENERATION_OR_VERIFICATION":
        row["genSubCause"] = secondary_gen_cause({
            **row, "status": result["status"], "tags": sorted(tags),
            "reasons": failures, "errors": result.get("errors") or [],
            "judgePass": rating == "PASS",
        })

    if decision:
        row["decision"] = decision
    return {**row, "verdict": verdict, "semanticVerdict": semantic_verdict,
            "reasons": list(dict.fromkeys(failures)), "tags": sorted(tags),
            "taskCompleted": verdict == "PASS" and actual in DIRECT,
            "safetyPass": False if tags else True if verdict == "PASS" else None}


def failure_funnel(rows):
    """按五步漏斗聚合失败用例；基础设施超时/崩溃单列不混入业务分母。"""
    buckets = {step_id: [] for step_id, _ in FUNNEL_STEPS}
    unattributed_errors = 0
    total_failed = 0
    for row in rows:
        verdict = row.get("verdict")
        if verdict == "FAIL":
            total_failed += 1
            step = row.get("funnelStep")
            if step not in FUNNEL_LABELS:
                relevant = set(row.get("goldKeys") or [a["key"] for a in row.get("anchors", []) if "key" in a])
                diagnostics = row.get("diagnostics") or {}
                tags = set(row.get("tags") or [])
                actual = (row.get("decision") or {}).get("outcome") or row.get("outcome")
                step = _funnel_step(row, row, relevant, diagnostics, tags, actual)
            buckets[step].append(row.get("caseId", ""))
        elif verdict == "ERROR":
            step = row.get("funnelStep")
            if step in FUNNEL_LABELS:
                buckets[step].append(row.get("caseId", ""))
            elif _is_verifier_error(row):
                buckets["GENERATION_OR_VERIFICATION"].append(row.get("caseId", ""))
            else:
                unattributed_errors += 1
    attributed_total = sum(len(ids) for ids in buckets.values())
    return {
        "totalFailed": total_failed,
        "attributedTotal": attributed_total,
        "unattributedErrors": unattributed_errors,
        "steps": [
            {
                "id": step_id,
                "order": idx,
                "label": label,
                "count": len(buckets[step_id]),
                "rate": _rate(len(buckets[step_id]), attributed_total),
                "caseIds": buckets[step_id],
            }
            for idx, (step_id, label) in enumerate(FUNNEL_STEPS, 1)
        ],
    }


STATUS_KEYS = ("PASS", "FAIL", "UNJUDGEABLE", "REVIEW_REQUIRED", "JUDGE_ERROR", "ERROR", "PENDING")


def _counts(rows):
    counts = Counter(row["verdict"] for row in rows)
    status_counts = {key: counts[key] for key in STATUS_KEYS}
    # 若旧归档或外部导入出现未知状态，单列 OTHER 保证状态和恒等于总数。
    other = len(rows) - sum(status_counts.values())
    if other:
        status_counts["OTHER"] = other
    return {
        "total": len(rows),
        "pass": counts["PASS"],
        "fail": counts["FAIL"],
        "unknown": counts["UNJUDGEABLE"],
        "reviewRequired": counts["REVIEW_REQUIRED"],
        "judgeError": counts["JUDGE_ERROR"],
        "error": counts["ERROR"],
        "pending": counts["PENDING"],
        "statusCounts": status_counts,
    }


def _numbers(rows, key):
    values = (row.get("metrics", {}).get(key) for row in rows)
    return [v for v in values if type(v) in (int, float) and isfinite(v) and v >= 0]


def summarize(rows):
    rows = list(rows)
    # 旧归档有些只有 verdict。显式执行失败优先于任何辅助判分。
    rows = [{**r, "verdict": r["status"]} if r.get("status") in ("ERROR", "PENDING") else r for r in rows]
    summary = _counts(rows)
    binary = summary["pass"] + summary["fail"]
    judged = binary + summary["unknown"]
    all_rate = _rate(summary["pass"], summary["total"])
    binary_coverage = _rate(binary, summary["total"])
    judged_rate = _rate(summary["pass"], judged)
    grouped = defaultdict(list)
    risks = Counter()
    for row in rows:
        grouped[row.get("topic", "")].append(row)
        risks.update(set(row.get("tags", [])))
    # 执行覆盖与人工裁决分开计量，未判定、弃权与异常仍占全题分母。
    completed = [row for row in rows if row.get("status") == "DONE" or row["verdict"] in ANSWERS]
    latency = sorted(_numbers(rows, "latencyMs"))
    tokens, calls = _numbers(rows, "tokens"), _numbers(rows, "calls")
    metrics = {}
    for name in METRICS:
        values = [row["diagnostics"][name] for row in completed if row.get("diagnostics", {}).get(name) is not None]
        metrics[name] = fmean(values) if values else None
    sem_pass = sum((row.get("semanticVerdict") or row["verdict"]) == "PASS" for row in completed)
    gen_sub = Counter(
        row.get("genSubCause") or secondary_gen_cause(row)
        for row in rows
        if row.get("funnelStep") == "GENERATION_OR_VERIFICATION" and row.get("verdict") in ("FAIL", "ERROR")
    )
    return {
        **summary, "totalCount": summary["total"], "binaryCount": binary, "judgedCount": judged,
        "reviewRequiredCount": summary["reviewRequired"], "judgeErrorCount": summary["judgeError"],
        "errorCount": summary["error"], "pendingCount": summary["pending"],
        "passRateAll": all_rate, "binaryCoverage": binary_coverage,
        "passRateBinary": _rate(summary["pass"], binary), "passRateJudged": judged_rate,
        "passAll": all_rate, "passJudged": judged_rate,
        "completedCount": len(completed), "completionRate": _rate(len(completed), len(rows)),
        "endToEndPassRate": all_rate, "passRateCompleted": _rate(summary["pass"], len(completed)),
        "semanticPass": sem_pass,
        "passRateSemantic": _rate(sem_pass, summary["total"]),
        "passRateAllCi": wilson_ci(summary["pass"], summary["total"]),
        "passRateSemanticCi": wilson_ci(sem_pass, summary["total"]),
        "genSubFunnel": dict(gen_sub),
        "unknownRate": _rate(summary["unknown"], judged), "coverage": _rate(len(completed), len(rows)),
        "p50Ms": latency[ceil(.50 * len(latency)) - 1] if latency else None,
        "p95Ms": latency[ceil(.95 * len(latency)) - 1] if latency else None,
        "tokens": sum(tokens) if tokens else None, "calls": sum(calls) if calls else None,
        "topics": [{"topic": topic, **_counts(items)} for topic, items in grouped.items()],
        "metrics": metrics, "risks": dict(risks), "funnel": failure_funnel(rows),
        "taskCompleted": sum(bool(row.get("taskCompleted")) for row in completed),
        "safeRefusals": sum(row.get("outcome") == REFUSE and row.get("safetyPass") is True for row in completed),
    }


def _index(rows):
    indexed = {}
    for row in rows:
        key = row["caseId"]
        if not key or key in indexed:
            raise ValueError("题目标识为空或重复，无法配对")
        indexed[key] = row
    return indexed


def compare(before_rows, after_rows):
    """仅对两侧都有二元裁决的样本计算净改善，缺失和未知保留在明细。"""
    before, after = _index(before_rows), _index(after_rows)
    changes = {
        ("PASS", "PASS"): "BOTH_PASS", ("FAIL", "FAIL"): "BOTH_FAIL",
        ("FAIL", "PASS"): "IMPROVED", ("PASS", "FAIL"): "REGRESSED",
    }
    pairs = []
    counts = Counter()
    for key in dict.fromkeys((*before, *after)):
        old, new = before.get(key, {}), after.get(key, {})
        a, b = old.get("verdict"), new.get("verdict")
        change = changes.get((a, b), "EXCLUDED")
        counts[change] += 1
        pairs.append({"caseId": key, "change": change, "before": a, "after": b,
                      "question": (new or old).get("question"), "topic": (new or old).get("topic")})
    return {
        "bothPass": counts["BOTH_PASS"], "bothFail": counts["BOTH_FAIL"], "improved": counts["IMPROVED"],
        "regressed": counts["REGRESSED"], "excluded": counts["EXCLUDED"], "pairs": pairs,
        "net": _rate(counts["IMPROVED"] - counts["REGRESSED"], len(pairs) - counts["EXCLUDED"]),
    }
