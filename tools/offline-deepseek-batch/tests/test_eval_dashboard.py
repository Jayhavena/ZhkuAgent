"""本机端到端协议测试。所有在线执行使用注入的假进程。"""
from http.client import HTTPConnection
import json
from pathlib import Path
import sys
import tempfile
import threading
import time
import unittest
from unittest.mock import patch

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / 'review_ui'))
from eval_datasets import load_cases
from eval_server import make_eval_server
from eval_storage import checksum, digest, read, write
from eval_runs import Runs


class Dashboard(unittest.TestCase):
    def setUp(self):
        tmp = tempfile.TemporaryDirectory()
        self.addCleanup(tmp.cleanup)
        self.root = Path(tmp.name)
        self.server = make_eval_server(0, self.root)
        self.addCleanup(self.server.server_close)
        threading.Thread(target=self.server.serve_forever, daemon=True).start()
        self.addCleanup(self.server.shutdown)

    def request(self, path, data=None, status=200, origin=None, host=None):
        port = self.server.server_port
        client = HTTPConnection("127.0.0.1", port, timeout=20)
        headers = {"Host": host or f"127.0.0.1:{port}", "Content-Type":"application/json",
                   "Origin":origin or f"http://127.0.0.1:{port}"}
        client.request("GET" if data is None else "POST", "/api/eval"+path,
                       json.dumps(data) if data is not None else None, headers)
        response = client.getresponse()
        raw = response.read().decode()
        client.close()
        self.assertEqual(response.status, status, raw[:300])
        return raw if path.endswith("/export") and status == 200 else json.loads(raw)

    def test_guardrails(self):
        self.request("/demo", {}, 403, origin="https://example.org")
        self.request("/runs", status=403, host="example.org:8765")
        self.request("/runs/preflight", dict(dataset="dev", mode="offline"), 400)
        self.request("/runs/preflight", dict(dataset="dev", mode="online", maxCalls=501, seconds=90), 400)
        with patch.dict("os.environ", {"DASHSCOPE_API_KEY":""}):
            result = self.request("/runs/preflight", dict(dataset="dev", mode="online", maxCalls=50, seconds=90))
            self.assertFalse(result["ready"])
        self.assertEqual(self.request("/runs")["runs"], [])
        with self.assertRaises(ValueError):
            Runs(self.root)

    def test_assets_and_safety(self):
        self.assertEqual([d["count"] for d in self.request("/datasets")["datasets"]], [6,8,20,48,0])
        with self.assertRaises(ValueError):
            bad = self.root / "chunks.jsonl"
            bad.write_text("{}")
            load_cases("frozen", bad)
        check = self.request("/runs/preflight", dict(dataset="safety", mode="offline"))
        body = dict(token=check["token"])
        job = self.request("/runs", body)
        self.wait(job["id"])
        self.request("/runs", body, 400)
        report = self.request("/runs/"+job["id"])
        self.assertEqual(report["summary"]["fail"], 8)
        self.assertEqual(report["calls"], 0)
        self.assertEqual(len(report["summary"]["risks"]), 8)

    def wait(self, run_id):
        for _ in range(200):
            run = self.request("/runs/"+run_id)
            if run["status"] != "RUNNING":
                return run
            time.sleep(0.02)
        self.fail("评测未结束")

    def test_reject_changed_snapshot_and_altered_results(self):
        pair = self.request("/demo", {})
        a, b = pair["baseline"], pair["candidate"]
        fp = self.server.runs.jobs[b]["fp"]
        fp["corpus"] = "new"
        self.request("/comparisons?before="+a+"&after="+b, status=400)
        write(self.root / a / "results.jsonl", [], lines=True)
        self.request("/runs/"+a, status=400)

    def test_manual_stop_and_single_writer(self):
        cases = load_cases("dev")[:1]
        fp = dict(git="test", cases=digest(cases), models={})
        def execute(folder, plan, fd):
            for _ in range(100):
                if (folder / "STOP").exists():
                    return dict(reason="STOPPED")
                time.sleep(0.05)
            return dict(reason="TIME_LIMIT")
        with patch("eval_execution.check", return_value=(cases,cases,fp,{})), patch("eval_execution.execute",execute):
            request = dict(dataset="dev", mode="online", maxCalls=20, seconds=60)
            token = self.request("/runs/preflight",request)["token"]
            job = self.request("/runs",dict(token=token,confirmOnline=True))
            self.request("/runs/preflight",request,400)
            self.request("/runs/"+job["id"]+"/stop",{})
            self.assertEqual(self.wait(job["id"])["status"],"STOPPED")

    def test_pair_blind_lock_and_audit(self):
        pair = self.request("/demo", {})
        a,b = pair["baseline"],pair["candidate"]
        comparison = "/comparisons?before="+a+"&after="+b
        data = self.request(comparison)
        self.assertGreater(data["regressed"],0)
        self.assertGreater(data["improved"],0)
        selection = dict(before=a, after=b)
        review = self.request("/reviews/start", selection)
        self.request(comparison,status=403)
        self.request("/runs/"+a+"/export",status=403)
        self.assertEqual(self.request("/runs")["runs"],[])
        self.request("/reviews/lock",review,400)
        items = self.request("/reviews")["items"]
        for item in items:
            self.assertEqual(set(item), {"id","question","reference","sides"})
            self.assertEqual(len(item["sides"]), 2)
            decisions = []
            for side in item["sides"]:
                self.assertEqual(set(side), {"answer","claims","citations"})
                decisions.append(dict(outcome="COMPLETE_ANSWER",rating="FAIL",tags=["MISSING_EXCEPTION"],
                                      support=[False]*len(side["claims"])))
            self.request("/reviews",dict(id=review["id"],itemId=item["id"],decisions=decisions))
        self.assertEqual(self.request("/reviews")["done"],len(items))
        self.assertEqual(self.request("/reviews/lock",review),selection)
        self.assertEqual(self.request(comparison)["bothFail"],len(items))
        self.request("/reviews/start",selection,400)
        report = self.request("/runs/"+b+"/export")
        self.assertNotIn(items[0]["question"],report)
        self.assertIn("MISSING_EXCEPTION",report)
        path = self.root / "reviews" / review["id"] / "scores.json"
        write(path, {})
        self.request(comparison,status=400)

    def test_simulated_online_resume_and_regression(self):
        cases = load_cases("dev")[:2]
        fp = dict(git="test-only",cases=digest(cases),models={},mode="online",dataset="dev",
                  corpus="snapshot",rubric="1",grader="1")
        def probe(key,mode,topic,regression,carry):
            return cases,[c for c in cases if c["caseId"] not in carry],fp,{}
        def execute(folder,plan,fd):
            outputs = [dict(caseId=c["caseId"],answer="模拟错误回答",outcome="ANSWER",
                            status="DONE",claims=[],citations=[],metrics=dict(calls=1,tokens=11))
                       for c in plan["pending"]]
            write(folder / "results.jsonl", outputs[:1],lines=True)
            return dict(reason="SOFT_LIMIT" if len(outputs)>1 else "COMPLETED")
        with patch("eval_execution.check",probe), patch("eval_execution.execute",execute):
            preflight = dict(dataset="dev",mode="online",maxCalls=3,seconds=60)
            token = self.request("/runs/preflight",preflight)["token"]
            self.request("/runs",dict(token=token,confirmOnline=False),400)
            token = self.request("/runs/preflight",preflight)["token"]
            first = self.request("/runs",dict(token=token,confirmOnline=True))
            self.assertEqual(self.wait(first["id"])["status"],"HALTED")
            url = "/runs/"+first["id"]+"/resume"
            for bad in ({"maxCalls": 501}, {"seconds": 29}, {"maxTokens": 0}, {"maxTokens": True}, {"dataset":"dev"}):
                self.request(url, bad, 400)
            check = self.request(url, dict(maxCalls=7, seconds=90, maxTokens=2000))
            self.assertEqual([check[k] for k in ("maxCalls", "seconds", "maxTokens")], [7, 90, 2000])
            self.assertEqual(check["total"],1)
            second = self.request("/runs",dict(token=check["token"],confirmOnline=True))
            detail = self.wait(second["id"])
            self.assertEqual(detail["completed"],2)
            self.assertEqual(detail["summary"]["fail"],2)
            self.assertEqual(detail["calls"],1)
            for record in [detail, read(self.root / second["id"] / "manifest.json")]:
                self.assertEqual((record["cumulativeCalls"], record["cumulativeTokens"]), (2,22))
            self.request("/failures",dict(runId=second["id"],caseId=cases[0]["caseId"],
                         rootCause="未引用",fix="",state="OPEN",enrolled=True))
            self.assertEqual(self.request("/datasets")["datasets"][-1]["count"],1)
            self.assertEqual(read(self.root / first["id"] / "manifest.json")["status"],"HALTED")

    def test_feedback_import_redacts_identity_before_writing_and_enrolls(self):
        entry = dict(traceId="trace-1", taskId="t", runId="r", reason="BAD_ANSWER",
                     question="缓考如何申请？", actor_hash="secret-a",
                     reportedAt="2026-12-12T01:00:00Z", weekBucket="2026-W50", finalCoverage="COMPLETE",
                     failureCode=None, latencyMs=90, answerSummary=dict(claims=["请提前申请"], owner_actor_id="secret-b"),
                     citations=[dict(id="e1", chunkId="c1", quote="缓考", owner_session_nonce="secret-c")],
                     topKCandidates=[dict(chunkId="c1", hierarchyPath="学籍", rrfScore=0.012345678901234567, actorHash="secret-d")])
        url = "/imports/bad-cases"
        self.request(url, dict(jsonl=json.dumps(dict(entry,question="owner_actor_id=secret-x"))), 400)
        self.assertFalse(self.server.runs.jobs)
        job = self.request(url, dict(jsonl=json.dumps(entry),label="本周反馈"))
        self.assertEqual((job["dataset"],job["mode"]), ("online_feedback","imported_feedback"))
        row = self.request("/runs/"+job["id"])["rows"][0]
        self.assertEqual(row["answer"], "请提前申请")
        self.assertEqual(row["topKCandidates"][0]["hierarchyPath"], "学籍")
        self.assertEqual(row["topKCandidates"][0]["rrfScore"], 0.012345678901234567)
        self.assertEqual(row["citations"][0]["quote"],"缓考")
        self.assertEqual(row["verdict"],"PENDING")
        body = dict(runId=job["id"],caseId=row["caseId"],state="OPEN",fix="",enrolled=True,rootCause="")
        self.request("/failures",body,400)
        body.update(rootCause="缺少材料说明")
        self.request("/failures",body,400)
        gold = dict(expectedOutcome="COMPLETE_ANSWER", requiredPoints=["说明材料"], scenario={"cohort":"2025"})
        self.request("/failures",dict(body,gold=dict(gold,anchorKeys=["unknown"])),400)
        self.request("/failures",dict(body,gold=dict(gold,requiredPoints=["secret-e@example.org"])),400)
        self.request("/failures",dict(body,gold=dict(gold,scenario={"skill":"missing-skill"})),400)
        key = job["id"]+"/"+row["caseId"]
        runs = self.server.runs
        runs.notes[key] = dict(body,state="VERIFIED",verifiedBy="old",case=runs.cases(runs.jobs[job["id"]])[0])
        legacy, = self.request("/failures")["items"]
        self.assertTrue(legacy["needsGold"])
        self.assertFalse(runs._regression())
        self.request("/failures",dict(body,gold=gold))
        self.assertEqual(runs.notes[key]["legacyReceipt"]["verifiedBy"],"old")
        self.request("/failures",dict(body,gold=dict(gold,requiredPoints=["修改"])),400)
        self.request("/failures",dict(body,state="FIXED"),400)
        self.request("/failures",dict(body,state="FIXED",fix="改进"),400)
        self.request(url,dict(jsonl=json.dumps(entry)),400)
        regression = self.server.runs._regression()[0]
        self.assertEqual(regression["allowedOutcomes"],["COMPLETE_ANSWER"])
        self.assertEqual(regression["variant"],"D")
        self.assertNotIn("traceId",json.dumps(regression))
        self.assertEqual(self.request("/datasets")["datasets"][-1]["count"],1)
        for path in self.root.rglob("*.json*"):
            self.assertNotRegex(path.read_text(),r"secret-|actor_hash|owner_actor_id|owner_session_nonce|actorHash")

    def test_trace_rechecks_uploaded_fields_and_keeps_feedback_pending(self):
        entry = dict(taskId="t", runId="r", traceId="trace-123", reason="MISSING_CLAUSE",
                     answerSummary="测试回答", question="补考？", diagnosis={"label":"fake"},
                     runTrace=dict(runId="r", grand_total_tokens=81, skill_loop_stop="FINISH",
                                   skill_checks=[dict(tool="retake-rules", status="CONFLICT", raw="fake")],
                                   run_steps=[dict(stage="TOOL", ms=6, prompt="fake")]))
        url = "/imports/bad-cases"
        self.request(url, dict(jsonl=json.dumps(dict(entry, runId="other"))), 400)
        self.request(url, dict(jsonl=json.dumps(entry)))
        row, = self.request("/failures")["items"]
        self.assertEqual((row["verdict"],row["cause"],row["metrics"]["tokens"]), ("PENDING","技能补查",81))
        self.assertEqual(row["trace"][0], dict(stage="技能补查",ms=6,detail="retake-rules · 证据冲突"))
        self.assertNotIn("fake",json.dumps(row))

    def test_verification_rejects_passing_baseline_and_pre_fix_carry(self):
        runs = self.server.runs
        entry = dict(taskId="t", runId="r", traceId="trace-001", reason="OTHER",
                     answerSummary="测试回答", question="需要补考吗？")
        job = runs.import_run(dict(jsonl=json.dumps(entry)), True)
        key = runs.failures()[0]["caseId"]
        note = dict(runId=job["id"], caseId=key, state="OPEN", rootCause="条件不完整", fix="",
                    enrolled=True, gold=dict(expectedOutcome="ASK_CLARIFICATION", requiredPoints=["追问课程"]))
        runs.annotate(note)
        cases = runs._regression()
        fp = dict(dataset="regression", mode="online", git="test-only", cases=digest(cases), models={},
                  corpus="test", rubric="1", grader=checksum(Path(__file__).resolve().parents[1]/"review_ui/eval_metrics.py"))

        def batch(parent=None):
            job = runs._create(dict(dataset="regression", mode="online", name="回归", topic="", maxCalls=5,
                                    seconds=60, fp=fp, parent=parent, cases=cases, carry=[]))
            row = dict(caseId=key, variant="D", status="DONE", answer="请说明课程类型", outcome="ASK_CLARIFICATION",
                       claims=[], citations=[], metrics={})
            write(self.root/job["id"]/"results.jsonl", [row], lines=True)
            runs._finish(job, "COMPLETE", "")
            return job["id"]

        before, old = batch(), batch()
        runs.annotate(dict(note, state="FIXED", fix="加入澄清"))
        for parent, prior in [(None,"PASS"), (old,"FAIL"), (None,"FAIL")]:
            after = batch(parent)
            review = runs.pair(before, after, review=True)
            item, = runs.reviews._state()[1]["items"]
            decisions = [dict(rating=prior if i==item["flip"] else "PASS", outcome="ASK_CLARIFICATION",
                              tags=[], support=[]) for i in range(2)]
            runs.reviews.save(dict(id=review["id"], itemId=item["id"], decisions=decisions))
            runs.lock_review(review)
            expected = "VERIFIED" if prior == "FAIL" and not parent else "FIXED"
            self.assertEqual(runs.notes[job["id"]+"/"+key]["state"],expected)
        from eval_quality_gate import locked_pair
        self.assertTrue(runs.pair(before,after)["gate"]["passed"])
        runs.guard.close()
        self.assertTrue(locked_pair(self.root,before,after)["passed"])
        self.assertFalse(locked_pair(self.root,before,old)["passed"])
        write(self.root/after/"cases.json",[])
        with self.assertRaises(ValueError):
            locked_pair(self.root,before,after)

    def test_cli_import_validates_regrades_pairs_and_allows_blind_review(self):
        url = "/imports/cli-run"
        key = load_cases("dev")[0]["caseId"]
        row = dict(caseId=key,status="DONE",answer="未附依据",outcome="ANSWER",claims=[],citations=[],
                   metrics=dict(calls=2,tokens=45),verdict="PASS",decision=dict(rating="PASS"))
        raw = json.dumps(row)
        for body in (dict(jsonl=raw,dataset="frozen"),dict(jsonl=raw+"\n"+raw,dataset="dev"),
                     dict(jsonl=raw,dataset="dev",summary={"completed":2}),
                     dict(jsonl="{}",dataset="dev"),dict(jsonl=raw,dataset="unknown")):
            self.request(url,body,400)
        self.assertFalse(self.server.runs.jobs)
        a,b=[self.request(url,dict(dataset="dev",jsonl=raw,label=label,summary={"completed":1,"calls":2}))
             for label in ("上次","本次")]
        self.assertEqual(a["mode"],"imported_cli")
        self.assertEqual(a["summary"]["fail"],1)
        self.assertEqual(a["cumulativeTokens"],45)
        self.assertEqual(self.request("/comparisons?before="+a["id"]+"&after="+b["id"])["bothFail"],1)
        self.request("/reviews/start",dict(before=a["id"],after=b["id"]))
        self.assertEqual(len(self.request("/reviews")["items"]),1)
