#!/usr/bin/env python3
"""使用本机 HTTP 和隔离文件验证续评、盲评、锁定与报告。"""

import hashlib
from html.parser import HTMLParser
import json
from pathlib import Path
from tempfile import TemporaryDirectory
from threading import Thread
from urllib.error import HTTPError
from urllib.request import Request, urlopen

from server import OUTPUT, make_server


class Page(HTMLParser):
    def __init__(self):
        super().__init__()
        self.scripts = 0

    def handle_starttag(self, tag, attrs):
        if tag == "script":
            self.scripts += 1


def exercise(base, directory):
    def request(path, data=None, expected=200):
        body = None if data is None else json.dumps(data).encode()
        req = Request(base + path, data=body, headers={"Content-Type": "application/json"})
        try:
            with urlopen(req, timeout=5) as response:
                assert response.status == expected
                payload = response.read()
                return json.loads(payload) if response.headers.get_content_type() == "application/json" else payload
        except HTTPError as error:
            assert error.code == expected, (error.code, error.read())

    page = Page()
    page.feed(request("/").decode())
    page.close()
    assert page.scripts == 1
    queues = request("/api/queues")["queues"]
    assert [q["total"] for q in queues[1:]] == [18, 16, 34, 25]
    first = request("/api/items?queue=3a")["items"][0]
    assert first["evidence"] and first["citations"]
    assert not {"jury", "machine", "comparison", "mapping"}.intersection(first)
    decision = {"id": first["id"], "rating": "PASS", "note": "临时冒烟评分"}
    request("/api/decisions?queue=3a", decision)
    request("/api/decisions?queue=3a", {**decision, "note": "更新冒烟评分"})
    saved = request("/api/items?queue=3a")["items"][0]
    assert "machine" in saved["comparison"] and saved["decision"]["note"] == "更新冒烟评分"
    assert len((directory / "decisions_3a.jsonl").read_text().splitlines()) == 1
    assert request("/api/queues")["queues"][1]["done"] == 1
    request("/api/lock?queue=3a", {}, expected=400)
    options = request("/api/items?queue=3c")["items"]
    for row in options:
        assert "mapping" not in row and list(row["options"]) == ["A", "B", "C"]
        data = {"id": row["id"], "ratings": {"A": "PASS", "B": "FAIL", "C": "UNJUDGEABLE"}, "best": "A"}
        request("/api/decisions?queue=3c", data)
    locked = request("/api/lock?queue=3c", {})
    assert locked["goldCount"] == 0 and "DRAFT_AUDIT_ONLY" in locked["badge"]
    assert locked["sha256"] == hashlib.sha256((directory / "decisions_3c.jsonl").read_bytes()).hexdigest()
    assert all(set(row["mapping"].values()) == {"V0", "V1", "V2"} for row in locked["rows"])
    assert sum(row["wins"] for row in locked["versions"].values()) == 16
    assert request("/api/items?queue=3c")["report"] == locked
    assert (directory / "report_3c.md").is_file()
    request("/api/decisions?queue=3c", data, expected=403)

    priority = request("/api/items?queue=priority")["items"]
    if request("/api/queues")["triageMode"] == "OFFLINE_NO_JURY":
        assert {row["caseId"] for row in priority} == {"S03", "S08", "X07"}
        for row in priority:
            request("/api/decisions?queue=priority", {"id": row["id"], "rating": "FAIL",
                    "tags": {"answer": ["CITATION_MISMATCH"]}})
        result = request("/api/lock?queue=priority", {})
        assert result["calibration"]["A"]["TNR"] is None and result["calibration"]["A"]["binary"] == 0
        assert result["calibration"]["A"]["excluded"] == 3


def main():
    with TemporaryDirectory(prefix="review_smoke_", dir=OUTPUT) as temporary:
        with make_server(0, Path(temporary)) as server:
            worker = Thread(target=server.serve_forever, daemon=True)
            worker.start()
            try:
                exercise(f"http://127.0.0.1:{server.server_port}", Path(temporary))
            finally:
                server.shutdown()
                worker.join()
    print("HTTP 冒烟通过，临时决策和报告已清理。")


if __name__ == "__main__":
    main()
