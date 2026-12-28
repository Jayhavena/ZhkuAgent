"""只演练本地文件流转，不对真实样本写入人工决定。"""
import json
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

            # 故障注入 2: 写入 pair.sha.json 后、写入 C.json 前中断，由 Desk 触发恢复（依赖持久化 return-A/B）
            write(folder / "return-A.json", read(a))
            write(folder / "return-B.json", read(b))
            (folder / "C.json").unlink()
            desk = Desk(folder)
            tokens_a = [r["token"] for r in read(a)["rows"]]
            out_a = desk.route("/api/eval/desk/open", dict(tokens=tokens_a, reviewer="rev_a"))
            self.assertTrue(out_a["submitted"])
            self.assertTrue((folder / "C.json").exists())
            self.assertEqual(read(folder / "pair.json")["mapping"], original_mapping)

            # 故障注入 3: 缺失 pair.sha.json 时直接打开 C 端仍可幂等恢复（核对持久化 return-A/B）
            (folder / "pair.sha.json").unlink()
            (folder / "C.json").unlink()
            tokens_c = list(original_mapping)
            out_c = desk.route("/api/eval/desk/open", dict(tokens=tokens_c, reviewer="rev_c"))
            self.assertTrue(out_c["arbitration"])
            self.assertTrue((folder / "pair.sha.json").exists())
            self.assertTrue((folder / "C.json").exists())

            # 幂等重复调用 compare 使用不同内容时必须拒绝覆盖
            bad_b = fill("B", "rev_b", [False, False])
            with self.assertRaisesRegex(ValueError, "不一致"):
                compare(folder, a, bad_b)

    def test_recover_rejects_tampered_pair_when_sha_missing(self):
        from eval_desk import Desk
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp) / "tampered-pair"
            item = dict(question="测试题", answer="演练回答", claims=[], citations=[], reference=[],
                        allowedOutcomes=["COMPLETE_ANSWER"], requiredPoints=["甲", "乙"], forbiddenTraps=[])
            freeze_batch(folder, dict(dataset="SIMULATION", source="fixture", maps={}, evidence={"hidden": item},
                                      machine={"hidden": dict(rating="REVIEW_REQUIRED", suggestion="REVIEW_REQUIRED")}))

            def fill(role, name, coverage, seconds=10):
                path = folder / (role + ".json")
                form = read(path)
                form["reviewer"] = name
                form["rows"][0].update(seconds=seconds, decision=dict(
                    rating="FAIL", outcome="COMPLETE_ANSWER", tags=[], note="缺要点", support=[], coverage=coverage))
                write(path, form)
                return path

            a = fill("A", "rev_a", [True, False], seconds=10)
            b = fill("B", "rev_b", [False, True], seconds=12)
            write(folder / "return-A.json", read(a))
            write(folder / "return-B.json", read(b))
            self.assertEqual(compare(folder, a, b)["status"], "WAITING_FOR_ARBITRATION")
            original_pair = read(folder / "pair.json")

            # 篡改 pair 中的评分 / 耗时 / 代号，并删除 pair.sha.json 与 C.json
            for mutate in (
                lambda p: p["A"]["decisions"]["hidden"].update(coverage=[False, True]),
                lambda p: p["A"]["decisions"]["hidden"].update(seconds=999),
                lambda p: p["B"].update(reviewer="evil_b"),
            ):
                tampered = read(folder / "pair.json")
                # 每次基于原始 pair 构造篡改副本
                tampered = json.loads(json.dumps(original_pair))
                mutate(tampered)
                write(folder / "pair.json", tampered)
                if (folder / "pair.sha.json").exists():
                    (folder / "pair.sha.json").unlink()
                if (folder / "C.json").exists():
                    (folder / "C.json").unlink()
                with self.assertRaises(ValueError):
                    compare(folder, a, b)
                self.assertFalse((folder / "pair.sha.json").exists())
                self.assertFalse((folder / "C.json").exists())
                desk = Desk(folder)
                tokens_a = [r["token"] for r in read(a)["rows"]]
                with self.assertRaises(ValueError):
                    desk.route("/api/eval/desk/open", dict(tokens=tokens_a, reviewer="rev_a"))
                self.assertFalse((folder / "pair.sha.json").exists())
                self.assertFalse((folder / "C.json").exists())

    def test_recover_rejects_missing_or_inconsistent_returns_before_lock(self):
        from eval_desk import Desk
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp) / "missing-returns-agreed"
            item = dict(question="测试题", answer="演练回答", claims=[], citations=[], reference=[],
                        allowedOutcomes=["COMPLETE_ANSWER"], requiredPoints=["甲"], forbiddenTraps=[])
            freeze_batch(folder, dict(dataset="SIMULATION", source="fixture", maps={}, evidence={"hidden": item},
                                      machine={"hidden": dict(rating="PASS", suggestion="PASS")}))

            def fill(role, name, seconds=8):
                path = folder / (role + ".json")
                form = read(path)
                form["reviewer"] = name
                form["rows"][0].update(seconds=seconds, decision=dict(
                    rating="PASS", outcome="COMPLETE_ANSWER", tags=[], note="一致", support=[], coverage=[True]))
                write(path, form)
                return path

            a = fill("A", "rev_a", seconds=8)
            b = fill("B", "rev_b", seconds=9)
            report = compare(folder, a, b)
            self.assertEqual(report["status"], "LOCKED_FOR_ANALYSIS_ONLY")
            for name in ("locked.json", "analysis.json", "negative-candidates.json", "pair.sha.json"):
                (folder / name).unlink()
            desk = Desk(folder)
            tokens_a = [r["token"] for r in read(a)["rows"]]

            # 1) 原始 return-A.json / return-B.json 缺失：不得恢复或锁定
            with self.assertRaisesRegex(ValueError, "原始"):
                desk.route("/api/eval/desk/open", dict(tokens=tokens_a, reviewer="rev_a"))
            self.assertFalse((folder / "pair.sha.json").exists())
            self.assertFalse((folder / "locked.json").exists())

            # 2) return-A.json 与 pair 不一致（改了耗时）：不得恢复或锁定
            bad_a = read(a)
            bad_a["rows"][0]["seconds"] = 77
            write(folder / "return-A.json", bad_a)
            write(folder / "return-B.json", read(b))
            with self.assertRaisesRegex(ValueError, "不一致"):
                desk.route("/api/eval/desk/open", dict(tokens=tokens_a, reviewer="rev_a"))
            self.assertFalse((folder / "pair.sha.json").exists())
            self.assertFalse((folder / "locked.json").exists())

            # 3) 恢复一致的 return-A.json 后，Desk 正常补写 SHA 并完成锁定
            write(folder / "return-A.json", read(a))
            out = desk.route("/api/eval/desk/open", dict(tokens=tokens_a, reviewer="rev_a"))
            self.assertTrue(out["submitted"])
            self.assertTrue((folder / "pair.sha.json").exists())
            self.assertTrue((folder / "locked.json").exists())

    def test_arbitration_lock_rejects_missing_or_inconsistent_returns(self):
        from eval_desk import Desk
        with tempfile.TemporaryDirectory() as tmp:
            folder = Path(tmp) / "arb-missing-returns"
            item = dict(question="测试题", answer="演练回答", claims=[], citations=[], reference=[],
                        allowedOutcomes=["COMPLETE_ANSWER"], requiredPoints=["甲"], forbiddenTraps=[])
            freeze_batch(folder, dict(dataset="SIMULATION", source="fixture", maps={}, evidence={"hidden": item},
                                      machine={"hidden": dict(rating="REVIEW_REQUIRED", suggestion="REVIEW_REQUIRED")}))

            def fill(role, name, rating, coverage, seconds):
                path = folder / (role + ".json")
                form = read(path)
                form["reviewer"] = name
                form["rows"][0].update(seconds=seconds, decision=dict(
                    rating=rating, outcome="COMPLETE_ANSWER", tags=[], note="核验依据", support=[], coverage=coverage))
                write(path, form)
                return path

            a = fill("A", "rev_a", "UNJUDGEABLE", [None], 6)
            b = fill("B", "rev_b", "FAIL", [False], 7)
            write(folder / "return-A.json", read(a))
            write(folder / "return-B.json", read(b))
            self.assertEqual(compare(folder, a, b)["status"], "WAITING_FOR_ARBITRATION")
            c = fill("C", "rev_c", "PASS", [True], 8)
            tokens_c = [r["token"] for r in read(c)["rows"]]
            desk = Desk(folder)
            opened = desk.route("/api/eval/desk/open", dict(tokens=tokens_c, reviewer="rev_c"))
            row = dict(decision=read(c)["rows"][0]["decision"], seconds=8, idle=0)
            saved = desk.route("/api/eval/desk/save", dict(tokens=tokens_c, reviewer="rev_c",
                                                           index=0, version=opened["version"], row=row))

            # 1) 原始 return-A.json 缺失：C 提交仲裁时不得锁定
            (folder / "return-A.json").unlink()
            with self.assertRaisesRegex(ValueError, "原始"):
                desk.route("/api/eval/desk/submit", dict(tokens=tokens_c, reviewer="rev_c", version=saved["version"]))
            self.assertFalse((folder / "locked.json").exists())

            # 2) return-A.json 内容被篡改（不一致）：C 提交仲裁时不得锁定
            bad_a = read(a)
            bad_a["rows"][0]["seconds"] = 99
            write(folder / "return-A.json", bad_a)
            with self.assertRaisesRegex(ValueError, "不一致"):
                desk.route("/api/eval/desk/submit", dict(tokens=tokens_c, reviewer="rev_c", version=saved["version"]))
            self.assertFalse((folder / "locked.json").exists())

            # 3) 恢复一致的 return-A.json 后，C 可完成仲裁锁定
            write(folder / "return-A.json", read(a))
            out = desk.route("/api/eval/desk/submit", dict(tokens=tokens_c, reviewer="rev_c", version=saved["version"]))
            self.assertTrue(out["submitted"])
            self.assertTrue((folder / "locked.json").exists())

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

