import shutil
import subprocess
from pathlib import Path

import pytest


WEB = Path(__file__).resolve().parents[1] / "src" / "main" / "resources" / "stowling-web"


def test_restock_yield_and_noninterruptible_pickup_controls() -> None:
    html = (WEB / "tasks.html").read_text(encoding="utf-8")
    assert 'src="/craft-restock-ui.js"' in html
    assert 'id="new-craft-restock-task"' in html
    assert 'id="craft-restock-list"' in html
    assert 'id="craft-restock-editor"' in html
    assert 'id="craft-restock-flow-section"' in html
    assert 'id="craft-restock-flow-canvas"' in html
    assert 'id="craft-restock-flow-stage"' in html
    assert 'id="craft-restock-recent-records"' in html
    assert 'id="craft-restock-detail-toggle"' in html
    assert 'id="craft-restock-result-drawer"' in html
    assert 'id="craft-restock-targets"' in html
    assert 'id="craft-restock-sources" data-resource-picker="true" required multiple' in html
    assert 'id="add-craft-restock-source"' not in html
    assert "定期复查间隔（分钟）" in html
    assert "智能刷新会沿用可靠库存" in html
    assert 'id="craft-restock-work-mode"' in html
    assert 'id="craft-restock-max-boxes"' in html
    assert 'id="craft-restock-total-boxes"' in html
    assert 'id="craft-restock-strategy"' in html
    assert 'id="add-craft-restock-stage"' in html
    assert 'id="craft-restock-continuous"' in html
    assert 'id="craft-restock-empty-box-source"' in html
    assert 'id="craft-restock-overflow"' in html
    assert 'id="craft-restock-schedule-mode"' in html
    # 拾取优先级收紧为固定普通档，不再暴露紧急抢占选项
    assert 'id="pickup-queue-note"' in html
    assert 'id="auto-collect-priority"' not in html
    assert 'id="craft-restock-yield"' in html
    assert 'id="craft-restock-cleanup-destination"' in html
    assert 'id="refresh-yield"' in html



def test_craft_restock_model_round_trip_validation_and_result_card() -> None:
    html = (WEB / "tasks.html").read_text(encoding="utf-8")
    assert 'id="craft-restock-empty-box-source" required' in html
    assert "打包空盒来源（必填）" in html
    node = shutil.which("node")
    if node is None:
        pytest.skip("Node.js is needed to exercise the console model")
    script = '''
const assert = require("node:assert/strict");
require(process.argv[1]);
const model = globalThis.StowlingCraftRestockModel;

assert.equal(model.isRestockTask({steps: [{moduleId: "AUTO_CRAFT_RESTOCK"}]}), true);
assert.equal(model.isRestockTask({steps: [{moduleId: "REFRESH_CONTAINER_CACHE"}]}), false);

assert.deepEqual(model.defaultDraft().sources, []);
assert.equal(model.defaultDraft().emptyBoxSourceRef, "");
assert.deepEqual(model.SOURCE_KINDS.map(s => s.kind), ["FOLDER", "CHEST", "WAREHOUSE", "REGION", "CATEGORY_ZONE"]);
const legacy = ref => ({kind: "ROBOT_WAREHOUSE", ref});
assert.deepEqual(model.settings({sources: JSON.stringify([legacy()])}).sources, []);
const converted = model.settings({sources: JSON.stringify([legacy("coordinate:c1"), legacy(),
    legacy("warehouse:w1"), legacy("region:r1"), {kind: "FOLDER", ref: "folder:f1"}])});
assert.deepEqual(converted.sources, [{kind: "CHEST", ref: "coordinate:c1"},
    {kind: "WAREHOUSE", ref: "warehouse:w1"}, {kind: "REGION", ref: "region:r1"},
    {kind: "FOLDER", ref: "folder:f1"}]);

// 1. 工作区范围模式往返
const areaDraft = {
    targetRefs: ["category-zone:z1", "category-zone:z2"],
    sources: [
        {kind: "CHEST", ref: "coordinate:c1"},
        {kind: "CATEGORY_ZONE", ref: "category-zone:z3"}
    ],
    workMode: "AREA",
    workAreaRef: "region:work",
    boxPlacementAreaRef: "region:boxes",
    maxBoxes: 3,
    emptyBoxSourceRef: "region:empty",
    overflowRef: "warehouse:ov"
};
const areaParams = model.parameters(areaDraft);
assert.equal(areaParams.emptyBoxSourceRef, "region:empty");
for (const emptyBoxSourceRef of [undefined, "", "  "]) {
    const missing = {...areaDraft, emptyBoxSourceRef};
    assert.throws(() => model.parameters(missing), /打包空盒来源/);
    assert.equal(model.invalidSection(missing, {mode: "MANUAL"}), "limits");
}
assert.equal(areaParams.targetRefs, '["category-zone:z1","category-zone:z2"]');
assert.equal(areaParams.sources,
    '[{"kind":"CHEST","ref":"coordinate:c1"},{"kind":"CATEGORY_ZONE","ref":"category-zone:z3"}]');
assert.equal(areaParams.workAreaRef, "region:work");
assert.equal(areaParams.maxBoxes, "3");
assert.equal(areaParams.totalBoxes, "9");
assert.equal(areaParams.refreshMinutes, "30");
assert.equal(model.settings(model.parameters({...areaDraft, refreshMinutes: 45})).refreshMinutes, 45);
for (const refreshMinutes of [0, -1, 1.2, 2147483648]) {
    assert.throws(() => model.parameters({...areaDraft, refreshMinutes}), /定期复查间隔/);
    assert.equal(model.invalidSection({...areaDraft, refreshMinutes}), "quota");
}
assert.equal(model.settings(model.parameters({...areaDraft, totalBoxes: 8})).totalBoxes, 8);
for (const totalBoxes of [0, -1, 1.2, 2147483648]) {
    assert.throws(() => model.parameters({...areaDraft, totalBoxes}), /每轮总上限/);
    assert.equal(model.invalidSection({...areaDraft, totalBoxes}), "quota");
}
assert.equal(areaParams.craftingTableRef, undefined);
const folderDraft = {...areaDraft, targetRefs: ["folder:main", "category-zone:z1"],
    sources: [{kind: "FOLDER", ref: "folder:supply"}]};
const folderSaved = model.settings(model.parameters(folderDraft));
assert.deepEqual(folderSaved.targetRefs, folderDraft.targetRefs);
assert.deepEqual(folderSaved.sources, folderDraft.sources);
const parsedArea = model.settings(areaParams);
assert.equal(parsedArea.workMode, "AREA");
assert.deepEqual(parsedArea.targetRefs, ["category-zone:z1", "category-zone:z2"]);
assert.equal(parsedArea.maxBoxes, 3);
assert.equal(parsedArea.continuous, false);
assert.equal(parsedArea.staged, false);
assert.equal(areaParams.boxStages, undefined);
assert.deepEqual(parsedArea.boxStages, [9, 18, 27]);
const staged = {...parsedArea, staged: true, boxStages: [1, 3, 9, 27]};
assert.equal(model.parameters(staged).boxStages, "[1,3,9,27]");
assert.deepEqual(model.settings(model.parameters(staged)), staged);
assert.match(model.summarizeSections(staged).limits, /阶段 1 → 3 → 9 → 27 盒/);
assert.match(model.summarizeSections(staged).quota, /单种 3 盒 · 每轮 9 盒/);
for (const boxStages of [[], [0], [2, 1], [3, 3], [1.1], [2147483648]]) {
    assert.throws(() => model.parameters({...staged, boxStages}), /阶段盒数/);
    assert.equal(model.invalidSection({...staged, boxStages}), "limits");
}
const continuousDraft = {...areaDraft, continuous: true};
assert.equal(model.settings(model.parameters(continuousDraft)).continuous, true);
assert.match(model.summarizeSections(continuousDraft).quota, /单种 3 盒 · 每轮 9 盒 · 连续/);

// 2. 单独工位模式往返与校验
const stationDraft = {
    targetRefs: ["category-zone:z1"],
    sources: [{kind: "WAREHOUSE", ref: "warehouse:rw1"}],
    workMode: "STATIONS",
    craftingTableRef: "coordinate:ct",
    craftingStandRef: "coordinate:ct-stand",
    stonecutterRef: "coordinate:sc",
    stonecutterStandRef: "",
    emptyBoxSourceRef: "coordinate:empty",
    maxBoxes: 2
};
const stationParams = model.parameters(stationDraft);
assert.equal(stationParams.workAreaRef, undefined);
assert.equal(stationParams.craftingTableRef, "coordinate:ct");
assert.equal(stationParams.craftingStandRef, "coordinate:ct-stand");
assert.equal(stationParams.stonecutterRef, "coordinate:sc");
assert.equal(stationParams.stonecutterStandRef, undefined);
assert.equal(model.settings(stationParams).workMode, "STATIONS");

// 非法输入拦截
assert.throws(() => model.parameters({...areaDraft, targetRefs: []}));
assert.throws(() => model.parameters({...areaDraft, sources: []}));
assert.throws(() => model.parameters({...areaDraft, sources: [legacy()]}));
assert.deepEqual(JSON.parse(model.parameters({...areaDraft, sources: converted.sources}).sources), converted.sources);
assert.throws(() => model.parameters({...areaDraft, sources: [{kind: "CHEST", ref: ""}]}));
assert.throws(() => model.parameters({...areaDraft, workAreaRef: ""}));
assert.throws(() => model.parameters({...stationDraft, craftingTableRef: "", stonecutterRef: ""}));
assert.throws(() => model.parameters({...stationDraft, craftingTableRef: "", craftingStandRef: "coordinate:ct-stand"}));
assert.throws(() => model.parameters({...areaDraft, maxBoxes: 0}));

// 3. 定时与开关（含 WAITING 保留运行中）
assert.deepEqual(model.schedulePayload({mode: "INTERVAL", intervalMinutes: 30}),
    {mode: "INTERVAL", intervalMinutes: 30});
assert.throws(() => model.schedulePayload({mode: "INTERVAL", intervalMinutes: 0}));
assert.deepEqual(model.taskSwitch(false, false, "WAITING"),
    {checked: true, stopping: false, label: "运行中"});
assert.deepEqual(model.taskSwitch(true, true, null),
    {checked: true, stopping: false, label: "已启用"});

// 4. 结果卡片（运行中进度 / 持久化结算结果 / 失败高亮）
const activeCard = model.formatResultCard(
    {id: "t1", lastRestockResult: null},
    {runId: "r2", state: "WAITING", message: "工作区等待合成确认"}
);
assert.equal(activeCard.tone, "active");
assert.equal(activeCard.headline, "工作区等待合成确认");

const doneCard = model.formatResultCard(
    {
        id: "t1",
        lastRestockResult: {
            runId: "r1",
            summary: "已达每轮合成总上限；本轮合成 9 / 9 盒；已补 3456 件，复用 1 只原料盒",
            restockedItems: {"minecraft:stone": 3456},
            restockedBoxes: {"minecraft:stone": 2},
            itemNames: {
                "minecraft:stone": "石头",
                "minecraft:bucket": "桶",
                "minecraft:quartz": "下界石英",
                "minecraft:coal_ore": "煤矿石"
            },
            usedMultiLevelCrafting: true,
            reachedBoxLimit: true,
            reusedSourceBoxes: 1,
            surplus: {target: {"minecraft:stone": 2}, robotWarehouse: {"minecraft:stone": 7}, overflow: {}, inventory: {}},
            byproducts: {target: {}, robotWarehouse: {}, overflow: {"minecraft:bucket": 1}, inventory: {}},
            skippedTargets: [
                {categoryZoneId: "z1", itemId: "minecraft:coal_ore", reason: "没有可用工位配方"},
                {categoryZoneId: "z1", itemId: "minecraft:quartz", reason: "原料不足 1 盒"}
            ]
        }
    },
    {runId: "r1", state: "SUCCEEDED", message: "完成"},
    new Map([["category-zone:z1", "建材区"]])
);
assert.equal(doneCard.tone, "idle");
assert.equal(doneCard.compactHeadline, "已补 3456 件 · 9/9 盒（石头）");
assert.equal(doneCard.hasDetails, true);
assert.deepEqual(doneCard.badges, [{label: "缺料 1 项", tone: "warning"}]);
assert.deepEqual(doneCard.metaTags, ["已触发多级合成", "复用原料盒 1 只", "已达合成上限"]);
assert.equal(doneCard.restockedRows.length, 1);
assert.equal(doneCard.restockedRows[0].name, "石头");
assert.equal(doneCard.restockedRows[0].countText, "2 盒（3456 件）");
assert.ok(doneCard.routedSections.some((sec) => sec.label === "超产去向"
    && sec.entries.some((e) => e.stage === "机器人仓库" && e.text.includes("石头 7 件"))));
assert.ok(doneCard.routedSections.some((sec) => sec.label === "副产物去向"
    && sec.entries.some((e) => e.stage === "溢出点" && e.text.includes("桶 1 件"))));
assert.equal(doneCard.totalSkipped, 2);
assert.deepEqual(doneCard.skipGroups.map((g) => g.key), ["shortage", "no-recipe"]);
assert.equal(doneCard.skipGroups[0].items[0].zoneName, "建材区");
assert.equal(doneCard.skipGroups[0].items[0].itemName, "下界石英");
assert.equal(doneCard.skipGroups[1].items[0].itemName, "煤矿石");

// 旧结果缺失 itemNames 时支持通过目录映射回退中文名
const fallbackCard = model.formatResultCard(
    {
        id: "t1",
        lastRestockResult: {
            runId: "r2",
            summary: "补货完成",
            restockedBoxes: {"minecraft:stone_stairs": 3},
            skippedTargets: []
        }
    },
    {runId: "r2", state: "SUCCEEDED", message: "完成"},
    new Map(),
    new Map([["minecraft:stone_stairs", "石楼梯"]])
);
assert.equal(fallbackCard.restockedRows[0].name, "石楼梯");
assert.equal(fallbackCard.compactHeadline, "已补 3 盒（石楼梯）");

const failCard = model.formatResultCard(
    {
        id: "t1",
        lastRestockResult: {
            runId: "r3",
            summary: "未确认停手；待回收盒 [10,64,20]",
            restockedBoxes: {},
            usedMultiLevelCrafting: false,
            reachedBoxLimit: false,
            reusedSourceBoxes: 0,
            surplus: {},
            byproducts: {},
            skippedTargets: []
        }
    },
    {runId: "r3", state: "FAILED", message: "未确认停手"}
);
assert.equal(failCard.tone, "error");
assert.ok(failCard.headline.includes("待回收盒"));

// 5. 分组汇总与必填项定位
const names = new Map([
    ["category-zone:z1", "建材区"],
    ["category-zone:z2", "装饰区"],
    ["category-zone:z3", "红石区"],
    ["coordinate:c1", "原木箱"],
    ["coordinate:ct", "合成台A"],
    ["coordinate:sc", "切石机A"],
    ["region:work", "合成间"],
    ["region:boxes", "空地A"],
    ["region:empty", "空盒区"],
    ["warehouse:ov", "杂物仓"]
]);
const defaultSummary = model.summarizeSections(model.defaultDraft(), {mode: "MANUAL"}, names);
assert.equal(defaultSummary.supply, "未选择目标 · 未选择原料来源");
assert.equal(defaultSummary.work, "未选择工作区范围");
assert.equal(defaultSummary.limits, "按顺序补满 · 未选择打包空盒来源");
assert.equal(defaultSummary.schedule, "仅手动");

const areaSummary = model.summarizeSections(areaDraft, {mode: "DAILY", time: "04:00"}, names);
assert.equal(areaSummary.supply, "建材区、装饰区 · 原木箱 等 2 个来源");
assert.equal(areaSummary.work, "工作区：合成间 · 放盒：空地A");
assert.equal(areaSummary.limits, "按顺序补满 · 空盒：空盒区 · 溢出：杂物仓");
assert.equal(areaSummary.schedule, "每天 04:00");

const stationSummary = model.summarizeSections(
    {...stationDraft, targetRefs: ["category-zone:z1", "category-zone:z2", "category-zone:z3"]},
    {mode: "INTERVAL", intervalMinutes: 120},
    names
);
assert.equal(stationSummary.supply, "建材区、装饰区 等 3 个分类区 · 已失效位置");
assert.equal(stationSummary.work, "工作台：合成台A · 切石机：切石机A");
assert.equal(stationSummary.schedule, "每隔 2 小时");

assert.equal(model.invalidSection({...areaDraft, targetRefs: []}, {mode: "MANUAL"}), "supply");
assert.equal(model.invalidSection({...areaDraft, sources: [{kind: "CHEST", ref: ""}]}, {mode: "MANUAL"}), "supply");
assert.equal(model.invalidSection({...areaDraft, workAreaRef: ""}, {mode: "MANUAL"}), "work");
assert.equal(model.invalidSection({...stationDraft, craftingTableRef: "", stonecutterRef: ""}, {mode: "MANUAL"}), "work");
assert.equal(model.invalidSection({...areaDraft, maxBoxes: 0}, {mode: "MANUAL"}), "quota");
assert.equal(model.invalidSection(areaDraft, {mode: "DAILY", time: ""}), "schedule");
assert.equal(model.invalidSection(areaDraft, {mode: "INTERVAL", intervalMinutes: 0}), "schedule");
assert.equal(model.invalidSection(areaDraft, {mode: "MANUAL"}), null);
'''
    subprocess.run([node, "-e", script, str(WEB / "craft-restock-ui.js")], check=True)


def test_craft_restock_disclosures_summary_and_auto_expand() -> None:
    node = shutil.which("node")
    if node is None:
        pytest.skip("Node.js is needed to exercise the UI disclosures")
    script = r'''
const assert = require("node:assert/strict");
const fs = require("node:fs");
const vm = require("node:vm");

class Element {
    constructor(tag = "div", text = "") {
        this.tagName = tag.toUpperCase();
        this.textContent = text;
        this.children = [];
        this.listeners = {};
        this.attributes = {};
        this.dataset = {};
        this.style = {};
        this.className = "";
        this.value = "";
        this.checked = false;
        this.disabled = false;
        this.hidden = false;
        this.open = false;
        this.validity = {valid: true};
        this.classList = {
            add: (...names) => { this.className += " " + names.join(" "); },
            contains: (name) => this.className.split(/\s+/).includes(name),
            toggle: () => {}
        };
    }
    get options() {
        return this.children.filter((c) => c.tagName === "OPTION");
    }
    get selectedOptions() {
        return this.options.filter((o) => o.selected);
    }
    append(...children) {
        for (const child of children) {
            child.parentElement = this;
            this.children.push(child);
        }
    }
    replaceChildren(...children) {
        this.children = [];
        this.append(...children);
    }
    setAttribute(k, v) { this.attributes[k] = v; }
    addEventListener(type, fn) { (this.listeners[type] ||= []).push(fn); }
    emit(type, extra = {}) {
        for (const fn of this.listeners[type] || []) {
            fn({target: this, preventDefault() {}, ...extra});
        }
    }
    querySelector(sel) {
        if (sel === "fieldset") return element("craft-restock-fieldset");
        return null;
    }
    querySelectorAll() { return []; }
    closest() { return null; }
    focus() {}
    select() {}
}

const elements = new Map();
function element(id) {
    if (!elements.has(id)) {
        const tag = id.endsWith("-settings") ? "details" : "div";
        const el = new Element(tag);
        el.id = id;
        elements.set(id, el);
    }
    return elements.get(id);
}

globalThis.Option = class extends Element {
    constructor(text, value) {
        super("option", text);
        this.value = value;
        this.selected = false;
    }
};
globalThis.CustomEvent = class {
    constructor(type, opts) { this.type = type; this.detail = opts?.detail; }
};
globalThis.Event = class {
    constructor(type) { this.type = type; }
};
globalThis.document = {
    getElementById: element,
    createElement: (tag) => new Element(tag),
    createElementNS: (_ns, tag) => new Element(tag),
    addEventListener() {},
    dispatchEvent() {}
};

const groupedSelects = [];
const savedTask = {
    id: "t-saved",
    name: "补货一号",
    cleanupPolicy: {destinationRef: "region:work"},
    steps: [{
        id: "s1",
        moduleId: "AUTO_CRAFT_RESTOCK",
        parameters: {
            targetRefs: JSON.stringify(["category-zone:z1"]),
            sources: JSON.stringify([{kind: "ROBOT_WAREHOUSE"}]),
            emptyBoxSourceRef: "coordinate:ct1",
            workAreaRef: "region:work",
            maxBoxes: "4"
        }
    }]
};
let connected;
globalThis.window = {
    confirm: () => true,
    setTimeout: () => 1,
    clearTimeout: () => {},
    Stowling: {
        isConnected: () => true,
        onConnected: (cb) => { connected = cb; },
        element: (tag, css, text) => {
            const el = new Element(tag, text || "");
            el.className = css || "";
            return el;
        },
        showToast: () => {},
        handleError: (err) => { throw err; },
        request: async () => ({
            revision: "rev-1",
            tasks: [savedTask, {
                ...savedTask, id: "missing-box", name: "缺空盒来源",
                steps: [{...savedTask.steps[0], parameters: {
                    ...savedTask.steps[0].parameters, emptyBoxSourceRef: "",
                    refreshMinutes: "45",
                    sources: JSON.stringify([{kind: "WAREHOUSE", ref: "warehouse:w1"},
                        {kind: "REGION", ref: "region:work"}, {kind: "CHEST", ref: "coordinate:gone"}])
                }}]
            }],
            schedules: {"t-saved": {mode: "DAILY", time: "05:30", zoneId: "UTC"}},
            enabledSchedules: []
        })
    },
    StowlingResourcePicker: {
        load: async () => ({
            coordinates: [{id: "ct1", name: "工作台A", x: 1, y: 64, z: 2}],
            regions: [{id: "work", name: "合成间"}],
            categoryZones: [{id: "z1", name: "建材区"}],
            catalog: {
                warehouses: [{id: "w1", name: "主仓"}],
                folders: [{id: "f1", name: "工坊"}],
                placements: {"coordinate:ct1": "f1", "region:work": "f1"}
            }
        }),
        folderOptions: (resources, types) => types.includes("region")
            ? [{value: "folder:f1", label: resources.catalog.folders[0].name}] : [],
        folderLabel: (catalog, ref) => {
            const fid = catalog.placements?.[ref];
            return catalog.folders?.find((f) => f.id === fid)?.name || "未分组";
        },
        group: (select, _type, panel) => { groupedSelects.push({id: select.id || select.className, panel}); }
    },
    StowlingTaskSelect: {create: () => ({refresh: () => {}})},
    StowlingTaskAutosave: {
        create: (_form, saveFn) => ({
            schedule: () => {},
            cancel: () => {},
            flush: () => saveFn()
        }),
        write: async () => { throw new Error("unexpected write"); }
    }
};

    const mockAutosave = window.StowlingTaskAutosave;
    const flowPanels = ["targets", "sources", "work", "strategy", "emptyBox", "overflow", "schedule", "cleanup"]
        .map((key) => {
            const p = new Element("div");
            p.dataset.flowPanel = key;
            p.hidden = key !== "targets";
            return p;
        });
    const flowStage = element("craft-restock-flow-stage");
    flowStage.querySelectorAll = (sel) => sel === "[data-flow-panel]" ? flowPanels : [];
    const flowSection = element("craft-restock-flow-section");
    flowSection.dataset.flowCols = "4";
    flowSection.querySelector = (sel) => {
        if (sel === "[data-flow-canvas]") return element("craft-restock-flow-canvas");
        if (sel === "[data-flow-stage]") return flowStage;
        if (sel === "[data-flow-hide-skipped]") return element("craft-restock-flow-hide-skipped");
        if (sel === "[data-flow-prev]") return element("craft-restock-flow-prev");
        if (sel === "[data-flow-next]") return element("craft-restock-flow-next");
        if (sel === "[data-flow-reset]") return element("craft-restock-flow-reset");
        if (sel === "[data-flow-step-pill]") return element("craft-restock-step-pill");
        if (sel === "[data-flow-step-title]") return element("craft-restock-step-title");
        return null;
    };
    const activePanelKey = () => flowPanels.find((p) => !p.hidden)?.dataset.flowPanel || "";
    const flowNodes = () => {
        const out = [];
        const walk = (node) => {
            if (!node?.children) return;
            for (const c of node.children) {
                if (c.dataset?.flowStep) out.push(c);
                walk(c);
            }
        };
        walk(element("craft-restock-flow-canvas"));
        return out;
    };
    window.addEventListener ??= () => {};
    require(require("node:path").join(require("node:path").dirname(process.argv[1]), "task-autosave.js"));
    window.StowlingTaskAutosave = mockAutosave;
    vm.runInThisContext(fs.readFileSync(process.argv[1], "utf8"));
    vm.runInThisContext(fs.readFileSync(process.argv[2], "utf8"));

(async () => {
    await connected();
    // 旧任务没有明确来源时，显示提示并自动跳到「原料来源」步骤。
    const savedCard = element("craft-restock-list").children[0];
    const editBtn = savedCard.children[0].children[1];
    editBtn.emit("click");
    assert.match(savedCard.children[1].textContent, /重新选择原材料来源/);
    assert.equal(savedCard.children[0].children[2].disabled, true);
    assert.equal(activePanelKey(), "sources");
    assert.equal(flowNodes().length, 8);
    assert.equal(flowNodes().find((n) => n.dataset.flowStep === "sources").dataset.state, "missing");
    assert.equal(flowNodes().find((n) => n.dataset.flowStep === "schedule").dataset.state, "active");
    assert.equal(flowNodes().find((n) => n.dataset.flowStep === "overflow").dataset.state, "skip");
    assert.equal(element("craft-restock-cleanup-destination").value, "region:work");

    // 验证位置下拉框均接入资源分组，且点位描述含文件夹与坐标
    assert.ok(groupedSelects.some((g) => g.id === "craft-restock-work-area"));
    assert.ok(groupedSelects.some((g) => g.id === "craft-restock-crafting-table"));
    assert.ok(groupedSelects.some((g) => g.id === "craft-restock-empty-box-source"));
    assert.ok(groupedSelects.some((g) => g.id === "craft-restock-overflow"));
    const ctOption = element("craft-restock-crafting-table").options.find((o) => o.value === "coordinate:ct1");
    assert.equal(ctOption.textContent, "工作台A");
    assert.equal(ctOption.dataset.description, "工坊 · 1, 64, 2");

    const missingBoxCard = element("craft-restock-list").children[1];
    assert.match(missingBoxCard.children[1].textContent, /选择打包空盒来源/);
    assert.equal(missingBoxCard.children[0].children[2].disabled, true);
    missingBoxCard.children[0].children[1].emit("click");
    assert.equal(activePanelKey(), "emptyBox");
    const sources = element("craft-restock-sources");
    const sourceOption = ref => sources.options.find(o => o.value === ref);
    const selectedRefs = () => sources.selectedOptions
        .sort((a, b) => Number(a.dataset.selectionOrder) - Number(b.dataset.selectionOrder)).map(o => o.value);
    assert.ok(groupedSelects.some(g => g.id === sources.id));
    assert.equal(sourceOption("warehouse:w1").textContent, "主仓");
    assert.match(sourceOption("coordinate:gone").textContent, /已失效来源/);
    assert.deepEqual(selectedRefs(), ["warehouse:w1", "region:work", "coordinate:gone"]);
    assert.equal(element("craft-restock-refresh-minutes").value, "45");
    assert.equal(element("craft-restock-empty-box-source").value, "");
    assert.equal(element("craft-restock-empty-box-source").options[0].textContent, "请选择打包空盒来源");

    // 2. 新建草稿：停在第 01 步「补货目标」，4 个必填步骤均标记待填
    await element("new-craft-restock-task").emit("click");
    assert.equal(activePanelKey(), "targets");
    assert.deepEqual(
        flowNodes().filter((n) => n.dataset.state === "missing").map((n) => n.dataset.flowStep),
        ["targets", "sources", "work", "emptyBox"]
    );

    const strategy = element("craft-restock-strategy");
    assert.equal(element("craft-restock-cleanup-destination").value, "");
    const stages = element("craft-restock-stage-list");
    assert.equal(strategy.value, "ORDERED");
    assert.equal(element("craft-restock-stages").hidden, true);
    strategy.value = "STAGED";
    element("craft-restock-form").emit("input");
    assert.equal(element("craft-restock-stages").hidden, false);
    assert.deepEqual(stages.children.map(row => row.children[1].value), ["9","18","27"]);
    stages.children[0].children[1].value = "3";
    element("add-craft-restock-stage").emit("click");
    assert.deepEqual(stages.children.map(row => row.children[1].value), ["3","18","27","28"]);
    stages.children[1].children[3].emit("click");
    assert.match(flowNodes().find((n) => n.dataset.flowStep === "strategy").children[2].textContent, /阶段\(3\/27\/28盒\)/);

    // 缺少来源时不能保存，自动定位到 sources -> work -> emptyBox
    const targetOption = element("craft-restock-targets").options.find((o) => o.value === "category-zone:z1");
    targetOption.selected = true;
    element("craft-restock-targets").emit("input");
    element("craft-restock-form").emit("input");
    await element("craft-restock-form").emit("submit");
    assert.equal(activePanelKey(), "sources");
    assert.equal(element("craft-restock-message").textContent, "请至少选择一个原材料来源");
    assert.deepEqual(selectedRefs(), []);
    function toggleSource(ref) {
        const option = sourceOption(ref);
        option.selected = !option.selected;
        sources.emit("input");
        element("craft-restock-form").emit("input", {target: sources});
    }
    for (const ref of ["region:work", "warehouse:w1", "folder:f1", "category-zone:z1",
            "region:work", "coordinate:ct1", "region:work"]) toggleSource(ref);
    assert.deepEqual(selectedRefs(), ["warehouse:w1", "folder:f1", "category-zone:z1", "coordinate:ct1", "region:work"]);
    const sourceSummary = () => flowNodes().find(n => n.dataset.flowStep === "sources").children[2].textContent;
    assert.equal(sourceSummary(), "5 个来源 · 智能刷新");
    const refresh = element("craft-restock-refresh-minutes");
    refresh.value = "0";
    element("craft-restock-form").emit("input");
    await element("craft-restock-form").emit("submit");
    assert.equal(activePanelKey(), "sources");
    assert.equal(sourceSummary(), "请检查定期复查间隔");
    refresh.value = "40";
    await element("craft-restock-form").emit("submit");
    assert.equal(activePanelKey(), "work");
    assert.equal(element("craft-restock-message").textContent, "请选择工作区范围");
    element("craft-restock-work-area").value = "region:work";
    await element("craft-restock-form").emit("submit");
    assert.equal(activePanelKey(), "emptyBox");
    assert.match(element("craft-restock-message").textContent, /选择打包空盒来源/);
    element("craft-restock-empty-box-source").value = "coordinate:ct1";
    let saved;
    mockAutosave.write = async (_url, _method, payload) => {
        saved = payload.steps[0].parameters;
        return {taskId: "new", tasks: [{...payload, name: "新补货", id: "new"}], schedules: {}, revision: "rev-2"};
    };
    await element("craft-restock-form").emit("submit");
    assert.equal(saved.refreshMinutes, "40");
    assert.deepEqual(JSON.parse(saved.sources), [
        {kind: "WAREHOUSE", ref: "warehouse:w1"}, {kind: "FOLDER", ref: "folder:f1"},
        {kind: "CATEGORY_ZONE", ref: "category-zone:z1"}, {kind: "CHEST", ref: "coordinate:ct1"},
        {kind: "REGION", ref: "region:work"}
    ]);
    assert.equal(element("craft-restock-message").textContent, "已自动保存");
})().catch((err) => {
    console.error(err);
    process.exit(1);
});
'''
    subprocess.run(
        [node, "-e", script, str(WEB / "settings-ui.js"), str(WEB / "craft-restock-ui.js")],
        check=True,
    )
