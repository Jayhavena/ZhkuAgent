"""只验证 CSS 门禁能否发现入口隔离与构建漂移；产物全为合成，不读取真实样式。"""
import hashlib
import io
import json
import os
import shutil
import subprocess
import sys
import tempfile
import unittest
from contextlib import redirect_stderr, redirect_stdout
from pathlib import Path
from unittest import mock

SCRIPTS_DIR = Path(__file__).resolve().parents[1]
SCRIPT_PATH = SCRIPTS_DIR / "verify_replay_css.py"
sys.path.insert(0, str(SCRIPTS_DIR))
import verify_replay_css as gate

ARGUMENT_INVALID = {"passed": False, "reason": "REPLAY_ARGUMENT_INVALID"}
THRESHOLD_INVALID = {"passed": False, "reason": "REPLAY_THRESHOLD_INVALID"}
SUMMARY_WRITE_FAILED = {"passed": False, "reason": "REPLAY_SUMMARY_WRITE_FAILED"}


def sha256(raw):
    return hashlib.sha256(raw).hexdigest()


class ReplayCssGateTest(unittest.TestCase):
    def setUp(self):
        self.temp = tempfile.TemporaryDirectory()
        self.addCleanup(self.temp.cleanup)
        self.root = Path(self.temp.name)
        self.student = self.root / "student"
        self.replay = self.root / "replay"
        self.student_assets = self.student / "assets"
        self.replay_assets = self.replay / "assets"
        self.replay_css_name = "RuleCheckReplayView-aaaa.css"
        self.replay_css = b".replay[data-v-12525f27]{color:red}"
        self.student_css = b".student[data-v-11111111]{color:blue}"
        self.index_css = b".shared[data-v-22222222]{margin:0}"
        self.reset()

    def reset(self):
        for assets in (self.student_assets, self.replay_assets):
            shutil.rmtree(assets, ignore_errors=True)
        self.student_assets.mkdir(parents=True)
        self.replay_assets.mkdir(parents=True)
        (self.student_assets / "RuleCheckView-bbbb.css").write_bytes(self.student_css)
        (self.student_assets / "index-cccc.css").write_bytes(self.index_css)
        (self.replay_assets / "index-cccc.css").write_bytes(self.index_css)
        self.write_replay(self.replay_css)

    def write_replay(self, raw):
        """写入回放样式原文，并按当前字节作为本用例的门禁基线。"""
        for path in self.replay_assets.glob("RuleCheckReplayView-*.css"):
            if path.is_dir():
                path.rmdir()
            else:
                path.unlink()
        self.replay_css = raw
        (self.replay_assets / self.replay_css_name).write_bytes(raw)

    def overwrite_replay(self, raw):
        """只改产物字节，保留已批准的期望值，模拟构建漂移而非更新基线。"""
        (self.replay_assets / self.replay_css_name).write_bytes(raw)

    def run_gate(self, expected_bytes=None, expected_sha256=None, student=None, replay=None):
        return gate.verify_replay_css(
            student or self.student,
            replay or self.replay,
            len(self.replay_css) if expected_bytes is None else expected_bytes,
            sha256(self.replay_css) if expected_sha256 is None else expected_sha256,
        )

    def cli_argv(self, extra_args=()):
        return [
            "verify_replay_css.py",
            "--student-dist", str(self.student),
            "--replay-dist", str(self.replay),
            "--expected-replay-bytes", str(len(self.replay_css)),
            "--expected-replay-sha256", sha256(self.replay_css),
        ] + list(extra_args)

    def invoke(self, extra_args=()):
        stdout, stderr = io.StringIO(), io.StringIO()
        with mock.patch.object(sys, "argv", self.cli_argv(extra_args)), \
                redirect_stdout(stdout), redirect_stderr(stderr):
            code = gate.main()
        return code, stdout.getvalue(), stderr.getvalue()

    def run_cli(self, summary=None, expected_bytes=None, expected_sha256=None):
        # 重复给出同名选项时 argparse 取最后一次，便于覆盖 cli_argv 里的有效基线。
        extra_args = []
        if expected_bytes is not None:
            extra_args += ["--expected-replay-bytes", str(expected_bytes)]
        if expected_sha256 is not None:
            extra_args += ["--expected-replay-sha256", expected_sha256]
        if summary:
            extra_args += ["--summary", str(summary)]
        code, stdout, stderr = self.invoke(extra_args)
        self.assertEqual(stderr, "")
        return code, stdout

    def assert_content_drift(self, first, second):
        """先按原文建基线，再用等长的另一份产物触发漂移，确保拦截来自内容哈希而非尺寸。"""
        self.assertEqual(len(first), len(second))
        self.write_replay(first)
        self.assertTrue(self.run_gate()["passed"])
        self.overwrite_replay(second)
        with self.assertRaisesRegex(ValueError, "REPLAY_CSS_CONTENT_DRIFT"):
            self.run_gate()

    def test_defaults_and_removed_lexer(self):
        self.assertEqual(gate.DEFAULT_EXPECTED_REPLAY_BYTES, 6685)
        self.assertEqual(gate.DEFAULT_EXPECTED_REPLAY_SHA256,
                         "49bc675b49d3c7bb1cb178558f02f5c10e57da92531392ee859b2c7044d7127f")
        # 自定义 CSS 词法归一化已整体移除；残留任何入口都意味着失败面又变宽了。
        self.assertFalse(hasattr(gate, "_normalize_replay_css"))
        self.assertFalse(hasattr(gate, "SCOPE_ID_PATTERN"))
        self.assertFalse(hasattr(gate, "RULE_NESTING_AT_RULES"))

    def test_pass_returns_raw_hashes(self):
        result = self.run_gate()
        self.assertEqual(result, {
            "passed": True,
            "replayCssBytes": len(self.replay_css),
            "replayCssSha256": sha256(self.replay_css),
            "sharedIndexCssBytes": len(self.index_css),
            "sharedIndexCssSha256": sha256(self.index_css),
        })

    def test_expected_sha256_is_case_insensitive(self):
        # 大小写归一化发生在 CLI 入参校验层，因此这里走 main() 而不是直接调函数。
        code, stdout, stderr = self.invoke(
            ["--expected-replay-sha256", sha256(self.replay_css).upper()])
        self.assertEqual((code, stderr), (0, ""))
        self.assertTrue(json.loads(stdout)["passed"])

    def test_missing_assets_directory_fails(self):
        for target in ("student", "replay"):
            with self.subTest(target=target):
                self.reset()
                shutil.rmtree((self.student if target == "student" else self.replay) / "assets")
                with self.assertRaisesRegex(ValueError, "DIST_ASSETS_MISSING"):
                    self.run_gate()

    def test_replay_css_missing_or_duplicate_fails(self):
        for mode in ("missing", "duplicate", "directory"):
            with self.subTest(mode=mode):
                self.reset()
                if mode == "missing":
                    for path in self.replay_assets.glob("RuleCheckReplayView-*.css"):
                        path.unlink()
                elif mode == "duplicate":
                    (self.replay_assets / "RuleCheckReplayView-dddd.css").write_bytes(self.replay_css)
                else:
                    # 同名目录不是构建产物；只按路径存在就放行，会让缺失的样式拿到假绿。
                    for path in self.replay_assets.glob("RuleCheckReplayView-*.css"):
                        path.unlink()
                    (self.replay_assets / "RuleCheckReplayView-fake.css").mkdir()
                with self.assertRaisesRegex(ValueError, "REPLAY_CSS_MISSING_OR_DUPLICATE"):
                    self.run_gate()

    def test_extra_css_named_directory_alongside_valid_file_fails(self):
        cases = [
            (self.replay_assets / "RuleCheckReplayView-extra.css", "REPLAY_CSS_MISSING_OR_DUPLICATE"),
            (self.student_assets / "RuleCheckView-extra.css", "STUDENT_VIEW_CSS_MISSING_OR_DUPLICATE"),
            (self.student_assets / "index-extra.css", "SHARED_INDEX_CSS_MISSING_OR_DUPLICATE"),
            (self.replay_assets / "index-extra.css", "SHARED_INDEX_CSS_MISSING_OR_DUPLICATE"),
        ]
        for extra_dir, expected_code in cases:
            with self.subTest(extra_dir=extra_dir.name, expected_code=expected_code):
                self.reset()
                extra_dir.mkdir()
                with self.assertRaisesRegex(ValueError, expected_code):
                    self.run_gate()

    def test_replay_size_drift_fails(self):
        self.overwrite_replay(self.replay_css + b" ")
        with self.assertRaisesRegex(ValueError, "REPLAY_CSS_SIZE_DRIFT"):
            self.run_gate()

    def test_replay_content_drift_in_selector_fails(self):
        self.assert_content_drift(b".aaa{color:red}", b".aab{color:red}")

    def test_replay_content_drift_in_declaration_value_fails(self):
        self.assert_content_drift(b".r{color:red}", b".r{color:tan}")

    def test_replay_content_drift_in_import_fails(self):
        self.assert_content_drift(b'@import "a.css";.r{color:red}', b'@import "b.css";.r{color:red}')

    def test_replay_content_drift_in_supports_fails(self):
        self.assert_content_drift(b"@supports (display:grid){.r{color:red}}",
                                  b"@supports (display:flex){.r{color:red}}")

    def test_replay_content_drift_in_url_fails(self):
        self.assert_content_drift(b".r{background:url(a.png)}", b".r{background:url(b.png)}")

    def test_replay_content_drift_in_comment_fails(self):
        self.assert_content_drift(b"/* a */.r{color:red}", b"/* b */.r{color:red}")

    def test_replay_content_drift_in_scope_id_fails(self):
        self.assert_content_drift(b".r[data-v-12525f27]{color:red}", b".r[data-v-deadbeef]{color:red}")

    def test_student_view_css_missing_or_duplicate_fails(self):
        for mode in ("missing", "duplicate"):
            with self.subTest(mode=mode):
                self.reset()
                if mode == "missing":
                    (self.student_assets / "RuleCheckView-bbbb.css").unlink()
                else:
                    (self.student_assets / "RuleCheckView-eeee.css").write_bytes(self.student_css)
                with self.assertRaisesRegex(ValueError, "STUDENT_VIEW_CSS_MISSING_OR_DUPLICATE"):
                    self.run_gate()

    def test_replay_css_leaked_to_student_fails(self):
        (self.student_assets / "RuleCheckReplayView-ffff.css").write_bytes(self.student_css)
        with self.assertRaisesRegex(ValueError, "REPLAY_CSS_LEAKED_TO_STUDENT"):
            self.run_gate()

    def test_shared_index_css_missing_or_duplicate_fails(self):
        for mode in ("missing", "duplicate"):
            with self.subTest(mode=mode):
                self.reset()
                if mode == "missing":
                    (self.student_assets / "index-cccc.css").unlink()
                else:
                    (self.replay_assets / "index-dddd.css").write_bytes(self.index_css)
                with self.assertRaisesRegex(ValueError, "SHARED_INDEX_CSS_MISSING_OR_DUPLICATE"):
                    self.run_gate()

    def test_shared_index_css_mismatch_fails(self):
        (self.replay_assets / "index-cccc.css").write_bytes(self.index_css + b" ")
        with self.assertRaisesRegex(ValueError, "SHARED_INDEX_CSS_MISMATCH"):
            self.run_gate()

    def test_cli_exit_codes_summary_and_no_css_leak(self):
        summary = self.root / "out" / "summary.json"
        code, stdout = self.run_cli(summary=summary)
        self.assertEqual(code, 0)
        payload = json.loads(stdout)
        self.assertEqual(payload, {
            "passed": True,
            "replayCssBytes": len(self.replay_css),
            "replayCssSha256": sha256(self.replay_css),
            "sharedIndexCssBytes": len(self.index_css),
            "sharedIndexCssSha256": sha256(self.index_css),
        })
        self.assertEqual(json.loads(summary.read_text(encoding="utf-8")), payload)

        summary = self.root / "out" / "failed.json"
        code, stdout = self.run_cli(summary=summary, expected_bytes=len(self.replay_css) + 1)
        self.assertEqual(code, 1)
        expected = {"passed": False, "reason": "REPLAY_CSS_SIZE_DRIFT"}
        self.assertEqual(json.loads(stdout), expected)
        self.assertEqual(json.loads(summary.read_text(encoding="utf-8")), expected)
        self.assertNotIn(self.replay_css.decode("utf-8"), stdout)
        self.assertNotIn(str(self.replay), stdout)

    def test_cli_invalid_threshold_is_sanitized(self):
        cases = (
            ("--expected-replay-bytes", "abc"),
            ("--expected-replay-bytes", ""),
            ("--expected-replay-bytes", "-1"),
            ("--expected-replay-sha256", "nothex"),
            ("--expected-replay-sha256", "deadbeef"),
        )
        for index, (flag, value) in enumerate(cases):
            with self.subTest(flag=flag, value=value):
                summary = self.root / "out" / f"threshold-{index}.json"
                code, stdout, stderr = self.invoke([f"{flag}={value}", "--summary", str(summary)])
                self.assertEqual(code, 1)
                self.assertEqual(stderr, "")
                self.assertEqual(json.loads(stdout), THRESHOLD_INVALID)
                self.assertEqual(json.loads(summary.read_text(encoding="utf-8")), THRESHOLD_INVALID)
                # 非法输入本身也不应被回显，避免把调用方参数带进日志。
                if value:
                    self.assertNotIn(value, stdout)

    def test_cli_summary_write_failure_is_sanitized(self):
        # 父路径是普通文件，mkdir 必然抛 OSError；此时门禁本身已通过，仍需如实返回失败。
        blocker = self.root / "blocked"
        blocker.write_text("not a directory", encoding="utf-8")
        summary = blocker / "summary.json"
        code, stdout, stderr = self.invoke(["--summary", str(summary)])
        self.assertEqual(code, 1)
        self.assertEqual(stderr, "")
        self.assertEqual(json.loads(stdout), SUMMARY_WRITE_FAILED)
        self.assertNotIn(str(blocker), stdout)

    def run_script(self, *args):
        # 子进程同样不写 __pycache__，避免验收本身在仓库里留下构建副产物。
        env = dict(os.environ, PYTHONDONTWRITEBYTECODE="1")
        return subprocess.run([sys.executable, str(SCRIPT_PATH), *args],
                              capture_output=True, text=True, env=env)

    def test_cli_invalid_arguments_are_sanitized_via_subprocess(self):
        # 真实子进程验证 argparse 层错误：stdout 只有固定 JSON，stderr 为空，参数不回显。
        base = ["--student-dist", str(self.student), "--replay-dist", str(self.replay)]
        for extra, marker in (
                (["--expected-replay-bytes", "-placeholder"], "placeholder"),
                (["--unknown-flag", "secret_marker"], "secret_marker")):
            with self.subTest(extra=extra):
                completed = self.run_script(*base, *extra)
                self.assertEqual(completed.returncode, 1)
                self.assertEqual(completed.stderr, "")
                self.assertEqual(completed.stdout.strip(), json.dumps(ARGUMENT_INVALID))
                self.assertEqual(json.loads(completed.stdout), ARGUMENT_INVALID)
                self.assertNotIn(marker, completed.stdout + completed.stderr)

    def test_cli_missing_required_argument_is_sanitized_via_subprocess(self):
        completed = self.run_script("--student-dist", str(self.student))
        self.assertEqual(completed.returncode, 1)
        self.assertEqual(completed.stderr, "")
        self.assertEqual(json.loads(completed.stdout), ARGUMENT_INVALID)

    def test_cli_help_exits_zero(self):
        # -h/--help 不是错误，必须保留 argparse 的正常退出码。
        completed = self.run_script("--help")
        self.assertEqual(completed.returncode, 0)
        self.assertIn("--expected-replay-sha256", completed.stdout)


if __name__ == "__main__":
    unittest.main()
