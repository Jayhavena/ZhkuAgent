"""只验证离线门禁的计数与失败码；所有 XML 均为合成，不读取真实测试交换。"""
import contextlib
import io
import json
import os
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parents[1]))
import verify_offline_gate as gate

SCRIPT_PATH = Path(__file__).resolve().parents[1] / "verify_offline_gate.py"


class OfflineGateTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.agent = self.root / "agent-runtime"
        self.knowledge = self.root / "knowledge"

    def write_report(self, directory, name="AlphaTest", tests="1", failures="0",
                     errors="0", skipped="0", body=None, omit=()):
        directory.mkdir(parents=True, exist_ok=True)
        body = body if body is not None else '<testcase name="works"/>'
        attributes = {"name": f"example.{name}", "tests": tests, "failures": failures,
                      "errors": errors, "skipped": skipped}
        rendered = " ".join(f'{key}="{value}"' for key, value in attributes.items()
                            if key not in omit or key == "name")
        (directory / f"TEST-example.{name}.xml").write_text(
            f"<testsuite {rendered}>{body}</testsuite>", encoding="utf-8")

    def write_raw(self, directory, text, name="RawTest"):
        directory.mkdir(parents=True, exist_ok=True)
        (directory / f"TEST-example.{name}.xml").write_text(text, encoding="utf-8")

    def write_many(self, directory, count, name="AlphaTest"):
        body = "".join(f'<testcase name="case{index}"/>' for index in range(count))
        self.write_report(directory, name, tests=str(count), body=body)

    def invoke(self, summary_path, *extra):
        stdout, stderr = io.StringIO(), io.StringIO()
        with contextlib.redirect_stdout(stdout), contextlib.redirect_stderr(stderr):
            code = gate.main([
                "--agent-runtime-reports", str(self.agent),
                "--knowledge-reports", str(self.knowledge),
                "--summary", str(summary_path),
                *extra,
            ])
        return code, stdout.getvalue(), stderr.getvalue()

    def run_gate(self, *extra):
        summary_path = self.root / "summary.json"
        code, stdout, _ = self.invoke(summary_path, *extra)
        return code, summary_path, stdout

    def run_script(self, *arguments):
        """真实子进程运行脚本，才能看到 argparse 是否把 usage/argv 漏到 stderr。"""
        environment = dict(os.environ, PYTHONDONTWRITEBYTECODE="1")
        return subprocess.run([sys.executable, str(SCRIPT_PATH), *arguments],
                              capture_output=True, text=True, encoding="utf-8",
                              env=environment)

    def test_pass_case_reports_green_and_writes_summary(self):
        self.write_many(self.agent, 2, "AgentTest")
        self.write_many(self.knowledge, 3, "KnowledgeTest")
        code, summary_path, stdout = self.run_gate(
            "--min-agent-runtime", "1", "--min-knowledge", "2")
        self.assertEqual(code, 0)
        summary = json.loads(summary_path.read_text(encoding="utf-8"))
        self.assertTrue(summary["passed"])
        self.assertEqual(summary["scope"], "ADR_017_DEFAULT_OFFLINE_GATE")
        self.assertEqual(summary["agentRuntime"], {"suites": 1, "tests": 2, "minRequired": 1})
        self.assertEqual(summary["knowledge"], {"suites": 1, "tests": 3, "minRequired": 2})
        self.assertEqual(summary["totalTests"], 5)
        self.assertTrue(summary_path.read_text(encoding="utf-8").endswith("\n"))
        self.assertEqual(json.loads(stdout), summary)

    def test_default_floors_accept_adr_baseline(self):
        self.write_many(self.agent, gate.DEFAULT_MIN_AGENT_RUNTIME)
        self.write_many(self.knowledge, gate.DEFAULT_MIN_KNOWLEDGE)
        result = gate.verify_gate(self.agent, self.knowledge)
        self.assertTrue(result["passed"])
        self.assertEqual(result["agentRuntime"]["minRequired"], 42)
        self.assertEqual(result["knowledge"]["minRequired"], 1700)

    def test_missing_or_empty_report_directory_fails(self):
        self.write_many(self.knowledge, 2)
        with self.assertRaisesRegex(ValueError, "REPORT_DIR_EMPTY_OR_MISSING"):
            gate.verify_gate(self.agent, self.knowledge)
        self.agent.mkdir(parents=True)
        with self.assertRaisesRegex(ValueError, "REPORT_DIR_EMPTY_OR_MISSING"):
            gate.verify_gate(self.agent, self.knowledge)

    def test_failed_error_or_skipped_suite_counts_fail(self):
        self.write_many(self.knowledge, 2)
        for counts in [{"failures": "1"}, {"errors": "1"}, {"skipped": "1"}]:
            with self.subTest(counts=counts):
                self.write_report(self.agent, **counts)
                with self.assertRaisesRegex(ValueError, "REPORT_NOT_GREEN"):
                    gate.verify_gate(self.agent, self.knowledge, 1, 1)

    def test_testcase_level_failure_error_or_skipped_cannot_hide(self):
        self.write_many(self.knowledge, 2)
        for tag in ("failure", "error", "skipped"):
            with self.subTest(tag=tag):
                self.write_report(self.agent, body=f'<testcase name="works"><{tag}/></testcase>')
                with self.assertRaisesRegex(ValueError, "REPORT_NOT_GREEN"):
                    gate.verify_gate(self.agent, self.knowledge, 1, 1)

    def test_zero_test_suite_fails(self):
        self.write_many(self.knowledge, 2)
        self.write_report(self.agent, tests="0", body="")
        with self.assertRaisesRegex(ValueError, "REPORT_NOT_GREEN"):
            gate.verify_gate(self.agent, self.knowledge, 1, 1)

    def test_declared_count_must_match_actual_testcases(self):
        self.write_many(self.knowledge, 2)
        self.write_report(self.agent, tests="2", body='<testcase name="onlyOne"/>')
        with self.assertRaisesRegex(ValueError, "REPORT_COUNT_MISMATCH"):
            gate.verify_gate(self.agent, self.knowledge, 1, 1)

    def test_malformed_xml_fails_without_leaking_body(self):
        self.write_many(self.knowledge, 2)
        self.agent.mkdir(parents=True)
        (self.agent / "TEST-example.BrokenTest.xml").write_text(
            "private malformed input", encoding="utf-8")
        code, summary_path, stdout = self.run_gate(
            "--min-agent-runtime", "1", "--min-knowledge", "1")
        self.assertEqual(code, 1)
        summary_text = summary_path.read_text(encoding="utf-8")
        self.assertEqual(json.loads(summary_text), {"passed": False, "reason": "REPORT_INVALID"})
        self.assertNotIn("private malformed input", summary_text)
        self.assertNotIn("private malformed input", stdout)

    def test_missing_suite_counter_attributes_fail(self):
        self.write_many(self.knowledge, 2)
        for attribute in ("tests", "failures", "errors", "skipped"):
            with self.subTest(attribute=attribute):
                self.write_report(self.agent, omit=(attribute,))
                with self.assertRaisesRegex(ValueError, "REPORT_INVALID"):
                    gate.verify_gate(self.agent, self.knowledge, 1, 1)

    def test_non_integer_suite_counter_fails(self):
        self.write_many(self.knowledge, 2)
        for attribute, value in [("tests", "many"), ("failures", "one"),
                                 ("errors", "x"), ("skipped", "n/a")]:
            with self.subTest(attribute=attribute):
                self.write_report(self.agent, **{attribute: value})
                with self.assertRaisesRegex(ValueError, "REPORT_INVALID"):
                    gate.verify_gate(self.agent, self.knowledge, 1, 1)

    def test_signed_counter_cancellation_cannot_pass(self):
        self.write_many(self.knowledge, 2)
        # failures=1 与 errors=-1 相加为 0，逐项校验必须识破这种抵消。
        self.write_report(self.agent, failures="1", errors="-1")
        with self.assertRaisesRegex(ValueError, "REPORT_(INVALID|NOT_GREEN)"):
            gate.verify_gate(self.agent, self.knowledge, 1, 1)

    def test_wrong_root_tag_fails(self):
        self.write_many(self.knowledge, 2)
        self.write_raw(self.agent, '<nottestsuite name="example.RawTest" tests="1" '
                                   'failures="0" errors="0" skipped="0"/>')
        with self.assertRaisesRegex(ValueError, "REPORT_INVALID"):
            gate.verify_gate(self.agent, self.knowledge, 1, 1)

    def test_unknown_xml_encoding_fails_without_traceback(self):
        self.write_many(self.knowledge, 2)
        self.write_raw(
            self.agent,
            '<?xml version="1.0" encoding="zhku-unknown-encoding"?>'
            '<testsuite name="example.RawTest" tests="1" failures="0" errors="0" skipped="0">'
            '<testcase name="works"/></testsuite>')
        with self.assertRaisesRegex(ValueError, "REPORT_INVALID"):
            gate.verify_gate(self.agent, self.knowledge, 1, 1)
        summary_path = self.root / "summary.json"
        code, stdout, stderr = self.invoke(summary_path)
        self.assertEqual(code, 1)
        self.assertEqual(stderr, "")
        expected = {"passed": False, "reason": "REPORT_INVALID"}
        self.assertEqual(json.loads(stdout), expected)
        self.assertEqual(json.loads(summary_path.read_text(encoding="utf-8")), expected)

    def test_unsupported_xml_encoding_fails_without_leaking_body(self):
        # utf-7/cp932 是 Python 已知但 expat 不支持的编码，抛 ValueError 而非 LookupError。
        self.write_many(self.knowledge, 2)
        for encoding in ("utf-7", "cp932"):
            with self.subTest(encoding=encoding):
                self.write_raw(
                    self.agent,
                    f'<?xml version="1.0" encoding="{encoding}"?>'
                    '<testsuite name="a.AlphaTest" tests="1" failures="0" errors="0" skipped="0">'
                    '<testcase name="ok"/></testsuite>')
                with self.assertRaisesRegex(ValueError, "REPORT_INVALID"):
                    gate.verify_gate(self.agent, self.knowledge, 1, 1)
                summary_path = self.root / "summary.json"
                code, stdout, stderr = self.invoke(summary_path)
                self.assertEqual(code, 1)
                self.assertEqual(stderr, "")
                expected = {"passed": False, "reason": "REPORT_INVALID"}
                self.assertEqual(json.loads(stdout), expected)
                self.assertEqual(json.loads(summary_path.read_text(encoding="utf-8")), expected)
                self.assertNotIn("multi-byte", stdout)
                self.assertNotIn("multi-byte", stderr)

    def test_invalid_cli_thresholds_use_sanitized_failure_path(self):
        self.write_many(self.agent, 1)
        self.write_many(self.knowledge, 1)
        for flag, value in [("--min-agent-runtime", "many"),
                            ("--min-knowledge", "1.5"),
                            ("--min-agent-runtime", "-1")]:
            with self.subTest(flag=flag, value=value):
                summary_path = self.root / "summary.json"
                code, stdout, stderr = self.invoke(summary_path, flag, value)
                self.assertEqual(code, 1)
                self.assertEqual(stderr, "")
                expected = {"passed": False, "reason": "OFFLINE_THRESHOLD_INVALID"}
                self.assertEqual(json.loads(stdout), expected)
                self.assertEqual(json.loads(summary_path.read_text(encoding="utf-8")), expected)

    def test_cli_argument_errors_are_sanitized(self):
        # argparse 默认会以 exit 2 把 usage 与原始 argv 打到 stderr，这里必须全部吞掉。
        base = ["--agent-runtime-reports", str(self.agent),
                "--knowledge-reports", str(self.knowledge)]
        for arguments, marker in [
            (base + ["--min-agent-runtime", "-placeholder"], "placeholder"),
            (base + ["--unknown-flag", "secret_marker"], "secret_marker"),
        ]:
            with self.subTest(arguments=arguments):
                result = self.run_script(*arguments)
                self.assertEqual(result.returncode, 1)
                self.assertEqual(result.stderr, "")
                self.assertEqual(json.loads(result.stdout),
                                 {"passed": False, "reason": "OFFLINE_ARGUMENT_INVALID"})
                self.assertNotIn(marker, result.stdout)
                self.assertNotIn(marker, result.stderr)

    def test_cli_help_still_exits_zero(self):
        result = self.run_script("--help")
        self.assertEqual(result.returncode, 0)
        self.assertEqual(result.stderr, "")

    def test_unwritable_summary_reports_failure_without_leaking_path(self):
        self.write_many(self.agent, 1)
        self.write_many(self.knowledge, 1)
        blocker = self.root / "blocking-file"
        blocker.write_text("not a directory", encoding="utf-8")
        summary_path = blocker / "summary.json"
        code, stdout, stderr = self.invoke(summary_path)
        self.assertEqual(code, 1)
        self.assertEqual(stderr, "")
        self.assertEqual(json.loads(stdout),
                         {"passed": False, "reason": "REPORT_SUMMARY_WRITE_FAILED"})
        # 失败信息必须保持固定码，不能带出 summary 路径或 OSError 正文。
        self.assertNotIn("blocking-file", stdout)
        self.assertNotIn(str(summary_path), stdout)
        self.assertNotIn("blocking-file", stderr)

    def test_below_floor_fails(self):
        self.write_many(self.agent, 1)
        self.write_many(self.knowledge, 1)
        with self.assertRaisesRegex(ValueError, "OFFLINE_FLOOR_NOT_MET"):
            gate.verify_gate(self.agent, self.knowledge, 1, 2)

    def test_negative_threshold_is_rejected(self):
        self.write_many(self.agent, 1)
        self.write_many(self.knowledge, 1)
        with self.assertRaisesRegex(ValueError, "GATE_INVALID"):
            gate.verify_gate(self.agent, self.knowledge, -1, 0)

    def test_cli_exit_codes_on_pass_and_fail(self):
        self.write_many(self.agent, 1)
        self.write_many(self.knowledge, 1)
        code, _, _ = self.run_gate("--min-agent-runtime", "1", "--min-knowledge", "1")
        self.assertEqual(code, 0)
        code, summary_path, stdout = self.run_gate("--min-agent-runtime", "2", "--min-knowledge", "1")
        self.assertEqual(code, 1)
        self.assertEqual(json.loads(summary_path.read_text(encoding="utf-8")),
                         {"passed": False, "reason": "OFFLINE_FLOOR_NOT_MET"})
        self.assertEqual(json.loads(stdout), {"passed": False, "reason": "OFFLINE_FLOOR_NOT_MET"})


if __name__ == "__main__":
    unittest.main()
