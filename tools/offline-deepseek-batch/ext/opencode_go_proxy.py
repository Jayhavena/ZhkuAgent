#!/usr/bin/env python3
"""本地 OpenAI 兼容代理：把 batch_runner 的请求转发到 OpenCode Go。

OpenCode Go 的 OpenAI 兼容端点除 Bearer token 外，还要求
`x-opencode-org-id` 与 `x-opencode-session` 两个路由头。batch_runner 只发送
标准 Authorization，因此这里做最小代理，补上路由头，并把 OpenCode Go 的
`prompt_tokens_details.cached_tokens` 归一化为 `prompt_cache_hit_tokens`。

代理只监听 127.0.0.1；token 从本机 OpenCode 凭证读取，不落盘、不打印。
"""

from __future__ import annotations

import argparse
import json
import subprocess
import sys
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
from typing import Any

import httpx

BASE_URL = "https://opencode.ai/inference/go/openai/v1/chat/completions"
MODEL = "deepseek-v4.1-flash"
PROVIDER = "opencode-go"
REPO = "/home/nangua/projects/ZhkuAgent"


def opencode_api(method: str, path: str, payload: dict[str, Any] | None = None) -> Any:
    command = ["opencode", "api", method, path]
    if payload is not None:
        command += ["--data", json.dumps(payload, ensure_ascii=False)]
    result = subprocess.run(command, capture_output=True, text=True, timeout=60)
    if result.returncode != 0:
        raise RuntimeError(f"opencode api {method} {path} failed: {result.stderr[:300]}")
    text = result.stdout.strip()
    if not text:
        raise RuntimeError(f"opencode api {method} {path} returned empty output")
    return json.loads(text)


def load_auth() -> tuple[str, str, str]:
    credential = opencode_api("get", "/api/credential")["data"][0]["value"]
    token = credential.get("access")
    if not token:
        raise RuntimeError("OpenCode credential has no access token")
    providers = opencode_api("get", "/api/provider")["data"]
    org_id = next(
        (p["headers"].get("x-opencode-org-id") for p in providers if p.get("id") == PROVIDER),
        None,
    )
    if not org_id:
        raise RuntimeError("opencode-go provider/org id not found")
    session = opencode_api("post", "/api/session", {
        "title": "ext-eval-opencode-go",
        "model": {"providerID": PROVIDER, "id": MODEL},
        "location": {"directory": REPO},
    })["data"]["id"]
    return token, org_id, session


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt: str, *args: Any) -> None:  # noqa: A003
        # 不记录请求体/Authorization；仅保留状态行。
        print(f"[proxy] {fmt % args}", flush=True)

    def _send(self, status: int, body: dict[str, Any]) -> None:
        raw = json.dumps(body, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)

    def do_GET(self) -> None:  # noqa: N802
        if self.path in ("/health", "/v1/health"):
            self._send(200, {"status": "ok", "model": f"{PROVIDER}/{MODEL}"})
            return
        self._send(404, {"error": {"message": "not found"}})

    def do_POST(self) -> None:  # noqa: N802
        if self.path not in ("/v1/chat/completions", "/chat/completions"):
            self._send(404, {"error": {"message": "not found"}})
            return
        length = int(self.headers.get("Content-Length", "0"))
        try:
            payload = json.loads(self.rfile.read(length) if length else b"{}")
        except json.JSONDecodeError:
            self._send(400, {"error": {"message": "invalid json"}})
            return
        payload["model"] = MODEL
        payload["stream"] = False
        # V4.1 Flash 默认会消耗大量 reasoning token；结构化 JSON 任务默认关闭，避免 content 为空。
        payload.setdefault("reasoning_effort", "none")
        headers = {
            "Authorization": f"Bearer {self.server.token}",  # type: ignore[attr-defined]
            "x-opencode-org-id": self.server.org_id,  # type: ignore[attr-defined]
            "x-opencode-session": self.server.session_id,  # type: ignore[attr-defined]
            "Content-Type": "application/json",
        }
        try:
            response = self.server.client.post(BASE_URL, json=payload, headers=headers)  # type: ignore[attr-defined]
        except Exception as exc:
            self._send(502, {"error": {"message": f"proxy upstream error: {type(exc).__name__}"}})
            return
        try:
            body = response.json()
        except ValueError:
            body = {"error": {"message": response.text[:500]}}
        if isinstance(body, dict) and isinstance(body.get("usage"), dict):
            usage = body["usage"]
            prompt = int(usage.get("prompt_tokens", 0) or 0)
            cached = int((usage.get("prompt_tokens_details") or {}).get("cached_tokens", 0) or 0)
            if not cached:
                cached = int(((usage.get("opencode") or {}).get("tokens") or {}).get("cache_read", 0) or 0)
            usage["prompt_cache_hit_tokens"] = cached
            usage["prompt_cache_miss_tokens"] = max(0, prompt - cached)
        self._send(response.status_code, body)


class ProxyServer(ThreadingHTTPServer):
    daemon_threads = True
    request_queue_size = 128


def main() -> int:
    parser = argparse.ArgumentParser(description="OpenCode Go OpenAI-compatible proxy")
    parser.add_argument("--port", type=int, default=18123)
    args = parser.parse_args()
    try:
        token, org_id, session_id = load_auth()
    except Exception as exc:
        print(f"[proxy] init failed: {exc}", file=sys.stderr)
        return 2

    class Server(ThreadingHTTPServer):
        daemon_threads = True
        request_queue_size = 128

    server = Server(("127.0.0.1", args.port), Handler)
    server.daemon_threads = True
    server.token = token  # type: ignore[attr-defined]
    server.org_id = org_id  # type: ignore[attr-defined]
    server.session_id = session_id  # type: ignore[attr-defined]
    server.client = httpx.Client(
        timeout=httpx.Timeout(300.0),
        limits=httpx.Limits(max_connections=64, max_keepalive_connections=32),
    )
    print(f"[proxy] listening 127.0.0.1:{args.port} model={PROVIDER}/{MODEL}", flush=True)
    try:
        server.serve_forever()
    except KeyboardInterrupt:
        pass
    finally:
        server.client.close()
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
