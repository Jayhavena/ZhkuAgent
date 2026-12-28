"""隔离的本机审阅台。只发布冻结材料和持有该份盲表的审阅者自己的草稿。"""
import fcntl
import re
import secrets
from math import ceil
from statistics import median

from eval_adjudicate import _verify_pair_sources, compare, finish, freeze_batch, recover_pair, snapshot
from eval_judge import CONTACT, PRIVATE, validate
from eval_metrics import OUTCOMES, TAGS
from eval_storage import checked, now, read, write


def conflicts(pair, cid):
    # 只标出需要重新判断的位置，不返回两人的选择、理由或身份。
    a, b = (pair[key]["decisions"][cid] for key in ("A", "B"))
    fields = [k for k in ("rating", "outcome", "tags") if a[k] != b[k]]
    for key in ("coverage", "support"):
        fields.extend(f"{key}.{i}" for i, value in enumerate(a[key]) if value != b[key][i])
    return fields or ["rating"]


def timing(rows):
    times = sorted(row["seconds"] for row in rows)
    return dict(count=len(rows), seconds=sum(times), median=median(times),
                p90=times[ceil(len(times) * .9) - 1], idleSeconds=sum(row["idle"] for row in rows))


def validate_row(row, item, complete):
    if not isinstance(row, dict) or set(row) != {"decision", "seconds", "idle"}:
        raise ValueError("提交格式不正确")
    if any(type(row[k]) is not int or not 0 <= row[k] <= 31536000 for k in ("seconds", "idle")):
        raise ValueError("耗时无效")
    dec = row["decision"]
    if not isinstance(dec, dict) or set(dec) != {"support", "coverage", "outcome", "tags", "rating", "note"}:
        raise ValueError("评分格式不正确")
    for key, target in (("support", "claims"), ("coverage", "requiredPoints")):
        values = dec[key]
        if (not isinstance(values, list) or len(values) != len(item[target])
                or any(type(v) is not bool and v not in ("", None) for v in values)):
            raise ValueError("逐项核验格式错误")
    if (dec["rating"] not in ("", "PASS", "FAIL", "UNJUDGEABLE") or dec["outcome"] not in ("", *OUTCOMES)
            or not isinstance(dec["tags"], list) or any(not isinstance(t, str) or t not in TAGS for t in dec["tags"])):
        raise ValueError("无效的结论或风险类别")
    note = dec["note"]
    if not isinstance(note, str) or len(note) > 300 or PRIVATE.search(note) or CONTACT.search(note):
        raise ValueError("备注请控制在 300 字内且勿填身份和联系方式")
    if complete:
        if not row["seconds"] or "" in dec["support"] + dec["coverage"]:
            raise ValueError("请完成所有核验并记录耗时")
        validate(dec, item)
        if dec["rating"] == "PASS" and dec["outcome"] not in item["allowedOutcomes"]:
            raise ValueError("回答方式超出允许范围，不能通过")


class Desk:
    def __init__(self, folder):
        self.folder = folder
        self.freeze = read(folder / "freeze.json")
        checked(folder / "private.json", self.freeze)

    def route(self, path, data):
        if path not in ("/api/eval/desk/open", "/api/eval/desk/save", "/api/eval/desk/submit") or data is None:
            raise KeyError()
        with (self.folder / ".lock").open("a") as guard:
            fcntl.flock(guard, fcntl.LOCK_EX)
            return self._update(path.rsplit("/", 1)[1], data)

    def _update(self, action, data):
        folder = self.folder
        state = checked(folder / "private.json", self.freeze)
        maps = dict(state["maps"])
        pair = recover_pair(folder, state, folder / "return-A.json", folder / "return-B.json")
        if pair and pair["mapping"]:
            maps["C"] = pair["mapping"]

        # 盲号是随机凭证，不接受客户端提供的角色、题号、原文或文件路径。
        tokens = data.get("tokens")
        if not isinstance(tokens, list) or not all(isinstance(t, str) for t in tokens):
            raise PermissionError("请使用盲评文件")
        role = next((r for r, mapping in maps.items() if sorted(mapping) == sorted(tokens)), None)
        if not role:
            raise PermissionError("盲评文件与当前批次不符")
        name = data.get("reviewer")
        if not isinstance(name, str) or not re.fullmatch("[a-z][a-z0-9_-]{2,31}", name):
            raise ValueError("代号使用 3 至 32 位字母、数字、下划线或短横线，以字母开头")
        form_path = folder / f"desk-{role}.json"
        if (folder / "locked.json").exists():
            return dict(submitted=True)
        if pair and role != "C":
            # 已写入一致票后若意外中断，允许原批次恢复汇总。
            if not pair["mapping"]:
                finish(folder, None)
            return dict(submitted=True)
        for other in maps:
            peer = folder / f"desk-{other}.json"
            if other != role and peer.exists() and read(peer)["reviewer"] == name:
                raise ValueError("请使用独立审阅者代号")
        if pair and name in (pair["A"]["reviewer"], pair["B"]["reviewer"]):
            raise ValueError("仲裁者须独立于初审者")
        doc = read(form_path) if form_path.exists() else dict(
            freeze=self.freeze, reviewer=name, version=0, rows={}, current=0, submitted=False)
        if doc["freeze"] != self.freeze or doc["reviewer"] != name:
            raise PermissionError("请使用首次保存时的代号和盲评文件")
        mapping = maps[role]
        items = state["evidence"]
        if not doc["submitted"]:
            if action == "open":
                return dict(version=doc["version"], current=doc["current"], tags=TAGS, arbitration=role == "C",
                            rows=[dict(evidence=items[cid], draft=doc["rows"].get(token),
                                       focus=conflicts(pair, cid) if pair else []) for token, cid in mapping.items()])
            if data.get("version") != doc["version"]:
                raise ValueError("草稿已在其他页面更新，请重新进入")
            if action == "save":
                index = data["index"]
                if type(index) is not int or not 0 <= index < len(mapping):
                    raise ValueError("题序无效")
                token = list(mapping)[index]
                row = data["row"]
                validate_row(row, items[mapping[token]], False)
                doc["rows"][token] = row
                doc["version"] += 1
                doc["current"] = index
                write(form_path, doc)
                return dict(version=doc["version"])
            rows = []
            for i, (token, cid) in enumerate(mapping.items(), 1):
                row = doc["rows"].get(token)
                try:
                    validate_row(row, items[cid], True)
                except ValueError as exc:
                    raise ValueError(f"第 {i} 题 · {exc}") from None
                rows.append(dict(token=token, evidence=items[cid], **row))
            if role == "C":
                # 仲裁锁定前须核对原始独立 A/B 回收表，缺失或不一致时拒绝锁定。
                _verify_pair_sources(pair, state, folder / "return-A.json", folder / "return-B.json")
            doc.update(submitted=True, submittedAt=now(), timing=timing(rows))
            write(folder / f"return-{role}.json", dict(reviewer=name, rows=rows))
            write(form_path, doc)
        # 持久化后再汇合。若进程中断，下次打开已提交表可继续未完成的汇合。
        if role == "C":
            _verify_pair_sources(pair, state, folder / "return-A.json", folder / "return-B.json")
            finish(folder, folder / "return-C.json")
        elif all((folder / f"desk-{r}.json").exists() and read(folder / f"desk-{r}.json")["submitted"]
                 for r in ("A", "B")):
            compare(folder, folder / "return-A.json", folder / "return-B.json")
        return dict(submitted=True, timing=doc["timing"])


def manage(runs, job, data):
    """管理端仅从服务端快照建批，随机抽查与定向排查保留独立分母。"""
    root = runs.root / "blind" / job["id"]
    if data is not None:
        runs.idle()
        state = snapshot(runs, job["id"])
        if data.get("judgeId") != state["judgeId"]:
            raise ValueError("裁判档案已更新，请刷新运行")
        policy = data.get("policy")
        keys = list(state["machine"])
        if policy == "risk":
            keys = [k for k, item in state["machine"].items()
                    if item["suggestion"] != "PASS" or item.get("effectiveTags")
                    or item["panel"]["disagreement"] or item["panel"]["errors"]]
            if not keys:
                raise ValueError("未命中风险或分歧，可独立随机抽检")
        elif policy == "random":
            size = data.get("size")
            if type(size) is not int or not 1 <= size <= len(keys):
                raise ValueError("请核对抽样数量")
            keys = secrets.SystemRandom().sample(keys, size)
        elif policy != "all":
            raise ValueError("请选择复核范围")
        state.update(policy=policy, population=len(state["machine"]))
        for key in ("machine", "evidence"):
            state[key] = {k: state[key][k] for k in keys}
        if not re.fullmatch("[a-f0-9]{24}", state["judgeId"]):
            raise ValueError("裁判编号无效")
        folder = root / (state["judgeId"] + "-" + policy)
        if folder.exists():
            raise ValueError("该轮同策略批次已冻结，不能覆盖或重新抽样")
        freeze_batch(folder, state)
    result = []
    for marker in sorted(root.glob("*/freeze.json")):
        folder = marker.parent
        state = checked(folder / "private.json", read(marker))
        info = dict(policy=state["policy"], population=state["population"], count=len(state["evidence"]),
                    folder=str(folder.relative_to(runs.root)), judgeId=state["judgeId"], timing={})
        for role in "ABC":
            path = folder / f"desk-{role}.json"
            if path.exists():
                doc = read(path)
                if doc["submitted"]:
                    info["timing"][role] = doc["timing"]
        info["arbitration"] = (folder / "C.json").exists()
        if (folder / "locked.json").exists():
            lock = read(folder / "locked.json")
            report = checked(folder / "analysis.json", lock["analysis"])
            stats = report["calibration"]["postVeto"]
            candidates = read(folder / "negative-candidates.json")
            failures = {cid: d for cid, d in lock["gold"].items() if d["rating"] == "FAIL"}
            if (len(candidates) != len(failures) or {r["caseId"]: r["decision"] for r in candidates} != failures
                    or any(r["evidence"] != state["evidence"][r["caseId"]] for r in candidates)):
                raise ValueError("错题候选与锁评档案不符")
            info["summary"] = dict(agreement=report["humanAgreement"], disputes=report["disputes"],
                                   unknown=report["humanUnknown"], failures=list(failures),
                                   seconds=report["reviewSeconds"], falsePass=stats["falsePassInterval"],
                                   falseFail=stats["falseFailInterval"])
        result.append(info)
    return dict(batches=result)
