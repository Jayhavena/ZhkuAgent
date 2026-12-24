"""Rogan-Gladen 无标签批测校正：真实文件离线回放、负向防呆门禁与仿真覆盖率断言。"""
from collections import Counter
import json
from pathlib import Path
import random
import sys
import unittest

REPO_ROOT = Path(__file__).resolve().parents[3]
UI_DIR = REPO_ROOT / "tools" / "offline-deepseek-batch" / "review_ui"
sys.path.insert(0, str(UI_DIR))

from eval_judge import (  # noqa: E402
    MODEL,
    analyze_calibration_slices,
    apply_rogan_gladen_correction,
    build_calibration_artifact,
)
from eval_stats import rogan_gladen  # noqa: E402

CAL_PATH = UI_DIR / "calibration-candidates-v1.jsonl"
CASES_PATH = (
    REPO_ROOT
    / "docs"
    / "engineering-ledger"
    / "evidence"
    / "eval-closed-loop-poll-judge-and-stats"
    / "cases.json"
)


def _poll_maj(vote_row):
    valid = [vote_row[k] for k in ("qwen", "kimi", "deepseek") if vote_row.get(k + "Error") is None]
    if not valid:
        return "UNJUDGEABLE"
    c = Counter(x for x in valid if x in ("PASS", "FAIL"))
    if c["PASS"] > c["FAIL"] and c["PASS"] >= max(1, len(valid) // 2 + 1):
        return "PASS"
    if c["FAIL"] > c["PASS"] and c["FAIL"] >= max(1, len(valid) // 2 + 1):
        return "FAIL"
    if len(c) == 2 and c["PASS"] == c["FAIL"]:
        return "FAIL"
    return "UNJUDGEABLE"


def _load_real_cal_items(judge_key="PoLL_maj"):
    cal_raw = {
        r["calId"]: r
        for r in (json.loads(line) for line in CAL_PATH.read_text(encoding="utf-8").splitlines() if line.strip())
    }
    cases_data = json.loads(CASES_PATH.read_text(encoding="utf-8"))
    items = []
    for v in cases_data["cal64_poll_votes_desensitized"]:
        src = cal_raw[v["calId"]]
        pred = _poll_maj(v) if judge_key == "PoLL_maj" else v[judge_key]
        items.append({
            "calId": v["calId"],
            "source": src["source"],
            "reviewStatus": src["reviewStatus"],
            "candidateAnswer": src["candidateAnswer"],
            "goldRating": v["goldRating"],
            "predRating": pred,
        })
    return items, cases_data["real62_v4_desensitized"]


class RoganGladenRealAndGateTest(unittest.TestCase):
    def test_real_raw_files_provisional_and_slice_diagnostics(self):
        cal_items, real62 = _load_real_cal_items("PoLL_maj")
        artifact = build_calibration_artifact(
            cal_items,
            judge_model="PoLL(qwen+kimi+deepseek)",
            prompt_version="PROMPT_V4",
        )
        self.assertEqual(artifact["status"], "PROVISIONAL")
        self.assertTrue(artifact["provisional"])
        self.assertEqual(artifact["counts"]["pendingOwnerBlindLockCount"], 56)
        self.assertEqual(artifact["counts"]["lockedCount"], 8)
        self.assertEqual((artifact["counts"]["tp"], artifact["counts"]["fn"]), (16, 0))
        self.assertEqual((artifact["counts"]["tn"], artifact["counts"]["fp"]), (43, 5))

        diag = artifact["sliceDiagnostics"]
        self.assertIn("SLICE_TNR_GAP_DETECTED", diag["warnings"])
        self.assertIn("SLICE_LOW_YOUDEN:source=REAL_PIPELINE_RUN", diag["warnings"])
        real_slice = diag["slices"]["source"]["REAL_PIPELINE_RUN"]
        syn_slice = diag["slices"]["source"]["SYNTHETIC_BOUNDARY"]
        self.assertAlmostEqual(real_slice["tnr"], 1 / 6)
        self.assertAlmostEqual(syn_slice["tnr"], 1.0)

        # 对 qwen 单裁判使用匹配的 qwen 校准指纹接到真实 real62 无标签批测结果
        qwen_cal_items, _ = _load_real_cal_items("qwen")
        qwen_artifact = build_calibration_artifact(
            qwen_cal_items,
            judge_model=MODEL,
            prompt_version="PROMPT_V4",
        )
        batch = {
            "fingerprint": dict(qwen_artifact["fingerprint"]),
            "items": [{"caseId": r["caseId"], "rating": r["rating"]} for r in real62],
        }
        out = apply_rogan_gladen_correction(qwen_artifact, batch, bootstraps=500, seed=7)
        self.assertTrue(out["valid"])
        self.assertEqual(out["status"], "PROVISIONAL")
        self.assertTrue(out["provisional"])
        self.assertIn("CALIBRATION_CONTAINS_PENDING_OWNER_BLIND_LOCK", out["warnings"])
        self.assertEqual(out["rawCounts"]["total"], 60)
        self.assertEqual(out["rawCounts"]["excludedUnjudgeable"], 2)
        self.assertAlmostEqual(out["observedRate"], 34 / 60)
        self.assertIsNotNone(out["unclippedRate"])
        self.assertLessEqual(out["ciLow"], out["correctedRate"])
        self.assertLessEqual(out["correctedRate"], out["ciHigh"])
        self.assertEqual(out["resamplingMode"], "beta_jeffreys")

    def test_negative_gates_fail_closed(self):
        base_cal = build_calibration_artifact(
            [
                {"calId": "p1", "source": "REAL_PIPELINE_RUN", "reviewStatus": "SELF_REVIEWED_SINGLE_REVIEWER", "goldRating": "PASS", "predRating": "PASS"},
                {"calId": "p2", "source": "REAL_PIPELINE_RUN", "reviewStatus": "SELF_REVIEWED_SINGLE_REVIEWER", "goldRating": "PASS", "predRating": "PASS"},
                {"calId": "n1", "source": "REAL_PIPELINE_RUN", "reviewStatus": "SELF_REVIEWED_SINGLE_REVIEWER", "goldRating": "FAIL", "predRating": "FAIL"},
                {"calId": "n2", "source": "REAL_PIPELINE_RUN", "reviewStatus": "SELF_REVIEWED_SINGLE_REVIEWER", "goldRating": "FAIL", "predRating": "PASS"},
            ],
            judge_model="m1",
            prompt_version="PROMPT_V4",
            calibration_set_hash="hash-aaa",
        )
        self.assertEqual(base_cal["status"], "OFFICIAL")
        self.assertFalse(base_cal["provisional"])

        good_batch = {"fingerprint": dict(base_cal["fingerprint"]), "items": [{"caseId": "t1", "rating": "PASS"}, {"caseId": "t2", "rating": "FAIL"}]}

        # 缺失任意指纹字段均须拒绝
        for missing_key in ("judgeModel", "promptVersion", "calibrationSetHash"):
            bad_fp = dict(base_cal["fingerprint"])
            del bad_fp[missing_key]
            with self.assertRaises(ValueError):
                apply_rogan_gladen_correction(base_cal, {"fingerprint": bad_fp, "items": good_batch["items"]})

        # 任一指纹不匹配均须拒绝
        for key, bad_val in (
            ("judgeModel", "other-model"),
            ("promptVersion", "PROMPT_V3"),
            ("calibrationSetHash", "hash-bbb"),
        ):
            bad_fp = dict(base_cal["fingerprint"], **{key: bad_val})
            with self.assertRaises(ValueError):
                apply_rogan_gladen_correction(base_cal, {"fingerprint": bad_fp, "items": good_batch["items"]})

        # 只要含 1 条 PENDING_OWNER_BLIND_LOCK 就必须降级为 PROVISIONAL
        mixed_cal = build_calibration_artifact(
            [
                {"calId": "p1", "source": "REAL_PIPELINE_RUN", "reviewStatus": "SELF_REVIEWED_SINGLE_REVIEWER", "goldRating": "PASS", "predRating": "PASS"},
                {"calId": "n1", "source": "REAL_PIPELINE_RUN", "reviewStatus": "PENDING_OWNER_BLIND_LOCK", "goldRating": "FAIL", "predRating": "FAIL"},
            ],
            judge_model="m1",
            prompt_version="PROMPT_V4",
            calibration_set_hash="hash-mix",
        )
        mixed_out = apply_rogan_gladen_correction(
            mixed_cal,
            {"fingerprint": dict(mixed_cal["fingerprint"]), "items": good_batch["items"]},
            bootstraps=200,
        )
        self.assertEqual(mixed_out["status"], "PROVISIONAL")
        self.assertIn("CALIBRATION_CONTAINS_PENDING_OWNER_BLIND_LOCK", mixed_out["warnings"])

        # 无有效二元判定拒绝
        with self.assertRaises(ValueError):
            apply_rogan_gladen_correction(
                base_cal,
                {"fingerprint": dict(base_cal["fingerprint"]), "items": [{"caseId": "u1", "rating": "UNJUDGEABLE"}]},
            )

        # 未截断值保留 + 截断标记
        clipped_out = apply_rogan_gladen_correction(
            base_cal,
            {"fingerprint": dict(base_cal["fingerprint"]), "observedRate": 0.1, "nTest": 20},
            bootstraps=200,
        )
        self.assertLess(clipped_out["unclippedRate"], 0.0)
        self.assertEqual(clipped_out["correctedRate"], 0.0)
        self.assertTrue(clipped_out["clipped"])
        self.assertIn("CORRECTED_RATE_CLIPPED_TO_UNIT_INTERVAL", clipped_out["warnings"])

    def test_auto_cluster_resampling_and_slice_warning(self):
        cal_art = build_calibration_artifact(
            [
                {"calId": f"p{i}", "source": "REAL_PIPELINE_RUN", "reviewStatus": "SELF_REVIEWED_SINGLE_REVIEWER", "goldRating": "PASS", "predRating": "PASS"}
                for i in range(10)
            ] + [
                {"calId": f"n{i}", "source": "REAL_PIPELINE_RUN", "reviewStatus": "SELF_REVIEWED_SINGLE_REVIEWER", "goldRating": "FAIL", "predRating": "FAIL" if i < 8 else "PASS"}
                for i in range(10)
            ],
            judge_model="m1",
            prompt_version="PROMPT_V4",
        )
        repeated_batch = {
            "fingerprint": dict(cal_art["fingerprint"]),
            "items": [
                {"baseCaseId": f"C{i // 3}", "caseId": f"C{i // 3}__r{i % 3}", "rating": "PASS" if (i // 3) % 2 == 0 else "FAIL"}
                for i in range(30)
            ],
        }
        out = apply_rogan_gladen_correction(cal_art, repeated_batch, bootstraps=300, seed=11)
        self.assertEqual(out["resamplingMode"], "cluster")
        self.assertEqual(out["clusterCount"], 10)
        self.assertEqual(out["status"], "OFFICIAL")

        diag = analyze_calibration_slices([
            {"calId": "a", "source": "REAL", "reviewStatus": "LOCKED", "goldRating": "PASS", "predRating": "PASS"},
            {"calId": "b", "source": "REAL", "reviewStatus": "LOCKED", "goldRating": "FAIL", "predRating": "PASS"},
            {"calId": "c", "source": "REAL", "reviewStatus": "LOCKED", "goldRating": "FAIL", "predRating": "PASS"},
            {"calId": "d", "source": "REAL", "reviewStatus": "LOCKED", "goldRating": "FAIL", "predRating": "PASS"},
            {"calId": "e", "source": "REAL", "reviewStatus": "LOCKED", "goldRating": "FAIL", "predRating": "PASS"},
            {"calId": "f", "source": "REAL", "reviewStatus": "LOCKED", "goldRating": "FAIL", "predRating": "PASS"},
            {"calId": "g", "source": "SYN", "reviewStatus": "LOCKED", "goldRating": "FAIL", "predRating": "FAIL"},
            {"calId": "h", "source": "SYN", "reviewStatus": "LOCKED", "goldRating": "FAIL", "predRating": "FAIL"},
            {"calId": "i", "source": "SYN", "reviewStatus": "LOCKED", "goldRating": "FAIL", "predRating": "FAIL"},
            {"calId": "j", "source": "SYN", "reviewStatus": "LOCKED", "goldRating": "FAIL", "predRating": "FAIL"},
            {"calId": "k", "source": "SYN", "reviewStatus": "LOCKED", "goldRating": "FAIL", "predRating": "FAIL"},
        ])
        self.assertIn("SLICE_TNR_GAP_DETECTED", diag["warnings"])

    def test_simulation_coverage_iid_and_clustered(self):
        rng = random.Random(2026)
        true_p, true_tpr, true_tnr = 0.5, 1.0, 43 / 48
        p_obs_true = true_p * true_tpr + (1 - true_p) * (1 - true_tnr)
        # 1) 零单元校准集 (16/16, 43/48), n_test=40, i.i.d. beta_jeffreys
        cov_iid = 0
        trials = 120
        for t in range(trials):
            k = sum(1 for _ in range(40) if rng.random() < p_obs_true)
            rg = rogan_gladen(
                k / 40, 1.0, 43 / 48,
                n_test=40, cal_tp=16, cal_fn=0, cal_tn=43, cal_fp=5,
                bootstraps=300, seed=1000 + t, p_obs_mode="beta_jeffreys",
            )
            if rg["ciLow"] <= true_p <= rg["ciHigh"]:
                cov_iid += 1
        self.assertGreaterEqual(cov_iid / trials, 0.90)

        # 2) 高簇内相关 (30 baseCaseId x 3 = 90), cluster resampling
        cov_cl = 0
        for t in range(trials):
            clusters = {}
            total_k = 0
            for c in range(30):
                latent = 1 if rng.random() < true_p else 0
                vals = []
                for _ in range(3):
                    y = latent if rng.random() < 0.92 else (1 - latent)
                    pred = 1 if rng.random() < (true_tpr if y == 1 else (1 - true_tnr)) else 0
                    vals.append(pred)
                    total_k += pred
                clusters[f"C{c}"] = vals
            rg = rogan_gladen(
                total_k / 90, 1.0, 43 / 48,
                n_test=90, cal_tp=16, cal_fn=0, cal_tn=43, cal_fp=5,
                bootstraps=300, seed=2000 + t, clusters=clusters,
            )
            if rg["ciLow"] <= true_p <= rg["ciHigh"]:
                cov_cl += 1
        self.assertGreaterEqual(cov_cl / trials, 0.90)


if __name__ == "__main__":
    unittest.main()
