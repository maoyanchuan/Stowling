import json
import shutil
import subprocess
from pathlib import Path
from typing import Any

import pytest


WEB = Path(__file__).resolve().parents[1] / "src/main/resources/stowling-web"
NODE = shutil.which("node")


def _run_model(expression: str) -> Any:
    if NODE is None:
        pytest.skip("Node.js is required")
    runner = r"""
const fs = require("node:fs");
const vm = require("node:vm");
const [webDir, expression] = process.argv.slice(1);
globalThis.window = {};
vm.runInThisContext(fs.readFileSync(webDir + "/category-zone-model.js", "utf8"));
vm.runInThisContext(fs.readFileSync(webDir + "/coordinate-editor-model.js", "utf8"));
process.stdout.write(JSON.stringify(vm.runInThisContext(`(${expression})`)));
"""
    completed = subprocess.run(
        [NODE, "-e", runner, str(WEB), expression],
        check=True,
        capture_output=True,
        text=True,
        encoding="utf-8",
    )
    return json.loads(completed.stdout)


@pytest.mark.parametrize(
    ("storage_enabled", "mode", "expected_enabled"),
    [
        (False, "NORMAL", False),
        (True, "NORMAL", True),
        (True, "BOX_MIXED", True),
        (True, "BOX_PURE", True),
        (None, "NORMAL", False),
        (None, "BOX_MIXED", True),
        (None, "BOX_PURE", True),
    ],
)
def test_coordinate_editor_model_serializes_and_loads_region_storage_mode(
    storage_enabled: bool | None, mode: str, expected_enabled: bool
) -> None:
    enabled_prop = "" if storage_enabled is None else f"storageEnabled: {json.dumps(storage_enabled)},"
    result = _run_model(f"""(() => {{
        const Model = window.StowlingCoordinateEditorModel;
        const loaded = Model.resources({{
            regions: [{{
                id: "r1", name: "溢出大仓",
                firstX: 0, firstY: 64, firstZ: 0,
                secondX: 5, secondY: 66, secondZ: 5,
                {enabled_prop}
                storageMode: {json.dumps(mode)}
            }}],
            coordinates: [], categoryZones: [], catalog: {{}}
        }})[0];
        const saved = Model.payload(loaded);
        const legacyLoaded = Model.resources({{
            regions: [{{
                id: "r2", name: "老区域",
                firstX: 0, firstY: 64, firstZ: 0,
                secondX: 1, secondY: 64, secondZ: 1
            }}],
            coordinates: [], categoryZones: [], catalog: {{}}
        }})[0];
        return {{
            loadedEnabled: loaded.storageEnabled,
            loadedMode: loaded.storageMode,
            savedEnabled: saved.storageEnabled,
            savedMode: saved.storageMode,
            legacyEnabled: legacyLoaded.storageEnabled,
            legacyMode: legacyLoaded.storageMode
        }};
    }})()""")
    assert result == {
        "loadedEnabled": expected_enabled,
        "loadedMode": mode,
        "savedEnabled": expected_enabled,
        "savedMode": mode,
        "legacyEnabled": False,
        "legacyMode": "NORMAL",
    }


def test_coordinate_page_region_storage_mode_dropdown_round_trip() -> None:
    playwright = pytest.importorskip("playwright.sync_api")
    with playwright.sync_playwright() as runtime:
        browser = None
        try:
            browser = runtime.chromium.launch()
        except playwright.Error:
            for channel in ("msedge", "chrome"):
                try:
                    browser = runtime.chromium.launch(channel=channel)
                    break
                except playwright.Error:
                    continue
            if browser is None:
                pytest.skip("Playwright Chromium is required")
        page = browser.new_page(viewport={"width": 1200, "height": 900})
        html = (WEB / "coordinates.html").read_text(encoding="utf-8")
        html = html.replace('<script src="/theme.js" blocking="render"></script>', "")
        state = {
            "revision": "1",
            "region": {
                "id": "r1", "name": "溢出大仓",
                "firstX": 0, "firstY": 64, "firstZ": 0,
                "secondX": 4, "secondY": 66, "secondZ": 4,
                "storageEnabled": False,
                "storageMode": "NORMAL",
            },
        }
        page.route("http://127.0.0.1:41999/**", lambda route: _serve_mock(route, html, state))
        page.goto("http://127.0.0.1:41999/coordinates.html")
        page.locator(".coordinate-item", has_text="溢出大仓").click()
        toggle = page.locator("#region-storage-enabled")
        mode_field = page.locator("#region-storage-mode-field")
        assert not toggle.is_checked()
        assert mode_field.is_hidden()
        assert "普通散装" not in page.locator("#editor-subtitle").inner_text()
        toggle.check()
        assert mode_field.is_visible()
        trigger = page.locator("#region-storage-mode-trigger")
        assert "普通散装" in trigger.inner_text()
        trigger.click()
        page.locator("#region-storage-mode-menu").get_by_role("option", name="盒装储存 · 纯盒").click()
        assert "盒装储存 · 纯盒" in trigger.inner_text()
        page.locator('#coordinate-form button[type="submit"]').click()
        page.wait_for_function("window.__savedRegions.length === 1")
        page.wait_for_function(
            "document.querySelector('#editor-subtitle').textContent.includes('盒装储存 · 纯盒')"
        )
        assert page.evaluate("window.__savedRegions[0].storageEnabled") is True
        assert page.evaluate("window.__savedRegions[0].storageMode") == "BOX_PURE"
        assert "盒装储存 · 纯盒" in page.locator("#editor-subtitle").inner_text()
        toggle.uncheck()
        assert mode_field.is_hidden()
        page.locator('#coordinate-form button[type="submit"]').click()
        page.wait_for_function("window.__savedRegions.length === 2")
        page.wait_for_function(
            "!document.querySelector('#editor-subtitle').textContent.includes('盒装储存')"
        )
        assert page.evaluate("window.__savedRegions[1].storageEnabled") is False
        assert page.evaluate("window.__savedRegions[1].storageMode") == "BOX_PURE"
        assert "盒装储存" not in page.locator("#editor-subtitle").inner_text()
        assert page.evaluate("document.documentElement.scrollWidth <= window.innerWidth")
        browser.close()


def _serve_mock(route: Any, html: str, state: dict[str, Any]) -> None:
    url = route.request.url
    path = url.split("41999", 1)[1].split("?", 1)[0]
    if path == "/coordinates.html":
        injected = html.replace(
            "</head>",
            "<script>window.__savedRegions = [];</script></head>",
        )
        route.fulfill(status=200, content_type="text/html; charset=utf-8", body=injected)
        return
    if path == "/v1/auth/status":
        route.fulfill(status=200, content_type="application/json", body=json.dumps({
            "authenticated": True, "username": "admin", "role": "ADMIN", "permissions": ["*"]
        }))
        return
    if path == "/v1/status":
        route.fulfill(status=200, content_type="application/json", body=json.dumps({
            "connected": True, "inWorld": True, "dimension": "minecraft:overworld"
        }))
        return
    if path == "/v1/coordinate-resources":
        route.fulfill(status=200, content_type="application/json", body=json.dumps({
            "revision": state["revision"],
            "coordinates": [],
            "regions": [state["region"]],
            "categoryZones": [],
            "catalog": {"folders": [], "placements": {}, "order": ["region:r1"], "warehouses": []}
        }))
        return
    if path.startswith("/v1/regions/") and route.request.method == "PUT":
        body = json.loads(route.request.post_data or "{}")
        page = route.request.frame.page
        page.evaluate("b => window.__savedRegions.push(b)", body)
        state["revision"] = str(int(state["revision"]) + 1)
        state["region"] = {
            "id": "r1", "name": body["name"],
            "firstX": body["firstX"], "firstY": body["firstY"], "firstZ": body["firstZ"],
            "secondX": body["secondX"], "secondY": body["secondY"], "secondZ": body["secondZ"],
            "storageEnabled": bool(body.get("storageEnabled", False)),
            "storageMode": body.get("storageMode", "NORMAL"),
        }
        route.fulfill(status=200, content_type="application/json", body=json.dumps({
            "revision": state["revision"],
            "coordinates": [],
            "regions": [state["region"]],
            "categoryZones": [],
            "catalog": {"folders": [], "placements": {}, "order": ["region:r1"], "warehouses": []}
        }))
        return
    file_path = WEB / path.lstrip("/")
    if file_path.is_file():
        ctype = "application/javascript; charset=utf-8" if path.endswith(".js") else (
            "text/css; charset=utf-8" if path.endswith(".css") else "application/octet-stream"
        )
        route.fulfill(status=200, content_type=ctype, body=file_path.read_bytes())
        return
    route.fulfill(status=200, content_type="application/json", body="{}")
