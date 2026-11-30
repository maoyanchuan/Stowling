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


@pytest.fixture(params=["green", "gray"])
def console(request):
    with sync_playwright() as runtime:
        browser = launch_browser(runtime)
        page = browser.new_page(reduced_motion="reduce")
        theme = request.param
        page.add_init_script(f"""sessionStorage.setItem("stowling.control.token", "test");
                                localStorage.setItem("stowling.theme", "{theme}");""")
        coord_id = "11111111-1111-1111-1111-111111111111"
        region_id = "11111111-1111-1111-1111-111111111112"
        zone_id = "11111111-1111-1111-1111-111111111113"
        move_a = "22222222-2222-2222-2222-222222222222"
        move_b = "33333333-3333-3333-3333-333333333333"
        eat_id = "44444444-4444-4444-4444-444444444444"
        classify_id = "55555555-5555-5555-5555-555555555555"
        state = {
            "revision": "1",
            "tasks": [
                {
                    "id": move_a,
                    "name": "移动到坐标 A",
                    "priority": "NORMAL",
                    "repeatWhenIdle": False,
                    "interruptionMode": "DEFAULT",
                    "interruptionTaskRef": None,
                    "defaultInterruptionFlow": False,
                    "requeueAfterInterruption": False,
                    "folderId": None,
                    "errorSkipCooldownEnabled": False,
                    "steps": [{
                        "id": "22222222-2222-2222-2222-222222222201",
                        "kind": "ACTION",
                        "moduleId": "MOVE_TO_COORDINATE",
                        "parameters": {"targetRef": f"coordinate:{coord_id}"},
                        "steps": [],
                        "otherwise": [],
                    }],
                },
                {
                    "id": move_b,
                    "name": "移动到坐标 B",
                    "priority": "NORMAL",
                    "repeatWhenIdle": False,
                    "interruptionMode": "DEFAULT",
                    "interruptionTaskRef": None,
                    "defaultInterruptionFlow": False,
                    "requeueAfterInterruption": False,
                    "folderId": None,
                    "errorSkipCooldownEnabled": False,
                    "steps": [{
                        "id": "33333333-3333-3333-3333-333333333301",
                        "kind": "ACTION",
                        "moduleId": "MOVE_TO_COORDINATE",
                        "parameters": {"targetRef": f"coordinate:{coord_id}"},
                        "steps": [],
                        "otherwise": [],
                    }],
                },
            ],
            "autoEat": [
                {
                    "id": eat_id,
                    "settings": {
                        "name": "自动进食",
                        "foodItemId": "minecraft:bread",
                        "coordinateId": None,
                        "foodLevelThreshold": 18,
                        "intervalSeconds": 60,
                        "enabled": False,
                        "priority": "URGENT",
                        "autoRefill": False,
                        "refillCount": 64,
                        "preferInventory": True,
                        "errorSkipCooldownEnabled": False,
                    },
                }
            ],
            "autoClassify": [
                {
                    "id": classify_id,
                    "name": "分类",
                    "enabled": False,
                    "collectionEnabled": False,
                    "classificationEnabled": True,
                    "detection": None,
                    "cacheLocationRef": f"region:{region_id}",
                    "classificationAreas": [{"categoryZoneRef": f"category-zone:{zone_id}"}],
                    "collectionPriority": "NORMAL",
                    "classificationPriority": "BACKGROUND",
                    "collectionTaskRef": None,
                    "classificationTaskRef": f"task:{classify_id}",
                    "interruptionTaskRef": f"task:{classify_id}",
                    "triggerIds": [],
                    "overflowEnabled": False,
                    "cleanupPolicy": {"destinationRef": None, "resumeMode": "RESTART"},
                    "overflowDestinationRef": None,
                    "cachePolicy": {"enabled": False, "mode": "PACK_FIRST", "thresholdPercent": 80},
                    "kind": "CLASSIFICATION",
                    "followUpTaskRef": None,
                    "followUpDelaySeconds": 30,
                    "followUpEnabled": False,
                    "remainderPolicy": {"unclassifiableEnabled": False, "overflowEnabled": False,
                                        "overflowPackingEnabled": False},
                    "robotWarehouseMixedBoxes": True,
                    "errorSkipCooldownEnabled": False,
                }
            ],
        }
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
            if path == "/v1/coordinates":
                route.fulfill(json={"revision": state["revision"], "coordinates": [
                    {"id": coord_id, "name": "原点", "x": 0, "y": 64, "z": 0}
                ]})
            elif path == "/v1/regions":
                route.fulfill(json={"revision": state["revision"], "regions": [
                    {"id": region_id, "name": "待分类区", "firstX": 0, "firstY": 64, "firstZ": 0,
                     "secondX": 1, "secondY": 64, "secondZ": 1}
                ]})
            elif path == "/v1/category-zones":
                route.fulfill(json={"revision": state["revision"], "categoryZones": [
                    {"id": zone_id, "name": "全物品", "bindings": []}
                ]})
            elif path == "/v1/coordinate-resources":
                route.fulfill(json={"revision": state["revision"],
                                    "coordinates": [{"id": coord_id, "name": "原点", "x": 0, "y": 64, "z": 0}],
                                    "regions": [{"id": region_id, "name": "待分类区", "firstX": 0, "firstY": 64, "firstZ": 0,
                                                 "secondX": 1, "secondY": 64, "secondZ": 1}],
                                    "categoryZones": [{"id": zone_id, "name": "全物品", "bindings": []}],
                                    "warehouses": [], "folders": []})
            elif path == "/v1/auto-classify-tasks":
                route.fulfill(json={"revision": state["revision"], "items": state["autoClassify"]})
            elif path.startswith("/v1/auto-classify-tasks/") and method == "PUT":
                task_id = path.split("/")[-1]
                body = route.request.post_data_json
                writes.append((method, path, body["errorSkipCooldownEnabled"]))
                state["revision"] = str(int(state["revision"]) + 1)
                for item in state["autoClassify"]:
                    if item["id"] == task_id:
                        item["errorSkipCooldownEnabled"] = bool(body["errorSkipCooldownEnabled"])
                        item["shulkerRecoveryStandingRangeEnabled"] = body["shulkerRecoveryStandingRangeEnabled"]
                        route.fulfill(json={"revision": state["revision"], "item": item})
                        return
            elif path == "/v1/tasks":
                route.fulfill(json={"revision": state["revision"], "tasks": state["tasks"],
                                    "schedules": {}, "enabledSchedules": []})
            elif path.startswith("/v1/tasks/") and method == "PUT":
                task_id = path.split("/")[-1]
                body = route.request.post_data_json
                writes.append((method, path, body["errorSkipCooldownEnabled"]))
                state["revision"] = str(int(state["revision"]) + 1)
                for task in state["tasks"]:
                    if task["id"] == task_id:
                        task["errorSkipCooldownEnabled"] = bool(body["errorSkipCooldownEnabled"])
                route.fulfill(json={"revision": state["revision"], "taskId": task_id,
                                    "tasks": state["tasks"], "schedules": {}, "enabledSchedules": []})
            elif path == "/v1/auto-eat-tasks":
                route.fulfill(json={"revision": state["revision"], "items": state["autoEat"]})
            elif path.startswith("/v1/auto-eat-tasks/") and method == "PUT":
                task_id = path.split("/")[-1]
                body = route.request.post_data_json
                writes.append((method, path, body["errorSkipCooldownEnabled"]))
                state["revision"] = str(int(state["revision"]) + 1)
                for item in state["autoEat"]:
                    if item["id"] == task_id:
                        item["settings"]["errorSkipCooldownEnabled"] = bool(body["errorSkipCooldownEnabled"])
                route.fulfill(json={"revision": state["revision"], "taskId": task_id,
                                    "items": state["autoEat"]})
            elif path == "/v1/task-anomalies" or path.startswith("/v1/task-cooldowns"):
                if method == "DELETE":
                    writes.append((method, path))
                    if path == "/v1/task-cooldowns":
                        cooldowns.clear()
                    else:
                        cooldowns[:] = [item for item in cooldowns if item["taskId"] != path.split("/")[-1]]
                route.fulfill(json={"items": anomalies, "cooldowns": cooldowns})
            else:
                route.fulfill(json={"state": "IDLE", "revision": state["revision"], "items": [], "tasks": [],
                                    "coordinates": [], "runs": [], "regions": [], "triggers": [],
                                    "modules": [], "categoryZones": [], "queue": []})

        page.route("http://stowling.test/**", route_request)
        yield page, state, writes, cooldowns, theme, move_a, move_b, eat_id, classify_id
        browser.close()


def test_per_task_switch_lives_inside_task_card_and_isolates_tasks(console):
    page, state, writes, _, theme, move_a, move_b, eat_id, classify_id = console
    page.goto("http://stowling.test/tasks.html")
    expect(page.locator("html")).to_have_attribute("data-theme", theme)
    assert page.locator("#runtime-experiments").count() == 0
    assert page.locator("#runtime-experiment-badge").count() == 0

    card_a = page.locator(f'#move-task-list article[data-task-id="{move_a}"]')
    card_b = page.locator(f'#move-task-list article[data-task-id="{move_b}"]')
    card_eat = page.locator(f'#auto-eat-list article[data-task-id="{eat_id}"]')
    card_a.locator(".pickup-task-expand").click()

    menu = page.locator("#move-experiments-settings")
    toggle_btn = page.locator("#move-experiments-toggle")
    switch = page.locator("#move-error-skip-cooldown")
    expect(menu).to_be_hidden()
    assert menu.evaluate("el => el.hidden && el.inert")

    mode = page.locator("#task-debug-mode")
    mode.check()
    expect(menu).to_be_visible()
    expect(toggle_btn).to_have_attribute("aria-expanded", "false")
    expect(switch).to_be_hidden()

    toggle_btn.click()
    expect(toggle_btn).to_have_attribute("aria-expanded", "true")
    expect(switch).to_be_visible()
    expect(switch).not_to_be_checked()

    switch.check()
    expect(card_a.locator(".refresh-task-timing")).to_be_visible()
    expect(card_a.locator(".refresh-task-timing")).to_contain_text("task-error-skip-cooldown")
    expect(card_b.locator(".refresh-task-timing")).to_be_hidden()
    expect(card_eat.locator(".refresh-task-timing")).to_be_hidden()

    # Wait for autosave PUT on move_a only.
    page.wait_for_function("() => document.querySelector('#move-task-message').textContent.includes('已自动保存')")
    assert ("PUT", f"/v1/tasks/{move_a}", True) in writes
    assert state["tasks"][0]["errorSkipCooldownEnabled"] is True
    assert state["tasks"][1]["errorSkipCooldownEnabled"] is False

    # Active indicator stays visible on card A when collapsed and experimental mode is OFF.
    toggle_btn.click()
    card_a.locator(".pickup-task-expand").click()
    mode.uncheck()
    expect(menu).to_be_hidden()
    assert menu.evaluate("el => el.inert")
    expect(card_a.locator(".refresh-task-timing")).to_be_visible()
    expect(card_b.locator(".refresh-task-timing")).to_be_hidden()

    # Reload preserves per-task state.
    page.reload()
    expect(page.locator(f'#move-task-list article[data-task-id="{move_a}"] .refresh-task-timing')).to_be_visible()
    expect(page.locator(f'#move-task-list article[data-task-id="{move_b}"] .refresh-task-timing')).to_be_hidden()

    # Auto-eat card also has its own bottom experimental submenu.
    mode.check()
    card_eat.locator(".pickup-task-expand").click()
    eat_menu = page.locator("#auto-eat-experiments-settings")
    expect(eat_menu).to_be_visible()
    page.locator("#auto-eat-experiments-toggle").click()
    page.locator("#auto-eat-error-skip-cooldown").check()
    page.wait_for_function("() => document.querySelector('#auto-eat-message').textContent.includes('已自动保存')")
    assert ("PUT", f"/v1/auto-eat-tasks/{eat_id}", True) in writes
    expect(card_eat.locator(".refresh-task-timing")).to_be_visible()
    expect(card_eat.locator(".refresh-task-timing")).to_contain_text("task-error-skip-cooldown")

    # Classification card also hosts the switch inside its bottom experimental submenu.
    card_classify = page.locator("#auto-task-list article").first
    card_classify.locator(".pickup-task-expand").click()
    expect(page.locator("#auto-experiments-settings")).to_be_visible()
    page.locator("#auto-experiments-toggle").click()
    page.locator("#auto-error-skip-cooldown").check()
    page.wait_for_function("() => document.querySelector('#auto-task-message').textContent.includes('已自动保存')")
    assert ("PUT", f"/v1/auto-classify-tasks/{classify_id}", True) in writes
    expect(card_classify.locator(".refresh-task-timing")).to_be_visible()
    expect(card_classify.locator(".refresh-task-timing")).to_contain_text("task-error-skip-cooldown")


def test_shulker_recovery_standing_range_stays_on_its_classification_card(console):
    page, state, *_ = console
    other = {**state["autoClassify"][0], "id": "55555555-5555-5555-5555-555555555556",
             "name": "分类 B"}
    state["autoClassify"].append(other)
    page.goto("http://stowling.test/tasks.html")
    card = page.locator("#auto-task-list article").filter(has_text="分类 B")
    card.locator(".pickup-task-expand").click()
    mode = page.locator("#task-debug-mode")
    mode.check()
    menu = card.locator("#auto-experiments-toggle")
    expect(menu).to_have_attribute("aria-expanded", "false")
    menu.click()
    switch = card.locator("#auto-shulker-recovery-standing-range")
    expect(switch).not_to_be_checked()
    expect(switch.locator("..")).to_contain_text("实验性设置")
    switch.check()
    page.wait_for_function("() => document.querySelector('#auto-task-message').textContent.includes('已自动保存')")
    assert other["shulkerRecoveryStandingRangeEnabled"] is True
    assert not state["autoClassify"][0].get("shulkerRecoveryStandingRangeEnabled")
    expect(card.locator("#auto-experiments-summary")).to_have_text("已开启 1 项")
    menu.click()
    mode.uncheck()
    expect(switch).to_be_hidden()
    assert card.locator("#auto-experiments-settings").evaluate("el => el.hidden && el.inert")
    card.locator(".pickup-task-expand").click()
    page.reload()
    expect(card.locator(".refresh-task-timing")).to_contain_text("shulker-recovery-standing-range")


def test_dashboard_counts_down_resyncs_and_cancels_individually_or_together(console):
    page, _, writes, cooldowns, theme, *_ = console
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
