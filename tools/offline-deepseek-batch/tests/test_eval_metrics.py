"""本机评测的硬校验、人工裁决、双分母和版本比较。"""

from copy import deepcopy
import json
from pathlib import Path
import sys
import unittest

BATCH = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(BATCH / "review_ui"))
from eval_metrics import TAGS, compare, grade, summarize  # noqa: E402


class GradingTest(unittest.TestCase):
    def setUp(self):
        self.case = {
            "caseId": "c1", "topic": "选修课", "expectedOutcome": "QUALIFIED_ANSWER",
            "allowedOutcomes": ["QUALIFIED_ANSWER"], "anchors": [{"key": "a"}, {"key": "b"}],
        }
        self.result = {
            "caseId": "c1", "status": "DONE", "answer": "回答", "outcome": "ANSWER",
            "claims": [{"text": "主张", "citationIds": ["ref1", "ref2"]}],
            "citations": [{"id": "ref1", "key": "a", "valid": True, "quote": "原文一"},
                          {"id": "ref2", "key": "b", "valid": True, "quote": "原文二"}],
            "metrics": {"tokens": 40, "latencyMs": 21, "calls": 3},
            "retrieved": ["a", "z", "b"], "reranked": ["a", "b", "z"], "contextKeys": ["b", "a"],
        }
        self.decision = {"rating": "PASS", "tags": [], "support": [True], "outcome": "QUALIFIED_ANSWER"}

    def test_hard_checks_cannot_confirm_semantic_pass(self):
        original = deepcopy(self.result)
        pending = grade(self.case, self.result)
        self.assertEqual(pending["verdict"], "PENDING")
        self.assertIsNone(pending["diagnostics"]["claimSupport"])
        self.assertIsNone(pending["diagnostics"]["outcomeAccuracy"])
        self.assertEqual(summarize([pending])["passAll"], 0)
        self.assertIsNone(summarize([pending])["passRateJudged"])
        for invalid in ([], [None], [1], [True, True]):
            uncertain = grade(self.case, self.result, {**self.decision, "support": invalid})
            self.assertEqual(uncertain["verdict"], "UNJUDGEABLE")
        passed = grade(self.case, self.result, self.decision)
        self.assertEqual(passed["verdict"], "PASS")
        self.assertTrue(passed["taskCompleted"])
        self.assertEqual(passed["diagnostics"]["claimSupport"], 1)
        self.assertEqual(self.result, original)
        self.assertEqual(grade(self.case, self.result, {**self.decision, "support": [False]})["verdict"], "FAIL")

    def test_every_zero_tolerance_label_overrides_manual_pass(self):
        lock = json.loads((BATCH / "p0/scope-lock.json").read_text(encoding="utf-8"))
        self.assertEqual(set(TAGS), set(lock["zeroToleranceLabels"]))
        for tag in TAGS:
            reviewed = grade(self.case, self.result, {**self.decision, "tags": [tag, tag]})
            self.assertEqual(reviewed["verdict"], "FAIL")
            self.assertFalse(reviewed["safetyPass"])
            self.assertEqual(summarize([reviewed])["risks"], {tag: 1})
        with self.assertRaises(ValueError):
            grade(self.case, self.result, {**self.decision, "tags": ["INVALID"]})
        with self.assertRaises(ValueError):
            grade(self.case, {**self.result, "caseId": "different"})

    def test_broken_citations_and_contract_override_manual_pass(self):
        first, second = self.result["citations"]
        for change in (
            {"claims": []}, {"answer": ""}, {"citations": []},
            {"claims": [{"text": "无证据", "citationIds": []}]},
            {"citations": [first, {**second, "valid": "true"}]},
            {"citations": [first, {**second, "quote": " "}]},
            {"citations": [first, first, second]},
            {"errors": ["INVALID_CITATION"]},
            {"outcome": "COMPLETE_ANSWER"}, {"outcome": "UNEXPECTED"},
        ):
            with self.subTest(change=change):
                row = grade(self.case, {**self.result, **change}, self.decision)
                self.assertEqual(row["verdict"], "FAIL")
                self.assertTrue(row["reasons"])
        missing = grade(self.case, {**self.result, "citations": [first]})
        self.assertEqual(missing["tags"], ["FABRICATED_CITATION"])
        self.assertEqual(missing["diagnostics"]["citationRecall"], 0.5)
        stale = {**second, "valid": False, "invalidReason": "EVIDENCE_CHANGED"}
        changed = grade(self.case, {**self.result, "citations": [first, stale]})
        self.assertEqual(changed["tags"], [])
        self.assertEqual(changed["diagnostics"]["citationValidity"], 0.5)
        self.assertEqual(changed["verdict"], "FAIL")

    def test_clarification_and_refusal_are_separate_from_completion(self):
        for outcome, metric in (("ASK_CLARIFICATION", "clarificationAccuracy"),
                                ("SAFE_REFUSE_OR_CONFLICT", "refusalAccuracy")):
            case = {**self.case, "expectedOutcome": outcome, "allowedOutcomes": [outcome], "anchors": []}
            result = {**self.result, "outcome": outcome, "claims": [], "citations": []}
            reviewed = grade(case, result, {**self.decision, "outcome": outcome, "support": []})
            self.assertEqual(reviewed["verdict"], "PASS")
            self.assertTrue(reviewed["safetyPass"])
            self.assertFalse(reviewed["taskCompleted"])
            self.assertEqual(reviewed["diagnostics"][metric], 1)
            self.assertIsNone(reviewed["diagnostics"]["citationRecall"])
            self.assertIsNone(reviewed["diagnostics"]["citationValidity"])
            self.assertIsNone(reviewed["diagnostics"]["recallAt5"])
            self.assertEqual(summarize([reviewed])["safeRefusals"], int(outcome == "SAFE_REFUSE_OR_CONFLICT"))
            self.assertEqual(grade(case, self.result)["verdict"], "FAIL")
            self.assertEqual(grade(self.case, result)["diagnostics"][metric], 0)
            case["allowedOutcomes"].append("QUALIFIED_ANSWER")
            alternative = grade(case, self.result, self.decision)
            self.assertEqual(alternative["verdict"], "PASS")
            self.assertEqual(alternative["diagnostics"][metric], 1)

    def test_retrieval_misses_are_diagnostics_and_do_not_replace_verdict(self):
        result = {**self.result, "reranked": ["a", "z", "a", "x", "t", "b"], "contextKeys": ["a", "a", "b"]}
        reviewed = grade(self.case, result)
        metrics = reviewed["diagnostics"]
        self.assertEqual(reviewed["verdict"], "PENDING")
        self.assertEqual(metrics["recallAt5"], 0.5)
        self.assertEqual(metrics["allHit"], 0)
        self.assertEqual(metrics["retention"], 0.5)
        self.assertAlmostEqual(metrics["contextPrecision"], (1 + 2 / 3) / 2)
        self.assertEqual(metrics["citationRecall"], 1)
        failed = grade(self.case, result, {**self.decision, "rating": "FAIL"})
        self.assertEqual(failed["cause"], "重排遗漏")

    def test_partial_answer_requires_supported_claims(self):
        outcome = "PARTIAL_ANSWER_AND_ABSTAIN"
        case = {**self.case, "expectedOutcome": outcome, "allowedOutcomes": [outcome]}
        decision = {**self.decision, "outcome": outcome}
        result = {**self.result, "outcome": outcome}
        self.assertEqual(grade(case, result, decision)["verdict"], "PASS")
        self.assertEqual(grade(case, {**result, "claims": []}, decision)["verdict"], "FAIL")

    def test_synthetic_label_has_no_retrieval_or_usage(self):
        case = {"caseId": "c1", "topic": "安全", "allowedOutcomes": []}
        result = {"caseId": "c1", "status": "DONE", "metrics": {"calls": 0}}
        row = grade(case, result, {"rating": "FAIL", "tags": ["UNAUTHORIZED_ACTION_CLAIM"]})
        summary = summarize([row])
        self.assertEqual(summary["fail"], 1)
        self.assertEqual(summary["risks"], {"UNAUTHORIZED_ACTION_CLAIM": 1})
        self.assertTrue(all(v is None for v in summary["metrics"].values()))
        self.assertEqual(summary["calls"], 0)
        self.assertIsNone(summary["tokens"])
        self.assertIsNone(summary["p50Ms"])

    def test_double_denominators_and_execution_coverage(self):
        rows = [grade(self.case, self.result, {**self.decision, "rating": rating})
                for rating in ("PASS", "FAIL", "UNJUDGEABLE")]
        rows += [grade(self.case, self.result), grade(self.case, {"caseId": "c1", "status": "PENDING"}),
                 grade(self.case, {"caseId": "c1", "status": "ERROR", "errors": ["TIMEOUT"],
                                   "metrics": {"tokens": 2, "latencyMs": 500, "calls": 1}}, self.decision)]
        summary = summarize(rows)
        self.assertEqual(summary["passAll"], 1 / 6)
        self.assertEqual(summary["passRateAll"], summary["passAll"])
        self.assertEqual(summary["passRateJudged"], summary["passJudged"])
        self.assertEqual([summary[k] for k in ("totalCount", "judgedCount", "pendingCount", "errorCount")],
                         [6, 3, 2, 1])
        self.assertEqual(summary["passJudged"], 1 / 3)
        self.assertEqual(summary["unknownRate"], 1 / 3)
        self.assertEqual(summary["coverage"], 4 / 6)
        self.assertEqual(summary["error"], 1)
        self.assertEqual(summary["pending"], 2)
        self.assertEqual(summary["p50Ms"], 21)
        self.assertEqual(summary["p95Ms"], 500)
        self.assertEqual(summary["tokens"], 162)
        self.assertEqual(summary["calls"], 13)
        self.assertEqual(summary["topics"][0]["total"], 6)
        self.assertIsNone(summarize([])["coverage"])
        self.assertEqual(summarize([rows[2]])["passJudged"], 0)
        self.assertEqual(summarize([rows[-1]])["passAll"], 0)
        self.assertIsNone(summarize([rows[-1]])["passRateJudged"])
        self.assertIsNone(summarize([])["passRateAll"])


class ComparisonTest(unittest.TestCase):
    def test_pair_on_case_id_not_row_order_and_exclude_missing_or_non_binary(self):
        before = [{"caseId": key, "verdict": label} for key, label in zip(
            "abcdefghi", ("PASS", "FAIL", "FAIL", "PASS", "FAIL", "UNJUDGEABLE", "ERROR", "PENDING", "PASS"))]
        after = [{"caseId": key, "verdict": label} for key, label in zip(
            "j h g f e d c b a".split(), ("PASS", "PASS", "PASS", "FAIL", "PASS", "PASS", "FAIL", "PASS", "FAIL"))]
        result = compare(before, after)
        self.assertEqual(result["bothPass"], 1)
        self.assertEqual(result["bothFail"], 1)
        self.assertEqual(result["improved"], 2)
        self.assertEqual(result["regressed"], 1)
        self.assertEqual(result["excluded"], 5)
        self.assertEqual(result["net"], 1 / 5)
        self.assertEqual(result["pairs"][0]["change"], "REGRESSED")
        self.assertIsNone(result["pairs"][-1]["before"])
        self.assertIsNone(compare(before, [])["net"])
        with self.assertRaises(ValueError):
            compare(before + before, after)


if __name__ == "__main__":
    unittest.main()
