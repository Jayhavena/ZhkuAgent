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
from urllib.parse import parse_qsl, urlsplit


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
VALID_SSLMODES = frozenset({"disable", "allow", "prefer", "require", "verify-ca", "verify-full"})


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
        doc = json.loads(path.read_text(encoding="utf-8"))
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


def load_db_events(since, until):
    url = os.environ.get("ZHKU_DB_URL", "").strip()
    user = os.environ.get("ZHKU_DB_USER", "").strip()
    password = os.environ.get("ZHKU_DB_PASSWORD", "")
    if not url or not user or not password:
        raise ExportError("MISSING_DB_ENV")
    host, port, dbname, sslmode = parse_db_url(url)
    sql = (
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
        f"AND created_at >= '{iso_text(since)}'::timestamptz "
        f"AND created_at < '{iso_text(until)}'::timestamptz"
    )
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


def normalize(event):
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
    return {
        # 只读取并严格校验受限枚举与标识符，主体哈希或对象类自由内容在导出前拦截。
        "traceId": trace_clean,
        "taskId": task_id,
        "runId": run_id,
        "reason": reason,
        "createdAt": created_at,
        "rating": rating,
    }


def export(events, since, until):
    filtered = []
    for index, raw in enumerate(events):
        event = normalize(raw)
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
        records.append({
            "traceId": event["traceId"],
            "taskId": event["taskId"],
            "runId": event["runId"],
            "reason": event["reason"],
            "reportedAt": iso_text(created_at),
            "weekBucket": f"{iso.year}-W{iso.week:02d}",
            "reviewStatus": "PENDING_TRIAGE",
        })
    return records, len(filtered) - len(records)


def run(args):
    until = parse_instant(args.until) if args.until else datetime.now(timezone.utc)
    since = parse_instant(args.since) if args.since else until - timedelta(days=args.days)
    if args.days < 1 or since >= until:
        raise ExportError("INVALID_WINDOW")

    events = read_events(args.input_json) if args.input_json else load_db_events(since, until)
    records, deduplicated = export(events, since, until)
    try:
        args.out.parent.mkdir(parents=True, exist_ok=True)
        args.out.write_text(
            "".join(json.dumps(record, ensure_ascii=False, allow_nan=False) + "\n"
                    for record in records),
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
    parser.add_argument("--out", type=Path, required=True)
    parser.add_argument("--since")
    parser.add_argument("--until")
    parser.add_argument("--days", type=int, default=7)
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
