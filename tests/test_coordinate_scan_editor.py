from typing import Any

import pytest

from test_coordinate_binding_options_editor import editor_page
from test_coordinate_editor import NODE, run_model


SCAN_SETUP = """
    const templateId = '11111111-1111-4111-8111-111111111111';
    const total = {firstX: 0, firstY: 64, firstZ: 0,
        secondX: 9, secondY: 66, secondZ: 5};
    const template = {id: templateId, name: '多数母版', ruleId: 'DIRECT_BLOCK_ID',
        markerArea: {firstX: 1, firstY: 64, firstZ: 3, secondX: 1, secondY: 65, secondZ: 3},
        storageArea: {firstX: 1, firstY: 64, firstZ: 1, secondX: 1, secondY: 64, secondZ: 2},
        ignoredMarkerBlockIds: [], containerOverrides: [],
        optionsEnabled: false, categoryOptions: null,
        standingPlan: {enabled: false, points: []}};
    const scan = {area: total, dimension: 'minecraft:overworld', axis: 'X', step: 1,
        templateIndex: 1, sliceCount: 10, templates: [template],
        blocks: [{position: {x: 1, y: 64, z: 1}, partner: {x: 1, y: 64, z: 2},
            blockId: 'minecraft:chest', kind: 'chest', facing: 'east', turns: 0, upper: false}],
        canvasSize: {columns: 6, rows: 3},
        slices: Array.from({length: 10}, (_, index) => ({index,
            origin: {x: index, y: 64, z: 0}, reason: [0, 2].includes(index) ? '箱体不同' : ''}))};
    const options = {scopeMode: 'single', recognitionMode: 'marker', storageMethod: 'bulk',
        bulkStacks: 27, noCacheLocation: 'inside-box', cacheDestination: '',
        ignoreSupportBlock: false, supportBlock: ''};
    const effective = scan.slices.filter(slice => !slice.reason).map(slice => ({...template,
        id: 'effective-' + slice.index,
        markerArea: {...template.markerArea, firstX: slice.index, secondX: slice.index},
        storageArea: {...template.storageArea, firstX: slice.index, secondX: slice.index}}));
    const raw = {id: 'zone', name: '真实扫描', overallArea: total,
        categoryOptions: options, bindings: effective, expansion: null, scan};
    const directory = {categoryZones: [raw], catalog: {}};
"""


@pytest.mark.skipif(NODE is None, reason="Node.js is required")
def test_reopen_save_and_copy_use_the_separate_mother_and_preserve_skipped_slices() -> None:
    result = run_model(SCAN_SETUP + """
        const value = model.resources(directory)[0];
        const saved = model.payload(value);
        const duplicate = model.copy(value);
        duplicate.bindings[0].name = '副本母版';
        const copied = model.payload(duplicate);
        const reloaded = model.resources({categoryZones: [{...raw, scan: saved.scan}]})[0];
        process.stdout.write(JSON.stringify({value, saved, copied,
            reloaded: model.payload(reloaded), source: model.payload(value)}));
    """)
    assert result["value"]["setupMode"] == "scan"
    assert len(result["value"]["bindings"]) == 1
    assert result["value"]["bindings"][0]["markerRegion"]["first"]["x"] == 1
    assert "expansion" not in result["saved"]
    assert result["saved"]["scan"]["templateIndex"] == 1
    assert result["saved"]["scan"]["slices"][2]["reason"] == "箱体不同"
    assert result["saved"] == result["reloaded"] == result["source"]
    assert result["copied"]["scan"]["templates"][0]["name"] == "副本母版"
    assert result["saved"]["scan"]["templates"][0]["name"] == "多数母版"
    assert result["copied"]["scan"]["canvasSize"] == {"columns": 6, "rows": 3}


@pytest.mark.skipif(NODE is None, reason="Node.js is required")
def test_selection_change_rejects_old_scan_but_reversed_corners_remain_equivalent() -> None:
    result = run_model(SCAN_SETUP + """
        const value = model.resources(directory)[0];
        [value.overallRegion.first, value.overallRegion.second] =
            [value.overallRegion.second, value.overallRegion.first];
        const reversed = model.payload(value);
        value.overallRegion.first.x = 10;
        let error = '';
        try { model.payload(value); } catch (failure) { error = failure.message; }
        process.stdout.write(JSON.stringify({reversed, error}));
    """)
    assert result["reversed"]["scan"]["templateIndex"] == 1
    assert "重新扫描" in result["error"]


@pytest.mark.skipif(NODE is None, reason="Node.js is required")
def test_corrected_ranges_are_written_into_the_mother_without_reusing_effective_bindings() -> None:
    result = run_model(SCAN_SETUP + """
        const value = model.resources(directory)[0];
        value.bindings[0].markerRegion.first.z = 4;
        value.bindings[0].markerRegion.second.z = 4;
        process.stdout.write(JSON.stringify(model.payload(value)));
    """)
    assert result["scan"]["templates"][0]["markerArea"]["firstZ"] == 4
    assert result["bindings"][0]["markerFirstZ"] == 4
    assert result["scan"]["slices"][2]["reason"]


@pytest.mark.skipif(NODE is None, reason="Node.js is required")
def test_logical_display_slot_round_trips_until_its_physical_region_is_redrawn() -> None:
    result = run_model(SCAN_SETUP + """
        scan.markerAnchors = {[templateId]: [{x: 1, y: 64, z: 3}]};
        const value = model.resources(directory)[0];
        const saved = model.payload(value);
        const duplicate = model.payload(model.copy(value));
        const restored = model.resources({categoryZones: [{...raw, scan: saved.scan}]})[0];
        const reloaded = model.payload(restored);
        restored.bindings[0].markerRegion.first.z = 4;
        restored.bindings[0].markerRegion.second.z = 4;
        const redrawn = model.payload(restored);
        process.stdout.write(JSON.stringify({saved, duplicate, reloaded, redrawn}));
    """)
    assert result["saved"] == result["duplicate"] == result["reloaded"]
    assert result["saved"]["scan"]["markerAnchors"] == {
        "11111111-1111-4111-8111-111111111111": [{"x": 1, "y": 64, "z": 3}],
    }
    assert result["redrawn"]["scan"]["markerAnchors"] == {}
    assert result["redrawn"]["scan"]["templates"][0]["markerArea"]["firstZ"] == 4


@pytest.mark.skipif(NODE is None, reason="Node.js is required")
def test_retired_scan_skip_empty_field_is_not_emitted_by_model_payload() -> None:
    result = run_model(SCAN_SETUP + """
        const value = model.resources(directory)[0];
        const saved = model.payload(value);
        process.stdout.write(JSON.stringify({
            hasField: Object.prototype.hasOwnProperty.call(
                saved.categoryOptions, 'scanSkipEmptyMarkerGroups'
            )
        }));
    """)
    assert result == {"hasField": False}


@pytest.mark.skipif(NODE is None, reason="Node.js is required")
def test_retired_scan_flags_are_not_emitted_and_scan_facilities_round_trip() -> None:
    result = run_model(SCAN_SETUP + """
        scan.facilities = [
            {position: {x: 1, y: 64, z: 0}, blockIds: ['minecraft:hopper'], required: true},
            {position: {x: 1, y: 65, z: 4}, blockIds: ['minecraft:barrel', 'minecraft:shulker_box'], required: false}
        ];
        const value = model.resources(directory)[0];
        value.bindings[0].optionsEnabled = true;
        value.bindings[0].categoryOptions = {...value.categoryOptions, storageMethod: 'mixed'};
        const saved = model.payload(value);
        const copied = model.payload(model.copy(value));
        const restored = model.resources({categoryZones: [{...raw,
            categoryOptions: saved.categoryOptions, scan: saved.scan}]})[0];
        const reloaded = model.payload(restored);
        process.stdout.write(JSON.stringify({saved, copied, reloaded}));
    """)
    assert "scanSkipEmptyMarkerGroups" not in result["saved"]["categoryOptions"]
    assert "scanRoleSlotRecognition" not in result["saved"]["categoryOptions"]
    assert "scanRoleSlotRecognition" not in result["saved"]["bindings"][0]["categoryOptions"]
    assert result["saved"]["scan"]["facilities"] == [
        {"position": {"x": 1, "y": 64, "z": 0}, "blockIds": ["minecraft:hopper"], "required": True},
        {"position": {"x": 1, "y": 65, "z": 4},
         "blockIds": ["minecraft:barrel", "minecraft:shulker_box"], "required": False},
    ]
    assert result["saved"] == result["copied"] == result["reloaded"]


def install_scan_service(page: Any) -> None:
    page.evaluate("() => {" + SCAN_SETUP + """
        const original = window.Stowling.request.bind(window.Stowling);
        window.__scanRequests = [];
        window.__scanResult = {scan, bindings: effective};
        window.Stowling.request = async (path, request = {}) => {
            if (path === '/v1/category-zones/scan') {
                const body = JSON.parse(request.body);
                window.__scanRequests.push(body);
                if (window.__holdScan) {
                    await new Promise(resolve => { window.__releaseScan = resolve; });
                }
                return structuredClone({scan: {...(body.scan || scan), slices: scan.slices},
                    bindings: effective});
            }
            if (path.startsWith('/v1/category-zones') && request.body) {
                const body = JSON.parse(request.body);
                window.__savedScan = structuredClone(body);
                const response = await original(path, request);
                const saved = window.__editorState.categoryZones.at(-1);
                saved.scan = body.scan;
                return structuredClone(window.__editorState);
            }
            return original(path, request);
        };
    }
    """)
    for corner, coordinates in (("first", (0, 64, 0)), ("second", (9, 66, 5))):
        for axis, number in zip(("x", "y", "z"), coordinates):
            page.locator(f"#category-overall-{corner}-{axis}").fill(str(number))


def scan_mode(page: Any) -> None:
    page.locator("#category-setup-trigger").click()
    page.locator('#category-setup-menu [data-category-value="scan"]').click()


@pytest.mark.parametrize("width,theme", [(1440, "green"), (390, "gray")])
def test_live_scan_is_corrected_confirmed_saved_and_reopened_with_one_mother(
    editor_page: Any, width: int, theme: str,
) -> None:
    page = editor_page
    page.set_viewport_size({"width": width, "height": 1100})
    page.evaluate("theme => document.documentElement.dataset.theme = theme", theme)
    install_scan_service(page)
    scan_mode(page)
    save = page.locator('#coordinate-form button[type="submit"]')
    assert save.is_disabled()
    assert page.locator("#category-details").is_hidden()
    page.locator("#category-scan-start").click()
    assert page.locator("#category-scan-map").is_visible()
    assert page.locator(".classic-board [data-piece]").count() == 1
    assert page.locator("#category-scan-results li").count() == 2
    assert save.is_disabled()
    page.locator("#scan-tab-rules").click()
    page.locator("#category-generated-toggle").click()
    page.locator(".category-binding-toggle").click()
    for field in page.locator('[data-binding-region="marker"][data-binding-axis="z"]').all():
        field.fill("4")
    page.locator("#editor-jump-apply").click()
    page.locator("#category-scan-apply").click()
    assert save.is_enabled()
    request = page.evaluate("window.__scanRequests.at(-1)")
    assert request["scan"]["templates"][0]["markerArea"]["firstZ"] == 4
    page.locator("#scan-tab-rules").click()
    page.locator("#category-generated-toggle").click()
    page.locator("#coordinate-name").fill("扫描分类区")
    save.click()
    page.wait_for_function("window.__savedScan !== undefined")
    assert page.locator("#category-setup-mode").input_value() == "scan"
    assert page.locator("#category-scan-results li").count() == 2
    assert page.evaluate("window.__savedScan.expansion === undefined")
    page.locator("#duplicate-coordinate").click()
    assert page.locator("#category-scan-map").is_visible()
    assert page.locator("#category-scan-results li").count() == 2


def test_changed_selection_and_late_response_cannot_apply_to_another_range(editor_page: Any) -> None:
    page = editor_page
    install_scan_service(page)
    scan_mode(page)
    page.evaluate("window.__holdScan = true")
    page.locator("#category-scan-start").click()
    page.wait_for_function("Boolean(window.__releaseScan)")
    page.locator("#category-overall-second-x").fill("10")
    page.evaluate("window.__releaseScan()")
    assert page.locator("#category-scan-map").is_hidden()
    assert page.locator('#coordinate-form button[type="submit"]').is_disabled()


def test_discard_restores_manual_draft_and_hidden_details_do_not_trap_native_validation(
    editor_page: Any,
) -> None:
    page = editor_page
    install_scan_service(page)
    page.locator(".category-binding-name").fill("保留手动组")
    scan_mode(page)
    page.locator("#category-scan-start").click()
    page.locator("#category-scan-discard").click()
    page.locator("#category-setup-trigger").click()
    page.locator('#category-setup-menu [data-category-value="manual"]').click()
    assert page.locator(".category-binding-name").input_value() == "保留手动组"
    assert page.locator("#category-scan-panel").is_hidden()


def test_reserved_layout_shows_empty_pair_without_saving_synthetic_blocks(editor_page: Any) -> None:
    page = editor_page
    install_scan_service(page)
    page.evaluate("""() => {
        const scan = window.__scanResult.scan;
        const id = scan.templates[0].id;
        scan.markerAnchors = {[id]: [{x: 1, y: 64, z: 3}]};
        scan.attachmentSlots = {[id]: {x: 1, y: 65, z: 3}};
    }""")
    scan_mode(page)
    page.locator("#category-scan-start").click()
    support = page.get_by_role("img", name="预留展示方块")
    attachment = page.get_by_role("img", name="预留附着方块")
    assert support.locator("use").first.get_attribute("href") == "#direct"
    assert attachment.locator("use").get_attribute("href") == "#checker"
    assert support.get_attribute("transform") == "translate(78 52)"
    assert attachment.get_attribute("transform") == "translate(78 26)"
    page.locator("#category-scan-apply").click()
    scan = page.evaluate("window.__scanRequests.at(-1).scan")
    assert len(scan["blocks"]) == 1
    assert len(scan["attachmentSlots"]) == 1


def test_legacy_two_cell_range_leaves_empty_cell_blank_and_keeps_physical_block(editor_page: Any) -> None:
    page = editor_page
    install_scan_service(page)
    page.evaluate("""() => {
        const scan = window.__scanResult.scan;
        const position = {x: 1, y: 64, z: 3};
        scan.markerAnchors = {[scan.templates[0].id]: [position]};
        scan.blocks.push({position, blockId: "minecraft:iron_ore", kind: "quartz",
            facing: "north", upper: false, turns: 0});
    }""")
    scan_mode(page)
    page.locator("#category-scan-start").click()
    marker = page.locator('.classic-board [aria-label*="minecraft:iron_ore"]')
    assert marker.locator("use").get_attribute("href") == "#direct"
    assert page.locator(".classic-display-slots, use[href='#candidate-slot']").count() == 0
    assert page.get_by_role("button", name="展示方块", exact=True).is_visible()
    assert page.get_by_role("button", name="附着方块", exact=True).is_visible()
    assert page.locator(".classic-board [data-piece]").count() == 2
    page.locator("#category-scan-apply").click()
    assert page.evaluate("window.__scanRequests.at(-1).scan.blocks.length") == 2
    block = page.evaluate("window.__scanRequests.at(-1).scan.blocks[1]")
    assert (block["blockId"], block["kind"]) == ("minecraft:iron_ore", "quartz")


@pytest.mark.parametrize("item", ["torch", "stone_button", "oak_pressure_plate", "item_frame"])
def test_attached_display_keeps_its_support_separate(editor_page: Any, item: str) -> None:
    page = editor_page
    install_scan_service(page)
    page.evaluate("""item => {
        const scan = window.__scanResult.scan;
        const support = {x: 1, y: 64, z: 3};
        const position = item === "stone_button" ? {x: 1, y: 64, z: 4} : {...support, y: 65};
        scan.markerAnchors = {};
        scan.blocks.push(
            {position: support, kind: "quartz", blockId: "minecraft:stone", facing: "north"},
            {position, kind: item === "item_frame" ? "checker" : "quartz", displaySupport: support,
                blockId: "minecraft:" + item, facing: "north"}
        );
    }""", item)
    scan_mode(page)
    page.locator("#category-scan-start").click()
    board = page.locator(".classic-board")
    base = board.get_by_role("button", name="展示方块 · 支撑方块 · minecraft:stone ·", exact=False)
    assert base.locator("use").first.get_attribute("href") == "#direct"
    assert base.locator(".support-badge").is_visible()
    marker = board.get_by_role("button", name=f"附着方块 · minecraft:{item} ·", exact=False)
    assert marker.locator("use").first.get_attribute("href") == "#checker"
    expected = "translate(104 52)" if item == "stone_button" else "translate(78 26)"
    assert marker.get_attribute("transform") == expected
    page.locator("#category-scan-apply").click()
    blocks = page.evaluate("window.__scanRequests.at(-1).scan.blocks")
    assert blocks[2]["displaySupport"] == blocks[1]["position"]
    assert blocks[2]["blockId"] == "minecraft:" + item


def test_palette_attachment_badge_follows_shared_edge(editor_page: Any) -> None:
    page = editor_page
    install_scan_service(page)
    scan_mode(page)
    page.locator("#category-scan-start").click()
    grid = page.locator(".classic-grid")
    page.get_by_role("button", name="展示方块", exact=True).click()
    grid.press("Enter")
    badge = page.locator('.classic-board [data-kind="direct"] .support-badge')
    assert badge.count() == 0
    page.get_by_role("button", name="附着方块", exact=True).click()
    grid.press("ArrowRight")
    grid.press("Enter")
    assert badge.is_visible()
    frame = page.locator('.classic-board [data-kind="checker"]')
    frame.press("ArrowDown")
    assert badge.count() == 0
    page.locator(".classic-undo").click()
    assert badge.is_visible()
    assert page.get_by_role("button", name="方块", exact=True).is_visible()


def mark_cell(page: Any, col: float, row: float, end: tuple[float, float] | None = None) -> None:
    grid = page.locator(".classic-grid")
    grid.scroll_into_view_if_needed()
    bounds = grid.bounding_box()
    assert bounds is not None
    size = bounds["width"] * 26 / float(grid.get_attribute("width"))
    x, y = bounds["x"], bounds["y"]
    page.mouse.move(x + col * size, y + row * size)
    page.mouse.down()
    if end:
        page.mouse.move(x + end[0] * size, y + end[1] * size, steps=3)
    page.mouse.up()


@pytest.mark.parametrize("width", [390, 1440])
def test_scan_modes_keep_group_controls_visible_and_switch_from_the_map(
    editor_page: Any, width: int,
) -> None:
    page = editor_page
    page.set_viewport_size({"width": width, "height": 1080})
    install_scan_service(page)
    page.evaluate("""() => {
        const scan = window.__scanResult.scan;
        for (let i = 1; i <= 14; i++) {
            const group = structuredClone(scan.templates[0]);
            group.id = crypto.randomUUID();
            group.name = '绑定组 ' + i;
            if (i === 14) {
                group.storageArea.firstZ = group.storageArea.secondZ = 5;
            }
            scan.templates.push(group);
        }
    }""")
    scan_mode(page)
    page.locator("#category-scan-start").click()
    board = page.locator("#category-scan-map")
    assert board.get_by_role("button", name="箱子", exact=True).get_attribute(
        "aria-pressed",
    ) == "true"
    grid = board.locator(".classic-grid")
    grid.press("Enter")
    assert board.locator('[data-kind="single"]').count() == 1
    board.get_by_role("button", name="绑定区域", exact=True).click()
    assert grid.get_attribute("tabindex") == "-1"
    assert board.locator("[data-area]").count() == 2
    group_list = board.locator(".area-list")
    actions = board.locator(".area-group-actions")
    before = actions.bounding_box()
    group_list.evaluate("el => { el.scrollTop = el.scrollHeight; }")
    assert group_list.evaluate("el => el.scrollTop") > 0
    assert actions.bounding_box() == before
    board.get_by_label("显示其他组").check()
    assert board.locator("[data-area]").count() == 30
    mark_cell(page, 5.5, 2.5)
    assert actions.get_by_label("当前绑定组名称").input_value() == "绑定组 14"
    assert board.locator('[data-area-tool="storage"]').get_attribute("aria-pressed") == "true"
    assert board.locator("[data-corner]").count() == 4
    board.get_by_role("button", name="站位", exact=True).click()
    assert board.locator(".area-toolbar").is_hidden()
    assert board.locator("[data-area]").count() == 0
    board.get_by_role("button", name="摆放方块", exact=True).click()
    assert grid.get_attribute("tabindex") == "0"
    assert board.locator('[data-kind="single"]').count() == 1


@pytest.mark.parametrize("axis", ["X", "Z"])
def test_shared_station_moves_in_world_coordinates_and_round_trips(
    editor_page: Any, axis: str,
) -> None:
    page = editor_page
    install_scan_service(page)
    page.evaluate("""axis => {
        const scan = window.__scanResult.scan;
        const group = structuredClone(scan.templates[0]);
        group.id = crypto.randomUUID();
        group.name = '第二组';
        group.storageArea.firstZ = group.storageArea.secondZ = 5;
        group.markerArea.firstZ = group.markerArea.secondZ = 4;
        scan.templates.push(group);
        if (axis === 'Z') {
            scan.axis = axis;
            for (const area of [scan.area, ...scan.templates.flatMap(
                item => [item.markerArea, item.storageArea])]) {
                for (const corner of ['first', 'second']) {
                    const x = corner + 'X', z = corner + 'Z';
                    [area[x], area[z]] = [area[z], area[x]];
                }
            }
            for (const point of [scan.blocks[0].position, scan.blocks[0].partner,
                ...scan.slices.map(slice => slice.origin)]) {
                [point.x, point.z] = [point.z, point.x];
            }
        }
    }""", axis)
    if axis == "Z":
        page.locator("#category-overall-second-x").fill("5")
        page.locator("#category-overall-second-z").fill("9")
    scan_mode(page)
    page.locator("#category-scan-start").click()
    board = page.locator("#category-scan-map")
    board.get_by_role("button", name="站位", exact=True).click()
    board.get_by_role("button", name="添加站位").click()
    mark_cell(page, 2.5, 1.5)
    assert board.locator(".station-links input:checked").count() == 0
    board.get_by_label("多数母版").check()
    board.get_by_label("第二组").check()
    board.get_by_role("button", name="移动站位").click()
    board.get_by_role("button", name="取消移动").press("Escape")
    mark_cell(page, 4.5, 0.5)
    board.get_by_role("button", name="右移一格").click()
    pos = {"x": 1, "y": 65, "z": 3} if axis == "X" else {"x": 3, "y": 65, "z": 1}
    label = "X {x} · Y {y} · Z {z}".format(**pos)
    assert board.get_by_label("脚下方块坐标").inner_text() == label
    page.locator("#category-scan-apply").click()
    plans = page.evaluate("window.__scanRequests.at(-1).scan.templates.map(g => g.standingPlan)")
    first, second = (plan["points"][0] for plan in plans)
    assert first["standingId"] == second["standingId"]
    assert first["position"] == second["position"] == pos
    page.locator("#coordinate-name").fill("共享站位")
    page.locator('#coordinate-form button[type="submit"]').click()
    page.wait_for_function("window.__savedScan !== undefined")
    board.get_by_role("button", name="站位", exact=True).click()
    board.get_by_role("button", name="站位 1", exact=True).click()
    assert board.get_by_label("脚下方块坐标").inner_text() == label
    assert board.locator(".station-links input:checked").count() == 2
    assert board.locator(".area-list small").inner_text() == "多数母版、第二组"
    assert board.locator("[data-area] text").count() == 4
    board.get_by_role("button", name="2 · 第二组").click()
    assert set(board.locator("[data-area] text").all_text_contents()) == {"2识", "2储"}
    board.get_by_role("button", name="显示全部").click()
    assert board.locator("[data-area] text").count() == 4
    board.get_by_label("多数母版").uncheck()
    board.get_by_label("第二组").uncheck()
    assert board.get_by_text("关联绑定组（0）").is_visible()
    assert board.locator("[data-area]").count() == 0
    board.get_by_role("button", name="添加站位").click()
    mark_cell(page, 4.5, 0.5)
    assert board.get_by_text("正在编辑：站位 2").is_visible()
    station_one = board.get_by_role("button", name="站位 1", exact=True)
    station_two = board.get_by_role("button", name="站位 2", exact=True)
    station_one.click()
    assert board.get_by_text("正在编辑：站位 1").is_visible()
    assert station_one.get_attribute("aria-pressed") == "true"
    assert station_two.get_attribute("aria-pressed") == "false"
    assert station_one.evaluate("b => getComputedStyle(b).backgroundColor") != (
        station_two.evaluate("b => getComputedStyle(b).backgroundColor")
    )
    board.locator("[data-station].available").click()
    assert board.get_by_text("正在编辑：站位 2").is_visible()
    assert station_two.get_attribute("aria-pressed") == "true"
    board.get_by_role("button", name="删除此站位").click()
    station_one.click()
    assert board.get_by_label("脚下方块坐标").inner_text() == label
    board.get_by_role("button", name="左移一格").click()
    board.get_by_role("button", name="右移一格").click()
    assert page.locator('#coordinate-form button[type="submit"]').is_enabled()
    page.evaluate("delete window.__savedScan")
    page.locator('#coordinate-form button[type="submit"]').click()
    page.wait_for_function("window.__savedScan !== undefined")
    saved = page.evaluate("window.__savedScan.scan")
    assert saved["unassignedStations"] == [{"standingId": first["standingId"], "position": pos}]
    assert all(not g["standingPlan"]["points"] for g in saved["templates"])
    board.get_by_role("button", name="站位", exact=True).click()
    station_one.click()
    assert board.get_by_text("关联绑定组（0）").is_visible()
    board.get_by_label("第二组").check()
    assert board.get_by_text("关联绑定组（1）").is_visible()


@pytest.mark.parametrize("axis,reuse", [("X", False), ("Z", True)])
def test_fill_stations_shares_reachable_floor_and_preserves_manual_plans(
    editor_page: Any, axis: str, reuse: bool,
) -> None:
    page = editor_page
    install_scan_service(page)
    page.evaluate("""([axis, reuse]) => {
        const scan = window.__scanResult.scan;
        scan.axis = axis;
        const point = (z, y) => axis === 'X' ? {x: 1, y, z} : {x: z, y, z: 1};
        const area = p => ({firstX: p.x, secondX: p.x, firstY: p.y,
            secondY: p.y, firstZ: p.z, secondZ: p.z});
        if (axis === 'Z') [scan.area.secondX, scan.area.secondZ] = [5, 9];
        const template = scan.templates[0];
        const group = (name, z, y) => ({...structuredClone(template), id: crypto.randomUUID(),
            name, storageArea: area(point(z, y)), markerArea: area(point(z, 66))});
        const manual = group('手动组', 5, 65);
        manual.standingPlan = {enabled: true, points: [{standingId: 'manual',
            position: point(0, 64), subregionsEnabled: false}]};
        scan.templates = [group('左排', 0, 65), group('右排', 4, 65), manual, group('空组', 3, 64)];
        const block = (z, y, kind, id) => ({position: point(z, y), kind,
            blockId: 'minecraft:' + id, turns: 0, upper: false, facing: 'east'});
        scan.blocks = [block(0, 65, 'single', 'chest'), block(4, 65, 'single', 'chest'),
            block(2, 64, 'quartz', 'stone'), block(1, 64, 'quartz', 'water'),
            block(5, 64, 'quartz', 'stone'), block(5, 66, 'quartz', 'stone')];
        scan.unassignedStations = reuse ? [{standingId: 'spare', position: point(2, 64)}] : [];
    }""", [axis, reuse])
    if axis == "Z":
        page.locator("#category-overall-second-x").fill("5")
        page.locator("#category-overall-second-z").fill("9")
    scan_mode(page)
    page.locator("#category-scan-start").click()
    board = page.locator("#category-scan-map")
    board.get_by_role("button", name="站位", exact=True).click()
    fill = board.get_by_role("button", name="补齐未配站位", exact=True)
    fill.click()
    assert board.locator(".area-help").inner_text() == (
        f"已补齐 2 个绑定组（新增 {0 if reuse else 1} 个站位）。点站位可逐个核对或微调。"
        "以下组附近无合适站立格，请手动选点：空组。")
    fill.click()
    assert board.locator("[data-station]").count() == 2
    assert "没有找到可站立的方块" in board.locator(".area-help").inner_text()
    page.locator("#category-scan-apply").click()
    scan = page.evaluate("window.__scanRequests.at(-1).scan")
    left, right, manual, skipped = [g["standingPlan"] for g in scan["templates"]]
    assert left == right and left["enabled"] and len(left["points"]) == 1
    floor = {"x": 1, "y": 64, "z": 2} if axis == "X" else {"x": 2, "y": 64, "z": 1}
    assert left["points"][0]["position"] == floor
    if reuse:
        assert left["points"][0]["standingId"] == "spare"
    assert scan.get("unassignedStations", []) == []
    assert manual["enabled"] and manual["points"][0]["standingId"] == "manual"
    assert not skipped["points"]


@pytest.mark.parametrize("obstacle", ["wall", "headroom", "unknown-floor", "marker-chest"])
def test_fill_stations_skips_uncertain_or_unreachable_floor(editor_page: Any, obstacle: str) -> None:
    page = editor_page
    install_scan_service(page)
    page.evaluate("""obstacle => {
        const scan = window.__scanResult.scan;
        const block = (z, y, id) => ({position: {x: 1, y, z}, kind: 'quartz',
            blockId: 'minecraft:' + id, turns: 0, upper: false, facing: 'east'});
        const z = obstacle === 'marker-chest' ? 0 : 4;
        scan.blocks.push(block(z, 64, obstacle === 'unknown-floor' ? 'water' : 'stone'));
        if (obstacle === 'wall') scan.blocks.push(block(3, 65, 'stone'), block(3, 66, 'stone'));
        if (obstacle === 'headroom') scan.blocks.push(block(z, 66, 'stone'));
        if (obstacle === 'marker-chest') {
            scan.area.secondZ = 7;
            scan.templates[0].markerArea.firstZ = scan.templates[0].markerArea.secondZ = 7;
            scan.blocks.push({...block(7, 65, 'chest'), kind: 'single'});
        }
    }""", obstacle)
    if obstacle == "marker-chest":
        page.locator("#category-overall-second-z").fill("7")
    scan_mode(page)
    page.locator("#category-scan-start").click()
    page.locator("#category-scan-apply").click()
    board = page.locator("#category-scan-map")
    board.get_by_role("button", name="站位", exact=True).click()
    board.get_by_role("button", name="补齐未配站位", exact=True).click()
    assert board.locator(".area-help").inner_text() == (
        "没有找到可站立的方块。以下组附近无合适站立格，请手动选点：多数母版。")
    assert board.locator("[data-station]").count() == 0
    assert page.locator('#coordinate-form button[type="submit"]').is_enabled()


@pytest.mark.parametrize("surface,reachable", [("stairs", False), ("slab", False), ("stairs", True), ("slab", True)])
def test_fill_stations_checks_center_reach_and_rejects_marginal_edge_only(editor_page: Any, surface, reachable) -> None:
    page = editor_page
    install_scan_service(page)
    page.evaluate("""([surface, reachable]) => {
        const scan = window.__scanResult.scan;
        scan.area.secondZ = 8;
        scan.area.secondY = 70;
        const chest = scan.blocks[0];
        chest.position.y = chest.partner.y = reachable ? 65 : 69;
        const bin = scan.templates[0].storageArea;
        bin.firstY = bin.secondY = chest.position.y;
        scan.blocks.push({position: {x: 1, y: 64, z: reachable ? 4 : 7}, kind: surface,
            blockId: 'minecraft:quartz_' + surface, upper: false, facing: 'north', turns: 0});
    }""", [surface, reachable])
    page.locator("#category-overall-second-z").fill("8")
    page.locator("#category-overall-second-y").fill("70")
    scan_mode(page)
    page.locator("#category-scan-start").click()
    board = page.locator("#category-scan-map")
    board.get_by_role("button", name="站位", exact=True).click()
    fill = board.get_by_role("button", name="补齐未配站位", exact=True)
    fill.click()
    if reachable:
        assert board.locator("[data-station]").count() == 1
        assert board.locator(".station-edge-note").count() == 0
        page.locator("#category-scan-apply").click()
        point = page.evaluate("window.__scanRequests.at(-1).scan.templates[0].standingPlan.points[0]")
        assert point["position"] == {"x": 1, "y": 64, "z": 4}
    else:
        assert board.locator("[data-station]").count() == 0
        assert "没有找到可站立的方块" in board.locator(".area-help").inner_text()


def test_fill_stations_merges_stairs_with_floor_and_uses_non_display_chest_top_fallback(editor_page: Any) -> None:
    page = editor_page
    install_scan_service(page)
    page.evaluate("""() => {
        const scan = window.__scanResult.scan, template = scan.templates[0];
        scan.area.secondZ = 10;
        scan.area.secondY = 71;
        const area = (z0, z1, y) => ({firstX: 1, secondX: 1, firstY: y, secondY: y, firstZ: z0, secondZ: z1});
        const gFar = {...structuredClone(template), id: crypto.randomUUID(), name: '远箱',
            storageArea: area(0, 1, 66), markerArea: area(1, 1, 65)};
        const gMid = {...structuredClone(template), id: crypto.randomUUID(), name: '中箱',
            storageArea: area(2, 3, 70), markerArea: area(2, 2, 69)};
        const gTop = {...structuredClone(template), id: crypto.randomUUID(), name: '顶箱',
            storageArea: area(7, 8, 71), markerArea: area(6, 6, 70)};
        scan.templates = [gFar, gMid, gTop];
        scan.blocks = [
            {position: {x: 1, y: 66, z: 0}, partner: {x: 1, y: 66, z: 1}, kind: 'chest',
                blockId: 'minecraft:chest', upper: false, facing: 'north', turns: 0},
            {position: {x: 1, y: 70, z: 2}, partner: {x: 1, y: 70, z: 3}, kind: 'chest',
                blockId: 'minecraft:chest', upper: false, facing: 'north', turns: 0},
            {position: {x: 1, y: 71, z: 7}, partner: {x: 1, y: 71, z: 8}, kind: 'chest',
                blockId: 'minecraft:chest', upper: false, facing: 'north', turns: 0},
            {position: {x: 1, y: 64, z: 5}, partner: {x: 1, y: 64, z: 6}, kind: 'chest',
                blockId: 'minecraft:chest', upper: false, facing: 'north', turns: 0},
            {position: {x: 1, y: 65, z: 6}, kind: 'stairs',
                blockId: 'minecraft:quartz_stairs', upper: false, facing: 'east', turns: 0},
            {position: {x: 1, y: 65, z: 7}, kind: 'checker',
                blockId: 'minecraft:item_frame', upper: false, facing: 'north', turns: 0},
            {position: {x: 1, y: 65, z: 8}, kind: 'quartz',
                blockId: 'minecraft:quartz_block', upper: false, facing: 'north', turns: 0},
        ];
    }""")
    page.locator("#category-overall-second-z").fill("10")
    page.locator("#category-overall-second-y").fill("71")
    scan_mode(page)
    page.locator("#category-scan-start").click()
    board = page.locator("#category-scan-map")
    board.get_by_role("button", name="站位", exact=True).click()
    board.get_by_role("button", name="补齐未配站位", exact=True).click()
    # Stairs at z=6 covers both 中箱 and 顶箱 (no redundant quartz station at z=8);
    # chest top at z=5 (y=64) covers 远箱 where z=6 center is > 4.5 blocks away.
    assert board.locator("[data-station]").count() == 2
    assert "落位在箱子顶部" in board.locator(".area-help").inner_text()
    page.locator("#category-scan-apply").click()
    plans = {g["name"]: g["standingPlan"]["points"][0]["position"]
             for g in page.evaluate("window.__scanRequests.at(-1).scan.templates")}
    assert plans["中箱"] == {"x": 1, "y": 65, "z": 6}
    assert plans["顶箱"] == {"x": 1, "y": 65, "z": 6}
    assert plans["远箱"] == {"x": 1, "y": 64, "z": 5}


@pytest.mark.parametrize("role", ["anchor", "attachment", "support", "direct"])
def test_reassign_all_stations_excludes_displays_and_preserves_subregions(editor_page: Any, role) -> None:
    page = editor_page
    install_scan_service(page)
    page.evaluate("""role => {
        const scan = window.__scanResult.scan;
        const g = scan.templates[0], p = z => ({x: 1, y: 64, z});
        // Both groups deliberately share a manual point on a display.
        g.standingPlan = {enabled: true, points: [{standingId: 'original',
            position: p(4), subregionsEnabled: true, markerArea: {...g.markerArea},
            storageArea: {...g.storageArea}}]};
        const other = structuredClone(g);
        other.id = crypto.randomUUID();
        other.name = '第二组';
        scan.templates.push(other);
        const floor = z => ({position: p(z), kind: 'quartz', blockId: 'minecraft:stone',
            upper: false, turns: 0, facing: 'north'});
        const display = floor(4), plain = floor(3);
        if (role === 'anchor') scan.markerAnchors = {[g.id]: [p(4)]};
        if (role === 'attachment') {
            scan.markerAnchors = {[g.id]: [p(5)]};
            scan.attachmentSlots = {[g.id]: p(4)};
        }
        if (role === 'support') display.displaySupport = p(4);
        if (role === 'direct') display.kind = 'direct';
        scan.blocks.push(plain, display);
    }""", role)
    scan_mode(page)
    page.locator("#category-scan-start").click()
    board = page.locator("#category-scan-map")
    board.get_by_role("button", name="站位", exact=True).click()
    reassign = board.get_by_role("button", name="重配全部站位", exact=True)
    reassign.click()
    assert board.locator("[data-station]").count() == 1
    assert "已重配 2 个绑定组" in board.locator(".area-help").inner_text()
    assert set(board.locator("[data-area] text").all_text_contents()) == {"1识", "1储", "2识", "2储"}
    page.locator("#category-scan-apply").click()
    first, second = page.evaluate("window.__scanRequests.at(-1).scan.templates.map(g => g.standingPlan.points[0])")
    assert first["position"]["z"] == 3 and first["standingId"] != "original"
    assert second["position"]["z"] == 3 and second["standingId"] == first["standingId"]
    assert first["subregionsEnabled"] and first["storageArea"] == second["storageArea"]


def test_fill_stations_recounts_unassigned_groups_after_each_shared_floor(editor_page: Any) -> None:
    page = editor_page
    install_scan_service(page)
    page.evaluate("""() => {
        const scan = window.__scanResult.scan, template = scan.templates[0];
        scan.area.secondZ = 11;
        const area = (z, y) => ({firstX: 1, secondX: 1, firstY: y, secondY: y, firstZ: z, secondZ: z});
        scan.templates = [0, 1, 3, 4, 7, 10].map((z, i) => ({...structuredClone(template),
            id: crypto.randomUUID(), name: '第' + i + '组', storageArea: area(z, 65),
            markerArea: area(z, 66)}));
        const block = (z, y, kind, id) => ({position: {x: 1, y, z}, kind,
            blockId: 'minecraft:' + id, upper: false, facing: 'north', turns: 0});
        scan.blocks = [0, 1, 3, 4, 7, 10].map(z => block(z, 65, 'single', 'chest'))
            .concat([2, 5, 9].map(z => block(z, 64, 'quartz', 'stone')));
    }""")
    page.locator("#category-overall-second-z").fill("11")
    scan_mode(page)
    page.locator("#category-scan-start").click()
    board = page.locator("#category-scan-map")
    board.get_by_role("button", name="站位", exact=True).click()
    board.get_by_role("button", name="补齐未配站位", exact=True).click()
    assert board.locator(".area-help").inner_text() == "已补齐 6 个绑定组（新增 2 个站位）。点站位可逐个核对或微调。"
    assert board.locator("[data-station]").count() == 2
    assert "站位 1 / 2" in board.locator(".area-toolbar").inner_text()
    board.get_by_role("button", name="下一个站位").click()
    assert "站位 2 / 2" in board.locator(".area-toolbar").inner_text()


def test_scan_storage_policy_stays_outside_details_and_saves_without_reapplying(
    editor_page: Any,
) -> None:
    page = editor_page
    install_scan_service(page)
    scan_mode(page)
    page.locator("#category-scan-start").click()
    page.locator("#category-scan-apply").click()
    save = page.locator('#coordinate-form button[type="submit"]')
    assert save.is_enabled()
    page.locator("#scan-tab-rules").click()
    assert page.locator("#category-details").is_hidden()
    storage_panel = page.locator("#category-scan-storage")
    assert storage_panel.is_visible()
    assert storage_panel.bounding_box()["y"] < page.locator("#category-generated-toggle").bounding_box()["y"]
    assert page.locator(".editor-footer").evaluate("el => getComputedStyle(el).position") == "sticky"
    scan_count = page.evaluate("window.__scanRequests.length")
    page.locator("#category-storage-method-trigger").click()
    page.locator('#category-storage-method-menu [data-category-value="mixed"]').click()
    page.locator("#category-bulk-stacks").fill("18")
    page.locator("#category-refill-loose").check()
    assert save.is_enabled()
    page.locator("#scan-tab-canvas").click()
    assert page.locator("#category-scan-apply").is_disabled()
    assert page.locator("#category-scan-results li").count() == 2
    assert save.is_enabled()
    page.locator("#coordinate-name").fill("混合扫描区")
    save.click()
    page.wait_for_function("window.__savedScan !== undefined")
    assert page.evaluate("window.__scanRequests.length") == scan_count
    assert page.evaluate("window.__savedScan.categoryOptions.storageMethod") == "mixed"
    assert page.evaluate("window.__savedScan.categoryOptions.bulkStacks") == 18
    assert page.evaluate("window.__savedScan.categoryOptions.refillLoose") is True
    assert page.evaluate("window.__savedScan.scan.slices.length") == 10
    page.locator("#scan-tab-rules").click()
    page.locator("#category-generated-toggle").click()
    assert page.locator("#category-scope-mode-trigger").is_hidden()
    assert page.locator("#category-recognition-mode-trigger").is_hidden()
    page.locator("#category-recognition-expand").click()
    page.locator("#category-ignore-repeated").check()
    assert save.is_disabled()
    page.locator("#editor-jump-apply").click()
    assert page.locator("#category-scan-apply").is_enabled()
    page.locator("#category-setup-trigger").click()
    page.locator('#category-setup-menu [data-category-value="manual"]').click()
    assert storage_panel.is_hidden()
    assert page.locator("#category-scope-mode-trigger").is_visible()
    assert page.locator("#category-recognition-mode-trigger").is_visible()


def test_disabled_save_button_explains_block_reason_and_zero_valid_slices(
    editor_page: Any,
) -> None:
    page = editor_page
    install_scan_service(page)
    save = page.locator('#coordinate-form button[type="submit"]')
    status = page.locator("#editor-status")

    page.locator("#add-coordinate").click()
    page.locator("#coordinate-kind-trigger").click()
    page.locator('#coordinate-kind-menu [data-coordinate-kind="point"]').click()
    assert "坐标点草稿" in status.inner_text()
    page.locator("#coordinate-kind-trigger").click()
    page.locator('#coordinate-kind-menu [data-coordinate-kind="category-zone"]').click()
    assert "分类区草稿" in status.inner_text()

    scan_mode(page)
    assert save.is_disabled()
    assert "开始扫描" in status.inner_text()
    assert save.get_attribute("title") == status.inner_text()

    for corner, coordinates in (("first", (0, 64, 0)), ("second", (9, 66, 5))):
        for axis, number in zip(("x", "y", "z"), coordinates):
            page.locator(f"#category-overall-{corner}-{axis}").fill(str(number))
    page.locator("#category-scan-start").click()
    assert save.is_disabled()
    assert "确认母版并应用" in status.inner_text()
    assert save.get_attribute("title") == status.inner_text()

    page.evaluate("""() => {
        const previous = window.Stowling.request.bind(window.Stowling);
        window.Stowling.request = async (path, request = {}) => {
            if (path === '/v1/category-zones/scan') {
                const response = await previous(path, request);
                response.scan.slices = response.scan.slices.map(slice => ({
                    ...slice,
                    reason: '组「测试组」的候选展示位 (1, 64, 3) → (1, 65, 3) 没有有效标记',
                    skippedTemplateIds: []
                }));
                response.bindings = [];
                return response;
            }
            return previous(path, request);
        };
    }""")
    page.locator("#category-scan-apply").click()
    assert save.is_disabled()
    assert "0 / 10 片有效" in status.inner_text()
    assert "实验性设置" not in status.inner_text()
    assert status.get_attribute("data-tone") == "error"
    assert save.get_attribute("title") == status.inner_text()


def test_applied_scan_with_skipped_empty_groups_shows_summary_without_experimental_switch(
    editor_page: Any,
) -> None:
    page = editor_page
    install_scan_service(page)
    save = page.locator('#coordinate-form button[type="submit"]')

    assert page.locator("#coordinate-experiments").count() == 0
    assert page.locator("#category-scan-skip-empty").count() == 0
    assert page.locator("#category-scan-role-slot").count() == 0
    assert page.locator("#coordinate-experiment-status").count() == 0

    scan_mode(page)
    page.evaluate("""() => {
        const previous = window.Stowling.request.bind(window.Stowling);
        window.Stowling.request = async (path, request = {}) => {
            if (path === '/v1/category-zones/scan') {
                const response = await previous(path, request);
                response.scan.slices = response.scan.slices.map((slice, idx) => ({
                    ...slice,
                    reason: '',
                    skippedTemplateIds: idx < 3 ? [response.scan.templates[0].id] : []
                }));
                return response;
            }
            return previous(path, request);
        };
    }""")
    page.locator("#category-scan-start").click()
    page.locator("#category-scan-apply").click()
    assert save.is_enabled()
    assert "已跳过 3 个空展示位" in page.locator("#category-scan-status").inner_text()
    assert page.evaluate(
        "'scanSkipEmptyMarkerGroups' in window.__scanRequests.at(-1).categoryOptions"
    ) is False

    page.locator("#coordinate-name").fill("跳过空展示位扫描区")
    save.click()
    page.wait_for_function("window.__savedScan !== undefined")
    assert page.evaluate(
        "'scanSkipEmptyMarkerGroups' in window.__savedScan.categoryOptions"
    ) is False


def test_replacing_scanned_marker_anchor_with_plain_block_keeps_plain_art_and_clears_anchor(
    editor_page: Any,
) -> None:
    page = editor_page
    install_scan_service(page)
    page.evaluate("""() => {
        const scan = window.__scanResult.scan;
        const pos = {x: 1, y: 64, z: 3};
        scan.markerAnchors = {[scan.templates[0].id]: [pos]};
        scan.blocks.push({position: pos, blockId: "minecraft:white_stained_glass",
            kind: "glass", facing: "north", turns: 0, upper: false});
    }""")
    scan_mode(page)
    page.locator("#category-scan-start").click()
    board = page.locator("#category-scan-map")
    anchor_piece = board.locator('[aria-label*="minecraft:white_stained_glass"]')
    assert anchor_piece.locator("use").first.get_attribute("href") == "#direct"

    anchor_piece.focus()
    anchor_piece.press("Delete")
    board.get_by_role("button", name="方块", exact=True).click()
    grid = board.locator(".classic-grid")
    box = grid.bounding_box()
    assert box is not None
    cell = box["width"] / 6
    page.mouse.click(box["x"] + 3.5 * cell, box["y"] + 2.5 * cell)

    placed = board.locator('.classic-board [data-kind="quartz"]')
    assert placed.count() == 1
    assert placed.locator("use").first.get_attribute("href") == "#quartz"
    assert placed.locator(".support-badge").count() == 0

    board.locator(".classic-undo").click()
    board.locator(".classic-undo").click()
    restored = board.locator('[aria-label*="minecraft:white_stained_glass"]')
    assert restored.locator("use").first.get_attribute("href") == "#direct"

    board.locator(".classic-redo").click()
    board.locator(".classic-redo").click()
    assert board.locator('.classic-board [data-kind="quartz"]').locator("use").first.get_attribute(
        "href"
    ) == "#quartz"

    page.locator("#category-scan-apply").click()
    submitted = page.evaluate("window.__scanRequests.at(-1).scan")
    assert submitted["markerAnchors"] == {}


def test_moving_scanned_attachment_above_double_chest_keeps_double_chest_artwork(
    editor_page: Any,
) -> None:
    page = editor_page
    install_scan_service(page)
    page.evaluate("""() => {
        const scan = window.__scanResult.scan;
        scan.blocks.push(
            {position: {x: 1, y: 64, z: 3}, blockId: "minecraft:quartz_block",
                kind: "quartz", facing: "north", turns: 0, upper: false},
            {position: {x: 1, y: 65, z: 3}, displaySupport: {x: 1, y: 64, z: 3},
                blockId: "minecraft:redstone_wire", kind: "quartz",
                facing: "north", turns: 0, upper: false}
        );
    }""")
    scan_mode(page)
    page.locator("#category-scan-start").click()
    board = page.locator("#category-scan-map")
    chest = board.locator('.classic-board [data-kind="chest"]')
    assert chest.locator("use").first.get_attribute("href") == "#chest"

    attachment = board.locator('[aria-label*="minecraft:redstone_wire"]')
    assert attachment.locator("use").first.get_attribute("href") == "#checker"
    attachment.focus()
    attachment.press("ArrowLeft")

    assert chest.locator("use").first.get_attribute("href") == "#chest"
    assert chest.locator(".support-badge").count() == 0
    moved_attachment = board.locator('.classic-board [data-kind="checker"]')
    assert moved_attachment.count() == 1
    assert moved_attachment.locator("use").first.get_attribute("href") == "#checker"

    page.locator("#category-scan-apply").click()
    blocks = page.evaluate("window.__scanRequests.at(-1).scan.blocks")
    moved_block = next(b for b in blocks if b["blockId"] == "minecraft:redstone_wire")
    assert moved_block["position"] == {"x": 1, "y": 65, "z": 2}
    assert moved_block["displaySupport"] is None


@pytest.mark.parametrize("width,theme", [(1440, "green"), (390, "gray")])
def test_canvas_ux_eraser_replace_redo_zoom_inspector_and_station_batch_links(
    editor_page: Any, width: int, theme: str,
) -> None:
    page = editor_page
    page.set_viewport_size({"width": width, "height": 1100})
    page.evaluate("theme => document.documentElement.dataset.theme = theme", theme)
    install_scan_service(page)
    page.evaluate("""() => {
        const scan = window.__scanResult.scan;
        const second = structuredClone(scan.templates[0]);
        second.id = crypto.randomUUID();
        second.name = '第二组';
        second.storageArea.firstZ = second.storageArea.secondZ = 5;
        second.markerArea.firstZ = second.markerArea.secondZ = 4;
        scan.templates.push(second);
        scan.blocks.push({position: {x: 1, y: 65, z: 4}, blockId: "minecraft:oak_slab",
            kind: "slab", facing: "north", turns: 0, upper: true});
    }""")
    scan_mode(page)
    page.locator("#category-scan-start").click()
    board = page.locator("#category-scan-map")

    slab = board.locator('.classic-board [data-kind="slab"]')
    slab.focus()
    assert "minecraft:oak_slab" in board.locator(".inspector-block").inner_text()
    assert "识别：第二组" in board.locator(".inspector-groups").inner_text()

    board.get_by_role("button", name="附着方块", exact=True).click()
    replace_btn = board.locator(".classic-replace")
    assert replace_btn.is_visible()
    replace_btn.click()
    assert board.locator('.classic-board [data-kind="slab"]').count() == 0
    assert board.locator('.classic-board [data-kind="checker"]').count() == 1

    board.locator(".classic-undo").click()
    assert board.locator('.classic-board [data-kind="slab"]').count() == 1
    assert board.locator(".classic-redo").is_enabled()
    board.locator(".classic-redo").click()
    assert board.locator('.classic-board [data-kind="checker"]').count() == 1

    board.locator(".palette-eraser").click()
    board.locator('.classic-board [data-kind="checker"]').click()
    assert board.locator('.classic-board [data-kind="checker"]').count() == 0

    zoom_in = board.locator(".classic-zoom-in")
    zoom_in.click()
    assert board.locator(".classic-zoom-reset").inner_text() == "125%"
    board.locator(".classic-zoom-reset").click()
    assert board.locator(".classic-zoom-reset").inner_text() == "100%"

    board.locator(".classic-show-overlay").check()
    assert board.locator(".blocks-overlay-box").count() == 4
    assert board.locator("[data-area]").count() == 0
    board.locator(".classic-show-overlay").uncheck()
    assert board.locator(".blocks-overlay-box").count() == 0

    board.get_by_role("button", name="绑定区域", exact=True).click()
    board.get_by_role("button", name="下一组").click()
    assert board.locator(".area-group-name").input_value() == "第二组"

    board.get_by_role("button", name="站位", exact=True).click()
    board.get_by_role("button", name="添加站位").click()
    mark_cell(page, 2.5, 1.5)
    board.get_by_role("button", name="全选").click()
    assert board.locator(".station-links input:checked").count() == 2
    board.get_by_role("button", name="清空").click()
    assert board.locator(".station-links input:checked").count() == 0
    assert board.locator(".classic-inspector").evaluate(
        "el => getComputedStyle(el).fontSize"
    ) == "12px"
    assert board.locator(".slice-modes button[aria-pressed='true']").evaluate(
        "el => getComputedStyle(el).fontSize"
    ) == "13px"
    assert page.evaluate("document.documentElement.scrollWidth <= innerWidth")


def test_merged_role_slot_preview_fills_detected_supports_and_round_trips_facilities(
    editor_page: Any,
) -> None:
    page = editor_page
    install_scan_service(page)
    save = page.locator('#coordinate-form button[type="submit"]')

    assert page.locator("#coordinate-experiments").is_hidden()
    assert page.locator("#category-scan-role-slot").count() == 0
    assert page.locator("#coordinate-experiment-status").is_hidden()

    page.evaluate("""() => {
        const previous = window.Stowling.request.bind(window.Stowling);
        window.Stowling.request = async (path, request = {}) => {
            if (path === '/v1/category-zones/scan') {
                const body = JSON.parse(request.body);
                const response = await previous(path, request);
                if (!body.scan) {
                    response.scan.facilities = [{
                        position: {x: 1, y: 64, z: 0},
                        blockIds: ['minecraft:hopper'],
                        required: true
                    }];
                    response.scan.blocks.push({
                        position: {x: 1, y: 64, z: 0},
                        blockId: 'minecraft:hopper',
                        kind: 'quartz', facing: 'down', turns: 0, upper: false
                    });
                    response.detectedSupportBlockIds = [
                        'minecraft:calcite',
                        'minecraft:smooth_quartz_stairs'
                    ];
                } else {
                    response.detectedSupportBlockIds = [];
                }
                return response;
            }
            return previous(path, request);
        };
    }""")

    scan_mode(page)
    page.locator("#category-scan-start").click()

    assert page.evaluate("'scanRoleSlotRecognition' in window.__scanRequests.at(-1).categoryOptions") is False
    assert page.locator("#category-ignore-support").is_checked()
    assert page.locator("#category-support-block").input_value() == (
        "minecraft:calcite\nminecraft:smooth_quartz_stairs"
    )

    hopper = page.locator('#category-scan-map [aria-label*="minecraft:hopper"]')
    hopper.focus()
    assert "设施（必需）：minecraft:hopper" in page.locator(".inspector-groups").inner_text()

    page.locator("#category-scan-apply").click()
    assert save.is_enabled()
    confirm_req = page.evaluate("window.__scanRequests.at(-1)")
    assert "scanRoleSlotRecognition" not in confirm_req["categoryOptions"]
    assert confirm_req["scan"]["facilities"] == [
        {"position": {"x": 1, "y": 64, "z": 0}, "blockIds": ["minecraft:hopper"], "required": True}
    ]

    page.locator("#coordinate-name").fill("角色附着槽主流程分类区")
    save.click()
    page.wait_for_function("window.__savedScan !== undefined")
    saved_scan = page.evaluate("window.__savedScan")
    assert "scanRoleSlotRecognition" not in saved_scan["categoryOptions"]
    assert saved_scan["categoryOptions"]["ignoreSupportBlock"] is True
    assert "minecraft:calcite" in saved_scan["categoryOptions"]["supportBlock"]
    assert saved_scan["scan"]["facilities"] == [
        {"position": {"x": 1, "y": 64, "z": 0}, "blockIds": ["minecraft:hopper"], "required": True}
    ]


@pytest.mark.skipif(NODE is None, reason="Node.js is required")
def test_scan_marker_refresh_mode_and_retired_station_flag_round_trip() -> None:
    result = run_model(SCAN_SETUP + """
        const baseline = model.resources(directory)[0];
        baseline.reverifyScanOnSave = true;
        const baselinePayload = model.payload(baseline);

        const legacy = model.resources({categoryZones: [{...raw,
            scan: {...scan, refreshMarkersWithTemplate: true,
                markerRefreshMode: 'before-task', preserveStationsOnRescan: true}}]})[0];
        const legacyPayload = model.payload(legacy);
        const reloaded = model.resources({categoryZones: [{...raw, scan: legacyPayload.scan}]})[0];
        const reloadedPayload = model.payload(reloaded);
        process.stdout.write(JSON.stringify({baselinePayload, legacyPayload, reloadedPayload}));
    """)
    assert "refreshMarkersWithTemplate" not in result["baselinePayload"]["scan"]
    assert "preserveStationsOnRescan" not in result["baselinePayload"]["scan"]
    assert result["baselinePayload"]["scan"]["markerRefreshMode"] == "manual"
    assert result["baselinePayload"]["reverifyScanOnSave"] is True

    assert "refreshMarkersWithTemplate" not in result["legacyPayload"]["scan"]
    assert "preserveStationsOnRescan" not in result["legacyPayload"]["scan"]
    assert result["legacyPayload"]["scan"]["markerRefreshMode"] == "before-task"
    assert "reverifyScanOnSave" not in result["legacyPayload"]
    assert "preserveStationsOnRescan" not in result["reloadedPayload"]["scan"]
    assert result["reloadedPayload"]["scan"]["markerRefreshMode"] == "before-task"


def test_scan_marker_refresh_and_station_preservation_main_flow(
    editor_page: Any,
) -> None:
    page = editor_page
    install_scan_service(page)
    save = page.locator('#coordinate-form button[type="submit"]')

    page.evaluate("""() => {
        const previous = window.Stowling.request.bind(window.Stowling);
        window.Stowling.request = async (path, request = {}) => {
            if (path === '/v1/category-zones/scan') {
                const body = JSON.parse(request.body);
                const response = await previous(path, request);
                if (body.refreshMarkers && body.scan) {
                    const updated = JSON.parse(JSON.stringify(body.scan));
                    const display = updated.blocks.find(b => b.position.z === 3);
                    if (display) display.blockId = 'minecraft:emerald_block';
                    else updated.blocks.push({position: {x: 1, y: 64, z: 3},
                        blockId: 'minecraft:emerald_block', kind: 'direct',
                        facing: 'east', turns: 0, upper: false});
                    return {
                        ...response,
                        scan: updated,
                        refreshSummary: {
                            validSlices: 10,
                            totalSlices: 10,
                            recoveredGroups: 2,
                            skippedGroups: 0,
                            updatedDisplayBlocks: 1
                        }
                    };
                }
                if (!body.scan && body.previousScan) {
                    const nextScan = JSON.parse(JSON.stringify(response.scan));
                    nextScan.markerRefreshMode = body.previousScan.markerRefreshMode || 'manual';
                    nextScan.templates[0].standingPlan = JSON.parse(
                        JSON.stringify(body.previousScan.templates[0].standingPlan)
                    );
                    nextScan.unassignedStations = [{
                        standingId: 'unmatched-1',
                        position: {x: 1, y: 64, z: 0}
                    }];
                    return {
                        ...response,
                        scan: nextScan,
                        stationPreservation: {
                            matchedGroups: 1,
                            preservedStations: 1,
                            unassignedStations: 1,
                            skippedReason: null
                        }
                    };
                }
                return response;
            }
            return previous(path, request);
        };
    }""")

    # Baseline: retired coordinate experimental submenu and controls are absent
    assert page.locator("#coordinate-experiments").count() == 0
    assert page.locator("#coordinate-experiment-status").count() == 0
    assert page.locator("#category-scan-refresh-markers").count() == 0
    assert page.locator("#category-scan-preserve-stations").count() == 0

    scan_mode(page)
    page.locator("#category-scan-start").click()
    first_scan_req = page.evaluate("window.__scanRequests.at(-1)")
    assert "previousScan" not in first_scan_req
    page.locator("#scan-tab-setup").click()
    assert page.locator("#category-scan-marker-refresh-row").is_visible()
    assert page.locator("#category-scan-marker-refresh-trigger").inner_text().strip() == "手动更新"

    page.locator("#scan-tab-canvas").click()
    page.locator("#category-scan-apply").click()
    # Main flow: "展示物更新" button is visible without turning on Experimental Mode
    refresh_btn = page.locator("#category-scan-refresh")
    assert refresh_btn.is_visible()
    assert refresh_btn.inner_text().strip() == "展示物更新"

    # Switch "展示物更新" dropdown to "每次任务前自动更新" without invalidating applied state
    page.locator("#scan-tab-setup").click()
    page.locator("#category-scan-marker-refresh-trigger").click()
    page.locator('#category-scan-marker-refresh-menu [data-category-value="before-task"]').click()
    assert save.is_enabled()
    assert page.locator("#category-scan-marker-refresh-trigger").inner_text().strip() == "每次任务前自动更新"

    # Manual "展示物更新" click works in main flow and sets reverifyScanOnSave
    page.locator("#scan-tab-canvas").click()
    refresh_btn.click()
    refresh_req = page.evaluate("window.__scanRequests.at(-1)")
    assert refresh_req["refreshMarkers"] is True
    assert refresh_req["scan"]["markerRefreshMode"] == "before-task"
    assert "refreshMarkersWithTemplate" not in refresh_req["scan"]
    assert "preserveStationsOnRescan" not in refresh_req["scan"]
    assert "恢复 2 组" in page.locator("#category-scan-status").inner_text()

    page.locator("#coordinate-name").fill("展示物更新主流程分类区")
    save.click()
    page.wait_for_function("window.__savedScan !== undefined")
    saved_after_refresh = page.evaluate("window.__savedScan")
    assert saved_after_refresh["reverifyScanOnSave"] is True
    assert saved_after_refresh["scan"]["markerRefreshMode"] == "before-task"
    assert "refreshMarkersWithTemplate" not in saved_after_refresh["scan"]
    assert "preserveStationsOnRescan" not in saved_after_refresh["scan"]

    board = page.locator("#category-scan-map")
    board.get_by_role("button", name="站位", exact=True).click()
    board.get_by_role("button", name="添加站位").click()
    mark_cell(page, 2.5, 1.5)
    board.get_by_role("button", name="全选").click()

    page.locator("#category-scan-rescan").click()

    rescan_req = page.evaluate("window.__scanRequests.at(-1)")
    assert "scan" not in rescan_req
    assert "preserveStationsOnRescan" not in rescan_req["previousScan"]
    assert rescan_req["previousScan"]["markerRefreshMode"] == "before-task"
    assert rescan_req["previousScan"]["templates"][0]["standingPlan"]["enabled"] is True
    assert "已保留 1 个绑定组的站位" in page.locator("#category-scan-status").inner_text()
    assert "另有 1 个站位转入未关联站位" in page.locator("#category-scan-status").inner_text()


@pytest.mark.parametrize("width,theme", [(1440, "green"), (390, "gray")])
def test_rewritten_coordinates_page_library_collapse_search_filter_and_tabs(
    editor_page: Any, width: int, theme: str,
) -> None:
    page = editor_page
    page.set_viewport_size({"width": width, "height": 1000})
    page.evaluate("theme => document.documentElement.dataset.theme = theme", theme)
    install_scan_service(page)

    # Search and kind filters narrow the coordinate library cleanly
    page.locator('#coordinate-kind-filter [data-filter-kind="region"]').click()
    assert page.locator(".coordinate-filter-empty").is_visible()
    page.get_by_role("button", name="清除筛选").click()
    assert page.locator(".coordinate-item").count() >= 1

    page.locator("#coordinate-search").fill("不存在的位置名称")
    assert page.locator(".coordinate-filter-empty").is_visible()
    page.locator("#coordinate-search").fill("")

    # Library collapses cleanly to maximize editor / canvas width
    page.locator("#library-collapse-toggle").click()
    assert page.locator(".coordinate-library").is_hidden()
    assert page.locator("#editor-wide-toggle").get_attribute("aria-pressed") == "true"
    page.locator("#editor-wide-toggle").click()
    assert page.locator(".coordinate-library").is_visible()

    # Scan workflow switches cleanly between 3 workspace tabs
    scan_mode(page)
    assert page.locator("#category-scan-tabs").is_visible()
    assert page.locator("#scan-tab-canvas").is_disabled()
    page.locator("#category-scan-start").click()
    assert page.locator("#scan-tab-canvas").get_attribute("aria-selected") == "true"
    assert page.locator("#category-scan-map").is_visible()
    assert page.locator("#editor-jump-apply").is_visible()
    assert page.evaluate("document.documentElement.scrollWidth <= innerWidth")
