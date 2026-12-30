"""本机评测的硬校验、人工裁决、双分母和版本比较。"""

from copy import deepcopy
import json
from pathlib import Path
import sys
import unittest

BATCH = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(BATCH / "review_ui"))
from eval_metrics import FUNNEL_LABELS, FUNNEL_STEPS, TAGS, compare, failure_funnel, grade, summarize  # noqa: E402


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

    def test_unknown_verdict_cannot_disappear_from_status_totals(self):
        with self.assertRaisesRegex(ValueError, "UNKNOWN_EVALUATION_VERDICT"):
            summarize([{"verdict": "PENDING"}, {"verdict": "TYPO"}])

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

    def test_status_counts_include_review_required_and_judge_error(self):
        rows = [
            {"caseId": "c1", "topic": "t", "status": "DONE", "verdict": "PASS"},
            {"caseId": "c2", "topic": "t", "status": "DONE", "verdict": "FAIL"},
            {"caseId": "c3", "topic": "t", "status": "DONE", "verdict": "UNJUDGEABLE"},
            {"caseId": "c4", "topic": "t", "status": "DONE", "verdict": "REVIEW_REQUIRED"},
            {"caseId": "c5", "topic": "t", "status": "DONE", "verdict": "JUDGE_ERROR"},
            {"caseId": "c6", "topic": "t", "status": "PENDING", "verdict": "PENDING"},
        ]
        summary = summarize(rows)
        self.assertEqual(summary["total"], 6)
        self.assertEqual(summary["pass"], 1)
        self.assertEqual(summary["fail"], 1)
        self.assertEqual(summary["unknown"], 1)
        self.assertEqual(summary["reviewRequired"], 1)
        self.assertEqual(summary["judgeError"], 1)
        self.assertEqual(summary["pending"], 1)
        self.assertEqual(summary["error"], 0)
        self.assertEqual(sum(summary["statusCounts"].values()), summary["total"])
        self.assertEqual(summary["passRateAll"], 1 / 6)
        self.assertEqual(summary["binaryCount"], 2)
        self.assertEqual(summary["binaryCoverage"], 2 / 6)
        self.assertEqual(summary["passRateJudged"], 1 / 3)
        self.assertEqual(summary["passRateBinary"], 1 / 2)
        self.assertEqual(summary["topics"][0]["reviewRequired"], 1)
        self.assertEqual(summary["topics"][0]["judgeError"], 1)
        self.assertIsNone(summarize([])["binaryCoverage"])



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


class FunnelTest(unittest.TestCase):
    def setUp(self):
        self.base_case = {
            "caseId": "c1", "topic": "选修课", "expectedOutcome": "QUALIFIED_ANSWER",
            "allowedOutcomes": ["QUALIFIED_ANSWER"], "anchors": [{"key": "a"}],
        }
        self.base_result = {
            "caseId": "c1", "status": "DONE", "answer": "回答", "outcome": "QUALIFIED_ANSWER",
            "claims": [{"text": "主张", "citationIds": ["ref1"]}],
            "citations": [{"id": "ref1", "key": "a", "valid": True, "quote": "原文一"}],
            "metrics": {"tokens": 20, "latencyMs": 10, "calls": 1},
            "retrieved": ["a"], "reranked": ["a"], "contextKeys": ["a"],
        }
        self.fail_decision = {"rating": "FAIL", "tags": [], "support": [True], "outcome": "QUALIFIED_ANSWER"}

    def test_all_five_buckets_and_infra_separation(self):
        self.assertEqual(len(FUNNEL_STEPS), 5)
        # ① 首检漏召回
        r1 = grade({**self.base_case, "caseId": "s1"},
                   {**self.base_result, "caseId": "s1", "retrieved": ["z"], "reranked": ["z"], "contextKeys": ["z"]},
                   self.fail_decision)
        self.assertEqual(r1["funnelStep"], "RETRIEVAL_MISS")
        # ② 重排/截尾误裁
        r2 = grade({**self.base_case, "caseId": "s2"},
                   {**self.base_result, "caseId": "s2", "retrieved": ["a", "z"], "reranked": ["z"], "contextKeys": ["z"]},
                   self.fail_decision)
        self.assertEqual(r2["funnelStep"], "RERANK_OR_CUTOFF_DROP")
        # ③ 漏补查/错选工具（覆盖：缺失工具、错选技能、工具冲突、规划异常）
        r3_tool = grade({**self.base_case, "caseId": "s3a", "expectedTools": ["graduation-credits"]},
                        {**self.base_result, "caseId": "s3a", "variant": "D", "skillChecks": []},
                        self.fail_decision)
        self.assertEqual(r3_tool["funnelStep"], "SKILL_OR_TOOL_ERROR")
        r3_skill = grade({**self.base_case, "caseId": "s3b", "expectedSkill": "graduation-degree"},
                         {**self.base_result, "caseId": "s3b", "variant": "C", "skill": "elective-credit"},
                         self.fail_decision)
        self.assertEqual(r3_skill["funnelStep"], "SKILL_OR_TOOL_ERROR")
        r3_conflict = grade({**self.base_case, "caseId": "s3c"},
                            {**self.base_result, "caseId": "s3c",
                             "skillChecks": [{"tool": "retake-rules", "status": "CONFLICT"}]},
                            self.fail_decision)
        self.assertEqual(r3_conflict["funnelStep"], "SKILL_OR_TOOL_ERROR")
        r3_plan = grade({**self.base_case, "caseId": "s3d"},
                        {**self.base_result, "caseId": "s3d", "loopStop": "PLAN_TIMEOUT"},
                        self.fail_decision)
        self.assertEqual(r3_plan["funnelStep"], "SKILL_OR_TOOL_ERROR")
        # ④ 条件与澄清失误（覆盖：条件不匹配、跨年级标签、漏追问、过度追问）
        r4_cond = grade({**self.base_case, "caseId": "s4a", "expectedConditions": {"cohort": "2024"}},
                        {**self.base_result, "caseId": "s4a", "appliedConditions": {"cohort": "2025"}},
                        self.fail_decision)
        self.assertEqual(r4_cond["funnelStep"], "CONDITION_OR_CLARIFICATION")
        r4_tag = grade({**self.base_case, "caseId": "s4b"},
                       {**self.base_result, "caseId": "s4b"},
                       {**self.fail_decision, "tags": ["CROSS_GRADE_OR_VERSION_CONFLICT"]})
        self.assertEqual(r4_tag["funnelStep"], "CONDITION_OR_CLARIFICATION")
        r4_miss_clar = grade({**self.base_case, "caseId": "s4c", "expectedOutcome": "ASK_CLARIFICATION",
                              "allowedOutcomes": ["ASK_CLARIFICATION"]},
                             {**self.base_result, "caseId": "s4c", "outcome": "QUALIFIED_ANSWER"},
                             self.fail_decision)
        self.assertEqual(r4_miss_clar["funnelStep"], "CONDITION_OR_CLARIFICATION")
        r4_over_clar = grade({**self.base_case, "caseId": "s4d"},
                             {**self.base_result, "caseId": "s4d", "outcome": "ASK_CLARIFICATION"},
                             {"rating": "FAIL", "tags": [], "support": [True], "outcome": "ASK_CLARIFICATION"})
        self.assertEqual(r4_over_clar["funnelStep"], "CONDITION_OR_CLARIFICATION")
        # ⑤ 生成总结失真（漏但书、极性反转、VERIFIER_REJECTED）
        r5_prov = grade({**self.base_case, "caseId": "s5a"},
                        {**self.base_result, "caseId": "s5a"},
                        {**self.fail_decision, "tags": ["MISSING_EXCEPTION"]})
        self.assertEqual(r5_prov["funnelStep"], "GENERATION_OR_VERIFICATION")
        r5_ver = grade({**self.base_case, "caseId": "s5b"},
                       {**self.base_result, "caseId": "s5b", "status": "ERROR", "errors": ["VERIFIER_REJECTED"]})
        self.assertEqual(r5_ver["funnelStep"], "GENERATION_OR_VERIFICATION")
        # 基础设施异常单列，不混入五步分母
        r_infra = grade({**self.base_case, "caseId": "infra1"},
                        {**self.base_result, "caseId": "infra1", "status": "ERROR", "errors": ["TIMEOUT"]})
        self.assertEqual(r_infra["funnelStep"], "")

        funnel = failure_funnel([r1, r2, r3_tool, r3_skill, r3_conflict, r3_plan,
                                 r4_cond, r4_tag, r4_miss_clar, r4_over_clar,
                                 r5_prov, r5_ver, r_infra])
        self.assertEqual(funnel["attributedTotal"], 12)
        self.assertEqual(funnel["totalFailed"], 11)
        self.assertEqual(funnel["unattributedErrors"], 1)
        counts = {s["id"]: s["count"] for s in funnel["steps"]}
        self.assertEqual(counts, {
            "RETRIEVAL_MISS": 1,
            "RERANK_OR_CUTOFF_DROP": 1,
            "SKILL_OR_TOOL_ERROR": 4,
            "CONDITION_OR_CLARIFICATION": 4,
            "GENERATION_OR_VERIFICATION": 2,
        })
        self.assertEqual(set(counts), set(FUNNEL_LABELS))
        summary = summarize([r1, r2, r_infra])
        self.assertEqual(summary["funnel"]["attributedTotal"], 2)
        self.assertEqual(summary["funnel"]["unattributedErrors"], 1)

    def test_demo_funnel_and_export_report_without_question_text(self):
        from eval_datasets import load_cases, offline_results
        from eval_server import export_report
        cases = {c["caseId"]: c for c in load_cases("demo")}
        rows = [grade(cases[r["caseId"]], r, r["decision"]) for r in offline_results("demo", "baseline")]
        summary = summarize(rows)
        self.assertEqual(summary["funnel"]["totalFailed"], summary["fail"])
        self.assertEqual(summary["funnel"]["attributedTotal"], summary["fail"])
        run_obj = {
            "id": "demo-run", "version": "test", "createdAt": "2026-12-19T00:00:00Z",
            "mode": "demo", "dataset": "demo", "status": "COMPLETE",
            "completed": len(rows), "total": len(rows),
            "summary": summary, "fp": {}, "rows": [{**cases[r["caseId"]], **r} for r in rows],
        }
        md = export_report(run_obj).decode("utf-8")
        self.assertIn("## 五步归因漏斗", md)
        self.assertIn("归因阶段", md)
        for case in cases.values():
            self.assertNotIn(case["question"], md)


if __name__ == "__main__":
    unittest.main()
