#!/usr/bin/env python3
"""校验仓库级工程护栏：Engineering Ledger 结构、单上下文目录约束、违禁资产与密钥防泄漏、用户入口脚本边界。"""

import argparse
import json
import math
from pathlib import Path
import re
import subprocess
import sys

if __package__:
    from .validate_cases import candidate_claims_human_gold
else:
    from validate_cases import candidate_claims_human_gold

ADR_FILENAME_RE = re.compile(r"^ADR-\d{3}-[a-z0-9-]+\.md$")
H2_RE = re.compile(r"^##\s+(.+?)\s*$", re.MULTILINE)
REQUIRED_ADR_SECTIONS = (
    "Context & Constraints",
    "Options Considered",
    "Decision",
    "Rejected Rationale",
    "Revisit Trigger",
    "Evidence Links",
)

# 禁止遗留/多上下文领域文档路径，确保全仓 ADR 与术语表保持单一入口。
FORBIDDEN_DOMAIN_FILENAMES = {"CONTEXT.md", "CONTEXT-MAP.md", "GLOSSARY-MAP.md"}
FORBIDDEN_ADR_DIRS = (
    Path("docs/adr"),
    Path("agent/docs/adr"),
    Path("agent-runtime/docs/adr"),
    Path("knowledge/docs/adr"),
)

# 禁止进入 Git 仓库的违禁资产后缀与环境文件。
FORBIDDEN_TRACKED_SUFFIXES = {".pdf", ".zip", ".db", ".sqlite", ".sqlite3"}

# 常见真实密钥与私钥块模式；避免误报占位符和合成测试值，同时严格拦截真实泄露。
SECRET_PATTERNS = (
    ("DASHSCOPE_OR_OPENAI_KEY", re.compile(r"\bsk-[A-Za-z0-9]{20,}\b")),
    ("PRIVATE_KEY_BLOCK", re.compile(r"-----BEGIN [A-Z0-9 ]*PRIVATE KEY-----")),
)
SECRET_SKIP_MARKERS = ("<", ">", "${", "$env:", "synthetic", "dummy", "fake", "placeholder", "example", "test-", "mock")

# 用户端启动脚本不得裸调 Codex 注入的 rg，也不得从 .env 回退读取 DASHSCOPE_API_KEY。
USER_SCRIPT_GLOBS = (
    "scripts/*.ps1",
    "scripts/*.cmd",
    "knowledge/scripts/start-*.ps1",
    "knowledge/scripts/start-*.cmd",
    "knowledge/scripts/ensure-*.ps1",
    "knowledge/scripts/ensure-*.cmd",
    "knowledge/scripts/open-*.cmd",
)
BARE_RG_RE = re.compile(r"(?:^|[|;&(\s])rg(?:\.exe)?(?:\s|$)")
DOTENV_DASHSCOPE_RE = re.compile(r"infra/\.env[^\n]*DASHSCOPE_API_KEY|DASHSCOPE_API_KEY[^\n]*infra/\.env", re.IGNORECASE)

TEXT_SCAN_SUFFIXES = {".md", ".json", ".yml", ".yaml", ".properties", ".ps1", ".cmd", ".sh", ".py", ".js", ".mjs", ".vue", ".css", ".java", ".xml", ".sql"}


class SanitizedParser(argparse.ArgumentParser):
    """收敛 argparse 报错为固定错误码，避免把调用方参数写进 stderr。"""

    def error(self, _message):
        raise ValueError("GUARDRAIL_ARGUMENT_INVALID")


def _extract_section_body(markdown_text, section_name):
    matches = list(H2_RE.finditer(markdown_text))
    for index, match in enumerate(matches):
        if section_name.lower() in match.group(1).lower():
            start = match.end()
            end = matches[index + 1].start() if index + 1 < len(matches) else len(markdown_text)
            return markdown_text[start:end]
    return None


def _count_markdown_table_rows(section_body):
    lines = [line.strip() for line in section_body.splitlines() if line.strip().startswith("|") and line.strip().endswith("|")]
    # 排除表头与分隔线（至少 2 行），剩余为候选方案数据行。
    data_rows = []
    for line in lines:
        inner = line.strip("|").replace("|", "").replace("-", "").replace(":", "").strip()
        if inner:
            data_rows.append(line)
    # 去掉首行表头后统计候选方案数量。
    return max(0, len(data_rows) - 1)


def _normalize_verification_levels(raw_level):
    if isinstance(raw_level, str) and raw_level.strip():
        return [part.strip() for part in raw_level.split("+") if part.strip()]
    if isinstance(raw_level, list) and raw_level and all(isinstance(item, str) and item.strip() for item in raw_level):
        return [item.strip() for item in raw_level]
    return []


def _has_baseline_and_candidate(metrics):
    if "baseline" in metrics and ("candidates" in metrics or "candidate" in metrics):
        return True
    benchmark = metrics.get("benchmark")
    if isinstance(benchmark, dict):
        keys = set(benchmark.keys())
        has_base = any("baseline" in key for key in keys)
        has_cand = any("candidate" in key for key in keys)
        return has_base and has_cand
    return False


def _check_review_summary(summary, path, violations, warnings):
    # 仅识别 eval_metrics.summarize 的双分母结构。历史台账中的 pass 也可能是比例。
    if not isinstance(summary, dict) or not {"totalCount", "judgedCount"} <= summary.keys():
        return
    required = {"totalCount", "judgedCount", "pendingCount", "errorCount", "pass", "fail", "unknown"}
    full = required | {"passRateAll", "passRateJudged", "semanticPass", "passRateSemantic"}
    if not full <= summary.keys():
        warnings.append({"code": "METRICS_SUMMARY_INCOMPLETE", "path": path})
    if not required <= summary.keys():
        # 残缺或旧版结构中 pass 等同名字段可能是比例，不能套用新版计数契约。
        return
    counts = (required | {"total", "pending", "error", "semanticPass"}) & summary.keys()
    if any(type(summary[k]) is not int or summary[k] < 0 for k in counts):
        violations.append({"code": "METRICS_COUNT_INVALID", "path": path})
        return
    total, judged = summary["totalCount"], summary["judgedCount"]
    aliases = {"total": "totalCount", "pending": "pendingCount", "error": "errorCount"}
    if (total != judged + summary["pendingCount"] + summary["errorCount"]
            or judged != summary["pass"] + summary["fail"] + summary["unknown"]
            or any(summary[k] != summary[v] for k, v in aliases.items() if k in counts)):
        violations.append({"code": "METRICS_STATUS_TOTAL_MISMATCH", "path": path})
        return
    rates = {"passRateAll": (summary["pass"], total), "passAll": (summary["pass"], total),
             "passRateJudged": (summary["pass"], judged), "passJudged": (summary["pass"], judged)}
    # 语义计数独立于严格通过数，沿用 eval_metrics.summarize 的全体分母。
    if "semanticPass" in counts:
        if summary["semanticPass"] > total:
            violations.append({"code": "METRICS_COUNT_INVALID", "path": path, "field": "semanticPass"})
            return
        rates["passRateSemantic"] = (summary["semanticPass"], total)
    for key, (numerator, denominator) in rates.items():
        if key not in summary:
            continue
        value = summary[key]
        if denominator == 0:
            valid = value is None
        else:
            valid = (type(value) in (int, float) and 0 <= value <= 1
                     and math.isclose(value, numerator / denominator, abs_tol=1e-12))
        if not valid:
            violations.append({"code": "METRICS_RATE_MISMATCH", "path": path, "field": key})


def _check_evaluation_metadata(metrics, path, violations, warnings):
    blocks = [metrics, metrics.get("baseline"), metrics.get("candidate")]
    candidates = metrics.get("candidates")
    if isinstance(candidates, dict):
        blocks.extend(candidates.values())
    elif isinstance(candidates, list):
        blocks.extend(candidates)
    for block in blocks:
        if isinstance(block, dict):
            if candidate_claims_human_gold(block):
                violations.append({"code": "CANDIDATE_CLAIMS_HUMAN_GOLD", "path": path})
            _check_review_summary(block, path, violations, warnings)


def check_engineering_ledger(repo_root, warnings=None):
    if warnings is None:
        warnings = []
    violations = []
    ledger_root = repo_root / "docs" / "engineering-ledger"
    index_path = ledger_root / "INDEX.md"
    adr_dir = ledger_root / "adr"
    evidence_dir = ledger_root / "evidence"

    if not index_path.is_file():
        return [{"code": "LEDGER_INDEX_MISSING", "path": "docs/engineering-ledger/INDEX.md"}]
    index_text = index_path.read_text(encoding="utf-8")

    adr_files = sorted(adr_dir.glob("*.md")) if adr_dir.is_dir() else []
    for adr in adr_files:
        rel = adr.relative_to(repo_root).as_posix()
        if not ADR_FILENAME_RE.match(adr.name):
            violations.append({"code": "ADR_FILENAME_INVALID", "path": rel})
        if adr.name not in index_text:
            violations.append({"code": "ADR_MISSING_FROM_INDEX", "path": rel})
        content = adr.read_text(encoding="utf-8")
        headings = H2_RE.findall(content)
        for required in REQUIRED_ADR_SECTIONS:
            if not any(required.lower() in heading.lower() for heading in headings):
                violations.append({"code": "ADR_SECTION_MISSING", "path": rel, "section": required})
        options_body = _extract_section_body(content, "Options Considered")
        if options_body is not None and _count_markdown_table_rows(options_body) < 2:
            violations.append({"code": "ADR_OPTIONS_TABLE_TOO_SMALL", "path": rel})

    evidence_dirs = sorted(p for p in evidence_dir.iterdir() if p.is_dir()) if evidence_dir.is_dir() else []
    for topic_dir in evidence_dirs:
        rel_dir = topic_dir.relative_to(repo_root).as_posix()
        if topic_dir.name not in index_text:
            violations.append({"code": "EVIDENCE_MISSING_FROM_INDEX", "path": rel_dir})
        for required_file in ("metrics.json", "cases.json", "report.md"):
            if not (topic_dir / required_file).is_file():
                violations.append({"code": "EVIDENCE_FILE_MISSING", "path": f"{rel_dir}/{required_file}"})

        metrics_path = topic_dir / "metrics.json"
        if metrics_path.is_file():
            try:
                metrics = json.loads(metrics_path.read_text(encoding="utf-8"))
            except json.JSONDecodeError:
                violations.append({"code": "METRICS_JSON_INVALID", "path": f"{rel_dir}/metrics.json"})
                metrics = None
            if isinstance(metrics, dict):
                _check_evaluation_metadata(metrics, f"{rel_dir}/metrics.json", violations, warnings)
                levels = _normalize_verification_levels(metrics.get("verification_level"))
                if not levels:
                    violations.append({"code": "METRICS_VERIFICATION_LEVEL_MISSING", "path": f"{rel_dir}/metrics.json"})
                if "sample_size" not in metrics:
                    violations.append({"code": "METRICS_SAMPLE_SIZE_MISSING", "path": f"{rel_dir}/metrics.json"})
                if not _has_baseline_and_candidate(metrics):
                    violations.append({"code": "METRICS_BASELINE_OR_CANDIDATES_MISSING", "path": f"{rel_dir}/metrics.json"})
                online_calls = metrics.get("onlineApiCalls", metrics.get("online_api_calls"))
                if online_calls == 0 and any(label.startswith("REAL_ONLINE") for label in levels):
                    violations.append({"code": "METRICS_ONLINE_CLAIM_WITH_ZERO_CALLS", "path": f"{rel_dir}/metrics.json"})
            elif metrics is not None:
                violations.append({"code": "METRICS_JSON_NOT_OBJECT", "path": f"{rel_dir}/metrics.json"})

        cases_path = topic_dir / "cases.json"
        if cases_path.is_file():
            try:
                parsed_cases = json.loads(cases_path.read_text(encoding="utf-8"))
                rows = parsed_cases.get("cases", []) if isinstance(parsed_cases, dict) else parsed_cases
                if (isinstance(parsed_cases, dict) and candidate_claims_human_gold(parsed_cases)
                        or isinstance(rows, list) and any(candidate_claims_human_gold(row)
                                                       for row in rows if isinstance(row, dict))):
                    violations.append({"code": "CANDIDATE_CLAIMS_HUMAN_GOLD", "path": f"{rel_dir}/cases.json"})
                if not isinstance(parsed_cases, (dict, list)):
                    violations.append({"code": "CASES_JSON_INVALID_TYPE", "path": f"{rel_dir}/cases.json"})
            except json.JSONDecodeError:
                violations.append({"code": "CASES_JSON_INVALID", "path": f"{rel_dir}/cases.json"})

    return violations


def check_domain_layout(repo_root, file_paths):
    violations = []
    for rel_str in file_paths:
        rel = Path(rel_str)
        if rel.name in FORBIDDEN_DOMAIN_FILENAMES:
            violations.append({"code": "FORBIDDEN_DOMAIN_FILENAME", "path": rel.as_posix()})
    for forbidden_dir in FORBIDDEN_ADR_DIRS:
        target = repo_root / forbidden_dir
        if target.exists():
            violations.append({"code": "FORBIDDEN_LEGACY_ADR_DIR", "path": forbidden_dir.as_posix()})
    return violations


def check_tracked_artifacts_and_secrets(repo_root, file_paths):
    violations = []
    for rel_str in file_paths:
        rel = Path(rel_str)
        name_lower = rel.name.lower()
        if rel.suffix.lower() in FORBIDDEN_TRACKED_SUFFIXES:
            violations.append({"code": "FORBIDDEN_ARTIFACT_TRACKED", "path": rel.as_posix()})
            continue
        if (name_lower == ".env" or name_lower.startswith(".env.")) and not name_lower.endswith(".example"):
            violations.append({"code": "FORBIDDEN_ENV_FILE_TRACKED", "path": rel.as_posix()})
            continue

        if rel.suffix.lower() not in TEXT_SCAN_SUFFIXES:
            continue
        full_path = repo_root / rel
        if not full_path.is_file():
            continue
        # 仅跳过两个专门构造“伪密钥负例”校验脱敏/拦截能力的单测文件，其余 7000+ 文件全量扫描。
        if rel.as_posix() in {
            "knowledge/scripts/tests/test_verify_repo_guardrails.py",
            "knowledge/scripts/test_build_rule_check_package05_freeze.py",
        }:
            continue
        try:
            text = full_path.read_text(encoding="utf-8", errors="ignore")
        except OSError:
            continue
        for line_no, line in enumerate(text.splitlines(), start=1):
            lowered = line.lower()
            if any(marker in lowered for marker in SECRET_SKIP_MARKERS):
                continue
            for code, pattern in SECRET_PATTERNS:
                if pattern.search(line):
                    # 仅记录路径、行号与错误码，绝不把命中原文写入输出或摘要。
                    violations.append({"code": f"POTENTIAL_SECRET_{code}", "path": rel.as_posix(), "line": line_no})
                    break
    return violations


def check_user_scripts(repo_root):
    violations = []
    seen = set()
    for pattern in USER_SCRIPT_GLOBS:
        for script_path in sorted(repo_root.glob(pattern)):
            if not script_path.is_file() or script_path in seen:
                continue
            seen.add(script_path)
            rel = script_path.relative_to(repo_root).as_posix()
            text = script_path.read_text(encoding="utf-8", errors="ignore")
            for line_no, raw_line in enumerate(text.splitlines(), start=1):
                stripped = raw_line.strip()
                if not stripped or stripped.startswith("#") or stripped.lower().startswith("rem ") or stripped.startswith("::"):
                    continue
                if BARE_RG_RE.search(stripped):
                    violations.append({"code": "USER_SCRIPT_USES_RG", "path": rel, "line": line_no})
                if DOTENV_DASHSCOPE_RE.search(stripped):
                    violations.append({"code": "DASHSCOPE_KEY_READ_FROM_DOTENV", "path": rel, "line": line_no})
    return violations


def list_repo_files(repo_root):
    # 优先用 git ls-files 保持与仓库版本控制边界一致；非 Git 临时目录（单测）回退全目录枚举。
    git_dir = repo_root / ".git"
    if git_dir.exists():
        result = subprocess.run(
            ["git", "-C", str(repo_root), "ls-files"],
            check=False,
            capture_output=True,
            text=True,
        )
        if result.returncode == 0:
            return [line for line in result.stdout.splitlines() if line.strip()]
    return [
        path.relative_to(repo_root).as_posix()
        for path in sorted(repo_root.rglob("*"))
        if path.is_file() and ".git" not in path.parts and "node_modules" not in path.parts and "target" not in path.parts
    ]


def check_migration_versions(file_paths):
    """两个 Flyway 历史表独立。历史版本有空洞，不能靠文件数推断最高版本。"""
    db = Path("knowledge/src/main/resources/db")
    roots = (db / "migration", db / "rulecheck-identity-migration")
    seen = set()
    violations = []
    for name in sorted(file_paths):
        path = Path(name)
        if not name.endswith(".sql"):
            continue
        root = next((r for r in roots if r in path.parents), None)
        if root is None:
            continue
        match = re.fullmatch(r"V([0-9]+(?:[._][0-9]+)*)__.+[.]sql", path.name)
        if not match:
            continue
        version = [part.lstrip("0") or "0" for part in re.split(r"[._]", match[1])]
        while len(version) > 1 and version[-1] == "0":
            version.pop()
        key = (root, tuple(version))
        if key in seen:
            violations.append({"code": "MIGRATION_VERSION_DUPLICATE", "path": name})
        seen.add(key)
        # P0 只发现知识库根目录的整数版本，Flyway 能读取而指纹遗漏的迁移须同步扩展采集器。
        if root == roots[0] and (path.parent != root or not match[1].isdigit()):
            violations.append({"code": "MIGRATION_OUTSIDE_FINGERPRINT", "path": name})
    return violations


def verify_repo(repo_root):
    repo_root = Path(repo_root).resolve()
    file_paths = list_repo_files(repo_root)
    violations = []
    warnings = []
    violations.extend(check_engineering_ledger(repo_root, warnings))
    violations.extend(check_migration_versions(file_paths))
    violations.extend(check_domain_layout(repo_root, file_paths))
    violations.extend(check_tracked_artifacts_and_secrets(repo_root, file_paths))
    violations.extend(check_user_scripts(repo_root))
    return {
        "passed": len(violations) == 0,
        "checkedFiles": len(file_paths),
        "warnings": warnings,
        "violationCount": len(violations),
        "violations": violations,
    }


def main(argv=None):
    parser = SanitizedParser(description=__doc__)
    parser.add_argument("--repo-root", type=Path, default=Path("."))
    parser.add_argument("--summary", type=Path, default=None)
    args = parser.parse_args(argv)

    summary = verify_repo(args.repo_root)
    payload = json.dumps(summary, ensure_ascii=False, indent=2) + "\n"
    if args.summary is not None:
        args.summary.parent.mkdir(parents=True, exist_ok=True)
        args.summary.write_text(payload, encoding="utf-8")
    sys.stdout.write(payload)
    return 0 if summary["passed"] else 1


if __name__ == "__main__":
    raise SystemExit(main())
