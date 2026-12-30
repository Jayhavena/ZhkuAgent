"""只读复核历史评测及合成反例。只输出聚合统计，不输出题面、引文或个人信息。"""
import argparse
from collections import Counter, defaultdict
from hashlib import sha256
import json
from pathlib import Path
import re
import sys
from unittest.mock import patch

ROOT = Path(__file__).resolve().parents[3]
UI = ROOT / "tools/offline-deepseek-batch/review_ui"
EVIDENCE = ROOT / "docs/engineering-ledger/evidence"
sys.path.insert(0, str(UI))
sys.path.insert(0, str(ROOT / "knowledge/scripts"))
import eval_datasets
import eval_flywheel as flywheel
import eval_metrics
import eval_registry as registry
import eval_stats as stats
import export_weekly_bad_cases as feedback


def read(path):
    return json.loads(path.read_text(encoding="utf-8"))


def unique(rows, field):
    result = {r[field]: r for r in rows}
    if len(result) != len(rows):
        raise ValueError(f"重复键 {field}")
    return result


def coverage(chunks):
    reg = read(UI / "dataset-registry.json")
    sets = {d["id"]: registry._load_entries(d)[0] for d in reg["datasets"]}
    keys = {name: {a for r in rows for a in registry._extract_anchors(r)} for name, rows in sets.items()}
    expanded = "experiment_expanded_v2_candidates"
    meta = read(UI / "experiment-expanded-v2-meta.json")["items"]
    checked = set(read(UI / "owner-review-lock-v1.json")["expandedV2SpotCheck"]["spotCheckedCaseIds"])
    if len(checked) != 36 or not checked <= unique(sets[expanded], "caseId").keys():
        raise ValueError("抽检 ID 无法关联")
    base = set().union(*(v for k, v in keys.items() if k != expanded))
    reviewed = base | {a for r in sets[expanded] if r["caseId"] in checked for a in registry._extract_anchors(r)}
    all_keys = base | keys[expanded]
    layers = defaultdict(set)
    for r in meta:
        for key in r["anchorKeys"]:
            layers[key].add(r["layer"])
    result = dict(registryPassed=registry.validate_registry()["passed"], rawKeys=len(all_keys),
                  frozenHashes=sum(bool(d.get("sha256")) for d in reg["datasets"]),
                  metaStatuses=Counter(r["reviewStatus"] for r in meta),
                  sharedLayerKeys=sum(len(v) > 1 for v in layers.values()))
    if chunks:
        rows = [json.loads(s) for s in chunks.read_text(encoding="utf-8").splitlines() if s.strip()]
        docs = {k: r["hierarchyPath"].split(">")[0].strip() for k, r in unique(rows, "chunkId").items()}
        result.update(assetSha256=sha256(chunks.read_bytes()).hexdigest(), corpus=len(docs),
                      documents=len(set(docs.values())))
        for label, group in (("beforeV2", base), ("withSpotCheck", reviewed), ("all", all_keys)):
            counts = Counter(docs[k] for k in group if k in docs)
            result[label] = dict(mappedKeys=sum(counts.values()), documents=len(counts),
                                 singleKeyDocs=sum(n == 1 for n in counts.values()))
        result["unmappedBySet"] = {k: len(v - docs.keys()) for k, v in keys.items()}
        # 仅提示可能的文本别名，不能据此绕过版本、校验和及发布范围验证。
        lookup = defaultdict(set)
        for r in rows:
            lookup[re.sub(r"\s+", "", r["text"])].add(r["chunkId"])
        dev = {a["key"]: a["text"] for r in eval_datasets._dev_cases() for a in r["anchors"]}
        matches = [lookup[re.sub(r"\s+", "", t)] for t in dev.values()]
        aliases = set().union(*(m for m in matches if len(m) == 1))
        result["devTextOnly"] = dict(uniqueMatches=sum(len(m) == 1 for m in matches),
            overlapBySet={name: len(ids & aliases) for name, ids in keys.items()},
            unionKeys=len((all_keys | aliases) & docs.keys()))
    return result


def calibration():
    votes = read(EVIDENCE / "eval-closed-loop-poll-judge-and-stats/cases.json")["cal64_poll_votes_desensitized"]
    labels = unique([json.loads(s) for s in (UI / "calibration-candidates-v1.jsonl").read_text(
        encoding="utf-8").splitlines() if s.strip()], "calId")
    if unique(votes, "calId").keys() != labels.keys() or len(labels) != 64:
        raise ValueError("投票与锁评未完整配对")
    groups = defaultdict(Counter)
    for row in votes:
        gold = labels[row["calId"]]
        panel = [row[k] for k in ("qwen", "kimi", "deepseek")]
        # 复现 ADR-056 此批保守裁决，另计未形成两票共识的样本。
        pred = "PASS" if panel.count("PASS") >= 2 else "FAIL"
        for name in ["all", "pipeline" if gold["source"] == "REAL_PIPELINE_RUN" else "synthetic"]:
            out = groups[name]
            out[gold["expectedDecision"] + "_to_" + pred] += 1
            out["noTwoVotes"] += max(panel.count("PASS"), panel.count("FAIL")) < 2
            out["changedGold"] += row["goldRating"] != gold["expectedDecision"]
    for group in groups.values():
        group["falsePassWilson"] = stats.wilson_ci(group["FAIL_to_PASS"], group["FAIL_to_PASS"] + group["FAIL_to_FAIL"])
    # 冻结集在工作台展示时会拼接学生背景，按同一展示口径比较。
    questions = {registry._norm_text(r["question"]) for r in labels.values() if r["source"] == "REAL_PIPELINE_RUN"}
    dev = {registry._norm_text(r["question"]) for r in eval_datasets._dev_cases()}
    frozen = {registry._norm_text(r["question"]) for r in eval_datasets._frozen_cases(None)}
    groups["questionOverlap"] = dict(distinct=len(questions), dev=len(questions & dev),
                                     frozen=len(questions & frozen), either=len(questions & (dev | frozen)))
    return groups


def p8(rows):
    index = {(r["variant"], r["baseCaseId"], r["pass"]): r for r in rows}
    cases = sorted({r["baseCaseId"] for r in rows})
    if len(cases) != 30 or len(rows) != 360 or len(index) != len(rows):
        raise ValueError("P8 题臂或轮次不完整")
    result = {"judgeOnlyOutcomes": Counter(r["outcome"] for r in rows if r["judgePass"] and not r["gradePass"])}
    for arm in "ABCD":
        runs = {c: [index[arm, c, i]["judgePass"] for i in (1, 2, 3)] for c in cases}
        hist = Counter(map(sum, runs.values()))
        by_arm = [r for r in rows if r["variant"] == arm]
        result[arm] = dict(winsHistogram=[hist[i] for i in range(4)], judgePass=sum(map(sum, runs.values())),
                           supported=sum(r["offlineJudgeVerdict"] == "SUPPORTED" for r in by_arm),
                           doneSupported=sum(r["status"] == "DONE" and r["offlineJudgeVerdict"] == "SUPPORTED"
                                             for r in by_arm),
                           strict=sum(r["gradePass"] for r in by_arm), **stats.pass_hat_k(runs))
    for right, left, field in [("C", "B", "judgePass"), ("D", "C", "judgePass"),
                               ("D", "A", "offlineJudgeVerdict"), ("D", "A", "doneSupported")]:
        def success(arm, c, i):
            row = index[arm, c, i]
            if field == "judgePass":
                return row[field]
            return row["offlineJudgeVerdict"] == "SUPPORTED" and (field != "doneSupported" or row["status"] == "DONE")
        pairs = {c: [success(right, c, i) - success(left, c, i) for i in (1, 2, 3)] for c in cases}
        # 按基题聚簇，保留三个重复观测间的关联。精确符号检验另按题级净胜负计算。
        wins = sum(sum(v) > 0 for v in pairs.values())
        losses = sum(sum(v) < 0 for v in pairs.values())
        flat = [x for values in pairs.values() for x in values]
        boot = stats.paired_cluster_bootstrap(pairs, bootstraps=20000, seed=42)
        result[right + "-" + left + "_" + field] = dict(wins=wins, losses=losses,
            runPairP=stats.mcnemar_exact(flat.count(1), flat.count(-1)),
            signP=stats.mcnemar_exact(wins, losses), diff=boot["meanDiff"], low=boot["ciLow"], high=boot["ciHigh"])
    return result


def weak(rows):
    index = unique(rows, "caseId")
    cases = sorted({cid.rsplit(".", 1)[0] for cid in index})
    if len(rows) != 160 or len(cases) != 40:
        raise ValueError("弱桶题臂不完整")
    result = {}
    for arm in "ABCD":
        runs = [index[c + "." + arm] for c in cases]
        passed = sum(r["semanticVerdict"] == "PASS" for r in runs)
        tokens = sum(r["tokens"] for r in runs)
        result[arm] = dict(semantic=passed, strict=sum(r["verdict"] == "PASS" for r in runs),
            judge=sum(r["judgeRating"] == "PASS" for r in runs), calls=sum(r["calls"] for r in runs),
            tokens=tokens, tokensPerSemanticPass=round(tokens / passed, 1),
            p95NearestRankMs=sorted(r["latencyMs"] for r in runs)[37],
            missingException=sum("MISSING_EXCEPTION" in r["tags"] for r in runs))
    result["D-C"] = Counter((index[c + ".C"]["semanticVerdict"] + "_to_" + index[c + ".D"]["semanticVerdict"])
                            for c in cases)
    result["funnel"] = Counter(r["funnelStep"] or "empty" for r in rows)
    result["errors"] = Counter(e for r in rows for e in r["errors"])
    result["untaggedErrorRows"] = sum(r["status"] == "ERROR" and not r["funnelStep"] for r in rows)
    result["judgeErrors"] = sum(bool(r["judgeError"]) for r in rows)
    return result


def probes(blind, buckets):
    checks = {}
    for key, rows in [("p8", blind), ("weak", buckets)]:
        queue = flywheel.collect_promotion_queue(rows, registry_path=UI / "dataset-registry.json")
        checks[key] = dict(signals=queue["signalHits"], selected=queue["selectedCount"],
                           withPeers=sum(bool(q.get("peerRegressionCaseIds")) for q in queue["queue"]))
    checks["timeoutSignals"] = flywheel._signals_for_row({"status": "ERROR", "errors": ["TIMEOUT"]}, None)
    case = dict(caseId="probe", expectedOutcome="COMPLETE_ANSWER", requiredPoints=["point"])
    row = dict(caseId="probe", status="DONE", answer="example", outcome="PARTIAL_ANSWER_AND_ABSTAIN",
               claims=[dict(text="example", citationIds=["c"])],
               citations=[dict(id="c", valid=True, key="a", quote="example")])
    result = eval_metrics.grade(case, row, {"rating": "PASS"})
    checks["unknownSupport"] = [result["verdict"], result["semanticVerdict"]]
    marker = "test@example.invalid"
    event = dict(traceId="test-0001", taskId="11111111-1111-4111-8111-111111111101",
                 runId="22222222-2222-4222-8222-222222222201", rating="INACCURATE",
                 reason="OTHER", question=marker, createdAt="2026-01-01T00:00:00Z")
    since, until = map(feedback.parse_instant, ["2026-01-01T00:00:00Z", "2026-01-02T00:00:00Z"])
    for label, detailed in [("default", False), ("detailed", True)]:
        records, skipped = feedback.export([event], since, until, include_details=detailed)
        checks[label] = dict(markerJson=marker in json.dumps(records),
                             markerMarkdown=marker in feedback.render_markdown(records, since, until, skipped))
    # 只在内存中替换加载结果，绝不改写冻结题集。
    original = registry._load_entries
    def duplicate(entry):
        rows, errs = original(entry)
        if entry["id"] == "experiment_weak_buckets_v1":
            rows[1]["question"] = rows[0]["question"]
        return rows, errs
    with patch.object(registry, "_load_entries", duplicate):
        checks["sameSetDuplicatePassed"] = registry.validate_registry()["passed"]
    return checks


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--chunks", type=Path)
    args = parser.parse_args()
    blind = read(EVIDENCE / "p8-blind-four-arm-ablation/cases.json")["canonical_360_blind_runs"]
    buckets = read(EVIDENCE / "weak-buckets-live-eval-and-57-doc-expansion/cases.json")["weak_buckets_160_desensitized"]
    print(json.dumps(dict(coverage=coverage(args.chunks), calibration=calibration(), p8=p8(blind),
                          weak=weak(buckets), probes=probes(blind, buckets)), indent=2, sort_keys=True))
