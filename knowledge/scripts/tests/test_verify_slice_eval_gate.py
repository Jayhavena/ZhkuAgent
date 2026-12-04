"""verify_slice_eval_gate 的正例与单指标/样本量/出处负例。"""
import contextlib
import copy
import io
import json
from pathlib import Path
import sys
import tempfile
import unittest

SCRIPT_DIR = Path(__file__).resolve().parents[1]
REPO_ROOT = SCRIPT_DIR.parents[1]
sys.path.insert(0, str(SCRIPT_DIR))

import verify_slice_eval_gate as gate  # noqa: E402

THRESHOLDS_PATH = (REPO_ROOT / "knowledge/src/test/resources/eval/slices"
                   / "baseline-thresholds.json")


def _run(argv):
    stdout = io.StringIO()
    with contextlib.redirect_stdout(stdout):
        code = gate.main(argv)
    return code, stdout.getvalue()


class SliceEvalGateTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)
        self.thresholds = json.loads(THRESHOLDS_PATH.read_text(encoding="utf-8"))
        self.report = {
            "verification_level": "MOCK_OR_H2 + SYNTHETIC_FIXTURE + PENDING_ONLINE_EVAL",
            "onlineApiCalls": 0,
            "slices": {
                name: {
                    "sampleCount": config["minSamples"],
                    "metrics": dict(config["minMetrics"]),
                }
                for name, config in self.thresholds["slices"].items()
            },
        }

    def tearDown(self):
        self.tmp.cleanup()

    def _verify(self, report):
        report_path = self.root / "report.json"
        summary_path = self.root / "summary.json"
        report_path.write_text(json.dumps(report), encoding="utf-8")
        code, stdout = _run([
            "--report", str(report_path),
            "--thresholds", str(THRESHOLDS_PATH),
            "--summary", str(summary_path)])
        summary = json.loads(summary_path.read_text(encoding="utf-8"))
        self.assertEqual(json.loads(stdout), summary)
        return code, summary

    def _codes(self, summary):
        return [violation["code"] for violation in summary["violations"]]

    def test_offline_report_meeting_every_limit_passes(self):
        code, summary = self._verify(self.report)
        self.assertEqual(code, 0)
        self.assertTrue(summary["passed"], summary["violations"])
        self.assertEqual(summary["violations"], [])

    def test_single_metric_regression_is_reported(self):
        report = copy.deepcopy(self.report)
        floor = self.thresholds["slices"]["holdout.table_numeric"]["minMetrics"]["recall_at_5"]
        report["slices"]["holdout.table_numeric"]["metrics"]["recall_at_5"] = floor - 0.01
        code, summary = self._verify(report)
        self.assertEqual(code, 1)
        self.assertIn("METRIC_REGRESSION", self._codes(summary))
        regression = next(v for v in summary["violations"]
                          if v["code"] == "METRIC_REGRESSION")
        self.assertEqual(regression["slice"], "holdout.table_numeric")
        self.assertEqual(regression["metric"], "recall_at_5")

    def test_holdout_regression_fails_even_when_dev_is_perfect(self):
        report = copy.deepcopy(self.report)
        for name, slice_obj in report["slices"].items():
            if name.startswith("dev."):
                for metric in slice_obj["metrics"]:
                    slice_obj["metrics"][metric] = 1.0
        report["slices"]["holdout.clause_exact"]["metrics"]["context_precision"] = 0.75
        code, summary = self._verify(report)
        self.assertEqual(code, 1)
        self.assertIn("METRIC_REGRESSION", self._codes(summary))
        regression = next(v for v in summary["violations"]
                          if v["code"] == "METRIC_REGRESSION")
        self.assertEqual(regression["slice"], "holdout.clause_exact")
        self.assertEqual(regression["metric"], "context_precision")

    def test_missing_required_slice_fails(self):
        report = copy.deepcopy(self.report)
        del report["slices"]["holdout.clause_exact"]
        code, summary = self._verify(report)
        self.assertEqual(code, 1)
        self.assertIn("MISSING_SLICE", self._codes(summary))

    def test_insufficient_samples_fails(self):
        report = copy.deepcopy(self.report)
        report["slices"]["holdout.must_refuse"]["sampleCount"] = (
            self.thresholds["slices"]["holdout.must_refuse"]["minSamples"] - 1)
        code, summary = self._verify(report)
        self.assertEqual(code, 1)
        self.assertIn("INSUFFICIENT_SAMPLES", self._codes(summary))

    def test_zero_calls_cannot_claim_real_online(self):
        report = copy.deepcopy(self.report)
        report["verification_level"] = "REAL_ONLINE_EVAL"
        report["onlineApiCalls"] = 0
        code, summary = self._verify(report)
        self.assertEqual(code, 1)
        self.assertIn("INVALID_VERIFICATION_LEVEL", self._codes(summary))


if __name__ == "__main__":
    unittest.main()
