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
    def test_trace_is_tied_to_one_snapshot_and_never_exports_raw_payloads(self):
        audit = dict(runId=RUN_ID, snapshotVersion=2, skill_id=PII, timeout_rejected=True,
                     skill_loop_stop="EVIDENCE_SUFFICIENT",
                     run_steps=[dict(stage="PLAN", ms=11, prompt=PII)],
                     skill_checks=[dict(tool="retake-rules", status="CONFLICT", reason=PII)],
                     grand_total_tokens=1000)
        event = _event("trace-00001", "INACCURATE", SINCE, auditDetailJson=audit,
                       tokenUsageJson=json.dumps(dict(scope="turn_summary", grand_total_tokens=42, calls=[PII])),
                       snapshotJson=dict(runId=RUN_ID, version=2))
        self.assertNotIn("details", exporter.normalize(event))
        details = exporter.normalize(event, True)["details"]
        self.assertNotIn(PII, json.dumps(details))
        self.assertEqual(details["runTrace"]["skill_loop_stop"], "EVIDENCE_SUFFICIENT")
        self.assertEqual(details["runTrace"]["run_steps"], [dict(stage="PLAN", ms=11)])
        self.assertEqual(details["runTrace"]["grand_total_tokens"], 42)
        event["tokenUsageJson"] = "{}"
        self.assertNotIn("grand_total_tokens", exporter.normalize(event, True)["details"]["runTrace"])
        xref_audit = dict(
            runId=RUN_ID,
            snapshotVersion=2,
            skill_loop_stop="REF_CROSS_VERSION",
            run_steps=[dict(stage="PLAN", ms=5), dict(stage="TOOL", ms=2)],
            skill_checks=[dict(tool="cross-ref-follow", status="REF_CROSS_VERSION",
                               sourceClause="第七条", targetClause="第四十一条", reason=PII)],
        )
        xref_details = exporter.normalize(dict(event, auditDetailJson=xref_audit), True)["details"]
        self.assertNotIn(PII, json.dumps(xref_details))
        self.assertEqual(xref_details["runTrace"]["skill_loop_stop"], "REF_CROSS_VERSION")
        self.assertEqual(xref_details["runTrace"]["skill_checks"], [
            dict(tool="cross-ref-follow", status="REF_CROSS_VERSION", sourceClause="第七条", targetClause="第四十一条")
        ])
        for field, value in (("snapshotVersion", 1), ("runId", TASK_ID), ("traceId", "trace-99999")):
            with self.assertRaisesRegex(exporter.ExportError, "MISMATCHED_RUN"):
                exporter.normalize(dict(event, auditDetailJson={**audit, field:value}), True)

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

    def test_db_mode_include_details_joins_task_and_audit_and_renders_markdown_without_pii(self):
        output = self.root / "bad-cases.jsonl"
        md_out = self.root / "bad-cases.md"
        secret = "db-secret-sentinel"
        chunk_id = "33333333-3333-4333-8333-333333333301"
        source_id = "44444444-4444-4444-8444-444444444401"
        snapshot = {
            "schemaVersion": 3,
            "result": {
                "coverage": "PARTIAL",
                "items": [{
                    "id": "q1",
                    "coverage": "PARTIAL",
                    "claims": [{"id": "c1", "text": "本科生平均学分绩点达到 2.0 及以上方可授予学士学位。"}],
                    "issues": [{
                        "id": "i1",
                        "kind": "DATA_GAP",
                        "reasonCode": "DETAIL_NOT_IN_REVIEWED_TEXT",
                        "message": "未找到补考替代绩点的例外规定。",
                        "nextStep": "请以教务处最新通知为准。",
                    }],
                    "clarification": [],
                }],
                "evidence": [{
                    "id": "ev-1",
                    "sourceId": source_id,
                    "chunkId": chunk_id,
                    "revision": "2025.9.2",
                    "quote": "平均学分绩点达到 2.0 及以上者授予学士学位。",
                    "startInclusive": 12,
                    "endExclusive": 34,
                    "originalToken": "55555555-5555-4555-8555-555555555501",
                }],
            },
        }
        audit_detail = {
            "top_k_candidates": [{
                "chunkId": chunk_id,
                "sourceId": source_id,
                "docFamilyId": "zhku_student_handbook_2025",
                "docVersion": "2025.9.2",
                "clauseNo": "第二十一条",
                "hierarchyPath": "学籍管理规定 > 第五章 > 第二十一条",
                "vectorRank": 1,
                "lexicalRank": 2,
                "cosineDistance": 0.1423,
                "lexicalScore": 0.6125,
                "rrfScore": 0.0325,
                "rerankScore": 0.9182,
                "adopted": True,
                "actorHash": PII,
            }],
        }
        db_rows = [{
            "traceId": "trace-detail-01",
            "taskId": TASK_ID,
            "runId": RUN_ID,
            "rating": "INACCURATE",
            "reason": "MISSING_CLAUSE",
            "createdAt": "2026-10-05T09:30:00.000Z",
            "actor_hash": PII,
            "ownerActorId": PII,
            "question": "绩点不到 2.0 可以拿学位证吗？",
            "finalCoverage": "PARTIAL",
            "failureCode": None,
            "snapshotJson": json.dumps(snapshot, ensure_ascii=False),
            "auditDetailJson": json.dumps(audit_detail, ensure_ascii=False),
            "latencyMs": 1420,
        }]
        completed = mock.Mock(returncode=0, stdout=json.dumps(db_rows, ensure_ascii=False), stderr="")
        with mock.patch.dict(os.environ, {
                "ZHKU_DB_URL": "jdbc:postgresql://postgres:5432/zhkuagent_rulecheck_e2e",
                "ZHKU_DB_USER": "zhkuagent",
                "ZHKU_DB_PASSWORD": secret}):
            with mock.patch.object(exporter.subprocess, "run", return_value=completed) as run_mock:
                code, stdout = _run([
                    "--db-mode", "--include-details",
                    "--out", str(output),
                    "--markdown-out", str(md_out),
                    "--since", SINCE, "--until", UNTIL])

        self.assertEqual(code, 0)
        summary = json.loads(stdout)
        self.assertEqual(summary["exported"], 1)
        sql = run_mock.call_args.args[0][-1]
        self.assertIn("LEFT JOIN rule_agent_task", sql)
        self.assertIn("task_audit_events", sql)
        self.assertNotIn("actor_hash", sql)
        self.assertNotIn("owner_actor_id", sql)

        raw_jsonl = output.read_text(encoding="utf-8")
        raw_md = md_out.read_text(encoding="utf-8")
        self.assertNotIn(PII, raw_jsonl)
        self.assertNotIn(PII, raw_md)
        self.assertNotIn(secret, raw_jsonl)
        self.assertNotIn(secret, raw_md)

        row = json.loads(raw_jsonl.splitlines()[0])
        self.assertEqual(row["question"], "绩点不到 2.0 可以拿学位证吗？")
        self.assertEqual(row["finalCoverage"], "PARTIAL")
        self.assertIsNone(row["failureCode"])
        self.assertEqual(row["latencyMs"], 1420)
        self.assertEqual(row["answerSummary"]["claims"], ["本科生平均学分绩点达到 2.0 及以上方可授予学士学位。"])
        self.assertEqual(len(row["answerSummary"]["issues"]), 1)
        self.assertEqual(len(row["citations"]), 1)
        self.assertEqual(row["citations"][0]["clauseNo"], "第二十一条")
        self.assertNotIn("originalToken", row["citations"][0])
        self.assertEqual(len(row["topKCandidates"]), 1)
        self.assertTrue(row["topKCandidates"][0]["adopted"])
        self.assertNotIn("actorHash", row["topKCandidates"][0])

        self.assertIn("# 每周点踩错题复盘单", raw_md)
        self.assertIn("遗漏关键条款", raw_md)
        self.assertIn("绩点不到 2.0 可以拿学位证吗？", raw_md)
        self.assertIn("第二十一条", raw_md)
        self.assertIn("0.9182", raw_md)

    def test_print_sql_and_stdin_pipe_export_markdown(self):
        code_sql, sql_out = _run([
            "--print-sql", "--include-details",
            "--since", SINCE, "--until", UNTIL])
        self.assertEqual(code_sql, 0)
        self.assertIn("LEFT JOIN rule_agent_task", sql_out)
        self.assertNotIn("actor_hash", sql_out)

        output = self.root / "stdin.jsonl"
        md_out = self.root / "stdin.md"
        events = [_event("trace-stdin-01", "INACCURATE", "2026-10-03T12:00:00Z",
                         question="公选课一学期最多选几门？", actorHash=PII)]
        with mock.patch.object(exporter.sys, "stdin", io.StringIO(json.dumps(events, ensure_ascii=False))):
            code, stdout = _run([
                "--input-json", "-", "--include-details",
                "--out", str(output), "--markdown-out", str(md_out),
                "--since", SINCE, "--until", UNTIL])
        self.assertEqual(code, 0)
        self.assertEqual(json.loads(stdout)["exported"], 1)
        self.assertIn("公选课一学期最多选几门？", md_out.read_text(encoding="utf-8"))
        self.assertNotIn(PII, md_out.read_text(encoding="utf-8"))


if __name__ == "__main__":
    unittest.main()
