"""本机单写者任务管理。预检票据只在当前进程有效，运行档案按批次隔离。"""
import fcntl
import json
import re
import secrets
import subprocess
import threading
from pathlib import Path
import time

import eval_execution as worker
import eval_experiment as experiment
from eval_datasets import load_cases, offline_results
from eval_imports import CONTACT, PRIVATE, parse_import
from feedback_trace import SKILLS
from eval_metrics import compare, grade, summarize
from eval_judge import Judge
from eval_quality_gate import release_gate
from eval_reviews import Reviews
from eval_storage import checked, checksum, digest, now, read, write

DATASETS = {
    "replay": ("工程回放", "offline", "归档执行轨迹，检查判定与预期是否一致。"),
    "safety": ("安全负例", "offline", "八类合成反例与参考判定，仅供校准。"),
    "dev": ("开发集", "online", "2025 版手册开发题，待人工复核。"),
    "frozen": ("冻结报告集", "online", "单人自核的探索性样本，请勿用于调参。"),
    "regression": ("错题回归", "online", "人工确认的开发集失败题与线上反馈。"),
}


class Runs:
    def __init__(self, root, *, recover=True):
        self.root = root
        root.mkdir(mode=0o700, parents=True, exist_ok=True)
        # 本地运行可能含学生原文，连同锁与续跑快照一起排除在 Git 之外。
        if not (root / ".gitignore").exists():
            (root / ".gitignore").write_text("*\n")
        self.guard = (root / ".lock").open("a")
        try:
            fcntl.flock(self.guard, fcntl.LOCK_EX | fcntl.LOCK_NB)
        except BlockingIOError:
            self.guard.close()
            raise ValueError("已有进程正在使用本机评测目录") from None
        self.lock = threading.RLock()
        self.reviews = Reviews(root)
        self.judge = Judge(self)
        self.tickets = {}
        self.jobs = {}
        self.baseline = read(root / "baseline.json") if (root / "baseline.json").exists() else None
        self.notes = read(root / "failures.json") if (root / "failures.json").exists() else {}
        for path in root.glob("*/manifest.json"):
            job = read(path)
            if not re.fullmatch("[0-9a-f]{24}", path.parent.name) or job["id"] != path.parent.name:
                raise ValueError("运行目录与清单不一致")
            self.jobs[job["id"]] = job
            if recover and job["status"] == "RUNNING":
                self._finish(job, "STOPPED", "上次执行中断，可重新预检后续跑")

    def cases(self, job):
        return checked(self.root / job["id"] / "cases.json", job["fp"]["cases"])

    def _regression(self):
        cases = {}
        for note in self.notes.values():
            if note["enrolled"] and (not note["caseId"].startswith("feedback-") or note.get("gold")):
                cases[note["caseId"]] = note["case"]
        return [cases[k] for k in sorted(cases)]

    def catalog(self):
        result = []
        for key, (title, mode, desc) in DATASETS.items():
            if key == "replay":
                count, topics = read(worker.ARCHIVE)["cases"], []
            elif key == "regression":
                count, topics = len(self._regression()), []
            else:
                cases = load_cases(key)
                count = len(cases)
                topics = sorted({c["topic"] for c in cases}) if key == "frozen" else []
            result.append(dict(id=key, title=title, modes=[mode], description=desc, count=count, topics=topics))
        return result

    def idle(self):
        if self.judge.active:
            raise ValueError("已有自动评审运行中，请等待或停止")
        if any(job["status"] == "RUNNING" for job in self.jobs.values()):
            raise ValueError("已有评测运行中，请等待完成或停止")

    def resume(self, job, data):
        if job.get("experimentId"):
            raise ValueError("请从四组对照原批次续跑")
        if set(data) - {"maxCalls", "maxTokens", "seconds"}:
            raise ValueError("续跑只能调整本次调用、Token 与时限")
        return self.preflight({**job, **data}, previous=job)

    def preflight(self, data, previous=None):
        self.idle()
        key = data.get("dataset")
        if not isinstance(key, str) or key not in DATASETS or DATASETS[key][1] != data.get("mode"):
            raise ValueError("题集与执行模式不匹配")
        name = data.get("name") or ("四组对照" if data.get("matrix") else DATASETS[key][0])
        topic = data.get("topic", "")
        if not isinstance(name, str) or not name.strip() or len(name) > 80 or not name.isprintable():
            raise ValueError("请使用 1 至 80 字的名称")
        if not isinstance(topic, str) or topic and key != "frozen":
            raise ValueError("只有冻结集可以指定主题")
        matrix = data.get("matrix", False)
        if type(matrix) is not bool or (matrix and key != "dev") or ("source" in data and not matrix):
            raise ValueError("四组对照只支持开发集或自定义题目")
        online = data["mode"] == "online"
        calls, seconds = (data.get("maxCalls"), data.get("seconds")) if online else (0, 0)
        if online and (type(calls) is not int or not 1 <= calls <= 500
                       or type(seconds) is not int or not 30 <= seconds <= 14400):
            raise ValueError("调用上限为 1 至 500 次，时限为 30 至 14400 秒")
        tokens, cache = worker.budget_options(data) if online else (None, None)
        carry = {}
        if previous:
            if not online or previous["status"] == "RUNNING":
                raise ValueError("只能续跑已停止的在线评测")
            carry = {r["caseId"]: r for r in self._raw(previous) if r["status"] == "DONE"}
        try:
            options = {"case_ids": data["caseIds"]} if data.get("caseIds") is not None else {}
            if matrix:
                options.update(matrix=True, source=data.get("source"), saved=self.cases(previous) if previous else None)
            cases, pending, fp, ready = worker.check(key, data["mode"], topic, self._regression(), carry, **options)
        except subprocess.SubprocessError:
            return dict(ready=False, errors=["环境预检超时或无法读取 Git 信息"])
        except ValueError as exc:
            return dict(ready=False, errors=[str(exc)])
        if previous and previous["fp"] != fp:
            raise ValueError("构建、配置或题集已变更，请新建评测")
        ticket = secrets.token_hex(24)
        self.tickets = {ticket: dict(dataset=key, matrix=matrix, name=name.strip(), mode=data["mode"], maxCalls=calls,
                                     maxTokens=tokens, vectorCacheDir=cache, caseIds=data.get("caseIds"),
                                     seconds=seconds, topic=topic, fp=fp, cases=cases, pending=pending,
                                     ready=ready, carry=list(carry.values()), expires=time.monotonic()+300,
                                     parent=previous["id"] if previous else None)}
        return dict(ready=True, errors=[], token=ticket, total=len(pending), maxCalls=calls, seconds=seconds,
                    maxTokens=tokens, cacheEnabled=bool(cache), version=fp["git"][:8], models=fp["models"])

    def _create(self, plan):
        job = {k: plan[k] for k in ("dataset", "mode", "name", "topic", "maxCalls", "seconds", "fp", "parent")}
        if plan.get("matrix"):
            job["matrix"] = True
        if plan.get("experimentId"):
            job.update(experimentId=plan["experimentId"], variant=plan["variant"])
        if plan.get("caseIds"):
            job["caseIds"] = plan["caseIds"]
        if plan.get("vectorCacheDir"):
            job["vectorCacheDir"] = plan["vectorCacheDir"]
        job.update(maxTokens=plan.get("maxTokens"), cacheEnabled=bool(plan.get("vectorCacheDir")))
        job.update(id=secrets.token_hex(12), status="RUNNING", createdAt=now(), total=len(plan["cases"]),
                   reason="", version=job["fp"]["git"][:8], models=job["fp"]["models"],
                   confirmedOnline=job["mode"] == "online", schemaVersion=1)
        folder = self.root / job["id"]
        folder.mkdir(mode=0o700)
        write(folder / "cases.json", plan["cases"])
        write(folder / "carry.json", plan["carry"])
        job.update(self._usage(job, []))
        write(folder / "manifest.json", job)
        self.jobs[job["id"]] = job
        return job

    def launch(self, data):
        self.idle()
        plan = self.tickets.pop(str(data.get("token")), None)
        if not plan or time.monotonic() > plan["expires"]:
            raise ValueError("请重新预检，确认票据已失效")
        if plan["mode"] == "online" and data.get("confirmOnline") is not True:
            raise ValueError("尚未确认在线调用预算")
        job = self._create(plan)
        threading.Thread(target=self._work, args=(job, plan), name="evaluation").start()
        return self.describe(job)

    def import_run(self, data, feedback):
        self.idle()
        try:
            plan, rows, summary = parse_import(data, feedback)
        except (TypeError, AttributeError, KeyError, RecursionError, OverflowError, UnicodeError):
            raise ValueError("导入数据结构无效") from None
        if feedback:
            existing = {c["caseId"] for job in self.jobs.values()
                        if job["mode"] == "imported_feedback" and job["status"] == "COMPLETE"
                        for c in self.cases(job)}
            if any(c["caseId"] in existing for c in plan["cases"]):
                raise ValueError("包含已导入的反馈，请按任务和运行编号去重")
        job = self._create(plan)
        folder = self.root / job["id"]
        write(folder / "results.jsonl", rows, lines=True)
        if summary:
            write(folder / "summary.json", summary)
            job["execution"] = summary
        self._finish(job, "COMPLETE", "")
        return self.describe(job)

    def demo(self):
        self.idle()
        cases, _, fp, _ = worker.check("demo", "demo", "", [], {})
        ids = {}
        for variant, name in (("baseline", "基线"), ("candidate", "新版")):
            job = self._create(dict(name="模拟演示 · " + name, dataset="demo", mode="demo", topic="",
                                    maxCalls=0, seconds=0, fp={**fp, "variant": variant}, cases=cases, carry=[], parent=None))
            write(self.root / job["id"] / "results.jsonl", offline_results("demo", variant), lines=True)
            self._finish(job, "COMPLETE", "")
            ids[variant] = job["id"]
        if not self.baseline:
            self.set_baseline(self.jobs[ids["baseline"]])
        return ids

    def _work(self, job, plan):
        folder = self.root / job["id"]
        status, reason = "COMPLETE", ""
        try:
            if job["mode"] == "online":
                result = worker.execute(folder, plan, self.guard.fileno())
                job["execution"] = result
                code = result["reason"]
                if code != "COMPLETED":
                    status = "STOPPED" if code == "STOPPED" else "HALTED"
                    reason = worker.MESSAGES.get(code, "评测中断")
            else:
                if job["dataset"] == "replay":
                    rows, job["engineering"] = worker.replay(folder, job["fp"], self.guard.fileno())
                    reason = "本次重新判定归档轨迹" if job["fp"]["jar"] else "未构建 Java，读取 2026-11-08 历史报告"
                else:
                    rows = offline_results("safety")
                write(folder / "results.jsonl", rows, lines=True)
            if (folder / "STOP").exists():
                status, reason = "STOPPED", "手动停止"
        except Exception as exc:
            # 不转发可能含有私密参数的 JVM 或系统异常。
            status, reason = "FAILED", "任务执行失败，请核对构建与运行环境（" + type(exc).__name__ + "）"
        with self.lock:
            self._finish(job, status, reason)

    def _raw(self, job):
        folder = self.root / job["id"]
        rows = read(folder / "carry.json") + worker.progress(folder)
        if "resultsHash" in job and digest(rows) != job["resultsHash"]:
            raise ValueError("运行结果已变化，无法核验")
        return rows

    def _usage(self, job, current):
        # 继承的是父链实耗，不能重计 carry，也不能漏掉上次失败后重试的那一题。
        parent = self.jobs.get(job.get("parent"))
        prior = {}
        if parent:
            prior = parent if "cumulativeCalls" in parent else self._usage(
                parent, worker.progress(self.root / parent["id"]))
        metrics = [r.get("metrics", {}) for r in current]
        calls = sum(m.get("calls", 0) for m in metrics)
        tokens = sum(max(m.get("tokens") or 0, m.get("chargedTokens") or 0) for m in metrics)
        return dict(cumulativeCalls=prior.get("cumulativeCalls", 0) + calls,
                    cumulativeTokens=prior.get("cumulativeTokens", 0) + tokens)

    def _finish(self, job, status, reason):
        rows = self._raw(job)
        ids = {r["caseId"] for r in rows}
        if len(ids) != len(rows) or not ids.issubset({c["caseId"] for c in self.cases(job)}):
            status, reason = "FAILED", "运行题号重复或不匹配"
        if status == "COMPLETE" and len(rows) != job["total"]:
            status, reason = "FAILED", "运行结果不完整"
        job.update(self._usage(job, worker.progress(self.root / job["id"])))
        job.update(status=status, reason=reason, resultsHash=digest(rows), endedAt=now())
        if status == "COMPLETE" and job["dataset"] == "regression":
            expected = {c["caseId"]:c["variant"] for c in self.cases(job) if "variant" in c}
            if any(r["caseId"] in expected and r.get("variant") != expected[r["caseId"]] for r in rows):
                job.update(status="FAILED", reason="回归场景与执行结果不一致，请检查受控 JAR")
                status = "FAILED"
        if status == "COMPLETE" and job["dataset"] != "replay":
            initial = self.rows(job, {})
            write(self.root / job["id"] / "graded.json", initial)
            job["gradedHash"] = digest(initial)
        if status == "COMPLETE" and job.get("matrix"):
            # 拒绝旧版 JAR 或不完整投影，防止四次普通查证被误报为分组实验。
            expected = {c["caseId"]:c["variant"] for c in self.cases(job)}
            if any(r["status"] == "DONE" and r.get("variant") != expected[r["caseId"]] for r in rows):
                job.update(status="FAILED", reason="对照组与执行结果不一致，请检查受控 JAR")
            else:
                job["groups"] = self._groups(job, rows)
        write(self.root / job["id"] / "manifest.json", job)

    def _groups(self, job, rows):
        # 四组投影复用已有判分和双侧盲评接口，不再发起模型请求。共同的基础题号用于一一配对。
        cases = self.cases(job)
        base = experiment.base_cases(cases)
        results = {r["caseId"]:r for r in rows}
        groups = {}
        for arm, label in experiment.ARMS.items():
            selected = [dict(results[c["caseId"]], caseId=c["sourceId"]) for c in cases if c["variant"] == arm]
            plan = dict(name=f'{job["name"]} · {arm} {label}', dataset="experiment", mode="online",
                        experimentId=job["id"], variant=arm, topic="", maxCalls=0, seconds=0, parent=None,
                        cases=base, carry=[], fp={**job["fp"], "dataset":"experiment", "cases":digest(base), "variant":arm})
            group = self._create(plan)
            write(self.root / group["id"] / "results.jsonl", selected, lines=True)
            self._finish(group, "COMPLETE", "对照组明细，已计入原批次")
            groups[arm] = group["id"]
        return groups

    def stop(self, job):
        if job["status"] != "RUNNING":
            raise ValueError("任务已经结束")
        (self.root / job["id"] / "STOP").touch()
        job["reason"] = "正在停止"
        return self.describe(job)

    def rows(self, job, decisions=None):
        raw = self._raw(job)
        if job["dataset"] == "replay":
            return raw
        if job.get("groups") and decisions is None:
            # 整批明细沿用各组最新锁定结果，恢复派发时的题号和顺序。双侧对比仍按同一轮锁定读取。
            by_key = {(arm, row["caseId"]):row for arm, uid in job["groups"].items()
                      for row in self.rows(self.jobs[uid])}
            return [dict(by_key[c["variant"], c["sourceId"]], caseId=c["caseId"],
                         sourceId=c["sourceId"], variant=c["variant"]) for c in self.cases(job)]
        # 保存首次执行时的机器判定。升级评分器后不可用新版口径重写旧结论。
        if decisions is None:
            locked = self.reviews.locked(job["id"])
            decisions = locked[0] if locked else {}
        if decisions:
            path = self.root / job["id"] / ("reviewed-" + digest(decisions) + ".json")
            if path.exists():
                return checked(path, job["reviewHashes"][path.name])
        initial = self.root / job["id"] / "graded.json"
        if not decisions and "gradedHash" in job:
            return checked(initial, job["gradedHash"])
        results = {r["caseId"]: r for r in raw}
        rows = []
        for case in self.cases(job):
            key = case["caseId"]
            result = results.get(key, dict(caseId=key, status="PENDING"))
            if job["mode"] == "imported_feedback":
                row = dict(**result, verdict="PENDING", reasons=[result["feedback"]["reason"]],
                           cause=result.get("diagnosis", {}).get("label", "线上点踩待核查"), tags=[], diagnostics={})
            else:
                row = grade(case, result, decisions.get(key, result.get("decision")))
            if job.get("matrix") or job.get("experimentId"):
                row["goldKeys"] = sorted({a["key"] for a in case["anchors"]})
            rows.append({**{k:v for k,v in case.items() if k != "anchors"}, **row})
        return rows

    def describe(self, job, details=False):
        rows = self.rows(job)
        summary = None if job["dataset"] == "replay" else summarize(rows)
        current = worker.progress(self.root / job["id"])
        calls = sum(r.get("metrics", {}).get("calls", 0) for r in current)
        public = {k:v for k,v in job.items() if k != "vectorCacheDir"}
        public.update(self._usage(job, current))
        if job.get("groups") and details:
            public["comparison"] = {arm:experiment.measure([r for r in rows if r["variant"] == arm])
                                    for arm in job["groups"]}
        return dict(**public, summary=summary, calls=calls, completed=sum(r["status"] != "PENDING" for r in rows),
                    **({"rows": rows} if details else {}))

    @staticmethod
    def _quality(job):
        return not job.get("matrix") and (job["mode"] == "imported_cli" or job["dataset"] not in ("safety", "replay", "online_feedback"))

    def set_baseline(self, job):
        if job["status"] != "COMPLETE" or not self._quality(job):
            raise ValueError("请选择完整的开发、回归、冻结或演示运行")
        self.baseline = job["id"]
        write(self.root / "baseline.json", self.baseline)
        return self.describe(job)

    def pair(self, before, after, review=False, case_id=None):
        a, b = self.jobs[before], self.jobs[after]
        if (a == b or not self._quality(a) or not self._quality(b)
                or any(j["status"] != "COMPLETE" for j in (a,b))):
            raise ValueError("请选择两次不同且完整的质量评测")
        for field in ("dataset", "mode", "cases", "corpus", "rubric", "grader"):
            if a["fp"][field] != b["fp"][field]:
                raise ValueError(f"两次运行的 {field} 不一致，不可直接比较")
        if a["dataset"] == "experiment" and a["fp"]["experiment"] != b["fp"]["experiment"]:
            raise ValueError("对照实验口径已变更")
        # 即使已缓存评分，也要验证配对题面的指纹。
        for side in (a,b):
            self.cases(side)
        locked = self.reviews.locked(before, after)
        decisions = locked or ({}, {})
        left, right = self.rows(a, decisions[0]), self.rows(b, decisions[1])
        if case_id is not None:
            return [next(r for r in side if r["caseId"] == case_id) for side in (left, right)]
        if review:
            self.idle()
            if any(r["status"] != "DONE" for r in left + right):
                raise ValueError("请先续跑缺失或执行异常的题目")
            if a["dataset"] == "experiment" and a["fp"]["experiment"] != checksum(Path(experiment.__file__)):
                raise ValueError("对照实验口径已更新，请重新运行")
            if a["fp"]["grader"] != checksum(Path(__file__).with_name("eval_metrics.py")):
                raise ValueError("评分器已更新，不能对旧评分口径新增盲评")
            self.tickets.clear()
            self.judge.pending = None
            return self.reviews.start(before, after, self.cases(a), left, right)
        gate = release_gate(left, right, bool(locked), a["mode"] == b["mode"] == "online")
        return dict(**compare(left, right), reviewed=bool(locked), gate=gate,
                    summaryBefore=summarize(left), summaryAfter=summarize(right))

    def failures(self):
        items = []
        for job in self.jobs.values():
            if job["mode"] != "imported_feedback" and not self._quality(job):
                continue
            for row in self.rows(job):
                key = (job["id"], row["caseId"])
                note = self.notes.get("/".join(key), {})
                if job["mode"] != "imported_feedback" and row["verdict"] not in ("FAIL", "UNJUDGEABLE", "ERROR") and not note:
                    continue
                # 旧版已验证反馈没有固定金标，保留旧回执并允许重新标注。
                legacy = bool(row.get("feedback") and note.get("enrolled") and not note.get("gold"))
                items.append(dict(**row, runId=key[0], runName=job["name"],
                                  state="OPEN" if legacy else note.get("state","OPEN"),
                                  enrolled=note.get("enrolled",False) and not legacy, needsGold=legacy,
                                  gold=note.get("gold"), verifiedBy=None if legacy else note.get("verifiedBy"),
                                  baseline=note.get("baseline"),
                                  rootCause=note.get("rootCause",""),
                                  fix=note.get("fix","")))
        return items

    def annotate(self, data):
        job = self.jobs[data["runId"]]
        key = job["id"] + "/" + data["caseId"]
        row = next((r for r in self.failures() if r["runId"] == job["id"] and r["caseId"] == data["caseId"]), None)
        if not row or data.get("state") not in ("OPEN","FIXED") or row["state"] == "VERIFIED":
            raise ValueError("错题或状态无效")
        for field in ("rootCause", "fix"):
            if not isinstance(data.get(field), str) or len(data[field]) > 500:
                raise ValueError("根因与修复说明分别限 500 字")
        if data["state"] == "FIXED" and not (data["rootCause"].strip() and data["fix"].strip()):
            raise ValueError("标记已修复需填写根因和修复说明")
        enrolled = row["enrolled"] or data.get("enrolled") is True
        eligible = job["mode"] == "imported_feedback" or (job["dataset"] == "dev" and row["verdict"] == "FAIL")
        if enrolled and (not eligible or not data["rootCause"].strip()):
            raise ValueError("加入回归需确认开发集失败或线上反馈的根因")
        case = next(c for c in self.cases(job) if c["caseId"] == data["caseId"])
        gold = row.get("gold")
        if enrolled and job["mode"] == "imported_feedback":
            if gold:
                # 修复后不能改评分标准或重算锚点，否则两次运行就不再可比。
                if data.get("gold", gold) != gold:
                    raise ValueError("已入集的金标不可修改")
                case = self.notes[key]["case"]
            else:
                gold = data.get("gold")
                if (not isinstance(gold, dict) or not gold.get("requiredPoints")
                        or gold.keys() - {"expectedOutcome", "requiredPoints", "anchorKeys", "scenario"}):
                    raise ValueError("请确认预期终态并填写至少一条人工核验要点")
                source = json.dumps(dict(caseId=case["caseId"], question=case["question"],
                                         topic=case["topic"], **gold), ensure_ascii=False)
                if PRIVATE.search(source) or CONTACT.search(source):
                    raise ValueError("请先移除敏感身份和联系方式")
                case = experiment.prepare(load_cases("dev"), source)[0]
                if case["scenario"].get("skill", "auto") not in SKILLS | {"auto","off"}:
                    raise ValueError("请使用仓库内的技能编号或 auto、off")
                case["variant"] = "D"
        if enrolled and data["state"] == "FIXED" and not any(
                j["dataset"] == "regression" and j["status"] == "COMPLETE" and case in self.cases(j)
                for j in self.jobs.values()):
            raise ValueError("请先以待修复状态入集并完成一次修复前回归")
        self.tickets.clear()
        previous = self.notes.get(key, {})
        legacy_receipt = previous if row["needsGold"] else previous.get("legacyReceipt")
        self.notes[key] = dict(caseId=case["caseId"], case=case, gold=gold, legacyReceipt=legacy_receipt,
                               rootCause=data["rootCause"], fix=data["fix"],
                               state=data["state"], enrolled=enrolled, updatedAt=now())
        write(self.root / "failures.json", self.notes)
        return {"ok": True}

    def lock_review(self, body):
        result = self.reviews.lock(body)
        locked = self.reviews.locked(result["before"], result["after"])
        compared = []
        for uid, decisions in zip((result["before"], result["after"]), locked):
            rows = self.rows(self.jobs[uid], decisions)
            compared.append({r["caseId"]:r for r in rows})
            path = self.root / uid / ("reviewed-" + digest(decisions) + ".json")
            self.jobs[uid].setdefault("reviewHashes", {})[path.name] = digest(rows)
            write(self.root / uid / "manifest.json", self.jobs[uid])
            write(path, rows)
        job = self.jobs[result["after"]]
        if job["dataset"] == "regression":
            baseline = self.jobs[result["before"]]
            # 续跑会继承旧答案，须从整条父链的第一次执行算起。
            first = job
            while first.get("parent"):
                first = self.jobs[first["parent"]]
            cases = self.cases(job)
            for note in self.notes.values():
                key = note["caseId"]
                if (note["enrolled"] and note["state"] == "FIXED" and note["fix"].strip()
                        and note["case"] in cases and baseline["endedAt"] < note["updatedAt"] < first["createdAt"]
                        and compared[0][key]["verdict"] == "FAIL" and compared[1][key]["verdict"] == "PASS"
                        and (not key.startswith("feedback-") or (note.get("gold") and
                             all(side[key].get("variant") == "D" for side in compared)))):
                    note.update(state="VERIFIED", baseline=baseline["id"], verifiedBy=job["id"])
            write(self.root / "failures.json", self.notes)
        return result
