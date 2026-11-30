from pathlib import Path
from urllib.parse import urlparse

import pytest
from playwright.sync_api import expect, sync_playwright


WEB = Path(__file__).resolve().parents[1] / "src/main/resources/stowling-web"


@pytest.fixture(params=["green", "gray"])
def console(request):
    with sync_playwright() as runtime:
        browser = runtime.chromium.launch()
        page = browser.new_page(reduced_motion="reduce")
        theme = request.param
        page.add_init_script(f"""sessionStorage.setItem("stowling.control.token", "test");
                                localStorage.setItem("stowling.theme", "{theme}");""")
        state = {"revision": "1", "errorSkipCooldownEnabled": False}
        writes = []
        cooldowns = [{"taskId": name, "taskName": name, "consecutiveFailures": 2,
                      "remainingSeconds": 65, "lastReason": "目标箱无法接收"} for name in ["A", "B"]]
        anomalies = [{"id": name, "taskName": name, "severity": severity,
                      "occurrences": count, "reason": "失败", "location": "收尾"}
                     for name, severity, count in [("A", "DANGER", 3), ("B", "WARNING", 1)]]

        def route_request(route):
            path = urlparse(route.request.url).path
            if not path.startswith("/v1/"):
                asset = WEB.parent / "assets/stowling/icon.png" if path == "/icon.png" else WEB / path.lstrip("/")
                route.fulfill(path=asset)
                return
            method = route.request.method
            if path == "/v1/task-runtime-settings":
                if method == "PUT":
                    body = route.request.post_data_json
                    assert body["revision"] == state["revision"]
                    writes.append((method, path))
                    state.update(revision=str(int(state["revision"]) + 1),
                                 errorSkipCooldownEnabled=body["errorSkipCooldownEnabled"])
                route.fulfill(json=state)
            elif path == "/v1/task-anomalies" or path.startswith("/v1/task-cooldowns"):
                if method == "DELETE":
                    writes.append((method, path))
                    if path == "/v1/task-cooldowns":
                        cooldowns.clear()
                    else:
                        cooldowns[:] = [item for item in cooldowns if item["taskId"] != path.split("/")[-1]]
                route.fulfill(json={"items": anomalies, "cooldowns": cooldowns})
            else:
                route.fulfill(json={"state": "IDLE", "revision": "1", "items": [], "tasks": [],
                                    "coordinates": [], "runs": [], "regions": [], "triggers": [],
                                    "modules": [], "categoryZones": [], "queue": []})

        page.route("http://stowling.test/**", route_request)
        yield page, state, writes, cooldowns, theme
        browser.close()


def test_global_switch_saves_and_remains_visible_in_header_when_hidden(console):
    page, state, writes, _, theme = console
    page.goto("http://stowling.test/tasks.html")
    expect(page.locator("html")).to_have_attribute("data-theme", theme)
    menu = page.locator("#runtime-experiments")
    toggle = page.locator("#error-skip-cooldown")
    badge = page.locator("#runtime-experiment-badge")
    expect(toggle).to_be_enabled()
    expect(menu).to_be_hidden()
    assert menu.evaluate("el => el.hidden && el.inert")
    expect(toggle).not_to_be_checked()
    expect(badge).to_be_hidden()
    mode = page.locator("#task-debug-mode")
    mode.check()
    summary = menu.locator("summary")
    expect(summary).to_have_attribute("aria-expanded", "false")
    summary.focus()
    page.keyboard.press("Enter")
    expect(toggle).to_be_visible()
    toggle.check()
    expect(badge).to_contain_text("task-error-skip-cooldown")
    expect(badge).to_be_visible()
    summary.click()
    expect(toggle).to_be_hidden()
    expect(badge).to_be_visible()
    mode.uncheck()
    expect(menu).to_be_hidden()
    assert menu.evaluate("el => el.inert")
    assert state["errorSkipCooldownEnabled"]
    page.reload()
    expect(badge).to_be_visible()
    expect(menu).to_be_hidden()
    expect(toggle).to_be_checked()
    assert writes == [("PUT", "/v1/task-runtime-settings")]


def test_dashboard_counts_down_resyncs_and_cancels_individually_or_together(console):
    page, _, writes, cooldowns, theme = console
    page.clock.install()
    page.goto("http://stowling.test/index.html")
    expect(page.locator("html")).to_have_attribute("data-theme", theme)
    rows = page.locator("#dashboard-cooldowns li")
    expect(page.locator("#cooldown-count")).to_have_text("2")
    expect(rows.first).to_contain_text("连续失败 2 次")
    expect(rows.first).to_contain_text("目标箱无法接收")
    expect(rows.first).to_contain_text("剩余 1:05")
    page.clock.run_for(1100)
    expect(rows.first).to_contain_text("剩余 1:04")
    cooldowns[0]["remainingSeconds"] = 40
    page.clock.run_for(4000)
    expect(rows.first).to_contain_text("剩余 0:40")
    errors = page.locator("#dashboard-anomalies")
    expect(errors.locator(".state-tag--danger")).to_have_count(1)
    expect(errors.locator(".state-tag--warning")).to_have_count(1)
    expect(errors.get_by_text("×3")).to_be_visible()
    assert errors.locator(".state-tag--danger").evaluate("el => getComputedStyle(el).color") != (
        errors.locator(".state-tag--warning").evaluate("el => getComputedStyle(el).color"))
    rows.first.get_by_role("button", name="取消冷却").click()
    expect(page.locator("#cooldown-count")).to_have_text("1")
    expect(rows.first).to_contain_text("B")
    page.get_by_role("button", name="全部取消冷却").click()
    expect(page.locator("#cooldown-count")).to_have_text("0")
    expect(page.get_by_text("当前没有处于报错冷却中的任务。")).to_be_visible()
    expect(page.locator("#clear-all-cooldowns")).to_be_hidden()
    expect(errors.get_by_text("×3")).to_be_visible()
    assert writes == [("DELETE", "/v1/task-cooldowns/A"), ("DELETE", "/v1/task-cooldowns")]
