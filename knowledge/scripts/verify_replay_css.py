"""校验学生端与离线回放端构建产物中的 CSS 边界；只输出固定错误码与摘要哈希，不复制样式正文。"""
import argparse
import hashlib
import json
import re
from pathlib import Path

DEFAULT_EXPECTED_REPLAY_BYTES = 6685
DEFAULT_EXPECTED_REPLAY_SHA256 = "49bc675b49d3c7bb1cb178558f02f5c10e57da92531392ee859b2c7044d7127f"

# 直接比对回放样式原文的 SHA-256，不再维护自定义 CSS 词法归一化：
# @vitejs/plugin-vue 会把相对仓库路径与 LF 源码确定性哈希成 "data-v-<8hex>"，
# 因此 Linux 与 CI 用同一份源码重建时原文逐字节一致，无需屏蔽样式值或选择器。
# 旧方案的正则/词法归一化既可能误伤 content、自定义属性里的同形文本而漏检漂移，
# 又把“只改声明值”的真实差异抹平，成本高于收益。若本机是 CRLF 检出导致原文不同，
# 调用方仍可用 --expected-replay-sha256 显式给出该环境的期望哈希。
_HEX_SHA256 = re.compile(r"[0-9a-f]{64}")


class _SanitizedArgumentParser(argparse.ArgumentParser):
    """把 argparse 的报错与用法回显收敛成固定错误码，避免把调用方参数写进日志或 stderr。"""

    def error(self, message):
        # 不调用父类实现：它会打印 usage 与原始参数再退出，等于把敏感入参泄到 stderr。
        raise ValueError("REPLAY_ARGUMENT_INVALID")


def _assets(dist):
    assets = dist / "assets"
    if not assets.is_dir():
        raise ValueError("DIST_ASSETS_MISSING")
    return assets


def _one(assets, pattern, reason):
    # 先计全部命中再校验常规文件：即使同时存在有效 CSS 文件，同名目录或悬空链接也必须阻断。
    matches = sorted(assets.glob(pattern))
    if len(matches) != 1 or not matches[0].is_file():
        raise ValueError(reason)
    return matches[0]


def verify_replay_css(student_dist, replay_dist, expected_replay_bytes=DEFAULT_EXPECTED_REPLAY_BYTES,
                      expected_replay_sha256=DEFAULT_EXPECTED_REPLAY_SHA256):
    student_assets = _assets(Path(student_dist))
    replay_assets = _assets(Path(replay_dist))

    replay_css = _one(replay_assets, "RuleCheckReplayView-*.css", "REPLAY_CSS_MISSING_OR_DUPLICATE")
    raw = replay_css.read_bytes()
    if len(raw) != expected_replay_bytes:
        raise ValueError("REPLAY_CSS_SIZE_DRIFT")
    replay_css_sha256 = hashlib.sha256(raw).hexdigest()
    if replay_css_sha256 != expected_replay_sha256:
        raise ValueError("REPLAY_CSS_CONTENT_DRIFT")

    _one(student_assets, "RuleCheckView-*.css", "STUDENT_VIEW_CSS_MISSING_OR_DUPLICATE")
    # 回放样式进入学生包意味着入口隔离被破坏，必须直接阻断而不是仅提示。
    # 这里连目录/悬空链接一起算命中：入口残留本身已是隔离失效的信号。
    if list(student_assets.glob("RuleCheckReplayView-*.css")):
        raise ValueError("REPLAY_CSS_LEAKED_TO_STUDENT")

    student_index = _one(student_assets, "index-*.css", "SHARED_INDEX_CSS_MISSING_OR_DUPLICATE")
    replay_index = _one(replay_assets, "index-*.css", "SHARED_INDEX_CSS_MISSING_OR_DUPLICATE")
    student_index_raw = student_index.read_bytes()
    shared_index_sha256 = hashlib.sha256(student_index_raw).hexdigest()
    # 共用样式必须逐字节一致，否则两端渲染基线已经分叉，回放不再等价于学生端。
    if student_index_raw != replay_index.read_bytes():
        raise ValueError("SHARED_INDEX_CSS_MISMATCH")

    return {
        "passed": True,
        "replayCssBytes": len(raw),
        "replayCssSha256": replay_css_sha256,
        "sharedIndexCssBytes": len(student_index_raw),
        "sharedIndexCssSha256": shared_index_sha256,
    }


def _expected_sha256(value):
    # 大小写不敏感，但只接受完整 64 位十六进制；截断值会让比对退化成前缀匹配。
    normalized = str(value).strip().lower()
    if not _HEX_SHA256.fullmatch(normalized):
        raise ValueError("REPLAY_THRESHOLD_INVALID")
    return normalized


def main(argv=None):
    args = None
    try:
        parser = _SanitizedArgumentParser(description=__doc__)
        parser.add_argument("--student-dist", type=Path, required=True)
        parser.add_argument("--replay-dist", type=Path, required=True)
        # 阈值故意按字符串接收：argparse 的 type=int 会在 main() 之外直接退出并写 stderr，
        # 调用方就拿不到统一的脱敏 JSON 结论。放到 main() 的 try 里校验才能保持输出契约。
        parser.add_argument("--expected-replay-bytes", default=str(DEFAULT_EXPECTED_REPLAY_BYTES))
        parser.add_argument("--expected-replay-sha256", default=DEFAULT_EXPECTED_REPLAY_SHA256)
        parser.add_argument("--summary", type=Path)
        # 解析必须在 try 内：否则未知参数/缺少取值会绕过统一 JSON 契约，
        # 把 usage 和原始参数一起写进 stderr。--help 仍由 argparse 直接 SystemExit(0)。
        args = parser.parse_args(argv)
        try:
            expected_replay_bytes = int(args.expected_replay_bytes)
        except (TypeError, ValueError):
            raise ValueError("REPLAY_THRESHOLD_INVALID") from None
        if expected_replay_bytes < 0:
            raise ValueError("REPLAY_THRESHOLD_INVALID")
        expected_replay_sha256 = _expected_sha256(args.expected_replay_sha256)
        summary = verify_replay_css(args.student_dist, args.replay_dist, expected_replay_bytes,
                                    expected_replay_sha256)
    except (ValueError, OSError, TypeError) as error:
        # 只披露固定门禁原因；文件内容或系统异常正文可能包含构建产物细节。
        reason = str(error) if isinstance(error, ValueError) and str(error).startswith(
            ("DIST_", "REPLAY_", "STUDENT_", "SHARED_")) else "CSS_GATE_INVALID"
        summary = {"passed": False, "reason": reason}
    # 解析失败时没有 summary 路径可用；此时只走 stdout，保持“失败原因必达调用方”。
    if args is not None and args.summary:
        try:
            args.summary.parent.mkdir(parents=True, exist_ok=True)
            args.summary.write_text(json.dumps(summary, indent=2) + "\n", encoding="utf-8")
        except OSError:
            # 摘要路径、权限或磁盘异常正文会暴露主机目录；只回固定错误码，且仍走 stdout。
            summary = {"passed": False, "reason": "REPLAY_SUMMARY_WRITE_FAILED"}
            print(json.dumps(summary))
            return 1
    print(json.dumps(summary))
    return 0 if summary["passed"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
