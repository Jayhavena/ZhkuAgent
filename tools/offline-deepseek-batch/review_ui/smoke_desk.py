"""仅用临时副本演练两位审阅者和第三人，不向原始批次写入任何评分。"""
import argparse
from pathlib import Path
import shutil
from tempfile import TemporaryDirectory
from threading import Thread

from playwright.sync_api import sync_playwright, expect

from eval_server import make_eval_server
from eval_storage import read


def exercise(browser, url, folder, role, capture, *, failure=False):
    mobile = role == "B"
    page = browser.new_page(viewport=dict(width=390 if mobile else 1360, height=870))
    errors = []
    page.on("pageerror", lambda e: errors.append(str(e)))
    page.set_default_timeout(6500)
    text = lambda value: page.get_by_text(value, exact=True)
    form = read(folder / (role + ".json"))
    size = len(form["rows"])

    def login(name):
        page.goto(url)
        page.locator('input[type=file]').set_input_files(folder / (role + ".json"))
        page.get_by_placeholder("字母开头", exact=False).fill(name)
        with page.expect_response("**/desk/open") as res:
            text("开始或继续审阅").click()
        return res.value

    if role != "A":
        assert login("exercise_a").status == 400
    response = login("exercise_" + role.lower())
    assert response.ok
    data = response.json()
    assert len(data["rows"]) == size
    for key in ('"machine"', '"source"', '"caseId"', '"reviewer"', '"tokens"', '"votes"', "演练备注"):
        assert key not in response.text(), key
    assert page.request.get(url + "/api/eval/runs").status == 404
    assert page.request.post(url + "/api/eval/desk/open", headers={"Origin": url},
                             data={"tokens": ["bad"], "reviewer": "guest"}).status == 403
    expect(page.locator(".workspace")).to_be_visible()
    assert page.locator(".choices [aria-pressed=true]").count() == 0
    assert text("提交本批").is_disabled()
    if role == "C":
        expect(page.locator(".focus").first).to_be_visible()
    if role == "A":
        page.locator("textarea").fill("演练备注")
        expect(text("已保存")).to_be_visible()
        data = login("exercise_a").json()
        expect(page.locator("textarea")).to_have_value("演练备注")
        stale = page.request.post(url + "/api/eval/desk/save", headers={"Origin": url},
                                  data={"tokens": [r["token"] for r in form["rows"]],
                                        "reviewer": "exercise_a", "version": 0})
        assert stale.status == 400
        page.locator(".timer").click()
        expect(page.locator("textarea")).not_to_be_visible()
        page.locator(".timer").click()
        expect(text("已保存")).to_be_visible()
    for i, row in enumerate(data["rows"]):
        expect(text("问题 " + str(i + 1))).to_be_visible()
        ev = row["evidence"]
        assert page.evaluate("document.documentElement.scrollWidth <= innerWidth")
        if len(ev["claims"]) > 1:
            page.locator(".claim").nth(1).click()
            expect(page.locator(".linked b").first).to_have_text(ev["claims"][1]["citationIds"][0])
        if capture and i == 0:
            page.screenshot(path=str(capture / f"desk-{size}-{role}.png"), full_page=True)
        for j, group in enumerate(page.locator(".choices").all()):
            # 明确遗漏不能搭配不可判。普通演练保留一项分歧，其余题验证双方均不可判。
            differs = role == "B" and (failure or i == 0) and j == len(ev["claims"])
            pick = ("否" if failure else "是") if differs else "不确定"
            group.get_by_text(pick, exact=True).click()
        page.locator("select").select_option(ev["allowedOutcomes"][0])
        page.locator("textarea").fill("演练备注，仅用于验证流转")
        page.locator("textarea").blur()
        if failure:
            page.locator(".risks button").first.click()
            page.keyboard.press("1")
            assert text("提交本批").is_disabled()
        page.keyboard.press("2" if failure else "3")
        expect(page.locator('.bar button[aria-pressed=true]')).to_contain_text("失败" if failure else "不可判")
        page.wait_for_timeout(1150)
        if i+1 < size:
            text("下一题").click()
    text("提交本批").click()
    text("确认锁定").click()
    expect(text("本份审阅已锁定")).to_be_visible()
    assert login("exercise_" + role.lower()).json()["submitted"]
    if capture:
        page.screenshot(path=str(capture / f"locked-{role}.png"))
    assert not errors, errors
    page.close()
    print("isolated", role, size, "ok", flush=True)


def check(browser, source, capture):
    with TemporaryDirectory() as tmp:
        folder = Path(tmp)
        for name in ("private.json", "freeze.json", "A.json", "B.json"):
            shutil.copyfile(source / name, folder / name)
        with make_eval_server(0, desk=folder) as server:
            Thread(target=server.serve_forever, daemon=True).start()
            try:
                for role in "ABC":
                    exercise(browser, f"http://127.0.0.1:{server.server_port}", folder, role, capture)
                    assert (folder / "locked.json").exists() == (role == "C")
            finally:
                server.shutdown()
        report = read(folder / "analysis.json")
        assert report["count"] == report["disputes"] == report["humanUnknown"]
        assert not read(folder / "negative-candidates.json")
        print("SIMULATION", report["count"], "unknown, no confirmed negatives", flush=True)


def manage_exercise(browser, source):
    # 仅从已完成的工作台运行副本建批；不运行模型或读取真实审阅目录。
    with TemporaryDirectory() as tmp:
        root = Path(tmp)
        shutil.copytree(source, root / source.name)
        with make_eval_server(0, root) as admin:
            Thread(target=admin.serve_forever, daemon=True).start()
            try:
                page = browser.new_page()
                page.set_default_timeout(12000)
                page.goto(f"http://127.0.0.1:{admin.server_port}/#detail/{source.name}")
                for strategy in ("risk", "random", "all"):
                    page.get_by_label("审阅范围").select_option(strategy)
                    create = page.get_by_text("冻结审阅批次", exact=True)
                    create.click()
                    expect(create).to_be_disabled()
                    page.wait_for_load_state("networkidle")
                    assert len(list((root / "blind" / source.name).glob("*-" + strategy + "/freeze.json"))) == 1
                folder = next((root / "blind" / source.name).glob("*-all"))
                with make_eval_server(0, desk=folder) as desk:
                    Thread(target=desk.serve_forever, daemon=True).start()
                    try:
                        for role in "ABC":
                            exercise(browser, f"http://127.0.0.1:{desk.server_port}", folder, role, None, failure=True)
                    finally:
                        desk.shutdown()
                page.get_by_text("刷新进度", exact=True).click()
                expect(page.get_by_text("已锁定 · 仅分析", exact=True)).to_be_visible()
                negatives = read(folder / "negative-candidates.json")
                assert len(negatives) == len(read(folder / "private.json")["evidence"])
                assert all(r["decision"]["rating"] == "FAIL" and r["decision"]["tags"] for r in negatives)
                expect(page.get_by_text(f"错题候选 {len(negatives)}", exact=False)).to_be_visible()
                assert page.locator(".batch a").count() == len(negatives)
                page.locator(".batch a").first.click()
                expect(page.get_by_text("返回全部题目")).to_be_visible()
                page.close()
                print("SIMULATION admin: risk, random, all, locked failure, candidate link ok", flush=True)
            finally:
                admin.shutdown()


if __name__ == "__main__":
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("batches", nargs="+", type=Path)
    parser.add_argument("--capture", type=Path)
    parser.add_argument("--run", type=Path)
    args = parser.parse_args()
    with sync_playwright() as pw:
        browser = pw.chromium.launch(executable_path=shutil.which("chromium"))
        for batch in args.batches:
            check(browser, batch, args.capture)
        if args.run:
            manage_exercise(browser, args.run)
        browser.close()
