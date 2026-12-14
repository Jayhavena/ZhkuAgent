"""对照路径完全离线，不读取本机账号或真实服务。"""
import json
from pathlib import Path
import sys
import tempfile
import unittest
from unittest.mock import patch

UI = Path(__file__).resolve().parents[1] / "review_ui"
sys.path.insert(0, str(UI))
import eval_experiment as matrix
import eval_execution
from eval_runs import Runs
from eval_server import export_report
from eval_datasets import load_cases
from eval_storage import checksum, digest, write


class ExperimentTest(unittest.TestCase):
    def setUp(self):
        self.dev = load_cases("dev")
        self.source = (UI / "experiment-example.jsonl").read_text()
        self.base = matrix.prepare(self.dev, self.source)
        self.cases = matrix.expand(self.base)
        temp = tempfile.TemporaryDirectory()
        self.addCleanup(temp.cleanup)
        self.root = Path(temp.name)
        self.runs = Runs(self.root)
        self.addCleanup(self.runs.guard.close)

    def test_balanced_order_and_no_gold_leakage(self):
        self.assertEqual("".join(r["variant"] for r in self.cases), "ABCDBCDA")
        self.assertEqual(self.base, matrix.base_cases(self.cases))
        self.assertEqual(len(matrix.expand(matrix.prepare(self.dev, None))), 80)
        eval_execution._input(self.root, self.cases)
        for raw in (self.root / "input.jsonl").read_text().splitlines():
            self.assertEqual(set(json.loads(raw)), {"caseId", "question", "scenario", "variant", "anchors"})

    def test_invalid_inputs_fail_before_dispatch(self):
        for extra in ({"scenario":{"answer":"x"}}, {"scenario":{"cohort":2024}}, {"expectedTools":["exec"]},
                      {"anchorKeys":["unknown"]}, {"caseId":"../x"}, {"question":" "}, {"expectedOutcome":"BAD"}):
            with self.subTest(extra=extra), self.assertRaises(ValueError):
                matrix.prepare(self.dev, json.dumps({**json.loads(self.source.splitlines()[0]),**extra}))
        for invalid in ("", self.source*2, '{"caseId":"A","caseId":"B"}', 'null', "[]"):
            with self.assertRaises(ValueError):
                matrix.prepare(self.dev, invalid)
        with self.assertRaises(ValueError):
            self.runs.preflight(dict(dataset="frozen", mode="online", matrix=True))

    def _job(self, cases, limit):
        fp = dict(cases=digest(cases), git="test", models={}, dataset="dev", mode="online",
                  corpus="fixture", rubric="fixture", grader=checksum(UI / "eval_metrics.py"), experiment=checksum(UI / "eval_experiment.py"))
        plan = dict(dataset="dev", mode="online", matrix=True, cases=cases, carry=[], name="测试",
                    maxCalls=90, seconds=60, fp=fp, topic="", parent=None)
        job = self.runs._create(plan)
        rows = [dict(caseId=c["caseId"], status="DONE", outcome="ASK_CLARIFICATION", answer="请补充条件",
                     claims=[], citations=[], variant=c["variant"], skill="", appliedConditions={},
                     metrics=dict(latencyMs=100, calls=3, tokens=None), skillChecks=[]) for c in cases[:limit]]
        write(self.root/job["id"]/"results.jsonl", rows, lines=True)
        self.runs._finish(job, "COMPLETE" if limit==len(cases) else "HALTED", "")
        return job

    def test_one_budget_four_views_and_pairing(self):
        job = self._job(self.cases, 8)
        report = self.runs.describe(job, True)
        self.assertEqual(report["cumulativeCalls"], 24)
        self.assertEqual(set(job["groups"]), set("ABCD"))
        self.assertEqual(report["comparison"]["C"]["calls"], 6)
        self.assertIsNone(report["comparison"]["C"]["meanTokens"])
        self.assertEqual(report["comparison"]["D"]["tools"], dict(n=2,rate=.5))
        self.assertEqual(report["comparison"]["D"]["unsupported"]["n"], 0)
        self.assertIn("四组对照", export_report(report).decode())
        a,b = job["groups"]["A"], job["groups"]["B"]
        self.assertEqual(len(self.runs.pair(a,b)["pairs"]),2)
        self.assertFalse(self.runs._quality(job))
        with self.assertRaises(ValueError):
            self.runs.resume(self.runs.jobs[a], {})

    def test_blind_pair_only_shows_shared_context_and_parent_picks_up_locked_scores(self):
        job = self._job(self.cases, 8)
        ids = job["groups"]
        review = self.runs.pair(ids["C"], ids["D"], review=True)
        for item in self.runs.reviews.view()["items"]:
            self.assertIn("模拟背景", item["question"])
            self.assertNotIn("variant", json.dumps(item))
            self.assertNotIn("expectedSkill", json.dumps(item))
            decision = dict(outcome="ASK_CLARIFICATION", rating="FAIL", tags=["MISSING_EXCEPTION"], support=[])
            self.runs.reviews.save(dict(id=review["id"],itemId=item["id"],decisions=[decision]*2))
        self.runs.lock_review(review)
        report = self.runs.describe(job, True)
        self.assertEqual(report["comparison"]["C"]["failed"],2)
        self.assertEqual(len([r for r in report["rows"] if "MISSING_EXCEPTION" in r["tags"]]),4)
        self.assertIn("MISSING_EXCEPTION", export_report(report).decode())

    def test_final_recall_and_unlabelled_rows_have_independent_denominators(self):
        row = dict(status="DONE", verdict="PENDING", reranked=["miss"], effectiveTop8=["hit"],
                   goldKeys=["hit"], diagnostics={}, metrics={}, appliedConditions={})
        data = matrix.measure([row, dict(row, expectedConditions={}, expectedTools=[], expectedSkill="")])
        self.assertEqual(data["recallAt8"],dict(n=2,rate=1))
        self.assertEqual(data["conditions"],dict(n=1,rate=1))
        self.assertEqual(data["tools"],dict(n=1,rate=1))
        self.assertIsNone(data["citations"]["rate"])

    def test_partial_run_retains_exact_scenarios(self):
        job = self._job(self.cases, 3)
        self.assertNotIn("groups", job)
        with patch.object(eval_execution, "check", side_effect=ValueError("stop")) as check:
            self.assertFalse(self.runs.resume(job, {})["ready"])
            self.assertEqual(check.call_args.kwargs["saved"], self.cases)
            self.assertEqual(len(check.call_args.args[4]),3)
