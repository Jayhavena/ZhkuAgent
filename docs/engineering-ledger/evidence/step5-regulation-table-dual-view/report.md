# Step 5 规章表格双视图实证复盘

- **提取层**：`test_extract_regulation_tables.py` `20/20` 通过，覆盖 JSON/Markdown 跨页续表合并与独立同宽异表头隔离（含 `hasHeader` 显式区分及无表头续页首行同文保留）、`--max-rows-per-chunk` 逐片精准 `pageStart`/`pageEnd`、围栏内页标记与表后围栏隔离（含表题前瞻围栏拦截）、PDF 缺省报错及 `page.bbox` 裁剪边界。
- **检索与生成层**：Java 定向离线 4 类 `48/48` 通过（`TableDualViewAndPackingTest` 11、`TableSpanPackingAndCitationTest` 10、`EmbeddingTextFormatterAndSpanInvariantTest` 8、`PassageSpanIndexerTest` 19），验证摘要向量输入、原文与 `generationContent` 一致性及 SHA-256 校验和契约、`retrieval_text_sha256` 漂移拦截与复用隔离、跨 CRLF/增补字符 `𠮷` 整行 UTF-16 引文、紧预算保留表头/普通多句脚注以及空表跨空行连续合并达到 `MIN_QUOTE_CHARS`。
- **PG16 临时库与全量离线门禁**：一次性 `pgvector:0.8.6-pg16-bookworm` 6 类 `27/27` 通过（`TableDualViewRetrievalTempDbTest` 4、`RuleHybridRetrievalTempDbTest` 4、`StructuredLexicalTokenProtectionTempDbTest` 14、`JdbcAtomicPublishAndIndexingTempDbTest` 3、`KnowledgeSchemaTest` 1、`RetrievalSchemaTest` 1，全量 `cleanupConfirmed=true`）；末轮 3 项最小修复后复验 `TableDualViewRetrievalTempDbTest` `4/4` 通过（`cleanupConfirmed=true`，含 `V32` `ck_knowledge_chunk_generation_matches_content` 与原地摘要更新漂移/新版本拒复用测试），洁净默认离线全门禁 `42 + 1,903 = 1,945`（基线 `b498c4f5` `1,921`）与核心 `348/21` 全过。
- **Codex 审查裁决**：首轮 6 项发现全部采纳修复；复核 4 项采纳 3 项（表题前瞻围栏拦截、多句脚注整行保留、空表跨空行连续合并），驳回 1 项（无 `hasHeader` 标注纯文本二维表跨页二义性强拒会破坏已定 JSON `header_propagated` 契约，保留显式 `hasHeader` 并在 ADR-028 §5 记录复议条件）。
- **未验证边界**：真实规章 PDF 文件提取（`REAL_PDF_EXTRACTION`）与公网 Embedding/Rerank/生成模型在线准确率及延迟（`PENDING_ONLINE_EVAL`）均未运行。

## 复现命令

在仓库根目录运行。

```bash
python3 -m unittest discover -s knowledge/scripts/tests -p "test_extract_regulation_tables.py" -v
mvn -B -pl knowledge -am clean test
python3 knowledge/scripts/verify_core_regression.py --reports knowledge/target/surefire-reports --summary target/core-regression-summary.json
python3 knowledge/scripts/verify_offline_gate.py --agent-runtime-reports agent-runtime/target/surefire-reports --knowledge-reports knowledge/target/surefire-reports --min-agent-runtime 42 --min-knowledge 1700 --summary target/offline-gate-summary.json
python3 knowledge/scripts/run_tempdb_suite.py --classes TableDualViewRetrievalTempDbTest,RuleHybridRetrievalTempDbTest,StructuredLexicalTokenProtectionTempDbTest,JdbcAtomicPublishAndIndexingTempDbTest,KnowledgeSchemaTest,RetrievalSchemaTest

python3 - <<'PY'
import hashlib
import json
from pathlib import Path
import subprocess
import sys
import tempfile

script = "knowledge/scripts/extract_regulation_tables.py"
base = [sys.executable, script]
subprocess.run(base + ["--help"], check=True)
fixtures = json.loads(Path("docs/engineering-ledger/evidence/step5-regulation-table-dual-view/cases.json").read_text())
json_case, md_case, pdf_case, _ = fixtures["cases"]
with tempfile.TemporaryDirectory() as directory:
    folder = Path(directory)
    source = folder / "table.json"
    source.write_text(json.dumps(json_case["input"], ensure_ascii=False), encoding="utf-8")
    args = base + ["--input-json", str(source), "--report", "--max-rows-per-chunk", "1"]
    output = subprocess.check_output(args)
    assert output == subprocess.check_output(args)
    doc = json.loads(output)
    report = doc["extractionMetadata"]
    expected = json_case["observed"]
    assert len(doc["chunks"]) == expected["chunk_count"]
    assert len(report["tables"]) == expected["logical_table_count"]
    assert [warning["code"] for warning in report["warnings"]] == expected["warnings"]
    merged, named = report["tables"]
    assert [merged["pageStart"], merged["pageEnd"]] == expected["merged_page_range"]
    assert merged["crossPageMerged"] and merged["headerPropagated"] and not named["crossPageMerged"]
    for chunk in doc["chunks"]:
        assert "| 百分制成绩 | 等级 | 课程绩点 |\n| --- | --- | --- |" in chunk["content"]
        assert chunk["generationContent"] == chunk["content"]
        assert chunk["contentChecksum"] == hashlib.sha256(chunk["content"].encode()).hexdigest()
    assert "A\\|优秀 （含）" in doc["chunks"][0]["generationContent"]
    assert "等级=A|优秀 （含）" in doc["chunks"][0]["retrievalText"]
    source = folder / "table.md"
    source.write_text(md_case["input"], encoding="utf-8")
    doc = json.loads(subprocess.check_output(base + ["--input-markdown", str(source), "--report"]))
    chunk, = doc["chunks"]
    table, = doc["extractionMetadata"]["tables"]
    assert chunk["hierarchyPath"] == "考核"
    assert chunk["retrievalText"].endswith(md_case["observed"]["summary_tail"])
    assert [table["pageStart"], table["pageEnd"]] == md_case["observed"]["merged_page_range"]
    assert table["crossPageMerged"] and table["headerPropagated"]
    pdf = subprocess.run([sys.executable, "-S", script, "--input-pdf", str(folder / "missing.pdf")],
                         capture_output=True, check=False)
    assert pdf.returncode == pdf_case["observed"]["exit_code"] and not pdf.stdout
    assert json.loads(pdf.stderr)["error"] == pdf_case["observed"]["stderr_error"]
PY
```
