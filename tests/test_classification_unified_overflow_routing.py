from typing import Any

import pytest

from test_classification_template_ui import classification_page, open_settings, settle
from test_coordinate_binding_options_editor import choose, editor_page, selected


@pytest.mark.parametrize("theme,width", [("green", 1000), ("gray", 1000), ("green", 390)])
def test_unified_overflow_debug_switch_flattens_layout_and_keeps_active_marker(
    classification_page: Any, theme: str, width: int,
) -> None:
    page = classification_page
    page.set_viewport_size({"width": width, "height": 1000})
    page.evaluate("theme => document.documentElement.dataset.theme = theme", theme)
    open_settings(page)

    # Default OFF: mainline overflow disclosure is active; experiment menu hidden when debug is off.
    assert page.locator("#auto-overflow-settings").is_visible()
    assert page.locator("#auto-unified-overflow-settings").is_hidden()
    assert page.locator("#auto-unified-overflow-settings").evaluate("el => el.inert")
    assert page.locator("#auto-experiments-settings").is_hidden()
    assert page.locator("#auto-experiments-settings").evaluate("el => el.inert")
    assert "classification-unified-overflow-routing" not in page.locator(
        "#auto-task-list"
    ).inner_text()

    # Enable page debug display -> open experiments -> toggle unified overflow routing ON.
    page.evaluate("""() => {
        window.StowlingTaskDebugMode = {enabled: () => true};
        document.dispatchEvent(new CustomEvent('stowling:task-debug-mode-changed'));
    }""")
    assert page.locator("#auto-experiments-settings").is_visible()
    page.locator("#auto-experiments-toggle").click()
    settle(page)
    switch = page.locator("#auto-unified-overflow-routing")
    assert switch.is_visible()
    assert not switch.is_checked()
    switch.check()
    settle(page)
    page.wait_for_function("backend.item.unifiedOverflowRoutingEnabled === true")

    # Unified flat layout: Robot Warehouse first, Overflow & Unclassifiable second, no outer menu.
    assert page.locator("#auto-overflow-settings").is_hidden()
    assert page.locator("#auto-overflow-settings").evaluate("el => el.inert")
    unified = page.locator("#auto-unified-overflow-settings")
    assert unified.is_visible()
    children = unified.evaluate("el => Array.from(el.children, child => child.id)")
    assert children == ["robot-warehouse-settings", "auto-overflow-storage-settings"]
    assert unified.locator("#auto-overflow-storage-settings strong").inner_text() == "溢出&不可分类"
    assert unified.locator("#auto-overflow-packing-row .settings-copy > span").first.inner_text() == (
        "先打包"
    )

    # Toggling robot warehouse ON auto-expands in unified mode and keeps task stopped.
    page.locator("#robot-warehouse-enabled").check()
    settle(page)
    assert page.locator("#robot-warehouse-body").is_visible()
    assert not page.locator("#auto-task-list .pickup-task-header").get_by_role(
        "switch"
    ).is_checked()

    # Hide debug mode and collapse task: saved switch value and active marker remain visible.
    page.evaluate("""() => {
        window.StowlingTaskDebugMode = {enabled: () => false};
        document.dispatchEvent(new CustomEvent('stowling:task-debug-mode-changed'));
    }""")
    assert page.locator("#auto-experiments-settings").is_hidden()
    assert page.locator("#auto-experiments-settings").evaluate("el => el.inert")
    page.locator("#auto-task-list .pickup-task-expand").click()
    settle(page)
    marker = page.get_by_text(
        "生效：统一溢出与不可分类分流（classification-unified-overflow-routing）",
        exact=True,
    )
    assert marker.is_visible()
    assert marker.get_attribute("role") == "status"
    title_left = page.locator("#auto-task-list .pickup-task-title").first.bounding_box()["x"]
    assert abs(marker.bounding_box()["x"] - title_left) <= 1
    assert page.evaluate("backend.item.unifiedOverflowRoutingEnabled") is True
    assert not page.evaluate("backend.requests.some(r => r.path.includes('/run'))")
    assert page.evaluate("document.documentElement.scrollWidth <= window.innerWidth")

    # Reload preserves unified mode and turning the switch OFF restores mainline layout.
    page.locator("#refresh-move-tasks").click()
    page.wait_for_function("!document.querySelector('#refresh-move-tasks').disabled")
    open_settings(page)
    assert page.locator("#auto-unified-overflow-settings").is_visible()
    page.evaluate("""() => {
        window.StowlingTaskDebugMode = {enabled: () => true};
        document.dispatchEvent(new CustomEvent('stowling:task-debug-mode-changed'));
    }""")
    page.locator("#auto-experiments-toggle").click()
    settle(page)
    switch.uncheck()
    settle(page)
    page.wait_for_function("backend.item.unifiedOverflowRoutingEnabled === false")
    assert page.locator("#auto-overflow-settings").is_visible()
    assert page.locator("#auto-unified-overflow-settings").is_hidden()


def test_coordinate_unstackable_zone_renames_overflow_and_notes_experiment(
    editor_page: Any,
) -> None:
    page = editor_page
    root = page.locator(".category-options").first
    choose(root, "recognitionMode", "unstackable")
    row = root.locator("#category-unstackable-overflow-row")
    assert row.is_visible()
    label = row.locator("label").inner_text()
    assert "不可分类" in label
    assert "实验性设置" in label
    choose(root, "unstackableOverflowRef", "coordinate:cache")
    assert selected(root, "unstackableOverflowRef") == "coordinate:cache"
