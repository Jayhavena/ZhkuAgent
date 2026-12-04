"""离线规章表格提取器的标准库集成测试。

只通过命令行黑盒调用脚本，避免把内部 dataclass 当场测试契约；这样验收的是
StructuredRuleDocument JSON、错误码与退出码这些真正会被入库链路消费的边界。
"""

import hashlib
import json
import os
from pathlib import Path
import subprocess
import sys
import tempfile
import unittest


SCRIPT = Path(__file__).resolve().parents[1] / "extract_regulation_tables.py"


def sha256(text):
    return hashlib.sha256(text.encode("utf-8")).hexdigest()


def run_script(args, env=None):
    return subprocess.run(
        [sys.executable, str(SCRIPT), *args],
        capture_output=True,
        text=True,
        encoding="utf-8",
        env=env,
    )


def run_json(payload, *extra):
    with tempfile.TemporaryDirectory() as directory:
        path = Path(directory) / "tables.json"
        path.write_text(json.dumps(payload, ensure_ascii=False), encoding="utf-8")
        return run_script(["--input-json", str(path), *extra])


def run_markdown(markdown, *extra):
    with tempfile.TemporaryDirectory() as directory:
        path = Path(directory) / "tables.md"
        path.write_text(markdown, encoding="utf-8")
        return run_script(["--input-markdown", str(path), *extra])


def payload(pages, document=None):
    return {"document": document or {}, "pages": pages}


def table_page(number, tables, hierarchy=None, clause=None):
    page = {"page": number, "tables": tables}
    if hierarchy is not None:
        page["hierarchyPath"] = hierarchy
    if clause is not None:
        page["clauseNo"] = clause
    return page


class JsonInputModeTest(unittest.TestCase):
    def test_single_page_table_emits_dual_view_document(self):
        result = run_json(payload([
            table_page(
                12,
                [{
                    "caption": "表1 成绩构成",
                    "rows": [["学号", "姓名", "成绩"], ["001", "张三", "90"]],
                }],
                hierarchy="第一章 总则 > 第一条",
                clause="第一条",
            )
        ]))
        self.assertEqual(result.returncode, 0, result.stderr)
        document = json.loads(result.stdout)

        self.assertEqual(document["schemaVersion"], 1)
        self.assertEqual(len(document["chunks"]), 1)
        chunk = document["chunks"][0]
        self.assertEqual(chunk["chunkRole"], "TABLE")
        self.assertIsNone(chunk["parentChunkKey"])
        self.assertEqual(chunk["content"], chunk["generationContent"])
        self.assertEqual(chunk["contentChecksum"], sha256(chunk["content"]))
        self.assertEqual(chunk["pageStart"], 12)
        self.assertEqual(chunk["pageEnd"], 12)
        self.assertEqual(chunk["hierarchyPath"], "第一章 总则 > 第一条")
        self.assertEqual(chunk["clauseNo"], "第一条")

        content = chunk["content"]
        self.assertIn("表1 成绩构成", content)
        self.assertIn("| 学号 | 姓名 | 成绩 |", content)
        self.assertIn("| 001 | 张三 | 90 |", content)

        retrieval = chunk["retrievalText"]
        self.assertIn("表1 成绩构成", retrieval)
        self.assertIn("包含列[学号、姓名、成绩]", retrieval)
        self.assertIn("共1行", retrieval)
        self.assertIn("第1行：学号=001，姓名=张三，成绩=90", retrieval)

    def test_cross_page_repeated_header_merges_without_propagation(self):
        header = ["科目", "成绩"]
        result = run_json(payload([
            table_page(12, [{
                "caption": "表1 成绩表",
                "rows": [header, ["数学", "90"]],
                "startsPage": True,
                "endsPage": True,
            }]),
            table_page(13, [{
                "rows": [header, ["英语", "85"]],
                "startsPage": True,
                "endsPage": True,
            }]),
        ]), "--report")
        self.assertEqual(result.returncode, 0, result.stderr)
        document = json.loads(result.stdout)

        self.assertEqual(len(document["chunks"]), 1)
        chunk = document["chunks"][0]
        self.assertEqual(chunk["pageStart"], 12)
        self.assertEqual(chunk["pageEnd"], 13)
        self.assertIn("| 数学 | 90 |", chunk["content"])
        self.assertIn("| 英语 | 85 |", chunk["content"])
        self.assertEqual(chunk["content"].count("| 科目 | 成绩 |"), 1)

        report = document["extractionMetadata"]["tables"][0]
        self.assertTrue(report["crossPageMerged"])
        self.assertFalse(report["headerPropagated"])
        self.assertEqual(report["chunkKeys"], [chunk["chunkKey"]])

    def test_cross_page_without_header_row_propagates_page_header(self):
        result = run_json(payload([
            table_page(12, [{
                "caption": "表2 成绩表",
                "rows": [["科目", "成绩"], ["数学", "90"]],
                "startsPage": True,
                "endsPage": True,
            }]),
            table_page(13, [{
                "rows": [["英语", "85"], ["物理", "78"]],
                "startsPage": True,
                "endsPage": True,
            }]),
        ]), "--report")
        self.assertEqual(result.returncode, 0, result.stderr)
        document = json.loads(result.stdout)

        self.assertEqual(len(document["chunks"]), 1)
        content = document["chunks"][0]["content"]
        self.assertIn("| 数学 | 90 |", content)
        self.assertIn("| 英语 | 85 |", content)
        self.assertIn("| 物理 | 78 |", content)
        # 续表没有重复表头，第一行数据不能被误当成新表头。
        self.assertNotIn("| 英语 | 85 |", content.splitlines()[1])

        report = document["extractionMetadata"]["tables"][0]
        self.assertTrue(report["crossPageMerged"])
        self.assertTrue(report["headerPropagated"])

    def test_distinct_caption_or_non_start_page_is_not_stitched(self):
        cases = {
            "distinct_caption": [{
                "caption": "附表2 另一张表",
                "rows": [["科目", "成绩"], ["英语", "85"]],
                "startsPage": True,
                "endsPage": True,
            }],
            "starts_page_false": [{
                "rows": [["英语", "85"], ["物理", "78"]],
                "startsPage": False,
                "endsPage": True,
            }],
        }
        for name, next_tables in cases.items():
            with self.subTest(name=name):
                result = run_json(payload([
                    table_page(12, [{
                        "caption": "表1 成绩表",
                        "rows": [["科目", "成绩"], ["数学", "90"]],
                        "startsPage": True,
                        "endsPage": True,
                    }]),
                    table_page(13, next_tables),
                ]), "--report")
                self.assertEqual(result.returncode, 0, result.stderr)
                document = json.loads(result.stdout)
                reports = document["extractionMetadata"]["tables"]
                self.assertEqual(len(reports), 2, document)
                self.assertEqual(reports[0]["pageEnd"], 12)
                self.assertFalse(reports[0]["crossPageMerged"])
                self.assertEqual(reports[1]["pageStart"], 13)

    def test_cross_page_distinct_header_is_not_merged_as_continuation_rows(self):
        # 两页都无表名、未知表头：第二页的纯文本表头与第一页不同，说明它是独立新表。
        result = run_json(payload([
            table_page(12, [{"rows": [["科目", "成绩"], ["高数", "90"]]}]),
            table_page(13, [{"rows": [["类别", "学分"], ["必修", "3.5"]]}]),
        ]), "--report")
        self.assertEqual(result.returncode, 0, result.stderr)
        document = json.loads(result.stdout)

        reports = document["extractionMetadata"]["tables"]
        self.assertEqual(len(reports), 2, document)
        self.assertFalse(reports[0]["crossPageMerged"])
        self.assertFalse(reports[1]["crossPageMerged"])
        self.assertEqual((reports[0]["pageStart"], reports[0]["pageEnd"]), (12, 12))
        self.assertEqual((reports[1]["pageStart"], reports[1]["pageEnd"]), (13, 13))

        first, second = document["chunks"]
        self.assertIn("| 高数 | 90 |", first["content"])
        self.assertNotIn("类别", first["content"])
        self.assertNotIn("必修", first["content"])
        # 第二页的“类别/学分”必须保留为第二张表的表头，不能被当成第一张表的数据行吞掉。
        self.assertIn("| 类别 | 学分 |", second["content"])
        self.assertIn("| 必修 | 3.5 |", second["content"])
        self.assertIn("包含列[类别、学分]", second["retrievalText"])
        self.assertIn("类别=必修", second["retrievalText"])

    def test_cross_page_explicit_header_with_distinct_header_is_not_merged(self):
        result = run_json(payload([
            table_page(12, [{"rows": [["科目", "成绩"], ["高数", "90"]]}]),
            table_page(13, [{
                "hasHeader": True,
                "rows": [["类别", "学分"], ["必修", "3.5"]],
            }]),
        ]), "--report")
        self.assertEqual(result.returncode, 0, result.stderr)
        document = json.loads(result.stdout)

        reports = document["extractionMetadata"]["tables"]
        self.assertEqual(len(reports), 2, document)
        self.assertFalse(reports[0]["crossPageMerged"])
        self.assertFalse(reports[1]["crossPageMerged"])
        self.assertEqual(reports[1]["pageStart"], 13)
        self.assertIn("| 类别 | 学分 |", document["chunks"][1]["content"])
        self.assertNotIn("类别", document["chunks"][0]["content"])

    def test_cell_normalization_escaping_and_ragged_warning(self):
        result = run_json(payload([
            table_page(3, [{
                "caption": "表3 特殊单元格",
                "rows": [
                    ["多行", "竖线", "反斜线"],
                    ["第一行\r\n第二行", "a|b", "c\\d"],
                    ["只有一列"],
                    ["x", "y", "z", "w"],
                ],
            }])
        ]), "--report")
        self.assertEqual(result.returncode, 0, result.stderr)
        document = json.loads(result.stdout)
        chunk = document["chunks"][0]

        self.assertIn("| 第一行 第二行 | a\\|b | c\\\\d |", chunk["content"])
        self.assertNotIn("\r", chunk["content"])
        # 短行补空格、长行截断到表头宽度。
        self.assertIn("| 只有一列 |  |  |", chunk["content"])
        self.assertIn("| x | y | z |", chunk["content"])
        self.assertNotIn("| x | y | z | w |", chunk["content"])

        warnings = document["extractionMetadata"]["warnings"]
        ragged = [w for w in warnings if w["code"] == "RAGGED_ROW"]
        self.assertEqual(len(ragged), 2, warnings)
        self.assertEqual({w["expectedColumns"] for w in ragged}, {3})
        self.assertEqual({w["actualColumns"] for w in ragged}, {1, 4})
        self.assertEqual(chunk["contentChecksum"], sha256(chunk["content"]))


class MarkdownInputModeTest(unittest.TestCase):
    def test_headings_page_markers_and_fenced_tables(self):
        markdown = """# 第一章 总则
## 第一节 成绩管理

<!-- page: 5 -->
```text
| a | b |
| --- | --- |
| c | d |
```
| 学号 | 成绩 |
| --- | --- |
| 1 | 90 |
| 2 | 85 |
"""
        result = run_markdown(markdown, "--report")
        self.assertEqual(result.returncode, 0, result.stderr)
        document = json.loads(result.stdout)

        self.assertEqual(len(document["chunks"]), 1, document)
        chunk = document["chunks"][0]
        self.assertEqual(chunk["pageStart"], 5)
        self.assertEqual(chunk["pageEnd"], 5)
        self.assertEqual(chunk["hierarchyPath"], "第一章 总则 > 第一节 成绩管理")
        self.assertNotIn("| a | b |", chunk["content"])
        self.assertNotIn("| c | d |", chunk["content"])
        self.assertIn("| 1 | 90 |", chunk["content"])
        self.assertIn("| 2 | 85 |", chunk["content"])

    def test_headerless_continuation_on_next_page_stitches(self):
        markdown = """<!-- page: 5 -->
| 学号 | 成绩 |
| --- | --- |
| 1 | 90 |

<!-- page: 6 -->
| 2 | 85 |
| 3 | 80 |
"""
        result = run_markdown(markdown, "--report")
        self.assertEqual(result.returncode, 0, result.stderr)
        document = json.loads(result.stdout)

        self.assertEqual(len(document["chunks"]), 1, document)
        chunk = document["chunks"][0]
        self.assertEqual(chunk["pageStart"], 5)
        self.assertEqual(chunk["pageEnd"], 6)
        self.assertIn("| 1 | 90 |", chunk["content"])
        self.assertIn("| 2 | 85 |", chunk["content"])
        self.assertIn("| 3 | 80 |", chunk["content"])

        report = document["extractionMetadata"]["tables"][0]
        self.assertTrue(report["crossPageMerged"])
        self.assertTrue(report["headerPropagated"])

    def test_headerless_continuation_repeating_header_as_first_row_is_not_dropped(self):
        # 第 6 页续表首行恰好与上一页表头相同，但它是数据行，不能被误判为重复表头而丢弃。
        markdown = """<!-- page: 5 -->
| 科目 | 成绩 |
| --- | --- |
| 数学 | 90 |

<!-- page: 6 -->
| 科目 | 成绩 |
| 英语 | 85 |
"""
        result = run_markdown(markdown, "--report")
        self.assertEqual(result.returncode, 0, result.stderr)
        document = json.loads(result.stdout)

        self.assertEqual(len(document["chunks"]), 1, document)
        chunk = document["chunks"][0]
        self.assertEqual((chunk["pageStart"], chunk["pageEnd"]), (5, 6))
        # 表头一次 + 数据行一次，共 2 次；若首行被当重复表头丢弃就只剩 1 次。
        self.assertEqual(chunk["content"].count("| 科目 | 成绩 |"), 2)
        self.assertIn("| 英语 | 85 |", chunk["content"])

        report = document["extractionMetadata"]["tables"][0]
        self.assertTrue(report["crossPageMerged"])
        self.assertTrue(report["headerPropagated"])

    def test_page_marker_inside_fenced_code_is_ignored(self):
        # 围栏内的 <!-- page: 2 --> 不是页面切分点；其中的伪表格也不能被提取。
        markdown = """```text
<!-- page: 2 -->
| a | b |
| --- | --- |
| c | d |
```
| 学号 | 成绩 |
| --- | --- |
| 1 | 90 |
"""
        result = run_markdown(markdown, "--report")
        self.assertEqual(result.returncode, 0, result.stderr)
        document = json.loads(result.stdout)

        self.assertEqual(len(document["chunks"]), 1, document)
        chunk = document["chunks"][0]
        # 页码标记被围栏屏蔽，真实表格仍滞留在第 1 页。
        self.assertEqual((chunk["pageStart"], chunk["pageEnd"]), (1, 1))
        self.assertNotIn("| a | b |", chunk["content"])
        self.assertNotIn("| c | d |", chunk["content"])
        self.assertIn("| 1 | 90 |", chunk["content"])

    def test_table_stops_before_following_fence_opening_line(self):
        # 紧贴表格的 ```text 围栏起始行不能被当成表格数据行吞掉。
        markdown = """| A | B |
| --- | --- |
| 1 | 2 |
```text a|b
| c | d |
```
"""
        result = run_markdown(markdown, "--report")
        self.assertEqual(result.returncode, 0, result.stderr)
        document = json.loads(result.stdout)

        self.assertEqual(len(document["chunks"]), 1, document)
        content = document["chunks"][0]["content"]
        self.assertIn("| 1 | 2 |", content)
        self.assertNotIn("a|b", content)
        self.assertNotIn("| c | d |", content)
        self.assertEqual(content.count("| 1 | 2 |"), 1)

    def test_caption_before_fence_with_separator_is_not_extracted(self):
        markdown = """表1 示例
```text a|b
| --- | --- |
| 示例 | 90 |
```
"""
        result = run_markdown(markdown, "--report")
        self.assertEqual(result.returncode, 0, result.stderr)
        document = json.loads(result.stdout)
        self.assertEqual(document["chunks"], [])

    def test_standalone_headerless_table_emits_missing_header_warning(self):
        result = run_markdown("| 1 | 90 |\n| 2 | 85 |\n", "--report")
        self.assertEqual(result.returncode, 0, result.stderr)
        document = json.loads(result.stdout)

        self.assertEqual(document["chunks"], [])
        warnings = document["extractionMetadata"]["warnings"]
        self.assertEqual([w["code"] for w in warnings], ["MISSING_HEADER"])
        self.assertEqual(warnings[0]["page"], 1)


class ChunkSplittingTest(unittest.TestCase):
    def test_max_rows_per_chunk_repeats_caption_and_header(self):
        rows = [["序号", "分数"]] + [[str(index), str(100 - index)] for index in range(1, 6)]
        result = run_json(payload([
            table_page(7, [{
                "caption": "表5 分段表",
                "rows": rows,
            }])
        ]), "--max-rows-per-chunk", "2")
        self.assertEqual(result.returncode, 0, result.stderr)
        document = json.loads(result.stdout)

        chunks = document["chunks"]
        self.assertEqual(len(chunks), 3)
        self.assertEqual([chunk["chunkKey"] for chunk in chunks],
                         ["table-0001-001", "table-0001-002", "table-0001-003"])
        self.assertEqual(len({chunk["chunkKey"] for chunk in chunks}), 3)

        expected_prefix = [
            "表5 分段表",
            "| 序号 | 分数 |",
            "| --- | --- |",
        ]
        for chunk in chunks:
            self.assertEqual(chunk["chunkRole"], "TABLE")
            self.assertIsNone(chunk["parentChunkKey"])
            self.assertEqual(chunk["content"].splitlines()[:3], expected_prefix)
            self.assertEqual(chunk["content"], chunk["generationContent"])
            self.assertEqual(chunk["contentChecksum"], sha256(chunk["content"]))

        self.assertEqual(chunks[0]["content"].count("\n") + 1, 5)  # 3 行头 + 2 行数据
        self.assertEqual(chunks[1]["content"].count("\n") + 1, 5)
        self.assertEqual(chunks[2]["content"].count("\n") + 1, 4)  # 3 行头 + 1 行数据

    def test_split_chunks_carry_their_own_row_page_range_and_locator(self):
        # 跨页拼接后按行切块：每个分片的页码与定位必须跟随自己的数据行，而不是整表范围。
        result = run_json(payload([
            table_page(12, [{"rows": [["列一", "列二"], ["A", "1"]]}]),
            table_page(13, [{"rows": [["B", "2"]]}]),
        ]), "--max-rows-per-chunk", "1")
        self.assertEqual(result.returncode, 0, result.stderr)
        document = json.loads(result.stdout)

        chunks = document["chunks"]
        self.assertEqual(len(chunks), 2, document)
        first, second = chunks
        self.assertEqual((first["pageStart"], first["pageEnd"]), (12, 12))
        self.assertEqual((second["pageStart"], second["pageEnd"]), (13, 13))
        self.assertIn("第12页", first["sourceLocator"])
        self.assertIn("第13页", second["sourceLocator"])
        self.assertNotIn("12–13", second["sourceLocator"])
        self.assertNotIn("12-13", second["sourceLocator"])
        self.assertIn("| A | 1 |", first["content"])
        self.assertNotIn("| B | 2 |", first["content"])
        self.assertIn("| B | 2 |", second["content"])


class PdfInputModeTest(unittest.TestCase):
    # 伪造 pdfplumber：页面 bbox 固定为 (0, 0, 500, 800)，并记录 gap_lines 的每次 crop。
    # 第一页表格 bbox 上下越界 (0, -10, 500, 820)，用于验证越界表不会产生越界 crop；
    # 第二页表格位于页面下沿之外，用于真实触发一次被 page.bbox 夹取的 crop。
    PDFPLUMBER_STUB = """\
import json
from pathlib import Path


class _Crop:
    def __init__(self, page, bbox):
        page.crop_calls.append([float(value) for value in bbox])
        self.page = page

    def extract_text(self):
        return ""


class _Table:
    def __init__(self, bbox, rows):
        self.bbox = list(bbox)
        self._rows = rows

    def extract(self):
        return [list(row) for row in self._rows]


class _Page:
    def __init__(self, bbox, tables):
        self.bbox = list(bbox)
        self.crop_calls = []
        self._tables = tables

    def find_tables(self):
        return list(self._tables)

    def crop(self, bbox):
        return _Crop(self, bbox)


PAGES = [
    _Page([0, 0, 500, 800], [
        _Table([0, -10, 500, 820], [["列一", "列二"], ["甲", "1"]]),
    ]),
    _Page([0, 0, 500, 800], [
        _Table([0, 900, 500, 1000], [["列三", "列四"], ["乙", "2"]]),
    ]),
]


class _Pdf:
    def __init__(self):
        self.pages = PAGES

    def __enter__(self):
        return self

    def __exit__(self, *exc):
        log = [page.crop_calls for page in PAGES]
        Path(__file__).with_name("crop_log.json").write_text(
            json.dumps(log), encoding="utf-8")
        return False


def open(path):
    return _Pdf()
"""

    def test_gap_crop_is_clamped_to_page_bbox(self):
        with tempfile.TemporaryDirectory() as directory:
            Path(directory, "pdfplumber.py").write_text(
                self.PDFPLUMBER_STUB, encoding="utf-8")
            pdf = Path(directory) / "sample.pdf"
            pdf.write_bytes(b"%PDF-1.4\n")
            environment = dict(os.environ)
            previous = environment.get("PYTHONPATH")
            environment["PYTHONPATH"] = directory + (os.pathsep + previous if previous else "")

            result = run_script(["--input-pdf", str(pdf)], env=environment)
            crop_log = json.loads(
                (Path(directory) / "crop_log.json").read_text(encoding="utf-8"))

        self.assertEqual(result.returncode, 0, result.stderr)
        document = json.loads(result.stdout)
        self.assertEqual(len(document["chunks"]), 2, document)
        self.assertEqual(document["chunks"][0]["pageStart"], 1)
        self.assertEqual(document["chunks"][1]["pageStart"], 2)

        boxes = [box for page_boxes in crop_log for box in page_boxes]
        self.assertTrue(boxes, "应至少记录一次 crop，以证明 gap 裁剪坐标被夹取")
        for box in boxes:
            self.assertGreaterEqual(box[0], 0)
            self.assertGreaterEqual(box[1], 0)
            self.assertLessEqual(box[2], 500)
            self.assertLessEqual(box[3], 800)
        # 第一页表格整体越界，不应产生上下越界的 crop；第二页裁剪必须收束到页面 bbox。
        self.assertEqual(crop_log[0], [])
        self.assertEqual(crop_log[1], [[0.0, 0.0, 500.0, 800.0]])


class ErrorHandlingTest(unittest.TestCase):
    def test_pdf_mode_reports_missing_pdfplumber(self):
        with tempfile.TemporaryDirectory() as directory:
            blocker = Path(directory) / "pdfplumber.py"
            # 即使宿主恰好安装了 pdfplumber，也把该依赖稳定地模拟成缺失。
            blocker.write_text("raise ImportError('pdfplumber blocked for test')\n", encoding="utf-8")
            pdf = Path(directory) / "sample.pdf"
            pdf.write_bytes(b"%PDF-1.4\n")
            environment = dict(os.environ)
            previous = environment.get("PYTHONPATH")
            environment["PYTHONPATH"] = directory + (os.pathsep + previous if previous else "")

            result = run_script(["--input-pdf", str(pdf)], env=environment)

        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(result.stdout, "")
        error = json.loads(result.stderr)
        self.assertEqual(error["error"], "PDFPLUMBER_NOT_INSTALLED")
        self.assertIn("pdfplumber", error["message"])

    def test_invalid_page_numbers_return_invalid_table_input(self):
        for page in (0, True):
            with self.subTest(page=page):
                result = run_json(payload([
                    table_page(page, [{"rows": [["列"], ["值"]]}])
                ]))
                self.assertNotEqual(result.returncode, 0)
                self.assertEqual(result.stdout, "")
                error = json.loads(result.stderr)
                self.assertEqual(error["error"], "INVALID_TABLE_INPUT")

    def test_invalid_markdown_page_marker_returns_invalid_table_input(self):
        result = run_markdown("<!-- page: 0 -->\n| a | b |\n| --- | --- |\n| 1 | 2 |\n")
        self.assertNotEqual(result.returncode, 0)
        self.assertEqual(result.stdout, "")
        error = json.loads(result.stderr)
        self.assertEqual(error["error"], "INVALID_TABLE_INPUT")


if __name__ == "__main__":
    unittest.main()
