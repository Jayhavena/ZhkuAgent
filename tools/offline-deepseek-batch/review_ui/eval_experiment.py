"""每题轮换 A/B/C/D 的执行顺序。金标留在本地，原文只用受审锚点重新绑定。"""
import json
from math import ceil
import re
from statistics import fmean

from eval_metrics import OUTCOMES, failure_funnel

ARMS = {"A": "基础检索", "B": "加入记忆", "C": "加入技能", "D": "开启补查"}
TOOLS = {"graduation-credits", "retake-rules", "elective-credits", "cross-ref-follow"}
PROFILE = {"cohort", "educationLevel"}


def _text(v, limit=2048):
    return isinstance(v, str) and 0 < len(v) <= limit and v.strip() and v.isprintable()


def _profile(data):
    return (isinstance(data, dict) and data.keys() <= PROFILE
            and ("cohort" not in data or isinstance(data["cohort"], str)
                 and re.fullmatch("20[123][0-9]", data["cohort"]))
            and data.get("educationLevel", "UNDERGRADUATE") in ("UNDERGRADUATE", "UPGRADE", "GRADUATE"))


def _unique(items):
    result = dict(items)
    if len(result) != len(items):
        raise ValueError("JSON 字段重复")
    return result


def _custom(item, anchors):
    if not isinstance(item, dict) or item.keys() - {
        "caseId", "topic", "question", "scenario", "expectedOutcome", "anchorKeys", "requiredPoints",
        "forbiddenTraps", "expectedConditions", "expectedSkill", "expectedTools"
    }:
        raise ValueError("含未知字段")
    key = item.get("caseId")
    if not _text(key, 100) or not re.fullmatch("[a-zA-Z0-9_-]+", key):
        raise ValueError("题号只接受英文字母、数字、连字符和下划线")
    if not _text(item.get("question")) or not _text(item.get("topic", "校园问题"), 64):
        raise ValueError("问题或主题无效")
    if item.get("expectedOutcome") not in OUTCOMES:
        raise ValueError("预期终态无效")
    context = item.get("scenario", {})
    if not isinstance(context, dict) or context.keys() - PROFILE - {"previousQuestion", "skill"}:
        raise ValueError("模拟资料字段无效")
    if not _profile({k:v for k,v in context.items() if k in PROFILE}) or not _profile(item.get("expectedConditions", {})):
        raise ValueError("年级或培养层次无效")
    if "previousQuestion" in context and not _text(context["previousQuestion"]):
        raise ValueError("上题无效")
    for skill in (context.get("skill", "auto"), item.get("expectedSkill") or "off"):
        if not _text(skill, 64) or not re.fullmatch("[a-z0-9]+(-[a-z0-9]+)*", skill):
            raise ValueError("技能名无效")
    if "expectedSkill" in item and not isinstance(item["expectedSkill"], str):
        raise ValueError("预期技能无效")
    for field in ("anchorKeys", "expectedTools", "requiredPoints", "forbiddenTraps"):
        items = item.get(field, [])
        if (not isinstance(items, list) or len(items) > 12 or not all(_text(s, 512) for s in items)
                or len(set(items)) != len(items)):
            raise ValueError("列表格式错误或内容重复")
    if not set(item.get("expectedTools", [])) <= TOOLS or len(item.get("expectedTools", [])) > 2:
        raise ValueError("预期工具无效")
    keys = item.pop("anchorKeys", [])
    if not set(keys) <= anchors.keys():
        raise ValueError("请使用题库已核验的条款编号")
    return dict({"topic":"校园问题", "scenario":{}, "requiredPoints":[], "forbiddenTraps":[]}, **item,
                anchors=[anchors[k] for k in keys], allowedOutcomes=[item["expectedOutcome"]])


def prepare(dev, source, *, extra_anchors=None):
    if source is None:
        return [dict(c, scenario={"cohort":"2025", "educationLevel":"UNDERGRADUATE", "skill":"auto"})
                for c in dev]
    if not isinstance(source, str) or not source.strip() or len(source) > 200000:
        raise ValueError("请提供 1 至 50 行脱敏 JSONL")
    anchors = {a["key"]:a for c in dev for a in c["anchors"]}
    anchors.update(extra_anchors or {})
    rows = []
    for index, line in enumerate(source.splitlines(), 1):
        if not line.strip():
            continue
        try:
            item = json.loads(line, object_pairs_hook=_unique)
            rows.append(_custom(item, anchors))
        except (ValueError, TypeError, RecursionError) as exc:
            raise ValueError(f"第 {index} 行格式错误，请检查题号、场景、评分项和条款编号") from exc
    if not 1 <= len(rows) <= 50 or len({c["caseId"] for c in rows}) != len(rows):
        raise ValueError("请提供 1 至 50 道题，题号不能重复")
    return rows


def expand(cases):
    variants = list(ARMS)
    result = []
    for index, case in enumerate(cases):
        offset = index % len(variants)
        for arm in variants[offset:] + variants[:offset]:
            result.append({**case, "variant":arm, "sourceId":case["caseId"], "caseId":case["caseId"]+"."+arm})
    return result


def base_cases(cases):
    return [{**{k:v for k,v in row.items() if k not in ("variant","sourceId")}, "caseId":row["sourceId"]}
            for row in cases if row["variant"] == "A"]


def _score(values):
    return {"n":len(values), "rate":fmean(values) if values else None}


def measure(rows):
    # 只统计确实执行到的项目。未标注与明确的空金标含义不同。
    done = [r for r in rows if r["status"] == "DONE"]
    result = {}
    for label, expected, observed in (
        ("conditions", "expectedConditions", lambda r:r.get("appliedConditions")),
        ("routing", "expectedSkill", lambda r:r.get("skill")),
        ("tools", "expectedTools", lambda r:sorted(t["tool"] for t in r.get("skillChecks", []) if t.get("tool") in TOOLS)),
    ):
        result[label] = _score([observed(r) == (sorted(r[expected]) if label == "tools" else r[expected])
                                for r in done if expected in r])
    result["citations"] = _score([r["diagnostics"]["citationRecall"] for r in done
                                  if r["diagnostics"].get("citationRecall") is not None])
    result["recallAt8"] = _score([len(set(r["goldKeys"]) & set(r["effectiveTop8"])) / len(r["goldKeys"])
                                 for r in done if r.get("goldKeys") and "effectiveTop8" in r])
    result["unsupported"] = _score([False in r["decision"]["support"] for r in done
                                   if r.get("decision", {}).get("support")
                                   and all(type(v) is bool for v in r["decision"]["support"])])
    metrics = [r.get("metrics", {}) for r in rows]
    latencies = sorted(m["latencyMs"] for m in metrics if m.get("latencyMs") is not None)
    tokens = [m["tokens"] for m in metrics if m.get("tokens") is not None]
    return dict(result, done=len(done), total=len(rows), passed=sum(r["verdict"]=="PASS" for r in rows),
                failed=sum(r["verdict"]=="FAIL" for r in rows),
                unknown=sum(r["verdict"]=="UNJUDGEABLE" for r in rows),
                pending=sum(r["verdict"]=="PENDING" for r in rows), errors=sum(r["status"]=="ERROR" for r in rows),
                plans=sum(r.get("planAttempts",0) for r in rows),
                checks=sum(len(r.get("skillChecks",[])) for r in rows),
                calls=sum(m.get("calls",0) for m in metrics), meanTokens=fmean(tokens) if tokens else None,
                tokenSamples=len(tokens), p95Ms=latencies[ceil(.95*len(latencies))-1] if latencies else None,
                funnel={s["id"]: s["count"] for s in failure_funnel(rows)["steps"]})
