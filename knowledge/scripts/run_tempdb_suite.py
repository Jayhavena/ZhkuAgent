"""按类隔离运行 knowledge 的 tempdb 测试层：每类独立临时 PG16 容器，结论只输出脱敏 JSON。

与 `mvn -Ptest-tempdb` 相比，这里刻意按类逐个启动容器。原因是同一 Maven 进程可以在多个
测试类之间复用 DataSource、缓存与身份库连接，泄漏的状态会让“单独可过”的用例在套件里假绿
或互相污染。按类重启容器把隔离边界放在容器生命周期上，代价是启动次数多，但结果可归因。

安全约束（任一不满足都必须让本脚本失败，而不是降级继续）：
- 口令只用 `secrets.token_hex(24)` 生成，且只通过子进程环境变量传入；绝不进入 argv、日志、
  Surefire 报告或摘要 JSON，避免进程列表/构建日志泄露。
- 容器名、标签、tmpfs 数据目录都唯一或一次性，禁止挂载旧卷；清理只针对 `docker create`
  实际返回的 64 位 ID，绝不按猜测名称删除，防止误删共享演示库或他人容器。
- Docker/Maven 原始输出可能包含口令、主机路径或数据库内容，因此只捕获不转发；对外只给
  固定错误码。
"""
import argparse
import contextlib
import itertools
import json
import os
import re
import secrets
import signal
import subprocess
import time
import xml.etree.ElementTree as ET
from pathlib import Path

DEFAULT_IMAGE = "pgvector/pgvector:0.8.6-pg16-bookworm"
PRIMARY_DB_NAME = "zhkuagent_rulecheck_e2e"
ARCHIVE_DB_NAME = "zhkuagent_run_archive_e2e"
ALLOWED_PRIMARY_DB_NAMES = frozenset({PRIMARY_DB_NAME, ARCHIVE_DB_NAME})
IDENTITY_DB_NAME = "zhkuagent_rulecheck_identity"
DB_USER = "zhkuagent"
# 该端口属于共享演示库；临时容器即使随机分配也必须避开，防止把验收流量打到演示数据上。
FORBIDDEN_PORT = 54329
EXCLUDED_TAGS = frozenset({"online", "external-asset", "manual-host", "windows-only"})
DUAL_POSTGRES_CLASSES = frozenset({"com.zhku.knowledge.retrieval.RuleCheckDualPostgresRememberMeRestartTest"})
# 归档/会话集成测试只允许专用归档库 zhkuagent_run_archive_e2e；其余 tempdb 类沿用查证验收库。
ARCHIVE_DB_CLASSES = frozenset({
    "com.zhku.knowledge.campusagent.CampusCreditAgentSubmissionTest",
    "com.zhku.knowledge.campusagent.archive.CampusAgentResultVisibilityJdbcTest",
    "com.zhku.knowledge.campusagent.archive.CampusRunArchiveBudgetTest",
    "com.zhku.knowledge.campusagent.archive.CampusRunArchiveOwnerIntegrationTest",
    "com.zhku.knowledge.campusagent.archive.CampusRunArchiveProcessRestartTest",
    "com.zhku.knowledge.campusagent.archive.CampusRunArchiveSchemaIntegrationTest",
    "com.zhku.knowledge.campusagent.archive.CampusRunArchiveStoreIntegrationTest",
    "com.zhku.knowledge.campusagent.archive.CampusRunHistoryVisibilityIntegrationTest",
    "com.zhku.knowledge.campusagent.archive.CampusRunOwnershipIntegrationTest",
    "com.zhku.knowledge.campusagent.submission.CampusRunSubmissionSchemaIntegrationTest",
    "com.zhku.knowledge.campusagent.submission.CampusRunSubmissionStoreIntegrationTest",
    "com.zhku.knowledge.campusagent.submission.CampusSubmissionReadBudgetTest",
    "com.zhku.knowledge.controlled.ControlledCampusHttpAcceptanceTest",
    "com.zhku.knowledge.controlled.ControlledCampusIdentityProcessTest",
    "com.zhku.knowledge.controlled.ControlledCampusSubmissionHttpTest",
    "com.zhku.knowledge.controlled.ControlledConversationFacadeTest",
    "com.zhku.knowledge.controlled.ControlledManualDemoTest",
    "com.zhku.knowledge.controlled.ConversationHttpRestartTest",
    "com.zhku.knowledge.controlled.LegacyPreviewSecurityCompatibilityTest",
    "com.zhku.knowledge.controlled.SubmissionHttpRestartTest",
    "com.zhku.knowledge.controlled.SubmissionResponseLossHttpTest",
    "com.zhku.knowledge.controlled.demo.ControlledWebDemoSetupTest",
    "com.zhku.knowledge.conversation.OwnedConversationSessionSchemaTest",
    "com.zhku.knowledge.conversation.OwnedJdbcConversationStoreContractTest",
    "com.zhku.knowledge.security.PreviewIdentityRepositoryIntegrationTest",
    "com.zhku.knowledge.security.PreviewIdentitySchemaIntegrationTest",
    "com.zhku.knowledge.web.CampusRunArchiveConfigurationIntegrationTest",
})


def primary_db_for_class(fqcn):
    """为 tempdb 测试类分配专用库名；严禁回退或路由至共享演示库。"""
    return ARCHIVE_DB_NAME if fqcn in ARCHIVE_DB_CLASSES else PRIMARY_DB_NAME
CORE_PRESET_CLASSES = (
    "com.zhku.knowledge.KnowledgeSchemaTest",
    "com.zhku.knowledge.RetrievalSchemaTest",
    "com.zhku.knowledge.ruleagent.RuleAgentTaskReliabilityTempDbTest",
    "com.zhku.knowledge.retrieval.structured.RuleHybridRetrievalTempDbTest",
)

TAG_CONSTANTS = {
    "TEMPDB": "tempdb",
    "ONLINE": "online",
    "EXTERNAL_ASSET": "external-asset",
    "MANUAL_HOST": "manual-host",
    "WINDOWS_ONLY": "windows-only",
}
TEST_ANNOTATIONS = ("Test", "ParameterizedTest", "RepeatedTest", "TestFactory")
# 允许全限定写法（`@org.junit.jupiter.api.Test`），但必须停在简单名，避免把
# `@TestFactory` 之类的前缀误判成 `@Test`。
_TEST_ANNOTATION = re.compile(
    r"@(?:[\w$]+\.)*(?:" + "|".join(TEST_ANNOTATIONS) + r")(?![\w$])")
_MODIFIERS = frozenset({
    "public", "protected", "private", "abstract", "final", "static", "sealed",
    "non-sealed", "strictfp", "default", "synchronized", "native", "transient", "volatile",
})
# 子进程环境里必须剔除的变量：供应商密钥、演示库口令、JVM/Maven 注入项，以及可能绕过
# 本次随机容器、指向既有身份库或让测试自行清理的开关。
_SCRUBBED_ENV = (
    "DASHSCOPE_API_KEY", "POSTGRES_PASSWORD", "JAVA_TOOL_OPTIONS", "JDK_JAVA_OPTIONS",
    "_JAVA_OPTIONS", "MAVEN_OPTS", "MAVEN_ARGS", "SPRING_APPLICATION_JSON",
    "ZHKU_TEST_IDENTITY_DB_URL", "ZHKU_RULECHECK_IDENTITY_DB_USER",
    "ZHKU_RULECHECK_IDENTITY_DB_PASSWORD", "ZHKU_TEST_DUAL_POSTGRES_DISPOSABLE",
)
_HEX64 = re.compile(r"[a-f0-9]{64}")
_PORT_MAPPING = re.compile(r"^127\.0\.0\.1:([0-9]{4,5})$")
# 严格 OCI 镜像引用：拒绝路径穿越、空段、含空格或大小写非法的值，避免把任意路径
# 当作镜像名传给 docker（既可能是误操作，也可能被当成主机路径回显到错误输出）。
# 路径段内允许 OCI 规范的 `.`、`_`、`__` 与连续 `-` 作分隔符，但每个段仍须以字母
# 数字开头结尾，因此 `..`、`___`、`-` 打头等非法写法不会被放过。
_PATH_COMPONENT = r"[a-z0-9]+(?:(?:\.|_|__|-+)[a-z0-9]+)*"
_IMAGE_REFERENCE = re.compile(
    r"^(?:(?:localhost|[a-zA-Z0-9](?:[a-zA-Z0-9-]*[a-zA-Z0-9])?"
    r"(?:\.[a-zA-Z0-9](?:[a-zA-Z0-9-]*[a-zA-Z0-9])?)*)"
    r"(?::[0-9]{1,5})?/)?"
    rf"{_PATH_COMPONENT}"
    rf"(?:/{_PATH_COMPONENT})*"
    r"(?::[A-Za-z0-9_][A-Za-z0-9._-]{0,127})?"
    r"(?:@sha256:[a-f0-9]{64})?$")
# Docker 的 distribution/reference 把仓库名总长度上限固定为 255；超过即被 daemon 拒绝，
# 这里提前拦截以保证错误码稳定（而不是等到 create 才变成容器创建失败）。
_NAME_TOTAL_LENGTH_MAX = 255
# 同一进程内每个类都拿新的序号：即使上一个类清理失败留下同名容器，本类也不会撞名。
_CONTAINER_SEQUENCE = itertools.count(1)
_FIXED_REASONS = frozenset({
    "TEMPDB_ARGUMENT_INVALID", "TEMPDB_CLASS_INVALID", "TEMPDB_THRESHOLD_INVALID",
    "TEMPDB_DISCOVERY_FAILED", "TEMPDB_DOCKER_UNAVAILABLE", "TEMPDB_IMAGE_MISSING",
    "TEMPDB_COMPILE_FAILED", "TEMPDB_CONTAINER_CREATE_FAILED",
    "TEMPDB_CONTAINER_START_FAILED", "TEMPDB_PORT_INVALID", "TEMPDB_READY_TIMEOUT",
    "TEMPDB_TEST_FAILED", "TEMPDB_SUITE_FAILED", "TEMPDB_CLEANUP_UNCONFIRMED",
    "TEMPDB_SUMMARY_WRITE_FAILED", "TEMPDB_ABORTED",
})


class _SanitizedArgumentParser(argparse.ArgumentParser):
    """把 argparse 的 usage 与原始参数回显收敛成固定错误码，避免敏感入参进 stderr。"""

    def error(self, message):
        # 不调用父类：它会先打印 usage 和 argv 再 exit(2)，等于把口令/路径写进日志。
        raise ValueError("TEMPDB_ARGUMENT_INVALID")


def _mask_source(source):
    """返回等长的 (clean, code)：clean 去掉注释但保留字符串，code 再把字符串内容抹空。

    先剥离注释再匹配注解，是为了让被注释掉的 `@Tag(TestLayers.TEMPDB)` 不参与发现。
    同时必须识别字符串/字符/文本块：`"/*"` 或 `"//"` 不能当作注释起点，否则后续标签
    解析会与真实代码错位。code 用于括号/花括号配对，避免字符串里的括号污染结构判断。
    """
    clean = list(source)
    code = list(source)
    length = len(source)

    def blank(start, end):
        for index in range(start, end):
            clean[index] = " "
            code[index] = " "

    index = 0
    while index < length:
        char = source[index]
        if char == "/" and source.startswith("//", index):
            end = source.find("\n", index)
            end = length if end < 0 else end
            blank(index, end)
            index = end
            continue
        if char == "/" and source.startswith("/*", index):
            end = source.find("*/", index + 2)
            end = length if end < 0 else end + 2
            blank(index, end)
            index = end
            continue
        if source.startswith('"""', index):
            # 文本块可跨行并包含引号/注释符，必须整段跳过，直到未转义的结束三引号。
            end = index + 3
            while end < length:
                if source[end] == "\\":
                    end += 2
                    continue
                if source.startswith('"""', end):
                    end += 3
                    break
                end += 1
            for offset in range(index, min(end, length)):
                code[offset] = " "
            index = end
            continue
        if char in ('"', "'"):
            quote = char
            end = index + 1
            while end < length:
                if source[end] == "\\":
                    end += 2
                    continue
                if source[end] == quote:
                    end += 1
                    break
                end += 1
            for offset in range(index, min(end, length)):
                code[offset] = " "
            index = end
            continue
        index += 1
    return "".join(clean), "".join(code)


def _match_open(code, close_index, open_char, close_char):
    """从右括号/右花括号反向找配对起点；code 已抹掉字符串，括号计数可信。"""
    depth = 0
    for index in range(close_index, -1, -1):
        if code[index] == close_char:
            depth += 1
        elif code[index] == open_char:
            depth -= 1
            if depth == 0:
                return index
    return None


def _match_close(code, open_index, open_char, close_char):
    depth = 0
    for index in range(open_index, len(code)):
        if code[index] == open_char:
            depth += 1
        elif code[index] == close_char:
            depth -= 1
            if depth == 0:
                return index
    return None


def _tags_from_arguments(arguments):
    """同时接受 `@Tag("tempdb")`、`@Tag(TestLayers.TEMPDB)` 与 `@Tags({...})`。"""
    tags = set()
    for match in re.finditer(r'"([^"\\]*)"', arguments):
        tags.add(match.group(1))
    for match in re.finditer(r"TestLayers\.([A-Z_]+)", arguments):
        tag = TAG_CONSTANTS.get(match.group(1))
        if tag:
            tags.add(tag)
    return tags


def _annotation_chain_tags(clean, code, position):
    """解析紧邻某个声明/注解的连续注解块。

    返回 `(起点, 终点, 标签集合, 注解简单名集合, 修饰符集合)`。向前回溯是为了把
    `@Tag`、`@Test`、`@Nested`、`@Disabled` 等同一方法/类的多个注解与 `public`/
    `abstract`/`static` 等修饰符合并；遇到方法体结束 `}` 或成员分隔 `;` 即停止，
    不会把上一个成员的标签混进来。两种注解写法都要支持：带参数（`@Tag(...)`）和
    无参数标记（`@Disabled`），且都允许全限定名。
    """
    start = position
    while True:
        cursor = start
        while cursor > 0 and code[cursor - 1].isspace():
            cursor -= 1
        if cursor <= 0:
            break
        if code[cursor - 1] == ")":
            opening = _match_open(code, cursor - 1, "(", ")")
            if opening is None:
                break
            name_end = opening
            while name_end > 0 and code[name_end - 1].isspace():
                name_end -= 1
            name = re.search(
                r"@(?:[\w$]+\.)*[A-Za-z_$][\w$]*\s*$", code[:name_end])
            if not name:
                break
            start = name.start()
            continue
        # 无参数标记注解：从右端反向吃掉完整的（可能全限定的）注解名。
        marker = re.search(
            r"@(?:[\w$]+\.)*[A-Za-z_$][\w$]*\s*$", code[:cursor])
        if marker:
            start = marker.start()
            continue
        token = re.search(r"([A-Za-z_$][\w$-]*)\s*$", code[:cursor])
        if token and token.group(1) in _MODIFIERS:
            start = token.start()
            continue
        break

    tags = set()
    annotations = set()
    modifiers = set()
    cursor = start
    while cursor < len(code):
        while cursor < len(code) and code[cursor].isspace():
            cursor += 1
        if cursor < len(code) and code[cursor] == "@":
            name = re.match(
                r"@((?:[\w$]+\.)*[A-Za-z_$][\w$]*)", code[cursor:])
            if not name:
                break
            simple = name.group(1).rsplit(".", 1)[-1]
            annotations.add(simple)
            cursor += name.end()
            while cursor < len(code) and code[cursor].isspace():
                cursor += 1
            if cursor < len(code) and code[cursor] == "(":
                closing = _match_close(code, cursor, "(", ")")
                if closing is None:
                    break
                if simple in ("Tag", "Tags"):
                    tags |= _tags_from_arguments(clean[cursor + 1:closing])
                cursor = closing + 1
            continue
        token = re.match(r"[A-Za-z_$][\w$-]*", code[cursor:])
        if token and token.group(0) in _MODIFIERS:
            modifiers.add(token.group(0))
            cursor += token.end()
            continue
        break
    return start, cursor, tags, annotations, modifiers


def _brace_depths(code):
    """记录每个字符所在的花括号深度；字符串已被抹空，计数可信。"""
    depth = 0
    depths = []
    for char in code:
        depths.append(depth)
        if char == "{":
            depth += 1
        elif char == "}":
            depth = max(0, depth - 1)
    return depths


def _class_declarations(code):
    """列出所有类/接口/枚举/记录声明及其花括号范围，供识别顶层类与 @Nested 外层标签。"""
    declarations = []
    depths = _brace_depths(code)
    for match in re.finditer(r"\b(class|interface|enum|record)\s+([A-Za-z_$][\w$]*)", code):
        opening = code.find("{", match.end())
        if opening < 0:
            continue
        closing = _match_close(code, opening, "{", "}")
        if closing is None:
            continue
        declarations.append({
            "kind": match.group(1),
            "name": match.group(2),
            "position": match.start(),
            "depth": depths[match.start()],
            "body_start": opening,
            "body_end": closing,
        })
    return declarations


def _discover_file(path):
    """返回该文件中每个顶层类的结果列表：(fqcn, 是否纳入, 类标签, 有效测试标签)。

    一个 `.java` 文件允许有多个顶层类（最多一个 public），必须各自独立评估；
    不能只取第一个或把后面的测试归到第一个类上，否则 `-Dtest` 会跑错类。
    """
    try:
        source = path.read_text(encoding="utf-8")
    except (OSError, UnicodeDecodeError):
        raise ValueError("TEMPDB_DISCOVERY_FAILED") from None
    clean, code = _mask_source(source)
    package = re.search(r"\bpackage\s+([\w.]+)\s*;", code)
    package_name = package.group(1) if package else ""
    declarations = _class_declarations(code)
    depths = _brace_depths(code)
    # 每个声明的注解/修饰符只解析一次，避免多顶层类与嵌套类重复回溯。
    chains = {
        declaration["position"]: _annotation_chain_tags(
            clean, code, declaration["position"])
        for declaration in declarations
    }

    results = []
    for top in declarations:
        if top["kind"] != "class" or top["depth"] != 0:
            continue
        _top_start, _top_end, class_tags, _top_annotations, top_modifiers = (
            chains[top["position"]])
        # 抽象基类本身不承载可直接执行的用例；接口、枚举、记录同样跳过。
        if "abstract" in top_modifiers:
            continue
        fqcn = f"{package_name}.{top['name']}" if package_name else top["name"]
        if EXCLUDED_TAGS & class_tags:
            results.append((fqcn, False, class_tags, []))
            continue

        junit_tests = []
        included_tests = []
        for match in _TEST_ANNOTATION.finditer(
                code, top["body_start"], top["body_end"]):
            position = match.start()
            # 必须恰好位于直接外层类/方法体内；匿名类或方法体里的局部类深度更深，
            # 不会被误当成 JUnit 测试（JUnit 只发现类成员方法）。
            enclosing = [
                declaration for declaration in declarations
                if declaration is not top
                and top["body_start"] < declaration["position"]
                and declaration["body_start"] < position < declaration["body_end"]
            ]
            enclosing.sort(key=lambda declaration: declaration["depth"])

            # 沿声明链逐层校验深度必须连续：每一层都必须是上一层的直接成员。方法体
            # 里声明的局部类会让深度跳级（如 1 -> 2），这类类即使带 @Nested 也不能
            # 让其中的 @Test 变成外层类的用例；最后的 depths 校验再保证 @Test 方法
            # 本身也是最近一层类的直接成员，而不是藏在局部类或初始化块里。
            expected_depth = top["depth"] + 1
            nested_tags = set()
            nested_ok = True
            for declaration in enclosing:
                _start, _end, tags, annotations, modifiers = chains[
                    declaration["position"]]
                if (declaration["depth"] != expected_depth
                        or declaration["kind"] != "class"
                        or "abstract" in modifiers or "static" in modifiers
                        or "Nested" not in annotations):
                    nested_ok = False
                    break
                nested_tags |= tags
                expected_depth = declaration["depth"] + 1
            if not nested_ok or depths[position] != expected_depth:
                continue

            method_tags = set(_annotation_chain_tags(clean, code, position)[2])
            merged = class_tags | nested_tags | method_tags
            junit_tests.append(merged)
            if not (EXCLUDED_TAGS & merged):
                included_tests.append(merged)

        included = False
        # 镜像 test-tempdb profile：类级 tempdb 是主入口。纯继承抽象父类用例的
        # 子类自身没有任何测试，仍应纳入；但若自有测试全被 online 等标签排除，
        # Maven 实际不会执行任何用例，不能把空跑当成纳入。
        if "tempdb" in class_tags:
            if included_tests or not junit_tests:
                included = True
        if not included:
            included = any(
                "tempdb" in tags and not (EXCLUDED_TAGS & tags)
                for tags in junit_tests)
        results.append((fqcn, included, class_tags, junit_tests))
    return results


def discover_tempdb_classes(test_root):
    """递归发现纯 tempdb 类；返回排序后的 FQCN，供 --list/--dry-run 与执行共用。"""
    root = Path(test_root)
    if not root.is_dir():
        raise ValueError("TEMPDB_DISCOVERY_FAILED")
    discovered = set()
    for path in sorted(root.rglob("*.java")):
        for fqcn, included, _class_tags, _methods in _discover_file(path):
            if included:
                discovered.add(fqcn)
    return sorted(discovered)


def _resolve_classes(discovered, raw):
    """把 --classes 的简单名/FQCN 解析成唯一 FQCN；歧义、未知和非纯 tempdb 都拒绝。"""
    if raw is None:
        return []
    items = [item.strip() for item in raw.split(",")]
    if not items or any(not item for item in items):
        raise ValueError("TEMPDB_CLASS_INVALID")
    known = set(discovered)
    selected = []
    for item in items:
        if "." in item:
            matches = [item] if item in known else []
        else:
            matches = [fqcn for fqcn in discovered if fqcn.rsplit(".", 1)[-1] == item]
        if len(matches) != 1:
            raise ValueError("TEMPDB_CLASS_INVALID")
        if matches[0] not in selected:
            selected.append(matches[0])
    return selected


def _parse_ready_timeout(raw):
    """阈值按字符串收下再自行转换，保证非法值走固定码而不是 argparse 的 stderr 退出。"""
    try:
        value = int(raw)
    except (TypeError, ValueError):
        raise ValueError("TEMPDB_THRESHOLD_INVALID") from None
    if value < 1:
        raise ValueError("TEMPDB_THRESHOLD_INVALID")
    return value


def _validate_image(image):
    """只接受严格 OCI 引用；拒绝路径/通配/空白，错误里不回显原始字符串。

    OCI 语法之外还要补 Docker daemon 的两条硬约束：仓库名总长不得超过 255、
    注册表端口必须落在 1..65535。否则合法正则但超限的值会拖到 `docker create`
    才失败，错误码从参数错误漂移成容器创建失败，掩盖真实原因。
    """
    if not isinstance(image, str):
        raise ValueError("TEMPDB_ARGUMENT_INVALID")
    if (not image or not image.strip() or image != image.strip()
            or image.startswith(("/", ".", "-", "\\", ".."))
            or "//" in image
            or not _IMAGE_REFERENCE.fullmatch(image)):
        raise ValueError("TEMPDB_ARGUMENT_INVALID")
    # 先摘掉 digest，再摘 tag：tag 的冒号只可能出现在最后一个 `/` 之后（注册表的
    # `:port` 永远在 `/` 之前），因此该切分对两种写法都成立。
    name = image.split("@", 1)[0]
    slash = name.rfind("/")
    tag_colon = name.find(":", slash + 1)
    if tag_colon >= 0:
        name = name[:tag_colon]
    if len(name) > _NAME_TOTAL_LENGTH_MAX:
        raise ValueError("TEMPDB_ARGUMENT_INVALID")
    head, separator, _rest = name.partition("/")
    # 与 Docker 一致：只有含 `.`/`:` 或等于 localhost 的首段才是注册表主机。
    if separator and (head == "localhost" or "." in head or ":" in head):
        _host, port_separator, port = head.rpartition(":")
        if port_separator and not 1 <= int(port) <= 65535:
            raise ValueError("TEMPDB_ARGUMENT_INVALID")
    return image


def _scrubbed_environment():
    environment = dict(os.environ)
    for name in _SCRUBBED_ENV:
        environment.pop(name, None)
    return environment


def _run(argv, cwd=None, env=None, timeout=None, isolate_signals=False):
    """统一捕获子进程输出；启动失败/超时返回 None，调用方再映射成固定原因码。

    `isolate_signals=True` 用于 `docker create` 与 `docker rm -f`：把子进程放入独立会话/进程组，
    避免终端 Ctrl-C 或向父进程组群发的 SIGINT/SIGTERM 提前打断 CLI，导致容器已建却拿不到 ID
    或回收命令被中途杀掉。
    """
    kwargs = {}
    if isolate_signals:
        if os.name == "posix":
            kwargs["start_new_session"] = True
        elif hasattr(subprocess, "CREATE_NEW_PROCESS_GROUP"):
            kwargs["creationflags"] = subprocess.CREATE_NEW_PROCESS_GROUP
    try:
        return subprocess.run(
            argv, cwd=str(cwd) if cwd is not None else None, env=env,
            capture_output=True, text=True, timeout=timeout, **kwargs)
    except (OSError, subprocess.SubprocessError):
        return None


def _verify_report(report_path, fqcn):
    """严格校验 Surefire XML；汇总计数与 testcase 子节点必须互相印证，避免假绿。"""
    try:
        suite = ET.parse(report_path).getroot()
    except (ET.ParseError, LookupError, ValueError, OSError):
        raise ValueError("TEMPDB_TEST_FAILED") from None
    if suite.tag != "testsuite" or suite.attrib.get("name") != fqcn:
        raise ValueError("TEMPDB_TEST_FAILED")
    try:
        tests = int(suite.attrib["tests"])
        failures = int(suite.attrib["failures"])
        errors = int(suite.attrib["errors"])
        skipped = int(suite.attrib["skipped"])
    except (KeyError, ValueError):
        raise ValueError("TEMPDB_TEST_FAILED") from None
    cases = suite.findall("testcase")
    if (tests <= 0 or failures != 0 or errors != 0 or skipped != 0
            or len(cases) != tests
            or any(case.find(tag) is not None
                   for case in cases for tag in ("failure", "error", "skipped"))):
        raise ValueError("TEMPDB_TEST_FAILED")
    return tests


@contextlib.contextmanager
def _guarded_signals():
    """用单次连续信号守卫覆盖运行与清理全流程，消除段间恢复默认 SIGTERM 的微窗口。

    运行阶段（phase == "run"）收到 SIGINT/SIGTERM 抛 KeyboardInterrupt 进入 finally；
    首次信号就已把 phase 原子切到 cleanup，因此即便第二次信号落在“刚进 finally”的窗口，
    也只置位不抛异常。在 `creating` 阶段（`docker create` 调用及有效 ID 入队期间）收到信号
    同样仅置位 `aborted`，待有效容器 ID 入队后在退出创建保护段时再抛 KeyboardInterrupt，
    避免刚建好的容器遗漏在清理队列外。待全部 `docker rm -f` 执行完毕再统一恢复原处理器。
    """
    previous = {}
    state = {"phase": "run", "aborted": False}

    def handler(_signum, _frame):
        state["aborted"] = True
        if state["phase"] == "run":
            # 原子切换到 cleanup：即便信号在即将进入 finally 前一微秒到达，第二次信号也绝不再抛异常。
            state["phase"] = "cleanup"
            raise KeyboardInterrupt

    for number in (signal.SIGINT, signal.SIGTERM):
        try:
            previous[number] = signal.signal(number, handler)
        except (ValueError, OSError):
            # 非主线程或受限环境无法安装处理器；此时依赖调用方超时终止，仍继续清理。
            pass
    try:
        yield state
    finally:
        for number, old in previous.items():
            try:
                signal.signal(number, old)
            except (ValueError, OSError):
                pass


def run_single_class(fqcn, repo_root, image, ready_timeout_seconds,
                     dual_postgres=None, run_id=None, abort_state=None):
    """运行单个类并返回脱敏结果；无论成功失败都保证已创建容器被尝试删除。

    `abort_state` 由套件层传入：清理无法确证时结果原因会被 `TEMPDB_CLEANUP_UNCONFIRMED`
    覆盖，若不单独回传中断事实，上层就会把“用户中断”误判成“普通失败”而继续跑下一类。
    """
    repo_root = Path(repo_root)
    if dual_postgres is None:
        dual_postgres = fqcn in DUAL_POSTGRES_CLASSES
    run_id = run_id or secrets.token_hex(8)
    sequence = next(_CONTAINER_SEQUENCE)
    primary_db = primary_db_for_class(fqcn)
    if primary_db not in ALLOWED_PRIMARY_DB_NAMES:
        raise ValueError("TEMPDB_CLASS_INVALID")
    databases = [primary_db]
    if dual_postgres:
        databases.append(IDENTITY_DB_NAME)

    attempted_creates = 0
    created_ids = []
    used_ports = []
    passwords = []
    cleanup_ok = True
    reason = None
    tests = 0
    started = time.monotonic()
    report_path = repo_root / "knowledge/target/surefire-reports" / f"TEST-{fqcn}.xml"

    # 单个连续守卫包裹运行与清理全程：从报告清理到 docker rm -f 结束前绝不恢复默认处理器。
    with _guarded_signals() as signal_state:
        try:
            try:
                # 旧报告必须在 Maven 启动前删掉：时间戳/内容都无法证明来自本次容器，先删最稳。
                try:
                    report_path.unlink()
                except FileNotFoundError:
                    pass
                except OSError:
                    raise ValueError("TEMPDB_TEST_FAILED") from None

                for index, database in enumerate(databases):
                    password = secrets.token_hex(24)
                    passwords.append(password)
                    name = f"zhku-tempdb-{run_id}-{sequence}-{index}"
                    # 在创建调用到 valid ID 入队期间暂缓抛 KeyboardInterrupt：避免刚建好的容器漏删。
                    signal_state["phase"] = "creating"
                    try:
                        # 先记“尝试创建”再调用 daemon：create 超时/输出丢失时同步标记，清理无法确认。
                        attempted_creates += 1
                        environment = dict(os.environ)
                        environment["POSTGRES_PASSWORD"] = password
                        created = _run([
                            "docker", "create", "--rm", "--name", name,
                            "--label", f"zhku.tempdb.run={run_id}", "--pull", "never",
                            "--publish", "127.0.0.1::5432",
                            "--tmpfs", "/var/lib/postgresql/data",
                            "--env", "POSTGRES_PASSWORD",
                            "--env", f"POSTGRES_USER={DB_USER}",
                            "--env", f"POSTGRES_DB={database}", image,
                        ], env=environment, timeout=30, isolate_signals=True)
                        container_id = created.stdout.strip() if created is not None else ""
                        if (created is None or created.returncode != 0
                                or not _HEX64.fullmatch(container_id)):
                            raise ValueError("TEMPDB_CONTAINER_CREATE_FAILED")
                        created_ids.append(container_id)
                    finally:
                        signal_state["phase"] = "run"
                        if signal_state["aborted"]:
                            signal_state["phase"] = "cleanup"
                            raise KeyboardInterrupt

                    started_proc = _run(
                        ["docker", "start", container_id], timeout=30)
                    if started_proc is None or started_proc.returncode != 0:
                        raise ValueError("TEMPDB_CONTAINER_START_FAILED")

                    mapping = _run(
                        ["docker", "port", container_id, "5432/tcp"], timeout=15)
                    lines = [line.strip() for line in (mapping.stdout if mapping else "").splitlines()
                             if line.strip()]
                    # 多行输出说明 IPv4/IPv6 或多次映射并存，无法证明唯一回环端口；非零退出码
                    # 的 stdout 也不可信，必须整体拒绝而不是取第一行。
                    match = (_PORT_MAPPING.fullmatch(lines[0])
                             if mapping is not None and mapping.returncode == 0
                             and len(lines) == 1 else None)
                    if match is None:
                        raise ValueError("TEMPDB_PORT_INVALID")
                    port = int(match.group(1))
                    if (port < 1024 or port > 65535 or port == FORBIDDEN_PORT
                            or port in used_ports):
                        raise ValueError("TEMPDB_PORT_INVALID")
                    used_ports.append(port)

                    # 每次探测都必须受剩余时间约束，否则 docker exec 卡住时整个套件会
                    # 突破 ready-timeout；_run 超时返回 None，同样按未就绪继续/超时处理。
                    deadline = time.monotonic() + ready_timeout_seconds
                    while True:
                        remaining = deadline - time.monotonic()
                        if remaining <= 0:
                            raise ValueError("TEMPDB_READY_TIMEOUT")
                        probe = _run([
                            "docker", "exec", container_id, "pg_isready",
                            "-h", "127.0.0.1", "-U", DB_USER, "-d", database,
                        ], timeout=max(0.1, min(10.0, remaining)))
                        # 必须在接受 returncode == 0 之前再查一次截止时间：docker exec 可能
                        # 在超时后才带着 0 返回，若先接受成功就会把迟到探测当成就绪。
                        if time.monotonic() > deadline:
                            raise ValueError("TEMPDB_READY_TIMEOUT")
                        if probe is not None and probe.returncode == 0:
                            break
                        remaining = deadline - time.monotonic()
                        if remaining <= 0:
                            raise ValueError("TEMPDB_READY_TIMEOUT")
                        time.sleep(min(1.0, remaining))

                # Maven 只拿本次容器的随机口令；显式剔除可能覆盖/绕过这些设置的父环境变量。
                environment = _scrubbed_environment()
                primary_port = used_ports[0]
                environment["ZHKU_DB_URL"] = (
                    f"jdbc:postgresql://127.0.0.1:{primary_port}/{primary_db}")
                environment["ZHKU_DB_USER"] = DB_USER
                environment["ZHKU_DB_PASSWORD"] = passwords[0]
                if dual_postgres:
                    environment["ZHKU_TEST_IDENTITY_DB_URL"] = (
                        f"jdbc:postgresql://127.0.0.1:{used_ports[1]}/{IDENTITY_DB_NAME}")
                    environment["ZHKU_RULECHECK_IDENTITY_DB_USER"] = DB_USER
                    environment["ZHKU_RULECHECK_IDENTITY_DB_PASSWORD"] = passwords[1]
                    environment["ZHKU_TEST_DUAL_POSTGRES_DISPOSABLE"] = "yes"

                # main() 已在循环前执行 _compile()（含 test-compile 与测试资源复制）；
                # 若逐类走 test 生命周期会反复触发全量 398 个测试文件重编译，改为 compile surefire:test 仅保障类路径并把单类耗时降到数秒。
                build = _run([
                    "mvn", "-B", "-pl", "knowledge", "-am", "-Ptest-tempdb",
                    f"-Dtest={fqcn}", "-Dsurefire.failIfNoSpecifiedTests=false",
                    "-DfailIfNoTests=false",
                    f"-Dzhku.db.url=jdbc:postgresql://127.0.0.1:{primary_port}/{primary_db}",
                    f"-Dzhku.db.user={DB_USER}", f"-Dzhku.db.username={DB_USER}",
                    "compile", "surefire:test",
                ], cwd=repo_root, env=environment)
                if build is None or build.returncode != 0:
                    raise ValueError("TEMPDB_TEST_FAILED")
                tests = _verify_report(report_path, fqcn)
            except ValueError as error:
                reason = str(error) if str(error) in _FIXED_REASONS else "TEMPDB_SUITE_FAILED"
            finally:
                signal_state["phase"] = "cleanup"
        except KeyboardInterrupt:
            signal_state["phase"] = "cleanup"
            signal_state["aborted"] = True
            reason = "TEMPDB_ABORTED"
        finally:
            # 即使信号恰好击中内层 finally 入口，外层 except KeyboardInterrupt 也会先接住
            # 并把 phase 固定成 cleanup，再进入此处执行全量容器回收，消除一切微窗口。
            # 删除对象只限 create 返回过的 ID；猜测名称可能命中共享演示容器或他人资源。
            remaining_ids = list(created_ids)
            while True:
                try:
                    signal_state["phase"] = "cleanup"
                    while remaining_ids:
                        container_id = remaining_ids[0]
                        removed = _run(
                            ["docker", "rm", "-f", container_id], timeout=30,
                            isolate_signals=True)
                        if removed is None or removed.returncode != 0:
                            cleanup_ok = False
                        remaining_ids.pop(0)
                    break
                except KeyboardInterrupt:
                    signal_state["phase"] = "cleanup"
                    signal_state["aborted"] = True
            # create 调用次数多于已知 ID 说明 daemon 可能已建容器但结果丢失，清理无法确认。
            if len(created_ids) != attempted_creates:
                cleanup_ok = False

    if signal_state["aborted"]:
        # 中断事实必须独立于 reason 上报：清理未确证时下面的分支会把 reason 改成
        # TEMPDB_CLEANUP_UNCONFIRMED，套件层仍需要知道“这是用户中止，不要再跑下一类”。
        if abort_state is not None:
            abort_state["aborted"] = True
        reason = "TEMPDB_ABORTED"

    passed = reason is None and cleanup_ok and tests > 0
    if not cleanup_ok:
        reason = "TEMPDB_CLEANUP_UNCONFIRMED"
    elif passed:
        reason = None
    elif reason is None:
        reason = "TEMPDB_TEST_FAILED"
    result = {
        "className": fqcn,
        "primaryDatabase": primary_db,
        "dualPostgres": bool(dual_postgres),
        "passed": passed,
        "tests": tests,
        "durationMs": int((time.monotonic() - started) * 1000),
        "cleanupConfirmed": cleanup_ok,
    }
    if reason is not None:
        result["reason"] = reason
    return result


def _preflight(image):
    info = _run(["docker", "info"], timeout=15)
    if info is None or info.returncode != 0:
        raise ValueError("TEMPDB_DOCKER_UNAVAILABLE")
    inspect = _run(["docker", "image", "inspect", image], timeout=15)
    if inspect is None or inspect.returncode != 0:
        raise ValueError("TEMPDB_IMAGE_MISSING")


def _compile(repo_root):
    build = _run(
        ["mvn", "-B", "-pl", "knowledge", "-am", "-DskipTests", "test-compile"],
        cwd=repo_root, env=_scrubbed_environment())
    if build is None or build.returncode != 0:
        raise ValueError("TEMPDB_COMPILE_FAILED")


def _plan(classes):
    planned = []
    for fqcn in classes:
        primary_db = primary_db_for_class(fqcn)
        planned.append({
            "className": fqcn,
            "primaryDatabase": primary_db,
            "dualPostgres": fqcn in DUAL_POSTGRES_CLASSES,
            "databases": ([primary_db, IDENTITY_DB_NAME]
                          if fqcn in DUAL_POSTGRES_CLASSES else [primary_db]),
        })
    return planned


def _selected_classes(args, discovered):
    if args.classes is not None:
        return _resolve_classes(discovered, args.classes)
    # core 预设是稳定的快速反馈集合；all 才跟随源码发现结果。
    if args.preset == "core":
        missing = [fqcn for fqcn in CORE_PRESET_CLASSES if fqcn not in discovered]
        if missing:
            raise ValueError("TEMPDB_CLASS_INVALID")
        return list(CORE_PRESET_CLASSES)
    return list(discovered)


def main(argv=None):
    args = None
    parser = _SanitizedArgumentParser(description=__doc__)
    parser.add_argument("--repo-root", type=Path,
                        default=Path(__file__).resolve().parents[2])
    parser.add_argument("--list", action="store_true")
    parser.add_argument("--preset", choices=("core", "all"), default="core")
    parser.add_argument("--classes")
    parser.add_argument("--dry-run", action="store_true")
    parser.add_argument("--fail-fast", action="store_true")
    parser.add_argument("--skip-compile", action="store_true")
    parser.add_argument("--image", default=DEFAULT_IMAGE)
    parser.add_argument("--ready-timeout-seconds", default="60")
    parser.add_argument("--summary", type=Path)
    try:
        # 解析必须留在 try 内：未知参数/缺值同样只能回固定 JSON，不能走 argparse 的 stderr。
        args = parser.parse_args(argv)
        repo_root = Path(args.repo_root)
        discovered = discover_tempdb_classes(repo_root / "knowledge/src/test/java")
        # 两个参数必须在 --list 分支之前无条件校验：否则 `--list --ready-timeout-seconds 0`
        # 会静默成功，掩盖后续真实运行才会暴露的非法入参。
        image = _validate_image(args.image)
        timeout = _parse_ready_timeout(args.ready_timeout_seconds)

        if args.list:
            summary = {
                "passed": True,
                "mode": "list",
                "totalDiscovered": len(discovered),
                "corePreset": list(CORE_PRESET_CLASSES),
                "dualPostgresClasses": sorted(DUAL_POSTGRES_CLASSES),
                "archiveDbClasses": sorted(ARCHIVE_DB_CLASSES),
                "classes": discovered,
            }
        else:
            selected = _selected_classes(args, discovered)
            if args.dry_run:
                summary = {
                    "passed": True,
                    "mode": "dry-run",
                    "image": image,
                    "skipCompile": bool(args.skip_compile),
                    "totalClasses": len(selected),
                    "plan": _plan(selected),
                }
            else:
                # 预检与编译只在真正执行时发生；--list/--dry-run 不得触碰 Docker 或 Maven。
                _preflight(image)
                if not args.skip_compile:
                    _compile(repo_root)
                results = []
                run_id = secrets.token_hex(8)
                # 中断状态与结果原因分开保存：清理失败会覆盖 result["reason"]，
                # 只靠 reason 判断会漏掉“已中止但清理未确证”的类，继续跑下一类。
                abort_state = {"aborted": False}
                for fqcn in selected:
                    result = run_single_class(
                        fqcn, repo_root, image, timeout,
                        dual_postgres=fqcn in DUAL_POSTGRES_CLASSES, run_id=run_id,
                        abort_state=abort_state)
                    results.append(result)
                    # 中断必须立刻结束整个套件：继续跑下一类会再次要求用户中断，
                    # 且与 --fail-fast 无关（--fail-fast 只对普通失败生效）。
                    if abort_state["aborted"] or result.get("reason") == "TEMPDB_ABORTED":
                        break
                    if args.fail_fast and not result["passed"]:
                        break
                passed_classes = sum(1 for item in results if item["passed"])
                cleanup_confirmed = all(item["cleanupConfirmed"] for item in results)
                passed = (passed_classes == len(results) == len(selected)
                          and cleanup_confirmed)
                summary = {
                    "passed": passed,
                    "mode": "run",
                    "image": image,
                    "totalClasses": len(selected),
                    "passedClasses": passed_classes,
                    "failedClasses": len(results) - passed_classes,
                    "totalTests": sum(item["tests"] for item in results),
                    "cleanupConfirmed": cleanup_confirmed,
                    "results": results,
                }
                if not passed:
                    # 清理无法确认优先级最高；其次保留“用户中断”语义，便于外层
                    # 区分主动中止与真实测试失败。
                    if not cleanup_confirmed:
                        summary["reason"] = "TEMPDB_CLEANUP_UNCONFIRMED"
                    elif (abort_state["aborted"]
                          or any(item.get("reason") == "TEMPDB_ABORTED"
                                 for item in results)):
                        summary["reason"] = "TEMPDB_ABORTED"
                    else:
                        summary["reason"] = "TEMPDB_SUITE_FAILED"
    except KeyboardInterrupt:
        summary = {"passed": False, "reason": "TEMPDB_ABORTED"}
    except (ValueError, OSError, TypeError) as error:
        # 只披露固定原因码；路径、原始 Docker/Maven 输出与异常正文都可能含敏感信息。
        reason = str(error) if str(error) in _FIXED_REASONS else "TEMPDB_SUITE_FAILED"
        summary = {"passed": False, "reason": reason}
    except Exception:
        # 未预期异常也不能把回溯/参数打到 stderr；宁可用笼统固定码，交由调用方重跑定位。
        summary = {"passed": False, "reason": "TEMPDB_SUITE_FAILED"}

    if args is not None and args.summary:
        try:
            args.summary.parent.mkdir(parents=True, exist_ok=True)
            args.summary.write_text(json.dumps(summary, indent=2) + "\n", encoding="utf-8")
        except OSError:
            # 路径/权限异常正文会暴露主机目录；只回固定码，仍保证 stdout 可解析。
            summary = {"passed": False, "reason": "TEMPDB_SUMMARY_WRITE_FAILED"}
            print(json.dumps(summary))
            return 1
    print(json.dumps(summary))
    return 0 if summary.get("passed") else 1


if __name__ == "__main__":
    raise SystemExit(main())
