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
                        "preferInventory": True,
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
                        if "pickupCacheOpenHandReselectEnabled" in body:
                            item["pickupCacheOpenHandReselectEnabled"] = body["pickupCacheOpenHandReselectEnabled"]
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


def assert_experiment_row_matches_template(page, toggle_selector: str, title_selector: str,
                                           row_selector: str, switch_selector: str,
                                           active_locator) -> None:
    metrics = page.evaluate("""({toggleSelector, titleSelector, rowSelector, switchSelector}) => {
        const rootText = getComputedStyle(document.body).color;
        const muted = document.createElement("span");
        muted.style.color = "var(--muted)";
        document.body.append(muted);
        const mutedColor = getComputedStyle(muted).color;
        muted.remove();
        const toggleTitle = document.querySelector(titleSelector);
        const toggleSummary = document.querySelector(toggleSelector + ' small, '
            + toggleSelector + ' .settings-description');
        const row = document.querySelector(rowSelector);
        const rowTitle = row.querySelector('.task-debug-title > :first-child');
        const badge = row.querySelector('.task-debug-badge');
        const desc = row.querySelector('.settings-description');
        const sw = document.querySelector(switchSelector);
        const swBox = sw.getBoundingClientRect();
        return {
            rootText, mutedColor,
            toggleTitleSize: getComputedStyle(toggleTitle).fontSize,
            toggleTitleWeight: getComputedStyle(toggleTitle).fontWeight,
            toggleTitleColor: getComputedStyle(toggleTitle).color,
            toggleSummarySize: getComputedStyle(toggleSummary).fontSize,
            rowTitleSize: getComputedStyle(rowTitle).fontSize,
            rowTitleWeight: getComputedStyle(rowTitle).fontWeight,
            rowTitleColor: getComputedStyle(rowTitle).color,
            badgeSize: getComputedStyle(badge).fontSize,
            badgeWeight: getComputedStyle(badge).fontWeight,
            descColor: getComputedStyle(desc).color,
            descSize: getComputedStyle(desc).fontSize,
            descWeight: getComputedStyle(desc).fontWeight,
            switchWidth: Math.round(swBox.width),
            switchHeight: Math.round(swBox.height),
        };
    }""", {
        "toggleSelector": toggle_selector,
        "titleSelector": title_selector,
        "rowSelector": row_selector,
        "switchSelector": switch_selector,
    })
    assert metrics["toggleTitleSize"] == "16px"
    assert metrics["toggleTitleWeight"] == "400"
    assert metrics["toggleTitleColor"] == metrics["rootText"]
    assert metrics["toggleSummarySize"] == "14px"
    assert metrics["rowTitleSize"] == "16px"
    assert metrics["rowTitleWeight"] == "400"
    assert metrics["rowTitleColor"] == metrics["rootText"]
    assert metrics["badgeSize"] == "12px"
    assert metrics["badgeWeight"] == "400"
    assert metrics["descColor"] == metrics["mutedColor"]
    assert metrics["descSize"] == "14px"
    assert metrics["descWeight"] == "400"
    assert metrics["switchWidth"] == 56
    assert metrics["switchHeight"] == 32
    if active_locator is not None:
        active_style = active_locator.evaluate("""el => ({
            color: getComputedStyle(el).color,
            fontSize: getComputedStyle(el).fontSize,
            fontWeight: getComputedStyle(el).fontWeight,
        })""")
        assert active_style == {"fontSize": "12px", "fontWeight": "400", "color": metrics["mutedColor"]}


def test_retained_experimental_menus_and_removed_empty_menus(console):
    page, state, writes, theme, move_a, refresh_a, refresh_b, eat_id, classify_id, pickup_id, _ = console
    page.goto("http://stowling.test/tasks.html")
    expect(page.locator("html")).to_have_attribute("data-theme", theme)
    for removed in (
        "#runtime-experiments", "#runtime-experiment-badge",
        "#refresh-food-safe-pause", "#refresh-error-skip", "#refresh-failure-cooldown",
        "#auto-eat-experiments-settings", "#auto-eat-error-skip", "#auto-eat-failure-cooldown",
        "#material-experiments-settings", "#material-error-skip", "#material-failure-cooldown",
        "#move-experiments-settings", "#move-error-skip", "#move-failure-cooldown",
        "#auto-error-skip", "#auto-failure-cooldown",
        "#auto-shulker-site-recovery-check-row", "#auto-shulker-site-recovery-check",
        "#auto-pickup-full-inventory-open-fallback-row",
        "#auto-pickup-full-inventory-open-fallback",
    ):
        assert page.locator(removed).count() == 0

    mode = page.locator("#task-debug-mode")
    card_move = page.locator(f'#move-task-list article[data-task-id="{move_a}"]')
    card_eat = page.locator(f'#auto-eat-list article[data-task-id="{eat_id}"]')
    card_material = page.locator("#material-task-list article").first
    card_classify = page.locator(f'#auto-task-list article[data-task-id="{classify_id}"]')
    card_pickup = page.locator(f'#auto-task-list article[data-task-id="{pickup_id}"]')
    card_a = page.locator("#refresh-cache-list article", has_text="刷新缓存 A")
    card_b = page.locator("#refresh-cache-list article", has_text="刷新缓存 B")

    # Tasks without any experimental options never render an empty experimental menu.
    mode.check()
    card_move.locator(".pickup-task-expand").click()
    assert card_move.locator(".task-experiments-section").count() == 0
    card_eat.locator(".pickup-task-expand").click()
    expect(card_eat.locator(".task-experiments-section")).to_be_hidden()
    card_material.locator(".move-task-summary").click()
    expect(card_material.locator(".task-experiments-section")).to_be_visible()
    card_classify.locator(".pickup-task-expand").click()
    expect(page.locator("#auto-experiments-settings")).to_be_visible()
    mode.uncheck()

    # Refresh cache retains multi-area only, isolated per task with template typography.
    card_a.locator(".pickup-task-expand").click()
    menu = page.locator("#refresh-experiments-settings")
    toggle_btn = page.locator("#refresh-experiments-toggle")
    multi_switch = page.locator("#refresh-multi-area-sequence")
    expect(menu).to_be_hidden()
    assert menu.evaluate("el => el.hidden && el.inert")

    mode.check()
    expect(menu).to_be_visible()
    expect(toggle_btn).to_have_attribute("aria-expanded", "false")
    toggle_btn.click()
    expect(multi_switch).to_be_visible()
    multi_switch.check()
    page.wait_for_function("() => document.querySelector('#refresh-cache-message').textContent.includes('已自动保存')")
    expect(card_a.locator(".task-experiment-active")).to_contain_text("refresh-multi-area-sequence")
    expect(card_b.locator(".task-experiment-active")).to_be_hidden()
    assert_experiment_row_matches_template(
        page, "#refresh-experiments-toggle", "#refresh-experiments-title",
        "#refresh-multi-area-sequence-row", "#refresh-multi-area-sequence",
        card_a.locator(".task-experiment-active"),
    )
    refresh_put = [body for method, path, body in writes if method == "PUT" and path == f"/v1/tasks/{refresh_a}"][-1]
    assert "errorSkipEnabled" not in refresh_put
    assert "failureCooldownEnabled" not in refresh_put
    assert "foodPauseResumeEnabled" not in refresh_put["steps"][0]["parameters"]

    # Active indicator stays visible when collapsed and experimental mode is OFF.
    toggle_btn.click()
    card_a.locator(".pickup-task-expand").click()
    mode.uncheck()
    expect(menu).to_be_hidden()
    assert menu.evaluate("el => el.inert")
    expect(card_a.locator(".task-experiment-active")).to_be_visible()

    # Packing retains template typography and is independent of safe hand reselection.
    mode.check()
    card_pickup.locator(".pickup-task-expand").click()
    expect(page.locator("#auto-experiments-settings")).to_be_visible()
    page.locator("#auto-experiments-toggle").click()
    expect(page.locator("#auto-packing-settings")).to_be_visible()
    packing_switch = page.locator("#auto-cache-packing-enabled")
    expect(packing_switch).not_to_be_checked()
    packing_switch.check(force=True)
    page.wait_for_function("() => document.querySelector('#auto-task-message').textContent.includes('已自动保存')")
    expect(card_pickup.locator(".task-experiment-active")).to_contain_text("cachePolicy.enabled")
    expect(card_classify.locator(".task-experiment-active")).to_be_hidden()
    pickup_put = [body for method, path, body in writes
                  if method == "PUT" and path == f"/v1/auto-classify-tasks/{pickup_id}"][-1]
    assert "errorSkipEnabled" not in pickup_put
    assert "failureCooldownEnabled" not in pickup_put
    assert "pickupFullInventoryOpenFallbackEnabled" not in pickup_put
    packing_metrics = page.evaluate("""() => {
        const rootText = getComputedStyle(document.body).color;
        const muted = document.createElement("span");
        muted.style.color = "var(--muted)";
        document.body.append(muted);
        const mutedColor = getComputedStyle(muted).color;
        muted.remove();
        const title = document.querySelector('#auto-packing-title');
        const badge = document.querySelector('#auto-packing-toggle .task-debug-badge');
        const active = document.querySelector('#auto-task-list article[data-task-id="66666666-6666-6666-6666-666666666666"] .task-experiment-active');
        return {
            rootText, mutedColor,
            titleColor: getComputedStyle(title).color,
            titleSize: getComputedStyle(title).fontSize,
            titleWeight: getComputedStyle(title).fontWeight,
            badgeSize: getComputedStyle(badge).fontSize,
            badgeWeight: getComputedStyle(badge).fontWeight,
            activeColor: getComputedStyle(active).color,
            activeSize: getComputedStyle(active).fontSize,
            activeWeight: getComputedStyle(active).fontWeight,
        };
    }""")
    assert packing_metrics["titleColor"] == packing_metrics["rootText"]
    assert packing_metrics["titleSize"] == "16px"
    assert packing_metrics["titleWeight"] == "400"
    assert packing_metrics["badgeSize"] == "12px"
    assert packing_metrics["badgeWeight"] == "400"
    assert packing_metrics["activeColor"] == packing_metrics["mutedColor"]
    assert packing_metrics["activeSize"] == "12px"
    assert packing_metrics["activeWeight"] == "400"


def test_pickup_cache_hand_reselection_is_saved_for_one_task(console):
    page, state, writes, _, _, _, _, _, classify_id, pickup_id, _ = console
    second_id = "66666666-6666-6666-6666-666666666667"
    source = next(item for item in state["autoClassify"] if item["id"] == pickup_id)
    state["autoClassify"].append({**source, "id": second_id, "name": "掉落物拾取 B",
                                  "collectionTaskRef": f"task:{second_id}",
                                  "interruptionTaskRef": f"task:{second_id}"})
    page.goto("http://stowling.test/tasks.html")
    first = page.locator(f'#auto-task-list article[data-task-id="{pickup_id}"]')
    second = page.locator(f'#auto-task-list article[data-task-id="{second_id}"]')
    classification = page.locator(f'#auto-task-list article[data-task-id="{classify_id}"]')
    mode = page.locator("#task-debug-mode")
    menu = page.locator("#auto-experiments-toggle")
    toggle = page.locator("#auto-cache-hand-reselect")
    first.locator(".pickup-task-expand").click()
    expect(toggle).to_be_hidden()
    mode.check()
    menu.click()
    expect(toggle).not_to_be_checked()
    assert_experiment_row_matches_template(
        page, "#auto-experiments-toggle", "#auto-experiments-title",
        "label:has(#auto-cache-hand-reselect)", "#auto-cache-hand-reselect",
        first.locator(".task-experiment-active"),
    )
    toggle.focus()
    page.keyboard.press("Space")
    expect(toggle).to_be_checked()
    expect(page.locator("#auto-task-message")).to_contain_text("已自动保存")
    assert any(method == "PUT" and path == f"/v1/auto-classify-tasks/{pickup_id}"
               and body.get("pickupCacheOpenHandReselectEnabled") is True
               and body["cachePolicy"]["enabled"] is False for method, path, body in writes)
    mode.uncheck()
    expect(toggle).to_be_hidden()
    assert toggle.evaluate("el => Boolean(el.closest('[inert]'))")
    toggle.evaluate("el => el.focus()")
    expect(toggle).not_to_be_focused()
    expect(first.locator(".task-experiment-active")).to_contain_text("pickup-cache-open-hand-reselect")
    expect(second.locator(".task-experiment-active")).to_be_hidden()
    page.reload()
    mode.check()
    second.locator(".pickup-task-expand").click()
    menu.click()
    expect(toggle).not_to_be_checked()
    classification.locator(".pickup-task-expand").click()
    expect(menu).to_be_visible()
    expect(toggle).to_be_hidden()
    first.locator(".pickup-task-expand").click()
    menu.click()
    expect(toggle).to_be_checked()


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


def test_packing_recovery_stand_is_saved_for_one_task(console):
    page, state, writes, _, _, _, _, _, classify_id, pickup_id, _ = console
    second_id = "66666666-6666-6666-6666-666666666667"
    source = next(item for item in state["autoClassify"] if item["id"] == classify_id)
    state["autoClassify"].append({**source, "id": second_id, "name": "分类 B",
                                  "classificationTaskRef": f"task:{second_id}",
                                  "interruptionTaskRef": f"task:{second_id}"})
    page.goto("http://stowling.test/tasks.html")
    first = page.locator(f'#auto-task-list article[data-task-id="{classify_id}"]')
    second = page.locator(f'#auto-task-list article[data-task-id="{second_id}"]')
    pickup = page.locator(f'#auto-task-list article[data-task-id="{pickup_id}"]')
    mode = page.locator("#task-debug-mode")
    menu = page.locator("#auto-experiments-toggle")
    toggle = page.locator("#auto-packing-recovery-stand")
    first.locator(".pickup-task-expand").click()
    expect(toggle).to_be_hidden()
    mode.check()
    menu.click()
    expect(toggle).not_to_be_checked()
    assert_experiment_row_matches_template(
        page, "#auto-experiments-toggle", "#auto-experiments-title",
        "label:has(#auto-packing-recovery-stand)", "#auto-packing-recovery-stand",
        first.locator(".task-experiment-active"),
    )
    toggle.focus()
    page.keyboard.press("Space")
    expect(toggle).to_be_checked()
    expect(page.locator("#auto-task-message")).to_contain_text("已自动保存")
    assert any(method == "PUT" and path == f"/v1/auto-classify-tasks/{classify_id}"
               and body.get("packingRecoveryStandBeforePlaceEnabled") is True
               and body["cachePolicy"]["enabled"] is False for method, path, body in writes)
    mode.uncheck()
    expect(toggle).to_be_hidden()
    assert toggle.evaluate("el => Boolean(el.closest('[inert]'))")
    toggle.evaluate("el => el.focus()")
    expect(toggle).not_to_be_focused()
    expect(first.locator(".task-experiment-active")).to_contain_text("packing-recovery-stand-before-place")
    expect(second.locator(".task-experiment-active")).to_be_hidden()
    page.reload()
    mode.check()
    second.locator(".pickup-task-expand").click()
    menu.click()
    expect(toggle).not_to_be_checked()
    pickup.locator(".pickup-task-expand").click()
    expect(menu).to_be_visible()
    expect(toggle).to_be_hidden()
    first.locator(".pickup-task-expand").click()
    menu.click()
    expect(toggle).to_be_checked()

def test_storage_experiments_follow_the_selected_task_and_save(console):
    page, state, writes, _, _, _, _, eat, classify, pickup, material = console
    state["autoEat"][0]["settings"].update(autoRefill=True, coordinateId="11111111-1111-1111-1111-111111111111")
    page.goto("http://stowling.test/tasks.html")
    page.locator("#task-debug-mode").check()
    for task_id, card_selector, header, menu, key, api in [
        (classify, "#auto-task-list", ".pickup-task-expand", "#auto-experiments-toggle",
         "confirmedOverflowHandoff", "auto-classify-tasks"),
        (pickup, "#auto-task-list", ".pickup-task-expand", "#auto-experiments-toggle",
         "verifyCleanupRetry", "auto-classify-tasks"),
        (eat, "#auto-eat-list", ".pickup-task-expand", "#auto-eat-storage-experiments summary",
         "stopFoodAfterBatch", "auto-eat-tasks"),
        (material, "#material-task-list", ".move-task-summary", "#material-storage-experiments summary",
         "verifyCleanupRetry", "tasks"),
    ]:
        cards = page.locator(f"{card_selector} article")
        card = (cards.filter(has=page.locator(f"#material-task-body-{task_id}")) if api == "tasks"
                else page.locator(f'{card_selector} article[data-task-id="{task_id}"]'))
        card.locator(header).click()
        card.locator(menu).click()
        control = card.locator(f'[data-storage-experiment="{key}"]')
        expect(control).not_to_be_checked()
        with page.expect_response(lambda response: response.request.method == "PUT"
                                  and response.url.endswith(f"/v1/{api}/{task_id}")):
            control.check()
        payload = writes[-1][2]
        flags = payload["storageExperiments"] if api == "auto-eat-tasks" else payload["cleanupPolicy"]["storageExperiments"]
        assert flags[key] is True
        expect(card.locator(".task-experiment-active")).to_contain_text(key)
        if api == "auto-eat-tasks":
            assert_experiment_row_matches_template(
                page, menu, menu + " strong", f'label:has([data-storage-experiment="{key}"])',
                f'[data-storage-experiment="{key}"]', card.locator(".task-experiment-active"))
    page.reload()
    classification = page.locator(f'#auto-task-list article[data-task-id="{classify}"]')
    classification.locator(".pickup-task-expand").click()
    classification.locator("#auto-experiments-toggle").click()
    expect(classification.locator('[data-storage-experiment="confirmedOverflowHandoff"]')).to_be_checked()
    expect(classification.locator('[data-storage-experiment="verifyCleanupRetry"]')).not_to_be_checked()
