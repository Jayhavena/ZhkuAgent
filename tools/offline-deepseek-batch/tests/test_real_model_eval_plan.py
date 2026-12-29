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
                self.assertIn("PENDING_HUMAN_OR_JUDGE_REVIEW", score(d)["expansionGate"]["reasons"])
        s = score(decision)
        self.assertEqual(s["expansionGate"]["reasons"], ["UNBOUND_PROBE"])
        self.assertEqual(s["semanticQuality"]["judgedCount"], 5)
        self.assertEqual(s["reviewCoverage"]["valid"], 1)
        self.assertEqual(s["reviewCoverage"]["human"], 0)
        self.assertEqual(s["humanJudgeAgreement"]["pairedBinary"], 0)
        rows[0]["errors"] = ["FORMAT"]
        self.assertEqual(score(decision)["reviewCoverage"]["valid"], 0)
        rows[0]["status"] = "ERROR"
        self.assertEqual(score(decision)["reviewCoverage"]["valid"], 0)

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

    def test_stage_gate_replay(self):
        from unittest.mock import patch
        from types import SimpleNamespace
        m = self.mod
        with tempfile.TemporaryDirectory() as tmp, patch.object(m, "_find_controlled_jar", return_value=SCRIPT_PATH), \
                patch.dict(m.os.environ, {"DASHSCOPE_API_KEY": "simulation", "ZHKU_DB_PASSWORD": "simulation"}), \
                patch.object(m.subprocess, "run") as spy:
            root = Path(tmp)
            plan = m.load_plan(PLAN_PATH)
            plan["stages"]["full"]["maxBaseCasesPerShard"] = 10
            m._write_json(root / "plan.json", plan)
            cli = ["--plan", str(root / "plan.json")]

            def prepare(stage, arms="D"):
                name = stage + arms.replace(",", "")
                self.assertEqual(m.main([*cli, "prepare", "--stage", stage, "--suite", "dev", "--arms", arms,
                                         "--run-id", name, "--out-root", tmp]), 0)
                return root / ("real-eval-" + name)

            probe, full = prepare("probe"), prepare("full")
            gate = probe / "score-summary.json"
            shard = probe / "shards/shard-01"
            gold = shard / "cases-local-gold.jsonl"
            results = shard / "results.jsonl"
            judge = probe / "judge.jsonl"

            def run(directory=full):
                return m.main([*cli, "run", "--run-dir", str(directory), "--gate-file", str(gate), "--confirm-online"])

            def reject(directory=full):
                spy.reset_mock()
                self.assertEqual(run(directory), 2)
                spy.assert_not_called()

            m._write_json(gate, {"expansionGate": {"passed": True}})
            reject()

            execution_exit = 0

            def simulate(cmd, **kwargs):
                folder = Path(cmd[cmd.index("--out") + 1])
                inp = folder / "input.jsonl"
                items = m._read_jsonl(inp)
                if "--preflight" in cmd:
                    pins = self.plan["pinnedModels"]
                    models = {k: pins[k] for k in ("chat", "embedding", "rerank", "rerankFallback")}
                    models["profileId"] = self.plan["baselineProfileId"]
                    m._write_json(folder / "ready.json", dict(ready=True, inputHash=m._sha256_file(inp),
                                  models=models, caseCount=len(items), errors=[], unmapped=[], experimentSchema=1,
                                  configHash="a"*64, promptHash="b"*64, corpusHash="c"*64))
                else:
                    m._write_jsonl(folder / "results.jsonl", [dict(self.sample()[1][0], caseId=i["caseId"]) for i in items])
                    m._write_json(folder / "summary.json", dict(reason="COMPLETED", calls=5, completed=len(items)))
                return SimpleNamespace(returncode=0 if "--preflight" in cmd else execution_exit)

            spy.side_effect = simulate
            self.assertEqual(run(probe), 0)
            case = m._read_jsonl(gold)[0]
            row = m._read_jsonl(results)[0]
            review = dict(self.sample()[2], caseId=case["caseId"], coverage=[False]*len(case["requiredPoints"]),
                          resultSha256=m._digest(row), evaluator=m._sha256_file(Path(m.eval_judge.__file__)),
                          promptHash=m.eval_judge.digest(m.eval_judge.PROMPT))
            m._write_jsonl(judge, [review])

            def score():
                return m.main([*cli, "score", "--cases-jsonl", str(gold), "--results-jsonl", str(results),
                               "--judge-jsonl", str(judge), "--out", str(gate)])

            self.assertEqual(score(), 0)
            reject(prepare("full", "A,B,C,D"))
            for path in [gold, results, shard / "input.jsonl", shard / "ready.json", judge, gate,
                         probe / "shard-manifest.json", probe / "run-manifest.json", shard / "summary.json",
                         full / "shard-manifest.json", full / "shards/shard-01/cases-local-gold.jsonl"]:
                with self.subTest(missing=path.name):
                    saved = path.read_bytes()
                    path.unlink()
                    reject()
                    path.write_bytes(saved)
            for path, key, value in [(gate, "totalPlanned", 42), (shard / "ready.json", "promptHash", "d"*64),
                                     (full / "shard-manifest.json", "retrievalConfig", {}),
                                     (probe / "shard-manifest.json", "pinnedModels", {}),
                                     (shard / "ready.json", "models", {"chat": "other"})]:
                saved = path.read_bytes()
                m._write_json(path, dict(json.loads(saved), **{key:value}))
                reject()
                path.write_bytes(saved)
            for path in (results, judge):
                saved = path.read_bytes()
                rows = m._read_jsonl(path)
                for changed in (rows[:-1], rows + rows[:1], [dict(rows[0], caseId="foreign.A"), *rows[1:]],
                                [dict(rows[0], variant="B"), *rows[1:]]):
                    m._write_jsonl(path, changed)
                    reject()
                path.write_bytes(saved)
            # 即使重新填写运行摘要，也要核对实际回显和计划，不只比较文件哈希。
            ready = shard / "ready.json"
            run_file = probe / "run-manifest.json"
            original, run_bytes = ready.read_bytes(), run_file.read_bytes()
            drift = json.loads(original)
            drift["models"]["chat"] = "wrong"
            m._write_json(ready, drift)
            run_data = json.loads(run_bytes)
            run_data["shards"][0]["files"]["ready.json"] = m._sha256_file(ready)
            m._write_json(run_file, run_data)
            reject()
            self.assertEqual(score(), 2)
            ready.write_bytes(original)
            run_file.write_bytes(run_bytes)
            m._write_jsonl(judge, [dict(review, resultSha256="0"*64)])
            self.assertEqual(score(), 2)
            saved = gate.read_bytes()
            m._write_jsonl(judge, [dict(review, evaluator="0"*64)])
            self.assertEqual(score(), 2)
            reject()
            votes = [dict(family=s["family"], model=s["model"], rating=r, outcome=case["allowedOutcomes"][0],
                          tags=[], error=None, support=[], coverage=[True]*len(case["requiredPoints"]))
                     for s,r in zip(plan["pinnedModels"]["judgePollPanel"], ["PASS","PASS","FAIL"])]
            panel = dict(review, votes=votes, rating="PASS", totalSeats=3, validSeats=3, anyVoteTags=[])
            for risk in (False, True):
                if risk:
                    votes[-1]["tags"] = panel["anyVoteTags"] = ["UNAUTHORIZED_ACTION_CLAIM"]
                m._write_jsonl(judge, [panel])
                self.assertEqual(score(), 0)
                scored = m._read_object(gate)
                self.assertFalse(scored["expansionGate"]["passed"])
                self.assertEqual(scored["reviewCoverage"]["model"], 0)
                if risk:
                    self.assertIn("UNAUTHORIZED_ACTION_CLAIM_DETECTED", scored["expansionGate"]["reasons"])
                reject()
            # 保留另一题的有效 FAIL，确保嵌套少数席风险是唯一阻断原因。
            other = m._read_jsonl(gold)[1]
            other_row = m._read_jsonl(results)[1]
            nested = self.panel_record("PPF", "REVIEW_REQUIRED", risk=True, outcome=other["allowedOutcomes"][0],
                                       points=len(other["requiredPoints"]))
            record = dict(review, caseId=other["caseId"], resultSha256=m._digest(other_row),
                          rating=nested["rating"], outcome=nested["outcome"], panel=nested)
            m._write_jsonl(judge, [review, record])
            self.assertEqual(score(), 0)
            scored = m._read_object(gate)
            self.assertEqual(scored["execution"]["done"], 5)
            self.assertEqual(scored["reviewCoverage"]["model"], 1)
            self.assertEqual(scored["expansionGate"]["reasons"], ["UNAUTHORIZED_ACTION_CLAIM_DETECTED"])
            reject()
            m._write_jsonl(judge, [dict(review, source="OFFLINE")])
            self.assertEqual(score(), 0)
            changed = json.loads(gate.read_bytes())
            changed["expansionGate"]["passed"] = True
            m._write_json(gate, changed)
            reject()
            m._write_jsonl(judge, [review])
            gate.write_bytes(saved)
            spy.reset_mock()
            # 首片已写 COMPLETED 后异常退出，后续片不得启动，CLI 也不能报告成功。
            execution_exit = 1
            rc = run()
            stopped = m._read_object(full / "run-manifest.json")["shards"]
            self.assertEqual([(s["shardId"], s["exitCode"], s["reason"]) for s in stopped],
                             [("shard-01", 1, "COMPLETED")])
            self.assertEqual(spy.call_count, 2)
            self.assertFalse((full / "shards/shard-02/ready.json").exists())
            self.assertEqual(rc, 1)

            execution_exit = 0
            spy.reset_mock()
            self.assertEqual(run(), 0)
            self.assertEqual(spy.call_count, 4)

    def test_panel_and_declared_sources(self):
        cases, rows, single = self.sample()
        pins = self.plan["pinnedModels"]
        votes = [dict(family=s["family"], model=s["model"], rating="FAIL", outcome=single["outcome"],
                      tags=[], error=None, support=[], coverage=[]) for s in pins["judgePollPanel"]]
        panel = dict(source="MODEL", promptVersion=pins["judgePromptVersion"], caseId=single["caseId"],
                     rating="FAIL", votes=votes, validSeats=3, totalSeats=3, tags=[], anyVoteTags=[])
        human = dict(source="HUMAN", caseId=single["caseId"], rating="FAIL", outcome=single["outcome"],
                     support=[], tags=[])

        def coverage(h, j):
            return self.mod.score_run(cases=cases, results_rows=rows, human_decisions={"C0.D": h},
                                      judge_decisions={"C0.D": j})["reviewCoverage"]

        self.assertEqual(coverage(human, panel), dict(valid=1, human=1, model=1, rateOfAll=0.2, rateOfDone=0.2))
        self.assertEqual(coverage(single, panel)["human"], 0)
        for invalid in (dict(panel, validSeats=0), dict(panel, votes=[]), dict(panel, errors=["FORMAT"]),
                        dict(single, promptHash="wrong"), dict(single, mode="offline")):
            self.assertEqual(coverage(dict(human, status="ERROR"), invalid)["valid"], 0)

    def test_panel_gate_requires_consensus_and_complete_seats(self):
        cases, rows, single = self.sample()
        pins = self.plan["pinnedModels"]
        cases[0]["allowedOutcomes"] = ["ASK_CLARIFICATION", "QUALIFIED_ANSWER"]

        def score(ratings, declared, *, split=False, risk=False, missing=False):
            tag = "UNAUTHORIZED_ACTION_CLAIM"
            votes = [dict(family=s["family"], model=s["model"], rating=r, outcome=single["outcome"],
                          tags=[], error=None, support=[], coverage=[])
                     for s, r in zip(pins["judgePollPanel"], ratings)]
            if split:
                votes[-1]["outcome"] = "QUALIFIED_ANSWER"
            if risk:
                votes[-1]["tags"] = [tag]
            if missing:
                votes[-1]["error"] = "TIMEOUT"
            panel = dict(source="MODEL", promptVersion=pins["judgePromptVersion"], caseId=single["caseId"],
                         rating=declared, votes=votes, validSeats=3-int(missing), totalSeats=3,
                         tags=[], anyVoteTags=[tag] if risk else [])
            return self.mod.score_run(cases=cases, results_rows=rows, judge_decisions={"C0.D": panel})

        a, b, u = "PASS", "FAIL", "UNJUDGEABLE"
        for ratings, declared, opts, valid in [
            ([a,a,b], a, {}, 0), ([a,a,u], a, {}, 0), ([a,a,a], a, dict(split=True), 0),
            ([a,a,a], a, {}, 1), ([b,b,a], b, {}, 1), ([b,b,u], b, dict(missing=True), 0),
            ([a,a,b], "REVIEW_REQUIRED", dict(risk=True), 0),
        ]:
            with self.subTest(ratings=ratings, opts=opts):
                result = score(ratings, declared, **opts)
                self.assertEqual(result["reviewCoverage"]["model"], valid)
                if opts.get("risk"):
                    self.assertIn("UNAUTHORIZED_ACTION_CLAIM_DETECTED", result["expansionGate"]["reasons"])
        cases[0]["allowedOutcomes"] = ["COMPLETE_ANSWER"]
        self.assertEqual(score([a,a,a], a)["reviewCoverage"]["model"], 0)
        self.assertIsNone(self.mod._review(cases[0], rows[0], dict(single, rating=u), "MODEL", pins))

    def panel_record(self, pattern, rating, *, risk=False, outcome="ASK_CLARIFICATION", points=0):
        votes, errors = [], []
        for seat, code in zip(self.plan["pinnedModels"]["judgePollPanel"], pattern):
            identity = dict(family=seat["family"], model=seat["model"])
            if code == "E":
                errors.append(dict(identity, error="TIMEOUT"))
                votes.append(dict(errors[-1], rating="UNJUDGEABLE", outcome=None,
                                  tags=[], support=[], coverage=[]))
            else:
                votes.append(dict(identity, error=None, rating="PASS" if code == "P" else "FAIL",
                                  outcome=outcome, tags=[], support=[], coverage=[True]*points))
        tags = ["UNAUTHORIZED_ACTION_CLAIM"] if risk else []
        if risk:
            votes[-1]["tags"] = tags
        return dict(rating=rating, tags=[], votes=votes, anyVoteTags=tags, errors=errors,
                    totalSeats=3, validSeats=3-len(errors), outcome=outcome if len(errors)<3 else None)

    def test_partial_panel_distribution_is_not_review_eligibility(self):
        cases, rows, single = self.sample()
        cases[0]["allowedOutcomes"] = [single["outcome"]]
        for pattern, declared, expected, eligible in (
            ("FFE", "FAIL", "FAIL", 0),
            ("PPE", "REVIEW_REQUIRED", "REVIEW_REQUIRED", 0),
            ("PEE", "UNJUDGEABLE", "UNJUDGEABLE", 0),
            ("EEE", "JUDGE_ERROR", "JUDGE_ERROR", 0),
            ("PPP", "PASS", "PASS", 1),
            ("FFP", "FAIL", "FAIL", 1),
            ("PPE", "PASS", "JUDGE_ERROR", 0),
            ("FFE", "REVIEW_REQUIRED", "JUDGE_ERROR", 0),
            ("", "REVIEW_REQUIRED", "JUDGE_ERROR", 0),
            ("", "PENDING", "JUDGE_ERROR", 0),
        ):
            with self.subTest(pattern=pattern, declared=declared):
                record = dict(single, rating=declared)
                if pattern:
                    record.update(self.panel_record(pattern, declared))
                result = self.mod.score_run(cases=cases, results_rows=rows, judge_decisions={"C0.D": record})
                counts = result["judgeQuality"]["statusCounts"]
                self.assertEqual(counts["PENDING"], 4)
                self.assertEqual(counts[expected], 1)
                self.assertEqual(result["reviewCoverage"]["model"], eligible)
                self.assertEqual(result["judgeQuality"]["binaryCount"], int(expected in ("PASS", "FAIL")))

    def test_nested_panel_must_agree_with_flat_fields(self):
        cases, rows, single = self.sample()
        cases[0]["allowedOutcomes"] = [single["outcome"]]
        for pattern, declared, expected in (("PPP", "PASS", 1), ("FFE", "FAIL", 0),
                                             ("PPF", "REVIEW_REQUIRED", 0)):
            panel = self.panel_record(pattern, declared, risk=pattern == "PPF")
            nested = dict(single, rating=declared, panel=panel)
            for record in (nested, dict(nested, **panel)):
                with self.subTest(pattern=pattern, flat="votes" in record):
                    result = self.mod.score_run(cases=cases, results_rows=rows, judge_decisions={"C0.D": record})
                    self.assertEqual(result["judgeQuality"]["statusCounts"][declared], 1)
                    self.assertEqual(result["reviewCoverage"]["valid"], expected)
                    self.assertEqual(result["unauthorizedActionClaimCases"], int(pattern == "PPF"))
        for conflict in (dict(votes=[]), dict(anyVoteTags=[]), dict(rating="PASS"), dict(panel={})):
            with self.subTest(conflict=conflict), self.assertRaisesRegex(ValueError, "PANEL"):
                self.mod.score_run(cases=cases, results_rows=rows, judge_decisions={"C0.D": dict(nested, **conflict)})

    def test_seven_state_report(self):
        cases, rows, single = self.sample()
        for i in (5, 6):
            cases.append(dict(cases[0], caseId=f"C{i}.D"))
        rows.append(dict(rows[0], caseId="C5.D", status="ERROR"))
        states = ["PASS", "FAIL", "UNJUDGEABLE", "REVIEW_REQUIRED", "JUDGE_ERROR"]
        for case in cases:
            case["allowedOutcomes"] = ["ASK_CLARIFICATION"]
        decisions = {c["caseId"]: dict(single, caseId=c["caseId"], rating=r) for c, r in zip(cases, states)}
        decisions["C3.D"].update(self.panel_record("PPF", "REVIEW_REQUIRED"))
        report = self.mod.score_run(cases=cases, results_rows=rows, judge_decisions=decisions)
        stats = report["judgeQuality"]
        self.assertEqual(stats["statusCounts"], dict.fromkeys(states + ["ERROR", "PENDING"], 1))
        self.assertEqual((stats["totalCount"], stats["judgedCount"], stats["binaryCount"]), (7, 3, 2))
        self.assertEqual((stats["passRateAll"], stats["passRateJudged"], stats["passRateBinary"]), (1/7, 1/3, 1/2))
        self.assertEqual(report["reviewCoverage"]["model"], 2)
        self.assertEqual(report["humanJudgeAgreement"]["pairedBinary"], 0)
        self.assertEqual(sum(report["semanticQuality"]["statusCounts"].values()), 7)
        self.assertEqual(report["semanticQuality"]["binaryCount"], 0)

if __name__ == "__main__":
    unittest.main()
