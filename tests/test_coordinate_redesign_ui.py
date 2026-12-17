from collections.abc import Iterator
from pathlib import Path
from typing import Any
from urllib.parse import urlparse

import pytest


WEB = Path(__file__).resolve().parents[1] / "src/main/resources/stowling-web"


def build_mock_common(initial_state_js: str) -> str:
    return (WEB / "common.js").read_text(encoding="utf-8") + f"""
(() => {{
    const handlers = [];
    let revision = 1;
    const state = {initial_state_js};
    window.__editorState = state;
    window.__lastSavedBody = null;
    window.__consoleErrors = [];
    const copy = value => structuredClone(value);
    window.confirm = () => true;
    window.Stowling = {{
        isConnected: () => true,
        bindCoordinateInputs: window.Stowling.bindCoordinateInputs,
        isSetblockCommand: window.Stowling.isSetblockCommand,
        parseCoordinateTriple: window.Stowling.parseCoordinateTriple,
        onConnected(handler) {{ handlers.push(handler); }},
        handleError(error) {{ window.__editorError = error.message; }},
        mountPage() {{
            document.querySelector('#workspace').setAttribute('aria-hidden', 'false');
            document.querySelector('#connection-shell').hidden = true;
            Promise.all(handlers.map(handler => handler())).then(() => {{
                window.__editorConnected = true;
            }});
        }},
        async request(path, options = {{}}) {{
            if (path === '/v1/coordinate-resources') return copy(state);
            if (path === '/v1/coordinates/litematica') return window.__readProjection();
            if (path === '/v1/category-zones/scan/diagnostics') return {{records: []}};
            const body = JSON.parse(options.body || '{{}}');
            if (path === '/v1/category-zones/scan') {{
                const scan = copy(body.scan || state.categoryZones[0].scan);
                const result = {{
                    scan,
                    bindings: scan.templates || [],
                    detectedSupportBlockIds: ['minecraft:quartz_block']
                }};
                if (body.refreshMarkers) {{
                    result.refreshSummary = {{
                        totalSlices: 16,
                        validSlices: 15,
                        recoveredGroups: 1,
                        updatedDisplayBlocks: 2,
                        skippedGroups: 1
                    }};
                }}
                return result;
            }}
            window.__lastSavedBody = copy(body);
            const id = options.method === 'POST' ? 'zone-' + ++revision : path.split('/').pop();
            state.revision = 'r' + ++revision;
            if (path.startsWith('/v1/category-zones')) {{
                const area = (binding, prefix) => Object.fromEntries(['First', 'Second'].flatMap(corner =>
                    ['X', 'Y', 'Z'].map(axis => [corner.toLowerCase() + axis,
                        binding[prefix + corner + axis]])));
                const zone = {{
                    id,
                    name: body.name,
                    categoryOptions: body.categoryOptions,
                    overallArea: body.overallArea,
                    scan: body.scan ? copy(body.scan) : null,
                    ...(body.supportBlockAssignments
                        ? {{supportBlockAssignments: copy(body.supportBlockAssignments)}} : {{}}),
                    bindings: body.bindings.map((binding, index) => ({{
                        ...copy(binding),
                        id: id + '-' + index,
                        markerArea: area(binding, 'marker'),
                        storageArea: area(binding, 'storage')
                    }})),
                    expansion: body.expansion ? {{
                        area: copy(body.expansion),
                        direction: body.expansion.direction,
                        step: body.expansion.step,
                        templateCount: body.bindings.length
                    }} : null
                }};
                state.categoryZones = state.categoryZones.filter(value => value.id !== id);
                state.categoryZones.push(zone);
            }}
            return copy(state);
        }}
    }};
}})();
"""


SAMPLE_STATE_JS = """
{
    revision: 'r1',
    coordinates: [
        {id: 'pt-1', name: '传送点', x: 10, y: 64, z: 20, radius: 3},
        {id: 'cache-1', name: '缓存箱', x: 0, y: 64, z: 0, radius: null}
    ],
    regions: [
        {id: 'reg-1', name: '卸货区', firstX: 1, firstY: 64, firstZ: 1, secondX: 5, secondY: 66, secondZ: 5}
    ],
    categoryZones: [
        {
            id: 'scan-zone-1',
            name: '主仓库石英区',
            dimension: 'minecraft:overworld',
            overallArea: {firstX: 100, firstY: 64, firstZ: 378, secondX: 115, secondY: 67, secondZ: 382},
            categoryOptions: {
                scopeMode: 'single',
                recognitionMode: 'marker',
                storageMethod: 'bulk',
                bulkStacks: 27,
                arrangement: 'none',
                noCacheLocation: 'inside-box',
                cacheDestination: '',
                ignoreSupportBlock: true,
                supportBlock: 'minecraft:quartz_block\\nminecraft:smooth_quartz',
                ignoreMarkerPositions: false,
                ignoredMarkerPositions: [],
                ignoreRepeatedBlocks: false,
                multiItemBindingsEnabled: false,
                multiItemBindings: []
            },
            supportBlockAssignments: [
                {itemId: 'minecraft:quartz_block', dimension: 'minecraft:overworld', position: {x: 108, y: 64, z: 380}}
            ],
            bindings: [],
            expansion: null,
            scan: {
                area: {firstX: 100, firstY: 64, firstZ: 378, secondX: 115, secondY: 67, secondZ: 382},
                dimension: 'minecraft:overworld',
                axis: 'X',
                step: 1,
                templateIndex: 0,
                sliceCount: 16,
                markerRefreshMode: 'manual',
                templates: [
                    {
                        id: '11111111-1111-4111-8111-111111111111',
                        name: '上排箱列',
                        ruleId: 'DIRECT_BLOCK_ID',
                        markerArea: {firstX: 100, firstY: 65, firstZ: 380, secondX: 100, secondY: 65, secondZ: 380},
                        storageArea: {firstX: 100, firstY: 64, firstZ: 378, secondX: 100, secondY: 64, secondZ: 379},
                        storagePolicy: {mode: 'NORMAL', loosePercent: 50, looseSlots: 27, arrangement: 'none'},
                        ignoredMarkerBlockIds: ['minecraft:quartz_block', 'minecraft:smooth_quartz'],
                        containerOverrides: [],
                        optionsEnabled: false,
                        categoryOptions: null,
                        standingPlan: {enabled: true, points: [{standingId: 'st-1', position: {x: 100, y: 64, z: 381}}]}
                    },
                    {
                        id: '22222222-2222-4222-8222-222222222222',
                        name: '下排例外组',
                        ruleId: 'DIRECT_BLOCK_ID',
                        markerArea: {firstX: 100, firstY: 66, firstZ: 380, secondX: 100, secondY: 66, secondZ: 380},
                        storageArea: {firstX: 100, firstY: 66, firstZ: 378, secondX: 100, secondY: 66, secondZ: 379},
                        storagePolicy: {mode: 'BOX_ONLY', loosePercent: 50, looseSlots: 27, arrangement: 'none'},
                        ignoredMarkerBlockIds: [],
                        containerOverrides: [],
                        optionsEnabled: true,
                        categoryOptions: {storageMethod: 'box', noCacheLocation: 'inside-box', cacheDestination: ''},
                        standingPlan: {enabled: false, points: []}
                    }
                ],
                blocks: [
                    {position: {x: 100, y: 64, z: 378}, partner: {x: 100, y: 64, z: 379},
                        blockId: 'minecraft:chest', kind: 'chest', facing: 'south', turns: 0, upper: false},
                    {position: {x: 100, y: 65, z: 380}, partner: null,
                        blockId: 'minecraft:quartz_block', kind: 'quartz', facing: 'south', turns: 0, upper: false}
                ],
                canvasSize: {columns: 5, rows: 4},
                slices: Array.from({length: 16}, (_, index) => ({
                    index,
                    origin: {x: 100 + index, y: 64, z: 378},
                    reason: index === 3 ? '箱体缺失' : '',
                    skippedTemplateIds: index === 5 ? ['11111111-1111-4111-8111-111111111111'] : []
                }))
            }
        },
        {
            id: 'manual-zone-1',
            name: '旧手动区',
            overallArea: {firstX: 0, firstY: 64, firstZ: 0, secondX: 5, secondY: 66, secondZ: 5},
            categoryOptions: {
                scopeMode: 'single',
                recognitionMode: 'marker',
                storageMethod: 'bulk',
                bulkStacks: 27,
                noCacheLocation: 'inside-box',
                cacheDestination: '',
                ignoreSupportBlock: false,
                supportBlock: ''
            },
            bindings: [
                {
                    id: 'm-1',
                    name: '手动组 1',
                    ruleId: 'DIRECT_BLOCK_ID',
                    markerArea: {firstX: 0, firstY: 65, firstZ: 0, secondX: 0, secondY: 65, secondZ: 0},
                    storageArea: {firstX: 0, firstY: 64, firstZ: 1, secondX: 0, secondY: 64, secondZ: 2},
                    storagePolicy: {mode: 'NORMAL', loosePercent: 50, looseSlots: 27},
                    ignoredMarkerBlockIds: [],
                    containerOverrides: []
                }
            ],
            expansion: {
                area: {firstX: 0, firstY: 64, firstZ: 0, secondX: 5, secondY: 66, secondZ: 5},
                direction: 'X_POSITIVE',
                step: 1,
                templateCount: 1
            }
        }
    ],
    catalog: {folders: [], warehouses: [], placements: {}, order: []}
}
"""


def launch_browser(playwright: Any) -> Any:
    last_error = None
    for kwargs in ({}, {"channel": "msedge"}, {"channel": "chrome"}):
        try:
            return playwright.chromium.launch(**kwargs)
        except Exception as error:
            last_error = error
    raise last_error


def mount_page(playwright: Any, state_js: str = SAMPLE_STATE_JS) -> tuple[Any, Any]:
    browser = launch_browser(playwright)
    page = browser.new_page(viewport={"width": 1440, "height": 960})
    page.emulate_media(reduced_motion="reduce")
    errors: list[str] = []
    page.on("pageerror", lambda err: errors.append(str(err)))

    def serve(route: Any) -> None:
        name = urlparse(route.request.url).path.removeprefix("/")
        if name == "common.js":
            route.fulfill(body=build_mock_common(state_js), content_type="text/javascript")
            return
        file = WEB / name
        if not file.is_file():
            route.fulfill(status=404)
            return
        content_type = {
            ".html": "text/html",
            ".css": "text/css",
            ".js": "text/javascript",
            ".png": "image/png",
        }
        route.fulfill(
            body=file.read_bytes(),
            content_type=content_type.get(file.suffix, "application/octet-stream"),
        )

    page.route("https://stowling.test/**", serve)
    page.goto("https://stowling.test/coordinates.html")
    page.wait_for_function("window.__editorConnected === true")
    page._page_errors = errors  # type: ignore[attr-defined]
    return browser, page


@pytest.fixture
def redesign_page(request: Any) -> Iterator[Any]:
    playwright = pytest.importorskip("playwright.sync_api")
    with playwright.sync_playwright() as runtime:
        try:
            browser, page = mount_page(runtime, getattr(request, "param", SAMPLE_STATE_JS))
        except playwright.Error as error:
            pytest.skip(f"Playwright Chromium is required: {error}")
        yield page
        assert not page._page_errors, f"Unexpected page errors: {page._page_errors}"
        browser.close()


def test_litematica_absent_hides_actions(redesign_page: Any) -> None:
    page = redesign_page
    page.locator('[data-coordinate-id="pt-1"]').click()
    assert page.locator(".projection-actions[hidden]").count() == 3
    assert page.locator("#coordinate-x").is_editable()


WITH_PROJECTION = "({...(" + SAMPLE_STATE_JS + "), litematicaInstalled: true})"


@pytest.mark.parametrize("redesign_page", [WITH_PROJECTION], indirect=True, ids=["installed"])
def test_litematica_imports_points_and_bounds(redesign_page: Any) -> None:
    page = redesign_page
    page.evaluate("""() => {
        window.__readProjection = () => ({firstX:-37, firstY:-43, firstZ:82, secondX:-25, secondY:-43, secondZ:92});
    }""")
    first, second = ["-37", "-43", "82"], ["-25", "-43", "92"]

    def values(prefix: str) -> list[str]:
        return [page.locator(f"#{prefix}-{axis}").input_value() for axis in "xyz"]

    page.locator('[data-coordinate-id="pt-1"]').click()
    for key, expected in [("first", first), ("second", second)]:
        page.locator(f'[data-projection="{key}"]').click(timeout=3000)
        assert values("coordinate") == expected
        assert page.locator("#coordinate-radius").input_value() == "3"
    for resource, key, prefix in [("reg-1", "region", "region"), ("scan-zone-1", "overall", "category-overall")]:
        page.locator(f'[data-coordinate-id="{resource}"]').click()
        if key == "overall":
            page.locator("#zone-tab-layout").click()
        page.locator(f'[data-projection="{key}"]').click(timeout=3000)
        assert values(prefix + "-first") == first
        assert values(prefix + "-second") == second
        assert page.locator(f"#{prefix}-second-x").is_editable()
    assert page.locator('#coordinate-form button[type="submit"]').is_disabled()
    assert page.locator("#editor-status").get_attribute("data-scan-blocked") == "true"
    assert page.evaluate("window.__lastSavedBody") is None


@pytest.mark.parametrize("redesign_page", [WITH_PROJECTION], indirect=True, ids=["installed"])
def test_litematica_keeps_inputs_on_failure_and_late_reply(redesign_page: Any) -> None:
    page = redesign_page
    page.locator('[data-coordinate-id="reg-1"]').click()
    button = page.locator('[data-projection="region"]')
    page.locator("#region-first-x").fill("49")
    page.evaluate("() => {window.__readProjection = () => {throw Error('投影版本不兼容')}}")
    button.click()
    assert "不兼容" in page.locator("#editor-status").text_content()
    page.evaluate("() => {window.__readProjection = () => ({firstX:3,firstY:4,firstZ:5})}")
    button.click()
    assert "无效" in page.locator("#editor-status").text_content()
    assert page.locator("#region-first-x").input_value() == "49"
    page.evaluate("() => {window.__readProjection = () => new Promise(resolve => window.finishRead = resolve)}")
    button.click()
    page.locator("#region-first-x").fill("77")
    page.evaluate("window.finishRead({firstX:3,firstY:4,firstZ:5,secondX:6,secondY:7,secondZ:8})")
    assert page.locator("#region-first-x").input_value() == "77"
    assert page.locator("#region-second-z").input_value() == "5"
    button.click()
    page.locator('[data-coordinate-id="pt-1"]').click()
    page.evaluate("window.finishRead({firstX:3,firstY:4,firstZ:5,secondX:6,secondY:7,secondZ:8})")
    assert page.locator("#coordinate-x").input_value() == "10"
    assert page.locator("#region-first-x").input_value() == "77"


def test_xyz_paste_validates_all_three_integers(redesign_page: Any) -> None:
    page = redesign_page
    page.locator('[data-coordinate-id="pt-1"]').click()
    # Invalid triple (decimal) must NOT overwrite existing values
    page.evaluate("""() => {
        const dt = new DataTransfer();
        dt.setData('text/plain', '108 64.5 380');
        document.querySelector('#coordinate-x').dispatchEvent(
            new ClipboardEvent('paste', {clipboardData: dt, bubbles: true, cancelable: true})
        );
    }""")
    assert page.locator("#coordinate-x").input_value() == "10"
    assert page.locator("#coordinate-y").input_value() == "64"
    assert page.locator("#coordinate-z").input_value() == "20"

    # Valid triple fills X, Y, Z cleanly
    page.evaluate("""() => {
        const dt = new DataTransfer();
        dt.setData('text/plain', 'X: 108, Y: 64, Z: 380');
        document.querySelector('#coordinate-x').dispatchEvent(
            new ClipboardEvent('paste', {clipboardData: dt, bubbles: true, cancelable: true})
        );
    }""")
    assert page.locator("#coordinate-x").input_value() == "108"
    assert page.locator("#coordinate-y").input_value() == "64"
    assert page.locator("#coordinate-z").input_value() == "380"


def paste_coordinates(field: Any, text: str) -> None:
    prevented = field.evaluate("""(el, text) => {
        const data = new DataTransfer();
        data.setData('text/plain', text);
        return !el.dispatchEvent(new ClipboardEvent('paste', {
            clipboardData: data, bubbles: true, cancelable: true
        }));
    }""", text)
    assert prevented


def test_f3_i_paste_reads_only_setblock_position(redesign_page: Any) -> None:
    page = redesign_page
    page.locator('[data-coordinate-id="pt-1"]').click()
    fields = [page.locator(f"#coordinate-{axis}") for axis in "xyz"]
    chest = (
        '/setblock -42 -23 38 minecraft:chest[facing=south,type=single,waterlogged=false]'
        '{Items:[{Slot:0b,count:2,id:"minecraft:tripwire_hook"},{Slot:1b,count:1,id:"minecraft:packed_ice"},'
        '{Slot:2b,count:1,id:"minecraft:redstone_torch"},{Slot:3b,count:2,id:"minecraft:observer"},'
        '{Slot:4b,count:1,id:"minecraft:string"},{Slot:5b,count:2,id:"minecraft:redstone"},'
        '{Slot:6b,count:1,id:"minecraft:smooth_stone"},{Slot:7b,count:48,id:"minecraft:cobblestone"}],components:{}}'
    )
    for field, command, expected in [
        (fields[0], "/setblock -33 -21 47 minecraft:note_block[instrument=harp,note=0,powered=false]", [-33, -21, 47]),
        (fields[1], "/setblock -33 -24 50 minecraft:oak_leaves[distance=7,persistent=true,waterlogged=true]", [-33, -24, 50]),
        (fields[2], chest, [-42, -23, 38]),
    ]:
        paste_coordinates(field, command)
        assert [control.input_value() for control in fields] == list(map(str, expected))

    for command in [
        "/setblock 1 2 minecraft:oak_leaves[distance=7]",
        "/setblock 1 2 3.5 minecraft:stone",
        "/setblock 1 2 2147483648 minecraft:stone",
    ]:
        paste_coordinates(fields[1], command)
        assert [control.input_value() for control in fields] == ["-42", "-23", "38"]


def test_standing_paste_does_not_use_block_state_as_missing_z(redesign_page: Any) -> None:
    page = redesign_page
    page.locator('[data-coordinate-id="manual-zone-1"]').click()
    page.locator("#zone-tab-layout").click()
    page.locator("#category-standing-enabled").check(timeout=3000)
    fields = [page.locator(f'[data-standing-axis="{axis}"]').first for axis in "xyz"]
    paste_coordinates(fields[1], "/setblock -33 -21 47 minecraft:note_block[note=0]")
    assert [field.input_value() for field in fields] == ["-33", "-21", "47"]
    paste_coordinates(fields[2], "/setblock 1 2 minecraft:oak_leaves[distance=7]")
    assert [field.input_value() for field in fields] == ["-33", "-21", "47"]


def test_saved_zones_open_on_overview_and_new_zone_defaults_to_scan(redesign_page: Any) -> None:
    page = redesign_page

    # Saved scan zone opens on Overview with separate slice & display-slot counts
    page.locator('[data-coordinate-id="scan-zone-1"]').click()
    assert page.locator("#zone-tab-overview").get_attribute("aria-selected") == "true"
    assert page.locator("#overview-valid-value").text_content() == "15 / 16 片"
    assert page.locator("#overview-abnormal-value").text_content() == "1 片"
    assert page.locator("#overview-skipped-value").text_content() == "1 个"
    assert page.locator("#overview-storage-value").text_content() == "散货储存"

    # Expand abnormal details and verify slice issue is listed
    page.locator("#overview-view-issues").click()
    assert page.locator("#overview-more-panel").is_visible()
    assert "箱体缺失" in page.locator("#overview-issues-list").text_content()

    # Saved manual zone stays manual (no auto-conversion) and opens on Overview
    page.locator('[data-coordinate-id="manual-zone-1"]').click()
    assert page.locator("#category-setup-mode").input_value() == "manual"
    assert page.locator("#zone-tab-overview").get_attribute("aria-selected") == "true"
    assert page.locator("#overview-mode-pill").text_content() == "手动配置"

    # New category zone defaults to scan and lands on Layout Edit
    page.locator("#add-coordinate").click()
    page.locator("#coordinate-kind-trigger").click()
    page.locator('[data-coordinate-kind="category-zone"]').click()
    assert page.locator("#category-setup-mode").input_value() == "scan"
    assert page.locator("#zone-tab-layout").get_attribute("aria-selected") == "true"


def test_storage_only_edit_keeps_save_enabled_and_preserves_old_rules(redesign_page: Any) -> None:
    page = redesign_page
    page.locator('[data-coordinate-id="scan-zone-1"]').click()

    # Switch to Storage tab, pick Mixed storage, verify 54-slot preview appears
    page.locator("#zone-tab-storage").click()
    page.locator('[data-storage-choice="mixed"]').click()
    page.locator("#category-arrangement").select_option("fixed-loose")
    assert page.locator("#category-chest-preview").is_visible()
    assert page.locator("#category-chest-preview i").count() == 54

    # Switch to Overview and back: unsaved edit is preserved and Save stays enabled!
    page.locator("#zone-tab-overview").click()
    assert page.locator("#overview-storage-value").text_content() == "散货盒子混合"
    assert "仅修改了储存设置" in page.locator("#editor-next-step-text").text_content()
    save_btn = page.locator('#coordinate-form button[type="submit"]')
    assert save_btn.is_enabled()

    # Save and verify per-binding independent rule, standing plan & support assignments are preserved
    save_btn.click()
    page.wait_for_function("window.__lastSavedBody !== null")
    saved = page.evaluate("window.__lastSavedBody")
    assert saved["categoryOptions"]["storageMethod"] == "mixed"
    assert saved["scan"]["templates"][0]["standingPlan"]["enabled"] is True
    assert saved["scan"]["templates"][1]["optionsEnabled"] is True
    assert saved["supportBlockAssignments"] == [
        {
            "itemId": "minecraft:quartz_block",
            "dimension": "minecraft:overworld",
            "position": {"x": 108, "y": 64, "z": 380},
        }
    ]


def test_refresh_markers_from_overview_and_rule_change_prompts_reverify(redesign_page: Any) -> None:
    page = redesign_page
    page.locator('[data-coordinate-id="scan-zone-1"]').click()

    # Trigger marker refresh right from Overview
    page.locator("#overview-refresh-markers").click()
    assert "尚未写入配置" in page.locator("#overview-live-banner").text_content()
    assert "尚未写入配置" in page.locator("#editor-next-step-text").text_content()

    # Switch to Classification and modify excluded positions -> Save disabled, prompt re-verify
    page.locator("#zone-tab-classification").click()
    page.locator("#category-ignore-positions").check()
    assert page.locator('#coordinate-form button[type="submit"]').is_disabled()
    assert "重新核对" in page.locator("#editor-next-step-text").text_content() or "确认母版并应用" in page.locator("#editor-next-step-text").text_content()


def test_support_blocks_f2_preview_scenarios_and_legacy_fallback(redesign_page: Any) -> None:
    page = redesign_page
    page.locator('[data-coordinate-id="scan-zone-1"]').click()
    page.locator("#zone-tab-classification").click()

    # Legacy backend (supportSelectionAvailable false) shows calm notice and real blocks
    assert page.locator("#support-legacy-notice").is_visible()
    assert "石英块" in page.locator("#support-blocks-list").text_content()

    # Enter independent Preview Mode (正常仓库)
    page.locator("#support-preview-toggle").click()
    assert page.locator("#support-preview-bar").is_visible()
    assert "不会提交给游戏" in page.locator("#support-preview-bar").text_content()

    # Four quartz types managed independently
    for name in ["石英块", "平滑石英块", "石英楼梯", "平滑石英楼梯"]:
        assert name in page.locator("#support-blocks-list").text_content()

    # Assign 平滑石英楼梯 to 第 11 列 (no display items -> kept, not skipped)
    stairs_card = page.locator('[data-item-id="minecraft:smooth_quartz_stairs"]')
    stairs_card.get_by_role("button", name="选择位置").click()
    stairs_card.locator(".support-picker-list-toggle").click()
    stairs_card.locator(".support-column-tile", has_text="第 11 列").click()
    assert "不会被跳过" in stairs_card.locator(".support-picker-preview").text_content()
    stairs_card.get_by_role("button", name="确认选位").click()
    assert "已指定 · 第 11 列" in stairs_card.text_content()
    # Other 3 quartz variants untouched
    assert "已指定 · 第 8 列" in page.locator('[data-item-id="minecraft:quartz_block"]').text_content()
    assert "已指定 · 第 9 列" in page.locator('[data-item-id="minecraft:smooth_quartz"]').text_content()
    assert "已指定 · 第 10 列" in page.locator('[data-item-id="minecraft:quartz_stairs"]').text_content()

    # Rebind 石英块 from 第 8 列 -> 第 12 列, verify old->new diff preview, then unbind
    quartz_card = page.locator('[data-item-id="minecraft:quartz_block"]')
    quartz_card.get_by_role("button", name="更换").click()
    quartz_card.locator(".support-picker-list-toggle").click()
    quartz_card.locator(".support-column-tile", has_text="第 12 列").click()
    assert "第 8 列 → 第 12 列" in quartz_card.locator(".support-picker-preview").text_content()
    quartz_card.get_by_role("button", name="确认更换").click()
    assert "已指定 · 第 12 列" in quartz_card.text_content()

    quartz_card.get_by_role("button", name="解除").click()
    assert "仅移除本条指定" in quartz_card.locator(".support-unbind-confirm").text_content()
    quartz_card.get_by_role("button", name="确认解除").click()
    assert "未指定储存列" in quartz_card.text_content()

    # Switch to 目标材质变化 scenario -> shows problem & disables invalid 第 8 列
    page.locator('[data-scenario-id="material-changed"]').click()
    changed_card = page.locator('[data-item-id="minecraft:quartz_block"]')
    assert "第 8 列已换成平滑石英块" in changed_card.text_content()
    changed_card.get_by_role("button", name="重新选择位置").click()
    changed_card.locator(".support-picker-list-toggle").click()
    assert changed_card.locator(".support-column-tile", has_text="第 8 列").is_disabled()
    changed_card.locator(".support-column-tile", has_text="第 12 列").click()
    changed_card.get_by_role("button", name="确认更换").click()
    assert "已指定 · 第 12 列" in changed_card.text_content()

    # Switch to 选区未加载 scenario -> shows unloaded banner & disables picker
    page.locator('[data-scenario-id="selection-unloaded"]').click()
    assert page.locator("#support-zone-problem").is_visible()
    assert "等选区完整加载后再核对" in page.locator("#support-zone-problem").text_content()
    assert page.locator('[data-item-id="minecraft:smooth_quartz"]').get_by_role("button", name="更换").is_disabled()

    # Exit preview -> real mode clean, preview edits never polluted form
    page.locator("#support-preview-exit").click()
    assert page.locator("#support-preview-bar").is_hidden()


def install_real_support_backend(page: Any) -> None:
    """Install a full alpha.551-compatible mock backend on the live page."""
    page.evaluate("""() => {
        const copy = value => structuredClone(value);
        window.__scanRequests = [];
        window.__saveRequests = [];
        window.__iconRequests = [];
        window.__supportMode = 'normal';
        window.__saveError = '';
        window.__holdReadOnly = false;
        window.__releaseReadOnly = null;
        window.__backendRevision = 10;

        const baseCandidates = {
            'minecraft:quartz_block': [
                {
                    position: {x: 107, y: 64, z: 380},
                    sliceIndex: 7,
                    columnLabel: '第 8 列',
                    storagePositions: [{x: 107, y: 64, z: 378}],
                    displayItems: ['minecraft:iron_ingot'],
                    available: true,
                    reason: ''
                },
                {
                    position: {x: 111, y: 64, z: 380},
                    sliceIndex: 11,
                    columnLabel: '第 12 列',
                    storagePositions: [{x: 111, y: 64, z: 378}],
                    displayItems: [],
                    available: true,
                    reason: ''
                }
            ],
            'minecraft:smooth_quartz': [
                {
                    position: {x: 108, y: 64, z: 380},
                    sliceIndex: 8,
                    columnLabel: '第 9 列',
                    storagePositions: [{x: 108, y: 64, z: 378}],
                    displayItems: [],
                    available: true,
                    reason: ''
                }
            ],
            'minecraft:quartz_stairs': [
                {
                    position: {x: 109, y: 64, z: 380},
                    sliceIndex: 9,
                    columnLabel: '第 10 列',
                    storagePositions: [{x: 109, y: 64, z: 378}],
                    displayItems: ['minecraft:diamond'],
                    available: true,
                    reason: ''
                }
            ],
            'minecraft:smooth_quartz_stairs': [
                {
                    position: {x: 110, y: 64, z: 380},
                    sliceIndex: 10,
                    columnLabel: '第 11 列',
                    storagePositions: [{x: 110, y: 64, z: 378}],
                    displayItems: [],
                    available: true,
                    reason: ''
                },
                {
                    position: {x: 114, y: 64, z: 380},
                    sliceIndex: 14,
                    columnLabel: '第 15 列',
                    storagePositions: [{x: 114, y: 64, z: 378}],
                    displayItems: ['minecraft:gold_ingot'],
                    available: true,
                    reason: ''
                }
            ],
            'minecraft:smooth_quartz_slab': [
                {
                    position: {x: 112, y: 64, z: 380},
                    sliceIndex: 12,
                    columnLabel: '第 13 列',
                    storagePositions: [{x: 112, y: 64, z: 378}],
                    displayItems: ['minecraft:emerald'],
                    available: true,
                    reason: ''
                }
            ]
        };

        const buildSelection = (body) => {
            const assignments = Array.isArray(body.supportBlockAssignments)
                ? body.supportBlockAssignments : [];
            const assignedMap = new Map(assignments.map(a => [a.itemId, a]));
            const extraIds = Array.isArray(body.supportBlockIds) ? body.supportBlockIds : [];
            const ignoredIds = body.categoryOptions?.ignoreSupportBlock
                ? String(body.categoryOptions?.supportBlock || '').split(/[\\s,，;；]+/).filter(Boolean)
                : [];
            const allIds = [...new Set([
                'minecraft:quartz_block',
                'minecraft:smooth_quartz',
                'minecraft:quartz_stairs',
                'minecraft:smooth_quartz_stairs',
                ...ignoredIds,
                ...assignedMap.keys(),
                ...extraIds
            ])];

            if (window.__supportMode === 'unloaded') {
                return {
                    supportSelectionAvailable: true,
                    dimension: 'minecraft:overworld',
                    problem: '区块未加载，请靠近仓库后再核对。',
                    items: allIds.map(itemId => ({
                        itemId,
                        ignoreAsSupport: ignoredIds.includes(itemId),
                        dimension: assignedMap.get(itemId)?.dimension || 'minecraft:overworld',
                        selectedPosition: assignedMap.get(itemId)?.position || null,
                        problem: '',
                        conflictNote: '',
                        stale: false,
                        candidates: null
                    }))
                };
            }

            if (window.__supportMode === 'anomalies') {
                return {
                    supportSelectionAvailable: true,
                    dimension: 'minecraft:overworld',
                    problem: '',
                    items: [
                        {
                            itemId: 'minecraft:quartz_block',
                            ignoreAsSupport: true,
                            dimension: assignedMap.get('minecraft:quartz_block')?.dimension || 'minecraft:overworld',
                            selectedPosition: assignedMap.get('minecraft:quartz_block')?.position || {x: 107, y: 64, z: 380},
                            problem: '原指定位置方块材质已变化为石头，请重新选择位置。',
                            conflictNote: '另有额外接收物品规则指向容器 (105, 64, 378)',
                            stale: true,
                            candidates: [
                                {
                                    position: {x: 107, y: 64, z: 380},
                                    sliceIndex: -1,
                                    columnLabel: '',
                                    storagePositions: [],
                                    displayItems: ['minecraft:iron_ingot'],
                                    available: false,
                                    reason: '目标方块已拆除或材质变化'
                                },
                                {
                                    position: {x: 111, y: 64, z: 380},
                                    sliceIndex: 11,
                                    columnLabel: '第 12 列',
                                    storagePositions: [{x: 111, y: 64, z: 378}],
                                    displayItems: [],
                                    available: true,
                                    reason: ''
                                }
                            ]
                        },
                        {
                            itemId: 'minecraft:smooth_quartz',
                            ignoreAsSupport: true,
                            dimension: 'minecraft:overworld',
                            selectedPosition: null,
                            problem: '',
                            conflictNote: '',
                            stale: false,
                            candidates: []
                        }
                    ]
                };
            }

            if (window.__supportMode === 'stale-echo') {
                // Intentionally echoes an old selectedPosition to verify frontend draft is never overwritten
                return {
                    supportSelectionAvailable: true,
                    dimension: 'minecraft:overworld',
                    problem: '',
                    items: allIds.map(itemId => ({
                        itemId,
                        ignoreAsSupport: ignoredIds.includes(itemId),
                        dimension: 'minecraft:overworld',
                        selectedPosition: itemId === 'minecraft:quartz_block' ? {x: 107, y: 64, z: 380} : null,
                        problem: '',
                        conflictNote: '',
                        stale: false,
                        candidates: copy(baseCandidates[itemId] || [])
                    }))
                };
            }

            return {
                supportSelectionAvailable: true,
                dimension: 'minecraft:overworld',
                problem: '',
                items: allIds.map(itemId => ({
                    itemId,
                    ignoreAsSupport: ignoredIds.includes(itemId),
                    dimension: assignedMap.get(itemId)?.dimension || 'minecraft:overworld',
                    selectedPosition: assignedMap.get(itemId)?.position || null,
                    problem: '',
                    conflictNote: '',
                    stale: false,
                    candidates: copy(baseCandidates[itemId] || [])
                }))
            };
        };

        const original = window.Stowling.request.bind(window.Stowling);
        window.Stowling.itemIcon = async (model) => {
            window.__iconRequests.push(model);
            return 'data:image/png;base64,iVBORw0KGgoAAAANSUhEUgAAAAEAAAABCAQAAAC1HAwCAAAAC0lEQVR42mNk+A8AAQUBAScY42YAAAAASUVORK5CYII=';
        };
        window.Stowling.request = async (path, options = {}) => {
            const body = options.body ? JSON.parse(options.body) : {};
            if (path === '/v1/category-zones/scan') {
                window.__scanRequests.push(copy(body));
                if (body.supportSelectionOnly && window.__holdReadOnly) {
                    await new Promise(resolve => { window.__releaseReadOnly = resolve; });
                }
                const supportBlockSelection = buildSelection(body);
                if (body.supportSelectionOnly) {
                    return {
                        scan: copy(body.scan),
                        bindings: [],
                        supportBlockSelection
                    };
                }
                const baseZone = window.__editorState.categoryZones.find(z => z.scan)
                    || window.__editorState.categoryZones[0];
                const defaultSlices = copy(baseZone.scan.slices);
                const templateScan = copy(body.scan || baseZone.scan);
                if (!Array.isArray(templateScan.slices) || !templateScan.slices.length) {
                    templateScan.slices = defaultSlices;
                }
                if (body.area) templateScan.area = copy(body.area);
                const result = {
                    scan: templateScan,
                    bindings: templateScan.templates || [],
                    detectedSupportBlockIds: [
                        'minecraft:quartz_block',
                        'minecraft:smooth_quartz',
                        'minecraft:quartz_stairs',
                        'minecraft:smooth_quartz_stairs'
                    ],
                    supportBlockSelection
                };
                if (body.refreshMarkers) {
                    result.refreshSummary = {
                        totalSlices: 16,
                        validSlices: 15,
                        recoveredGroups: 1,
                        updatedDisplayBlocks: 2,
                        skippedGroups: 1
                    };
                }
                return result;
            }
            if (path.startsWith('/v1/category-zones') && ['POST', 'PUT'].includes(options.method)) {
                window.__saveRequests.push({method: options.method, path, body: copy(body)});
                if (window.__saveError) {
                    throw new Error(window.__saveError);
                }
                const id = options.method === 'POST'
                    ? 'zone-new-' + ++window.__backendRevision
                    : path.split('/').pop();
                window.__editorState.revision = 'rev-' + ++window.__backendRevision;
                const area = (binding, prefix) => Object.fromEntries(['First', 'Second'].flatMap(corner =>
                    ['X', 'Y', 'Z'].map(axis => [corner.toLowerCase() + axis,
                        binding[prefix + corner + axis]])));
                const zone = {
                    id,
                    name: body.name,
                    dimension: 'minecraft:overworld',
                    categoryOptions: copy(body.categoryOptions),
                    overallArea: copy(body.overallArea),
                    scan: body.scan ? copy(body.scan) : null,
                    ...(Array.isArray(body.supportBlockAssignments)
                        ? {supportBlockAssignments: copy(body.supportBlockAssignments)} : {}),
                    bindings: body.bindings.map((binding, index) => ({
                        ...copy(binding),
                        id: id + '-' + index,
                        markerArea: area(binding, 'marker'),
                        storageArea: area(binding, 'storage')
                    })),
                    expansion: body.expansion ? {
                        area: copy(body.expansion),
                        direction: body.expansion.direction,
                        step: body.expansion.step,
                        templateCount: body.bindings.length
                    } : null
                };
                window.__editorState.categoryZones = window.__editorState.categoryZones.filter(z => z.id !== id);
                window.__editorState.categoryZones.push(zone);
                window.__lastSavedBody = copy(body);
                return {
                    revision: window.__editorState.revision,
                    categoryZones: copy(window.__editorState.categoryZones)
                };
            }
            return original(path, options);
        };
    }""")


def test_real_backend_support_query_four_quartz_rebind_refresh_rescan_and_save(
    redesign_page: Any,
) -> None:
    page = redesign_page
    install_real_support_backend(page)

    # Open saved scan zone -> shows last-check stats AND fires ONE read-only query
    page.locator('[data-coordinate-id="scan-zone-1"]').click()
    page.wait_for_function("window.__scanRequests.length === 1")
    init_req = page.evaluate("window.__scanRequests[0]")
    assert init_req["supportSelectionOnly"] is True
    assert "refreshMarkers" not in init_req
    assert "previousScan" not in init_req
    assert init_req["scan"] is not None
    assert init_req["supportBlockAssignments"] == [
        {
            "itemId": "minecraft:quartz_block",
            "dimension": "minecraft:overworld",
            "position": {"x": 108, "y": 64, "z": 380},
        }
    ]
    # Read-only query (bindings: []) MUST NOT wipe last-check stats or disable save
    assert page.locator("#overview-valid-value").text_content() == "15 / 16 片"
    assert page.locator("#overview-abnormal-value").text_content() == "1 片"
    assert page.locator("#overview-skipped-value").text_content() == "1 个"
    assert page.locator('#coordinate-form button[type="submit"]').is_enabled()

    # Switching tabs repeatedly MUST NOT fire duplicate read-only queries
    page.locator("#zone-tab-classification").click()
    page.locator("#zone-tab-storage").click()
    page.locator("#zone-tab-overview").click()
    page.locator("#zone-tab-classification").click()
    assert page.evaluate("window.__scanRequests.length") == 1
    assert page.locator("#support-legacy-notice").is_hidden()

    # Pick all 4 quartz variants independently
    # 1) quartz_block -> 第 8 列 (has minecraft:iron_ingot display item -> rendered as 铁锭 + icon)
    qb_card = page.locator('[data-item-id="minecraft:quartz_block"]')
    qb_card.get_by_role("button", name="更换").click()
    # Must NOT auto-select first candidate (confirm disabled until user inputs/clicks a candidate)
    assert qb_card.get_by_role("button", name="确认更换").is_disabled()
    qb_card.locator(".support-picker-list-toggle").click()
    tile8 = qb_card.locator(".support-column-tile", has_text="第 8 列")
    assert "铁锭" in tile8.text_content()
    assert "X 107, Y 64, Z 378" in tile8.text_content()
    tile8.click()
    assert "铁锭" in qb_card.locator(".support-picker-preview").text_content()
    qb_card.get_by_role("button", name="确认更换").click()
    assert "已指定 · 第 8 列" in qb_card.text_content()
    assert "minecraft:iron_ingot" in page.evaluate("window.__iconRequests")

    # Picking participated in verificationFingerprint -> Save disabled, Overview keeps last-check stats
    assert page.locator('#coordinate-form button[type="submit"]').is_disabled()
    page.locator("#zone-tab-overview").click()
    assert page.locator("#overview-valid-value").text_content() == "15 / 16 片"
    assert "尚未重新核对" in page.locator("#overview-live-banner").text_content()
    page.locator("#zone-tab-classification").click()

    # 2) smooth_quartz -> 第 9 列 (empty displayItems -> still selectable!)
    sq_card = page.locator('[data-item-id="minecraft:smooth_quartz"]')
    sq_card.get_by_role("button", name="选择位置").click()
    assert sq_card.get_by_role("button", name="确认选位").is_disabled()
    sq_card.locator(".support-picker-list-toggle").click()
    sq_card.locator(".support-column-tile", has_text="第 9 列").click()
    assert "不会被跳过" in sq_card.locator(".support-picker-preview").text_content()
    sq_card.get_by_role("button", name="确认选位").click()

    # 3) quartz_stairs -> 第 10 列 (minecraft:diamond -> 钻石)
    qs_card = page.locator('[data-item-id="minecraft:quartz_stairs"]')
    qs_card.get_by_role("button", name="选择位置").click()
    qs_card.locator(".support-picker-list-toggle").click()
    qs_card.locator(".support-column-tile", has_text="第 10 列").click()
    assert "钻石" in qs_card.locator(".support-picker-preview").text_content()
    qs_card.get_by_role("button", name="确认选位").click()

    # 4) smooth_quartz_stairs -> 第 11 列, then rebind ONLY smooth_quartz_stairs to 第 15 列
    sqs_card = page.locator('[data-item-id="minecraft:smooth_quartz_stairs"]')
    sqs_card.get_by_role("button", name="选择位置").click()
    sqs_card.locator(".support-picker-list-toggle").click()
    sqs_card.locator(".support-column-tile", has_text="第 11 列").click()
    sqs_card.get_by_role("button", name="确认选位").click()
    assert "已指定 · 第 11 列" in sqs_card.text_content()

    sqs_card.get_by_role("button", name="更换").click()
    sqs_card.locator(".support-picker-list-toggle").click()
    sqs_card.locator(".support-column-tile", has_text="第 15 列").click()
    assert "第 11 列 → 第 15 列" in sqs_card.locator(".support-picker-preview").text_content()
    assert "金锭" in sqs_card.locator(".support-picker-preview").text_content()
    sqs_card.get_by_role("button", name="确认更换").click()
    assert "已指定 · 第 15 列" in sqs_card.text_content()
    # Other 3 quartz variants remain completely untouched
    assert "已指定 · 第 8 列" in qb_card.text_content()
    assert "已指定 · 第 9 列" in sq_card.text_content()
    assert "已指定 · 第 10 列" in qs_card.text_content()

    # Confirm layout (核对布局) sends all 4 assignments and enables Save
    page.locator("#zone-tab-layout").click()
    page.locator("#category-scan-apply").click()
    page.wait_for_function("window.__scanRequests.length === 2")
    confirm_req = page.evaluate("window.__scanRequests[1]")
    assert "supportSelectionOnly" not in confirm_req
    assert len(confirm_req["supportBlockAssignments"]) == 4
    save_btn = page.locator('#coordinate-form button[type="submit"]')
    assert save_btn.is_enabled()

    # Save -> PUT sends revision & clean 3-field supportBlockAssignments, nothing leaked into scan,
    # re-initializes from returned revision/categoryZones, and fires ONE read-only query
    save_btn.click()
    page.wait_for_function("window.__saveRequests.length === 1 && window.__scanRequests.length === 3")
    save_call = page.evaluate("window.__saveRequests[0]")
    assert save_call["method"] == "PUT"
    assert save_call["body"]["revision"] == "r1"
    saved_assignments = save_call["body"]["supportBlockAssignments"]
    assert len(saved_assignments) == 4
    for entry in saved_assignments:
        assert set(entry.keys()) == {"itemId", "dimension", "position"}
        assert set(entry["position"].keys()) == {"x", "y", "z"}
    for forbidden in ("supportBlockSelection", "supportBlockAssignments", "supportBlockIds", "supportSelectionOnly"):
        assert forbidden not in save_call["body"]["scan"]
    post_save_query = page.evaluate("window.__scanRequests[2]")
    assert post_save_query["supportSelectionOnly"] is True
    assert len(post_save_query["supportBlockAssignments"]) == 4

    # Refresh markers sends refreshMarkers: true + full assignments, then save carries reverifyScanOnSave
    page.locator("#overview-refresh-markers").click()
    page.wait_for_function("window.__scanRequests.length === 4")
    refresh_req = page.evaluate("window.__scanRequests[3]")
    assert refresh_req["refreshMarkers"] is True
    assert len(refresh_req["supportBlockAssignments"]) == 4
    save_btn.click()
    page.wait_for_function("window.__saveRequests.length === 2 && window.__scanRequests.length === 5")
    refresh_save = page.evaluate("window.__saveRequests[1]")
    assert refresh_save["body"]["reverifyScanOnSave"] is True
    assert refresh_save["body"]["revision"] == "rev-11"
    assert len(refresh_save["body"]["supportBlockAssignments"]) == 4

    # Rescan sends previousScan + full assignments (no scan, no supportSelectionOnly)
    page.locator("#zone-tab-layout").click()
    page.locator("#category-scan-rescan").click()
    page.wait_for_function("window.__scanRequests.length === 6")
    rescan_req = page.evaluate("window.__scanRequests[5]")
    assert "scan" not in rescan_req
    assert "supportSelectionOnly" not in rescan_req
    assert rescan_req["previousScan"] is not None
    assert len(rescan_req["supportBlockAssignments"]) == 4


def test_manual_add_block_recheck_unbind_all_new_zone_and_stale_discard(
    redesign_page: Any,
) -> None:
    page = redesign_page
    install_real_support_backend(page)

    # Open scan zone and wait for initial read-only query
    page.locator('[data-coordinate-id="scan-zone-1"]').click()
    page.wait_for_function("window.__scanRequests.length === 1")
    page.locator("#zone-tab-classification").click()

    # Manually supplement a new block (平滑石英台阶) -> sends read-only query with supportBlockIds,
    # does NOT auto-write to categoryOptions.supportBlock, does NOT disable Save!
    page.locator("#support-add-toggle").click()
    page.locator("#support-custom-input").fill("平滑石英台阶")
    page.locator("#support-custom-add").click()
    page.wait_for_function("window.__scanRequests.length === 2")
    add_req = page.evaluate("window.__scanRequests[1]")
    assert add_req["supportSelectionOnly"] is True
    assert "minecraft:smooth_quartz_slab" in add_req["supportBlockIds"]
    assert "minecraft:smooth_quartz_slab" not in add_req["categoryOptions"]["supportBlock"]
    assert page.locator('#coordinate-form button[type="submit"]').is_enabled()
    slab_card = page.locator('[data-item-id="minecraft:smooth_quartz_slab"]')
    assert slab_card.is_visible()
    slab_card.get_by_role("button", name="选择位置").click()
    slab_card.locator(".support-picker-list-toggle").click()
    assert "第 13 列" in slab_card.text_content()
    assert "绿宝石" in slab_card.text_content()
    slab_card.get_by_role("button", name="取消").click()

    # Unbind ALL existing assignments, even when server echoes old selectedPosition -> draft stays empty!
    page.evaluate("window.__supportMode = 'stale-echo'")
    qb_card = page.locator('[data-item-id="minecraft:quartz_block"]')
    qb_card.get_by_role("button", name="解除").click()
    qb_card.get_by_role("button", name="确认解除").click()
    assert "未指定储存列" in qb_card.text_content()

    # Click Recheck -> stale-echo server returns old selectedPosition, MUST NOT overwrite cleared draft!
    page.locator("#support-toolbar-recheck").click()
    page.wait_for_function("window.__scanRequests.length === 3")
    recheck_req = page.evaluate("window.__scanRequests[2]")
    assert recheck_req["supportSelectionOnly"] is True
    assert recheck_req["supportBlockAssignments"] == []
    assert "未指定储存列" in qb_card.text_content()

    # Switch tabs and back -> cleared draft still empty!
    page.locator("#zone-tab-overview").click()
    page.locator("#zone-tab-classification").click()
    assert "未指定储存列" in qb_card.text_content()

    # Confirm & Save -> PUT body explicitly sends supportBlockAssignments: [] (not omitted/null)
    page.locator("#zone-tab-layout").click()
    page.locator("#category-scan-apply").click()
    page.wait_for_function("window.__scanRequests.length === 4")
    page.locator('#coordinate-form button[type="submit"]').click()
    page.wait_for_function("window.__saveRequests.length === 1 && window.__scanRequests.length === 5")
    saved_body = page.evaluate("window.__saveRequests[0].body")
    assert "supportBlockAssignments" in saved_body
    assert saved_body["supportBlockAssignments"] == []

    # Test stale in-flight read-only query discarded when switching to another zone
    page.evaluate("window.__supportMode = 'normal'; window.__holdReadOnly = true;")
    page.locator("#zone-tab-classification").click()
    page.locator("#support-toolbar-recheck").click()
    page.wait_for_function("window.__scanRequests.length === 6")
    # Switch to manual zone while scan-zone-1 query is still in flight
    page.locator('[data-coordinate-id="manual-zone-1"]').click()
    # Manual zone must NOT fire any read-only query
    assert page.evaluate("window.__scanRequests.length") == 6
    # Release the stale scan-zone-1 read-only query
    page.evaluate("window.__holdReadOnly = false; window.__releaseReadOnly?.();")
    page.wait_for_timeout(50)
    # Manual zone remains untouched and saves without injecting supportBlockAssignments
    page.locator("#zone-tab-storage").click()
    page.locator('[data-storage-choice="box"]').click()
    page.locator('#coordinate-form button[type="submit"]').click()
    page.wait_for_function("window.__saveRequests.length === 2")
    manual_save = page.evaluate("window.__saveRequests[1].body")
    assert "supportBlockAssignments" not in manual_save

    # Brand-new unsaved scan zone (no server ID yet): scan -> pick -> switch tabs -> confirm -> POST save
    page.locator("#add-coordinate").click()
    page.locator("#coordinate-kind-trigger").click()
    page.locator('[data-coordinate-kind="category-zone"]').click()
    page.locator("#coordinate-name").fill("新建实时分类区")
    for corner, coords in (("first", (100, 64, 378)), ("second", (115, 67, 382))):
        for axis, val in zip(("x", "y", "z"), coords):
            page.locator(f"#category-overall-{corner}-{axis}").fill(str(val))
    page.locator("#category-scan-start").click()
    page.wait_for_function("window.__scanRequests.length === 7")
    first_scan = page.evaluate("window.__scanRequests[6]")
    assert "scan" not in first_scan
    assert "previousScan" not in first_scan
    assert "supportSelectionOnly" not in first_scan
    assert first_scan["supportBlockAssignments"] == []

    page.locator("#zone-tab-classification").click()
    new_qb = page.locator('[data-item-id="minecraft:quartz_block"]')
    new_qb.get_by_role("button", name="选择位置").click()
    new_qb.locator(".support-picker-list-toggle").click()
    new_qb.locator(".support-column-tile", has_text="第 12 列").click()
    new_qb.get_by_role("button", name="确认选位").click()
    # Switch tabs while still unsaved -> draft preserved!
    page.locator("#zone-tab-overview").click()
    page.locator("#zone-tab-classification").click()
    assert "已指定 · 第 12 列" in new_qb.text_content()

    page.locator("#zone-tab-layout").click()
    page.locator("#category-scan-apply").click()
    page.wait_for_function("window.__scanRequests.length === 8")
    page.locator('#coordinate-form button[type="submit"]').click()
    page.wait_for_function("window.__saveRequests.length === 3 && window.__scanRequests.length === 9")
    post_save = page.evaluate("window.__saveRequests[2]")
    assert post_save["method"] == "POST"
    assert post_save["body"]["supportBlockAssignments"] == [
        {
            "itemId": "minecraft:quartz_block",
            "dimension": "minecraft:overworld",
            "position": {"x": 111, "y": 64, "z": 380},
        }
    ]
    assert page.evaluate("window.__scanRequests[8].supportSelectionOnly") is True


def test_anomaly_states_dimension_mismatch_conflict_note_unloaded_and_save_failure(
    redesign_page: Any,
) -> None:
    page = redesign_page
    install_real_support_backend(page)

    # Save a cross-dimension assignment via backend state reload (at SAME XYZ 107,64,380 in the_nether)
    page.locator('[data-coordinate-id="scan-zone-1"]').click()
    page.wait_for_function("window.__scanRequests.length === 1")
    # Trigger a save whose server response returns a cross-dimension saved assignment
    page.evaluate("""() => {
        const orig = window.Stowling.request.bind(window.Stowling);
        window.Stowling.request = async (path, options = {}) => {
            const res = await orig(path, options);
            if (path === '/v1/category-zones/scan-zone-1' && options.method === 'PUT' && window.__injectNetherOnSave) {
                window.__injectNetherOnSave = false;
                const target = res.categoryZones.find(z => z.id === 'scan-zone-1');
                if (target) {
                    target.supportBlockAssignments = [
                        {itemId: 'minecraft:quartz_block', dimension: 'minecraft:the_nether', position: {x: 107, y: 64, z: 380}}
                    ];
                }
            }
            return res;
        };
        window.__injectNetherOnSave = true;
    }""")
    page.locator("#zone-tab-storage").click()
    page.locator('[data-storage-choice="mixed"]').click()
    page.locator('#coordinate-form button[type="submit"]').click()
    page.wait_for_function("window.__saveRequests.length === 1 && window.__scanRequests.length === 2")
    page.locator("#zone-tab-classification").click()

    # Cross-dimension assignment MUST NOT match overworld candidate with identical XYZ
    qb_card = page.locator('[data-item-id="minecraft:quartz_block"]')
    assert "the_nether" in qb_card.text_content()
    assert "待核对" in qb_card.text_content()
    qb_card.get_by_role("button", name="重新选择位置").click()
    qb_card.locator(".support-picker-list-toggle").click()
    tile8 = qb_card.locator(".support-column-tile", has_text="第 8 列")
    assert "当前列" not in tile8.text_content()
    qb_card.get_by_role("button", name="取消").click()

    # Switch to anomalies mode (material changed, sliceIndex=-1, available=false, stale=true, conflictNote, empty=[])
    page.evaluate("window.__supportMode = 'anomalies'")
    page.locator("#support-toolbar-recheck").click()
    page.wait_for_function("window.__scanRequests.length === 3")
    assert "待核对" in qb_card.text_content()
    # Actual coordinate stays visible alongside problem text
    assert "X 107, Y 64, Z 380" in qb_card.text_content()
    assert "材质已变化" in qb_card.text_content()
    # conflictNote is shown clearly
    assert "另有额外接收物品规则" in qb_card.text_content()
    # stale item is NOT counted in effective assigned count
    assert "已指定" not in page.locator("#support-count-summary").text_content()
    # sliceIndex === -1 shows raw coordinates and disabled unavailable candidate
    qb_card.get_by_role("button", name="重新选择位置").click()
    qb_card.locator(".support-picker-list-toggle").click()
    bad_tile = qb_card.locator('.support-column-tile[data-position="107,64,380"]')
    assert bad_tile.is_disabled()
    assert "X 107, Y 64, Z 380" in bad_tile.text_content()
    assert "目标方块已拆除" in bad_tile.text_content()
    qb_card.get_by_role("button", name="取消").click()

    # Empty candidates ([]) shows queried-empty state distinct from null
    sq_card = page.locator('[data-item-id="minecraft:smooth_quartz"]')
    assert "未找到该材质的候选储存列" in sq_card.text_content()

    # Chunk unloaded (candidates: null + zone problem) -> keeps old selection, disables picker, recheck recovers
    page.evaluate("window.__supportMode = 'unloaded'")
    page.locator("#support-toolbar-recheck").click()
    page.wait_for_function("window.__scanRequests.length === 4")
    assert page.locator("#support-zone-problem").is_visible()
    assert "区块未加载" in page.locator("#support-zone-problem").text_content()
    assert "X 107, Y 64, Z 380" in qb_card.text_content()
    assert qb_card.get_by_role("button", name="重新选择位置").is_disabled()

    # Fix in-game -> click Recheck inside zone problem banner -> candidates restored!
    page.evaluate("window.__supportMode = 'normal'")
    page.locator("#support-recheck-btn").click()
    page.wait_for_function("window.__scanRequests.length === 5")
    assert page.locator("#support-zone-problem").is_hidden()
    assert qb_card.get_by_role("button", name="重新选择位置").is_enabled()

    # Preview mode stays completely isolated (no HTTP request, no pollution)
    req_before_preview = page.evaluate("window.__scanRequests.length")
    page.locator("#support-preview-toggle").click()
    page.locator('[data-item-id="minecraft:smooth_quartz_stairs"]').get_by_role("button", name="选择位置").click()
    page.locator('[data-item-id="minecraft:smooth_quartz_stairs"] .support-picker-list-toggle').click()
    page.locator('[data-item-id="minecraft:smooth_quartz_stairs"] .support-column-tile', has_text="第 11 列").click()
    page.locator('[data-item-id="minecraft:smooth_quartz_stairs"]').get_by_role("button", name="确认选位").click()
    page.locator("#support-preview-exit").click()
    assert page.evaluate("window.__scanRequests.length") == req_before_preview

    # Save failure -> displays exact error.message and preserves ALL draft changes
    qb_card.get_by_role("button", name="重新选择位置").click()
    qb_card.locator(".support-picker-list-toggle").click()
    qb_card.locator(".support-column-tile", has_text="第 12 列").click()
    qb_card.get_by_role("button", name="确认更换").click()
    page.locator("#zone-tab-layout").click()
    page.locator("#category-scan-apply").click()
    page.wait_for_function("window.__scanRequests.length === 6")
    page.evaluate("window.__saveError = '指定支撑位置所在区块未加载，保存被拒绝'")
    page.locator('#coordinate-form button[type="submit"]').click()
    page.wait_for_function("window.__saveRequests.length === 2")
    assert "指定支撑位置所在区块未加载，保存被拒绝" in page.locator("#editor-status").text_content()
    # Draft selection (第 12 列) is preserved after failed save!
    page.locator("#zone-tab-classification").click()
    assert "已指定 · 第 12 列" in page.locator('[data-item-id="minecraft:quartz_block"]').text_content()


def test_rescan_preserves_ignore_choices_and_independent_group_rules(
    redesign_page: Any,
) -> None:
    page = redesign_page
    install_real_support_backend(page)

    # Inject a newly discovered support block (deepslate_bricks) on rescan & preserve group templates
    page.evaluate("""() => {
        const orig = window.Stowling.request.bind(window.Stowling);
        window.Stowling.request = async (path, options = {}) => {
            const res = await orig(path, options);
            if (path === '/v1/category-zones/scan') {
                const body = JSON.parse(options.body || '{}');
                if (!body.supportSelectionOnly && !body.scan) {
                    res.detectedSupportBlockIds = [
                        'minecraft:quartz_block',
                        'minecraft:smooth_quartz',
                        'minecraft:deepslate_bricks'
                    ];
                    if (body.previousScan?.templates) {
                        res.scan.templates = structuredClone(body.previousScan.templates);
                    }
                    if (res.supportBlockSelection && Array.isArray(res.supportBlockSelection.items)) {
                        if (!res.supportBlockSelection.items.some(i => i.itemId === 'minecraft:deepslate_bricks')) {
                            res.supportBlockSelection.items.push({
                                itemId: 'minecraft:deepslate_bricks',
                                ignoreAsSupport: false,
                                dimension: 'minecraft:overworld',
                                selectedPosition: null,
                                problem: '',
                                conflictNote: '',
                                stale: false,
                                candidates: [{
                                    position: {x: 113, y: 64, z: 380},
                                    sliceIndex: 13,
                                    columnLabel: '第 14 列',
                                    storagePositions: [{x: 113, y: 64, z: 378}],
                                    displayItems: [],
                                    available: true,
                                    reason: ''
                                }]
                            });
                        }
                    }
                }
            }
            return res;
        };
    }""")

    # 0) Brand-new zone first scan STILL recommends detected supports into ignore list
    page.locator("#add-coordinate").click()
    page.locator("#coordinate-kind-trigger").click()
    page.locator('[data-coordinate-kind="category-zone"]').click()
    page.locator("#category-setup-trigger").click()
    page.locator('#category-setup-menu [data-category-value="scan"]').click()
    for corner, coords in (("first", (100, 64, 378)), ("second", (115, 67, 382))):
        for axis, val in zip(("x", "y", "z"), coords):
            page.locator(f"#category-overall-{corner}-{axis}").fill(str(val))
    page.locator("#category-scan-start").click()
    page.wait_for_function("window.__scanRequests.length === 1")
    assert page.locator("#category-ignore-support").is_checked()
    assert "minecraft:smooth_quartz" in page.locator("#category-support-block").input_value()
    assert "minecraft:deepslate_bricks" in page.locator("#category-support-block").input_value()

    # 1) Existing zone — Case 1: uncheck ONE support block (smooth_quartz), save, reopen, rescan
    page.locator("#zone-tab-overview").click()
    page.locator('[data-coordinate-id="scan-zone-1"]').click()
    page.wait_for_function("window.__scanRequests.length === 2")
    page.locator("#zone-tab-classification").click()
    sq_checkbox = page.locator('[data-item-id="minecraft:smooth_quartz"] input[type="checkbox"]')
    qb_checkbox = page.locator('[data-item-id="minecraft:quartz_block"] input[type="checkbox"]')
    assert sq_checkbox.is_checked()
    assert qb_checkbox.is_checked()
    sq_checkbox.uncheck()
    assert not sq_checkbox.is_checked()

    page.locator("#zone-tab-layout").click()
    page.locator("#category-scan-apply").click()
    page.wait_for_function("window.__scanRequests.length === 3")
    page.locator('#coordinate-form button[type="submit"]').click()
    page.wait_for_function("window.__saveRequests.length === 1 && window.__scanRequests.length === 4")
    saved1 = page.evaluate("window.__saveRequests[0].body")
    assert saved1["categoryOptions"]["ignoreSupportBlock"] is True
    assert "minecraft:smooth_quartz" not in saved1["categoryOptions"]["supportBlock"]
    assert "minecraft:quartz_block" in saved1["categoryOptions"]["supportBlock"]

    # Reopen via switching away and back
    page.locator('[data-coordinate-id="manual-zone-1"]').click()
    page.locator('[data-coordinate-id="scan-zone-1"]').click()
    page.wait_for_function("window.__scanRequests.length === 5")
    page.locator("#zone-tab-classification").click()
    assert not sq_checkbox.is_checked()
    assert qb_checkbox.is_checked()

    # Rescan -> smooth_quartz MUST stay unchecked, deepslate_bricks appears selectable & unchecked!
    page.locator("#zone-tab-layout").click()
    page.locator("#category-scan-rescan").click()
    page.wait_for_function("window.__scanRequests.length === 6")
    page.locator("#zone-tab-classification").click()
    assert not sq_checkbox.is_checked()
    assert qb_checkbox.is_checked()
    brick_card = page.locator('[data-item-id="minecraft:deepslate_bricks"]')
    assert brick_card.is_visible()
    assert not brick_card.locator('input[type="checkbox"]').is_checked()
    assert brick_card.get_by_role("button", name="选择位置").is_enabled()

    # Confirm & save -> ignore list matches player choice, group 2 independent rule preserved!
    page.locator("#zone-tab-layout").click()
    page.locator("#category-scan-apply").click()
    page.wait_for_function("window.__scanRequests.length === 7")
    page.locator('#coordinate-form button[type="submit"]').click()
    page.wait_for_function("window.__saveRequests.length === 2 && window.__scanRequests.length === 8")
    saved2 = page.evaluate("window.__saveRequests[1].body")
    assert "minecraft:smooth_quartz" not in saved2["categoryOptions"]["supportBlock"]
    assert "minecraft:deepslate_bricks" not in saved2["categoryOptions"]["supportBlock"]
    assert "minecraft:quartz_block" in saved2["categoryOptions"]["supportBlock"]
    assert saved2["scan"]["templates"][1]["optionsEnabled"] is True
    assert saved2["scan"]["templates"][1]["categoryOptions"]["storageMethod"] == "box"

    # 2) Existing zone — Case 2: uncheck ALL support blocks, save, rescan -> stays ALL unchecked
    page.locator("#zone-tab-classification").click()
    qb_checkbox.uncheck()
    page.locator("#zone-tab-layout").click()
    page.locator("#category-scan-apply").click()
    page.wait_for_function("window.__scanRequests.length === 9")
    page.locator('#coordinate-form button[type="submit"]').click()
    page.wait_for_function("window.__saveRequests.length === 3 && window.__scanRequests.length === 10")
    saved3 = page.evaluate("window.__saveRequests[2].body")
    assert saved3["categoryOptions"]["ignoreSupportBlock"] is False
    assert saved3["categoryOptions"]["supportBlock"] == ""

    page.locator("#zone-tab-layout").click()
    page.locator("#category-scan-rescan").click()
    page.wait_for_function("window.__scanRequests.length === 11")
    page.locator("#zone-tab-classification").click()
    assert not qb_checkbox.is_checked()
    assert not sq_checkbox.is_checked()
    page.locator("#zone-tab-layout").click()
    page.locator("#category-scan-apply").click()
    page.wait_for_function("window.__scanRequests.length === 12")
    page.locator('#coordinate-form button[type="submit"]').click()
    page.wait_for_function("window.__saveRequests.length === 4 && window.__scanRequests.length === 13")
    saved4 = page.evaluate("window.__saveRequests[3].body")
    assert saved4["categoryOptions"]["ignoreSupportBlock"] is False
    assert saved4["categoryOptions"]["supportBlock"] == ""

    # 3) Existing zone — Case 3: unsaved ignore edit -> immediate rescan keeps unsaved edit!
    page.locator("#zone-tab-classification").click()
    sq_checkbox.check()
    assert sq_checkbox.is_checked()
    assert not qb_checkbox.is_checked()
    page.locator("#zone-tab-layout").click()
    page.locator("#category-scan-rescan").click()
    page.wait_for_function("window.__scanRequests.length === 14")
    page.locator("#zone-tab-classification").click()
    assert sq_checkbox.is_checked()
    assert not qb_checkbox.is_checked()
    page.locator("#zone-tab-layout").click()
    page.locator("#category-scan-apply").click()
    page.wait_for_function("window.__scanRequests.length === 15")
    page.locator('#coordinate-form button[type="submit"]').click()
    page.wait_for_function("window.__saveRequests.length === 5 && window.__scanRequests.length === 16")
    saved5 = page.evaluate("window.__saveRequests[4].body")
    assert saved5["categoryOptions"]["ignoreSupportBlock"] is True
    assert saved5["categoryOptions"]["supportBlock"].strip() == "minecraft:smooth_quartz"


def test_area_change_invalidates_old_candidates_and_blocks_confirm(
    redesign_page: Any,
) -> None:
    page = redesign_page
    install_real_support_backend(page)

    # Make backend return shrunk-area candidates when area.secondX <= 104
    page.evaluate("""() => {
        const orig = window.Stowling.request.bind(window.Stowling);
        window.Stowling.request = async (path, options = {}) => {
            const res = await orig(path, options);
            if (path === '/v1/category-zones/scan') {
                const body = JSON.parse(options.body || '{}');
                if (body.area && body.area.secondX <= 104 && res.supportBlockSelection) {
                    const assigned = (body.supportBlockAssignments || []).find(
                        a => a.itemId === 'minecraft:quartz_block'
                    );
                    const outOfRange = assigned && assigned.position.x > 104;
                    res.supportBlockSelection = {
                        supportSelectionAvailable: true,
                        dimension: 'minecraft:overworld',
                        problem: '',
                        items: [{
                            itemId: 'minecraft:quartz_block',
                            ignoreAsSupport: true,
                            dimension: 'minecraft:overworld',
                            selectedPosition: assigned?.position || null,
                            problem: outOfRange ? '原指定位置超出当前总选区范围，请重新选择位置。' : '',
                            conflictNote: '',
                            stale: Boolean(outOfRange),
                            candidates: [{
                                position: {x: 102, y: 64, z: 380},
                                sliceIndex: 2,
                                columnLabel: '第 3 列',
                                storagePositions: [{x: 102, y: 64, z: 378}],
                                displayItems: [],
                                available: true,
                                reason: ''
                            }]
                        }]
                    };
                }
            }
            return res;
        };
    }""")

    # Open scan zone (X=100..115) and wait for initial live candidates
    page.locator('[data-coordinate-id="scan-zone-1"]').click()
    page.wait_for_function("window.__scanRequests.length === 1")

    # Switching tabs or changing storage method MUST NOT lose valid candidates
    page.locator("#zone-tab-storage").click()
    page.locator('[data-storage-choice="mixed"]').click()
    page.locator("#zone-tab-overview").click()
    page.locator("#zone-tab-classification").click()
    qb_card = page.locator('[data-item-id="minecraft:quartz_block"]')
    assert qb_card.get_by_role("button", name="更换").is_enabled()
    assert page.evaluate("window.__scanRequests.length") == 1

    # Case A & C: open picker drawer and pick old 第 12 列 (X=111), THEN shrink overall X2 to 104!
    qb_card.get_by_role("button", name="更换").click()
    assert qb_card.locator(".support-picker-drawer").is_visible()
    qb_card.locator(".support-picker-list-toggle").click()
    qb_card.locator(".support-column-tile", has_text="第 12 列").click()
    assert qb_card.get_by_role("button", name="确认更换").is_enabled()

    page.locator("#zone-tab-layout").click()
    page.locator("#category-overall-second-x").fill("104")
    page.locator("#zone-tab-classification").click()

    # Old picker MUST be closed, old candidates forbidden, banner prompts rescan, old saved coord kept as 待核对
    assert qb_card.locator(".support-picker-drawer").count() == 0
    assert page.locator("#support-legacy-notice").is_hidden()
    assert page.locator("#support-zone-problem").is_visible()
    assert "重新扫描" in page.locator("#support-zone-problem").text_content()
    assert "待核对" in qb_card.text_content()
    assert "X 108, Y 64, Z 380" in qb_card.text_content()
    assert qb_card.get_by_role("button", name="重新选择位置").is_disabled()
    assert page.locator('#coordinate-form button[type="submit"]').is_disabled()

    # Case B: shrink during an in-flight read-only query -> late response MUST be discarded!
    page.evaluate("window.__holdReadOnly = true;")
    page.locator("#zone-tab-layout").click()
    page.locator("#category-overall-second-x").fill("115")
    page.wait_for_function("window.__scanRequests.length === 2")
    # Shrink back to 104 while query #2 (for 100..115) is still in flight
    page.locator("#category-overall-second-x").fill("104")
    page.evaluate("window.__holdReadOnly = false; window.__releaseReadOnly?.();")
    page.wait_for_timeout(50)
    page.locator("#zone-tab-classification").click()
    assert qb_card.locator(".support-picker-drawer").count() == 0
    assert qb_card.get_by_role("button", name="重新选择位置").is_disabled()
    assert "待核对" in qb_card.text_content()
    assert "X 108, Y 64, Z 380" in qb_card.text_content()

    # Case D: click "去重新扫描 →", rescan new X=100..104 area -> ONLY new candidate (第 3 列 X=102) appears!
    page.locator("#support-recheck-btn").click()
    assert page.locator("#zone-tab-layout").get_attribute("aria-selected") == "true"
    page.locator("#category-scan-rescan").click()
    page.wait_for_function("window.__scanRequests.length === 3")
    page.locator("#zone-tab-classification").click()
    assert page.locator("#support-zone-problem").is_hidden()
    assert "待核对" in qb_card.text_content()
    qb_card.get_by_role("button", name="重新选择位置").click()
    qb_card.locator(".support-picker-list-toggle").click()
    assert qb_card.locator(".support-column-tile").count() == 1
    assert "第 3 列" in qb_card.locator(".support-column-tile").text_content()
    assert "第 12 列" not in qb_card.text_content()
    qb_card.locator(".support-column-tile", has_text="第 3 列").click()
    qb_card.get_by_role("button", name="确认更换").click()
    assert "已指定 · 第 3 列" in qb_card.text_content()

    page.locator("#zone-tab-layout").click()
    page.locator("#category-scan-apply").click()
    page.wait_for_function("window.__scanRequests.length === 4")
    page.locator('#coordinate-form button[type="submit"]').click()
    page.wait_for_function("window.__saveRequests.length === 1 && window.__scanRequests.length === 5")
    saved = page.evaluate("window.__saveRequests[0].body")
    assert saved["supportBlockAssignments"] == [
        {
            "itemId": "minecraft:quartz_block",
            "dimension": "minecraft:overworld",
            "position": {"x": 102, "y": 64, "z": 380},
        }
    ]


def test_support_picker_direct_coordinate_input_paste_storage_and_nearest(
    redesign_page: Any,
) -> None:
    page = redesign_page
    install_real_support_backend(page)

    # Inject a larger unsorted candidate set for quartz_block to verify sorting, filtering,
    # direct coordinate entry, F3+C paste, storage-coord auto-match, and nearest-3 suggestions.
    page.evaluate("""() => {
        const orig = window.Stowling.request.bind(window.Stowling);
        window.Stowling.request = async (path, options = {}) => {
            const res = await orig(path, options);
            if (path === '/v1/category-zones/scan' && res.supportBlockSelection?.items) {
                const qb = res.supportBlockSelection.items.find(i => i.itemId === 'minecraft:quartz_block');
                if (qb) {
                    qb.candidates = [
                        {
                            position: {x: 63423, y: 208, z: 63566},
                            sliceIndex: 298,
                            columnLabel: '第 299 列',
                            storagePositions: [{x: 63423, y: 205, z: 63566}],
                            displayItems: ['minecraft:iron_ingot'],
                            available: true,
                            reason: ''
                        },
                        {
                            position: {x: 63424, y: 202, z: 63545},
                            sliceIndex: 2,
                            columnLabel: '第 3 列',
                            storagePositions: [{x: 63423, y: 201, z: 63545}],
                            displayItems: ['minecraft:torch'],
                            available: true,
                            reason: ''
                        },
                        {
                            position: {x: 63424, y: 204, z: 63560},
                            sliceIndex: 240,
                            columnLabel: '第 241 列',
                            storagePositions: [{x: 63423, y: 205, z: 63560}],
                            displayItems: [],
                            available: true,
                            reason: ''
                        },
                        {
                            position: {x: 63424, y: 204, z: 63565},
                            sliceIndex: 310,
                            columnLabel: '第 311 列',
                            storagePositions: [{x: 63423, y: 205, z: 63565}],
                            displayItems: ['minecraft:diamond'],
                            available: false,
                            reason: '方块材质已变化'
                        }
                    ];
                }
            }
            return res;
        };
    }""")

    page.locator('[data-coordinate-id="scan-zone-1"]').click()
    page.wait_for_function("window.__scanRequests.length === 1")
    page.locator("#zone-tab-classification").click()

    qb_card = page.locator('[data-item-id="minecraft:quartz_block"]')
    qb_card.get_by_role("button", name="更换").click()

    # Candidate list MUST be collapsed by default
    list_toggle = qb_card.locator(".support-picker-list-toggle")
    assert list_toggle.get_attribute("aria-expanded") == "false"
    assert qb_card.locator(".support-picker-list-body").is_hidden()

    x_in = qb_card.locator('[data-picker-axis="x"]')
    y_in = qb_card.locator('[data-picker-axis="y"]')
    z_in = qb_card.locator('[data-picker-axis="z"]')
    confirm_btn = qb_card.get_by_role("button", name="确认更换")

    # 1) Direct X/Y/Z input -> exact match on support block coordinate
    x_in.fill("63424")
    y_in.fill("204")
    z_in.fill("63560")
    assert confirm_btn.is_enabled()
    assert "第 241 列" in qb_card.locator(".support-picker-preview").text_content()
    assert "不会被跳过" in qb_card.locator(".support-picker-preview").text_content()

    # 2) Typing a target storage container coordinate -> auto-matches owning column with pill
    x_in.fill("63423")
    y_in.fill("205")
    z_in.fill("63566")
    assert confirm_btn.is_enabled()
    preview_text = qb_card.locator(".support-picker-preview").text_content()
    assert "已按目标储存列自动定位到 第 299 列" in preview_text
    assert "铁锭" in preview_text

    # 3) Typing unavailable coordinate -> shows clear reason and disables confirm
    x_in.fill("63424")
    y_in.fill("204")
    z_in.fill("63565")
    assert confirm_btn.is_disabled()
    assert "方块材质已变化" in qb_card.locator(".support-picker-match-area").text_content()

    # 4) Typing near-miss coordinate -> shows nearest available candidates, click fills and matches
    x_in.fill("63424")
    y_in.fill("204")
    z_in.fill("63561")
    assert confirm_btn.is_disabled()
    match_area = qb_card.locator(".support-picker-match-area")
    assert "未在当前候选列中精确找到" in match_area.text_content()
    nearest_btns = match_area.locator(".support-nearest-btn")
    assert nearest_btns.count() == 3
    assert "第 241 列" in nearest_btns.nth(0).text_content()
    assert "距 1 格" in nearest_btns.nth(0).text_content()
    nearest_btns.nth(0).click()
    assert x_in.input_value() == "63424"
    assert y_in.input_value() == "204"
    assert z_in.input_value() == "63560"
    assert confirm_btn.is_enabled()

    # 5) Paste Minecraft F3+C /execute tp command -> auto-splits & floors to 第 3 列 (63424, 202, 63545)
    qb_card.locator(".support-picker-clear-btn").click()
    assert x_in.input_value() == ""
    assert confirm_btn.is_disabled()
    x_in.evaluate("""(el) => {
        const dt = new DataTransfer();
        dt.setData('text/plain', '/execute in minecraft:overworld run tp @s 63424.75 202.00 63545.25 10.0 20.0');
        el.dispatchEvent(new ClipboardEvent('paste', {clipboardData: dt, bubbles: true, cancelable: true}));
    }""")
    assert x_in.input_value() == "63424"
    assert y_in.input_value() == "202"
    assert z_in.input_value() == "63545"
    assert "第 3 列" in qb_card.locator(".support-picker-preview").text_content()
    assert confirm_btn.is_enabled()

    paste_coordinates(z_in, "/setblock 63424 204 63560 minecraft:chest{Items:[{Slot:0b,count:48}]}")
    assert [field.input_value() for field in (x_in, y_in, z_in)] == ["63424", "204", "63560"]
    assert "第 241 列" in qb_card.locator(".support-picker-preview").text_content()
    assert confirm_btn.is_enabled()

    # 6) Expand collapsible candidate list -> sorted ascending by column number & supports empty filter
    list_toggle.click()
    assert list_toggle.get_attribute("aria-expanded") == "true"
    tiles = qb_card.locator(".support-column-tile")
    headings = [tiles.nth(i).locator("strong").text_content() for i in range(tiles.count())]
    assert headings == ["第 3 列", "第 241 列", "第 299 列", "第 311 列"]

    qb_card.locator('[data-picker-filter="empty"]').click()
    assert tiles.count() == 1
    assert "第 241 列" in tiles.nth(0).text_content()

    # 7) Confirm via Enter key inside coordinate input (without submitting outer form)
    x_in.fill("63424")
    y_in.fill("204")
    z_in.fill("63560")
    z_in.press("Enter")
    assert "已指定 · 第 241 列" in qb_card.text_content()
    assert page.evaluate("window.__saveRequests.length") == 0


def test_support_picker_candidate_strip_many_tiles_do_not_overlap(
    redesign_page: Any,
) -> None:
    page = redesign_page
    install_real_support_backend(page)

    page.evaluate("""() => {
        const orig = window.Stowling.request.bind(window.Stowling);
        window.Stowling.request = async (path, options = {}) => {
            const res = await orig(path, options);
            if (path === '/v1/category-zones/scan' && res.supportBlockSelection?.items) {
                const qb = res.supportBlockSelection.items.find(i => i.itemId === 'minecraft:quartz_block');
                if (qb) {
                    qb.candidates = Array.from({length: 36}, (_, idx) => ({
                        position: {x: 63436, y: 206, z: 63540 + idx},
                        sliceIndex: 500 + idx,
                        columnLabel: `第 ${501 + idx} 列`,
                        storagePositions: [{x: 63435, y: 206, z: 63540 + idx}],
                        displayItems: idx % 3 === 0 ? ['minecraft:iron_ingot', 'minecraft:redstone'] : [],
                        available: idx !== 5,
                        reason: idx === 5 ? '方块材质已变化' : ''
                    }));
                }
            }
            return res;
        };
    }""")

    page.locator('[data-coordinate-id="scan-zone-1"]').click()
    page.wait_for_function("window.__scanRequests.length === 1")
    page.locator("#zone-tab-classification").click()

    qb_card = page.locator('[data-item-id="minecraft:quartz_block"]')
    qb_card.get_by_role("button", name="更换").click()
    qb_card.locator(".support-picker-list-toggle").click()

    layout = qb_card.locator(".support-column-strip").evaluate("""(strip) => {
        const tiles = [...strip.querySelectorAll('.support-column-tile')];
        const cols = getComputedStyle(strip).gridTemplateColumns.split(' ').length;
        const overflowed = [];
        for (let i = 0; i < tiles.length; i++) {
            const r = tiles[i].getBoundingClientRect();
            const last = tiles[i].lastElementChild.getBoundingClientRect();
            if (last.bottom > r.bottom + 0.5) {
                overflowed.push({index: i, bottomDiff: last.bottom - r.bottom});
            }
        }
        const overlaps = [];
        for (let i = 0; i + cols < tiles.length; i++) {
            const upper = tiles[i].getBoundingClientRect();
            const lower = tiles[i + cols].getBoundingClientRect();
            if (upper.bottom > lower.top + 0.5) {
                overlaps.push({index: i, upperBottom: upper.bottom, lowerTop: lower.top});
            }
        }
        return {
            count: tiles.length,
            scrollHeight: strip.scrollHeight,
            clientHeight: strip.clientHeight,
            firstTileHeight: tiles[0].getBoundingClientRect().height,
            overflowed,
            overlaps
        };
    }""")

    assert layout["count"] == 36
    assert layout["scrollHeight"] > layout["clientHeight"]
    assert layout["firstTileHeight"] >= 90
    assert layout["overflowed"] == []
    assert layout["overlaps"] == []




