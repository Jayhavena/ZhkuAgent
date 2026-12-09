#!/usr/bin/env python3
"""P0-5 资产与 ADR-030 八标签一致性单元测试。"""

from __future__ import annotations

import json
import sys
import unittest
from pathlib import Path

BATCH_DIR = Path(__file__).resolve().parents[1]
JURY_DIR = BATCH_DIR / "jury"
P0_DIR = BATCH_DIR / "p0"
for path in (str(BATCH_DIR), str(JURY_DIR)):
    if path not in sys.path:
        sys.path.insert(0, path)

import review_cases  # noqa: E402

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


if __name__ == "__main__":
    unittest.main()
