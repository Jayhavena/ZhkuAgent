#!/usr/bin/env python3
"""ADR-030 P0-1 scope-lock、P0 门禁校验器与 P0-2 环境指纹采集器单元测试。"""

from __future__ import annotations

import hashlib
import json
import shutil
import sys
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory

BATCH_DIR = Path(__file__).resolve().parents[1]
REPO_ROOT = BATCH_DIR.parents[1]
P0_DIR = BATCH_DIR / "p0"
for path in (str(P0_DIR), str(BATCH_DIR)):
    if path not in sys.path:
        sys.path.insert(0, path)

import collect_env_fingerprint  # noqa: E402
import validate_p0_gates  # noqa: E402


class P0GatesAndFingerprintTest(unittest.TestCase):
    def test_committed_p0_gates_pass_default_and_require_frozen_validation(self) -> None:
        summary = validate_p0_gates.validate_all(p0_dir=P0_DIR, require_frozen=True)
        self.assertTrue(summary["passed"], summary["errors"])
        self.assertIs(summary["frozen"], True)
        self.assertEqual(summary["questionListStatus"], "FROZEN")
        self.assertEqual(summary["reviewerMode"], "SELF_REVIEWED_SINGLE_REVIEWER")
        self.assertTrue(summary["frozenAtUtc"])
        frozen_r2 = P0_DIR / validate_p0_gates.FROZEN_R2_FILENAME
        self.assertTrue(frozen_r2.is_file())
        self.assertEqual(summary["r2ReportSetSha256"], hashlib.sha256(frozen_r2.read_bytes()).hexdigest())

    def test_validate_p0_gates_rejects_broken_scope_locks_and_tampered_frozen_r2(self) -> None:
        with TemporaryDirectory(prefix="test_p0_gates_") as temporary:
            temp_p0 = Path(temporary) / "p0"
            shutil.copytree(P0_DIR, temp_p0)
            lock_path = temp_p0 / "scope-lock.json"
            frozen_r2_path = temp_p0 / validate_p0_gates.FROZEN_R2_FILENAME
            base = json.loads(lock_path.read_text(encoding="utf-8"))

            # 1. frozen=true 但题号为空必须报错。
            bad_frozen = json.loads(json.dumps(base))
            for topic in bad_frozen["l2EvaluationPlan"]["topics"]:
                topic["questionIds"] = []
            lock_path.write_text(json.dumps(bad_frozen, ensure_ascii=False), encoding="utf-8")
            self.assertFalse(validate_p0_gates.validate_all(p0_dir=temp_p0)["passed"])

            # 2. --require-frozen 在 frozen=false 时报错。
            unfrozen = json.loads(json.dumps(base))
            unfrozen["frozen"] = False
            unfrozen["questionListStatus"] = "PENDING_P0_6_FREEZE"
            for topic in unfrozen["l2EvaluationPlan"]["topics"]:
                topic["questionListStatus"] = "PENDING_P0_6_FREEZE"
                topic["questionIds"] = []
            lock_path.write_text(json.dumps(unfrozen, ensure_ascii=False), encoding="utf-8")
            self.assertTrue(validate_p0_gates.validate_all(p0_dir=temp_p0)["passed"])
            self.assertFalse(validate_p0_gates.validate_all(p0_dir=temp_p0, require_frozen=True)["passed"])

            # 3. 含废弃标签 WRONG_RULE_VERSION 必须报错。
            bad_label = json.loads(json.dumps(base))
            bad_label["zeroToleranceLabels"][0] = "WRONG_RULE_VERSION"
            lock_path.write_text(json.dumps(bad_label, ensure_ascii=False), encoding="utf-8")
            self.assertFalse(validate_p0_gates.validate_all(p0_dir=temp_p0)["passed"])

            # 4. 缺双分母定义必须报错。
            bad_denom = json.loads(json.dumps(base))
            del bad_denom["dualDenominators"]["unjudgeable_rate"]
            lock_path.write_text(json.dumps(bad_denom, ensure_ascii=False), encoding="utf-8")
            self.assertFalse(validate_p0_gates.validate_all(p0_dir=temp_p0)["passed"])

            # 5. 残留 TBD_FROM_CORPUS 占位符必须被拦下。
            bad_tbd = json.loads(json.dumps(base))
            bad_tbd["l2EvaluationPlan"]["topics"][0]["supplementaryRegulations"].append("TBD_FROM_CORPUS")
            lock_path.write_text(json.dumps(bad_tbd, ensure_ascii=False), encoding="utf-8")
            self.assertFalse(validate_p0_gates.validate_all(p0_dir=temp_p0)["passed"])

            # 6. corpusInventory 切片总和偏离 1,281 时必须报错。
            bad_inv = json.loads(json.dumps(base))
            bad_inv["corpusInventory"]["excludedRegulations"][0]["chunkCount"] += 1
            lock_path.write_text(json.dumps(bad_inv, ensure_ascii=False), encoding="utf-8")
            self.assertFalse(validate_p0_gates.validate_all(p0_dir=temp_p0)["passed"])

            # 7. 缺少真实学生独立盲测集边界说明必须报错。
            bad_note = json.loads(json.dumps(base))
            bad_note["r2ReportSet"]["futureRealStudentBlindSetNote"] = ""
            lock_path.write_text(json.dumps(bad_note, ensure_ascii=False), encoding="utf-8")
            self.assertFalse(validate_p0_gates.validate_all(p0_dir=temp_p0, require_frozen=True)["passed"])

            # 8. scope-lock.json 题号顺序与冻结 R2 文件不一致必须报错。
            bad_order = json.loads(json.dumps(base))
            qids = bad_order["l2EvaluationPlan"]["topics"][0]["questionIds"]
            qids[0], qids[1] = qids[1], qids[0]
            lock_path.write_text(json.dumps(bad_order, ensure_ascii=False), encoding="utf-8")
            order_res = validate_p0_gates.validate_all(p0_dir=temp_p0, require_frozen=True)
            self.assertFalse(order_res["passed"])
            self.assertTrue(any("有序题号不一致" in e for e in order_res["errors"]), order_res["errors"])

            # 9. 篡改冻结 R2 文件任意字节必须触发 SHA-256 校验失败。
            lock_path.write_text(json.dumps(base, ensure_ascii=False), encoding="utf-8")
            orig_bytes = frozen_r2_path.read_bytes()
            frozen_r2_path.write_bytes(orig_bytes + b"\n")
            tamper_res = validate_p0_gates.validate_all(p0_dir=temp_p0, require_frozen=True)
            self.assertFalse(tamper_res["passed"])
            self.assertTrue(any("sha256" in e for e in tamper_res["errors"]), tamper_res["errors"])

            # 10. 恢复完整冻结资产后，frozen=true 与 --require-frozen 通过。
            frozen_r2_path.write_bytes(orig_bytes)
            ok_summary = validate_p0_gates.validate_all(p0_dir=temp_p0, require_frozen=True)
            self.assertTrue(ok_summary["passed"], ok_summary["errors"])

    def test_collect_env_fingerprint_non_strict_records_missing_artifacts(self) -> None:
        with TemporaryDirectory(prefix="test_s02_fp_") as temporary:
            out_dir = Path(temporary) / "s02"
            fp, manifest, exit_code = collect_env_fingerprint.build_env_and_manifest(
                output_dir=out_dir,
                repo_root=REPO_ROOT,
                p0_dir=P0_DIR,
                strict=False,
                run_id="20261209-S02-TEST",
            )
            self.assertEqual(exit_code, 0)
            self.assertEqual(fp["seed"], 20261209)
            # V37 是已发布的跨页约束基线。独立枚举正式迁移，不能把下一次新增当成回归。
            directory = REPO_ROOT / "knowledge/src/main/resources/db/migration"
            files = sorted(directory.glob("V*__*.sql"), key=lambda f: int(f.name.split("__")[0][1:]))
            self.assertIn("V37__notice_cross_page_evidence.sql", [f.name for f in files])
            schema = fp["dbSchemaVersion"]
            self.assertEqual(schema["latestVersion"], "V" + str(int(files[-1].name.split("__")[0][1:])))
            self.assertEqual(schema["latestMigrationFile"], files[-1].name)
            self.assertEqual(schema["migrationCount"], len(files))
            bundle = "".join(f"{f.name}:{hashlib.sha256(f.read_bytes()).hexdigest()}\n" for f in files)
            self.assertEqual(schema["migrationsBundleSha256"], hashlib.sha256(bundle.encode()).hexdigest())
            self.assertGreater(fp["promptAndRubricHashes"]["fileCount"], 5)
            frozen_rel = f"tools/offline-deepseek-batch/p0/{validate_p0_gates.FROZEN_R2_FILENAME}"
            expected_r2_sha = hashlib.sha256((P0_DIR / validate_p0_gates.FROZEN_R2_FILENAME).read_bytes()).hexdigest()
            self.assertEqual(fp["promptAndRubricHashes"]["files"].get(frozen_rel), expected_r2_sha)
            self.assertEqual(manifest["inputs"].get(f"p0/{validate_p0_gates.FROZEN_R2_FILENAME}"), expected_r2_sha)
            self.assertEqual(fp["modelProviderConfig"]["provider"], "OFFLINE_NO_MODEL")
            for key in validate_p0_gates.REQUIRED_ENV_FINGERPRINT_FIELDS:
                self.assertIn(key, fp)

            fp_file = out_dir / "env-fingerprint.json"
            manifest_file = out_dir / "manifest.json"
            self.assertTrue(fp_file.is_file() and manifest_file.is_file())
            self.assertEqual(
                manifest["envFingerprintSha256"],
                hashlib.sha256(fp_file.read_bytes()).hexdigest(),
            )
            gate_result = validate_p0_gates.validate_all(
                p0_dir=P0_DIR,
                env_fingerprint_path=fp_file,
                manifest_path=manifest_file,
                strict=False,
                require_frozen=True,
            )
            self.assertTrue(gate_result["passed"], gate_result["errors"])

    def test_collect_env_fingerprint_strict_enforces_jar_and_chunks(self) -> None:
        with TemporaryDirectory(prefix="test_s02_strict_") as temporary:
            temp_root = Path(temporary)
            out_missing = temp_root / "missing"
            fp_fail, manifest_fail, fail_code = collect_env_fingerprint.build_env_and_manifest(
                output_dir=out_missing,
                repo_root=REPO_ROOT,
                p0_dir=P0_DIR,
                jar_path=temp_root / "absent.jar",
                chunks_path=temp_root / "absent.jsonl",
                strict=True,
                run_id="20261209-S02-STRICT-FAIL",
            )
            self.assertEqual(fail_code, 2)
            self.assertEqual(fp_fail["jarSha256"], "NOT_BUILT")
            self.assertEqual(fp_fail["chunksExportHash"], "MISSING")
            self.assertEqual(manifest_fail["status"], "INCOMPLETE_MISSING_ARTIFACTS")
            self.assertFalse(
                validate_p0_gates.validate_all(
                    p0_dir=P0_DIR,
                    env_fingerprint_path=out_missing / "env-fingerprint.json",
                    manifest_path=out_missing / "manifest.json",
                    strict=True,
                )["passed"]
            )

            fake_jar = temp_root / "knowledge-test.jar"
            fake_jar.write_bytes(b"fake-jar-binary-payload")
            fake_chunks = temp_root / "chunks_2025.jsonl"
            fake_chunks.write_text('{"chunkId":"c1","text":"第一条"}\n', encoding="utf-8")

            out_ready = temp_root / "ready"
            fp_ok, manifest_ok, ok_code = collect_env_fingerprint.build_env_and_manifest(
                output_dir=out_ready,
                repo_root=REPO_ROOT,
                p0_dir=P0_DIR,
                jar_path=fake_jar,
                chunks_path=fake_chunks,
                strict=True,
                run_id="20261209-S02-STRICT-OK",
            )
            self.assertEqual(ok_code, 0)
            self.assertTrue(fp_ok["strictReady"])
            self.assertEqual(fp_ok["jarSha256"], hashlib.sha256(b"fake-jar-binary-payload").hexdigest())
            self.assertEqual(fp_ok["chunksExportHash"], hashlib.sha256(fake_chunks.read_bytes()).hexdigest())
            self.assertEqual(fp_ok["chunksExportLineCount"], 1)
            self.assertEqual(manifest_ok["status"], "READY")

            fp_file = out_ready / "env-fingerprint.json"
            manifest_file = out_ready / "manifest.json"
            self.assertTrue(
                validate_p0_gates.validate_all(
                    p0_dir=P0_DIR,
                    env_fingerprint_path=fp_file,
                    manifest_path=manifest_file,
                    strict=True,
                )["passed"]
            )

            # 篡改指纹文件后，manifest SHA-256 校验必须立即拦截。
            fp_file.write_text(fp_file.read_text(encoding="utf-8") + " ", encoding="utf-8")
            tampered = validate_p0_gates.validate_all(
                p0_dir=P0_DIR,
                env_fingerprint_path=fp_file,
                manifest_path=manifest_file,
                strict=True,
            )
            self.assertFalse(tampered["passed"])
            self.assertTrue(any("不一致" in err for err in tampered["errors"]))

    def test_collect_jar_fingerprint_default_priority_avoids_admin_jar(self) -> None:
        with TemporaryDirectory(prefix="test_s02_jar_prio_") as temporary:
            temp_repo = Path(temporary)
            target_dir = temp_repo / "knowledge" / "target"
            target_dir.mkdir(parents=True)

            jar_names = (
                "knowledge-0.1.0-rc.1-admin.jar",
                "knowledge-0.1.0-rc.1-controlled.jar",
                "knowledge-0.1.0-rc.1-index.jar",
                "knowledge-0.1.0-rc.1-persistent.jar",
                "knowledge-0.1.0-rc.1-preview.jar",
                "knowledge-0.1.0-rc.1.jar",
                "knowledge-0.1.0-rc.1-sources.jar",
                "knowledge-0.1.0-rc.1.jar.original",
            )
            digests: dict[str, str] = {}
            for name in jar_names:
                payload = f"payload-for-{name}".encode("utf-8")
                (target_dir / name).write_bytes(payload)
                digests[name] = hashlib.sha256(payload).hexdigest()

            sha, rel = collect_env_fingerprint.collect_jar_fingerprint(temp_repo, None)
            self.assertEqual(rel, "knowledge/target/knowledge-0.1.0-rc.1-persistent.jar")
            self.assertEqual(sha, digests["knowledge-0.1.0-rc.1-persistent.jar"])

            (target_dir / "knowledge-0.1.0-rc.1-persistent.jar").unlink()
            sha, rel = collect_env_fingerprint.collect_jar_fingerprint(temp_repo, None)
            self.assertEqual(rel, "knowledge/target/knowledge-0.1.0-rc.1-controlled.jar")
            self.assertEqual(sha, digests["knowledge-0.1.0-rc.1-controlled.jar"])

            (target_dir / "knowledge-0.1.0-rc.1-controlled.jar").unlink()
            sha, rel = collect_env_fingerprint.collect_jar_fingerprint(temp_repo, None)
            self.assertEqual(rel, "knowledge/target/knowledge-0.1.0-rc.1.jar")
            self.assertEqual(sha, digests["knowledge-0.1.0-rc.1.jar"])

            (target_dir / "knowledge-0.1.0-rc.1.jar").unlink()
            sha, rel = collect_env_fingerprint.collect_jar_fingerprint(temp_repo, None)
            self.assertEqual(rel, "knowledge/target/knowledge-0.1.0-rc.1-admin.jar")
            self.assertEqual(sha, digests["knowledge-0.1.0-rc.1-admin.jar"])


if __name__ == "__main__":
    unittest.main()
