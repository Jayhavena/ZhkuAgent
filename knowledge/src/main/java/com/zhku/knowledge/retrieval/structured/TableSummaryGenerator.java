package com.zhku.knowledge.retrieval.structured;

import com.zhku.knowledge.retrieval.structured.StructuredRuleDocument.ChunkRole;
import com.zhku.knowledge.retrieval.structured.StructuredRuleDocument.StructuredRuleChunk;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Objects;
import java.util.StringJoiner;
import java.util.regex.Pattern;

/** 确定性构造表格的检索摘要和可引用原文。 */
public final class TableSummaryGenerator {
    private static final Pattern CELL_LINE_BREAK = Pattern.compile("(?:[ \\t]*(?:\\r\\n?|\\n))+[ \\t]*");
    private static final Pattern SEPARATOR_CELL = Pattern.compile(":?-+:?");

    private TableSummaryGenerator() {
    }

    public record MarkdownTable(String caption, List<String> headers, List<List<String>> rows) {
        public MarkdownTable {
            caption = normalizeCell(caption);
            headers = headers.stream().map(TableSummaryGenerator::normalizeCell).toList();
            if (headers.isEmpty()) {
                throw new IllegalArgumentException("表格至少需要一列表头");
            }
            int width = headers.size();
            rows = rows.stream().map(row -> normalizeRow(row, width)).toList();
        }
    }

    /** 接受一个 GFM 表块及可选的单行表名，保留转义竖线对应的单元格原值。 */
    public static MarkdownTable parseMarkdownTable(String markdownTable) {
        List<String> lines = Objects.requireNonNull(markdownTable, "表格不能为空").strip().lines().toList();
        int headerIndex = lines.size() >= 2 && isSeparator(lines.get(1)) ? 0 : 1;
        int separatorIndex = headerIndex + 1;
        if (lines.size() <= separatorIndex || !isSeparator(lines.get(separatorIndex))) {
            throw new IllegalArgumentException("缺少 Markdown 表格分隔行");
        }
        List<String> headers = parseRow(lines.get(headerIndex));
        if (headers.size() != parseRow(lines.get(separatorIndex)).size()) {
            throw new IllegalArgumentException("表头与 Markdown 分隔行列数不一致");
        }
        List<List<String>> rows = lines.subList(separatorIndex + 1, lines.size()).stream()
                .map(TableSummaryGenerator::parseRow).toList();
        return new MarkdownTable(headerIndex == 0 ? null : lines.getFirst(), headers, rows);
    }

    public static String renderMarkdownTable(String caption, List<String> headers, List<List<String>> rows) {
        return renderMarkdownTable(new MarkdownTable(caption, headers, rows));
    }

    public static String renderMarkdownTable(MarkdownTable table) {
        StringJoiner lines = new StringJoiner("\n");
        if (!table.caption().isEmpty()) {
            lines.add(table.caption());
        }
        lines.add(renderRow(table.headers()));
        lines.add(renderRow(Collections.nCopies(table.headers().size(), "---")));
        table.rows().forEach(row -> lines.add(renderRow(row)));
        return lines.toString();
    }

    public static String generateRetrievalText(String caption, String hierarchyPath, List<String> headers,
                                               List<List<String>> rows) {
        return generateRetrievalText(hierarchyPath, new MarkdownTable(caption, headers, rows));
    }

    public static String generateFromMarkdown(String caption, String hierarchyPath, String markdownTable) {
        MarkdownTable parsed = parseMarkdownTable(markdownTable);
        return generateRetrievalText(caption == null || caption.isBlank() ? parsed.caption() : caption,
                hierarchyPath, parsed.headers(), parsed.rows());
    }

    private static String generateRetrievalText(String hierarchyPath, MarkdownTable table) {
        StringBuilder summary = new StringBuilder(table.caption().isEmpty() ? "规章表格" : table.caption());
        if (hierarchyPath != null && !hierarchyPath.isBlank()) {
            summary.append("（").append(normalizeCell(hierarchyPath)).append("）");
        }
        summary.append("：包含列[").append(String.join("、", table.headers())).append("]；共")
                .append(table.rows().size()).append("行");
        for (int index = 0; index < table.rows().size(); index++) {
            List<String> row = table.rows().get(index);
            StringJoiner cells = new StringJoiner("，");
            for (int column = 0; column < row.size(); column++) {
                cells.add(table.headers().get(column) + "=" + row.get(column));
            }
            summary.append("；第").append(index + 1).append("行：").append(cells);
        }
        return summary.append("。").toString();
    }

    public static StructuredRuleChunk buildTableChunk(String chunkKey, int chunkIndex, String sectionTitle,
                                                      String clauseNo, String hierarchyPath, Integer pageStart,
                                                      Integer pageEnd, String sourceLocator, MarkdownTable table) {
        String content = renderMarkdownTable(table);
        String retrievalText = generateRetrievalText(hierarchyPath, table);
        // 摘要只用于召回。生成和引用共用同一 Markdown 原文及校验和。
        return new StructuredRuleChunk(chunkKey, null, ChunkRole.TABLE, chunkIndex, null, null, sectionTitle, clauseNo,
                hierarchyPath, pageStart, pageEnd, sourceLocator, content, StructuredRuleChunker.sha256(content),
                lexicalTokens(hierarchyPath, retrievalText, content), retrievalText, content);
    }

    static String lexicalTokens(String hierarchyPath, String retrievalText, String content) {
        return AcademicLexicalTokenizer.toIndexableTokens(
                Objects.toString(hierarchyPath, "") + "\n" + retrievalText + "\n" + content);
    }

    private static String normalizeCell(String cell) {
        return cell == null ? "" : CELL_LINE_BREAK.matcher(cell.strip()).replaceAll(" ");
    }

    private static List<String> normalizeRow(List<String> row, int width) {
        List<String> cells = new ArrayList<>(width);
        for (int index = 0; index < width; index++) {
            cells.add(index < row.size() ? normalizeCell(row.get(index)) : "");
        }
        return List.copyOf(cells);
    }

    private static boolean isSeparator(String line) {
        return (line.contains("|") || SEPARATOR_CELL.matcher(line.strip()).matches())
                && parseRow(line).stream().allMatch(cell -> SEPARATOR_CELL.matcher(cell).matches());
    }

    private static String renderRow(List<String> cells) {
        StringJoiner row = new StringJoiner(" | ", "| ", " |");
        for (String cell : cells) {
            row.add(cell.replace("\\", "\\\\").replace("|", "\\|"));
        }
        return row.toString();
    }

    private static List<String> parseRow(String line) {
        String row = line.strip();
        int start = row.startsWith("|") ? 1 : 0;
        List<String> cells = new ArrayList<>();
        StringBuilder cell = new StringBuilder();
        for (int index = start; index < row.length(); index++) {
            char character = row.charAt(index);
            if (character == '\\' && index + 1 < row.length()
                    && (row.charAt(index + 1) == '|' || row.charAt(index + 1) == '\\')) {
                cell.append(row.charAt(++index));
            } else if (character == '|') {
                cells.add(normalizeCell(cell.toString()));
                cell.setLength(0);
                if (index == row.length() - 1) {
                    return cells;
                }
            } else {
                cell.append(character);
            }
        }
        cells.add(normalizeCell(cell.toString()));
        return cells;
    }
}
