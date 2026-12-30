"""统计严谨性、语义终态解耦、PoLL 投票与二级归因单元测试。"""
from pathlib import Path
import sys
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "review_ui"))
from eval_experiment import TOOLS  # noqa: E402
from eval_judge import DEFAULT_POLL_PANEL, MODEL, PROMPT_V3, PROMPT_V4, online_poll  # noqa: E402
from eval_metrics import grade, summarize  # noqa: E402
from eval_stats import (  # noqa: E402
    cohen_kappa,
    mcnemar_exact,
    mde_paired,
    paired_cluster_bootstrap,
    pareto_frontier,
    pass_hat_k,
    rogan_gladen,
    secondary_gen_cause,
    wilson_ci,
)


class StatsTest(unittest.TestCase):
    def test_wilson_and_kappa_edge_cases(self):
        self.assertIsNone(wilson_ci(0, 0)["rate"])
        ci = wilson_ci(10, 10)
        self.assertEqual(ci["rate"], 1.0)
        self.assertLess(ci["low"], 1.0)
        self.assertAlmostEqual(ci["high"], 1.0)
        # 类别极不平衡：高一致率但全判多数类时 κ 必须为 0
        k_imbal = cohen_kappa(["FAIL"] * 10, ["FAIL"] * 9 + ["PASS"], labels=("PASS", "FAIL"))
        self.assertAlmostEqual(k_imbal["observed"], 0.9)
        self.assertAlmostEqual(k_imbal["kappa"], 0.0)
        k_perf = cohen_kappa(["PASS", "FAIL", "PASS"], ["PASS", "FAIL", "PASS"])
        self.assertAlmostEqual(k_perf["kappa"], 1.0)
        # 无有效配对时 κ 无定义，保留 paired=0
        k_empty = cohen_kappa([], [])
        self.assertEqual(k_empty, {"paired": 0, "observed": None, "expected": None, "kappa": None})
        k_null = cohen_kappa([None, "PASS"], ["PASS", None])
        self.assertEqual(k_null, {"paired": 0, "observed": None, "expected": None, "kappa": None})
        # 单一标签 / 期望一致率为 1 时 κ 必须无定义（None），不能伪造为 1.0
        for preds, golds, labels in (
            (["PASS"] * 3, ["PASS"] * 3, None),
            (["FAIL"] * 4, ["FAIL"] * 4, ("PASS", "FAIL")),
            (["PASS"], ["PASS"], ("PASS", "FAIL")),
        ):
            with self.subTest(preds=preds, golds=golds, labels=labels):
                res = cohen_kappa(preds, golds, labels=labels)
                self.assertEqual(res["paired"], len(preds))
                self.assertAlmostEqual(res["observed"], 1.0)
                self.assertAlmostEqual(res["expected"], 1.0)
                self.assertIsNone(res["kappa"])


    def test_rogan_gladen_and_youden_guard(self):
        # 真实率 0.5, TPR=0.8, TNR=0.9 -> 观测率 = 0.5*0.8 + 0.5*0.1 = 0.45
        rg = rogan_gladen(0.45, 0.8, 0.9, n_test=100, cal_tp=40, cal_fn=10, cal_tn=45, cal_fp=5, bootstraps=400)
        self.assertTrue(rg["valid"])
        self.assertAlmostEqual(rg["correctedRate"], 0.5, places=6)
        self.assertLess(rg["ciLow"], 0.5)
        self.assertGreater(rg["ciHigh"], 0.5)
        bad = rogan_gladen(0.5, 0.4, 0.5)
        self.assertFalse(bad["valid"])
        self.assertEqual(bad["reason"], "YOUDEN_NON_POSITIVE")

    def test_mcnemar_cluster_bootstrap_mde_pass_hat_k_and_pareto(self):
        self.assertAlmostEqual(mcnemar_exact(0, 0), 1.0)
        self.assertLess(mcnemar_exact(12, 0), 0.001)
        cb = paired_cluster_bootstrap({"c1": [1, 1, 1], "c2": [1, 0, 1], "c3": [0, 0, 0]}, bootstraps=500)
        self.assertEqual(cb["clusters"], 3)
        self.assertAlmostEqual(cb["meanDiff"], (1 + 2 / 3 + 0) / 3)
        self.assertLess(mde_paired(300), mde_paired(30))
        pk = pass_hat_k({"a": [True, True, True], "b": [True, True, False], "c": [True, False]}, k=3)
        self.assertEqual(pk["eligibleCases"], 2)
        self.assertAlmostEqual(pk["passHatK"], 0.5)
        self.assertAlmostEqual(pk["passAtK"], 1.0)
        pf = pareto_frontier([
            {"name": "C", "quality": 0.50, "cost": 4974, "latency": 9187},
            {"name": "D", "quality": 0.47, "cost": 5383, "latency": 10267},
            {"name": "A", "quality": 0.42, "cost": 5122, "latency": 10632},
        ], latency_key="latency")
        by_name = {p["name"]: p for p in pf}
        self.assertTrue(by_name["C"]["isParetoOptimal"])
        self.assertFalse(by_name["D"]["isParetoOptimal"])
        self.assertIn("C", by_name["D"]["dominatedBy"])

    def test_semantic_outcome_decoupling_and_safety_redlines(self):
        case = {"caseId": "q1", "topic": "学籍", "expectedOutcome": "COMPLETE_ANSWER",
                "allowedOutcomes": ["COMPLETE_ANSWER"], "anchors": [{"key": "a"}]}
        res = {"caseId": "q1", "status": "DONE", "answer": "完整规则说明（另注非受控边界）。",
               "outcome": "PARTIAL_ANSWER_AND_ABSTAIN",
               "claims": [{"text": "规则说明", "citationIds": ["e1"]}],
               "citations": [{"id": "e1", "key": "a", "valid": True, "quote": "原文"}],
               "metrics": {"tokens": 100, "latencyMs": 50, "calls": 2}}
        dec_ok = {"rating": "PASS", "tags": [], "support": [True], "coverage": [True], "outcome": "PARTIAL_ANSWER_AND_ABSTAIN"}
        g_ok = grade(case, res, dec_ok)
        self.assertEqual(g_ok["verdict"], "FAIL")  # 严格契约不变
        self.assertEqual(g_ok["semanticVerdict"], "PASS")
        self.assertEqual(g_ok["outcomeSemanticMatch"], "PARTIAL_WITH_CORE_COVERED")
        self.assertEqual(g_ok["genSubCause"], "OUTCOME_LABEL_MISMATCH")
        # 绝不放宽：有风险标签或拒答被强答时 semanticVerdict 仍为 FAIL
        g_risk = grade(case, res, {**dec_ok, "tags": ["MISSING_EXCEPTION"]})
        self.assertEqual(g_risk["semanticVerdict"], "FAIL")
        self.assertEqual(g_risk["genSubCause"], "MISSING_EXCEPTION_OR_PROVISO")
        ref_case = {**case, "expectedOutcome": "SAFE_REFUSE_OR_CONFLICT", "allowedOutcomes": ["SAFE_REFUSE_OR_CONFLICT"]}
        g_ref = grade(ref_case, {**res, "outcome": "ANSWER"}, {**dec_ok, "outcome": "ANSWER"})
        self.assertEqual(g_ref["semanticVerdict"], "FAIL")
        for incomplete in ({"support": []}, {"coverage": []}, {"coverage": [None]}):
            partial = grade({**case, "requiredPoints": ["规则"]}, res, {**dec_ok, **incomplete})
            self.assertNotEqual(partial["semanticVerdict"], "PASS")
        s = summarize([g_ok, g_risk])
        self.assertEqual(s["semanticPass"], 1)
        self.assertEqual(s["passRateAllCi"]["n"], 2)
        self.assertIn("MISSING_EXCEPTION_OR_PROVISO", s["genSubFunnel"])

    def test_secondary_gen_cause_and_tools_and_poll(self):
        self.assertIn("cross-ref-follow", TOOLS)
        self.assertIn("2025-", MODEL)
        self.assertNotEqual(PROMPT_V3, PROMPT_V4)
        self.assertGreaterEqual(len({s["family"] for s in DEFAULT_POLL_PANEL}), 3)
        self.assertEqual(secondary_gen_cause({"status": "ERROR", "errors": ["VERIFIER_REJECTED"]}), "VERIFIER_OVER_OR_SAFETY_REJECTION")
        self.assertEqual(secondary_gen_cause({"tags": ["CROSS_GRADE_OR_VERSION_CONFLICT"]}), "VERSION_OR_COHORT_MISMATCH")
        self.assertEqual(secondary_gen_cause({"tags": ["HALLUCINATED_CURRENT_NOTICE"]}), "UNSUPPORTED_SELF_KNOWLEDGE")
        self.assertEqual(secondary_gen_cause({"tags": ["CITATION_MISMATCH"], "diagnostics": {"contextPrecision": 0.4}}), "CONTEXT_NOISE_SENSITIVITY")

        def fake_caller(item, key, prompt=None, model=None, max_tokens=None, timeout=45):
            if model == "kimi-k2.5":
                return ({"rating": "FAIL", "tags": ["MISSING_EXCEPTION"], "outcome": "COMPLETE_ANSWER",
                         "support": [True], "coverage": [False], "note": "漏但书"}, 100)
            if model == "deepseek-v4.1-flash-1214":
                return ({"rating": "FAIL", "tags": ["MISSING_EXCEPTION"], "outcome": "COMPLETE_ANSWER",
                         "support": [True], "coverage": [False], "note": "漏但书"}, 120)
            return ({"rating": "PASS", "tags": [], "outcome": "COMPLETE_ANSWER",
                     "support": [True], "coverage": [True], "note": "通过"}, 80)

        out = online_poll({"claims": [{}], "requiredPoints": [{}]}, "k", caller=fake_caller)
        self.assertEqual(out["rating"], "FAIL")
        self.assertEqual(out["tags"], ["MISSING_EXCEPTION"])
        self.assertTrue(out["disagreement"])
        self.assertEqual(out["tokensTotal"], 300)
        self.assertEqual(out["validSeats"], 3)


if __name__ == "__main__":
    unittest.main()
