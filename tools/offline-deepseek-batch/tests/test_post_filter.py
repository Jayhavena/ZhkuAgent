#!/usr/bin/env python3
"""post_filter.py 单元测试：词面 Jaccard > 0.35 硬拒绝、边界 0.35、无效引用丢弃与报告集隔离。"""

from __future__ import annotations

import json
import subprocess
import sys
import tempfile
import unittest
from pathlib import Path

BATCH_DIR = Path(__file__).resolve().parents[1]
if str(BATCH_DIR) not in sys.path:
    sys.path.insert(0, str(BATCH_DIR))

import post_filter  # noqa: E402
from stage2_common import ELECTIVE_REGULATION  # noqa: E402


def make_chunk(
    chunk_id: str,
    regulation: str,
    clause_id: str,
    sentences: list[str],
    chapter: str = "第一章 总则",
) -> dict:
    return {
        "chunkId": chunk_id,
        "clauseId": clause_id,
        "chapterTitle": chapter,
        "hierarchyPath": f"{regulation} > {chapter} > {clause_id}",
        "parentChunkId": None,
        "handbookVersion": "2025",
        "sentences": sentences,
        "text": "".join(sentences),
    }


def make_2a_row(task_id: str, query: str, chunk_id: str, sentence_index: int = 0) -> dict:
    return {
        "task_id": task_id,
        "meta": {"source": "unit_test"},
        "parsed_json": {
            "query": query,
            "semanticFacts": [
                {
                    "expectedClaim": "规则事实摘要",
                    "supportingChunkIds": [chunk_id],
                    "supportingSentenceIndices": [sentence_index],
                }
            ],
            "forbiddenClaims": [],
            "requiredEvidence": [],
        },
    }


def make_2b_row(task_id: str, query: str, chunk_id: str, sentence_index: int = 0) -> dict:
    return {
        "task_id": task_id,
        "meta": {"source": "unit_test"},
        "parsed_json": {
            "partialNearOodCase": {
                "query": query,
                "answerableFacts": [
                    {
                        "expectedClaim": "部分可答事实",
                        "supportingChunkIds": [chunk_id],
                        "supportingSentenceIndices": [sentence_index],
                    }
                ],
                "forbiddenClaims": [],
                "supportingChunkIds": [chunk_id],
                "supportingSentenceIndices": [sentence_index],
            },
            "twoTurnClarificationCard": {
                "turn1Query": query,
                "turn2RequiredFacts": [
                    {
                        "expectedClaim": "二轮澄清后必要事实",
                        "supportingChunkIds": [chunk_id],
                        "supportingSentenceIndices": [sentence_index],
                    }
                ],
                "supportingChunkIds": [chunk_id],
                "supportingSentenceIndices": [sentence_index],
            },
        },
    }


def make_2c_row(
    task_id: str, query: str, target_chunk_id: str, distractor_chunk_id: str
) -> dict:
    return {
        "task_id": task_id,
        "meta": {"source": "unit_test"},
        "parsed_json": {
            "targetChunkId": target_chunk_id,
            "distractorChunkId": distractor_chunk_id,
            "hardNegativeQuery": query,
            "judgeCalibrationPairs": [
                {
                    "subtype": "POLARITY_INVERSION",
                    "citedChunkIds": [target_chunk_id],
                    "citedSentenceIndices": [0],
                }
            ],
        },
    }


class PostFilterTest(unittest.TestCase):
    def test_low_overlap_candidates_pass_across_stages(self) -> None:
        chunks = [
            make_chunk("clause-0100", "仲恺农业工程学院本科课程考核管理规定（修订）", "第三条", ["平时成绩与期末成绩按规定比例综合评定。"]),
            make_chunk("clause-0101", "仲恺农业工程学院本科课程考核管理规定（修订）", "第四条", ["缺考学生不得参加该门课程的学期末补考。"]),
        ]
        validator = post_filter.Validator(chunks)

        c2a, s2a, r2a = post_filter.filter_stage_rows(
            "2A", [make_2a_row("t-2a", "平时考核分怎么算占比", "clause-0100")], validator
        )
        c2b, s2b, r2b = post_filter.filter_stage_rows(
            "2B", [make_2b_row("t-2b", "期末没去考试后续能重修吗", "clause-0101")], validator
        )
        c2c, s2c, r2c = post_filter.filter_stage_rows(
            "2C", [make_2c_row("t-2c", "考试当天临时去不了能再考一次吗", "clause-0101", "clause-0100")], validator
        )

        for candidates, stats, rejected in ((c2a, s2a, r2a), (c2b, s2b, r2b), (c2c, s2c, r2c)):
            self.assertEqual(len(candidates), 1)
            self.assertEqual(stats["passed"], 1)
            self.assertEqual(stats["high_overlap"], 0)
            self.assertEqual(rejected, [])
            self.assertEqual(candidates[0]["lexicalFlag"], "LOW_OVERLAP")
            self.assertEqual(candidates[0]["isolationFlag"], "ISOLATION_CLEAR")
            self.assertEqual(candidates[0]["review_status"], post_filter.REVIEW_STATUS)

    def test_lexical_overlap_boundary_0_35_passes_and_above_0_35_is_hard_rejected(self) -> None:
        # 21 个互异汉字构成 20 个互异中文 2-gram；8 汉字产生 7 个重合 2-gram (7/20 = 0.35)，9 汉字产生 8 个 (8/20 = 0.40)。
        target_sentence = "一二三四五六七八九十甲乙丙丁戊己庚辛壬癸子"
        query_exact_035 = "一二三四五六七八"
        query_above_035 = "一二三四五六七八九"

        self.assertAlmostEqual(post_filter.jaccard(query_exact_035, target_sentence), 0.35, places=6)
        self.assertGreater(post_filter.jaccard(query_above_035, target_sentence), 0.35)

        chunks = [make_chunk("clause-0200", "仲恺农业工程学院学分制学籍管理规定", "第五条", [target_sentence])]
        validator = post_filter.Validator(chunks)

        candidates, stats, rejected = post_filter.filter_stage_rows(
            "2A",
            [
                make_2a_row("boundary-pass", query_exact_035, "clause-0200"),
                make_2a_row("overlap-reject", query_above_035, "clause-0200"),
            ],
            validator,
        )

        self.assertEqual(len(candidates), 1)
        self.assertEqual(candidates[0]["sourceTaskId"], "boundary-pass")
        self.assertEqual(candidates[0]["lexicalFlag"], "LOW_OVERLAP")
        self.assertEqual(candidates[0]["lexicalOverlap"], 0.35)

        self.assertEqual(stats["passed"], 1)
        self.assertEqual(stats["high_overlap"], 1)
        self.assertEqual(stats["rejected_high_overlap"], 1)
        self.assertEqual(stats["drop_reasons"], ["HIGH_LEXICAL_OVERLAP"])

        self.assertEqual(len(rejected), 1)
        self.assertEqual(rejected[0]["sourceTaskId"], "overlap-reject")
        self.assertEqual(rejected[0]["reason"], "HIGH_LEXICAL_OVERLAP")
        self.assertGreater(rejected[0]["lexicalOverlap"], 0.35)

    def test_report_set_isolation_blocks_only_elective_regulation_articles(self) -> None:
        chunks = [
            make_chunk(
                "clause-elective-18",
                ELECTIVE_REGULATION,
                "第十八条",
                ["公共选修课不办理缓考，成绩不合格者不安排重修。"],
                chapter="第四章 课程考核",
            ),
            make_chunk(
                "clause-credit-18",
                "仲恺农业工程学院学分制学籍管理规定",
                "第十八条",
                ["学分绩点按照课程考核成绩与对应学分计算。"],
                chapter="第四章 课程考核",
            ),
        ]
        validator = post_filter.Validator(chunks)

        candidates, stats, rejected = post_filter.filter_stage_rows(
            "2A",
            [
                make_2a_row("blocked-task", "网上公选如果没考过后面还能重新跟班学吗", "clause-elective-18"),
                make_2a_row("clear-task", "期末平均绩点到底按什么权重折算出来的", "clause-credit-18"),
            ],
            validator,
        )

        self.assertEqual(rejected, [])
        self.assertEqual(stats["passed"], 2)
        self.assertEqual(stats["blocked"], 1)
        self.assertEqual(stats["clear"], 1)
        by_task = {row["sourceTaskId"]: row for row in candidates}
        self.assertEqual(by_task["blocked-task"]["isolationFlag"], "BLOCKED_FOR_REPORT_SET")
        self.assertEqual(by_task["clear-task"]["isolationFlag"], "ISOLATION_CLEAR")

    def test_cli_end_to_end_excludes_high_overlap_from_output_and_writes_report(self) -> None:
        target_sentence = "一二三四五六七八九十甲乙丙丁戊己庚辛壬癸子"
        chunks = [
            make_chunk("clause-300", ELECTIVE_REGULATION, "第十八条", ["专业选修课不及格可按规定申请重修。"]),
            make_chunk("clause-301", "仲恺农业工程学院本科课程考核管理规定（修订）", "第二十条", [target_sentence]),
        ]
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            chunks_path = root / "chunks.jsonl"
            s2a = root / "s2a.jsonl"
            s2b = root / "s2b.jsonl"
            s2c = root / "s2c.jsonl"
            output = root / "filtered.jsonl"
            rejected_out = root / "rejected.jsonl"
            report_out = root / "report.md"

            chunks_path.write_text(
                "\n".join(json.dumps(c, ensure_ascii=False) for c in chunks) + "\n",
                encoding="utf-8",
            )
            s2a.write_text(
                "\n".join([
                    json.dumps(make_2a_row("2a-ok", "选修学分未通过后的补救途径有哪些", "clause-300"), ensure_ascii=False),
                    json.dumps(make_2a_row("2a-bad-overlap", "一二三四五六七八九十", "clause-301"), ensure_ascii=False),
                ]) + "\n",
                encoding="utf-8",
            )
            s2b.write_text(
                json.dumps(make_2b_row("2b-invalid-ref", "课程不合格怎么办", "clause-missing"), ensure_ascii=False) + "\n",
                encoding="utf-8",
            )
            s2c.write_text(
                json.dumps(
                    make_2c_row("2c-ok", "挂科以后能否申请免考直接给分", "clause-301", "clause-300"),
                    ensure_ascii=False,
                ) + "\n",
                encoding="utf-8",
            )

            proc = subprocess.run(
                [
                    sys.executable,
                    "-B",
                    str(BATCH_DIR / "post_filter.py"),
                    "--chunks", str(chunks_path),
                    "--stage2a", str(s2a),
                    "--stage2b", str(s2b),
                    "--stage2c", str(s2c),
                    "--output", str(output),
                    "--rejected", str(rejected_out),
                    "--report", str(report_out),
                ],
                check=True,
                capture_output=True,
                text=True,
            )
            summary = json.loads(proc.stdout)
            self.assertEqual(summary["stats"]["2A"]["passed"], 1)
            self.assertEqual(summary["stats"]["2A"]["rejected_high_overlap"], 1)
            self.assertEqual(summary["stats"]["2B"]["dropped_invalid"], 1)
            self.assertEqual(summary["stats"]["2C"]["passed"], 1)

            passed_rows = [json.loads(line) for line in output.read_text(encoding="utf-8").splitlines() if line.strip()]
            self.assertEqual([row["candidateId"] for row in passed_rows], ["2A-2a-ok", "2C-2c-ok"])
            self.assertEqual(passed_rows[0]["isolationFlag"], "BLOCKED_FOR_REPORT_SET")

            rejected_rows = [
                json.loads(line) for line in rejected_out.read_text(encoding="utf-8").splitlines() if line.strip()
            ]
            self.assertEqual([row["candidateId"] for row in rejected_rows], ["2A-2a-bad-overlap"])
            report_text = report_out.read_text(encoding="utf-8")
            self.assertIn("高词面重叠（已硬拒绝）", report_text)
            self.assertIn("`HIGH_LEXICAL_OVERLAP` | 1 |", report_text)


if __name__ == "__main__":
    unittest.main()
