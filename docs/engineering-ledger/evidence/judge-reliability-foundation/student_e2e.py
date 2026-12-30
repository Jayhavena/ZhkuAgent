"""仅在已授权的隔离环境手动运行。前端本机 4178，代理到专用测试后端。"""
import os
from pathlib import Path
import re
import secrets
import sys

sys.path.insert(0, str(Path(__file__).resolve().parents[4] / "tools/offline-deepseek-batch/review_ui"))
from eval_datasets import load_cases
from eval_judge import project, online_poll, CONTACT, PRIVATE, encode


def run(page):
    user = "test" + secrets.token_hex(5)
    password = secrets.token_hex(14) + "Az4!"
    page.goto("http://127.0.0.1:4178/register")
    for mode in ("register", "login"):
        if mode == "login":
            page.wait_for_url("**/login**")
        page.locator("#account-username").fill(user)
        page.locator("#account-password").fill(password)
        if mode == "register":
            page.locator("#confirm-password").fill(password)
        page.locator("form button[type=submit]").click()
    case = next(c for c in load_cases("dev") if c["caseId"] == "RFE-001")
    snapshots = []
    page.on("response", lambda r: snapshots.append(r) if re.search(r"/tasks/[a-f0-9-]{36}$", r.url) else None)
    page.get_by_test_id("question-home").fill(case["question"])
    page.get_by_test_id("submit-question").click()
    page.get_by_test_id("answer-status").wait_for(timeout=90000)
    result = snapshots[-1].json()["result"]
    claims = [
        dict(text=c["text"], citationIds=[
            e["evidenceId"] for e in result["evidenceRelations"]
            if e["role"] == "CLAIM" and e["targetId"] == c["id"] and e["subquestionId"] == q["id"]
        ]) for q in result["items"] for c in q["claims"]
    ]
    visible = page.locator("body").inner_text()
    if not claims or not all(c["text"] in visible for c in claims):
        raise ValueError("页面缺少任务主张")
    item = project(case, dict(claims=claims, citations=result["evidence"],
                              answer=" ".join(c["text"] for c in claims)))
    payload = encode(item)
    key = os.environ["DASHSCOPE_API_KEY"]
    if CONTACT.search(payload) or PRIVATE.search(payload) or key in payload or len(payload.encode()) > 24000:
        raise ValueError("投影内容未通过预检")
    panel = online_poll(item, key)
    print(len(claims), len(item["citations"]), result["coverage"], panel["rating"],
          panel["tokensTotal"], [(v["family"], v["rating"], v["error"]) for v in panel["votes"]])
    if panel["rating"] != "PASS":
        raise SystemExit("机器未一致通过，须复核")


if __name__ == "__main__":
    if sys.argv[1:] != ["--isolated-pg16-send-to-dashscope"] or not os.getenv("DASHSCOPE_API_KEY", "").strip():
        raise SystemExit("须确认隔离库、外发授权并配置评审服务")
    from playwright.sync_api import sync_playwright
    with sync_playwright() as pw:
        browser = pw.chromium.launch(executable_path="/usr/bin/chromium", headless=True)
        try:
            run(browser.new_page(viewport=dict(width=390, height=844)))
        finally:
            browser.close()
