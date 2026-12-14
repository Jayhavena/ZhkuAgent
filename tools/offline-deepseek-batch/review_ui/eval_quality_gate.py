"""两种证据分别裁决。CI 读取本次 JVM 输出，受控发布读取一对已锁定的工作台运行。"""
import argparse
from pathlib import Path

from eval_metrics import compare, grade
from eval_storage import digest, encode, write
from eval_imports import load_json


def policy():
    data = load_json(Path(__file__).with_name("quality-baseline.json").read_bytes())
    threshold = data["minimumPassPercent"]
    fixture = data["fixture"]
    if (data["version"] != 1 or type(threshold) is not int or not 1 <= threshold <= 100
            or set(fixture["cases"]) != {"BASE","MEMORY","SKILL","OVERRIDE"}
            or any(type(fixture[k]) is not int or fixture[k] <= 0 for k in ("maxCalls","maxTokens"))):
        raise ValueError("门禁配置错误")
    return data


def fixture_gate(rows):
    rules = policy()
    spec = rules["fixture"]
    expected = spec["cases"]
    ids = [r["caseId"] for r in rows]
    if len(ids) != len(expected) or set(ids) != set(expected):
        raise ValueError("题集不全或重复")
    failures = {}
    for r in rows:
        key = r["caseId"]
        anchor = spec["anchor"]
        case = dict(caseId=key, topic="离线查证", anchors=[dict(key=anchor)], expectedOutcome="COMPLETE_ANSWER")
        # 复用生产评分器的确定性否决条件，不从结果文件载入人工判定。
        graded = grade(case, r, {})
        reasons = []
        if (graded["verdict"] != "PENDING" or r["outcome"] != "ANSWER" or r["errors"]
                or r["answer"] != spec["answer"]):
            reasons.append("ANSWER")
        if (len(r["claims"]) != 1 or r["claims"][0]["text"] != spec["answer"]
                or len(r["citations"]) != 1 or r["citations"][0]["quote"] != spec["quote"]
                or graded["diagnostics"].get("citationRecall") != 1):
            reasons.append("EVIDENCE")
        if any(anchor not in r[field][:5] for field in ("retrieved","reranked","contextKeys")):
            reasons.append("RETRIEVAL")
        if (any(r[k] != v for k,v in expected[key].items()) or r["skillApplied"] is not bool(expected[key]["skill"])):
            reasons.append("ROUTING")
        for name, cap in (("calls","maxCalls"),("tokens","maxTokens")):
            value = r["metrics"][name]
            if type(value) is not int or not 0 < value <= spec[cap]:
                reasons.append(cap)
        if reasons:
            failures[key] = reasons
    return dict(scope="OFFLINE_FIXTURE", passed=not failures, total=len(rows), passedCases=len(rows)-len(failures),
                failures=failures, policyHash=digest(rules), onlineCalls=0)


def release_gate(left, right, locked, trusted):
    rules = policy()
    comparison = compare(left,right)
    denied = []
    if not trusted:
        denied.append("仅工作台在线执行记录可用于发布")
    if not locked:
        denied.append("等待锁定双侧盲评")
    if (not right or comparison["excluded"]
            or any(r["status"] != "DONE" or r.get("decision", {}).get("rating") not in ("PASS","FAIL")
                   for r in left + right)):
        denied.append("缺少完整的逐题二元判定")
    if comparison["regressed"]:
        denied.append("存在基线通过、新版失败的题目")
    if any(r.get("tags") for r in right):
        denied.append("新版触发零容忍风险")
    passed = sum(r["verdict"] == "PASS" for r in right)
    if passed * 100 < len(right) * rules["minimumPassPercent"]:
        denied.append("新版全题通过率低于门槛")
    return dict(scope="LOCKED_PAIR", passed=not denied, reasons=denied, total=len(right), passedCases=passed,
                regressed=comparison["regressed"], excluded=comparison["excluded"],
                minimumPassPercent=rules["minimumPassPercent"], policyHash=digest(rules))


def locked_pair(root, before, after):
    from eval_runs import Runs
    if not root.is_dir():
        raise ValueError("找不到评测目录")
    runs = Runs(root, recover=False)
    try:
        if runs.reviews.active():
            raise ValueError("存在未结束的盲评")
        return runs.pair(before, after)["gate"]
    finally:
        runs.guard.close()


def main(argv=None):
    parser = argparse.ArgumentParser()
    sources = parser.add_mutually_exclusive_group(required=True)
    sources.add_argument("--input", type=Path)
    sources.add_argument("--runs", type=Path)
    parser.add_argument("--before")
    parser.add_argument("--after")
    parser.add_argument("--summary", required=True, type=Path)
    args = parser.parse_args(argv)
    try:
        if args.input and not (args.before or args.after):
            result = fixture_gate([load_json(line) for line in args.input.read_bytes().splitlines() if line.strip()])
        elif args.runs and args.before and args.after:
            result = locked_pair(args.runs, args.before, args.after)
        else:
            raise ValueError("参数不匹配")
    except (OSError, ValueError, KeyError, TypeError, IndexError, AttributeError, RecursionError, RuntimeError, OverflowError):
        # 公开工件只包含固定原因与计数，禁止回显不受信输入、题面和路径。
        result = dict(passed=False, error="INVALID_OR_INCOMPATIBLE_EVIDENCE")
    write(args.summary,result)
    print(encode(result))
    return 0 if result["passed"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
