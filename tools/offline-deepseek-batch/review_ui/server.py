#!/usr/bin/env python3
"""启动本机审阅台。访问 http://127.0.0.1:8765。"""

import argparse
from contextlib import contextmanager
from datetime import datetime, timezone
import fcntl
import hashlib
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import re
import sys
from urllib.parse import urlsplit, parse_qs

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "jury"))
from review_cases import ANSWERS, CLARIFICATION, OUTCOMES, TAGS, CaseSource, fingerprint
from common import OUTPUT, atomic_write, dump, jsonl, read_json, read_rows
from results import build_generic_report, build_report, markdown

TITLES = {"priority": "🔥 优先分歧/红灯", "3a": "3A 全部", "3c": "3C 盲评",
          "2b": "2B 澄清核查", "e4": "E4 检索分歧", "generic": "📋 单文件盲审"}
HTML = Path(__file__).with_name("index.html")
GOLD_FIELDS = ("expectedDecision", "expectedLabels", "expectedOutcome", "rationale")


def split_sentences(text):
    raw = str(text or "").strip()
    if not raw:
        return []
    parts = [s.strip() for s in re.split(r"(?<=[。！？；\n])\s*", raw) if s.strip()]
    return parts or [raw]


def normalize_generic_evidence(row):
    raw_evidence = row.get("evidence")
    if isinstance(raw_evidence, list):
        blocks = []
        for idx, chunk in enumerate(raw_evidence, start=1):
            if isinstance(chunk, dict):
                sents = chunk.get("sentences")
                if not isinstance(sents, list):
                    sents = split_sentences(chunk.get("text") or "")
                blocks.append({
                    "chunkId": str(chunk.get("chunkId") or f"ref-{idx}"),
                    "path": str(chunk.get("path") or chunk.get("regulation") or chunk.get("hierarchyPath") or "参考依据"),
                    "locator": str(chunk.get("locator") or chunk.get("clauseId") or chunk.get("sourceLocator") or ""),
                    "sentences": [str(s) for s in sents],
                })
            elif isinstance(chunk, str) and chunk.strip():
                blocks.append({
                    "chunkId": f"ref-{idx}",
                    "path": "参考依据",
                    "locator": "",
                    "sentences": split_sentences(chunk),
                })
        return blocks
    ref = row.get("referenceClause")
    if isinstance(ref, dict):
        sents = ref.get("sentences")
        if not isinstance(sents, list):
            sents = split_sentences(ref.get("text") or "")
        return [{
            "chunkId": str(ref.get("chunkId") or "ref-1"),
            "path": str(ref.get("regulation") or ref.get("hierarchyPath") or "参考条文"),
            "locator": str(ref.get("clauseId") or ref.get("sourceLocator") or ""),
            "sentences": [str(s) for s in sents],
        }]
    if isinstance(ref, str) and ref.strip():
        return [{
            "chunkId": "ref-1",
            "path": "参考条文",
            "locator": "",
            "sentences": split_sentences(ref),
        }]
    return []


class ReviewStore:
    default_queue = "priority"

    def __init__(self, directory):
        self.directory = directory
        queues = CaseSource().load()
        path = OUTPUT / "jury/review_queue_bundle.json"
        bundle = read_json(path) if path.exists() else {}
        self.mode = bundle.get("triageMode", "OFFLINE_NO_JURY")
        if self.mode not in {"OFFLINE_NO_JURY", "DUAL_JUDGE", "SINGLE_JUDGE_DEGRADED"}:
            raise ValueError("正式审阅台仅加载真实投票")
        jury = bundle.get("items", {})
        for name in ("3a", "3c", "2b"):
            for item in queues[name]:
                result = jury.get(item["id"])
                if result:
                    if result["fingerprint"] != fingerprint(item):
                        raise ValueError(f"陪审团队列与待审草稿不匹配：{item['id']}")
                    item["jury"] = result["options"]
        items = [item for name in ("3a", "3c", "2b") for item in queues[name]]
        # 默认队列只合并双裁判异议和已知 3A 红灯。其他高危保留在原队列和分流包。
        priority = [item for item in items if item.get("knownRed") or any(
            "JUDGE_DISAGREEMENT" in r["reasons"] for r in item.get("jury", {}).values())]
        self.queues = {"priority": priority, **queues}
        self.case_hashes = {item["id"]: fingerprint({k: v for k, v in item.items() if k != "jury"})
                            for rows in queues.values() for item in rows}

    @contextmanager
    def transaction(self):
        # 多个本机进程可能同时打开界面；读改写和锁定用同一把文件锁串行化。
        self.directory.mkdir(parents=True, exist_ok=True)
        with (self.directory / ".review.guard").open("a") as handle:
            fcntl.flock(handle, fcntl.LOCK_EX)
            yield

    def paths(self, queue):
        return (self.directory / f"decisions_{queue}.jsonl",
                self.directory / f"lock_{queue}.json",
                self.directory / f"report_{queue}.md")

    def state(self, queue):
        path, marker, _ = self.paths(queue)
        decisions = {r["id"]: r for r in read_rows(path)} if path.exists() else {}
        report = read_json(marker) if marker.exists() else None
        if not report and any(self.case_hashes.get(key) != row.get("caseSha256")
                              for key, row in decisions.items()):
            raise ValueError("已评分题面的版本发生变化，请保留原评分文件并恢复对应题面")
        if report and hashlib.sha256(path.read_bytes()).hexdigest() != report["sha256"]:
            raise ValueError("锁定后决策文件摘要已变化")
        return decisions, report

    def listing(self):
        with self.transaction():
            summaries = []
            for name, items in self.queues.items():
                decisions, report = self.state(name)
                summaries.append({"id": name, "title": TITLES[name], "done": (
                    len(decisions) if report else sum(i["id"] in decisions for i in items)),
                    "total": len(decisions) if report else len(items), "locked": bool(report)})
            return {"queues": summaries, "triageMode": self.mode, "tags": TAGS, "outcomes": list(OUTCOMES)}

    def public_items(self, queue):
        with self.transaction():
            decisions, report = self.state(queue)
            if report:
                return {"report": report, "items": []}
            rows = []
            for item in self.queues[queue]:
                public = {k: v for k, v in item.items()
                          if k not in {"jury", "machine", "mapping", "knownRed"}}
                decision = decisions.get(item["id"])
                if decision:
                    public["decision"] = decision
                    public["comparison"] = {k: item[k] for k in ("jury", "machine") if k in item}
                rows.append(public)
            return {"items": rows, "report": None}

    def save(self, queue, body):
        item = next((r for r in self.queues[queue] if r["id"] == body.get("id")), None)
        if item is None:
            raise ValueError("题目不在当前队列")
        note, tags = body.get("note", ""), body.get("tags", {})
        options = set(item.get("options", {"answer": None}))
        if (not isinstance(note, str) or len(note) > 300 or not isinstance(tags, dict)
                or tags.keys() - options or any(not isinstance(values, list) or
                    any(tag not in TAGS for tag in values) for values in tags.values())):
            raise ValueError("备注或标签格式无效")
        decision = {"id": item["id"], "caseSha256": self.case_hashes[item["id"]],
                    "tags": tags, "note": note.strip(),
                    "recordedAt": datetime.now(timezone.utc).isoformat()}
        if item["kind"] == "3c":
            ratings, best = body.get("ratings"), body.get("best")
            if (not isinstance(ratings, dict) or ratings.keys() != options
                    or any(value not in ANSWERS for value in ratings.values())
                    or best not in (*options, "NONE")):
                raise ValueError("请评完三个方案并选择最优方案或无最优")
            decision.update(ratings=ratings, best=best)
        else:
            rating = body.get("rating")
            choices = {"3a": ANSWERS, "2b": CLARIFICATION, "e4": (2, 1, 0)}[item["kind"]]
            if type(rating) is not type(choices[0]) or rating not in choices:
                raise ValueError("请先点选本题评分")
            decision["rating"] = rating
        with self.transaction():
            decisions, report = self.state(queue)
            if report:
                raise PermissionError("队列已锁定")
            decisions[item["id"]] = decision
            path, _, _ = self.paths(queue)
            atomic_write(path, jsonl(decisions.values()))
        return decision

    def lock(self, queue):
        with self.transaction():
            decisions, existing = self.state(queue)
            if existing:
                return existing
            items = self.queues[queue]
            if not items or decisions.keys() != {item["id"] for item in items}:
                raise ValueError("请先完成当前队列的全部评分")
            path, marker, report_path = self.paths(queue)
            digest = hashlib.sha256(path.read_bytes()).hexdigest()
            report = build_report(queue, items, decisions, digest, self.mode)
            atomic_write(report_path, markdown(report))
            # 最后写入提交标记；中途退出时可重试，摘要仍来自同一份决策快照。
            atomic_write(marker, dump(report) + "\n")
            return report


class GenericReviewStore:
    """脱离固定历史产物目录与固定题数的通用单文件盲审/试标存储。"""

    default_queue = "generic"

    def __init__(self, input_path, directory):
        self.input_path = Path(input_path)
        if not self.input_path.is_file():
            raise FileNotFoundError(f"缺少通用审阅输入文件：{self.input_path}")
        self.directory = Path(directory)
        self.mode = "GENERIC_SINGLE_FILE"
        raw_rows = read_rows(self.input_path)
        if not raw_rows:
            raise ValueError(f"通用审阅输入文件为空：{self.input_path}")

        items = []
        self.gold = {}
        seen_ids = set()
        for idx, row in enumerate(raw_rows, start=1):
            if not isinstance(row, dict):
                raise ValueError(f"第 {idx} 行不是有效 JSON 对象")
            case_id = str(row.get("caseId") or row.get("candidateId") or row.get("id") or f"row-{idx:04d}")
            item_id = f"generic:{case_id}"
            if item_id in seen_ids:
                raise ValueError(f"重复的题目 ID：{case_id}")
            seen_ids.add(item_id)

            context = row.get("context") or (f"主题：{row['topic']}" if row.get("topic") else "")
            citations = row.get("citations") if isinstance(row.get("citations"), list) else []
            item = {
                "id": item_id,
                "caseId": case_id,
                "kind": "generic",
                "question": str(row.get("question") or row.get("query") or ""),
                "answer": str(row.get("candidateAnswer") or row.get("answer") or ""),
                "citations": citations,
                "hardCheck": "单文件盲审模式 · 期望判定与标签已隐藏",
                "evidence": normalize_generic_evidence(row),
            }
            if context:
                item["context"] = str(context)
            if isinstance(row.get("facts"), list):
                item["facts"] = [str(x) for x in row["facts"]]
            if isinstance(row.get("forbidden"), list):
                item["forbidden"] = [str(x) for x in row["forbidden"]]

            # 试标防泄题：expectedDecision / expectedLabels / rationale 只留在服务端内存中，锁定前绝不吐给前端。
            gold = {k: row[k] for k in GOLD_FIELDS if k in row}
            if gold:
                self.gold[item_id] = gold
            items.append(item)

        self.queues = {"generic": items}
        self.case_hashes = {item["id"]: fingerprint(item) for item in items}

    @contextmanager
    def transaction(self):
        self.directory.mkdir(parents=True, exist_ok=True)
        with (self.directory / ".review.guard").open("a") as handle:
            fcntl.flock(handle, fcntl.LOCK_EX)
            yield

    def paths(self, queue="generic"):
        return (self.directory / f"decisions_{queue}.jsonl",
                self.directory / f"lock_{queue}.json",
                self.directory / f"report_{queue}.md")

    def state(self, queue="generic"):
        path, marker, _ = self.paths(queue)
        decisions = {r["id"]: r for r in read_rows(path)} if path.exists() else {}
        report = read_json(marker) if marker.exists() else None
        if not report and any(self.case_hashes.get(key) != row.get("caseSha256")
                              for key, row in decisions.items()):
            raise ValueError("已评分题面的版本发生变化，请保留原评分文件并恢复对应题面")
        if report and hashlib.sha256(path.read_bytes()).hexdigest() != report["sha256"]:
            raise ValueError("锁定后决策文件摘要已变化")
        return decisions, report

    def listing(self):
        with self.transaction():
            decisions, report = self.state("generic")
            items = self.queues["generic"]
            summary = {
                "id": "generic",
                "title": TITLES["generic"],
                "done": len(decisions) if report else sum(i["id"] in decisions for i in items),
                "total": len(decisions) if report else len(items),
                "locked": bool(report),
            }
            return {"queues": [summary], "triageMode": self.mode, "tags": TAGS, "outcomes": list(OUTCOMES)}

    def public_items(self, queue="generic"):
        with self.transaction():
            decisions, report = self.state(queue)
            if report:
                return {"report": report, "items": []}
            rows = []
            for item in self.queues[queue]:
                public = {k: v for k, v in item.items() if k not in GOLD_FIELDS}
                decision = decisions.get(item["id"])
                if decision:
                    public["decision"] = decision
                rows.append(public)
            return {"items": rows, "report": None}

    def save(self, queue, body):
        item = next((r for r in self.queues[queue] if r["id"] == body.get("id")), None)
        if item is None:
            raise ValueError("题目不在当前队列")
        note, tags = body.get("note", ""), body.get("tags", {})
        rating = body.get("rating")
        outcome = body.get("outcome") or ""
        if rating not in ANSWERS:
            raise ValueError("请先点选 PASS / FAIL / UNJUDGEABLE")
        if outcome and outcome not in OUTCOMES:
            raise ValueError("无效的终态枚举")
        if (not isinstance(note, str) or len(note) > 300 or not isinstance(tags, dict)
                or tags.keys() - {"answer"} or any(not isinstance(values, list) or
                    any(tag not in TAGS for tag in values) for values in tags.values())):
            raise ValueError("备注或标签格式无效")
        normalized_tags = sorted(set(tags.get("answer") or []))
        decision = {
            "id": item["id"],
            "caseId": item["caseId"],
            "caseSha256": self.case_hashes[item["id"]],
            "rating": rating,
            "outcome": outcome,
            "tags": {"answer": normalized_tags} if normalized_tags else {},
            "note": note.strip(),
            "recordedAt": datetime.now(timezone.utc).isoformat(),
        }
        with self.transaction():
            decisions, report = self.state(queue)
            if report:
                raise PermissionError("队列已锁定")
            decisions[item["id"]] = decision
            path, _, _ = self.paths(queue)
            atomic_write(path, jsonl(decisions.values()))
        return decision

    def lock(self, queue="generic"):
        with self.transaction():
            decisions, existing = self.state(queue)
            if existing:
                return existing
            items = self.queues[queue]
            if not items or decisions.keys() != {item["id"] for item in items}:
                raise ValueError("请先完成当前队列的全部评分")
            path, marker, report_path = self.paths(queue)
            digest = hashlib.sha256(path.read_bytes()).hexdigest()
            report = build_generic_report(items, decisions, self.gold, digest, self.input_path)
            atomic_write(report_path, markdown(report))
            atomic_write(marker, dump(report) + "\n")
            return report


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def send_data(self, code, payload, kind="application/json; charset=utf-8"):
        data = payload if isinstance(payload, bytes) else dump(payload).encode()
        self.send_response(code)
        self.send_header("Content-Type", kind)
        self.send_header("Content-Length", str(len(data)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("Content-Security-Policy",
                         "default-src 'self'; style-src 'unsafe-inline'; script-src 'unsafe-inline'; frame-ancestors 'none'")
        self.end_headers()
        self.wfile.write(data)

    def dispatch(self, post=False):
        try:
            host = self.headers.get("Host", "")
            port = self.server.server_port
            if self.server.allow_any_host:
                if not host.endswith(f":{port}"):
                    raise PermissionError("仅支持本机或指定端口审阅")
            elif host not in self.server.allowed_hosts:
                raise PermissionError("仅支持本机审阅")
            route = urlsplit(self.path)
            store = self.server.store
            if not post and route.path == "/":
                return self.send_data(200, HTML.read_bytes(), "text/html; charset=utf-8")
            if not post and route.path == "/api/queues":
                return self.send_data(200, store.listing())
            if route.path not in ({"/api/decisions", "/api/lock"} if post else {"/api/items"}):
                return self.send_data(404, {"error": "路径不存在"})
            queue = parse_qs(route.query).get("queue", [store.default_queue])[0]
            if queue not in store.queues:
                raise ValueError("未知队列")
            if not post:
                return self.send_data(200, store.public_items(queue))
            if self.headers.get("Origin", f"http://{host}") != f"http://{host}":
                raise PermissionError("仅允许本机页面写入")
            length = int(self.headers.get("Content-Length", 0))
            if not 0 < length <= 16_384 or self.headers.get_content_type() != "application/json":
                raise ValueError("需要 JSON 请求体")
            body = json.loads(self.rfile.read(length))
            if not isinstance(body, dict):
                raise ValueError("无效请求体")
            result = store.save(queue, body) if route.path == "/api/decisions" else store.lock(queue)
            self.send_data(200, result)
        except PermissionError as exc:
            self.send_data(403, {"error": str(exc)})
        except (ValueError, TypeError, KeyError) as exc:
            self.send_data(400, {"error": str(exc)})
        except OSError:
            self.send_data(500, {"error": "读取或原子写入失败，当前评分未确认"})

    def do_GET(self):
        self.dispatch()

    def do_POST(self):
        self.dispatch(post=True)


def make_server(port, directory=OUTPUT / "human_review", *, mode="legacy", input_path=None, host="127.0.0.1"):
    server = ThreadingHTTPServer((host, port), Handler)
    actual_port = server.server_port
    server.allow_any_host = host == "0.0.0.0"
    server.allowed_hosts = {f"localhost:{actual_port}", f"127.0.0.1:{actual_port}", f"[::1]:{actual_port}", f"{host}:{actual_port}"}
    try:
        if mode == "generic":
            if not input_path:
                raise ValueError("通用模式必须通过 --input 指定 JSONL 文件")
            server.store = GenericReviewStore(input_path, directory)
        elif mode == "legacy":
            server.store = ReviewStore(directory)
        else:
            raise ValueError(f"不支持的模式：{mode}")
    except BaseException:
        server.server_close()
        raise
    return server


def main():
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--mode", choices=("legacy", "generic", "eval", "desk"), default="legacy")
    parser.add_argument("--input", type=Path, default=None, help="generic 模式的 JSONL 或 desk 模式的冻结批次目录")
    parser.add_argument("--output-dir", type=Path, default=OUTPUT / "human_review")
    parser.add_argument("--host", default="127.0.0.1")
    parser.add_argument("--port", type=int, default=8765)
    args = parser.parse_args()
    if args.mode in ("eval", "desk"):
        from eval_server import DIST, make_eval_server
        if args.host != "127.0.0.1" or (args.mode == "eval" and args.input):
            parser.error("评测模式仅允许本机访问，无需指定输入")
        if not (DIST / "index.html").is_file():
            parser.error("请先在 dashboard 目录运行 npm ci 和 npm run build")
        if args.mode == "desk" and not args.input:
            parser.error("请用 --input 指定单个冻结盲评批次目录")
        with make_eval_server(args.port, desk=args.input) as server:
            print(f"ZhkuAgent 评测工作台 http://127.0.0.1:{server.server_port}", flush=True)
            try:
                server.serve_forever()
            except KeyboardInterrupt:
                pass
        return
    with make_server(args.port, args.output_dir, mode=args.mode, input_path=args.input, host=args.host) as server:
        print(f"审阅台 ({args.mode}) http://{args.host}:{server.server_port}", flush=True)
        try:
            server.serve_forever()
        except KeyboardInterrupt:
            pass


if __name__ == "__main__":
    main()
