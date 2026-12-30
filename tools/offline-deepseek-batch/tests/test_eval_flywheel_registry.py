"""统一题集注册表护栏与自动化飞轮待晋升队列单元测试。"""
import json
from pathlib import Path
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "review_ui"))
from eval_flywheel import load_rows, collect_promotion_queue  # noqa: E402
from eval_registry import validate_registry  # noqa: E402


class FlywheelAndRegistryTest(unittest.TestCase):
    def test_archive_must_be_recognized_and_errors_are_distinct(self):
        with tempfile.TemporaryDirectory() as tmp:
            src = Path(tmp) / "run.json"
            row = dict(caseId="one", status="ERROR", errors=["PROVIDER_TIMEOUT"])
            for malformed in ({"unknown": []}, {"rows": [row, row]}, {"weak_buckets_160_desensitized": []}):
                src.write_text(json.dumps(malformed))
                with self.assertRaises(ValueError):
                    load_rows(src)
            src.write_text(json.dumps({"rows": [row]}))
            self.assertEqual(collect_promotion_queue(load_rows(src))["signalHits"], {"PROVIDER_TIMEOUT": 1})

    def test_flywheel_collects_all_five_signals_dedups_and_masks_pii(self):
        rows = [
            {"caseId": "C1.A", "baseCaseId": "C1", "status": "ERROR", "errors": ["VERIFIER_REJECTED: 13812345678"], "latencyMs": 1000},
            {"caseId": "C1.B", "baseCaseId": "C1", "status": "ERROR", "errors": ["VERIFIER_REJECTED: 13900000000"], "latencyMs": 1100},
            {"caseId": "C2.D", "baseCaseId": "C2", "status": "DONE", "skillChecks": [{"tool": "cross-ref-follow", "status": "AMBIGUOUS"}], "latencyMs": 1200},
            {"caseId": "C3.D", "baseCaseId": "C3", "status": "DONE", "planAttempts": 2, "latencyMs": 1300},
            {"caseId": "C4.C", "baseCaseId": "C4", "status": "DONE", "disagreement": True, "latencyMs": 9900},
            {"caseId": "C5.A", "baseCaseId": "C5", "status": "DONE", "latencyMs": 800},
        ]
        out = collect_promotion_queue(rows, max_items=10, explicit_p95_ms=5000)
        self.assertEqual(out["signalHits"]["VERIFIER_REJECTED"], 2)
        self.assertEqual(out["signalHits"]["TOOL_AMBIGUOUS_OR_FAIL"], 1)
        self.assertEqual(out["signalHits"]["HIGH_RETRY_OR_REWRITE"], 1)
        self.assertEqual(out["signalHits"]["HIGH_LATENCY_OUTLIER"], 1)
        self.assertEqual(out["signalHits"]["JUDGE_DISAGREEMENT"], 1)
        self.assertEqual(out["deduplicatedRows"], 1)
        self.assertNotIn("13812345678", json.dumps(out, ensure_ascii=False))
        # JUDGE_DISAGREEMENT 优先入 calibration 队列
        self.assertEqual(out["queue"][0]["baseCaseId"], "C4")
        self.assertEqual(out["queue"][0]["suggestedTarget"], "calibration")

    def test_flywheel_knowledge_gap_routing_and_peer_regressions(self):
        reg_path = Path(__file__).resolve().parents[1] / "review_ui" / "dataset-registry.json"
        rows = [
            {"caseId": "GAP-01.A", "baseCaseId": "GAP-01", "category": "oos_refusal", "status": "DONE",
             "outcome": "SAFE_REFUSE_OR_CONFLICT", "latencyMs": 900},
            {"caseId": "FB-02", "baseCaseId": "FB-02", "category": "cross_chapter_xref", "status": "DONE",
             "feedbackReason": "OUTDATED_RULE", "latencyMs": 950},
            {"caseId": "GAP-03.A", "baseCaseId": "GAP-03", "category": "knowledge_gap", "status": "ERROR",
             "errors": ["VERIFIER_REJECTED"], "feedbackReason": "MISSING_CLAUSE", "latencyMs": 950},
        ]
        out = collect_promotion_queue(rows, max_items=10, registry_path=reg_path)
        self.assertEqual(out["signalHits"]["KNOWLEDGE_GAP_OR_STALE"], 3)
        by_base = {item["baseCaseId"]: item for item in out["queue"]}
        self.assertEqual(by_base["GAP-01"]["suggestedTarget"], "knowledge_base")
        self.assertEqual(by_base["FB-02"]["suggestedTarget"], "knowledge_base")
        self.assertEqual(by_base["GAP-03"]["suggestedTarget"], "regression")
        self.assertTrue(by_base["GAP-01"]["requiresHumanVerification"])
        self.assertTrue(by_base["GAP-01"].get("peerRegressionCaseIds"))
        self.assertTrue(by_base["FB-02"].get("peerRegressionCaseIds"))

    def test_registry_catches_duplicate_ids_and_disjoint_anchor_overlap(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            a = root / "a.jsonl"
            b = root / "b.jsonl"
            a.write_text(json.dumps({"caseId": "X-1", "question": "这是第一道很长的测试题目吗", "anchorKeys": ["clause-1"]}) + "\n", encoding="utf-8")
            b.write_text(json.dumps({"caseId": "X-1", "question": "这是第二道完全不同的测试题目吗", "anchorKeys": ["clause-1"]}) + "\n", encoding="utf-8")
            reg = root / "reg.json"
            reg.write_text(json.dumps({
                "datasets": [
                    {"id": "ds_a", "path": str(a), "layer": "DEV", "globalUniqueId": True},
                    {"id": "ds_b", "path": str(b), "layer": "BLIND", "globalUniqueId": True},
                ],
                "disjointAnchorPairs": [["ds_a", "ds_b"]],
            }), encoding="utf-8")
            # Path(ROOT / entry["path"]) works for absolute paths in Python pathlib!
            res = validate_registry(reg)
            self.assertFalse(res["passed"])
            self.assertTrue(any("DUPLICATE_GLOBAL_ID" in v for v in res["violations"]))
            self.assertTrue(any("DISJOINT_ANCHOR_OVERLAP" in v for v in res["violations"]))


if __name__ == "__main__":
    unittest.main()
