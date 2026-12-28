"""validate_cases 的契约负例：开发集/留出集隔离、切片拒绝约束与数值断言。"""
import json
from pathlib import Path
import sys
import tempfile
import unittest

SCRIPT_DIR = Path(__file__).resolve().parents[1]
REPO_ROOT = SCRIPT_DIR.parents[1]
sys.path.insert(0, str(SCRIPT_DIR))

import validate_cases  # noqa: E402

REAL_SLICES = REPO_ROOT / "knowledge/src/test/resources/eval/slices"


def _case(case_id, split, slice_name, question, **overrides):
    refusal = slice_name == "must_refuse"
    case = {
        "caseId": case_id,
        "datasetSplit": split,
        "slice": slice_name,
        "question": question,
        "expectRefusal": refusal,
        "expectedChunkIds": [] if refusal else [f"chunk-{case_id}"],
        "expectedCitations": [] if refusal else [f"chunk-{case_id}"],
        "numericAssertions": [] if slice_name != "table_numeric"
        else [{"field": "数值", "expected": "1"}],
    }
    case.update(overrides)
    return case


def _doc(split, cases, schema_version=1):
    return {"schemaVersion": schema_version, "datasetSplit": split, "cases": cases}


def _write(directory, split, doc):
    (directory / f"{split}.json").write_text(
        json.dumps(doc, ensure_ascii=False), encoding="utf-8")


def _base_cases(split):
    prefix = "dev" if split == "dev" else "holdout"
    return [
        _case(f"{prefix}-table", split, "table_numeric", f"{prefix} 数值题"),
        _case(f"{prefix}-refuse", split, "must_refuse", f"{prefix} 拒答题"),
        _case(f"{prefix}-clause", split, "clause_exact", f"{prefix} 条款题"),
        _case(f"{prefix}-multi", split, "multi_condition", f"{prefix} 复合题"),
    ]


class ValidateCasesTest(unittest.TestCase):
    def test_real_slice_fixtures_pass_contract(self):
        result = validate_cases.validate_cases(REAL_SLICES)
        self.assertTrue(result["passed"], result["errors"])
        self.assertEqual(result["splits"]["dev"]["caseCount"], 8)
        self.assertEqual(result["splits"]["holdout"]["caseCount"], 8)
        for slice_name in validate_cases.SLICES:
            self.assertGreaterEqual(result["sliceCounts"][slice_name], 2)

    def _validate(self, dev_cases, holdout_cases):
        with tempfile.TemporaryDirectory() as tmp:
            directory = Path(tmp)
            _write(directory, "dev", _doc("dev", dev_cases))
            _write(directory, "holdout", _doc("holdout", holdout_cases))
            return validate_cases.validate_cases(directory)

    def _codes(self, result):
        return [error["code"] for error in result["errors"]]

    def test_explicit_candidate_cannot_also_claim_human_gold(self):
        for marker in ({"recordType": "RULE_AGENT_EVALUATION_CANDIDATE"}, {"labelStatus": "CANDIDATE"},
                       {"status": "CANDIDATE", "reviewStatus": "PENDING"}):
            with self.subTest(marker=marker):
                dev = _base_cases("dev")
                dev[0].update(marker, humanGold=True)
                result = self._validate(dev, _base_cases("holdout"))
                self.assertEqual(self._codes(result), ["CANDIDATE_CLAIMS_HUMAN_GOLD"])
                self.assertNotIn(dev[0]["question"], json.dumps(result, ensure_ascii=False))
                dev[0]["humanGold"] = False
                self.assertTrue(self._validate(dev, _base_cases("holdout"))["passed"])

    def test_candidate_answer_or_previous_status_does_not_describe_current_gold(self):
        dev = _base_cases("dev")
        dev[0].update(candidateAnswer="CANDIDATE", previousStatus="CANDIDATE", humanGold=True)
        self.assertTrue(self._validate(dev, _base_cases("holdout"))["passed"])

    def test_cross_split_question_overlap_is_rejected(self):
        dev = _base_cases("dev")
        holdout = _base_cases("holdout")
        holdout[0]["question"] = dev[0]["question"]
        result = self._validate(dev, holdout)
        self.assertFalse(result["passed"])
        self.assertIn("QUESTION_SPLIT_OVERLAP", self._codes(result))

    def test_duplicate_case_id_is_rejected(self):
        dev = _base_cases("dev")
        dev[1]["caseId"] = dev[0]["caseId"]
        result = self._validate(dev, _base_cases("holdout"))
        self.assertFalse(result["passed"])
        self.assertIn("DUPLICATE_CASE_ID", self._codes(result))

    def test_refusal_case_must_be_refusal_without_chunks(self):
        dev = _base_cases("dev")
        dev[1]["expectRefusal"] = False
        result = self._validate(dev, _base_cases("holdout"))
        self.assertIn("SLICE_REFUSAL_CONTRACT", self._codes(result))

        dev = _base_cases("dev")
        dev[1]["expectedChunkIds"] = ["unexpected-chunk"]
        result = self._validate(dev, _base_cases("holdout"))
        self.assertIn("SLICE_REFUSAL_CONTRACT", self._codes(result))

    def test_table_numeric_requires_numeric_assertions(self):
        dev = _base_cases("dev")
        dev[0]["numericAssertions"] = []
        result = self._validate(dev, _base_cases("holdout"))
        self.assertIn("INVALID_NUMERIC_ASSERTIONS", self._codes(result))

    def test_citation_gold_is_required_only_for_answerable_cases(self):
        for index, citations in ((0, []), (1, ["unexpected-citation"])):
            with self.subTest(case=index):
                dev = _base_cases("dev")
                dev[index]["expectedCitations"] = citations
                result = self._validate(dev, _base_cases("holdout"))
                self.assertIn("SLICE_REFUSAL_CONTRACT", self._codes(result))

    def test_missing_core_slice_in_one_split_is_rejected(self):
        dev = [c for c in _base_cases("dev") if c["slice"] != "table_numeric"]
        result = self._validate(dev, _base_cases("holdout"))
        self.assertFalse(result["passed"])
        self.assertIn("SPLIT_CORE_SLICE_MISSING", self._codes(result))


if __name__ == "__main__":
    unittest.main()
