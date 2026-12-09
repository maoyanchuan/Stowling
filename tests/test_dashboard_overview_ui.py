from pathlib import Path
from urllib.parse import urlparse

import pytest
from playwright.sync_api import expect, sync_playwright


WEB = Path(__file__).resolve().parents[1] / "src/main/resources/stowling-web"


def launch_browser(runtime):
    try:
        return runtime.chromium.launch()
    except Exception:
        for channel in ("msedge", "chrome"):
            try:
                return runtime.chromium.launch(channel=channel)
            except Exception:
                continue
        pytest.skip("Playwright Chromium browser is required")


def open_dashboard(page, theme, status_payload, runs_payload, anomalies_payload):
    page.add_init_script(f"""localStorage.setItem("stowling.theme", "{theme}");""")
    anomalies = list(anomalies_payload)
    requested_paths = []
    console_errors = []
    page.on("pageerror", lambda err: console_errors.append(str(err)))

    def handle_route(route):
        parsed = urlparse(route.request.url)
        path = parsed.path
        if path.startswith("/v1/"):
            requested_paths.append((route.request.method, path))
            if path == "/v1/status":
                route.fulfill(json=status_payload)
                return
            if path == "/v1/task-runs":
                route.fulfill(json=runs_payload)
                return
            if path == "/v1/task-anomalies" and route.request.method == "GET":
                route.fulfill(json={"items": list(anomalies)})
                return
            if path == "/v1/task-anomalies" and route.request.method == "DELETE":
                anomalies.clear()
                route.fulfill(json={"items": []})
                return
            if path.startswith("/v1/task-anomalies/") and route.request.method == "DELETE":
                target_id = path.rsplit("/", 1)[-1]
                anomalies[:] = [item for item in anomalies if item.get("id") != target_id]
                route.fulfill(json={"items": list(anomalies)})
                return
            route.fulfill(status=404, json={"error": "not_found"})
            return

        file_name = "index.html" if path in ("", "/") else path.lstrip("/")
        target = WEB / file_name
        if not target.is_file():
            route.fulfill(status=404, body="not found")
            return
        content_types = {
            ".html": "text/html; charset=utf-8",
            ".js": "application/javascript; charset=utf-8",
            ".css": "text/css; charset=utf-8",
            ".png": "image/png",
            ".svg": "image/svg+xml",
        }
        route.fulfill(
            body=target.read_bytes(),
            content_type=content_types.get(target.suffix, "application/octet-stream"),
        )

    page.route("http://stowling.test/**", handle_route)
    page.goto("http://stowling.test/index.html")
    return requested_paths, console_errors


@pytest.mark.parametrize("theme", ["green", "gray"])
def test_dashboard_overview_shows_execution_queue_and_anomalies_without_redundant_buttons(theme):
    with sync_playwright() as runtime:
        browser = launch_browser(runtime)
        page = browser.new_page(viewport={"width": 1280, "height": 840}, reduced_motion="reduce")
        requested_paths, console_errors = open_dashboard(
            page,
            theme,
            status_payload={"state": "RUNNING", "observedAt": "2026-12-09T12:00:00Z"},
            runs_payload={
                "runs": [
                    {
                        "runId": "run-eat",
                        "taskId": "task-eat",
                        "taskName": "自动进食",
                        "priority": "URGENT",
                        "state": "RUNNING",
                        "completedSteps": 1,
                        "totalSteps": 2,
                        "message": "正在吃烤马铃薯",
                        "updatedAt": "2026-12-09T12:00:00Z",
                    },
                    {
                        "runId": "run-classify",
                        "taskId": "task-classify",
                        "taskName": "自动分类",
                        "priority": "NORMAL",
                        "state": "WAITING",
                        "completedSteps": 3,
                        "totalSteps": 6,
                        "message": "等待自动进食完成",
                        "updatedAt": "2026-12-09T11:59:58Z",
                    },
                ],
                "queue": [
                    {
                        "runId": "run-classify",
                        "taskId": "task-classify",
                        "taskName": "自动分类",
                        "priority": "NORMAL",
                        "state": "WAITING",
                        "completedSteps": 3,
                        "totalSteps": 6,
                        "message": "等待自动进食完成",
                    },
                    {
                        "runId": "run-collect",
                        "taskId": "task-collect",
                        "taskName": "自动收集材料",
                        "priority": "NORMAL",
                        "state": "QUEUED",
                        "completedSteps": 0,
                        "totalSteps": 4,
                        "message": "",
                    },
                    {
                        "runId": "run-refresh",
                        "taskId": "task-refresh",
                        "taskName": "刷新缓存",
                        "priority": "BACKGROUND",
                        "state": "QUEUED",
                        "completedSteps": 0,
                        "totalSteps": 1,
                        "message": "",
                    },
                ],
                "triggers": [],
            },
            anomalies_payload=[
                {
                    "id": "an-1",
                    "taskName": "自动分类",
                    "location": "分类区 A",
                    "severity": "DANGER",
                    "reason": "没有可用空潜影盒",
                    "occurrences": 2,
                    "occurredAt": "2026-12-09T11:59:50Z",
                },
                {
                    "id": "an-2",
                    "taskName": "刷新缓存",
                    "location": "仓库 B",
                    "severity": "WARNING",
                    "reason": "单个箱子超时已跳过",
                    "occurrences": 1,
                    "occurredAt": "2026-12-09T11:58:00Z",
                },
            ],
        )

        overview = page.locator(".dashboard-overview")
        expect(page.locator("#status-state")).to_have_text("运行中")
        assert overview.locator("#refresh-button").count() == 0
        assert overview.locator(".dashboard-actions").count() == 0
        assert overview.get_by_role("link", name="打开任务").count() == 0
        assert overview.get_by_role("link", name="管理坐标").count() == 0
        assert page.locator("#coordinate-count").count() == 0
        assert page.locator("#task-count").count() == 0
        assert page.locator("#status-observed").count() == 0

        expect(page.locator("#dashboard-summary")).to_have_text(
            "正在执行「自动进食」，另有 2 个任务排队中，有 2 条异常待处理。"
        )
        expect(page.locator("#active-task-name")).to_have_text("自动进食")
        expect(page.locator("#active-task-state")).to_be_hidden()
        expect(page.locator("#active-task-detail")).to_have_text("步骤 1 / 2 · 正在吃烤马铃薯")

        expect(page.locator("#queue-count")).to_have_text("2 个")
        expect(page.locator("#queue-detail")).to_have_text(
            "暂挂待恢复：自动分类 · 下一项：自动收集材料 等 2 项"
        )

        expect(page.locator("#overview-anomaly-count")).to_have_text("2 条")
        expect(page.locator("#overview-anomaly-count")).to_have_attribute("data-tone", "danger")
        expect(page.locator("#overview-anomaly-detail")).to_have_text("最新：自动分类 · 没有可用空潜影盒")

        # Clearing an anomaly updates the overview immediately
        page.locator("#dashboard-anomalies li").first.get_by_role("button", name="清除").click()
        expect(page.locator("#overview-anomaly-count")).to_have_text("1 条")
        expect(page.locator("#overview-anomaly-count")).to_have_attribute("data-tone", "warning")
        expect(page.locator("#overview-anomaly-detail")).to_have_text("刷新缓存 · 单个箱子超时已跳过")
        expect(page.locator("#dashboard-summary")).to_have_text(
            "正在执行「自动进食」，另有 2 个任务排队中，有 1 条异常待处理。"
        )

        page.locator("#clear-all-anomalies").click()
        expect(page.locator("#overview-anomaly-count")).to_have_text("0 条")
        expect(page.locator("#overview-anomaly-count")).to_have_attribute("data-tone", "neutral")
        expect(page.locator("#overview-anomaly-detail")).to_have_text("运行正常，当前无异常记录")

        fetched = {path for method, path in requested_paths if method == "GET"}
        assert "/v1/coordinates" not in fetched
        assert "/v1/tasks" not in fetched
        assert console_errors == []
        browser.close()


def test_dashboard_overview_idle_state():
    with sync_playwright() as runtime:
        browser = launch_browser(runtime)
        page = browser.new_page(viewport={"width": 1280, "height": 840}, reduced_motion="reduce")
        _, console_errors = open_dashboard(
            page,
            "green",
            status_payload={"state": "IDLE", "observedAt": "2026-12-09T12:00:00Z"},
            runs_payload={"runs": [], "queue": [], "triggers": []},
            anomalies_payload=[],
        )

        expect(page.locator("#status-state")).to_have_text("空闲")
        expect(page.locator("#dashboard-summary")).to_have_text(
            "当前空闲，没有排队任务与待处理异常。"
        )
        expect(page.locator("#active-task-name")).to_have_text("暂无运行中任务")
        expect(page.locator("#active-task-state")).to_be_hidden()
        expect(page.locator("#queue-count")).to_have_text("0 个")
        expect(page.locator("#queue-detail")).to_have_text("当前没有排队中的任务")
        expect(page.locator("#overview-anomaly-count")).to_have_text("0 条")
        expect(page.locator("#overview-anomaly-detail")).to_have_text("运行正常，当前无异常记录")
        assert console_errors == []
        browser.close()
