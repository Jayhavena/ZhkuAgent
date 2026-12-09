"""offline_llm_judge 的离线契约：mock/在线缺少密钥、盲审导出与 Cohen's κ。"""
import contextlib
import io
import json
import os
from pathlib import Path
import sys
import tempfile
import unittest
from unittest import mock

SCRIPT_DIR = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(SCRIPT_DIR))

import offline_llm_judge as judge  # noqa: E402


def _run(argv):
    stdout = io.StringIO()
    with contextlib.redirect_stdout(stdout):
        code = judge.main(argv)
    return code, stdout.getvalue()


def _write(path, doc):
    path.write_text(json.dumps(doc, ensure_ascii=False), encoding="utf-8")


class JudgeModeTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)

    def tearDown(self):
        self.tmp.cleanup()

    def test_mock_mode_never_calls_online_and_labels_are_bounded(self):
        source = self.root / "input.json"
        output = self.root / "judge.json"
        _write(source, {"cases": [
            {"caseId": "c1", "answer": "学生每学期最多可以修读4学分。",
             "evidence": [{"text": "学生每学期最多可以修读4学分。"}]},
            {"caseId": "c2", "answer": "学校提供宿舍。",
             "evidence": [{"text": "奖学金评定标准。"}]},
        ]})
        code, _ = _run(["judge", "--input", str(source), "--output", str(output),
                        "--mode", "mock"])
        self.assertEqual(code, 0)
        result = json.loads(output.read_text(encoding="utf-8"))
        self.assertEqual(result["verification_level"], "MOCK_JUDGE + PENDING_ONLINE_EVAL")
        self.assertEqual(result["onlineApiCalls"], 0)
        self.assertEqual(result["temperature"], 0)
        self.assertEqual(len(result["results"]), 2)
        for row in result["results"]:
            self.assertIn(row["label"], judge.LABELS)
            self.assertTrue(row["reasoning"].strip())

    def test_responses_file_rejects_missing_reasoning_wrong_order_and_bad_label(self):
        source = self.root / "input.json"
        output = self.root / "judge.json"
        _write(source, {"cases": [{"caseId": "c1", "answer": "答案", "evidence": []}]})
        cases = {
            "missing-reasoning": [{"label": "SUPPORTED"}],
            "wrong-order": [{"label": "SUPPORTED", "reasoning": "先标签"}],
            "bad-label": [{"reasoning": "理由", "label": "MAYBE"}],
        }
        for name, responses in cases.items():
            with self.subTest(name=name):
                responses_path = self.root / f"{name}.json"
                _write(responses_path, {"responses": responses})
                code, stdout = _run([
                    "judge", "--input", str(source), "--output", str(output),
                    "--mode", "mock", "--responses-file", str(responses_path)])
                self.assertEqual(code, 1)
                self.assertEqual(json.loads(stdout)["error"], "INVALID_JUDGE_RESPONSE")

    def test_online_mode_without_key_fails_closed_without_secret_leak(self):
        source = self.root / "input.json"
        output = self.root / "judge.json"
        _write(source, {"cases": [{"caseId": "c1", "answer": "答案", "evidence": []}]})
        with mock.patch.dict(os.environ, {"DASHSCOPE_API_KEY": ""}):
            code, stdout = _run([
                "judge", "--input", str(source), "--output", str(output),
                "--mode", "online"])
        self.assertEqual(code, 1)
        self.assertEqual(json.loads(stdout)["error"], "MISSING_DASHSCOPE_API_KEY")
        self.assertNotIn("sk-", stdout)
        self.assertFalse(output.exists())


class BlindExportTests(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)

    def tearDown(self):
        self.tmp.cleanup()

    def test_same_seed_is_deterministic_and_arm_fields_are_removed(self):
        source = self.root / "candidates.json"
        _write(source, {"candidates": [
            {"caseId": f"c{index}", "model": "model-secret", "strategy": "strategy-secret",
             "arm": "arm-secret", "question": f"问题{index}", "answer": f"答案{index}"}
            for index in range(6)
        ]})
        first = [self.root / "a.csv", self.root / "a.jsonl", self.root / "a-key.json"]
        second = [self.root / "b.csv", self.root / "b.jsonl", self.root / "b-key.json"]

        def invoke(outputs):
            return _run([
                "export-blind", "--input", str(source),
                "--csv-out", str(outputs[0]), "--jsonl-out", str(outputs[1]),
                "--key-out", str(outputs[2]), "--seed", "7"])

        self.assertEqual(invoke(first)[0], 0)
        self.assertEqual(invoke(second)[0], 0)
        for left, right in zip(first, second):
            self.assertEqual(left.read_bytes(), right.read_bytes())
        csv_text = first[0].read_text(encoding="utf-8")
        jsonl_text = first[1].read_text(encoding="utf-8")
        for field in ("model", "strategy", "arm", "model-secret", "strategy-secret", "arm-secret"):
            self.assertNotIn(field, csv_text)
            self.assertNotIn(field, jsonl_text)
        key = json.loads(first[2].read_text(encoding="utf-8"))
        self.assertEqual(len(key["mapping"]), 6)
        self.assertEqual(len({row["blind_id"] for row in
                              [json.loads(line) for line in jsonl_text.splitlines()]}), 6)


class CalibrationTests(unittest.TestCase):
    LABELS = judge.LABELS

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)

    def tearDown(self):
        self.tmp.cleanup()

    def _calibrate(self, matrix, *extra):
        judged = []
        human = []
        index = 0
        for judge_index, judge_label in enumerate(self.LABELS):
            for human_index, human_label in enumerate(self.LABELS):
                for _ in range(matrix[judge_index][human_index]):
                    index += 1
                    judged.append({"caseId": f"c{index}", "label": judge_label})
                    human.append({"caseId": f"c{index}", "human_label": human_label})
        judge_path = self.root / "judge.json"
        human_path = self.root / "human.json"
        _write(judge_path, {"results": judged})
        _write(human_path, {"labels": human})
        return _run(["calibrate", "--judge", str(judge_path),
                     "--human", str(human_path), *extra])

    def test_asymmetric_matrix_matches_analytical_kappa(self):
        matrix = [
            [8, 1, 1],
            [2, 6, 1],
            [0, 1, 3],
        ]
        code, stdout = self._calibrate(matrix)
        self.assertEqual(code, 0)
        result = json.loads(stdout)
        self.assertEqual(result["n"], 23)
        self.assertEqual(result["confusionMatrix"]["SUPPORTED"],
                         {"SUPPORTED": 8, "PARTIAL": 1, "UNSUPPORTED": 1})
        self.assertEqual(result["confusionMatrix"]["PARTIAL"],
                         {"SUPPORTED": 2, "PARTIAL": 6, "UNSUPPORTED": 1})
        self.assertEqual(result["confusionMatrix"]["UNSUPPORTED"],
                         {"SUPPORTED": 0, "PARTIAL": 1, "UNSUPPORTED": 3})
        self.assertAlmostEqual(result["p_o"], 17 / 23, delta=1e-6)
        self.assertAlmostEqual(result["p_e"], 192 / 529, delta=1e-6)
        # κ = ((17/23) - (192/529)) / (1 - (192/529)) = 199/337。
        self.assertAlmostEqual(result["kappa"], 199 / 337, delta=1e-6)
        self.assertFalse(result["degenerate_marginals"])

    def test_perfect_agreement_is_kappa_one(self):
        code, stdout = self._calibrate([[2, 0, 0], [0, 2, 0], [0, 0, 2]])
        self.assertEqual(code, 0)
        result = json.loads(stdout)
        self.assertAlmostEqual(result["p_o"], 1.0, delta=1e-12)
        self.assertAlmostEqual(result["kappa"], 1.0, delta=1e-12)
        self.assertFalse(result["degenerate_marginals"])

    def test_single_class_is_degenerate_and_kappa_is_none(self):
        code, stdout = self._calibrate([[3, 0, 0], [0, 0, 0], [0, 0, 0]])
        self.assertEqual(code, 0)
        result = json.loads(stdout)
        self.assertTrue(result["degenerate_marginals"])
        self.assertIsNone(result["kappa"])

    def test_min_kappa_below_threshold_exits_one(self):
        code, stdout = self._calibrate(
            [[8, 1, 1], [2, 6, 1], [0, 1, 3]], "--min-kappa", "0.9")
        self.assertEqual(code, 1)
        result = json.loads(stdout)
        self.assertFalse(result["passed"])
        self.assertLess(result["kappa"], 0.9)

    def test_calibration_rejects_an_explicit_human_claim_for_synthetic_labels(self):
        code, stdout = self._calibrate([[1, 0, 0], [0, 1, 0], [0, 0, 0]],
                                       "--human-source", "synthetic", "--human-verified")
        self.assertEqual(code, 1)
        self.assertEqual(json.loads(stdout)["error"], "HUMAN_SOURCE_MISMATCH")

    def test_human_verification_does_not_promote_mock_judge_to_online(self):
        code, stdout = self._calibrate([[1, 0, 0], [0, 1, 0], [0, 0, 0]],
                                       "--human-source", "human", "--human-verified")
        self.assertEqual(code, 0)
        self.assertEqual(json.loads(stdout)["verification_level"],
                         "HUMAN_VERIFIED_CALIBRATION + PENDING_ONLINE_EVAL")


if __name__ == "__main__":
    unittest.main()
