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

    def test_compare_recovers_missing_sha_and_c_form_with_frozen_mapping(self):
        from eval_desk import Desk
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp) / "crash-disputed"
            item = dict(question="测试题", answer="演练回答", claims=[], citations=[], reference=[],
                        allowedOutcomes=["COMPLETE_ANSWER"], requiredPoints=["甲", "乙"], forbiddenTraps=[])
            freeze_batch(folder, dict(dataset="SIMULATION", source="fixture", maps={}, evidence={"hidden": item},
                                      machine={"hidden": dict(rating="REVIEW_REQUIRED", suggestion="REVIEW_REQUIRED")}))

            def fill(role, name, coverage):
                path = folder / (role + ".json")
                form = read(path)
                form["reviewer"] = name
                form["rows"][0].update(seconds=10, decision=dict(
                    rating="FAIL", outcome="COMPLETE_ANSWER", tags=[], note="缺要点", support=[], coverage=coverage))
                write(path, form)
                return path

            a = fill("A", "rev_a", [True, False])
            b = fill("B", "rev_b", [False, True])
            self.assertEqual(compare(folder, a, b)["status"], "WAITING_FOR_ARBITRATION")
            original_pair = read(folder / "pair.json")
            original_mapping = original_pair["mapping"]
            original_c = read(folder / "C.json")

            # 故障注入 1: 写入 pair.json 后、写入 pair.sha.json 和 C.json 前中断
            (folder / "pair.sha.json").unlink()
            (folder / "C.json").unlink()
            res = compare(folder, a, b)
            self.assertEqual(res, dict(status="WAITING_FOR_ARBITRATION", disputed=1))
            self.assertTrue((folder / "pair.sha.json").exists())
            self.assertTrue((folder / "C.json").exists())
            self.assertEqual(read(folder / "pair.json")["mapping"], original_mapping)
            self.assertEqual([r["token"] for r in read(folder / "C.json")["rows"]],
                             [r["token"] for r in original_c["rows"]])

            # 故障注入 2: 写入 pair.sha.json 后、写入 C.json 前中断，由 Desk 触发恢复
            (folder / "C.json").unlink()
            desk = Desk(folder)
            tokens_a = [r["token"] for r in read(a)["rows"]]
            out_a = desk.route("/api/eval/desk/open", dict(tokens=tokens_a, reviewer="rev_a"))
            self.assertTrue(out_a["submitted"])
            self.assertTrue((folder / "C.json").exists())
            self.assertEqual(read(folder / "pair.json")["mapping"], original_mapping)

            # 故障注入 3: 缺失 pair.sha.json 时直接打开 C 端仍可幂等恢复
            (folder / "pair.sha.json").unlink()
            (folder / "C.json").unlink()
            tokens_c = list(original_mapping)
            out_c = desk.route("/api/eval/desk/open", dict(tokens=tokens_c, reviewer="rev_c"))
            self.assertTrue(out_c["arbitration"])
            self.assertTrue((folder / "pair.sha.json").exists())
            self.assertTrue((folder / "C.json").exists())

            # 幂等重复调用 compare 使用不同内容时必须拒绝覆盖
            bad_b = fill("B", "rev_b", [False, False])
            with self.assertRaisesRegex(ValueError, "禁止覆盖"):
                compare(folder, a, bad_b)

    def test_compare_recovers_agreed_pair_before_lock(self):
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp) / "crash-agreed"
            item = dict(question="测试题", answer="演练回答", claims=[], citations=[], reference=[],
                        allowedOutcomes=["COMPLETE_ANSWER"], requiredPoints=["甲"], forbiddenTraps=[])
            freeze_batch(folder, dict(dataset="SIMULATION", source="fixture", maps={}, evidence={"hidden": item},
                                      machine={"hidden": dict(rating="PASS", suggestion="PASS")}))

            def fill(role, name):
                path = folder / (role + ".json")
                form = read(path)
                form["reviewer"] = name
                form["rows"][0].update(seconds=8, decision=dict(
                    rating="PASS", outcome="COMPLETE_ANSWER", tags=[], note="一致", support=[], coverage=[True]))
                write(path, form)
                return path

            a = fill("A", "rev_a")
            b = fill("B", "rev_b")
            # 模拟一致票已写入 pair.json 但尚未写入 pair.sha.json 和 locked.json
            report = compare(folder, a, b)
            self.assertEqual(report["status"], "LOCKED_FOR_ANALYSIS_ONLY")
            for name in ("locked.json", "analysis.json", "negative-candidates.json", "pair.sha.json"):
                (folder / name).unlink()
            recovered = compare(folder, a, b)
            self.assertEqual(recovered["status"], "LOCKED_FOR_ANALYSIS_ONLY")
            self.assertTrue((folder / "pair.sha.json").exists())
            self.assertTrue((folder / "locked.json").exists())

