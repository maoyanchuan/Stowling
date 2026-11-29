import re
from collections.abc import Iterator
from io import BytesIO
from pathlib import Path
from typing import Any

import pytest


WEB = Path(__file__).resolve().parents[1] / "src/main/resources/stowling-web"


@pytest.mark.parametrize("theme,width", [("green", 1000), ("gray", 1000), ("green", 390)])
@pytest.mark.parametrize("legacy", [True, False, None, "missing"])
def test_standing_range_baseline_has_no_switch_badge_or_empty_experiment_menu(
    classification_page: Any, theme: str, width: int, legacy: bool | None | str,
) -> None:
    page = classification_page
    page.set_viewport_size({"width": width, "height": 1000})
    page.evaluate("theme => document.documentElement.dataset.theme = theme", theme)
    page.evaluate("""legacy => {
        if (legacy !== 'missing') backend.item.standingRangeEnabled = legacy;
    }""", legacy)
    page.locator("#refresh-move-tasks").click()
    page.wait_for_function("!document.querySelector('#refresh-move-tasks').disabled")
    open_settings(page)
    for shown in [True, False]:
        page.evaluate("""shown => {
            window.StowlingTaskDebugMode = {enabled: () => shown};
            document.dispatchEvent(new CustomEvent('stowling:task-debug-mode-changed'));
        }""", shown)
        assert page.locator("#auto-experiments-settings").is_visible() is shown
        assert page.locator("#auto-experiments-settings").evaluate("el => el.inert") is (not shown)
        assert page.locator("#auto-standing-range").count() == 0
        assert page.locator("#auto-standing-range-active").count() == 0
        assert "classification-standing-range" not in page.locator("#auto-task-list").inner_text()
    assert not page.locator("#auto-task-list .pickup-task-header").get_by_role(
        "switch"
    ).is_checked()
    assert page.evaluate("document.documentElement.scrollWidth <= window.innerWidth")


def test_merged_standing_has_no_experimental_controls_or_badges(classification_page: Any) -> None:
    page = classification_page
    open_settings(page)
    for shown in [True, False]:
        page.evaluate("""shown => {
            window.StowlingTaskDebugMode = {enabled: () => shown};
            document.dispatchEvent(new CustomEvent('stowling:task-debug-mode-changed'));
        }""", shown)
        assert page.locator("#auto-experiments-settings").is_visible() is shown
        assert page.locator("#auto-standing-subregions").count() == 0
        assert page.locator("#auto-standing-active").count() == 0


@pytest.mark.parametrize("theme,width", [("green", 1000), ("gray", 1000), ("green", 390)])
@pytest.mark.parametrize("legacy", [False, True, None])
def test_continuous_access_baseline_has_no_switch_badge_or_empty_menu(
    classification_page: Any, theme: str, width: int, legacy: bool | None,
) -> None:
    page = classification_page
    page.set_viewport_size({"width": width, "height": 1000})
    page.evaluate("theme => document.documentElement.dataset.theme = theme", theme)
    page.evaluate("legacy => backend.item.continuousContainerAccessEnabled = legacy", legacy)
    page.locator("#refresh-move-tasks").click()
    page.wait_for_function("!document.querySelector('#refresh-move-tasks').disabled")
    open_settings(page)
    for shown in [True, False]:
        page.evaluate("""shown => {
            window.StowlingTaskDebugMode = {enabled: () => shown};
            document.dispatchEvent(new CustomEvent('stowling:task-debug-mode-changed'));
        }""", shown)
        assert page.locator("#auto-experiments-settings").is_visible() is shown
        assert page.locator("#auto-experiments-settings").evaluate("el => el.inert") is (not shown)
        assert page.locator("#auto-continuous-container-access").count() == 0
        assert "classification-continuous-container-access" not in page.locator(
            "#auto-task-list"
        ).inner_text()
    row = page.locator(".move-field:has(#auto-cache-location)")
    row.locator(".task-select-trigger").click()
    page.get_by_role("option", name="区域 · 备用缓存", exact=True).click()
    page.wait_for_function("backend.item.cacheLocationRef === 'region:reserve'")
    assert page.evaluate("""backend.requests.filter(r => r.method === 'PUT').every(
        r => !Object.hasOwn(r.body, 'continuousContainerAccessEnabled'))""")
    assert not page.locator("#auto-task-list .pickup-task-header").get_by_role(
        "switch"
    ).is_checked()
    assert page.evaluate("document.documentElement.scrollWidth <= window.innerWidth")


@pytest.mark.parametrize("theme,width", [("green", 1000), ("gray", 1000), ("green", 390)])
def test_tight_container_approach_saves_and_stays_visible_when_debug_is_hidden(
    classification_page: Any, theme: str, width: int,
) -> None:
    page = classification_page
    page.set_viewport_size({"width": width, "height": 1000})
    page.evaluate("theme => document.documentElement.dataset.theme = theme", theme)
    open_settings(page)
    toggle = page.locator("#auto-tight-container-approach")
    assert toggle.is_hidden()
    page.evaluate("""() => {
        window.StowlingTaskDebugMode = {enabled: () => true};
        document.dispatchEvent(new CustomEvent('stowling:task-debug-mode-changed'));
    }""")
    assert page.locator("#auto-experiments-toggle").get_attribute("aria-expanded") == "false"
    page.locator("#auto-experiments-toggle").click()
    settle(page)
    assert not toggle.is_checked()
    bounds = toggle.bounding_box()
    assert bounds is not None and (bounds["width"], bounds["height"]) == (56, 32)
    toggle.press("Space")
    page.wait_for_function("backend.item.tightContainerApproachEnabled === true")
    assert not page.locator("#auto-task-list .pickup-task-header").get_by_role(
        "switch"
    ).is_checked()
    page.evaluate("""() => {
        window.StowlingTaskDebugMode = {enabled: () => false};
        document.dispatchEvent(new CustomEvent('stowling:task-debug-mode-changed'));
    }""")
    assert toggle.is_hidden()
    assert page.locator("#auto-experiments-settings").evaluate("el => el.inert")
    page.locator("#auto-task-list .pickup-task-expand").click()
    settle(page)
    marker = page.get_by_text(
        "生效：容器寻路内收防提前停步（classification-container-approach-tight-goal）", exact=True
    )
    assert marker.is_visible()
    assert marker.get_attribute("role") == "status"
    title_left = page.locator("#auto-task-list .pickup-task-title").first.bounding_box()["x"]
    assert abs(marker.bounding_box()["x"] - title_left) <= 1
    assert page.evaluate("backend.item.tightContainerApproachEnabled") is True
    assert not page.evaluate("backend.requests.some(r => r.path.includes('/run'))")
    page.locator("#refresh-move-tasks").click()
    page.wait_for_function("!document.querySelector('#refresh-move-tasks').disabled")
    open_settings(page)
    page.evaluate("""() => {
        window.StowlingTaskDebugMode = {enabled: () => true};
        document.dispatchEvent(new CustomEvent('stowling:task-debug-mode-changed'));
    }""")
    if page.locator("#auto-experiments-toggle").get_attribute("aria-expanded") == "false":
        page.locator("#auto-experiments-toggle").click()
    settle(page)
    assert toggle.is_checked()
    assert page.evaluate("document.documentElement.scrollWidth <= window.innerWidth")


@pytest.fixture
def classification_page() -> Iterator[Any]:
    playwright = pytest.importorskip("playwright.sync_api")
    with playwright.sync_playwright() as runtime:
        try:
            browser = runtime.chromium.launch()
        except playwright.Error as error:
            pytest.skip(f"Playwright Chromium is required: {error}")
        page = browser.new_page(viewport={"width": 1000, "height": 1000})
        html = (WEB / "tasks.html").read_text(encoding="utf-8")
        html = re.sub(r"<script\b[^>]*>[\s\S]*?</script>", "", html)
        page.set_content(re.sub(r"<link\b[^>]*>", "", html))
        page.evaluate("""() => {
            const ids = ['auto-task-list', 'auto-task-draft', 'auto-resources-message',
                'new-auto-task', 'new-classification-task', 'refresh-move-tasks'];
            document.body.replaceChildren(...ids.map(id => document.getElementById(id)));
            document.body.style.padding = '16px';
        }""")
        for name in ("styles.css", "workbench.css", "pickup-task-settings.css"):
            page.add_style_tag(content=(WEB / name).read_text(encoding="utf-8"))
        page.add_script_tag(content=r"""
            window.backend = {revision: '1', requests: [], errors: [], handlers: [],
                failSwitch: false, item: {
                    id: 'classification/1', kind: 'CLASSIFICATION', name: '分类 · 主仓库',
                    enabled: false, collectionEnabled: false, classificationEnabled: true,
                    cacheLocationRef: 'region:cache', collectionPriority: 'NORMAL',
                    classificationAreas: [{categoryZoneRef: 'category-zone:zone',
                        storagePolicy: {mode: 'BOX_ONLY', loosePercent: 25}}],
                    overflowEnabled: false, overflowDestinationRef: 'warehouse:warehouse'
                }};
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
                    if (path === '/v1/coordinate-resources') {
                        return structuredClone(window.coordinateResources);
                    }
                    if (path === '/v1/tasks') return {tasks: []};
                    if (method === 'GET') {
                        const items = backend.item ? [backend.item] : [];
                        return structuredClone({revision: backend.revision, items});
                    }
                    if (method === 'DELETE') {
                        const item = backend.item;
                        backend.item = null;
                        backend.revision = String(Number(backend.revision) + 1);
                        return {revision: backend.revision, item};
                    }
                    if (backend.failSwitch && method === 'POST') throw new Error('switch failed');
                    if (method === 'PUT') {
                        Object.assign(backend.item, body);
                        backend.revision = String(Number(backend.revision) + 1);
                    }
                    return structuredClone({revision: backend.revision, item: backend.item});
                }
            };
            window.coordinateResources = {coordinates: [{id: 'box', name: '供应箱'}],
                regions: [{id: 'cache', name: '主仓缓存'}, {id: 'reserve', name: '备用缓存'}],
                categoryZones: [{id: 'zone', name: '主仓分类区', bindings: [
                    {storagePolicy: {mode: 'NORMAL'}},
                    {storagePolicy: {mode: 'MIXED', looseSlots: 19}}]}],
                catalog: {warehouses: [{id: 'warehouse', name: '溢出仓库'}]}};
        """)
        for name in (
            "settings-ui.js", "task-select-ui.js", "resource-picker.js", "v2-task-model.js",
            "auto-classify-task-model.js",
            "task-cleanup-settings.js", "empty-box-settings.js", "task-autosave.js",
            "classification-remainder-settings.js",
            "auto-classify-ui.js",
        ):
            page.add_script_tag(content=(WEB / name).read_text(encoding="utf-8"))
        page.evaluate("async () => {for (const handler of backend.handlers) await handler();}")
        yield page
        browser.close()


def settle(page: Any) -> None:
    page.wait_for_function("document.getAnimations().length === 0")


def open_settings(page: Any) -> None:
    page.locator("#auto-task-list .pickup-task-expand").click()
    settle(page)


@pytest.mark.parametrize("action", ["delete", "refresh"])
def test_removing_open_classification_updates_cards_and_controls(
    classification_page: Any, action: str,
) -> None:
    page = classification_page
    errors: list[Exception] = []
    page.on("pageerror", lambda error: errors.append(error))
    open_settings(page)
    if action == "delete":
        page.once("dialog", lambda dialog: dialog.accept())
        page.locator("#delete-auto-task").click()
        assert page.evaluate("backend.requests.filter(r => r.method === 'DELETE')") == [
            {"path": "/v1/auto-classify-tasks/classification%2F1", "method": "DELETE",
             "body": {"revision": "1"}},
        ]
    else:
        page.evaluate("backend.item = null")
        page.locator("#refresh-move-tasks").click()
    assert page.evaluate("backend.errors") == []
    assert not errors
    assert page.locator("#auto-task-list article").count() == 0
    assert page.locator("#auto-task-draft").is_hidden()
    page.locator("#new-classification-task").click()
    assert page.locator("#auto-task-form").is_visible()


def set_robot_warehouse(page: Any, enabled: bool) -> None:
    if page.locator("#robot-warehouse-enabled").is_checked() != enabled:
        page.locator('label[for="robot-warehouse-enabled"]').click()


@pytest.mark.parametrize("theme,width", [("green", 1000), ("gray", 1000), ("green", 390)])
def test_total_overflow_packing_is_regular_and_keeps_saved_values(
    classification_page: Any, theme: str, width: int,
) -> None:
    page = classification_page
    page.set_viewport_size({"width": width, "height": 1000})
    page.evaluate("theme => document.documentElement.dataset.theme = theme", theme)
    open_settings(page)
    menu = page.locator("#auto-experiments-settings")
    toggle = page.locator("#auto-overflow-packing-enabled")
    assert menu.is_hidden()
    assert not toggle.is_checked()
    assert page.locator("#auto-overflow-storage-settings").locator(toggle).count() == 1
    assert page.locator(".auto-experiment-status").count() == 0
    page.evaluate("""() => {
        window.StowlingTaskDebugMode = {enabled: () => true};
        document.dispatchEvent(new Event('stowling:task-debug-mode-changed'));
    }""")
    assert menu.is_visible() and not menu.evaluate("node => node.inert")
    page.locator("#auto-overflow-toggle").press("Space")
    settle(page)
    assert toggle.is_hidden() and toggle.is_disabled()
    total_enabled = page.locator("#auto-overflow-storage-enabled")
    total_enabled.check()
    settle(page)
    row = page.locator(".move-field:has(#auto-overflow-storage-location)")
    row.locator(".task-select-trigger").click()
    page.get_by_role("option", name="备用缓存").click()
    page.wait_for_function("backend.item.remainderPolicy?.overflowEnabled === true")
    toggle.press("Space")
    page.wait_for_function("backend.item.remainderPolicy.overflowPackingEnabled === true")
    bounds = page.locator("#auto-overflow-packing-row").bounding_box()
    control = toggle.bounding_box()
    assert bounds is not None and control is not None
    assert abs(bounds["x"] + bounds["width"] - control["x"] - control["width"]) < 1
    assert abs(bounds["y"] + bounds["height"] / 2 - control["y"] - control["height"] / 2) < 1
    title = page.locator("#auto-overflow-packing-row .settings-copy > span:first-child")
    assert title.evaluate("node => getComputedStyle(node).fontSize") == "16px"
    assert title.evaluate("node => getComputedStyle(node).fontWeight") == "400"
    assert "先续装已有未满盒" in page.locator("#auto-overflow-storage-settings").inner_text()
    page.locator("#auto-overflow-storage-toggle").press("Space")
    settle(page)
    assert toggle.is_checked() and toggle.is_hidden()
    assert total_enabled.is_checked()
    page.evaluate("""() => {
        window.StowlingTaskDebugMode = {enabled: () => false};
        document.dispatchEvent(new Event('stowling:task-debug-mode-changed'));
    }""")
    page.locator("#auto-overflow-storage-toggle").press("Space")
    settle(page)
    assert toggle.is_visible() and toggle.is_checked()
    total_enabled.uncheck()
    page.wait_for_function("backend.item.remainderPolicy.overflowEnabled === false")
    settle(page)
    assert toggle.is_checked() and toggle.is_hidden() and toggle.is_disabled()
    assert page.evaluate("backend.item.remainderPolicy.overflowPackingEnabled") is True
    page.locator("#auto-task-list .pickup-task-expand").click()
    settle(page)
    page.locator("#refresh-move-tasks").click()
    page.wait_for_function("!document.querySelector('#refresh-move-tasks').disabled")
    open_settings(page)
    total_enabled.check()
    page.wait_for_function("backend.item.remainderPolicy.overflowEnabled === true")
    settle(page)
    assert toggle.is_visible() and toggle.is_checked()
    toggle.press("Space")
    page.wait_for_function("backend.item.remainderPolicy.overflowPackingEnabled === false")
    assert page.evaluate("document.documentElement.scrollWidth <= window.innerWidth")
    assert page.evaluate("backend.requests.filter(item => item.method === 'POST')") == []


@pytest.mark.parametrize("theme,width", [("green", 1000), ("gray", 1000), ("green", 390)])
def test_overflow_arrows_match_template_and_align_with_independent_switches(
    classification_page: Any, theme: str, width: int, tmp_path: Path,
) -> None:
    page = classification_page
    page.set_viewport_size({"width": width, "height": 1000})
    page.evaluate("theme => document.documentElement.dataset.theme = theme", theme)
    open_settings(page)
    page.locator("#auto-overflow-toggle").click()
    settle(page)
    controls = [
        ("auto-unclassifiable-toggle", "auto-unclassifiable-enabled"),
        ("auto-overflow-storage-toggle", "auto-overflow-storage-enabled"),
        ("robot-warehouse-toggle", "robot-warehouse-enabled"),
    ]
    for button_id, switch_id in controls:
        switch = page.locator("#" + switch_id)
        if switch_id == "robot-warehouse-enabled":
            set_robot_warehouse(page, True)
        else:
            switch.check()
        settle(page)
        button = page.locator("#" + button_id)
        if button.get_attribute("aria-expanded") == "true":
            button.press("Space")
            settle(page)
        assert switch.is_checked()
    arrow_positions = []
    for button_id, switch_id in controls:
        button = page.locator("#" + button_id)
        arrow = button.locator(".classification-overflow-chevron")
        icon = arrow.locator("svg")
        assert icon.locator("path").get_attribute("d") == "m9 6 6 6-6 6"
        assert icon.evaluate("node => getComputedStyle(node).transform") == "none"
        assert arrow.evaluate("node => getComputedStyle(node).borderRightWidth") == "0px"
        bounds = arrow.bounding_box()
        switch = page.locator("#" + switch_id)
        visual_switch = (
            page.locator("#robot-warehouse-enabled + .auto-switch-track")
            if switch_id == "robot-warehouse-enabled" else switch
        )
        switch_bounds = visual_switch.bounding_box()
        assert bounds is not None and switch_bounds is not None
        assert abs(bounds["y"] + bounds["height"] / 2
                   - switch_bounds["y"] - switch_bounds["height"] / 2) < 1
        assert abs(switch_bounds["x"] - bounds["x"] - bounds["width"] - 16) < 1
        arrow_positions.append(bounds["x"] + bounds["width"] / 2)
        button.press("Space")
        settle(page)
        transform = icon.evaluate("node => getComputedStyle(node).transform")
        assert transform == "matrix(0, 1, -1, 0, 0, 0)"
        assert switch.is_checked()
        button.press("Space")
        settle(page)
        assert switch.is_checked()
    assert max(arrow_positions) - min(arrow_positions) < 1
    assert page.evaluate("document.documentElement.scrollWidth <= window.innerWidth")
    image = tmp_path / f"overflow-{theme}-{width}.png"
    page.locator("#auto-overflow-settings").screenshot(path=str(image))
    print(f"Overflow preview: {image}")


def test_classification_header_separates_real_execution_and_configuration(
    classification_page: Any,
) -> None:
    page = classification_page
    card = page.locator("#auto-task-list article")
    header = card.locator(".pickup-task-header")
    assert header.evaluate("node => [...node.children].map(child => child.tagName)") == [
        "H3", "BUTTON", "INPUT",
    ]
    assert header.locator("h3 svg").count() == 1
    assert card.locator(".pickup-task-body").is_hidden()
    toggle = header.get_by_role("switch")
    bounds = toggle.bounding_box()
    assert bounds is not None and (bounds["width"], bounds["height"]) == (56, 32)
    open_settings(page)
    toggle.check()
    assert toggle.is_checked()
    assert card.locator(".pickup-task-expand").get_attribute("aria-expanded") == "true"
    assert page.locator("#auto-cache-location").is_enabled()
    card.locator(".pickup-task-expand").press("Space")
    settle(page)
    assert card.locator(".pickup-task-body").is_hidden()
    assert toggle.is_checked()
    toggle.uncheck()
    assert not toggle.is_checked()
    assert card.locator(".pickup-task-body").is_hidden()
    assert page.evaluate("backend.requests.filter(item => item.method === 'POST')") == [
        {"path": "/v1/auto-classify-tasks/classification%2F1/start", "method": "POST",
         "body": {"revision": "1"}},
        {"path": "/v1/auto-classify-tasks/classification%2F1/stop", "method": "POST",
         "body": {"revision": "1"}},
    ]


@pytest.mark.parametrize("run_state", ["QUEUED", "RUNNING", "INTERRUPTING"])
def test_monitor_updates_switch_without_closing_settings(
    classification_page: Any, run_state: str,
) -> None:
    page = classification_page
    open_settings(page)
    page.evaluate("""state => document.dispatchEvent(new CustomEvent(
        'stowling:refresh-task-status', {detail: {pending: [
            {taskId: 'classification/1', state}
        ]}}))""", run_state)
    toggle = page.locator("#auto-task-list .pickup-task-header").get_by_role("switch")
    assert toggle.is_checked()
    page.evaluate("""() => document.dispatchEvent(new CustomEvent(
        'stowling:refresh-task-status', {detail: {pending: []}}))""")
    assert not toggle.is_checked()
    assert page.locator("#auto-cache-location").is_enabled()
    assert page.locator("#auto-cache-location").input_value() == "region:cache"
    assert page.locator("#auto-task-list .pickup-task-expand").get_attribute(
        "aria-expanded"
    ) == "true"


def test_failed_run_request_restores_switch_and_preserves_fields(classification_page: Any) -> None:
    page = classification_page
    open_settings(page)
    page.evaluate("backend.failSwitch = true")
    toggle = page.locator("#auto-task-list .pickup-task-header").get_by_role("switch")
    toggle.click()
    page.wait_for_function("backend.errors.length === 1")
    assert not toggle.is_checked()
    assert page.locator("#auto-cache-location").input_value() == "region:cache"
    assert page.locator("#auto-task-form").is_visible()


def test_paused_classification_autosaves_without_starting(classification_page: Any) -> None:
    page = classification_page
    open_settings(page)
    page.locator(".move-field:has(#auto-cache-location) .task-select-trigger").click()
    page.get_by_role("option", name="备用缓存").click()
    page.wait_for_function("backend.item.cacheLocationRef === 'region:reserve'")
    toggle = page.locator("#auto-task-list .pickup-task-header").get_by_role("switch")
    assert not toggle.is_checked()
    assert page.locator("#auto-cache-location").is_enabled()
    assert page.evaluate("backend.requests.filter(item => item.method === 'POST')") == []
    writes = page.evaluate("backend.requests.filter(item => item.method === 'PUT')")
    assert writes and all("enabled" not in item["body"] for item in writes)


def test_classification_uses_coordinate_storage_settings_without_a_task_editor(
    classification_page: Any,
) -> None:
    page = classification_page
    open_settings(page)
    area = page.locator("#auto-classification-areas .auto-classification-area")
    area.locator(":scope > summary").click()
    settle(page)
    assert area.get_by_text(
        "储存模式和识别方式使用坐标页面中所选分类区及绑定组的设置。"
    ).is_visible()
    assert area.locator("select").count() == 1
    assert area.locator("select").input_value() == "zone"
    assert area.locator(".storage-policy-editor").count() == 0
    assert area.locator("details").count() == 0
    assert page.evaluate("typeof window.StowlingStoragePolicyEditor") == "undefined"
    page.locator(".move-field:has(#auto-cache-location) .task-select-trigger").click()
    page.get_by_role("option", name="备用缓存").click()
    page.wait_for_function("backend.item.cacheLocationRef === 'region:reserve'")
    writes = page.evaluate("backend.requests.filter(item => item.method === 'PUT')")
    assert writes and all(item["body"]["classificationAreas"] == [
        {"categoryZoneRef": "category-zone:zone"},
    ] for item in writes)


def test_warehouse_switch_and_disclosure_keep_the_selected_resource(classification_page: Any) -> None:
    page = classification_page
    open_settings(page)
    page.locator("#auto-overflow-toggle").click()
    settle(page)
    set_robot_warehouse(page, True)
    assert page.locator("#robot-warehouse-body").is_hidden()
    page.locator("#robot-warehouse-toggle").click()
    settle(page)
    assert page.locator("#robot-warehouse-location").input_value() == "warehouse:warehouse"
    page.locator("#robot-warehouse-toggle").click()
    settle(page)
    assert page.locator("#robot-warehouse-enabled").is_checked()
    page.locator("#robot-warehouse-toggle").click()
    settle(page)
    assert page.locator("#robot-warehouse-location").input_value() == "warehouse:warehouse"


@pytest.mark.parametrize("available", [True, False])
@pytest.mark.parametrize("width", [1000, 390])
def test_remainder_pickers_have_no_create_link_and_warehouse_control_fits_its_row(
    classification_page: Any, available: bool, width: int,
) -> None:
    page = classification_page
    page.set_viewport_size({"width": width, "height": 1000})
    if not available:
        page.evaluate("""() => {
            coordinateResources.catalog.warehouses = [];
            coordinateResources.regions = [];
        }""")
        page.locator("#refresh-move-tasks").click()
        page.wait_for_function("""() => {
            const options = document.querySelector('#robot-warehouse-location').options;
            return !Array.from(options).some(option => option.value && !option.disabled);
        }""")
    open_settings(page)
    page.locator("#auto-overflow-toggle").click()
    settle(page)
    set_robot_warehouse(page, True)
    page.locator("#robot-warehouse-toggle").click()
    settle(page)
    host = page.locator("#auto-remainder-settings")
    assert host.get_by_role("link", name="去坐标页添加").count() == 0
    assert host.locator(".resource-picker-controls").count() == 0
    row = page.locator("#robot-warehouse-location-field")
    bounds = row.bounding_box()
    control = row.locator(".task-select-trigger").bounding_box()
    assert bounds is not None and control is not None
    assert control["y"] >= bounds["y"] + 8
    assert control["y"] + control["height"] <= bounds["y"] + bounds["height"] - 8
    assert control["x"] + control["width"] <= bounds["x"] + bounds["width"] + 1


def test_robot_warehouse_region_and_box_mode_survive_disabling_and_reload(
    classification_page: Any,
) -> None:
    page = classification_page
    open_settings(page)
    page.locator("#auto-overflow-toggle").click()
    settle(page)
    set_robot_warehouse(page, True)
    page.locator("#robot-warehouse-toggle").click()
    settle(page)
    row = page.locator("#robot-warehouse-location-field")
    row.locator(".task-select-trigger").click()
    page.get_by_role("option", name="容器区域 · 备用缓存").click()
    page.wait_for_function("backend.item.overflowDestinationRef === 'region:reserve'")
    mode = page.get_by_role("switch", name="允许杂盒储存")
    assert mode.is_checked()
    mode.uncheck()
    page.wait_for_function("backend.item.robotWarehouseMixedBoxes === false")
    set_robot_warehouse(page, False)
    page.wait_for_function("backend.item.overflowEnabled === false")
    assert page.evaluate("backend.item.overflowDestinationRef") == "region:reserve"
    page.locator("#refresh-move-tasks").click()
    page.wait_for_function("document.querySelector('#robot-warehouse-enabled').disabled === false")
    set_robot_warehouse(page, True)
    page.locator("#robot-warehouse-toggle").click()
    settle(page)
    assert not mode.is_checked()
    assert page.locator("#robot-warehouse-location").input_value() == "region:reserve"
    page.locator("#robot-warehouse-toggle").click()
    settle(page)
    assert not mode.is_checked()
    assert page.locator("#robot-warehouse-body").is_hidden()


@pytest.mark.parametrize("theme", ["green", "gray"])
@pytest.mark.parametrize("width", [1000, 390])
def test_closed_robot_submenu_keeps_one_rounded_hover_background(
    classification_page: Any, theme: str, width: int,
) -> None:
    pixels = pytest.importorskip("PIL.Image")
    page = classification_page
    page.set_viewport_size({"width": width, "height": 1000})
    page.evaluate("theme => document.documentElement.dataset.theme = theme", theme)
    open_settings(page)
    page.locator("#auto-overflow-toggle").click()
    settle(page)
    set_robot_warehouse(page, True)
    toggle = page.locator("#robot-warehouse-toggle")
    toggle.click()
    settle(page)
    toggle.click()
    settle(page)
    assert page.locator("#robot-warehouse-body").is_hidden()
    assert page.locator("#robot-warehouse-enabled").is_checked()
    row = page.locator("#robot-warehouse-settings > .auto-phase-header")
    row.scroll_into_view_if_needed()
    page.mouse.move(0, 0)
    page.wait_for_timeout(180)
    baseline = pixels.open(BytesIO(row.screenshot())).convert("RGB")
    toggle.hover()
    page.wait_for_function("""() => Number(getComputedStyle(document.querySelector(
        '#robot-warehouse-settings > .auto-phase-header'), '::before').opacity) > 0.99""")
    hovered = pixels.open(BytesIO(row.screenshot())).convert("RGB")
    # The row's highlight is inset vertically; a button background would fill these pixels.
    for y in (1, hovered.height - 2):
        assert hovered.getpixel((20, y)) == baseline.getpixel((20, y))
    assert hovered.getpixel((20, hovered.height // 2)) != baseline.getpixel(
        (20, baseline.height // 2)
    )
    assert toggle.evaluate("node => getComputedStyle(node).backgroundColor") == "rgba(0, 0, 0, 0)"
    assert row.evaluate("node => getComputedStyle(node, '::before').borderRadius") == "10px"


def test_remainder_destinations_save_and_keep_drafts_when_disabled(classification_page: Any) -> None:
    page = classification_page
    open_settings(page)
    page.locator("#auto-overflow-toggle").click()
    settle(page)
    enabled = page.locator("#auto-unclassifiable-enabled")
    enabled.check()
    settle(page)
    location = page.locator(".move-field:has(#auto-unclassifiable-location)")
    location.locator(".task-select-trigger").click()
    page.get_by_role("option", name="备用缓存").click()
    page.wait_for_function(
        "backend.item.remainderPolicy?.unclassifiableDestinationRef === 'region:reserve'"
    )
    enabled.uncheck()
    page.wait_for_function("backend.item.remainderPolicy.unclassifiableEnabled === false")
    assert page.evaluate("backend.item.remainderPolicy.unclassifiableDestinationRef") == (
        "region:reserve"
    )
    enabled.check()
    settle(page)
    assert page.locator("#auto-unclassifiable-location").input_value() == "region:reserve"
    page.locator("#auto-unclassifiable-toggle").click()
    settle(page)
    assert enabled.is_checked()
    assert page.locator("#auto-unclassifiable-location").is_hidden()
    assert page.evaluate("backend.requests.filter(item => item.method === 'POST')") == []


@pytest.mark.parametrize("theme,width", [("green", 1000), ("gray", 1000), ("green", 390)])
def test_overflow_groups_all_remainders_and_summarizes_the_saved_execution_order(
    classification_page: Any, theme: str, width: int,
) -> None:
    page = classification_page
    page.set_viewport_size({"width": width, "height": 1000})
    page.evaluate("theme => document.documentElement.dataset.theme = theme", theme)
    open_settings(page)
    section = page.locator("#auto-overflow-settings")
    summary = page.locator("#auto-overflow-toggle")
    assert page.locator("#auto-remainder-settings > #auto-unclassifiable-settings").count() == 0
    assert section.locator("#auto-unclassifiable-settings").count() == 1
    assert section.locator("#auto-overflow-storage-settings").count() == 1
    assert section.locator("#robot-warehouse-settings").count() == 1
    assert section.evaluate("""node => [...node.querySelectorAll(
        'section.settings-option, #robot-warehouse-settings')].map(item => item.id)""") == [
        "auto-unclassifiable-settings", "auto-overflow-storage-settings", "robot-warehouse-settings",
    ]
    enabled = page.locator("#auto-unclassifiable-enabled")
    assert enabled.is_hidden()
    summary.press("Space")
    settle(page)
    enabled.check()
    settle(page)
    row = page.locator(".move-field:has(#auto-unclassifiable-location)")
    row.locator(".task-select-trigger").click()
    page.get_by_role("option", name="备用缓存").click()
    page.wait_for_function("backend.item.remainderPolicy?.unclassifiableEnabled === true")
    assert "仅不可分类" in summary.inner_text()
    set_robot_warehouse(page, True)
    page.wait_for_function("backend.item.overflowEnabled === true")
    page.locator("#auto-overflow-storage-enabled").check()
    settle(page)
    total = page.locator(".move-field:has(#auto-overflow-storage-location)")
    total.locator(".task-select-trigger").click()
    page.get_by_role("option", name="备用缓存").click()
    page.wait_for_function("backend.item.remainderPolicy.overflowEnabled === true")
    assert "不可分类 → 机器人仓库 → 总溢出" in summary.inner_text()
    summary.press("Space")
    settle(page)
    assert enabled.is_hidden() and enabled.is_checked()
    assert page.locator("#robot-warehouse-enabled").is_checked()
    assert page.locator("#auto-overflow-storage-enabled").is_checked()
    assert page.locator("#auto-unclassifiable-location").input_value() == "region:reserve"
    assert "不可分类 → 机器人仓库 → 总溢出" in summary.inner_text()
    summary.press("Space")
    settle(page)
    assert enabled.is_visible()
    assert page.evaluate("document.documentElement.scrollWidth <= window.innerWidth")
    assert page.evaluate("backend.requests.filter(item => item.method === 'POST')") == []


@pytest.mark.parametrize("theme,width", [("green", 1000), ("gray", 1000), ("green", 390)])
def test_overflow_contains_robot_and_keeps_independent_switches_and_keyboard_selection(
    classification_page: Any, theme: str, width: int,
) -> None:
    page = classification_page
    page.set_viewport_size({"width": width, "height": 1000})
    page.evaluate("theme => document.documentElement.dataset.theme = theme", theme)
    open_settings(page)
    section = page.locator("#auto-overflow-settings")
    assert section.locator("#robot-warehouse-settings").count() == 1
    assert page.locator("#robot-warehouse-enabled").is_hidden()
    page.locator("#auto-overflow-toggle").click()
    settle(page)
    page.locator("#auto-overflow-storage-enabled").check()
    settle(page)
    trigger = page.locator(".move-field:has(#auto-overflow-storage-location) .task-select-trigger")
    trigger.press("ArrowDown")
    menu = page.locator(".task-select-menu:not([hidden])")
    menu.get_by_role("option", name="备用缓存").press("Enter")
    assert trigger.evaluate("node => node === document.activeElement")
    page.wait_for_function(
        "backend.item.remainderPolicy?.overflowDestinationRef === 'region:reserve'"
    )
    assert not page.locator("#robot-warehouse-enabled").is_checked()
    set_robot_warehouse(page, True)
    page.wait_for_function("backend.item.overflowEnabled === true")
    page.locator("#auto-overflow-toggle").click()
    settle(page)
    assert page.locator("#robot-warehouse-enabled").is_checked()
    assert page.locator("#auto-overflow-storage-enabled").is_checked()
    assert page.locator("#robot-warehouse-enabled").is_hidden()
    page.locator("#auto-overflow-toggle").click()
    settle(page)
    assert page.locator("#auto-overflow-storage-location").input_value() == "region:reserve"
    assert page.locator("#robot-warehouse-location").input_value() == "warehouse:warehouse"
    assert page.evaluate("document.documentElement.scrollWidth <= window.innerWidth")


@pytest.mark.parametrize("theme,width", [("green", 1000), ("gray", 1000), ("green", 390)])
def test_total_overflow_precedes_robot_in_ui_and_warehouse_first_is_the_baseline(
    classification_page: Any, theme: str, width: int,
) -> None:
    page = classification_page
    page.set_viewport_size({"width": width, "height": 1000})
    page.evaluate("theme => document.documentElement.dataset.theme = theme", theme)
    open_settings(page)
    summary = page.locator("#auto-overflow-toggle")
    assert summary.locator("strong").inner_text() == "溢出处理"
    assert "未启用" in summary.inner_text()
    assert page.locator("#auto-robot-warehouse-first-row").count() == 0
    summary.click()
    settle(page)
    total = page.locator("#auto-overflow-storage-settings")
    assert total.locator("strong").inner_text() == "总溢出"
    assert total.evaluate("""node => Boolean(node.compareDocumentPosition(
        document.querySelector('#robot-warehouse-settings')) & Node.DOCUMENT_POSITION_FOLLOWING)
    """)
    page.locator("#auto-overflow-storage-enabled").check()
    settle(page)
    row = page.locator(".move-field:has(#auto-overflow-storage-location)")
    row.locator(".task-select-trigger").click()
    page.get_by_role("option", name="备用缓存").click()
    page.wait_for_function("backend.item.remainderPolicy?.overflowEnabled === true")
    assert "仅总溢出" in summary.inner_text()
    set_robot_warehouse(page, True)
    page.wait_for_function("backend.item.overflowEnabled === true")
    assert "机器人仓库 → 总溢出" in summary.inner_text()
    assert "机器人仓库未能存入的余量" in total.inner_text()

    page.evaluate("""() => {
        window.StowlingTaskDebugMode = {enabled: () => true};
        document.dispatchEvent(new Event('stowling:task-debug-mode-changed'));
    }""")
    assert page.locator("#auto-robot-warehouse-first").count() == 0
    assert "机器人仓库 → 总溢出" in summary.inner_text()

    page.evaluate("""() => {
        window.StowlingTaskDebugMode = {enabled: () => false};
        document.dispatchEvent(new Event('stowling:task-debug-mode-changed'));
    }""")
    assert page.locator("#auto-robot-warehouse-first-status").count() == 0
    set_robot_warehouse(page, False)
    page.wait_for_function("backend.item.overflowEnabled === false")
    assert page.evaluate("Object.hasOwn(backend.item.remainderPolicy,"
                         "'robotWarehouseFirstEnabled')") is False
    assert "仅总溢出" in summary.inner_text()
    page.locator("#auto-overflow-storage-enabled").uncheck()
    page.wait_for_function("backend.item.remainderPolicy.overflowEnabled === false")
    assert "未启用" in summary.inner_text()
    set_robot_warehouse(page, True)
    page.wait_for_function("backend.item.overflowEnabled === true")
    assert "仅机器人仓库" in summary.inner_text()

    page.locator("#refresh-move-tasks").click()
    page.wait_for_function("""document.querySelector('#auto-overflow-toggle')
        .textContent.includes('仅机器人仓库')""")
    assert page.locator("#auto-overflow-storage-location").input_value() == "region:reserve"
    assert page.evaluate("document.documentElement.scrollWidth <= window.innerWidth")


@pytest.mark.parametrize("theme,width", [("green", 1000), ("gray", 1000), ("green", 390)])
def test_template_dropdown_and_rows_fit_both_themes_and_small_windows(
    classification_page: Any, theme: str, width: int,
) -> None:
    page = classification_page
    page.set_viewport_size({"width": width, "height": 1000})
    page.evaluate("theme => document.documentElement.dataset.theme = theme", theme)
    open_settings(page)
    row = page.locator(".move-field:has(#auto-cache-location)")
    assert row.evaluate("node => node.getBoundingClientRect().height") >= 82
    trigger = row.locator(".task-select-trigger")
    trigger.press("ArrowDown")
    menu = page.locator(".task-select-menu:not([hidden])")
    assert menu.get_by_role("option").count() == 4
    assert menu.get_by_role("option", selected=True).inner_text() == "区域 · 主仓缓存"
    bounds = menu.bounding_box()
    assert bounds is not None and bounds["x"] >= 0
    assert bounds["x"] + bounds["width"] <= width
    menu.get_by_role("option", name="主仓缓存").press("Escape")
    assert trigger.evaluate("node => node === document.activeElement")
    assert page.evaluate("document.documentElement.scrollWidth <= window.innerWidth")


def test_area_removal_is_inside_expanded_settings(classification_page: Any) -> None:
    page = classification_page
    open_settings(page)
    area = page.locator(".auto-classification-area")
    assert area.evaluate("node => getComputedStyle(node).borderTopWidth") == "0px"
    assert area.locator("summary button").count() == 0
    assert area.get_by_role("button", name="移除").is_hidden()
    area.locator("summary").click()
    settle(page)
    assert area.get_by_role("button", name="移除").is_visible()
    assert area.locator("select").first.input_value() == "zone"


def test_empty_box_warehouse_retains_drafts_when_each_switch_is_disabled(
    classification_page: Any,
) -> None:
    page = classification_page
    open_settings(page)
    host = page.locator("#auto-empty-box-settings")
    enabled = host.locator("#auto-empty-warehouse-enabled")
    enabled.check()
    settle(page)
    row = host.locator(".move-field:has(#auto-empty-warehouse-location)")
    row.locator(".task-select-trigger").click()
    page.get_by_role("option", name="备用缓存").click()
    retain = host.locator("#auto-empty-cache-retain")
    retain.uncheck()
    retain.check()
    settle(page)
    limit = host.locator("#auto-empty-cache-limit")
    limit.fill("12")
    limit.blur()
    page.wait_for_function("backend.item.cleanupPolicy?.emptyBoxWarehouse?.cacheLimit === 12")
    retain.uncheck()
    page.wait_for_function("backend.item.cleanupPolicy.emptyBoxWarehouse.retainInCache === false")
    enabled.uncheck()
    page.wait_for_function("backend.item.cleanupPolicy.emptyBoxWarehouse.enabled === false")
    assert page.evaluate("backend.item.cleanupPolicy.emptyBoxWarehouse.warehouseRef") == (
        "region:reserve"
    )
    enabled.check()
    settle(page)
    retain.check()
    settle(page)
    assert limit.input_value() == "12"
    assert host.locator("#auto-empty-warehouse-location").input_value() == "region:reserve"
    assert page.locator("#auto-task-list .pickup-task-header [role=switch]").is_checked() is False


@pytest.mark.parametrize("theme,width", [("green", 1000), ("gray", 1000), ("green", 390)])
def test_empty_box_warehouse_dropdown_supports_keyboard_and_fits_the_window(
    classification_page: Any, theme: str, width: int,
) -> None:
    page = classification_page
    page.set_viewport_size({"width": width, "height": 1000})
    page.evaluate("theme => document.documentElement.dataset.theme = theme", theme)
    open_settings(page)
    page.locator("#auto-empty-warehouse-enabled").check()
    settle(page)
    sections = page.locator("#auto-empty-box-settings .settings-option")
    assert sections.count() == 2
    for section in sections.all():
        assert section.evaluate("node => getComputedStyle(node).borderBottomWidth") == "0px"
    row = page.locator(".move-field:has(#auto-empty-warehouse-location)")
    trigger = row.locator(".task-select-trigger")
    trigger.press("ArrowDown")
    menu = page.locator(".task-select-menu:not([hidden])")
    assert menu.get_by_role("option").count() == 3
    menu.get_by_role("option", name="备用缓存").press("Enter")
    assert page.locator("#auto-empty-warehouse-location").input_value() == "region:reserve"
    assert trigger.evaluate("node => node === document.activeElement")
    assert page.evaluate("document.documentElement.scrollWidth <= window.innerWidth")
