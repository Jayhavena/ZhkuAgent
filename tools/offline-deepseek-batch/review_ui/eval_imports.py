"""只收本机上传的内容。禁止网页指定服务端读取路径，且永不采信外部评分。"""
import json
import re
import sys

from eval_datasets import P0, ROOT, load_cases
from eval_metrics import OUTCOMES, grade
from eval_storage import checksum, digest, encode
from pathlib import Path

sys.path.insert(0, str(ROOT / "knowledge/scripts"))
from feedback_trace import diagnose, project, timeline
from offline_llm_judge import load_json

PRIVATE = re.compile(r"actor[_-]?hash|owner[_-]?actor[_-]?id|owner[_-]?session[_-]?nonce", re.I)
CONTACT = re.compile(r"(?<!\d)(?:1[3-9]\d{9}|\d{17}[0-9Xx])(?!\d)|[\w.+-]+@[\w.-]+\.[A-Za-z]{2,}")
CANDIDATE = "chunkId docFamilyId docVersion clauseNo hierarchyPath vectorRank lexicalRank cosineDistance lexicalScore rrfScore rerankScore adopted"
PROOF = "id sourceId chunkId revision clauseNo hierarchyPath quote startInclusive endExclusive"


def _clean(value):
    if isinstance(value, dict):
        return {k: _clean(v) for k, v in value.items() if not PRIVATE.search(k)}
    if isinstance(value, list):
        return [_clean(v) for v in value]
    return value


def _select(obj, names):
    if not isinstance(obj, dict):
        raise ValueError("记录需要 JSON 对象")
    return {k: obj[k] for k in names.split() if k in obj}


def _number(value):
    if type(value) is not int or not 0 <= value <= 2**53 - 1:
        raise ValueError("计量字段须为非负整数")
    return value


def _text(value):
    if not isinstance(value, str) or not value.strip():
        raise ValueError("缺少必要的文本字段")
    return value.strip()


def _feedback(raw, *, scanning=False):
    metadata = _select(raw, "traceId taskId runId reason reportedAt weekBucket finalCoverage failureCode latencyMs")
    for key in ("taskId", "runId", "traceId", "reason"):
        _text(metadata.get(key))
    trace = project(raw.get("runTrace"), metadata["runId"])
    if "runTrace" in raw and not trace:
        raise ValueError("反馈与执行轨迹不属于同一轮")
    label, basis = diagnose(trace, metadata["reason"])
    question = _text(raw.get("question"))
    if len(question.encode("utf-16-le")) > 4096:
        raise ValueError("问题长度超过批处理上限")
    key = "feedback-" + digest([metadata["taskId"], metadata["runId"]])[:24]
    answer = raw.get("answerSummary")
    if isinstance(answer, str):
        answer = {"claims": [answer]}
    answer = _select(answer, "claims issues clarifications")
    claims = [_text(v) for v in answer.get("claims", [])]
    issues = [_select(v, "kind reasonCode message nextStep") for v in answer.get("issues", [])]
    asks = [_select(v, "conditionId question allowedValues") for v in answer.get("clarifications", [])]
    content = claims + [i.get(k) for i in issues for k in ("message", "nextStep")] + [a.get("question") for a in asks]
    candidates = [_select(v, CANDIDATE) for v in raw.get("topKCandidates", [])]
    if scanning:
        # RRF 小数尾数可能恰好符合证件号模式；仅扫描副本隐藏归一化数值，文本与原始存档均不变。
        for candidate in candidates:
            for field in ("rrfScore", "rerankScore", "cosineDistance", "lexicalScore"):
                value = candidate.get(field)
                if type(value) is float and 0 <= value <= 1:
                    candidate[field] = 0
    proofs = [_select(v, PROOF) for v in raw.get("citations", [])]
    for i, proof in enumerate(proofs, 1):
        proof.update(id=proof.get("id") or f"e{i}", locator=proof.get("hierarchyPath") or proof.get("clauseNo"),
                     key=proof.get("chunkId"))
    if metadata.get("latencyMs") is not None:
        _number(metadata["latencyMs"])
    # 点踩代表复核请求，不构造金标、主张关联或自动失败结论。
    case = dict(caseId=key, question=question, topic="线上反馈", anchors=[], expectedOutcome=None,
                allowedOutcomes=list(OUTCOMES), requiredPoints=[], forbiddenTraps=[])
    row = dict(caseId=key, status="DONE", answer="\n".join(_text(v) for v in content if v), outcome="",
               claims=[], citations=proofs, topKCandidates=candidates, feedback=metadata,
               answerSummary=dict(claims=claims, issues=issues, clarifications=asks),
               runTrace=trace, diagnosis=dict(label=label, basis=basis),
               trace=timeline(trace) + [dict(stage=f"Top-{i}", detail=encode(v)) for i,v in enumerate(candidates, 1)],
               metrics=dict(latencyMs=metadata.get("latencyMs"), tokens=(trace or {}).get("grand_total_tokens")))
    return case, row


def _cli(raw):
    row = _select(raw, "caseId status answer outcome errors retrieved reranked contextKeys")
    if row.get("status") not in ("DONE", "ERROR"):
        raise ValueError("CLI 执行状态无效")
    for k in ("answer", "outcome"):
        if not isinstance(row.setdefault(k, ""), str):
            raise ValueError("CLI 回答或终态无效")
    for k in ("errors", "retrieved", "reranked", "contextKeys"):
        if k in row and (not isinstance(row[k], list) or not all(isinstance(v, str) for v in row[k])):
            raise ValueError("CLI 列表格式无效")
    metrics = _select(raw.get("metrics", {}), "latencyMs calls tokens chargedTokens")
    for k,v in metrics.items():
        if k != "tokens" or v is not None:
            _number(v)
    row["metrics"] = metrics
    for k, fields in (("claims", "text citationIds"), ("citations", "id key quote valid locator revision invalidReason"),
                      ("trace", "stage detail ms keys")):
        if not isinstance(raw.get(k, []), list):
            raise ValueError("CLI 证据或轨迹格式无效")
        row[k] = [_select(v, fields) for v in raw.get(k, [])]
    for claim in row["claims"]:
        if not isinstance(claim.get("text"), str) or not isinstance(claim.get("citationIds"), list):
            raise ValueError("主张结构无效")
        for ref in claim["citationIds"]:
            _text(ref)
    for proof in row["citations"]:
        _text(proof.get("id"))
        if proof.get("revision"):
            _text(proof["revision"])
        if not isinstance(proof.get("quote"), str) or type(proof.get("valid")) is not bool:
            raise ValueError("CLI 引文结构无效")
    for step in row["trace"]:
        if not isinstance(step.get("keys", []), list):
            raise ValueError("CLI 轨迹结构无效")
    return row


def parse_import(data, feedback):
    label = _text(data.get("label") or ("线上点踩" if feedback else "独立 CLI"))
    if len(label) > 80 or not label.isprintable():
        raise ValueError("导入名称不合法")
    text = _text(data.get("jsonl") or data.get("results"))
    raw = [_clean(load_json(line)) for line in text.lstrip("\ufeff").splitlines() if line.strip()]
    if not raw or len(raw) > 1000 or not all(isinstance(r, dict) for r in raw):
        raise ValueError("需要 1 至 1000 条 JSONL 对象")
    summary = {}
    if feedback:
        mode, dataset = "imported_feedback", "online_feedback"
        cases, rows = map(list, zip(*(_feedback(v) for v in raw)))
    else:
        mode, dataset = "imported_cli", data.get("dataset")
        if dataset not in ("dev", "frozen", "safety"):
            raise ValueError("请选择 CLI 对应的题集")
        rows = [_cli(v) for v in raw]
        keys = {_text(row.get("caseId")) for row in rows}
        cases = [c for c in load_cases(dataset) if c["caseId"] in keys]
        if len(cases) != len(keys):
            raise ValueError("题号与指定题集不匹配")
        if dataset == "safety":
            for case in cases:
                case["allowedOutcomes"] = list(OUTCOMES)
        supplied = data.get("summary")
        if supplied is not None:
            obj = _clean(json.loads(supplied) if isinstance(supplied, str) else supplied)
            summary = _select(obj, "completed reason calls")
            if _number(summary.get("completed", len(rows))) != len(rows):
                raise ValueError("CLI 摘要与结果条数不一致")
            if "calls" in summary:
                _number(summary["calls"])
            if "reason" in summary and not re.fullmatch("[A-Z_]{1,40}", _text(summary["reason"])):
                raise ValueError("CLI 摘要原因无效")
        by_id = {c["caseId"]: c for c in cases}
        for row in rows:
            grade(by_id[row["caseId"]], row)
    if len({r["caseId"] for r in rows}) != len(rows):
        raise ValueError("导入记录存在重复题号或重复反馈")
    # 递归清理后再对最终存储对象做校验，拦截文本内嵌的身份字段。
    scan_rows = [_feedback(v, scanning=True)[1] for v in raw] if feedback else rows
    serialized = encode([label, cases, scan_rows, summary])
    if PRIVATE.search(serialized) or CONTACT.search(serialized):
        raise ValueError("请先移除文本中的敏感身份或联系方式")
    fp = dict(dataset=dataset, mode=mode, cases=digest(cases), corpus="unverified-import",
              grader=checksum(Path(__file__).with_name("eval_metrics.py")), rubric=checksum(P0 / "p0_5_rubric_v1.md"),
              models={}, git="external", content=digest(rows))
    plan = dict(name=label, mode=mode, dataset=dataset, cases=cases, carry=[], fp=fp, topic="",
                parent=None, maxCalls=0, seconds=0)
    return plan, rows, summary
