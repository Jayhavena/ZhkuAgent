"""终态审计的最小投影。导出和工作台导入共用同一白名单，文件内容不具有判定权。"""

from pathlib import Path
import re

STAGES = {"CONTEXT": "解析条件", "RETRIEVE": "主检索", "PLAN": "技能规划", "TOOL": "技能补查",
          "GENERATE": "生成", "REWRITE": "重写", "VERIFY": "引用核验"}
CHECKS = {"ADDED": "新增证据", "NO_NEW_EVIDENCE": "无新增证据", "CONFLICT": "证据冲突", "UNAVAILABLE": "工具不可用",
          "UNRESOLVED_EXTERNAL": "库外引用未收录", "AMBIGUOUS": "关联引用不唯一", "REF_CROSS_VERSION": "跨版本未跟查"}
TOOLS = {"elective-credits", "retake-rules", "graduation-credits", "cross-ref-follow"}
SKILLS = {path.parent.name for path in (Path(__file__).resolve().parents[1] / "src/main/resources/skills").glob("*/SKILL.md")
          if re.fullmatch(r"[a-z0-9]+(-[a-z0-9]+)*", path.parent.name)}
STOPS = {"FINISH", "LIMIT", "DUPLICATE", "CONFLICT", "UNAVAILABLE", "PLAN_TIMEOUT", "PLAN_FAILED",
         "DEADLINE_RESERVE", "CALL_RESERVE", "TOKEN_RESERVE", "PROMPT_LIMIT", "PLAN_BUDGET_EXHAUSTED",
         "INVALID_DECISION", "NOT_ALLOWED", "INTERRUPTED", "INCOMPLETE", "EVIDENCE_SUFFICIENT",
         "REF_NOT_ALLOWED", "REF_DUPLICATE", "REF_CROSS_VERSION", "UNRESOLVED_EXTERNAL", "AMBIGUOUS"}
FLAGS = ("has_defaults", "follow_up", "skill_applied", "timeout_rejected", "budget_rejected",
         "verifier_passed", "fail_safe_triggered", "rerank_degraded")
_SOURCE_CLAUSE_RE = re.compile(r"^(?:第[一二三四五六七八九十百零〇\d]{1,8}条|正文片段)$")
_TARGET_CLAUSE_RE = re.compile(r"^(?:第[一二三四五六七八九十百零〇\d]{1,8}[章节条]|第[\d、,，]{1,16}条|《[\u4e00-\u9fffA-Za-z0-9（）()、，·—-]{2,48}》)$")


def _number(value):
    return type(value) is int and 0 <= value <= 2**53 - 1


def _project_check(check):
    if not isinstance(check, dict):
        return None
    tool = check.get("tool")
    status = check.get("status")
    if not isinstance(tool, str) or tool not in TOOLS or not isinstance(status, str) or status not in CHECKS:
        return None
    entry = {"tool": tool, "status": status}
    if tool == "cross-ref-follow":
        src = check.get("sourceClause")
        tgt = check.get("targetClause")
        if isinstance(src, str) and _SOURCE_CLAUSE_RE.fullmatch(src):
            entry["sourceClause"] = src
        if isinstance(tgt, str) and _TARGET_CLAUSE_RE.fullmatch(tgt):
            entry["targetClause"] = tgt
    return entry


def project(detail, run_id):
    if not isinstance(detail, dict) or detail.get("runId") != run_id:
        return None
    result = {"runId": run_id}
    for key in FLAGS:
        if type(detail.get(key)) is bool:
            result[key] = detail[key]
    for key in ("verifier_attempts", "skill_plan_attempts", "snapshotVersion", "grand_total_tokens"):
        if _number(detail.get(key)):
            result[key] = detail[key]
    for key, allowed in (("skill_id", SKILLS), ("skill_loop_stop", STOPS)):
        if isinstance(detail.get(key), str) and detail[key] in allowed:
            result[key] = detail[key]
    steps = detail.get("run_steps")
    if isinstance(steps, list) and len(steps) <= 64 and all(
            isinstance(s, dict) and isinstance(s.get("stage"), str) and s["stage"] in STAGES
            and _number(s.get("ms")) for s in steps):
        result["run_steps"] = [dict(stage=s["stage"], ms=s["ms"]) for s in steps]
    checks = detail.get("skill_checks")
    if isinstance(checks, list) and len(checks) <= 16:
        projected = [_project_check(c) for c in checks]
        result["skill_checks"] = [item for item in projected if item is not None]
    return result


def diagnose(trace, reason):
    # 线索与人工根因分开存储。没有明确异常时只转述反馈方向。
    t = trace or {}
    stop = t.get("skill_loop_stop")
    if t.get("timeout_rejected") or stop == "PLAN_TIMEOUT":
        return "运行超时", "审计记录了超时，请检查各阶段耗时"
    if t.get("budget_rejected") or stop == "PLAN_BUDGET_EXHAUSTED":
        return "调用预算", "审计记录了预算拒绝"
    for check in t.get("skill_checks", []):
        if check["status"] in ("CONFLICT", "UNAVAILABLE", "REF_CROSS_VERSION"):
            return "技能补查", check["tool"] + " · " + CHECKS[check["status"]]
    if stop in ("INVALID_DECISION", "NOT_ALLOWED", "REF_NOT_ALLOWED", "PLAN_FAILED"):
        return "技能规划", "规划停止原因 · " + stop
    if t.get("verifier_attempts", 0) and t.get("verifier_passed") is False:
        return "引用核验", "执行过核验且最终未通过"
    if t.get("rerank_degraded"):
        return "重排降级", "请核对候选条文排序与最终引用"
    label = {"MISSING_CLAUSE": "条文召回", "WRONG_CONCLUSION": "结论与条件", "OUTDATED_RULE": "条文版本",
             "TABLE_NUMBER_ERROR": "表格数值", "CITATION_MISMATCH": "引用与原文"}.get(reason, "人工核查")
    return label, "仅依据点踩原因，尚无明确异常证据"


def timeline(trace):
    if not trace:
        return []
    rows = []
    checks = iter(c for c in trace.get("skill_checks", [])
                  if c["status"] in ("ADDED", "NO_NEW_EVIDENCE", "CONFLICT", "UNAVAILABLE", "REF_CROSS_VERSION"))
    for step in trace.get("run_steps", []):
        detail = ""
        if step["stage"] == "TOOL":
            check = next(checks, None)
            if check:
                label = check["tool"]
                if "sourceClause" in check and "targetClause" in check:
                    label = f"{label} ({check['sourceClause']} → {check['targetClause']})"
                detail = label + " · " + CHECKS[check["status"]]
        rows.append(dict(stage=STAGES[step["stage"]], ms=step["ms"], detail=detail))
    info = [trace[k] for k in ("skill_id", "skill_loop_stop") if k in trace]
    if "verifier_attempts" in trace:
        info.append(f"核验 {trace['verifier_attempts']} 次")
    for key, label in (("has_defaults", "携带默认条件"), ("follow_up", "追问"), ("skill_applied", "已应用技能"),
                       ("fail_safe_triggered", "触发安全降级")):
        if trace.get(key):
            info.append(label)
    if info:
        rows.append(dict(stage="本轮摘要", detail=" · ".join(info)))
    return rows
