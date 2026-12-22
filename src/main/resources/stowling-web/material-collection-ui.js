(() => {
    "use strict";

    const S = window.Stowling;
    const Settings = window.StowlingSettings;
    const Autosave = window.StowlingTaskAutosave;
    const Picker = window.StowlingResourcePicker;
    const endpoint = "/v1/tasks";
    const moduleId = "COLLECT_SCHEMATIC_MATERIALS";
    const ACTIVE_STATES = new Set([
        "QUEUED", "RUNNING", "WAITING", "INTERRUPTING", "INTERRUPTION_FAILED"
    ]);
    /** @param {string} id @returns {HTMLElement} */
    const byId = (id) => document.getElementById(id);
    const form = byId("material-task-form");
    const draft = byId("material-editor");
    const draftToggle = byId("toggle-material-draft");
    const draftBody = byId("material-draft-body");
    const file = byId("material-file");
    const mode = byId("material-mode");
    const destination = byId("material-destination");
    const boxedDelivery = Settings.switchControl(byId("material-boxed-delivery"));
    const boxedMode = byId("material-boxed-mode");
    const boxedOptions = byId("material-boxed-options");
    const boxedSettings = Settings.optionalSection("按潜影盒交付",
        "将材料装入潜影盒后交付。", boxedDelivery, boxedOptions);
    byId("material-boxed-settings").replaceChildren(boxedSettings.root);
    const regionStorageNote = byId("material-region-storage-note");
    const boxedToggleRow = boxedSettings.root.querySelector(".settings-row");
    const boxedModeRow = boxedMode.closest(".move-field");
    const iceInsteadOfWater = Settings.switchControl(byId("material-ice-instead-of-water"));
    const skipWater = Settings.switchControl(byId("material-skip-water"));
    const skipLava = Settings.switchControl(byId("material-skip-lava"));
    const skipMinecarts = Settings.switchControl(byId("material-skip-minecarts"));
    const sourceZone = byId("material-source-zone");
    const facilities = window.StowlingTaskCleanupSettings.create(
        byId("material-storage-settings"),
        {
            inline: true,
            facilities: true,
            fixedResumeMode: "CONTINUE",
            defaultLabel: "使用本任务交付位置",
            yieldRow: byId("material-yield")?.closest(".move-field")
        });
    facilities.setSupplyVisible(false);
    const supply = byId("material-supply");
    let supplySelection = [];

    function renderSupply(selected) {
        supplySelection = [...selected];
        supply.replaceChildren();
        for (const [ref, name] of locations) {
            const label = name.replace(/^区域 · /, "[容器区域] ").replace(/^容器坐标 · /, "[箱子坐标] ");
            const option = new Option(label, ref);
            option.selected = selected.includes(ref);
            supply.append(option);
        }
        Picker.group(supply);
    }

    supply.addEventListener("input", () => {
        const selected = Array.from(supply.selectedOptions, option => option.value);
        const added = selected.find(ref => !supplySelection.includes(ref));
        supplySelection = added?.startsWith("region:") ? [added]
            : added ? selected.filter(ref => ref.startsWith("coordinate:")) : selected;
        for (const option of supply.options) option.selected = supplySelection.includes(option.value);
    });

    /** @param {object|null|undefined} region @returns {boolean} */
    function regionStorageEnabled(region) {
        if (!region) return false;
        return typeof region.storageEnabled === "boolean"
            ? region.storageEnabled
            : (region.storageMode === "BOX_MIXED" || region.storageMode === "BOX_PURE");
    }

    /** @returns {"NORMAL" | "BOX_MIXED" | "BOX_PURE" | null} */
    function destinationStorageMode() {
        const ref = String(destination.value || "");
        if (!ref.startsWith("region:")) return null;
        const id = ref.slice("region:".length);
        const region = (directory.regions || []).find(item => String(item.id) === id);
        if (!regionStorageEnabled(region)) return null;
        return region.storageMode || "NORMAL";
    }

    /** @returns {boolean} */
    function effectiveBoxedDelivery() {
        const regionMode = destinationStorageMode();
        if (regionMode === "NORMAL") return false;
        if (regionMode === "BOX_MIXED" || regionMode === "BOX_PURE") return true;
        return boxedDelivery.checked;
    }

    /** @returns {void} */
    function syncDestinationBoxedUi() {
        const regionMode = destinationStorageMode();
        if (!regionMode) {
            if (regionStorageNote) regionStorageNote.hidden = true;
            boxedSettings.root.hidden = false;
            if (boxedToggleRow) boxedToggleRow.hidden = false;
            if (boxedModeRow) boxedModeRow.hidden = false;
            boxedSettings.refresh();
            return;
        }
        if (regionMode === "NORMAL") {
            if (regionStorageNote) {
                regionStorageNote.textContent = "当前交付目标已设为「普通散装」储存区，本次交付将严格按散货存入，不启用装盒设置。";
                regionStorageNote.hidden = false;
            }
            boxedSettings.root.hidden = true;
            return;
        }
        const label = regionMode === "BOX_PURE" ? "盒装储存 · 纯盒（单装一种）" : "盒装储存 · 杂盒（允许混装）";
        if (regionStorageNote) {
            regionStorageNote.textContent = `当前交付目标已设为「${label}」储存区，将严格按区域储存方式装盒交付；下方可指定空盒仓库。`;
            regionStorageNote.hidden = false;
        }
        boxedSettings.root.hidden = false;
        if (boxedToggleRow) boxedToggleRow.hidden = true;
        if (boxedModeRow) boxedModeRow.hidden = true;
        boxedOptions.hidden = false;
        boxedOptions.inert = false;
    }

    function cleanupSettings() {
        const settings = facilities.read();
        settings.yieldMode = byId("material-yield").value;
        const region = supplySelection.find(ref => ref.startsWith("region:"));
        settings.emptyBoxRefs = region ? [] : supplySelection;
        if (region) settings.emptyBoxWarehouse = {
            enabled: effectiveBoxedDelivery(), warehouseRef: region, retainInCache: false, cacheLimit: 0
        };
        return settings;
    }

    const previewStatus = byId("material-preview-status");
    const previewNote = byId("material-preview-note");
    const saveStatus = byId("material-save-status");
    const preview = byId("material-preview");
    const items = byId("material-preview-items");
    const list = byId("material-task-list");
    const add = byId("new-material-task");
    const remove = byId("delete-material-task");
    const selects = window.StowlingTaskSelect?.create(form);
    const historyPanel = byId("material-history");
    const historyList = byId("material-history-list");
    const historyStatus = byId("material-history-status");
    const historyDrawerToggle = byId("material-history-drawer-toggle");
    const historySettings = Settings.bindDisclosure(historyPanel, byId("material-history-toggle"), historyList);
    let historyDrawerOpen = false;
    const flow = window.StowlingTaskFlow?.create(byId("material-flow-section"), {
        initialStep: "materials",
        onStepChange() {
            selects?.refresh(true);
        },
        onReset(stepKey) {
            if (!current || form.querySelector("fieldset")?.disabled) return;
            if (stepKey === "filter") {
                iceInsteadOfWater.checked = false;
                skipWater.checked = false;
                skipLava.checked = false;
                skipMinecarts.checked = false;
                renderPreview();
                markDirty();
            } else if (stepKey === "boxed") {
                if (destinationStorageMode()) return;
                boxedDelivery.checked = false;
                boxedSettings.refresh();
                markDirty();
                renderSummaries();
            } else if (stepKey === "cleanup") {
                byId("material-yield").value = "STAGE";
                facilities.set({destinationRef: null, packingPositionRef: null});
                markDirty();
                renderSummaries();
            }
        }
    });
    let historyEntries = [];
    let historyRequest = 0;
    const taskRows = new Map();
    let formHost = draftBody;
    let rows = [];
    let locations = new Map();
    let sourceLocations = new Map();
    let sourceSelection = [];
    let recentRuns = [];
    let activeRunsByTask = new Map();
    let pendingRuns = new Map();
    let revision = "";
    let current = null;
    let materials = {};
    let unsupported = {};
    let manual = {};
    let directory = {};
    let inventory;
    let inventoryError = "";
    let stockRequest = 0;
    const catalog = new Map();
    const query = byId("material-query");
    const quantity = byId("material-quantity");
    const unit = byId("material-unit");
    const addNote = byId("material-add-note");
    const missingOnly = byId("material-missing");
    const hasList = () => Object.keys(materials).length + Object.keys(manual).length > 0;
    let ready = false;
    let loading = false;
    let busy = false;
    let saving = false;
    let editVersion = 0;
    const autosave = Autosave.create(form, save, () => busy || loading || saving);
    const page = window.StowlingTaskEditor.create({
        source: "material", form, message: saveStatus,
        draftToggle, autosave, problem,
        expanded: () => current?.expanded,
        collapse() {
            current.expanded = false;
            controls();
        }
    });

    function materialError() {
        if (!hasList()) return "请添加材料或上传投影，空清单不会覆盖已保存任务";
        if (Object.keys(requestedMaterials()).length && !sourceSelection.length) return "请选择取货分类区或区域";
        if (!destination.value) return "请选择交付容器或区域";
        if (effectiveBoxedDelivery() && supplySelection.includes(destination.value)) return "交付位置与空盒仓库不能相同";
        return "";
    }

    /** @returns {"materials" | "source" | "delivery" | "boxed" | null} */
    function invalidStep() {
        if (!hasList()) return "materials";
        if (Object.keys(requestedMaterials()).length && !sourceSelection.length) return "source";
        if (!destination.value) return "delivery";
        if (effectiveBoxedDelivery() && supplySelection.includes(destination.value)) return "boxed";
        return null;
    }

    function problem(reason) {
        return page.locate(reason || materialError(), [
            [/空盒/, "material-supply"], [/交付|目的地/, "material-destination"],
            [/取货|来源/, "material-source-zone"], [/投影文件/, "material-file"],
            [/清单|添加材料/, "material-query"]
        ]);
    }

    /** @param {string} id @returns {boolean} */
    function isShulkerBoxId(id) {
        return id === "minecraft:shulker_box"
            || (id.startsWith("minecraft:") && id.endsWith("_shulker_box"));
    }

    /** @param {string} id @returns {boolean} */
    function isMinecartId(id) {
        return id === "minecraft:minecart"
            || (id.startsWith("minecraft:") && id.endsWith("_minecart"));
    }

    const canView = () => (typeof S.canViewTask === "function"
        ? S.canViewTask("material_collection") : true);
    const canRun = () => (typeof S.canRunTask === "function"
        ? S.canRunTask("material_collection") : true);
    const canEdit = () => (typeof S.canEditTask === "function"
        ? S.canEditTask("material_collection") : true);
    const isAdmin = () => (typeof S.canManageRuntime === "function"
        ? S.canManageRuntime() : true);

    /** @param {object} run @returns {number} */
    function runTimestamp(run) {
        const value = Date.parse(String(run?.updatedAt || run?.startedAt || ""));
        return Number.isNaN(value) ? 0 : value;
    }

    /** @param {string} id @returns {object | null} */
    function latestRunFor(id) {
        let best = null;
        let bestTime = -1;
        for (const run of recentRuns) {
            if (!run || run.taskId !== id || run.state === "QUEUED") continue;
            const time = runTimestamp(run);
            if (!best || time >= bestTime) {
                best = run;
                bestTime = time;
            }
        }
        return best;
    }

    /** @param {object} run @returns {string} */
    function materialResultLabel(run) {
        const clean = String(run?.message || "")
            .replace(/^第 [\d.]+ 步（[^）]+）执行失败[:：]\s*/, "")
            .trim();
        switch (run?.state) {
            case "RUNNING":
                return clean || "收集材料中";
            case "WAITING":
                return clean || "等待中";
            case "INTERRUPTING":
                return "正在停止";
            case "INTERRUPTION_FAILED":
                return clean ? `停止失败：${clean}` : "停止失败";
            case "SUCCEEDED":
                return clean || "材料收集完成";
            case "CANCELLED":
                return clean || "已取消收集";
            case "FAILED":
                return clean ? `收集失败：${clean}` : "收集失败";
            case "SKIPPED":
                return clean || "已跳过";
            case "PREEMPTED":
                return clean || "已中断";
            default:
                return clean;
        }
    }

    /** @returns {void} */
    function controls() {
        const disabled = busy || (loading && !ready) || !S.isConnected();
        const editAllowed = canEdit();
        const runAllowed = canRun();
        const admin = isAdmin();
        const editingRunning = !admin && Boolean(current?.id) && activeRunsByTask.has(current.id);
        add.hidden = !editAllowed;
        add.disabled = disabled || !revision || !editAllowed;
        form.querySelector("fieldset").disabled = disabled || !editAllowed;
        remove.hidden = !current?.id || !editAllowed;
        remove.disabled = disabled || !editAllowed || editingRunning;
        selects?.refresh(true);
        const isDraft = current?.id === null;
        draft.hidden = !isDraft;
        draftToggle.disabled = disabled;
        page.disclose(draftToggle, draftBody, isDraft && current.expanded, "自动收集材料",
            isDraft ? (current.localDraftId || "") : "");
        for (const [id, row] of taskRows) {
            const selected = current?.id === id;
            const activeRuns = activeRunsByTask.get(id) || [];
            const running = activeRuns.length > 0;
            const pending = pendingRuns.get(id);
            const stopBlocked = running && !admin;
            const unsaved = selected && current.dirty;
            row.button.disabled = disabled;
            row.run.checked = pending ?? running;
            row.run.disabled = disabled || pending !== undefined
                || (!running && (unsaved || !runAllowed)) || stopBlocked;
            row.run.setAttribute("aria-busy", String(pending !== undefined));
            row.run.setAttribute("aria-label", `${running ? "关闭" : "开始"}任务：${row.name}`);
            row.run.title = stopBlocked ? "仅管理员可停止正在运行的任务"
                : !running && !runAllowed ? "当前账号仅有查看权限"
                : unsaved && !running ? "修改保存后可开始任务"
                : running ? "关闭任务" : "开始任务";
            row.state.textContent = pending !== undefined
                ? (pending ? "正在开始任务" : "正在关闭任务")
                : running ? "排队或运行中"
                : unsaved ? "未保存修改" : "已保存";
            const lastRun = !running && pending === undefined
                ? latestRunFor(id) : activeRuns[0] || null;
            const resultText = lastRun ? materialResultLabel(lastRun) : "";
            row.result.hidden = !resultText;
            if (row.result.textContent !== resultText) {
                row.result.textContent = resultText;
            }
            page.disclose(row.button, row.body, selected && current.expanded, row.name);
        }
    }

    /** @returns {void} */
    function notifyCount() {
        document.dispatchEvent(new CustomEvent("stowling:material-task-count", {
            detail: {count: rows.length, draftActive: current?.id === null}
        }));
    }

    /** @param {string} selected @returns {void} */
    function renderDestinations(selected) {
        destination.replaceChildren(new Option("请选择交付位置", ""));
        for (const [value, label] of locations) {
            destination.add(new Option(label, value));
        }
        if (selected && !locations.has(selected)) {
            const missing = new Option("原交付位置已删除，请重新选择", selected);
            missing.disabled = true;
            destination.add(missing);
        }
        destination.value = selected;
        Picker.group(destination);
    }

    /** @param {string[]} selected @returns {void} */
    function renderSources(selected) {
        sourceSelection = [...selected];
        sourceZone.replaceChildren();
        const options = new Map(sourceLocations);
        for (const value of selected) {
            if (!options.has(value)) options.set(value, "原取货来源已失效，请重新选择");
        }
        for (const [value, label] of options) {
            const option = new Option(label, value);
            option.selected = selected.includes(value);
            option.dataset.selectionOrder = String(selected.indexOf(value));
            sourceZone.append(option);
        }
        Picker.group(sourceZone, undefined, "category-zones", false);
    }

    /** @returns {void} */
    function updateSources() {
        const selected = new Set(Array.from(sourceZone.selectedOptions, option => option.value));
        sourceSelection = [...sourceSelection.filter(value => selected.delete(value)), ...selected];
        for (const option of sourceZone.selectedOptions) {
            option.dataset.selectionOrder = String(sourceSelection.indexOf(option.value));
        }
    }

    /** @returns {{requested: Record<string, number>, skippedShulkers: number}} */
    function computeMaterials() {
        const requested = {};
        let skippedShulkers = 0;
        for (const [rawId, rawCount] of Object.entries(materials)) {
            const count = Number(rawCount);
            if (!Number.isFinite(count) || count <= 0) continue;
            if (isShulkerBoxId(rawId)) {
                skippedShulkers += 1;
                continue;
            }
            const id = rawId === "minecraft:potion[water]" ? "minecraft:potion" : rawId;
            requested[id] = (requested[id] || 0) + count;
        }
        if (iceInsteadOfWater.checked || skipWater.checked) {
            const waterBuckets = requested["minecraft:water_bucket"];
            if (iceInsteadOfWater.checked && waterBuckets) {
                requested["minecraft:ice"] = (requested["minecraft:ice"] || 0) + waterBuckets;
            }
            delete requested["minecraft:water_bucket"];
        }
        if (skipLava.checked) {
            delete requested["minecraft:lava_bucket"];
        }
        if (skipMinecarts.checked) {
            for (const id of Object.keys(requested)) {
                if (isMinecartId(id)) {
                    delete requested[id];
                }
            }
        }
        for (const [id, count] of Object.entries(manual)) requested[id] = (requested[id] || 0) + count;
        return {requested, skippedShulkers};
    }

    /** @returns {Record<string, number>} */
    function requestedMaterials() {
        return computeMaterials().requested;
    }

    /** @param {boolean} boxed @param {boolean} single @returns {string} */
    function deliveryMethod(boxed, single) {
        return boxed ? (single ? "纯净盒交付" : "混杂盒交付") : "散装交付";
    }

    /** @returns {void} */
    function syncHistoryDrawer() {
        const hasTask = Boolean(current?.id);
        if (historyDrawerToggle) {
            historyDrawerToggle.hidden = !hasTask;
            historyDrawerToggle.setAttribute("aria-expanded", String(hasTask && historyDrawerOpen));
            const countText = historyEntries.length ? `（${historyEntries.length} 批）` : "";
            historyDrawerToggle.textContent = historyDrawerOpen
                ? `收起交付记录${countText} ▴`
                : `查看交付记录${countText} ▾`;
        }
        if (historyPanel) {
            historyPanel.hidden = !hasTask || !historyDrawerOpen;
            if (hasTask && historyDrawerOpen) {
                historySettings.setExpanded(true);
            }
        }
    }

    /** @returns {void} */
    function renderSummaries() {
        const {requested} = computeMaterials();
        const count = Object.keys(requested).length;
        const warnings = Object.keys(unsupported).length;
        const cleanPlace = text => String(text || "")
            .replace(/^(?:容器坐标|坐标|点位|区域|容器区域|分类区|仓库|文件夹)\s*·\s*/, "")
            .replace(/（\d+\s*个[^）]+）\s*$/, "").trim();
        const sourceNames = sourceSelection.map(ref => cleanPlace(sourceLocations.get(ref)) || "已失效来源");
        const sourceName = sourceNames.join("、");
        const sourcePart = sourceName ? ` · ${sourceName}` : "";
        const sourceDesc = byId("material-source-description");
        if (sourceDesc) {
            sourceDesc.textContent = hasList()
                ? `${count} 种材料${warnings ? ` · ${warnings} 种需人工处理` : ""}${sourcePart}`
                : warnings ? `${warnings} 种需人工处理${sourcePart}`
                    : sourceName || "尚未添加材料";
        }
        const target = cleanPlace(locations.get(destination.value)) || "选择交付位置";
        const modeLabels = {INDEPENDENT: "独立交付", TOP_UP: "补齐交付", APPEND: "追加交付"};
        const modeNote = byId("material-mode-note");
        if (modeNote) {
            modeNote.textContent = ({
                INDEPENDENT: "新批次只用空箱，无空箱时等待。",
                TOP_UP: "盘点交付处，只补已有之外的缺口。",
                APPEND: "按完整清单交付，允许与原物品混放。"
            })[mode.value];
        }
        syncDestinationBoxedUi();
        const regionMode = destinationStorageMode();
        const method = regionMode === "NORMAL" ? "沿用区域 · 普通散装"
            : regionMode === "BOX_PURE" ? "沿用区域 · 纯盒"
            : regionMode === "BOX_MIXED" ? "沿用区域 · 杂盒"
            : deliveryMethod(boxedDelivery.checked, boxedMode.value === "pure");
        const deliveryDesc = byId("material-delivery-description");
        if (deliveryDesc) deliveryDesc.textContent = `${target} · ${method}`;
        const rules = [];
        if (iceInsteadOfWater.checked) rules.push("普通冰替代水桶");
        if (skipWater.checked) rules.push("不收集水桶");
        if (skipLava.checked) rules.push("不收集岩浆桶");
        if (skipMinecarts.checked) rules.push("不收集矿车");
        const filterDesc = byId("material-unstackable-description");
        if (filterDesc) filterDesc.textContent = rules.join(" · ") || "默认跳过潜影盒";

        if (!flow) return;
        const listMissing = !hasList();
        const listVal = listMissing
            ? "尚未添加材料"
            : `${count} 种材料${warnings ? ` · ${warnings} 项需处理` : ""}`;
        const filterActive = rules.length > 0;
        const filterVal = filterActive ? rules.join(" · ") : "默认跳过潜影盒";
        const sourceMissing = count > 0 && !sourceSelection.length;
        const sourceVal = sourceNames.length
            ? (sourceNames.length > 1 ? `${sourceNames[0]} 等 ${sourceNames.length} 项` : sourceNames[0])
            : "尚未选择来源";
        const deliveryMissing = !destination.value;
        const deliveryVal = deliveryMissing
            ? "尚未选择交付位置"
            : `${target} · ${modeLabels[mode.value] || "补齐交付"}`;
        const boxedConflict = effectiveBoxedDelivery() && Boolean(destination.value)
            && supplySelection.includes(destination.value);
        const boxedActive = effectiveBoxedDelivery();
        const boxedRegionManaged = Boolean(regionMode);
        const boxedVal = boxedConflict
            ? "空盒仓库与交付位置冲突"
            : regionMode === "NORMAL"
                ? "沿用区域 · 普通散装"
                : regionMode === "BOX_PURE" || regionMode === "BOX_MIXED"
                    ? `${method}${supplySelection.length ? ` · ${supplySelection.length} 处空盒` : ""}`
                    : boxedActive
                        ? `${method}${supplySelection.length ? ` · ${supplySelection.length} 处空盒` : ""}`
                        : "散装交付";
        const cleanup = facilities.read();
        const yieldValue = byId("material-yield")?.value || "STAGE";
        const cleanupCustom = yieldValue !== "STAGE" || Boolean(cleanup.destinationRef)
            || Boolean(cleanup.packingPositionRef);
        const cleanupVal = (yieldValue === "NEVER" ? "不可中断" : "阶段中断")
            + (cleanup.destinationRef ? " · 已定存放位" : " · 沿用交付位置");

        flow.render([
            {
                key: "materials", idx: "01", name: "材料清单", row: 1,
                state: listMissing ? "missing" : "active",
                tag: listMissing ? "待填" : "必选",
                tagClass: listMissing ? "is-miss" : "is-req",
                val: listVal
            },
            {
                key: "filter", idx: "02", name: "投影过滤", row: 1,
                optional: true, dashedIncoming: !filterActive,
                state: filterActive ? "active" : "skip",
                tag: filterActive ? "生效" : "默认",
                tagClass: filterActive ? "is-req" : "is-skip",
                val: filterVal,
                canReset: filterActive, resetLabel: "恢复默认"
            },
            {
                key: "source", idx: "03", name: "取货来源", row: 1,
                state: sourceMissing ? "missing" : (sourceNames.length ? "active" : "default"),
                tag: sourceMissing ? "待填" : "必选",
                tagClass: sourceMissing ? "is-miss" : "is-req",
                val: sourceVal
            },
            {
                key: "delivery", idx: "04", name: "交付位置", row: 2,
                state: deliveryMissing ? "missing" : "active",
                tag: deliveryMissing ? "待填" : "必选",
                tagClass: deliveryMissing ? "is-miss" : "is-req",
                val: deliveryVal
            },
            {
                key: "boxed", idx: "05", name: "潜影盒交付", row: 2,
                optional: !boxedRegionManaged, dashedIncoming: !boxedActive && !boxedConflict && !boxedRegionManaged,
                state: boxedConflict ? "missing" : (boxedActive || boxedRegionManaged ? "active" : "skip"),
                tag: boxedConflict ? "冲突"
                    : regionMode === "NORMAL" ? "区域散装"
                    : boxedRegionManaged ? "区域装盒"
                    : (boxedActive ? "装盒" : "散装"),
                tagClass: boxedConflict ? "is-miss" : (boxedActive || boxedRegionManaged ? "is-req" : "is-skip"),
                val: boxedVal,
                canReset: !boxedRegionManaged && boxedActive, resetLabel: "恢复散装"
            },
            {
                key: "cleanup", idx: "06", name: "中断收尾", row: 2,
                optional: true, dashedIncoming: !cleanupCustom,
                state: cleanupCustom ? "active" : "skip",
                tag: cleanupCustom ? "已改" : "默认",
                tagClass: cleanupCustom ? "is-req" : "is-skip",
                val: cleanupVal,
                canReset: cleanupCustom, resetLabel: "恢复默认"
            }
        ]);
    }

    function lastCheck(entry, position) {
        const chest = inventory?.containers?.find(box => box.dimension === entry.dimension
            && box.positions.some(p => p.x === position.x && p.y === position.y && p.z === position.z));
        if (!chest || !chest.recordedAt || !Number.isFinite(Date.parse(chest.recordedAt))
                || Date.parse(chest.recordedAt) < entry.time) return "交付后未核对";
        const time = new Date(chest.recordedAt).toLocaleString("zh-CN");
        return `${chest.occupiedSlots === 0 ? "已取空" : "箱内有物品"} · ${time} 核对`;
    }

    function renderHistory() {
        const expanded = new Set(Array.from(historyList.children).filter(row => row.open).map(row => row.dataset.id));
        const names = {INDEPENDENT: "独立交付", TOP_UP: "补齐交付", APPEND: "追加交付"};
        const states = {SUCCEEDED: "已完成", CANCELLED: "已取消", FAILED: "未完成", PREEMPTED: "已中断", SKIPPED: "已跳过"};
        const label = id => catalog.get(id)?.name || id;
        historyList.replaceChildren();
        for (const entry of historyEntries) {
            const row = S.element("details", "material-record");
            row.dataset.id = entry.id;
            row.open = expanded.has(entry.id);
            const date = new Date(entry.time).toLocaleString("zh-CN");
            row.append(S.element("summary", "", `${date} · ${states[entry.state] || entry.state} · ${entry.chests.length} 个箱子`));
            row.append(S.element("p", "muted", `${names[entry.mode]} · ${entry.packing} · ${Object.keys(entry.required).length} 种材料`));
            for (const [id, count] of Object.entries(entry.required)) {
                const already = entry.existing[id] ? ` · 原有 ${entry.existing[id]}` : "";
                row.append(S.element("p", "", `${label(id)} · 需要 ${count}${already} · 已交 ${entry.delivered[id] || 0} · 未交 ${entry.remaining[id] || 0}`));
            }
            for (const chest of entry.chests) {
                const {x, y, z} = chest.position;
                const where = `箱子 (${x}, ${y}, ${z})`;
                const contents = Object.entries(chest.items).map(([id, count]) => `${label(id)} × ${count}`).join("、");
                row.append(S.element("strong", "", where), S.element("small", "muted", lastCheck(entry, chest.position)),
                    S.element("p", "", contents));
            }
            historyList.append(row);
        }
    }

    async function loadHistory() {
        const id = current?.id;
        const serial = ++historyRequest;
        syncHistoryDrawer();
        if (!id) return;
        historyStatus.textContent = "正在读取交付记录…";
        try {
            const entries = await S.request("/v1/material-history/" + encodeURIComponent(id));
            if (serial !== historyRequest || current?.id !== id) return;
            historyEntries = entries;
            historyStatus.textContent = entries.length
                ? `当前世界和维度 · ${entries.length} 批 · 展开查看箱子位置` : "当前世界和维度暂无交付记录";
            renderHistory();
            syncHistoryDrawer();
        } catch {
            if (serial === historyRequest) historyStatus.textContent = "暂时无法读取交付记录";
        }
    }

    async function loadCatalog() {
        try {
            const entries = await S.request("/v1/material-catalog");
            for (const entry of entries) catalog.set(entry.id, entry);
            suggest();
            if (current) { renderPreview(); renderHistory(); }
        } catch {
            addNote.textContent = "物品目录暂不可用，可按完整物品 ID 添加单件数量";
        }
    }

    function suggest() {
        const text = query.value.trim().toLowerCase();
        const choices = [];
        for (const {id, name} of catalog.values()) {
            if (text && !name.toLowerCase().includes(text) && !id.includes(text)) continue;
            choices.push(new Option(name, id));
            if (choices.length >= 40) break;
        }
        byId("material-suggestions").replaceChildren(...choices);
    }

    function addMaterial() {
        const text = query.value.trim().toLowerCase();
        const id = catalog.get(text)?.id || catalog.get("minecraft:" + text)?.id
            || [...catalog.values()].find(entry => entry.name.toLowerCase() === text)?.id
            || (!catalog.size && /^[a-z0-9_.-]+:[a-z0-9_./-]+$/.test(text) ? text : "");
        if (!id || isShulkerBoxId(id) || id === "minecraft:air") {
            addNote.textContent = "请选择一种可收集的材料";
            return;
        }
        const size = catalog.get(id)?.stackSize;
        const factor = unit.value === "box" ? size * 27 : unit.value === "stack" ? size : 1;
        const count = Number(quantity.value);
        const amount = count * factor;
        if (!Number.isInteger(count) || count <= 0 || !Number.isSafeInteger(amount)
                || amount + (requestedMaterials()[id] || 0) > 2147483647) {
            addNote.textContent = "请填写有效的正整数，按组或盒添加需先读取物品目录";
            return;
        }
        manual[id] = (manual[id] || 0) + amount;
        addNote.textContent = `已添加 ${catalog.get(id)?.name || id} × ${amount}`;
        query.value = "";
        suggest();
        markDirty();
        renderPreview();
        query.focus();
    }

    function contains(area, p) {
        return ["X", "Y", "Z"].every(axis => {
            const a = area["first" + axis], b = area["second" + axis];
            const value = p[axis.toLowerCase()];
            return Math.min(a, b) <= value && value <= Math.max(a, b);
        });
    }

    function stockTotals() {
        if (inventory?.state !== "READY") return null;
        const selected = new Set(sourceSelection);
        for (const [ref, folder] of Object.entries(directory.catalog?.placements || {})) {
            if (selected.has("folder:" + folder)) selected.add(ref);
        }
        for (const warehouse of directory.catalog?.warehouses || []) {
            if (!selected.has("warehouse:" + warehouse.id)) continue;
            for (const member of warehouse.members || []) selected.add(member);
        }
        const areas = [], excluded = [], includedPoints = [];
        const cleanup = cleanupSettings();
        const blocked = new Set([destination.value, ...(cleanup.emptyBoxRefs || []),
            cleanup.emptyBoxWarehouse?.enabled ? cleanup.emptyBoxWarehouse.warehouseRef : null]);
        for (const region of directory.regions || []) {
            const ref = "region:" + region.id;
            if (selected.has(ref)) areas.push(region);
            if (blocked.has(ref)) excluded.push(region);
        }
        for (const point of directory.coordinates || []) {
            const ref = "coordinate:" + point.id;
            if (selected.has(ref) && (!point.dimension || point.dimension === inventory.currentDimension)) {
                includedPoints.push(point);
            }
        }
        for (const zone of directory.categoryZones || []) {
            const include = selected.has("category-zone:" + zone.id);
            for (const binding of zone.bindings || []) {
                if (include) areas.push(binding.storageArea);
                if (include || binding.ruleId === "MARKER_CONTAINER_CONTENTS") {
                    excluded.push(binding.markerArea);
                }
            }
        }
        const points = (directory.coordinates || []).filter(p => blocked.has("coordinate:" + p.id)
            && (!p.dimension || p.dimension === inventory.currentDimension));
        const totals = new Map();
        let known = 0;
        for (const box of inventory.containers) {
            if (box.dimension !== inventory.currentDimension) continue;
            if (sourceSelection.length && !box.positions.some(p =>
                    areas.some(area => contains(area, p))
                    || includedPoints.some(q => p.x === q.x && p.y === q.y && p.z === q.z))) continue;
            if (box.positions.some(p => excluded.some(area => contains(area, p))
                    || points.some(q => p.x === q.x && p.y === q.y && p.z === q.z))) continue;
            known++;
            for (const entry of box.items) {
                if (entry.key?.endsWith("@stowling:named_item")) continue;
                totals.set(entry.itemId, (totals.get(entry.itemId) || 0) + entry.loose + entry.boxed);
            }
        }
        return known ? {totals, known} : null;
    }

    async function refreshStock(force = false) {
        const serial = ++stockRequest;
        inventory = null;
        inventoryError = "正在读取库存记录…";
        renderPreview();
        try {
            const response = await S.request("/v1/warehouse-inventory" + (force ? "?force=true" : ""));
            if (serial !== stockRequest) return;
            inventory = response;
            inventoryError = response.state === "READY" ? "" : response.message || "暂时无法读取库存";
        } catch (error) {
            if (serial !== stockRequest) return;
            inventoryError = "库存未知 · " + error.message;
        }
        if (current) { renderPreview(); renderHistory(); }
    }

    // Edit the total while retaining the projection portion up to its current amount.
    function setCount(id, count) {
        const raw = [id];
        if (id === "minecraft:potion") raw.push("minecraft:potion[water]");
        if (id === "minecraft:ice" && iceInsteadOfWater.checked) raw.push("minecraft:water_bucket");
        for (const key of raw) {
            const keep = Math.min(count, materials[key] || 0);
            if (keep) materials[key] = keep;
            else delete materials[key];
            count -= keep;
        }
        if (count) manual[id] = count;
        else delete manual[id];
        markDirty();
        renderPreview();
    }

    function renderPreview() {
        const {requested, skippedShulkers} = computeMaterials();
        const stock = hasList() ? stockTotals() : null;
        const gap = id => Math.max(0, requested[id] - (stock?.totals.get(id) || 0));
        const counts = Object.entries(requested).sort(([a], [b]) => stock ? gap(b) - gap(a) : 0);
        const missing = counts.filter(([id]) => gap(id)).length;
        preview.hidden = !hasList() && !Object.keys(unsupported).length;
        byId("material-preview-title").textContent = `材料清单 · ${counts.length} 种`
            + (stock ? ` · 预计缺 ${missing} 种` : " · 库存未知");
        const scope = sourceSelection.length ? "所选来源" : "当前维度";
        byId("material-stock-note").textContent = stock
            ? `${scope} · 已记录 ${stock.known} 个容器，含盒内材料。未记录的箱子和后续变动未计入，刷新只重读记录。`
            : inventoryError || scope + "暂无可用记录，库存和缺口未知";
        missingOnly.disabled = !stock;
        if (previewNote) {
            previewNote.textContent = skippedShulkers
                ? `已自动跳过 ${skippedShulkers} 种潜影盒` : "";
            previewNote.hidden = !skippedShulkers;
        }
        items.replaceChildren();
        if (hasList() && !counts.length) items.append(S.element("li", "muted", "按当前设置无需收集材料"));
        if (stock && missingOnly.checked && counts.length && !missing) {
            items.append(S.element("li", "muted", "按库存记录，材料已充足"));
        }
        for (const [id, count] of counts) {
            if (missingOnly.checked && stock && !gap(id)) continue;
            const name = catalog.get(id)?.name || id;
            const row = S.element("li", "material-line");
            row.dataset.item = id;
            row.dataset.count = String(count);
            const label = S.element("span", "", name);
            label.title = id + (manual[id] ? ` · 手动 ${manual[id]} 个` : "");
            const edit = S.element("button", "", String(count));
            edit.type = "button";
            edit.setAttribute("aria-label", `修改${name}的需求数量，当前 ${count} 个`);
            edit.addEventListener("click", () => {
                const answer = window.prompt(`${name} · 需求总数（个）`, String(count));
                if (answer === null) return;
                const value = Number(answer);
                if (Number.isInteger(value) && value > 0 && value <= 2147483647) setCount(id, value);
                else S.showToast("请输入有效的正整数");
            });
            const del = S.element("button", "", "×");
            del.type = "button";
            del.setAttribute("aria-label", "删除" + name);
            del.addEventListener("click", () => setCount(id, 0));
            row.append(label, edit, S.element("span", "", stock ? String(stock.totals.get(id) || 0) : "—"),
                S.element("span", stock && gap(id) ? "short" : "", stock ? String(gap(id) || "充足") : "—"), del);
            items.append(row);
        }
        for (const [id, count] of Object.entries(unsupported)) {
            items.append(S.element("li", "muted", `需人工处理 · ${id} × ${count}`));
        }
        renderSummaries();
        controls();
    }

    query.addEventListener("input", suggest);
    for (const input of [query, quantity]) input.addEventListener("keydown", event => {
        if (event.key === "Enter" && !event.isComposing) {
            event.preventDefault();
            addMaterial();
        }
    });
    byId("material-add").addEventListener("click", addMaterial);
    byId("material-refresh").addEventListener("click", () => void refreshStock(true));
    missingOnly.addEventListener("change", renderPreview);
    byId("material-clear").addEventListener("click", () => {
        if (!window.confirm("清空投影和手动材料？重新添加材料后才会保存。")) return;
        materials = {};
        manual = {};
        unsupported = {};
        file.value = "";
        previewStatus.textContent = "可选，支持单独手动添加";
        addNote.textContent = "";
        markDirty();
        renderPreview();
    });

    /** @param {object|null} task @param {object|null} [localDraft] @returns {void} */
    function fillForm(task, localDraft = null) {
        const saved = localDraft?.data || null;
        const params = task?.steps[0].parameters;
        materials = saved ? {...(saved.materials || {})} : (params ? JSON.parse(params.materials) : {});
        mode.value = saved ? (saved.mode || "INDEPENDENT") : (task ? params.deliveryMode || "TOP_UP" : "INDEPENDENT");
        manual = saved ? {...(saved.manual || {})} : JSON.parse(params?.manualMaterials || "{}");
        query.value = "";
        quantity.value = "1";
        unit.value = "one";
        missingOnly.checked = false;
        addNote.textContent = "";
        unsupported = saved ? {...(saved.unsupported || {})} : {};
        file.value = "";
        renderDestinations(saved ? (saved.destination || "") : (params?.targetRef || ""));
        renderSources(saved
            ? [...(saved.sourceSelection || [])]
            : (params?.sourceZoneRefs ? JSON.parse(params.sourceZoneRefs)
                : params?.sourceZoneRef ? [params.sourceZoneRef] : []));
        const policy = task?.cleanupPolicy || {};
        byId("material-yield").value = saved ? (saved.yieldMode || "STAGE") : (policy.yieldMode || "STAGE");
        renderSupply(saved
            ? [...(saved.supplySelection || [])]
            : (policy.emptyBoxWarehouse?.warehouseRef
                ? [policy.emptyBoxWarehouse.warehouseRef] : policy.emptyBoxRefs || []));
        facilities.set(saved?.cleanup || {...policy, destinationRef: policy.destinationRef === params?.targetRef
            ? null : policy.destinationRef});
        facilities.syncSummary?.();
        boxedDelivery.checked = saved ? Boolean(saved.boxedDelivery) : params?.boxedDelivery?.toLowerCase() === "true";
        boxedMode.value = saved ? (saved.boxedMode || "mixed")
            : (params?.singleMaterialBoxes?.toLowerCase() === "true" ? "pure" : "mixed");
        iceInsteadOfWater.checked = saved ? Boolean(saved.iceInsteadOfWater)
            : params?.iceInsteadOfWater?.toLowerCase() === "true";
        skipWater.checked = saved ? Boolean(saved.skipWater) : params?.skipWaterBuckets?.toLowerCase() === "true";
        skipLava.checked = saved ? Boolean(saved.skipLava)
            : (params?.skipLava === undefined ? iceInsteadOfWater.checked : params.skipLava.toLowerCase() === "true");
        skipMinecarts.checked = saved ? Boolean(saved.skipMinecarts)
            : params?.collectMinecarts?.toLowerCase() === "false";
        boxedSettings.refresh();
        syncDestinationBoxedUi();
        previewStatus.textContent = task ? "换投影会保留手动添加的材料"
            : "可选，支持单独手动添加";
        page.showMessage(task ? "" : "添加材料、选择取货来源和交付位置后自动保存");
        historySettings.setExpanded(false);
        historyEntries = [];
        renderHistory();
        void loadHistory();
        void refreshStock();
        if (!catalog.size) void loadCatalog();
    }

    /** @param {object|null} task @param {object|null} [localDraft] @returns {void} */
    function selectTask(task, localDraft = null) {
        const id = task?.id ?? null;
        const row = id ? taskRows.get(id) : {button: draftToggle, body: draftBody};
        if (busy || saving || !S.isConnected() || !row) return;
        if (!localDraft && current?.id === id) {
            current.expanded = !current.expanded;
            if (current.expanded) {
                void refreshStock();
                void loadHistory();
            }
        } else {
            if (!page.switchDraft(current?.dirty,
                Boolean(current?.localDraftId && window.StowlingTaskDrafts?.get(current.localDraftId)))) return;
            current = {
                id,
                revision,
                task,
                expanded: true,
                dirty: Boolean(localDraft),
                localDraftId: id ? "" : (localDraft?.id || window.StowlingTaskDrafts?.newId("material") || "")
            };
            row.body.append(form);
            formHost = row.body;
            historyDrawerOpen = false;
            flow?.resetView("materials");
            fillForm(task, localDraft);
        }
        if (current.expanded) page.claim();
        controls();
        notifyCount();
        row.button.focus();
    }

    /** @returns {void} */
    function closeEditor() {
        autosave.cancel();
        current = null;
        draftBody.append(form);
        formHost = draftBody;
        controls();
        notifyCount();
    }

    /** @param {string} path @returns {SVGElement} */
    function disclosureIcon(path) {
        const namespace = "http://www.w3.org/2000/svg";
        const svg = document.createElementNS(namespace, "svg");
        for (const [key, value] of Object.entries({width: "18", height: "18",
            viewBox: "0 0 24 24", fill: "none", stroke: "currentColor",
            "stroke-width": "1.8", "stroke-linecap": "round", "stroke-linejoin": "round",
            "aria-hidden": "true"})) {
            svg.setAttribute(key, value);
        }
        const shape = document.createElementNS(namespace, "path");
        shape.setAttribute("d", path);
        svg.append(shape);
        return svg;
    }

    /** @returns {SVGElement} */
    function materialTaskIcon() {
        const ns = "http://www.w3.org/2000/svg";
        const svg = document.createElementNS(ns, "svg");
        for (const [key, value] of Object.entries({width: "32", height: "32",
            viewBox: "0 0 32 32", fill: "none", stroke: "currentColor",
            "stroke-width": "1.65", "stroke-linecap": "round", "stroke-linejoin": "round",
            "aria-hidden": "true"})) {
            svg.setAttribute(key, value);
        }
        const sheet = document.createElementNS(ns, "rect");
        for (const [k, v] of Object.entries({x: "4", y: "5", width: "19", height: "22",
            rx: "2.5", fill: "var(--tile-left)"})) sheet.setAttribute(k, v);
        svg.append(sheet);
        for (const [fill, d] of [
            ["", "M8.5 11h10M8.5 15.5h8M8.5 20h5.5"],
            ["var(--tile-top)", "m17 17 6-3 6 3-6 3Z"],
            ["var(--tile-left)", "m17 17 6 3v7l-6-3Z"],
            ["var(--tile-right)", "m23 20 6-3v7l-6 3Z"]
        ]) {
            const path = document.createElementNS(ns, "path");
            if (fill) path.setAttribute("fill", fill);
            path.setAttribute("d", d);
            svg.append(path);
        }
        return svg;
    }

    /** @returns {void} */
    function renderRows() {
        const keep = new Set(rows.map((task) => task.id));
        for (const [id, row] of [...taskRows.entries()]) {
            if (keep.has(id)) continue;
            if (formHost === row.body) {
                draftBody.append(form);
                formHost = draftBody;
            }
            taskRows.delete(id);
        }
        const ordered = [];
        let targetHost = draftBody;
        for (const task of rows) {
            let row = taskRows.get(task.id);
            if (!row) {
                const card = S.element("article", "pickup-task-module material-task-module");
                card.dataset.taskId = task.id;
                const header = S.element("div", "pickup-task-header");
                const title = S.element("h3", "pickup-task-title");
                const titleText = S.element("span", "", task.name);
                title.append(materialTaskIcon(), titleText);
                const button = S.element("button", "pickup-task-expand");
                button.type = "button";
                button.append(disclosureIcon("m6 9 6 6 6-6"));
                const body = S.element("div", "pickup-task-body");
                body.id = `material-task-body-${task.id}`;
                const expanded = current?.id === task.id && current.expanded;
                void Settings.reveal(body, expanded);
                button.setAttribute("aria-controls", body.id);
                button.addEventListener("click", () => {
                    selectTask(rows.find((item) => item.id === task.id));
                });
                const state = S.element("span", "visually-hidden");
                state.id = `material-task-status-${task.id}`;
                state.setAttribute("role", "status");
                state.setAttribute("aria-live", "polite");
                const run = Settings.switchControl(document.createElement("input"),
                    `开始任务：${task.name}`);
                run.setAttribute("aria-describedby", state.id);
                run.addEventListener("change", () => void setRunning(task.id, run.checked));
                header.append(title, button, run);
                const result = S.element("p", "move-task-result");
                result.setAttribute("role", "status");
                result.setAttribute("aria-live", "polite");
                result.hidden = true;
                card.append(header, result, body, state);
                row = {card, titleText, button, body, state, run, result, name: task.name};
                taskRows.set(task.id, row);
            } else {
                row.name = task.name;
                row.titleText.textContent = task.name;
            }
            if (current?.id === task.id) {
                targetHost = row.body;
            }
            ordered.push(row.card);
        }
        if (formHost !== targetHost) {
            targetHost.append(form);
            formHost = targetHost;
        }
        const sameOrder = list.children.length === ordered.length
            && ordered.every((card, index) => list.children[index] === card);
        if (!sameOrder) {
            list.replaceChildren(...ordered);
        }
        controls();
        notifyCount();
    }

    /** @param {object} response @param {boolean} [refill] @returns {void} */
    function applyTasks(response, refill = true) {
        revision = response.revision;
        rows = response.tasks.filter((task) => task.steps.length === 1
            && task.steps[0].moduleId === moduleId);
        if (current?.id && !rows.some((task) => task.id === current.id)) {
            closeEditor();
        } else if (current && !current.dirty) {
            current.revision = revision;
            if (current.id) {
                current.task = rows.find((task) => task.id === current.id);
                if (refill) fillForm(current.task);
            }
        }
        renderRows();
    }

    /** @returns {Promise<void>} */
    async function load() {
        if (!canView()) {
            rows = [];
            ready = true;
            list.hidden = true;
            draft.hidden = true;
            add.hidden = true;
            renderRows();
            controls();
            return;
        }
        list.hidden = false;
        if (busy || loading || saving || !S.isConnected()) return;
        loading = true;
        if (!ready) controls();
        try {
            const [tasks, resources] = await Promise.all([S.request(endpoint), Picker.load()]);
            const {coordinates = [], regions = [], categoryZones = []} = resources;
            directory = resources;
            locations = new Map();
            for (const point of coordinates) {
                locations.set(`coordinate:${point.id}`, `容器坐标 · ${point.name}`);
            }
            for (const region of regions) {
                locations.set(`region:${region.id}`, `区域 · ${region.name}`);
            }
            sourceLocations = new Map();
            for (const {value, label} of Picker.folderOptions?.(
                    resources, ["category-zone", "region", "warehouse"]) || []) {
                sourceLocations.set(value, label);
            }
            for (const zone of categoryZones) {
                sourceLocations.set(`category-zone:${zone.id}`, `分类区 · ${zone.name}`);
            }
            for (const region of regions) {
                sourceLocations.set(`region:${region.id}`, `区域 · ${region.name}`);
            }
            for (const warehouse of resources.catalog?.warehouses || []) {
                sourceLocations.set(`warehouse:${warehouse.id}`, `储存区 · ${warehouse.name}`);
            }
            facilities.resources(coordinates, regions);
            renderSupply(supplySelection);
            renderDestinations(destination.value);
            renderSources(sourceSelection);
            ready = true;
            applyTasks(tasks);
            renderSummaries();
        } catch (error) {
            S.handleError(error, "读取材料任务失败");
        } finally {
            loading = false;
            controls();
        }
    }

    /** @returns {Promise<void>} */
    async function parseFile() {
        const selected = file.files[0];
        if (!selected || busy || !current) return;
        const retained = hasList() ? "。已保留原材料清单" : "";
        if (!selected.name.toLowerCase().endsWith(".litematic")
                || selected.size > 8 * 1024 * 1024) {
            previewStatus.textContent = "请选择 8 MiB 以内的 .litematic 文件" + retained;
            file.value = "";
            return;
        }
        busy = true;
        renderPreview();
        previewStatus.textContent = "正在解析投影…";
        try {
            const result = await S.request("/v1/schematic-materials", {
                method: "POST",
                headers: {"Content-Type": "application/octet-stream"},
                body: selected
            });
            materials = result.items;
            void refreshStock();
            unsupported = result.unsupported;
            markDirty();
            const warnings = Object.keys(unsupported).length;
            previewStatus.textContent = Object.keys(materials).length
                ? warnings ? `解析完成，${warnings} 种方块或实体需人工处理` : "解析完成"
                : "投影没有可收集的材料";
            flow?.setStep("materials");
        } catch (error) {
            previewStatus.textContent = error.message + retained;
            file.value = "";
        } finally {
            busy = false;
            renderPreview();
        }
    }

    /** @returns {void} */
    function stashDraft() {
        if (!current || current.id !== null || !current.localDraftId) return;
        const err = materialError();
        if (!err) return;
        window.StowlingTaskDrafts?.save({
            id: current.localDraftId,
            type: "material",
            name: "草稿 · 新建自动收集材料",
            kindLabel: "自动收集材料",
            missingText: err,
            data: {
                materials,
                manual,
                unsupported,
                mode: mode.value,
                destination: destination.value,
                sourceSelection,
                supplySelection,
                yieldMode: byId("material-yield").value,
                cleanup: facilities.read(),
                boxedDelivery: boxedDelivery.checked,
                boxedMode: boxedMode.value,
                iceInsteadOfWater: iceInsteadOfWater.checked,
                skipWater: skipWater.checked,
                skipLava: skipLava.checked,
                skipMinecarts: skipMinecarts.checked
            }
        });
    }

    /** @returns {void} */
    function markDirty() {
        editVersion += 1;
        current.dirty = true;
        stashDraft();
        page.changed();
        controls();
    }

    /** @returns {Promise<void>} */
    async function save() {
        if (busy || loading || saving || !current?.dirty || !S.isConnected()) return;
        const error = materialError();
        if (error) {
            const badStep = invalidStep();
            if (badStep) flow?.setStep(badStep);
            return page.showMessage(error, true);
        }
        const id = current.id;
        const previousRevision = revision;
        const version = editVersion;
        const targetRef = destination.value;
        const cleanup = cleanupSettings();
        const payload = {
            steps: [{
                ...(id ? {id: current.task.steps[0].id} : {}),
                moduleId: moduleId,
                parameters: {
                    targetRef,
                    deliveryMode: mode.value,
                    ...(sourceSelection.length > 1 ? {sourceZoneRefs: JSON.stringify(sourceSelection)}
                        : sourceSelection.length ? {sourceZoneRef: sourceSelection[0]} : {}),
                    materials: JSON.stringify(materials),
                    ...(Object.keys(manual).length ? {manualMaterials: JSON.stringify(manual)} : {}),
                    boxedDelivery: String(boxedDelivery.checked),
                    singleMaterialBoxes: String(boxedMode.value === "pure"),
                    iceInsteadOfWater: String(iceInsteadOfWater.checked),
                    skipWaterBuckets: String(skipWater.checked),
                    skipLava: String(skipLava.checked),
                    collectShulkerBoxes: "false",
                    collectMinecarts: String(!skipMinecarts.checked)
                }
            }],
            cleanupPolicy: {...cleanup, destinationRef: cleanup.destinationRef || targetRef}
        };
        saving = true;
        page.showMessage("正在自动保存…");
        try {
            const response = id
                ? await Autosave.write(`${endpoint}/${id}`, "PUT",
                    {...payload, revision: current.revision},
                    () => Autosave.latestRevision(endpoint, current.task,
                        (latest) => latest.tasks.find((task) => task.id === id)))
                : await Autosave.write(endpoint, "POST", payload);
            current.id = response.taskId || id;
            if (current.localDraftId) {
                window.StowlingTaskDrafts?.remove(current.localDraftId);
                current.localDraftId = "";
            }
            if (!id) void loadHistory();
            if (editVersion === version) {
                current.dirty = false;
            }
            applyTasks(response, false);
            changed(id ? {
                source: "material",
                action: "update",
                previousRevision,
                revision: response.revision
            } : null);
            page.showMessage(current.dirty ? "未保存修改" : "已自动保存");
        } catch (error) {
            page.showMessage(error.message, true);
        } finally {
            saving = false;
            controls();
        }
    }

    /** @param {string} id @param {boolean} enabled @returns {Promise<void>} */
    async function setRunning(id, enabled) {
        const row = taskRows.get(id);
        if (busy || !row || row.run.disabled || !S.isConnected()) {
            controls();
            return;
        }
        pendingRuns.set(id, enabled);
        controls();
        try {
            if (enabled) {
                const run = await S.request(`/v1/tasks/${encodeURIComponent(id)}/runs`, {
                    method: "POST",
                    headers: {"Content-Type": "application/json"},
                    body: JSON.stringify({})
                });
                S.showToast(run?.state === "QUEUED" ? "材料任务已加入队列" : "材料任务已开始运行");
            } else {
                const runs = activeRunsByTask.get(id) || [];
                for (const run of runs) {
                    if (!run?.runId) continue;
                    await S.request(`/v1/task-runs/${encodeURIComponent(run.runId)}/cancel`, {
                        method: "POST"
                    });
                }
                S.showToast("已请求关闭材料收集任务");
            }
            document.dispatchEvent(new Event("stowling:monitor-refresh"));
        } catch (error) {
            if (enabled) page.startFailed(row.run, error);
            S.handleError(error, enabled ? "运行材料任务失败" : "关闭材料任务失败");
            document.dispatchEvent(new Event("stowling:monitor-refresh"));
        } finally {
            pendingRuns.delete(id);
            controls();
            row.run.focus({preventScroll: true});
        }
    }

    /** @returns {Promise<void>} */
    async function deleteTask() {
        const task = rows.find((item) => item.id === current?.id);
        if (busy || !task || !window.confirm(`删除材料收集任务「${task.name}」？`)) return;
        busy = true;
        controls();
        try {
            const response = await S.request(`/v1/tasks/${task.id}`, {
                method: "DELETE",
                headers: {"Content-Type": "application/json"},
                body: JSON.stringify({revision})
            });
            applyTasks(response);
            changed();
            S.showToast("材料收集任务已删除");
        } catch (error) {
            S.handleError(error, "删除材料任务失败");
        } finally {
            busy = false;
            controls();
        }
    }

    /** @param {object|null} [detail] @returns {void} */
    function changed(detail = null) {
        document.dispatchEvent(detail
            ? new CustomEvent("stowling:material-tasks-changed", {detail})
            : new Event("stowling:material-tasks-changed"));
        document.dispatchEvent(detail
            ? new CustomEvent("stowling:tasks-changed", {detail})
            : new Event("stowling:tasks-changed"));
    }

    /** @param {Array<object>} pending @returns {void} */
    function syncActiveRuns(pending) {
        const grouped = new Map();
        for (const run of pending) {
            if (!run?.taskId || !ACTIVE_STATES.has(run.state || "QUEUED")) continue;
            let entries = grouped.get(run.taskId);
            if (!entries) {
                entries = [];
                grouped.set(run.taskId, entries);
            }
            entries.push(run);
        }
        activeRunsByTask = grouped;
    }

    page.bindEntry(add, () => current?.id === null, () => selectTask(null));
    draftToggle.addEventListener("click", () => selectTask(null));
    historyDrawerToggle?.addEventListener("click", () => {
        historyDrawerOpen = !historyDrawerOpen;
        syncHistoryDrawer();
    });
    remove.addEventListener("click", () => void deleteTask());
    byId("refresh-move-tasks").addEventListener("click", () => void load());
    file.addEventListener("change", () => void parseFile());
    boxedDelivery.addEventListener("change", renderSummaries);
    boxedMode.addEventListener("change", renderSummaries);
    iceInsteadOfWater.addEventListener("change", () => {
        if (iceInsteadOfWater.checked) skipWater.checked = false;
        renderPreview();
    });
    skipWater.addEventListener("change", () => {
        if (skipWater.checked) iceInsteadOfWater.checked = false;
        renderPreview();
    });
    skipLava.addEventListener("change", renderPreview);
    skipMinecarts.addEventListener("change", renderPreview);
    sourceZone.addEventListener("input", updateSources);
    form.addEventListener("input", (event) => {
        if ([query, quantity, unit, missingOnly, file].includes(event.target)
                || event.target.closest?.("#material-preview-items")) return;
        renderPreview();
        if (current && event.target !== file) markDirty();
    });
    document.addEventListener("stowling:tasks-changed", (event) => {
        const detail = event?.detail;
        if (detail?.source === "material") return;
        if (detail?.action === "update") {
            if (revision === detail.previousRevision) revision = detail.revision;
            if (current?.revision === detail.previousRevision) current.revision = detail.revision;
            return;
        }
        void load();
    }, window.Stowling?.pageEvents);
    document.addEventListener("stowling:task-switch-changed", ({detail}) => {
        if (revision === detail.previousRevision) revision = detail.revision;
        if (current?.revision === detail.previousRevision) current.revision = detail.revision;
    }, window.Stowling?.pageEvents);
    document.addEventListener("stowling:refresh-task-status", (event) => {
        const pending = Array.isArray(event.detail?.pending) ? event.detail.pending : [];
        syncActiveRuns(pending);
        controls();
    }, window.Stowling?.pageEvents);
    document.addEventListener("stowling:task-runs-updated", ({detail}) => {
        const before = current?.id && latestRunFor(current.id);
        recentRuns = Array.isArray(detail?.runs) ? detail.runs : [];
        const after = current?.id && latestRunFor(current.id);
        if (after && !ACTIVE_STATES.has(after.state)
                && (before?.runId !== after.runId || before?.state !== after.state)) {
            void loadHistory();
            void refreshStock();
        }
        controls();
    }, window.Stowling?.pageEvents);
    window.StowlingTaskDrafts?.register("material", {
        open(saved, options = {}) {
            selectTask(null, saved);
            if (!current || current.localDraftId !== saved.id) return;
            const err = materialError();
            if (err) {
                const badStep = invalidStep();
                if (badStep && options.locateMissing) flow?.setStep(badStep);
                page.showMessage(err, Boolean(options.locateMissing));
            } else {
                page.changed();
            }
        },
        discard(draftId) {
            if (current?.localDraftId === draftId) closeEditor();
        }
    });
    S.onConnected(load);
})();
