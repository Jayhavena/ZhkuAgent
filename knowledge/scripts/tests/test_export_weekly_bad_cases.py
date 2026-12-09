"""export_weekly_bad_cases 的离线过滤、去重、脱敏与空窗口契约。"""
import contextlib
import io
import json
import os
from pathlib import Path
import sys
import tempfile
import unittest
from unittest import mock

SCRIPT_DIR = Path(__file__).resolve().parents[1]
sys.path.insert(0, str(SCRIPT_DIR))

import export_weekly_bad_cases as exporter  # noqa: E402

SINCE = "2026-10-01T00:00:00Z"
UNTIL = "2026-10-08T00:00:00Z"
PII = "SENTINEL-PII-VALUE"


TASK_ID = "11111111-1111-4111-8111-111111111101"
RUN_ID = "22222222-2222-4222-8222-222222222201"


def _run(argv):
    stdout = io.StringIO()
    with contextlib.redirect_stdout(stdout):
        code = exporter.main(argv)
    return code, stdout.getvalue()


def _event(trace_id, rating, created_at, **extra):
    event = {
        "traceId": trace_id,
        "taskId": TASK_ID,
        "runId": RUN_ID,
        "reason": "CITATION_MISMATCH" if rating == "INACCURATE" else None,
        "rating": rating,
        "createdAt": created_at,
    }
    event.update(extra)
    return event


class WeeklyBadCaseExportTest(unittest.TestCase):
    def setUp(self):
        self.tmp = tempfile.TemporaryDirectory()
        self.root = Path(self.tmp.name)

    def tearDown(self):
        self.tmp.cleanup()

    def _export(self, events, since=SINCE, until=UNTIL, container=False):
        source = self.root / "events.json"
        document = {"events": events} if container else events
        source.write_text(json.dumps(document, ensure_ascii=False), encoding="utf-8")
        output = self.root / "out.jsonl"
        code, stdout = _run([
            "--input-json", str(source), "--out", str(output),
            "--since", since, "--until", until])
        return code, json.loads(stdout), output

    def test_filters_window_and_rating_deduplicates_and_strips_pii(self):
        events = [
            _event("trace-0001", "INACCURATE", "2026-10-02T10:00:00Z",
                   actorHash=PII, actorId=PII, userId=PII, sessionId=PII),
            _event("trace-0002", "HELPFUL", "2026-10-03T10:00:00Z"),
            _event("trace-0003", "INACCURATE", "2026-09-30T10:00:00Z"),
            # until 为开区间，边界整点不能导出。
            _event("trace-0004", "INACCURATE", "2026-10-08T00:00:00Z"),
            _event("trace-0001", "INACCURATE", "2026-10-04T10:00:00Z"),
            _event("trace-0005", "INACCURATE", "2026-10-06T10:00:00Z",
                   runId="22222222-2222-4222-8222-222222222205"),
        ]
        code, summary, output = self._export(events, container=True)
        self.assertEqual(code, 0)
        self.assertEqual(summary["exported"], 2)
        self.assertEqual(summary["deduplicated"], 1)

        text = output.read_text(encoding="utf-8")
        self.assertNotIn(PII, text)
        lines = [json.loads(line) for line in text.splitlines()]
        self.assertEqual([line["traceId"] for line in lines], ["trace-0001", "trace-0005"])
        expected_keys = {"traceId", "taskId", "runId", "reason", "reportedAt",
                         "weekBucket", "reviewStatus"}
        for line in lines:
            self.assertEqual(set(line), expected_keys)
            self.assertEqual(line["reviewStatus"], "PENDING_TRIAGE")
        # 去重保留最早一次报告，因此 trace-0001 的周桶来自 10-02。
        self.assertEqual(lines[0]["weekBucket"], "2026-W40")
        self.assertEqual(lines[0]["reportedAt"], "2026-10-02T10:00:00Z")
        self.assertEqual(lines[1]["weekBucket"], "2026-W41")

    def test_reused_trace_keeps_each_distinct_answer(self):
        events = [
            _event("shared-trace", "INACCURATE", "2026-10-02T10:00:00Z"),
            _event("shared-trace", "INACCURATE", "2026-10-03T10:00:00Z",
                   taskId="11111111-1111-4111-8111-111111111102"),
            _event("shared-trace", "INACCURATE", "2026-10-04T10:00:00Z",
                   runId="22222222-2222-4222-8222-222222222202"),
        ]
        code, summary, output = self._export(events)
        self.assertEqual(code, 0)
        self.assertEqual(summary["exported"], 3)
        self.assertEqual(summary["deduplicated"], 0)
        rows = [json.loads(line) for line in output.read_text(encoding="utf-8").splitlines()]
        self.assertEqual([(row["taskId"], row["runId"]) for row in rows],
                         [(event["taskId"], event["runId"]) for event in events])

    def test_empty_window_writes_empty_file_and_valid_summary(self):
        code, summary, output = self._export([
            _event("trace-old01", "INACCURATE", "2026-09-01T10:00:00Z"),
        ])
        self.assertEqual(code, 0)
        self.assertEqual(summary["exported"], 0)
        self.assertEqual(summary["deduplicated"], 0)
        self.assertEqual(output.read_text(encoding="utf-8"), "")
        self.assertEqual(summary["since"], SINCE)
        self.assertEqual(summary["until"], UNTIL)

    def test_db_mode_without_environment_fails_without_leaking_password(self):
        output = self.root / "out.jsonl"
        secret = "db-secret-sentinel"
        with mock.patch.dict(os.environ, {
                "ZHKU_DB_URL": "", "ZHKU_DB_USER": "",
                "ZHKU_DB_PASSWORD": secret}):
            code, stdout = _run([
                "--db-mode", "--out", str(output),
                "--since", SINCE, "--until", UNTIL])
        self.assertEqual(code, 1)
        self.assertEqual(json.loads(stdout)["error"], "MISSING_DB_ENV")
        self.assertNotIn(secret, stdout)
        self.assertFalse(output.exists())

    def test_db_mode_exports_nonempty_query_result_and_keeps_secrets_out_of_argv(self):
        output = self.root / "out.jsonl"
        secret = "db-secret-sentinel"
        db_rows = [{
            "traceId": "trace-db-01",
            "taskId": TASK_ID,
            "runId": RUN_ID,
            "rating": "INACCURATE",
            "reason": "TABLE_NUMBER_ERROR",
            "createdAt": "2026-10-05T09:30:00.000Z",
        }]
        completed = mock.Mock(returncode=0, stdout=json.dumps(db_rows), stderr="")
        with mock.patch.dict(os.environ, {
                "ZHKU_DB_URL": "jdbc:postgresql://127.0.0.1:54329/zhkuagent?sslmode=disable",
                "ZHKU_DB_USER": "zhkuagent",
                "ZHKU_DB_PASSWORD": secret}):
            with mock.patch.object(exporter.subprocess, "run", return_value=completed) as run_mock:
                code, stdout = _run([
                    "--db-mode", "--out", str(output),
                    "--since", SINCE, "--until", UNTIL])
        self.assertEqual(code, 0)
        summary = json.loads(stdout)
        self.assertEqual(summary["exported"], 1)
        self.assertEqual(run_mock.call_count, 1)
        argv = run_mock.call_args.args[0]
        env = run_mock.call_args.kwargs["env"]
        self.assertFalse(any(secret in part or "jdbc:" in part or "postgresql:" in part for part in argv))
        self.assertIn("'rating', rating", argv[-1])
        self.assertEqual(env["PGHOST"], "127.0.0.1")
        self.assertEqual(env["PGPORT"], "54329")
        self.assertEqual(env["PGDATABASE"], "zhkuagent")
        self.assertEqual(env["PGUSER"], "zhkuagent")
        self.assertEqual(env["PGPASSWORD"], secret)
        self.assertEqual(env["PGSSLMODE"], "disable")
        lines = [json.loads(line) for line in output.read_text(encoding="utf-8").splitlines()]
        self.assertEqual(len(lines), 1)
        self.assertEqual(lines[0]["traceId"], "trace-db-01")
        self.assertEqual(lines[0]["reason"], "TABLE_NUMBER_ERROR")

    def test_rejects_credential_bearing_db_url_before_launching_psql(self):
        output = self.root / "out.jsonl"
        secret = "db-url-secret-sentinel"
        for bad_url in [
            f"jdbc:postgresql://zhkuagent:{secret}@127.0.0.1:54329/zhkuagent",
            f"jdbc:postgresql://127.0.0.1:54329/zhkuagent?password={secret}",
        ]:
            with mock.patch.dict(os.environ, {
                    "ZHKU_DB_URL": bad_url,
                    "ZHKU_DB_USER": "zhkuagent",
                    "ZHKU_DB_PASSWORD": "env-password-sentinel"}):
                with mock.patch.object(exporter.subprocess, "run") as run_mock:
                    code, stdout = _run([
                        "--db-mode", "--out", str(output),
                        "--since", SINCE, "--until", UNTIL])
            self.assertEqual(code, 1)
            self.assertEqual(json.loads(stdout)["error"], "CREDENTIALS_IN_DB_URL")
            self.assertNotIn(secret, stdout)
            self.assertEqual(run_mock.call_count, 0)
            self.assertFalse(output.exists())

    def test_rejects_pii_or_invalid_values_in_retained_fields(self):
        bad_cases = [
            _event("student@zhku.edu.cn", "INACCURATE", "2026-10-02T10:00:00Z"),
            _event("trace-0001", "INACCURATE", "2026-10-02T10:00:00Z", reason={"actorHash": PII}),
            _event("trace-0001", "INACCURATE", "2026-10-02T10:00:00Z", taskId="not-a-uuid"),
            _event("trace-0001", "INACCURATE", "2026-10-02T10:00:00Z", reason="FREE_TEXT_WITH_PII"),
            _event("trace-0001", "HELPFUL", "2026-10-02T10:00:00Z", reason="OTHER"),
        ]
        for idx, bad in enumerate(bad_cases):
            source = self.root / f"bad-{idx}.json"
            output = self.root / f"bad-{idx}.jsonl"
            source.write_text(json.dumps([bad], ensure_ascii=False), encoding="utf-8")
            code, stdout = _run([
                "--input-json", str(source), "--out", str(output),
                "--since", SINCE, "--until", UNTIL])
            self.assertEqual(code, 1)
            self.assertEqual(json.loads(stdout)["error"], "INVALID_EVENT")
            self.assertNotIn(PII, stdout)
            self.assertFalse(output.exists())


if __name__ == "__main__":
    unittest.main()
