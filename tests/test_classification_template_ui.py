import re
from collections.abc import Iterator
from pathlib import Path
from typing import Any

import pytest


WEB = Path(__file__).resolve().parents[1] / "src/main/resources/stowling-web"


@pytest.fixture
def classification_page() -> Iterator[Any]:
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
                    classificationAreas: [{categoryZoneRef: 'category-zone:zone'}],
                    overflowEnabled: false, overflowDestinationRef: '',
                    remainderPolicy: {
                        overflowDestinationRefs: [],
                        unclassifiableDestinationRef: null
                    },
                    cleanupPolicy: {
                        destinationRef: null,
                        resumeMode: 'RESTART',
                        yieldMode: 'STAGE',
                        emptyBoxWarehouse: {enabled: false, warehouseRef: null, retainInCache: true, cacheLimit: 9}
                    }
                }};
            window.Stowling = {
                element(tag, css = '', text = '') {
                    const element = document.createElement(tag);
                    element.className = css;
                    element.textContent = text;
                    return element;
                },
                isConnected() {return true;},
                showToast() {},
                handleError(error) {backend.errors.push(error.message);},
                onConnected(handler) {backend.handlers.push(handler);},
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
            window.coordinateResources = {
                coordinates: [{id: 'box', name: '供应箱'}],
                regions: [
                    {id: 'cache', name: '主仓缓存', storageMode: 'NORMAL'},
                    {id: 'reserve', name: '备用缓存', storageMode: 'BOX_PURE'},
                    {id: 'mixed-bin', name: '混装大仓', storageMode: 'BOX_MIXED'}
                ],
                categoryZones: [{id: 'zone', name: '主仓分类区', bindings: [
                    {storagePolicy: {mode: 'NORMAL'}},
                    {storagePolicy: {mode: 'MIXED', looseSlots: 19}}]}],
                catalog: {warehouses: [{id: 'warehouse', name: '溢出仓库'}]}
            };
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


def select_step(page: Any, step_key: str) -> None:
    node = page.locator(f'#classify-flow-canvas [data-flow-step="{step_key}"]')
    node.click()
    settle(page)


@pytest.mark.parametrize("theme,width", [("green", 1000), ("gray", 1000), ("green", 390)])
def test_classification_uses_continuous_8_step_flow_layout(
    classification_page: Any, theme: str, width: int,
) -> None:
    page = classification_page
    page.set_viewport_size({"width": width, "height": 1000})
    page.evaluate("theme => document.documentElement.dataset.theme = theme", theme)
    open_settings(page)

    assert page.locator("#classify-flow-section").is_visible()
    assert page.locator("#auto-remainder-settings").is_hidden()
    assert page.locator("#auto-packing-settings").is_hidden()
    assert page.locator("#auto-cleanup-settings").is_hidden()
    assert page.locator("#robot-warehouse-settings").is_hidden()

    names = page.locator("#classify-flow-canvas .classify-node-name").all_inner_texts()
    assert names == [
        "待分类物品", "分类预处理", "空盒补给", "目标分类区",
        "溢出物品", "不可分类物品", "后续任务", "中断处理",
    ]
    assert page.locator('[data-flow-step="source"]').get_attribute("data-state") == "active"
    assert page.locator('[data-flow-step="source"] .classify-node-tag').inner_text() == "必选"
    assert page.locator('[data-flow-step="preprocess"]').get_attribute("data-state") == "skip"
    assert page.locator('[data-flow-step="preprocess"] .classify-node-tag').inner_text() == "跳过"
    assert page.locator('[data-flow-step="targets"]').get_attribute("data-state") == "active"
    assert page.locator('[data-flow-step="interrupt"]').get_attribute("data-state") == "default"
    assert page.locator("#classify-stage-step-pill").inner_text() == "第 01 步"
    assert page.locator("#classify-stage-title").inner_text() == "待分类物品"
    assert page.locator("#classify-stage-prev").is_disabled()
    assert page.locator(".move-field:has(#auto-cache-location) .task-select-trigger").is_visible()

    page.locator("#classify-stage-next").click()
    assert page.locator("#classify-stage-step-pill").inner_text() == "第 02 步"
    assert page.locator("#classify-stage-title").inner_text() == "分类预处理"
    assert page.locator("#auto-source-box-preprocessing").is_visible()

    hide_btn = page.locator("#classify-flow-hide-skipped")
    assert "隐藏跳过步骤（5）" in hide_btn.inner_text()
    hide_btn.click()
    assert page.locator("#classify-flow-canvas .classify-flow-node").count() == 3
    assert "显示全部步骤（已隐藏 5 项）" in hide_btn.inner_text()
    hide_btn.click()
    assert page.locator("#classify-flow-canvas .classify-flow-node").count() == 8
    assert page.evaluate("document.documentElement.scrollWidth <= window.innerWidth")


def test_new_classification_marks_required_steps_missing(
    classification_page: Any,
) -> None:
    page = classification_page
    page.locator("#new-classification-task").click()
    settle(page)
    assert page.locator("#classify-flow-section").is_visible()
    assert page.locator('[data-flow-step="source"]').get_attribute("data-state") == "missing"
    assert page.locator('[data-flow-step="source"] .classify-node-tag').inner_text() == "待填"
    assert page.locator('[data-flow-step="targets"]').get_attribute("data-state") == "missing"
    assert page.locator('[data-flow-step="targets"] .classify-node-tag').inner_text() == "待填"
    assert page.locator(".move-field:has(#auto-cache-location) .task-select-trigger").is_visible()


@pytest.mark.parametrize("theme,width", [("green", 1000), ("gray", 1000), ("green", 390)])
def test_multi_overflow_order_and_separate_unclassifiable_autosave(
    classification_page: Any, theme: str, width: int,
) -> None:
    page = classification_page
    page.set_viewport_size({"width": width, "height": 1000})
    page.evaluate("theme => document.documentElement.dataset.theme = theme", theme)
    open_settings(page)
    select_step(page, "overflow")

    overflow_trigger = page.locator(
        ".move-field:has(#classify-overflow-locations) .task-select-trigger"
    )
    overflow_trigger.click()
    drawer = page.locator(".coord-inline-drawer:not([hidden])")
    assert drawer.is_visible()
    assert page.locator(".task-select-menu:not([hidden])").count() == 0
    assert "纯盒" in drawer.get_by_role("option", name="备用缓存").inner_text()
    assert "杂盒" in drawer.get_by_role("option", name="混装大仓").inner_text()
    drawer.get_by_role("option", name="混装大仓").click()
    drawer.get_by_role("option", name="备用缓存").click()
    drawer.locator(".coord-drawer-close").click()
    page.wait_for_function(
        "JSON.stringify(backend.item.remainderPolicy?.overflowDestinationRefs)"
        " === JSON.stringify(['region:mixed-bin', 'region:reserve'])"
    )
    assert "执行顺序：混装大仓 → 备用缓存" in page.locator(
        "#classify-overflow-order"
    ).inner_text()
    assert page.locator('[data-flow-step="overflow"] .classify-node-tag').inner_text() == "生效"
    assert page.locator('[data-flow-step="overflow"] .classify-node-val').inner_text() == "2 处溢出"

    select_step(page, "unclassifiable")
    unclass_trigger = page.locator(
        ".move-field:has(#classify-unclassifiable-location) .task-select-trigger"
    )
    unclass_trigger.click()
    unclass_drawer = page.locator(".coord-inline-drawer:not([hidden])")
    unclass_drawer.locator(".coord-drawer-search").fill("供应")
    assert unclass_drawer.get_by_role("option", name="供应箱").is_visible()
    assert unclass_drawer.get_by_role("option", name="备用缓存").count() == 0
    unclass_drawer.get_by_role("option", name="供应箱").click()
    page.wait_for_function(
        "backend.item.remainderPolicy?.unclassifiableDestinationRef === 'coordinate:box'"
    )
    assert page.locator('[data-flow-step="unclassifiable"] .classify-node-tag').inner_text() == "生效"
    assert page.locator("#classify-stage-reset").is_visible()
    assert page.locator("#classify-stage-reset").inner_text() == "恢复跳过"
    page.locator("#classify-stage-reset").click()
    page.wait_for_function(
        "backend.item.remainderPolicy?.unclassifiableDestinationRef === null"
    )
    assert page.locator('[data-flow-step="unclassifiable"] .classify-node-tag').inner_text() == "跳过"
    assert page.evaluate("backend.item.overflowEnabled") is False
    assert page.evaluate("backend.item.overflowDestinationRef") == ""
    assert page.evaluate("document.documentElement.scrollWidth <= window.innerWidth")


def test_empty_box_warehouse_reveals_retain_setting_only_when_selected(
    classification_page: Any,
) -> None:
    page = classification_page
    open_settings(page)
    select_step(page, "emptyWarehouse")
    assert page.locator("#classify-empty-retain-host").is_hidden()

    empty_trigger = page.locator(
        ".move-field:has(#classify-empty-box-warehouse) .task-select-trigger"
    )
    empty_trigger.click()
    drawer = page.locator(".coord-inline-drawer:not([hidden])")
    assert drawer.locator(".coord-filter-chip", has_text="坐标点").is_visible()
    assert drawer.locator(".coord-filter-chip", has_text="区域").is_visible()
    drawer.locator(".coord-filter-chip", has_text="坐标点").click()
    assert drawer.get_by_role("option", name="供应箱").is_visible()
    assert drawer.get_by_role("option", name="主仓缓存").count() == 0
    drawer.get_by_role("option", name="供应箱").click()
    page.wait_for_function(
        "backend.item.cleanupPolicy?.emptyBoxWarehouse?.enabled === true"
        " && backend.item.cleanupPolicy?.emptyBoxWarehouse?.warehouseRef === 'coordinate:box'"
    )
    assert page.locator("#classify-empty-retain-host").is_visible()
    retain_toggle = page.locator("#classify-empty-cache-retain")
    assert retain_toggle.is_enabled()
    assert retain_toggle.is_checked()
    limit = page.locator("#classify-empty-cache-limit")
    assert limit.is_visible()
    limit.fill("12")
    limit.blur()
    page.wait_for_function("backend.item.cleanupPolicy?.emptyBoxWarehouse?.cacheLimit === 12")
    assert page.locator('[data-flow-step="emptyWarehouse"] .classify-node-tag').inner_text() == "生效"
    assert "留 12" in page.locator('[data-flow-step="emptyWarehouse"] .classify-node-val').inner_text()


@pytest.mark.parametrize("theme,width", [("green", 1000), ("gray", 1000), ("green", 390)])
def test_exception_cleanup_mode_reveals_custom_destination(
    classification_page: Any, theme: str, width: int,
) -> None:
    page = classification_page
    page.set_viewport_size({"width": width, "height": 1000})
    page.evaluate("theme => document.documentElement.dataset.theme = theme", theme)
    open_settings(page)
    select_step(page, "interrupt")

    dest_wrap = page.locator("#classify-cleanup-destination-wrap")
    assert page.locator("#classify-cleanup-mode").input_value() == "SOURCE"
    assert dest_wrap.is_hidden()
    assert page.locator('[data-flow-step="interrupt"] .classify-node-tag').inner_text() == "默认"

    page.locator(".move-field:has(#classify-cleanup-mode) .task-select-trigger").click()
    page.locator(".task-select-menu:not([hidden])").get_by_role("option", name="暂存到指定位置").click()
    settle(page)
    assert dest_wrap.is_visible()
    trigger = dest_wrap.locator(".task-select-trigger")
    trigger.click()
    page.locator(".coord-inline-drawer:not([hidden])").get_by_role("option", name="备用缓存").click()
    page.wait_for_function("backend.item.cleanupPolicy?.destinationRef === 'region:reserve'")
    assert page.locator('[data-flow-step="interrupt"] .classify-node-tag').inner_text() == "生效"
    assert "备用缓存" in page.locator('[data-flow-step="interrupt"] .classify-node-val').inner_text()

    page.locator("#classify-stage-reset").click()
    settle(page)
    assert dest_wrap.is_hidden()
    page.wait_for_function("backend.item.cleanupPolicy?.destinationRef === null")
    assert page.locator('[data-flow-step="interrupt"] .classify-node-tag').inner_text() == "默认"
    assert page.evaluate("document.documentElement.scrollWidth <= window.innerWidth")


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


def test_paused_classification_autosaves_without_starting(classification_page: Any) -> None:
    page = classification_page
    open_settings(page)
    page.locator(".move-field:has(#auto-cache-location) .task-select-trigger").click()
    page.locator(".coord-inline-drawer:not([hidden])").get_by_role("option", name="备用缓存").click()
    page.wait_for_function("backend.item.cacheLocationRef === 'region:reserve'")
    toggle = page.locator("#auto-task-list .pickup-task-header").get_by_role("switch")
    assert not toggle.is_checked()
    assert page.locator("#auto-cache-location").is_enabled()
    assert page.evaluate("backend.requests.filter(item => item.method === 'POST')") == []
    writes = page.evaluate("backend.requests.filter(item => item.method === 'PUT')")
    assert writes and all("enabled" not in item["body"] for item in writes)
