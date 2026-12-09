"""ADR-017 默认离线门禁：只读取 Surefire 计数，不输出测试正文、路径或系统属性。"""
import argparse
import json
import xml.etree.ElementTree as ET
from pathlib import Path

DEFAULT_MIN_AGENT_RUNTIME = 42
DEFAULT_MIN_KNOWLEDGE = 1700


def report_files(reports):
    """目录缺失和空目录都视为未产出报告，避免 Maven 跳过测试后误判为绿。"""
    if not reports.is_dir():
        raise ValueError("REPORT_DIR_EMPTY_OR_MISSING")
    files = sorted(reports.glob("TEST-*.xml"), key=lambda path: path.name)
    if not files:
        raise ValueError("REPORT_DIR_EMPTY_OR_MISSING")
    return files


def verify_module(reports, minimum):
    """校验单模块报告；所有失败原因用固定码，防止 XML 正文或异常细节外泄。"""
    suites = tests = 0
    for path in report_files(reports):
        try:
            suite = ET.parse(path).getroot()
        except (ET.ParseError, LookupError, ValueError, OSError):
            # 未知编码抛 LookupError，expat 不支持的合法编码名（utf-7、cp932 等）抛
            # ValueError("multi-byte encodings are not supported")；两者都会带着正文回溯。
            raise ValueError("REPORT_INVALID") from None
        # 根标签不是 testsuite 时计数没有意义，按格式错误而非“已通过”处理。
        if suite.tag != "testsuite":
            raise ValueError("REPORT_INVALID")
        # 四个计数必须全部存在且可解析；默认回退成 0 会让残缺报告冒充绿色。
        try:
            count = int(suite.attrib["tests"])
            failures = int(suite.attrib["failures"])
            errors = int(suite.attrib["errors"])
            skipped = int(suite.attrib["skipped"])
        except (KeyError, ValueError):
            raise ValueError("REPORT_INVALID") from None
        # 负计数可能与其他正值互相抵消，必须先判非法，否则 failures=1/errors=-1 会被算成绿色。
        if failures < 0 or errors < 0 or skipped < 0:
            raise ValueError("REPORT_INVALID")
        cases = suite.findall("testcase")
        # 不能只信套件汇总：漏跑、跳过和 testcase 级失败都必须阻断，避免假绿。
        if count <= 0 or failures != 0 or errors != 0 or skipped != 0 or any(
                case.find(tag) is not None for case in cases for tag in ("failure", "error", "skipped")):
            raise ValueError("REPORT_NOT_GREEN")
        if count != len(cases):
            raise ValueError("REPORT_COUNT_MISMATCH")
        suites += 1
        tests += count
    if tests < minimum:
        raise ValueError("OFFLINE_FLOOR_NOT_MET")
    return {"suites": suites, "tests": tests, "minRequired": minimum}


def verify_gate(agent_runtime_reports, knowledge_reports,
                min_agent_runtime=DEFAULT_MIN_AGENT_RUNTIME,
                min_knowledge=DEFAULT_MIN_KNOWLEDGE):
    # 负阈值没有可执行语义，直接判为非法门禁参数而不是当作宽松下限。
    if min_agent_runtime < 0 or min_knowledge < 0:
        raise ValueError("GATE_INVALID")
    agent = verify_module(agent_runtime_reports, min_agent_runtime)
    knowledge = verify_module(knowledge_reports, min_knowledge)
    return {
        "passed": True,
        "scope": "ADR_017_DEFAULT_OFFLINE_GATE",
        "agentRuntime": agent,
        "knowledge": knowledge,
        "totalTests": agent["tests"] + knowledge["tests"],
    }


def _parse_threshold(raw):
    """阈值按字符串收下再自行转换，才能把非法数值与通用参数错误区分成独立固定码。"""
    try:
        value = int(raw)
    except (TypeError, ValueError):
        raise ValueError("OFFLINE_THRESHOLD_INVALID") from None
    # 负阈值没有可执行语义，直接判为非法门禁参数而不是当作宽松下限。
    if value < 0:
        raise ValueError("OFFLINE_THRESHOLD_INVALID")
    return value


class _SanitizedArgumentParser(argparse.ArgumentParser):
    """参数错误改用固定码抛出，避免 argparse 默认以 exit 2 把 usage 和原始 argv 打到 stderr。

    -h/--help 走 argparse 自己的 exit(0) 分支，不受影响；其余错误（未知参数、缺必填项、
    选项缺值等）都由 error() 统一转成异常，交给 main() 的固定失败码路径处理。
    """

    def error(self, message):
        raise ValueError("OFFLINE_ARGUMENT_INVALID")


def main(argv=None):
    # 解析失败时 args 不存在，先置空以便后续跳过 --summary 写盘。
    args = None
    parser = _SanitizedArgumentParser(description=__doc__)
    parser.add_argument("--agent-runtime-reports", type=Path, required=True)
    parser.add_argument("--knowledge-reports", type=Path, required=True)
    parser.add_argument("--min-agent-runtime", default=str(DEFAULT_MIN_AGENT_RUNTIME))
    parser.add_argument("--min-knowledge", default=str(DEFAULT_MIN_KNOWLEDGE))
    parser.add_argument("--summary", type=Path)
    try:
        # parse_args 必须留在 try 内：参数错误同样只输出固定 JSON，不打印 usage。
        args = parser.parse_args(argv)
        summary = verify_gate(args.agent_runtime_reports, args.knowledge_reports,
                              _parse_threshold(args.min_agent_runtime),
                              _parse_threshold(args.min_knowledge))
    except (ValueError, OSError) as error:
        # 只披露固定门禁原因；坏 XML、路径或系统异常正文可能含测试原始内容。
        reason = str(error) if isinstance(error, ValueError) and str(error).startswith(
            ("REPORT_", "OFFLINE_", "GATE_")) else "GATE_INVALID"
        summary = {"passed": False, "reason": reason}
    if args is not None and args.summary:
        try:
            args.summary.parent.mkdir(parents=True, exist_ok=True)
            args.summary.write_text(json.dumps(summary, indent=2) + "\n", encoding="utf-8")
        except OSError:
            # 写盘失败时保留可解析的失败 JSON，但不带出路径或异常正文。
            summary = {"passed": False, "reason": "REPORT_SUMMARY_WRITE_FAILED"}
    print(json.dumps(summary))
    return 0 if summary["passed"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
