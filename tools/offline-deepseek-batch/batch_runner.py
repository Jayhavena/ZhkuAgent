#!/usr/bin/env python3
"""通用异步 DeepSeek 离线批处理执行器。

输入是标准任务 JSONL，每行包含 ``task_id``、``system_prompt``、``user_prompt``、``meta``。
执行器通过 OpenAI 兼容接口调用 DeepSeek，并把每条成功结果立即追加落盘。设计重点：

* **断点续跑**：启动时先扫描已有输出，已完成的 task_id 直接跳过；中途被杀也不会丢已完成结果。
* **预算安全**：累计 usage.total_tokens 达到 ``--budget-max-tokens`` 后不再派发新任务，
  已发出的请求允许收尾，避免为超预算任务继续付费。
* **可审计**：每条结果固定带 ``review_status=AI_DRAFT_PENDING_HUMAN_REVIEW``，
  并记录模型名、system_fingerprint、usage、耗时；summary 记录 Git HEAD 与文件 SHA-256。

依赖：Python 3.10+、``httpx``（异步客户端）。
"""

from __future__ import annotations

import argparse
import asyncio
import hashlib
import json
import os
import random
import subprocess
import sys
import time
from collections import deque
from datetime import datetime, timezone
from pathlib import Path
from typing import Any

try:
    import httpx
except ImportError:  # 启动时给出固定提示，而不是在并发任务里抛散落异常
    httpx = None  # type: ignore[assignment]

REVIEW_STATUS = "AI_DRAFT_PENDING_HUMAN_REVIEW"
DEFAULT_BASE_URL = "https://api.deepseek.com"
DEFAULT_MODEL = "deepseek-chat"
REPO_ROOT = Path(__file__).resolve().parents[2]


class RunnerError(RuntimeError):
    """启动阶段的可预期错误；错误消息不包含密钥。"""


def utc_now() -> str:
    return datetime.now(timezone.utc).isoformat().replace("+00:00", "Z")


def sha256_file(path: Path) -> str:
    digest = hashlib.sha256()
    if not path.exists():
        return digest.hexdigest()
    with path.open("rb") as handle:
        for block in iter(lambda: handle.read(1024 * 1024), b""):
            digest.update(block)
    return digest.hexdigest()


def git_short_head() -> str | None:
    try:
        result = subprocess.run(
            ["git", "rev-parse", "--short", "HEAD"],
            cwd=REPO_ROOT,
            capture_output=True,
            text=True,
            timeout=5,
            check=False,
        )
    except (OSError, subprocess.SubprocessError):
        return None
    value = result.stdout.strip()
    return value or None


def load_tasks(path: Path) -> list[dict[str, Any]]:
    if not path.is_file():
        raise RunnerError(f"输入文件不存在：{path}")
    tasks: list[dict[str, Any]] = []
    seen: set[str] = set()
    with path.open(encoding="utf-8") as handle:
        for line_number, line in enumerate(handle, start=1):
            if not line.strip():
                continue
            try:
                task = json.loads(line)
            except json.JSONDecodeError as exc:
                raise RunnerError(f"第 {line_number} 行不是合法 JSON：{exc.msg}") from None
            if not isinstance(task, dict):
                raise RunnerError(f"第 {line_number} 行不是 JSON 对象")
            task_id = task.get("task_id")
            if not isinstance(task_id, str) or not task_id.strip():
                raise RunnerError(f"第 {line_number} 行缺少非空 task_id")
            if task_id in seen:
                raise RunnerError(f"task_id 重复：{task_id}")
            seen.add(task_id)
            for field in ("system_prompt", "user_prompt"):
                if not isinstance(task.get(field), str):
                    raise RunnerError(f"任务 {task_id} 缺少字符串字段 {field}")
            tasks.append(task)
    if not tasks:
        raise RunnerError("输入文件没有有效任务")
    return tasks


def completed_task_ids(path: Path) -> set[str]:
    """只把可解析且有 task_id 的行视为已完成；损坏行留待人工核查但不阻塞重启。"""
    if not path.is_file():
        return set()
    completed: set[str] = set()
    with path.open(encoding="utf-8") as handle:
        for line in handle:
            if not line.strip():
                continue
            try:
                row = json.loads(line)
            except json.JSONDecodeError:
                continue
            task_id = row.get("task_id") if isinstance(row, dict) else None
            if isinstance(task_id, str) and task_id:
                completed.add(task_id)
    return completed


def count_lines(path: Path) -> int:
    if not path.is_file():
        return 0
    with path.open(encoding="utf-8") as handle:
        return sum(1 for line in handle if line.strip())


def retry_after_seconds(value: str | None) -> float | None:
    if not value:
        return None
    try:
        return max(0.0, float(value.strip()))
    except ValueError:
        return None


def backoff_seconds(attempt: int, retry_after: float | None) -> float:
    """指数退避 + 抖动；429 若给了 Retry-After 则以其为下限。"""
    if retry_after is not None:
        return retry_after + random.uniform(0.0, 0.5)
    base = min(30.0, 2.0 ** attempt)
    return random.uniform(base * 0.5, base)


def normalize_usage(raw: Any) -> dict[str, int]:
    source = raw if isinstance(raw, dict) else {}

    def number(key: str) -> int:
        value = source.get(key, 0)
        return int(value) if isinstance(value, (int, float)) else 0

    prompt = number("prompt_tokens")
    completion = number("completion_tokens")
    total = number("total_tokens") or prompt + completion
    return {
        "prompt_tokens": prompt,
        "completion_tokens": completion,
        "total_tokens": total,
        "prompt_cache_hit_tokens": number("prompt_cache_hit_tokens"),
        "prompt_cache_miss_tokens": number("prompt_cache_miss_tokens"),
    }


class JsonlSink:
    """串行追加写入；每次写完立即 flush，保证断点续跑看到的是已落盘结果。"""

    def __init__(self, path: Path):
        self.path = path
        self.path.parent.mkdir(parents=True, exist_ok=True)
        self.handle = path.open("a", encoding="utf-8", newline="\n")
        self.lock = asyncio.Lock()

    async def append(self, row: dict[str, Any]) -> None:
        text = json.dumps(row, ensure_ascii=False, separators=(",", ":")) + "\n"
        async with self.lock:
            self.handle.write(text)
            self.handle.flush()

    def close(self) -> None:
        self.handle.close()


class BatchRunner:
    def __init__(self, args: argparse.Namespace, tasks: list[dict[str, Any]], api_key: str):
        self.args = args
        self.tasks = tasks
        self.api_key = api_key
        self.endpoint = args.base_url.rstrip("/") + "/chat/completions"
        self.stop_event = asyncio.Event()
        self.output_sink = JsonlSink(args.output)
        self.failure_sink = JsonlSink(args.failures)
        self.stats_lock = asyncio.Lock()
        self.succeeded = 0
        self.failed = 0
        self.skipped = 0
        self.budget_exhausted = False
        self.usage_totals = {
            "prompt_tokens": 0,
            "completion_tokens": 0,
            "total_tokens": 0,
            "prompt_cache_hit_tokens": 0,
            "prompt_cache_miss_tokens": 0,
        }
        self.models: set[str] = set()
        self.fingerprints: set[str] = set()

    def _payload(self, task: dict[str, Any]) -> dict[str, Any]:
        payload: dict[str, Any] = {
            "model": self.args.model,
            "messages": [
                {"role": "system", "content": task["system_prompt"]},
                {"role": "user", "content": task["user_prompt"]},
            ],
            "temperature": self.args.temperature,
            "max_tokens": self.args.max_tokens,
            "stream": False,
        }
        if self.args.json_mode:
            # DeepSeek 的 JSON mode 仍要求提示词中明确出现 JSON，任务构造侧需遵守。
            payload["response_format"] = {"type": "json_object"}
        return payload

    async def _record_success(self, task: dict[str, Any], body: dict[str, Any], latency_ms: int) -> None:
        choice = (body.get("choices") or [{}])[0]
        message = choice.get("message") or {}
        content = message.get("content")
        if not isinstance(content, str) or not content.strip():
            raise ValueError("响应缺少非空 choices[0].message.content")
        usage = normalize_usage(body.get("usage"))
        record: dict[str, Any] = {
            "task_id": task["task_id"],
            "meta": task.get("meta", {}),
            "content": content,
            "model": body.get("model") or self.args.model,
            "system_fingerprint": body.get("system_fingerprint"),
            "usage": usage,
            "latency_ms": latency_ms,
            "finish_reason": choice.get("finish_reason"),
            "review_status": REVIEW_STATUS,
            "completed_at": utc_now(),
        }
        if self.args.json_mode:
            try:
                record["parsed_json"] = json.loads(content)
            except json.JSONDecodeError:
                record["parsed_json"] = None
                record["parse_error"] = "MODEL_RESPONSE_NOT_VALID_JSON"
        await self.output_sink.append(record)
        async with self.stats_lock:
            self.succeeded += 1
            for key in self.usage_totals:
                self.usage_totals[key] += usage[key]
            self.models.add(record["model"])
            if record["system_fingerprint"]:
                self.fingerprints.add(str(record["system_fingerprint"]))
            if self.args.budget_max_tokens and self.usage_totals["total_tokens"] >= self.args.budget_max_tokens:
                # 已经发出的请求无法撤回；这里停止的是后续派发，属于预算上的安全刹车。
                self.budget_exhausted = True
                self.stop_event.set()

    async def _record_failure(
        self,
        task: dict[str, Any],
        attempt: int,
        error_type: str,
        message: str,
        status_code: int | None,
        latency_ms: int,
    ) -> None:
        record = {
            "task_id": task["task_id"],
            "meta": task.get("meta", {}),
            "attempts": attempt + 1,
            "error_type": error_type,
            "status_code": status_code,
            "message": message[:1000],
            "latency_ms": latency_ms,
            "failed_at": utc_now(),
        }
        await self.failure_sink.append(record)
        async with self.stats_lock:
            self.failed += 1

    async def run_task(self, client, semaphore: asyncio.Semaphore, task: dict[str, Any]) -> None:
        async with semaphore:
            if self.stop_event.is_set():
                return
            payload = self._payload(task)
            headers = {
                "Authorization": f"Bearer {self.api_key}",
                "Content-Type": "application/json",
            }
            last_error: tuple[str, str, int | None] | None = None
            for attempt in range(self.args.max_retries + 1):
                if self.stop_event.is_set():
                    return
                started = time.monotonic()
                retry_after: float | None = None
                try:
                    response = await client.post(self.endpoint, json=payload, headers=headers)
                    latency_ms = int((time.monotonic() - started) * 1000)
                    if response.status_code == 200:
                        try:
                            body = response.json()
                        except ValueError:
                            last_error = ("INVALID_JSON_BODY", "200 响应不是合法 JSON", 200)
                            break
                        try:
                            await self._record_success(task, body, latency_ms)
                        except ValueError as exc:
                            last_error = ("EMPTY_RESPONSE", str(exc), 200)
                            break
                        return
                    retry_after = retry_after_seconds(response.headers.get("Retry-After"))
                    if response.status_code == 429 or 500 <= response.status_code < 600:
                        last_error = (
                            "RETRYABLE_HTTP_ERROR",
                            f"HTTP {response.status_code}: {response.text[:300]}",
                            response.status_code,
                        )
                        # 可重试错误继续走退避；最后一次失败后由循环外统一落盘。
                    else:
                        await self._record_failure(
                            task, attempt, "NON_RETRYABLE_HTTP_ERROR",
                            f"HTTP {response.status_code}: {response.text[:300]}",
                            response.status_code, latency_ms,
                        )
                        return
                except Exception as exc:  # httpx 的超时/连接错误在这里统一归类
                    latency_ms = int((time.monotonic() - started) * 1000)
                    name = type(exc).__name__
                    retryable = httpx is not None and isinstance(
                        exc, (httpx.TimeoutException, httpx.TransportError)
                    )
                    if not retryable:
                        await self._record_failure(
                            task, attempt, "CLIENT_ERROR", f"{name}: {exc}", None, latency_ms
                        )
                        return
                    last_error = ("RETRYABLE_NETWORK_ERROR", f"{name}: {exc}", None)

                if attempt < self.args.max_retries:
                    delay = backoff_seconds(attempt, retry_after)
                    print(
                        f"[retry] {task['task_id']} attempt={attempt + 1} "
                        f"delay={delay:.2f}s reason={last_error[0] if last_error else 'UNKNOWN'}",
                        flush=True,
                    )
                    await asyncio.sleep(delay)

            if last_error is not None:
                error_type, message, status_code = last_error
                await self._record_failure(
                    task, self.args.max_retries, error_type, message, status_code,
                    int((time.monotonic() - started) * 1000),
                )

    async def run(self) -> None:
        pending = deque(self.tasks)
        semaphore = asyncio.Semaphore(self.args.concurrency)
        timeout = httpx.Timeout(self.args.timeout)
        limits = httpx.Limits(max_connections=self.args.concurrency * 2)
        async with httpx.AsyncClient(timeout=timeout, limits=limits, follow_redirects=False) as client:
            async def worker() -> None:
                while True:
                    if self.stop_event.is_set():
                        return
                    try:
                        task = pending.popleft()
                    except IndexError:
                        return
                    await self.run_task(client, semaphore, task)

            await asyncio.gather(*(worker() for _ in range(self.args.concurrency)))
        self.output_sink.close()
        self.failure_sink.close()

        summary = {
            "started_at": self.args.started_at,
            "finished_at": utc_now(),
            "duration_seconds": round(time.monotonic() - self.args.started_monotonic, 3),
            "input_path": str(self.args.input),
            "input_sha256": self.args.input_sha256,
            "output_path": str(self.args.output),
            "output_sha256": sha256_file(self.args.output),
            "output_lines_total": count_lines(self.args.output),
            "failures_path": str(self.args.failures),
            "failures_sha256": sha256_file(self.args.failures),
            "failures_lines_total": count_lines(self.args.failures),
            "tasks_total": len(self.tasks) + self.skipped,
            "skipped_existing": self.skipped,
            "succeeded_this_run": self.succeeded,
            "failed_this_run": self.failed,
            "budget_max_tokens": self.args.budget_max_tokens,
            "budget_exhausted": self.budget_exhausted,
            "usage_totals": self.usage_totals,
            "models": sorted(self.models),
            "system_fingerprints": sorted(self.fingerprints),
            "git_head": git_short_head(),
            "settings": {
                "base_url": self.args.base_url,
                "model": self.args.model,
                "concurrency": self.args.concurrency,
                "json_mode": self.args.json_mode,
                "temperature": self.args.temperature,
                "max_tokens": self.args.max_tokens,
                "max_retries": self.args.max_retries,
                "timeout_seconds": self.args.timeout,
            },
            "review_status": REVIEW_STATUS,
        }
        self.args.summary.parent.mkdir(parents=True, exist_ok=True)
        self.args.summary.write_text(
            json.dumps(summary, ensure_ascii=False, indent=2) + "\n", encoding="utf-8"
        )
        print(
            f"[summary] success={self.succeeded} failed={self.failed} "
            f"skipped={self.skipped} tokens={self.usage_totals['total_tokens']} "
            f"budget_exhausted={self.budget_exhausted}",
            flush=True,
        )
        print(f"[summary] -> {self.args.summary}", flush=True)


def parse_args(argv: list[str] | None = None) -> argparse.Namespace:
    parser = argparse.ArgumentParser(description="异步 DeepSeek 离线批处理执行器")
    parser.add_argument("--input", type=Path, required=True)
    parser.add_argument("--output", type=Path, required=True)
    parser.add_argument("--failures", type=Path, required=True)
    parser.add_argument("--summary", type=Path, required=True)
    parser.add_argument("--concurrency", type=int, default=4)
    parser.add_argument("--json-mode", action="store_true")
    parser.add_argument("--temperature", type=float, default=0.0)
    parser.add_argument("--max-tokens", type=int, default=1024)
    parser.add_argument("--max-retries", type=int, default=3)
    parser.add_argument("--timeout", type=float, default=60.0)
    parser.add_argument("--budget-max-tokens", type=int, default=0)
    parser.add_argument("--base-url", default=os.environ.get("DEEPSEEK_BASE_URL", DEFAULT_BASE_URL))
    parser.add_argument("--model", default=os.environ.get("DEEPSEEK_MODEL", DEFAULT_MODEL))
    args = parser.parse_args(argv)
    if args.concurrency < 1:
        parser.error("--concurrency 必须 >= 1")
    if args.max_tokens < 1:
        parser.error("--max-tokens 必须 >= 1")
    if args.max_retries < 0:
        parser.error("--max-retries 必须 >= 0")
    if args.timeout <= 0:
        parser.error("--timeout 必须 > 0")
    return args


def main(argv: list[str] | None = None) -> int:
    args = parse_args(argv)
    try:
        api_key = os.environ.get("DEEPSEEK_API_KEY", "").strip()
        if not api_key:
            raise RunnerError(
                "缺少 DEEPSEEK_API_KEY；本次未调用任何模型。"
                "请在本机环境变量中配置后重试。"
            )
        if httpx is None:
            raise RunnerError("缺少 httpx，请先安装 `pip install httpx`")
        tasks = load_tasks(args.input)
        completed = completed_task_ids(args.output)
        pending = [task for task in tasks if task["task_id"] not in completed]
    except RunnerError as exc:
        print(f"[batch] 失败：{exc}", file=sys.stderr)
        return 2

    args.started_at = utc_now()
    args.started_monotonic = time.monotonic()
    args.input = args.input.resolve()
    args.output = args.output.resolve()
    args.failures = args.failures.resolve()
    args.summary = args.summary.resolve()
    args.input_sha256 = sha256_file(args.input)

    runner = BatchRunner(args, pending, api_key)
    runner.skipped = len(tasks) - len(pending)
    print(
        f"[batch] tasks={len(tasks)} pending={len(pending)} "
        f"skipped_existing={runner.skipped} concurrency={args.concurrency}",
        flush=True,
    )
    if not pending:
        # 没有待办也写出 summary，方便确认“续跑确实全部跳过”。
        runner.output_sink.close()
        runner.failure_sink.close()
        asyncio.run(runner.run())
        return 0

    try:
        asyncio.run(runner.run())
    except ImportError as exc:
        print(f"[batch] 失败：运行时依赖导入失败：{exc}", file=sys.stderr)
        return 3
    except KeyboardInterrupt:
        print("[batch] 已中断；已完成条目已 flush，可直接重跑续传", file=sys.stderr)
        return 130
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
