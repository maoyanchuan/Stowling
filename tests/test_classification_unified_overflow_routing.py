from typing import Any

import pytest

from test_classification_template_ui import classification_page, open_settings, settle
from test_coordinate_binding_options_editor import choose, editor_page, selected


@pytest.mark.parametrize("theme,width", [("green", 1000), ("gray", 1000), ("green", 390)])
def test_classification_uses_flat_routing_settings_with_either_debug_preference(
    classification_page: Any, theme: str, width: int,
) -> None:
    page = classification_page
    page.set_viewport_size({"width": width, "height": 1000})
    page.evaluate("theme => document.documentElement.dataset.theme = theme", theme)
    open_settings(page)

    assert page.locator("#auto-experiments-settings").evaluate("el => el.hidden && el.inert")
    assert page.locator("#auto-packing-settings").is_hidden()
    page.evaluate("""() => {
        window.StowlingTaskDebugMode = {enabled: () => true};
        document.dispatchEvent(new CustomEvent('stowling:task-debug-mode-changed'));
    }""")
    assert page.locator("#auto-packing-settings").is_hidden()
    assert page.locator("#auto-unified-overflow-routing").count() == 0
    assert page.locator("#auto-unclassifiable-settings").is_hidden()
    unified = page.locator("#auto-unified-overflow-settings")
    assert unified.is_visible()
    children = unified.evaluate("el => Array.from(el.children, child => child.id)")
    assert children == ["robot-warehouse-settings", "auto-overflow-storage-settings"]
    assert unified.locator("#auto-overflow-storage-settings strong").inner_text() == "溢出&不可分类"
    assert unified.locator("#auto-overflow-packing-row .settings-copy > span").first.inner_text() == (
        "打包储存"
    )

    # Toggling robot warehouse ON auto-expands in unified mode and keeps task stopped.
    page.locator('label[for="robot-warehouse-enabled"]').click()
    settle(page)
    assert page.locator("#robot-warehouse-body").is_visible()
    assert not page.locator("#auto-task-list .pickup-task-header").get_by_role(
        "switch"
    ).is_checked()

    assert not page.evaluate("backend.requests.some(r => r.path.includes('/run'))")
    assert page.evaluate("document.documentElement.scrollWidth <= window.innerWidth")


def test_coordinate_unstackable_zone_explains_where_unstored_items_go(
    editor_page: Any,
) -> None:
    page = editor_page
    root = page.locator(".category-options").first
    choose(root, "recognitionMode", "unstackable")
    row = root.locator("#category-unstackable-overflow-row")
    assert row.is_visible()
    label = row.locator("label").inner_text()
    assert "不可分类" in label
    assert "剩余物品继续参与后续分流" in label
    choose(root, "unstackableOverflowRef", "coordinate:cache")
    assert selected(root, "unstackableOverflowRef") == "coordinate:cache"
