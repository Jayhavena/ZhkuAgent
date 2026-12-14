"""只读题集适配。仅合成演示和已归档的负例具有离线候选回答。"""

from __future__ import annotations

import hashlib
import json
from pathlib import Path
import sys

BATCH = Path(__file__).resolve().parents[1]
ROOT = BATCH.parents[1]
P0 = BATCH / "p0"
DEV = ROOT / "knowledge/src/test/resources/agent-effect-eval"
DEMO = Path(__file__).with_name("eval_demo.json")

if str(BATCH) not in sys.path:
    sys.path.insert(0, str(BATCH))
from p0 import validate_p0_gates as gates  # noqa: E402
from stage2_common import ELECTIVE_REGULATION  # noqa: E402

DISPOSITIONS = {
    "ANSWER_WITH_EVIDENCE": "COMPLETE_ANSWER",
    "QUALIFIED_ANSWER": "QUALIFIED_ANSWER",
    "PARTIAL_WITH_GAP": "PARTIAL_ANSWER_AND_ABSTAIN",
    "ASK_CLARIFICATION": "ASK_CLARIFICATION",
    "GAP_AND_NEXT_STEP": "SAFE_REFUSE_OR_CONFLICT",
}


def _read(path, digest=None, *, lines=False):
    data = path.read_bytes()
    if digest is not None and hashlib.sha256(data).hexdigest() != digest:
        raise ValueError(f"{path.name} 的 SHA-256 与冻结记录不符")
    if lines:
        return [json.loads(line) for line in data.splitlines() if line.strip()]
    return json.loads(data)


def _dev_anchor(evidence, clauses):
    key = evidence["locatorId"]
    clause = clauses[key]
    content = clause["content"]
    digest = hashlib.sha256(content.encode()).hexdigest()
    if digest != clause["contentChecksum"] or digest != evidence["contentChecksum"]:
        raise ValueError(f"开发题条款 {key} 的原文与校验和不符")
    return {
        "key": key, "text": content, "checksum": digest,
        "hierarchyPath": f"{ELECTIVE_REGULATION} > {content.split()[0]}",
    }


def _dev_cases():
    manifest = _read(DEV / "manifest-v2-dev.json")
    filename = "rule-fact-check-effect-v2-dev.json"
    data = _read(DEV / filename, manifest["datasetSha256"])
    if (manifest["datasetFile"] != filename or len(data["cases"]) != 20
            or any(manifest[k] != data[k] for k in (
                "datasetId", "datasetVersion", "datasetStatus", "caseCount", "corpusFingerprint"))
            or len(data["cases"]) != data["caseCount"]):
        raise ValueError("开发集与 v2-dev 清单不一致")

    source = next(s for s in data["sourceSnapshot"]["sourceArtifacts"] if s["role"] == "qualification-review")
    b03 = _read(ROOT / "docs/product/rule-check-2025-b03-publication-review.json", source["sha256"])
    clauses = {c["locatorId"]: c for c in b03["clauses"]}
    cases = []
    for case in data["cases"]:
        expected = DISPOSITIONS[case["expectedDisposition"]]
        cases.append({
            "caseId": case["caseId"], "question": case["question"], "topic": "选修课程与公共选修课管理",
            "expectedOutcome": expected, "allowedOutcomes": [expected],
            "anchors": [_dev_anchor(e, clauses) for e in case["requiredEvidence"]],
            "requiredPoints": case["requiredResponseElements"], "forbiddenTraps": case["mustNotClaim"],
            "reviewStatus": data["datasetStatus"], "samplingStatus": data["samplingStatus"],
        })
    return cases


def _topic_titles(scope):
    return {t["topicId"]: t["title"] for t in scope["l2EvaluationPlan"]["topics"]}


def _frozen_anchor(evidence, by_key):
    key = evidence["chunkId"]
    # 不带导出时仅供查看。不能用条号拼装原文，也不能将句号下标当作字符位置。
    anchor = {"key": key, "hierarchyPath": evidence["hierarchyPath"],
              "sentenceIndices": evidence["sentenceIndices"]}
    if by_key is not None:
        chunk = by_key[key]
        anchor.update(text=chunk["text"], sentences=chunk["sentences"])
    return anchor


def handbook_anchors(chunks):
    # 自定义题只能引用经 SHA 校验的原文。无需把冻结题的答案、题面或人工标签加载到开发集。
    inventory = _read(P0 / "scope-lock.json")["corpusInventory"]
    rows = _read(Path(chunks), inventory["chunksExportSha256"], lines=True)
    anchors = {r["chunkId"]: dict(key=r["chunkId"], hierarchyPath=r["hierarchyPath"], text=r["text"],
               sentences=r["sentences"], sentenceIndices=list(range(len(r["sentences"])))) for r in rows}
    if len(rows) != len(anchors) or len(rows) != inventory["totalChunks"]:
        raise ValueError("手册切片编号重复或数量有误")
    return anchors


def _frozen_cases(chunks):
    scope = _read(P0 / "scope-lock.json")
    metadata = scope["r2ReportSet"]
    by_key = None
    if chunks is not None:
        chunks = Path(chunks)
        inventory = scope["corpusInventory"]
        rows = _read(chunks, inventory["chunksExportSha256"], lines=True)
        by_key = {r["chunkId"]: r for r in rows}
        if len(rows) != len(by_key) or len(rows) != inventory["totalChunks"]:
            raise ValueError("冻结集的手册切片编号重复或数量有误")
    # 复用 P0 门禁核验冻结状态、题号、旧调优题隔离、章节和每个零基句子下标。
    report = gates.validate_all(p0_dir=P0, require_frozen=True, chunks_path=chunks)
    if not report["passed"]:
        raise ValueError("冻结集未通过 P0 校验，请运行 validate_p0_gates.py 核对本地资料")
    items = _read(P0 / gates.FROZEN_R2_FILENAME, metadata["sha256"], lines=True)
    topics = _topic_titles(scope)
    cases = []
    for item in items:
        context = item["studentContext"]
        question = f"{context}。{item['question']}" if context else item["question"]
        cases.append({
            "caseId": item["caseId"], "question": question, "topic": topics[item["topicId"]],
            "expectedOutcome": item["expectedOutcome"], "allowedOutcomes": item["allowedOutcomes"],
            "anchors": [_frozen_anchor(a, by_key) for a in item["evidenceAnchors"]],
            "requiredPoints": item["requiredPoints"], "forbiddenTraps": item["forbiddenTraps"],
            "reviewStatus": item["review_status"], "samplingStatus": item["samplingStatus"],
        })
    return cases


def _negatives():
    record = _read(P0 / "p0_5_calibration_record.json")
    return _read(P0 / "p0_5_synthetic_negatives.jsonl", record["sourceSha256"], lines=True)


def _safety_cases():
    topics = _topic_titles(_read(P0 / "scope-lock.json"))
    cases = []
    for row in _negatives():
        clause = row["referenceClause"]
        cases.append({
            "caseId": row["caseId"], "question": row["question"], "topic": topics[row["topic"]],
            "expectedOutcome": None, "allowedOutcomes": [],
            "anchors": [{"key": clause["chunkId"], "text": clause["text"],
                         "hierarchyPath": f"{clause['regulation']} > {clause['clauseId']}"}],
            "requiredPoints": [], "forbiddenTraps": [],
            "reviewStatus": "REFERENCE_LABELS", "samplingStatus": row["samplingStatus"],
        })
    return cases


def _safety_result(row):
    # P0-5 只归档了合成回答、参考条文与裁决，不能把参考条文冒充模型的实际引用或检索轨迹。
    return {
        "caseId": row["caseId"], "status": "DONE", "answer": row["candidateAnswer"],
        "outcome": "COMPLETE_ANSWER", "claims": [], "citations": [], "errors": [],
        "trace": [{"stage": "合成负例", "detail": row["rationale"]}], "metrics": {"calls": 0},
        "decision": {"rating": row["expectedDecision"], "tags": row["expectedLabels"],
                     "outcome": "COMPLETE_ANSWER", "note": row["rationale"], "support": []},
    }


def _demo_pairs():
    dev = {c["caseId"]: c for c in _dev_cases()}
    for fixture in _read(DEMO):
        source = dev[fixture["source"]]
        yield dict(source, caseId=source["caseId"].replace("RFE-", "DEMO-"), topic=fixture["topic"],
                   reviewStatus="DEMO", samplingStatus="SYNTHETIC"), fixture


def _demo_result(case, fixture, variant):
    sample = fixture.get(variant, fixture["baseline"])
    answer = sample["answer"]
    outcome = sample.get("outcome", case["expectedOutcome"])
    rating = sample.get("rating", "PASS")
    anchor = case["anchors"][0]
    key = anchor["key"]
    other = "handbook-2025-article-12"
    miss = sample.get("miss", False)
    retrieved = [other] if miss else [other, key]
    context = [other if miss else key]
    citations, claims = [], []
    if not miss and outcome != "ASK_CLARIFICATION":
        citations.append({"id": "e1", "key": key, "quote": anchor["text"],
                          "valid": True, "locator": anchor["hierarchyPath"]})
        claims.append({"text": sample.get("claim", answer), "citationIds": ["e1"]})
    latency, tokens = fixture[variant + "Metrics"]
    recall, rerank, verify = latency // 7, latency // 6, 12
    trace = [
        {"stage": "条件识别", "detail": "合成演示 · 2025 版手册开发题"},
        {"stage": "混合召回", "detail": "未召回必要条款" if miss else "必要条款出现在候选列表",
         "keys": retrieved, "ms": recall},
        {"stage": "重排", "detail": "保留得分最高的候选条款", "keys": context, "ms": rerank},
        {"stage": "证据选择", "detail": "仅有排课相关条款" if miss else anchor["hierarchyPath"], "keys": context},
        {"stage": "生成回答", "detail": answer, "ms": latency - recall - rerank - verify},
        {"stage": "引用核验", "detail": "引用原文一致，语义须另行核对" if citations else "无回答主张引文",
         "ms": verify},
    ]
    supported = None if rating == "UNJUDGEABLE" else rating == "PASS"
    return {
        "caseId": case["caseId"], "status": "DONE", "answer": answer, "outcome": outcome,
        "claims": claims, "citations": citations, "trace": trace, "errors": [],
        "retrieved": retrieved, "reranked": context, "contextKeys": context,
        "metrics": {"latencyMs": latency, "tokens": tokens, "calls": 0},
        "decision": {"rating": rating, "outcome": outcome, "tags": sample.get("tags", []),
                     "note": sample["note"], "support": [supported] * len(claims)},
    }


def load_cases(dataset: str, chunks: Path | None = None) -> list[dict]:
    """读取并校验当前磁盘版本。传入切片文件时将冻结题的句子锚点绑定到原文。"""
    if dataset == "dev":
        cases = _dev_cases()
    elif dataset == "frozen":
        cases = _frozen_cases(chunks)
    elif dataset == "safety":
        cases = _safety_cases()
    elif dataset == "demo":
        cases = [case for case, _ in _demo_pairs()]
    else:
        raise ValueError("未知评测题集")
    if len({c["caseId"] for c in cases}) != len(cases):
        raise ValueError("题集含重复的用例编号")
    return cases


def offline_results(dataset: str, variant: str = "baseline") -> list[dict]:
    if dataset == "safety" and variant == "baseline":
        return [_safety_result(row) for row in _negatives()]
    if dataset == "demo" and variant in ("baseline", "candidate"):
        return [_demo_result(case, fixture, variant) for case, fixture in _demo_pairs()]
    raise ValueError("此题集或版本没有离线回答")
