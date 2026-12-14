#!/usr/bin/env python3
"""按周导出 INACCURATE 答案反馈，供人工分诊转为回归用例。

只保留评测需要的受限字段；主体哈希、用户标识、会话标识等 PII 一律在导出前丢弃。
数据库模式只从环境变量读取连接信息，口令通过子进程环境注入，绝不进入 argv 或日志。
"""

import argparse
import json
import os
from datetime import datetime, timedelta, timezone
from pathlib import Path
import re
import subprocess
import sys
from urllib.parse import parse_qsl, urlsplit

from feedback_trace import project


TRACE_ID_RE = re.compile(r"^[A-Za-z0-9._-]{8,64}$")
UUID_RE = re.compile(r"^[0-9a-fA-F]{8}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{4}-[0-9a-fA-F]{12}$")
DB_NAME_RE = re.compile(r"^[A-Za-z0-9_.-]{1,128}$")
VALID_RATINGS = frozenset({"HELPFUL", "INACCURATE"})
VALID_REASONS = frozenset({
    "WRONG_CONCLUSION",
    "MISSING_CLAUSE",
    "CITATION_MISMATCH",
    "OUTDATED_RULE",
    "TABLE_NUMBER_ERROR",
    "OTHER",
})
REASON_LABELS = {
    "WRONG_CONCLUSION": "结论错误",
    "MISSING_CLAUSE": "遗漏关键条款",
    "CITATION_MISMATCH": "引用与原文不符",
    "OUTDATED_RULE": "规则已过期",
    "TABLE_NUMBER_ERROR": "表格数值错误",
    "OTHER": "其他问题",
}
VALID_SSLMODES = frozenset({"disable", "allow", "prefer", "require", "verify-ca", "verify-full"})
TOP_K_CANDIDATE_KEYS = (
    "chunkId",
    "docFamilyId",
    "docVersion",
    "clauseNo",
    "hierarchyPath",
    "vectorRank",
    "lexicalRank",
    "cosineDistance",
    "lexicalScore",
    "rrfScore",
    "rerankScore",
    "adopted",
)


class ExportError(ValueError):
    """固定错误码；调用端不回显输入、SQL 或底层错误。"""


class SanitizedParser(argparse.ArgumentParser):
    def error(self, _message):
        raise ExportError("INVALID_ARGUMENTS")


def parse_instant(value):
    if value is None:
        return None
    text = value.strip()
    if text.endswith("Z"):
        text = text[:-1] + "+00:00"
    parsed = datetime.fromisoformat(text)
    if parsed.tzinfo is None:
        parsed = parsed.replace(tzinfo=timezone.utc)
    return parsed.astimezone(timezone.utc)


def iso_text(value):
    return value.astimezone(timezone.utc).isoformat().replace("+00:00", "Z")


def read_events(path):
    try:
        raw_text = sys.stdin.read() if str(path) == "-" else path.read_text(encoding="utf-8")
        doc = json.loads(raw_text or "[]")
    except (OSError, ValueError, RecursionError):
        raise ExportError("INVALID_INPUT") from None
    events = doc if isinstance(doc, list) else doc.get("events") if isinstance(doc, dict) else None
    if not isinstance(events, list):
        raise ExportError("INVALID_INPUT")
    return events


def parse_db_url(raw_url):
    text = raw_url.strip()
    if text.startswith("jdbc:"):
        text = text[len("jdbc:"):]
    try:
        parsed = urlsplit(text)
    except ValueError:
        raise ExportError("INVALID_DB_URL") from None
    if parsed.scheme not in {"postgresql", "postgres"}:
        raise ExportError("INVALID_DB_URL")
    if parsed.username is not None or parsed.password is not None or "@" in parsed.netloc:
        raise ExportError("CREDENTIALS_IN_DB_URL")
    for key, _val in parse_qsl(parsed.query, keep_blank_values=True):
        if key.lower() in {"password", "passfile", "user"}:
            raise ExportError("CREDENTIALS_IN_DB_URL")
    try:
        port = parsed.port
    except ValueError:
        raise ExportError("INVALID_DB_URL") from None
    hostname = parsed.hostname
    if not hostname or any(ch.isspace() or ord(ch) < 32 for ch in hostname):
        raise ExportError("INVALID_DB_URL")
    if port is not None and not (1 <= port <= 65535):
        raise ExportError("INVALID_DB_URL")
    dbname = parsed.path.lstrip("/")
    if not DB_NAME_RE.fullmatch(dbname):
        raise ExportError("INVALID_DB_URL")
    sslmode = None
    for key, val in parse_qsl(parsed.query, keep_blank_values=True):
        if key.lower() == "sslmode":
            if val not in VALID_SSLMODES:
                raise ExportError("INVALID_DB_URL")
            sslmode = val
    return hostname, port, dbname, sslmode


def build_db_sql(since, until, include_details=False):
    since_iso = iso_text(since)
    until_iso = iso_text(until)
    if not include_details:
        return (
            "SELECT COALESCE(json_agg(json_build_object("
            "'traceId', trace_id, "
            "'taskId', task_id::text, "
            "'runId', run_id::text, "
            "'rating', rating, "
            "'reason', reason_code, "
            "'createdAt', to_char(created_at AT TIME ZONE 'UTC', "
            "'YYYY-MM-DD\"T\"HH24:MI:SS.MS\"Z\"')) ORDER BY created_at, id), '[]'::json)::text "
            "FROM answer_feedback_events "
            "WHERE rating = 'INACCURATE' "
            f"AND created_at >= '{since_iso}'::timestamptz "
            f"AND created_at < '{until_iso}'::timestamptz"
        )
    # 联表仅选择问答复盘所需的非身份列，绝不查询 actor_hash、owner_actor_id 或 owner_session_nonce。
    return (
        "SELECT COALESCE(json_agg(json_build_object("
        "'traceId', f.trace_id, "
        "'taskId', f.task_id::text, "
        "'runId', f.run_id::text, "
        "'rating', f.rating, "
        "'reason', f.reason_code, "
        "'createdAt', to_char(f.created_at AT TIME ZONE 'UTC', "
        "'YYYY-MM-DD\"T\"HH24:MI:SS.MS\"Z\"'), "
        "'question', t.question, "
        "'finalCoverage', t.final_coverage, "
        "'failureCode', t.failure_code, "
        "'snapshotJson', t.snapshot_json, "
        "'auditDetailJson', a.detail_json, "
        "'tokenUsageJson', a.token_usage_json, "
        "'latencyMs', a.latency_ms"
        ") ORDER BY f.created_at, f.id), '[]'::json)::text "
        "FROM answer_feedback_events f "
        "LEFT JOIN rule_agent_task t ON t.task_id = f.task_id AND t.run_id = f.run_id AND t.trace_id = f.trace_id "
        "LEFT JOIN LATERAL ("
        "SELECT e.detail_json, e.latency_ms, e.token_usage_json "
        "FROM task_audit_events e "
        "WHERE e.task_id = f.task_id AND e.run_id = f.run_id AND e.trace_id = f.trace_id "
        "AND e.from_status = 'RUNNING' AND e.event_type IN ('TASK_COMPLETED','TASK_FAILED','TASK_STOPPED') "
        "ORDER BY e.created_at DESC, e.seq DESC "
        "LIMIT 1"
        ") a ON TRUE "
        "WHERE f.rating = 'INACCURATE' "
        f"AND f.created_at >= '{since_iso}'::timestamptz "
        f"AND f.created_at < '{until_iso}'::timestamptz"
    )


def load_db_events(since, until, include_details=False):
    url = os.environ.get("ZHKU_DB_URL", "").strip()
    user = os.environ.get("ZHKU_DB_USER", "").strip() or os.environ.get("ZHKU_DB_USERNAME", "").strip()
    password = os.environ.get("ZHKU_DB_PASSWORD", "")
    if not url or not user or not password:
        raise ExportError("MISSING_DB_ENV")
    host, port, dbname, sslmode = parse_db_url(url)
    sql = build_db_sql(since, until, include_details=include_details)
    # 连接与凭证全部通过子进程环境变量传入，避免连接串或口令出现在进程 argv 中。
    environment = {**os.environ, "PGHOST": host, "PGDATABASE": dbname, "PGUSER": user, "PGPASSWORD": password}
    if port is not None:
        environment["PGPORT"] = str(port)
    else:
        environment.pop("PGPORT", None)
    if sslmode is not None:
        environment["PGSSLMODE"] = sslmode
    try:
        completed = subprocess.run(
            ["psql", "--no-psqlrc", "--tuples-only", "--no-align", "--command", sql],
            env=environment, capture_output=True, text=True, timeout=60, check=False)
    except FileNotFoundError:
        raise ExportError("PSQL_UNAVAILABLE") from None
    except (OSError, subprocess.SubprocessError):
        raise ExportError("DB_QUERY_FAILED") from None
    if completed.returncode != 0:
        raise ExportError("DB_QUERY_FAILED")
    try:
        events = json.loads(completed.stdout.strip() or "[]")
    except ValueError:
        raise ExportError("DB_QUERY_FAILED") from None
    if not isinstance(events, list):
        raise ExportError("DB_QUERY_FAILED")
    return events


def _safe_json_obj(raw):
    if isinstance(raw, dict):
        return raw
    if not isinstance(raw, str) or not raw.strip():
        return None
    try:
        parsed = json.loads(raw)
    except ValueError:
        return None
    return parsed if isinstance(parsed, dict) else None


def _extract_top_k_candidates(raw_event):
    detail = _safe_json_obj(raw_event.get("auditDetailJson", raw_event.get("detail_json")))
    raw_candidates = None
    if detail is not None:
        raw_candidates = detail.get("top_k_candidates")
    if raw_candidates is None:
        raw_candidates = raw_event.get("topKCandidates", raw_event.get("top_k_candidates"))
    if not isinstance(raw_candidates, list):
        return []
    sanitized = []
    for item in raw_candidates:
        if not isinstance(item, dict):
            continue
        row = {}
        for key in TOP_K_CANDIDATE_KEYS:
            if key in item:
                row[key] = item[key]
        if row:
            sanitized.append(row)
    return sanitized


def _extract_answer_and_citations(raw_event, top_k_candidates):
    snapshot = _safe_json_obj(raw_event.get("snapshotJson", raw_event.get("snapshot_json")))
    result = snapshot.get("result") if isinstance(snapshot, dict) else None
    result = result if isinstance(result, dict) else {}

    claims = []
    issues = []
    clarifications = []
    for item in result.get("items") or []:
        if not isinstance(item, dict):
            continue
        for claim in item.get("claims") or []:
            if isinstance(claim, dict) and isinstance(claim.get("text"), str) and claim["text"].strip():
                claims.append(claim["text"].strip())
        for issue in item.get("issues") or []:
            if isinstance(issue, dict):
                issues.append({
                    "kind": issue.get("kind"),
                    "reasonCode": issue.get("reasonCode"),
                    "message": issue.get("message"),
                    "nextStep": issue.get("nextStep"),
                })
        for clar in item.get("clarification") or []:
            if isinstance(clar, dict):
                clarifications.append({
                    "conditionId": clar.get("conditionId"),
                    "question": clar.get("question"),
                    "allowedValues": clar.get("allowedValues") if isinstance(clar.get("allowedValues"), list) else [],
                })

    chunk_meta = {}
    for cand in top_k_candidates:
        cid = cand.get("chunkId")
        if isinstance(cid, str) and cid:
            chunk_meta[cid] = {
                "clauseNo": cand.get("clauseNo"),
                "hierarchyPath": cand.get("hierarchyPath"),
            }

    citations = []
    for ev in result.get("evidence") or []:
        if not isinstance(ev, dict):
            continue
        chunk_id = ev.get("chunkId")
        meta = chunk_meta.get(chunk_id, {}) if isinstance(chunk_id, str) else {}
        citations.append({
            "id": ev.get("id"),
            "sourceId": ev.get("sourceId"),
            "chunkId": chunk_id,
            "revision": ev.get("revision"),
            "clauseNo": meta.get("clauseNo"),
            "hierarchyPath": meta.get("hierarchyPath"),
            "quote": ev.get("quote"),
            "startInclusive": ev.get("startInclusive"),
            "endExclusive": ev.get("endExclusive"),
        })

    snapshot_coverage = result.get("coverage") if isinstance(result.get("coverage"), str) else None
    return {
        "claims": claims,
        "issues": issues,
        "clarifications": clarifications,
    }, citations, snapshot_coverage


def _extract_details(raw_event):
    question = raw_event.get("question")
    question_clean = question.strip() if isinstance(question, str) and question.strip() else None
    final_coverage = raw_event.get("finalCoverage", raw_event.get("final_coverage"))
    final_coverage_clean = final_coverage.strip() if isinstance(final_coverage, str) and final_coverage.strip() else None
    failure_code = raw_event.get("failureCode", raw_event.get("failure_code"))
    failure_code_clean = failure_code.strip() if isinstance(failure_code, str) and failure_code.strip() else None
    raw_latency = raw_event.get("latencyMs", raw_event.get("latency_ms"))
    latency_ms = raw_latency if isinstance(raw_latency, int) and not isinstance(raw_latency, bool) and raw_latency >= 0 else None

    detail = _safe_json_obj(raw_event.get("auditDetailJson", raw_event.get("detail_json"))) or {}
    snapshot = _safe_json_obj(raw_event.get("snapshotJson", raw_event.get("snapshot_json"))) or {}
    for record in (detail, snapshot):
        for key in ("taskId", "runId", "traceId"):
            if key in record and record[key] != raw_event[key]:
                raise ExportError("MISMATCHED_RUN")
    if "version" in snapshot and "snapshotVersion" in detail and snapshot["version"] != detail["snapshotVersion"]:
        raise ExportError("MISMATCHED_RUN")
    trace = project(detail, raw_event["runId"])
    if trace:
        ledger = _safe_json_obj(raw_event.get("tokenUsageJson")) or {}
        trace.pop("grand_total_tokens", None)
        tokens = ledger.get("grand_total_tokens")
        if ledger.get("scope") == "turn_summary" and type(tokens) is int and 0 <= tokens <= 2**53 - 1:
            trace["grand_total_tokens"] = tokens

    top_k = _extract_top_k_candidates(raw_event)
    answer_summary, citations, snapshot_coverage = _extract_answer_and_citations(raw_event, top_k)
    if final_coverage_clean is None:
        final_coverage_clean = snapshot_coverage

    return {
        "question": question_clean,
        "finalCoverage": final_coverage_clean,
        "failureCode": failure_code_clean,
        "answerSummary": answer_summary,
        "citations": citations,
        "topKCandidates": top_k,
        "latencyMs": latency_ms,
        **({"runTrace": trace} if trace else {}),
    }


def normalize(event, include_details=False):
    if not isinstance(event, dict):
        raise ExportError("INVALID_EVENT")
    trace = event.get("traceId")
    task_id = event.get("taskId")
    run_id = event.get("runId")
    rating = event.get("rating")
    created = event.get("createdAt", event.get("created_at"))
    if not isinstance(trace, str):
        raise ExportError("INVALID_EVENT")
    trace_clean = trace.strip()
    if not TRACE_ID_RE.fullmatch(trace_clean):
        raise ExportError("INVALID_EVENT")
    if not isinstance(task_id, str) or not UUID_RE.fullmatch(task_id):
        raise ExportError("INVALID_EVENT")
    if not isinstance(run_id, str) or not UUID_RE.fullmatch(run_id):
        raise ExportError("INVALID_EVENT")
    if not isinstance(rating, str) or rating not in VALID_RATINGS:
        raise ExportError("INVALID_EVENT")
    if not isinstance(created, str):
        raise ExportError("INVALID_EVENT")
    try:
        created_at = parse_instant(created)
    except ValueError:
        raise ExportError("INVALID_EVENT") from None
    reason = event.get("reason", event.get("reasonCode"))
    if rating == "HELPFUL":
        if reason is not None:
            raise ExportError("INVALID_EVENT")
    else:
        if not isinstance(reason, str) or reason not in VALID_REASONS:
            raise ExportError("INVALID_EVENT")
    normalized = {
        # 只读取并严格校验受限枚举与标识符，主体哈希或对象类自由内容在导出前拦截。
        "traceId": trace_clean,
        "taskId": task_id,
        "runId": run_id,
        "reason": reason,
        "createdAt": created_at,
        "rating": rating,
    }
    if include_details:
        normalized["details"] = _extract_details(event)
    return normalized


def export(events, since, until, include_details=False):
    filtered = []
    for index, raw in enumerate(events):
        event = normalize(raw, include_details=include_details)
        if event["rating"] != "INACCURATE":
            continue
        if event["createdAt"] < since or event["createdAt"] >= until:
            continue
        filtered.append((event["createdAt"], index, event))

    # 追踪标识可能跨任务复用，按任务与运行去重才不会丢失不同回答的报告。
    filtered.sort(key=lambda item: (item[0], item[1]))
    seen = set()
    records = []
    for created_at, _index, event in filtered:
        answer = (event["taskId"].lower(), event["runId"].lower())
        if answer in seen:
            continue
        seen.add(answer)
        iso = created_at.isocalendar()
        record = {
            "traceId": event["traceId"],
            "taskId": event["taskId"],
            "runId": event["runId"],
            "reason": event["reason"],
            "reportedAt": iso_text(created_at),
            "weekBucket": f"{iso.year}-W{iso.week:02d}",
            "reviewStatus": "PENDING_TRIAGE",
        }
        if include_details:
            record.update(event["details"])
        records.append(record)
    return records, len(filtered) - len(records)


def _md_cell(value):
    if value is None:
        return "-"
    return str(value).replace("|", "\\|").replace("\r\n", " ").replace("\n", " ").strip() or "-"


def _fmt_score(value):
    if isinstance(value, (int, float)) and not isinstance(value, bool):
        return f"{value:.4f}"
    return "-"


def render_markdown(records, since, until, deduplicated):
    lines = [
        "# 每周点踩错题复盘单",
        "",
        f"- **统计窗口（UTC）**：`{iso_text(since)}` 至 `{iso_text(until)}`（左闭右开）",
        f"- **导出错题数（去重后）**：{len(records)}（去重跳过 {deduplicated} 条）",
        "",
    ]
    if not records:
        lines.append("_本窗口内暂无 `INACCURATE` 点踩记录。_")
        lines.append("")
        return "\n".join(lines)

    for idx, rec in enumerate(records, start=1):
        reason = rec.get("reason") or "OTHER"
        reason_label = REASON_LABELS.get(reason, reason)
        lines.append(f"## {idx}. [{reason_label} / `{reason}`] `{rec['traceId']}`")
        lines.append("")
        meta = [
            f"上报时间：`{rec['reportedAt']}`",
            f"周桶：`{rec['weekBucket']}`",
            f"任务：`{rec['taskId']}`",
            f"运行：`{rec['runId']}`",
        ]
        if rec.get("finalCoverage"):
            meta.append(f"覆盖度：`{rec['finalCoverage']}`")
        if rec.get("failureCode"):
            meta.append(f"失败码：`{rec['failureCode']}`")
        if rec.get("latencyMs") is not None:
            meta.append(f"耗时：`{rec['latencyMs']} ms`")
        lines.append("- " + " ｜ ".join(meta))
        lines.append("")

        question = rec.get("question")
        lines.append("### 用户原话")
        if question:
            for qline in question.splitlines():
                lines.append(f"> {qline}")
        else:
            lines.append("（未联表或原任务快照已过期）")
        lines.append("")

        summary = rec.get("answerSummary")
        if isinstance(summary, dict):
            lines.append("### AI 回答摘要")
            claims = summary.get("claims") or []
            issues = summary.get("issues") or []
            clarifications = summary.get("clarifications") or []
            if claims:
                lines.append("**结论与主张：**")
                for claim in claims:
                    lines.append(f"- {claim}")
            if issues:
                lines.append("**资料缺口 / 异常说明：**")
                for issue in issues:
                    kind = issue.get("kind") or "ISSUE"
                    code = issue.get("reasonCode") or ""
                    msg = issue.get("message") or ""
                    nxt = issue.get("nextStep") or ""
                    suffix = f"（下一步：{nxt}）" if nxt else ""
                    lines.append(f"- `[{kind}/{code}]` {msg}{suffix}")
            if clarifications:
                lines.append("**反问澄清：**")
                for clar in clarifications:
                    opts = " / ".join(str(v) for v in (clar.get("allowedValues") or []))
                    lines.append(f"- `{clar.get('conditionId') or ''}`：{clar.get('question') or ''}" + (f"（选项：{opts}）" if opts else ""))
            if not claims and not issues and not clarifications:
                lines.append("（无已发布结论文本）")
            lines.append("")

        citations = rec.get("citations")
        if isinstance(citations, list):
            lines.append("### 核验引用条款")
            if not citations:
                lines.append("（无核验引用）")
            else:
                for c_idx, cit in enumerate(citations, start=1):
                    loc = " · ".join(p for p in [cit.get("clauseNo"), cit.get("hierarchyPath")] if p) or cit.get("chunkId") or "-"
                    rev = cit.get("revision") or "-"
                    lines.append(f"{c_idx}. `{cit.get('id') or '-'}` {loc}（版本 `{rev}`）")
                    if cit.get("quote"):
                        for ql in str(cit["quote"]).splitlines():
                            lines.append(f"   > {ql}")
            lines.append("")

        candidates = rec.get("topKCandidates")
        if isinstance(candidates, list):
            lines.append("### 检索 Top-K 候选条款")
            if not candidates:
                lines.append("（无 Top-K 候选审计记录）")
            else:
                lines.append("| # | 采纳 | 条款号 | 章节路径 | 向量/词法排名 | RRF | Rerank |")
                lines.append("| --- | --- | --- | --- | --- | --- | --- |")
                for k_idx, cand in enumerate(candidates, start=1):
                    adopted = "是" if cand.get("adopted") else "否"
                    vr = cand.get("vectorRank")
                    lr = cand.get("lexicalRank")
                    rank_text = f"V:{vr if vr is not None else '-'} / L:{lr if lr is not None else '-'}"
                    lines.append(
                        f"| {k_idx} | {adopted} | {_md_cell(cand.get('clauseNo'))} | "
                        f"{_md_cell(cand.get('hierarchyPath'))} | {rank_text} | "
                        f"{_fmt_score(cand.get('rrfScore'))} | {_fmt_score(cand.get('rerankScore'))} |"
                    )
            lines.append("")

        lines.append("---")
        lines.append("")
    return "\n".join(lines)


def run(args):
    until = parse_instant(args.until) if args.until else datetime.now(timezone.utc)
    since = parse_instant(args.since) if args.since else until - timedelta(days=args.days)
    if args.days < 1 or since >= until:
        raise ExportError("INVALID_WINDOW")

    if args.print_sql:
        print(build_db_sql(since, until, include_details=args.include_details))
        return 0
    if args.out is None:
        raise ExportError("INVALID_ARGUMENTS")

    events = (
        read_events(args.input_json)
        if args.input_json is not None
        else load_db_events(since, until, include_details=args.include_details)
    )
    records, deduplicated = export(events, since, until, include_details=args.include_details)
    try:
        args.out.parent.mkdir(parents=True, exist_ok=True)
        args.out.write_text(
            "".join(json.dumps(record, ensure_ascii=False, allow_nan=False) + "\n"
                    for record in records),
            encoding="utf-8")
        if args.markdown_out is not None:
            args.markdown_out.parent.mkdir(parents=True, exist_ok=True)
            args.markdown_out.write_text(
                render_markdown(records, since, until, deduplicated),
                encoding="utf-8")
    except OSError:
        raise ExportError("OUTPUT_WRITE_FAILED") from None
    summary = {
        "exported": len(records),
        "deduplicated": deduplicated,
        "since": iso_text(since),
        "until": iso_text(until),
    }
    print(json.dumps(summary, ensure_ascii=False, allow_nan=False))
    return 0


def main(argv=None):
    parser = SanitizedParser(description=__doc__)
    group = parser.add_mutually_exclusive_group(required=True)
    group.add_argument("--input-json", type=Path)
    group.add_argument("--db-mode", action="store_true")
    group.add_argument("--print-sql", action="store_true")
    parser.add_argument("--out", type=Path)
    parser.add_argument("--since")
    parser.add_argument("--until")
    parser.add_argument("--days", type=int, default=7)
    parser.add_argument("--include-details", action="store_true")
    parser.add_argument("--markdown-out", type=Path)
    try:
        args = parser.parse_args(argv)
        return run(args)
    except ExportError as error:
        print(json.dumps({"error": str(error)}))
    except (OSError, ValueError, RecursionError):
        print(json.dumps({"error": "INVALID_INPUT_OR_OUTPUT"}))
    return 1


if __name__ == "__main__":
    raise SystemExit(main())
