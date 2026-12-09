"""本批只读输入及原子产物写入。"""

import json
import os
from pathlib import Path
import tempfile

ROOT = Path(__file__).resolve().parents[3]
BATCH = ROOT / "artifacts/deepseek-batch-20261204"
INPUT = BATCH / "inputs"
OUTPUT = BATCH / "outputs"
EXT = OUTPUT / "ext"


def read_json(path):
    return json.loads(path.read_text(encoding="utf-8"))


def read_rows(path):
    return [json.loads(line) for line in path.read_text(encoding="utf-8").splitlines()
            if line.strip()]


def index(rows, key):
    result = {}
    for row in rows:
        value = row[key]
        if value in result:
            raise ValueError(f"重复的 {key}: {value}")
        result[value] = row
    return result


def read_chunks():
    return index(read_rows(INPUT / "chunks_2025.jsonl"), "chunkId")


def dump(data):
    return json.dumps(data, ensure_ascii=False)


def jsonl(rows):
    return "".join(dump(row) + "\n" for row in rows)


def atomic_write(path, text):
    # 临时文件与目标同目录，保证替换原子性，也避免半行令断点数据不可读。
    path.parent.mkdir(parents=True, exist_ok=True)
    fd, name = tempfile.mkstemp(dir=path.parent, prefix=f".{path.name}.")
    try:
        with os.fdopen(fd, "w", encoding="utf-8", newline="\n") as handle:
            handle.write(text)
            handle.flush()
            os.fsync(handle.fileno())
        os.replace(name, path)
        directory = os.open(path.parent, os.O_RDONLY | os.O_DIRECTORY)
        try:
            os.fsync(directory)
        finally:
            os.close(directory)
    finally:
        Path(name).unlink(missing_ok=True)
