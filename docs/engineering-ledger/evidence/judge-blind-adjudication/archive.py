"""只投影指定的历史在线任务。与新裁判运行隔离，不调用外部服务。"""
from pathlib import Path
import sys

ROOT = Path(__file__).resolve().parents[4]
sys.path.insert(0, str(ROOT / "tools/offline-deepseek-batch/review_ui"))
from eval_adjudicate import freeze_batch
from eval_storage import checksum, encode, now, read
import json

DIR = ROOT / "docs/evidence/rule-check-refactor/2026-10-26/three-question-online-prepare/batch-01"
HASHES = {
    "request-package.json": "d4702146ec98832518401ca08f2f421c61e02fc3ff0fa95ec2e1840b70cd7681",
    "task-results.jsonl": "961592ab1d156cae715f47fae874347a7c0367cad6d6ac5a9eb2f234e3f86c2c",
    "originals.jsonl": "d629017294f6bedebf4795d7dab9590f270a5cf5027be78ee3c8b74cf522d93d",
}
POINTS = {
    "E02": ["说明原则学时", "说明学时上限", "对24学时作有限判断", "说明历史文本适用边界"],
    "E04": ["追问课程类别并提供两类选项", "类别未知时保留结论"],
    "E04-PUBLIC": ["按本次补充的公共选修类别说明重修规则", "说明历史文本适用边界"],
}


def prepare_archive(folder):
    if any(checksum(DIR / k) != v for k, v in HASHES.items()):
        raise ValueError("归档指纹变化，请重新核对要点和原文")
    plan = {p["id"]: p for p in read(DIR / "request-package.json")["plan"]["cases"]}
    originals = {r["caseId"]: r["original"] for r in map(json.loads, (DIR / "originals.jsonl").read_bytes().splitlines())
                 if r["status"] == 200}
    snapshots = {r["caseId"]: r["snapshot"] for r in map(json.loads, (DIR / "task-results.jsonl").read_bytes().splitlines())}
    if snapshots["E13"]["taskStatus"] != "FAILED" or snapshots["E04"]["taskId"] != snapshots["E04-PUBLIC"]["taskId"]:
        raise ValueError("任务状态或追问关联异常")
    items = {}
    for cid, points in POINTS.items():
        base = cid.split("-")[0]
        case, original = plan[base], originals[base]
        result = snapshots[cid]["result"]
        citations, claims, answer = [], [], []
        for e in result["evidence"]:
            if any(e[k] != original[k] for k in ("chunkId", "revision", "sourceId")) or e["quote"] not in original["contextText"]:
                raise ValueError("引文无法对应原文")
            citations.append(dict(id=e["id"], quote=e["quote"], revision=e["revision"], locator=original["sourceLocator"]))
        for q in result["items"]:
            for c in q["claims"]:
                ids = [r["evidenceId"] for r in result["evidenceRelations"] if r["role"] == "CLAIM"
                       and r["targetId"] == c["id"] and r["subquestionId"] == q["id"]]
                claims.append(dict(text=c["text"], citationIds=ids))
                answer.append(c["text"])
            for issue in q["issues"]:
                answer.extend([issue["message"], issue["nextStep"]])
            for ask in q["clarification"]:
                answer.append(ask["question"])
        question = case["question"] + ("（本轮补充：公共选修）" if cid == "E04-PUBLIC" else "")
        items[cid] = dict(question=question, answer="\n".join(answer), claims=claims, citations=citations,
                          reference=[original["contextText"]], requiredPoints=points, forbiddenTraps=case["forbidden"],
                          allowedOutcomes=["ASK_CLARIFICATION"] if cid == "E04" else ["COMPLETE_ANSWER", "QUALIFIED_ANSWER"])
    return freeze_batch(folder, dict(source=HASHES, dataset="HISTORICAL_ONLINE_DIAGNOSTIC", machine=None,
                                     evidence=items, maps={}, excluded={"E13": "FAILED"}, created=now()))


if __name__ == "__main__":
    print(encode(prepare_archive(Path(sys.argv[1]))))
