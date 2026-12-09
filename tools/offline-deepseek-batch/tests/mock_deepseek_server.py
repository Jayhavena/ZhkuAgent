#!/usr/bin/env python3
"""仅用于离线冒烟测试的 DeepSeek 兼容 mock 服务，不参与真实批处理。

用途：
* ``RETRY_429_COUNT``：前 N 次请求返回 429，用于验证指数退避重试。
* 用户消息包含 ``[FORCE_400]``：立即返回 400，用于验证非 429 的 4xx 不重试。

它不会读取或记录 API Key；生产批处理必须指向真实 DeepSeek 端点。
"""

from __future__ import annotations

import argparse
import json
import os
import threading
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer

_lock = threading.Lock()
_request_count = 0


class Handler(BaseHTTPRequestHandler):
    protocol_version = "HTTP/1.1"

    def log_message(self, fmt: str, *args) -> None:  # noqa: A003 - 保持标准签名
        print(f"[mock] {fmt % args}", flush=True)

    def _send(self, status: int, body: dict, headers: dict[str, str] | None = None) -> None:
        payload = json.dumps(body, ensure_ascii=False).encode("utf-8")
        self.send_response(status)
        self.send_header("Content-Type", "application/json; charset=utf-8")
        self.send_header("Content-Length", str(len(payload)))
        for key, value in (headers or {}).items():
            self.send_header(key, value)
        self.end_headers()
        self.wfile.write(payload)

    def do_POST(self) -> None:  # noqa: N802 - BaseHTTPRequestHandler 约定
        global _request_count
        length = int(self.headers.get("Content-Length", "0"))
        raw = self.rfile.read(length) if length else b"{}"
        try:
            request = json.loads(raw)
        except json.JSONDecodeError:
            self._send(400, {"error": {"message": "invalid json"}})
            return
        user_text = ""
        for message in request.get("messages", []):
            if message.get("role") == "user":
                user_text = str(message.get("content", ""))
        with _lock:
            _request_count += 1
            count = _request_count

        if "[FORCE_400]" in user_text:
            self._send(400, {"error": {"message": "forced bad request"}})
            return
        if count <= int(os.environ.get("RETRY_429_COUNT", "0")):
            self._send(429, {"error": {"message": "rate limited"}}, {"Retry-After": "0.05"})
            return

        body = {
            "id": f"mock-{count}",
            "object": "chat.completion",
            "model": request.get("model", "mock-model"),
            "system_fingerprint": "mock-fingerprint",
            "choices": [{
                "index": 0,
                "message": {
                    "role": "assistant",
                    "content": json.dumps({
                        "clauseId": "mock",
                        "topic": "mock",
                        "key_points": ["mock"],
                        "confidence": 1.0,
                    }, ensure_ascii=False),
                },
                "finish_reason": "stop",
            }],
            "usage": {
                "prompt_tokens": 10,
                "completion_tokens": 5,
                "total_tokens": 15,
                "prompt_cache_hit_tokens": 2,
                "prompt_cache_miss_tokens": 8,
            },
        }
        self._send(200, body)


def main() -> None:
    parser = argparse.ArgumentParser()
    parser.add_argument("--port", type=int, default=18080)
    parser.add_argument("--retry-429-count", type=int, default=2)
    args = parser.parse_args()
    os.environ["RETRY_429_COUNT"] = str(args.retry_429_count)
    server = ThreadingHTTPServer(("127.0.0.1", args.port), Handler)
    print(f"[mock] listening on 127.0.0.1:{args.port} retry429={args.retry_429_count}", flush=True)
    server.serve_forever()


if __name__ == "__main__":
    main()
