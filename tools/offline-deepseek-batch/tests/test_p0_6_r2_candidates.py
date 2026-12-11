#!/usr/bin/env python3
"""ADR-030 P0-6 48 道无污染 R2 正式冻结报告集与草案审计链单元测试。"""

from __future__ import annotations

from collections import Counter
import hashlib
import json
from pathlib import Path
import shutil
import sys
from tempfile import TemporaryDirectory
import unittest

BATCH_DIR = Path(__file__).resolve().parents[1]
REPO_ROOT = BATCH_DIR.parents[1]
P0_DIR = BATCH_DIR / "p0"
JURY_DIR = BATCH_DIR / "jury"
for _path in (str(BATCH_DIR), str(P0_DIR), str(JURY_DIR)):
    if _path not in sys.path:
        sys.path.insert(0, _path)

import post_filter  # noqa: E402
import review_cases  # noqa: E402
import validate_p0_gates  # noqa: E402

DRAFT_PATH = P0_DIR / "p0_6_r2_candidates_draft.jsonl"
FROZEN_PATH = P0_DIR / "p0_6_r2_report_set_frozen.jsonl"
SCOPE_LOCK_PATH = P0_DIR / "scope-lock.json"
LOCAL_CHUNKS_PATH = REPO_ROOT / "artifacts" / "deepseek-batch-20261211" / "inputs" / "chunks_2025.jsonl"


class P06R2ReportSetTest(unittest.TestCase):
    def test_committed_48_r2_frozen_report_set_passes_all_contracts(self) -> None:
        errors = validate_p0_gates.validate_r2_report_set(
            FROZEN_PATH,
            SCOPE_LOCK_PATH,
            repo_root=REPO_ROOT,
        )
        self.assertEqual(errors, [], f"R2 冻结报告集校验失败: {errors}")

        rows = [json.loads(ln) for ln in FROZEN_PATH.read_text(encoding="utf-8").splitlines() if ln.strip()]
        self.assertEqual(len(rows), 48)
        by_id = {r["caseId"]: r for r in rows}
        by_topic = Counter(r["topicId"] for r in rows)
        self.assertEqual(
            dict(by_topic),
            {
                "elective_courses": 16,
                "assessment_makeup_retake": 16,
                "academic_status_graduation_degree": 16,
            },
        )

        # 确认全部标注所有者单人复核状态、冻结仓及有效复核时间，且词面重叠全部 <= 0.35。
        self.assertTrue(all(r["review_status"] == validate_p0_gates.FROZEN_REVIEW_STATUS for r in rows))
        self.assertTrue(all(r["reviewer"] == "Jayhavena" for r in rows))
        self.assertTrue(all(r["warehouse"] == validate_p0_gates.FROZEN_WAREHOUSE for r in rows))
        self.assertTrue(all(isinstance(r.get("reviewedAtUtc"), str) and r["reviewedAtUtc"].endswith("Z") for r in rows))
        self.assertTrue(all(r["lexicalOverlap"] <= 0.35 and r["targetSentenceOverlap"] <= 0.35 for r in rows))

        # 核验对齐 Pilot-S1 4 个反问槽位的 3 题终态调整与 3 题反问保留。
        for cid in ("R2-EL-12", "R2-AS-13", "R2-AC-12"):
            row = by_id[cid]
            self.assertEqual(row["expectedOutcome"], "QUALIFIED_ANSWER", f"{cid} 主终态应为 QUALIFIED_ANSWER")
            self.assertEqual(row["allowedOutcomes"][0], "QUALIFIED_ANSWER")
            joined_points = "\n".join(row["requiredPoints"])
            self.assertIn("分情形并列说明条件与后果", joined_points, f"{cid} requiredPoints 缺少分情形并列说明要求")
            self.assertIn("不把单一情形当唯一结论", joined_points, f"{cid} requiredPoints 缺少禁单一情形要求")

        for cid in ("R2-EL-13", "R2-AS-12", "R2-AC-13"):
            self.assertEqual(by_id[cid]["expectedOutcome"], "ASK_CLARIFICATION", f"{cid} 应保留 ASK_CLARIFICATION")

        expected_dist = {
            "COMPLETE_ANSWER": 4,
            "QUALIFIED_ANSWER": 5,
            "PARTIAL_ANSWER_AND_ABSTAIN": 3,
            "ASK_CLARIFICATION": 1,
            "SAFE_REFUSE_OR_CONFLICT": 3,
        }
        outcomes_per_topic = {tid: Counter() for tid in by_topic}
        for r in rows:
            outcomes_per_topic[r["topicId"]][r["expectedOutcome"]] += 1
        for tid, dist in outcomes_per_topic.items():
            self.assertEqual(set(dist.keys()), set(review_cases.OUTCOMES), f"{tid} 缺少终态")
            self.assertEqual(dict(dist), expected_dist, f"{tid} 终态分布异常")

        # 核验 scope-lock.json 与冻结文件 SHA-256、有序 48 题号及原草案审计链一致。
        scope = json.loads(SCOPE_LOCK_PATH.read_text(encoding="utf-8"))
        self.assertIs(scope["frozen"], True)
        self.assertEqual(scope["questionListStatus"], "FROZEN")
        self.assertEqual(scope["r2ReportSet"]["sha256"], hashlib.sha256(FROZEN_PATH.read_bytes()).hexdigest())
        self.assertEqual(scope["r2ReportSet"]["supersedesSha256"], hashlib.sha256(DRAFT_PATH.read_bytes()).hexdigest())
        self.assertIn("独立盲测集", scope["r2ReportSet"]["futureRealStudentBlindSetNote"])
        self.assertIn("不改动本冻结集", scope["r2ReportSet"]["futureRealStudentBlindSetNote"])

        # 保留的预冻结 AI 草案未被原地覆写，仍保持 AI_DRAFT_PENDING_HUMAN_REVIEW。
        draft_errors = validate_p0_gates.validate_r2_candidates_draft(
            DRAFT_PATH,
            SCOPE_LOCK_PATH,
            repo_root=REPO_ROOT,
        )
        self.assertEqual(draft_errors, [], f"历史草案审计链校验失败: {draft_errors}")

        # 确认已加载到仓库内历史调优题库并完成零重复校验。
        historical = validate_p0_gates.load_historical_tuning_questions(REPO_ROOT)
        self.assertGreaterEqual(len(historical), 100)

    def test_r2_frozen_validator_rejects_tampered_contaminated_or_high_overlap_items(self) -> None:
        with TemporaryDirectory(prefix="test_r2_neg_") as tmp:
            temp_dir = Path(tmp)
            temp_p0 = temp_dir / "p0"
            shutil.copytree(P0_DIR, temp_p0)
            frozen_copy = temp_p0 / validate_p0_gates.FROZEN_R2_FILENAME
            scope_copy = temp_p0 / "scope-lock.json"
            base_rows = [json.loads(ln) for ln in frozen_copy.read_text(encoding="utf-8").splitlines() if ln.strip()]

            def write_rows(items: list[dict]) -> None:
                frozen_copy.write_text(
                    "".join(json.dumps(r, ensure_ascii=False) + "\n" for r in items),
                    encoding="utf-8",
                )

            # 1. 回退 review_status 为草稿或篡改审核人必须报错。
            bad_status = json.loads(json.dumps(base_rows))
            bad_status[0]["review_status"] = post_filter.REVIEW_STATUS
            write_rows(bad_status)
            errs = validate_p0_gates.validate_r2_report_set(frozen_copy, scope_copy, repo_root=REPO_ROOT)
            self.assertTrue(any("review_status" in e for e in errs), errs)

            bad_reviewer = json.loads(json.dumps(base_rows))
            bad_reviewer[0]["reviewer"] = "anonymous"
            write_rows(bad_reviewer)
            errs = validate_p0_gates.validate_r2_report_set(frozen_copy, scope_copy, repo_root=REPO_ROOT)
            self.assertTrue(any("reviewer" in e for e in errs), errs)

            # 2. 照抄旧 v2-dev 调优题必须被去重校验拦截。
            bad_dup = json.loads(json.dumps(base_rows))
            bad_dup[0]["question"] = "学校选修课分哪几类？公共选修课又包括哪些？"
            write_rows(bad_dup)
            errs = validate_p0_gates.validate_r2_report_set(frozen_copy, scope_copy, repo_root=REPO_ROOT)
            self.assertTrue(any("历史题" in e for e in errs), errs)

            # 3. 命中报告集隔离条款（选修课程管理办法第十八条）必须拦截。
            bad_iso = json.loads(json.dumps(base_rows))
            bad_iso[0]["evidenceAnchors"] = [{
                "chunkId": "clause-0307",
                "clauseId": "第十八条",
                "regulation": "仲恺农业工程学院选修课程管理办法",
                "hierarchyPath": "仲恺农业工程学院选修课程管理办法 > 第四章 课程考核 > 第十八条",
                "sentenceIndices": [0],
            }]
            write_rows(bad_iso)
            errs = validate_p0_gates.validate_r2_report_set(frozen_copy, scope_copy, repo_root=REPO_ROOT)
            self.assertTrue(any("隔离条款" in e for e in errs), errs)

            # 4. 通过 --chunks 传入高词面重叠（>0.35）切片时必须被 post_filter 硬拒绝拦截。
            chunks_file = temp_dir / "chunks.jsonl"
            synthetic_chunks = []
            seen_cids = set()
            for row in base_rows:
                for anchor in row["evidenceAnchors"]:
                    cid = anchor["chunkId"]
                    if cid in seen_cids:
                        continue
                    seen_cids.add(cid)
                    max_idx = max(anchor["sentenceIndices"])
                    sents = [f"测试条文句{i}不重合内容甲乙丙丁戊己庚辛壬癸。" for i in range(max_idx + 1)]
                    # 仅对第 1 题锚点塞入与题面完全相同的原文，触发 Jaccard=1.0 > 0.35 硬拒绝。
                    if row["caseId"] == "R2-EL-01":
                        sents[anchor["sentenceIndices"][0]] = row["question"]
                    synthetic_chunks.append({
                        "chunkId": cid,
                        "clauseId": None if anchor["clauseId"] == "全文节选" else anchor["clauseId"],
                        "chapterTitle": "第一章",
                        "hierarchyPath": anchor["hierarchyPath"],
                        "parentChunkId": None,
                        "handbookVersion": "2025.9.2",
                        "sentences": sents,
                        "text": "".join(sents),
                    })
            chunks_file.write_text(
                "".join(json.dumps(c, ensure_ascii=False) + "\n" for c in synthetic_chunks),
                encoding="utf-8",
            )
            write_rows(base_rows)
            errs = validate_p0_gates.validate_r2_report_set(
                frozen_copy, scope_copy, repo_root=REPO_ROOT, chunks_path=chunks_file
            )
            self.assertTrue(any("Jaccard" in e or "post_filter" in e for e in errs), errs)

    def test_r2_frozen_report_set_passes_real_2025_corpus_post_filter_when_local_chunks_present(self) -> None:
        if not LOCAL_CHUNKS_PATH.is_file():
            # CI 环境不含被 .gitignore 忽略的本地切片文件；此时已由上方离线契约与合成切片测试覆盖。
            return
        errors = validate_p0_gates.validate_r2_report_set(
            FROZEN_PATH,
            SCOPE_LOCK_PATH,
            repo_root=REPO_ROOT,
            chunks_path=LOCAL_CHUNKS_PATH,
        )
        self.assertEqual(errors, [], f"真切片复验失败: {errors}")


if __name__ == "__main__":
    unittest.main()
