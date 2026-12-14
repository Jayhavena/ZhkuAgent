"""可选浏览器回归。使用临时目录、合成判定和本机 Chromium，不读取个人评测历史。"""
import argparse
import json
from pathlib import Path
import shutil
from tempfile import TemporaryDirectory
from threading import Thread

from playwright.sync_api import sync_playwright

from eval_server import make_eval_server


def check(page, port, output):
    errors = []
    page.on("pageerror", lambda error: errors.append(str(error)))
    page.on("dialog", lambda dialog: dialog.accept())
    page.set_default_timeout(15000)

    def click(text):
        page.get_by_text(text, exact=True).first.click()

    def capture(name):
        if output:
            output.mkdir(parents=True, exist_ok=True)
            page.wait_for_timeout(600)
            page.screenshot(path=str(output / (name + ".png")))
        assert page.evaluate("document.documentElement.scrollWidth <= innerWidth"), name
        assert not errors, errors
        print("OK", name, flush=True)

    page.goto(f"http://127.0.0.1:{port}")
    click("加载示例")
    page.locator("canvas").first.wait_for()
    capture("overview")
    click("版本对比")
    page.locator("td button").first.wait_for()
    capture("comparison")
    page.locator("td button").first.click()
    page.get_by_text("返回对比列表").wait_for()
    capture("detail")
    click("开始双侧盲评")
    page.locator(".side").first.wait_for()
    capture("blind")
    page.set_viewport_size(dict(width=390, height=844))
    capture("mobile")
    for index in range(12):
        page.locator(".side").first.wait_for()
        for control in page.locator(".claim input[value=true]").all():
            control.check()
        for control in page.locator(".outcome select").all():
            control.select_option("COMPLETE_ANSWER")
        for control in page.locator('input[value="FAIL"]').all():
            control.check()
        page.locator("button[type=submit]").click()
        page.get_by_text(f"已保存 {index + 1} / 12 题", exact=True).wait_for()
        if index == 0:
            page.reload()
            page.get_by_text("已保存 1 / 12 题", exact=True).wait_for()
    click("锁定并查看对比")
    page.get_by_text("单人盲评已锁定").wait_for()
    capture("mobile-comparison")
    page.set_viewport_size(dict(width=1440, height=900))
    click("错题与回归")
    page.locator("details").first.wait_for()
    capture("failures")
    click("新建评测")
    click("导入外部结果")
    sample = dict(taskId="demo", runId="run-001", traceId="trace-campus-demo", reason="MISSING_CLAUSE",
                  question="公选课学分不够，补考通过后可以计入吗？", answerSummary="请咨询教务处。",
                  latencyMs=928, runTrace=dict(runId="run-001", skill_id="elective-credit", has_defaults=True,
                      skill_checks=[dict(tool="retake-rules", status="UNAVAILABLE")],
                      run_steps=[dict(stage=name, ms=ms) for name, ms in
                                 [("CONTEXT", 1), ("RETRIEVE", 126), ("PLAN", 210), ("TOOL", 80),
                                  ("GENERATE", 402), ("VERIFY", 5)]], grand_total_tokens=812))
    page.locator("input[type=file]").set_input_files(dict(name="sample.jsonl", mimeType="application/json",
                                                        buffer=json.dumps(sample).encode()))
    click("导入")
    click(sample["question"])
    page.get_by_text("retake-rules · 工具不可用", exact=True).first.wait_for()
    page.get_by_text("elective-credit · 携带默认条件").wait_for()
    capture("feedback-trace")
    click("错题与回归")
    page.get_by_text(sample["question"], exact=True).first.click()
    page.get_by_label("确认根因").first.fill("补查不可用时遗漏了补考条件")
    page.get_by_label("永久加入回归集").first.check()
    page.get_by_label("预期终态").first.select_option("QUALIFIED_ANSWER")
    page.get_by_label("核验要点").first.fill("区分补考资格与公选课学分认定条件")
    page.get_by_label("入学年级").first.fill("2025")
    capture("feedback-gold")
    page.set_viewport_size(dict(width=390,height=844))
    capture("feedback-mobile")
    click("保存记录")
    page.get_by_text("已保存记录", exact=False).first.wait_for()
    assert page.get_by_label("核验要点").first.is_disabled()
    page.set_viewport_size(dict(width=1440,height=900))
    click("新建评测")
    page.locator("form").first.locator("select").first.select_option("dev")
    click("四组对照实验")
    click("填入两道示例题")
    assert page.locator("textarea").input_value().count('"caseId"') == 2
    capture("experiment")
    page.locator("form").first.locator("select").first.select_option("replay")
    click("环境预检")
    click("启动评测")
    page.get_by_text("符合预期 6 / 6", exact=True).wait_for()
    capture("replay")
    with page.expect_download() as download:
        click("导出报告")
    assert "NOT_EVALUABLE" in download.value.path().read_text(encoding="utf-8")


if __name__ == "__main__":
    parser = argparse.ArgumentParser()
    parser.add_argument("--screenshots", type=Path)
    args = parser.parse_args()
    with TemporaryDirectory() as temp, make_eval_server(0, Path(temp)) as server, sync_playwright() as pw:
        Thread(target=server.serve_forever, daemon=True).start()
        browser = pw.chromium.launch(executable_path=shutil.which("chromium"), headless=True)
        try:
            check(browser.new_page(viewport=dict(width=1440, height=900)), server.server_port, args.screenshots)
        finally:
            browser.close()
            server.shutdown()
