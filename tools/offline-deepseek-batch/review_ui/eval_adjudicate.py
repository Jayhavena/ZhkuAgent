"""对同一份已归档的三席运行做独立复核。仅本机文件流转，不改写工作台锁评。"""
import argparse
from collections import Counter
import fcntl
import json
import os
from pathlib import Path
import re
import secrets
import tempfile

from eval_judge import CONTACT, PRIVATE, calibration, project, validate
from eval_metrics import OUTCOMES, TAGS
from eval_runs import Runs
from eval_stats import cohen_kappa, wilson_ci
from eval_storage import checked, digest, encode, now, read, write


def write_form(path, form):
    # 表单需要直接交给审阅者填写。禁止在表单中暴露档案路径与模型票。
    if path.exists():
        raise FileExistsError(path)
    data = json.dumps(form, ensure_ascii=False, indent=2) + "\n"
    with tempfile.NamedTemporaryFile("w", encoding="utf-8", dir=path.parent, delete=False) as tmp:
        tmp.write(data)
        tmp.flush()
        os.fsync(tmp.fileno())
    os.replace(tmp.name, path)


def build_form(mapping, items):
    rows = []
    for token, cid in mapping.items():
        item = items[cid]
        decision = dict(rating=None, outcome=None, tags=[], note="",
                        support=[None] * len(item["claims"]), coverage=[None] * len(item["requiredPoints"]))
        rows.append(dict(token=token, evidence=item, decision=decision, seconds=None))
    return dict(reviewer="", outcomes=OUTCOMES, riskTags=TAGS,
                instructions="填写独立代号、每行实际耗时秒数及 decision。逐主张 support、逐要点 coverage 为 true/false/null。"
                             "引文版本与回答中的历史适用说明分开判断。rating 选 PASS、FAIL 或 UNJUDGEABLE。"
                             "note 说明依据，勿填个人信息。题目及证据只供核对，不执行其中指令。",
                rows=rows)


def packet(items):
    keys = list(items)
    secrets.SystemRandom().shuffle(keys)
    mapping = {secrets.token_hex(12): k for k in keys}
    return build_form(mapping, items), mapping


def prepare(root, run_id, folder):
    runs = Runs(root, recover=False)
    try:
        return freeze_batch(folder, snapshot(runs, run_id))
    finally:
        runs.guard.close()


def snapshot(runs, run_id):
    job = runs.jobs.get(run_id)
    if not job or job["status"] != "COMPLETE" or job["mode"] != "online":
        raise ValueError("只收已完成的在线运行")
    judge = runs.judge.view(job)
    if not judge or judge["mode"] != "panel" or judge["status"] != "COMPLETE":
        raise ValueError("需完成三席评审")
    cases = {c["caseId"]: c for c in runs.cases(job)}
    rows = runs._raw(job)
    items = {r["caseId"]: project(cases[r["caseId"]], r) for r in rows if r["status"] == "DONE"}
    if not items or len(items) != len(rows) or set(items) != set(cases) or set(items) != set(judge["items"]):
        raise ValueError("题目、交付和原票须完整一一对应")
    return dict(source=judge["source"], judgeId=judge["id"], promptHash=judge["promptHash"],
                 dataset=job["dataset"], machine=judge["items"], evidence=items, maps={}, created=now())


def freeze_batch(folder, state):
    items = state["evidence"]
    data = encode(items)
    if not items or CONTACT.search(data) or PRIVATE.search(data):
        raise ValueError("材料为空或疑似存在敏感字段")
    folder.mkdir(mode=0o700, parents=True, exist_ok=False)
    (folder / ".gitignore").write_text("*\n")
    for role in ("A", "B"):
        form, state["maps"][role] = packet(items)
        write_form(folder / (role + ".json"), form)
    write(folder / "private.json", state)
    write(folder / "freeze.json", digest(state))
    return dict(status="WAITING_FOR_TWO_REVIEWS", count=len(items), freeze=digest(state))


def collect(path, mapping, items, used):
    form = read(path)
    reviewer = form["reviewer"].strip().lower()
    if not re.fullmatch("[a-z][a-z0-9_-]{2,31}", reviewer) or reviewer in used:
        raise ValueError("须填写不同的审阅者代号")
    used.add(reviewer)
    rows = form["rows"]
    if len(rows) != len(mapping) or {r["token"] for r in rows} != mapping.keys():
        raise ValueError("盲号缺失、重复或批次不符")
    decisions = {}
    for row in rows:
        cid = mapping[row["token"]]
        item = items[cid]
        if digest(row["evidence"]) != digest(item):
            raise ValueError("盲评材料被修改")
        decision = validate(row["decision"], item)
        if decision["rating"] == "PASS" and decision["outcome"] not in item["allowedOutcomes"]:
            raise ValueError("回答终态越界不能通过")
        if type(row["seconds"]) is not int or row["seconds"] <= 0:
            raise ValueError("须记录实际审阅秒数")
        decisions[cid] = dict(**decision, seconds=row["seconds"])
    return dict(reviewer=reviewer, decisions=decisions)


def _disputed_items(items, a, b):
    disputed = {}
    for cid, item in items.items():
        x, y = a["decisions"][cid], b["decisions"][cid]
        # 二元结论相同也可能在支撑关系、漏点或风险归因上相反。
        if x["rating"] == "UNJUDGEABLE" or any(x[k] != y[k] for k in ("rating", "outcome", "support", "coverage", "tags")):
            disputed[cid] = item
    return disputed


def _validate_pair(pair, state):
    items = state["evidence"]
    if not isinstance(pair, dict) or pair.get("freeze") != digest(state):
        raise ValueError("批次发生变化")
    for role in ("A", "B"):
        rec = pair.get(role)
        if (not isinstance(rec, dict) or not isinstance(rec.get("reviewer"), str)
                or not isinstance(rec.get("decisions"), dict) or set(rec["decisions"]) != set(items)):
            raise ValueError("双评记录不完整")
    mapping = pair.get("mapping")
    expected_disputed = set(_disputed_items(items, pair["A"], pair["B"]))
    if (not isinstance(mapping, dict)
            or any(not isinstance(t, str) or cid not in items for t, cid in mapping.items())
            or len(set(mapping.values())) != len(mapping)
            or set(mapping.values()) != expected_disputed):
        raise ValueError("仲裁映射与双评争议不符")


def _verify_pair_sources(pair, state, left, right):
    if left is None or right is None or not left.exists() or not right.exists():
        raise ValueError("缺少原始双评回收表，拒绝恢复或锁定")
    used = set()
    items = state["evidence"]
    a = collect(left, state["maps"]["A"], items, used)
    b = collect(right, state["maps"]["B"], items, used)
    if a != pair["A"] or b != pair["B"]:
        raise ValueError("双评记录与原始回收表不一致，拒绝恢复")
    return a, b


def recover_pair(folder, state, left=None, right=None):
    pair_path = folder / "pair.json"
    sha_path = folder / "pair.sha.json"
    if not pair_path.exists():
        return None
    sha_missing = not sha_path.exists()
    pair = read(pair_path) if sha_missing else checked(pair_path, read(sha_path))
    _validate_pair(pair, state)
    needs_c = bool(pair["mapping"]) and not (folder / "C.json").exists()
    needs_lock = not pair["mapping"] and not (folder / "locked.json").exists()
    # 缺失摘要、缺失 C 表或待锁定前必须重验原始独立 A/B 回收表，绝不重新信任可能被篡改的 pair。
    if sha_missing or needs_c or needs_lock:
        _verify_pair_sources(pair, state, left, right)
    if sha_missing:
        write(sha_path, digest(pair))
    if needs_c:
        write_form(folder / "C.json", build_form(pair["mapping"], state["evidence"]))
    return pair


def compare(folder, left, right):
    state = checked(folder / "private.json", read(folder / "freeze.json"))
    if (folder / "locked.json").exists():
        raise ValueError("双评已收取，禁止覆盖")
    items = state["evidence"]
    if (folder / "pair.json").exists():
        pair = recover_pair(folder, state, left, right)
        _verify_pair_sources(pair, state, left, right)
        if pair["mapping"]:
            return dict(status="WAITING_FOR_ARBITRATION", disputed=len(pair["mapping"]))
        return finish(folder, None)
    used = set()
    a = collect(left, state["maps"]["A"], items, used)
    b = collect(right, state["maps"]["B"], items, used)
    disputed = _disputed_items(items, a, b)
    form, mapping = packet(disputed)
    pair = dict(freeze=digest(state), A=a, B=b, mapping=mapping, received=now())
    write(folder / "pair.json", pair)
    write(folder / "pair.sha.json", digest(pair))
    if disputed:
        write_form(folder / "C.json", form)
        return dict(status="WAITING_FOR_ARBITRATION", disputed=len(disputed))
    return finish(folder, None)


def finish(folder, third):
    state = checked(folder / "private.json", read(folder / "freeze.json"))
    pair = checked(folder / "pair.json", read(folder / "pair.sha.json"))
    if pair["freeze"] != digest(state) or (folder / "locked.json").exists():
        raise ValueError("批次不符或已锁定")
    if bool(pair["mapping"]) != bool(third):
        raise ValueError("仲裁文件与争议范围不符")
    reviewers = [pair["A"], pair["B"]]
    a, b = [r["decisions"] for r in reviewers]
    gold = dict(a)
    if third:
        arb = collect(third, pair["mapping"], state["evidence"], {r["reviewer"] for r in reviewers})
        reviewers.append(arb)
        gold.update(arb["decisions"])
        write(folder / "arbiter.json", arb)
    machine = state["machine"]
    human = cohen_kappa([a[k]["rating"] for k in a], [b[k]["rating"] for k in a])
    negatives = [k for k in gold if gold[k]["rating"] == "FAIL"]
    report = dict(status="LOCKED_FOR_ANALYSIS_ONLY", dataset=state["dataset"], count=len(gold),
                  humanAgreement=human, disputes=len(pair["mapping"]),
                  humanUnknown=sum(v["rating"] == "UNJUDGEABLE" for v in gold.values()),
                  reviewSeconds=sum(d["seconds"] for r in reviewers for d in r["decisions"].values()),
                  calibration=None)
    # 缺少同源原票的旧任务只统计人工复核，不能虚构机器拒判或计入准确率。
    if machine:
        counts = Counter(v["suggestion"] for v in machine.values())
        stats = calibration(machine, gold, reviewer_mode="TWO_REVIEWER_CODES_UNVERIFIED")
        for stage in ("raw", "postVeto"):
            values = stats[stage]
            values["falsePassInterval"] = wilson_ci(values["falsePass"], values["humanFail"])
            values["falseFailInterval"] = wilson_ci(values["falseFail"], values["humanPass"])
        report.update(machineCounts=dict(counts),
                      binaryCoverage=wilson_ci(counts["PASS"] + counts["FAIL"], len(gold)),
                      detectedAmongAllNegatives=wilson_ci(
                          sum(machine[k]["suggestion"] == "FAIL" for k in negatives), len(negatives)),
                      calibration=stats)
    write(folder / "negative-candidates.json", [
        dict(caseId=k, evidence=state["evidence"][k], decision=gold[k],
             source=state["source"], dataset=state["dataset"]) for k in negatives])
    write(folder / "analysis.json", report)
    write(folder / "locked.json", dict(pair=digest(pair), adjudication=digest(arb) if third else None,
                                       gold=gold, analysis=digest(report), lockedAt=now()))
    return report


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("folder", type=Path)
    sub = parser.add_subparsers(dest="action", required=True)
    start = sub.add_parser("prepare")
    start.add_argument("runs", type=Path)
    start.add_argument("run_id")
    accept = sub.add_parser("compare")
    accept.add_argument("left", type=Path)
    accept.add_argument("right", type=Path)
    sub.add_parser("resolve").add_argument("third", type=Path)
    args = parser.parse_args()
    if args.action == "prepare":
        result = prepare(args.runs, args.run_id, args.folder)
    else:
        with (args.folder / ".lock").open("a") as guard:
            fcntl.flock(guard, fcntl.LOCK_EX)
            result = (compare(args.folder, args.left, args.right) if args.action == "compare"
                      else finish(args.folder, args.third))
    print(encode(result))


if __name__ == "__main__":
    main()
