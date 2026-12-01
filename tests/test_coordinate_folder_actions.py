from collections.abc import Iterator
from pathlib import Path
from typing import Any
from urllib.parse import urlparse

import pytest


ROOT = Path(__file__).resolve().parents[1]
WEB = ROOT / "src/main/resources/stowling-web"
TEMPLATE = ROOT / "docs/ui/settings-standard.html"

MOCK_COMMON = """
(() => {
    const handlers = [];
    let revision = 0;
    const requests = [];
    const state = {
        revision: 'r0',
        coordinates: [
            {id: 'home', name: '主城', x: 0, y: 64, z: 0, radius: 3},
            {id: 'nether', name: '下界入口', x: 12, y: 70, z: -8, radius: 2}
        ],
        regions: [],
        categoryZones: [],
        catalog: {
            folders: [{id: 'folder-1', name: '常用位置'}],
            warehouses: [],
            placements: {'coordinate:home': 'folder-1'},
            order: ['folder:folder-1', 'coordinate:home', 'coordinate:nether']
        },
        references: {}
    };
    window.__folderRequests = requests;
    const copy = value => structuredClone(value);
    window.confirm = () => true;
    window.Stowling = {
        isConnected: () => true,
        bindCoordinateInputs() {},
        onConnected(handler) { handlers.push(handler); },
        handleError(error) { window.__editorError = error.message; },
        mountPage() {
            document.querySelector('#workspace').setAttribute('aria-hidden', 'false');
            document.querySelector('#connection-shell').hidden = true;
            Promise.all(handlers.map(handler => handler())).then(() => {
                window.__editorConnected = true;
            });
        },
        async request(path, options = {}) {
            if (path === '/v1/coordinate-resources') return copy(state);
            const method = options.method || 'GET';
            const body = options.body ? JSON.parse(options.body) : {};
            requests.push({path, method, body});
            if (path === '/v1/coordinate-folders' && method === 'POST') {
                const id = 'folder-' + (++revision + 1);
                state.catalog.folders.push({id, name: body.name});
                state.catalog.order.push('folder:' + id);
            } else if (path.startsWith('/v1/coordinate-folders/')) {
                const id = decodeURIComponent(path.split('/').pop());
                if (method === 'PUT') {
                    const folder = state.catalog.folders.find(item => item.id === id);
                    if (folder) folder.name = body.name;
                } else if (method === 'DELETE') {
                    state.catalog.folders = state.catalog.folders.filter(item => item.id !== id);
                    for (const [ref, folderId] of Object.entries(state.catalog.placements)) {
                        if (folderId === id) delete state.catalog.placements[ref];
                    }
                    state.catalog.order = state.catalog.order.filter(ref => ref !== 'folder:' + id);
                }
            }
            state.revision = 'r' + ++revision;
            return copy(state);
        }
    };
})();
"""


def launch_browser(runtime: Any) -> Any:
    try:
        return runtime.chromium.launch()
    except Exception:
        for channel in ("msedge", "chrome"):
            try:
                return runtime.chromium.launch(channel=channel)
            except Exception:
                continue
        pytest.skip("Playwright Chromium browser is required")


@pytest.fixture
def formal_page() -> Iterator[Any]:
    playwright = pytest.importorskip("playwright.sync_api")
    with playwright.sync_playwright() as runtime:
        browser = launch_browser(runtime)
        page = browser.new_page(viewport={"width": 1280, "height": 900})
        page.emulate_media(reduced_motion="reduce")
        errors: list[str] = []
        page.on("pageerror", lambda error: errors.append(str(error)))

        def serve(route: Any) -> None:
            name = urlparse(route.request.url).path.removeprefix("/")
            if name == "common.js":
                route.fulfill(body=MOCK_COMMON, content_type="text/javascript")
                return
            file = WEB / name
            if not file.is_file():
                route.fulfill(status=404)
                return
            content_type = {".html": "text/html", ".css": "text/css", ".js": "text/javascript"}
            route.fulfill(
                body=file.read_bytes(),
                content_type=content_type.get(file.suffix, "application/octet-stream"),
            )

        page.route("https://stowling.test/**", serve)
        page.goto("https://stowling.test/coordinates.html")
        page.wait_for_function("window.__editorConnected === true")
        yield page
        assert errors == []
        browser.close()


@pytest.fixture
def template_page() -> Iterator[Any]:
    playwright = pytest.importorskip("playwright.sync_api")
    with playwright.sync_playwright() as runtime:
        browser = launch_browser(runtime)
        page = browser.new_page(viewport={"width": 1280, "height": 900})
        page.emulate_media(reduced_motion="reduce")
        errors: list[str] = []
        page.on("pageerror", lambda error: errors.append(str(error)))
        page.goto(TEMPLATE.as_uri() + "#coordinates")
        yield page
        assert errors == []
        browser.close()


def test_formal_coordinate_folder_menu_renames_and_deletes_via_api(formal_page: Any) -> None:
    page = formal_page
    page.locator("#coordinate-name").fill("未保存草稿")

    row = page.locator(".coordinate-folder-row").first
    row.hover()
    row.locator(".coordinate-folder-more").click()
    menu = page.locator("#folder-context-menu")
    assert menu.is_visible()

    menu.locator('[data-folder-action="rename"]').click()
    rename_input = page.locator(".coordinate-folder-rename-input")
    assert rename_input.is_visible()
    rename_input.fill("主世界常用")
    rename_input.press("Enter")
    page.wait_for_function(
        "document.querySelector('.coordinate-folder-header strong')?.textContent === '主世界常用'"
    )
    assert page.locator("#coordinate-name").input_value() == "未保存草稿"

    page.locator(".coordinate-folder-row").first.click(button="right")
    assert menu.is_visible()
    menu.locator('[data-folder-action="rename"]').click()
    page.locator(".coordinate-folder-rename-input").fill("已取消的名称")
    page.locator(".coordinate-folder-rename-input").press("Escape")
    assert page.locator(".coordinate-folder-header strong").first.inner_text() == "主世界常用"

    page.locator(".coordinate-folder-row").first.click(button="right")
    assert menu.is_visible()
    menu.locator('[data-folder-action="delete"]').click()
    page.wait_for_function("document.querySelectorAll('.coordinate-folder').length === 0")
    assert page.locator(".coordinate-root-list .coordinate-item").count() == 2
    assert page.locator("#coordinate-name").input_value() == "未保存草稿"
    assert page.locator("#library-footer").inner_text() == "2 个资源 · 0 个文件夹"

    requests = page.evaluate("window.__folderRequests")
    assert requests == [
        {
            "path": "/v1/coordinate-folders/folder-1",
            "method": "PUT",
            "body": {"name": "主世界常用", "revision": "r0"},
        },
        {
            "path": "/v1/coordinate-folders/folder-1",
            "method": "DELETE",
            "body": {"revision": "r1"},
        },
    ]


def test_template_folder_menu_renames_and_deletes_without_losing_draft(
    template_page: Any,
) -> None:
    page = template_page
    page.locator("#coordinate-name").fill("模板未保存草稿")

    row = page.locator(".coordinate-folder-row").first
    row.hover()
    row.locator(".coordinate-folder-more").click()
    menu = page.locator("#folder-context-menu")
    assert menu.is_visible()

    menu.locator('[data-folder-action="rename"]').click()
    rename_input = page.locator(".coordinate-folder-rename-input")
    rename_input.fill("常用分组")
    rename_input.press("Enter")
    assert page.locator(".coordinate-folder-header strong").first.inner_text() == "常用分组"
    assert page.locator("#coordinate-name").input_value() == "模板未保存草稿"

    page.locator(".coordinate-folder-row").first.click(button="right")
    assert menu.is_visible()
    menu.locator('[data-folder-action="delete"]').click()
    assert page.locator(".coordinate-folder").count() == 0
    assert page.locator(".coordinate-root-list .coordinate-item").count() == 5
    assert page.locator("#coordinate-name").input_value() == "模板未保存草稿"
