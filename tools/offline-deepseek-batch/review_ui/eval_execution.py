"""预检和受限的 JVM 入口。网页不能提供命令、密钥、文件名或模型地址。"""
import eval_experiment as experiment
import json
import os
from pathlib import Path
import shutil
import subprocess
import tempfile

from eval_datasets import P0, ROOT, handbook_anchors, load_cases
from eval_storage import checksum, digest, read, write
from p0.collect_env_fingerprint import collect_db_schema_version, collect_git_state

BATCH = "com.zhku.knowledge.ruleagent.RuleAgentEvalBatchCli"
REPLAY = "com.zhku.knowledge.eval.chain.AgentEvalChainMain"
SUITE = ROOT / "knowledge/src/test/resources/agent-eval-chain/suite-v1.json"
ARCHIVE = ROOT / "docs/agent/eval/chain/2026-11-08/report.json"
CHUNKS = ROOT / "artifacts/deepseek-batch-20261204/inputs/chunks_2025.jsonl"
MESSAGES = {
    "DB_UNAVAILABLE": "无法只读连接 PostgreSQL，请检查数据库地址、账号与手册入库状态",
    "DB_PASSWORD_MISSING": "启动环境缺少 ZHKU_DB_PASSWORD",
    "MODEL_KEY_MISSING": "启动环境缺少 DASHSCOPE_API_KEY",
    "MODEL_CONFIG_INVALID": "在线模型或检索配置无效",
    "ANCHOR_MAPPING_FAILED": "题集锚点与数据库原文无法唯一对应",
    "SOFT_LIMIT": "调用预算达到 80%，已暂停派发",
    "TOKEN_LIMIT": "对话 Token 额度不足，已停止派发",
    "CALL_LIMIT": "调用上限已触发",
    "TIME_LIMIT": "运行时限已触发",
    "STOPPED": "已手动停止",
    "CIRCUIT_OPEN": "触发质量或执行异常熔断",
    "COMPLETED": "执行完成",
}


def java_command(jar, main, *args):
    return ["java", "-Dloader.main=" + main, "-cp", str(jar),
            "org.springframework.boot.loader.launch.PropertiesLauncher", *map(str, args)]


def _jar():
    jars = list((ROOT / "knowledge/target").glob("knowledge-*-controlled.jar"))
    return jars[0] if len(jars) == 1 and shutil.which("java") else None


def _input(folder, cases):
    # 参考要点、陷阱、期望判定不进入执行管线。
    rows = [{k: c[k] for k in ("caseId", "question", "anchors", "variant", "scenario") if k in c}
            for c in cases]
    write(folder / "input.jsonl", rows, lines=True)
    return ["--input", folder / "input.jsonl", "--out", folder]


def _probe(jar, cases):
    with tempfile.TemporaryDirectory() as temp:
        folder = Path(temp)
        args = java_command(jar, BATCH, "--preflight", *_input(folder, cases))
        result = subprocess.run(args, cwd=ROOT, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL, timeout=75)
        if not (folder / "ready.json").is_file():
            raise ValueError("批测入口启动失败，请用 JDK 21 重新构建 controlled.jar")
        report = read(folder / "ready.json")
        if result.returncode or not report.get("ready"):
            messages = [MESSAGES.get(code, "预检失败 " + code) for code in report["errors"]]
            messages.extend(f"{item['caseId']} · {item['key']}" for item in report["unmapped"][:5])
            raise ValueError("，".join(messages) or "预检失败")
        return report


def check(dataset, mode, topic, regression, carry, case_ids=None, matrix=False, source=None, saved=None):
    jar = _jar() if mode != "demo" and dataset != "safety" else None
    chunks = Path(os.environ.get("ZHKU_EVAL_CHUNKS", str(CHUNKS)))
    if dataset == "frozen" and not chunks.is_file():
        raise ValueError("缺少冻结集绑定的 2025 手册切片，请在启动前设置 ZHKU_EVAL_CHUNKS")
    if matrix and saved is not None:
        cases = saved
    elif dataset == "replay":
        cases = [dict(caseId=r["caseId"], question=r["title"], topic="工程回放") for r in read(ARCHIVE)["results"]]
    elif dataset == "regression":
        cases = regression
    else:
        cases = load_cases(dataset, chunks if dataset == "frozen" else None)
    if matrix and saved is None:
        extra = {}
        if isinstance(source, str) and "clause-" in source and chunks.is_file():
            extra = handbook_anchors(chunks)
        cases = experiment.prepare(cases, source, extra_anchors=extra)
    cases = [c for c in cases if not topic or c["topic"] == topic]
    if case_ids is not None and saved is None:
        if dataset not in ("dev", "frozen") or not isinstance(case_ids, list) or not all(
                isinstance(k, str) for k in case_ids):
            raise ValueError("仅可选择开发集或冻结集中的题号")
        selected = set(case_ids)
        cases = [c for c in cases if c["caseId"] in selected]
        if len(cases) != len(case_ids):
            raise ValueError("题号不存在或重复")
    if not cases:
        raise ValueError("当前题集没有匹配的题目")
    if matrix and saved is None:
        cases = experiment.expand(cases)
    pending = [c for c in cases if c["caseId"] not in carry]
    if not pending:
        raise ValueError("没有需要重跑的题目")
    if mode == "online" and not jar:
        raise ValueError("请使用 JDK 21 构建唯一的 knowledge-*-controlled.jar")
    if mode == "online" and not all(os.environ.get(k, "").strip() for k in ("DASHSCOPE_API_KEY", "ZHKU_DB_PASSWORD")):
        raise ValueError("请检查启动进程的 DASHSCOPE_API_KEY 和 ZHKU_DB_PASSWORD 环境变量")
    branch, commit, dirty = collect_git_state(ROOT)
    fp = dict(branch=branch, git=commit, dirty=dirty["dirtyDiffHash"], jar=checksum(jar) if jar else None,
              dataset=dataset, cases=digest(cases), mode=mode, rubric=checksum(P0 / "p0_5_rubric_v1.md"),
              grader=checksum(Path(__file__).with_name("eval_metrics.py")), models={}, corpus=dataset)
    ready = None
    if mode == "online":
        ready = _probe(jar, pending)
        if matrix:
            if ready.get("experimentSchema") != 1:
                raise ValueError("当前受控 JAR 不支持四组对照，请重新构建")
            fp["experiment"] = checksum(Path(experiment.__file__))
        fp.update(config=ready["configHash"], prompt=ready["promptHash"], corpus=ready["corpusHash"], models=ready["models"],
                  schema=collect_db_schema_version(ROOT)["latestVersion"])
        if dataset == "frozen":
            fp["chunks"] = checksum(chunks)
    elif dataset == "replay":
        fp["archive"] = checksum(ARCHIVE)
    return cases, pending, fp, ready


def _run(command, seconds, lock_fd, offline=False):
    env = os.environ.copy()
    if offline:
        for key in ("DASHSCOPE_API_KEY", "ZHKU_DB_PASSWORD", "DEEPSEEK_API_KEY"):
            env.pop(key, None)
    # 父服务意外退出时 JVM 仍持有目录锁，避免重启后对在途的同一批次重复扣费。
    return subprocess.run(command, cwd=ROOT, env=env, stdout=subprocess.DEVNULL, stderr=subprocess.DEVNULL,
                          pass_fds=(lock_fd,), timeout=seconds + 90).returncode


def budget_options(data):
    tokens = data.get("maxTokens")
    if tokens is None and os.environ.get("ZHKU_RULE_AGENT_TOKEN_ALLOWANCE"):
        try:
            tokens = int(os.environ["ZHKU_RULE_AGENT_TOKEN_ALLOWANCE"])
        except ValueError:
            raise ValueError("环境中的 Token 上限无效") from None
    if tokens is not None and (type(tokens) is not int or not 1 <= tokens <= 2**53 - 1):
        raise ValueError("Token 上限须为正整数")
    # 浏览器只能选择预定缓存目录。自定义绝对路径由本机启动环境授权。
    configured = os.environ.get("ZHKU_VECTOR_CACHE_DIR")
    default = ROOT / "artifacts/eval-vector-cache"
    directory = data.get("vectorCacheDir") or configured
    if directory:
        if not isinstance(directory, str):
            raise ValueError("向量缓存目录无效")
        path = (ROOT / directory).resolve()
        if path != default and (not configured or path != (ROOT / configured).resolve()):
            raise ValueError("请通过 ZHKU_VECTOR_CACHE_DIR 指定外部向量缓存目录")
        if path == default and not default.is_symlink():
            path.mkdir(mode=0o700, parents=True, exist_ok=True)
            if not (path / ".gitignore").exists():
                (path / ".gitignore").write_text("*\n")
        directory = str(path)
    return tokens, directory


def execute(folder, plan, lock_fd):
    jar = _jar()
    if not jar or checksum(jar) != plan["fp"]["jar"]:
        raise ValueError("预检后构建产物已变化")
    args = _input(folder, plan["pending"])
    write(folder / "ready.json", plan["ready"])
    command = java_command(jar, BATCH, *args, "--max-calls", plan["maxCalls"], "--seconds", plan["seconds"])
    if plan.get("maxTokens") is not None:
        command += ["--max-tokens", str(plan["maxTokens"])]
    if plan.get("vectorCacheDir"):
        command += ["--vector-cache-dir", plan["vectorCacheDir"]]
    code = _run(command, plan["seconds"], lock_fd)
    if not (folder / "summary.json").exists():
        raise ValueError("执行失败，请检查预检后题集、知识库或模型配置是否发生变化")
    summary = read(folder / "summary.json")
    if code and summary["reason"] == "COMPLETED":
        raise ValueError("批测进程异常退出")
    return summary


def progress(folder):
    path = folder / "results.jsonl"
    if not path.exists():
        return []
    # JVM 逐题 flush。崩溃或并发读取时最后一行可能未写完，此时仅保留完整记录。
    with path.open("rb") as stream:
        return [json.loads(line) for line in stream if line.endswith(b"\n")]


def replay(folder, fp, lock_fd):
    if fp["jar"]:
        jar = _jar()
        if not jar or checksum(jar) != fp["jar"]:
            raise ValueError("回放构建已变化")
        code = _run(java_command(jar, REPLAY, "run", "--suite", SUITE, "--repo-root", ROOT, "--out", folder),
                    90, lock_fd, offline=True)
        report = read(folder / "report.json")
        if code and report.get("suiteId") != "agent-eval-chain-v1":
            raise ValueError("工程回放失败")
    else:
        report = read(ARCHIVE)
    rows = []
    for record in report["results"]:
        rows.append(dict(
            caseId=record["caseId"], topic="工程回放", question=record["title"], status="DONE",
            verdict=record["verdict"], expectedOutcome=record["expectedVerdict"],
            outcome=record["actualTaskStatus"], answer=record["note"],
            trace=[dict(stage=action, detail="归档动作") for action in record["actionTypes"]],
            reasons=record["details"], tags=[], cause="", metrics={"calls": 0},
        ))
    return rows, {k: report[k] for k in ("matched", "passed", "failed", "notEvaluable")}
