"""run_tempdb_suite 的单元测试：全部通过 mock 覆盖，不启动真实 Docker/Maven。

测试只验证脚本自身的隔离与脱敏契约，不替代真实数据库层验收；因此成功路径里的
Docker/Maven 返回、端口分配与 Surefire XML 都由 FakeBackend 构造。
"""
import contextlib
import io
import json
import os
import shlex
import signal
import subprocess
import sys
import tempfile
import time
import unittest
from pathlib import Path
from unittest import mock

SCRIPT_DIR = Path(__file__).resolve().parents[1]
REPO_ROOT = SCRIPT_DIR.parents[1]
sys.path.insert(0, str(SCRIPT_DIR))

import run_tempdb_suite as runner  # noqa: E402

SCRIPT = SCRIPT_DIR / "run_tempdb_suite.py"
FAKE_ID_PREFIX = "0123456789abcdef"


def _java(package, name, annotations="", body="", modifiers=""):
    package_line = f"package {package};" if package else ""
    return (
        f"{package_line}\n{annotations}\n{modifiers}class {name} {{\n{body}\n}}\n"
    )


def _write_java(root, package, name, annotations="", body="", modifiers=""):
    path = Path(root) / Path(*package.split(".")) if package else Path(root)
    if package:
        path.mkdir(parents=True, exist_ok=True)
    (path / f"{name}.java").write_text(
        _java(package, name, annotations, body, modifiers), encoding="utf-8")


def _discover(tmp, *files):
    root = Path(tmp) / "src"
    for file in files:
        package, name, annotations, body, *rest = file
        modifiers = rest[0] if rest else ""
        _write_java(root, package, name, annotations, body, modifiers)
    return runner.discover_tempdb_classes(root)


class Proc:
    def __init__(self, returncode=0, stdout="", stderr=""):
        self.returncode = returncode
        self.stdout = stdout
        self.stderr = stderr


def _suite_xml(fqcn, tests=1, failures=0, errors=0, skipped=0,
               cases=None, name=None):
    suite_name = fqcn if name is None else name
    if cases is None:
        cases = ["<testcase name='works' classname='%s'/>" % fqcn] * tests
    return (
        "<?xml version='1.0' encoding='UTF-8'?>"
        f"<testsuite name='{suite_name}' tests='{tests}' failures='{failures}' "
        f"errors='{errors}' skipped='{skipped}'>{''.join(cases)}</testsuite>"
    )


class FakeBackend:
    """按 argv 模拟 docker/mvn，并记录调用以便断言参数与环境变量。"""

    def __init__(self, repo_root, *, ports=(55201, 55202), report_tests=1,
                 report_body=None, write_report=True, create_rc=0, start_rc=0,
                 exec_rc=0, rm_rc=0, port_output=None, port_rc=0,
                 docker_info_rc=0, image_inspect_rc=0, maven_compile_rc=0,
                 maven_test_rc=0, fail_maven_for=None, exec_none=False,
                 interrupt_maven_for=None, signal_maven_for=None,
                 signal_create=False, signal_first_rm=False,
                 interrupt_first_rm=False, exec_delay=0.0):
        self.repo_root = Path(repo_root)
        self.ports = ports
        self.report_tests = report_tests
        self.report_body = report_body
        self.write_report = write_report
        self.create_rc = create_rc
        self.start_rc = start_rc
        self.exec_rc = exec_rc
        self.exec_none = exec_none
        self.rm_rc = rm_rc
        self.port_output = port_output
        self.port_rc = port_rc
        self.docker_info_rc = docker_info_rc
        self.image_inspect_rc = image_inspect_rc
        self.maven_compile_rc = maven_compile_rc
        self.maven_test_rc = maven_test_rc
        self.fail_maven_for = fail_maven_for or set()
        self.interrupt_maven_for = interrupt_maven_for or set()
        self.signal_maven_for = signal_maven_for or set()
        self.signal_create = signal_create
        self.signal_first_rm = signal_first_rm
        self.interrupt_first_rm = interrupt_first_rm
        self.exec_delay = exec_delay
        self.create_signal_handler = None
        self.rm_signal_handler = None
        self.maven_signal_handler = None
        self.calls = []
        self.create_calls = []
        self.rm_calls = []
        self.rm_attempts = []
        self.exec_calls = []
        self.maven_calls = []
        self.container_ports = {}
        self._created = 0

    def __call__(self, argv, **kwargs):
        argv = list(argv)
        self.calls.append((argv, kwargs))
        if argv[:2] == ["docker", "info"]:
            return Proc(self.docker_info_rc)
        if argv[:3] == ["docker", "image", "inspect"]:
            return Proc(self.image_inspect_rc)
        if argv[:2] == ["docker", "create"]:
            self.create_calls.append((argv, kwargs.get("env", {})))
            if self.create_rc != 0:
                return Proc(self.create_rc)
            container_id = f"{self._created + 1:064x}"
            self.container_ports[container_id] = self.ports[self._created]
            self._created += 1
            if self.signal_create and self._created == 1:
                self.create_signal_handler = signal.getsignal(signal.SIGTERM)
                self.create_signal_handler(signal.SIGTERM, None)
            return Proc(0, container_id + "\n")
        if argv[:2] == ["docker", "start"]:
            return Proc(self.start_rc)
        if argv[:3] == ["docker", "port", argv[2] if len(argv) > 2 else ""]:
            if self.port_output is not None:
                return Proc(self.port_rc, self.port_output)
            return Proc(self.port_rc, f"127.0.0.1:{self.container_ports[argv[2]]}\n")
        if argv[:2] == ["docker", "exec"]:
            self.exec_calls.append(argv)
            if self.exec_delay:
                time.sleep(self.exec_delay)
            if self.exec_none:
                return None
            return Proc(self.exec_rc)
        if argv[:3] == ["docker", "rm", "-f"]:
            self.rm_attempts.append(argv[3])
            if self.interrupt_first_rm and len(self.rm_attempts) == 1:
                # 模拟首次 Ctrl-C 恰好落在 finally 入口：本轮删除被中断，容器尚未删除。
                raise KeyboardInterrupt
            self.rm_calls.append(argv[3])
            if self.signal_first_rm and len(self.rm_calls) == 1:
                self.rm_signal_handler = signal.getsignal(signal.SIGINT)
                self.rm_signal_handler(signal.SIGINT, None)
            return Proc(self.rm_rc)
        if argv and argv[0] == "mvn":
            fqcn = next((item[len("-Dtest="):] for item in argv
                         if item.startswith("-Dtest=")), "")
            self.maven_calls.append((argv, kwargs.get("env", {})))
            if fqcn in self.interrupt_maven_for:
                raise KeyboardInterrupt
            if fqcn in self.signal_maven_for:
                self.maven_signal_handler = signal.getsignal(signal.SIGINT)
                self.maven_signal_handler(signal.SIGINT, None)
            if "test-compile" in argv:
                return Proc(self.maven_compile_rc)
            if fqcn in self.fail_maven_for or self.maven_test_rc != 0:
                return Proc(self.maven_test_rc or 1)
            if self.write_report:
                path = (self.repo_root / "knowledge/target/surefire-reports"
                        / f"TEST-{fqcn}.xml")
                path.parent.mkdir(parents=True, exist_ok=True)
                body = self.report_body
                if body is None:
                    body = _suite_xml(fqcn, tests=self.report_tests)
                path.write_text(body, encoding="utf-8")
            return Proc(0)
        raise AssertionError(f"unexpected command: {argv}")


class DiscoveryTests(unittest.TestCase):
    def test_class_level_tempdb_is_included(self):
        with tempfile.TemporaryDirectory() as tmp:
            discovered = _discover(tmp, (
                "a", "ClassTagTest", "@Tag(TestLayers.TEMPDB)", "void x() {}"))
        self.assertEqual(discovered, ["a.ClassTagTest"])

    def test_method_level_tempdb_is_included(self):
        with tempfile.TemporaryDirectory() as tmp:
            discovered = _discover(tmp, (
                "a", "MethodTagTest", "", "@Tag(TestLayers.TEMPDB) @Test void x() {}"))
        self.assertEqual(discovered, ["a.MethodTagTest"])

    def test_class_level_excluded_tag_rejects_whole_class(self):
        with tempfile.TemporaryDirectory() as tmp:
            discovered = _discover(tmp, (
                "a", "OnlineTest",
                "@Tag(TestLayers.TEMPDB)\n@Tag(TestLayers.ONLINE)", "void x() {}"))
        self.assertEqual(discovered, [])

    def test_method_level_tempdb_plus_online_is_rejected(self):
        with tempfile.TemporaryDirectory() as tmp:
            body = ("@Test @Tag(TestLayers.TEMPDB) @Tag(TestLayers.ONLINE) "
                    "void x() {}")
            discovered = _discover(tmp, ("a", "MixedTest", "", body))
        self.assertEqual(discovered, [])

    def test_commented_out_tag_is_ignored(self):
        with tempfile.TemporaryDirectory() as tmp:
            discovered = _discover(tmp, (
                "a", "CommentedTest",
                "// @Tag(TestLayers.TEMPDB)\n/* @Tag(TestLayers.TEMPDB) */",
                "@Test void x() {}"))
        self.assertEqual(discovered, [])

    def test_abstract_class_is_ignored(self):
        with tempfile.TemporaryDirectory() as tmp:
            discovered = _discover(tmp, (
                "a", "BaseTest", "@Tag(TestLayers.TEMPDB)",
                "@Test void x() {}", "abstract "))
        self.assertEqual(discovered, [])

    def test_tags_array_and_literal_are_handled(self):
        with tempfile.TemporaryDirectory() as tmp:
            discovered = _discover(tmp, (
                "a", "ArrayTest", "@Tags({TestLayers.TEMPDB})", "void x() {}"), (
                "a", "LiteralTest", '@Tag("tempdb")', "void x() {}"))
        self.assertEqual(discovered, ["a.ArrayTest", "a.LiteralTest"])

    def test_string_comment_markers_do_not_hide_real_tag(self):
        with tempfile.TemporaryDirectory() as tmp:
            body = ('String block = "/*"; String line = "//";\n'
                    "@Tag(TestLayers.TEMPDB)\n@Test void x() {}")
            discovered = _discover(tmp, ("a", "StringyTest", "", body))
        self.assertEqual(discovered, ["a.StringyTest"])

    def test_nested_class_tags_apply_to_inner_tests(self):
        with tempfile.TemporaryDirectory() as tmp:
            body = ("@Nested\n@Tag(TestLayers.TEMPDB)\n"
                    "class Inner { @Test void x() {} }")
            discovered = _discover(tmp, ("a", "OuterTest", "", body))
        self.assertEqual(discovered, ["a.OuterTest"])

    def test_class_tag_without_direct_tests_is_included_for_inheritance(self):
        with tempfile.TemporaryDirectory() as tmp:
            discovered = _discover(tmp, (
                "a", "InheritedTest", "@Tag(TestLayers.TEMPDB)", ""))
        self.assertEqual(discovered, ["a.InheritedTest"])

    def test_class_tag_with_only_excluded_methods_is_rejected(self):
        with tempfile.TemporaryDirectory() as tmp:
            discovered = _discover(tmp, (
                "a", "AllOnlineTest", "@Tag(TestLayers.TEMPDB)",
                "@Test @Tag(TestLayers.ONLINE) void x() {}"))
        self.assertEqual(discovered, [])

    def test_ordinary_inner_class_without_nested_is_ignored(self):
        with tempfile.TemporaryDirectory() as tmp:
            body = "class Inner { @Tag(TestLayers.TEMPDB) @Test void x() {} }"
            discovered = _discover(tmp, ("a", "OuterTest", "", body))
        self.assertEqual(discovered, [])

    def test_static_nested_inner_class_is_ignored(self):
        with tempfile.TemporaryDirectory() as tmp:
            body = ("@Nested\nstatic class Inner {\n"
                    "@Tag(TestLayers.TEMPDB)\n@Test void x() {}\n}")
            discovered = _discover(tmp, ("a", "OuterTest", "", body))
        self.assertEqual(discovered, [])

    def test_method_local_nested_class_is_not_discovered(self):
        # 方法体/初始化块里的局部类即使带 @Nested + @Tag，JUnit 也不会把它当成员类；
        # 若按“最近外层类 + 深度差 1”判断会被误算成外层类的用例。
        cases = {
            "method": ("void helper() {\n"
                       "  @Nested\n  @Tag(TestLayers.TEMPDB)\n"
                       "  class LocalTest { @Test void x() {} }\n"
                       "}"),
            "initializer": ("{\n"
                            "  @Nested\n  @Tag(TestLayers.TEMPDB)\n"
                            "  class LocalTest { @Test void x() {} }\n"
                            "}"),
        }
        for label, body in cases.items():
            with self.subTest(label=label), tempfile.TemporaryDirectory() as tmp:
                discovered = _discover(tmp, ("a", "OuterTest", "", body))
                self.assertEqual(discovered, [])

    def test_member_nested_class_next_to_local_class_is_discovered(self):
        # 负向修复不能误伤合法成员 @Nested：同一文件里既有成员内部类也有局部类时，
        # 只有成员内部类里的测试应被纳入。
        body = ("void helper() {\n"
                "  @Nested\n  @Tag(TestLayers.TEMPDB)\n"
                "  class LocalTest { @Test void x() {} }\n"
                "}\n"
                "@Nested\n@Tag(TestLayers.TEMPDB)\n"
                "class MemberTest { @Test void y() {} }")
        with tempfile.TemporaryDirectory() as tmp:
            discovered = _discover(tmp, ("a", "OuterTest", "", body))
        self.assertEqual(discovered, ["a.OuterTest"])

    def test_marker_annotation_between_tag_and_test_is_parsed(self):
        with tempfile.TemporaryDirectory() as tmp:
            body = ("@Tag(TestLayers.ONLINE) @Disabled @Test void x() {}")
            discovered = _discover(tmp, (
                "a", "DisabledTest", "@Tag(TestLayers.TEMPDB)", body))
        self.assertEqual(discovered, [])

    def test_marker_annotation_between_tag_and_test_does_not_hide_tempdb(self):
        with tempfile.TemporaryDirectory() as tmp:
            body = ("@Tag(TestLayers.TEMPDB) @Disabled @Test void x() {}")
            discovered = _discover(tmp, ("a", "DisabledTempDbTest", "", body))
        self.assertEqual(discovered, ["a.DisabledTempDbTest"])

    def test_abstract_public_class_is_ignored(self):
        with tempfile.TemporaryDirectory() as tmp:
            discovered = _discover(tmp, (
                "a", "BaseTest", "@Tag(TestLayers.TEMPDB)",
                "@Test void x() {}", "abstract public "))
        self.assertEqual(discovered, [])

    def test_fully_qualified_annotations_are_recognized(self):
        with tempfile.TemporaryDirectory() as tmp:
            body = ("@org.junit.jupiter.api.Nested\nclass Inner {\n"
                    "@org.junit.jupiter.api.Test\n"
                    "@org.junit.jupiter.api.Tag(\"tempdb\")\n"
                    "void x() {}\n}")
            discovered = _discover(tmp, ("a", "QualifiedTest", "", body))
        self.assertEqual(discovered, ["a.QualifiedTest"])

    def test_fully_qualified_class_tag_is_recognized(self):
        with tempfile.TemporaryDirectory() as tmp:
            discovered = _discover(tmp, (
                "a", "QualifiedClassTagTest",
                '@org.junit.jupiter.api.Tag("tempdb")',
                "@org.junit.jupiter.api.Test void x() {}"))
        self.assertEqual(discovered, ["a.QualifiedClassTagTest"])

    def test_second_top_level_class_is_evaluated_independently(self):
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "src"
            target = root / "a"
            target.mkdir(parents=True)
            (target / "First.java").write_text(
                "package a;\n"
                "class FirstTest {\n  @Test void plain() {}\n}\n"
                "class SecondTest {\n"
                "  @Tag(TestLayers.TEMPDB) @Test void tagged() {}\n}\n",
                encoding="utf-8")
            discovered = runner.discover_tempdb_classes(root)
        self.assertEqual(discovered, ["a.SecondTest"])

    def test_real_repository_discovery_matches_tempdb_profile(self):
        discovered = runner.discover_tempdb_classes(
            REPO_ROOT / "knowledge/src/test/java")
        # Step 1–5 已增加四个实库测试类；Step 6 增加回答反馈实库测试；Pilot-S1 增加 V34 配额实库测试；Deploy-S1 增加容器全量服务端实库测试；清理 2 个已停用老 `/rule-check*` 路由测试后为 79 类；持久登录并发修复增加 RuleCheckPersistentIdentityConcurrencyHttpTest 后为 80 类；跨页选课通知增加 CrossPageNoticePostgresTest 后为 81 类；学生端持久化查证会话增加 StudentRuleSessionTempDbTest 后为 82 类。
        # 保留总量和类名断言以防发现器静默漏跑。
        # TODO(followup): 当前硬编码总量会使每个新增 tempdb 测试类的 PR 冲突并触发 trial-contracts 失败；
        # 后续可评估拆分为合成夹具测发现器 + 关键类集合/下限断言，或改用 Maven/JUnit 原生发现。
        self.assertEqual(len(discovered), 82)
        for suffix in (
                "com.zhku.knowledge.ruleagent.StudentRuleSessionTempDbTest",
                "com.zhku.knowledge.notice.CrossPageNoticePostgresTest",
                "com.zhku.knowledge.controlled.ControlledPilotDockerServerTempDbTest",
                "com.zhku.knowledge.ruleagent.RuleAgentQuotaTempDbTest",
                "com.zhku.knowledge.feedback.AnswerFeedbackTempDbTest",
                "com.zhku.knowledge.retrieval.JdbcAtomicPublishAndIndexingTempDbTest",
                "com.zhku.knowledge.retrieval.structured.PgHybridParallelRetrievalAndTtftTempDbTest",
                "com.zhku.knowledge.retrieval.structured.StructuredLexicalTokenProtectionTempDbTest",
                "com.zhku.knowledge.retrieval.structured.TableDualViewRetrievalTempDbTest",
                "com.zhku.knowledge.controlled.ControlledManualDemoTest",
                "com.zhku.knowledge.governance.web.ZhkuLocalAdminApplicationTest",
                "com.zhku.knowledge.retrieval.RuleCheckDualPostgresRememberMeRestartTest",
                "com.zhku.knowledge.retrieval.RuleCheckPersistentIdentityConcurrencyHttpTest",
        ):
            self.assertIn(suffix, discovered)
        for core in runner.CORE_PRESET_CLASSES:
            self.assertIn(core, discovered)
        for suffix in (
                "com.zhku.knowledge.ruleagent.RuleAgentApplicabilityExperimentTest",
                "com.zhku.knowledge.SubmissionNginxHttpTest",
                "com.zhku.knowledge.SubmissionBrowserSupplementTest",
                "com.zhku.knowledge.ruleagent.RuleAgentOnlineGoldenEvalTempDbTest",
        ):
            self.assertNotIn(suffix, discovered)

    def test_archive_db_classes_match_repository_tempdb_sources(self):
        test_root = REPO_ROOT / "knowledge/src/test/java"
        discovered = runner.discover_tempdb_classes(test_root)
        archive_markers = (
            "ArchiveTestDatabase",
            "ControlledCampusTestFixtures",
            "CampusRunSubmissionStoreIntegrationTest",
            "ControlledManualDemo",
        )
        detected = set()
        for fqcn in discovered:
            source_path = test_root.joinpath(*fqcn.split(".")).with_suffix(".java")
            content = source_path.read_text(encoding="utf-8")
            # RuleCheckLegacyBrowserHttpTest 仅借用 ControlledCampusTestFixtures 静态常量，实际走 ZhkuDatabaseTestConfig。
            if "ZhkuDatabaseTestConfig.databaseUrl" in content or "ZhkuDatabaseTestConfig.databasePassword" in content:
                if "ArchiveTestDatabase" not in content:
                    continue
            if any(marker in content for marker in archive_markers):
                detected.add(fqcn)
        self.assertEqual(detected, runner.ARCHIVE_DB_CLASSES)


class CliModeTests(unittest.TestCase):
    def _run_main(self, argv, discovered):
        stdout, stderr = io.StringIO(), io.StringIO()
        with mock.patch.object(runner, "discover_tempdb_classes",
                               return_value=list(discovered)), \
                contextlib.redirect_stdout(stdout), \
                contextlib.redirect_stderr(stderr):
            code = runner.main(argv)
        return code, json.loads(stdout.getvalue()), stderr.getvalue()

    def test_list_reports_discovery_without_side_effects(self):
        backend = FakeBackend(REPO_ROOT, docker_info_rc=1)
        with mock.patch.object(runner.subprocess, "run", backend):
            code, payload, stderr = self._run_main(
                ["--list", "--repo-root", str(REPO_ROOT)], runner.CORE_PRESET_CLASSES)
        self.assertEqual(code, 0)
        self.assertEqual(payload["mode"], "list")
        self.assertEqual(payload["totalDiscovered"], 4)
        self.assertEqual(payload["corePreset"], list(runner.CORE_PRESET_CLASSES))
        self.assertEqual(backend.calls, [])
        self.assertEqual(stderr, "")

    def test_dry_run_core_has_no_passwords_and_no_side_effects(self):
        backend = FakeBackend(REPO_ROOT, docker_info_rc=1)
        with mock.patch.object(runner.subprocess, "run", backend):
            code, payload, _ = self._run_main(
                ["--dry-run", "--preset", "core", "--repo-root", str(REPO_ROOT)],
                runner.CORE_PRESET_CLASSES)
        self.assertEqual(code, 0)
        self.assertEqual(payload["mode"], "dry-run")
        self.assertEqual(payload["totalClasses"], 4)
        self.assertTrue(all(not plan["dualPostgres"] for plan in payload["plan"]))
        self.assertNotIn("password", json.dumps(payload).lower())
        self.assertEqual(backend.calls, [])

    def test_dry_run_classes_selects_dual_postgres_plan(self):
        fqcn = "com.zhku.knowledge.retrieval.RuleCheckDualPostgresRememberMeRestartTest"
        backend = FakeBackend(REPO_ROOT, docker_info_rc=1)
        with mock.patch.object(runner.subprocess, "run", backend):
            code, payload, _ = self._run_main(
                ["--dry-run", "--classes", "RuleCheckDualPostgresRememberMeRestartTest"],
                [fqcn])
        self.assertEqual(code, 0)
        self.assertEqual(payload["plan"][0]["className"], fqcn)
        self.assertTrue(payload["plan"][0]["dualPostgres"])
        self.assertEqual(payload["plan"][0]["databases"],
                         [runner.PRIMARY_DB_NAME, runner.IDENTITY_DB_NAME])
        self.assertEqual(backend.calls, [])

    def test_list_and_dry_run_include_archive_db_routing(self):
        archive_fqcn = "com.zhku.knowledge.controlled.ControlledManualDemoTest"
        rulecheck_fqcn = "com.zhku.knowledge.KnowledgeSchemaTest"
        backend = FakeBackend(REPO_ROOT, docker_info_rc=1)
        with mock.patch.object(runner.subprocess, "run", backend):
            code, list_payload, _ = self._run_main(
                ["--list", "--repo-root", str(REPO_ROOT)],
                [archive_fqcn, rulecheck_fqcn],
            )
            self.assertEqual(code, 0)
            self.assertIn(archive_fqcn, list_payload["archiveDbClasses"])
            self.assertEqual(len(list_payload["archiveDbClasses"]), 27)
            dry_code, dry_payload, _ = self._run_main(
                ["--dry-run", "--classes", f"{archive_fqcn},{rulecheck_fqcn}"],
                [archive_fqcn, rulecheck_fqcn],
            )
        self.assertEqual(dry_code, 0)
        self.assertEqual(dry_payload["plan"][0]["primaryDatabase"], runner.ARCHIVE_DB_NAME)
        self.assertEqual(dry_payload["plan"][0]["databases"], [runner.ARCHIVE_DB_NAME])
        self.assertEqual(dry_payload["plan"][1]["primaryDatabase"], runner.PRIMARY_DB_NAME)
        self.assertEqual(dry_payload["plan"][1]["databases"], [runner.PRIMARY_DB_NAME])
        self.assertEqual(backend.calls, [])

    def test_blank_image_is_rejected(self):
        code, payload, _ = self._run_main(
            ["--dry-run", "--image", "   "], ["a.A"])
        self.assertEqual((code, payload["reason"]),
                         (1, "TEMPDB_ARGUMENT_INVALID"))

    def test_path_like_images_are_rejected_without_echo(self):
        for image in ("/tmp/secret/path", "../escape", "bad image",
                      "pgvector//pgvector:1", ".", "-rm"):
            with self.subTest(image=image):
                code, payload, stderr = self._run_main(
                    ["--dry-run", "--image", image], ["a.A"])
                self.assertEqual((code, payload["reason"]),
                                 (1, "TEMPDB_ARGUMENT_INVALID"))
                self.assertNotIn(image, stderr)

    def test_list_still_validates_ready_timeout(self):
        code, payload, _ = self._run_main(
            ["--list", "--ready-timeout-seconds", "0"], ["a.A"])
        self.assertEqual((code, payload["reason"]),
                         (1, "TEMPDB_THRESHOLD_INVALID"))


class ClassResolutionTests(unittest.TestCase):
    DISCOVERED = [
        "a.OneTest", "b.TwoTest",
        "com.zhku.knowledge.retrieval.RuleCheckDualPostgresRememberMeRestartTest",
    ]

    def test_simple_name_and_fqcn(self):
        self.assertEqual(runner._resolve_classes(self.DISCOVERED, "OneTest"),
                         ["a.OneTest"])
        self.assertEqual(runner._resolve_classes(self.DISCOVERED, "b.TwoTest"),
                         ["b.TwoTest"])

    def test_duplicates_are_deduped_in_input_order(self):
        self.assertEqual(
            runner._resolve_classes(self.DISCOVERED, "TwoTest,OneTest,TwoTest"),
            ["b.TwoTest", "a.OneTest"])

    def test_unknown_ambiguous_and_empty_are_rejected(self):
        for raw in ("MissingTest", "OneTest,MissingTest", "", " , ", "OneTest,,TwoTest"):
            with self.subTest(raw=raw):
                with self.assertRaisesRegex(ValueError, "TEMPDB_CLASS_INVALID"):
                    runner._resolve_classes(self.DISCOVERED, raw)

    def test_ambiguous_simple_name_is_rejected(self):
        with self.assertRaisesRegex(ValueError, "TEMPDB_CLASS_INVALID"):
            runner._resolve_classes(["a.DupTest", "b.DupTest"], "DupTest")

    def test_non_tempdb_fqcn_is_rejected(self):
        with self.assertRaisesRegex(ValueError, "TEMPDB_CLASS_INVALID"):
            runner._resolve_classes(self.DISCOVERED, "com.zhku.SubmissionNginxHttpTest")
        with self.assertRaisesRegex(ValueError, "TEMPDB_CLASS_INVALID"):
            runner._resolve_classes(
                self.DISCOVERED,
                "com.zhku.knowledge.ruleagent.RuleAgentApplicabilityExperimentTest")


class SingleClassLifecycleTests(unittest.TestCase):
    FQCN = "com.zhku.knowledge.KnowledgeSchemaTest"

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.repo = Path(self.tmp.name)

    def tearDown(self):
        self.tmp.cleanup()

    def _report_path(self, fqcn=None):
        return (self.repo / "knowledge/target/surefire-reports"
                / f"TEST-{fqcn or self.FQCN}.xml")

    def test_single_container_flags_environment_and_cleanup(self):
        backend = FakeBackend(self.repo, report_tests=3)
        with mock.patch.object(runner.subprocess, "run", backend):
            result = runner.run_single_class(
                self.FQCN, self.repo, runner.DEFAULT_IMAGE, 5, run_id="run1")
        self.assertTrue(result["passed"], result)
        self.assertEqual(result["tests"], 3)
        self.assertTrue(result["cleanupConfirmed"])

        create_argv, create_env = backend.create_calls[0]
        self.assertIn("--rm", create_argv)
        self.assertEqual(create_argv[create_argv.index("--pull") + 1], "never")
        self.assertEqual(create_argv[create_argv.index("--tmpfs") + 1],
                         "/var/lib/postgresql/data")
        self.assertEqual(create_argv[create_argv.index("--publish") + 1],
                         "127.0.0.1::5432")
        self.assertIn(f"POSTGRES_DB={runner.PRIMARY_DB_NAME}", create_argv)
        # 变量名必须出现在 argv（值是空引用），但真实口令只能通过子进程环境注入。
        self.assertEqual(create_argv[create_argv.index("POSTGRES_PASSWORD") - 1], "--env")
        self.assertFalse(any(arg.startswith("POSTGRES_PASSWORD=") for arg in create_argv))
        self.assertNotIn(create_env["POSTGRES_PASSWORD"], create_argv)
        self.assertIn("POSTGRES_PASSWORD", create_env)

        self.assertEqual(len(backend.maven_calls), 1)
        maven_argv, maven_env = backend.maven_calls[0]
        self.assertIn("-Ptest-tempdb", maven_argv)
        self.assertIn(f"-Dtest={self.FQCN}", maven_argv)
        self.assertIn("-DfailIfNoTests=false", maven_argv)
        self.assertIn("surefire:test", maven_argv)
        self.assertTrue(any(arg.startswith("-Dzhku.db.url=jdbc:postgresql://127.0.0.1:")
                            for arg in maven_argv))
        self.assertIn(f"-Dzhku.db.user={runner.DB_USER}", maven_argv)
        self.assertIn(f"-Dzhku.db.username={runner.DB_USER}", maven_argv)
        self.assertFalse(any("password" in arg.lower() for arg in maven_argv))
        self.assertNotIn("ZHKU_TEST_DUAL_POSTGRES_DISPOSABLE", maven_env)

        self.assertEqual(backend.rm_calls, ["0" * 63 + "1"])

    def test_archive_class_routes_to_archive_database_and_forbids_54329(self):
        archive_fqcn = "com.zhku.knowledge.campusagent.archive.CampusRunArchiveSchemaIntegrationTest"
        backend = FakeBackend(self.repo, report_tests=2)
        with mock.patch.object(runner.subprocess, "run", backend):
            result = runner.run_single_class(
                archive_fqcn, self.repo, runner.DEFAULT_IMAGE, 5, run_id="run-arc")
        self.assertTrue(result["passed"], result)
        self.assertEqual(result["primaryDatabase"], runner.ARCHIVE_DB_NAME)
        self.assertTrue(result["cleanupConfirmed"])
        create_argv, _ = backend.create_calls[0]
        self.assertIn(f"POSTGRES_DB={runner.ARCHIVE_DB_NAME}", create_argv)
        maven_argv, maven_env = backend.maven_calls[0]
        self.assertTrue(maven_env["ZHKU_DB_URL"].startswith("jdbc:postgresql://127.0.0.1:"))
        self.assertTrue(maven_env["ZHKU_DB_URL"].endswith(f"/{runner.ARCHIVE_DB_NAME}"))
        self.assertNotIn(":54329/", maven_env["ZHKU_DB_URL"])
        self.assertTrue(any(
            arg.startswith("-Dzhku.db.url=jdbc:postgresql://127.0.0.1:")
            and arg.endswith(f"/{runner.ARCHIVE_DB_NAME}")
            for arg in maven_argv
        ))
        self.assertEqual(backend.rm_calls, ["0" * 63 + "1"])

    def test_maven_environment_is_scrubbed(self):
        polluted = {
            "DASHSCOPE_API_KEY": "sk-secret",
            "MAVEN_OPTS": "-Xmx1g",
            "MAVEN_ARGS": "--offline",
            "JAVA_TOOL_OPTIONS": "-Dfoo=bar",
            "JDK_JAVA_OPTIONS": "-Dbar=baz",
            "_JAVA_OPTIONS": "-Dbaz=qux",
            "SPRING_APPLICATION_JSON": "{}",
            "POSTGRES_PASSWORD": "old",
            "ZHKU_TEST_IDENTITY_DB_URL": "jdbc:postgresql://shared/db",
            "ZHKU_RULECHECK_IDENTITY_DB_USER": "shared",
            "ZHKU_RULECHECK_IDENTITY_DB_PASSWORD": "old",
            "ZHKU_TEST_DUAL_POSTGRES_DISPOSABLE": "yes",
        }
        backend = FakeBackend(self.repo)
        with mock.patch.dict(os.environ, polluted, clear=False), \
                mock.patch.object(runner.subprocess, "run", backend):
            result = runner.run_single_class(
                self.FQCN, self.repo, runner.DEFAULT_IMAGE, 5, run_id="run2")
        self.assertTrue(result["passed"], result)
        _argv, maven_env = backend.maven_calls[0]
        for name in polluted:
            self.assertNotIn(name, maven_env)
        self.assertEqual(maven_env["ZHKU_DB_USER"], runner.DB_USER)
        self.assertIn("ZHKU_DB_PASSWORD", maven_env)

    def test_stale_report_is_deleted_before_maven(self):
        stale = self._report_path()
        stale.parent.mkdir(parents=True, exist_ok=True)
        stale.write_text(_suite_xml(self.FQCN), encoding="utf-8")
        backend = FakeBackend(self.repo, write_report=False)
        with mock.patch.object(runner.subprocess, "run", backend):
            result = runner.run_single_class(
                self.FQCN, self.repo, runner.DEFAULT_IMAGE, 5, run_id="run3")
        self.assertFalse(result["passed"])
        self.assertFalse(stale.exists())
        self.assertEqual(backend.rm_calls, ["0" * 63 + "1"])

    def test_strict_report_rejections_cleanup_each_time(self):
        fqcn = self.FQCN
        cases = {
            "corrupt": "<testsuite",
            "wrong-class": _suite_xml(fqcn, name="other.Class"),
            "zero-tests": _suite_xml(fqcn, tests=0, cases=[]),
            "skipped": _suite_xml(fqcn, skipped=1),
            "suite-failure": _suite_xml(fqcn, failures=1),
            "case-failure": _suite_xml(
                fqcn, cases=["<testcase name='x'><failure/></testcase>"]),
            "case-error": _suite_xml(
                fqcn, cases=["<testcase name='x'><error/></testcase>"]),
            "case-skipped": _suite_xml(
                fqcn, cases=["<testcase name='x'><skipped/></testcase>"]),
            "count-mismatch": _suite_xml(
                fqcn, tests=2, cases=["<testcase name='x'/>"]),
        }
        for label, body in cases.items():
            with self.subTest(label=label):
                backend = FakeBackend(self.repo, report_body=body)
                with mock.patch.object(runner.subprocess, "run", backend):
                    result = runner.run_single_class(
                        fqcn, self.repo, runner.DEFAULT_IMAGE, 5,
                        run_id=f"run-{label}")
                self.assertFalse(result["passed"])
                self.assertEqual(result["reason"], "TEMPDB_TEST_FAILED")
                self.assertTrue(result["cleanupConfirmed"])
                self.assertEqual(backend.rm_calls, ["0" * 63 + "1"])

    def test_maven_failure_fails_and_removes_container(self):
        backend = FakeBackend(self.repo, maven_test_rc=1)
        with mock.patch.object(runner.subprocess, "run", backend):
            result = runner.run_single_class(
                self.FQCN, self.repo, runner.DEFAULT_IMAGE, 5, run_id="run4")
        self.assertFalse(result["passed"])
        self.assertEqual(result["reason"], "TEMPDB_TEST_FAILED")
        self.assertEqual(backend.rm_calls, ["0" * 63 + "1"])


class DualPostgresLifecycleTests(unittest.TestCase):
    FQCN = "com.zhku.knowledge.retrieval.RuleCheckDualPostgresRememberMeRestartTest"

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.repo = Path(self.tmp.name)

    def tearDown(self):
        self.tmp.cleanup()

    def test_two_containers_distinct_secrets_ports_and_cleanup(self):
        backend = FakeBackend(self.repo, ports=(55301, 55302))
        with mock.patch.object(runner.secrets, "token_hex",
                               side_effect=["a" * 48, "b" * 48]), \
                mock.patch.object(runner.subprocess, "run", backend):
            result = runner.run_single_class(
                self.FQCN, self.repo, runner.DEFAULT_IMAGE, 5, run_id="dual")
        self.assertTrue(result["passed"], result)
        self.assertTrue(result["dualPostgres"])
        self.assertEqual(len(backend.create_calls), 2)
        self.assertIn(f"POSTGRES_DB={runner.PRIMARY_DB_NAME}",
                      backend.create_calls[0][0])
        self.assertIn(f"POSTGRES_DB={runner.IDENTITY_DB_NAME}",
                      backend.create_calls[1][0])
        self.assertNotEqual(backend.create_calls[0][1]["POSTGRES_PASSWORD"],
                            backend.create_calls[1][1]["POSTGRES_PASSWORD"])

        _argv, maven_env = backend.maven_calls[0]
        self.assertEqual(
            maven_env["ZHKU_DB_URL"],
            f"jdbc:postgresql://127.0.0.1:55301/{runner.PRIMARY_DB_NAME}")
        self.assertEqual(
            maven_env["ZHKU_TEST_IDENTITY_DB_URL"],
            f"jdbc:postgresql://127.0.0.1:55302/{runner.IDENTITY_DB_NAME}")
        self.assertEqual(maven_env["ZHKU_RULECHECK_IDENTITY_DB_USER"], runner.DB_USER)
        self.assertEqual(maven_env["ZHKU_TEST_DUAL_POSTGRES_DISPOSABLE"], "yes")
        self.assertEqual(maven_env["ZHKU_DB_PASSWORD"], "a" * 48)
        self.assertEqual(maven_env["ZHKU_RULECHECK_IDENTITY_DB_PASSWORD"], "b" * 48)
        self.assertEqual(sorted(backend.rm_calls),
                         sorted(["0" * 63 + "1", "0" * 63 + "2"]))

    def test_duplicate_published_port_is_rejected_and_both_removed(self):
        backend = FakeBackend(self.repo, ports=(55301, 55301))
        with mock.patch.object(runner.subprocess, "run", backend):
            result = runner.run_single_class(
                self.FQCN, self.repo, runner.DEFAULT_IMAGE, 5, run_id="dual2")
        self.assertFalse(result["passed"])
        self.assertEqual(result["reason"], "TEMPDB_PORT_INVALID")
        self.assertTrue(result["cleanupConfirmed"])
        self.assertEqual(sorted(backend.rm_calls),
                         sorted(["0" * 63 + "1", "0" * 63 + "2"]))
        self.assertEqual(backend.maven_calls, [])

    def test_signal_during_cleanup_still_removes_every_container(self):
        backend = FakeBackend(
            self.repo, ports=(55301, 55302), signal_first_rm=True)
        with mock.patch.object(runner.subprocess, "run", backend):
            result = runner.run_single_class(
                self.FQCN, self.repo, runner.DEFAULT_IMAGE, 5,
                run_id="cleanup-signal")
        # 第一次 rm 时收到 SIGINT，屏蔽 handler 只置位，第二次 rm 仍必须执行。
        self.assertEqual(sorted(backend.rm_calls),
                         sorted(["0" * 63 + "1", "0" * 63 + "2"]))
        self.assertIsNot(backend.rm_signal_handler, signal.default_int_handler)
        self.assertFalse(result["passed"])
        self.assertEqual(result["reason"], "TEMPDB_ABORTED")
        self.assertTrue(result["cleanupConfirmed"])


class SafetyTests(unittest.TestCase):
    FQCN = "com.zhku.knowledge.KnowledgeSchemaTest"

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.repo = Path(self.tmp.name)

    def tearDown(self):
        self.tmp.cleanup()

    def _run(self, backend, **kwargs):
        with mock.patch.object(runner.subprocess, "run", backend):
            return runner.run_single_class(
                self.FQCN, self.repo, runner.DEFAULT_IMAGE,
                kwargs.pop("timeout", 5), run_id="safe", **kwargs)

    def test_forbidden_demo_port_is_rejected_and_removed(self):
        backend = FakeBackend(self.repo, ports=(runner.FORBIDDEN_PORT,))
        result = self._run(backend)
        self.assertEqual(result["reason"], "TEMPDB_PORT_INVALID")
        self.assertEqual(backend.rm_calls, ["0" * 63 + "1"])
        self.assertEqual(backend.maven_calls, [])

    def test_non_loopback_mapping_is_rejected_and_removed(self):
        backend = FakeBackend(self.repo, port_output="0.0.0.0:55555\n")
        result = self._run(backend)
        self.assertEqual(result["reason"], "TEMPDB_PORT_INVALID")
        self.assertEqual(backend.rm_calls, ["0" * 63 + "1"])

    def test_port_command_nonzero_exit_is_rejected_and_removed(self):
        backend = FakeBackend(
            self.repo, port_rc=1, port_output="127.0.0.1:55555\n")
        result = self._run(backend)
        self.assertEqual(result["reason"], "TEMPDB_PORT_INVALID")
        self.assertEqual(backend.rm_calls, ["0" * 63 + "1"])
        self.assertEqual(backend.maven_calls, [])

    def test_multiline_port_output_is_rejected_and_removed(self):
        backend = FakeBackend(
            self.repo, port_output="127.0.0.1:55555\n0.0.0.0:54329\n")
        result = self._run(backend)
        self.assertEqual(result["reason"], "TEMPDB_PORT_INVALID")
        self.assertEqual(backend.rm_calls, ["0" * 63 + "1"])
        self.assertEqual(backend.maven_calls, [])

    def test_docker_commands_use_bounded_timeouts(self):
        backend = FakeBackend(self.repo)
        result = self._run(backend)
        self.assertTrue(result["passed"], result)

        def timeout_for(prefix):
            for argv, kwargs in backend.calls:
                if argv[:len(prefix)] == list(prefix):
                    return kwargs.get("timeout")
            raise AssertionError(f"missing call: {prefix}")

        self.assertEqual(timeout_for(["docker", "create"]), 30)
        self.assertEqual(timeout_for(["docker", "start"]), 30)
        self.assertEqual(timeout_for(["docker", "port"]), 15)
        self.assertEqual(timeout_for(["docker", "rm", "-f"]), 30)
        probe_timeout = timeout_for(["docker", "exec"])
        self.assertGreater(probe_timeout, 0)
        self.assertLessEqual(probe_timeout, 5.0)

    def test_preflight_docker_calls_use_bounded_timeouts(self):
        backend = FakeBackend(self.repo)
        with mock.patch.object(runner.subprocess, "run", backend):
            runner._preflight(runner.DEFAULT_IMAGE)
        timeouts = {
            tuple(argv[:3]): kwargs.get("timeout")
            for argv, kwargs in backend.calls
        }
        self.assertEqual(timeouts[("docker", "info")], 15)
        self.assertEqual(timeouts[("docker", "image", "inspect")], 15)

    def test_readiness_probe_timeout_is_bounded_by_remaining(self):
        backend = FakeBackend(self.repo)
        with mock.patch.object(runner.subprocess, "run", backend):
            result = runner.run_single_class(
                self.FQCN, self.repo, runner.DEFAULT_IMAGE, 60,
                run_id="probe-timeout")
        self.assertTrue(result["passed"], result)
        probe_timeouts = [
            kwargs.get("timeout") for argv, kwargs in backend.calls
            if argv[:2] == ["docker", "exec"]]
        self.assertTrue(probe_timeouts)
        self.assertLessEqual(probe_timeouts[0], 10.0)
        self.assertGreater(probe_timeouts[0], 0)

    def test_successful_probe_after_deadline_is_rejected_and_container_removed(self):
        # 用可控时钟精确复现“探测在 deadline 之后仍返回 0”：剩余 0.01s 时发起探测，
        # 返回发生在 deadline + 0.04s；必须先判超时，不能因为 returncode 是 0 就接受。
        clock = {"now": 1000.0, "advanced": False}
        backend = FakeBackend(self.repo)
        backend_call = backend.__call__

        def run_with_clock(argv, **kwargs):
            completed = backend_call(argv, **kwargs)
            if list(argv)[:2] == ["docker", "exec"] and not clock["advanced"]:
                clock["advanced"] = True
                clock["now"] += 0.04
            return completed

        with mock.patch.object(runner.time, "monotonic",
                               side_effect=lambda: clock["now"]), \
                mock.patch.object(runner.subprocess, "run", run_with_clock):
            result = runner.run_single_class(
                self.FQCN, self.repo, runner.DEFAULT_IMAGE, 0.01,
                run_id="late-probe")
        # 必须真的发生过探测，才能证明拦截点在“探测成功之后”而不是循环入口。
        self.assertTrue(backend.exec_calls)
        self.assertEqual(result["reason"], "TEMPDB_READY_TIMEOUT")
        self.assertEqual(backend.maven_calls, [])
        self.assertEqual(backend.rm_calls, ["0" * 63 + "1"])
        self.assertTrue(result["cleanupConfirmed"])

    def test_timed_out_readiness_probe_reports_ready_timeout(self):
        backend = FakeBackend(self.repo, exec_none=True)
        with mock.patch.object(runner.subprocess, "run", backend):
            result = runner.run_single_class(
                self.FQCN, self.repo, runner.DEFAULT_IMAGE, 0.2,
                run_id="probe-none")
        self.assertEqual(result["reason"], "TEMPDB_READY_TIMEOUT")
        self.assertTrue(result["cleanupConfirmed"])
        self.assertEqual(backend.rm_calls, ["0" * 63 + "1"])

    def test_create_failure_marks_cleanup_unconfirmed(self):
        backend = FakeBackend(self.repo, create_rc=1)
        result = self._run(backend)
        self.assertFalse(result["passed"])
        self.assertFalse(result["cleanupConfirmed"])
        self.assertEqual(result["reason"], "TEMPDB_CLEANUP_UNCONFIRMED")
        self.assertEqual(backend.rm_calls, [])

    def test_rm_failure_marks_cleanup_unconfirmed(self):
        backend = FakeBackend(self.repo, rm_rc=1)
        result = self._run(backend)
        self.assertFalse(result["passed"])
        self.assertFalse(result["cleanupConfirmed"])
        self.assertEqual(result["reason"], "TEMPDB_CLEANUP_UNCONFIRMED")

    def test_ready_timeout_is_reported(self):
        backend = FakeBackend(self.repo, exec_rc=1)
        with mock.patch.object(runner.subprocess, "run", backend):
            result = runner.run_single_class(
                self.FQCN, self.repo, runner.DEFAULT_IMAGE, 1, run_id="timeout")
        self.assertEqual(result["reason"], "TEMPDB_READY_TIMEOUT")
        self.assertEqual(backend.rm_calls, ["0" * 63 + "1"])

    def test_passwords_are_absent_from_argv_and_summary(self):
        sentinel = "deadbeef" * 6
        backend = FakeBackend(self.repo)
        summary_path = self.repo / "summary.json"
        captured_out, captured_err = io.StringIO(), io.StringIO()
        with mock.patch.object(runner, "discover_tempdb_classes",
                               return_value=[self.FQCN]), \
                mock.patch.object(runner.secrets, "token_hex",
                                  side_effect=lambda n: sentinel if n == 24 else "0" * (n * 2)), \
                mock.patch.object(runner.subprocess, "run", backend), \
                contextlib.redirect_stdout(captured_out), \
                contextlib.redirect_stderr(captured_err):
            code = runner.main([
                "--preset", "all", "--skip-compile", "--repo-root", str(self.repo),
                "--summary", str(summary_path)])
        self.assertEqual(code, 0)
        self.assertNotIn(sentinel, captured_out.getvalue())
        self.assertNotIn(sentinel, captured_err.getvalue())
        self.assertNotIn(sentinel, summary_path.read_text(encoding="utf-8"))
        for argv, _env in backend.calls:
            self.assertNotIn(sentinel, argv)
        self.assertIn(sentinel, backend.maven_calls[0][1]["ZHKU_DB_PASSWORD"])
        self.assertFalse(any("zhku.db.password" in arg for arg in backend.maven_calls[0][0]))


class MainRunTests(unittest.TestCase):
    FQCN = "com.zhku.knowledge.KnowledgeSchemaTest"

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.repo = Path(self.tmp.name)

    def tearDown(self):
        self.tmp.cleanup()

    def _main(self, backend, extra=(), discovered=None):
        stdout, stderr = io.StringIO(), io.StringIO()
        with mock.patch.object(runner, "discover_tempdb_classes",
                               return_value=list(discovered or [self.FQCN])), \
                mock.patch.object(runner.subprocess, "run", backend), \
                contextlib.redirect_stdout(stdout), \
                contextlib.redirect_stderr(stderr):
            code = runner.main([
                "--preset", "all", "--skip-compile",
                "--repo-root", str(self.repo), *extra])
        return code, json.loads(stdout.getvalue()), stderr.getvalue()

    def test_docker_unavailable(self):
        code, payload, _ = self._main(FakeBackend(self.repo, docker_info_rc=1))
        self.assertEqual((code, payload["reason"]),
                         (1, "TEMPDB_DOCKER_UNAVAILABLE"))

    def test_image_missing(self):
        code, payload, _ = self._main(
            FakeBackend(self.repo, image_inspect_rc=1))
        self.assertEqual((code, payload["reason"]),
                         (1, "TEMPDB_IMAGE_MISSING"))

    def test_compile_failure(self):
        backend = FakeBackend(self.repo)
        stdout, _stderr = io.StringIO(), io.StringIO()
        with mock.patch.object(runner, "discover_tempdb_classes",
                               return_value=[self.FQCN]), \
                mock.patch.object(runner.subprocess, "run",
                                  FakeBackend(self.repo, maven_compile_rc=1)), \
                contextlib.redirect_stdout(stdout):
            code = runner.main(["--preset", "all", "--repo-root", str(self.repo)])
        self.assertEqual(code, 1)
        self.assertEqual(json.loads(stdout.getvalue())["reason"],
                         "TEMPDB_COMPILE_FAILED")
        self.assertEqual(backend.calls, [])

    def test_skip_compile_avoids_compile_command(self):
        backend = FakeBackend(self.repo)
        code, payload, _ = self._main(backend)
        self.assertEqual(code, 0, payload)
        self.assertFalse(any("test-compile" in argv for argv, _env in backend.calls))
        self.assertEqual(payload["mode"], "run")
        self.assertEqual(payload["totalClasses"], 1)

    def test_fail_fast_stops_after_first_failure(self):
        first = "com.zhku.knowledge.KnowledgeSchemaTest"
        second = "com.zhku.knowledge.RetrievalSchemaTest"
        backend = FakeBackend(self.repo, fail_maven_for={first})
        stdout = io.StringIO()
        with mock.patch.object(runner, "discover_tempdb_classes",
                               return_value=[first, second]), \
                mock.patch.object(runner.subprocess, "run", backend), \
                contextlib.redirect_stdout(stdout):
            code = runner.main([
                "--preset", "all", "--skip-compile", "--fail-fast",
                "--repo-root", str(self.repo)])
        payload = json.loads(stdout.getvalue())
        self.assertEqual(code, 1)
        self.assertFalse(payload["passed"])
        self.assertEqual(payload["totalClasses"], 2)
        self.assertEqual(len(payload["results"]), 1)
        self.assertEqual(payload["results"][0]["reason"], "TEMPDB_TEST_FAILED")
        self.assertEqual(payload["reason"], "TEMPDB_SUITE_FAILED")

    def test_keyboard_interrupt_stops_suite_without_fail_fast(self):
        first = "com.zhku.knowledge.KnowledgeSchemaTest"
        second = "com.zhku.knowledge.RetrievalSchemaTest"
        backend = FakeBackend(self.repo, interrupt_maven_for={first})
        stdout = io.StringIO()
        with mock.patch.object(runner, "discover_tempdb_classes",
                               return_value=[first, second]), \
                mock.patch.object(runner.subprocess, "run", backend), \
                contextlib.redirect_stdout(stdout):
            code = runner.main([
                "--preset", "all", "--skip-compile",
                "--repo-root", str(self.repo)])
        payload = json.loads(stdout.getvalue())
        self.assertEqual(code, 1)
        self.assertEqual(payload["reason"], "TEMPDB_ABORTED")
        self.assertTrue(payload["cleanupConfirmed"])
        self.assertEqual(len(payload["results"]), 1)
        self.assertEqual(payload["results"][0]["reason"], "TEMPDB_ABORTED")
        self.assertEqual(len(backend.maven_calls), 1)

    def test_sigint_during_maven_stops_suite_immediately(self):
        first = "com.zhku.knowledge.KnowledgeSchemaTest"
        second = "com.zhku.knowledge.RetrievalSchemaTest"
        backend = FakeBackend(self.repo, signal_maven_for={first})
        stdout = io.StringIO()
        with mock.patch.object(runner, "discover_tempdb_classes",
                               return_value=[first, second]), \
                mock.patch.object(runner.subprocess, "run", backend), \
                contextlib.redirect_stdout(stdout):
            code = runner.main([
                "--preset", "all", "--skip-compile",
                "--repo-root", str(self.repo)])
        payload = json.loads(stdout.getvalue())
        self.assertEqual(code, 1)
        self.assertEqual(payload["reason"], "TEMPDB_ABORTED")
        self.assertEqual(len(payload["results"]), 1)
        self.assertEqual(len(backend.maven_calls), 1)
        # 说明测试确实命中了 _guarded_signals 安装的处理器，而非默认 KeyboardInterrupt。
        self.assertIsNot(backend.maven_signal_handler, signal.default_int_handler)

    def test_success_summary_shape(self):
        backend = FakeBackend(self.repo, report_tests=2)
        code, payload, _ = self._main(backend)
        self.assertEqual(code, 0, payload)
        self.assertEqual(payload["passedClasses"], 1)
        self.assertEqual(payload["failedClasses"], 0)
        self.assertEqual(payload["totalTests"], 2)
        self.assertTrue(payload["cleanupConfirmed"])
        self.assertNotIn("reason", payload)
        self.assertEqual(payload["results"][0]["className"], self.FQCN)


class AbortCleanupTests(unittest.TestCase):
    """Finding 2A/2B：finally 入口竞态下仍要删完容器，且清理失败不得吞掉“已中止”。"""

    DUAL = "com.zhku.knowledge.retrieval.RuleCheckDualPostgresRememberMeRestartTest"
    FIRST = "com.zhku.knowledge.KnowledgeSchemaTest"
    SECOND = "com.zhku.knowledge.RetrievalSchemaTest"

    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.repo = Path(self.tmp.name)

    def tearDown(self):
        self.tmp.cleanup()

    def test_interrupt_at_finally_entry_still_removes_every_container(self):
        # 第一次 rm 抛出 KeyboardInterrupt 等价于“首个信号刚好落在 finally 入口、
        # phase 还没翻”的窗口；修复后必须捕获、重试，并把两个容器都删掉。
        backend = FakeBackend(
            self.repo, ports=(55401, 55402), interrupt_first_rm=True)
        abort_state = {"aborted": False}
        with mock.patch.object(runner.subprocess, "run", backend):
            result = runner.run_single_class(
                self.DUAL, self.repo, runner.DEFAULT_IMAGE, 5,
                run_id="finally-race", abort_state=abort_state)
        self.assertEqual(sorted(backend.rm_calls),
                         sorted(["0" * 63 + "1", "0" * 63 + "2"]))
        # 首个容器被中断后重试了一次，因此尝试次数比删除次数多 1。
        self.assertEqual(len(backend.rm_attempts), 3)
        self.assertTrue(abort_state["aborted"])
        self.assertEqual(result["reason"], "TEMPDB_ABORTED")
        self.assertTrue(result["cleanupConfirmed"])

    def test_abort_with_failed_cleanup_stops_suite_and_reports_cleanup(self):
        # 信号落在 docker rm -f 期间且 rm 返回非零：结果原因被清理失败覆盖，
        # 但 abort_state 仍为 True，套件必须立即停止而不是继续跑第二类。
        backend = FakeBackend(self.repo, signal_first_rm=True, rm_rc=1)
        stdout = io.StringIO()
        with mock.patch.object(runner, "discover_tempdb_classes",
                               return_value=[self.FIRST, self.SECOND]), \
                mock.patch.object(runner.subprocess, "run", backend), \
                contextlib.redirect_stdout(stdout):
            code = runner.main([
                "--preset", "all", "--skip-compile", "--repo-root", str(self.repo)])
        payload = json.loads(stdout.getvalue())
        self.assertEqual(code, 1)
        self.assertFalse(payload["cleanupConfirmed"])
        self.assertEqual(payload["reason"], "TEMPDB_CLEANUP_UNCONFIRMED")
        self.assertEqual(payload["totalClasses"], 2)
        self.assertEqual(len(payload["results"]), 1)
        self.assertEqual(payload["results"][0]["reason"],
                         "TEMPDB_CLEANUP_UNCONFIRMED")
        self.assertEqual(len(backend.maven_calls), 1)

    def test_abort_state_does_not_leak_between_calls(self):
        # 默认参数为 None：未传 abort_state 的旧调用点保持完全兼容（不因历史中断误报）。
        backend = FakeBackend(self.repo)
        with mock.patch.object(runner.subprocess, "run", backend):
            result = runner.run_single_class(
                self.FIRST, self.repo, runner.DEFAULT_IMAGE, 5, run_id="no-abort")
        self.assertTrue(result["passed"], result)
        self.assertNotIn("reason", result)

    def test_sigterm_during_docker_create_queues_id_removes_and_halts_suite(self):
        # SIGTERM 在 docker create 返回有效 ID 时到达：必须等待 ID 入队并删完容器，
        # 且不得启动容器、不得跑 Maven、不得继续执行后续测试类。
        backend = FakeBackend(self.repo, signal_create=True)
        stdout = io.StringIO()
        with mock.patch.object(runner, "discover_tempdb_classes",
                               return_value=[self.FIRST, self.SECOND]), \
                mock.patch.object(runner.subprocess, "run", backend), \
                contextlib.redirect_stdout(stdout):
            code = runner.main([
                "--preset", "all", "--skip-compile", "--repo-root", str(self.repo)])
        payload = json.loads(stdout.getvalue())
        self.assertEqual(code, 1)
        self.assertIsNot(backend.create_signal_handler, signal.SIG_DFL)
        self.assertEqual(len(backend.create_calls), 1)
        self.assertEqual(backend.rm_calls, ["0" * 63 + "1"])
        self.assertFalse(any(argv[:2] == ["docker", "start"] for argv, _ in backend.calls))
        self.assertEqual(backend.maven_calls, [])
        self.assertTrue(payload["cleanupConfirmed"])
        self.assertEqual(payload["reason"], "TEMPDB_ABORTED")
        self.assertEqual(payload["totalClasses"], 2)
        self.assertEqual(len(payload["results"]), 1)
        self.assertEqual(payload["results"][0]["reason"], "TEMPDB_ABORTED")

    def test_sigterm_before_created_ids_append_still_queues_and_removes_container(self):
        # 精确复现 create 返回并通过 _HEX64 校验后、created_ids.append 前收到 SIGTERM 的窗口。
        backend = FakeBackend(self.repo)
        real_hex64 = runner._HEX64
        captured = {}

        class _SignalingHex64:
            def fullmatch(self, value):
                matched = real_hex64.fullmatch(value)
                if matched and "handler" not in captured:
                    handler = signal.getsignal(signal.SIGTERM)
                    captured["handler"] = handler
                    handler(signal.SIGTERM, None)
                return matched

        abort_state = {"aborted": False}
        with mock.patch.object(runner, "_HEX64", _SignalingHex64()), \
                mock.patch.object(runner.subprocess, "run", backend):
            result = runner.run_single_class(
                self.FIRST, self.repo, runner.DEFAULT_IMAGE, 5,
                run_id="append-race", abort_state=abort_state)
        self.assertIsNot(captured["handler"], signal.SIG_DFL)
        self.assertEqual(backend.rm_calls, ["0" * 63 + "1"])
        self.assertFalse(any(argv[:2] == ["docker", "start"] for argv, _ in backend.calls))
        self.assertEqual(backend.maven_calls, [])
        self.assertTrue(abort_state["aborted"])
        self.assertTrue(result["cleanupConfirmed"])
        self.assertEqual(result["reason"], "TEMPDB_ABORTED")

    def test_create_and_rm_isolate_process_group_signals(self):
        # docker create / docker rm -f 必须隔离前台进程组信号，其余命令则保持在同一进程组。
        backend = FakeBackend(self.repo)
        with mock.patch.object(runner.subprocess, "run", backend):
            result = runner.run_single_class(
                self.FIRST, self.repo, runner.DEFAULT_IMAGE, 5, run_id="pgid-iso")
        self.assertTrue(result["passed"], result)
        isolated = [
            kwargs for argv, kwargs in backend.calls
            if argv[:2] == ["docker", "create"] or argv[:3] == ["docker", "rm", "-f"]
        ]
        foreground = [
            kwargs for argv, kwargs in backend.calls
            if argv[:2] in (["docker", "start"], ["docker", "port"], ["docker", "exec"])
            or argv[:1] == ["mvn"]
        ]
        self.assertEqual(len(isolated), 2)
        self.assertGreaterEqual(len(foreground), 4)
        if os.name == "posix":
            self.assertTrue(all(kwargs.get("start_new_session") is True for kwargs in isolated))
            self.assertTrue(all(not kwargs.get("start_new_session") for kwargs in foreground))
        elif hasattr(subprocess, "CREATE_NEW_PROCESS_GROUP"):
            flag = subprocess.CREATE_NEW_PROCESS_GROUP
            self.assertTrue(all(kwargs.get("creationflags") == flag for kwargs in isolated))
            self.assertTrue(all(not kwargs.get("creationflags") for kwargs in foreground))


class ImageValidationTests(unittest.TestCase):
    """Finding 5：OCI 分隔符、仓库名 255 上限与注册表端口范围。"""

    def test_oci_separators_and_length_are_accepted(self):
        for image in (
                "registry.example.com/team/release--candidate:pg16",
                "registry.example.com/team/release__candidate:pg16",
                "registry.example.com/team/release.candidate:pg16",
                "registry.example.com:5000/team/release__candidate:pg16",
                "registry.example.com/team/release__candidate@sha256:" + "a" * 64,
                "a" * 255,
                "a" * 255 + ":pg16",
        ):
            with self.subTest(image=image):
                self.assertEqual(runner._validate_image(image), image)

    def test_repository_name_longer_than_255_is_rejected(self):
        for image in ("a" * 256,
                      "a" * 256 + ":pg16",
                      "registry.example.com/" + "a" * 236):
            with self.subTest(length=len(image)):
                with self.assertRaisesRegex(
                        ValueError, "TEMPDB_ARGUMENT_INVALID"):
                    runner._validate_image(image)

    def test_registry_port_must_be_in_range(self):
        for image in ("registry.example.com:70000/team/repo:pg16",
                      "registry.example.com:0/team/repo:pg16",
                      "localhost:65536/team/repo:pg16"):
            with self.subTest(image=image):
                with self.assertRaisesRegex(
                        ValueError, "TEMPDB_ARGUMENT_INVALID"):
                    runner._validate_image(image)

    def test_illegal_separators_are_still_rejected(self):
        for image in ("team/release___candidate",
                      "team/release..candidate",
                      "team//release",
                      "team/release-",
                      "team/-release",
                      "team/release@sha256:abc"):
            with self.subTest(image=image):
                with self.assertRaisesRegex(
                        ValueError, "TEMPDB_ARGUMENT_INVALID"):
                    runner._validate_image(image)

    def test_cli_returns_argument_invalid_without_echo(self):
        image = "registry.example.com:70000/team/repo:pg16"
        stdout = io.StringIO()
        with mock.patch.object(runner, "discover_tempdb_classes",
                               return_value=["a.A"]), \
                contextlib.redirect_stdout(stdout):
            code = runner.main(["--list", "--image", image])
        self.assertEqual(code, 1)
        self.assertEqual(json.loads(stdout.getvalue()),
                         {"passed": False, "reason": "TEMPDB_ARGUMENT_INVALID"})
        self.assertNotIn(image, stdout.getvalue())


class RealSubprocessCliTests(unittest.TestCase):
    """这些用例走真实解释器，验证 argparse/异常路径不会把内容写到 stderr。"""

    def _invoke(self, *args):
        env = dict(os.environ)
        env["PYTHONDONTWRITEBYTECODE"] = "1"
        return subprocess.run(
            [sys.executable, str(SCRIPT), *args], cwd=str(REPO_ROOT),
            env=env, capture_output=True, text=True, timeout=120)

    def test_help_exits_zero(self):
        completed = self._invoke("--help")
        self.assertEqual(completed.returncode, 0)
        self.assertEqual(completed.stderr, "")

    def test_unknown_argument_is_sanitized(self):
        completed = self._invoke("--definitely-not-an-option")
        self.assertEqual(completed.returncode, 1)
        self.assertEqual(completed.stderr, "")
        self.assertEqual(json.loads(completed.stdout)["reason"],
                         "TEMPDB_ARGUMENT_INVALID")

    def _invoke_invalid_option(self, *args):
        # 参数校验前会扫描 Java 测试树。仅缩小负例的扫描范围，正常 --list 仍走真实仓库。
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp) / "knowledge/src/test/java"
            _write_java(root, "fixture", "SampleTest",
                        '@org.junit.jupiter.api.Tag("tempdb")',
                        "@org.junit.jupiter.api.Test void sample() {}")
            self.assertEqual(runner.discover_tempdb_classes(root), ["fixture.SampleTest"])
            return self._invoke("--repo-root", tmp, *args)

    def test_invalid_ready_timeout_is_sanitized(self):
        for value in ("0", "-1", "abc", "1.5"):
            with self.subTest(value=value):
                completed = self._invoke_invalid_option(
                    "--dry-run", "--ready-timeout-seconds", value)
                self.assertEqual(completed.returncode, 1)
                self.assertEqual(completed.stderr, "")
                self.assertEqual(json.loads(completed.stdout)["reason"],
                                 "TEMPDB_THRESHOLD_INVALID")

    def test_list_still_validates_ready_timeout(self):
        completed = self._invoke_invalid_option("--list", "--ready-timeout-seconds", "0")
        self.assertEqual(completed.returncode, 1)
        self.assertEqual(completed.stderr, "")
        self.assertEqual(json.loads(completed.stdout),
                         {"passed": False, "reason": "TEMPDB_THRESHOLD_INVALID"})

    def test_path_like_image_is_sanitized_and_not_echoed(self):
        for value in ("/tmp/secret/path", "../escape", "bad image"):
            with self.subTest(value=value):
                completed = self._invoke_invalid_option("--list", "--image", value)
                self.assertEqual(completed.returncode, 1)
                self.assertEqual(completed.stderr, "")
                self.assertEqual(
                    json.loads(completed.stdout),
                    {"passed": False, "reason": "TEMPDB_ARGUMENT_INVALID"})
                self.assertNotIn(value, completed.stdout)
                self.assertNotIn(value, completed.stderr)

    def test_valid_image_list_succeeds(self):
        completed = self._invoke("--list", "--image", "pgvector/pgvector:pg16")
        self.assertEqual(completed.returncode, 0, completed.stdout)
        self.assertEqual(completed.stderr, "")
        self.assertTrue(json.loads(completed.stdout)["passed"])

    def test_unwritable_summary_is_sanitized(self):
        with tempfile.TemporaryDirectory() as tmp:
            blocker = Path(tmp) / "blocker"
            blocker.write_text("x", encoding="utf-8")
            completed = self._invoke(
                "--list", "--summary", str(blocker / "summary.json"))
        self.assertEqual(completed.returncode, 1)
        self.assertEqual(completed.stderr, "")
        self.assertEqual(json.loads(completed.stdout),
                         {"passed": False, "reason": "TEMPDB_SUMMARY_WRITE_FAILED"})
        self.assertNotIn(tmp, completed.stdout)

    @unittest.skipUnless(os.name == "posix", "POSIX process groups required")
    def test_process_group_signals_during_create_and_rm_preserve_cleanup(self):
        helper_code = (
            "import os, pathlib, sys, time\n"
            "args = sys.argv[1:]\n"
            "cmd = args[0] if args else ''\n"
            "log = pathlib.Path(os.environ['FAKE_DOCKER_LOG'])\n"
            "def wait_for(flag):\n"
            "    deadline = time.monotonic() + 5.0\n"
            "    target = pathlib.Path(flag)\n"
            "    while time.monotonic() < deadline:\n"
            "        if target.exists():\n"
            "            return True\n"
            "        time.sleep(0.01)\n"
            "    return False\n"
            "if cmd == 'info' or args[:2] == ['image', 'inspect']:\n"
            "    sys.exit(0)\n"
            "if cmd == 'create':\n"
            "    with log.open('a', encoding='utf-8') as f:\n"
            "        f.write(f'create:{os.getpgrp()}\\n')\n"
            "        f.flush()\n"
            "    pathlib.Path(os.environ['FAKE_CREATE_READY']).write_text('1', encoding='utf-8')\n"
            "    if not wait_for(os.environ['FAKE_CREATE_RELEASE']):\n"
            "        sys.exit(2)\n"
            "    sys.stdout.write(('0' * 63 + '1') + '\\n')\n"
            "    sys.stdout.flush()\n"
            "    sys.exit(0)\n"
            "if cmd == 'rm' and len(args) >= 3 and args[1] == '-f':\n"
            "    with log.open('a', encoding='utf-8') as f:\n"
            "        f.write(f'rm:{os.getpgrp()}:{args[2]}\\n')\n"
            "        f.flush()\n"
            "    pathlib.Path(os.environ['FAKE_RM_READY']).write_text('1', encoding='utf-8')\n"
            "    if not wait_for(os.environ['FAKE_RM_RELEASE']):\n"
            "        sys.exit(3)\n"
            "    sys.exit(0)\n"
            "with log.open('a', encoding='utf-8') as f:\n"
            "    f.write(f'unexpected:{\" \".join(args)}\\n')\n"
            "    f.flush()\n"
            "sys.exit(99)\n"
        )
        for sig in (signal.SIGINT, signal.SIGTERM):
            with self.subTest(sig=sig.name), tempfile.TemporaryDirectory() as tmp:
                tmp_path = Path(tmp)
                fixture_repo = tmp_path / "repo"
                test_root = fixture_repo / "knowledge/src/test/java"
                _write_java(
                    test_root, "com.zhku.knowledge", "FirstFixtureTempDbTest",
                    "@Tag(TestLayers.TEMPDB)", "@Test void works() {}")
                _write_java(
                    test_root, "com.zhku.knowledge", "SecondFixtureTempDbTest",
                    "@Tag(TestLayers.TEMPDB)", "@Test void works() {}")
                bin_dir = tmp_path / "bin"
                bin_dir.mkdir()
                helper = tmp_path / "fake_docker.py"
                helper.write_text(helper_code, encoding="utf-8")
                shim = bin_dir / "docker"
                shim.write_text(
                    f"#!/bin/sh\nexec {shlex.quote(sys.executable)} "
                    f"{shlex.quote(str(helper))} \"$@\"\n",
                    encoding="utf-8")
                shim.chmod(0o755)
                log_file = tmp_path / "docker.log"
                create_ready = tmp_path / "create.ready"
                create_release = tmp_path / "create.release"
                rm_ready = tmp_path / "rm.ready"
                rm_release = tmp_path / "rm.release"
                summary_path = tmp_path / "summary.json"
                env = dict(os.environ)
                env["PYTHONDONTWRITEBYTECODE"] = "1"
                env["PATH"] = f"{bin_dir}:{env.get('PATH', '')}"
                env["FAKE_DOCKER_LOG"] = str(log_file)
                env["FAKE_CREATE_READY"] = str(create_ready)
                env["FAKE_CREATE_RELEASE"] = str(create_release)
                env["FAKE_RM_READY"] = str(rm_ready)
                env["FAKE_RM_RELEASE"] = str(rm_release)
                proc = subprocess.Popen(
                    [
                        sys.executable, str(SCRIPT),
                        "--repo-root", str(fixture_repo),
                        "--classes", "FirstFixtureTempDbTest,SecondFixtureTempDbTest",
                        "--skip-compile", "--summary", str(summary_path),
                    ],
                    cwd=str(fixture_repo), env=env,
                    stdout=subprocess.PIPE, stderr=subprocess.PIPE,
                    text=True, start_new_session=True,
                )
                try:
                    deadline = time.monotonic() + 10.0
                    while time.monotonic() < deadline and not create_ready.exists():
                        if proc.poll() is not None:
                            break
                        time.sleep(0.01)
                    self.assertTrue(create_ready.exists(), "docker create did not start")
                    os.killpg(proc.pid, sig)
                    time.sleep(0.1)
                    create_release.write_text("1", encoding="utf-8")

                    deadline = time.monotonic() + 10.0
                    while time.monotonic() < deadline and not rm_ready.exists():
                        if proc.poll() is not None:
                            break
                        time.sleep(0.01)
                    self.assertTrue(rm_ready.exists(), "docker rm did not start")
                    os.killpg(proc.pid, sig)
                    time.sleep(0.1)
                    rm_release.write_text("1", encoding="utf-8")

                    stdout, stderr = proc.communicate(timeout=15)
                finally:
                    for gate in (create_release, rm_release):
                        if not gate.exists():
                            gate.write_text("1", encoding="utf-8")
                    if proc.poll() is None:
                        os.killpg(proc.pid, signal.SIGKILL)
                        proc.wait(timeout=5)

                self.assertEqual(proc.returncode, 1, stderr or stdout)
                self.assertEqual(stderr, "")
                payload = json.loads(stdout)
                self.assertEqual(
                    json.loads(summary_path.read_text(encoding="utf-8")), payload)
                self.assertFalse(payload["passed"])
                self.assertEqual(payload["reason"], "TEMPDB_ABORTED")
                self.assertTrue(payload["cleanupConfirmed"])
                self.assertEqual(payload["totalClasses"], 2)
                self.assertEqual(len(payload["results"]), 1)
                self.assertEqual(
                    payload["results"][0]["className"],
                    "com.zhku.knowledge.FirstFixtureTempDbTest")
                self.assertEqual(payload["results"][0]["reason"], "TEMPDB_ABORTED")
                self.assertTrue(payload["results"][0]["cleanupConfirmed"])

                lines = log_file.read_text(encoding="utf-8").splitlines()
                create_lines = [line for line in lines if line.startswith("create:")]
                rm_lines = [line for line in lines if line.startswith("rm:")]
                unexpected = [line for line in lines if line.startswith("unexpected:")]
                self.assertEqual(unexpected, [])
                self.assertEqual(len(create_lines), 1)
                self.assertEqual(len(rm_lines), 1)
                self.assertNotEqual(int(create_lines[0].split(":")[1]), proc.pid)
                self.assertEqual(rm_lines[0].split(":")[2], "0" * 63 + "1")
                self.assertNotEqual(int(rm_lines[0].split(":")[1]), proc.pid)


if __name__ == "__main__":
    unittest.main()
