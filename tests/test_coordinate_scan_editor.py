from typing import Any

import pytest

from test_coordinate_binding_options_editor import editor_page
from test_coordinate_editor import NODE, run_model
from test_coordinate_scan_template import mark_cell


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
def test_scan_skip_empty_marker_groups_defaults_false_and_round_trips() -> None:
    result = run_model(SCAN_SETUP + """
        const initial = model.resources(directory)[0];
        const defaultPayload = model.payload(initial);
        initial.categoryOptions.scanSkipEmptyMarkerGroups = true;
        const enabledPayload = model.payload(initial);
        const reloaded = model.resources({
            categoryZones: [{...raw, categoryOptions: enabledPayload.categoryOptions,
                scan: enabledPayload.scan}]
        })[0];
        process.stdout.write(JSON.stringify({
            defaultOption: initial.originalOptions.scanSkipEmptyMarkerGroups,
            defaultPayload: defaultPayload.categoryOptions.scanSkipEmptyMarkerGroups,
            enabledPayload: enabledPayload.categoryOptions.scanSkipEmptyMarkerGroups,
            reloaded: reloaded.categoryOptions.scanSkipEmptyMarkerGroups
        }));
    """)
    assert result == {
        "defaultOption": False,
        "defaultPayload": False,
        "enabledPayload": True,
        "reloaded": True,
    }


def test_coordinate_experimental_submenu_markup_contract() -> None:
    from pathlib import Path
    from test_task_experimental_settings import markup

    html_path = Path(__file__).resolve().parents[1] / "src/main/resources/stowling-web/coordinates.html"
    parsed = markup(html_path)
    assert "hidden" in parsed.attrs["coordinate-experiment-status"]
    assert "hidden" in parsed.attrs["coordinate-experiments"]
    assert "inert" in parsed.attrs["coordinate-experiments"]
    assert parsed.attrs["coordinate-experiments-toggle"]["aria-expanded"] == "false"
    assert "hidden" in parsed.attrs["coordinate-experiments-panel"]
    assert "inert" in parsed.attrs["coordinate-experiments-panel"]
    assert "coordinate-experiments-panel" in parsed.parents["category-scan-skip-empty-row"]
    assert parsed.order.index("category-bindings") < parsed.order.index(
        "coordinate-experiments"
    ) < parsed.order.index("editor-status")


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
    page.locator("#category-generated-toggle").click()
    page.locator(".category-binding-toggle").click()
    for field in page.locator('[data-binding-region="marker"][data-binding-axis="z"]').all():
        field.fill("4")
    page.locator("#category-scan-apply").click()
    assert save.is_enabled()
    request = page.evaluate("window.__scanRequests.at(-1)")
    assert request["scan"]["templates"][0]["markerArea"]["firstZ"] == 4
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
    board.get_by_label("多数母版").uncheck()
    board.get_by_label("第二组").uncheck()
    assert board.get_by_text("关联绑定组（0）").is_visible()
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
    assert page.locator("#category-details").is_hidden()
    storage_panel = page.locator("#category-scan-storage")
    assert storage_panel.is_visible()
    assert storage_panel.bounding_box()["y"] < page.locator("#category-scan-panel").bounding_box()["y"]
    assert page.locator(".editor-footer").evaluate("el => getComputedStyle(el).position") == "sticky"
    scan_count = page.evaluate("window.__scanRequests.length")
    page.locator("#category-storage-method-trigger").click()
    page.locator('#category-storage-method-menu [data-category-value="mixed"]').click()
    page.locator("#category-bulk-stacks").fill("18")
    page.locator("#category-refill-loose").check()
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
    page.locator("#category-generated-toggle").click()
    assert page.locator("#category-scope-mode-trigger").is_hidden()
    assert page.locator("#category-recognition-mode-trigger").is_hidden()
    page.locator("#category-recognition-expand").click()
    page.locator("#category-ignore-repeated").check()
    assert save.is_disabled()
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
    assert status.get_attribute("data-tone") == "error"
    assert save.get_attribute("title") == status.inner_text()


def test_scan_skip_empty_experimental_submenu_state_isolation_and_computed_styles(
    editor_page: Any,
) -> None:
    page = editor_page
    install_scan_service(page)
    experiments = page.locator("#coordinate-experiments")
    toggle = page.locator("#coordinate-experiments-toggle")
    panel = page.locator("#coordinate-experiments-panel")
    switch = page.locator("#category-scan-skip-empty")
    badge = page.locator("#category-scan-skip-empty-row .category-debug-badge")
    indicator = page.locator("#coordinate-experiment-status")
    debug_mode = page.locator("#task-debug-mode")
    save = page.locator('#coordinate-form button[type="submit"]')

    # Hidden and inert in manual mode and when top-right experimental mode is OFF.
    assert experiments.is_hidden()
    assert experiments.evaluate("el => el.inert") is True
    assert indicator.is_hidden()

    scan_mode(page)
    assert experiments.is_hidden()
    assert experiments.evaluate("el => el.inert") is True

    debug_mode.check()
    assert experiments.is_visible()
    assert experiments.evaluate("el => el.inert") is False
    assert toggle.get_attribute("aria-expanded") == "false"
    assert panel.is_hidden()
    assert panel.evaluate("el => el.inert") is True

    toggle.click()
    assert toggle.get_attribute("aria-expanded") == "true"
    assert panel.is_visible()
    assert panel.evaluate("el => el.inert") is False
    assert badge.inner_text().strip() == "实验性设置"

    # Computed style contract for coordinate page switches and labels.
    assert debug_mode.evaluate(
        "el => [getComputedStyle(el).width, getComputedStyle(el).height]"
    ) == ["42px", "24px"]
    assert switch.evaluate(
        "el => [getComputedStyle(el).width, getComputedStyle(el).height]"
    ) == ["56px", "32px"]
    assert page.locator("#category-scan-skip-empty-row .category-option-label").evaluate(
        "el => getComputedStyle(el).fontSize"
    ) == "13px"

    # Apply scan with experimental switch OFF first, then toggle ON and verify re-confirmation.
    page.locator("#category-scan-start").click()
    page.locator("#category-scan-apply").click()
    assert save.is_enabled()
    assert page.evaluate("window.__scanRequests.at(-1).categoryOptions.scanSkipEmptyMarkerGroups") is False

    switch.check()
    assert save.is_disabled()
    assert indicator.is_visible()
    assert "scan-skip-empty-marker-groups" in indicator.inner_text()
    assert page.locator("#coordinate-experiments-summary").inner_text() == "已启用 1 项"

    # Mock skippedTemplateIds in confirmation response to verify UI summary and save payload.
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
    page.locator("#category-scan-apply").click()
    assert save.is_enabled()
    assert page.evaluate("window.__scanRequests.at(-1).categoryOptions.scanSkipEmptyMarkerGroups") is True
    assert "已跳过 3 个空展示位" in page.locator("#category-scan-status").inner_text()

    # Turning top-right experimental mode OFF hides menu without resetting state or status indicator.
    debug_mode.uncheck()
    assert experiments.is_hidden()
    assert experiments.evaluate("el => el.inert") is True
    assert switch.is_checked()
    assert indicator.is_visible()

    page.locator("#coordinate-name").fill("跳过空展示位扫描区")
    save.click()
    page.wait_for_function("window.__savedScan !== undefined")
    assert page.evaluate("window.__savedScan.categoryOptions.scanSkipEmptyMarkerGroups") is True

    # Switching to manual mode hides the scan-only experimental menu without dropping draft value.
    debug_mode.check()
    page.locator("#category-setup-trigger").click()
    page.locator('#category-setup-menu [data-category-value="manual"]').click()
    assert experiments.is_hidden()
    assert experiments.evaluate("el => el.inert") is True
    assert indicator.is_hidden()
    scan_mode(page)
    assert experiments.is_visible()
    assert switch.is_checked()
    assert indicator.is_visible()
