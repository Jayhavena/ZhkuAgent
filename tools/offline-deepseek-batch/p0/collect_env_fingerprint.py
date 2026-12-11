#!/usr/bin/env python3
"""ADR-030 P0-2 / S02 环境指纹与运行 Manifest 采集工具。

采集全部 11 项 S02 必需字段（Git 分支/提交/脏改动 hash、JAR SHA-256、DB Schema/Flyway 版本、
chunk 导出文件 hash、Prompt/Rubric hash、模型/供应商/参数、OS/JDK/Python 版本、随机 seed、
UTC 运行日期），并原子写入 env-fingerprint.json 与 manifest.json。
"""

from __future__ import annotations

import argparse
from datetime import datetime, timezone
import hashlib
import json
import os
from pathlib import Path
import platform
import re
import shlex
import subprocess
import sys
import tempfile
from typing import Any

REPO_ROOT_DEFAULT = Path(__file__).resolve().parents[3]
P0_DIR_DEFAULT = Path(__file__).resolve().parent
BATCH_DIR_DEFAULT = P0_DIR_DEFAULT.parent
MIGRATION_VERSION_RE = re.compile(r"^V(\d+)__.+\.sql$")


def sha256_bytes(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def sha256_file(path: Path) -> str:
    h = hashlib.sha256()
    with path.open("rb") as handle:
        while chunk := handle.read(65536):
            h.update(chunk)
    return h.hexdigest()


def atomic_write_json(path: Path, payload: dict[str, Any]) -> str:
    text = json.dumps(payload, ensure_ascii=False, indent=2) + "\n"
    raw = text.encode("utf-8")
    path.parent.mkdir(parents=True, exist_ok=True)
    fd, temp_name = tempfile.mkstemp(dir=path.parent, prefix=f".{path.name}.")
    try:
        with os.fdopen(fd, "wb") as handle:
            handle.write(raw)
            handle.flush()
            os.fsync(handle.fileno())
        os.replace(temp_name, path)
        dir_fd = os.open(path.parent, os.O_RDONLY | os.O_DIRECTORY)
        try:
            os.fsync(dir_fd)
        finally:
            os.close(dir_fd)
    finally:
        Path(temp_name).unlink(missing_ok=True)
    return sha256_bytes(raw)


def run_git(repo_root: Path, *args: str) -> bytes:
    proc = subprocess.run(
        ["git", "-C", str(repo_root), "-c", "core.quotePath=false", *args],
        check=True,
        stdout=subprocess.PIPE,
        stderr=subprocess.PIPE,
    )
    return proc.stdout


def collect_git_state(repo_root: Path) -> tuple[str, str, dict[str, Any]]:
    branch = run_git(repo_root, "rev-parse", "--abbrev-ref", "HEAD").decode("utf-8").strip()
    commit = run_git(repo_root, "rev-parse", "HEAD").decode("utf-8").strip()
    porcelain = run_git(repo_root, "status", "--porcelain").decode("utf-8", errors="replace").strip()
    if not porcelain:
        return branch, commit, {"isDirty": False, "dirtyDiffHash": "CLEAN"}

    diff_bytes = run_git(repo_root, "diff", "HEAD")
    untracked_out = run_git(repo_root, "ls-files", "--others", "--exclude-standard").decode("utf-8", errors="replace")
    h = hashlib.sha256()
    h.update(diff_bytes)
    h.update(b"\n--UNTRACKED--\n")
    for rel in sorted(line.strip() for line in untracked_out.splitlines() if line.strip()):
        candidate = repo_root / rel
        if candidate.is_file():
            h.update(f"{rel}:{sha256_file(candidate)}\n".encode("utf-8"))
        else:
            h.update(f"{rel}:NON_FILE\n".encode("utf-8"))
    return branch, commit, {
        "isDirty": True,
        "dirtyDiffHash": h.hexdigest(),
    }


NON_PLAIN_CLASSIFIER_SUFFIXES = (
    "-admin.jar",
    "-index.jar",
    "-preview.jar",
    "-persistent.jar",
    "-controlled.jar",
)


def _default_jar_sort_key(path: Path) -> tuple[int, str]:
    # knowledge/pom.xml 会打包出多个 Spring Boot classifier JAR，按字母序会先命中 *-admin.jar，
    # 而受控试点默认主宿主为 *-persistent.jar（其次 *-controlled.jar、普通 knowledge-*.jar）。
    name = path.name
    if name.endswith("-persistent.jar"):
        tier = 0
    elif name.endswith("-controlled.jar"):
        tier = 1
    elif name.startswith("knowledge-") and not name.endswith(NON_PLAIN_CLASSIFIER_SUFFIXES):
        tier = 2
    else:
        tier = 3
    return (tier, name)


def collect_jar_fingerprint(repo_root: Path, jar_path: Path | None) -> tuple[str, str | None]:
    if jar_path is not None:
        resolved = jar_path if jar_path.is_absolute() else (repo_root / jar_path)
        if resolved.is_file():
            try:
                display = str(resolved.relative_to(repo_root))
            except ValueError:
                display = str(resolved)
            return sha256_file(resolved), display
        return "NOT_BUILT", None

    target_dir = repo_root / "knowledge" / "target"
    if target_dir.is_dir():
        candidates = sorted(
            (
                p for p in target_dir.glob("*.jar")
                if not p.name.endswith(("-sources.jar", "-javadoc.jar", "-tests.jar", ".original"))
            ),
            key=_default_jar_sort_key,
        )
        if candidates:
            chosen = candidates[0]
            return sha256_file(chosen), str(chosen.relative_to(repo_root))
    return "NOT_BUILT", None


def collect_db_schema_version(repo_root: Path) -> dict[str, Any]:
    migration_dir = repo_root / "knowledge" / "src" / "main" / "resources" / "db" / "migration"
    migrations: list[tuple[int, str, Path]] = []
    if migration_dir.is_dir():
        for path in migration_dir.iterdir():
            if path.is_file():
                m = MIGRATION_VERSION_RE.match(path.name)
                if m:
                    migrations.append((int(m.group(1)), path.name, path))
    migrations.sort(key=lambda item: (item[0], item[1]))
    if not migrations:
        return {
            "latestVersion": "MISSING",
            "migrationCount": 0,
            "migrationsBundleSha256": "MISSING",
        }
    bundle = hashlib.sha256()
    for _, name, path in migrations:
        bundle.update(f"{name}:{sha256_file(path)}\n".encode("utf-8"))
    return {
        "latestVersion": f"V{migrations[-1][0]}",
        "latestMigrationFile": migrations[-1][1],
        "migrationCount": len(migrations),
        "migrationsBundleSha256": bundle.hexdigest(),
    }


def collect_chunks_fingerprint(repo_root: Path, chunks_path: Path | None) -> dict[str, Any]:
    if chunks_path is not None:
        resolved = chunks_path if chunks_path.is_absolute() else (repo_root / chunks_path)
        if resolved.is_file():
            raw = resolved.read_bytes()
            lines = [ln for ln in raw.decode("utf-8", errors="replace").splitlines() if ln.strip()]
            try:
                display = str(resolved.relative_to(repo_root))
            except ValueError:
                display = str(resolved)
            return {
                "chunksExportHash": sha256_bytes(raw),
                "chunksExportPath": display,
                "byteSize": len(raw),
                "lineCount": len(lines),
            }
    return {
        "chunksExportHash": "MISSING",
        "chunksExportPath": None,
        "byteSize": 0,
        "lineCount": 0,
    }


# 纳入 S02 环境指纹与 manifest 输入摘要的 P0 冻结资产，确保 R2 报告集任何变动都会改变指纹。
TRACKED_P0_FILES = (
    "scope-lock.json",
    "p0_5_rubric_v1.md",
    "p0_5_synthetic_negatives.jsonl",
    "p0_6_r2_report_set_frozen.jsonl",
)


def collect_prompt_and_rubric_hashes(repo_root: Path, p0_dir: Path, batch_dir: Path) -> dict[str, Any]:
    tracked: list[Path] = []
    for name in TRACKED_P0_FILES:
        p = p0_dir / name
        if p.is_file():
            tracked.append(p)
    prompts_dir = batch_dir / "prompts"
    if prompts_dir.is_dir():
        tracked.extend(sorted(prompts_dir.rglob("*.txt")))

    files: dict[str, str] = {}
    bundle = hashlib.sha256()
    for path in tracked:
        try:
            rel = str(path.relative_to(repo_root))
        except ValueError:
            rel = str(path)
        digest = sha256_file(path)
        files[rel] = digest
        bundle.update(f"{rel}:{digest}\n".encode("utf-8"))

    return {
        "fileCount": len(files),
        "bundleSha256": bundle.hexdigest(),
        "files": files,
    }


def collect_jdk_version() -> str:
    try:
        proc = subprocess.run(
            ["java", "-version"],
            check=False,
            stdout=subprocess.PIPE,
            stderr=subprocess.PIPE,
            text=True,
        )
        combined = (proc.stderr or "") + "\n" + (proc.stdout or "")
        for line in combined.splitlines():
            if line.strip():
                return line.strip()
        return "UNAVAILABLE"
    except OSError:
        return "UNAVAILABLE"


def resolve_seed(seed_arg: int | None, p0_dir: Path) -> int:
    if seed_arg is not None:
        return seed_arg
    scope_lock_path = p0_dir / "scope-lock.json"
    if scope_lock_path.is_file():
        data = json.loads(scope_lock_path.read_text(encoding="utf-8"))
        if isinstance(data.get("seed"), int):
            return data["seed"]
    return 20261209


def resolve_owner_and_reviewer(p0_dir: Path) -> tuple[str, str]:
    scope_lock_path = p0_dir / "scope-lock.json"
    if scope_lock_path.is_file():
        data = json.loads(scope_lock_path.read_text(encoding="utf-8"))
        return (
            str(data.get("owner") or "Jayhavena"),
            str(data.get("reviewerMode") or "SELF_REVIEWED_SINGLE_REVIEWER"),
        )
    return "Jayhavena", "SELF_REVIEWED_SINGLE_REVIEWER"


def build_env_and_manifest(
    *,
    output_dir: Path,
    repo_root: Path = REPO_ROOT_DEFAULT,
    p0_dir: Path = P0_DIR_DEFAULT,
    batch_dir: Path = BATCH_DIR_DEFAULT,
    jar_path: Path | None = None,
    chunks_path: Path | None = None,
    provider: str = "OFFLINE_NO_MODEL",
    model: str = "OFFLINE_NO_MODEL",
    params: dict[str, Any] | None = None,
    seed: int | None = None,
    run_id: str | None = None,
    strict: bool = False,
    command_line: str | None = None,
) -> tuple[dict[str, Any], dict[str, Any], int]:
    now_utc = datetime.now(timezone.utc)
    resolved_run_id = run_id or f"{now_utc.strftime('%Y%m%d')}-S02-01"
    resolved_seed = resolve_seed(seed, p0_dir)
    owner, review_status = resolve_owner_and_reviewer(p0_dir)

    git_branch, git_commit, dirty_info = collect_git_state(repo_root)
    jar_sha256, resolved_jar_path = collect_jar_fingerprint(repo_root, jar_path)
    db_schema = collect_db_schema_version(repo_root)
    chunks_info = collect_chunks_fingerprint(repo_root, chunks_path)
    prompt_hashes = collect_prompt_and_rubric_hashes(repo_root, p0_dir, batch_dir)

    missing_strict: list[str] = []
    if jar_sha256 == "NOT_BUILT":
        missing_strict.append("JAR_NOT_BUILT")
    if chunks_info["chunksExportHash"] == "MISSING":
        missing_strict.append("CHUNKS_EXPORT_MISSING")
    if db_schema["latestVersion"] == "MISSING":
        missing_strict.append("DB_SCHEMA_MISSING")

    # 11 项 ADR-030 S02 必需字段全部显式具名入账。
    fingerprint: dict[str, Any] = {
        "schemaVersion": "p0-env-fingerprint-v1",
        "adrRef": "ADR-030",
        "runId": resolved_run_id,
        "gitBranch": git_branch,
        "gitCommit": git_commit,
        "dirtyDiffHash": dirty_info["dirtyDiffHash"],
        "isDirty": dirty_info["isDirty"],
        "jarSha256": jar_sha256,
        "jarPath": resolved_jar_path,
        "dbSchemaVersion": db_schema,
        "chunksExportHash": chunks_info["chunksExportHash"],
        "chunksExportPath": chunks_info["chunksExportPath"],
        "chunksExportByteSize": chunks_info["byteSize"],
        "chunksExportLineCount": chunks_info["lineCount"],
        "promptAndRubricHashes": prompt_hashes,
        "modelProviderConfig": {
            "provider": provider,
            "model": model,
            "params": params if params is not None else {},
        },
        "runtimeVersions": {
            "os": f"{platform.system()} {platform.release()} ({platform.machine()})",
            "python": platform.python_version(),
            "jdk": collect_jdk_version(),
        },
        "seed": resolved_seed,
        "runDateUtc": now_utc.strftime("%Y-%m-%dT%H:%M:%SZ"),
        "strictReady": len(missing_strict) == 0,
        "missingStrictRequirements": missing_strict,
    }

    output_dir = Path(output_dir)
    fp_path = output_dir / "env-fingerprint.json"
    fp_sha256 = atomic_write_json(fp_path, fingerprint)

    inputs_hashes: dict[str, str | None] = {}
    for input_name in TRACKED_P0_FILES:
        p = p0_dir / input_name
        if p.is_file():
            inputs_hashes[f"p0/{input_name}"] = sha256_file(p)
    if chunks_info["chunksExportHash"] != "MISSING":
        inputs_hashes[str(chunks_info["chunksExportPath"])] = chunks_info["chunksExportHash"]
    else:
        inputs_hashes["chunks_2025.jsonl"] = "MISSING"

    manifest: dict[str, Any] = {
        "schemaVersion": "adr030-manifest-v1",
        "runId": resolved_run_id,
        "stage": "S02",
        "gitBranch": git_branch,
        "gitCommit": git_commit,
        "dirtyDiffHash": dirty_info["dirtyDiffHash"],
        "envFingerprintSha256": fp_sha256,
        "inputs": inputs_hashes,
        "outputs": {
            "env-fingerprint.json": {
                "path": str(fp_path),
                "sha256": fp_sha256,
            }
        },
        "caseCounts": {
            "total": 0,
            "D_all": 0,
            "D_judged": 0,
            "UNJUDGEABLE": 0,
        },
        "command": command_line or " ".join(shlex.quote(arg) for arg in sys.argv),
        "authorizationRecord": "OFFLINE_LOCAL_S02_FINGERPRINT_COLLECTION",
        "review_status": review_status,
        "owner": owner,
        "recordedAtUtc": fingerprint["runDateUtc"],
        "strictMode": strict,
        "status": "READY" if not missing_strict else "INCOMPLETE_MISSING_ARTIFACTS",
        "missingStrictRequirements": missing_strict,
    }

    manifest_path = output_dir / "manifest.json"
    atomic_write_json(manifest_path, manifest)

    exit_code = 2 if (strict and missing_strict) else 0
    return fingerprint, manifest, exit_code


def main(argv: list[str] | None = None) -> int:
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--output-dir", type=Path, required=True, help="输出 env-fingerprint.json 与 manifest.json 的目录")
    parser.add_argument("--repo-root", type=Path, default=REPO_ROOT_DEFAULT)
    parser.add_argument("--p0-dir", type=Path, default=P0_DIR_DEFAULT)
    parser.add_argument("--jar", type=Path, default=None, help="已构建的 knowledge JAR 路径；缺省自动扫描 knowledge/target/*.jar")
    parser.add_argument("--chunks", type=Path, default=None, help="本地 2025 切片导出 JSONL（如 chunks_2025.jsonl）")
    parser.add_argument("--provider", default="OFFLINE_NO_MODEL")
    parser.add_argument("--model", default="OFFLINE_NO_MODEL")
    parser.add_argument("--params-json", default="{}")
    parser.add_argument("--seed", type=int, default=None)
    parser.add_argument("--run-id", default=None)
    parser.add_argument("--strict", action="store_true", help="缺少已构建 JAR 或 chunks 导出时返回非零退出码")
    args = parser.parse_args(argv)

    try:
        parsed_params = json.loads(args.params_json)
        if not isinstance(parsed_params, dict):
            raise ValueError("--params-json 必须是 JSON 对象")
    except (json.JSONDecodeError, ValueError) as exc:
        print(f"参数错误: {exc}", file=sys.stderr)
        return 1

    fingerprint, _, exit_code = build_env_and_manifest(
        output_dir=args.output_dir,
        repo_root=args.repo_root,
        p0_dir=args.p0_dir,
        jar_path=args.jar,
        chunks_path=args.chunks,
        provider=args.provider,
        model=args.model,
        params=parsed_params,
        seed=args.seed,
        run_id=args.run_id,
        strict=args.strict,
    )

    if exit_code != 0:
        print(
            f"[STRICT_FAIL] 缺少严格环境指纹前置产物: {', '.join(fingerprint['missingStrictRequirements'])}",
            file=sys.stderr,
        )
    else:
        print(
            f"S02 环境指纹采集完成: branch={fingerprint['gitBranch']} commit={fingerprint['gitCommit'][:8]} "
            f"jar={fingerprint['jarSha256']} chunks={fingerprint['chunksExportHash']} "
            f"db={fingerprint['dbSchemaVersion']['latestVersion']}"
        )
    return exit_code


if __name__ == "__main__":
    raise SystemExit(main())
