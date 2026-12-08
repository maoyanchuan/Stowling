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
        page.add_init_script(f"""localStorage.setItem("stowling.theme", "{theme}");""")
        coord_id = "11111111-1111-1111-1111-111111111111"
        region_id = "11111111-1111-1111-1111-111111111112"
        zone_id = "11111111-1111-1111-1111-111111111113"
        move_a = "22222222-2222-2222-2222-222222222222"
        refresh_b = "33333333-3333-3333-3333-333333333333"
        eat_id = "44444444-4444-4444-4444-444444444444"
        classify_id = "55555555-5555-5555-5555-555555555555"
        pickup_id = "66666666-6666-6666-6666-666666666666"
        refresh_a = "77777777-7777-7777-7777-777777777777"
        material_id = "88888888-8888-8888-8888-888888888888"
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
                    "id": refresh_a,
                    "name": "刷新缓存 A",
                    "priority": "NORMAL",
                    "repeatWhenIdle": False,
                    "interruptionMode": "DEFAULT",
                    "interruptionTaskRef": None,
                    "defaultInterruptionFlow": False,
                    "requeueAfterInterruption": False,
                    "folderId": None,
                    "steps": [{
                        "id": "77777777-7777-7777-7777-777777777701",
                        "kind": "ACTION",
                        "moduleId": "REFRESH_CONTAINER_CACHE",
                        "parameters": {
                            "targetRefs": f'["region:{region_id}"]',
                            "chests": "true",
                            "barrels": "true",
                            "shulkerBoxes": "true",
                            "otherContainers": "false",
                            "multiAreaEnabled": "false",
                        },
                        "steps": [],
                        "otherwise": [],
                    }],
                },
                {
                    "id": refresh_b,
                    "name": "刷新缓存 B",
                    "priority": "NORMAL",
                    "repeatWhenIdle": False,
                    "interruptionMode": "DEFAULT",
                    "interruptionTaskRef": None,
                    "defaultInterruptionFlow": False,
                    "requeueAfterInterruption": False,
                    "folderId": None,
                    "steps": [{
                        "id": "33333333-3333-3333-3333-333333333301",
                        "kind": "ACTION",
                        "moduleId": "REFRESH_CONTAINER_CACHE",
                        "parameters": {
                            "targetRefs": f'["region:{region_id}"]',
                            "chests": "true",
                            "barrels": "true",
                            "shulkerBoxes": "true",
                            "otherContainers": "false",
                            "multiAreaEnabled": "false",
                        },
                        "steps": [],
                        "otherwise": [],
                    }],
                },
                {
                    "id": material_id,
                    "name": "自动收集材料",
                    "priority": "NORMAL",
                    "repeatWhenIdle": False,
                    "interruptionMode": "DEFAULT",
                    "interruptionTaskRef": None,
                    "defaultInterruptionFlow": False,
                    "requeueAfterInterruption": False,
                    "folderId": None,
                    "steps": [{
                        "id": "88888888-8888-8888-8888-888888888801",
                        "kind": "ACTION",
                        "moduleId": "COLLECT_SCHEMATIC_MATERIALS",
                        "parameters": {
                            "targetRef": f"region:{region_id}",
                            "materials": '{"minecraft:stone": 64}',
                        },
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
                },
                {
                    "id": pickup_id,
                    "name": "掉落物拾取",
                    "enabled": False,
                    "collectionEnabled": True,
                    "classificationEnabled": False,
                    "detection": {"coordinateRef": f"coordinate:{coord_id}", "radius": 8, "intervalSeconds": 1},
                    "cacheLocationRef": f"region:{region_id}",
                    "classificationAreas": [],
                    "collectionPriority": "NORMAL",
                    "classificationPriority": "BACKGROUND",
                    "collectionTaskRef": f"task:{pickup_id}",
                    "classificationTaskRef": None,
                    "interruptionTaskRef": f"task:{pickup_id}",
                    "triggerIds": [],
                    "overflowEnabled": False,
                    "cleanupPolicy": {"destinationRef": None, "resumeMode": "RESTART"},
                    "overflowDestinationRef": None,
                    "cachePolicy": {"enabled": False, "mode": "PACK_FIRST", "thresholdPercent": 80},
                    "kind": "PICKUP",
                    "followUpTaskRef": None,
                    "followUpDelaySeconds": 30,
                    "followUpEnabled": False,
                    "remainderPolicy": {"unclassifiableEnabled": False, "overflowEnabled": False,
                                        "overflowPackingEnabled": False},
                    "robotWarehouseMixedBoxes": True,
                },
            ],
        }
        writes = []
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
                writes.append((method, path, body))
                state["revision"] = str(int(state["revision"]) + 1)
                for item in state["autoClassify"]:
                    if item["id"] == task_id:
                        if "cleanupPolicy" in body:
                            item["cleanupPolicy"] = body["cleanupPolicy"]
                        if "cachePolicy" in body:
                            item["cachePolicy"] = body["cachePolicy"]
                        if "packingRecoveryStandBeforePlaceEnabled" in body:
                            item["packingRecoveryStandBeforePlaceEnabled"] = body["packingRecoveryStandBeforePlaceEnabled"]
                        route.fulfill(json={"revision": state["revision"], "item": item})
                        return
            elif path == "/v1/tasks":
                route.fulfill(json={"revision": state["revision"], "tasks": state["tasks"],
                                    "schedules": {}, "enabledSchedules": []})
            elif path.startswith("/v1/tasks/") and method == "PUT":
                task_id = path.split("/")[-1]
                body = route.request.post_data_json
                writes.append((method, path, body))
                state["revision"] = str(int(state["revision"]) + 1)
                for task in state["tasks"]:
                    if task["id"] == task_id and body.get("steps"):
                        task["steps"][0]["parameters"] = body["steps"][0]["parameters"]
                        task["cleanupPolicy"] = body.get("cleanupPolicy", {})
                route.fulfill(json={"revision": state["revision"], "taskId": task_id,
                                    "tasks": state["tasks"], "schedules": {}, "enabledSchedules": []})
            elif path.startswith("/v1/auto-eat-tasks/") and method == "PUT":
                task_id = path.split("/")[-1]
                body = route.request.post_data_json
                writes.append((method, path, body))
                state["revision"] = str(int(state["revision"]) + 1)
                item = next(item for item in state["autoEat"] if item["id"] == task_id)
                item["settings"].update({key: value for key, value in body.items() if key != "revision"})
                route.fulfill(json={"revision": state["revision"], "taskId": task_id, "items": state["autoEat"]})
            elif path == "/v1/auto-eat-tasks":
                route.fulfill(json={"revision": state["revision"], "items": state["autoEat"]})
            elif path == "/v1/task-anomalies" or path.startswith("/v1/task-anomalies/"):
                if method == "DELETE":
                    writes.append((method, path, None))
                    if path == "/v1/task-anomalies":
                        anomalies.clear()
                    else:
                        anomalies[:] = [item for item in anomalies if item["id"] != path.split("/")[-1]]
                route.fulfill(json={"items": anomalies})
            else:
                route.fulfill(json={"state": "IDLE", "revision": state["revision"], "items": [], "tasks": [],
                                    "coordinates": [], "runs": [], "regions": [], "triggers": [],
                                    "modules": [], "categoryZones": [], "queue": []})

        page.route("http://stowling.test/**", route_request)
        yield (
            page, state, writes, theme,
            move_a, refresh_a, refresh_b, eat_id, classify_id, pickup_id, material_id,
        )
        browser.close()


def test_pickup_omits_retired_cache_hand_reselect_control(console):
    page, _, writes, _, _, _, _, _, _, pickup_id, _ = console
    page.goto("http://stowling.test/tasks.html")
    first = page.locator(f'#auto-task-list article[data-task-id="{pickup_id}"]')
    first.locator(".pickup-task-expand").click()
    assert page.locator("#auto-cache-hand-reselect").count() == 0
    page.locator("#auto-pickup-toggle").click()
    page.locator("#auto-pickup-radius").fill("3")
    expect(page.locator("#auto-task-message")).to_contain_text("已自动保存")
    assert any(method == "PUT" and path == f"/v1/auto-classify-tasks/{pickup_id}"
               and body["cachePolicy"]["enabled"] is False
               and "pickupCacheOpenHandReselectEnabled" not in body for method, path, body in writes)


def test_pickup_card_displays_recent_run_results(console):
    page, _, _, _, _, _, _, _, _, pickup_id, _ = console
    page.goto("http://stowling.test/tasks.html")
    card = page.locator(f'#auto-task-list article[data-task-id="{pickup_id}"]')
    result = card.locator(".move-task-result")
    expect(result).to_be_hidden()

    for runs, expected in [
        ([
            {"taskId": pickup_id, "state": "SUCCEEDED", "message": "已拾取并存入", "updatedAt": "2026-12-08T01:00:00Z"},
            {"taskId": pickup_id, "state": "QUEUED", "message": "", "updatedAt": "2026-12-08T02:00:00Z"},
        ], "已拾取并存入"),
        ([
            {"taskId": pickup_id, "state": "SUCCEEDED", "message": "已拾取并存入（跳过 1 件无法拾取的掉落物）", "updatedAt": "2026-12-08T02:01:00Z"},
        ], "已拾取并存入（跳过 1 件无法拾取的掉落物）"),
        ([
            {"taskId": pickup_id, "state": "INTERRUPTING", "message": "等待单箱回执", "updatedAt": "2026-12-08T02:02:00Z"},
        ], "正在停止"),
        ([
            {"taskId": pickup_id, "state": "CANCELLED", "message": "已取消", "updatedAt": "2026-12-08T02:03:00Z"},
        ], "已取消"),
        ([
            {"taskId": pickup_id, "state": "FAILED", "message": "背包空间不足", "updatedAt": "2026-12-08T02:04:00Z"},
        ], "拾取失败：背包空间不足"),
    ]:
        page.evaluate(
            "runs => document.dispatchEvent(new CustomEvent('stowling:task-runs-updated', {detail: {runs}}))",
            runs,
        )
        expect(result).to_be_visible()
        expect(result).to_have_text(expected)


def test_dashboard_omits_failure_cooldowns_and_keeps_anomalies(console):
    page, _, writes, theme, *_ = console
    page.goto("http://stowling.test/index.html")
    expect(page.locator("html")).to_have_attribute("data-theme", theme)
    assert page.locator("#dashboard-cooldowns").count() == 0
    assert page.locator("#cooldown-count").count() == 0
    assert page.locator("#clear-all-cooldowns").count() == 0
    errors = page.locator("#dashboard-anomalies")
    expect(errors.locator(".state-tag--danger")).to_have_count(1)
    expect(errors.locator(".state-tag--warning")).to_have_count(1)
    expect(errors.get_by_text("×3")).to_be_visible()
    assert errors.locator(".state-tag--danger").evaluate("el => getComputedStyle(el).color") != (
        errors.locator(".state-tag--warning").evaluate("el => getComputedStyle(el).color"))
    errors.locator("li").first.get_by_role("button", name="清除").click()
    expect(page.locator("#anomaly-count")).to_have_text("1")
    page.locator("#clear-all-anomalies").click()
    expect(page.locator("#anomaly-count")).to_have_text("0")
    assert [(m, p) for m, p, _ in writes] == [("DELETE", "/v1/task-anomalies/A"), ("DELETE", "/v1/task-anomalies")]
