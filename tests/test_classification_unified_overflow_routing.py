from typing import Any

import pytest

from test_classification_template_ui import (
    classification_page,
    open_settings,
    select_step,
    settle,
)
from test_coordinate_binding_options_editor import choose, editor_page, selected


@pytest.mark.parametrize("theme,width", [("green", 1000), ("gray", 1000), ("green", 390)])
def test_classification_splits_overflow_and_unclassifiable_under_coordinates(
    classification_page: Any, theme: str, width: int,
) -> None:
    page = classification_page
    page.set_viewport_size({"width": width, "height": 1000})
    page.evaluate("theme => document.documentElement.dataset.theme = theme", theme)
    open_settings(page)
    select_step(page, "overflow")

    assert page.locator("#classify-overflow-locations").count() == 1
    select_step(page, "unclassifiable")
    assert page.locator("#classify-unclassifiable-location").count() == 1
    assert page.locator("#robot-warehouse-settings").is_hidden()
    assert page.locator("#auto-remainder-settings").is_hidden()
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
