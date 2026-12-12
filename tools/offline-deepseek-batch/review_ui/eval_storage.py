"""仅供本机评测进程使用，调用方持有工作目录独占锁。"""
import hashlib
import json
import os
import tempfile
from datetime import datetime, timezone


def now():
    return datetime.now(timezone.utc).isoformat(timespec="microseconds")


def encode(value):
    return json.dumps(value, ensure_ascii=False, sort_keys=True, allow_nan=False, separators=(",", ":"))


def digest(value):
    return hashlib.sha256(encode(value).encode()).hexdigest()


def checksum(path):
    with path.open("rb") as file:
        return hashlib.file_digest(file, "sha256").hexdigest()


def read(path):
    return json.loads(path.read_bytes())


def write(path, value, lines=False):
    path.parent.mkdir(mode=0o700, parents=True, exist_ok=True)
    data = "".join(encode(row) + "\n" for row in value) if lines else encode(value) + "\n"
    with tempfile.NamedTemporaryFile("w", encoding="utf-8", dir=path.parent, delete=False) as tmp:
        tmp.write(data)
        tmp.flush()
        os.fsync(tmp.fileno())
    os.replace(tmp.name, path)


def checked(path, expected):
    data = read(path)
    if digest(data) != expected:
        raise ValueError("评测档案的校验摘要不匹配，请恢复原始记录")
    return data
