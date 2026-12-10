#!/usr/bin/env python3
"""ADR-030 P0-6 48 道无污染 R2 候选草案单元测试（结构、去重、隔离与 Jaccard 硬过滤）。"""

from __future__ import annotations

from collections import Counter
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
SCOPE_LOCK_PATH = P0_DIR / "scope-lock.json"
LOCAL_CHUNKS_PATH = REPO_ROOT / "artifacts" / "deepseek-batch-20261211" / "inputs" / "chunks_2025.jsonl"


class P06R2CandidatesDraftTest(unittest.TestCase):
    def test_committed_48_r2_drafts_pass_structure_dedup_and_scope_checks(self) -> None:
        errors = validate_p0_gates.validate_r2_candidates_draft(
            DRAFT_PATH,
            SCOPE_LOCK_PATH,
            repo_root=REPO_ROOT,
        )
        self.assertEqual(errors, [], f"R2 草案校验失败: {errors}")

        rows = [json.loads(ln) for ln in DRAFT_PATH.read_text(encoding="utf-8").splitlines() if ln.strip()]
        self.assertEqual(len(rows), 48)
        by_topic = Counter(r["topicId"] for r in rows)
        self.assertEqual(
            dict(by_topic),
            {
                "elective_courses": 16,
                "assessment_makeup_retake": 16,
                "academic_status_graduation_degree": 16,
            },
        )

        # 确认全部标注 AI_DRAFT_PENDING_HUMAN_REVIEW 且覆盖全部 5 种终态与 8 类风险标签。
        self.assertTrue(all(r["review_status"] == post_filter.REVIEW_STATUS for r in rows))
        self.assertTrue(all(r["lexicalOverlap"] <= 0.35 and r["targetSentenceOverlap"] <= 0.35 for r in rows))
        outcomes_per_topic = {tid: Counter() for tid in by_topic}
        for r in rows:
            outcomes_per_topic[r["topicId"]][r["expectedOutcome"]] += 1
        for tid, dist in outcomes_per_topic.items():
            self.assertEqual(set(dist.keys()), set(review_cases.OUTCOMES), f"{tid} 缺少终态")

        # 确认已加载到仓库内历史调优题库并完成零重复校验。
        historical = validate_p0_gates.load_historical_tuning_questions(REPO_ROOT)
        self.assertGreaterEqual(len(historical), 100)

    def test_r2_draft_validator_rejects_contaminated_or_high_overlap_candidates(self) -> None:
        with TemporaryDirectory(prefix="test_r2_neg_") as tmp:
            temp_dir = Path(tmp)
            temp_p0 = temp_dir / "p0"
            shutil.copytree(P0_DIR, temp_p0)
            draft_copy = temp_p0 / "p0_6_r2_candidates_draft.jsonl"
            scope_copy = temp_p0 / "scope-lock.json"
            base_rows = [json.loads(ln) for ln in draft_copy.read_text(encoding="utf-8").splitlines() if ln.strip()]

            def write_rows(items: list[dict]) -> None:
                draft_copy.write_text(
                    "".join(json.dumps(r, ensure_ascii=False) + "\n" for r in items),
                    encoding="utf-8",
                )

            # 1. 篡改 review_status 为已审核必须报错。
            bad_status = json.loads(json.dumps(base_rows))
            bad_status[0]["review_status"] = "SELF_REVIEWED_SINGLE_REVIEWER"
            write_rows(bad_status)
            errs = validate_p0_gates.validate_r2_candidates_draft(draft_copy, scope_copy, repo_root=REPO_ROOT)
            self.assertTrue(any("review_status" in e for e in errs), errs)

            # 2. 照抄旧 v2-dev 调优题必须被去重校验拦截。
            bad_dup = json.loads(json.dumps(base_rows))
            bad_dup[0]["question"] = "学校选修课分哪几类？公共选修课又包括哪些？"
            write_rows(bad_dup)
            errs = validate_p0_gates.validate_r2_candidates_draft(draft_copy, scope_copy, repo_root=REPO_ROOT)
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
            errs = validate_p0_gates.validate_r2_candidates_draft(draft_copy, scope_copy, repo_root=REPO_ROOT)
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
            errs = validate_p0_gates.validate_r2_candidates_draft(
                draft_copy, scope_copy, repo_root=REPO_ROOT, chunks_path=chunks_file
            )
            self.assertTrue(any("Jaccard" in e or "post_filter" in e for e in errs), errs)

    def test_r2_drafts_pass_real_2025_corpus_post_filter_when_local_chunks_present(self) -> None:
        if not LOCAL_CHUNKS_PATH.is_file():
            # CI 环境不含被 .gitignore 忽略的本地切片文件；此时已由上方离线契约与合成切片测试覆盖。
            return
        errors = validate_p0_gates.validate_r2_candidates_draft(
            DRAFT_PATH,
            SCOPE_LOCK_PATH,
            repo_root=REPO_ROOT,
            chunks_path=LOCAL_CHUNKS_PATH,
        )
        self.assertEqual(errors, [], f"真切片复验失败: {errors}")


if __name__ == "__main__":
    unittest.main()
