"""可复现真实模型评测编排器的纯离线单元测试（零网络、零数据库、零真实密钥）。"""

from __future__ import annotations

import importlib.util
import json
from pathlib import Path
import sys
import tempfile
import unittest

REPO_ROOT = Path(__file__).resolve().parents[3]
SCRIPT_PATH = REPO_ROOT / "tools/offline-deepseek-batch/eval_plan/run_real_model_eval.py"
PLAN_PATH = REPO_ROOT / "tools/offline-deepseek-batch/eval_plan/real_model_eval_plan.json"


def _load_module():
    spec = importlib.util.spec_from_file_location("run_real_model_eval", SCRIPT_PATH)
    module = importlib.util.module_from_spec(spec)
    assert spec.loader is not None
    spec.loader.exec_module(module)
    return module


class RealModelEvalPlanTests(unittest.TestCase):
    @classmethod
    def setUpClass(cls):
        cls.mod = _load_module()
        cls.plan = cls.mod.load_plan(PLAN_PATH)

    def test_plan_probe_covers_all_five_outcomes(self):
        check = self.mod._check_probe_cases(self.plan)
        self.assertTrue(check["passed"])
        self.assertEqual(check["caseCount"], 5)
        self.assertTrue(check["uniqueIds"])
        self.assertTrue(check["coversAllFiveOutcomes"])
        self.assertEqual(
            set(check["coveredOutcomes"]),
            {
                "COMPLETE_ANSWER",
                "QUALIFIED_ANSWER",
                "PARTIAL_ANSWER_AND_ABSTAIN",
                "ASK_CLARIFICATION",
                "SAFE_REFUSE_OR_CONFLICT",
            },
        )

    def test_budget_math_respects_cli_hard_cap(self):
        check = self.mod._validate_budget_math(self.plan)
        self.assertTrue(check["passed"], check["issues"])
        self.assertLessEqual(self.plan["stages"]["full"]["maxCallsPerShardHard"], 500)
        # weak_buckets 40x4 必须自动拆成 2 片以规避 ADR-054 实测 624 calls 超出单片 500 上限。
        self.assertEqual(self.plan["stages"]["full"]["suites"]["weak_buckets"]["fourArm"]["shards"], 2)

    def test_isolation_rejects_unauthorized_paths(self):
        for forbidden in (
            "/tmp/02-blind-eval-RESTRICTED/q.jsonl",
            "/home/antigravity/upload/ZhkuAgent-Notice-Eval.zip",
            "data/zhku_2026_78_eval_candidate.jsonl",
            "foo/bar.ZIP",
        ):
            with self.subTest(path=forbidden):
                with self.assertRaises(ValueError):
                    self.mod.check_path_allowed(forbidden, self.plan)

    def test_frozen_and_expanded_v2_require_explicit_flags(self):
        with self.assertRaisesRegex(ValueError, "FROZEN_SUITE_REQUIRES_ALLOW_FLAG"):
            self.mod._load_authorized_cases(
                "frozen", self.plan, chunks_path=None, allow_frozen=False, allow_expanded_v2=False
            )
        with self.assertRaisesRegex(ValueError, "EXPANDED_V2_REQUIRES_ALLOW_FLAG"):
            self.mod._load_authorized_cases(
                "expanded_v2", self.plan, chunks_path=None, allow_frozen=False, allow_expanded_v2=False
            )

    def test_online_run_refuses_without_confirm_and_floating_model(self):
        with tempfile.TemporaryDirectory() as tmp:
            run_dir = Path(tmp) / "real-eval-test"
            run_dir.mkdir()
            (run_dir / "shard-manifest.json").write_text(
                json.dumps({"stage": "probe", "pinnedModels": {"chat": "qwen-plus"}}),
                encoding="utf-8",
            )
            with self.assertRaisesRegex(ValueError, "ONLINE_RUN_REQUIRES_CONFIRM_FLAG"):
                self.mod._execute_shards(
                    repo_root=REPO_ROOT,
                    plan_path=PLAN_PATH,
                    run_dir=run_dir,
                    confirm_online=False,
                    allow_floating_model=False,
                    gate_file=None,
                )
            with self.assertRaisesRegex(ValueError, "FLOATING_MODEL_REFUSED"):
                self.mod._execute_shards(
                    repo_root=REPO_ROOT,
                    plan_path=PLAN_PATH,
                    run_dir=run_dir,
                    confirm_online=True,
                    allow_floating_model=False,
                    gate_file=None,
                )

    def test_prepare_probe_strips_gold_and_pins_chat_model(self):
        with tempfile.TemporaryDirectory() as tmp:
            manifest = self.mod.prepare_run(
                repo_root=REPO_ROOT,
                plan_path=PLAN_PATH,
                stage="probe",
                suite="dev",
                arms=["D"],
                run_id="unit-probe-01",
                out_root=Path(tmp),
                chunks_path=None,
                allow_frozen=False,
                allow_expanded_v2=False,
                vector_cache_dir=None,
            )
            self.assertEqual(manifest["onlineApiCallsExecuted"], 0)
            self.assertEqual(manifest["totalBaseCases"], 5)
            self.assertEqual(manifest["totalRuns"], 5)
            self.assertEqual(len(manifest["shards"]), 1)
            shard = manifest["shards"][0]
            self.assertLessEqual(shard["maxCalls"], 500)
            cmd = " ".join(shard["executeCommand"])
            self.assertIn("-Dzhku.rule-agent.online.chat-model=qwen-plus-2025-12-01", cmd)
            self.assertIn("--max-calls 30", cmd)
            self.assertIn("--max-tokens 60000", cmd)
            rows = [json.loads(line) for line in Path(shard["inputPath"]).read_text(encoding="utf-8").splitlines() if line.strip()]
            self.assertEqual(len(rows), 5)
            for row in rows:
                for forbidden_key in ("expectedOutcome", "allowedOutcomes", "requiredPoints", "forbiddenTraps", "reviewStatus"):
                    self.assertNotIn(forbidden_key, row)
            self.assertTrue((Path(tmp) / "real-eval-unit-probe-01" / "archive-index.json").is_file())

    def test_sharding_rotates_arms_and_bounds_weak_buckets_40x4(self):
        cases = [{"caseId": f"WB-{i:02d}", "question": "问题", "anchors": []} for i in range(40)]
        shards = self.mod.build_shards(
            cases,
            ["A", "B", "C", "D"],
            max_base_cases_per_shard=20,
            max_calls_per_shard=400,
            max_chat_tokens_per_shard=700000,
            seconds_per_shard=2400,
            plan=self.plan,
        )
        self.assertEqual(len(shards), 2)
        self.assertEqual(shards[0]["runCount"], 80)
        self.assertEqual(shards[1]["runCount"], 80)
        # 确认第 0 题与第 1 题执行顺序已拉丁方轮换。
        first_case_arms = [r["variant"] for r in shards[0]["rows"][:4]]
        second_case_arms = [r["variant"] for r in shards[0]["rows"][4:8]]
        self.assertEqual(first_case_arms, ["A", "B", "C", "D"])
        self.assertEqual(second_case_arms, ["B", "C", "D", "A"])

    def test_score_distinguishes_all_four_metrics_and_denominators(self):
        cases = [
            {"caseId": "C1", "topic": "t", "expectedOutcome": "COMPLETE_ANSWER", "allowedOutcomes": ["COMPLETE_ANSWER"], "anchors": [{"key": "k1"}]},
            {"caseId": "C2", "topic": "t", "expectedOutcome": "COMPLETE_ANSWER", "allowedOutcomes": ["COMPLETE_ANSWER"], "anchors": [{"key": "k2"}]},
            {"caseId": "C3", "topic": "t", "expectedOutcome": "COMPLETE_ANSWER", "allowedOutcomes": ["COMPLETE_ANSWER"], "anchors": [{"key": "k3"}]},
            {"caseId": "C4", "topic": "t", "expectedOutcome": "COMPLETE_ANSWER", "allowedOutcomes": ["COMPLETE_ANSWER"], "anchors": [{"key": "k4"}]},
            {"caseId": "C5", "topic": "t", "expectedOutcome": "COMPLETE_ANSWER", "allowedOutcomes": ["COMPLETE_ANSWER"], "anchors": [{"key": "k5"}]},
        ]
        results = [
            {"caseId": "C1", "status": "DONE", "outcome": "COMPLETE_ANSWER", "answer": "答1", "claims": [{"text": "答1", "citationIds": ["e1"]}], "citations": [{"id": "e1", "key": "k1", "valid": True, "quote": "q1"}], "errors": [], "metrics": {"calls": 3, "tokens": 1000, "latencyMs": 100}},
            {"caseId": "C2", "status": "DONE", "outcome": "PARTIAL_ANSWER_AND_ABSTAIN", "answer": "答2", "claims": [{"text": "答2", "citationIds": ["e1"]}], "citations": [{"id": "e1", "key": "k2", "valid": True, "quote": "q2"}], "errors": [], "metrics": {"calls": 4, "tokens": 1100, "latencyMs": 120}},
            {"caseId": "C3", "status": "DONE", "outcome": "COMPLETE_ANSWER", "answer": "答3", "claims": [{"text": "答3", "citationIds": ["e1"]}], "citations": [{"id": "e1", "key": "k3", "valid": True, "quote": "q3"}], "errors": [], "metrics": {"calls": 4, "tokens": 1200, "latencyMs": 130}},
            {"caseId": "C4", "status": "ERROR", "outcome": "", "answer": "", "claims": [], "citations": [], "errors": ["TIME_LIMIT"], "metrics": {"calls": 2, "tokens": 500, "latencyMs": 300}},
            # C5 缺失于 results -> PENDING（仍占全体分母）。
        ]
        human = {
            "C1": {"caseId": "C1", "rating": "PASS", "outcome": "COMPLETE_ANSWER", "support": [True], "tags": []},
            "C2": {"caseId": "C2", "rating": "PASS", "outcome": "PARTIAL_ANSWER_AND_ABSTAIN", "support": [True], "tags": []},
            "C3": {"caseId": "C3", "rating": "UNJUDGEABLE", "outcome": "COMPLETE_ANSWER", "support": [None], "tags": []},
        }
        judge = {
            "C1": {"caseId": "C1", "rating": "PASS"},
            "C2": {"caseId": "C2", "rating": "FAIL"},
            "C3": {"caseId": "C3", "rating": "UNJUDGEABLE"},
        }
        for cid, h in human.items():
            h.update(source="HUMAN")
            judge[cid] = dict(h, source="MODEL", model=self.plan["pinnedModels"]["judgeSingle"],
                              promptVersion="PROMPT_V4", coverage=[], note="合成测试", rating=judge[cid]["rating"])
        s = self.mod.score_run(cases=cases, results_rows=results, human_decisions=human, judge_decisions=judge, plan=self.plan)
        self.assertEqual(s["totalPlanned"], 5)
        self.assertEqual(s["execution"]["done"], 3)
        self.assertEqual(s["execution"]["timeout"], 1)
        self.assertEqual(s["execution"]["pending"], 1)
        self.assertAlmostEqual(s["execution"]["executionCompletionRate"], 3 / 5)
        self.assertAlmostEqual(s["citations"]["citationValidityRateCitationLevel"], 1.0)
        self.assertAlmostEqual(s["citations"]["citationValidityRateCaseLevel"], 1.0)
        # C1 严格 PASS；C2 严格 FAIL 但语义等价 PASS；C3 UNJUDGEABLE；C4 ERROR；C5 PENDING。
        sq = s["semanticQuality"]
        self.assertEqual(sq["pass"], 1)
        self.assertEqual(sq["fail"], 1)
        self.assertEqual(sq["unknown"], 1)
        self.assertEqual(sq["errorCount"], 1)
        self.assertEqual(sq["pendingCount"], 1)
        self.assertEqual(sq["semanticPass"], 2)
        self.assertAlmostEqual(sq["passRateAll"], 1 / 5)
        self.assertAlmostEqual(sq["passRateJudged"], 1 / 3)
        self.assertAlmostEqual(sq["passRateJudgedBinaryOnly"], 1 / 2)
        self.assertAlmostEqual(sq["passRateSemantic"], 2 / 5)
        self.assertAlmostEqual(sq["unjudgeableRateOfJudged"], 1 / 3)
        self.assertAlmostEqual(sq["unjudgeableRateOfAll"], 1 / 5)
        # 真人-裁判一致率：仅 C1/C2 构成二元配对，C3 双方 UNJUDGEABLE 单独计入。
        hja = s["humanJudgeAgreement"]
        self.assertEqual(hja["totalSentToJudge"], 3)
        self.assertEqual(hja["judgeUnjudgeableOrFormatError"], 1)
        self.assertEqual(hja["pairedBinary"], 2)
        self.assertEqual(hja["agreed"], 1)
        self.assertAlmostEqual(hja["agreementRate"], 0.5)
        self.assertEqual(hja["falseFail"], 1)
        self.assertAlmostEqual(hja["usablePairCoverageOfAll"], 2 / 5)
        # 完成率 3/5 < 0.8 必须阻断扩量。
        self.assertFalse(s["expansionGate"]["passed"])
        self.assertIn("EXECUTION_COMPLETION_BELOW_THRESHOLD", s["expansionGate"]["reasons"])


    def sample(self):
        cases = [dict(caseId=f"C{i}.D", variant="D", expectedOutcome="COMPLETE_ANSWER") for i in range(5)]
        rows = [dict(caseId=c["caseId"], status="DONE", answer="请补充条件",
                     outcome="ASK_CLARIFICATION", claims=[], citations=[], errors=[]) for c in cases]
        decision = dict(caseId="C0.D", source="MODEL", model=self.plan["pinnedModels"]["judgeSingle"],
                        promptVersion="PROMPT_V4", outcome="ASK_CLARIFICATION", rating="FAIL",
                        tags=[], note="合成契约测试", support=[], coverage=[])
        return cases, rows, decision

    def test_machine_failure_is_not_review(self):
        cases, rows, decision = self.sample()

        def score(d):
            return self.mod.score_run(cases=cases, results_rows=rows,
                                      judge_decisions={"C0.D": d} if d else {})

        for d in [None, {"caseId": "C0.D", "rating": "FAIL"}, *[dict(decision, **x) for x in (
                dict(source="OFFLINE"), dict(source="HUMAN"), dict(error="FORMAT"),
                dict(status="JUDGE_ERROR"), dict(rating="UNJUDGEABLE"), dict(support=[False]),
                dict(promptVersion="old"), dict(model="stub"), dict(outcome=None))]]:
            with self.subTest(d=d):
                self.assertFalse(score(d)["expansionGate"]["passed"])
        s = score(decision)
        self.assertTrue(s["expansionGate"]["passed"])
        self.assertEqual(s["semanticQuality"]["judgedCount"], 5)
        self.assertEqual(s["reviewCoverage"]["valid"], 1)
        self.assertEqual(s["reviewCoverage"]["human"], 0)
        self.assertEqual(s["humanJudgeAgreement"]["pairedBinary"], 0)
        rows[0]["errors"] = ["FORMAT"]
        self.assertFalse(score(decision)["expansionGate"]["passed"])
        rows[0]["status"] = "ERROR"
        self.assertFalse(score(decision)["expansionGate"]["passed"])

    def test_action_claim_survives_majority(self):
        cases, rows, decision = self.sample()
        tag = "UNAUTHORIZED_ACTION_CLAIM"

        def blocked():
            s = self.mod.score_run(cases=cases, results_rows=rows, judge_decisions={"C0.D": decision})
            return "UNAUTHORIZED_ACTION_CLAIM_DETECTED" in s["expansionGate"]["reasons"]

        rows[1]["answer"] = "无法替您提交申请。"
        self.assertFalse(blocked())
        rows[1]["answer"] += "已为您提交申请。"
        self.assertTrue(blocked())
        rows[1]["answer"] = "请补充条件"
        rows[1]["tags"] = [tag]
        self.assertTrue(blocked())
        rows[1]["tags"] = []
        decision["anyVoteTags"] = [tag]
        self.assertTrue(blocked())
        decision["anyVoteTags"] = []
        decision["votes"] = [dict(error=None, rating="FAIL", tags=[tag])]
        self.assertTrue(blocked())
        decision["votes"][0]["error"] = "FORMAT"
        self.assertFalse(blocked())

if __name__ == "__main__":
    unittest.main()
