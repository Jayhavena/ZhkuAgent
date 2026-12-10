#!/usr/bin/env python3
"""PG16 + pgvector 离线备份恢复演练脚本（覆盖 Flyway V1-V34、1024 维 HNSW 近邻与 V34 配额账本）。"""

from __future__ import annotations

import argparse
from contextlib import contextmanager
from dataclasses import dataclass
from datetime import datetime, timezone
import json
import os
from pathlib import Path
import re
import secrets
import shutil
import signal
import subprocess
import sys
import tempfile
import time
from typing import Any, Callable, Mapping, Sequence

DEFAULT_IMAGE = "pgvector/pgvector:0.8.6-pg16-bookworm"
DB_NAME = "zhkuagent_rulecheck_e2e"
DB_USER = "zhkuagent"
# 该端口属于用户共享演示库；任何临时容器映射或检测都必须避开 54329。
FORBIDDEN_PORT = 54329
MIN_PORT = 1024
MAX_PORT = 65535
DEFAULT_READY_TIMEOUT_SECONDS = 90
VECTOR_DIMENSIONS = 1024
TEST_PROFILE_ID = "backup-drill-1024"
EXPECTED_FLYWAY_VERSION = "34"
REQUIRED_EXTENSIONS = ("pg_trgm", "vector")
REQUIRED_HNSW_INDEX = "idx_retrieval_index_entry_embedding_1024_hnsw"
TARGET_TABLES = (
    "flyway_schema_history",
    "knowledge_source",
    "knowledge_chunk",
    "embedding_profile",
    "retrieval_index_run",
    "retrieval_index_entry",
    "rule_agent_daily_quota",
    "rule_agent_task_rate_event",
)

SOURCE_ID = "11111111-1111-4111-8111-111111111101"
PARENT_CHUNK_ID = "22222222-2222-4222-8222-222222222201"
CHILD_CHUNK_A_ID = "22222222-2222-4222-8222-222222222202"
CHILD_CHUNK_B_ID = "22222222-2222-4222-8222-222222222203"
INDEX_RUN_ID = "33333333-3333-4333-8333-333333333301"
INDEX_ENTRY_A_ID = "44444444-4444-4444-8444-444444444401"
INDEX_ENTRY_B_ID = "44444444-4444-4444-8444-444444444402"
RATE_ACTOR_ID = "55555555-5555-4555-8555-555555555501"
RATE_EVENT_1_ID = "66666666-6666-4666-8666-666666666601"
RATE_EVENT_2_ID = "66666666-6666-4666-8666-666666666602"

IMAGE_PATTERN = re.compile(
    r"^[A-Za-z0-9._-]+(?:/[A-Za-z0-9._-]+)*(?::[A-Za-z0-9._-]+)?(?:@sha256:[0-9a-f]{64})?$"
)
HOST_PORT_PATTERN = re.compile(r"^127\.0\.0\.1:(\d+)$")
SENSITIVE_ENV_KEYS = (
    "ZHKU_DB_URL",
    "ZHKU_DB_PASSWORD",
    "ZHKU_RULECHECK_IDENTITY_DB_URL",
    "ZHKU_RULECHECK_IDENTITY_DB_USER",
    "ZHKU_RULECHECK_IDENTITY_DB_PASSWORD",
    "DASHSCOPE_API_KEY",
    "PGPASSWORD",
    "POSTGRES_PASSWORD",
)


class _SanitizedArgumentParser(argparse.ArgumentParser):
    """参数异常时不直接回显原始环境/凭据片段，防止意外把敏感字符串带入控制台日志。"""

    def error(self, message: str) -> None:
        self.print_usage(sys.stderr)
        sanitized = message.splitlines()[0][:200] if message else "invalid arguments"
        self.exit(2, f"{self.prog}: error: {sanitized}\n")


def _validate_image(image: str) -> str:
    candidate = (image or "").strip()
    if not candidate or candidate.startswith("-") or ".." in candidate or not IMAGE_PATTERN.match(candidate):
        raise ValueError(f"非法 Docker 镜像引用: {image!r}")
    if "pg16" not in candidate:
        raise ValueError(f"仅允许 PostgreSQL 16 镜像，拒绝: {candidate}")
    return candidate


def _validate_port(port: int) -> int:
    if port == FORBIDDEN_PORT:
        raise ValueError(f"禁止使用共享演示库端口 {FORBIDDEN_PORT}")
    if port < MIN_PORT or port > MAX_PORT:
        raise ValueError(f"回环映射端口超出允许范围 [{MIN_PORT}, {MAX_PORT}]: {port}")
    return port


def _scrubbed_environment(extra: Mapping[str, str] | None = None) -> dict[str, str]:
    # 先剥离父进程遗留数据库/模型变量，确保隔离演练不会读到其他库凭据。
    env = os.environ.copy()
    for key in SENSITIVE_ENV_KEYS:
        env.pop(key, None)
    if extra:
        env.update(extra)
    return env


def _redact_secrets(text: str, secrets_to_hide: Sequence[str]) -> str:
    redacted = text or ""
    for secret in secrets_to_hide:
        if secret:
            redacted = redacted.replace(secret, "***")
    return redacted


@contextmanager
def _guarded_signals() -> Any:
    previous_int = signal.getsignal(signal.SIGINT)
    has_sigterm = hasattr(signal, "SIGTERM")
    previous_term = signal.getsignal(signal.SIGTERM) if has_sigterm else None

    def _raise_interrupt(signum: int, _frame: Any) -> None:
        raise KeyboardInterrupt(f"received signal {signum}")

    signal.signal(signal.SIGINT, _raise_interrupt)
    if has_sigterm:
        signal.signal(signal.SIGTERM, _raise_interrupt)
    try:
        yield
    finally:
        signal.signal(signal.SIGINT, previous_int)
        if has_sigterm and previous_term is not None:
            signal.signal(signal.SIGTERM, previous_term)


def _unit_vector_literal(hot_index: int, dimensions: int = VECTOR_DIMENSIONS) -> str:
    values = ["1" if idx == hot_index else "0" for idx in range(dimensions)]
    return "[" + ",".join(values) + "]"


def _query_vector_literal(dimensions: int = VECTOR_DIMENSIONS) -> str:
    # 查询向量与 index=0 夹角显著更近 (cos=0.8, dist=0.2 vs index=1 cos=0.6, dist=0.4)。
    values = ["0.8", "0.6"] + ["0"] * (dimensions - 2)
    return "[" + ",".join(values) + "]"


def build_seed_sql() -> str:
    vec_a = _unit_vector_literal(0)
    vec_b = _unit_vector_literal(1)
    checksum_src = "a" * 64
    checksum_parent = "b" * 64
    checksum_a = "c" * 64
    checksum_b = "d" * 64
    sha_a = "e" * 64
    sha_b = "f" * 64

    return f"""
BEGIN;
INSERT INTO knowledge_source (
    id, title, source_type, source_version, publication_status, published_at,
    content_checksum, visibility_scope, publication_scope, review_notice,
    sharing_rights_confirmed, document_family, knowledge_scope,
    doc_family_id, doc_version, applicable_cohorts, effective_status, target_visibility_scope
) VALUES (
    '{SOURCE_ID}'::uuid,
    'PG16 备份恢复演练规章样本',
    'PDF',
    'backup-drill-2025.9.2',
    'PUBLISHED',
    CURRENT_TIMESTAMP,
    '{checksum_src}',
    'STUDENT_VISIBLE',
    '本科生受控试点演练',
    '合成备份演练数据，不代表线上授权文档。',
    TRUE,
    'STUDENT_HANDBOOK',
    'PUBLIC_ELECTIVE_CREDIT_LIMIT',
    'zhku_handbook_drill',
    '2025.9.2',
    ARRAY['2025']::text[],
    'ACTIVE',
    'STUDENT_VISIBLE'
);

INSERT INTO knowledge_chunk (
    id, source_id, chunk_index, page_number, source_locator, content, content_checksum,
    doc_family_id, doc_version, applicable_cohorts, effective_status,
    clause_no, hierarchy_path, chunk_role, parent_chunk_id, lexical_tokens, retrieval_text, generation_content
) VALUES (
    '{PARENT_CHUNK_ID}'::uuid,
    '{SOURCE_ID}'::uuid,
    0,
    12,
    '第十二条（母条款）',
    '本科生选修公共选修课程应按培养方案控制每学期学分上限。',
    '{checksum_parent}',
    'zhku_handbook_drill',
    '2025.9.2',
    ARRAY['2025']::text[],
    'ACTIVE',
    '第十二条',
    '第三章 课程考核与选课 > 第十二条',
    'PARENT',
    NULL,
    '本科生 选修 公共选修课程 培养方案 学分上限',
    '第十二条 本科生选修公共选修课程应按培养方案控制每学期学分上限。',
    '本科生选修公共选修课程应按培养方案控制每学期学分上限。'
);

INSERT INTO knowledge_chunk (
    id, source_id, chunk_index, page_number, source_locator, content, content_checksum,
    doc_family_id, doc_version, applicable_cohorts, effective_status,
    clause_no, hierarchy_path, chunk_role, parent_chunk_id, lexical_tokens, retrieval_text, generation_content
) VALUES
(
    '{CHILD_CHUNK_A_ID}'::uuid,
    '{SOURCE_ID}'::uuid,
    1,
    12,
    '第十二条第一款',
    '普通本科生每学期公共选修课最高不得超过 4 学分。',
    '{checksum_a}',
    'zhku_handbook_drill',
    '2025.9.2',
    ARRAY['2025']::text[],
    'ACTIVE',
    '第十二条',
    '第三章 课程考核与选课 > 第十二条 > 第一款',
    'CHILD',
    '{PARENT_CHUNK_ID}'::uuid,
    '普通本科生 每学期 公共选修课 4学分 上限',
    '第十二条第一款 普通本科生每学期公共选修课最高不得超过 4 学分。',
    '普通本科生每学期公共选修课最高不得超过 4 学分。'
),
(
    '{CHILD_CHUNK_B_ID}'::uuid,
    '{SOURCE_ID}'::uuid,
    2,
    13,
    '第十三条第一款',
    '辅修或跨学科专业选课学分另按专门规定执行。',
    '{checksum_b}',
    'zhku_handbook_drill',
    '2025.9.2',
    ARRAY['2025']::text[],
    'ACTIVE',
    '第十三条',
    '第三章 课程考核与选课 > 第十三条 > 第一款',
    'CHILD',
    '{PARENT_CHUNK_ID}'::uuid,
    '辅修 跨学科 专业选课 学分',
    '第十三条第一款 辅修或跨学科专业选课学分另按专门规定执行。',
    '辅修或跨学科专业选课学分另按专门规定执行。'
);

INSERT INTO embedding_profile (
    profile_id, provider, model, dimensions, status, activated_at
) VALUES (
    '{TEST_PROFILE_ID}',
    'dashscope',
    'text-embedding-v4',
    {VECTOR_DIMENSIONS},
    'ACTIVE',
    CURRENT_TIMESTAMP
);

INSERT INTO retrieval_index_run (
    id, profile_id, chunking_version, status, finished_at, indexed_entries
) VALUES (
    '{INDEX_RUN_ID}'::uuid,
    '{TEST_PROFILE_ID}',
    'structured-rule-v1',
    'COMPLETED',
    CURRENT_TIMESTAMP,
    2
);

INSERT INTO retrieval_index_entry (
    id, run_id, profile_id, chunk_id, source_version, chunking_version, content_checksum,
    embedding, doc_family_id, doc_version, applicable_cohorts, effective_status,
    embedding_1024, retrieval_text_sha256
) VALUES
(
    '{INDEX_ENTRY_A_ID}'::uuid,
    '{INDEX_RUN_ID}'::uuid,
    '{TEST_PROFILE_ID}',
    '{CHILD_CHUNK_A_ID}'::uuid,
    'backup-drill-2025.9.2',
    'structured-rule-v1',
    '{checksum_a}',
    '{vec_a}'::vector,
    'zhku_handbook_drill',
    '2025.9.2',
    ARRAY['2025']::text[],
    'ACTIVE',
    '{vec_a}'::vector(1024),
    '{sha_a}'
),
(
    '{INDEX_ENTRY_B_ID}'::uuid,
    '{INDEX_RUN_ID}'::uuid,
    '{TEST_PROFILE_ID}',
    '{CHILD_CHUNK_B_ID}'::uuid,
    'backup-drill-2025.9.2',
    'structured-rule-v1',
    '{checksum_b}',
    '{vec_b}'::vector,
    'zhku_handbook_drill',
    '2025.9.2',
    ARRAY['2025']::text[],
    'ACTIVE',
    '{vec_b}'::vector(1024),
    '{sha_b}'
);

INSERT INTO rule_agent_daily_quota (quota_date, scope_type, scope_key, used_count) VALUES
    (DATE '2026-12-09', 'GLOBAL_PROVIDER_CALL', 'GLOBAL', 42),
    (DATE '2026-12-09', 'ACTOR_DAILY_TASK', '{RATE_ACTOR_ID}', 7);

INSERT INTO rule_agent_task_rate_event (id, actor_id, submitted_at) VALUES
    ('{RATE_EVENT_1_ID}'::uuid, '{RATE_ACTOR_ID}'::uuid, TIMESTAMPTZ '2026-12-09T09:00:00Z'),
    ('{RATE_EVENT_2_ID}'::uuid, '{RATE_ACTOR_ID}'::uuid, TIMESTAMPTZ '2026-12-09T09:00:15Z');
COMMIT;
"""


def build_snapshot_queries() -> dict[str, str]:
    qvec = _query_vector_literal()
    counts_union = "\nUNION ALL\n".join(
        f"SELECT '{table}', count(*)::bigint FROM {table}" for table in TARGET_TABLES
    )
    return {
        "flyway": (
            "SELECT 'flyway|' || COALESCE((SELECT version FROM flyway_schema_history "
            "WHERE success = TRUE ORDER BY installed_rank DESC LIMIT 1), '');"
        ),
        "counts": f"SELECT table_name || '|' || row_count::text FROM ({counts_union}) AS t(table_name, row_count);",
        "extensions": (
            "SELECT extname FROM pg_extension "
            "WHERE extname IN ('vector', 'pg_trgm') ORDER BY extname;"
        ),
        "hnsw_index": (
            "SELECT indexname FROM pg_indexes "
            f"WHERE schemaname = 'public' AND indexname = '{REQUIRED_HNSW_INDEX}';"
        ),
        "top1_vector": (
            "BEGIN;\n"
            "SET LOCAL hnsw.iterative_scan = relaxed_order;\n"
            "SELECT chunk_id::text || '|' || to_char((embedding_1024 <=> '"
            + qvec
            + "'::vector(1024))::double precision, 'FM0.0000000000')\n"
            "FROM retrieval_index_entry\n"
            f"WHERE profile_id = '{TEST_PROFILE_ID}'\n"
            "  AND effective_status = 'ACTIVE'\n"
            "  AND embedding_1024 IS NOT NULL\n"
            "ORDER BY embedding_1024 <=> '" + qvec + "'::vector(1024) ASC\n"
            "LIMIT 1;\n"
            "COMMIT;"
        ),
        "quotas": (
            "SELECT scope_type || '|' || scope_key || '|' || used_count::text "
            "FROM rule_agent_daily_quota ORDER BY scope_type, scope_key;"
        ),
    }


@dataclass(frozen=True)
class DatabaseSnapshot:
    latest_flyway_version: str
    table_counts: dict[str, int]
    extensions: tuple[str, ...]
    hnsw_index_present: bool
    top1_chunk_id: str
    top1_distance: float
    quotas: dict[str, int]

    def to_summary_dict(self) -> dict[str, Any]:
        return {
            "latestFlywayVersion": self.latest_flyway_version,
            "tableCounts": self.table_counts,
            "extensions": list(self.extensions),
            "hnswIndexPresent": self.hnsw_index_present,
            "top1ChunkId": self.top1_chunk_id,
            "top1Distance": self.top1_distance,
            "quotas": self.quotas,
        }


def parse_snapshot_outputs(raw: Mapping[str, str]) -> DatabaseSnapshot:
    latest_flyway = ""
    for line in raw.get("flyway", "").splitlines():
        line = line.strip()
        if line.startswith("flyway|"):
            latest_flyway = line.split("|", 1)[1].strip()
            break

    table_counts: dict[str, int] = {}
    for line in raw.get("counts", "").splitlines():
        line = line.strip()
        if "|" in line:
            name, count_str = line.split("|", 1)
            table_counts[name] = int(count_str)

    extensions = tuple(
        sorted(line.strip() for line in raw.get("extensions", "").splitlines() if line.strip())
    )
    hnsw_present = any(line.strip() == REQUIRED_HNSW_INDEX for line in raw.get("hnsw_index", "").splitlines())

    top1_chunk_id = ""
    top1_distance = -1.0
    for line in raw.get("top1_vector", "").splitlines():
        line = line.strip()
        if "|" in line:
            chunk_str, dist_str = line.split("|", 1)
            top1_chunk_id = chunk_str.strip()
            top1_distance = float(dist_str.strip())
            break
    if not top1_chunk_id:
        raise RuntimeError("pgvector Top-1 近邻查询未返回任何结果")

    quotas: dict[str, int] = {}
    for line in raw.get("quotas", "").splitlines():
        line = line.strip()
        parts = line.split("|")
        if len(parts) == 3:
            quotas[f"{parts[0]}:{parts[1]}"] = int(parts[2])

    return DatabaseSnapshot(
        latest_flyway_version=latest_flyway,
        table_counts=table_counts,
        extensions=extensions,
        hnsw_index_present=hnsw_present,
        top1_chunk_id=top1_chunk_id,
        top1_distance=top1_distance,
        quotas=quotas,
    )


class DockerMavenBackend:
    """实际执行 Docker 容器管理、Maven Flyway 迁移与 pg_dump/pg_restore 的后端实现。"""

    def __init__(self, runner: Callable[..., subprocess.CompletedProcess[Any]] = subprocess.run) -> None:
        self._runner = runner

    def _run_checked(
        self,
        cmd: Sequence[str],
        *,
        cwd: Path | None = None,
        env: Mapping[str, str] | None = None,
        input_data: str | bytes | None = None,
        text: bool = True,
        timeout: int = 120,
        secrets_to_hide: Sequence[str] = (),
    ) -> subprocess.CompletedProcess[Any]:
        completed = self._runner(
            list(cmd),
            cwd=str(cwd) if cwd else None,
            env=dict(env) if env is not None else _scrubbed_environment(),
            input=input_data,
            text=text,
            capture_output=True,
            timeout=timeout,
            check=False,
        )
        if completed.returncode != 0:
            raw_err = completed.stderr if text else (completed.stderr or b"").decode("utf-8", errors="replace")
            raw_out = completed.stdout if text else (completed.stdout or b"").decode("utf-8", errors="replace")
            detail = _redact_secrets((raw_err or raw_out).strip(), secrets_to_hide)
            raise RuntimeError(f"命令失败 ({cmd[0]} exit={completed.returncode}): {detail[:400]}")
        return completed

    @staticmethod
    def resolve_maven_command(repo_root: Path) -> list[str]:
        if os.name == "nt":
            mvnw_cmd = repo_root / "mvnw.cmd"
            if mvnw_cmd.is_file():
                return [str(mvnw_cmd)]
        else:
            mvnw = repo_root / "mvnw"
            if mvnw.is_file() and os.access(mvnw, os.X_OK):
                return [str(mvnw)]
        mvn_bin = shutil.which("mvn")
        if mvn_bin:
            return [mvn_bin]
        raise RuntimeError("未找到 mvn 或 mvnw 可执行文件")

    def start_container(
        self,
        image: str,
        container_name: str,
        db_name: str,
        db_user: str,
        password: str,
        timeout_seconds: int,
    ) -> int:
        env = _scrubbed_environment({"POSTGRES_PASSWORD": password})
        # POSTGRES_PASSWORD 只通过环境变量名传递，禁止把口令放进命令行参数。
        cmd = [
            "docker",
            "run",
            "-d",
            "--pull",
            "never",
            "--name",
            container_name,
            "-p",
            "127.0.0.1::5432",
            "--tmpfs",
            "/var/lib/postgresql/data",
            "--env",
            f"POSTGRES_USER={db_user}",
            "--env",
            f"POSTGRES_DB={db_name}",
            "--env",
            "POSTGRES_PASSWORD",
            image,
        ]
        self._run_checked(cmd, env=env, timeout=max(timeout_seconds, 60), secrets_to_hide=[password])
        port_res = self._run_checked(
            ["docker", "port", container_name, "5432/tcp"],
            timeout=20,
            secrets_to_hide=[password],
        )
        matched_port: int | None = None
        for line in (port_res.stdout or "").splitlines():
            m = HOST_PORT_PATTERN.match(line.strip())
            if m:
                matched_port = _validate_port(int(m.group(1)))
                break
        if matched_port is None:
            raise RuntimeError(f"无法解析容器 {container_name} 的 127.0.0.1 映射端口: {port_res.stdout!r}")
        return matched_port

    def wait_ready(
        self, container_name: str, db_user: str, db_name: str, timeout_seconds: int, password: str = ""
    ) -> None:
        # Docker postgres 镜像 initdb 阶段会短暂仅监听 Unix socket，pg_isready(socket) 可能在重启前提前返回 0；
        # 必须等到 127.0.0.1 TCP 上可执行 SELECT 1，才能保证永久实例已启动完成。
        deadline = time.monotonic() + timeout_seconds
        env = _scrubbed_environment({"PGPASSWORD": password}) if password else _scrubbed_environment()
        while time.monotonic() < deadline:
            ready = self._runner(
                ["docker", "exec", container_name, "pg_isready", "-h", "127.0.0.1", "-U", db_user, "-d", db_name],
                env=_scrubbed_environment(),
                text=True,
                capture_output=True,
                timeout=15,
                check=False,
            )
            if ready.returncode == 0:
                if not password:
                    return
                probe = self._runner(
                    [
                        "docker",
                        "exec",
                        "-e",
                        "PGPASSWORD",
                        container_name,
                        "psql",
                        "-h",
                        "127.0.0.1",
                        "-X",
                        "-A",
                        "-t",
                        "-U",
                        db_user,
                        "-d",
                        db_name,
                        "-c",
                        "SELECT 1;",
                    ],
                    env=env,
                    text=True,
                    capture_output=True,
                    timeout=15,
                    check=False,
                )
                if probe.returncode == 0 and probe.stdout.strip() == "1":
                    return
            time.sleep(0.3)
        raise RuntimeError(f"容器 {container_name} 在 {timeout_seconds}s 内未通过 pg_isready/TCP SELECT 1")

    def run_flyway_migration(
        self,
        repo_root: Path,
        host_port: int,
        db_name: str,
        password: str,
        skip_compile: bool,
        timeout_seconds: int = 300,
    ) -> None:
        _validate_port(host_port)
        maven_cmd = self.resolve_maven_command(repo_root)
        url = f"jdbc:postgresql://127.0.0.1:{host_port}/{db_name}"
        args = [*maven_cmd, "-B", "-pl", "knowledge"]
        if not skip_compile:
            args.extend(["-am", "test-compile"])
        args.extend(
            [
                "surefire:test",
                "-Dtest=com.zhku.knowledge.KnowledgeSchemaTest",
                "-Dgroups=tempdb",
                "-DexcludedGroups=online | external-asset | manual-host | windows-only",
                "-Dsurefire.failIfNoSpecifiedTests=false",
                "-DfailIfNoTests=false",
                f"-Dzhku.db.url={url}",
            ]
        )
        env = _scrubbed_environment({"ZHKU_DB_URL": url, "ZHKU_DB_PASSWORD": password})
        self._run_checked(args, cwd=repo_root, env=env, timeout=timeout_seconds, secrets_to_hide=[password])

    def exec_psql(
        self, container_name: str, db_user: str, db_name: str, password: str, sql_text: str
    ) -> str:
        env = _scrubbed_environment({"PGPASSWORD": password})
        cmd = [
            "docker",
            "exec",
            "-i",
            "-e",
            "PGPASSWORD",
            container_name,
            "psql",
            "-h",
            "127.0.0.1",
            "-X",
            "-q",
            "-A",
            "-t",
            "-v",
            "ON_ERROR_STOP=1",
            "-U",
            db_user,
            "-d",
            db_name,
        ]
        res = self._run_checked(
            cmd,
            env=env,
            input_data=sql_text,
            text=True,
            timeout=60,
            secrets_to_hide=[password],
        )
        return res.stdout

    def pg_dump(self, container_name: str, db_user: str, db_name: str, password: str) -> bytes:
        env = _scrubbed_environment({"PGPASSWORD": password})
        cmd = [
            "docker",
            "exec",
            "-e",
            "PGPASSWORD",
            container_name,
            "pg_dump",
            "-h",
            "127.0.0.1",
            "-U",
            db_user,
            "-d",
            db_name,
            "-Fc",
            "--no-owner",
            "--no-privileges",
        ]
        res = self._run_checked(
            cmd,
            env=env,
            text=False,
            timeout=120,
            secrets_to_hide=[password],
        )
        return bytes(res.stdout or b"")

    def pg_restore(
        self, container_name: str, db_user: str, db_name: str, password: str, dump_bytes: bytes
    ) -> None:
        env = _scrubbed_environment({"PGPASSWORD": password})
        cmd = [
            "docker",
            "exec",
            "-i",
            "-e",
            "PGPASSWORD",
            container_name,
            "pg_restore",
            "-h",
            "127.0.0.1",
            "-U",
            db_user,
            "-d",
            db_name,
            "--no-owner",
            "--no-privileges",
            "--exit-on-error",
        ]
        self._run_checked(
            cmd,
            env=env,
            input_data=dump_bytes,
            text=False,
            timeout=120,
            secrets_to_hide=[password],
        )

    def remove_container(self, container_name: str) -> None:
        res = self._runner(
            ["docker", "rm", "-f", container_name],
            env=_scrubbed_environment(),
            text=True,
            capture_output=True,
            timeout=40,
            check=False,
        )
        if res.returncode != 0:
            err = (res.stderr or res.stdout or "").strip()
            if "No such container" not in err:
                raise RuntimeError(f"清理容器 {container_name} 失败: {err[:300]}")

    def container_exists(self, container_name: str) -> bool:
        res = self._runner(
            ["docker", "ps", "-a", "--filter", f"name=^{container_name}$", "--format", "{{.Names}}"],
            env=_scrubbed_environment(),
            text=True,
            capture_output=True,
            timeout=20,
            check=False,
        )
        if res.returncode != 0:
            return True
        return container_name in {line.strip() for line in (res.stdout or "").splitlines() if line.strip()}


def _collect_snapshot(
    backend: Any,
    container_name: str,
    password: str,
) -> DatabaseSnapshot:
    queries = build_snapshot_queries()
    raw_outputs = {
        key: backend.exec_psql(container_name, DB_USER, DB_NAME, password, sql_text)
        for key, sql_text in queries.items()
    }
    return parse_snapshot_outputs(raw_outputs)


def verify_backup_restore_drill(
    *,
    repo_root: Path,
    image: str = DEFAULT_IMAGE,
    ready_timeout_seconds: int = DEFAULT_READY_TIMEOUT_SECONDS,
    skip_compile: bool = False,
    dry_run: bool = False,
    backend: Any | None = None,
) -> dict[str, Any]:
    validated_image = _validate_image(image)
    active_backend = backend or DockerMavenBackend()
    suffix = secrets.token_hex(4)
    src_container = f"zhkuagent-backup-src-{suffix}"
    dst_container = f"zhkuagent-backup-dst-{suffix}"

    if dry_run:
        return {
            "mode": "dry-run",
            "passed": True,
            "image": validated_image,
            "database": DB_NAME,
            "forbiddenPort": FORBIDDEN_PORT,
            "expectedFlywayVersion": EXPECTED_FLYWAY_VERSION,
            "sourceContainer": src_container,
            "targetContainer": dst_container,
            "targetTables": list(TARGET_TABLES),
            "requiredExtensions": list(REQUIRED_EXTENSIONS),
            "requiredHnswIndex": REQUIRED_HNSW_INDEX,
            "skipCompile": skip_compile,
        }

    src_password = secrets.token_hex(24)
    dst_password = secrets.token_hex(24)
    created_containers: list[str] = []
    cleanup_errors: list[str] = []
    backup_bytes_len = 0
    src_port: int | None = None
    dst_port: int | None = None
    source_snapshot: DatabaseSnapshot | None = None
    target_snapshot: DatabaseSnapshot | None = None

    with _guarded_signals():
        try:
            src_port = _validate_port(
                active_backend.start_container(
                    validated_image,
                    src_container,
                    DB_NAME,
                    DB_USER,
                    src_password,
                    ready_timeout_seconds,
                )
            )
            created_containers.append(src_container)
            active_backend.wait_ready(src_container, DB_USER, DB_NAME, ready_timeout_seconds, src_password)

            active_backend.run_flyway_migration(
                repo_root,
                src_port,
                DB_NAME,
                src_password,
                skip_compile,
            )

            active_backend.exec_psql(src_container, DB_USER, DB_NAME, src_password, build_seed_sql())
            source_snapshot = _collect_snapshot(active_backend, src_container, src_password)

            with tempfile.TemporaryDirectory(prefix="zhku-pgbackup-") as tmp_dir:
                dump_path = Path(tmp_dir) / "backup.dump"
                dump_bytes = active_backend.pg_dump(src_container, DB_USER, DB_NAME, src_password)
                backup_bytes_len = len(dump_bytes)
                if backup_bytes_len <= 0:
                    raise RuntimeError("pg_dump 生成的备份体积为空")
                dump_path.write_bytes(dump_bytes)

                dst_port = _validate_port(
                    active_backend.start_container(
                        validated_image,
                        dst_container,
                        DB_NAME,
                        DB_USER,
                        dst_password,
                        ready_timeout_seconds,
                    )
                )
                created_containers.append(dst_container)
                active_backend.wait_ready(dst_container, DB_USER, DB_NAME, ready_timeout_seconds, dst_password)
                active_backend.pg_restore(dst_container, DB_USER, DB_NAME, dst_password, dump_path.read_bytes())

            target_snapshot = _collect_snapshot(active_backend, dst_container, dst_password)
        finally:
            for name in reversed(created_containers):
                try:
                    active_backend.remove_container(name)
                except Exception as exc:  # noqa: BLE001
                    cleanup_errors.append(_redact_secrets(str(exc), (src_password, dst_password)))

    still_present = [name for name in created_containers if active_backend.container_exists(name)]
    cleanup_confirmed = (not cleanup_errors) and (not still_present)
    if not cleanup_confirmed:
        raise RuntimeError(
            f"演练容器未彻底清理: errors={cleanup_errors!r}, remaining={still_present!r}"
        )

    assert source_snapshot is not None and target_snapshot is not None
    flyway_match = (
        source_snapshot.latest_flyway_version == EXPECTED_FLYWAY_VERSION
        and target_snapshot.latest_flyway_version == EXPECTED_FLYWAY_VERSION
    )
    table_counts_match = (
        set(source_snapshot.table_counts.keys()) == set(TARGET_TABLES)
        and source_snapshot.table_counts == target_snapshot.table_counts
        and all(count > 0 for count in target_snapshot.table_counts.values())
    )
    extensions_match = (
        all(ext in target_snapshot.extensions for ext in REQUIRED_EXTENSIONS)
        and source_snapshot.extensions == target_snapshot.extensions
    )
    hnsw_match = source_snapshot.hnsw_index_present and target_snapshot.hnsw_index_present
    distance_delta = abs(source_snapshot.top1_distance - target_snapshot.top1_distance)
    top1_match = (
        source_snapshot.top1_chunk_id == CHILD_CHUNK_A_ID
        and target_snapshot.top1_chunk_id == source_snapshot.top1_chunk_id
        and distance_delta <= 1e-6
    )
    quotas_match = (
        source_snapshot.quotas == {"ACTOR_DAILY_TASK:" + RATE_ACTOR_ID: 7, "GLOBAL_PROVIDER_CALL:GLOBAL": 42}
        and target_snapshot.quotas == source_snapshot.quotas
    )

    mismatches: list[str] = []
    if not flyway_match:
        mismatches.append(
            f"Flyway version mismatch: src={source_snapshot.latest_flyway_version!r}, dst={target_snapshot.latest_flyway_version!r}"
        )
    if not table_counts_match:
        mismatches.append(
            f"Table row counts mismatch: src={source_snapshot.table_counts!r}, dst={target_snapshot.table_counts!r}"
        )
    if not extensions_match:
        mismatches.append(
            f"Extensions mismatch: src={source_snapshot.extensions!r}, dst={target_snapshot.extensions!r}"
        )
    if not hnsw_match:
        mismatches.append(
            f"HNSW index mismatch: src={source_snapshot.hnsw_index_present}, dst={target_snapshot.hnsw_index_present}"
        )
    if not top1_match:
        mismatches.append(
            f"pgvector Top-1 mismatch: src=({source_snapshot.top1_chunk_id},{source_snapshot.top1_distance}), "
            f"dst=({target_snapshot.top1_chunk_id},{target_snapshot.top1_distance})"
        )
    if not quotas_match:
        mismatches.append(f"Quotas mismatch: src={source_snapshot.quotas!r}, dst={target_snapshot.quotas!r}")

    if mismatches:
        raise RuntimeError("备份恢复一致性校验失败: " + "; ".join(mismatches))

    return {
        "mode": "live-drill",
        "passed": True,
        "executedAtUtc": datetime.now(timezone.utc).isoformat(),
        "image": validated_image,
        "database": DB_NAME,
        "sourcePort": src_port,
        "targetPort": dst_port,
        "latestFlywayVersion": target_snapshot.latest_flyway_version,
        "backupBytes": backup_bytes_len,
        "rowCountsMatch": table_counts_match,
        "extensionsMatch": extensions_match,
        "hnswIndexMatch": hnsw_match,
        "top1Match": top1_match,
        "top1DistanceDelta": distance_delta,
        "quotasMatch": quotas_match,
        "cleanupConfirmed": cleanup_confirmed,
        "source": source_snapshot.to_summary_dict(),
        "target": target_snapshot.to_summary_dict(),
    }


def _parse_args(argv: Sequence[str] | None = None) -> argparse.Namespace:
    parser = _SanitizedArgumentParser(
        description="离线验证 PG16 + pgvector + Flyway V1-V34 备份恢复一致性。"
    )
    parser.add_argument(
        "--repo-root",
        type=Path,
        default=Path(__file__).resolve().parents[2],
        help="仓库根目录（默认自动定位到 ZhkuAgent 根目录）。",
    )
    parser.add_argument("--image", default=DEFAULT_IMAGE, help=f"PG16 镜像（默认 {DEFAULT_IMAGE}）。")
    parser.add_argument(
        "--ready-timeout-seconds",
        type=int,
        default=DEFAULT_READY_TIMEOUT_SECONDS,
        help="等待 pg_isready 的秒数（默认 90）。",
    )
    parser.add_argument("--skip-compile", action="store_true", help="跳过 Maven test-compile，直接执行 surefire:test。")
    parser.add_argument("--dry-run", action="store_true", help="只输出演练计划，不启动容器或执行 Maven。")
    parser.add_argument("--summary", type=Path, default=None, help="将结构化 JSON 摘要写入指定路径。")
    return parser.parse_args(list(argv) if argv is not None else None)


def main(argv: Sequence[str] | None = None) -> int:
    args = _parse_args(argv)
    if args.ready_timeout_seconds < 1 or args.ready_timeout_seconds > 600:
        raise ValueError("ready-timeout-seconds 必须在 1..600 之间")
    summary = verify_backup_restore_drill(
        repo_root=args.repo_root.resolve(),
        image=args.image,
        ready_timeout_seconds=args.ready_timeout_seconds,
        skip_compile=args.skip_compile,
        dry_run=args.dry_run,
    )
    rendered = json.dumps(summary, ensure_ascii=False, indent=2)
    if args.summary is not None:
        args.summary.parent.mkdir(parents=True, exist_ok=True)
        args.summary.write_text(rendered + "\n", encoding="utf-8")
    print(rendered)
    return 0


if __name__ == "__main__":
    sys.exit(main())
