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


def test_bottom_experiment_menus_are_collapsed_and_hidden_by_default() -> None:
    tasks_html = (WEB / "tasks.html").read_text(encoding="utf-8")
    page = markup(WEB / "tasks.html")
    assert page.order.index("auto-cleanup-settings") < page.order.index(
        "auto-experiments-settings"
    ) < page.order.index("delete-auto-task")
    assert "hidden" in page.attrs["auto-experiments-settings"]
    assert "inert" in page.attrs["auto-experiments-settings"]
    assert page.attrs["auto-experiments-toggle"]["aria-expanded"] == "false"
    assert "hidden" in page.attrs["auto-experiments-body"]
    assert "inert" in page.attrs["auto-experiments-body"]
    assert "auto-experiments-body" in page.parents["auto-packing-settings"]

    assert page.order.index("refresh-interval-field") < page.order.index(
        "refresh-experiments-settings"
    ) < page.order.index("delete-refresh-task")
    assert "hidden" in page.attrs["refresh-experiments-settings"]
    assert "inert" in page.attrs["refresh-experiments-settings"]
    assert page.attrs["refresh-experiments-toggle"]["aria-expanded"] == "false"
    assert "hidden" in page.attrs["refresh-experiments-body"]
    assert "inert" in page.attrs["refresh-experiments-body"]
    for row in ("refresh-multi-area-sequence-row", "refresh-food-safe-pause-row",
                "refresh-error-skip-row"):
        assert "refresh-experiments-body" in page.parents[row]
    assert "auto-experiments-body" in page.parents["auto-error-skip-row"]
    assert "auto-experiments-body" in page.parents["auto-pickup-full-inventory-open-fallback-row"]
    assert "task-experiment-row" in (
        page.attrs["auto-pickup-full-inventory-open-fallback-row"].get("class") or ""
    ).split()
    assert "hidden" in page.attrs["auto-pickup-full-inventory-open-fallback-row"]
    assert "inert" in page.attrs["auto-pickup-full-inventory-open-fallback-row"]
    assert page.attrs["auto-pickup-full-inventory-open-fallback"]["role"] == "switch"
    assert "checked" not in page.attrs["auto-pickup-full-inventory-open-fallback"]
    assert page.attrs["auto-pickup-full-inventory-open-fallback"]["aria-describedby"] == (
        "auto-pickup-full-inventory-open-fallback-help"
    )
    assert "auto-experiments-body" in page.parents["auto-shulker-site-recovery-check-row"]
    assert "task-experiment-row" in (
        page.attrs["auto-shulker-site-recovery-check-row"].get("class") or ""
    ).split()
    assert "hidden" in page.attrs["auto-shulker-site-recovery-check-row"]
    assert "inert" in page.attrs["auto-shulker-site-recovery-check-row"]
    assert page.attrs["auto-shulker-site-recovery-check"]["role"] == "switch"
    assert "checked" not in page.attrs["auto-shulker-site-recovery-check"]
    assert page.attrs["auto-shulker-site-recovery-check"]["aria-describedby"] == (
        "auto-shulker-site-recovery-check-help"
    )

    assert "runtime-experiments" not in page.attrs
    assert "runtime-experiment-badge" not in page.attrs

    assert page.order.index("auto-eat-prefer-inventory") < page.order.index(
        "auto-eat-experiments-settings"
    ) < page.order.index("delete-auto-eat")
    assert "hidden" in page.attrs["auto-eat-experiments-settings"]
    assert "inert" in page.attrs["auto-eat-experiments-settings"]
    assert page.attrs["auto-eat-experiments-toggle"]["aria-expanded"] == "false"
    assert "hidden" in page.attrs["auto-eat-experiments-body"]
    assert "inert" in page.attrs["auto-eat-experiments-body"]
    assert "auto-eat-experiments-body" in page.parents["auto-eat-error-skip-row"]

    for removed in ("move-experiments-settings", "move-experiments-toggle",
                    "move-experiments-body", "move-error-skip-row", "move-error-skip",
                    "move-failure-cooldown-row", "move-failure-cooldown",
                    "material-failure-cooldown-row", "material-failure-cooldown"):
        assert removed not in page.attrs
    assert page.order.index("move-priority") < page.order.index("delete-move-task")

    assert page.order.index("material-storage-settings") < page.order.index(
        "material-experiments-settings"
    ) < page.order.index("delete-material-task")
    assert "hidden" in page.attrs["material-experiments-settings"]
    assert "inert" in page.attrs["material-experiments-settings"]
    assert page.attrs["material-experiments-toggle"]["aria-expanded"] == "false"
    assert "hidden" in page.attrs["material-experiments-body"]
    assert "inert" in page.attrs["material-experiments-body"]
    assert "material-experiments-body" in page.parents["material-error-skip-row"]
    for row in ("refresh-multi-area-sequence-row", "refresh-food-safe-pause-row",
                "refresh-error-skip-row", "material-error-skip-row",
                "auto-eat-error-skip-row", "auto-error-skip-row"):
        assert "task-experiment-row" in (page.attrs[row].get("class") or "").split()
    for prefix in ("refresh", "auto-eat", "auto"):
        for option in ("error-skip", "failure-cooldown"):
            row = f"{prefix}-{option}-row"
            assert f"{prefix}-experiments-body" in page.parents[row]
            assert "task-experiment-row" in page.attrs[row]["class"].split()
    assert "auto-experimental-tag" not in tasks_html
    assert tasks_html.count("实验性设置") >= 10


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
    assert "auto-packing-settings" not in page.parents[control]
    assert page.attrs[control]["role"] == "switch"
    assert "checked" not in page.attrs[control]
    assert page.attrs[control]["aria-describedby"] == "auto-overflow-packing-help"


def test_merged_eating_guard_has_no_experimental_controls() -> None:
    page = markup(WEB / "tasks.html")
    for control in ("auto-eat-experiments", "auto-eat-world-use-guard",
                    "auto-eat-experiment-active"):
        assert control not in page.attrs
    assert page.order.index("auto-eat-prefer-inventory") < page.order.index("delete-auto-eat")


def test_pickup_packing_stays_in_submenu_and_merged_classification_controls_are_removed() -> None:
    page = markup(WEB / "tasks.html")
    for removed in ("auto-placement-entities", "auto-classification-baseline", "auto-full-handoff",
                    "auto-partial-demand", "auto-empty-settlement", "auto-same-category-batching"):
        assert removed not in page.attrs
    for control in ("auto-cache-packing-enabled", "auto-cache-mode", "auto-cache-threshold"):
        assert page.order.count(control) == 1
        assert "auto-packing-settings" in page.parents[control]
        assert "auto-experiments-body" in page.parents[control]
    for control in ("auto-detection-point", "auto-cache-location",
                    "robot-warehouse-enabled", "auto-follow-up-enabled",
                    "auto-overflow-packing-enabled"):
        assert "auto-experiments-settings" not in page.parents[control]


def test_runnable_template_hides_bottom_experiment_submenu_until_top_right_mode_is_enabled() -> None:
    template_html = (ROOT / "docs/ui/settings-standard.html").read_text(encoding="utf-8")
    page = markup(ROOT / "docs/ui/settings-standard.html")
    assert page.order.index("sample-maximum") < page.order.index("sample-experiments")
    assert "hidden" in page.attrs["sample-experiments"]
    assert "inert" in page.attrs["sample-experiments"]
    assert page.attrs["sample-experiments-expand"]["aria-expanded"] == "false"
    assert page.attrs["sample-experiments-expand"]["aria-controls"] == "sample-experiments-detail"
    assert "hidden" in page.attrs["sample-experiments-detail"]
    assert "inert" in page.attrs["sample-experiments-detail"]
    assert "sample-experiments-detail" in page.parents["sample-experiment-option-row"]
    assert "sample-experiment-option-row" in page.parents["sample-experiment-option"]
    assert "template-saved-list" in page.parents["sample-experiments"]
    assert "disabled" not in page.attrs["sample-experiment-option"]
    assert "checked" not in page.attrs["sample-experiment-option"]
    assert "hidden" in page.attrs["sample-experiment-active"]
    assert "sample-experiments" not in page.parents["sample-enabled"]
    assert "实验性设置" in template_html


def test_coordinate_page_and_template_debug_mode_markup_and_switch_css() -> None:
    tasks_html = (WEB / "tasks.html").read_text(encoding="utf-8")
    assert "<span>实验性模式</span>" in tasks_html
    assert "<span>调试模式</span>" not in tasks_html

    coord_html = (WEB / "coordinates.html").read_text(encoding="utf-8")
    assert "<span>实验性模式</span>" in coord_html
    assert "<span>调试模式</span>" not in coord_html
    assert "classification-per-item-loose-packing" not in coord_html
    assert "scan-skip-empty-marker-groups" not in coord_html
    assert "实验性设置" not in coord_html
    coord = markup(WEB / "coordinates.html")
    assert coord.attrs["task-debug-mode"]["role"] == "switch"
    assert "settings-switch" in (coord.attrs["task-debug-mode"].get("class") or "")
    assert coord.attrs["task-debug-mode"].get("data-storage-key") == (
        "stowling.coordinateExperimentalMode"
    )
    for removed in ("category-experiments", "category-experiments-toggle",
                    "category-experiments-panel", "category-experiments-summary",
                    "category-per-item-enabled", "category-experiment-status",
                    "coordinate-experiments", "coordinate-experiments-toggle",
                    "coordinate-experiments-panel", "coordinate-experiments-summary",
                    "coordinate-experiment-status", "category-scan-skip-empty",
                    "category-scan-skip-empty-row"):
        assert removed not in coord.attrs

    css = (WEB / "coordinate-editor.css").read_text(encoding="utf-8")
    assert ':where(.coordinate-shell) input:not([type="checkbox"])' in css

    template_html = (ROOT / "docs/ui/settings-standard.html").read_text(encoding="utf-8")
    assert template_html.count("<span>实验性模式</span>") == 2
    assert "<span>调试模式</span>" not in template_html
    template = markup(ROOT / "docs/ui/settings-standard.html")
    assert template.attrs["coordinate-debug-mode"]["role"] == "switch"
    assert "hidden" in template.attrs["coordinate-experiments"]
    assert "inert" in template.attrs["coordinate-experiments"]
    assert template.attrs["coordinate-experiments-toggle"]["aria-expanded"] == "false"
    assert "hidden" in template.attrs["coordinate-experiments-panel"]
    assert "inert" in template.attrs["coordinate-experiments-panel"]
    assert "coordinate-experiments-panel" in template.parents["coordinate-experiment-option-row"]
    assert "coordinate-experiment-option-row" in template.parents["coordinate-experiment-option"]
    assert "hidden" in template.attrs["coordinate-experiment-status"]
