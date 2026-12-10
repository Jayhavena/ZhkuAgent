"""verify_pgvector_backup_restore.py 的离线单元测试：覆盖校验护栏、命令构造、快照比对与异常回收。"""

from __future__ import annotations

import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest
from unittest.mock import patch

SCRIPTS_DIR = Path(__file__).resolve().parents[1]
if str(SCRIPTS_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPTS_DIR))

import verify_pgvector_backup_restore as drill


def _fake_snapshot_outputs(
    *,
    flyway_version: str = "34",
    entry_count: int = 2,
    extensions: str = "pg_trgm\nvector\n",
    hnsw_index: str = drill.REQUIRED_HNSW_INDEX,
    top1_chunk_id: str = drill.CHILD_CHUNK_A_ID,
    top1_distance: str = "0.2000000000",
    global_quota: int = 42,
    actor_quota: int = 7,
) -> dict[str, str]:
    counts_lines = [
        f"flyway_schema_history|35",
        f"knowledge_source|1",
        f"knowledge_chunk|3",
        f"embedding_profile|1",
        f"retrieval_index_run|1",
        f"retrieval_index_entry|{entry_count}",
        f"rule_agent_daily_quota|2",
        f"rule_agent_task_rate_event|2",
    ]
    return {
        "flyway": f"flyway|{flyway_version}\n",
        "counts": "\n".join(counts_lines) + "\n",
        "extensions": extensions,
        "hnsw_index": f"{hnsw_index}\n" if hnsw_index else "",
        "top1_vector": f"{top1_chunk_id}|{top1_distance}\n",
        "quotas": (
            f"ACTOR_DAILY_TASK|{drill.RATE_ACTOR_ID}|{actor_quota}\n"
            f"GLOBAL_PROVIDER_CALL|GLOBAL|{global_quota}\n"
        ),
    }


class FakeDrillBackend:
    def __init__(
        self,
        *,
        src_port: int = 55461,
        dst_port: int = 55462,
        src_outputs: dict[str, str] | None = None,
        dst_outputs: dict[str, str] | None = None,
        fail_restore: bool = False,
        leave_container_behind: bool = False,
    ) -> None:
        self.ports = [src_port, dst_port]
        self.src_outputs = src_outputs or _fake_snapshot_outputs()
        self.dst_outputs = dst_outputs or _fake_snapshot_outputs()
        self.fail_restore = fail_restore
        self.leave_container_behind = leave_container_behind
        self.containers: dict[str, dict[str, str]] = {}
        self.removed: list[str] = []
        self.src_container: str | None = None
        self.dst_container: str | None = None
        self.seeded = False
        self.restored_bytes = b""

    def start_container(
        self, image: str, container_name: str, db_name: str, db_user: str, password: str, timeout_seconds: int
    ) -> int:
        if self.src_container is None:
            self.src_container = container_name
        else:
            self.dst_container = container_name
        self.containers[container_name] = {"image": image, "db": db_name, "user": db_user, "password": password}
        return self.ports.pop(0)

    def wait_ready(
        self, container_name: str, db_user: str, db_name: str, timeout_seconds: int, password: str = ""
    ) -> None:
        assert container_name in self.containers

    def run_flyway_migration(
        self, repo_root: Path, host_port: int, db_name: str, password: str, skip_compile: bool
    ) -> None:
        assert db_name == drill.DB_NAME

    def exec_psql(
        self, container_name: str, db_user: str, db_name: str, password: str, sql_text: str
    ) -> str:
        if "INSERT INTO knowledge_source" in sql_text:
            self.seeded = True
            return ""
        outputs = self.src_outputs if container_name == self.src_container else self.dst_outputs
        if "flyway_schema_history" in sql_text and "installed_rank DESC" in sql_text:
            return outputs["flyway"]
        if "UNION ALL" in sql_text:
            return outputs["counts"]
        if "pg_extension" in sql_text:
            return outputs["extensions"]
        if "pg_indexes" in sql_text:
            return outputs["hnsw_index"]
        if "hnsw.iterative_scan" in sql_text:
            return outputs["top1_vector"]
        if "FROM rule_agent_daily_quota" in sql_text:
            return outputs["quotas"]
        raise AssertionError(f"Unexpected SQL: {sql_text[:120]}")

    def pg_dump(self, container_name: str, db_user: str, db_name: str, password: str) -> bytes:
        assert self.seeded
        return b"PGDMP-SYNTHETIC-BACKUP-PAYLOAD"

    def pg_restore(
        self, container_name: str, db_user: str, db_name: str, password: str, dump_bytes: bytes
    ) -> None:
        if self.fail_restore:
            raise RuntimeError(f"pg_restore failed with password {password}")
        self.restored_bytes = dump_bytes

    def remove_container(self, container_name: str) -> None:
        self.removed.append(container_name)
        if not self.leave_container_behind:
            self.containers.pop(container_name, None)

    def container_exists(self, container_name: str) -> bool:
        return container_name in self.containers


class VerifyPgvectorBackupRestoreTests(unittest.TestCase):
    def test_validates_image_and_rejects_port_54329(self) -> None:
        self.assertEqual(drill._validate_image(drill.DEFAULT_IMAGE), drill.DEFAULT_IMAGE)
        for bad_image in ("", "   ", "-bad", "repo/../pg16", "postgres:15-bookworm", "bad image:pg16"):
            with self.assertRaises(ValueError):
                drill._validate_image(bad_image)

        self.assertEqual(drill._validate_port(55461), 55461)
        for bad_port in (54329, 80, 1023, 65536):
            with self.assertRaises(ValueError):
                drill._validate_port(bad_port)

    def test_scrubbed_env_strips_sensitive_vars_and_passes_no_secrets_in_argv(self) -> None:
        recorded: list[tuple[list[str], dict[str, str] | None]] = []

        def fake_runner(cmd, **kwargs):
            recorded.append((list(cmd), kwargs.get("env")))
            if "port" in cmd:
                return subprocess.CompletedProcess(cmd, 0, stdout="127.0.0.1:55461\n", stderr="")
            if "pg_dump" in cmd:
                return subprocess.CompletedProcess(cmd, 0, stdout=b"PGDMP", stderr=b"")
            return subprocess.CompletedProcess(cmd, 0, stdout="", stderr="")

        secret = "SuperSecretToken_NeverInArgv_48Hex"
        with patch.dict(
            os.environ,
            {
                "ZHKU_DB_PASSWORD": "leaked-parent-password",
                "DASHSCOPE_API_KEY": "leaked-api-key",
            },
            clear=False,
        ):
            backend = drill.DockerMavenBackend(runner=fake_runner)
            port = backend.start_container(drill.DEFAULT_IMAGE, "c1", drill.DB_NAME, drill.DB_USER, secret, 30)
            self.assertEqual(port, 55461)
            backend.run_flyway_migration(Path(__file__).resolve().parents[3], port, drill.DB_NAME, secret, True)
            backend.exec_psql("c1", drill.DB_USER, drill.DB_NAME, secret, "SELECT 1;")
            backend.pg_dump("c1", drill.DB_USER, drill.DB_NAME, secret)
            backend.pg_restore("c1", drill.DB_USER, drill.DB_NAME, secret, b"PGDMP")

        for cmd, env in recorded:
            joined = " ".join(cmd)
            self.assertNotIn(secret, joined)
            self.assertNotIn("-Dzhku.db.password", joined)
            self.assertNotIn("leaked-parent-password", str(env))
            self.assertNotIn("DASHSCOPE_API_KEY", env or {})

    def test_dry_run_writes_summary_without_running_containers(self) -> None:
        with tempfile.TemporaryDirectory() as tmp_dir:
            summary_path = Path(tmp_dir) / "dry-run.json"
            exit_code = drill.main(["--dry-run", "--summary", str(summary_path)])
            self.assertEqual(exit_code, 0)
            payload = json.loads(summary_path.read_text(encoding="utf-8"))
            self.assertEqual(payload["mode"], "dry-run")
            self.assertTrue(payload["passed"])
            self.assertEqual(payload["forbiddenPort"], 54329)
            self.assertEqual(payload["expectedFlywayVersion"], "34")

    def test_mocked_drill_succeeds_without_leaking_passwords(self) -> None:
        backend = FakeDrillBackend()
        result = drill.verify_backup_restore_drill(
            repo_root=Path(__file__).resolve().parents[3],
            backend=backend,
        )
        self.assertTrue(result["passed"])
        self.assertEqual(result["latestFlywayVersion"], "34")
        self.assertTrue(result["rowCountsMatch"])
        self.assertTrue(result["extensionsMatch"])
        self.assertTrue(result["hnswIndexMatch"])
        self.assertTrue(result["top1Match"])
        self.assertTrue(result["quotasMatch"])
        self.assertTrue(result["cleanupConfirmed"])
        self.assertEqual(len(backend.removed), 2)
        rendered = json.dumps(result, ensure_ascii=False)
        self.assertNotIn("password", rendered.lower())

    def test_rejects_mismatches_in_flyway_counts_vector_or_quotas(self) -> None:
        cases = [
            _fake_snapshot_outputs(flyway_version="33"),
            _fake_snapshot_outputs(entry_count=1),
            _fake_snapshot_outputs(extensions="pg_trgm\n"),
            _fake_snapshot_outputs(hnsw_index=""),
            _fake_snapshot_outputs(top1_chunk_id=drill.CHILD_CHUNK_B_ID),
            _fake_snapshot_outputs(top1_distance="0.2500000000"),
            _fake_snapshot_outputs(global_quota=41),
        ]
        for bad_dst in cases:
            backend = FakeDrillBackend(dst_outputs=bad_dst)
            with self.assertRaises(RuntimeError):
                drill.verify_backup_restore_drill(
                    repo_root=Path(__file__).resolve().parents[3],
                    backend=backend,
                )
            self.assertEqual(len(backend.removed), 2)

    def test_cleans_up_containers_on_failure_and_fails_if_cleanup_incomplete(self) -> None:
        failing_backend = FakeDrillBackend(fail_restore=True)
        with self.assertRaises(RuntimeError) as ctx:
            drill.verify_backup_restore_drill(
                repo_root=Path(__file__).resolve().parents[3],
                backend=failing_backend,
            )
        self.assertEqual(len(failing_backend.removed), 2)
        self.assertEqual(len(failing_backend.containers), 0)
        self.assertIn("pg_restore failed", str(ctx.exception))

        dirty_backend = FakeDrillBackend(leave_container_behind=True)
        with self.assertRaises(RuntimeError) as dirty_ctx:
            drill.verify_backup_restore_drill(
                repo_root=Path(__file__).resolve().parents[3],
                backend=dirty_backend,
            )
        self.assertIn("演练容器未彻底清理", str(dirty_ctx.exception))


if __name__ == "__main__":
    unittest.main()
