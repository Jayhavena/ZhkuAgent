"""只重放已存的评分票与遥测，不推测归档缺失的支撑判定、标签或终态。"""
from collections import Counter
from hashlib import sha256
import json
from pathlib import Path
import sys

HERE = Path(__file__).resolve().parent
ROOT = HERE.parents[3]
UI = ROOT / "tools/offline-deepseek-batch/review_ui"
sys.path.insert(0, str(UI))
from eval_judge import panel_verdict
from eval_flywheel import load_rows, collect_promotion_queue


def replay():
    gold_path = UI / "calibration-candidates-v1.jsonl"
    labels = {r["calId"]: r for r in map(json.loads, gold_path.read_text(encoding="utf-8").splitlines())}
    votes_path = HERE.parent / "eval-closed-loop-poll-judge-and-stats/cases.json"
    votes = json.loads(votes_path.read_text(encoding="utf-8"))["cal64_poll_votes_desensitized"]
    if len(votes) != 64 or {v["calId"] for v in votes} != labels.keys() or len(labels) != 64:
        raise ValueError("锁评与原票未完整对应")
    changes = []
    counts = Counter()
    for row in votes:
        cid = row["calId"]
        panel = [dict(rating=row[k], error=row[k+"Error"]) for k in ("qwen", "kimi", "deepseek")]
        before = "PASS" if sum(v["rating"] == "PASS" for v in panel) >= 2 else "FAIL"
        after, reason = panel_verdict(panel)
        gold = labels[cid]["expectedDecision"]
        counts[(gold, before, after)] += 1
        if before != after or after != gold:
            changes.append(dict(caseId=cid, source=labels[cid]["source"], gold=gold,
                                before=before, after=after, reason=reason,
                                votes=[v["rating"] if not v["error"] else "ERROR" for v in panel]))
    files = [gold_path, votes_path]
    batches = {}
    for name in ("p8-blind-four-arm-ablation", "weak-buckets-live-eval-and-57-doc-expansion"):
        path = HERE.parent / name / "cases.json"
        files.append(path)
        rows = load_rows(path)
        queue = collect_promotion_queue(rows, registry_path=UI / "dataset-registry.json")
        peers = sum(bool(q.get("peerRegressionCaseIds")) for q in queue.pop("queue"))
        support = [r for r in rows if r.get("offlineJudgeVerdict") == "SUPPORTED"]
        delivery = dict(supported=len(support), doneSupported=sum(r["status"] == "DONE" for r in support),
                        errorSupported=[(r["caseId"], r["pass"]) for r in support if r["status"] != "DONE"]) if support else None
        batches[name] = dict(queue=queue, withPeers=peers, delivery=delivery)
    return dict(inputs={str(p.relative_to(ROOT)): sha256(p.read_bytes()).hexdigest() for p in files},
                transitions=[dict(gold=g, before=b, after=a, n=n) for (g,b,a),n in sorted(counts.items())],
                changesAndResidualErrors=changes, batches=batches)


if __name__ == "__main__":
    print(json.dumps(replay(), ensure_ascii=False, indent=2))
