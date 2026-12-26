import re
from collections.abc import Iterator
from pathlib import Path
from typing import Any

import pytest


WEB = Path(__file__).resolve().parents[1] / "src/main/resources/stowling-web"


@pytest.fixture
def eat_page() -> Iterator[Any]:
    playwright = pytest.importorskip("playwright.sync_api")
    with playwright.sync_playwright() as runtime:
        browser = None
        try:
            browser = runtime.chromium.launch()
        except playwright.Error as error:
            for channel in ("msedge", "chrome"):
                try:
                    browser = runtime.chromium.launch(channel=channel)
                    break
                except playwright.Error:
                    continue
            if browser is None:
                pytest.skip(f"Playwright Chromium is required: {error}")
        page = browser.new_page(viewport={"width": 1000, "height": 1000})
        html = (WEB / "tasks.html").read_text(encoding="utf-8")
        html = re.sub(r"<script\b[^>]*>[\s\S]*?</script>", "", html)
        page.set_content(re.sub(r"<link\b[^>]*>", "", html))
        page.evaluate("""() => {
            const ids = ['auto-eat-draft', 'auto-eat-list', 'auto-eat-status',
                'new-auto-eat', 'refresh-move-tasks'];
            document.body.replaceChildren(...ids.map(id => document.getElementById(id)));
            document.body.style.padding = '16px';
        }""")
        for name in ("styles.css", "workbench.css", "pickup-task-settings.css"):
            page.add_style_tag(content=(WEB / name).read_text(encoding="utf-8"))
        page.add_script_tag(content=r"""
            window.backend = {
                revision: '1', requests: [], errors: [], handlers: [], failSwitch: false,
                tasks: [{id: 'eat/1', settings: {name: '自动进食', enabled: false,
                    foodItemId: 'minecraft:bread', coordinateId: null,
                    foodLevelThreshold: 18, intervalSeconds: 1, priority: 'URGENT',
                    autoRefill: false, refillCount: 64}}]
            };
            window.Stowling = {
                /** @param {string} tag @param {string} css @param {string} text
                 * @returns {HTMLElement} */
                element(tag, css = '', text = '') {
                    const element = document.createElement(tag);
                    element.className = css;
                    element.textContent = text;
                    return element;
                },
                /** @returns {boolean} */
                isConnected() {return true;},
                /** @returns {void} */
                showToast() {},
                /** @param {Error} error @returns {void} */
                handleError(error) {backend.errors.push(error.message);},
                /** @param {Function} handler @returns {void} */
                onConnected(handler) {backend.handlers.push(handler);},
                /** @param {string} path @param {object} options @returns {Promise<object>} */
                async request(path, options = {}) {
                    const method = options.method || 'GET';
                    const body = options.body ? JSON.parse(options.body) : null;
                    backend.requests.push({path, method, body});
                    if (path === '/v1/auto-eat-foods') return [
                        {id: 'minecraft:bread', name: '面包'},
                        {id: 'minecraft:golden_carrot', name: '金胡萝卜'},
                        {id: 'minecraft:baked_potato', name: '烤马铃薯'},
                        {id: 'one:pie', name: '馅饼'}, {id: 'two:pie', name: '馅饼'}
                    ];
                    if (path === '/v1/coordinate-resources') return {
                        coordinates: [
                            {id: 'food', name: '主仓食物箱', x: 10, y: 64, z: -20},
                            {id: 'reserve', name: '备用食物箱', x: 90, y: 70, z: 30}
                        ],
                        regions: [{id: 'food_reg', name: '口粮储存区', storageEnabled: true, storageMode: 'BOX_PURE'}],
                        categoryZones: [{id: 'zone1', name: '农场'}],
                        catalog: {folders: [], placements: {}, warehouses: [{id: 'wh1', name: '大粮仓'}]}
                    };
                    if (path === '/v1/category-zones') return {categoryZones: [{id: 'zone1', name: '农场'}]};
                    if (path === '/v1/coordinates') return {coordinates: [
                        {id: 'food', name: '主仓食物箱', x: 10, y: 64, z: -20},
                        {id: 'reserve', name: '备用食物箱', x: 90, y: 70, z: 30}
                    ]};
                    let taskId;
                    if (method === 'POST' && /\/(start|stop)$/.test(path)) {
                        if (backend.failSwitch) throw new Error('监听切换失败');
                        backend.tasks[0].settings.enabled = path.endsWith('/start');
                    } else if (method === 'PUT') {
                        Object.assign(backend.tasks[0].settings, {
                            foodItemId: body.foodItemId, sourceRef: body.sourceRef,
                            coordinateId: body.coordinateId,
                            categoryZoneId: body.categoryZoneId,
                            foodLevelThreshold: body.foodLevelThreshold,
                            intervalSeconds: body.intervalSeconds, special: body.special,
                            stopWhenFull: body.stopWhenFull,
                            autoRefill: body.autoRefill, refillCount: body.refillCount
                        });
                        taskId = backend.tasks[0].id;
                    } else if (method === 'POST') {
                        taskId = 'eat/new';
                        const {revision, ...settings} = body;
                        backend.tasks.push({id: taskId, settings: {
                            ...settings, name: '自动进食 2', enabled: false
                        }});
                    }
                    if (method !== 'GET') {
                        backend.revision = String(Number(backend.revision) + 1);
                    }
                    return structuredClone({revision: backend.revision,
                        items: backend.tasks, taskId});
                }
            };
        """)
        for name in ("settings-ui.js", "resource-picker.js", "task-select-ui.js", "task-autosave.js", "auto-eat-ui.js"):
            page.add_script_tag(content=(WEB / name).read_text(encoding="utf-8"))
        page.evaluate("async () => {for (const handler of backend.handlers) await handler();}")
        yield page
        browser.close()


def settle(page: Any) -> None:
    page.wait_for_function("document.getAnimations().length === 0")


def open_settings(page: Any) -> None:
    page.locator("#auto-eat-list .pickup-task-header > button").click()
    settle(page)


def select_step(page: Any, step_key: str) -> None:
    page.locator(f'#auto-eat-flow-canvas [data-flow-step="{step_key}"]').click()
    settle(page)


def test_template_header_separates_disclosure_and_listening(eat_page: Any) -> None:
    page = eat_page
    card = page.locator("#auto-eat-list article")
    assert card.locator(".pickup-task-header").evaluate(
        "node => [...node.children].map(child => child.tagName)"
    ) == ["H3", "BUTTON", "INPUT"]
    assert card.locator("h3").inner_text() == "自动进食"
    assert card.locator("h3 svg").count() == 1
    assert card.locator(".pickup-task-body").is_hidden()
    assert card.locator(".pickup-task-body").evaluate("node => node.inert")
    header = card.locator(".pickup-task-header").bounding_box()
    switch = card.locator(".pickup-task-header").get_by_role("switch").bounding_box()
    assert header is not None and header["height"] >= 70
    assert switch is not None and (switch["width"], switch["height"]) == (56, 32)

    toggle = card.locator(".pickup-task-header .pickup-task-expand")
    toggle.focus()
    toggle.press("Enter")
    settle(page)
    assert page.locator("#auto-eat-threshold").is_enabled()
    assert page.locator("#auto-eat-interval").input_value() == "1"
    assert not card.locator(".pickup-task-header").get_by_role("switch").is_checked()
    assert page.evaluate("backend.requests.filter(item => item.method !== 'GET')") == []

    card.locator(".pickup-task-header").get_by_role("switch").check()
    page.wait_for_function("backend.tasks[0].settings.enabled")
    assert toggle.get_attribute("aria-expanded") == "true"
    toggle.press("Space")
    settle(page)
    assert card.locator(".pickup-task-header").get_by_role("switch").is_checked()
    assert card.locator(".pickup-task-body").is_hidden()
    card.locator(".pickup-task-header").get_by_role("switch").uncheck()
    page.wait_for_function("!backend.tasks[0].settings.enabled")
    assert toggle.get_attribute("aria-expanded") == "false"
    assert page.evaluate("backend.requests.filter(item => item.method === 'POST')") == [
        {"path": "/v1/auto-eat-tasks/eat%2F1/start", "method": "POST", "body": {"revision": "1"}},
        {"path": "/v1/auto-eat-tasks/eat%2F1/stop", "method": "POST", "body": {"revision": "2"}},
    ]


def test_paused_task_remains_editable_and_autosaves_without_starting(eat_page: Any) -> None:
    page = eat_page
    open_settings(page)
    page.locator("#auto-eat-threshold").fill("12")
    page.locator("#auto-eat-interval").fill("3")
    select_step(page, "food")
    page.locator("#auto-eat-food-trigger").click()
    page.locator("#auto-eat-food-search").fill("minecraft:baked_potato")
    page.locator("#auto-eat-food-search").press("Enter")
    page.wait_for_function("backend.tasks[0].settings.foodItemId === 'minecraft:baked_potato'")
    assert page.locator("#auto-eat-food-label").inner_text() == "烤马铃薯"
    select_step(page, "trigger")
    assert page.locator("#auto-eat-threshold").input_value() == "12"
    assert page.locator("#auto-eat-interval").input_value() == "3"
    assert page.locator("#auto-eat-threshold").is_enabled()
    assert not page.locator("#auto-eat-list .pickup-task-header").get_by_role("switch").is_checked()
    writes = page.evaluate("backend.requests.filter(item => item.method !== 'GET')")
    assert writes and all(item["method"] == "PUT" for item in writes)
    assert all("enabled" not in item["body"] for item in writes)
    assert writes[-1]["body"]["coordinateId"] is None


def test_chinese_food_and_zone_persist_without_mixing_sources(eat_page: Any) -> None:
    page = eat_page
    open_settings(page)
    select_step(page, "food")
    page.locator("#auto-eat-food-trigger").click()
    assert page.locator("#auto-eat-food-drawer").is_visible()
    assert page.locator('#auto-eat-food-list [role="option"]').count() == 5
    search = page.locator("#auto-eat-food-search")
    search.fill("馅饼")
    assert page.locator('#auto-eat-food-list [role="option"]').count() == 2
    search.press("Enter")
    page.wait_for_function("document.querySelector('#auto-eat-message').textContent.includes('从列表选择')")
    assert page.evaluate("backend.tasks[0].settings.foodItemId") == "minecraft:bread"
    search.fill("萝卜")
    match = page.locator('#auto-eat-food-list [role="option"]')
    assert match.count() == 1
    assert match.get_attribute("data-food-id") == "minecraft:golden_carrot"
    match.click()
    page.wait_for_function("backend.tasks[0].settings.foodItemId === 'minecraft:golden_carrot'")
    assert page.locator("#auto-eat-food-drawer").is_hidden()
    assert page.locator("#auto-eat-food-label").inner_text() == "金胡萝卜"
    assert "金胡萝卜" in page.locator("#auto-eat-food-note").inner_text()
    assert page.locator('#auto-eat-flow-canvas [data-flow-step="food"] .classify-node-val').inner_text() == "金胡萝卜 · 吃饱停"
    page.locator("#auto-eat-stop-when-full + .task-select-trigger").click()
    page.locator(".task-select-menu:not([hidden]) [role=option]").last.click()
    page.wait_for_function("backend.tasks[0].settings.stopWhenFull === false")
    assert page.locator('#auto-eat-flow-canvas [data-flow-step="food"] .classify-node-val').inner_text() == "金胡萝卜 · 吃一口停"
    page.locator("#auto-eat-stop-when-full + .task-select-trigger").click()
    page.locator(".task-select-menu:not([hidden]) [role=option]").first.click()
    page.wait_for_function("backend.tasks[0].settings.stopWhenFull === true")
    select_step(page, "refill")
    page.locator("#auto-eat-refill").check()
    settle(page)
    page.locator("#auto-eat-source + button").click()
    page.locator(".task-select-menu:not([hidden])").get_by_text("分类区", exact=True).click()
    assert page.locator("#auto-eat-coordinate-field").is_hidden()
    page.locator("#auto-eat-zone + button").click()
    page.locator(".coord-inline-drawer:not([hidden])").get_by_text("农场").click()
    page.wait_for_function("backend.tasks[0].settings.categoryZoneId === 'zone1'")
    assert page.evaluate("backend.tasks[0].settings.coordinateId") is None
    page.locator("#auto-eat-refill").uncheck()
    page.wait_for_function("!backend.tasks[0].settings.autoRefill")
    page.locator("#refresh-move-tasks").click()
    select_step(page, "refill")
    page.locator("#auto-eat-refill").check()
    settle(page)
    assert page.locator("#auto-eat-zone").input_value() == "zone1"
    page.locator("#auto-eat-source + button").click()
    page.locator(".task-select-menu:not([hidden])").get_by_text("指定箱子").click()
    page.locator("#auto-eat-coordinate + button").click()
    page.locator(".coord-inline-drawer:not([hidden])").get_by_text("主仓食物箱").click()
    page.wait_for_function("backend.tasks[0].settings.coordinateId === 'food'")
    assert page.evaluate("backend.tasks[0].settings.categoryZoneId") is None


def test_refill_submenu_preserves_saved_options_when_disabled(eat_page: Any) -> None:
    page = eat_page
    open_settings(page)
    select_step(page, "refill")
    refill = page.locator("#auto-eat-refill")
    assert page.locator('#auto-eat-flow-canvas [data-flow-step="refill"]').get_attribute("data-state") == "skip"
    refill.check()
    settle(page)
    assert page.locator("#auto-eat-chest-settings").is_visible()
    assert page.locator("#auto-eat-coordinate").evaluate("node => node.required && !node.disabled")
    assert page.locator("#auto-eat-refill-count").input_value() == "64"
    assert page.locator("#auto-eat-prefer-inventory").count() == 0
    assert page.locator("#auto-eat-storage-experiments").count() == 0
    coordinate = page.locator("#auto-eat-coordinate + .task-select-trigger")
    coordinate.press("ArrowDown")
    drawer = page.locator(".coord-inline-drawer:not([hidden])")
    assert drawer.get_by_role("option").count() == 2
    assert "请选择" not in drawer.inner_text()
    drawer.get_by_role("option").first.press("Enter")
    assert coordinate.evaluate("node => node === document.activeElement")
    page.locator("#auto-eat-refill-count").fill("17")
    page.wait_for_function("backend.tasks[0].settings.refillCount === 17")
    assert page.locator('#auto-eat-flow-canvas [data-flow-step="refill"]').get_attribute("data-state") == "active"
    writes = page.evaluate("backend.requests.filter(item => item.method === 'PUT')")
    assert writes and all("preferInventory" not in item["body"] and "storageExperiments" not in item["body"] for item in writes)
    page.locator("#auto-eat-flow-stage [data-flow-reset]").click()
    settle(page)
    page.wait_for_function("!backend.tasks[0].settings.autoRefill")
    assert page.locator("#auto-eat-chest-settings").is_hidden()
    assert page.locator('#auto-eat-flow-canvas [data-flow-step="refill"]').get_attribute("data-state") == "skip"
    assert page.locator("#auto-eat-coordinate").evaluate(
        "node => node.disabled && !node.required && node.value === 'food'"
    )
    assert page.evaluate("backend.tasks[0].settings.coordinateId") == "food"
    page.locator("#refresh-move-tasks").click()
    select_step(page, "refill")
    refill.check()
    settle(page)
    assert page.locator("#auto-eat-coordinate").input_value() == "food"
    assert page.locator("#auto-eat-refill-count").input_value() == "17"
    page.wait_for_function("backend.tasks[0].settings.autoRefill")
    assert page.locator("#cancel-auto-eat").count() == 0


def test_special_meal_uses_keyboard_menu_and_updates_the_saved_task(eat_page: Any) -> None:
    page = eat_page
    open_settings(page)
    select_step(page, "schedule")
    trigger = page.locator("#auto-eat-special + .task-select-trigger")
    trigger.press("ArrowDown")
    menu = page.locator(".task-select-menu:not([hidden])")
    assert menu.get_by_role("option").count() == 2
    assert menu.get_by_role("option").last.get_attribute("aria-selected") == "true"
    assert menu.locator("small").count() == 2
    menu.get_by_role("option").last.press("Home")
    menu.get_by_role("option").first.press("Enter")
    assert trigger.evaluate("node => node === document.activeElement")
    page.wait_for_function("backend.tasks[0].settings.special === false")
    assert page.locator('#auto-eat-flow-canvas [data-flow-step="schedule"] .classify-node-val').inner_text() == "普通排队 · 不让位"
    assert not page.locator("#auto-eat-list .pickup-task-header").get_by_role("switch").is_checked()


def test_rapid_disclosure_changes_keep_final_state_and_keyboard_focus(eat_page: Any) -> None:
    page = eat_page
    open_settings(page)
    page.evaluate("""() => {
        const button = document.querySelector('#auto-eat-list .pickup-task-header > button');
        for (let index = 0; index < 4; index++) button.click();
    }""")
    settle(page)
    body = page.locator("#auto-eat-list .pickup-task-body")
    assert body.is_visible() and not body.evaluate("node => node.inert")
    select_step(page, "schedule")
    trigger = page.locator("#auto-eat-special + .task-select-trigger")
    trigger.press("ArrowDown")
    page.locator(".task-select-menu:not([hidden]) [role=option]").first.press("Escape")
    assert trigger.evaluate("node => node === document.activeElement")
    assert page.locator(".task-select-menu:not([hidden])").count() == 0
    page.locator("#auto-eat-list .pickup-task-header > button").click()
    settle(page)
    assert body.is_hidden() and body.evaluate("node => node.inert")
    assert page.evaluate("backend.requests.filter(item => item.method !== 'GET')") == []


def test_failed_listening_switch_preserves_settings_and_expansion(eat_page: Any) -> None:
    page = eat_page
    open_settings(page)
    page.evaluate("backend.failSwitch = true")
    page.locator("#auto-eat-list .pickup-task-header").get_by_role("switch").click()
    page.wait_for_function("backend.errors.length === 1")
    assert not page.locator("#auto-eat-list .pickup-task-header").get_by_role("switch").is_checked()
    arrow = page.locator("#auto-eat-list .pickup-task-header > button")
    assert arrow.get_attribute("aria-expanded") == "true"
    assert page.locator("#auto-eat-threshold").is_enabled()
    select_step(page, "food")
    assert page.locator("#auto-eat-food").input_value() == "minecraft:bread"


def test_dropdown_opens_upwards_when_space_below_is_limited(eat_page: Any) -> None:
    page = eat_page
    page.set_viewport_size({"width": 700, "height": 360})
    page.emulate_media(reduced_motion="reduce")
    open_settings(page)
    select_step(page, "schedule")
    trigger = page.locator("#auto-eat-special + .task-select-trigger")
    trigger.evaluate("node => node.scrollIntoView({block: 'end'})")
    trigger.click()
    menu = page.locator(".task-select-menu:not([hidden])")
    assert menu.get_attribute("data-placement") == "above"
    bounds = menu.bounding_box()
    trigger_bounds = trigger.bounding_box()
    assert bounds is not None and trigger_bounds is not None
    assert bounds["y"] >= 0
    assert bounds["y"] + bounds["height"] <= trigger_bounds["y"]


def test_new_draft_keeps_template_and_becomes_a_paused_saved_task(eat_page: Any) -> None:
    page = eat_page
    page.locator("#new-auto-eat").click()
    assert page.locator("#auto-eat-draft").is_visible()
    assert page.locator("#auto-eat-draft .pickup-task-header h3").count() == 1
    assert page.locator("#auto-eat-interval").input_value() == "60"
    page.wait_for_function("backend.tasks.length === 2")
    assert page.locator("#auto-eat-draft").is_hidden()
    card = page.locator('#auto-eat-list article[data-task-id="eat/new"]')
    assert card.locator("h3").inner_text() == "自动进食 2"
    assert not card.locator(".pickup-task-header").get_by_role("switch").is_checked()
    assert card.locator("#auto-eat-form").is_visible()
    assert card.locator("#auto-eat-interval").input_value() == "60"
    assert page.evaluate("backend.tasks[1].settings.intervalSeconds") == 60
    writes = page.evaluate("backend.requests.filter(item => item.method === 'POST')")
    assert len(writes) == 1
    assert writes[0]["body"]["intervalSeconds"] == 60


@pytest.mark.parametrize("theme", ["green", "gray"])
@pytest.mark.parametrize("width", [360, 960])
def test_template_layout_and_dropdown_fit_both_themes(
    eat_page: Any, theme: str, width: int
) -> None:
    page = eat_page
    page.set_viewport_size({"width": width, "height": 900})
    page.evaluate("theme => document.documentElement.dataset.theme = theme", theme)
    page.emulate_media(reduced_motion="reduce")
    open_settings(page)
    assert page.locator("#auto-eat-flow-canvas .classify-node-name").all_inner_texts() == [
        "触发条件", "选择食物", "自动补给", "排队调度"
    ]
    hide_btn = page.locator("#auto-eat-flow-hide-skipped")
    hide_btn.click()
    assert page.locator("#auto-eat-flow-canvas .classify-flow-node").count() == 3
    hide_btn.click()
    assert page.locator("#auto-eat-flow-canvas .classify-flow-node").count() == 4
    controls = page.locator(
        '#auto-eat-form input:not([type=checkbox]):visible, '
        '#auto-eat-form .task-select-trigger:visible'
    )
    for control in controls.all():
        bounds = control.bounding_box()
        assert bounds is not None and bounds["height"] == 42
        assert bounds["x"] >= 0 and bounds["x"] + bounds["width"] <= width
    if width > 600:
        right_edges = [control.bounding_box()["x"] + control.bounding_box()["width"]
                       for control in controls.all()]
        assert max(right_edges) - min(right_edges) < 1
    assert page.evaluate("document.documentElement.scrollWidth <= innerWidth")
    select_step(page, "schedule")
    trigger = page.locator("#auto-eat-special + .task-select-trigger")
    trigger.click()
    menu = page.locator(".task-select-menu:not([hidden])")
    bounds = menu.bounding_box()
    assert bounds is not None and bounds["x"] >= 0
    assert bounds["x"] + bounds["width"] <= width
    assert menu.get_by_role("option", selected=True).count() == 1
    assert menu.evaluate("node => getComputedStyle(node).gap") == "6px"



def test_merged_world_use_guard_has_no_editor_or_payload_switch(eat_page: Any) -> None:
    page = eat_page
    open_settings(page)
    assert page.locator("#auto-eat-experiments").count() == 0
    assert page.locator("#auto-eat-world-use-guard").count() == 0
    assert page.locator("#auto-eat-experiment-active").count() == 0
    page.locator("#auto-eat-threshold").fill("15")
    page.wait_for_function("backend.tasks[0].settings.foodLevelThreshold === 15")
    writes = page.evaluate("backend.requests.filter(item => item.method === 'PUT')")
    assert writes and all("worldUseGuardEnabled" not in item["body"] for item in writes)
    assert page.evaluate("backend.tasks[0].settings.foodItemId") == "minecraft:bread"


def test_card_displays_recent_run_results_and_interrupting_state(eat_page: Any) -> None:
    page = eat_page
    result = page.locator("#auto-eat-list article .move-task-result")
    assert result.is_hidden()

    for runs, expected in [
        ([
            {"taskId": "eat/1", "state": "SUCCEEDED", "message": "已进食", "updatedAt": "2026-12-08T01:00:00Z"},
            {"taskId": "eat/1", "state": "QUEUED", "message": "", "updatedAt": "2026-12-08T02:00:00Z"},
        ], "已进食"),
        ([
            {"taskId": "eat/1", "state": "SUCCEEDED", "message": "已补给并进食（食物箱已空）", "updatedAt": "2026-12-08T02:01:00Z"},
        ], "已补给并进食（食物箱已空）"),
        ([
            {"taskId": "eat/1", "state": "INTERRUPTING", "message": "等待单箱回执", "updatedAt": "2026-12-08T02:02:00Z"},
        ], "正在停止"),
        ([
            {"taskId": "eat/1", "state": "CANCELLED", "message": "已取消", "updatedAt": "2026-12-08T02:03:00Z"},
        ], "已取消"),
        ([
            {"taskId": "eat/1", "state": "FAILED", "message": "背包中没有目标食物", "updatedAt": "2026-12-08T02:04:00Z"},
        ], "进食失败：背包中没有目标食物"),
    ]:
        page.evaluate(
            "runs => document.dispatchEvent(new CustomEvent('stowling:task-runs-updated', {detail: {runs}}))",
            runs,
        )
        assert result.is_visible()
        assert result.inner_text() == expected


def test_region_and_warehouse_food_sources_persist_via_source_ref(eat_page: Any) -> None:
    page = eat_page
    open_settings(page)
    select_step(page, "refill")
    page.locator("#auto-eat-refill").check()
    settle(page)
    page.locator("#auto-eat-source + button").click()
    page.locator(".task-select-menu:not([hidden])").get_by_text("区域 / 仓库 / 文件夹", exact=True).click()
    assert page.locator("#auto-eat-range-field").is_visible()
    assert page.locator("#auto-eat-coordinate-field").is_hidden()
    assert page.locator("#auto-eat-zone-field").is_hidden()
    page.locator("#auto-eat-range + button").click()
    page.locator(".coord-inline-drawer:not([hidden])").get_by_text("口粮储存区").click()
    page.wait_for_function("backend.tasks[0].settings.sourceRef === 'region:food_reg'")
    assert page.evaluate("backend.tasks[0].settings.coordinateId") is None
    assert page.evaluate("backend.tasks[0].settings.categoryZoneId") is None
    page.locator("#refresh-move-tasks").click()
    select_step(page, "refill")
    assert page.locator("#auto-eat-source").input_value() == "range"
    assert page.locator("#auto-eat-range").input_value() == "region:food_reg"
    page.locator("#auto-eat-range + button").click()
    page.locator(".coord-inline-drawer:not([hidden])").get_by_text("大粮仓").click()
    page.wait_for_function("backend.tasks[0].settings.sourceRef === 'warehouse:wh1'")
