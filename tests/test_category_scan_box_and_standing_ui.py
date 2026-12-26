from pathlib import Path
import pytest


WEB = Path(__file__).resolve().parents[1] / "src/main/resources/stowling-web"


def build_mock_common() -> str:
    return (WEB / "common.js").read_text(encoding="utf-8") + """
(() => {
    const handlers = [];
    let revision = 1;
    window.__scanRequests = [];
    window.__lastSavedBody = null;
    window.__consoleErrors = [];
    const copy = value => structuredClone(value);
    const state = {
        revision: 'r1',
        coordinates: [],
        regions: [],
        categoryZones: [
            {
                id: 'zone-scan-1',
                name: '测试分类区',
                dimension: 'minecraft:overworld',
                overallArea: {firstX: 0, firstY: 64, firstZ: 0, secondX: 3, secondY: 67, secondZ: 4},
                categoryOptions: {
                    scopeMode: 'single',
                    recognitionMode: 'marker',
                    storageMethod: 'bulk',
                    bulkStacks: 27,
                    arrangement: 'none',
                    noCacheLocation: 'inside-box',
                    cacheDestination: '',
                    ignoreSupportBlock: false,
                    supportBlock: '',
                    ignoreMarkerPositions: false,
                    ignoredMarkerPositions: [],
                    ignoreRepeatedBlocks: false,
                    multiItemBindingsEnabled: false,
                    multiItemBindings: []
                },
                bindings: [
                    {
                        id: '11111111-1111-4111-8111-111111111111',
                        name: '箱列 1',
                        ruleId: 'DIRECT_BLOCK_ID',
                        markerArea: {firstX: 0, firstY: 65, firstZ: 1, secondX: 0, secondY: 65, secondZ: 1},
                        storageArea: {firstX: 0, firstY: 64, firstZ: 0, secondX: 1, secondY: 64, secondZ: 0},
                        storagePolicy: {mode: 'NORMAL', loosePercent: 50, looseSlots: 27, arrangement: 'none'},
                        standingPlan: {enabled: false, points: []},
                        ignoredMarkerBlockIds: [],
                        containerOverrides: []
                    }
                ],
                expansion: null,
                scan: null
            }
        ],
        catalog: {folders: [], placements: {}, order: ['category-zone:zone-scan-1'], warehouses: []}
    };
    const defaultScan = () => ({
        area: {firstX: 0, firstY: 64, firstZ: 0, secondX: 3, secondY: 67, secondZ: 4},
        dimension: 'minecraft:overworld',
        axis: 'X',
        step: 2,
        templateIndex: 0,
        sliceCount: 2,
        markerRefreshMode: 'manual',
        autoStandingEnabled: false,
        playerReach: 5.5,
        boxPlacementEnabled: false,
        boxPlacementPosition: null,
        templates: [
            {
                id: '11111111-1111-4111-8111-111111111111',
                name: '箱列 1',
                ruleId: 'DIRECT_BLOCK_ID',
                markerArea: {firstX: 0, firstY: 65, firstZ: 1, secondX: 0, secondY: 65, secondZ: 1},
                storageArea: {firstX: 0, firstY: 64, firstZ: 0, secondX: 1, secondY: 64, secondZ: 0},
                storagePolicy: {mode: 'NORMAL', loosePercent: 50, looseSlots: 27, arrangement: 'none'},
                standingPlan: {enabled: false, points: []},
                ignoredMarkerBlockIds: [],
                containerOverrides: []
            }
        ],
        blocks: [
            {position: {x: 0, y: 64, z: 0}, partner: {x: 1, y: 64, z: 0}, blockId: 'minecraft:chest', kind: 'chest', facing: 'south', turns: 0, upper: false},
            {position: {x: 0, y: 65, z: 1}, blockId: 'minecraft:gold_block', kind: 'direct', facing: 'north', turns: 0, upper: false},
            {position: {x: 0, y: 64, z: 3}, blockId: 'minecraft:stone', kind: 'quartz', facing: 'north', turns: 0, upper: false},
            {position: {x: 1, y: 64, z: 3}, blockId: 'minecraft:stone', kind: 'quartz', facing: 'north', turns: 0, upper: false}
        ],
        slices: [
            {index: 0, origin: {x: 0, y: 64, z: 0}, reason: '', skippedTemplateIds: []},
            {index: 1, origin: {x: 2, y: 64, z: 0}, reason: '', skippedTemplateIds: []}
        ],
        markerAnchors: {'11111111-1111-4111-8111-111111111111': [{x: 0, y: 65, z: 1}]},
        attachmentSlots: {},
        unassignedStations: [],
        facilities: []
    });
    window.Stowling = {
        isConnected: () => true,
        bindCoordinateInputs: window.Stowling.bindCoordinateInputs,
        isSetblockCommand: window.Stowling.isSetblockCommand,
        parseCoordinateTriple: window.Stowling.parseCoordinateTriple,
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
            if (path.startsWith('/v1/coordinate-resources')) return copy(state);
            if (path === '/v1/category-zones/scan-diagnostics') return {session: 's1', capacity: 3, scans: []};
            const body = JSON.parse(options.body || '{}');
            if (path === '/v1/category-zones/scan') {
                window.__scanRequests.push(copy(body));
                const scan = copy(body.scan || defaultScan());
                scan.autoStandingEnabled = Boolean(body.autoStandingEnabled);
                scan.boxPlacementEnabled = Boolean(body.boxPlacementEnabled);
                scan.playerReach = 5.5;
                if (scan.boxPlacementEnabled && !scan.boxPlacementPosition) {
                    scan.boxPlacementPosition = {x: 0, y: 65, z: 3};
                }
                if (!scan.boxPlacementEnabled) {
                    scan.boxPlacementPosition = null;
                }
                const warning = scan.boxPlacementEnabled && scan.boxPlacementPosition
                    && scan.boxPlacementPosition.z === 4
                    ? '指定放盒位置不安全，下方缺少安全支撑' : null;
                return {
                    scan,
                    bindings: scan.templates,
                    detectedSupportBlockIds: [],
                    boxPlacementWarning: warning
                };
            }
            window.__lastSavedBody = copy(body);
            state.revision = 'r' + ++revision;
            return copy(state);
        }
    };
})();
"""


def test_scan_switches_default_off_and_box_marker_editable_on_canvas():
    playwright = pytest.importorskip("playwright.sync_api")
    with playwright.sync_playwright() as p:
        browser = p.chromium.launch()
        page = browser.new_page(viewport={"width": 1366, "height": 900})
        errors = []
        page.on("pageerror", lambda e: errors.append(str(e)))
        def fulfill_asset(route):
            name = Path(route.request.url.split("?")[0]).name
            if name == "common.js":
                route.fulfill(status=200, content_type="application/javascript; charset=utf-8",
                              body=build_mock_common())
                return
            target = WEB / name
            if not target.is_file():
                route.fulfill(status=404, body="")
                return
            route.fulfill(
                status=200,
                content_type={
                    ".html": "text/html; charset=utf-8",
                    ".js": "application/javascript; charset=utf-8",
                    ".css": "text/css; charset=utf-8",
                    ".svg": "image/svg+xml"
                }.get(target.suffix, "application/octet-stream"),
                body=target.read_bytes()
            )
        page.route("https://stowling.test/**", fulfill_asset)
        page.goto("https://stowling.test/coordinates.html")
        page.wait_for_function("() => window.__editorConnected === true")

        # 选中测试分类区并切到扫描模式、单片与选区标签
        page.locator("#zone-more-trigger").click()
        page.locator("#zone-menu-toggle-mode").click()
        page.locator("#zone-tab-slice").click()

        # 两个新开关均默认关闭
        assert not page.locator("#category-scan-auto-standing").is_checked()
        assert not page.locator("#category-scan-box-placement").is_checked()

        # 默认关闭下发起扫描
        page.locator("#category-scan-start").click()
        page.wait_for_function("() => window.__scanRequests.length === 1")
        req1 = page.evaluate("() => window.__scanRequests[0]")
        assert req1["autoStandingEnabled"] is False
        assert req1["boxPlacementEnabled"] is False

        # 2 宽单片显示切面 1 / 2 且可切换
        assert "1 / 2" in page.locator("#category-scan-layer-meta").inner_text()
        assert "5.5" in page.locator("#category-scan-reach-pill").inner_text()
        page.locator("#category-scan-layer-next").click()
        assert "2 / 2" in page.locator("#category-scan-layer-meta").inner_text()
        page.locator("#category-scan-layer-prev").click()
        assert "1 / 2" in page.locator("#category-scan-layer-meta").inner_text()

        # 开启指定放盒坐标后自动推荐并在画布显示紫色「盒」标记
        page.locator("#category-scan-box-placement").check()
        page.wait_for_function("() => window.__scanRequests.length === 2")
        req2 = page.evaluate("() => window.__scanRequests[1]")
        assert req2["boxPlacementEnabled"] is True
        assert page.locator("#category-scan-box-pill").inner_text().strip() == "0, 65, 3"
        assert page.locator(".classic-board .box-placement-marker").count() >= 1

        # 进入「4. 放盒坐标」模式并修改坐标到不安全位置，确认告警显示
        page.locator('[data-canvas-mode="box"]').click()
        z_input = page.locator('.box-coord-inputs input[aria-label="放盒坐标 Z"]')
        z_input.fill("4")
        z_input.dispatch_event("change")
        assert page.locator("#category-scan-box-pill").inner_text().strip() == "0, 65, 4"

        page.locator("#category-scan-apply").click()
        page.wait_for_function("() => window.__scanRequests.length === 3")
        req3 = page.evaluate("() => window.__scanRequests[2]")
        assert req3["scan"]["boxPlacementPosition"] == {"x": 0, "y": 65, "z": 4}
        assert "不安全" in page.locator("#category-scan-box-warning").inner_text()

        # 开启按手长自动选站位
        page.locator("#category-scan-auto-standing").check()
        assert page.locator("#category-scan-auto-standing").is_checked()
        assert not errors
        browser.close()
