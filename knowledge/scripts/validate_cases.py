#!/usr/bin/env python3
"""验证 Step 6 开发集和留出集的物理隔离与切片契约。"""

import argparse
import json
import math
from pathlib import Path

SLICES = ("table_numeric", "must_refuse", "clause_exact", "multi_condition")
CORE_SLICES = ("table_numeric", "must_refuse")


class SanitizedParser(argparse.ArgumentParser):
    def error(self, _message):
        raise ValueError("INVALID_ARGUMENTS")


def nonblank(value):
    return isinstance(value, str) and bool(value.strip())


def valid_numeric_assertion(value):
    if isinstance(value, str):
        return nonblank(value)
    if not isinstance(value, dict) or set(value) != {"field", "expected"}:
        return False
    expected = value["expected"]
    return nonblank(value["field"]) and (
        nonblank(expected) or type(expected) is int or (type(expected) is float and math.isfinite(expected))
    )


def candidate_claims_human_gold(record):
    # 判定当前标签的显式冲突，不从候选答案、题面、来源或历史状态推测人工复核。
    return record.get("humanGold") is True and (
        record.get("recordType") == "RULE_AGENT_EVALUATION_CANDIDATE"
        or record.get("labelStatus") == "CANDIDATE"
        or record.get("status") == "CANDIDATE" and record.get("reviewStatus") == "PENDING"
    )


def validate_cases(directory):
    errors = []
    splits = {}
    totals = dict.fromkeys(SLICES, 0)
    case_ids = set()
    questions = {"dev": set(), "holdout": set()}

    for split in questions:
        counts = dict.fromkeys(SLICES, 0)
        splits[split] = {"caseCount": 0, "sliceCounts": counts}

        def error(code, **location):
            errors.append({"code": code, "split": split, **location})

        try:
            doc = json.loads((directory / f"{split}.json").read_text(encoding="utf-8"),
                             parse_constant=reject_constant)
        except FileNotFoundError:
            error("SPLIT_MISSING")
            continue
        except (ValueError, OSError, RecursionError):
            error("SPLIT_INVALID_JSON")
            continue

        if not isinstance(doc, dict):
            error("SPLIT_INVALID_OBJECT")
            continue
        if type(doc.get("schemaVersion")) is not int or doc["schemaVersion"] != 1:
            error("INVALID_SCHEMA_VERSION")
        if candidate_claims_human_gold(doc):
            error("CANDIDATE_CLAIMS_HUMAN_GOLD")
        if doc.get("datasetSplit") != split:
            error("SPLIT_MISMATCH")
        cases = doc.get("cases")
        if not isinstance(cases, list) or not cases:
            error("INVALID_CASES")
            continue
        splits[split]["caseCount"] = len(cases)

        for index, case in enumerate(cases):
            if not isinstance(case, dict):
                error("INVALID_CASE_OBJECT", index=index)
                continue
            if candidate_claims_human_gold(case):
                error("CANDIDATE_CLAIMS_HUMAN_GOLD", index=index)
            case_id = case.get("caseId")
            if not nonblank(case_id):
                error("INVALID_CASE_ID", index=index)
            elif case_id.strip() in case_ids:
                error("DUPLICATE_CASE_ID", index=index)
            else:
                case_ids.add(case_id.strip())
            if case.get("datasetSplit") != split:
                error("CASE_SPLIT_MISMATCH", index=index)

            question = case.get("question")
            if not nonblank(question):
                error("INVALID_QUESTION", index=index)
            else:
                # 只保存规范化的题目用于交叉比对，摘要不回显题目或标识。
                key = " ".join(question.lower().split())
                if split == "holdout" and key in questions["dev"]:
                    error("QUESTION_SPLIT_OVERLAP", index=index)
                questions[split].add(key)

            evidence_fields = ("expectedChunkIds", "expectedCitations")
            for field in evidence_fields:
                value = case.get(field)
                if not isinstance(value, list) or not all(nonblank(item) for item in value):
                    error("INVALID_STRING_LIST", index=index, field=field)
            refusal = case.get("expectRefusal")
            if type(refusal) is not bool:
                error("INVALID_EXPECT_REFUSAL", index=index)

            slice_name = case.get("slice")
            if slice_name not in SLICES:
                error("INVALID_SLICE", index=index)
                continue
            counts[slice_name] += 1
            totals[slice_name] += 1
            must_refuse = slice_name == "must_refuse"
            if refusal is not must_refuse or any(
                    isinstance(case.get(field), list) and bool(case[field]) == must_refuse
                    for field in evidence_fields):
                error("SLICE_REFUSAL_CONTRACT", index=index, slice=slice_name)
            assertions = case.get("numericAssertions", [])
            if (not isinstance(assertions, list)
                    or (slice_name == "table_numeric" and not assertions)
                    or not all(valid_numeric_assertion(item) for item in assertions)):
                error("INVALID_NUMERIC_ASSERTIONS", index=index, slice=slice_name)

        for slice_name in CORE_SLICES:
            if not counts[slice_name]:
                error("SPLIT_CORE_SLICE_MISSING", slice=slice_name)

    for slice_name, count in totals.items():
        if not count:
            errors.append({"code": "SUITE_SLICE_MISSING", "slice": slice_name})

    return {"passed": not errors, "errors": errors, "splits": splits,
            "sliceCounts": totals, "verification_level": "OFFLINE_CONTRACT_CHECK"}


def reject_constant(_value):
    raise ValueError("INVALID_JSON_NUMBER")


def main(argv=None):
    parser = SanitizedParser(description=__doc__)
    parser.add_argument("--slices-dir", required=True, type=Path)
    parser.add_argument("--summary", type=Path)
    try:
        args = parser.parse_args(argv)
    except ValueError:
        print(json.dumps({"passed": False, "errors": [{"code": "INVALID_ARGUMENTS"}], "splits": {},
                          "sliceCounts": {}, "verification_level": "OFFLINE_CONTRACT_CHECK"}))
        return 1
    summary = validate_cases(args.slices_dir)
    if args.summary:
        try:
            args.summary.parent.mkdir(parents=True, exist_ok=True)
            args.summary.write_text(json.dumps(summary, indent=2) + "\n", encoding="utf-8")
        except OSError:
            summary["passed"] = False
            summary["errors"].append({"code": "SUMMARY_WRITE_FAILED"})
    print(json.dumps(summary))
    return 0 if summary["passed"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
