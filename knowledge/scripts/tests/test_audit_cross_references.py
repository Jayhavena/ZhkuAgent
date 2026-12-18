import json
from pathlib import Path
import tempfile
import unittest

import sys

SCRIPTS_DIR = Path(__file__).resolve().parents[1]
if str(SCRIPTS_DIR) not in sys.path:
    sys.path.insert(0, str(SCRIPTS_DIR))

import audit_cross_references as acr


def _make_chunk(
    chunk_id: str,
    part_title: str,
    clause_id: str,
    text: str,
    parent_chunk_id: str | None = None,
    doc_family_id: str | None = None,
    hierarchy_path: str | None = None,
) -> dict:
    row = {
        "chunkId": chunk_id,
        "partTitle": part_title,
        "clauseId": clause_id,
        "hierarchyPath": hierarchy_path or f"{part_title} > {clause_id}",
        "parentChunkId": parent_chunk_id,
        "text": text,
    }
    if doc_family_id is not None:
        row["docFamilyId"] = doc_family_id
    return row


class AuditCrossReferencesTest(unittest.TestCase):
    def test_classifies_a_b_c_d_and_expands_child_chunks(self):
        rows = [
            _make_chunk(
                "c-42",
                "本科课程考核管理规定（修订）",
                "第四十二条",
                "第四十二条 缺课达三分之一取消考核资格。可按本《规定》第四十七条申请重修。",
            ),
            _make_chunk(
                "c-47",
                "本科课程考核管理规定（修订）",
                "第四十七条",
                "第四十七条 重修程序：（一）学生应于第2周内登录教务系统申请重修；（二）未查到课表应咨询学院教务办公室；超过期限不予补报。",
            ),
            _make_chunk(
                "c-47-leaf",
                "本科课程考核管理规定（修订）",
                "第四十七条",
                "（二）未查到课表应咨询学院教务办公室。",
                parent_chunk_id="c-47",
            ),
            _make_chunk(
                "c-7",
                "普通本科学生补助办法",
                "第七条",
                "第七条 申请人应提供上述第五条材料，详见《普通本科学生补助办法》第五条。同时依据《普通高等学校学生管理规定》第十条及《中华人民共和国教育法》执行。",
            ),
            _make_chunk(
                "c-5",
                "普通本科学生补助办法",
                "第五条",
                "第五条 符合下列情形之一可申请补助：（一）父母突发重病；（二）发生重大意外伤害且本人无违法责任；（三）5个工作日内提交证明材料。",
            ),
            _make_chunk(
                "ext-link",
                "学分制学籍管理规定",
                "第十六条",
                "第十六条 缺考只能重修，相关程序参见《本科课程考核管理规定》。违纪按第六章执行，或按第2、3条办理。",
            ),
            _make_chunk(
                "moe-10",
                "普通高等学校学生管理规定",
                "第十条",
                "第十条 新生可申请保留入学资格，期限由学校规定，期满前应申请入学，否则取消入学资格并不得复学。",
            ),
            _make_chunk(
                "eval-7",
                "综合测评管理办法",
                "第七条",
                "第七条 违纪旷课超过20节者，按第六条第四款标准扣分。",
            ),
        ]

        result = acr.audit_cross_references(rows)
        counts = result["categoryCounts"]
        self.assertEqual(counts["A"], 3)  # c-42 -> 第四十七条, c-7 -> 上述第五条 & 详见《...》第五条
        self.assertEqual(counts["B"], 1)  # c-7 -> 《普通高等学校学生管理规定》第十条
        self.assertEqual(counts["C"], 1)  # c-7 -> 《中华人民共和国教育法》
        self.assertEqual(counts["D"], 4)  # ext-link(无条款号/章/2,3条) + eval-7(缺第六条)

        d_reasons = result["classDSubReasons"]
        self.assertEqual(d_reasons["in_corpus_doc_without_clause"], 1)
        self.assertEqual(d_reasons["chapter_only"], 1)
        self.assertEqual(d_reasons["intra_clause_subitems"], 1)
        self.assertEqual(d_reasons["target_clause_missing_in_doc"], 1)

        cand_by_src = {(c["sourceChunkId"], c["targetClauseNo"]): c for c in result["candidates"]}
        self.assertEqual(cand_by_src[("c-42", "第四十七条")]["targetChunkIds"], ["c-47", "c-47-leaf"])
        self.assertTrue(cand_by_src[("c-42", "第四十七条")]["substantiveIncrement"])
        self.assertEqual(cand_by_src[("c-7", "第十条")]["category"], "B")
        self.assertEqual(cand_by_src[("c-7", "第五条")]["category"], "A")
        self.assertEqual(result["goDecision"], "NO_GO")

    def test_go_threshold_triggers_only_when_distinct_substantive_targets_reach_8(self):
        rows = []
        for idx in range(1, 9):
            target_no = f"第{idx + 10}条"
            rows.append(
                _make_chunk(
                    f"src-{idx}",
                    "学籍规定",
                    f"第{idx}条",
                    f"第{idx}条 符合条件者按{target_no}办理。",
                )
            )
            rows.append(
                _make_chunk(
                    f"tgt-{idx}",
                    "学籍规定",
                    target_no,
                    f"{target_no} 具体要求：（一）于5个工作日内登录系统提交申请；（二）经学院审核报教务处审批；逾期不予受理。",
                )
            )
        # 额外增加第 9 条重复指向 第11条，不得重复计入 distinct 目标数。
        rows.append(_make_chunk("src-dup", "学籍规定", "第九条", "第九条 同理按第11条执行。"))
        result = acr.audit_cross_references(rows)
        self.assertEqual(result["categoryCounts"]["A"], 9)
        self.assertEqual(result["distinctSubstantiveTargetsAB"], 8)
        self.assertEqual(result["goDecision"], "GO")

    def test_duplicate_target_clause_goes_to_class_d_and_short_redundant_not_substantive(self):
        rows = [
            _make_chunk("a1", "条例甲", "第一条", "第一条 符合规定按第二条办理。"),
            _make_chunk("a2-1", "条例甲", "第二条", "第二条 按规定办理。"),
            _make_chunk("a2-2", "条例甲", "第二条", "第二条 另一分片。"),
            _make_chunk("b1", "条例乙", "第一条", "第一条 申报材料参见第三条，且不得违纪。"),
            _make_chunk("b3", "条例乙", "第三条", "第三条 申报材料不得违纪。"),
        ]
        result = acr.audit_cross_references(rows)
        self.assertEqual(result["classDSubReasons"].get("duplicate_target_clause"), 1)
        self.assertEqual(result["categoryCounts"]["A"], 1)
        self.assertFalse(result["candidates"][0]["substantiveIncrement"])

    def test_missing_input_exits_with_code_2_and_writes_candidates_when_present(self):
        with tempfile.TemporaryDirectory() as tmp:
            tmp_path = Path(tmp)
            exit_missing = acr.main(["--input", str(tmp_path / "missing.jsonl")])
            self.assertEqual(exit_missing, 2)

            chunks_path = tmp_path / "chunks.jsonl"
            chunks = [
                _make_chunk("p1", "选修办法", "第一条", "第一条 相关限制详见第二条。"),
                _make_chunk("p2", "选修办法", "第二条", "第二条 每学期不得超过4学分，未经选课不得参加考核且成绩无效，须按时提交申请。"),
            ]
            chunks_path.write_text("\n".join(json.dumps(x, ensure_ascii=False) for x in chunks) + "\n", encoding="utf-8")
            cand_out = tmp_path / "candidates.json"
            exit_ok = acr.main(["--input", str(chunks_path), "--candidates-out", str(cand_out)])
            self.assertEqual(exit_ok, 0)
            written = json.loads(cand_out.read_text(encoding="utf-8"))
            self.assertEqual(len(written), 1)
            for required_key in (
                "sourceChunkId",
                "sourceClauseNo",
                "refText",
                "targetDocFamilyId",
                "targetClauseNo",
                "targetChunkIds",
            ):
                self.assertIn(required_key, written[0])


if __name__ == "__main__":
    unittest.main()
