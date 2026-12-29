import json
from pathlib import Path
import sys
import tempfile
import unittest

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import verify_repo_guardrails as gate


VALID_ADR = """# ADR-001: Demo Decision

## 1. Context & Constraints
Single-host constraint.

## 2. Options Considered
| Option | Cost |
| --- | --- |
| Option A | Low |
| Option B | High |

## 3. Decision
Choose Option A.

## 4. Rejected Rationale
Option B costs too much.

## 5. Revisit Trigger
Revisit when traffic grows 10x.

## 6. Evidence Links
See `docs/engineering-ledger/evidence/demo/report.md`.
"""


def _build_valid_repo(root: Path):
    (root / "docs" / "engineering-ledger" / "adr").mkdir(parents=True, exist_ok=True)
    ev = root / "docs" / "engineering-ledger" / "evidence" / "demo"
    ev.mkdir(parents=True, exist_ok=True)
    (root / "docs" / "engineering-ledger" / "adr" / "ADR-001-demo.md").write_text(VALID_ADR, encoding="utf-8")
    (ev / "metrics.json").write_text(
        json.dumps(
            {
                "verification_level": "MOCK_OR_H2 + PENDING_ONLINE_EVAL",
                "sample_size": 10,
                "baseline": {"pass": 0.5},
                "candidates": {"a": {"pass": 1.0}},
                "onlineApiCalls": 0,
            }
        ),
        encoding="utf-8",
    )
    (ev / "cases.json").write_text(json.dumps([{"id": "C1"}]), encoding="utf-8")
    (ev / "report.md").write_text("# Demo Report\n", encoding="utf-8")
    (root / "docs" / "engineering-ledger" / "INDEX.md").write_text(
        "| [ADR-001](adr/ADR-001-demo.md) | [demo](evidence/demo/report.md) |\n",
        encoding="utf-8",
    )


class VerifyRepoGuardrailsTest(unittest.TestCase):
    def test_migration_versions_follow_separate_histories_and_fingerprint(self):
        base = "knowledge/src/main/resources/db/"
        main = base + "migration/"
        identity = base + "rulecheck-identity-migration/"
        valid = [main + "V1__first.sql", main + "V38__later.sql", identity + "V1__first.sql",
                 main + "R__repeatable.sql", "fixtures/V1__other.sql"]
        self.assertEqual(gate.check_migration_versions(valid), [])
        for extra, code in [(main + "V01__duplicate.sql", "MIGRATION_VERSION_DUPLICATE"),
                            (identity + "V1_0__alias.sql", "MIGRATION_VERSION_DUPLICATE"),
                            (main + "other/V40__nested.sql", "MIGRATION_OUTSIDE_FINGERPRINT"),
                            (main + "V2.1__minor.sql", "MIGRATION_OUTSIDE_FINGERPRINT")]:
            with self.subTest(extra=extra):
                self.assertEqual([v["code"] for v in gate.check_migration_versions(valid + [extra])], [code])

    def test_summary_counts_and_denominators_match_existing_review_contract(self):
        good = dict(totalCount=5, judgedCount=3, pendingCount=1, errorCount=1,
                    **{"pass": 1, "fail": 1, "unknown": 1}, passRateAll=1/5, passRateJudged=1/3)
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _build_valid_repo(root)
            path = root / "docs/engineering-ledger/evidence/demo/metrics.json"
            data = json.loads(path.read_text())

            def check(**changes):
                data["candidates"]["a"] = {**good, **changes}
                path.write_text(json.dumps(data), encoding="utf-8")
                return gate.verify_repo(root)

            self.assertTrue(check()["passed"])
            for changes, code in [
                ({"labelStatus": "CANDIDATE", "humanGold": True}, "CANDIDATE_CLAIMS_HUMAN_GOLD"),
                ({"totalCount": 6}, "METRICS_STATUS_TOTAL_MISMATCH"),
                ({"unknown": 0}, "METRICS_STATUS_TOTAL_MISMATCH"),
                ({"pendingCount": -1}, "METRICS_COUNT_INVALID"),
                ({"pass": True}, "METRICS_COUNT_INVALID"),
                ({"passRateAll": 1/3}, "METRICS_RATE_MISMATCH"),
                ({"passRateJudged": 1/5}, "METRICS_RATE_MISMATCH"),
                ({"passJudged": 1/5}, "METRICS_RATE_MISMATCH"),
                ({"error": 2}, "METRICS_STATUS_TOTAL_MISMATCH"),
            ]:
                with self.subTest(changes=changes):
                    self.assertIn(code, {item["code"] for item in check(**changes)["violations"]})
            no_judgments = {"pass": 0, "fail": 0, "unknown": 0, "judgedCount": 0,
                            "pendingCount": 4, "passRateAll": 0, "passRateJudged": None}
            self.assertTrue(check(**no_judgments)["passed"])
            self.assertFalse(check(**{**no_judgments, "passRateJudged": 0})["passed"])
            data["candidates"]["a"] = {"totalCount": 3, "judgedCount": 2, "pass": 0.5}
            path.write_text(json.dumps(data), encoding="utf-8")
            result = gate.verify_repo(root)
            self.assertTrue(result["passed"])
            self.assertEqual(result["warnings"][0]["code"], "METRICS_SUMMARY_INCOMPLETE")

    def test_semantic_pass_is_independent_and_uses_all_rows(self):
        summary = dict(totalCount=5, judgedCount=3, pendingCount=1, errorCount=1,
                       **{"pass": 1, "fail": 1, "unknown": 1}, passRateAll=1/5, passRateJudged=1/3)

        def check(**fields):
            violations, warnings = [], []
            gate._check_review_summary({**summary, **fields}, "metrics.json", violations, warnings)
            return [v["code"] for v in violations], [w["code"] for w in warnings]

        self.assertEqual(check(semanticPass=2, passRateSemantic=2/5), ([], []))
        self.assertEqual(check(semanticPass=5, passRateSemantic=1), ([], []))
        for count in (-1, 99, True, 1.0):
            with self.subTest(count=count):
                self.assertEqual(check(semanticPass=count, passRateSemantic=99)[0], ["METRICS_COUNT_INVALID"])
        for ratio in (2/3, 1/5, None, True, float("nan")):
            with self.subTest(ratio=ratio):
                self.assertEqual(check(semanticPass=2, passRateSemantic=ratio)[0], ["METRICS_RATE_MISMATCH"])
        for partial in ({}, {"semanticPass": 1}, {"passRateSemantic": 0.2}):
            self.assertEqual(check(**partial), ([], ["METRICS_SUMMARY_INCOMPLETE"]))
        empty = {k: 0 for k in summary}
        empty.update(passRateAll=None, passRateJudged=None, semanticPass=0)
        self.assertEqual(check(**empty, passRateSemantic=None), ([], []))
        self.assertEqual(check(**empty, passRateSemantic=0)[0], ["METRICS_RATE_MISMATCH"])

    def test_case_metadata_does_not_promote_pending_candidates(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _build_valid_repo(root)
            path = root / "docs/engineering-ledger/evidence/demo/cases.json"
            pending = {"status": "CANDIDATE", "reviewStatus": "PENDING", "humanGold": True}
            wrapper = {"recordType": "RULE_AGENT_EVALUATION_CANDIDATE", "humanGold": True}
            for rows in ([pending], {"cases": [pending]}, {**wrapper, "cases": [{}]},
                         {**wrapper, "cases": [pending]}, wrapper):
                path.write_text(json.dumps(rows), encoding="utf-8")
                self.assertEqual([v["code"] for v in gate.verify_repo(root)["violations"]],
                                 ["CANDIDATE_CLAIMS_HUMAN_GOLD"])
            for legacy in ({"cases": [{"candidateAnswer": "demo"}], "humanGold": True},
                           {**wrapper, "humanGold": False, "cases": []}, {"legacy": "demo"}):
                path.write_text(json.dumps(legacy), encoding="utf-8")
                self.assertTrue(gate.verify_repo(root)["passed"])
            path.write_text(json.dumps([{"candidateAnswer": "demo", "humanGold": True}]), encoding="utf-8")
            self.assertTrue(gate.verify_repo(root)["passed"])

    def test_valid_repo_passes(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _build_valid_repo(root)
            result = gate.verify_repo(root)
            self.assertTrue(result["passed"], result)

    def test_rejects_bad_adr_filename_missing_section_and_missing_index(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _build_valid_repo(root)
            bad = root / "docs" / "engineering-ledger" / "adr" / "bad_adr.md"
            bad.write_text("# Broken\n\n## Context & Constraints\nOnly one section.\n", encoding="utf-8")
            result = gate.verify_repo(root)
            codes = {item["code"] for item in result["violations"]}
            self.assertFalse(result["passed"])
            self.assertIn("ADR_FILENAME_INVALID", codes)
            self.assertIn("ADR_MISSING_FROM_INDEX", codes)
            self.assertIn("ADR_SECTION_MISSING", codes)

    def test_rejects_incomplete_evidence_and_zero_call_online_claim(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _build_valid_repo(root)
            ev = root / "docs" / "engineering-ledger" / "evidence" / "demo"
            (ev / "cases.json").unlink()
            (ev / "metrics.json").write_text(
                json.dumps(
                    {
                        "verification_level": "REAL_ONLINE_API",
                        "onlineApiCalls": 0,
                    }
                ),
                encoding="utf-8",
            )
            result = gate.verify_repo(root)
            codes = {item["code"] for item in result["violations"]}
            self.assertFalse(result["passed"])
            self.assertIn("EVIDENCE_FILE_MISSING", codes)
            self.assertIn("METRICS_SAMPLE_SIZE_MISSING", codes)
            self.assertIn("METRICS_BASELINE_OR_CANDIDATES_MISSING", codes)
            self.assertIn("METRICS_ONLINE_CLAIM_WITH_ZERO_CALLS", codes)

    def test_rejects_legacy_domain_files_and_duplicate_adr_dirs(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _build_valid_repo(root)
            (root / "CONTEXT.md").write_text("legacy", encoding="utf-8")
            (root / "docs" / "adr").mkdir(parents=True)
            result = gate.verify_repo(root)
            codes = {item["code"] for item in result["violations"]}
            self.assertFalse(result["passed"])
            self.assertIn("FORBIDDEN_DOMAIN_FILENAME", codes)
            self.assertIn("FORBIDDEN_LEGACY_ADR_DIR", codes)

    def test_rejects_forbidden_artifacts_and_hardcoded_secrets(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _build_valid_repo(root)
            (root / "handbook.pdf").write_bytes(b"%PDF-1.4")
            (root / "knowledge" / "infra").mkdir(parents=True)
            (root / "knowledge" / "infra" / ".env").write_text("ZHKU_DB_PASSWORD=real\n", encoding="utf-8")
            # 拼接构造模拟前缀，确保测试能拦截但不把连续模式字面量写入正常源码。
            leaked = "s" + "k-" + "A1b2C3d4E5f6G7h8I9j0K1l2"
            (root / "leak.md").write_text(f"token = {leaked}\n", encoding="utf-8")
            result = gate.verify_repo(root)
            codes = {item["code"] for item in result["violations"]}
            self.assertFalse(result["passed"])
            self.assertIn("FORBIDDEN_ARTIFACT_TRACKED", codes)
            self.assertIn("FORBIDDEN_ENV_FILE_TRACKED", codes)
            self.assertIn("POTENTIAL_SECRET_DASHSCOPE_OR_OPENAI_KEY", codes)
            # 确认摘要输出绝不回显命中的密钥原文。
            self.assertNotIn(leaked, json.dumps(result))

    def test_rejects_user_script_rg_or_dotenv_dashscope_fallback(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            _build_valid_repo(root)
            scripts_dir = root / "knowledge" / "scripts"
            scripts_dir.mkdir(parents=True)
            (scripts_dir / "start-bad-demo.ps1").write_text(
                "rg --files .\n$k = Select-String 'DASHSCOPE_API_KEY' infra/.env\n",
                encoding="utf-8",
            )
            result = gate.verify_repo(root)
            codes = {item["code"] for item in result["violations"]}
            self.assertFalse(result["passed"])
            self.assertIn("USER_SCRIPT_USES_RG", codes)
            self.assertIn("DASHSCOPE_KEY_READ_FROM_DOTENV", codes)


if __name__ == "__main__":
    unittest.main()
