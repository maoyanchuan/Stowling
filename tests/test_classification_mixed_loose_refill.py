import json
import shutil
import subprocess
from html.parser import HTMLParser
from pathlib import Path
from typing import Any

import pytest


ROOT = Path(__file__).resolve().parents[1]
WEB = ROOT / "src" / "main" / "resources" / "stowling-web"
NODE = shutil.which("node")


class MarkupTree(HTMLParser):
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
        if tag not in {
            "area", "base", "br", "col", "embed", "hr", "img", "input", "link",
            "meta", "param", "source", "track", "wbr",
        }:
            self.stack.append((tag, identity))

    def handle_endtag(self, tag: str) -> None:
        for index in range(len(self.stack) - 1, -1, -1):
            if self.stack[index][0] == tag:
                del self.stack[index:]
                return


def parse_html(path: Path) -> MarkupTree:
    parsed = MarkupTree()
    parsed.feed(path.read_text(encoding="utf-8"))
    return parsed


def run_node(files: list[Path], expression: str) -> Any:
    assert NODE is not None
    runner = r"""
const fs = require("node:fs");
const vm = require("node:vm");
const args = process.argv.slice(1);
const expr = args.pop();
globalThis.window = {};
for (const file of args) {
  vm.runInThisContext(fs.readFileSync(file, "utf8"), { filename: file });
}
const result = vm.runInThisContext(`(${expr})`);
process.stdout.write(JSON.stringify(result));
"""
    completed = subprocess.run(
        [NODE, "-e", runner, *[str(file) for file in files], expression],
        check=True,
        capture_output=True,
        encoding="utf-8",
        text=True,
    )
    return json.loads(completed.stdout)


def test_task_page_places_mixed_loose_refill_in_experimental_submenu() -> None:
    page = parse_html(WEB / "tasks.html")
    control = "auto-mixed-loose-refill"
    assert "auto-experiments-body" in page.parents[control]
    assert page.attrs[control]["role"] == "switch"
    assert "checked" not in page.attrs[control]
    assert page.attrs[control]["aria-describedby"] == "auto-mixed-loose-refill-help"


def test_coordinate_page_places_mixed_refill_switches_below_bulk_ratio() -> None:
    html_text = (WEB / "coordinates.html").read_text(encoding="utf-8")
    page = parse_html(WEB / "coordinates.html")
    assert page.order.index("category-bulk-ratio-row") < page.order.index("category-refill-loose-row")
    assert page.order.index("category-refill-loose-row") < page.order.index("category-refill-full-row")
    assert page.order.index("category-refill-full-row") < page.order.index("category-no-cache-row")
    assert page.attrs["category-refill-loose"]["role"] == "switch"
    assert page.attrs["category-refill-full"]["role"] == "switch"
    assert "checked" not in page.attrs["category-refill-loose"]
    assert "checked" not in page.attrs["category-refill-full"]
    assert "需在分类任务实验性设置中启用" in html_text


def test_dashboard_page_has_anomaly_list_and_clear_all_button() -> None:
    page = parse_html(WEB / "index.html")
    assert "dashboard-anomalies" in page.attrs
    assert "anomaly-count" in page.attrs
    assert "clear-all-anomalies" in page.attrs
    assert "hidden" in page.attrs["clear-all-anomalies"]


@pytest.mark.skipif(NODE is None, reason="Node.js is required")
def test_auto_classify_model_round_trips_mixed_loose_refill_only_for_classification() -> None:
    result = run_node(
        [WEB / "auto-classify-task-model.js"],
        """(() => {
            const model = window.StowlingAutoClassifyTaskModel;
            const resources = {
                coordinates: [{id: "pt"}],
                regions: [{id: "cache"}],
                categoryZones: [{id: "zone"}]
            };
            const defaultDraft = model.newDraft("CLASSIFICATION");
            const enabledDraft = {
                ...defaultDraft,
                cacheLocationRef: "region:cache",
                classificationAreas: [{categoryZoneId: "zone"}],
                mixedLooseRefillEnabled: true
            };
            const savedClassify = model.payload(enabledDraft, resources);
            const loadedClassify = model.draftFromTask(savedClassify);

            const pickupDraft = {
                ...model.newDraft("PICKUP"),
                coordinateId: "pt",
                cacheLocationRef: "region:cache",
                mixedLooseRefillEnabled: true
            };
            const savedPickup = model.payload(pickupDraft, resources);
            const loadedPickup = model.draftFromTask(savedPickup);

            return {
                defaultVal: defaultDraft.mixedLooseRefillEnabled,
                savedClassify: savedClassify.mixedLooseRefillEnabled,
                loadedClassify: loadedClassify.mixedLooseRefillEnabled,
                savedPickup: savedPickup.mixedLooseRefillEnabled,
                loadedPickup: loadedPickup.mixedLooseRefillEnabled
            };
        })()""",
    )
    assert result == {
        "defaultVal": False,
        "savedClassify": True,
        "loadedClassify": True,
        "savedPickup": False,
        "loadedPickup": False,
    }


@pytest.mark.skipif(NODE is None, reason="Node.js is required")
def test_coordinate_model_persists_refill_switches_and_effective_storage_policy() -> None:
    result = run_node(
        [WEB / "category-zone-model.js", WEB / "coordinate-editor-model.js"],
        """(() => {
            const Editor = window.StowlingCoordinateEditorModel;
            const resource = {
                id: "z1",
                name: "全物品B",
                kind: "category-zone",
                setupMode: "manual",
                overallRegion: {first: {x: 0, y: 64, z: 0}, second: {x: 1, y: 64, z: 0}},
                bindings: [{
                    id: "b1",
                    name: "组 1",
                    markerRegion: {first: {x: 0, y: 64, z: 0}, second: {x: 0, y: 64, z: 0}},
                    storageRegion: {first: {x: 1, y: 64, z: 0}, second: {x: 1, y: 64, z: 0}},
                    optionsEnabled: false,
                    categoryOptions: null
                }],
                categoryOptions: {
                    scopeMode: "selection",
                    recognitionMode: "marker",
                    storageMethod: "mixed",
                    bulkStacks: 27,
                    refillLoose: true,
                    refillLooseFullBoxes: true,
                    noCacheLocation: "inside-box",
                    cacheDestination: ""
                }
            };
            const saved = Editor.payload(resource);
            const serverZone = {
                id: "z1",
                name: saved.name,
                categoryOptions: saved.categoryOptions,
                overallArea: saved.overallArea,
                bindings: saved.bindings.map(b => ({
                    ...b,
                    markerArea: {
                        firstX: b.markerFirstX, firstY: b.markerFirstY, firstZ: b.markerFirstZ,
                        secondX: b.markerSecondX, secondY: b.markerSecondY, secondZ: b.markerSecondZ
                    },
                    storageArea: {
                        firstX: b.storageFirstX, firstY: b.storageFirstY, firstZ: b.storageFirstZ,
                        secondX: b.storageSecondX, secondY: b.storageSecondY, secondZ: b.storageSecondZ
                    }
                }))
            };
            const reloaded = Editor.resources({
                coordinates: [],
                regions: [],
                categoryZones: [serverZone]
            })[0];

            const nonMixed = Editor.payload({
                ...resource,
                categoryOptions: {...resource.categoryOptions, storageMethod: "box"}
            });
            return {
                savedPolicyRefill: saved.bindings[0].storagePolicy.refillLoose,
                savedPolicyFull: saved.bindings[0].storagePolicy.refillLooseFullBoxes,
                reloadedRefill: reloaded.categoryOptions.refillLoose,
                reloadedFull: reloaded.categoryOptions.refillLooseFullBoxes,
                nonMixedPolicyRefill: nonMixed.bindings[0].storagePolicy.refillLoose,
                nonMixedDraftRefill: nonMixed.categoryOptions.refillLoose,
                nonMixedDraftFull: nonMixed.categoryOptions.refillLooseFullBoxes
            };
        })()""",
    )
    assert result == {
        "savedPolicyRefill": True,
        "savedPolicyFull": True,
        "reloadedRefill": True,
        "reloadedFull": True,
        "nonMixedPolicyRefill": False,
        "nonMixedDraftRefill": True,
        "nonMixedDraftFull": True,
    }
