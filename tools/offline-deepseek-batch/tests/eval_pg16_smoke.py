"""显式运行的隔离 PG16 验收。默认严格要求原始切片，--dev-only 只验证已核验的开发集原文。"""
import argparse
from collections import Counter
from contextlib import contextmanager
from http.server import BaseHTTPRequestHandler, ThreadingHTTPServer
import json
import os
from pathlib import Path
import re
import secrets
import subprocess
import sys
import tempfile
import threading
import time
import xml.etree.ElementTree as ET

sys.path.insert(0, str(Path(__file__).resolve().parents[1] / "review_ui"))
from eval_datasets import ELECTIVE_REGULATION, ROOT, P0, load_cases
from eval_execution import _jar, _probe
from eval_runs import Runs
from eval_storage import read, write

IMAGE = "pgvector/pgvector:0.8.6-pg16-bookworm"


def command(*args):
    return subprocess.check_output(args, text=True, cwd=ROOT, timeout=180).strip()


@contextmanager
def database():
    name = "eval_s1_" + secrets.token_hex(8)
    os.environ.update(POSTGRES_DB=name, POSTGRES_PASSWORD=secrets.token_hex(24), POSTGRES_USER="eval_fixture")
    cid = command("docker", "run", "--rm", "-d", "--name", name, "-p", "127.0.0.1::5432",
                  "-e", "POSTGRES_DB", "-e", "POSTGRES_PASSWORD", "-e", "POSTGRES_USER", IMAGE)
    try:
        port = int(command("docker", "port", cid, "5432/tcp").rsplit(":", 1)[1])
        if port < 10000 or port == 54329:
            raise ValueError("临时库端口不安全")
        os.environ.update(ZHKU_DB_URL=f"jdbc:postgresql://127.0.0.1:{port}/{name}",
                          ZHKU_DB_USER="eval_fixture", ZHKU_DB_PASSWORD=os.environ["POSTGRES_PASSWORD"])
        for _ in range(90):
            if subprocess.call(["docker", "exec", cid, "pg_isready", "-h", "127.0.0.1", "-U", "eval_fixture",
                                "-d", name], stdout=subprocess.DEVNULL) == 0:
                break
            time.sleep(1)
        else:
            raise TimeoutError("临时 PG16 未就绪")
        yield
    finally:
        command("docker", "stop", "-t", "3", cid)
        for _ in range(50):
            if not command("docker", "ps", "-aq", "--filter", "id=" + cid):
                break
            time.sleep(.2)
        else:
            raise AssertionError("临时容器没有自动清理")
        print("cleanupConfirmed=true")


class Provider(BaseHTTPRequestHandler):
    counts = Counter()
    inject = False

    def log_message(self, *_):
        pass

    def do_POST(self):
        data = json.loads(self.rfile.read(int(self.headers["Content-Length"])))
        self.counts[self.path] += 1
        out = dict(model=data["model"], usage=dict(prompt_tokens=10, completion_tokens=5, total_tokens=15))
        if self.path == "/embedding":
            values = data["input"]
            if isinstance(values, str):
                values = [values]
            vectors = []
            for i, item in enumerate(values):
                vector = [0] * 1024
                for byte in item.strip().encode():
                    vector[byte] += 1
                vectors.append(dict(index=i, embedding=vector))
            out.update(data=vectors)
        elif self.path == "/rerank":
            docs = data.get("documents") or data["input"]["documents"]
            out.update(results=[dict(index=i, relevance_score=max(.01, .99-i*.05)) for i in range(len(docs))])
        elif self.path == "/chat":
            prompt = data["messages"][-1]["content"]
            assert "仅供评分的陷阱" not in str(data["messages"])
            if "补查调度器" in data["messages"][0]["content"]:
                action = dict(action="finish") if json.loads(prompt)["checks"] else dict(
                    action="search", tool="graduation-credits")
                message = dict(role="assistant", content=json.dumps(action))
                out.update(choices=[dict(index=0, finish_reason="stop", message=message)])
                return self._reply(out)
            match = re.search(r"\[(P\d+-S\d+)\] ([^\n]+)", prompt)
            if not match:
                raise AssertionError("提示中无可核验的引用区间")
            span, quote = match.groups()
            if Provider.inject and Provider.inject in prompt:
                span = "P999-S999"
                Provider.inject = False
            payload = dict(decision="ANSWER", claims=[dict(statement=quote[:100], spanIds=[span])],
                           unaddressed_gaps=[])
            message = dict(role="assistant", content=json.dumps(payload, ensure_ascii=False))
            out.update(choices=[dict(index=0, finish_reason="stop", message=message)])
        else:
            self.send_error(404)
            return
        self._reply(out)

    def _reply(self, out):
        raw = json.dumps(out).encode()
        self.send_response(200)
        self.send_header("Content-Type", "application/json")
        self.send_header("Content-Length", str(len(raw)))
        self.end_headers()
        self.wfile.write(raw)


def exercise(root, cases, dataset, selected):
    ready = _probe(_jar(), cases)
    assert not ready["unmapped"] and ready["caseCount"] == len(cases)
    assert ready["anchorCount"] == (68 if dataset == "frozen" else 10)
    print("preflight", dataset, ready["caseCount"], ready["anchorCount"], ready["corpusHash"])
    runs = Runs(root)
    plan = dict(dataset=dataset, mode="online", maxCalls=90, maxTokens=200000, seconds=180)
    check = runs.preflight(plan)
    assert check["ready"] and check["total"] == len(cases) and not Provider.counts, check
    plan["caseIds"] = selected

    def launch(ticket):
        assert ticket["ready"], ticket
        job = runs.launch(dict(token=ticket["token"], confirmOnline=True))
        for _ in range(1000):
            with runs.lock:
                job = runs.jobs[job["id"]]
                if job["status"] != "RUNNING":
                    break
            time.sleep(.2)
        rows = runs.rows(job)
        print(job["status"], job["reason"], [r["status"] for r in rows], [r.get("errors") for r in rows],
              job.get("execution"), "requests", dict(Provider.counts), flush=True)
        return job, rows

    current = [c for c in cases if c["caseId"] in selected]
    Provider.inject = current[1]["question"][-10:]
    initial, rows = launch(runs.preflight(plan))
    assert initial["status"] == "COMPLETE" and not Provider.inject
    assert all(r["status"] == "DONE" and any(c["valid"] for c in r["citations"]) for r in rows)
    assert all(Provider.counts[k] for k in ("/chat", "/embedding", "/rerank"))
    # 生产管线对第一次无效区间执行结构化重写，修复后的终态不应被误判失败。
    assert any(e["stage"] == "verification" and "2 次" in e["detail"] for e in rows[1]["trace"])
    print("invalid span recovered", selected[1], [r["verdict"] for r in rows])
    first = Provider.counts["/embedding"]
    repeated, _ = launch(runs.preflight(plan))
    assert repeated["execution"]["embeddingCache"]["hits"] > 0 and first == Provider.counts["/embedding"]
    assert repeated["status"] == "COMPLETE"
    stopped, _ = launch(runs.preflight(dict(plan, maxCalls=2)))
    assert stopped["status"] == "HALTED" and stopped["cumulativeCalls"] == 2
    child, rows = launch(runs.resume(stopped, {"maxCalls": 90}))
    assert child["status"] == "COMPLETE" and child["cumulativeCalls"] == 2 + child["execution"]["calls"]
    assert child["cumulativeTokens"] > stopped["cumulativeTokens"]
    print("resume", child["cumulativeCalls"], child["cumulativeTokens"], "cache", first, "-> 0")
    feedback = dict(taskId="example", runId="demo", traceId="trace", reason="BAD_ANSWER",
                    question=rows[0]["question"], answerSummary={"claims":[rows[0]["answer"]]}, actor_hash="remove")
    job = runs.import_run(dict(jsonl=json.dumps(feedback)), True)
    case = runs.rows(runs.jobs[job["id"]])[0]
    runs.annotate(dict(runId=job["id"], caseId=case["caseId"], state="OPEN", rootCause="待复核引用",
                       fix="", enrolled=True))
    assert len(runs._regression()) == 1
    print("feedback enrolled=1 online_api_calls=0")
    if dataset == "dev":
        matrix(runs, launch)
    runs.guard.close()


def matrix(runs, launch):
    source = (Path(__file__).resolve().parents[1]/"review_ui/experiment-example.jsonl").read_text()
    source = source.replace("断言个人能否毕业", "仅供评分的陷阱")
    ticket = runs.preflight(dict(dataset="dev", mode="online", matrix=True, source=source,
                                 maxCalls=100, maxTokens=200000, seconds=240))
    batch, rows = launch(ticket)
    assert batch["status"] == "COMPLETE" and len(rows) == 8
    report = runs.describe(batch, True)["comparison"]
    print("MATRIX", json.dumps(report, ensure_ascii=False), flush=True)
    assert report["D"]["checks"] == 1 and report["D"]["plans"] == 2
    assert all(not report[arm]["plans"] for arm in "ABC")
    assert all(report[arm]["conditions"]["rate"] == 1 for arm in "BCD")
    assert all(report[arm]["routing"]["rate"] == 1 for arm in "CD")
    assert sum(group["calls"] for group in report.values()) == batch["cumulativeCalls"]
    ids = batch["groups"]
    assert len(runs.pair(ids["C"], ids["D"])["pairs"]) == 2
    assert all(row["followUp"] == (row["variant"] != "A" and row["sourceId"] == "DEMO-02")
               for row in rows)



def main():
    parser = argparse.ArgumentParser()
    parser.add_argument("--dev-only", action="store_true")
    args = parser.parse_args()
    if not _jar():
        raise ValueError("需先执行 Maven package")
    with tempfile.TemporaryDirectory() as tmp:
        temp = Path(tmp)
        if args.dev_only:
            dataset, ids = "dev", ["RFE-001", "RFE-003", "RFE-005"]
            cases = load_cases(dataset)
            b03 = read(ROOT / "docs/product/rule-check-2025-b03-publication-review.json")
            assert b03["sourceFileSha256"] == read(P0/"scope-lock.json")["corpusInventory"]["sourcePdfSha256"]
            chunks = temp / "development.jsonl"
            write(chunks, [dict(chunkId=c["locatorId"], chunkRole="PARENT", chunkIndex=i,
                                text=c["content"], contentChecksum=c["contentChecksum"],
                                sourceLocator="p."+str(c["printedPage"]), clauseId=c["content"].split()[0],
                                hierarchyPath=ELECTIVE_REGULATION+" > "+c["content"].split()[0])
                           for i,c in enumerate(b03["clauses"])], lines=True)
        else:
            dataset, ids = "frozen", ["R2-EL-01", "R2-AS-03", "R2-AC-05"]
            chunks = Path(os.environ["ZHKU_EVAL_CHUNKS"]).resolve()
            os.environ["ZHKU_EVAL_CHUNKS"] = str(chunks)
            cases = load_cases(dataset, chunks)
            assert len(cases) == 48
        report = next((ROOT/"knowledge/target/surefire-reports").glob("TEST-*.EvalBatchRunTest.xml"))
        cp = ET.parse(report).find(".//property[@name='java.class.path']").attrib["value"]
        with database(), ThreadingHTTPServer(("127.0.0.1", 0), Provider) as server:
            os.environ.update(DASHSCOPE_API_KEY="loopback-placeholder", ZHKU_EVAL_LOOPBACK_ONLY="true",
                              ZHKU_VECTOR_CACHE_DIR=str(temp/"cache"))
            for key in ("embedding", "rerank", "chat"):
                os.environ[f"ZHKU_RULE_AGENT_ONLINE_{key.upper()}_ENDPOINT"] = f"http://127.0.0.1:{server.server_port}/{key}"
            print(command("java", "-cp", cp, "com.zhku.knowledge.ruleagent.EvalPg16Fixture", str(chunks)).splitlines()[-3:])
            threading.Thread(target=server.serve_forever, daemon=True).start()
            try:
                exercise(temp/"runs", cases, dataset, ids)
            finally:
                server.shutdown()


if __name__ == "__main__":
    main()
