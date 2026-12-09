#!/usr/bin/env python3
"""通用单文件盲审模式（GenericReviewStore & HTTP API）单元测试。"""

from __future__ import annotations

import json
import sys
import unittest
from pathlib import Path
from tempfile import TemporaryDirectory
from threading import Thread

BATCH_DIR = Path(__file__).resolve().parents[1]
REVIEW_UI_DIR = BATCH_DIR / "review_ui"
JURY_DIR = BATCH_DIR / "jury"
AUDIT_DIR = BATCH_DIR / "audit_fixes"
P0_DIR = BATCH_DIR / "p0"

for path in (str(REVIEW_UI_DIR), str(JURY_DIR), str(AUDIT_DIR)):
    if path not in sys.path:
        sys.path.insert(0, path)

import server  # noqa: E402
import smoke_review  # noqa: E402


class GenericReviewUiTest(unittest.TestCase):
    def test_end_to_end_http_blind_review_on_p0_5_synthetic_negatives(self) -> None:
        neg_path = P0_DIR / "p0_5_synthetic_negatives.jsonl"
        with TemporaryDirectory(prefix="test_review_ui_generic_") as temporary:
            temp_dir = Path(temporary)
            with server.make_server(0, temp_dir, mode="generic", input_path=neg_path) as httpd:
                worker = Thread(target=httpd.serve_forever, daemon=True)
                worker.start()
                try:
                    locked = smoke_review.exercise_generic(
                        f"http://127.0.0.1:{httpd.server_port}",
                        temp_dir,
                        neg_path,
                    )
                finally:
                    httpd.shutdown()
                    worker.join()
        self.assertEqual(locked["queue"], "generic")
        self.assertEqual(locked["genericCalibration"]["goldCount"], 8)

    def test_store_validation_and_evidence_normalization(self) -> None:
        with TemporaryDirectory(prefix="test_generic_store_") as temporary:
            temp_dir = Path(temporary)

            with self.assertRaises(FileNotFoundError):
                server.GenericReviewStore(temp_dir / "missing.jsonl", temp_dir / "out")

            empty_file = temp_dir / "empty.jsonl"
            empty_file.write_text("\n  \n", encoding="utf-8")
            with self.assertRaisesRegex(ValueError, "为空"):
                server.GenericReviewStore(empty_file, temp_dir / "out")

            dup_file = temp_dir / "dup.jsonl"
            dup_row = {"caseId": "C1", "question": "q", "candidateAnswer": "a", "referenceClause": "一条。二条。"}
            dup_file.write_text(
                json.dumps(dup_row, ensure_ascii=False) + "\n" + json.dumps(dup_row, ensure_ascii=False) + "\n",
                encoding="utf-8",
            )
            with self.assertRaisesRegex(ValueError, "重复的题目"):
                server.GenericReviewStore(dup_file, temp_dir / "out")

            plain_file = temp_dir / "plain.jsonl"
            rows = [
                {
                    "caseId": "PLAIN-01",
                    "question": "问题一",
                    "candidateAnswer": "答复一",
                    "referenceClause": "第一句。第二句！",
                    "expectedDecision": "PASS",
                    "expectedLabels": [],
                },
                {
                    "id": "EVID-02",
                    "query": "问题二",
                    "answer": "答复二",
                    "evidence": [
                        "纯文本证据一句；二句。",
                        {"chunkId": "c-2", "hierarchyPath": "办法 > 第一条", "sourceLocator": "L2", "text": "第三句。"},
                    ],
                },
            ]
            plain_file.write_text(
                "".join(json.dumps(r, ensure_ascii=False) + "\n" for r in rows),
                encoding="utf-8",
            )
            store = server.GenericReviewStore(plain_file, temp_dir / "out")
            public = store.public_items()["items"]
            self.assertEqual(len(public), 2)
            self.assertEqual(public[0]["evidence"][0]["sentences"], ["第一句。", "第二句！"])
            self.assertNotIn("expectedDecision", public[0])
            self.assertEqual(public[1]["evidence"][0]["sentences"], ["纯文本证据一句；", "二句。"])
            self.assertEqual(public[1]["evidence"][1]["chunkId"], "c-2")
            self.assertEqual(public[1]["evidence"][1]["sentences"], ["第三句。"])


if __name__ == "__main__":
    unittest.main()
