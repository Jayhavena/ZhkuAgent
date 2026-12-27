"""从本机待审包核对来源、行数、盲化和原票分歧，仅输出不含正文的证据。"""
import json
from pathlib import Path
import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[4] / "tools/offline-deepseek-batch/review_ui"))
from eval_storage import checked, digest, read


def audit(folder):
    state = checked(folder / "private.json", read(folder / "freeze.json"))
    items = state["evidence"]
    a, b = state["maps"].values()
    if set(a) & set(b):
        raise ValueError("两侧盲号有交集")
    for role, mapping in state["maps"].items():
        form = read(folder / (role + ".json"))
        if set(form) != {"reviewer", "outcomes", "riskTags", "instructions", "rows"} or form["reviewer"]:
            raise ValueError("只核对初始空表")
        if len(form["rows"]) != len(items) or {r["token"] for r in form["rows"]} != set(mapping):
            raise ValueError("盲号不全")
        seen = set()
        for row in form["rows"]:
            cid = mapping[row["token"]]
            seen.add(cid)
            if (set(row) != {"token", "evidence", "decision", "seconds"} or row["decision"]["rating"]
                    or digest(row["evidence"]) != digest(items[cid])):
                raise ValueError("表单发生变化")
        if seen != set(items):
            raise ValueError("盲评样本缺失")
    result = {}
    for cid, item in items.items():
        if set(item) != {"answer", "claims", "citations", "question", "allowedOutcomes", "requiredPoints",
                         "forbiddenTraps", "reference"}:
            raise ValueError("出现非白名单字段")
        record = dict(claims=len(item["claims"]), citations=len(item["citations"]),
                      revisionsPresent=sum(bool(c.get("revision")) for c in item["citations"]),
                      requiredPoints=len(item["requiredPoints"]), status="PENDING")
        if state["machine"]:
            votes = state["machine"][cid]["panel"]["votes"]
            record["votes"] = [{k: v[k] for k in ("family", "rating", "support", "coverage", "tags")} for v in votes]
            record["disputedPoints"] = [i + 1 for i in range(len(item["requiredPoints"]))
                                        if len({v["coverage"][i] for v in votes if not v["error"]}) > 1]
        result[cid] = record
    return dict(source=state["source"], cases=result, excluded=state.get("excluded", {}))


if __name__ == "__main__":
    print(json.dumps({name: audit(Path(sys.argv[1]) / name) for name in ("workbench", "historical")}, indent=2))
