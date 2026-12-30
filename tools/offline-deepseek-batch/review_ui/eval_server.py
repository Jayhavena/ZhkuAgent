"""仅在回环地址提供独立工作台，不向学生服务注册路由。"""
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
from pathlib import Path
import re
from urllib.parse import parse_qs, urlsplit

from eval_datasets import ROOT
from eval_metrics import FUNNEL_LABELS, OUTCOMES, TAGS
from eval_runs import Runs
from eval_storage import encode

DIST = Path(__file__).parent / "dashboard/dist"
ROOT_DIR = ROOT / "artifacts/eval-runs"


def export_report(run, judge=None):
    lines = ["# 校园规则查证评测", "", f"运行 `{run['id']}` · {run['version']} · {run['createdAt']}",
             f"模式 {run['mode']} · 题集 {run['dataset']} · {run['status']} · {run['completed']}/{run['total']} 题",
             "仅适用于该快照和样本。模拟与归档结果不代表在线质量。单人复核不等于独立盲测。", ""]
    for title, section in (("汇总", run.get("engineering") or run["summary"]), ("运行指纹", run["fp"])):
        lines.extend([f"## {title}", "", "```json", json.dumps(section, ensure_ascii=False, indent=2), "```", ""])
    funnel = (run.get("summary") or {}).get("funnel")
    if funnel:
        # 仅导出步骤聚合计数与脱敏 caseId，禁止泄漏题面原文、回答正文或评审备注。
        lines.extend(["## 五步归因漏斗", "", "| 步骤 | 归因类别 | 失败题数 | 占比 | 涉及用例 |", "| --- | --- | ---: | ---: | --- |"])
        for step in funnel["steps"]:
            rate_text = "—" if step["rate"] is None else f"{step['rate'] * 100:.1f}%"
            ids_text = ", ".join(step["caseIds"]) if step["caseIds"] else "—"
            lines.append(f"| {step['order']} | {step['label']} | {step['count']} | {rate_text} | {ids_text} |")
        if funnel.get("unattributedErrors"):
            lines.extend(["", f"另含未归因执行/超时异常 {funnel['unattributedErrors']} 题（不计入五步失败分母）。"])
        lines.append("")
    if judge:
        # 自由文本可能包含原文片段，导出仅保留模型、口径、数量和用量。
        summary = {k: judge[k] for k in ("mode", "model", "status", "promptHash", "evaluator", "calls", "tokens",
                                         "total", "counts", "agreement")}
        for key in ("binaryCount", "binaryCoverage", "tokensPerBinary", "reviewSignals"):
            if key in judge:
                summary[key] = judge[key]
        if "calibration" in judge:
            summary["calibration"] = judge["calibration"]
        lines.extend(["## 自动评审", "", "自动建议独立于人工判定。离线检查只核对字面匹配。", "",
                      "```json", encode(summary), "```", ""])
    if run.get("comparison"):
        lines.extend(["## 四组对照", "", "A 基础检索 · B 加入记忆 · C 加入技能 · D 开启补查", "",
                      "指标中的 n 为实际可评分题数。每组仅计算最新结果，重试历史计入原批累计。", "",
                      "```json", json.dumps(run["comparison"], ensure_ascii=False, indent=2), "```", ""])
    lines.extend(["## 逐题判定", "", "| 用例 | 结果 | 归因阶段 | 风险标签 |", "| --- | --- | --- | --- |"])
    for row in run["rows"]:
        step_label = FUNNEL_LABELS.get(row.get("funnelStep"), "—")
        lines.append(f"| {row['caseId']} | {row['verdict']} | {step_label} | {', '.join(row['tags'])} |")
    return "\n".join(lines).encode()


def route(runs, path, query, data):
    review = runs.reviews
    active = review.active()
    if data is None:
        if path == "/datasets":
            return dict(datasets=runs.catalog(), outcomes=OUTCOMES, tags=TAGS)
        if path == "/runs":
            jobs = sorted(runs.jobs.values(), key=lambda job: job["createdAt"], reverse=True)
            return dict(runs=[] if active else [runs.describe(job) for job in jobs],
                        baseline=None if active else runs.baseline, review=active)
        if path == "/reviews":
            return review.view()
    elif path in ("/reviews", "/reviews/lock", "/reviews/cancel"):
        return {"/reviews": review.save, "/reviews/lock": runs.lock_review, "/reviews/cancel": review.cancel}[path](data)
    if active:
        raise PermissionError("请先锁定或取消当前盲评")

    if data is None:
        if path == "/comparisons":
            return runs.pair(query["before"][0], query["after"][0], case_id=query.get("caseId", [None])[0])
        if path == "/failures":
            return {"items": runs.failures()}
    else:
        if path in ("/imports/bad-cases", "/imports/cli-run"):
            return runs.import_run(data, feedback=path.endswith("/bad-cases"))
        if path == "/runs/preflight":
            return runs.preflight(data)
        if path == "/runs":
            return runs.launch(data)
        if path == "/demo":
            return runs.demo()
        if path == "/reviews/start":
            return runs.pair(data["before"], data["after"], review=True)
        if path == "/failures":
            return runs.annotate(data)

    match = re.fullmatch(r"/runs/([a-f0-9]{24})(/.*)?", path)
    if match:
        job = runs.jobs[match[1]]
        action = match[2]
        if action == "/human":
            from eval_desk import manage
            return manage(runs, job, data)
        if data is None:
            if not action:
                return runs.describe(job, True)
            if action == "/judge":
                return dict(judge=runs.judge.view(job))
            if action == "/export":
                return export_report(runs.describe(job, True), runs.judge.view(job))
            if action.startswith("/cases/"):
                return next(r for r in runs.rows(job) if r["caseId"] == action[7:])
        else:
            if action == "/judge/preflight":
                return runs.judge.preflight(job, data)
            if action == "/judge":
                return runs.judge.start(job, data)
            if action == "/judge/stop":
                return runs.judge.stop(job)
            if action == "/stop":
                return runs.stop(job)
            if action == "/resume":
                return runs.resume(job, data)
            if action == "/baseline":
                return runs.set_baseline(job)
    raise KeyError()


class Handler(BaseHTTPRequestHandler):
    def log_message(self, *_):
        pass

    def send(self, payload, status=200, kind="application/json"):
        if not isinstance(payload, bytes):
            payload = encode(payload).encode()
        self.send_response(status)
        self.send_header("Content-Type", kind + "; charset=utf-8")
        if kind == "text/markdown":
            self.send_header("Content-Disposition", 'attachment; filename="evaluation.md"')
        self.send_header("Content-Length", str(len(payload)))
        self.send_header("Cache-Control", "no-store")
        self.send_header("X-Content-Type-Options", "nosniff")
        self.send_header("Content-Security-Policy", "default-src 'self'; style-src 'self' 'unsafe-inline'; "
                         "frame-ancestors 'none'; base-uri 'none'; object-src 'none'")
        self.end_headers()
        self.wfile.write(payload)

    def dispatch(self):
        try:
            host = self.headers.get("Host", "")
            port = self.server.server_port
            if host not in (f"localhost:{port}", f"127.0.0.1:{port}"):
                raise PermissionError("仅允许本机访问")
            url = urlsplit(self.path)
            path = url.path
            data = None
            if self.command == "POST":
                if self.headers.get("Origin") != f"http://{host}":
                    raise PermissionError("仅允许本机同源操作")
                size = int(self.headers.get("Content-Length", 0))
                limit = 16 * 1024**2 if path.startswith("/api/eval/imports/") else (1024**2 if path == "/api/eval/runs/preflight" else 32768)
                if not 0 < size <= limit:
                    raise ValueError("请求体为空或超出大小限制")
                if path == "/api/eval/imports/bad-cases" and self.headers.get_content_type() in (
                        "application/x-ndjson", "application/jsonl", "text/plain"):
                    data = dict(jsonl=self.rfile.read(size).decode("utf-8"))
                elif self.headers.get_content_type() != "application/json":
                    raise ValueError("请求必须为 JSON")
                else:
                    data = json.loads(self.rfile.read(size))
                if not isinstance(data, dict):
                    raise ValueError("请求格式错误")
            elif path == "/" or re.fullmatch(r"/assets/[a-zA-Z0-9_-]+\.(js|css)", path):
                file = DIST / ("index.html" if path == "/" else path[1:])
                kind = {".html":"text/html", ".css":"text/css", ".js":"text/javascript"}[file.suffix]
                content = file.read_bytes()
                if path == "/" and hasattr(self.server, "desk"):
                    content = content.replace(b'id="app"', b'id="app" data-desk="true"')
                return self.send(content, kind=kind)
            if not path.startswith("/api/eval/"):
                raise KeyError()
            if hasattr(self.server, "desk"):
                return self.send(self.server.desk.route(path, data))
            runs = self.server.runs
            with runs.lock:
                payload = route(runs, path[9:], parse_qs(url.query), data)
            self.send(payload, kind="text/markdown" if isinstance(payload, bytes) else "application/json")
        except PermissionError as exc:
            self.send(dict(error=str(exc)), 403)
        except (KeyError, StopIteration):
            self.send(dict(error="未找到记录或接口"), 404)
        except (TypeError, json.JSONDecodeError, UnicodeError):
            self.send(dict(error="数据格式不正确"), 400)
        except ValueError as exc:
            self.send(dict(error=str(exc)), 400)
        except (BrokenPipeError, ConnectionResetError):
            return
        except OSError:
            self.send(dict(error="无法读取或保存评测数据，请检查本地构建和目录权限"), 500)

    do_GET = do_POST = dispatch


class EvalServer(ThreadingHTTPServer):
    def server_close(self):
        super().server_close()
        if hasattr(self, "runs"):
            with self.runs.lock:
                for job in self.runs.jobs.values():
                    if job["status"] == "RUNNING":
                        self.runs.stop(job)
                self.runs.guard.close()


def make_eval_server(port, root=ROOT_DIR, *, desk=None):
    server = EvalServer(("127.0.0.1", port), Handler)
    try:
        if desk is not None:
            from eval_desk import Desk
            server.desk = Desk(desk)
        else:
            server.runs = Runs(root)
        return server
    except Exception:
        server.server_close()
        raise
