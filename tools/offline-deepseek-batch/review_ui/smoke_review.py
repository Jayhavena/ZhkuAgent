#!/usr/bin/env python3
"""使用本机 HTTP 和隔离文件验证续评、盲评、锁定与报告。"""

import argparse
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


def make_requester(base):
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
            return None
    return request


def exercise(base, directory):
    request = make_requester(base)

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


def exercise_generic(base, directory, input_path):
    request = make_requester(base)
    raw_rows = [json.loads(line) for line in Path(input_path).read_text(encoding="utf-8").splitlines() if line.strip()]
    expected_count = len(raw_rows)
    gold_by_case_id = {row["caseId"]: row for row in raw_rows}

    html = request("/").decode()
    page = Page()
    page.feed(html)
    page.close()
    assert page.scripts == 1, f"expected 1 script tag, got {page.scripts}"
    assert "max-width:620px" in html and "GENERIC_SINGLE_FILE" in html

    catalog = request("/api/queues")
    assert catalog["triageMode"] == "GENERIC_SINGLE_FILE"
    assert len(catalog["queues"]) == 1
    assert catalog["queues"][0]["id"] == "generic"
    assert catalog["queues"][0]["total"] == expected_count
    assert len(catalog["tags"]) == 8
    assert len(catalog["outcomes"]) == 5

    items_payload = request("/api/items?queue=generic")
    items = items_payload["items"]
    assert items_payload["report"] is None
    assert len(items) == expected_count
    serialized = json.dumps(items, ensure_ascii=False)
    for item in items:
        assert item["kind"] == "generic"
        assert item["evidence"] and item["answer"]
        assert not {"expectedDecision", "expectedLabels", "expectedOutcome", "rationale"}.intersection(item)
    for row in raw_rows:
        if row.get("rationale"):
            assert row["rationale"] not in serialized, f"rationale leaked before lock: {row['caseId']}"

    # 校验非法旧标签、非法终态以及未完成全部审阅前的提前锁定均被拒绝。
    first = items[0]
    request("/api/decisions?queue=generic", {
        "id": first["id"],
        "rating": "FAIL",
        "tags": {"answer": ["WRONG_RULE_VERSION"]},
    }, expected=400)
    request("/api/decisions?queue=generic", {
        "id": first["id"],
        "rating": "FAIL",
        "outcome": "INVALID_OUTCOME",
        "tags": {"answer": ["POLARITY_INVERSION"]},
    }, expected=400)
    request("/api/lock?queue=generic", {}, expected=400)

    # 重复保存第一题验证幂等覆盖。
    first_gold = gold_by_case_id[first["caseId"]]
    first_decision = {
        "id": first["id"],
        "rating": first_gold["expectedDecision"],
        "tags": {"answer": first_gold["expectedLabels"]},
        "note": "首次保存",
    }
    request("/api/decisions?queue=generic", first_decision)
    request("/api/decisions?queue=generic", {
        **first_decision,
        "outcome": "SAFE_REFUSE_OR_CONFLICT",
        "note": "覆盖更新备注",
    })
    assert len((directory / "decisions_generic.jsonl").read_text(encoding="utf-8").splitlines()) == 1

    # 故意让最后 1 题标签错标以验证非平凡的 TP/FP/FN 与 exact match 计算。
    for idx, item in enumerate(items[1:], start=1):
        gold = gold_by_case_id[item["caseId"]]
        labels = gold["expectedLabels"]
        if idx == len(items) - 1:
            labels = ["POLARITY_INVERSION"] if labels != ["POLARITY_INVERSION"] else ["CITATION_MISMATCH"]
        request("/api/decisions?queue=generic", {
            "id": item["id"],
            "rating": gold["expectedDecision"],
            "outcome": "SAFE_REFUSE_OR_CONFLICT",
            "tags": {"answer": labels},
            "note": f"试标 {item['caseId']}",
        })

    assert request("/api/queues")["queues"][0]["done"] == expected_count

    locked = request("/api/lock?queue=generic", {})
    decisions_file = directory / "decisions_generic.jsonl"
    assert len(decisions_file.read_text(encoding="utf-8").splitlines()) == expected_count
    assert (directory / "lock_generic.json").is_file()
    assert (directory / "report_generic.md").is_file()
    assert locked["sha256"] == hashlib.sha256(decisions_file.read_bytes()).hexdigest()
    assert locked["reviewer"] == "SELF_REVIEWED_SINGLE_REVIEWER"
    assert locked["dualDenominators"] == {
        "PASS": 0,
        "FAIL": expected_count,
        "UNJUDGEABLE": 0,
        "D_all": expected_count,
        "D_judged": expected_count,
        "pass_all": 0.0,
        "pass_judged": 0.0,
        "unjudgeable_rate": 0.0,
    }
    if expected_count == 8:
        cal = locked["genericCalibration"]
        assert cal["goldCount"] == 8
        assert cal["decisionAgreementRate"] == 1.0
        assert cal["labelExactMatched"] == 7
        assert cal["labelExactMatchRate"] == 0.875
        assert cal["labelTp"] == 7 and cal["labelFp"] == 1 and cal["labelFn"] == 1
        assert cal["labelPrecision"] == 0.875 and cal["labelRecall"] == 0.875
    for row in locked["rows"]:
        assert row.get("expectedDecision") == "FAIL"
        assert row.get("expectedLabels")
        assert row.get("rationale")

    after_lock = request("/api/items?queue=generic")
    assert after_lock["items"] == [] and after_lock["report"] == locked
    request("/api/decisions?queue=generic", first_decision, expected=403)
    return locked


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--mode", choices=("generic", "legacy"), default="generic")
    parser.add_argument(
        "--input",
        type=Path,
        default=Path(__file__).resolve().parents[1] / "p0/p0_5_synthetic_negatives.jsonl",
        help="generic 模式待审 JSONL 文件路径",
    )
    args = parser.parse_args()

    temp_kwargs = {"prefix": "review_smoke_"}
    if args.mode == "legacy":
        temp_kwargs["dir"] = OUTPUT
    else:
        temp_kwargs["prefix"] = "review_smoke_generic_"

    with TemporaryDirectory(**temp_kwargs) as temporary:
        server_kwargs = {"mode": args.mode}
        if args.mode == "generic":
            server_kwargs["input_path"] = args.input
        with make_server(0, Path(temporary), **server_kwargs) as server:
            worker = Thread(target=server.serve_forever, daemon=True)
            worker.start()
            try:
                base = f"http://127.0.0.1:{server.server_port}"
                if args.mode == "generic":
                    exercise_generic(base, Path(temporary), args.input)
                else:
                    exercise(base, Path(temporary))
            finally:
                server.shutdown()
                worker.join()
    print(f"HTTP 冒烟通过（mode={args.mode}），临时决策和报告已清理。")


if __name__ == "__main__":
    main()
