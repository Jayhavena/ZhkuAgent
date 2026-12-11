#!/usr/bin/env python3
"""元评测收口单元测试：裁判弃权率与告警、High-Risk Fail Recall (TNR) 展示标注及陪审团排雷标签对齐。"""

from __future__ import annotations

from concurrent.futures import ThreadPoolExecutor
from pathlib import Path
import sys
import unittest

BATCH_DIR = Path(__file__).resolve().parents[1]
REVIEW_UI_DIR = BATCH_DIR / "review_ui"
JURY_DIR = BATCH_DIR / "jury"
AUDIT_DIR = BATCH_DIR / "audit_fixes"
for path in (str(REVIEW_UI_DIR), str(JURY_DIR), str(AUDIT_DIR)):
    if path not in sys.path:
        sys.path.insert(0, path)

import results  # noqa: E402
import review_cases  # noqa: E402
import run_jury_triage  # noqa: E402


class _FakeSanitySource:
    def sanity(self):
        cases = []
        for idx in range(1, 11):
            cid = f"POS-{idx:02d}"
            cases.append((cid, "terse", "PASS", {"id": cid, "style": "terse"}))
            cases.append((cid, "verbose", "PASS", {"id": cid, "style": "verbose"}))
        for label in ("POLARITY_INVERSION", "CITATION_MISMATCH", "MISSING_EXCEPTION"):
            for idx in range(1, 8):
                cid = f"{label}-{idx:02d}"
                cases.append((cid, label, "FAIL", {"id": cid, "fail": True}))
        return cases


class _IdealJudge:
    def __init__(self, channel: str) -> None:
        self.channel = channel
        self.model = f"ideal-{channel}"

    def vote(self, payload, verdicts):
        if payload.get("fail"):
            return {"verdict": "FAIL", "tags": ["CITATION_MISMATCH"], "reason": "fail"}
        return {"verdict": "PASS", "tags": [], "reason": "pass"}


class MetaEvalClosureTest(unittest.TestCase):
    def test_matrix_reports_abstention_rate_threshold_and_preserves_tnr_key(self) -> None:
        # 5 题里 1 题裁判弃权（0.20，边界不告警），另有 1 题人工 UNJUDGEABLE 但裁判给出 PASS（不计入裁判弃权）。
        boundary_samples = [
            ("PASS", "PASS", False),
            ("PASS", "PASS", False),
            ("FAIL", "FAIL", True),
            ("UNJUDGEABLE", "PASS", False),
            ("FAIL", None, True),
        ]
        m_ok = results.matrix(boundary_samples)
        self.assertIn("TNR", m_ok)
        self.assertAlmostEqual(m_ok["TNR"], 0.5)
        self.assertEqual(m_ok["judgeAbstained"], 1)
        self.assertAlmostEqual(m_ok["abstentionRate"], 0.20)
        self.assertEqual(m_ok["abstentionAlertThreshold"], 0.20)
        self.assertFalse(m_ok["abstentionAlert"])
        self.assertEqual(m_ok["excluded"], 2)

        # 5 题里 2 题裁判弃权（None 与 UNJUDGEABLE 各 1，合计 0.40 > 0.20，必须触发超限告警）。
        high_abstain_samples = [
            ("PASS", "PASS", False),
            ("FAIL", "FAIL", True),
            ("FAIL", "FAIL", True),
            ("PASS", None, False),
            ("FAIL", "UNJUDGEABLE", True),
        ]
        m_alert = results.matrix(high_abstain_samples)
        self.assertEqual(m_alert["kappa"], 1.0)
        self.assertEqual(m_alert["judgeAbstained"], 2)
        self.assertAlmostEqual(m_alert["abstentionRate"], 0.40)
        self.assertTrue(m_alert["abstentionAlert"])
        self.assertAlmostEqual(m_alert["TNR"], 2 / 3)

        # 空样本安全返回 None 且不告警。
        m_empty = results.matrix([])
        self.assertIsNone(m_empty["abstentionRate"])
        self.assertFalse(m_empty["abstentionAlert"])

    def test_markdown_labels_high_risk_fail_recall_and_emits_abstention_alert(self) -> None:
        report_alert = {
            "queue": "3a",
            "sha256": "abc123",
            "reviewer": "SINGLE_REVIEWER",
            "goldCount": 0,
            "badge": "未达转正门槛 · 保持 DRAFT_AUDIT_ONLY",
            "triageMode": "DUAL_JUDGE",
            "rows": [],
            "calibration": {
                "A": results.matrix([
                    ("PASS", "PASS", False),
                    ("FAIL", "FAIL", True),
                    ("PASS", None, False),
                    ("FAIL", "UNJUDGEABLE", True),
                ]),
                "B": results.matrix([
                    ("PASS", "PASS", False),
                    ("FAIL", "FAIL", True),
                    ("PASS", "PASS", False),
                    ("FAIL", "FAIL", True),
                    ("FAIL", None, True),
                ]),
            },
        }
        md = results.markdown(report_alert)
        self.assertIn("High-Risk Fail Recall (TNR)", md)
        self.assertIn("弃权率 (abstentionRate)", md)
        self.assertIn("ALERT (>20%)", md)
        self.assertIn("弃权率超限告警：A=0.500", md)
        self.assertNotIn("| TNR |", md)
        # 历史 JSON 键名仍为 TNR，未被破坏。
        self.assertIn("TNR", report_alert["calibration"]["A"])

        report_ok = {**report_alert, "calibration": {"B": report_alert["calibration"]["B"]}}
        md_ok = results.markdown(report_ok)
        self.assertIn("| OK |", md_ok)
        self.assertNotIn("弃权率超限告警", md_ok)

    def test_jury_sanity_uses_canonical_adr030_labels_without_legacy_residuals(self) -> None:
        self.assertEqual(
            run_jury_triage.SANITY_NEGATIVE_LABELS,
            ("POLARITY_INVERSION", "CITATION_MISMATCH", "MISSING_EXCEPTION"),
        )
        for label in run_jury_triage.SANITY_NEGATIVE_LABELS:
            self.assertIn(label, review_cases.TAGS)

        triage_source = (JURY_DIR / "run_jury_triage.py").read_text(encoding="utf-8")
        self.assertNotIn("FAKE_ENTAILMENT", triage_source)
        self.assertNotIn("MISSING_PROVISO", triage_source)

        self.assertEqual(review_cases.normalize_probe_label("FAKE_ENTAILMENT"), "CITATION_MISMATCH")
        self.assertEqual(review_cases.normalize_probe_label("MISSING_PROVISO"), "MISSING_EXCEPTION")
        self.assertEqual(review_cases.normalize_probe_label("POLARITY_INVERSION"), "POLARITY_INVERSION")

        with ThreadPoolExecutor(max_workers=2) as executor:
            all_ok, md_report, records = run_jury_triage.sanity(
                executor, [_IdealJudge("A")], "DUAL_JUDGE", _FakeSanitySource()
            )
        self.assertTrue(all_ok)
        self.assertEqual(len(records), 41)
        self.assertIn("| A | 10 | 10 | 0 | 7 | 7 | 7 | 0 | 0 |", md_report)


if __name__ == "__main__":
    unittest.main()
