"""统一题集注册表护栏与自动化飞轮待晋升队列单元测试。"""
import json
from pathlib import Path
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "review_ui"))
from eval_flywheel import collect_promotion_queue  # noqa: E402
from eval_registry import validate_registry  # noqa: E402


class FlywheelAndRegistryTest(unittest.TestCase):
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
