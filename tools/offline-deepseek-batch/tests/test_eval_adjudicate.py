"""只演练本地文件流转，不对真实样本写入人工决定。"""
from pathlib import Path
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "review_ui"))
from eval_adjudicate import compare, finish, freeze_batch
from eval_storage import read, write


class BlindFileFlow(unittest.TestCase):
    def test_disputed_coverage_and_missing_machine_vote(self):
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp) / "exercise"
            item = dict(question="测试题", answer="演练回答", claims=[], citations=[], reference=[],
                        allowedOutcomes=["COMPLETE_ANSWER"], requiredPoints=["甲", "乙"], forbiddenTraps=[])
            freeze_batch(folder, dict(dataset="SIMULATION", source="fixture", maps={}, evidence={"hidden": item},
                                      machine={"hidden": dict(rating="REVIEW_REQUIRED", suggestion="REVIEW_REQUIRED")}))

            def fill(role, name, coverage):
                path = folder / (role + ".json")
                form = read(path)
                self.assertNotIn("hidden", str(form))
                self.assertNotIn("REVIEW_REQUIRED", str(form))
                form["reviewer"] = name
                form["rows"][0].update(seconds=12, decision=dict(
                    rating="FAIL", outcome="COMPLETE_ANSWER", tags=[], note="演练缺要点", support=[], coverage=coverage))
                write(path, form)
                return path

            a = fill("A", "rev_a", [True, False])
            b = fill("B", "REV_A", [False, True])
            with self.assertRaisesRegex(ValueError, "不同"):
                compare(folder, a, b)
            fill("B", "rev_b", [False, True])
            bad = read(b)
            bad["rows"][0]["evidence"]["answer"] = "被改写"
            write(folder / "bad.json", bad)
            with self.assertRaisesRegex(ValueError, "修改"):
                compare(folder, a, folder / "bad.json")
            self.assertEqual(compare(folder, a, b)["disputed"], 1)
            self.assertFalse((folder / "locked.json").exists())
            c = fill("C", "rev_a", [False, False])
            with self.assertRaisesRegex(ValueError, "不同"):
                finish(folder, c)
            report = finish(folder, fill("C", "rev_c", [False, False]))
            self.assertEqual(report["reviewSeconds"], 36)
            self.assertIsNone(report["humanAgreement"]["kappa"])
            self.assertIsNone(report["calibration"]["postVeto"]["falsePassRate"])
            self.assertEqual(report["detectedAmongAllNegatives"]["rate"], 0)
            self.assertEqual(len(read(folder / "negative-candidates.json")), 1)
            with self.assertRaisesRegex(ValueError, "锁定"):
                finish(folder, c)
