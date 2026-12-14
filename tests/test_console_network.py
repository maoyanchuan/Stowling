from pathlib import Path
from urllib.parse import urlparse

import pytest
from playwright.sync_api import expect, sync_playwright

WEB = Path(__file__).resolve().parents[1] / "src/main/resources/stowling-web"


@pytest.fixture
def console():
    with sync_playwright() as runtime:
        for channel in (None, "msedge", "chrome"):
            try:
                browser = runtime.chromium.launch(channel=channel)
                break
            except Exception:
                continue
        else:
            pytest.skip("Chromium browser required")
        page = browser.new_page(viewport={"width": 1440, "height": 900})
        page.set_default_timeout(5000)
        errors = []
        page.on("pageerror", lambda error: errors.append(str(error)))
        page.add_init_script("""
            window.EventSource = class extends EventTarget {
                constructor(url) { super(); this.url = url; window.stream = this; }
                close() { this.closed = true; }
                push(warehouse) {
                    const data = JSON.stringify({versions: {warehouse, auth: 1}});
                    this.dispatchEvent(new MessageEvent('sync', {data}));
                }
            };
            window.visibility = state => {
                Object.defineProperty(document, 'visibilityState', {value:state, configurable:true});
                document.dispatchEvent(new Event('visibilitychange'));
            };
        """)

        def serve(route):
            path = urlparse(route.request.url).path
            if path == "/v1/status":
                return route.fulfill(json={"state": "IDLE"})
            if path == "/v1/tasks":
                return route.fulfill(json={"revision": "1", "tasks": []})
            if path in ("/v1/auto-eat-tasks", "/v1/auto-classify-tasks"):
                return route.fulfill(json={"revision": "1", "items": []})
            if path == "/v1/player-inventory":
                return route.fulfill(json={
                    "available": True, "lockedSlots": [], "lockSources": {},
                    "slots": [{"index": 0, "key": "stone", "count": 5, "tooltip": ["石头"]}],
                    "items": [{"key": "stone", "name": "石头"}]
                })
            if path.startswith("/v1/"):
                return route.fulfill(json={})
            target = WEB / path.lstrip("/")
            if target.suffix == ".html":
                html = target.read_text(encoding="utf-8").replace("<body data-page", '<body data-web="test" data-page')
                return route.fulfill(body=html, content_type="text/html; charset=utf-8")
            if target.is_file():
                return route.fulfill(path=target)
            route.fulfill(status=404)

        page.route("https://stowling.test/**", serve)
        try:
            yield page
            assert not errors
        finally:
            browser.close()


def test_inventory_resume_paging_and_backpack_navigation(console):
    page = console
    views = []

    def inventory(route):
        view = route.request.headers["x-stowling-view"]
        views.append(view)
        index = int(view.split(":")[3])
        if view.endswith("test%3Astone"):
            return route.fulfill(json={"locations": [{
                "partition": "石材", "loose": 3, "boxCount": 0,
                "container": {"name": "箱", "positions": [{"x": 3, "y": 64, "z": 2}]}
            }]})
        route.fulfill(json={
            "state": "READY", "areas": [], "count": 51, "page": index, "containerCount": 2,
            "full": 0, "partial": 0, "empty": 0, "message": "已更新",
            "rows": [{"name": f"石头{len(views)}", "key": "test:stone", "itemId": "test:stone",
                      "loose": 3, "total": 3, "boxCount": 0, "locationCount": 1}]
        })

    page.route("**/v1/warehouse-inventory", inventory)
    page.goto("https://stowling.test/storage.html")
    page.wait_for_function("window.stream?.url.endsWith('?page=storage')")
    page.evaluate("""() => {
        window.initialDocument = document;
        stream.push(1);
        stream.push(2);
        visibility('hidden');
    }""")
    assert page.evaluate("stream.closed")
    assert views == ["inventory:::0:"]
    page.evaluate("visibility('visible')")
    expect(page.locator(".warehouse-item")).to_contain_text("石头2")
    page.locator("#inventory-next").click()
    expect(page.locator("#inventory-page")).to_contain_text("第 2 / 2 页")
    assert views[-1] == "inventory:::1:"
    page.locator(".warehouse-item summary").click()
    expect(page.locator(".warehouse-locations")).to_contain_text("3, 64, 2")
    assert views[-1] == "inventory:::1:test%3Astone"
    page.evaluate("""() => {
        const original = window.fetch;
        window.fetch = (url, opts) => url === '/v1/slow'
            ? new Promise((_, reject) => opts.signal.addEventListener('abort', () => reject(opts.signal.reason)))
            : original(url, opts);
        Stowling.request('/v1/slow').catch(error => {
            window.cancelCode = error.code;
            Stowling.handleError(error, '读取失败');
        });
    }""")
    page.locator('.workspace-nav-link[data-page="backpack"]').click()
    page.locator('.backpack-item[aria-label*="石头"]').hover()
    expect(page.locator("#backpack-tooltip")).to_contain_text("石头")
    assert page.evaluate("initialDocument === document && cancelCode === 'page_left'")
    expect(page.locator("#toast-region")).to_be_empty()
    page.go_back()
    expect(page.locator("#inventory-page")).to_contain_text("第 1 / 2 页")
    expect(page.locator("#backpack-tooltip")).to_have_count(0)


def test_task_navigation_shares_directory_and_releases_previous_page(console):
    page = console
    views = []

    def directory(route):
        views.append(route.request.headers.get("x-stowling-view"))
        route.fulfill(json={"revision": "1", "coordinates": [], "categoryZones": [],
                            "regions": [], "catalog": {"folders": [], "order": [], "placements": {}}})

    page.route("**/v1/coordinate-resources", directory)
    page.goto("https://stowling.test/index.html")
    page.evaluate("""() => {
        window.initialDocument = document;
        document.querySelector('.workspace-nav-link[data-page="tasks"]').click();
        document.querySelector('.workspace-nav-link[data-page="backpack"]').click();
    }""")
    page.wait_for_function("window.stream?.url.endsWith('?page=backpack') && !stream.closed")
    assert views == []
    for _ in range(2):
        page.locator('.workspace-nav-link[data-page="tasks"]').click()
        page.wait_for_function("window.stream?.url.endsWith('?page=tasks') && !stream.closed")
        expect(page.locator("#toast-region")).to_be_empty()
        page.locator('.workspace-nav-link[data-page="dashboard"]').click()
        page.wait_for_function("window.stream?.url.endsWith('?page=dashboard') && !stream.closed")
    assert page.evaluate("initialDocument === document")
    assert views == ["picker", "picker"]


def test_zone_copy_after_folder_change(console):
    page = console
    views = []
    bounds = dict(firstX=1, firstY=64, firstZ=2, secondX=3, secondY=64, secondZ=2)
    zone = {"id": "z", "name": "石材", "bindings": [{
        "markerArea": bounds, "storageArea": bounds, "ruleId": "DIRECT_BLOCK_ID"
    }]}
    catalog = {"folders": [], "placements": {}, "order": []}

    def directory(route):
        view = route.request.headers["x-stowling-view"]
        views.append(view)
        item = {"id": "z", "name": "石材", "summary": True} if view == "library" else zone
        route.fulfill(json={"revision": str(len(catalog["folders"])), "catalog": catalog,
                            "categoryZones": [item], "regions": [], "coordinates": []})

    def folder(route):
        catalog["folders"].append({"id": "f", "name": "新建"})
        route.fulfill(json={"revision": "1"})

    page.route("**/v1/coordinate-resources", directory)
    page.route("**/v1/coordinate-folders", folder)
    page.goto("https://stowling.test/coordinates.html")
    expect(page.locator("#coordinate-name")).to_have_value("石材")
    page.locator("#add-folder").click()
    page.locator("#folder-name").fill("新建")
    page.locator("#folder-name").press("Enter")
    expect(page.locator("#folder-form")).to_be_hidden()
    page.locator("#duplicate-coordinate").click()
    expect(page.locator("#coordinate-name")).to_have_value("石材 副本")
    expect(page.locator("#editor-content")).to_be_visible()
    assert views == ["library", "zone:z", "library"]
