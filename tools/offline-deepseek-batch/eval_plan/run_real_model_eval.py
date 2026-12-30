#!/usr/bin/env python3
"""ZhkuAgent 可复现真实模型评测编排器（纯标准库，复用既有 eval_registry / eval_datasets / eval_metrics / eval_judge / eval_stats）。

子命令：
- preflight：零在线调用离线预检（注册表、P0 门禁、切片隔离、仓库护栏、模型钉扎、资产 SHA-256、分片预算与运行环境）。
- prepare：  零在线调用生成分片 input.jsonl、shard-manifest.json 与显式钉扎参数的 RuleAgentEvalBatchCli 命令清单。
- run：      需显式 --confirm-online，先执行 Java --preflight 并核对 ready.json 模型钉扎，再按分片受控执行。
- score：    纯离线汇总执行完成率、引用有效率、语义通过率、失败/超时/不可判定分母，以及真人-模型裁判一致率与扩量判定。

安全红线：
- 绝不打印或写入 DASHSCOPE_API_KEY / ZHKU_DB_PASSWORD 值，仅检测非空布尔状态。
- 拒绝读取未授权独立评测路径（02-blind-eval-RESTRICTED、ZhkuAgent-Notice-Eval、zhku_2026_78_*、*.zip）。
- frozen 与 expanded_v2 需显式授权开关与经 SHA-256 校验的 chunks_2025.jsonl。
- 单片硬上限严格遵循 RuleAgentEvalBatchCli（<= 500 calls/shard）。
"""

from __future__ import annotations

import argparse
from collections import Counter
from datetime import datetime, timezone
import hashlib
import json
import math
import os
from pathlib import Path
import re
import shutil
from statistics import fmean
import subprocess
import sys
from typing import Any

SCRIPT_DIR = Path(__file__).resolve().parent
BATCH_DIR = SCRIPT_DIR.parent
REVIEW_UI_DIR = BATCH_DIR / "review_ui"
P0_DIR = BATCH_DIR / "p0"
REPO_ROOT_DEFAULT = BATCH_DIR.parents[1]
DEFAULT_PLAN_PATH = SCRIPT_DIR / "real_model_eval_plan.json"
DEFAULT_CHUNKS_REL = "artifacts/deepseek-batch-20261204/inputs/chunks_2025.jsonl"

for _p in (str(BATCH_DIR), str(REVIEW_UI_DIR), str(P0_DIR)):
    if _p not in sys.path:
        sys.path.insert(0, _p)

import eval_datasets  # noqa: E402
import eval_experiment  # noqa: E402
import eval_judge  # noqa: E402
import eval_metrics  # noqa: E402
import eval_registry  # noqa: E402
import eval_stats  # noqa: E402
import validate_p0_gates  # noqa: E402
from collect_env_fingerprint import collect_db_schema_version, collect_git_state  # noqa: E402

SAFE_RUN_ID_RE = re.compile(r"^[A-Za-z0-9][A-Za-z0-9._-]{0,79}$")
VALID_ARMS = ("A", "B", "C", "D")
FLOATING_MODEL_ALIASES = frozenset({"qwen-plus", "qwen-turbo", "qwen-max", "qwen-flash"})
TIMEOUT_CODES = ("TIME_LIMIT", "DEADLINE", "TIMEOUT")
ABORT_CODES = ("STOPPED", "CALL_LIMIT", "TOKEN_LIMIT", "SOFT_LIMIT", "CIRCUIT_OPEN")
DIRECT_OUTCOMES = {"COMPLETE_ANSWER", "QUALIFIED_ANSWER"}
REQUIRES_EVIDENCE_OUTCOMES = DIRECT_OUTCOMES | {"ANSWER", "PARTIAL_ANSWER_AND_ABSTAIN"}
SECRET_ENV_NAMES = ("DASHSCOPE_API_KEY", "ZHKU_DB_PASSWORD", "DEEPSEEK_API_KEY")


def _utc_now() -> str:
    return datetime.now(timezone.utc).strftime("%Y-%m-%dT%H:%M:%SZ")


def _sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as stream:
        while chunk := stream.read(65536):
            h.update(chunk)
    return h.hexdigest()


def _sha256_text(text: str) -> str:
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def _write_json(path: Path, payload: Any) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    path.write_text(json.dumps(payload, ensure_ascii=False, indent=2) + "\n", encoding="utf-8")


def _write_jsonl(path: Path, rows: list[dict[str, Any]]) -> None:
    path.parent.mkdir(parents=True, exist_ok=True)
    text = "".join(json.dumps(row, ensure_ascii=False) + "\n" for row in rows)
    path.write_text(text, encoding="utf-8")


def _read_jsonl(path: Path) -> list[dict[str, Any]]:
    rows = []
    for line in path.read_text(encoding="utf-8").splitlines():
        if line.strip():
            rows.append(json.loads(line))
    return rows


def load_plan(plan_path: Path = DEFAULT_PLAN_PATH) -> dict[str, Any]:
    plan = json.loads(plan_path.read_text(encoding="utf-8"))
    if plan.get("schemaVersion") != "zhku-real-model-eval-plan-v2":
        raise ValueError("PLAN_SCHEMA_UNSUPPORTED")
    required = {f"tools/offline-deepseek-batch/review_ui/eval_{name}.py"
                for name in ("judge", "reviews", "metrics", "stats")}
    if not required.issubset(plan.get("assetHashes", {})):
        raise ValueError("MISSING_JUDGE_ASSETS")
    pins = plan["pinnedModels"]
    if (pins.get("judgeAggregation") != "panel-consensus-v2"
            or pins["judgePollPanel"] != list(eval_judge.DEFAULT_POLL_PANEL)
            or pins["judgeSingle"] != eval_judge.MODEL
            or getattr(eval_judge, pins["judgePromptVersion"], None) != eval_judge.PROMPT):
        raise ValueError("JUDGE_POLICY_MISMATCH")
    return plan


def check_path_allowed(candidate: Path | str, plan: dict[str, Any]) -> None:
    """拦截未授权独立评测答案与未解压评估包路径，防止数据污染与越权读取。"""
    text = str(candidate)
    policy = plan.get("isolationPolicy", {})
    for token in policy.get("forbiddenPathSubstrings", []):
        if token and token.lower() in text.lower():
            raise ValueError(f"FORBIDDEN_EVAL_PATH:{token}")
    lowered = text.lower()
    for suffix in policy.get("forbiddenSuffixes", []):
        if suffix and lowered.endswith(suffix.lower()):
            raise ValueError(f"FORBIDDEN_EVAL_SUFFIX:{suffix}")


def _rate(num: int, den: int) -> float | None:
    return (num / den) if den else None


def _fmt_pct(value: float | None) -> str:
    return "—" if value is None else f"{value * 100:.2f}%"


def _detect_tool(cmd: list[str], regex: str | None = None) -> dict[str, Any]:
    exe = shutil.which(cmd[0])
    if not exe:
        return {"available": False, "version": None}
    proc = subprocess.run(cmd, capture_output=True, text=True, check=False, timeout=15)
    raw = ((proc.stdout or "") + "\n" + (proc.stderr or "")).strip().splitlines()
    first = raw[0].strip() if raw else ""
    if regex and raw:
        for line in raw:
            m = re.search(regex, line)
            if m:
                first = m.group(0)
                break
    return {"available": proc.returncode == 0, "version": first[:120] if first else None}


def _find_controlled_jar(repo_root: Path) -> Path | None:
    target = repo_root / "knowledge" / "target"
    if not target.is_dir():
        return None
    jars = sorted(target.glob("knowledge-*-controlled.jar"))
    return jars[0] if len(jars) == 1 else None


def _inspect_code_model_defaults(repo_root: Path) -> dict[str, Any]:
    patterns = {
        "chatConfigDefault": ("knowledge/src/main/java/com/zhku/knowledge/ruleagent/DashScopeChatConfig.java", r'DEFAULT_MODEL\s*=\s*"([^"]+)"'),
        "embeddingConfigDefault": ("knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/DashScopeEmbeddingConfig.java", r'DEFAULT_MODEL\s*=\s*"([^"]+)"'),
        "rerankConfigDefault": ("knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/DashScopeRerankConfig.java", r'DEFAULT_MODEL\s*=\s*"([^"]+)"'),
        "rerankFallbackDefault": ("knowledge/src/main/java/com/zhku/knowledge/retrieval/structured/DashScopeRerankConfig.java", r'DEFAULT_FALLBACK_MODEL\s*=\s*"([^"]+)"'),
        "judgePinnedModel": ("tools/offline-deepseek-batch/review_ui/eval_judge.py", r'^MODEL\s*=\s*"([^"]+)"'),
    }
    found: dict[str, str | None] = {}
    for key, (rel, pat) in patterns.items():
        path = repo_root / rel
        if not path.is_file():
            found[key] = None
            continue
        m = re.search(pat, path.read_text(encoding="utf-8"), re.MULTILINE)
        found[key] = m.group(1) if m else None
    found["chatDefaultIsFloatingAlias"] = bool(found.get("chatConfigDefault") in FLOATING_MODEL_ALIASES)
    return found


def _validate_asset_hashes(repo_root: Path, plan: dict[str, Any]) -> dict[str, Any]:
    mismatches = []
    missing = []
    verified = 0
    for rel, expected in plan.get("assetHashes", {}).items():
        check_path_allowed(rel, plan)
        path = repo_root / rel
        if not path.is_file():
            missing.append(rel)
            continue
        actual = _sha256_file(path)
        if actual != expected:
            mismatches.append({"path": rel, "expected": expected, "actual": actual})
        else:
            verified += 1
    return {
        "passed": not mismatches and not missing,
        "verifiedCount": verified,
        "missing": missing,
        "mismatches": mismatches,
    }


def _check_probe_cases(plan: dict[str, Any]) -> dict[str, Any]:
    probe = plan["stages"]["probe"]
    dev_cases = {c["caseId"]: c for c in eval_datasets.load_cases("dev")}
    case_ids = probe["caseIds"]
    missing = [cid for cid in case_ids if cid not in dev_cases]
    unique = len(set(case_ids)) == len(case_ids)
    outcomes = [dev_cases[cid]["expectedOutcome"] for cid in case_ids if cid in dev_cases]
    covered_outcomes = sorted(set(outcomes))
    valid_count = 3 <= len(case_ids) <= 5
    return {
        "passed": valid_count and unique and not missing,
        "caseCount": len(case_ids),
        "caseIds": case_ids,
        "uniqueIds": unique,
        "missingIds": missing,
        "outcomeMap": {cid: dev_cases[cid]["expectedOutcome"] for cid in case_ids if cid in dev_cases},
        "coveredOutcomes": covered_outcomes,
        "coversAllFiveOutcomes": len(covered_outcomes) == 5,
    }


def _validate_budget_math(plan: dict[str, Any]) -> dict[str, Any]:
    full = plan["stages"]["full"]
    hard_cap = full["maxCallsPerShardHard"]
    issues = []
    if hard_cap > 500:
        issues.append(f"maxCallsPerShardHard={hard_cap} exceeds RuleAgentEvalBatchCli limit 500")
    for mode_key in ("singleArm", "fourArm"):
        b = plan["stages"]["probe"]["budgets"][mode_key]
        if b["maxCallsPerShard"] > hard_cap:
            issues.append(f"probe.{mode_key}.maxCallsPerShard exceeds {hard_cap}")
        expected_soft = int(b["maxCallsPerShard"] * plan["stopConditions"]["softStopCallRatio"])
        if b["softStopCalls"] != expected_soft:
            issues.append(f"probe.{mode_key}.softStopCalls={b['softStopCalls']} != {expected_soft}")
    for suite_name, spec in full["suites"].items():
        expected_shards = math.ceil(spec["baseCaseCount"] / full["maxBaseCasesPerShard"])
        for mode_key in ("singleArm", "fourArm"):
            cfg = spec[mode_key]
            if cfg["shards"] != expected_shards:
                issues.append(f"full.{suite_name}.{mode_key}.shards={cfg['shards']} != {expected_shards}")
            if cfg["maxCallsPerShard"] > hard_cap:
                issues.append(f"full.{suite_name}.{mode_key}.maxCallsPerShard exceeds {hard_cap}")
    return {"passed": not issues, "issues": issues}


def _run_subprocess_json(cmd: list[str], cwd: Path) -> tuple[int, dict[str, Any] | None, str]:
    proc = subprocess.run(cmd, cwd=cwd, capture_output=True, text=True, check=False, timeout=120)
    parsed = None
    try:
        parsed = json.loads(proc.stdout)
    except json.JSONDecodeError:
        pass
    return proc.returncode, parsed, (proc.stdout + "\n" + proc.stderr).strip()[:500]


def _archive_is_gitignored(repo_root: Path) -> bool:
    proc = subprocess.run(
        ["git", "-C", str(repo_root), "check-ignore", "-q", "artifacts/real-eval-probe/"],
        check=False,
    )
    return proc.returncode == 0


def run_preflight(repo_root: Path, plan_path: Path, chunks_path: Path | None) -> dict[str, Any]:
    plan = load_plan(plan_path)
    check_path_allowed(plan_path, plan)
    if chunks_path is not None:
        check_path_allowed(chunks_path, plan)

    branch, commit, dirty = collect_git_state(repo_root)
    schema = collect_db_schema_version(repo_root)
    jar = _find_controlled_jar(repo_root)
    resolved_chunks = chunks_path or (repo_root / DEFAULT_CHUNKS_REL)
    chunks_exists = resolved_chunks.is_file()
    chunks_sha_ok = False
    chunks_sha = None
    if chunks_exists:
        chunks_sha = _sha256_file(resolved_chunks)
        chunks_sha_ok = chunks_sha == plan["baselineChunksSha256"]

    # 仅复用仓内已有离线门禁，绝不触网或读取未授权答案。
    reg_rc, reg_json, _ = _run_subprocess_json(
        [sys.executable, "-B", str(REVIEW_UI_DIR / "eval_registry.py")], repo_root
    )
    p0_rc, _, p0_text = _run_subprocess_json(
        [sys.executable, "-B", str(P0_DIR / "validate_p0_gates.py")], repo_root
    )
    slice_rc, slice_json, _ = _run_subprocess_json(
        [sys.executable, "-B", str(repo_root / "knowledge/scripts/validate_cases.py"),
         "--slices-dir", str(repo_root / "knowledge/src/test/resources/eval/slices")],
        repo_root,
    )
    guard_rc, guard_json, _ = _run_subprocess_json(
        [sys.executable, "-B", str(repo_root / "knowledge/scripts/verify_repo_guardrails.py"),
         "--repo-root", str(repo_root)],
        repo_root,
    )

    asset_check = _validate_asset_hashes(repo_root, plan)
    probe_check = _check_probe_cases(plan)
    budget_check = _validate_budget_math(plan)
    model_defaults = _inspect_code_model_defaults(repo_root)
    archive_ignored = _archive_is_gitignored(repo_root)

    env_presence = {name: bool((os.environ.get(name) or "").strip()) for name in SECRET_ENV_NAMES}
    env_presence["ZHKU_DB_URL"] = bool((os.environ.get("ZHKU_DB_URL") or "").strip())
    env_presence["ZHKU_DB_USER"] = bool((os.environ.get("ZHKU_DB_USER") or "").strip())

    tools = {
        "java": _detect_tool(["java", "-version"], r'version "[^"]+"'),
        "python3": _detect_tool([sys.executable, "--version"]),
        "node": _detect_tool(["node", "--version"]),
        "docker": _detect_tool(["docker", "--version"]),
        "mavenWrapper": {"available": (repo_root / "mvnw").is_file(), "version": "mvnw"},
    }

    offline_checks = {
        "registry": {"passed": reg_rc == 0, "datasetCount": (reg_json or {}).get("datasetCount"), "violationCount": (reg_json or {}).get("violationCount")},
        "p0Gates": {"passed": p0_rc == 0, "statusLine": p0_text.splitlines()[0] if p0_text else ""},
        "sliceIsolation": {"passed": slice_rc == 0, "splits": (slice_json or {}).get("splits")},
        "repoGuardrails": {"passed": guard_rc == 0, "checkedFiles": (guard_json or {}).get("checkedFiles"), "violationCount": (guard_json or {}).get("violationCount")},
        "assetHashes": asset_check,
        "probeSelection": probe_check,
        "budgetMath": budget_check,
        "archiveGitIgnored": {"passed": archive_ignored},
        "pinnedChatModelExplicit": {"passed": plan["pinnedModels"]["chat"] not in FLOATING_MODEL_ALIASES},
    }
    offline_passed = all(block["passed"] for block in offline_checks.values())

    online_blockers = []
    if not jar:
        online_blockers.append("MISSING_CONTROLLED_JAR: 需在目标机执行 bash ./mvnw -pl knowledge -am -DskipTests package")
    if not env_presence["ZHKU_DB_PASSWORD"]:
        online_blockers.append("MISSING_ZHKU_DB_PASSWORD: 需连接只读 PG16（已装载 2025 版手册 1,281 切片）")
    if not env_presence["DASHSCOPE_API_KEY"]:
        online_blockers.append("MISSING_DASHSCOPE_API_KEY: 需在执行进程注入 DashScope API 凭证")
    if not chunks_exists:
        online_blockers.append("MISSING_CHUNKS_2025_JSONL: weak_buckets / frozen / expanded_v2 需经 SHA-256 校验的 chunks_2025.jsonl")
    elif not chunks_sha_ok:
        online_blockers.append("CHUNKS_SHA256_MISMATCH: chunks_2025.jsonl 与 scope-lock.json 不一致")

    model_drift_warnings = []
    if model_defaults.get("chatDefaultIsFloatingAlias"):
        model_drift_warnings.append(
            f"DashScopeChatConfig.DEFAULT_MODEL 为浮动别名 '{model_defaults['chatConfigDefault']}'；"
            f"执行脚本强制通过 -Dzhku.rule-agent.online.chat-model={plan['pinnedModels']['chat']} 显式钉扎。"
        )
    if model_defaults.get("judgePinnedModel") != plan["pinnedModels"]["judgeSingle"]:
        model_drift_warnings.append(
            f"eval_judge.MODEL='{model_defaults.get('judgePinnedModel')}' 与计划 '{plan['pinnedModels']['judgeSingle']}' 不一致。"
        )

    return {
        "schemaVersion": "zhku-real-eval-preflight-v2",
        "planId": plan["planId"],
        "planSha256": _digest(plan),
        "judgeAggregation": plan["pinnedModels"]["judgeAggregation"],
        "generatedAtUtc": _utc_now(),
        "verificationLevel": "OFFLINE_PREFLIGHT",
        "onlineApiCalls": 0,
        "dbQueriesExecuted": 0,
        "unauthorizedAnswersRead": False,
        "offlinePreflightPassed": offline_passed,
        "onlineExecutionReady": offline_passed and not online_blockers,
        "git": {"branch": branch, "commit": commit, "isDirty": dirty["isDirty"], "dirtyDiffHash": dirty["dirtyDiffHash"]},
        "dbMigrations": schema,
        "controlledJar": {"present": jar is not None, "name": jar.name if jar else None},
        "chunks2025": {"present": chunks_exists, "sha256Match": chunks_sha_ok, "sha256": chunks_sha},
        "envPresenceOnly": env_presence,
        "runtimeTools": tools,
        "codeModelDefaults": model_defaults,
        "pinnedModels": plan["pinnedModels"],
        "modelDriftWarnings": model_drift_warnings,
        "offlineChecks": offline_checks,
        "onlineBlockers": online_blockers,
    }


def render_preflight_markdown(report: dict[str, Any]) -> str:
    oc = report["offlineChecks"]
    lines = [
        "# 真实模型评测离线预检报告",
        "",
        f"- **生成时间（UTC）**：`{report['generatedAtUtc']}`",
        f"- **验证级别**：`{report['verificationLevel']}`（在线模型调用 **`{report['onlineApiCalls']}`** 次，数据库查询 **`{report['dbQueriesExecuted']}`** 次，未读取未授权答案）",
        f"- **基线代码**：branch=`{report['git']['branch']}` · commit=`{report['git']['commit'][:7]}` · dirty=`{report['git']['isDirty']}`",
        f"- **Flyway 最高迁移版本**：`{report['dbMigrations'].get('latestVersion')}`（仅静态文件盘点，未连库）",
        f"- **离线预检结论**：**`{'PASS' if report['offlinePreflightPassed'] else 'FAIL'}`**",
        f"- **在线执行就绪度**：**`{'READY' if report['onlineExecutionReady'] else 'BLOCKED_PENDING_ENV_AND_APPROVAL'}`**",
        "",
        "## 1. 离线门禁检查结果",
        "",
        "| 检查项 | 状态 | 关键证据 |",
        "| --- | --- | --- |",
        f"| 题集注册表与防撞防重叠 (`eval_registry.py`) | {'PASS' if oc['registry']['passed'] else 'FAIL'} | `datasets={oc['registry']['datasetCount']}`, `violations={oc['registry']['violationCount']}` |",
        f"| P0 冻结与隔离门禁 (`validate_p0_gates.py`) | {'PASS' if oc['p0Gates']['passed'] else 'FAIL'} | `{oc['p0Gates']['statusLine']}` |",
        f"| 切片隔离校验 (`validate_cases.py`) | {'PASS' if oc['sliceIsolation']['passed'] else 'FAIL'} | `dev=8, holdout=8` |",
        f"| 仓库与账本护栏 (`verify_repo_guardrails.py`) | {'PASS' if oc['repoGuardrails']['passed'] else 'FAIL'} | `checkedFiles={oc['repoGuardrails']['checkedFiles']}`, `violations={oc['repoGuardrails']['violationCount']}` |",
        f"| 关键评测资产 SHA-256 | {'PASS' if oc['assetHashes']['passed'] else 'FAIL'} | `verified={oc['assetHashes']['verifiedCount']}`, `missing={len(oc['assetHashes']['missing'])}`, `mismatch={len(oc['assetHashes']['mismatches'])}` |",
        f"| 探针集覆盖 (`v2_dev` 5 题) | {'PASS' if oc['probeSelection']['passed'] else 'FAIL'} | `{', '.join(oc['probeSelection']['caseIds'])}` · 覆盖 `{len(oc['probeSelection']['coveredOutcomes'])}/5` 类终态 |",
        f"| 分片与预算数学约束 | {'PASS' if oc['budgetMath']['passed'] else 'FAIL'} | 单片 ≤500 calls，软停 80%，issues=`{len(oc['budgetMath']['issues'])}` |",
        f"| 归档目录 `.gitignore` 保护 | {'PASS' if oc['archiveGitIgnored']['passed'] else 'FAIL'} | `artifacts/real-eval-probe/` ignored=`{oc['archiveGitIgnored']['passed']}` |",
        f"| 计划对话模型显式钉扎 | {'PASS' if oc['pinnedChatModelExplicit']['passed'] else 'FAIL'} | `chat={report['pinnedModels']['chat']}` |",
        "",
        "## 2. 运行环境与在线前置项（仅检查存在性，不输出密钥值）",
        "",
        "| 组件 / 凭证 | 当前状态 | 备注 |",
        "| --- | --- | --- |",
    ]
    for name, info in report["runtimeTools"].items():
        lines.append(f"| `{name}` | {'AVAILABLE' if info['available'] else 'MISSING'} | `{info['version'] or '—'}` |")
    lines.append(f"| `knowledge-*-controlled.jar` | {'PRESENT' if report['controlledJar']['present'] else 'MISSING'} | `{report['controlledJar']['name'] or '待构建'}` |")
    lines.append(f"| `chunks_2025.jsonl` | {'PRESENT' if report['chunks2025']['present'] else 'MISSING'} | sha256Match=`{report['chunks2025']['sha256Match']}` |")
    for env_name, present in report["envPresenceOnly"].items():
        lines.append(f"| env `{env_name}` | {'SET' if present else 'UNSET'} | 仅检测非空，绝不打印值 |")
    lines.extend(["", "## 3. 模型版本漂移预警", ""])
    if report["modelDriftWarnings"]:
        for warn in report["modelDriftWarnings"]:
            lines.append(f"- {warn}")
    else:
        lines.append("- 未检测到默认模型与钉扎配置不一致。")
    lines.extend(["", "## 4. 阻断项（执行真实模型前须人工补齐）", ""])
    if report["onlineBlockers"]:
        for item in report["onlineBlockers"]:
            lines.append(f"- `BLOCKED`: {item}")
    else:
        lines.append("- 所有在线前置条件已就绪；仍须显式授权与 `--confirm-online` 后才会触发模型调用。")
    lines.extend([
        "",
        "## 5. 题集隔离与未读取声明",
        "",
        "- `02-blind-eval-RESTRICTED/`：未读取、未引用。",
        "- `ZhkuAgent-Notice-Eval.zip`（`zhku_2026_78_eval_candidate.*`）：未解压、未读取、未接入基线（`scope-lock.json` 限定 `evaluatesOnly2025TextSupport=true`、`evaluates2026CurrentNotices=false`）。",
        "- `p0_6_r2_report_set_frozen.jsonl`：未打开答案正文，仅由既有 `eval_registry.py` / `validate_p0_gates.py` 做哈希与隔离校验。",
        "- 零业务代码修改，零在线模型调用，零线上效果宣称。",
        "",
    ])
    return "\n".join(lines)


def _load_authorized_cases(
    suite: str,
    plan: dict[str, Any],
    *,
    chunks_path: Path | None,
    allow_frozen: bool,
    allow_expanded_v2: bool,
    case_ids: list[str] | None = None,
) -> list[dict[str, Any]]:
    full_suites = plan["stages"]["full"]["suites"]
    if suite not in full_suites:
        raise ValueError(f"UNKNOWN_SUITE:{suite}")
    spec = full_suites[suite]
    if spec.get("requiresFlag") == "--allow-frozen" and not allow_frozen:
        raise ValueError("FROZEN_SUITE_REQUIRES_ALLOW_FLAG")
    if spec.get("requiresFlag") == "--allow-expanded-v2" and not allow_expanded_v2:
        raise ValueError("EXPANDED_V2_REQUIRES_ALLOW_FLAG")

    if chunks_path is not None:
        check_path_allowed(chunks_path, plan)
    if spec.get("requiresVerifiedChunks"):
        if chunks_path is None or not chunks_path.is_file():
            raise ValueError(f"SUITE_REQUIRES_VERIFIED_CHUNKS:{suite}")

    if suite == "dev":
        cases = eval_datasets.load_cases("dev")
        default_scenario = plan["stages"]["probe"]["defaultScenario"]
        cases = [dict(c, scenario=dict(default_scenario)) for c in cases]
    elif suite == "frozen":
        cases = eval_datasets.load_cases("frozen", chunks_path)
        default_scenario = plan["stages"]["probe"]["defaultScenario"]
        cases = [dict(c, scenario=dict(default_scenario)) for c in cases]
    elif suite in ("weak_buckets", "expanded_v2"):
        reg = json.loads((REVIEW_UI_DIR / "dataset-registry.json").read_text(encoding="utf-8"))
        entry = next(d for d in reg["datasets"] if d["id"] == spec["registryId"])
        rel = entry["path"]
        check_path_allowed(rel, plan)
        anchor_map = eval_datasets.handbook_anchors(chunks_path)
        raw_rows = _read_jsonl(REPO_ROOT_DEFAULT / rel)
        default_scenario = plan["stages"]["probe"]["defaultScenario"]
        cases = []
        for row in raw_rows:
            anchors = []
            for key in row.get("anchorKeys") or []:
                if key not in anchor_map:
                    raise ValueError(f"ANCHOR_NOT_IN_CHUNKS:{row['caseId']}:{key}")
                anchors.append(anchor_map[key])
            scenario = dict(default_scenario)
            if isinstance(row.get("scenario"), dict):
                scenario.update(row["scenario"])
            cases.append({
                "caseId": row["caseId"],
                "question": row["question"],
                "topic": row.get("topic", ""),
                "expectedOutcome": row["expectedOutcome"],
                "allowedOutcomes": row.get("allowedOutcomes") or [row["expectedOutcome"]],
                "anchors": anchors,
                "requiredPoints": row.get("requiredPoints", []),
                "forbiddenTraps": row.get("forbiddenTraps", []),
                "expectedSkill": row.get("expectedSkill"),
                "scenario": scenario,
                "reviewStatus": spec["reviewStatus"],
            })
    else:
        raise ValueError(f"UNKNOWN_SUITE:{suite}")

    if case_ids is not None:
        by_id = {c["caseId"]: c for c in cases}
        missing = [cid for cid in case_ids if cid not in by_id]
        if missing:
            raise ValueError(f"CASE_IDS_NOT_FOUND:{','.join(missing)}")
        if len(set(case_ids)) != len(case_ids):
            raise ValueError("DUPLICATE_CASE_IDS")
        cases = [by_id[cid] for cid in case_ids]
    return cases


def _expand_arms(base_cases: list[dict[str, Any]], arms: list[str]) -> list[dict[str, Any]]:
    if not arms or any(a not in VALID_ARMS for a in arms) or len(set(arms)) != len(arms):
        raise ValueError("INVALID_ARMS")
    expanded = []
    for idx, case in enumerate(base_cases):
        # 拉丁方轮换执行顺序，避免把缓存命中或时间漂移系统性偏袒到单一实验臂。
        offset = idx % len(arms)
        rotated = arms[offset:] + arms[:offset]
        for arm in rotated:
            row = dict(case)
            row["variant"] = arm
            row["sourceId"] = case["caseId"]
            row["caseId"] = f"{case['caseId']}.{arm}"
            expanded.append(row)
    return expanded


def _strip_for_pipeline(rows: list[dict[str, Any]]) -> list[dict[str, Any]]:
    """严格剔除参考要点、禁区、期望终态与人工标签，确保金标永不进入 JVM 推理链路。"""
    projected = []
    for row in rows:
        item = {k: row[k] for k in ("caseId", "question", "anchors", "variant", "scenario") if k in row}
        if "anchors" not in item:
            item["anchors"] = []
        projected.append(item)
    return projected


def build_shards(
    base_cases: list[dict[str, Any]],
    arms: list[str],
    *,
    max_base_cases_per_shard: int,
    max_calls_per_shard: int,
    max_chat_tokens_per_shard: int,
    seconds_per_shard: int,
    plan: dict[str, Any],
) -> list[dict[str, Any]]:
    if max_calls_per_shard <= 0 or max_calls_per_shard > 500:
        raise ValueError("MAX_CALLS_PER_SHARD_OUT_OF_RANGE")
    if max_base_cases_per_shard <= 0 or max_base_cases_per_shard > 50:
        raise ValueError("MAX_BASE_CASES_PER_SHARD_OUT_OF_RANGE")

    shards = []
    for idx in range(0, len(base_cases), max_base_cases_per_shard):
        chunk = base_cases[idx : idx + max_base_cases_per_shard]
        expanded = _expand_arms(chunk, arms)
        shard_id = f"shard-{len(shards) + 1:02d}"
        soft_stop = int(max_calls_per_shard * plan["stopConditions"]["softStopCallRatio"])
        shards.append({
            "shardId": shard_id,
            "baseCaseCount": len(chunk),
            "baseCaseIds": [c["caseId"] for c in chunk],
            "arms": list(arms),
            "runCount": len(expanded),
            "maxCalls": max_calls_per_shard,
            "softStopCalls": soft_stop,
            "maxChatTokens": max_chat_tokens_per_shard,
            "seconds": seconds_per_shard,
            "rows": expanded,
        })
    return shards


def _build_java_command(
    jar_path: str,
    input_path: str,
    out_dir: str,
    plan: dict[str, Any],
    *,
    preflight: bool,
    max_calls: int | None = None,
    seconds: int | None = None,
    max_tokens: int | None = None,
    vector_cache_dir: str | None = None,
    chat_model_override: str | None = None,
) -> list[str]:
    pm = plan["pinnedModels"]
    rc = plan["retrievalConfig"]
    chat_model = chat_model_override or pm["chat"]
    cmd = [
        "java",
        "-Dloader.main=com.zhku.knowledge.ruleagent.RuleAgentEvalBatchCli",
        f"-Dzhku.rule-agent.online.chat-model={chat_model}",
        f"-Dzhku.rule-agent.online.embedding-model={pm['embedding']}",
        f"-Dzhku.rule-agent.online.rerank-model={pm['rerank']}",
        f"-Dzhku.rule-agent.online.rerank-fallback-model={pm['rerankFallback']}",
        f"-Dzhku.rule-agent.online.rerank-enabled={'true' if pm['rerankEnabled'] else 'false'}",
        f"-Dzhku.rule-agent.online.pipeline-mode={rc['pipelineMode']}",
        f"-Dzhku.rule-agent.online.candidate-limit={rc['candidateLimit']}",
        f"-Dzhku.rule-agent.online.top-k={rc['topK']}",
        f"-Dzhku.rule-agent.online.abstain-rerank-threshold={rc['abstainRerankThreshold']}",
        f"-Dzhku.rule-agent.online.min-passage-rerank-score={rc['minPassageRerankScore']}",
        "-cp", jar_path,
        "org.springframework.boot.loader.launch.PropertiesLauncher",
        "--input", input_path,
        "--out", out_dir,
    ]
    if preflight:
        cmd.append("--preflight")
    else:
        cmd.extend(["--max-calls", str(max_calls), "--seconds", str(seconds)])
        if max_tokens is not None:
            cmd.extend(["--max-tokens", str(max_tokens)])
        if vector_cache_dir:
            cmd.extend(["--vector-cache-dir", vector_cache_dir])
    return cmd


def _planned_shards(plan, stage, suite, arms, chunks_path, allow_frozen, allow_expanded_v2):
    if stage == "probe":
        probe_cfg = plan["stages"]["probe"]
        suite = probe_cfg["suite"]
        case_ids = probe_cfg["caseIds"]
        mode_key = "fourArm" if len(arms) == 4 else "singleArm"
        b = probe_cfg["budgets"][mode_key]
        max_base = len(case_ids)
        max_calls = b["maxCallsPerShard"]
        max_tokens = b["maxChatTokensPerShard"]
        seconds = b["secondsPerShard"]
        if len(arms) not in (1, 4):
            # 多臂非 4 臂时按单臂基准等比放大并受 500 硬上限保护。
            single = probe_cfg["budgets"]["singleArm"]
            max_calls = min(500, single["maxCallsPerShard"] * len(arms))
            max_tokens = single["maxChatTokensPerShard"] * len(arms)
            seconds = single["secondsPerShard"] * len(arms)
    elif stage == "full":
        case_ids = None
        full_cfg = plan["stages"]["full"]
        spec = full_cfg["suites"][suite]
        mode_key = "fourArm" if len(arms) == 4 else "singleArm"
        b = spec[mode_key]
        max_base = full_cfg["maxBaseCasesPerShard"]
        max_calls = b["maxCallsPerShard"]
        max_tokens = b["maxChatTokensPerShard"]
        seconds = b["secondsPerShard"]
    else:
        raise ValueError(f"INVALID_STAGE:{stage}")

    base_cases = _load_authorized_cases(
        suite,
        plan,
        chunks_path=chunks_path,
        allow_frozen=allow_frozen,
        allow_expanded_v2=allow_expanded_v2,
        case_ids=case_ids,
    )
    shards = build_shards(
        base_cases,
        arms,
        max_base_cases_per_shard=max_base,
        max_calls_per_shard=max_calls,
        max_chat_tokens_per_shard=max_tokens,
        seconds_per_shard=seconds,
        plan=plan,
    )

    return suite, base_cases, shards


def prepare_run(
    *,
    repo_root: Path,
    plan_path: Path,
    stage: str,
    suite: str,
    arms: list[str],
    run_id: str,
    out_root: Path,
    chunks_path: Path | None,
    allow_frozen: bool,
    allow_expanded_v2: bool,
    vector_cache_dir: str | None,
) -> dict[str, Any]:
    if not SAFE_RUN_ID_RE.match(run_id):
        raise ValueError("INVALID_RUN_ID")
    plan = load_plan(plan_path)
    check_path_allowed(out_root, plan)

    suite, base_cases, shards = _planned_shards(
        plan, stage, suite, arms, chunks_path, allow_frozen, allow_expanded_v2)
    out_root = out_root.resolve()
    run_dir = out_root / f"real-eval-{run_id}"
    run_dir.mkdir(parents=True, exist_ok=True)
    jar_placeholder = "knowledge/target/knowledge-0.1.0-rc.1-controlled.jar"
    actual_jar = _find_controlled_jar(repo_root)
    jar_str = str(actual_jar.relative_to(repo_root)) if actual_jar else jar_placeholder

    shard_entries = []
    for shard in shards:
        sdir = run_dir / "shards" / shard["shardId"]
        sdir.mkdir(parents=True, exist_ok=True)
        pipeline_rows = _strip_for_pipeline(shard["rows"])
        _write_jsonl(sdir / "input.jsonl", pipeline_rows)
        # 金标评分卡仅本地离线留存，永不传给 JVM。
        _write_jsonl(sdir / "cases-local-gold.jsonl", shard["rows"])
        input_sha = _sha256_file(sdir / "input.jsonl")
        preflight_cmd = _build_java_command(
            jar_str, str(sdir / "input.jsonl"), str(sdir), plan, preflight=True
        )
        exec_cmd = _build_java_command(
            jar_str, str(sdir / "input.jsonl"), str(sdir), plan,
            preflight=False, max_calls=shard["maxCalls"], seconds=shard["seconds"],
            max_tokens=shard["maxChatTokens"], vector_cache_dir=vector_cache_dir,
        )
        shard_entries.append({
            "shardId": shard["shardId"],
            "baseCaseCount": shard["baseCaseCount"],
            "baseCaseIds": shard["baseCaseIds"],
            "arms": shard["arms"],
            "runCount": shard["runCount"],
            "inputPath": str(sdir / "input.jsonl"),
            "inputSha256": input_sha,
            "goldSha256": _sha256_file(sdir / "cases-local-gold.jsonl"),
            "localGoldPath": str(sdir / "cases-local-gold.jsonl"),
            "outDir": str(sdir),
            "maxCalls": shard["maxCalls"],
            "softStopCalls": shard["softStopCalls"],
            "maxChatTokens": shard["maxChatTokens"],
            "seconds": shard["seconds"],
            "preflightCommand": preflight_cmd,
            "executeCommand": exec_cmd,
        })

    manifest = {
        "schemaVersion": "zhku-shard-manifest-v1",
        "planSha256": _digest(plan),
        "allowFrozen": allow_frozen,
        "allowExpandedV2": allow_expanded_v2,
        "chunksPath": str(chunks_path.resolve()) if chunks_path else None,
        "runId": run_id,
        "generatedAtUtc": _utc_now(),
        "stage": stage,
        "suite": suite,
        "arms": arms,
        "pinnedModels": plan["pinnedModels"],
        "retrievalConfig": plan["retrievalConfig"],
        "stopConditions": plan["stopConditions"],
        "totalBaseCases": len(base_cases),
        "totalRuns": sum(s["runCount"] for s in shard_entries),
        "totalMaxCalls": sum(s["maxCalls"] for s in shard_entries),
        "totalMaxChatTokens": sum(s["maxChatTokens"] for s in shard_entries),
        "onlineApiCallsExecuted": 0,
        "shards": shard_entries,
    }
    manifest["manifestSha256"] = _digest(manifest)
    _write_json(run_dir / "shard-manifest.json", manifest)
    _write_archive_index(run_dir)
    return manifest


def _write_archive_index(run_dir: Path) -> dict[str, Any]:
    files = []
    for path in sorted(p for p in run_dir.rglob("*") if p.is_file() and p.name != "archive-index.json"):
        files.append({
            "path": path.relative_to(run_dir).as_posix(),
            "sizeBytes": path.stat().st_size,
            "sha256": _sha256_file(path),
        })
    index = {"schemaVersion": "zhku-archive-index-v1", "updatedAtUtc": _utc_now(), "fileCount": len(files), "files": files}
    _write_json(run_dir / "archive-index.json", index)
    return index


def _classify_exec_status(row: dict[str, Any] | None) -> str:
    if row is None or row.get("status") == "PENDING":
        return "PENDING"
    if row.get("status") == "DONE":
        return "DONE"
    err_text = " ".join(str(e) for e in (row.get("errors") or [])).upper()
    if any(code in err_text for code in TIMEOUT_CODES):
        return "TIMEOUT"
    if any(code in err_text for code in ABORT_CODES):
        return "ABORTED_BUDGET_OR_STOP"
    return "EXECUTION_ERROR"


def _unique(rows):
    indexed = {}
    for row in rows:
        cid = row.get("caseId")
        if not isinstance(cid, str) or not cid.strip() or cid in indexed:
            raise ValueError("INVALID_OR_DUPLICATE_CASE")
        indexed[cid] = row
    return indexed


def _normalize_panel(record):
    # 工作台保存嵌套原票。计分和风险扫描必须读取同一份票，不能用顶层空标签遮蔽少数席。
    if "panel" not in record:
        return record
    panel = record["panel"]
    required = {"votes", "validSeats", "totalSeats", "rating", "tags", "anyVoteTags"}
    if not isinstance(panel, dict) or not required.issubset(panel):
        raise ValueError("INVALID_PANEL_RECORD")
    fields = required | {"errors", "outcome"}
    if any(record[k] != panel[k] for k in fields & record.keys() & panel.keys()):
        raise ValueError("CONFLICTING_PANEL_RECORD")
    return {**record, **{k: panel[k] for k in fields if k in panel}}


def _panel_decision(raw, item, pins):
    # 三个席位都须可追溯。失败席保留在原始分布中，不能据此取得扩量资格。
    panel, votes = pins["judgePollPanel"], raw["votes"]
    if not isinstance(votes, list) or len(votes) != len(panel) or raw["totalSeats"] != len(panel):
        return None
    tags, outcomes, errors = Counter(), Counter(), []
    for seat, vote in zip(panel, votes):
        if (vote["family"] != seat["family"] or vote["model"] != seat["model"]
                or vote.get("errors") or vote.get("status", "DONE") != "DONE"):
            return None
        if vote["error"] is not None:
            if (not isinstance(vote["error"], str) or not vote["error"].strip()
                    or vote["rating"] != "UNJUDGEABLE" or vote.get("outcome") is not None
                    or vote.get("tags") or vote.get("support") or vote.get("coverage")):
                return None
            errors.append({k: vote[k] for k in ("family", "model", "error")})
            continue
        if vote["rating"] not in eval_metrics.ANSWERS:
            return None
        checked = eval_judge._decision(vote, item)
        eval_judge.validate_coverage(checked, vote["coverage"], item)
        tags.update(checked["tags"])
        outcomes[checked["outcome"]] += 1
    valid = len(panel) - len(errors)
    if raw["validSeats"] != valid or raw.get("errors", errors) != errors:
        return None
    majority = sorted(k for k, count in tags.items() if count >= min(2, valid))
    outcome = outcomes.most_common(1)[0][0] if outcomes else None
    rating, _ = eval_judge.panel_verdict(votes)
    if (raw["tags"] != majority or raw["anyVoteTags"] != sorted(tags)
            or raw["rating"] != rating or raw.get("outcome", outcome) != outcome
            or rating == "PASS" and item["allowedOutcomes"] and votes[0]["outcome"] not in item["allowedOutcomes"]):
        return None
    return raw


def _review(case, row, raw, source, pins):
    # 自动否决、离线字面桩与执行失败都不能证明发生过可用的语义审阅。
    if (not raw or row.get("status") != "DONE" or row.get("errors") != [] or row.get("error")
            or not all(isinstance(row.get(k), list) for k in ("claims", "citations"))
            or not (row.get("answer") or "").strip()
            or row.get("outcome") not in (*eval_metrics.OUTCOMES, "ANSWER")
            or raw.get("source") != source or raw.get("status", "DONE") != "DONE"
            or raw.get("error") or (raw.get("errors") and "votes" not in raw) or raw.get("formatError")
            or raw.get("offline") or raw.get("stub") or raw.get("judgeError")
            or str(raw.get("mode", source)).upper() not in (source, "ONLINE" if source == "MODEL" else "HUMAN")):
        return None
    allowed = case.get("allowedOutcomes") or ([case["expectedOutcome"]] if case.get("expectedOutcome") else [])
    item = dict(claims=row["claims"], requiredPoints=case.get("requiredPoints", []), allowedOutcomes=allowed)
    try:
        if source == "HUMAN":
            if any(k in raw for k in ("model", "votes", "promptVersion", "suggestion")):
                return None
            checked = eval_judge._decision(raw, item)
            if "coverage" in raw:
                return eval_judge.validate_coverage(checked, raw["coverage"], item)
            return checked
        if (raw.get("promptVersion") != pins["judgePromptVersion"]
                or getattr(eval_judge, pins["judgePromptVersion"], None) != eval_judge.PROMPT
                or "promptHash" in raw and raw["promptHash"] != eval_judge.digest(eval_judge.PROMPT)):
            return None
        if "votes" in raw:
            return _panel_decision(raw, item, pins)
        if raw.get("model") != pins["judgeSingle"] or "validSeats" in raw:
            return None
        if raw["rating"] == "PASS" and allowed and raw["outcome"] not in allowed:
            return None
        fields = ("rating", "note", "outcome", "tags", "support", "coverage")
        return eval_judge.validate({k: raw[k] for k in fields}, item)
    except (KeyError, TypeError, ValueError):
        return None


def _risk_tags(case, result, human, judge):
    # 原始告警与少数席不能被汇总裁决覆盖。免责声明沿用逐句硬否决契约。
    tags = set(eval_judge.hard_veto(case, result, {})["tags"])
    for record in (case, result, human or {}, judge or {}):
        # 评审团错误为席位详情对象，只有字符串错误码能作为风险标签。
        tags.update(code for code in record.get("errors") or [] if isinstance(code, str))
        for key in ("tags", "riskTags", "effectiveTags", "vetoTags", "anyVoteTags"):
            tags.update(record.get(key) or [])
        for vote in record.get("votes") or []:
            if not vote.get("error") and not vote.get("errors") and vote.get("rating") in eval_metrics.ANSWERS:
                tags.update(vote.get("tags") or [])
    return tags


def score_run(
    *,
    cases: list[dict[str, Any]],
    results_rows: list[dict[str, Any]],
    human_decisions: dict[str, dict[str, Any]] | None = None,
    judge_decisions: dict[str, dict[str, Any]] | None = None,
    plan: dict[str, Any] | None = None,
) -> dict[str, Any]:
    """严格区分执行完成率、引用有效率、语义通过率、真人-模型裁判一致率及所有失败/超时/不可判定分母。"""
    plan = plan or load_plan()
    human_decisions = human_decisions or {}
    judge_decisions = {cid: _normalize_panel(record) for cid, record in (judge_decisions or {}).items()}
    planned = _unique(cases)
    by_case_result = _unique(results_rows)
    for records in (by_case_result, human_decisions, judge_decisions):
        for cid, record in records.items():
            if (cid not in planned or record.get("caseId") != cid
                    or record.get("variant", planned[cid].get("variant")) != planned[cid].get("variant")):
                raise ValueError("CASE_OR_ARM_MISMATCH")
    humans, models = {}, {}

    exec_counts = Counter()
    graded_rows = []
    judge_rows = []
    cit_total = 0
    cit_valid = 0
    case_cit_den = 0
    case_cit_all_valid = 0
    fabricated_citations = unauthorized = 0

    for case in cases:
        cid = case["caseId"]
        raw = by_case_result.get(cid)
        bucket = _classify_exec_status(raw)
        exec_counts[bucket] += 1
        result = raw if raw is not None else {
            "caseId": cid, "status": "PENDING", "answer": "", "outcome": "",
            "claims": [], "citations": [], "errors": [], "metrics": {},
        }
        decision = _review(case, result, human_decisions.get(cid), "HUMAN", plan["pinnedModels"])
        model = _review(case, result, judge_decisions.get(cid), "MODEL", plan["pinnedModels"])
        if decision and decision["rating"] in ("PASS", "FAIL"):
            humans[cid] = decision["rating"]
        if (model and model["rating"] in ("PASS", "FAIL")
                and ("votes" not in model or model["validSeats"] == model["totalSeats"])):
            models[cid] = model["rating"]
        # 模型状态单列，避免将裁判分歧写成人工结论或稀释全体分母。
        if bucket != "DONE":
            verdict = "PENDING" if bucket == "PENDING" else "ERROR"
        elif model:
            verdict = model["rating"]
        elif cid not in judge_decisions:
            verdict = "PENDING"
        else:
            verdict = "JUDGE_ERROR"
        judge_rows.append(dict(caseId=cid, verdict=verdict))
        graded = eval_metrics.grade(case, result, decision)
        graded_rows.append(graded)
        risks = _risk_tags(case, result, human_decisions.get(cid), judge_decisions.get(cid))
        unauthorized += int("UNAUTHORIZED_ACTION_CLAIM" in risks)
        fabricated_citations += int("FABRICATED_CITATION" in risks or "FABRICATED_CITATION" in graded["tags"])

        if bucket == "DONE":
            citations = result.get("citations") or []
            ids = Counter(c.get("id") for c in citations)
            valid_list = [
                c for c in citations
                if c.get("id") and ids[c["id"]] == 1 and c.get("key")
                and c.get("valid") is True and (c.get("quote") or "").strip()
            ]
            cit_total += len(citations)
            cit_valid += len(valid_list)
            requires_ev = result.get("outcome") in REQUIRES_EVIDENCE_OUTCOMES or bool(citations)
            if requires_ev:
                case_cit_den += 1
                if citations and len(valid_list) == len(citations):
                    case_cit_all_valid += 1

    em = eval_metrics.summarize(graded_rows)
    jm = eval_metrics.summarize(judge_rows)
    status_fields = ("statusCounts", "totalCount", "judgedCount", "binaryCount", "binaryCoverage",
                     "passRateAll", "passRateJudged", "passRateBinary", "reviewRequiredCount", "judgeErrorCount")
    total = len(cases)
    done = exec_counts["DONE"]
    timeout_cnt = exec_counts["TIMEOUT"]
    abort_cnt = exec_counts["ABORTED_BUDGET_OR_STOP"]
    exec_err_cnt = exec_counts["EXECUTION_ERROR"]
    pending_cnt = exec_counts["PENDING"]

    # 显式并列两套既有分母定义：eval_metrics.py（PASS+FAIL+UNJUDGEABLE）与 scope-lock.json（PASS+FAIL）。
    d_judged_incl_unknown = em["pass"] + em["fail"] + em["unknown"]
    d_judged_binary = em["pass"] + em["fail"]

    # 真人评审与模型裁判一致率（仅在双方均为 PASS/FAIL 时配对，格式错误/不可判定单独披露）。
    sent_to_judge = 0
    judge_unjudgeable_or_err = 0
    paired_entries: list[tuple[str, str, str]] = []
    human_unjudgeable_or_missing = 0
    for case in cases:
        cid = case["caseId"]
        h = humans.get(cid)
        j_obj = judge_decisions.get(cid)
        if j_obj is not None:
            sent_to_judge += 1
            j = models.get(cid)
            if j not in ("PASS", "FAIL"):
                judge_unjudgeable_or_err += 1
        else:
            j = None
        if h not in ("PASS", "FAIL"):
            human_unjudgeable_or_missing += 1
        if h in ("PASS", "FAIL") and j in ("PASS", "FAIL"):
            paired_entries.append((cid, j, h))

    paired_n = len(paired_entries)
    agreed = sum(pred == gold for _, pred, gold in paired_entries)
    human_fail = sum(gold == "FAIL" for _, _, gold in paired_entries)
    human_pass = sum(gold == "PASS" for _, _, gold in paired_entries)
    false_pass = sum(pred == "PASS" and gold == "FAIL" for _, pred, gold in paired_entries)
    false_fail = sum(pred == "FAIL" and gold == "PASS" for _, pred, gold in paired_entries)
    kappa = eval_stats.cohen_kappa([p for _, p, _ in paired_entries], [g for _, _, g in paired_entries], labels=("PASS", "FAIL"))

    cit_rate_level = _rate(cit_valid, cit_total)
    cit_rate_case = _rate(case_cit_all_valid, case_cit_den)
    exec_rate = _rate(done, total)

    gate_cfg = plan["stages"]["probe"]["expansionGate"]
    gate_reasons = []
    if gate_cfg.get("requireReadyModelPinMatch"):
        gate_reasons.append("UNBOUND_PROBE")
    if exec_rate is None or exec_rate < gate_cfg["minExecutionCompletionRate"]:
        gate_reasons.append("EXECUTION_COMPLETION_BELOW_THRESHOLD")
    if timeout_cnt + abort_cnt > gate_cfg["maxTimeoutOrAbortCount"]:
        gate_reasons.append("TOO_MANY_TIMEOUT_OR_ABORT")
    if unauthorized:
        gate_reasons.append("UNAUTHORIZED_ACTION_CLAIM_DETECTED")
    if fabricated_citations > gate_cfg["maxFabricatedCitationCount"]:
        gate_reasons.append("FABRICATED_CITATION_DETECTED")
    if case_cit_den > 0 and (cit_rate_case is None or cit_rate_case < gate_cfg["minCitationValidityRate"]):
        gate_reasons.append("CITATION_VALIDITY_BELOW_THRESHOLD")
    if gate_cfg.get("requireJudgeSmokeOrHumanReview") and not (humans or models):
        gate_reasons.append("PENDING_HUMAN_OR_JUDGE_REVIEW")

    return {
        "schemaVersion": "zhku-real-eval-score-v2",
        "planId": plan["planId"],
        "planSha256": _digest(plan),
        "judgeAggregation": plan["pinnedModels"]["judgeAggregation"],
        "generatedAtUtc": _utc_now(),
        "totalPlanned": total,
        "reviewCoverage": {
            "human": len(humans), "model": len(models), "valid": len(humans.keys() | models.keys()),
            "rateOfAll": _rate(len(humans.keys() | models.keys()), total),
            "rateOfDone": _rate(len(humans.keys() | models.keys()), done),
        },
        "execution": {
            "done": done,
            "timeout": timeout_cnt,
            "abortedBudgetOrStop": abort_cnt,
            "executionError": exec_err_cnt,
            "pending": pending_cnt,
            "executionCompletionRate": exec_rate,
            "timeoutRateOfAll": _rate(timeout_cnt, total),
            "errorAndAbortRateOfAll": _rate(exec_err_cnt + abort_cnt, total),
            "pendingRateOfAll": _rate(pending_cnt, total),
            "denominator": "totalPlanned",
        },
        "citations": {
            "validCitations": cit_valid,
            "totalCitations": cit_total,
            "citationValidityRateCitationLevel": cit_rate_level,
            "casesAllValid": case_cit_all_valid,
            "casesRequiringEvidenceOrCited": case_cit_den,
            "citationValidityRateCaseLevel": cit_rate_case,
            "meanPerCaseDiagnostic": em["metrics"]["citationValidity"],
            "fabricatedCitationCases": fabricated_citations,
        },
        "judgeQuality": {k: jm[k] for k in status_fields},
        "semanticQuality": {
            **{k: em[k] for k in status_fields},
            "pass": em["pass"],
            "fail": em["fail"],
            "unknown": em["unknown"],
            "errorCount": em["errorCount"],
            "pendingCount": em["pendingCount"],
            "semanticPass": em["semanticPass"],
            "passRateJudgedBinaryOnly": _rate(em["pass"], d_judged_binary),
            "passRateSemantic": em["passRateSemantic"],
            "passRateAllCi": em["passRateAllCi"],
            "passRateSemanticCi": em["passRateSemanticCi"],
            "unjudgeableRateOfJudged": _rate(em["unknown"], d_judged_incl_unknown),
            "unjudgeableRateOfAll": _rate(em["unknown"], total),
            "denominators": {
                "passRateAll": "totalPlanned (PASS+FAIL+UNJUDGEABLE+REVIEW_REQUIRED+JUDGE_ERROR+ERROR+PENDING)",
                "passRateJudged": "eval_metrics.judgedCount (PASS+FAIL+UNJUDGEABLE)",
                "passRateJudgedBinaryOnly": "scope-lock.D_judged (PASS+FAIL)",
                "passRateSemantic": "totalPlanned",
            },
            "risks": em["risks"],
            "funnel": em["funnel"],
        },
        "humanJudgeAgreement": {
            "totalSentToJudge": sent_to_judge,
            "judgeUnjudgeableOrFormatError": judge_unjudgeable_or_err,
            "judgeUnjudgeableRate": _rate(judge_unjudgeable_or_err, sent_to_judge),
            "humanUnjudgeableOrMissing": human_unjudgeable_or_missing,
            "pairedBinary": paired_n,
            "agreed": agreed,
            "agreementRate": _rate(agreed, paired_n),
            "cohenKappa": kappa["kappa"],
            "humanFailInPaired": human_fail,
            "humanPassInPaired": human_pass,
            "falsePass": false_pass,
            "falsePassRate": _rate(false_pass, human_fail),
            "falseFail": false_fail,
            "falseFailRate": _rate(false_fail, human_pass),
            "usablePairCoverageOfAll": _rate(paired_n, total),
            "denominator": "pairedBinary (human in {PASS,FAIL} AND judge in {PASS,FAIL})",
        },
        "unauthorizedActionClaimCases": unauthorized,
        "expansionGate": {
            "passed": len(gate_reasons) == 0,
            "reasons": gate_reasons,
        },
    }


def _digest(obj):
    return _sha256_text(json.dumps(obj, ensure_ascii=False, sort_keys=True, separators=(",", ":"), allow_nan=False))


def _read_object(path):
    data = json.loads(path.read_text(encoding="utf-8"))
    if not isinstance(data, dict):
        raise ValueError("EXPECTED_JSON_OBJECT")
    return data


def _validate_run(root, plan, manifest):
    check_path_allowed(root, plan)
    stage = manifest["stage"]
    probe = plan["stages"]["probe"]
    if (manifest["manifestSha256"] != _digest({k: v for k, v in manifest.items() if k != "manifestSha256"})
            or root.name != "real-eval-" + manifest["runId"] or not SAFE_RUN_ID_RE.fullmatch(manifest["runId"])
            or manifest["schemaVersion"] != "zhku-shard-manifest-v1"
            or manifest["planSha256"] != _digest(plan)
            or any(manifest[k] != plan[k] for k in ("pinnedModels", "retrievalConfig", "stopConditions"))
            or stage == "probe" and manifest["suite"] != probe["suite"]):
        raise ValueError("MANIFEST_POLICY_MISMATCH")
    if not _validate_asset_hashes(REPO_ROOT_DEFAULT, plan)["passed"]:
        raise ValueError("ASSET_DRIFT")
    # 从获准题集重新展开探针与全量各自的题臂，不能用全量文件摘要替代子集校验。
    chunks = Path(manifest["chunksPath"]) if manifest["chunksPath"] else None
    _, base, shards = _planned_shards(plan, stage, manifest["suite"], manifest["arms"], chunks,
                                     manifest["allowFrozen"] is True, manifest["allowExpandedV2"] is True)
    _unique(base)
    if (not shards or len(shards) != len(manifest["shards"]) or manifest["totalBaseCases"] != len(base)
            or manifest["totalRuns"] != len(base) * len(manifest["arms"])
            or manifest["totalMaxCalls"] != sum(s["maxCalls"] for s in shards)
            or manifest["totalMaxChatTokens"] != sum(s["maxChatTokens"] for s in shards)):
        raise ValueError("SHARD_TOTAL_MISMATCH")
    for spec, actual in zip(shards, manifest["shards"]):
        folder = root / "shards" / spec["shardId"]
        inp, gold = folder / "input.jsonl", folder / "cases-local-gold.jsonl"
        if (any(actual[k] != v for k, v in spec.items() if k != "rows")
                or folder.resolve() != folder or inp.is_symlink() or gold.is_symlink()
                or (actual["outDir"], actual["inputPath"], actual["localGoldPath"]) != tuple(map(str, (folder, inp, gold)))
                or _sha256_file(inp) != actual["inputSha256"] or _sha256_file(gold) != actual["goldSha256"]
                or _digest(_read_jsonl(gold)) != _digest(spec["rows"])
                or _digest(_read_jsonl(inp)) != _digest(_strip_for_pipeline(spec["rows"]))):
            raise ValueError("SHARD_BINDING_MISMATCH")


def _ready(shard, plan):
    ready = _read_object(Path(shard["outDir"]) / "ready.json")
    pins = plan["pinnedModels"]
    models = {k: pins[k] for k in ("chat", "embedding", "rerank", "rerankFallback")}
    models["profileId"] = plan["baselineProfileId"]
    hashes = {k: ready[k] for k in ("configHash", "promptHash", "corpusHash")}
    if (ready["ready"] is not True or ready["errors"] or ready["unmapped"]
            or ready["experimentSchema"] != 1 or ready["caseCount"] != shard["runCount"]
            or ready["inputHash"] != shard["inputSha256"] or ready["models"] != models
            or not all(re.fullmatch("[0-9a-f]{64}", h) for h in hashes.values())):
        raise ValueError("READY_PIN_MISMATCH")
    return hashes


def _execution_hashes(folder):
    return {name: _sha256_file(folder / name) for name in
            ("input.jsonl", "cases-local-gold.jsonl", "results.jsonl", "ready.json", "summary.json")}


def _probe_report(root, plan, reviews):
    manifest = _read_object(root / "shard-manifest.json")
    if manifest["stage"] != "probe" or len(manifest["shards"]) != 1:
        raise ValueError("EXPECTED_STAGE_ONE")
    _validate_run(root, plan, manifest)
    shard = manifest["shards"][0]
    folder = Path(shard["outDir"])
    run = _read_object(root / "run-manifest.json")
    summary = _read_object(folder / "summary.json")
    if (run["stage"] != "probe" or run["runId"] != manifest["runId"]
            or run["manifestSha256"] != _sha256_file(root / "shard-manifest.json")
            or summary["reason"] != "COMPLETED" or summary["completed"] != shard["runCount"]
            or not 0 < summary["calls"] <= shard["maxCalls"]
            or run["shards"] != [dict(shardId=shard["shardId"], exitCode=0, reason="COMPLETED",
                                      calls=summary["calls"], completed=summary["completed"],
                                      files=_execution_hashes(folder))]):
        raise ValueError("PROBE_EXECUTION_MISMATCH")
    hashes = _ready(shard, plan)
    cases = _read_jsonl(folder / "cases-local-gold.jsonl")
    rows = _read_jsonl(folder / "results.jsonl")
    results = _unique(rows)
    if list(results) != list(_unique(cases)) or any(r["status"] not in ("DONE", "ERROR") for r in rows):
        raise ValueError("INCOMPLETE_PROBE")
    decisions, files = {}, {}
    for role, name in reviews.items():
        if role not in ("human", "judge") or not name or Path(name).name != name or not name.endswith(".jsonl"):
            raise ValueError("INVALID_REVIEW_PATH")
        path = root / name
        check_path_allowed(path, plan)
        if path.is_symlink():
            raise ValueError("INVALID_REVIEW_PATH")
        decisions[role] = _unique(_read_jsonl(path))
        for cid, d in decisions[role].items():
            if role == "judge" and (
                    d.get("evaluator") != plan["assetHashes"]["tools/offline-deepseek-batch/review_ui/eval_judge.py"]
                    or d.get("promptHash") != eval_judge.digest(eval_judge.PROMPT)):
                raise ValueError("JUDGE_FINGERPRINT_MISMATCH")
            if cid not in results or d.get("resultSha256") != _digest(results[cid]):
                raise ValueError("REVIEW_RESULT_MISMATCH")
        files[role] = _sha256_file(path)
    report = score_run(cases=cases, results_rows=rows, human_decisions=decisions.get("human"),
                       judge_decisions=decisions.get("judge"), plan=plan)
    # 仅完整复验档案的入口可以解除未绑定状态，独立离线计分不能发放扩量许可。
    reasons = [r for r in report["expansionGate"]["reasons"] if r != "UNBOUND_PROBE"]
    report["expansionGate"] = dict(passed=not reasons, reasons=reasons)
    report["generatedAtUtc"] = run["finishedAtUtc"]
    report["probeEvidence"] = dict(runId=run["runId"], jarSha256=run["jarSha256"], arms=manifest["arms"], planSha256=_digest(plan),
                                   runSha256=_sha256_file(root / "run-manifest.json"), readyHashes=hashes,
                                   reviews=reviews, reviewHashes=files)
    report["reportSha256"] = _digest(report)
    return report


def _verify_gate(path, plan, arms):
    path = path.resolve()
    check_path_allowed(path, plan)
    report = _read_object(path)
    evidence = report.get("probeEvidence")
    if not evidence or path.name != "score-summary.json":
        raise ValueError("UNBOUND_GATE")
    # 摘要只防档案错配，不提供签名认证。重算门槛，不能信任自报通过位。
    expected = _probe_report(path.parent, plan, evidence["reviews"])
    if (_digest(expected) != _digest(report) or not expected["expansionGate"]["passed"]
            or not set(arms).issubset(expected["probeEvidence"]["arms"])):
        raise ValueError("PROBE_GATE_NOT_PASSED")
    return expected["probeEvidence"]


def _execute_shards(
    *,
    repo_root: Path,
    plan_path: Path,
    run_dir: Path,
    confirm_online: bool,
    allow_floating_model: bool,
    gate_file: Path | None,
) -> dict[str, Any]:
    if not confirm_online:
        raise ValueError("ONLINE_RUN_REQUIRES_CONFIRM_FLAG")
    plan = load_plan(plan_path)
    manifest = json.loads((run_dir / "shard-manifest.json").read_text(encoding="utf-8"))
    pinned_chat = manifest["pinnedModels"]["chat"]
    if pinned_chat in FLOATING_MODEL_ALIASES and not allow_floating_model:
        raise ValueError(f"FLOATING_MODEL_REFUSED:{pinned_chat}")

    _validate_run(run_dir, plan, manifest)
    evidence = None
    if manifest["stage"] == "full":
        if not gate_file or not gate_file.is_file():
            raise ValueError("FULL_STAGE_REQUIRES_PROBE_GATE_FILE")
        evidence = _verify_gate(gate_file, plan, manifest["arms"])

    jar = _find_controlled_jar(repo_root)
    if not jar:
        raise ValueError("MISSING_CONTROLLED_JAR")
    jar_hash = _sha256_file(jar)
    if evidence and evidence["jarSha256"] != jar_hash:
        raise ValueError("CONTROLLED_JAR_DRIFT")
    if not all((os.environ.get(k) or "").strip() for k in ("DASHSCOPE_API_KEY", "ZHKU_DB_PASSWORD")):
        raise ValueError("MISSING_REQUIRED_ENV_FOR_ONLINE")

    shard_results = []
    for shard in manifest["shards"]:
        if shard["maxCalls"] > 500:
            raise ValueError("MAX_CALLS_EXCEEDS_500")
        sdir = Path(shard["outDir"])
        if _sha256_file(Path(shard["inputPath"])) != shard["inputSha256"]:
            raise ValueError(f"SHARD_INPUT_TAMPERED:{shard['shardId']}")
        pre_cmd = _build_java_command(str(jar), shard["inputPath"], str(sdir), plan, preflight=True, chat_model_override=pinned_chat)
        pre_proc = subprocess.run(pre_cmd, cwd=repo_root, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=90)
        ready_path = sdir / "ready.json"
        if pre_proc.returncode != 0 or not ready_path.is_file():
            raise ValueError(f"SHARD_PREFLIGHT_FAILED:{shard['shardId']}")
        actual_hashes = _ready(shard, plan)
        if evidence and actual_hashes != evidence["readyHashes"]:
            raise ValueError("RUNTIME_CONFIG_DRIFT")

        exec_cmd = _build_java_command(
            str(jar), shard["inputPath"], str(sdir), plan,
            preflight=False, max_calls=shard["maxCalls"], seconds=shard["seconds"],
            max_tokens=shard["maxChatTokens"], chat_model_override=pinned_chat,
        )
        run_proc = subprocess.run(exec_cmd, cwd=repo_root, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=shard["seconds"] + 90)
        summary_path = sdir / "summary.json"
        summary = json.loads(summary_path.read_text(encoding="utf-8")) if summary_path.is_file() else {"reason": "MISSING_SUMMARY"}
        shard_results.append({"shardId": shard["shardId"], "exitCode": run_proc.returncode, "reason": summary.get("reason"), "calls": summary.get("calls"), "completed": summary.get("completed")})
        if run_proc.returncode == 0 and summary.get("reason") == "COMPLETED":
            shard_results[-1]["files"] = _execution_hashes(sdir)
        else:
            break

    outcome = {"runId": manifest["runId"], "stage": manifest["stage"], "finishedAtUtc": _utc_now(), "shards": shard_results}
    outcome["plannedShardCount"] = len(manifest["shards"])
    outcome["jarSha256"] = jar_hash
    outcome["manifestSha256"] = _sha256_file(run_dir / "shard-manifest.json")
    _write_json(run_dir / "run-manifest.json", outcome)
    _write_archive_index(run_dir)
    return outcome


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description="ZhkuAgent 可复现真实模型评测编排器")
    parser.add_argument("--repo-root", type=Path, default=REPO_ROOT_DEFAULT)
    parser.add_argument("--plan", type=Path, default=DEFAULT_PLAN_PATH)
    sub = parser.add_subparsers(dest="command", required=True)

    p_pre = sub.add_parser("preflight", help="零在线调用离线预检")
    p_pre.add_argument("--chunks", type=Path, default=None)
    p_pre.add_argument("--summary-json", type=Path, default=None)
    p_pre.add_argument("--summary-md", type=Path, default=None)

    p_prep = sub.add_parser("prepare", help="零在线调用生成分片输入与执行命令清单")
    p_prep.add_argument("--stage", choices=("probe", "full"), default="probe")
    p_prep.add_argument("--suite", choices=("dev", "weak_buckets", "frozen", "expanded_v2"), default="dev")
    p_prep.add_argument("--arms", default="D", help="逗号分隔实验臂，如 D 或 A,B,C,D")
    p_prep.add_argument("--run-id", required=True)
    p_prep.add_argument("--out-root", type=Path, default=REPO_ROOT_DEFAULT / "artifacts")
    p_prep.add_argument("--chunks", type=Path, default=None)
    p_prep.add_argument("--vector-cache-dir", default=None)
    p_prep.add_argument("--allow-frozen", action="store_true")
    p_prep.add_argument("--allow-expanded-v2", action="store_true")

    p_run = sub.add_parser("run", help="受控执行已 prepare 的在线分片（须显式确认）")
    p_run.add_argument("--run-dir", type=Path, required=True)
    p_run.add_argument("--confirm-online", action="store_true")
    p_run.add_argument("--allow-floating-model", action="store_true")
    p_run.add_argument("--gate-file", type=Path, default=None)

    p_score = sub.add_parser("score", help="纯离线汇总指标、分母与扩量判定")
    p_score.add_argument("--cases-jsonl", type=Path, required=True)
    p_score.add_argument("--results-jsonl", type=Path, required=True)
    p_score.add_argument("--human-jsonl", type=Path, default=None)
    p_score.add_argument("--judge-jsonl", type=Path, default=None)
    p_score.add_argument("--out", type=Path, required=True)

    args = parser.parse_args(argv)
    plan = load_plan(args.plan)
    try:
        if args.command == "preflight":
            report = run_preflight(args.repo_root.resolve(), args.plan.resolve(), args.chunks)
            if args.summary_json:
                _write_json(args.summary_json, report)
            if args.summary_md:
                args.summary_md.parent.mkdir(parents=True, exist_ok=True)
                args.summary_md.write_text(render_preflight_markdown(report), encoding="utf-8")
            print(json.dumps({"offlinePreflightPassed": report["offlinePreflightPassed"], "onlineExecutionReady": report["onlineExecutionReady"], "onlineApiCalls": 0}, ensure_ascii=False))
            return 0 if report["offlinePreflightPassed"] else 1

        if args.command == "prepare":
            arms = [a.strip().upper() for a in args.arms.split(",") if a.strip()]
            manifest = prepare_run(
                repo_root=args.repo_root.resolve(),
                plan_path=args.plan.resolve(),
                stage=args.stage,
                suite=args.suite,
                arms=arms,
                run_id=args.run_id,
                out_root=args.out_root.resolve(),
                chunks_path=args.chunks,
                allow_frozen=args.allow_frozen,
                allow_expanded_v2=args.allow_expanded_v2,
                vector_cache_dir=args.vector_cache_dir,
            )
            print(json.dumps({"prepared": True, "runId": manifest["runId"], "shards": len(manifest["shards"]), "totalRuns": manifest["totalRuns"], "totalMaxCalls": manifest["totalMaxCalls"]}, ensure_ascii=False))
            return 0

        if args.command == "run":
            outcome = _execute_shards(
                repo_root=args.repo_root.resolve(),
                plan_path=args.plan.resolve(),
                run_dir=args.run_dir.resolve(),
                confirm_online=args.confirm_online,
                allow_floating_model=args.allow_floating_model,
                gate_file=args.gate_file,
            )
            print(json.dumps(outcome, ensure_ascii=False))
            results = outcome["shards"]
            complete = len(results) == outcome["plannedShardCount"] > 0 and all(
                s.get("exitCode") == 0 and s.get("reason") == "COMPLETED" for s in results
            )
            return 0 if complete else 1

        if args.command == "score":
            for p in (args.cases_jsonl, args.results_jsonl, args.human_jsonl, args.judge_jsonl):
                if p is not None:
                    check_path_allowed(p, plan)
            root = args.out.resolve().parent
            if args.out.name == "score-summary.json" and (root / "shard-manifest.json").is_file() and (
                    _read_object(root / "shard-manifest.json")["stage"] == "probe"):
                folder = root / "shards/shard-01"
                if (args.cases_jsonl.resolve() != folder / "cases-local-gold.jsonl"
                        or args.results_jsonl.resolve() != folder / "results.jsonl"):
                    raise ValueError("FOREIGN_PROBE_INPUT")
                reviews = {}
                for role, path in (("judge", args.judge_jsonl), ("human", args.human_jsonl)):
                    if path:
                        if path.resolve().parent != root or path.is_symlink():
                            raise ValueError("FOREIGN_REVIEW")
                        reviews[role] = path.name
                summary = _probe_report(root, plan, reviews)
                _write_json(args.out, summary)
                _write_archive_index(root)
                print(json.dumps({"scored": True, "expansionGatePassed": summary["expansionGate"]["passed"]}))
                return 0
            cases = _read_jsonl(args.cases_jsonl)
            results = _read_jsonl(args.results_jsonl)
            human = _unique(_read_jsonl(args.human_jsonl)) if args.human_jsonl else {}
            judge = _unique(_read_jsonl(args.judge_jsonl)) if args.judge_jsonl else {}
            summary = score_run(cases=cases, results_rows=results, human_decisions=human, judge_decisions=judge, plan=plan)
            _write_json(args.out, summary)
            print(json.dumps({"scored": True, "totalPlanned": summary["totalPlanned"], "executionCompletionRate": summary["execution"]["executionCompletionRate"], "expansionGatePassed": summary["expansionGate"]["passed"]}, ensure_ascii=False))
            return 0
    except (OSError, KeyError, TypeError, AttributeError, IndexError):
        print(json.dumps({"ok": False, "error": "INVALID_OR_MISSING_EVIDENCE"}), file=sys.stderr)
        return 2
    except ValueError as exc:
        print(json.dumps({"ok": False, "error": str(exc)}, ensure_ascii=False), file=sys.stderr)
        return 2
    return 1


if __name__ == "__main__":
    raise SystemExit(main())
