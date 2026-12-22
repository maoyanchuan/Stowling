import json
import shutil
import subprocess
from pathlib import Path
from typing import Any

import pytest


WEB = Path(__file__).resolve().parents[1] / "src/main/resources/stowling-web"
NODE = shutil.which("node")
pytestmark = pytest.mark.skipif(NODE is None, reason="Node.js is required")
COLORS = (
    "white", "orange", "magenta", "light_blue", "yellow", "lime", "pink", "gray",
    "light_gray", "cyan", "purple", "blue", "brown", "green", "red", "black",
)
BOXES = {"minecraft:shulker_box", *(f"minecraft:{color}_shulker_box" for color in COLORS)}
CARTS = {f"minecraft:{cart}" for cart in (
    "minecart", "chest_minecart", "hopper_minecart", "furnace_minecart",
    "tnt_minecart", "command_block_minecart",
)}
MATERIALS = dict.fromkeys(
    BOXES | CARTS | {"minecraft:stone", "minecraft:potion[water]", "example:red_shulker_box"}, 2
)
RUNNER = r"""
const fs = require('node:fs');
const vm = require('node:vm');
class Element {
    /** @param {string} tag @param {string} text */
    constructor(tag = 'div', text = '') {
        this.tagName = tag.toUpperCase(); this.textContent = text;
        this.children = []; this.listeners = {}; this.attributes = {};
        this.value = ''; this.checked = false; this.disabled = false;
        this.dataset = {}; this.style = {}; this.className = '';
        this.classList = {
            /** @param {...string} names @returns {void} */
            add: (...names) => {this.className += ' ' + names.join(' ');},
            /** @returns {void} */
            toggle() {}
        };
    }
    /** @param {...Element} children @returns {void} */
    append(...children) {
        for (const child of children) {
            child.parentElement = this;
            this.children.push(child);
        }
    }
    /** @param {...Element} children @returns {void} */
    replaceChildren(...children) {this.children = children;}
    /** @param {string} key @param {string} value @returns {void} */
    setAttribute(key, value) {this.attributes[key] = value;}
    /** @param {string} type @param {Function} handler @returns {void} */
    addEventListener(type, handler) {(this.listeners[type] ||= []).push(handler);}
    /** @param {string} type @returns {void} */
    emit(type) {
        for (const handler of this.listeners[type] || []) {
            handler({target: this, /** @returns {void} */ preventDefault() {}});
        }
    }
    /** @param {Element} option @returns {void} */
    add(option) {this.append(option);}
    /** @returns {Element} */
    querySelector() {return element('fieldset');}
    /** @returns {null} */
    closest() {return null;}
    /** @param {string} selector @returns {Array<Element>} */
    querySelectorAll(selector) {
        const tags = selector.split(',').map(tag => tag.trim().toUpperCase());
        return this.children.flatMap(child => [child, ...child.querySelectorAll(selector)])
            .filter(child => tags.includes(child.tagName));
    }
    /** @returns {void} */
    focus() {}
}
const elements = new Map();
/** @param {string} id @returns {Element} */
function element(id) {
    if (!elements.has(id)) {
        const tag = id === 'material-boxed-mode' ? 'select' : 'div';
        const node = new Element(tag);
        node.id = id;
        elements.set(id, node);
    }
    return elements.get(id);
}
globalThis.Option = class extends Element {
    /** @param {string} text @param {string} value */
    constructor(text, value) {super('option', text); this.value = value;}
};
globalThis.CustomEvent = class {
    /** @param {string} type @param {object} options */
    constructor(type, options) {this.type = type; this.detail = options.detail;}
};
globalThis.Event = class {
    /** @param {string} type */
    constructor(type) {this.type = type;}
};
const docListeners = {};
globalThis.document = {
    getElementById: element,
    createElement: (tag) => new Element(tag),
    createElementNS: (_ns, tag) => new Element(tag),
    addEventListener(type, handler) {(docListeners[type] ||= []).push(handler);},
    dispatchEvent(event) {
        for (const handler of docListeners[event.type] || []) handler(event);
    }
};
const overrides = JSON.parse(process.argv[3]);
const parameters = {
    targetRef: 'region:delivery',
    sourceZoneRef: 'category-zone:source',
    boxedDelivery: 'true',
    ...overrides
};
let saved = {id: 'saved', name: '自动收集材料',
    steps: [{id: 'step', moduleId: 'COLLECT_SCHEMATIC_MATERIALS', parameters}]};
const posts = [];
let connected;
let pendingAutosave;
globalThis.window = {
    /** @returns {boolean} */ confirm: () => true,
    /** @returns {void} */ addEventListener() {},
    /** @param {Function} callback @returns {number} */
    setTimeout(callback) { pendingAutosave = callback; return 1; },
    /** @returns {void} */
    clearTimeout() { pendingAutosave = undefined; },
    StowlingResourcePicker: {
        load: async () => ({
            coordinates: [],
            regions: [
                {id: "delivery", name: "自动收材料"},
                {id: "stock", name: "普通仓库"},
                {id: "box_store", name: "纯盒成品区", storageEnabled: true, storageMode: "BOX_PURE"},
                {id: "loose_store", name: "散装储存区", storageEnabled: true, storageMode: "NORMAL"}
            ],
            categoryZones: [{id: "source", name: "主分类区", bindings:[{
                storageArea:{firstX:2,secondX:1,firstY:1,secondY:1,firstZ:1,secondZ:1},
                markerArea:{firstX:0,secondX:0,firstY:0,secondY:0,firstZ:0,secondZ:0}}]}],
            catalog: {warehouses: [{id: "w1", name: "综合大仓", members: ["region:stock"]}]}
        }),
        folderOptions: () => [{value: "folder:main", label: "文件夹 · 材料库"}],
        group: () => {}
    },
    StowlingTaskCleanupSettings: {create: () => ({
        setSupplyVisible: () => {}, set: () => {}, resources: () => {}, read: () => ({resumeMode: "CONTINUE"})
    })},
    Stowling: {
        /** @returns {boolean} */ isConnected: () => true,
        /** @param {Function} callback @returns {void} */
        onConnected(callback) {connected = callback;},
        /** @param {string} tag @param {string} css @param {string} text @returns {Element} */
        element: (tag, css, text) => new Element(tag, text),
        /** @returns {void} */ showToast() {},
        /** @param {Error} error @returns {void} */ handleError(error) {throw error;},
        /** @param {string} path @param {object} options @returns {Promise<object>} */
        async request(path, options) {
            if (path.startsWith("/v1/material-history/")) return [{
                id:"first",time:1000,dimension:"world",mode:"INDEPENDENT",packing:"散装",state:"SUCCEEDED",
                chests:[{position:{x:1,y:1,z:1},items:{"minecraft:pearl":5}}],
                required:{"minecraft:pearl":5},existing:{},delivered:{"minecraft:pearl":5},remaining:{}}];
            if (path === "/v1/material-catalog") return [{id:"minecraft:pearl", name:"珍珠", stackSize:16}];
            if (path === "/v1/schematic-materials") return {items:{"minecraft:pearl":2}, unsupported:{}};
            if (path.startsWith("/v1/warehouse-inventory")) return {
                state:"READY", currentDimension:"world", containers:[
                    {dimension:"world",positions:[{x:1,y:1,z:1},{x:2,y:1,z:1}],items:[
                        {itemId:"minecraft:pearl",loose:5,boxed:10},
                        {itemId:"minecraft:pearl",loose:4,boxed:0,key:"custom@stowling:named_item"}]},
                    {dimension:"other",positions:[{x:1,y:1,z:1}],items:[{itemId:"minecraft:pearl",loose:64,boxed:0}]}]};
            if (options) {
                const payload = options.body ? JSON.parse(options.body) : {};
                posts.push({path, method: options.method, payload});
                if (options.method === 'PUT' || options.method === 'POST') {
                    if (path.endsWith('/runs')) return {runId: 'r1', state: 'RUNNING'};
                    if (path.endsWith('/cancel')) return {};
                    saved = {id: 'saved', name: '自动收集材料', ...payload};
                }
            }
            return {revision: 'current', tasks: [saved]};
        }
    }
};
element('material-boxed-options').append(element('material-boxed-mode'));
/** @returns {Element} */
function boxedHeader() {
    return element('material-boxed-settings').children[0].children[0].children[0];
}
/** @returns {Array<string>} */
function preview() {return element('material-preview-items').children.map(row => row.dataset.item ? `${row.dataset.item} × ${row.dataset.count}` : row.textContent);}
/** @param {string} id @param {boolean} checked @returns {void} */
function toggle(id, checked) {
    element(id).checked = checked;
    element(id).emit('change');
    element('material-task-form').emit('input');
}
/** @returns {Promise<void>} */
async function waitForAutosave() {
    pendingAutosave();
    await new Promise(resolve => setImmediate(resolve));
}
(async () => {
    vm.runInThisContext(fs.readFileSync(process.argv[4], 'utf8'));
    vm.runInThisContext(fs.readFileSync(process.argv[5], 'utf8'));
    vm.runInThisContext(fs.readFileSync(process.argv[1], 'utf8'));
    await connected();
    element('material-task-list').children[0].children[0].children[1].emit('click');
    await new Promise(resolve => setImmediate(resolve));
    return await eval(process.argv[2]);
})().then(result => process.stdout.write(JSON.stringify(result))).catch(error => {
    process.stderr.write(error.stack); process.exitCode = 1;
});
"""


def run_ui(expression: str, parameters: dict[str, str] | None = None) -> Any:
    if NODE is None:
        raise RuntimeError("Node.js is unavailable")
    payload = {"materials": json.dumps(MATERIALS), **(parameters or {})}
    completed = subprocess.run(
        [NODE, "-e", RUNNER, str(WEB / "material-collection-ui.js"),
         expression, json.dumps(payload), str(WEB / "settings-ui.js"),
         str(WEB / "task-autosave.js")],
        check=True, capture_output=True, encoding="utf-8",
    )
    return json.loads(completed.stdout)


def test_preview_auto_skips_shulker_boxes_and_merges_water_potions() -> None:
    result = run_ui("""({
        delivery: element('material-delivery-description').textContent,
        rules: element('material-unstackable-description').textContent,
        note: element('material-preview-note').textContent,
        closed: ['source', 'delivery', 'unstackable'].every(key =>
            !element(`material-${key}-settings`).open),
        rows: preview(),
        headerTags: element('material-task-list').children[0].children[0].children.map(c => c.tagName)
    })""")
    assert result["closed"] is True
    assert result["delivery"] == "自动收材料 · 混杂盒交付"
    assert result["rules"] == "默认跳过潜影盒"
    assert "17" in result["note"]
    assert result["headerTags"] == ["H3", "BUTTON", "INPUT"]
    expected = (CARTS | {"minecraft:stone", "minecraft:potion", "example:red_shulker_box"})
    assert set(result["rows"]) == {f"{material} × 2" for material in expected}


def test_minecart_switch_filters_variants_and_preserves_original_materials_on_save() -> None:
    result = run_ui("""(async () => {
        toggle('material-skip-minecarts', true);
        const rows = preview();
        await waitForAutosave();
        return {rows, saved: posts[0].payload.steps[0].parameters, cleanup: posts[0].payload.cleanupPolicy};
    })()""")
    assert set(result["rows"]) == {
        "minecraft:stone × 2",
        "minecraft:potion × 2",
        "example:red_shulker_box × 2",
    }
    assert result["saved"]["deliveryMode"] == "TOP_UP"
    assert result["saved"]["collectShulkerBoxes"] == "false"
    assert result["saved"]["collectMinecarts"] == "false"
    assert result["saved"]["boxedDelivery"] == "true"
    assert "storageExperiments" not in result["cleanup"]
    assert json.loads(result["saved"]["materials"]) == MATERIALS


def test_disabling_all_requested_materials_shows_an_empty_preview_message() -> None:
    result = run_ui("""(() => {
        toggle('material-skip-minecarts', true);
        return {rows: preview()};
    })()""", {"materials": json.dumps({"minecraft:shulker_box": 1, "minecraft:minecart": 2})})
    assert result == {"rows": ["按当前设置无需收集材料"]}


def test_boxed_submenu_folds_without_changing_the_selected_delivery_mode() -> None:
    result = run_ui("""(async () => {
        const header = boxedHeader();
        const initial = element('material-boxed-options').hidden;
        header.emit('click');
        const expanded = header.attributes['aria-expanded'];
        element('material-boxed-mode').value = 'pure';
        element('material-boxed-mode').emit('change');
        element('material-task-form').emit('input');
        const pure = element('material-boxed-mode').value;
        element('material-boxed-mode').value = 'mixed';
        element('material-boxed-mode').emit('change');
        element('material-task-form').emit('input');
        const mixed = element('material-boxed-mode').value;
        header.emit('click');
        const folded = {hidden: element('material-boxed-options').hidden,
            enabled: element('material-boxed-delivery').checked};
        await waitForAutosave();
        return {initial, expanded, pure, mixed, folded, saved: posts[0].payload.steps[0].parameters};
    })()""")
    assert result["initial"] is True
    assert result["expanded"] == "true"
    assert result["pure"] == "pure"
    assert result["mixed"] == "mixed"
    assert result["folded"] == {"hidden": True, "enabled": True}
    assert result["saved"]["boxedDelivery"] == "true"
    assert result["saved"]["singleMaterialBoxes"] == "false"


@pytest.mark.parametrize("single", [False, True])
def test_boxed_switch_preserves_saved_mode_and_disables_both_choices_when_off(single: bool) -> None:
    result = run_ui("""(async () => {
        const restored = element('material-boxed-mode').value;
        toggle('material-boxed-delivery', false);
        const off = {hidden: element('material-boxed-options').hidden,
            modeDisabled: element('material-boxed-mode').disabled,
            summary: element('material-delivery-description').textContent};
        toggle('material-boxed-delivery', true);
        const on = {hidden: element('material-boxed-options').hidden,
            modeDisabled: element('material-boxed-mode').disabled};
        await waitForAutosave();
        return {restored, off, on, saved: posts[0].payload.steps[0].parameters};
    })()""", {"singleMaterialBoxes": str(single).lower()})
    assert result["restored"] == ("pure" if single else "mixed")
    assert result["off"] == {
        "hidden": True, "modeDisabled": True,
        "summary": "自动收材料 · 散装交付",
    }
    assert result["on"] == {"hidden": False, "modeDisabled": False}
    assert result["saved"]["boxedDelivery"] == "true"
    assert result["saved"]["singleMaterialBoxes"] == str(single).lower()


def test_water_options_stay_exclusive_and_source_accepts_regions_and_category_zones() -> None:
    materials = {"minecraft:water_bucket": 2, "minecraft:lava_bucket": 1, "minecraft:minecart": 4}
    result = run_ui("""(async () => {
        const options = element('material-source-zone').children.map(opt => [opt.value, opt.textContent]);
        toggle('material-ice-instead-of-water', true);
        toggle('material-skip-water', true);
        const skipped = {rows: preview(), ice: element('material-ice-instead-of-water').checked};
        toggle('material-ice-instead-of-water', true);
        const ice = {rows: preview(), skipWater: element('material-skip-water').checked};
        const source = element('material-source-zone');
        source.selectedOptions = source.children.filter(option => option.value === 'region:stock');
        source.emit('input');
        element('material-task-form').emit('input');
        await waitForAutosave();
        return {options, skipped, ice, saved: posts.at(-1).payload.steps[0].parameters};
    })()""", {"materials": json.dumps(materials)})
    assert ["category-zone:source", "分类区 · 主分类区"] in result["options"]
    assert ["region:stock", "区域 · 普通仓库"] in result["options"]
    assert all(opt[1] != "全部可用库存" for opt in result["options"])
    assert result["skipped"]["ice"] is False
    assert result["ice"]["skipWater"] is False
    assert "minecraft:ice × 2" in result["ice"]["rows"]
    assert result["saved"]["sourceZoneRef"] == "region:stock"
    assert result["saved"]["targetRef"] == "region:delivery"


def test_card_switch_starts_and_cancels_runs_and_displays_latest_result() -> None:
    result = run_ui("""(async () => {
        const card = element('material-task-list').children[0];
        const runSwitch = card.children[0].children[2];
        const resultNode = card.children[1];
        runSwitch.checked = true;
        runSwitch.emit('change');
        await new Promise(resolve => setImmediate(resolve));
        document.dispatchEvent(new CustomEvent('stowling:refresh-task-status', {
            detail: {pending: [{runId: 'r1', taskId: 'saved', state: 'RUNNING', message: '正在取货'}]}
        }));
        const runningText = resultNode.textContent;
        runSwitch.checked = false;
        runSwitch.emit('change');
        await new Promise(resolve => setImmediate(resolve));
        document.dispatchEvent(new CustomEvent('stowling:refresh-task-status', {detail: {pending: []}}));
        document.dispatchEvent(new CustomEvent('stowling:task-runs-updated', {
            detail: {runs: [{runId: 'r1', taskId: 'saved', state: 'SUCCEEDED', message: '已交付 64 件', updatedAt: '2026-12-09T02:00:00Z'}]}
        }));
        return {
            calls: posts.map(p => [p.method, p.path]),
            runningText,
            doneText: resultNode.textContent
        };
    })()""")
    assert result["calls"] == [
        ["POST", "/v1/tasks/saved/runs"],
        ["POST", "/v1/task-runs/r1/cancel"],
    ]
    assert result["runningText"] == "正在取货"
    assert result["doneText"] == "已交付 64 件"


def test_material_source_preserves_mixed_folder_order() -> None:
    result = run_ui("""(async () => {
        const source = element('material-source-zone');
        source.selectedOptions = source.children.filter(option => option.selected || option.value === 'folder:main');
        source.emit('input');
        element('material-task-form').emit('input');
        await waitForAutosave();
        return posts.at(-1).payload.steps[0].parameters;
    })()""", {"materials": json.dumps({"minecraft:glass": 10})})
    assert "sourceZoneRef" not in result
    assert json.loads(result["sourceZoneRefs"]) == ["category-zone:source", "folder:main"]


def test_manual_boxes_survive_replacing_projection_and_count_stock_once() -> None:
    result = run_ui("""(async () => {
        element("material-clear").emit("click");
        element("material-query").value = "珍珠";
        element("material-quantity").value = "2";
        element("material-unit").value = "box";
        element("material-add").emit("click");
        await waitForAutosave();
        const manual = posts.at(-1).payload.steps[0].parameters;
        element("material-file").files = [{name:"test.litematic",size:1}];
        element("material-file").emit("change");
        await new Promise(resolve => setImmediate(resolve));
        await waitForAutosave();
        const row = element("material-preview-items").children[0];
        return {manual, rows:preview(), stock: row.children[2].textContent, gap:row.children[3].textContent,
            combined:posts.at(-1).payload.steps[0].parameters};
    })()""")
    assert result["manual"]["materials"] == "{}"
    assert json.loads(result["manual"]["manualMaterials"]) == {"minecraft:pearl": 864}
    assert result["combined"]["manualMaterials"] == result["manual"]["manualMaterials"]
    assert result["rows"] == ["minecraft:pearl × 866"]
    assert (result["stock"], result["gap"]) == ("15", "851")


def test_new_material_task_defaults_to_independent_delivery() -> None:
    result = run_ui("""(() => {
        element("new-material-task").emit("click");
        return element("material-mode").value;
    })()""")
    assert result == "INDEPENDENT"


def test_select_region_for_packing_and_switch_back_to_points() -> None:
    result = run_ui("""(async () => {
        const supply = element("material-supply");
        supply.options = supply.children;
        supply.selectedOptions = supply.children.filter(option => option.value === "region:stock");
        supply.emit("input");
        element("material-task-form").emit("input");
        await waitForAutosave();
        const region = posts.at(-1).payload.cleanupPolicy;
        supply.selectedOptions.push({value:"coordinate:p1"},{value:"coordinate:p2"});
        supply.emit("input");
        element("material-task-form").emit("input");
        await waitForAutosave();
        return {region, points:posts.at(-1).payload.cleanupPolicy};
    })()""")
    assert result["region"]["emptyBoxWarehouse"]["warehouseRef"] == "region:stock"
    assert result["region"]["emptyBoxWarehouse"]["enabled"] is True
    assert result["region"]["emptyBoxRefs"] == []
    assert result["points"]["emptyBoxRefs"] == ["coordinate:p1", "coordinate:p2"]
    assert "emptyBoxWarehouse" not in result["points"]


def test_delivery_history_shows_the_chest_and_does_not_infer_pickup_without_a_timestamp() -> None:
    lines = run_ui("""element('material-history-list').children[0].children.map(item => item.textContent)""")
    assert "箱子 (1, 1, 1)" in lines
    assert "交付后未核对" in lines
    assert "珍珠 × 5" in lines
    assert "珍珠 · 需要 5 · 已交 5 · 未交 0" in lines


def test_storage_enabled_region_destination_overrides_boxed_ui_and_warehouse_source_is_available() -> None:
    result = run_ui("""(async () => {
        const sourceValues = element('material-source-zone').children.map(option => option.value);
        const dest = element('material-destination');
        dest.value = 'region:box_store';
        element('material-boxed-delivery').checked = false;
        const supply = element('material-supply');
        supply.options = supply.children;
        supply.selectedOptions = supply.children.filter(option => option.value === 'region:stock');
        supply.emit('input');
        element('material-task-form').emit('input');
        await waitForAutosave();
        const boxNote = element('material-region-storage-note').textContent;
        const boxOptionsVisible = !element('material-boxed-options').hidden;
        const boxCleanup = posts.at(-1).payload.cleanupPolicy;
        dest.value = 'region:loose_store';
        element('material-task-form').emit('input');
        await waitForAutosave();
        const looseNote = element('material-region-storage-note').textContent;
        const looseBoxSettingsHidden = element('material-boxed-settings').children[0].hidden;
        return {sourceValues, boxNote, boxOptionsVisible, boxCleanup, looseNote, looseBoxSettingsHidden};
    })()""", {"boxedDelivery": "false", "materials": json.dumps({"minecraft:pearl": 5})})
    assert "warehouse:w1" in result["sourceValues"]
    assert "纯盒" in result["boxNote"]
    assert result["boxOptionsVisible"] is True
    assert result["boxCleanup"]["emptyBoxWarehouse"]["enabled"] is True
    assert result["boxCleanup"]["emptyBoxWarehouse"]["warehouseRef"] == "region:stock"
    assert "普通散装" in result["looseNote"]
    assert result["looseBoxSettingsHidden"] is True
