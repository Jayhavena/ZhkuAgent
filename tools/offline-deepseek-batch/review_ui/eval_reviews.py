"""两次历史运行的独立盲评。映射和参考答案留在服务端。"""
import secrets

from eval_metrics import OUTCOMES, TAGS
from eval_storage import checked, digest, now, read, write


def _reference(case):
    excerpts = []
    if case["caseId"].startswith("feedback-"):
        excerpts.extend("核验要点 · " + point for point in case["requiredPoints"])
    for anchor in case["anchors"]:
        if anchor.get("sentences") and anchor.get("sentenceIndices"):
            excerpts.extend(anchor["sentences"][idx] for idx in anchor["sentenceIndices"])
        elif anchor.get("text"):
            excerpts.append(anchor["text"])
    return list(dict.fromkeys(excerpts))


def _question(case):
    # 评审两侧看到相同的用户背景，不能暴露具体哪侧启用了记忆、工具或规划。
    data = case.get("scenario", {})
    fields = [data.get(k) for k in ("cohort", "educationLevel") if data.get(k)]
    if data.get("previousQuestion"):
        fields.append("上题「" + data["previousQuestion"] + "」")
    return ("模拟背景　" + " · ".join(fields) + "。本题　" if fields else "") + case["question"]


def _public(row):
    citations = []
    for proof in row["citations"]:
        citation = {k: proof.get(k) for k in ("id", "quote", "locator")}
        # 仅保留本次证据实际携带的版本，历史快照不从题面或参考答案补值。
        if isinstance(proof.get("revision"), str) and proof["revision"] and proof.get("valid") is not False:
            citation["revision"] = proof["revision"]
        citations.append(citation)
    return {
        "answer": row["answer"],
        "claims": [{"text": c["text"], "citationIds": c.get("citationIds", [])} for c in row["claims"]],
        "citations": citations,
    }


def _decision(raw, side):
    if not isinstance(raw, dict):
        raise ValueError("请完成双侧盲评")
    rating, outcome = raw.get("rating"), raw.get("outcome")
    note, tags, support = raw.get("note", ""), raw.get("tags"), raw.get("support")
    if rating not in ("PASS", "FAIL", "UNJUDGEABLE") or outcome not in OUTCOMES:
        raise ValueError("请选择终态和整题判定")
    if not isinstance(tags, list) or any(not isinstance(tag, str) or tag not in TAGS for tag in tags):
        raise ValueError("未知风险标签")
    if not isinstance(note, str) or len(note) > 300:
        raise ValueError("备注最多 300 字")
    if (not isinstance(support, list) or len(support) != len(side["claims"])
            or any(v is not None and type(v) is not bool for v in support)):
        raise ValueError("请逐条核对主张")
    if (tags and rating != "FAIL") or (rating == "PASS" and not all(support)):
        raise ValueError("零容忍项必须判失败，未获支持的主张不能通过")
    return dict(rating=rating, outcome=outcome, tags=sorted(set(tags)), note=note.strip(), support=support)


class Reviews:
    def __init__(self, root):
        self.directory = root / "reviews"
        self.current = self.directory / "active.json"

    def _state(self, body=None):
        if not self.current.exists():
            raise ValueError("当前没有盲评")
        pointer = read(self.current)
        folder = self.directory / pointer["id"]
        if body is not None and body.get("id") != pointer["id"]:
            raise ValueError("盲评批次已变化，请刷新")
        bundle = checked(folder / "bundle.json", pointer["sha"])
        scores = read(folder / "scores.json")
        return folder, bundle, scores

    def active(self):
        if not self.current.exists():
            return None
        folder, bundle, scores = self._state()
        return dict(id=folder.name, total=len(bundle["items"]), done=len(scores), locked=False)

    def start(self, before, after, cases, left, right):
        if self.current.exists() or self.locked(before, after):
            raise ValueError("已存在进行中或已锁定的盲评")
        items = []
        sides = [{r["caseId"]: r for r in rows} for rows in (left, right)]
        for case in cases:
            key = case["caseId"]
            flip = secrets.randbelow(2)
            items.append(dict(id=secrets.token_hex(12), caseId=key, flip=flip,
                              question=_question(case), reference=_reference(case),
                              sides=[_public(sides[flip][key]), _public(sides[1-flip][key])]))
        secrets.SystemRandom().shuffle(items)
        folder = self.directory / secrets.token_hex(12)
        bundle = dict(before=before, after=after, items=items, createdAt=now())
        write(folder / "bundle.json", bundle)
        write(folder / "scores.json", {})
        write(self.current, dict(id=folder.name, sha=digest(bundle)))
        return self.active()

    def view(self):
        _, bundle, scores = self._state()
        items = []
        for item in bundle["items"]:
            key = item["id"]
            public = {k: item[k] for k in ("id", "question", "reference", "sides")}
            if key in scores:
                for side, decision in zip(public["sides"], scores[key]["decisions"]):
                    side["decision"] = decision
            items.append(public)
        return dict(**self.active(), items=items)

    def save(self, body):
        folder, bundle, scores = self._state(body)
        item = next((i for i in bundle["items"] if i["id"] == body.get("itemId")), None)
        values = body.get("decisions")
        if item is None or not isinstance(values, list) or len(values) != 2:
            raise ValueError("题目无效或缺少一侧评分")
        decisions = [_decision(v, s) for v, s in zip(values, item["sides"])]
        scores[item["id"]] = dict(decisions=decisions, at=now(), itemHash=digest(item))
        write(folder / "scores.json", scores)
        return self.active()

    def cancel(self, body):
        folder, _, _ = self._state(body)
        write(folder / "abandoned.json", dict(at=now()))
        self.current.unlink()
        return {"ok": True}

    def lock(self, body):
        folder, bundle, scores = self._state(body)
        pair = dict(before=bundle["before"], after=bundle["after"])
        if not scores or scores.keys() != {i["id"] for i in bundle["items"]}:
            raise ValueError("请完成全部盲评后再锁定")
        decisions = {run_id: {} for run_id in pair.values()}
        for item in bundle["items"]:
            score = scores[item["id"]]
            if score["itemHash"] != digest(item):
                raise ValueError("评分题面有变化")
            for idx, run_id in enumerate(pair.values()):
                i = idx ^ item["flip"]
                decisions[run_id][item["caseId"]] = _decision(score["decisions"][i], item["sides"][i])
        write(folder / "lock.json", dict(**pair, decisions=decisions, at=now(),
                                         mode="SELF_REVIEWED_SINGLE_REVIEWER",
                                         scores=digest(scores), bundle=digest(bundle)))
        self.current.unlink()
        return pair

    def _latest_lock(self, before, after=None):
        # 同一基线可能在多次比较中被重新盲评，配对报告必须使用同一轮的双侧判定。
        matches = []
        for path in self.directory.glob("*/lock.json"):
            lock = read(path)
            ids = lock["decisions"]
            if before in ids and (after is None or after in ids):
                matches.append((lock["at"], path, lock))
        if not matches:
            return None
        _, path, lock = max(matches)
        scores = checked(path.parent / "scores.json", lock["scores"])
        bundle = checked(path.parent / "bundle.json", lock["bundle"])
        for item in bundle["items"]:
            for idx, run_id in enumerate((bundle["before"], bundle["after"])):
                original = scores[item["id"]]["decisions"][idx ^ item["flip"]]
                if original != lock["decisions"][run_id][item["caseId"]]:
                    raise ValueError("锁定后评分已变化")
        return lock

    def locked(self, before, after=None):
        lock = self._latest_lock(before, after)
        if lock is None:
            return None
        return lock["decisions"][before], lock["decisions"].get(after)

    def locked_mode(self, before, after=None):
        lock = self._latest_lock(before, after)
        return lock.get("mode") if lock is not None else None
