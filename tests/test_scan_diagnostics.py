import json
import shutil
import subprocess
from pathlib import Path
from typing import Any

import pytest

from test_coordinate_binding_options_editor import editor_page
from test_coordinate_scan_editor import scan_mode


WEB = Path(__file__).resolve().parents[1] / "src/main/resources/stowling-web"
NODE = shutil.which("node")
ENTRY = {
    "formatVersion": 1,
    "summary": {
        "id": "scan-a", "operation": "PREVIEW", "state": "PARTIAL",
        "finishedAt": "2026-11-28T10:00:00Z", "elapsedMillis": 18,
        "message": "9 / 10 片有效",
        "area": {
            "firstX": 220, "firstY": -25, "firstZ": -74,
            "secondX": 225, "secondY": -22, "secondZ": -65,
        },
    },
    "versions": {"stowling": "0.1.0-alpha.343"},
    "world": {
        "blocks": [{
            "position": {"x": 222, "y": -24, "z": -73},
            "blockId": "minecraft:stripped_warped_hyphae", "facing": "north",
        }],
        "markers": [{
            "position": {"x": 222, "y": -23, "z": -74},
            "itemId": "minecraft:oak_pressure_plate", "source": "PLACED_ITEM",
        }],
        "attachments": [{
            "position": {"x": 222, "y": -23, "z": -74},
            "anchor": {"x": 222, "y": -24, "z": -74},
        }],
    },
    "stages": [{
        "stage": "MARKER_CANDIDATES",
        "data": {
            "group": 1, "ambiguous": True,
            "selected": [{"anchor": {"x": 222, "y": -24, "z": -74}}],
            "choices": [{
                "anchor": {"x": 222, "y": -24, "z": -74},
                "score": 999999, "slices": [0, 1],
            }],
        },
    }, {
        "stage": "SLICE_RESULTS", "data": [{
            "index": 2, "origin": {"x": 222, "y": -24, "z": -72},
            "reason": "标记同时落入多个组 <img src=x onerror=alert(1)>",
        }],
    }],
    "result": {"bindings": []},
}


@pytest.mark.skipif(NODE is None, reason="Node.js is required")
def test_report_leads_with_failures_and_preserves_raw_evidence() -> None:
    script = """
        global.window = {};
        require(process.argv[1]);
        const entry = JSON.parse(process.argv[2]);
        process.stdout.write(JSON.stringify(window.StowlingScanDiagnostics.output(entry)));
    """
    completed = subprocess.run(
        [str(NODE), "-e", script, str(WEB / "scan-diagnostics.js"), json.dumps(ENTRY)],
        check=True, capture_output=True, encoding="utf-8",
    )
    report = json.loads(completed.stdout)
    summary, raw = report["text"].split("\n完整诊断数据（JSON）\n")
    assert "部分跳过" in summary
    assert "第 3 片  起点 (222, -24, -72)" in summary
    assert "标记同时落入多个组" in summary
    assert json.loads(raw) == ENTRY
    assert "alpha.343" in report["filename"]
    assert report["filename"].endswith(".txt")

    point = {"x": 227, "y": -18, "z": -15}
    area = {"firstX": 227, "firstY": -19, "firstZ": -15,
            "secondX": 227, "secondY": -18, "secondZ": -15}
    scan = {"axis": "Z", "step": 1, "templateIndex": 5, "sliceCount": 40,
            "templates": [{"id": "g", "storageArea": area, "markerArea": area}],
            "markerAnchors": {"g": [point]}}
    entry = {**ENTRY, "result": {"scan": scan}}
    completed = subprocess.run(
        [str(NODE), "-e", script, str(WEB / "scan-diagnostics.js"), json.dumps(entry)],
        check=True, capture_output=True, encoding="utf-8",
    )
    text = json.loads(completed.stdout)["text"]
    assert "展示范围 (227, -19, -15) → (227, -18, -15)" in text
    assert "展示锚点 (227, -18, -15)" in text



def install_history(page: Any, expired: bool = False) -> None:
    page.evaluate("""({entry, expired}) => {
        const original = window.Stowling.request;
        window.detailRequests = [];
        window.Stowling.element = (tag, className = "", text = "") => {
            const node = document.createElement(tag);
            node.className = className;
            node.textContent = text;
            return node;
        };
        window.Stowling.request = async (path, options) => {
            if (path.endsWith("/scan-diagnostics")) return {scans: [entry.summary]};
            if (path.endsWith("/scan-diagnostics/scan-a")) {
                window.detailRequests.push(path);
                if (expired) throw new Error("扫描日志已轮换");
                return entry;
            }
            return original(path, options);
        };
    }""", {"entry": ENTRY, "expired": expired})


@pytest.mark.parametrize("width,theme", [(1440, "green"), (390, "gray")])
def test_history_only_loads_detail_when_exporting(editor_page: Any, width: int, theme: str) -> None:
    page = editor_page
    page.set_viewport_size({"width": width, "height": 1100})
    page.evaluate("theme => document.documentElement.dataset.theme = theme", theme)
    install_history(page)
    scan_mode(page)
    page.locator("#scan-log-toggle").click()
    button = page.get_by_role("button", name="导出 ", exact=False).and_(
        page.locator("#scan-log-history button"))
    button.wait_for(state="visible")
    assert "9 / 10 片有效" in page.locator("#scan-log-history").inner_text()
    assert page.evaluate("window.detailRequests.length") == 0
    assert page.locator("#scan-log-content details, #scan-log-content pre").count() == 0
    with page.expect_download() as event:
        button.click()
    download = event.value
    assert "stowling-scan-log-scan-a" in download.suggested_filename
    report = Path(download.path()).read_text(encoding="utf-8")
    assert json.loads(report.split("完整诊断数据（JSON）\n")[1]) == ENTRY
    assert page.evaluate("window.detailRequests.length") == 1
    page.locator("#scan-log-toggle").click()
    assert page.locator("#scan-log-content").is_hidden()


def test_expired_record_reports_export_error(editor_page: Any) -> None:
    page = editor_page
    install_history(page, expired=True)
    scan_mode(page)
    page.locator("#scan-log-toggle").click()
    page.locator("#scan-log-history button").click()
    page.wait_for_function("document.querySelector('#scan-log-message').textContent.includes('已轮换')")
    assert page.locator("#scan-log-history button").is_enabled()
