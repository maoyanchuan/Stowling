from html.parser import HTMLParser
from pathlib import Path


ROOT = Path(__file__).resolve().parents[1]
WEB = ROOT / "src/main/resources/stowling-web"


class SettingsMarkup(HTMLParser):
    def __init__(self) -> None:
        super().__init__()
        self.stack: list[tuple[str, str | None]] = []
        self.parents: dict[str, tuple[str, ...]] = {}
        self.attrs: dict[str, dict[str, str | None]] = {}
        self.order: list[str] = []

    def handle_starttag(self, tag: str, attrs: list[tuple[str, str | None]]) -> None:
        values = dict(attrs)
        identity = values.get("id")
        if identity:
            self.parents[identity] = tuple(key for _, key in self.stack if key)
            self.attrs[identity] = values
            self.order.append(identity)
        if tag not in {"area", "base", "br", "col", "embed", "hr", "img", "input", "link",
                       "meta", "param", "source", "track", "wbr"}:
            self.stack.append((tag, identity))

    def handle_endtag(self, tag: str) -> None:
        for index in range(len(self.stack) - 1, -1, -1):
            if self.stack[index][0] == tag:
                del self.stack[index:]
                return


def markup(path: Path) -> SettingsMarkup:
    parsed = SettingsMarkup()
    parsed.feed(path.read_text(encoding="utf-8"))
    return parsed


def test_task_experiments_are_after_cleanup_and_before_delete_actions() -> None:
    page = markup(WEB / "tasks.html")
    menu = "auto-experiments-settings"
    assert "auto-task-fields" in page.parents[menu]
    assert page.order.index("auto-cleanup-settings") < page.order.index(menu)
    assert page.order.index(menu) < page.order.index("delete-auto-task")
    assert page.attrs["auto-experiments-toggle"]["aria-expanded"] == "false"
    assert page.attrs["auto-experiments-toggle"]["aria-controls"] == "auto-experiments-body"
    assert "hidden" in page.attrs["auto-experiments-body"]
    assert "hidden" in page.attrs[menu]
    assert "inert" in page.attrs[menu]


def test_merged_classification_controls_are_removed() -> None:
    page = markup(WEB / "tasks.html")
    for control in ("auto-food-pause-resume", "auto-unstackable-zone-routing",
                    "auto-named-unstackables", "auto-named-unstackables-help"):
        assert control not in page.attrs


def test_merged_continuous_access_has_no_experimental_control() -> None:
    page = markup(WEB / "tasks.html")
    assert "auto-continuous-container-access" not in page.attrs
    assert "auto-continuous-access-help" not in page.attrs


def test_merged_tight_container_approach_has_no_experimental_control() -> None:
    page = markup(WEB / "tasks.html")
    assert "auto-tight-container-approach" not in page.attrs
    assert "auto-tight-approach-help" not in page.attrs


def test_merged_mixed_loose_refill_has_no_experimental_control() -> None:
    page = markup(WEB / "tasks.html")
    assert "auto-mixed-loose-refill" not in page.attrs
    assert "auto-mixed-loose-refill-help" not in page.attrs


def test_total_overflow_packing_is_a_regular_remainder_setting() -> None:
    page = markup(WEB / "tasks.html")
    control = "auto-overflow-packing-enabled"
    assert "auto-remainder-settings" in page.parents[control]
    assert "auto-experiments-body" not in page.parents[control]
    assert page.attrs[control]["role"] == "switch"
    assert "checked" not in page.attrs[control]
    assert page.attrs[control]["aria-describedby"] == "auto-overflow-packing-help"


def test_merged_eating_guard_has_no_experimental_controls() -> None:
    page = markup(WEB / "tasks.html")
    for control in ("auto-eat-experiments", "auto-eat-world-use-guard",
                    "auto-eat-experiment-active"):
        assert control not in page.attrs
    assert page.order.index("auto-eat-prefer-inventory") < page.order.index("delete-auto-eat")


def test_classification_experiments_are_removed_and_pickup_packing_remains_in_the_footer() -> None:
    page = markup(WEB / "tasks.html")
    for removed in ("auto-classification-baseline", "auto-full-handoff", "auto-partial-demand",
                    "auto-empty-settlement", "auto-same-category-batching"):
        assert removed not in page.attrs
    for control in ("auto-cache-packing-enabled", "auto-cache-mode", "auto-cache-threshold"):
        assert page.order.count(control) == 1
        assert "auto-experiments-body" in page.parents[control]
    for control in ("auto-detection-point", "auto-cache-location",
                    "robot-warehouse-enabled", "auto-follow-up-enabled"):
        assert "auto-experiments-body" not in page.parents[control]


def test_runnable_template_places_experiments_last_with_an_independent_disclosure() -> None:
    page = markup(ROOT / "docs/ui/settings-standard.html")
    assert page.order.index("sample-maximum") < page.order.index("sample-experiments")
    assert "sample-experiments-detail" in page.parents["sample-experiment-option"]
    assert page.attrs["sample-experiments-expand"]["aria-expanded"] == "false"
    assert page.attrs["sample-experiments-expand"]["aria-controls"] == "sample-experiments-detail"
    assert "template-saved-list" in page.parents["sample-experiments"]
    assert "hidden" not in page.attrs["sample-experiments"]
    assert "inert" not in page.attrs["sample-experiments"]
    assert "hidden" in page.attrs["sample-experiments-detail"]
    assert "hidden" not in page.attrs["sample-experiment-option-row"]
    assert "inert" not in page.attrs["sample-experiment-option-row"]
    assert "disabled" in page.attrs["sample-experiment-option"]
    assert "checked" not in page.attrs["sample-experiment-option"]
    assert "hidden" in page.attrs["sample-experiment-active"]
    assert "sample-experiments" not in page.parents["sample-enabled"]


def test_coordinate_page_and_template_debug_mode_markup_and_switch_css() -> None:
    tasks_html = (WEB / "tasks.html").read_text(encoding="utf-8")
    assert "<span>实验性模式</span>" in tasks_html
    assert "<span>调试模式</span>" not in tasks_html

    coord_html = (WEB / "coordinates.html").read_text(encoding="utf-8")
    assert "<span>实验性模式</span>" in coord_html
    assert "<span>调试模式</span>" not in coord_html
    coord = markup(WEB / "coordinates.html")
    assert coord.attrs["task-debug-mode"]["role"] == "switch"
    assert "settings-switch" in (coord.attrs["task-debug-mode"].get("class") or "")
    assert coord.attrs["task-debug-mode"].get("data-storage-key") == (
        "stowling.coordinateExperimentalMode"
    )
    assert coord.order.index("category-bindings") < coord.order.index("category-experiments")
    assert coord.order.index("category-experiments") < coord.order.index("delete-coordinate")
    assert "hidden" in coord.attrs["category-experiments"]
    assert "inert" in coord.attrs["category-experiments"]
    assert coord.attrs["category-experiments-toggle"]["aria-expanded"] == "false"
    assert coord.attrs["category-experiments-toggle"]["aria-controls"] == "category-experiments-panel"
    assert "category-experiments-summary" in coord.attrs
    assert "category-experiments-panel" in coord.parents["category-per-item-enabled"]

    css = (WEB / "coordinate-editor.css").read_text(encoding="utf-8")
    assert ':where(.coordinate-shell) input:not([type="checkbox"])' in css

    template_html = (ROOT / "docs/ui/settings-standard.html").read_text(encoding="utf-8")
    assert template_html.count("<span>实验性模式</span>") == 2
    assert "<span>调试模式</span>" not in template_html
    template = markup(ROOT / "docs/ui/settings-standard.html")
    assert template.attrs["coordinate-debug-mode"]["role"] == "switch"
    assert template.order.index("category-bindings") < template.order.index("coordinate-experiments")
    assert template.order.index("coordinate-experiments") < template.order.index("delete-coordinate")
    assert "hidden" in template.attrs["coordinate-experiments"]
    assert "inert" in template.attrs["coordinate-experiments"]
    assert template.attrs["coordinate-experiments-toggle"]["aria-expanded"] == "false"
    assert template.attrs["coordinate-experiments-toggle"]["aria-controls"] == "coordinate-experiments-panel"
    assert "coordinate-experiments-panel" in template.parents["coordinate-experiment-option"]
    assert "hidden" in template.attrs["coordinate-experiment-status"]
