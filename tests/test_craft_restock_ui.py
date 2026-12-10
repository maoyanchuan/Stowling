import shutil
import subprocess
from pathlib import Path

import pytest


WEB = Path(__file__).resolve().parents[1] / "src" / "main" / "resources" / "stowling-web"


def test_craft_restock_controls_and_fixed_pickup_priority_exist_in_tasks_html() -> None:
    html = (WEB / "tasks.html").read_text(encoding="utf-8")
    assert 'src="/craft-restock-ui.js"' in html
    assert 'id="new-craft-restock-task"' in html
    assert 'id="craft-restock-list"' in html
    assert 'id="craft-restock-editor"' in html
    assert 'id="craft-restock-targets"' in html
    assert 'id="craft-restock-sources-list"' in html
    assert 'id="craft-restock-work-mode"' in html
    assert 'id="craft-restock-max-boxes"' in html
    assert 'id="craft-restock-empty-box-source"' in html
    assert 'id="craft-restock-overflow"' in html
    assert 'id="craft-restock-schedule-mode"' in html
    # 拾取优先级收紧为固定普通档，不再暴露紧急抢占选项
    assert 'id="auto-collect-priority" disabled' in html
    priority_section = html.split('id="auto-collect-priority"', 1)[1].split("</select>", 1)[0]
    assert 'value="NORMAL"' in priority_section
    assert 'value="URGENT"' not in priority_section


def test_craft_restock_model_round_trip_validation_and_result_card() -> None:
    node = shutil.which("node")
    if node is None:
        pytest.skip("Node.js is needed to exercise the console model")
    script = '''
const assert = require("node:assert/strict");
require(process.argv[1]);
const model = globalThis.StowlingCraftRestockModel;

assert.equal(model.isRestockTask({steps: [{moduleId: "AUTO_CRAFT_RESTOCK"}]}), true);
assert.equal(model.isRestockTask({steps: [{moduleId: "REFRESH_CONTAINER_CACHE"}]}), false);

// 1. 工作区范围模式往返
const areaDraft = {
    targetRefs: ["category-zone:z1", "category-zone:z2"],
    sources: [
        {kind: "ROBOT_WAREHOUSE", ref: ""},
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
assert.equal(areaParams.targetRefs, '["category-zone:z1","category-zone:z2"]');
assert.equal(areaParams.sources,
    '[{"kind":"ROBOT_WAREHOUSE"},{"kind":"CHEST","ref":"coordinate:c1"},{"kind":"CATEGORY_ZONE","ref":"category-zone:z3"}]');
assert.equal(areaParams.workAreaRef, "region:work");
assert.equal(areaParams.maxBoxes, "3");
assert.equal(areaParams.craftingTableRef, undefined);
const parsedArea = model.settings(areaParams);
assert.equal(parsedArea.workMode, "AREA");
assert.deepEqual(parsedArea.targetRefs, ["category-zone:z1", "category-zone:z2"]);
assert.equal(parsedArea.maxBoxes, 3);

// 2. 单独工位模式往返与校验
const stationDraft = {
    targetRefs: ["category-zone:z1"],
    sources: [{kind: "ROBOT_WAREHOUSE", ref: "warehouse:rw1"}],
    workMode: "STATIONS",
    craftingTableRef: "coordinate:ct",
    craftingStandRef: "coordinate:ct-stand",
    stonecutterRef: "coordinate:sc",
    stonecutterStandRef: "",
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
            summary: "实补石头 2 盒，石英因缺料跳过",
            restockedBoxes: {"minecraft:stone": 2},
            usedMultiLevelCrafting: true,
            reachedBoxLimit: true,
            reusedSourceBoxes: 1,
            surplus: {target: {"minecraft:stone": 2}, robotWarehouse: {"minecraft:stone": 7}, overflow: {}, inventory: {}},
            byproducts: {target: {}, robotWarehouse: {}, overflow: {"minecraft:bucket": 1}, inventory: {}},
            skippedTargets: [{categoryZoneId: "z1", itemId: "minecraft:quartz", reason: "原料不足 1 盒"}]
        }
    },
    {runId: "r1", state: "SUCCEEDED", message: "完成"},
    new Map([["category-zone:z1", "建材区"]])
);
assert.equal(doneCard.tone, "idle");
assert.ok(doneCard.chips.includes("已补：stone 2 盒"));
assert.ok(doneCard.chips.includes("已触发多级合成"));
assert.ok(doneCard.chips.includes("复用原料盒 1 只"));
assert.ok(doneCard.chips.includes("已达单次盒数上限"));
assert.ok(doneCard.details.some((line) => line.includes("超产去向") && line.includes("机器人仓库：stone 7 件")));
assert.ok(doneCard.details.some((line) => line.includes("副产物去向") && line.includes("溢出点：bucket 1 件")));
assert.ok(doneCard.details.some((line) => line.includes("建材区") && line.includes("原料不足 1 盒")));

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
'''
    subprocess.run([node, "-e", script, str(WEB / "craft-restock-ui.js")], check=True)
