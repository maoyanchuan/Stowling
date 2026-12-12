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


def test_task_page_omits_retired_controls() -> None:
    tasks_html = (WEB / "tasks.html").read_text(encoding="utf-8")
    page = markup(WEB / "tasks.html")
    assert "auto-classification-on-demand-hand" not in page.attrs

    assert "runtime-experiments" not in page.attrs
    assert "runtime-experiment-badge" not in page.attrs

    for removed in (
        "refresh-food-safe-pause-row", "refresh-food-safe-pause",
        "refresh-error-skip-row", "refresh-error-skip",
        "refresh-failure-cooldown-row", "refresh-failure-cooldown",
        "auto-eat-experiments-settings", "auto-eat-experiments-toggle",
        "auto-eat-experiments-body", "auto-eat-error-skip-row", "auto-eat-error-skip",
        "auto-eat-failure-cooldown-row", "auto-eat-failure-cooldown",
        "auto-eat-prefer-inventory", "auto-eat-storage-experiments",
        "material-experiments-settings", "material-experiments-toggle",
        "material-experiments-body", "material-error-skip-row", "material-error-skip",
        "material-failure-cooldown-row", "material-failure-cooldown",
        "move-experiments-settings", "move-experiments-toggle",
        "move-experiments-body", "move-error-skip-row", "move-error-skip",
        "move-failure-cooldown-row", "move-failure-cooldown",
        "auto-error-skip-row", "auto-error-skip",
        "auto-failure-cooldown-row", "auto-failure-cooldown",
        "auto-shulker-site-recovery-check-row", "auto-shulker-site-recovery-check",
        "auto-pickup-full-inventory-open-fallback-row",
        "auto-pickup-full-inventory-open-fallback",
        "auto-pickup-full-inventory-open-fallback-help",
        "auto-cache-hand-reselect",
        "auto-cache-hand-reselect-title",
        "auto-cache-hand-reselect-help",
    ):
        assert removed not in page.attrs
    assert page.order.index("move-queue-note") < page.order.index("delete-move-task")
    assert page.order.index("material-storage-settings") < page.order.index("delete-material-task")
    assert page.order.index("auto-eat-refill-count") < page.order.index("delete-auto-eat")
    assert "auto-experimental-tag" not in tasks_html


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
                    "auto-eat-experiment-active", "auto-eat-storage-experiments",
                    "auto-eat-prefer-inventory"):
        assert control not in page.attrs
    assert page.order.index("auto-eat-refill-count") < page.order.index("delete-auto-eat")


def test_merged_classification_controls_are_absent_from_the_task_form() -> None:
    page = markup(WEB / "tasks.html")
    for removed in ("auto-placement-entities", "auto-classification-baseline", "auto-full-handoff",
                    "auto-partial-demand", "auto-empty-settlement", "auto-same-category-batching"):
        assert removed not in page.attrs


def test_coordinate_page_scan_controls_and_input_styles() -> None:
    coord_html = (WEB / "coordinates.html").read_text(encoding="utf-8")
    assert "classification-per-item-loose-packing" not in coord_html
    assert "scan-skip-empty-marker-groups" not in coord_html
    assert "scan-role-slot-recognition" not in coord_html
    assert "scan-refresh-markers-with-template" not in coord_html
    assert "scan-preserve-stations-on-rescan" not in coord_html
    assert "实验性设置" not in coord_html
    coord = markup(WEB / "coordinates.html")
    assert "category-scan-panel" in coord.parents["category-scan-marker-refresh-row"]
    for removed in ("category-experiments", "category-experiments-toggle",
                    "category-experiments-panel", "category-experiments-summary",
                    "category-per-item-enabled", "category-experiment-status",
                    "coordinate-experiments", "coordinate-experiments-toggle",
                    "coordinate-experiments-panel", "coordinate-experiments-summary",
                    "coordinate-experiment-status",
                    "category-scan-preserve-stations", "category-scan-preserve-stations-row",
                    "category-scan-refresh-markers", "category-scan-refresh-markers-row",
                    "category-scan-skip-empty",
                    "category-scan-skip-empty-row", "category-scan-role-slot",
                    "category-scan-role-slot-row"):
        assert removed not in coord.attrs

    css = (WEB / "coordinate-editor.css").read_text(encoding="utf-8")
    assert ':where(.coordinate-shell) input:not([type="checkbox"])' in css
