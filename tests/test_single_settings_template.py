from collections.abc import Iterator
from pathlib import Path
from typing import Any

import pytest


UI = Path(__file__).resolve().parents[1] / "docs/ui"
TEMPLATE = UI / "settings-standard.html"


@pytest.fixture
def template_page() -> Iterator[Any]:
    playwright = pytest.importorskip("playwright.sync_api")
    with playwright.sync_playwright() as runtime:
        browser = runtime.chromium.launch()
        page = browser.new_page(viewport={"width": 1440, "height": 1100})
        page.emulate_media(reduced_motion="reduce")
        errors: list[str] = []
        page.on("pageerror", lambda error: errors.append(str(error)))
        page.goto(TEMPLATE.as_uri())
        page.get_by_role("tab", name="坐标", exact=True).click()
        page.locator('[data-coordinate-id="custom-rules-demo"]').click()
        page.get_by_role("tab", name="任务", exact=True).click()
        yield page
        assert errors == []
        browser.close()


def test_there_is_one_html_template_with_two_real_tab_panels(template_page: Any) -> None:
    page = template_page
    assert list(UI.glob("*.html")) == [TEMPLATE]
    assert page.locator("iframe, frame").count() == 0
    assert page.get_by_role("tab").all_text_contents() == ["任务", "坐标"]
    assert page.get_by_role("tab", selected=True).inner_text() == "任务"
    assert page.get_by_role("tabpanel").count() == 1
    page.get_by_role("tab", name="坐标", exact=True).click()
    assert page.get_by_role("tabpanel").count() == 1
    assert page.locator("#coordinate-form").is_visible()
    assert page.locator("#stowling-settings-standard").is_hidden()


def test_switching_tabs_preserves_both_drafts_and_disclosure_state(template_page: Any) -> None:
    page = template_page
    page.locator("#sample-maximum").fill("180")
    page.locator("#sample-enabled").check()
    page.locator("#sample-wuling-expand").click()
    page.locator("#sample-wuling-reserve").fill("96")
    page.get_by_role("tab", name="坐标", exact=True).click()
    page.locator("#coordinate-name").fill("保留的分类区草稿")
    page.locator("#category-overall-first-x").fill("41")
    page.locator(".category-binding-toggle").click()
    page.get_by_role("tab", name="任务", exact=True).click()
    assert page.locator("#sample-maximum").input_value() == "180"
    assert page.locator("#sample-enabled").is_checked()
    assert page.locator("#sample-wuling-detail").is_visible()
    assert page.locator("#sample-wuling-reserve").input_value() == "96"
    page.get_by_role("tab", name="坐标", exact=True).click()
    assert page.locator("#coordinate-name").input_value() == "保留的分类区草稿"
    assert page.locator("#category-overall-first-x").input_value() == "41"
    assert page.locator(".category-binding-toggle").get_attribute("aria-expanded") == "true"


def test_tab_keyboard_navigation_keeps_one_focus_stop_and_hides_inactive_controls(
    template_page: Any,
) -> None:
    page = template_page
    task = page.get_by_role("tab", name="任务", exact=True)
    coordinates = page.get_by_role("tab", name="坐标", exact=True)
    task.focus()
    for key, selected in [("ArrowDown", coordinates), ("ArrowUp", task), ("ArrowRight", coordinates), ("ArrowLeft", task),
                          ("End", coordinates), ("Home", task)]:
        page.keyboard.press(key)
        assert selected.get_attribute("aria-selected") == "true"
        assert selected.evaluate("node => node === document.activeElement")
        assert page.locator('[role="tab"][tabindex="0"]').count() == 1
    assert page.locator("#template-coordinates-panel").evaluate("node => node.hidden && node.inert")
    assert not page.evaluate("""() => {
        const panel = document.querySelector('#template-coordinates-panel');
        panel.querySelector('input').focus();
        return panel.contains(document.activeElement);
    }""")


@pytest.mark.parametrize("theme", ["green", "gray"])
@pytest.mark.parametrize("width", [390, 820, 1440])
def test_theme_and_layout_stay_shared_across_tabs(
    template_page: Any, theme: str, width: int,
) -> None:
    page = template_page
    page.set_viewport_size({"width": width, "height": 1100})
    if page.locator("html").get_attribute("data-theme") != theme:
        page.locator("#template-theme-toggle").click()
    opener = page.get_by_role("button", name="打开导航")
    sidebar = page.locator("#template-sidebar")
    for name in ["坐标", "任务", "坐标"]:
        if width < 768:
            assert not sidebar.is_visible()
            opener.click()
            assert page.locator("#template-drawer").evaluate("dialog => dialog.matches(':modal')")
        else:
            bounds = sidebar.bounding_box()
            assert bounds["width"] == (240 if width >= 1024 else 64)
            assert bounds["x"] + bounds["width"] <= page.locator(".page-main").bounding_box()["x"]
        page.get_by_role("tab", name=name, exact=True).click()
        assert page.get_by_role("heading", level=1).inner_text() == name + "管理"
        if width < 768:
            assert not sidebar.is_visible()
            assert opener.evaluate("button => button === document.activeElement")
        assert page.locator(".template-scroll").evaluate("node => node.scrollWidth <= node.clientWidth")
        assert page.locator("html").get_attribute("data-theme") == theme
        assert page.locator("#template-theme-toggle").get_attribute("aria-pressed") == str(
            theme == "green"
        ).lower()
        assert page.evaluate("document.documentElement.scrollWidth <= innerWidth")


def test_sidebar_toggle_and_mobile_escape_preserve_the_current_panel(template_page: Any) -> None:
    page = template_page
    toggle = page.locator("#sidebar-toggle")
    toggle.click()
    sidebar = page.locator("#template-sidebar")
    assert sidebar.bounding_box()["width"] == 64
    assert toggle.get_attribute("aria-expanded") == "false"
    page.get_by_role("tab", name="坐标").click()
    toggle.click()
    assert sidebar.bounding_box()["width"] == 240
    page.set_viewport_size({"width": 390, "height": 844})
    opener = page.get_by_role("button", name="打开导航")
    opener.click()
    assert page.get_by_role("tab", selected=True).evaluate("tab => tab === document.activeElement")
    page.keyboard.press("Escape")
    page.locator('#drawer-open[aria-expanded="false"]').wait_for()
    assert opener.evaluate("button => button === document.activeElement")
    assert page.get_by_role("heading", level=1).inner_text() == "坐标管理"


def test_switching_tabs_closes_open_popups_without_resetting_values(template_page: Any) -> None:
    page = template_page
    page.locator("#sample-strategy-trigger").click()
    assert page.locator("#sample-strategy-menu").is_visible()
    page.get_by_role("tab", name="坐标", exact=True).click()
    page.locator("#category-scope-mode-trigger").click()
    assert page.locator("#category-scope-mode-menu").is_visible()
    page.get_by_role("tab", name="任务", exact=True).click()
    assert page.locator("#sample-strategy-trigger").get_attribute("aria-expanded") == "false"
    page.get_by_role("tab", name="坐标", exact=True).click()
    assert page.locator("#category-scope-mode-trigger").get_attribute("aria-expanded") == "false"


def test_tabs_work_when_browser_storage_is_unavailable(template_page: Any) -> None:
    page = template_page
    page.add_init_script("""(() => {
        Storage.prototype.getItem = () => {throw new Error('storage unavailable');};
        Storage.prototype.setItem = () => {throw new Error('storage unavailable');};
    })();""")
    page.reload()
    page.get_by_role("tab", name="坐标", exact=True).click()
    assert page.locator("#coordinate-form").is_visible()
    page.locator("#template-theme-toggle").click()
    assert page.locator("html").get_attribute("data-theme") == "gray"


def test_header_theme_toggle_and_subtitle_follow_both_panels(template_page: Any) -> None:
    page = template_page
    toggle = page.get_by_role("button", name="浅绿色主题", exact=True)
    assert toggle.count() == 1
    assert toggle.inner_text() == "主题：浅绿"
    assert page.get_by_role("heading", level=1).inner_text() == "任务管理"
    assert page.locator(".template-connection").inner_text() == "离线预览"
    toggle.click()
    assert toggle.inner_text() == "主题：深灰"
    assert toggle.get_attribute("title") == "切换为浅绿主题"
    assert toggle.get_attribute("aria-pressed") == "false"
    page.get_by_role("tab", name="坐标", exact=True).click()
    assert page.locator("#template-page-subtitle").inner_text() == "坐标资源与分类区"
    page.reload()
    assert page.get_by_role("tab", selected=True).inner_text() == "坐标"
    assert toggle.inner_text() == "主题：深灰"
    page.get_by_role("tab", name="任务", exact=True).click()
    assert page.locator("#template-page-subtitle").inner_text() == "已保存任务与运行队列"
    toggle.click()
    assert toggle.inner_text() == "主题：浅绿"


@pytest.mark.parametrize("theme", ["green", "gray"])
@pytest.mark.parametrize("width", [320, 780, 1024, 1440])
def test_console_modules_follow_desktop_and_narrow_layout(
    template_page: Any, theme: str, width: int,
) -> None:
    page = template_page
    page.set_viewport_size({"width": width, "height": 1100})
    if page.locator("html").get_attribute("data-theme") != theme:
        page.locator("#template-theme-toggle").click()
    rail = page.locator(".template-monitor-rail").bounding_box()
    workbench = page.locator(".template-task-workbench").bounding_box()
    assert rail is not None and workbench is not None
    if page.locator(".page-main").bounding_box()["width"] > 780:
        assert rail["x"] + rail["width"] < workbench["x"]
        assert rail["y"] == pytest.approx(workbench["y"])
    else:
        assert workbench["y"] + workbench["height"] <= rail["y"]
    assert page.locator("#template-saved-count").inner_text() == "1"
    assert page.locator("#template-queue-count").count() == 0
    assert page.locator("#template-log-count").count() == 0
    assert page.locator("#template-queue-list .template-queue-entry").count() == 0
    assert page.locator("#template-log-list .template-log-entry").count() == 1
    assert page.locator(".template-task-options button").count() == 1
    assert page.locator("#template-saved-list > .sample-module").count() == 1
    assert page.locator("#template-saved-list #sample-maximum").is_visible()
    assert page.locator("#template-saved-list .sample-title").inner_text() == "售卖弹性物资"
    assert page.locator(".template-task-options strong").inner_text() == "＋ 售卖弹性物资"
    assert page.locator(".template-task-card, .template-component-example").count() == 0
    assert page.evaluate("document.documentElement.scrollWidth <= innerWidth")


def test_preview_running_and_disclosure_states_remain_independent(template_page: Any) -> None:
    page = template_page
    card = page.locator("#template-saved-list > .sample-module")
    expand = page.locator("#sample-collapse")
    toggle = page.locator("#sample-enabled")
    page.locator("#sample-maximum").fill("180")
    toggle.check()
    assert expand.get_attribute("aria-expanded") == "true"
    assert page.locator("#template-queue-list .template-queue-entry").count() == 1
    expand.click()
    toggle.uncheck()
    assert expand.get_attribute("aria-expanded") == "false"
    assert page.locator("#template-queue-list .template-queue-entry").count() == 0
    page.locator("#template-select-selling-task").click()
    assert card.locator("#sample-module-body").is_visible()
    assert page.locator("#sample-maximum").input_value() == "180"
    toggle.check()
    page.locator("#template-refresh-tasks").click()
    page.get_by_role("tab", name="坐标", exact=True).click()
    page.locator("#template-theme-toggle").click()
    page.get_by_role("tab", name="任务", exact=True).click()
    assert toggle.is_checked()
    assert expand.get_attribute("aria-expanded") == "true"
    assert card.locator("#sample-module-body").is_visible()
    assert page.locator("#template-queue-list .template-queue-entry").count() == 1
    assert page.locator("#template-log-list .template-log-entry").count() == 4


def test_task_selection_opens_existing_selling_task_without_losing_drafts(
    template_page: Any,
) -> None:
    page = template_page
    page.locator("#sample-maximum").fill("180")
    page.locator("#sample-collapse").click()
    assert page.locator("#sample-module-body").is_hidden()
    for _ in range(2):
        page.locator("#template-select-selling-task").click()
        assert page.locator("#sample-module-body").is_visible()
        assert page.locator("#sample-collapse").evaluate("node => node === document.activeElement")
    assert page.locator("#template-saved-count").inner_text() == "1"
    assert page.locator("#template-saved-list > .sample-module").count() == 1
    assert page.locator("#template-queue-list .template-queue-entry").count() == 0
    assert page.locator("#sample-maximum").input_value() == "180"


def test_preview_details_and_log_actions_handle_empty_states(template_page: Any) -> None:
    page = template_page
    page.locator("#sample-enabled").check()
    page.get_by_role("button", name="运行详情", exact=True).click()
    dialog = page.get_by_role("dialog")
    assert dialog.is_visible()
    assert dialog.locator(".template-queue-entry").count() == 1
    assert dialog.locator(".template-queue-entry strong").inner_text() == "售卖弹性物资"
    page.keyboard.press("Escape")
    assert dialog.is_hidden()
    with page.expect_download() as download:
        page.get_by_role("button", name="导出示例日志", exact=True).click()
    assert download.value.suggested_filename == "stowling-template-example-logs.json"
    page.get_by_role("button", name="清空示例日志", exact=True).click()
    assert page.locator("#template-log-list .template-log-entry").count() == 0
    assert page.get_by_text("暂无任务进度", exact=True).is_visible()
    assert page.get_by_role("button", name="导出示例日志", exact=True).is_disabled()
    page.locator("#sample-enabled").uncheck()
    assert page.locator("#template-queue-list .template-queue-entry").count() == 0
    assert page.locator("#template-queue-list").inner_text() == "暂无运行任务"


def test_selling_experiment_is_hidden_until_debug_mode_is_enabled(template_page: Any) -> None:
    page = template_page
    menu = page.locator("#sample-experiments")
    expand = page.locator("#sample-experiments-expand")
    detail = page.locator("#sample-experiments-detail")
    row = page.locator("#sample-experiment-option-row")
    option = page.locator("#sample-experiment-option")
    debug = page.locator("#sample-debug-mode")
    assert menu.evaluate("node => node.hidden && node.inert")
    assert detail.is_hidden()
    debug.check()
    assert menu.is_visible()
    assert expand.get_attribute("aria-expanded") == "false"
    assert detail.is_hidden()
    expand.click()
    page.wait_for_function("document.getAnimations().length === 0")
    assert expand.get_attribute("aria-expanded") == "true"
    assert row.is_visible()
    assert "实验性设置" in row.inner_text()
    assert option.is_enabled()
    option.check()
    assert "已开启 1 项" in page.locator("#sample-experiments-summary").inner_text()
    debug.uncheck()
    assert menu.evaluate("node => node.hidden && node.inert")
    assert option.is_checked()
    page.locator("#sample-collapse").click()
    active = page.locator("#sample-experiment-active")
    assert active.is_visible()
    assert "experimental-example" in active.inner_text()
    page.reload()
    assert not debug.is_checked()
    assert menu.evaluate("node => node.hidden && node.inert")
    assert option.is_checked()
    assert active.is_visible()


def test_coordinate_template_experimental_mode_is_independent_from_task_tab(
    template_page: Any,
) -> None:
    page = template_page
    task_debug = page.locator("#sample-debug-mode")
    coord_debug = page.locator("#coordinate-debug-mode")
    menu = page.locator("#coordinate-experiments")
    toggle = page.locator("#coordinate-experiments-toggle")
    panel = page.locator("#coordinate-experiments-panel")
    row = page.locator("#coordinate-experiment-option-row")
    option = page.locator("#coordinate-experiment-option")
    status = page.locator("#coordinate-experiment-status")

    assert page.locator('label[for="sample-debug-mode"] span').inner_text() == "实验性模式"
    page.get_by_role("tab", name="坐标", exact=True).click()
    assert page.locator('label[for="coordinate-debug-mode"] span').inner_text() == "实验性模式"
    assert not coord_debug.is_checked()
    assert menu.evaluate("node => node.hidden && node.inert")
    assert panel.is_hidden()
    assert status.is_hidden()
    for theme in ("green", "gray"):
        page.evaluate("theme => document.documentElement.dataset.theme = theme", theme)
        metrics = coord_debug.evaluate("""node => {
            const box = node.getBoundingClientRect();
            const style = getComputedStyle(node);
            return {width: Math.round(box.width), height: Math.round(box.height),
                borderTopWidth: style.borderTopWidth};
        }""")
        assert metrics == {"width": 42, "height": 24, "borderTopWidth": "0px"}

    coord_debug.check()
    assert menu.is_visible()
    assert toggle.get_attribute("aria-expanded") == "false"
    assert panel.is_hidden()
    toggle.click()
    page.wait_for_function("document.getAnimations().length === 0")
    assert toggle.get_attribute("aria-expanded") == "true"
    assert row.is_visible()
    assert "实验性设置" in row.inner_text()
    assert option.is_visible()
    assert not option.is_checked()
    option.check()
    assert status.is_visible()
    assert "coordinate-experimental-example" in status.inner_text()

    page.get_by_role("tab", name="任务", exact=True).click()
    assert not task_debug.is_checked()
    task_debug.check()
    page.get_by_role("tab", name="坐标", exact=True).click()
    assert coord_debug.is_checked()
    coord_debug.uncheck()
    assert menu.evaluate("node => node.hidden && node.inert")
    assert option.is_checked()
    assert status.is_visible()
    page.get_by_role("tab", name="任务", exact=True).click()
    assert task_debug.is_checked()

    page.get_by_role("tab", name="坐标", exact=True).click()
    coord_debug.check()
    assert menu.is_visible()
    assert panel.is_visible()
    assert option.is_checked()
    page.locator('[data-coordinate-id="home"]').click()
    assert menu.evaluate("node => node.hidden && node.inert")
    assert status.is_hidden()


@pytest.mark.parametrize("theme", ["green", "gray"])
@pytest.mark.parametrize("width, indent", [(390, 10), (1440, 20)])
def test_maximum_sale_suboption_uses_shared_indent_and_keeps_controls_aligned(
    template_page: Any, theme: str, width: int, indent: int,
) -> None:
    page = template_page
    page.set_viewport_size({"width": width, "height": 1100})
    if page.locator("html").get_attribute("data-theme") != theme:
        page.locator("#template-theme-toggle").click()
    heading = page.get_by_role("heading", name="单个物品最大售卖数量", exact=True).bounding_box()
    label = page.locator('label[for="sample-maximum"]').bounding_box()
    maximum = page.locator("#sample-maximum").bounding_box()
    target = page.locator("#sample-target-trigger").bounding_box()
    assert heading is not None and label is not None and maximum is not None and target is not None
    assert label["x"] - heading["x"] == pytest.approx(indent)
    assert maximum["x"] + maximum["width"] == pytest.approx(target["x"] + target["width"])
    page.locator("#sample-wuling-expand").click()
    parent = page.locator('label[for="sample-wuling"]').bounding_box()
    child = page.locator('label[for="sample-wuling-reserve"]').bounding_box()
    assert parent is not None and child is not None
    assert child["x"] - parent["x"] == pytest.approx(indent)
    assert page.evaluate("document.documentElement.scrollWidth <= innerWidth")


@pytest.mark.parametrize("theme", ["green", "gray"])
@pytest.mark.parametrize("width", [390, 1440, 1920])
def test_coordinate_content_fills_available_page_width_and_desktop_height(
    template_page: Any, theme: str, width: int,
) -> None:
    page = template_page
    page.set_viewport_size({"width": width, "height": 1400})
    if width < 768:
        page.get_by_role("button", name="打开导航").click()
    page.get_by_role("tab", name="坐标", exact=True).click()
    if page.locator("html").get_attribute("data-theme") != theme:
        page.locator("#template-theme-toggle").click()
    page.locator("#add-coordinate").click()
    page.locator("#coordinate-kind-trigger").click()
    page.locator("#coordinate-kind-menu").get_by_role("option").filter(has_text="坐标点").click()
    main = page.locator(".page-main").bounding_box()
    panel = page.locator("#template-coordinates-panel").bounding_box()
    shell = page.locator(".coordinate-shell").bounding_box()
    assert main is not None and panel is not None and shell is not None
    assert panel["x"] == pytest.approx(main["x"])
    assert panel["width"] == pytest.approx(main["width"])
    assert shell["width"] == pytest.approx(panel["width"])
    assert page.locator("#coordinate-form").evaluate("""form => {
        const editor = form.closest('.coordinate-editor');
        const padding = getComputedStyle(editor);
        const available = editor.clientWidth - parseFloat(padding.paddingLeft)
            - parseFloat(padding.paddingRight);
        return Math.abs(form.getBoundingClientRect().width - available) <= 1;
    }""")
    library = page.locator(".coordinate-library").bounding_box()
    editor = page.locator(".coordinate-editor").bounding_box()
    assert library is not None and editor is not None
    if width > 760:
        assert shell["y"] + shell["height"] == pytest.approx(1400 - 48, abs=1)
        assert library["y"] + library["height"] == pytest.approx(editor["y"] + editor["height"])
        assert page.locator("#coordinate-form").bounding_box()["width"] > 720
    else:
        assert editor["y"] >= library["y"] + library["height"]
    assert page.evaluate("document.documentElement.scrollWidth <= innerWidth")
