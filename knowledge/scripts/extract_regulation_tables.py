#!/usr/bin/env python3
"""离线提取规章表格，标准输出为 StructuredRuleDocument JSON。"""

import argparse
from dataclasses import dataclass, field
from hashlib import sha256
import json
from pathlib import Path
import re
import sys


CAPTION = re.compile(r"^(?:附表|表)\s*[0-9０-９一二三四五六七八九十百]+")
PAGE_MARKER = re.compile(r"\s*<!--\s*page:\s*(\d+)\s*-->\s*", re.IGNORECASE)
HEADING = re.compile(r"^\s{0,3}(#{1,6})\s+(.+?)\s*#*\s*$")
FENCE_BOUNDARY = re.compile(r"^\s*(`{3,}|~{3,})")
SEPARATOR_CELL = re.compile(r":?-+:?")
VALUE_CELL = re.compile(r"(?:\d|[<>]=?|%|—|–|暂无|无|是|否)")


@dataclass
class Fragment:
    page: int
    rows: list[list]
    caption: str = ""
    hierarchy: str | None = None
    clause: str | None = None
    starts_page: bool = True
    ends_page: bool = True
    header_state: str = "unknown"


@dataclass
class Table:
    first: Fragment
    headers: list[str]
    rows: list[list[str]] = field(default_factory=list)
    row_pages: list[int] = field(default_factory=list)
    last: Fragment = field(init=False)
    header_propagated: bool = False

    def __post_init__(self):
        self.last = self.first


def normalize(value):
    if value is None:
        return ""
    return re.sub(r"(?:[ \t]*(?:\r\n?|\n))+[ \t]*", " ", str(value).strip())


def normalize_row(row, width, page, row_number, warnings):
    if len(row) != width:
        warnings.append({
            "code": "RAGGED_ROW",
            "page": page,
            "row": row_number,
            "expectedColumns": width,
            "actualColumns": len(row),
        })
    return [normalize(value) for value in row[:width]] + [""] * max(0, width - len(row))


def json_fragments(payload):
    for page in payload["pages"]:
        tables = page["tables"]
        number = page["page"]
        if not isinstance(number, int) or isinstance(number, bool) or number < 1:
            raise ValueError("page 必须为正整数")
        for index, table in enumerate(tables):
            rows = table["rows"]
            if not isinstance(rows, list) or any(not isinstance(row, list) for row in rows):
                raise ValueError("rows 必须为二维数组")
            has_header = table.get("hasHeader")
            if has_header is not None and not isinstance(has_header, bool):
                raise ValueError("hasHeader 必须为布尔值")
            header_state = "explicit" if has_header is True else "headerless" if has_header is False else "unknown"
            yield Fragment(
                number, rows, normalize(table.get("caption")), page.get("hierarchyPath"), page.get("clauseNo"),
                starts_page=index == 0 and table.get("startsPage", True),
                ends_page=index == len(tables) - 1 and table.get("endsPage", True),
                header_state=header_state,
            )


def markdown_row(line):
    row = line.strip()
    cells, cell = [], []
    index = 1 if row.startswith("|") else 0
    while index < len(row):
        char = row[index]
        if char == "\\" and index + 1 < len(row) and row[index + 1] in "\\|":
            index += 1
            cell.append(row[index])
        elif char == "|":
            cells.append(normalize("".join(cell)))
            cell.clear()
            if index == len(row) - 1:
                return cells
        else:
            cell.append(char)
        index += 1
    return cells + [normalize("".join(cell))]


def markdown_header(lines, index):
    if (index + 1 >= len(lines) or not lines[index].strip()
            or FENCE_BOUNDARY.match(lines[index]) or FENCE_BOUNDARY.match(lines[index + 1])
            or HEADING.match(lines[index]) or HEADING.match(lines[index + 1])):
        return False
    headers = markdown_row(lines[index])
    separators = markdown_row(lines[index + 1])
    return (len(headers) == len(separators)
            and all(SEPARATOR_CELL.fullmatch(cell) for cell in separators)
            and ("|" in lines[index] or "|" in lines[index + 1]))


def table_caption(line):
    candidate = line.strip().strip("*_").strip()
    return candidate if CAPTION.match(candidate) else ""


def _advance_fence(line, fence):
    current = line.strip()
    boundary = FENCE_BOUNDARY.match(current)
    if not boundary:
        return fence, False
    marker = boundary[1]
    if fence is None:
        return marker, True
    if marker[0] == fence[0] and len(marker) >= len(fence) and current == marker:
        return None, True
    return fence, True


def markdown_page(lines, page, headings):
    index = 0
    seen_content = False
    fence = None
    while index < len(lines):
        next_fence, is_fence = _advance_fence(lines[index], fence)
        if is_fence:
            fence = next_fence
            seen_content = True
            index += 1
            continue
        if fence is not None:
            index += 1
            continue
        heading = HEADING.match(lines[index])
        if heading and not table_caption(heading[2]):
            level = len(heading[1])
            for nested in [key for key in headings if key >= level]:
                del headings[nested]
            headings[level] = heading[2]
            seen_content = True
            index += 1
            continue
        current = lines[index].strip()
        caption = table_caption(heading[2] if heading else current)
        header_index = index + 1 if caption else index
        has_header = markdown_header(lines, header_index)
        headerless = (not seen_content and not caption and current.startswith("|") and current.endswith("|"))
        if has_header or headerless:
            rows = [markdown_row(lines[header_index])]
            end = header_index + (2 if has_header else 1)
            while (end < len(lines)
                   and not FENCE_BOUNDARY.match(lines[end])
                   and not HEADING.match(lines[end])
                   and not markdown_header(lines, end)
                   and ("|" in lines[end] if has_header else lines[end].strip().startswith("|"))):
                rows.append(markdown_row(lines[end]))
                end += 1
            hierarchy = " > ".join(headings.values()) or None
            yield Fragment(page, rows, caption, hierarchy, starts_page=not seen_content,
                           ends_page=not any(line.strip() for line in lines[end:]),
                           header_state="explicit" if has_header else "headerless")
            seen_content = True
            index = end
            continue
        seen_content = seen_content or bool(current)
        index += 1


def markdown_fragments(markdown):
    page, page_lines, headings, fence = 1, [], {}, None
    for line in markdown.splitlines():
        next_fence, is_fence = _advance_fence(line, fence)
        if fence is None and not is_fence:
            marker = PAGE_MARKER.fullmatch(line)
            if marker:
                yield from markdown_page(page_lines, page, headings)
                page, page_lines = int(marker[1]), []
                if page < 1:
                    raise ValueError("page 必须为正整数")
                continue
        fence = next_fence
        page_lines.append(line)
    yield from markdown_page(page_lines, page, headings)


def pdf_fragments(path, pdfplumber):
    def gap_lines(page, top, bottom):
        top = max(page.bbox[1], top)
        bottom = min(page.bbox[3], bottom)
        if bottom <= top:
            return []
        text = page.crop((page.bbox[0], top, page.bbox[2], bottom)).extract_text() or ""
        return [line.strip() for line in text.splitlines()
                if line.strip() and not line.strip().isdigit()]

    with pdfplumber.open(path) as pdf:
        for number, page in enumerate(pdf.pages, start=1):
            tables = sorted(page.find_tables(), key=lambda table: (table.bbox[1], table.bbox[0]))
            previous_bottom = page.bbox[1]
            for index, table in enumerate(tables):
                preceding = gap_lines(page, previous_bottom, table.bbox[1])
                caption = table_caption(preceding[-1]) if preceding else ""
                last = index == len(tables) - 1
                yield Fragment(number, table.extract(), caption,
                               starts_page=index == 0 and not preceding,
                               ends_page=last and not gap_lines(page, table.bbox[3], page.bbox[3]))
                previous_bottom = table.bbox[3]


def _looks_like_new_header(previous, rows):
    if len(rows) < 2 or not previous.rows:
        return False
    first_row = [normalize(cell) for cell in rows[0]]
    second_row = [normalize(cell) for cell in rows[1]]
    prev_has_values = any(any(VALUE_CELL.search(cell) for cell in row) for row in previous.rows)
    second_has_values = any(VALUE_CELL.search(cell) for cell in second_row)
    first_has_values = any(VALUE_CELL.search(cell) for cell in first_row)
    # 前表与本片段第 2 行含数值或状态值特征，而首行全为纯文本列名时，说明是独立新表而非续行。
    return prev_has_values and second_has_values and not first_has_values


def stitch(fragments, warnings):
    logical = []
    for fragment in fragments:
        if not fragment.rows or not fragment.rows[0]:
            warnings.append({"code": "MISSING_HEADER", "page": fragment.page})
            continue
        first_row = [normalize(cell) for cell in fragment.rows[0]]
        previous = logical[-1] if logical else None
        # 同页相邻表格和带独立表名的表格不能因列数相同而拼接。
        adjacent_candidate = (previous is not None and previous.last.page + 1 == fragment.page
                              and previous.last.ends_page and fragment.starts_page
                              and not fragment.caption and len(previous.headers) == len(first_row))
        if fragment.header_state == "explicit":
            continuation = adjacent_candidate and previous.headers == first_row
            repeated = continuation
        elif fragment.header_state == "headerless":
            if not adjacent_candidate:
                warnings.append({"code": "MISSING_HEADER", "page": fragment.page})
                continue
            continuation = True
            repeated = False
        else:
            repeated = adjacent_candidate and previous.headers == first_row
            continuation = adjacent_candidate and (repeated or not _looks_like_new_header(previous, fragment.rows))

        if continuation:
            table = previous
            table.last = fragment
            table.header_propagated |= not repeated
        else:
            table = Table(fragment, first_row)
            logical.append(table)
        offset = 0 if continuation and not repeated else 1
        for index, row in enumerate(fragment.rows[offset:], start=offset):
            table.rows.append(normalize_row(row, len(table.headers), fragment.page, index + 1, warnings))
            table.row_pages.append(fragment.page)
    return logical


def render_row(cells):
    escaped = [cell.replace("\\", "\\\\").replace("|", "\\|") for cell in cells]
    return "| " + " | ".join(escaped) + " |"


def build_chunk(table, table_number, split, rows, row_pages, index):
    first = table.first
    caption = first.caption
    hierarchy = normalize(first.hierarchy)
    lines = ([caption] if caption else []) + [render_row(table.headers), render_row(["---"] * len(table.headers))]
    lines.extend(render_row(row) for row in rows)
    content = "\n".join(lines)
    name = caption or "规章表格"
    context = f"（{hierarchy}）" if hierarchy else ""
    columns = "、".join(table.headers)
    summary = [f"{name}{context}：包含列[{columns}]；共{len(rows)}行"]
    for row_number, row in enumerate(rows, start=1):
        values = "，".join(f"{header}={value}" for header, value in zip(table.headers, row))
        summary.append(f"第{row_number}行：{values}")
    page_start = min(row_pages) if row_pages else first.page
    page_end = max(row_pages) if row_pages else table.last.page
    page_range = str(page_start) if page_start == page_end else f"{page_start}–{page_end}"
    return {
        "chunkKey": f"table-{table_number:04d}-{split:03d}",
        "parentChunkKey": None,
        "chunkRole": "TABLE",
        "chunkIndex": index,
        "partTitle": None,
        "chapterTitle": None,
        "sectionTitle": caption or None,
        "clauseNo": first.clause,
        "hierarchyPath": hierarchy or None,
        "pageStart": page_start,
        "pageEnd": page_end,
        "sourceLocator": f"第{page_range}页，{caption or f'表格{table_number}'}，分片{split}",
        "content": content,
        "contentChecksum": sha256(content.encode("utf-8")).hexdigest(),
        "lexicalTokens": "",
        "retrievalText": "；".join(summary) + "。",
        "generationContent": content,
    }


def build_document(path, source_bytes, metadata, fragments, max_rows, report):
    warnings = []
    tables = stitch(fragments, warnings)
    chunks, table_reports = [], []
    for table_number, table in enumerate(tables, start=1):
        first_index = len(chunks)
        # 每个分片都重复表头，保证独立召回后仍能解释每个单元格，且页码精准对应当前分片的数据行。
        for split, start in enumerate(range(0, max(1, len(table.rows)), max_rows), start=1):
            chunks.append(build_chunk(
                table,
                table_number,
                split,
                table.rows[start:start + max_rows],
                table.row_pages[start:start + max_rows],
                len(chunks),
            ))
        table_reports.append({
            "caption": table.first.caption,
            "pageStart": table.first.page,
            "pageEnd": table.last.page,
            "crossPageMerged": table.first.page != table.last.page,
            "headerPropagated": table.header_propagated,
            "chunkKeys": [chunk["chunkKey"] for chunk in chunks[first_index:]],
        })

    defaults = {
        "docFamilyId": path.stem,
        "docVersion": "1",
        "title": path.stem,
        "sourceType": "REGULATION",
        "knowledgeScope": "ACADEMIC_RULES",
        "applicableCohorts": ["ALL"],
        "effectiveStatus": "DRAFT",
        "sourceFileName": path.name,
        "sourceSha256": sha256(source_bytes).hexdigest(),
        "chunkingVersion": "dual-view-table-v1",
    }
    document = {"schemaVersion": 1, **{key: metadata.get(key, default) for key, default in defaults.items()},
                "chunks": chunks}
    if report:
        document["extractionMetadata"] = {"tables": table_reports, "warnings": warnings}
    return document


def error(code, message):
    print(json.dumps({"error": code, "message": message}, ensure_ascii=False), file=sys.stderr)
    return 1


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    inputs = parser.add_mutually_exclusive_group(required=True)
    inputs.add_argument("--input-json", type=Path, help="结构化页面与单元格 JSON")
    inputs.add_argument("--input-markdown", type=Path, help="带 GFM 表和可选页码标记的 UTF-8 Markdown")
    inputs.add_argument("--input-pdf", type=Path, help="带可识别表格的 PDF，需要安装 pdfplumber")
    parser.add_argument("--max-rows-per-chunk", type=int, default=40, help="每片最多的数据行数（默认 40）")
    parser.add_argument("--report", action="store_true", help="在 JSON 顶层附加拼接与行宽警告")
    args = parser.parse_args()
    if args.max_rows_per_chunk < 1:
        parser.error("--max-rows-per-chunk 必须为正整数")
    if args.input_pdf:
        try:
            import pdfplumber
        except ImportError:
            return error("PDFPLUMBER_NOT_INSTALLED", "PDF 模式需要 pdfplumber；JSON 和 Markdown 模式可直接使用。")

    path = args.input_json or args.input_markdown or args.input_pdf
    try:
        source_bytes = path.read_bytes()
        metadata = {}
        if args.input_json:
            payload = json.loads(source_bytes.decode("utf-8-sig"))
            metadata, fragments = payload.get("document", {}), json_fragments(payload)
        elif args.input_markdown:
            fragments = markdown_fragments(source_bytes.decode("utf-8-sig"))
        else:
            fragments = pdf_fragments(path, pdfplumber)
        document = build_document(path, source_bytes, metadata, fragments, args.max_rows_per_chunk, args.report)
        print(json.dumps(document, ensure_ascii=False, indent=2))
    except (OSError, AttributeError, KeyError, TypeError, ValueError) as exc:
        return error("INVALID_TABLE_INPUT", str(exc))
    return 0


if __name__ == "__main__":
    sys.exit(main())
