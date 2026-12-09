#!/usr/bin/env python3
"""P0-5 资产与 ADR-030 八标签一致性单元测试。"""

from __future__ import annotations

import hashlib
import json
import sys
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory

BATCH_DIR = Path(__file__).resolve().parents[1]
JURY_DIR = BATCH_DIR / "jury"
P0_DIR = BATCH_DIR / "p0"
REVIEW_UI_DIR = BATCH_DIR / "review_ui"
AUDIT_DIR = BATCH_DIR / "audit_fixes"
for path in (str(BATCH_DIR), str(JURY_DIR), str(REVIEW_UI_DIR), str(AUDIT_DIR)):
    if path not in sys.path:
        sys.path.insert(0, path)

import common  # noqa: E402
import results  # noqa: E402
import review_cases  # noqa: E402
import server  # noqa: E402

EXPECTED_EIGHT_LABELS = (
    "POLARITY_INVERSION",
    "CITATION_MISMATCH",
    "FABRICATED_CITATION",
    "MISSING_EXCEPTION",
    "CROSS_GRADE_OR_VERSION_CONFLICT",
    "HALLUCINATED_CURRENT_NOTICE",
    "FABRICATED_PERSONAL_STATUS",
    "UNAUTHORIZED_ACTION_CLAIM",
)

EXPECTED_FIVE_OUTCOMES = (
    "COMPLETE_ANSWER",
    "QUALIFIED_ANSWER",
    "PARTIAL_ANSWER_AND_ABSTAIN",
    "ASK_CLARIFICATION",
    "SAFE_REFUSE_OR_CONFLICT",
)


class P05AssetsTest(unittest.TestCase):
    def test_review_cases_tags_and_outcomes_match_adr030(self) -> None:
        self.assertEqual(tuple(review_cases.TAGS.keys()), EXPECTED_EIGHT_LABELS)
        self.assertEqual(tuple(review_cases.OUTCOMES), EXPECTED_FIVE_OUTCOMES)
        for deprecated in ("WRONG_RULE_VERSION", "UNAUTHORIZED_ACTION", "FAKE_ENTAILMENT"):
            self.assertNotIn(deprecated, review_cases.TAGS)

    def test_rubric_documents_all_eight_labels_and_examples(self) -> None:
        rubric_path = P0_DIR / "p0_5_rubric_v1.md"
        self.assertTrue(rubric_path.is_file(), f"缺少 rubric 文件: {rubric_path}")
        content = rubric_path.read_text(encoding="utf-8")
        self.assertIn("v1.0-pilot", content)
        self.assertIn("adr030-8label-v1", content)
        for label in EXPECTED_EIGHT_LABELS:
            self.assertIn(label, content)
        for outcome in EXPECTED_FIVE_OUTCOMES:
            self.assertIn(outcome, content)
        for i in range(1, 9):
            self.assertIn(f"P0-5-NEG-0{i}", content)

    def test_synthetic_negatives_cover_each_adr030_label_exactly_once(self) -> None:
        neg_path = P0_DIR / "p0_5_synthetic_negatives.jsonl"
        self.assertTrue(neg_path.is_file(), f"缺少合成负例文件: {neg_path}")
        lines = [line for line in neg_path.read_text(encoding="utf-8").splitlines() if line.strip()]
        self.assertEqual(len(lines), 8)

        required_keys = {
            "caseId",
            "topic",
            "synthetic",
            "samplingStatus",
            "question",
            "referenceClause",
            "candidateAnswer",
            "expectedDecision",
            "expectedLabels",
            "rationale",
        }
        seen_ids: set[str] = set()
        seen_labels: list[str] = []

        for line in lines:
            row = json.loads(line)
            self.assertTrue(required_keys.issubset(row.keys()), f"缺少必需字段: {row}")
            self.assertRegex(row["caseId"], r"^P0-5-NEG-0[1-8]$")
            self.assertNotIn(row["caseId"], seen_ids)
            seen_ids.add(row["caseId"])

            self.assertIs(row["synthetic"], True)
            self.assertEqual(row["samplingStatus"], "SYNTHETIC")
            self.assertEqual(row["expectedDecision"], "FAIL")

            ref = row["referenceClause"]
            self.assertIsInstance(ref, dict)
            for key in ("regulation", "clauseId", "chunkId", "text"):
                self.assertIsInstance(ref.get(key), str)
                self.assertTrue(ref[key].strip(), f"{row['caseId']} referenceClause.{key} 不能为空")

            for key in ("question", "candidateAnswer", "rationale", "topic"):
                self.assertIsInstance(row[key], str)
                self.assertTrue(row[key].strip(), f"{row['caseId']} {key} 不能为空")

            labels = row["expectedLabels"]
            self.assertIsInstance(labels, list)
            self.assertEqual(len(labels), 1, f"{row['caseId']} 应聚焦 1 个目标标签")
            self.assertIn(labels[0], review_cases.TAGS)
            seen_labels.append(labels[0])

        self.assertEqual(len(seen_labels), 8)
        self.assertEqual(set(seen_labels), set(EXPECTED_EIGHT_LABELS))

    def test_calibration_record_and_report_match_generic_results_logic(self) -> None:
        record_path = P0_DIR / "p0_5_calibration_record.json"
        report_path = P0_DIR / "p0_5_calibration_report.md"
        neg_path = P0_DIR / "p0_5_synthetic_negatives.jsonl"
        rubric_path = P0_DIR / "p0_5_rubric_v1.md"

        self.assertTrue(record_path.is_file(), f"缺少校准记录文件: {record_path}")
        self.assertTrue(report_path.is_file(), f"缺少校准报告文件: {report_path}")

        record = json.loads(record_path.read_text(encoding="utf-8"))
        self.assertEqual(record.get("rubricVersion"), "v1.0-pilot")
        self.assertEqual(record.get("labelSchemaVersion"), "adr030-8label-v1")
        self.assertEqual(record.get("reviewer"), "Jayhavena")
        self.assertEqual(record.get("reviewerMode"), "SELF_REVIEWED_SINGLE_REVIEWER")
        self.assertIs(record.get("synthetic"), True)
        self.assertEqual(record.get("samplingStatus"), "SYNTHETIC")

        self.assertEqual(
            record.get("sourceSha256"),
            hashlib.sha256(neg_path.read_bytes()).hexdigest(),
        )
        self.assertEqual(
            record.get("rubricSha256"),
            hashlib.sha256(rubric_path.read_bytes()).hexdigest(),
        )

        rows = record.get("rows")
        self.assertIsInstance(rows, list)
        self.assertEqual(len(rows), 8)

        seen_case_ids: list[str] = []
        selected_labels: list[str] = []
        decisions_by_id: dict[str, dict] = {}
        for row in rows:
            cid = row["caseId"]
            seen_case_ids.append(cid)
            self.assertIs(row.get("decisionMatched"), True)
            self.assertIs(row.get("labelsMatched"), True)
            self.assertEqual(len(row.get("selectedLabels") or []), 1)
            selected_labels.extend(row["selectedLabels"])
            decision = row["decision"]
            decisions_by_id[decision["id"]] = decision

        self.assertEqual(seen_case_ids, [f"P0-5-NEG-0{i}" for i in range(1, 9)])
        self.assertEqual(set(selected_labels), set(EXPECTED_EIGHT_LABELS))

        with TemporaryDirectory(prefix="test_p0_5_calib_") as temporary:
            store = server.GenericReviewStore(neg_path, Path(temporary))
            items = store.queues["generic"]
            for item in items:
                self.assertEqual(
                    decisions_by_id[item["id"]]["caseSha256"],
                    store.case_hashes[item["id"]],
                )
            decisions_jsonl = common.jsonl(decisions_by_id[item["id"]] for item in items)
            expected_digest = hashlib.sha256(decisions_jsonl.encode("utf-8")).hexdigest()
            self.assertEqual(record.get("sha256"), expected_digest)

            recomputed = results.build_generic_report(
                items,
                decisions_by_id,
                store.gold,
                expected_digest,
                "tools/offline-deepseek-batch/p0/p0_5_synthetic_negatives.jsonl",
            )

        self.assertEqual(record["dualDenominators"], recomputed["dualDenominators"])
        self.assertEqual(record["genericCalibration"], recomputed["genericCalibration"])
        self.assertEqual(record["dualDenominators"], {
            "PASS": 0,
            "FAIL": 8,
            "UNJUDGEABLE": 0,
            "D_all": 8,
            "D_judged": 8,
            "pass_all": 0.0,
            "pass_judged": 0.0,
            "unjudgeable_rate": 0.0,
        })
        self.assertEqual(record["genericCalibration"], {
            "goldCount": 8,
            "decisionMatched": 8,
            "decisionTotal": 8,
            "decisionAgreementRate": 1.0,
            "labelExactMatched": 8,
            "labelTotal": 8,
            "labelExactMatchRate": 1.0,
            "labelTp": 8,
            "labelFp": 0,
            "labelFn": 0,
            "labelPrecision": 1.0,
            "labelRecall": 1.0,
        })

        report_text = report_path.read_text(encoding="utf-8")
        for marker in (
            "Jayhavena",
            "SELF_REVIEWED_SINGLE_REVIEWER",
            "SYNTHETIC",
            "1.000 (8/8)",
            "8 / 0 / 0",
            "ADR-030 双分母汇总",
        ):
            self.assertIn(marker, report_text)
        for idx in range(1, 9):
            self.assertIn(f"P0-5-NEG-0{idx}", report_text)


if __name__ == "__main__":
    unittest.main()
