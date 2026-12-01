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
                    "errorSkipEnabled": False,
                    "failureCooldownEnabled": False,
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
                    "errorSkipEnabled": False,
                    "failureCooldownEnabled": False,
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
                    "errorSkipEnabled": False,
                    "failureCooldownEnabled": False,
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
                    "errorSkipEnabled": False,
                    "failureCooldownEnabled": False,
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
                        "errorSkipEnabled": False,
                        "failureCooldownEnabled": False,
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
                    "errorSkipEnabled": False,
                    "failureCooldownEnabled": False,
                    "pickupFullInventoryOpenFallbackEnabled": False,
                    "shulkerSiteRecoveryCheckEnabled": False,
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
                    "errorSkipEnabled": False,
                    "failureCooldownEnabled": False,
                    "pickupFullInventoryOpenFallbackEnabled": False,
                    "shulkerSiteRecoveryCheckEnabled": False,
                },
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
                writes.append((method, path, body["errorSkipEnabled"], body["failureCooldownEnabled"]))
                state["revision"] = str(int(state["revision"]) + 1)
                for item in state["autoClassify"]:
                    if item["id"] == task_id:
                        item["errorSkipEnabled"] = bool(body["errorSkipEnabled"])
                        item["failureCooldownEnabled"] = bool(body["failureCooldownEnabled"])
                        item["pickupFullInventoryOpenFallbackEnabled"] = (
                            item["kind"] != "CLASSIFICATION"
                            and bool(body.get("pickupFullInventoryOpenFallbackEnabled"))
                        )
                        item["shulkerSiteRecoveryCheckEnabled"] = (
                            item["kind"] == "CLASSIFICATION"
                            and bool(body.get("shulkerSiteRecoveryCheckEnabled"))
                        )
                        route.fulfill(json={"revision": state["revision"], "item": item})
                        return
            elif path == "/v1/tasks":
                route.fulfill(json={"revision": state["revision"], "tasks": state["tasks"],
                                    "schedules": {}, "enabledSchedules": []})
            elif path.startswith("/v1/tasks/") and method == "PUT":
                task_id = path.split("/")[-1]
                body = route.request.post_data_json
                writes.append((method, path, body["errorSkipEnabled"], body["failureCooldownEnabled"]))
                state["revision"] = str(int(state["revision"]) + 1)
                for task in state["tasks"]:
                    if task["id"] == task_id:
                        task["errorSkipEnabled"] = bool(body["errorSkipEnabled"])
                        task["failureCooldownEnabled"] = bool(body["failureCooldownEnabled"])
                route.fulfill(json={"revision": state["revision"], "taskId": task_id,
                                    "tasks": state["tasks"], "schedules": {}, "enabledSchedules": []})
            elif path == "/v1/auto-eat-tasks":
                route.fulfill(json={"revision": state["revision"], "items": state["autoEat"]})
            elif path.startswith("/v1/auto-eat-tasks/") and method == "PUT":
                task_id = path.split("/")[-1]
                body = route.request.post_data_json
                writes.append((method, path, body["errorSkipEnabled"], body["failureCooldownEnabled"]))
                state["revision"] = str(int(state["revision"]) + 1)
                for item in state["autoEat"]:
                    if item["id"] == task_id:
                        item["settings"]["errorSkipEnabled"] = bool(body["errorSkipEnabled"])
                        item["settings"]["failureCooldownEnabled"] = bool(body["failureCooldownEnabled"])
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
        yield (
            page, state, writes, cooldowns, theme,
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


def test_per_task_switch_lives_inside_task_card_and_isolates_tasks(console):
    page, state, writes, _, theme, move_a, refresh_a, refresh_b, eat_id, classify_id, pickup_id, material_id = console
    page.goto("http://stowling.test/tasks.html")
    expect(page.locator("html")).to_have_attribute("data-theme", theme)
    assert page.locator("#runtime-experiments").count() == 0
    assert page.locator("#runtime-experiment-badge").count() == 0
    assert page.locator("#move-experiments-settings").count() == 0
    assert page.locator("#move-error-skip").count() == 0
    assert page.locator("#move-failure-cooldown").count() == 0
    assert page.locator("#material-failure-cooldown").count() == 0

    card_move = page.locator(f'#move-task-list article[data-task-id="{move_a}"]')
    card_a = page.locator("#refresh-cache-list article", has_text="刷新缓存 A")
    card_b = page.locator("#refresh-cache-list article", has_text="刷新缓存 B")
    card_eat = page.locator(f'#auto-eat-list article[data-task-id="{eat_id}"]')

    # Pure manual, no-cleanup move task has no experimental submenu or active status badge.
    card_move.locator(".pickup-task-expand").click()
    mode = page.locator("#task-debug-mode")
    mode.check()
    assert card_move.locator(".task-experiments-section").count() == 0
    assert card_move.locator(".task-experiment-active").count() == 0
    mode.uncheck()

    card_a.locator(".pickup-task-expand").click()

    menu = page.locator("#refresh-experiments-settings")
    toggle_btn = page.locator("#refresh-experiments-toggle")
    switch = page.locator("#refresh-error-skip")
    expect(menu).to_be_hidden()
    assert menu.evaluate("el => el.hidden && el.inert")

    mode.check()
    expect(menu).to_be_visible()
    expect(toggle_btn).to_have_attribute("aria-expanded", "false")
    expect(switch).to_be_hidden()

    toggle_btn.click()
    expect(toggle_btn).to_have_attribute("aria-expanded", "true")
    expect(switch).to_be_visible()
    expect(switch).not_to_be_checked()

    switch.check()
    expect(card_a.locator(".task-experiment-active")).to_be_visible()
    expect(card_a.locator(".task-experiment-active")).to_contain_text("task-error-skip")
    expect(card_b.locator(".task-experiment-active")).to_be_hidden()
    expect(card_eat.locator(".task-experiment-active")).to_be_hidden()
    assert_experiment_row_matches_template(
        page, "#refresh-experiments-toggle", "#refresh-experiments-title",
        "#refresh-error-skip-row", "#refresh-error-skip",
        card_a.locator(".task-experiment-active"),
    )

    # Wait for autosave PUT on refresh_a only.
    page.wait_for_function("() => document.querySelector('#refresh-cache-message').textContent.includes('已自动保存')")
    assert ("PUT", f"/v1/tasks/{refresh_a}", True, False) in writes
    assert state["tasks"][1]["errorSkipEnabled"] is True
    assert state["tasks"][2]["errorSkipEnabled"] is False

    cooldown = page.locator("#refresh-failure-cooldown")
    expect(cooldown).not_to_be_checked()
    cooldown.focus()
    cooldown.press("Space")
    expect(card_a.locator(".task-experiment-active")).to_contain_text("task-failure-cooldown")
    page.wait_for_function("() => document.querySelector('#refresh-cache-message').textContent.includes('已自动保存')")
    assert ("PUT", f"/v1/tasks/{refresh_a}", True, True) in writes
    switch.uncheck()
    page.wait_for_function("() => document.querySelector('#refresh-cache-message').textContent.includes('已自动保存')")
    assert ("PUT", f"/v1/tasks/{refresh_a}", False, True) in writes
    expect(card_a.locator(".task-experiment-active")).not_to_contain_text("task-error-skip")
    assert state["tasks"][2]["failureCooldownEnabled"] is False
    assert_experiment_row_matches_template(
        page, "#refresh-experiments-toggle", "#refresh-experiments-title",
        "#refresh-failure-cooldown-row", "#refresh-failure-cooldown", card_a.locator(".task-experiment-active"),
    )

    # Active indicator stays visible on card A when collapsed and experimental mode is OFF.
    toggle_btn.click()
    card_a.locator(".pickup-task-expand").click()
    mode.uncheck()
    expect(menu).to_be_hidden()
    assert menu.evaluate("el => el.inert")
    expect(card_a.locator(".task-experiment-active")).to_be_visible()
    expect(card_b.locator(".task-experiment-active")).to_be_hidden()

    cooldown.evaluate("control => control.focus()")
    expect(cooldown).not_to_be_focused()

    # Reload preserves per-task state.
    page.reload()
    expect(page.locator("#refresh-cache-list article", has_text="刷新缓存 A").locator(".task-experiment-active")).to_be_visible()
    expect(page.locator("#refresh-cache-list article", has_text="刷新缓存 B").locator(".task-experiment-active")).to_be_hidden()

    mode.check()
    card_a.locator(".pickup-task-expand").click()
    toggle_btn.click()
    expect(switch).not_to_be_checked()
    expect(cooldown).to_be_checked()
    previous_input = cooldown.element_handle()
    card_b.locator(".pickup-task-expand").click()
    toggle_btn.click()
    expect(switch).not_to_be_checked()
    expect(cooldown).not_to_be_checked()
    assert previous_input.evaluate("node => !node.isConnected")

    # Auto-eat card also has its own bottom experimental submenu with template typography.
    mode.check()
    card_eat.locator(".pickup-task-expand").click()
    eat_menu = page.locator("#auto-eat-experiments-settings")
    expect(eat_menu).to_be_visible()
    page.locator("#auto-eat-experiments-toggle").click()
    page.locator("#auto-eat-error-skip").check()
    page.wait_for_function("() => document.querySelector('#auto-eat-message').textContent.includes('已自动保存')")
    assert ("PUT", f"/v1/auto-eat-tasks/{eat_id}", True, False) in writes
    expect(card_eat.locator(".task-experiment-active")).to_be_visible()
    expect(card_eat.locator(".task-experiment-active")).to_contain_text("task-error-skip")
    assert_experiment_row_matches_template(
        page, "#auto-eat-experiments-toggle", "#auto-eat-experiments-title",
        "#auto-eat-error-skip-row", "#auto-eat-error-skip",
        card_eat.locator(".task-experiment-active"),
    )

    # Classification card hosts the switch inside its bottom experimental submenu with template typography.
    card_classify = page.locator(f'#auto-task-list article[data-task-id="{classify_id}"]')
    card_classify.locator(".pickup-task-expand").click()
    expect(page.locator("#auto-experiments-settings")).to_be_visible()
    page.locator("#auto-experiments-toggle").click()
    page.locator("#auto-error-skip").check()
    page.wait_for_function("() => document.querySelector('#auto-task-message').textContent.includes('已自动保存')")
    assert ("PUT", f"/v1/auto-classify-tasks/{classify_id}", True, False) in writes
    expect(card_classify.locator(".task-experiment-active")).to_be_visible()
    expect(card_classify.locator(".task-experiment-active")).to_contain_text("task-error-skip")
    assert_experiment_row_matches_template(
        page, "#auto-experiments-toggle", "#auto-experiments-title",
        "#auto-error-skip-row", "#auto-error-skip",
        card_classify.locator(".task-experiment-active"),
    )
    expect(page.locator("#auto-pickup-full-inventory-open-fallback-row")).to_be_hidden()
    expect(page.locator("#auto-shulker-site-recovery-check-row")).to_be_visible()
    site_recovery_switch = page.locator("#auto-shulker-site-recovery-check")
    expect(site_recovery_switch).not_to_be_checked()
    site_recovery_switch.check()
    page.wait_for_function("() => document.querySelector('#auto-task-message').textContent.includes('已自动保存')")
    expect(card_classify.locator(".task-experiment-active")).to_contain_text(
        "classification-shulker-site-recovery-check"
    )
    assert_experiment_row_matches_template(
        page, "#auto-experiments-toggle", "#auto-experiments-title",
        "#auto-shulker-site-recovery-check-row", "#auto-shulker-site-recovery-check",
        card_classify.locator(".task-experiment-active"),
    )

    # Pickup card hosts the full-inventory open fallback switch with template typography and persists it per task.
    card_pickup = page.locator(f'#auto-task-list article[data-task-id="{pickup_id}"]')
    card_pickup.locator(".pickup-task-expand").click()
    page.locator("#auto-experiments-toggle").click()
    expect(page.locator("#auto-shulker-site-recovery-check-row")).to_be_hidden()
    expect(page.locator("#auto-pickup-full-inventory-open-fallback-row")).to_be_visible()
    fallback_switch = page.locator("#auto-pickup-full-inventory-open-fallback")
    expect(fallback_switch).not_to_be_checked()
    fallback_switch.check()
    page.wait_for_function("() => document.querySelector('#auto-task-message').textContent.includes('已自动保存')")
    expect(card_pickup.locator(".task-experiment-active")).to_be_visible()
    expect(card_pickup.locator(".task-experiment-active")).to_contain_text("pickup-full-inventory-open-fallback")
    expect(card_pickup.locator(".task-experiment-active")).not_to_contain_text(
        "classification-shulker-site-recovery-check"
    )
    expect(card_classify.locator(".task-experiment-active")).not_to_contain_text("pickup-full-inventory-open-fallback")
    assert_experiment_row_matches_template(
        page, "#auto-experiments-toggle", "#auto-experiments-title",
        "#auto-pickup-full-inventory-open-fallback-row", "#auto-pickup-full-inventory-open-fallback",
        card_pickup.locator(".task-experiment-active"),
    )
    expect(page.locator("#auto-packing-settings")).to_be_visible()
    packing_metrics = page.evaluate("""() => {
        const title = document.querySelector('#auto-packing-title');
        const badge = document.querySelector('#auto-packing-toggle .task-debug-badge');
        return {
            titleSize: getComputedStyle(title).fontSize,
            titleWeight: getComputedStyle(title).fontWeight,
            badgeSize: getComputedStyle(badge).fontSize,
            badgeWeight: getComputedStyle(badge).fontWeight,
        };
    }""")
    assert packing_metrics == {
        "titleSize": "16px", "titleWeight": "400",
        "badgeSize": "12px", "badgeWeight": "400",
    }

    # Material-collection card keeps error-skip only (no failure cooldown) with template typography.
    card_material = page.locator("#material-task-list article").first
    card_material.locator(".move-task-summary").click()
    page.locator("#material-experiments-toggle").click()
    assert page.locator("#material-failure-cooldown").count() == 0
    page.locator("#material-error-skip").check()
    page.wait_for_function("() => document.querySelector('#material-save-status').textContent.includes('已自动保存')")
    assert ("PUT", f"/v1/tasks/{material_id}", True, False) in writes
    assert_experiment_row_matches_template(
        page, "#material-experiments-toggle", "#material-experiments-title",
        "#material-error-skip-row", "#material-error-skip",
        card_material.locator(".task-experiment-active"),
    )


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
