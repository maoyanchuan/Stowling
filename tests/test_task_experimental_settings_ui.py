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
    expect(page.locator("#pickup-flow-section")).to_be_visible()
    expect(page.locator(".task-select-wrap:has(> #auto-detection-point) > .task-select-trigger")).to_be_visible()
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


def test_task_entries_locate_missing_settings_and_keep_drafts(console):
    page, _, writes, theme, *_ = console
    errors = []
    page.on("pageerror", lambda error: errors.append(error))
    if theme == "gray":
        page.set_viewport_size({"width": 390, "height": 820})
    page.goto("http://stowling.test/tasks.html")
    expect(page.locator(".move-task-options button:enabled")).to_have_count(8)
    for entry, field in [
        ("new-move-task", "move-saved-coordinate"),
        ("new-auto-task", "auto-detection-point"),
        ("new-classification-task", "auto-cache-location"),
        ("new-material-task", "material-query"),
        ("new-refresh-cache-task", "refresh-cache-target"),
        ("new-craft-restock-task", "craft-restock-targets"),
    ]:
        page.locator("#" + entry).click()
        expect(page.locator("form:visible")).to_have_count(1)
        card = page.locator("article:has(form:visible)")
        card.locator(".pickup-task-header .pickup-task-expand").click()
        card = page.locator("article:has(#" + field + ")")
        card.locator(".pickup-task-header .task-switch-help").click()
        expect(card.locator(".task-issue")).to_be_visible()
        focus = page.locator("#material-query" if field == "material-query" else
                             f".task-select-wrap:has(> #{field}) > .task-select-trigger")
        expect(focus).to_be_focused()
        expect(focus).to_have_attribute("aria-invalid", "true")
        expect(focus).to_be_in_viewport()
        expect(card.locator(".pickup-task-header input")).not_to_be_checked()
    page.locator("#craft-restock-targets").select_option(index=0, force=True)
    expect(page.locator(".task-issue")).to_have_count(0)
    page.locator("#new-craft-restock-task").click()
    page.locator("#new-move-task").click()
    page.locator("#craft-restock-editor .task-switch-help").press("Enter")
    expect(page.locator("#craft-restock-work-summary")).to_have_attribute("aria-expanded", "true")
    expect(page.locator(".task-select-wrap:has(> #craft-restock-work-area) > .task-select-trigger")).to_be_focused()
    expect(page.locator(".task-select-wrap:has(> #craft-restock-work-area) > .task-select-trigger")).to_be_in_viewport()
    assert not errors
    assert not writes


def test_start_error_reopens_saved_task_and_marks_nested_field(console):
    page, _, writes, _, *ids = console
    pickup_id = ids[5]
    page.route("**/auto-classify-tasks/*/start", lambda route: route.fulfill(
        status=400, json={"error": {"message": "掉落物检测间隔需为 1 至 60 秒"}}
    ))
    page.goto("http://stowling.test/tasks.html")
    page.locator("#open-task-creator").click()
    page.locator("#new-move-task").click()
    card = page.locator(f'#auto-task-list article[data-task-id="{pickup_id}"]')
    card.locator(".pickup-task-header input").click()
    expect(page.locator("#hero-editor-host .task-issue")).to_contain_text("检测间隔")
    expect(page.locator('#pickup-flow-canvas [data-flow-step="detect"]')).to_have_attribute("aria-selected", "true")
    expect(page.locator("#auto-detection-interval")).to_be_focused()
    expect(page.locator("#auto-detection-interval")).to_have_attribute("aria-invalid", "true")
    expect(page.locator("#move-task-form")).to_be_hidden()
    expect(card.locator(".pickup-task-header input")).not_to_be_checked()
    assert not writes
    page.locator("#auto-detection-interval").fill("4")
    expect(page.locator(".task-issue")).to_have_count(0)
    expect(page.locator("#auto-task-message")).to_contain_text("已自动保存")


def test_classification_limit_in_nested_menus_is_revealed_without_saving(console):
    page, _, writes, *_ = console
    page.goto("http://stowling.test/tasks.html")
    page.locator("#new-classification-task").click()
    page.locator("#auto-packing-summary").click()
    page.locator("#auto-empty-warehouse-enabled").check()
    page.locator("#auto-empty-warehouse-location").select_option(index=1, force=True)
    retain = page.locator("#auto-empty-cache-retain")
    retain.uncheck()
    retain.check()
    limit = page.locator("#auto-empty-cache-limit")
    limit.fill("4000")
    expect(page.locator("#auto-task-message")).to_contain_text("3456")
    toggles = page.locator("#auto-empty-box-settings .settings-option-toggle")
    for toggle in reversed(toggles.all()):
        toggle.click()
    page.locator("#auto-packing-summary").click()
    expect(limit).to_be_hidden()
    page.locator("#auto-task-draft .task-switch-help").click()
    expect(page.locator("#auto-packing-summary")).to_have_attribute("aria-expanded", "true")
    expect(limit).to_be_focused()
    expect(limit).to_have_value("4000")
    expect(page.locator(".task-issue")).to_contain_text("3456")
    expect(retain).to_be_checked()
    assert not writes


def test_interruption_controls_live_in_cleanup_submenus_and_align_with_switches(console):
    page, _, _, theme, _, refresh_a, _, eat_id, classify_id, _, material_id = console
    page.set_viewport_size({"width": 1280, "height": 1100})
    page.goto("http://stowling.test/tasks.html")

    # 1. Classification: yield is inside cleanup submenu; all 3 switched submenu arrows align
    c_card = page.locator(f'#auto-task-list article[data-task-id="{classify_id}"]')
    c_card.locator(".pickup-task-expand").click()
    cleanup = c_card.locator("#auto-cleanup-settings .task-cleanup-section")
    expect(cleanup.locator("summary")).to_contain_text("阶段完成中断")
    expect(c_card.locator("#classification-yield")).to_be_hidden()
    cleanup.locator("summary").click()
    expect(cleanup.locator("#classification-yield + .task-select-trigger")).to_be_visible()
    yield_row = cleanup.locator(".move-field:has(#classification-yield)")
    layout = yield_row.evaluate("""row => {
        const label = row.firstElementChild.getBoundingClientRect();
        const trigger = row.querySelector('.task-select-trigger').getBoundingClientRect();
        const note = row.querySelector('small').getBoundingClientRect();
        return {
            display: getComputedStyle(row).display,
            labelAboveNote: label.bottom <= note.top + 2,
            labelLeftOfTrigger: label.right <= trigger.left + 2,
            noteLeftOfTrigger: note.right <= trigger.left + 2,
            labelSingleLine: label.height < 40,
        };
    }""")
    assert layout == {
        "display": "grid",
        "labelAboveNote": True,
        "labelLeftOfTrigger": True,
        "noteLeftOfTrigger": True,
        "labelSingleLine": True,
    }

    c_card.locator("#auto-packing-summary").click()
    c_card.locator("#auto-empty-warehouse-enabled").check()
    c_card.locator("#auto-overflow-toggle").click()
    c_card.locator('label[for="robot-warehouse-enabled"]').click()
    c_card.locator("#auto-overflow-storage-enabled").check()
    expect(c_card.locator("#auto-overflow-toggle")).to_contain_text("机器人仓库 → 溢出&不可分类")
    centers = c_card.evaluate("""card => {
        const rows = [
            card.querySelector('#auto-empty-box-settings > .settings-option > .settings-option-header'),
            card.querySelector('#robot-warehouse-settings > .auto-phase-header'),
            card.querySelector('#auto-overflow-storage-settings > .settings-option-header'),
        ];
        return rows.map(row => {
            const arrow = row.querySelector('.task-option-chevron, .classification-overflow-chevron').getBoundingClientRect();
            const sw = row.querySelector('input.settings-switch, .auto-switch-track').getBoundingClientRect();
            return {cx: Math.round(arrow.x + arrow.width / 2), gap: Math.round(sw.x - arrow.right)};
        });
    }""")
    assert len({item["cx"] for item in centers}) == 1
    assert all(abs(item["gap"] - 16) <= 1 for item in centers)

    # 2. Material: cleanup submenu has no legacy card box, yield inside it, indented cleanly
    m_card = page.locator(f'#material-task-list article[data-task-id="{material_id}"]')
    m_card.locator(".pickup-task-expand").click()
    m_cleanup = m_card.locator("#material-storage-settings .task-cleanup-section")
    expect(m_cleanup.locator("summary")).to_contain_text("阶段完成中断")
    m_cleanup.locator("summary").click()
    expect(m_cleanup.locator("#material-yield + .task-select-trigger")).to_be_visible()
    m_styles = m_cleanup.evaluate("""el => {
        const s = getComputedStyle(el);
        const detail = getComputedStyle(el.querySelector('.settings-detail'));
        return {bg: s.backgroundColor, border: s.borderTopWidth, padLeft: detail.paddingLeft};
    }""")
    assert m_styles == {"bg": "rgba(0, 0, 0, 0)", "border": "0px", "padLeft": "20px"}

    # 3. Refresh cache: schedule & yield live inside collapsible submenus
    r_card = page.locator(f'#refresh-cache-list article[data-task-id="{refresh_a}"]')
    r_card.locator(".pickup-task-expand").click()
    r_schedule = r_card.locator("#refresh-schedule-settings")
    expect(r_schedule.locator("#refresh-schedule-description")).to_have_text("仅手动")
    expect(r_card.locator("#refresh-schedule-mode + .task-select-trigger")).to_be_hidden()
    r_schedule.locator("#refresh-schedule-summary").click()
    expect(r_card.locator("#refresh-schedule-mode + .task-select-trigger")).to_be_visible()
    r_cleanup = r_card.locator("#refresh-cleanup-settings")
    expect(r_cleanup.locator("#refresh-cleanup-description")).to_have_text("随时中断")
    r_cleanup.locator("#refresh-cleanup-summary").click()
    r_row = r_cleanup.locator(".move-field:has(#refresh-yield)")
    assert r_row.evaluate("row => getComputedStyle(row).display === 'grid' && row.firstElementChild.getBoundingClientRect().height < 40")

    # 4. Auto-eat: special task lives inside schedule submenu and aligns cleanly
    e_card = page.locator(f'#auto-eat-list article[data-task-id="{eat_id}"]')
    e_card.locator(".pickup-task-expand").click()
    expect(e_card.locator("#auto-eat-schedule-description")).to_have_text("优先插队 · 吃完恢复原任务")
    expect(e_card.locator("#auto-eat-special + .task-select-trigger")).to_be_hidden()
    e_card.locator("#auto-eat-schedule-summary").click()
    special_row = e_card.locator(".move-field:has(#auto-eat-special)")
    expect(special_row.locator(".task-select-trigger")).to_be_visible()
    assert special_row.evaluate("""row => {
        const label = row.firstElementChild.getBoundingClientRect();
        const trigger = row.querySelector('.task-select-trigger').getBoundingClientRect();
        return label.right <= trigger.left + 2;
    }""")
    e_card.locator("#auto-eat-refill").check()
    assert e_card.locator('label[for="auto-eat-coordinate"]').evaluate(
        "el => getComputedStyle(el).fontSize"
    ) == "16px"

    # 5. Organize zones: overflow & empty box settings live inside collapsible submenu
    page.locator("#new-organize-zones-task").click()
    o_card = page.locator("#organize-zones-editor")
    expect(o_card.locator("#organize-extra-description")).to_have_text("均不指定 · 超额物留在原箱")
    expect(o_card.locator("#organize-overflow + .task-select-trigger")).to_be_hidden()
    o_card.locator("#organize-extra-summary").click()
    expect(o_card.locator("#organize-overflow + .task-select-trigger")).to_be_visible()
    expect(o_card.locator("#organize-empty + .task-select-trigger")).to_be_visible()

