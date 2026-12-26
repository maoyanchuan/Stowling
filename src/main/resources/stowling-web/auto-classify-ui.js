(() => {
    "use strict";

    const Stowling = window.Stowling;
    const Auto = window.StowlingAutoClassifyTaskModel;
    const Autosave = window.StowlingTaskAutosave;
    const Drafts = window.StowlingTaskDrafts;
    const Picker = window.StowlingResourcePicker;
    const endpoint = "/v1/auto-classify-tasks";
    const cleanup = window.StowlingTaskCleanupSettings.create(
        document.querySelector("#auto-cleanup-settings"),
        {
            allowContinue: false,
            facilities: true,
            defaultLabel: "使用本任务缓存位置",
            yieldRow: document.querySelector("#classification-yield")?.closest(".move-field"),
            queueNote: document.querySelector("#pickup-queue-note")
        });
    const boxSettings = window.StowlingEmptyBoxSettings?.create(
        document.querySelector("#auto-empty-box-settings"));
    const remainderSettings = window.StowlingClassificationRemainders?.create(
        document.querySelector("#auto-remainder-settings"),
        document.querySelector("#robot-warehouse-settings"));
    const state = {
        revision: "",
        draftRevision: "",
        original: null,
        items: [],
        regularTasks: [],
        resources: {
            coordinates: [],
            regions: [],
            categoryZones: [],
            warehouses: []
        },
        draft: Auto.newDraft(),
        localDraftId: "",
        ready: false,
        loading: false,
        busy: false,
        saving: false,
        switching: false,
        editVersion: 0,
        pendingSwitch: null,
        classificationRuns: [],
        recentRuns: [],
        dirty: false,
        active: false,
        expanded: false,
        flowStep: "source",
        flowHideSkipped: false,
        phase: {collection: false, pickup: false,
            classification: false, followUp: false, warehouse: false}
    };
    const elements = {
        list: document.querySelector("#auto-task-list"),
        draft: document.querySelector("#auto-task-draft"),
        draftToggle: document.querySelector("#toggle-auto-draft"),
        draftBody: document.querySelector("#auto-draft-body"),
        form: document.querySelector("#auto-task-form"),
        fields: document.querySelector("#auto-task-fields"),
        point: document.querySelector("#auto-detection-point"),
        radius: document.querySelector("#auto-pickup-radius"),
        detectionInterval: document.querySelector("#auto-detection-interval"),
        cache: document.querySelector("#auto-cache-location"),
        sourceBoxPreprocessing: document.querySelector("#auto-source-box-preprocessing"),
        sourceBoxPreprocessingRow: document.querySelector("#auto-source-box-preprocessing-row"),
        pickupParamsDescription: document.querySelector("#auto-pickup-params-description"),
        packingRoot: document.querySelector("#auto-packing-settings"),
        packingDescription: document.querySelector("#auto-packing-description"),
        pickupHeader: document.querySelector("#auto-pickup-toggle"),
        pickupBody: document.querySelector("#auto-pickup-body"),
        targets: document.querySelector("#auto-classification-targets"),
        targetOrder: document.querySelector("#auto-classification-order"),
        collectHeader: document.querySelector("#auto-collect-toggle"),
        collectBody: document.querySelector("#auto-collect-body"),
        collectEnabled: document.querySelector("#auto-collect-enabled"),
        classifyHeader: document.querySelector("#auto-sort-toggle"),
        classifyBody: document.querySelector("#auto-sort-body"),
        classifyEnabled: document.querySelector("#auto-classify-enabled"),
        yieldMode: document.querySelector("#classification-yield"),
        message: document.querySelector("#auto-task-message"),
        resourceMessage: document.querySelector("#auto-resources-message"),
        newTask: document.querySelector("#new-auto-task"),
        newClassification: document.querySelector("#new-classification-task"),
        draftTitle: document.querySelector("#auto-draft-title"),
        draftIcon: document.querySelector("#auto-draft-icon"),
        draftRun: document.querySelector("#auto-draft-run"),
        combinedPreview: document.querySelector("#combined-task-preview"),
        cacheLabel: document.querySelector("#auto-cache-label"),
        followUp: document.querySelector("#auto-follow-up-task"),
        followUpEnabled: document.querySelector("#auto-follow-up-enabled"),
        followUpDelay: document.querySelector("#auto-follow-up-delay"),
        followUpHeader: document.querySelector("#auto-follow-up-toggle"),
        followUpBody: document.querySelector("#auto-follow-up-body"),
        followUpDescription: document.querySelector("#auto-follow-up-description"),
        followUpField: document.querySelector("#auto-follow-up-field"),
        followUpNote: document.querySelector("#auto-follow-up-note"),
        refresh: document.querySelector("#refresh-move-tasks"),
        remove: document.querySelector("#delete-auto-task"),
        warehouseEnabled: document.querySelector("#robot-warehouse-enabled"),
        warehouse: document.querySelector("#robot-warehouse-location"),
        warehouseBoxMode: document.querySelector("#robot-warehouse-box-mode"),
        overflowPacking: document.querySelector("#auto-overflow-packing-enabled"),
        warehouseHeader: document.querySelector("#robot-warehouse-toggle"),
        warehouseBody: document.querySelector("#robot-warehouse-body"),
        cacheOriginSlot: document.querySelector("#auto-cache-origin-slot"),
        cleanupHost: document.querySelector("#auto-cleanup-settings"),
        classifyFlowSection: document.querySelector("#classify-flow-section"),
        classifyFlowCanvas: document.querySelector("#classify-flow-canvas"),
        classifyFlowHideSkipped: document.querySelector("#classify-flow-hide-skipped"),
        classifyFlowStage: document.querySelector("#classify-flow-stage"),
        classifyStageStepPill: document.querySelector("#classify-stage-step-pill"),
        classifyStageTitle: document.querySelector("#classify-stage-title"),
        classifyStageReset: document.querySelector("#classify-stage-reset"),
        classifyStagePrev: document.querySelector("#classify-stage-prev"),
        classifyStageNext: document.querySelector("#classify-stage-next"),
        classifySourceSlot: document.querySelector("#classify-source-slot"),
        classifyTargetsSlot: document.querySelector("#classify-targets-slot"),
        classifyEmptyWarehouse: document.querySelector("#classify-empty-box-warehouse"),
        classifyEmptyRetainHost: document.querySelector("#classify-empty-retain-host"),
        classifyEmptyRetainToggle: document.querySelector("#classify-empty-cache-retain"),
        classifyEmptyLimitWrap: document.querySelector("#classify-empty-limit-wrap"),
        classifyEmptyLimit: document.querySelector("#classify-empty-cache-limit"),
        classifyOverflowLocations: document.querySelector("#classify-overflow-locations"),
        classifyOverflowOrder: document.querySelector("#classify-overflow-order"),
        classifyUnclassifiableLocation: document.querySelector("#classify-unclassifiable-location"),
        classifyPreprocessSlot: document.querySelector("#classify-preprocess-slot"),
        classifyFollowUpSlot: document.querySelector("#classify-followup-slot"),
        classifyYieldSlot: document.querySelector("#classify-yield-slot"),
        classifyCleanupMode: document.querySelector("#classify-cleanup-mode"),
        classifyCleanupDestinationWrap: document.querySelector("#classify-cleanup-destination-wrap"),
        classifyCleanupDestination: document.querySelector("#classify-cleanup-destination"),
        pickupFlowSection: document.querySelector("#pickup-flow-section"),
        pickupDetectSlot: document.querySelector("#pickup-detect-slot"),
        pickupCacheSlot: document.querySelector("#pickup-cache-slot"),
        pickupFollowUpSlot: document.querySelector("#pickup-followup-slot"),
        pickupCleanupSlot: document.querySelector("#pickup-cleanup-slot"),
        pickupCachePackingEnabled: document.querySelector("#pickup-cache-packing-enabled"),
        pickupCachePackingBody: document.querySelector("#pickup-cache-packing-body"),
        pickupCachePackingDescription: document.querySelector("#pickup-cache-packing-description"),
        pickupPackingEmptyBox: document.querySelector("#pickup-packing-empty-box"),
        pickupPackingThreshold: document.querySelector("#pickup-packing-threshold"),
        pickupPackingMode: document.querySelector("#pickup-packing-mode")
    };
    const CLASSIFY_FLOW_STEPS = [
        {row: 1, key: "source", idx: "01", name: "待分类物品", required: true, optional: false},
        {row: 1, key: "preprocess", idx: "02", name: "分类预处理", required: false, optional: true},
        {row: 1, key: "emptyWarehouse", idx: "03", name: "空盒补给", required: false, optional: true},
        {row: 1, key: "targets", idx: "04", name: "目标分类区", required: true, optional: false},
        {row: 2, key: "overflow", idx: "05", name: "溢出物品", required: false, optional: true},
        {row: 2, key: "unclassifiable", idx: "06", name: "不可分类物品", required: false, optional: true},
        {row: 2, key: "followUp", idx: "07", name: "后续任务", required: false, optional: true},
        {row: 2, key: "interrupt", idx: "08", name: "中断处理", required: false, optional: false}
    ];
    let flowLayoutKey = "";
    const flowNodeRefs = new Map();
    const pickupParamsRoot = document.querySelector("#auto-pickup-params-settings");
    const pickupParamsSettings = pickupParamsRoot && typeof window.StowlingSettings?.bindDisclosure === "function"
        ? window.StowlingSettings.bindDisclosure(
            pickupParamsRoot,
            document.querySelector("#auto-pickup-params-summary"),
            document.querySelector("#auto-pickup-params-options"))
        : null;
    const packingRoot = document.querySelector("#auto-packing-settings");
    const packingSettings = packingRoot && typeof window.StowlingSettings?.bindDisclosure === "function"
        ? window.StowlingSettings.bindDisclosure(
            packingRoot,
            document.querySelector("#auto-packing-summary"),
            document.querySelector("#auto-packing-options"))
        : null;
    const rows = new Map();
    let formHost = elements.draftBody;
    for (const content of elements.form.querySelectorAll(
        ".auto-phase-body:not(#auto-collect-body), .settings-detail")) {
        wrapSettingsContent(content);
    }
    const selectView = window.StowlingTaskSelect?.create(elements.form);
    const cleanupContent = elements.cleanupHost?.querySelector?.(".task-cleanup-fields") || null;
    const layoutOrigins = {
        targetsParent: elements.targets?.closest?.(".move-field")?.parentElement || null,
        preprocessParent: elements.sourceBoxPreprocessingRow?.parentElement || null,
        yieldParent: elements.yieldMode?.closest?.(".move-field")?.parentElement || null,
        detectPointParent: elements.point?.closest?.(".move-field")?.parentElement || null,
        pickupParamsParent: elements.radius?.closest?.(".move-field")?.parentElement || null,
        cleanupContentParent: cleanupContent?.parentElement || null
    };
    const pickupFlow = window.StowlingTaskFlow?.create(elements.pickupFlowSection, {
        initialStep: "detect",
        hasSkippable: true,
        onStepChange: () => selectView?.refresh(true),
        onReset(key) {
            if (locked() || !canEdit()) return;
            if (key === "followUp") {
                if (elements.followUpEnabled) elements.followUpEnabled.checked = false;
                if (elements.followUp) elements.followUp.value = "";
                if (elements.followUpDelay) elements.followUpDelay.value = "30";
                state.phase.followUp = false;
            } else if (key === "cleanup") {
                cleanup.set({destinationRef: "", resumeMode: "RESTART", emptyBoxRefs: [], packingPositionRef: ""});
            } else {
                return;
            }
            readForm();
            state.editVersion += 1;
            state.dirty = true;
            page.changed();
            updateControls();
        }
    });
    const phaseDisabledControls = new Map();
    const autosave = Autosave.create(elements.form, saveTask,
        () => state.busy || state.loading || state.saving || state.switching);
    const page = window.StowlingTaskEditor.create({
        source: "auto-classify", form: elements.form, message: elements.message,
        draftToggle: elements.draftToggle, autosave, problem,
        expanded: () => state.expanded,
        collapse() {
            state.expanded = false;
            updateControls();
        }
    });

    function problem(reason) {
        const text = (reason || Auto.validateDraft(state.draft, state.resources)[0] || "").split("；")[0];
        const classification = state.draft.kind === "CLASSIFICATION";
        const located = page.locate(text, [
            [/检测间隔/, "auto-detection-interval"], [/检测位置|检测点|检测区域|拾取点/, "auto-detection-point"],
            [/半径/, "auto-pickup-radius"], [/倒计时|延时/, "auto-follow-up-delay"],
            [/后续任务/, "auto-follow-up-task"],
            [/中断存放位置/, "classify-cleanup-destination"],
            [/空盒位置/, "pickup-packing-empty-box"],
            [/缓存容量阈值|缓存区打包方式/, "pickup-packing-threshold"],
            [/空盒保留/, classification ? "classify-empty-cache-limit" : "auto-empty-cache-limit"],
            [/空盒仓库/, classification ? "classify-empty-box-warehouse" : "auto-empty-warehouse-location"],
            [/机器人仓库/, "robot-warehouse-location"],
            [/不可分类/, classification ? "classify-unclassifiable-location" : "auto-unclassifiable-location"],
            [/总溢出|溢出/, classification ? "classify-overflow-locations" : "auto-overflow-storage-location"],
            [/物品来源|缓存位置|来源容器/, "auto-cache-location"], [/分类区|分类目标/, "auto-classification-targets"]
        ]);
        const field = located?.[0] || located?.field || null;
        if (classification && field) {
            const panel = field.closest?.("[data-flow-panel]");
            if (panel?.dataset?.flowPanel) {
                state.flowHideSkipped = false;
                state.flowStep = panel.dataset.flowPanel;
                updateControls();
            }
        } else if (state.draft.kind === "PICKUP" && field) {
            if (pickupFlow?.revealField(field)) {
                updateControls();
            }
        }
        return located;
    }

    /** @param {HTMLElement} content @returns {void} */
    function wrapSettingsContent(content) {
        if (content.querySelector?.(":scope > .task-settings-inner")) return;
        const inner = Stowling.element("div", "task-settings-inner");
        inner.append(...content.childNodes);
        content.append(inner);
    }

    /** @returns {boolean} */
    function unavailable() {
        return (state.loading && !state.ready) || state.busy || !state.ready
            || !Stowling.isConnected();
    }

    /** @returns {boolean} */
    function locked() {
        return state.loading || state.busy || state.saving || state.switching
            || !state.ready || !Stowling.isConnected();
    }

    const canView = () => (typeof Stowling.canViewTask === "function"
        ? Stowling.canViewTask("auto_classify") : true);
    const canRun = () => (typeof Stowling.canRunTask === "function"
        ? Stowling.canRunTask("auto_classify") : true);
    const canEdit = () => (typeof Stowling.canEditTask === "function"
        ? Stowling.canEditTask("auto_classify") : true);
    const isAdmin = () => (typeof Stowling.canManageRuntime === "function"
        ? Stowling.canManageRuntime() : true);

    /** @returns {Promise<void>} */
    async function loadResources() {
        if (!canView()) {
            state.items = [];
            state.ready = true;
            elements.list.hidden = true;
            elements.draft.hidden = true;
            elements.newTask.hidden = true;
            elements.newClassification.hidden = true;
            elements.resourceMessage.hidden = true;
            renderList();
            updateControls();
            return;
        }
        elements.list.hidden = false;
        if (state.loading || state.busy || state.saving || state.switching
                || !Stowling.isConnected()) {
            return;
        }
        state.loading = true;
        if (!state.ready) updateControls();
        try {
            const [tasks, resources, taskDirectory] = await Promise.all([
                Stowling.request(endpoint), Picker.load(), Stowling.request("/v1/tasks")
            ]);
            state.regularTasks = taskDirectory.tasks || [];
            state.revision = String(tasks.revision || "");
            state.items = Array.isArray(tasks.items) ? tasks.items : [];
            state.resources = {...resources, warehouses: resources.catalog?.warehouses || []};
            state.ready = true;
            if (state.draft.id && !state.dirty) {
                const item = state.items.find((task) => task.id === state.draft.id);
                if (item) {
                    state.draft = Auto.draftFromTask(item);
                    state.original = item;
                    state.draftRevision = state.revision;
                } else {
                    state.draft = Auto.newDraft();
                    state.active = false;
                    state.expanded = false;
                }
            }
            elements.resourceMessage.hidden = true;
            syncForm();
            renderList();
        } catch (error) {
            state.ready = false;
            elements.resourceMessage.hidden = false;
            elements.resourceMessage.textContent = "自动分类配置读取失败，请刷新重试。";
            elements.resourceMessage.classList.add("error");
            Stowling.handleError(error, "读取自动分类任务失败");
        } finally {
            state.loading = false;
            updateControls();
        }
    }

    /** @param {string} [mode] @returns {string} */
    function storageModeLabel(mode) {
        if (mode === "BOX_MIXED") return "盒装储存 · 杂盒（允许混装）";
        if (mode === "BOX_PURE") return "盒装储存 · 纯盒（单装一种）";
        if (mode === "NORMAL") return "普通散装";
        return "";
    }

    /**
     * @param {HTMLSelectElement} select
     * @param {Array<object>} values
     * @param {string} selected
     * @param {string} placeholder
     * @param {{showStorageMode?: boolean}} [options]
     * @returns {void}
     */
    function populateSelect(select, values, selected, placeholder, options = {}) {
        if (!select) return;
        const empty = Stowling.element("option", "", placeholder);
        empty.value = "";
        select.replaceChildren(empty);
        for (const value of values) {
            const option = Stowling.element("option", "", value.name || value.id);
            option.value = value.id;
            if (options.showStorageMode && value.storageMode) {
                option.dataset.description = storageModeLabel(value.storageMode);
            }
            select.append(option);
        }
        if (selected && !values.some((value) => value.id === selected)) {
            const missing = Stowling.element("option", "", "原位置已删除，请重新选择");
            missing.value = selected;
            missing.disabled = true;
            select.append(missing);
        }
        select.value = selected;
    }

    /** @returns {void} */
    function renderOverflowLocations() {
        if (!elements.classifyOverflowLocations) return;
        const selectedRefs = Array.isArray(state.draft.remainderPolicy?.overflowDestinationRefs)
            ? state.draft.remainderPolicy.overflowDestinationRefs : [];
        const selected = new Set(selectedRefs);
        const locations = Auto.cacheLocations(state.resources);
        elements.classifyOverflowLocations.replaceChildren();
        for (const loc of locations) {
            const option = new Option(loc.name, loc.id);
            if (loc.storageMode) {
                option.dataset.description = storageModeLabel(loc.storageMode);
            }
            option.selected = selected.has(loc.id);
            elements.classifyOverflowLocations.append(option);
            selected.delete(loc.id);
        }
        for (const ref of selected) {
            if (!ref) continue;
            const missing = new Option("已删除的位置", ref);
            missing.selected = true;
            missing.dataset.description = "请取消选择，再选择已有位置";
            elements.classifyOverflowLocations.append(missing);
        }
        renderOverflowOrder();
        Picker.group(elements.classifyOverflowLocations, undefined, "regions", false);
    }

    /** @returns {void} */
    function renderOverflowOrder() {
        if (!elements.classifyOverflowLocations || !elements.classifyOverflowOrder) return;
        const refs = Array.isArray(state.draft.remainderPolicy?.overflowDestinationRefs)
            ? state.draft.remainderPolicy.overflowDestinationRefs.filter(Boolean) : [];
        const names = [];
        for (const option of elements.classifyOverflowLocations.options) {
            const index = refs.indexOf(option.value);
            option.dataset.selectionOrder = String(index < 0 ? refs.length : index);
        }
        for (const ref of refs) {
            const option = Array.from(elements.classifyOverflowLocations.options)
                .find(item => item.value === ref);
            names.push(option?.dataset?.cleanLabel
                || String(option?.textContent || "已删除的位置").replace(/^(点位|区域|储存区)\s*·\s*/, "").trim());
        }
        elements.classifyOverflowOrder.textContent = names.length > 1
            ? "执行顺序：" + names.join(" → ") : "";
        elements.classifyOverflowOrder.hidden = names.length < 2;
    }

    /** @param {boolean} classification @param {boolean} [pickup] @returns {void} */
    function syncSectionLayout(classification, pickup = false) {
        if (!elements.classifyFlowSection && !elements.pickupFlowSection) return;
        const sourceRow = elements.cache?.closest?.(".move-field") || null;
        const targetsRow = elements.targets?.closest?.(".move-field") || null;
        const preprocessRow = elements.sourceBoxPreprocessingRow || null;
        const followUpField = elements.followUpField || null;
        const yieldRow = elements.yieldMode?.closest?.(".move-field") || null;
        const pointRow = elements.point?.closest?.(".move-field") || null;
        const radiusRow = elements.radius?.closest?.(".move-field") || null;
        const intervalRow = elements.detectionInterval?.closest?.(".move-field") || null;
        if (classification) {
            if (pointRow && typeof layoutOrigins.detectPointParent?.append === "function"
                && pointRow.parentElement !== layoutOrigins.detectPointParent) {
                layoutOrigins.detectPointParent.append(pointRow);
            }
            if (radiusRow && typeof layoutOrigins.pickupParamsParent?.append === "function"
                && radiusRow.parentElement !== layoutOrigins.pickupParamsParent) {
                layoutOrigins.pickupParamsParent.append(radiusRow);
            }
            if (intervalRow && typeof layoutOrigins.pickupParamsParent?.append === "function"
                && intervalRow.parentElement !== layoutOrigins.pickupParamsParent) {
                layoutOrigins.pickupParamsParent.append(intervalRow);
            }
            if (cleanupContent && typeof layoutOrigins.cleanupContentParent?.append === "function"
                && cleanupContent.parentElement !== layoutOrigins.cleanupContentParent) {
                layoutOrigins.cleanupContentParent.append(cleanupContent);
            }
            if (sourceRow && typeof elements.classifySourceSlot?.append === "function"
                && sourceRow.parentElement !== elements.classifySourceSlot) {
                elements.classifySourceSlot.append(sourceRow);
            }
            if (targetsRow && typeof elements.classifyTargetsSlot?.append === "function"
                && targetsRow.parentElement !== elements.classifyTargetsSlot) {
                elements.classifyTargetsSlot.append(targetsRow);
            }
            if (preprocessRow && typeof elements.classifyPreprocessSlot?.append === "function"
                && preprocessRow.parentElement !== elements.classifyPreprocessSlot) {
                elements.classifyPreprocessSlot.append(preprocessRow);
            }
            if (followUpField && typeof elements.classifyFollowUpSlot?.append === "function"
                && followUpField.parentElement !== elements.classifyFollowUpSlot) {
                elements.classifyFollowUpSlot.append(followUpField);
            }
            if (yieldRow && typeof elements.classifyYieldSlot?.append === "function"
                && yieldRow.parentElement !== elements.classifyYieldSlot) {
                elements.classifyYieldSlot.append(yieldRow);
            }
        } else if (pickup && elements.pickupFlowSection) {
            if (targetsRow && typeof layoutOrigins.targetsParent?.prepend === "function"
                && targetsRow.parentElement !== layoutOrigins.targetsParent) {
                layoutOrigins.targetsParent.prepend(targetsRow);
            }
            if (preprocessRow && typeof layoutOrigins.preprocessParent?.prepend === "function"
                && preprocessRow.parentElement !== layoutOrigins.preprocessParent) {
                layoutOrigins.preprocessParent.prepend(preprocessRow);
            }
            if (yieldRow && typeof layoutOrigins.yieldParent?.prepend === "function"
                && yieldRow.parentElement !== layoutOrigins.yieldParent) {
                layoutOrigins.yieldParent.prepend(yieldRow);
            }
            if (pointRow && typeof elements.pickupDetectSlot?.append === "function"
                && pointRow.parentElement !== elements.pickupDetectSlot) {
                elements.pickupDetectSlot.append(pointRow);
            }
            if (radiusRow && typeof elements.pickupDetectSlot?.append === "function"
                && radiusRow.parentElement !== elements.pickupDetectSlot) {
                elements.pickupDetectSlot.append(radiusRow);
            }
            if (intervalRow && typeof elements.pickupDetectSlot?.append === "function"
                && intervalRow.parentElement !== elements.pickupDetectSlot) {
                elements.pickupDetectSlot.append(intervalRow);
            }
            if (sourceRow && typeof elements.pickupCacheSlot?.append === "function"
                && sourceRow.parentElement !== elements.pickupCacheSlot) {
                elements.pickupCacheSlot.append(sourceRow);
            }
            if (followUpField && typeof elements.pickupFollowUpSlot?.append === "function"
                && followUpField.parentElement !== elements.pickupFollowUpSlot) {
                elements.pickupFollowUpSlot.append(followUpField);
            }
            if (cleanupContent && typeof elements.pickupCleanupSlot?.append === "function"
                && cleanupContent.parentElement !== elements.pickupCleanupSlot) {
                elements.pickupCleanupSlot.append(cleanupContent);
            }
            if (cleanupContent) {
                cleanupContent.hidden = false;
                cleanupContent.inert = false;
            }
        } else {
            if (pointRow && typeof layoutOrigins.detectPointParent?.append === "function"
                && pointRow.parentElement !== layoutOrigins.detectPointParent) {
                layoutOrigins.detectPointParent.append(pointRow);
            }
            if (radiusRow && typeof layoutOrigins.pickupParamsParent?.append === "function"
                && radiusRow.parentElement !== layoutOrigins.pickupParamsParent) {
                layoutOrigins.pickupParamsParent.append(radiusRow);
            }
            if (intervalRow && typeof layoutOrigins.pickupParamsParent?.append === "function"
                && intervalRow.parentElement !== layoutOrigins.pickupParamsParent) {
                layoutOrigins.pickupParamsParent.append(intervalRow);
            }
            if (cleanupContent && typeof layoutOrigins.cleanupContentParent?.append === "function"
                && cleanupContent.parentElement !== layoutOrigins.cleanupContentParent) {
                layoutOrigins.cleanupContentParent.append(cleanupContent);
            }
            if (sourceRow && typeof elements.cacheOriginSlot?.append === "function"
                && sourceRow.parentElement !== elements.cacheOriginSlot) {
                elements.cacheOriginSlot.append(sourceRow);
            }
            if (targetsRow && typeof layoutOrigins.targetsParent?.prepend === "function"
                && targetsRow.parentElement !== layoutOrigins.targetsParent) {
                layoutOrigins.targetsParent.prepend(targetsRow);
            }
            if (preprocessRow && typeof layoutOrigins.preprocessParent?.prepend === "function"
                && preprocessRow.parentElement !== layoutOrigins.preprocessParent) {
                layoutOrigins.preprocessParent.prepend(preprocessRow);
            }
            if (followUpField && typeof elements.cleanupHost?.before === "function"
                && followUpField.nextElementSibling !== elements.cleanupHost) {
                elements.cleanupHost.before(followUpField);
            }
            if (yieldRow && typeof layoutOrigins.yieldParent?.prepend === "function"
                && yieldRow.parentElement !== layoutOrigins.yieldParent) {
                layoutOrigins.yieldParent.prepend(yieldRow);
            }
        }
    }

    /** @returns {void} */
    function renderClassificationTargets() {
        const selected = new Set(state.draft.classificationAreas.map(area => area.categoryZoneId));
        elements.targets.replaceChildren();
        if (state.draft.kind === "CLASSIFICATION") {
            for (const {value, label} of Picker.folderOptions(state.resources, ["category-zone"])) {
                const option = new Option(label, value);
                option.selected = selected.delete(value);
                elements.targets.append(option);
            }
        }
        for (const zone of state.resources.categoryZones) {
            const option = new Option(zone.name || "未命名分类区", zone.id);
            const unstackable = zone.bindings?.length
                && zone.bindings.every(binding => binding.ruleId === "UNSTACKABLE_ITEMS");
            if (unstackable) {
                option.dataset.description = "不可堆叠分类 · "
                    + (zone.categoryOptions?.unstackableOverflowRef
                        ? "已配置不可分类" : "未配置不可分类");
            }
            option.selected = selected.has(zone.id);
            elements.targets.append(option);
            selected.delete(zone.id);
        }
        for (const id of selected) {
            if (!id) continue;
            const missing = new Option(id.startsWith("folder:") ? "文件夹已空或已删除" : "已删除的分类区", id);
            missing.selected = true;
            missing.dataset.description = "请取消选择，再选择已有的分类区";
            elements.targets.append(missing);
        }
        renderClassificationOrder();
        Picker.group(elements.targets, "category-zone", "category-zones", false);
    }

    /** @returns {void} */
    function renderClassificationOrder() {
        const ids = state.draft.classificationAreas.map(area => area.categoryZoneId).filter(Boolean);
        elements.targets.dataset.selectionNoun = ids.some(id => id.startsWith("folder:")) ? "选项" : "分类区";
        const names = [];
        for (const option of elements.targets.options) {
            const index = ids.indexOf(option.value);
            option.dataset.selectionOrder = String(index < 0 ? ids.length : index);
        }
        for (const id of ids) {
            const option = Array.from(elements.targets.options).find(item => item.value === id);
            names.push(option?.textContent || "已删除的分类区");
        }
        elements.targetOrder.textContent = names.length > 1
            ? "执行顺序：" + names.join(" → ") : "";
        elements.targetOrder.hidden = names.length < 2;
    }

    /** @returns {void} */
    function syncForm() {
        const draft = state.draft;
        elements.radius.value = draft.pickupRadius;
        elements.detectionInterval.value = draft.detectionIntervalSeconds;
        elements.followUpDelay.value = draft.followUpDelaySeconds ?? "30";
        elements.followUpEnabled.checked = draft.followUpEnabled === true;
        elements.yieldMode.value = draft.facilities?.yieldMode || "STAGE";
        cleanup.syncSummary?.();
        if (elements.sourceBoxPreprocessing) {
            elements.sourceBoxPreprocessing.checked = draft.sourceBoxPreprocessingEnabled === true;
        }
        const detectionPlaces = Auto.detectionLocations(state.resources);
        const currentDetection = draft.coordinateId
            ? (draft.coordinateId.startsWith("coordinate:") || draft.coordinateId.startsWith("region:")
                ? draft.coordinateId : "coordinate:" + draft.coordinateId)
            : "";
        populateSelect(elements.point, detectionPlaces, currentDetection,
            "请选择坐标点或区域");
        Picker.group(elements.point, undefined, "coordinate-points", false);
        const cachePlaces = Auto.cacheLocations(state.resources);
        populateSelect(elements.cache, cachePlaces,
            draft.cacheLocationRef,
            draft.kind === "CLASSIFICATION" ? "请选择物品来源" : "请选择缓存位置",
            {showStorageMode: draft.kind !== "CLASSIFICATION"});
        Picker.group(elements.cache, undefined, "coordinate-points", draft.kind !== "CLASSIFICATION");
        if (elements.pickupPackingEmptyBox) {
            const packPolicy = draft.cachePolicy || {};
            populateSelect(elements.pickupPackingEmptyBox, cachePlaces,
                packPolicy.emptyBoxSourceRef || "", "请选择空盒位置");
            Picker.group(elements.pickupPackingEmptyBox, undefined, "coordinate-points", false);
        }
        if (elements.pickupCachePackingEnabled) {
            elements.pickupCachePackingEnabled.checked = draft.cachePolicy?.enabled === true;
        }
        if (elements.pickupPackingThreshold) {
            elements.pickupPackingThreshold.value = String(draft.cachePolicy?.thresholdPercent ?? 80);
        }
        if (elements.pickupPackingMode) {
            elements.pickupPackingMode.value = draft.cachePolicy?.packingMode || "SAME_ITEM";
        }
        populateSelect(elements.warehouse, Auto.robotWarehouseLocations(state.resources),
            draft.overflowDestinationRef, "请选择机器人仓库区域");
        Picker.group(elements.warehouse, undefined, "regions", false);
        if (elements.warehouseBoxMode) {
            elements.warehouseBoxMode.value = draft.robotWarehouseMixedBoxes ? "mixed" : "pure";
        }
        const classification = draft.kind === "CLASSIFICATION";
        const choices = classification
            ? state.regularTasks.filter(task => globalThis.StowlingOrganizeZonesModel?.isTask(task))
            : [...state.regularTasks, ...state.items];
        const available = choices
            .filter(task => task.id !== draft.id)
            .map(task => ({id: "task:" + task.id, name: task.name}));
        populateSelect(elements.followUp, available, draft.followUpTaskRef || "",
            classification ? "请选择整理分类区任务" : "不创建任务");
        elements.followUpNote.textContent = classification
            ? (available.length ? "分类成功后开始倒计时，所选整理任务将独立排队运行一次。"
                : "请先保存一项「整理分类区」任务，再回到这里选择。")
            : "拾取存入全部完成后开始倒计时，期间可跑其他任务。";
        syncRadiusHint();
        elements.collectEnabled.checked = draft.collectionEnabled;
        elements.classifyEnabled.checked = draft.classificationEnabled;
        elements.warehouseEnabled.checked = draft.overflowEnabled;
        cleanup.resources(state.resources.coordinates, state.resources.regions);
        cleanup.set({...draft.facilities, destinationRef: draft.cleanupDestinationRef,
            resumeMode: "RESTART"});
        boxSettings?.resources(state.resources.coordinates, state.resources.regions);
        boxSettings?.set(draft.facilities.emptyBoxWarehouse);
        remainderSettings?.resources(cachePlaces);
        remainderSettings?.set(draft.remainderPolicy);
        elements.overflowPacking.checked = draft.remainderPolicy.overflowPackingEnabled === true;
        if (elements.classifyEmptyWarehouse) {
            const boxLocations = [
                ...(state.resources.coordinates || []).map(item => ({
                    id: "coordinate:" + item.id, name: "点位 · " + item.name
                })),
                ...(state.resources.regions || []).map(item => ({
                    id: "region:" + item.id, name: "区域 · " + item.name
                }))
            ];
            const emptyBox = draft.facilities?.emptyBoxWarehouse || {};
            populateSelect(elements.classifyEmptyWarehouse, boxLocations,
                emptyBox.enabled ? (emptyBox.warehouseRef || "") : "", "不启用（跳过）");
            Picker.group(elements.classifyEmptyWarehouse, undefined, "regions", false);
        }
        const emptyBox = draft.facilities?.emptyBoxWarehouse || {};
        if (elements.classifyEmptyRetainToggle) {
            elements.classifyEmptyRetainToggle.checked = emptyBox.retainInCache !== false;
        }
        if (elements.classifyEmptyLimit) {
            elements.classifyEmptyLimit.value = String(emptyBox.cacheLimit ?? 9);
        }
        renderOverflowLocations();
        if (elements.classifyUnclassifiableLocation) {
            populateSelect(elements.classifyUnclassifiableLocation, cachePlaces,
                draft.remainderPolicy?.unclassifiableDestinationRef || "", "不启用（跳过）",
                {showStorageMode: true});
            Picker.group(elements.classifyUnclassifiableLocation, undefined, "regions", false);
        }
        if (elements.classifyCleanupMode) {
            elements.classifyCleanupMode.value = draft.cleanupReturnToSource !== false ? "SOURCE" : "CUSTOM";
        }
        if (elements.classifyCleanupDestination) {
            populateSelect(elements.classifyCleanupDestination, cachePlaces,
                draft.cleanupDestinationRef || "", "请选择存放位置");
            Picker.group(elements.classifyCleanupDestination, undefined, "regions", false);
        }
        renderClassificationTargets();
    }

    /** @returns {void} */
    function syncRadiusHint() {
        const raw = String(elements.point.value || "");
        const isRegion = raw.startsWith("region:");
        const radiusRow = elements.radius?.closest?.(".move-field");
        if (radiusRow) {
            radiusRow.hidden = isRegion;
        }
        if (elements.radius) {
            elements.radius.disabled = isRegion;
        }
        if (isRegion) {
            elements.radius.placeholder = "整个区域范围拾取";
            return;
        }
        const coordId = raw.startsWith("coordinate:") ? raw.slice("coordinate:".length) : raw;
        const point = state.resources.coordinates.find(item => item.id === coordId);
        const fallback = point?.radius && point.radius > 0 ? point.radius : 4;
        elements.radius.placeholder = "跟随点位（" + fallback + " 格）";
    }

    /** @returns {void} */
    function readForm() {
        const kind = state.draft.kind;
        if (!kind && !elements.collectEnabled.checked) {
            elements.classifyEnabled.checked = false;
        }
        if (kind === "CLASSIFICATION") {
            const emptyWarehouseRef = elements.classifyEmptyWarehouse?.value || "";
            const retainChecked = elements.classifyEmptyRetainToggle
                ? elements.classifyEmptyRetainToggle.checked : true;
            const limitRaw = elements.classifyEmptyLimit
                ? elements.classifyEmptyLimit.value : "9";
            const returnToSource = elements.classifyCleanupMode
                ? elements.classifyCleanupMode.value !== "CUSTOM" : true;
            const previousOverflow = state.draft.remainderPolicy?.overflowDestinationRefs || [];
            const selectedOverflow = elements.classifyOverflowLocations
                ? Array.from(elements.classifyOverflowLocations.selectedOptions, option => option.value)
                : previousOverflow;
            state.draft = {
                ...state.draft,
                cacheLocationRef: elements.cache.value,
                cachePolicy: {enabled: false, mode: "PACK_FIRST", thresholdPercent: 80},
                classificationAreas: Auto.classificationAreasFromSelection(
                    state.draft.classificationAreas,
                    Array.from(elements.targets.selectedOptions, option => option.value)),
                collectionPriority: "NORMAL",
                collectionEnabled: false,
                classificationEnabled: true,
                sourceBoxPreprocessingEnabled: elements.sourceBoxPreprocessing?.checked === true,
                followUpTaskRef: elements.followUp.value,
                followUpEnabled: elements.followUpEnabled.checked,
                followUpDelaySeconds: elements.followUpDelay.value,
                overflowEnabled: false,
                overflowDestinationRef: "",
                remainderPolicy: {
                    overflowDestinationRefs: Auto.overflowLocationsFromSelection(previousOverflow, selectedOverflow),
                    unclassifiableDestinationRef: elements.classifyUnclassifiableLocation?.value || null
                },
                facilities: {
                    yieldMode: elements.yieldMode.value,
                    resumeMode: "RESTART",
                    emptyBoxWarehouse: {
                        enabled: Boolean(emptyWarehouseRef),
                        warehouseRef: emptyWarehouseRef || null,
                        retainInCache: retainChecked,
                        cacheLimit: Number(limitRaw)
                    }
                },
                cleanupReturnToSource: returnToSource,
                cleanupDestinationRef: returnToSource
                    ? "" : (elements.classifyCleanupDestination?.value || "")
            };
            return;
        }
        const rawPoint = elements.point.value;
        const normalizedDetection = rawPoint.startsWith("coordinate:")
            ? rawPoint.slice("coordinate:".length) : rawPoint;
        const packingEnabled = kind === "PICKUP" && elements.pickupCachePackingEnabled?.checked === true;
        const thresholdRaw = String(elements.pickupPackingThreshold?.value ?? "80").trim();
        const thresholdNum = /^\d+$/.test(thresholdRaw) ? Number(thresholdRaw) : Number.NaN;
        state.draft = {
            ...state.draft,
            coordinateId: normalizedDetection,
            pickupRadius: rawPoint.startsWith("region:") ? "" : elements.radius.value,
            detectionIntervalSeconds: elements.detectionInterval.value,
            cacheLocationRef: elements.cache.value,
            cachePolicy: kind === "PICKUP" ? {
                enabled: packingEnabled,
                mode: "PACK_FIRST",
                thresholdPercent: thresholdNum,
                emptyBoxSourceRef: elements.pickupPackingEmptyBox?.value || "",
                packingMode: elements.pickupPackingMode?.value || "SAME_ITEM"
            } : {
                enabled: false,
                mode: "PACK_FIRST",
                thresholdPercent: 80
            },
            classificationAreas: Auto.classificationAreasFromSelection(
                state.draft.classificationAreas,
                Array.from(elements.targets.selectedOptions, option => option.value)),
            collectionPriority: "NORMAL",
            collectionEnabled: kind ? kind === "PICKUP" : elements.collectEnabled.checked,
            classificationEnabled: kind ? kind === "CLASSIFICATION"
                : elements.classifyEnabled.checked,
            ...(kind === "PICKUP" ? {followUpTaskRef: elements.followUp.value,
                followUpEnabled: elements.followUpEnabled.checked,
                followUpDelaySeconds: elements.followUpDelay.value} : {}),
            overflowEnabled: kind !== "PICKUP" && elements.warehouseEnabled.checked,
            overflowDestinationRef: elements.warehouse.value,
            robotWarehouseMixedBoxes: elements.warehouseBoxMode
                ? elements.warehouseBoxMode.value !== "pure"
                : elements.warehouseMixed?.checked !== false,
            remainderPolicy: {
                ...(remainderSettings?.read() || state.draft.remainderPolicy),
                overflowPackingEnabled: elements.overflowPacking.checked
            },
            facilities: {...cleanup.read(), yieldMode: "NEVER"},
            cleanupDestinationRef: cleanup.read().destinationRef || ""
        };
    }

    /** @returns {void} */
    function renderList() {
        const keep = new Set(state.items.map((item) => item.id));
        for (const [id, row] of [...rows.entries()]) {
            if (!keep.has(id)) {
                if (formHost === row.body) {
                    elements.draftBody.append(elements.form);
                    formHost = elements.draftBody;
                }
                rows.delete(id);
            }
        }
        const ordered = [];
        let targetHost = elements.draftBody;
        for (const item of state.items) {
            const draft = Auto.draftFromTask(item);
            const pickup = item.kind === "PICKUP";
            const classification = item.kind === "CLASSIFICATION";
            const standard = pickup || classification;
            const cache = Auto.cacheLocations(state.resources)
                .find(loc => loc.id === draft.cacheLocationRef);
            const zoneNames = [...new Set(
                draft.classificationAreas.map(({categoryZoneId: id}) => id.startsWith("folder:")
                    ? "文件夹 · " + (state.resources.catalog.folders.find(folder => "folder:" + folder.id === id)?.name || "已删除")
                    : state.resources.categoryZones.find(zone => zone.id === id)?.name || "分类区已删除")
            )];
            const source = cache?.name || (item.kind === "CLASSIFICATION"
                ? "物品来源已删除" : "缓存位置已删除");
            let description = source;
            if (item.kind === "PICKUP") {
                description = "缓存 · " + source;
            } else if (zoneNames.length > 0) {
                description = source + " → " + zoneNames.join("、");
            }
            const priorityText = classification && item.cleanupPolicy?.yieldMode !== "NEVER" ? "阶段让位" : "不可中断";
            let row = rows.get(item.id);
            if (!row || row.standard !== standard || row.classification !== classification) {
                if (row && formHost === row.body) {
                    elements.draftBody.append(elements.form);
                    formHost = elements.draftBody;
                }
                const card = Stowling.element("article", standard
                    ? "pickup-task-module" : "move-saved-task auto-saved-task");
                card.dataset.taskId = item.id;
                const button = Stowling.element("button", "move-task-summary");
                button.type = "button";
                const body = Stowling.element("div", "move-task-body");
                body.id = `auto-task-body-${item.id}`;
                button.setAttribute("aria-controls", body.id);
                const icon = Stowling.element("span", "move-task-kind", "⇄");
                icon.setAttribute("aria-hidden", "true");
                const overview = Stowling.element("span", "move-task-overview");
                const overviewTitle = Stowling.element("strong", "", item.name);
                const overviewDesc = Stowling.element("span", "", description);
                overview.append(overviewTitle, overviewDesc);
                const priorityBadge = Stowling.element("span", "move-task-priority", priorityText);
                const status = Stowling.element("span", "move-task-state",
                    item.enabled ? "监听中" : "已保存");
                const chevron = Stowling.element("span", "move-task-chevron", "⌄");
                chevron.setAttribute("aria-hidden", "true");
                button.append(icon, overview, priorityBadge, status, chevron);
                button.addEventListener("click", () => {
                    selectTask(state.items.find((task) => task.id === item.id));
                });
                const header = Stowling.element("div", "task-card-header");
                row = {card, button, body, status, standard, classification,
                    overviewTitle, overviewDesc, priorityBadge, titleText: null};
                if (standard) {
                    card.dataset.taskKind = classification ? "CLASSIFICATION" : "PICKUP";
                    header.className = "pickup-task-header";
                    const title = Stowling.element("h3", "pickup-task-title");
                    const titleText = Stowling.element("span", "", item.name);
                    const titleIcon = pickupIcon(classification);
                    title.append(titleIcon, titleText);
                    row.titleText = titleText;
                    button.className = "pickup-task-expand";
                    button.replaceChildren(disclosureIcon());
                    status.className = "visually-hidden";
                    status.id = `auto-task-status-${item.id}`;
                    status.setAttribute("role", "status");
                    status.setAttribute("aria-live", "polite");
                    body.className = "pickup-task-body";
                    header.append(title, button);
                } else {
                    header.append(button);
                }
                row.listening = window.StowlingSettings.switchControl(
                    document.createElement("input"), "开始任务：" + item.name
                );
                if (standard) row.listening.setAttribute("aria-describedby", status.id);
                row.listening.addEventListener("change", () => {
                    void setListening(item.id, row.listening.checked);
                });
                let result = null;
                if (standard) {
                    result = Stowling.element("p", "move-task-result");
                    result.setAttribute("role", "status");
                    result.setAttribute("aria-live", "polite");
                    result.hidden = true;
                }
                row.result = result;
                header.append(row.listening);
                card.append(header);
                if (result) card.append(result);
                card.append(body);
                if (standard) card.append(status);
                void window.StowlingSettings.reveal(body,
                    state.draft.id === item.id && state.expanded);
                rows.set(item.id, row);
            } else if (standard) {
                row.titleText.textContent = item.name;
            } else {
                row.overviewTitle.textContent = item.name;
                row.overviewDesc.textContent = description;
                row.priorityBadge.textContent = priorityText;
            }
            if (state.draft.id === item.id) {
                targetHost = row.body;
            }
            ordered.push(row.card);
        }
        if (formHost !== targetHost) {
            targetHost.append(elements.form);
            formHost = targetHost;
        }
        const sameOrder = elements.list.children.length === ordered.length
            && ordered.every((card, index) => elements.list.children[index] === card);
        if (!sameOrder) {
            elements.list.replaceChildren(...ordered);
        }
        document.dispatchEvent(new CustomEvent("stowling:auto-task-count", {
            detail: {
                count: state.items.length,
                draftActive: state.active && !state.draft.id
            }
        }));
        updateControls();
    }

    /** @param {boolean} [classification] @returns {SVGElement} */
    function pickupIcon(classification = false) {
        const ns = "http://www.w3.org/2000/svg";
        const icon = document.createElementNS(ns, "svg");
        icon.setAttribute("viewBox", "0 0 32 32");
        icon.setAttribute("width", "32");
        icon.setAttribute("height", "32");
        icon.setAttribute("fill", "none");
        icon.setAttribute("stroke", "currentColor");
        icon.setAttribute("stroke-width", "1.65");
        icon.setAttribute("stroke-linecap", "round");
        icon.setAttribute("stroke-linejoin", "round");
        icon.setAttribute("aria-hidden", "true");
        const shapes = classification ? [
            ["var(--tile-top)", "m3 10 13-6 13 6-13 6Z"],
            ["var(--tile-left)", "M3 10l13 6v5L3 15Z"],
            ["var(--tile-right)", "m16 16 13-6v5l-13 6Z"],
            ["", "m3 20 13 6 13-6"]
        ] : [
            ["var(--tile-top)", "m3 10 13-6 13 6-13 6Z"],
            ["var(--tile-left)", "M3 10l13 6v12L3 22Z"],
            ["var(--tile-right)", "m16 16 13-6v12l-13 6Z"],
            ["", "m9 7 13 6v5l-3 1v-5"]
        ];
        for (const [fill, d] of shapes) {
            const path = document.createElementNS(ns, "path");
            if (fill) path.setAttribute("fill", fill);
            path.setAttribute("d", d);
            icon.append(path);
        }
        return icon;
    }

    /** @returns {SVGElement} */
    function disclosureIcon() {
        const ns = "http://www.w3.org/2000/svg";
        const icon = document.createElementNS(ns, "svg");
        icon.setAttribute("viewBox", "0 0 24 24");
        icon.setAttribute("width", "18");
        icon.setAttribute("height", "18");
        icon.setAttribute("fill", "none");
        icon.setAttribute("stroke", "currentColor");
        icon.setAttribute("stroke-width", "1.8");
        icon.setAttribute("stroke-linecap", "round");
        icon.setAttribute("stroke-linejoin", "round");
        icon.setAttribute("aria-hidden", "true");
        const path = document.createElementNS(ns, "path");
        path.setAttribute("d", "m6 9 6 6 6-6");
        icon.append(path);
        return icon;
    }

    /** @param {object} run @returns {number} */
    function runTimestamp(run) {
        const value = Date.parse(String(run?.updatedAt || run?.startedAt || ""));
        return Number.isNaN(value) ? 0 : value;
    }

    /** @param {object | null | undefined} item @returns {Set<string>} */
    function taskRunIds(item) {
        const ids = new Set();
        if (!item) return ids;
        if (item.id) ids.add(String(item.id));
        for (const ref of [item.collectionTaskRef, item.classificationTaskRef]) {
            const text = String(ref || "").trim();
            if (!text) continue;
            ids.add(text.startsWith("task:") ? text.slice(5) : text);
        }
        return ids;
    }

    /** @param {object} item @returns {object | null} */
    function latestRunFor(item) {
        const ids = taskRunIds(item);
        let best = null;
        let bestTime = -1;
        for (const run of state.recentRuns) {
            if (!run || !ids.has(String(run.taskId || "")) || run.state === "QUEUED") continue;
            const time = runTimestamp(run);
            if (!best || time >= bestTime) {
                best = run;
                bestTime = time;
            }
        }
        return best;
    }

    /** @param {object} run @param {boolean} classification @returns {string} */
    function taskResultLabel(run, classification) {
        const clean = String(run?.message || "")
            .replace(/^第 [\d.]+ 步（[^）]+）执行失败[:：]\s*/, "")
            .trim();
        switch (run?.state) {
            case "RUNNING":
                return clean || (classification ? "分类中" : "拾取中");
            case "WAITING":
                return clean || "等待中";
            case "INTERRUPTING":
                return "正在停止";
            case "INTERRUPTION_FAILED":
                return clean ? `停止失败：${clean}` : "停止失败";
            case "SUCCEEDED":
                return clean || (classification ? "分类完成" : "已拾取并存入");
            case "CANCELLED":
                return clean || "已取消";
            case "FAILED":
                return clean
                    ? `${classification ? "分类失败" : "拾取失败"}：${clean}`
                    : (classification ? "分类失败" : "拾取失败");
            case "SKIPPED":
                return clean || "已跳过";
            case "PREEMPTED":
                return clean || "已中断";
            default:
                return clean;
        }
    }

    /** @returns {void} */
    function closeOpenStageDrawer() {
        const closeBtn = elements.classifyFlowStage?.querySelector?.(
            ".coord-inline-drawer:not([hidden]) .coord-drawer-close");
        if (closeBtn && typeof closeBtn.click === "function") closeBtn.click();
    }

    /** @param {boolean} [dashed] @returns {HTMLElement} */
    function buildFlowArrowH(dashed = false) {
        const wrap = Stowling.element("span",
            dashed ? "classify-flow-arrow-h is-dashed" : "classify-flow-arrow-h");
        wrap.setAttribute("aria-hidden", "true");
        if (typeof document.createElementNS === "function") {
            const ns = "http://www.w3.org/2000/svg";
            const svg = document.createElementNS(ns, "svg");
            svg.setAttribute("width", "24");
            svg.setAttribute("height", "14");
            svg.setAttribute("viewBox", "0 0 24 14");
            svg.setAttribute("fill", "none");
            const line = document.createElementNS(ns, "line");
            line.setAttribute("x1", "2");
            line.setAttribute("y1", "7");
            line.setAttribute("x2", "17");
            line.setAttribute("y2", "7");
            line.setAttribute("stroke", "currentColor");
            line.setAttribute("stroke-width", "1.5");
            line.setAttribute("stroke-linecap", "round");
            if (dashed) line.setAttribute("stroke-dasharray", "3 3");
            const path = document.createElementNS(ns, "path");
            path.setAttribute("d", "M14.5 3.5L19 7L14.5 10.5");
            path.setAttribute("stroke", "currentColor");
            path.setAttribute("stroke-width", "1.5");
            path.setAttribute("stroke-linecap", "round");
            path.setAttribute("stroke-linejoin", "round");
            svg.append(line, path);
            wrap.append(svg);
        }
        return wrap;
    }

    /** @returns {HTMLElement} */
    function buildFlowTurn() {
        const turn = Stowling.element("div", "classify-flow-turn");
        turn.setAttribute("aria-hidden", "true");
        turn.append(
            Stowling.element("span", "classify-turn-upper"),
            Stowling.element("span", "classify-turn-lower")
        );
        if (typeof document.createElementNS === "function") {
            const ns = "http://www.w3.org/2000/svg";
            const svg = document.createElementNS(ns, "svg");
            svg.setAttribute("class", "classify-turn-arrow-down");
            svg.setAttribute("viewBox", "0 0 12 8");
            svg.setAttribute("fill", "none");
            const path = document.createElementNS(ns, "path");
            path.setAttribute("d", "M2 1.5L6 6L10 1.5");
            path.setAttribute("stroke", "currentColor");
            path.setAttribute("stroke-width", "1.5");
            path.setAttribute("stroke-linecap", "round");
            path.setAttribute("stroke-linejoin", "round");
            svg.append(path);
            turn.append(svg);
        }
        return turn;
    }

    /**
     * @param {(text: string) => string} stripPrefix
     * @param {(select: HTMLSelectElement | null) => string} selectedLabel
     * @returns {Array<object>}
     */
    function computeClassifyFlowSteps(stripPrefix, selectedLabel) {
        const srcName = selectedLabel(elements.cache);
        const targetOpts = Array.from(elements.targets?.selectedOptions || []);
        const targetSummary = targetOpts.length === 0 ? ""
            : targetOpts.length === 1
                ? stripPrefix(targetOpts[0].dataset?.cleanLabel || targetOpts[0].textContent || "")
                : `${stripPrefix(targetOpts[0].dataset?.cleanLabel || targetOpts[0].textContent || "")} 等 ${targetOpts.length} 项`;
        const preprocessOn = Boolean(elements.sourceBoxPreprocessing?.checked);
        const whName = selectedLabel(elements.classifyEmptyWarehouse);
        const retainOn = elements.classifyEmptyRetainToggle?.checked !== false;
        const retainCount = String(elements.classifyEmptyLimit?.value ?? "9").trim() || "0";
        const overflowOpts = Array.from(elements.classifyOverflowLocations?.selectedOptions || []);
        const overflowSummary = overflowOpts.length === 0 ? ""
            : overflowOpts.length === 1
                ? stripPrefix(overflowOpts[0].dataset?.cleanLabel || overflowOpts[0].textContent || "")
                : `${overflowOpts.length} 处溢出`;
        const unclassName = selectedLabel(elements.classifyUnclassifiableLocation);
        const followUpOn = Boolean(elements.followUpEnabled?.checked);
        const followUpTask = Boolean(elements.followUp?.value);
        const followUpDelay = String(elements.followUpDelay?.value ?? "30").trim() || "0";
        const yieldNever = elements.yieldMode?.value === "NEVER";
        const cleanupCustom = elements.classifyCleanupMode?.value === "CUSTOM";
        const cleanupDestName = selectedLabel(elements.classifyCleanupDestination);
        const intCustom = yieldNever || cleanupCustom;

        return CLASSIFY_FLOW_STEPS.map(step => {
            if (step.key === "source") {
                return {...step, state: srcName ? "active" : "missing",
                    tag: srcName ? "必选" : "待填", tagClass: srcName ? "is-req" : "is-miss",
                    val: srcName || "请选择来源"};
            }
            if (step.key === "preprocess") {
                return {...step, state: preprocessOn ? "active" : "skip",
                    tag: preprocessOn ? "生效" : "跳过", tagClass: preprocessOn ? "is-req" : "is-skip",
                    val: preprocessOn ? "满盒直发 · 散料打包" : "默认跳过"};
            }
            if (step.key === "emptyWarehouse") {
                return {...step, state: whName ? "active" : "skip",
                    tag: whName ? "生效" : "跳过", tagClass: whName ? "is-req" : "is-skip",
                    val: whName
                        ? (retainOn ? `${whName} · 留 ${retainCount}` : `${whName} · 不留存`)
                        : "默认跳过"};
            }
            if (step.key === "targets") {
                return {...step, state: targetSummary ? "active" : "missing",
                    tag: targetSummary ? "必选" : "待填", tagClass: targetSummary ? "is-req" : "is-miss",
                    val: targetSummary || "请选择分类区"};
            }
            if (step.key === "overflow") {
                return {...step, state: overflowSummary ? "active" : "skip",
                    tag: overflowSummary ? "生效" : "跳过", tagClass: overflowSummary ? "is-req" : "is-skip",
                    val: overflowSummary || "默认跳过"};
            }
            if (step.key === "unclassifiable") {
                return {...step, state: unclassName ? "active" : "skip",
                    tag: unclassName ? "生效" : "跳过", tagClass: unclassName ? "is-req" : "is-skip",
                    val: unclassName || "默认跳过"};
            }
            if (step.key === "followUp") {
                return {...step, state: followUpOn ? "active" : "skip",
                    tag: followUpOn ? "生效" : "跳过", tagClass: followUpOn ? "is-req" : "is-skip",
                    val: followUpOn
                        ? (followUpTask ? `${followUpDelay} 秒后整理` : "待选整理任务")
                        : "默认跳过"};
            }
            return {...step, state: intCustom ? "active" : "default",
                tag: intCustom ? "生效" : "默认", tagClass: intCustom ? "is-req" : "is-skip",
                val: `${yieldNever ? "不可中断" : "阶段中断"} · ${cleanupCustom
                    ? (cleanupDestName || "指定位置") : "退回来源"}`};
        });
    }

    /**
     * @param {object} step
     * @param {boolean} showArrow
     * @param {boolean} dashedArrow
     * @returns {HTMLElement}
     */
    function buildFlowCell(step, showArrow, dashedArrow) {
        const cell = Stowling.element("div", "classify-flow-cell");
        const button = Stowling.element("button", "classify-flow-node");
        button.type = "button";
        button.setAttribute("role", "tab");
        button.dataset.flowStep = step.key;
        const top = Stowling.element("span", "classify-node-top");
        const idxWrap = Stowling.element("span", "classify-node-idx");
        const dot = Stowling.element("span", "classify-node-dot");
        dot.setAttribute("aria-hidden", "true");
        const idxText = Stowling.element("span", "", step.idx);
        idxWrap.append(dot, idxText);
        const tag = Stowling.element("span", "classify-node-tag");
        top.append(idxWrap, tag);
        const name = Stowling.element("span", "classify-node-name", step.name);
        const val = Stowling.element("span", "classify-node-val", step.val);
        button.append(top, name, val);
        button.addEventListener("click", () => {
            if (state.flowStep === step.key) return;
            closeOpenStageDrawer();
            state.flowStep = step.key;
            updateControls();
        });
        cell.append(button);
        if (showArrow) cell.append(buildFlowArrowH(dashedArrow));
        flowNodeRefs.set(step.key, {button, tag, val});
        return cell;
    }

    /**
     * @param {(text: string) => string} stripPrefix
     * @param {(select: HTMLSelectElement | null) => string} selectedLabel
     * @returns {void}
     */
    function renderClassifyFlow(stripPrefix, selectedLabel) {
        if (!elements.classifyFlowCanvas) return;
        const steps = computeClassifyFlowSteps(stripPrefix, selectedLabel);
        const skippedCount = steps.filter(s => s.state === "skip").length;
        if (elements.classifyFlowHideSkipped) {
            elements.classifyFlowHideSkipped.classList.toggle("is-active", state.flowHideSkipped);
            elements.classifyFlowHideSkipped.setAttribute("aria-pressed", String(state.flowHideSkipped));
            elements.classifyFlowHideSkipped.textContent = state.flowHideSkipped
                ? `显示全部步骤（已隐藏 ${skippedCount} 项）`
                : `隐藏跳过步骤（${skippedCount}）`;
        }
        const visibleSteps = state.flowHideSkipped
            ? steps.filter(s => s.state !== "skip") : steps;
        if (!visibleSteps.some(s => s.key === state.flowStep)) {
            state.flowStep = visibleSteps[0]?.key || "source";
        }
        const nextLayoutKey = `${state.flowHideSkipped ? "compact" : "full"}:${visibleSteps.map(s => s.key).join(",")}`;
        if (flowLayoutKey !== nextLayoutKey) {
            flowLayoutKey = nextLayoutKey;
            flowNodeRefs.clear();
            if (state.flowHideSkipped) {
                const grid = Stowling.element("div", "classify-flow-grid is-compact");
                visibleSteps.forEach((step, idx) => {
                    const next = visibleSteps[idx + 1];
                    grid.append(buildFlowCell(step, Boolean(next), next?.key === "interrupt"));
                });
                elements.classifyFlowCanvas.replaceChildren(grid);
            } else {
                const row1 = Stowling.element("div", "classify-flow-grid");
                const list1 = visibleSteps.filter(s => s.row === 1);
                list1.forEach((step, idx) => row1.append(buildFlowCell(step, idx < list1.length - 1, false)));
                const row2 = Stowling.element("div", "classify-flow-grid");
                const list2 = visibleSteps.filter(s => s.row === 2);
                list2.forEach((step, idx) => {
                    const next = list2[idx + 1];
                    row2.append(buildFlowCell(step, Boolean(next), next?.key === "interrupt"));
                });
                elements.classifyFlowCanvas.replaceChildren(row1, buildFlowTurn(), row2);
            }
        }
        for (const step of visibleSteps) {
            const ref = flowNodeRefs.get(step.key);
            if (!ref) continue;
            ref.button.dataset.state = step.state;
            ref.button.setAttribute("aria-selected", String(state.flowStep === step.key));
            ref.tag.className = `classify-node-tag ${step.tagClass}`;
            if (ref.tag.textContent !== step.tag) ref.tag.textContent = step.tag;
            if (ref.val.textContent !== step.val) ref.val.textContent = step.val;
        }
        const curIndex = visibleSteps.findIndex(s => s.key === state.flowStep);
        const cur = visibleSteps[curIndex] || visibleSteps[0];
        const prevStep = curIndex > 0 ? visibleSteps[curIndex - 1] : null;
        const nextStep = curIndex >= 0 && curIndex < visibleSteps.length - 1
            ? visibleSteps[curIndex + 1] : null;
        if (elements.classifyStageStepPill && cur) {
            elements.classifyStageStepPill.textContent = `第 ${cur.idx} 步`;
            elements.classifyStageStepPill.classList.toggle("is-warn", cur.state === "missing");
        }
        if (elements.classifyStageTitle && cur) {
            elements.classifyStageTitle.textContent = cur.name;
        }
        if (elements.classifyStageReset && cur) {
            const canReset = (cur.optional && cur.state === "active")
                || (cur.key === "interrupt" && cur.state === "active");
            elements.classifyStageReset.hidden = !canReset;
            elements.classifyStageReset.textContent = cur.key === "interrupt" ? "恢复默认" : "恢复跳过";
        }
        if (elements.classifyStagePrev) {
            elements.classifyStagePrev.disabled = !prevStep;
            elements.classifyStagePrev.title = prevStep ? `上一步：${prevStep.name}` : "";
        }
        if (elements.classifyStageNext) {
            elements.classifyStageNext.disabled = !nextStep;
            elements.classifyStageNext.title = nextStep ? `下一步：${nextStep.name}` : "";
        }
        const panels = elements.classifyFlowStage?.querySelectorAll?.("[data-flow-panel]") || [];
        for (const panel of panels) {
            const active = panel.dataset?.flowPanel === state.flowStep;
            panel.hidden = !active;
            panel.inert = !active;
        }
    }

    /** @param {string} key @returns {void} */
    function resetClassifyFlowStep(key) {
        if (locked()) return;
        closeOpenStageDrawer();
        if (key === "preprocess" && elements.sourceBoxPreprocessing) {
            elements.sourceBoxPreprocessing.checked = false;
        } else if (key === "emptyWarehouse") {
            if (elements.classifyEmptyWarehouse) elements.classifyEmptyWarehouse.value = "";
            if (elements.classifyEmptyRetainToggle) elements.classifyEmptyRetainToggle.checked = true;
            if (elements.classifyEmptyLimit) elements.classifyEmptyLimit.value = "9";
        } else if (key === "overflow" && elements.classifyOverflowLocations) {
            for (const option of elements.classifyOverflowLocations.options) option.selected = false;
        } else if (key === "unclassifiable" && elements.classifyUnclassifiableLocation) {
            elements.classifyUnclassifiableLocation.value = "";
        } else if (key === "followUp") {
            if (elements.followUpEnabled) elements.followUpEnabled.checked = false;
            if (elements.followUp) elements.followUp.value = "";
            if (elements.followUpDelay) elements.followUpDelay.value = "30";
            state.phase.followUp = false;
        } else if (key === "interrupt") {
            if (elements.yieldMode) elements.yieldMode.value = "STAGE";
            if (elements.classifyCleanupMode) elements.classifyCleanupMode.value = "SOURCE";
            if (elements.classifyCleanupDestination) elements.classifyCleanupDestination.value = "";
        }
        readForm();
        renderOverflowOrder();
        state.editVersion += 1;
        state.dirty = true;
        page.changed();
        updateControls();
    }

    /** @returns {void} */
    function updateControls() {
        const disabled = unavailable();
        const editAllowed = canEdit();
        const runAllowed = canRun();
        const admin = isAdmin();
        const selectedItem = state.draft.id
            ? state.items.find((value) => value.id === state.draft.id) : null;
        const selectedIds = taskRunIds(selectedItem);
        const selectedActive = Boolean(selectedItem) && (selectedItem.kind === "CLASSIFICATION"
            ? state.classificationRuns.some(run => selectedIds.has(String(run.taskId || "")))
            : Boolean(selectedItem.enabled));
        const editingRunning = !admin && selectedActive;
        elements.fields.disabled = disabled || !editAllowed;
        elements.newTask.hidden = !editAllowed;
        elements.newClassification.hidden = !editAllowed;
        elements.newTask.disabled = disabled || !editAllowed;
        elements.newClassification.disabled = disabled || !editAllowed;
        const kind = state.draft.kind;
        const pickup = kind === "PICKUP";
        const classification = kind === "CLASSIFICATION";
        syncSectionLayout(classification, pickup);
        const stripPrefix = text => String(text || "").replace(/^(?:\[(?:坐标点|箱子坐标|容器区域|区域)\]\s*|(?:点位|区域|储存区)\s*·\s*)/, "").trim();
        const selectedLabel = select => {
            if (!select || !select.value) return "";
            const chosen = select.selectedOptions?.[0]
                || Array.from(select.options || []).find(option => option.value === select.value);
            return stripPrefix(chosen?.dataset?.cleanLabel || chosen?.textContent || "");
        };
        if (elements.classifyFlowSection) {
            elements.classifyFlowSection.hidden = !classification;
            elements.classifyFlowSection.inert = !classification;
        }
        if (elements.pickupFlowSection) {
            elements.pickupFlowSection.hidden = !pickup;
            elements.pickupFlowSection.inert = !pickup;
        }
        if (elements.cacheOriginSlot) {
            elements.cacheOriginSlot.hidden = classification || pickup;
        }
        if (elements.packingRoot) {
            elements.packingRoot.hidden = true;
            elements.packingRoot.inert = true;
        }
        if (elements.sourceBoxPreprocessingRow) {
            elements.sourceBoxPreprocessingRow.hidden = !classification;
            elements.sourceBoxPreprocessingRow.inert = !classification;
        }
        const overflowPackingRow = elements.overflowPacking.closest("label");
        overflowPackingRow.hidden = classification || pickup;
        overflowPackingRow.inert = classification || pickup;

        const boxHost = document.querySelector("#auto-empty-box-settings");
        if (boxHost) boxHost.hidden = true;
        if (elements.pickupParamsDescription) {
            const isRegion = String(elements.point.value || "").startsWith("region:");
            const radiusValue = String(elements.radius.value || "").trim();
            const radiusText = isRegion ? "整个区域"
                : radiusValue ? `半径 ${radiusValue} 格`
                : `半径 ${elements.radius.placeholder || "跟随点位"}`;
            const intervalValue = String(elements.detectionInterval.value || "5").trim() || "5";
            elements.pickupParamsDescription.textContent = `${radiusText} · 每 ${intervalValue} 秒检测`;
        }
        if (elements.pickupCachePackingBody) {
            const packingOn = pickup && elements.pickupCachePackingEnabled?.checked === true;
            elements.pickupCachePackingBody.hidden = !packingOn;
            elements.pickupCachePackingBody.inert = !packingOn;
            if (elements.pickupPackingEmptyBox) {
                elements.pickupPackingEmptyBox.disabled = !packingOn || disabled || !editAllowed;
            }
            if (elements.pickupPackingThreshold) {
                elements.pickupPackingThreshold.disabled = !packingOn || disabled || !editAllowed;
            }
            if (elements.pickupPackingMode) {
                elements.pickupPackingMode.disabled = !packingOn || disabled || !editAllowed;
            }
            if (elements.pickupCachePackingDescription) {
                if (!packingOn) {
                    elements.pickupCachePackingDescription.textContent = "默认关闭 · 存到阈值自动打包腾空间";
                } else {
                    const thresholdText = String(elements.pickupPackingThreshold?.value || "80").trim();
                    const modeText = elements.pickupPackingMode?.value === "MIXED_ITEM" ? "混杂打包" : "同类打包";
                    const emptyName = selectedLabel(elements.pickupPackingEmptyBox);
                    elements.pickupCachePackingDescription.textContent = emptyName
                        ? `满 ${thresholdText}% ${modeText} · 空盒 ${emptyName}`
                        : `满 ${thresholdText}% ${modeText} · 请选空盒位置`;
                }
            }
        }
        elements.yieldMode.closest(".move-field").hidden = !classification;
        document.querySelector("#pickup-queue-note").hidden = !pickup;
        if (elements.cleanupHost) {
            elements.cleanupHost.hidden = classification || pickup;
            elements.cleanupHost.inert = classification || pickup;
        }
        cleanup.setSupplyVisible?.(!classification);
        cleanup.syncSummary?.();
        boxSettings?.refresh();
        const remainderHost = document.querySelector("#auto-remainder-settings");
        if (remainderHost) {
            remainderHost.hidden = pickup || classification;
            remainderHost.inert = pickup || classification;
        }
        remainderSettings?.refresh({robotEnabled: elements.warehouseEnabled.checked,
            packingEnabled: false, classification: false});
        if (pickup && pickupFlow) {
            const pointName = selectedLabel(elements.point);
            const isRegion = String(elements.point?.value || "").startsWith("region:");
            const intervalRaw = String(elements.detectionInterval?.value ?? "5").trim();
            const intervalValid = elements.detectionInterval?.validity?.valid !== false && intervalRaw !== "";
            const radiusRaw = String(elements.radius?.value ?? "").trim();
            const radiusValid = isRegion || !radiusRaw || elements.radius?.validity?.valid !== false;
            const detectMissing = !pointName || !intervalValid || !radiusValid;
            const cacheName = selectedLabel(elements.cache);
            const packingOn = Boolean(elements.pickupCachePackingEnabled?.checked);
            const packingEmptyName = selectedLabel(elements.pickupPackingEmptyBox);
            const packingThresholdRaw = String(elements.pickupPackingThreshold?.value ?? "80").trim();
            const packingThresholdValid = /^\d+$/.test(packingThresholdRaw)
                && Number(packingThresholdRaw) >= 1 && Number(packingThresholdRaw) <= 100;
            const packingMissing = packingOn && (!packingEmptyName || !packingThresholdValid);
            const packingModeText = elements.pickupPackingMode?.value === "MIXED_ITEM" ? "混杂打包" : "同类打包";
            const cacheMissing = !cacheName || packingMissing;
            const followUpOn = Boolean(elements.followUpEnabled?.checked);
            const followUpName = selectedLabel(elements.followUp);
            const followUpDelay = String(elements.followUpDelay?.value ?? "30").trim() || "0";
            const policy = cleanup.read();
            const cleanupCustom = Boolean(policy.destinationRef
                || (policy.emptyBoxRefs && policy.emptyBoxRefs.length)
                || policy.packingPositionRef);
            const cleanupParts = [];
            if (policy.destinationRef) cleanupParts.push("指定存放位置");
            if (policy.emptyBoxRefs?.length) cleanupParts.push(`供应箱 ${policy.emptyBoxRefs.length} 处`);
            if (policy.packingPositionRef) cleanupParts.push("已设打包位");
            pickupFlow.render([
                {
                    key: "detect", idx: "01", name: "掉落物检测",
                    state: detectMissing ? "missing" : "active",
                    tag: detectMissing ? "待填" : "必选",
                    tagClass: detectMissing ? "is-miss" : "is-req",
                    val: !pointName ? "请选择检测位置"
                        : !intervalValid || !radiusValid ? "请检查拾取参数"
                        : `${pointName} · 每 ${intervalRaw} 秒`
                },
                {
                    key: "cache", idx: "02", name: "存入缓存",
                    state: cacheMissing ? "missing" : "active",
                    tag: cacheMissing ? "待填" : "必选",
                    tagClass: cacheMissing ? "is-miss" : "is-req",
                    val: !cacheName ? "请选择缓存位置"
                        : packingMissing ? "请补全缓存打包设置"
                        : packingOn ? `${cacheName} · 满 ${packingThresholdRaw}% ${packingModeText}`
                        : cacheName
                },
                {
                    key: "followUp", idx: "03", name: "后续任务", optional: true,
                    state: followUpOn ? (followUpName ? "active" : "missing") : "skip",
                    tag: followUpOn ? (followUpName ? "生效" : "待填") : "跳过",
                    tagClass: followUpOn ? (followUpName ? "is-req" : "is-miss") : "is-skip",
                    val: followUpOn
                        ? (followUpName ? `${followUpDelay} 秒后触发` : "请选择后续任务")
                        : "默认跳过",
                    canReset: followUpOn,
                    resetLabel: "恢复跳过"
                },
                {
                    key: "cleanup", idx: "04", name: "中断收尾",
                    state: cleanupCustom ? "active" : "default",
                    tag: cleanupCustom ? "生效" : "默认",
                    tagClass: cleanupCustom ? "is-req" : "is-skip",
                    val: cleanupCustom ? cleanupParts.join(" · ") : "使用缓存位置 · 存完可让位",
                    canReset: cleanupCustom,
                    resetLabel: "恢复默认",
                    dashedIncoming: true
                }
            ]);
        }
        if (classification) {
            const hasEmptyWarehouse = Boolean(elements.classifyEmptyWarehouse?.value);
            if (elements.classifyEmptyRetainHost) {
                elements.classifyEmptyRetainHost.hidden = !hasEmptyWarehouse;
                elements.classifyEmptyRetainHost.inert = !hasEmptyWarehouse;
            }
            const retainOn = elements.classifyEmptyRetainToggle?.checked !== false;
            if (elements.classifyEmptyRetainToggle) {
                elements.classifyEmptyRetainToggle.disabled = !hasEmptyWarehouse;
            }
            if (elements.classifyEmptyLimitWrap) {
                elements.classifyEmptyLimitWrap.hidden = !hasEmptyWarehouse || !retainOn;
            }
            if (elements.classifyEmptyLimit) {
                elements.classifyEmptyLimit.disabled = !hasEmptyWarehouse || !retainOn;
            }
            const returnToSource = elements.classifyCleanupMode?.value !== "CUSTOM";
            if (elements.classifyCleanupDestinationWrap) {
                elements.classifyCleanupDestinationWrap.hidden = returnToSource;
                elements.classifyCleanupDestinationWrap.inert = returnToSource;
            }
            if (elements.classifyCleanupDestination) {
                elements.classifyCleanupDestination.disabled = returnToSource;
                elements.classifyCleanupDestination.required = !returnToSource;
            }
            renderClassifyFlow(stripPrefix, selectedLabel);
        }
        elements.form.dataset.kind = kind || "COMBINED";
        elements.draft.dataset.taskKind = classification ? "CLASSIFICATION" : (pickup ? "PICKUP" : "COMBINED");
        elements.draft.classList.toggle("pickup-task-module", pickup || classification);
        elements.draftBody.classList.toggle("pickup-task-body", pickup || classification);
        elements.draftTitle.textContent = classification ? "新建 · 分类" : "新建 · 掉落物拾取";
        const draftSvg = elements.draftIcon?.closest?.("svg") || elements.draftIcon;
        if (draftSvg && typeof draftSvg.replaceChildren === "function") {
            const replacement = pickupIcon(classification);
            draftSvg.setAttribute("viewBox", "0 0 32 32");
            draftSvg.replaceChildren(...Array.from(replacement.children));
        }
        elements.draftRun.hidden = !kind;
        elements.draftRun.setAttribute("aria-label", classification ? "运行分类任务" : "开启掉落物拾取");
        elements.combinedPreview.hidden = Boolean(kind);
        elements.cacheLabel.textContent = classification ? "待分类物品来源" : "缓存位置";
        elements.followUpField.hidden = !pickup && !classification;
        elements.followUpDescription.textContent = !elements.followUpEnabled.checked
            ? "不创建任务" : elements.followUp.value
                ? `任务完成 ${elements.followUpDelay.value} 秒后创建`
                : classification ? "请选择整理分类区任务" : "请选择后续任务";
        elements.collectHeader.closest(".auto-config-section").hidden = classification || pickup;

        elements.classifyHeader.closest(".auto-config-section").hidden = pickup || classification;
        elements.warehouseEnabled.closest(".auto-config-section").hidden = pickup || classification;
        for (const header of [elements.collectHeader, elements.classifyHeader]) {
            header.closest(".auto-phase-header").hidden = Boolean(kind);
        }
        elements.pickupHeader.closest(".auto-phase-header").hidden = Boolean(kind);
        elements.collectEnabled.closest("label").hidden = Boolean(kind);
        const combinedHelp = document.querySelector("#combined-classification-help");
        if (combinedHelp) combinedHelp.hidden = Boolean(kind);
        elements.form.hidden = false;
        const phaseStates = [
            ["collection", elements.collectHeader, elements.collectBody],
            ["pickup", elements.pickupHeader, elements.pickupBody],
            ["classification", elements.classifyHeader, elements.classifyBody],
            ["followUp", elements.followUpHeader, elements.followUpBody],
            ["warehouse", elements.warehouseHeader, elements.warehouseBody]
        ];
        for (const [phase, header, body] of phaseStates) {
            if (!header || !body) {
                continue;
            }
            const enabled = phaseEnabled(phase);
            header.disabled = disabled || !enabled;
            header.title = enabled ? "展开或收起子任务设置" : "";
            const alwaysOpen = pickup && (phase === "collection" || phase === "pickup")
                || (pickup && phase === "followUp")
                || classification && (phase === "classification" || phase === "followUp");
            const expanded = enabled && (alwaysOpen || state.phase[phase]);
            header.setAttribute("aria-expanded", String(expanded));
            const labels = {collection: "缓存", pickup: "掉落物拾取点",
                classification: "后台分类", followUp: "任务结束后创建任务",
                warehouse: "机器人仓库"};
            header.setAttribute("aria-label",
                `${expanded ? "收起" : "展开"}${labels[phase]}设置`);
            void window.StowlingSettings.reveal(body, expanded, {instant: alwaysOpen});
            header.closest(".auto-config-section").dataset.enabled = String(enabled);
            if (phase === "collection") continue;
            for (const control of body.querySelectorAll("input, select, textarea, button")) {
                if (!enabled && !phaseDisabledControls.has(control)) {
                    phaseDisabledControls.set(control, control.disabled);
                    control.disabled = true;
                } else if (enabled && phaseDisabledControls.has(control)) {
                    control.disabled = phaseDisabledControls.get(control);
                    phaseDisabledControls.delete(control);
                }
            }
        }
        elements.followUpDelay.disabled = !elements.followUpEnabled.checked
            || !elements.followUp.value;
        selectView?.refresh(true);
        elements.draftToggle.disabled = disabled;
        const isNew = state.active && !state.draft.id;
        elements.draft.hidden = !isNew;
        page.disclose(elements.draftToggle, elements.draftBody, isNew && state.expanded,
            elements.draftTitle.textContent, isNew ? state.localDraftId : "");
        elements.remove.hidden = !state.draft.id || !editAllowed;
        elements.remove.disabled = disabled || !editAllowed || editingRunning;
        for (const [id, row] of rows) {
            const selected = state.draft.id === id;
            const expanded = selected && state.expanded;
            const item = state.items.find((value) => value.id === id);
            const itemIds = taskRunIds(item);
            const pending = state.pendingSwitch?.id === id;
            const classification = item.kind === "CLASSIFICATION";
            const active = classification
                ? state.classificationRuns.some(run => itemIds.has(String(run.taskId || "")))
                : Boolean(item.enabled);
            const stopBlocked = active && !admin;
            row.button.disabled = disabled;
            row.listening.checked = pending ? state.pendingSwitch.enabled : active;
            row.listening.disabled = disabled || pending || (!active && selected && state.dirty)
                || (!active && !runAllowed) || stopBlocked;
            row.listening.setAttribute("aria-busy", String(pending));
            if (row.listening) {
                const action = row.listening.checked ? "关闭" : "开始";
                row.listening.setAttribute("aria-label", `${action}任务：${item.name}`);
                row.listening.title = stopBlocked ? "仅管理员可停止正在运行的任务"
                    : !active && !runAllowed ? "当前账号仅有查看权限"
                    : !active && selected && state.dirty
                        ? "修改保存后可开始任务" : `${action}任务`;
            }
            page.disclose(row.button, row.body, expanded, item.name);
            row.status.textContent = pending ? "正在切换任务状态"
                : active ? classification ? "排队或运行中" : "监听中"
                    : selected && state.dirty ? "未保存修改" : "已保存";
            if (row.result) {
                const lastRun = latestRunFor(item);
                const resultText = lastRun ? taskResultLabel(lastRun, classification) : "";
                row.result.hidden = !resultText;
                if (row.result.textContent !== resultText) {
                    row.result.textContent = resultText;
                }
            }
        }
    }

    /**
     * @param {object | null} [item]
     * @param {string} [kind]
     * @returns {void}
     */
    function selectTask(item = null, kind = "PICKUP") {
        if (locked()) {
            return;
        }
        if (item && state.draft.id === item.id) {
            state.expanded = !state.expanded;
            if (state.expanded) page.claim();
            updateControls();
            return;
        }
        if (!page.switchDraft(state.dirty, Boolean(state.localDraftId && Drafts?.get(state.localDraftId)))) return;
        state.original = item;
        state.draftRevision = state.revision;
        state.draft = item ? Auto.draftFromTask(item)
            : Auto.newDraft(kind);
        state.localDraftId = item ? "" : (Drafts?.newId(kind === "CLASSIFICATION" ? "classification" : "pickup") || "");
        state.active = !item;
        state.expanded = true;
        page.claim();
        state.dirty = false;
        state.phase.collection = false;
        state.phase.pickup = false;
        state.phase.classification = false;
        state.phase.followUp = false;
        state.phase.warehouse = false;
        pickupParamsSettings?.setExpanded(false);
        packingSettings?.setExpanded(false);
        remainderSettings?.setExpanded?.(false);
        closeOpenStageDrawer();
        state.flowHideSkipped = false;
        state.flowStep = !state.draft.cacheLocationRef ? "source"
            : !(state.draft.classificationAreas || []).length ? "targets" : "source";
        pickupFlow?.resetView(!state.draft.coordinateId ? "detect"
            : !state.draft.cacheLocationRef ? "cache" : "detect");
        syncForm();
        renderList();
        page.showMessage(item ? "" : "配置完整后自动保存");
    }

    /**
     * @param {string} phase
     * @returns {boolean}
     */
    function phaseEnabled(phase) {
        if (phase === "pickup") return elements.collectEnabled.checked;
        if (phase === "classification") return elements.classifyEnabled.checked;
        if (phase === "followUp") return elements.followUpEnabled.checked;
        if (phase === "warehouse") return elements.warehouseEnabled.checked;
        return true;
    }

    /**
     * @param {string} phase
     * @returns {void}
     */
    function togglePhase(phase) {
        if (unavailable()) {
            return;
        }
        const enabled = phaseEnabled(phase);
        if (!enabled) return;
        state.phase[phase] = !state.phase[phase];
        updateControls();
    }

    /**
     * @param {string} id
     * @param {boolean} enabled
     * @returns {Promise<void>}
     */
    async function setListening(id, enabled) {
        const row = rows.get(id);
        if (!row || row.listening.disabled || locked()) {
            updateControls();
            return;
        }
        const previousRevision = state.revision;
        const currentKind = state.items.find(item => item.id === id)?.kind;
        const classification = currentKind === "CLASSIFICATION";
        const pickup = currentKind === "PICKUP";
        const retainFocus = document.activeElement === row.listening;
        let notified = false;
        state.pendingSwitch = {id, enabled};
        state.switching = true;
        updateControls();
        try {
            const operation = enabled ? "start" : "stop";
            const response = await Stowling.request(
                `${endpoint}/${encodeURIComponent(id)}/${operation}`, {
                    method: "POST",
                    headers: { "Content-Type": "application/json" },
                    body: JSON.stringify({ revision: previousRevision })
                }
            );
            if (response.item?.id !== id) {
                throw new Error("任务状态未返回，请刷新重试");
            }
            if (state.localDraftId) {
            Drafts?.remove(state.localDraftId);
            state.localDraftId = "";
        }
        state.revision = String(response.revision || "");
            state.items = state.items.map((task) => task.id === id ? response.item : task);
            if (state.draft.id === id) {
                state.draft.enabled = response.item.enabled;
                state.original = response.item;
            }
            if (state.draftRevision === previousRevision) {
                state.draftRevision = state.revision;
            }
            document.dispatchEvent(new CustomEvent("stowling:task-switch-changed", {
                detail: {previousRevision, revision: state.revision}
            }));
            notified = true;
            if (classification) {
                state.classificationRuns = state.classificationRuns.filter(run => run.taskId !== id);
                if (enabled) state.classificationRuns.push({taskId: id, state: "QUEUED"});
            }
            Stowling.showToast(classification
                ? enabled ? "分类任务已提交" : "已请求关闭分类任务"
                : response.item.enabled ? "已开始监听"
                    : pickup ? "已停止监听并取消当前任务" : "已停止监听，已排队任务会继续执行");
        } catch (error) {
            if (enabled) page.startFailed(row.listening, error);
            Stowling.handleError(error, "切换任务运行状态失败");
        } finally {
            state.switching = false;
            state.pendingSwitch = null;
            updateControls();
            if (!notified) {
                document.dispatchEvent(new Event("stowling:monitor-refresh"));
            }
            if (retainFocus && document.activeElement === document.body) {
                row.listening.focus({preventScroll: true});
            }
        }
    }

    /** @param {Array<object>} pending @returns {void} */
    function syncClassificationRuns(pending) {
        state.classificationRuns = pending.filter(run => ["QUEUED", "RUNNING", "WAITING",
            "INTERRUPTING", "INTERRUPTION_FAILED"].includes(run.state || "QUEUED"));
        updateControls();
    }

    /**
     * @param {object} response
     * @param {boolean} [preserveDirty]
     * @returns {void}
     */
    function applySave(response, preserveDirty = false) {
        const item = response.item;
        if (!item?.id) {
            throw new Error("保存响应缺少任务内容，请刷新后重试");
        }
        if (state.localDraftId) {
            Drafts?.remove(state.localDraftId);
            state.localDraftId = "";
        }
        state.revision = String(response.revision || "");
        state.draftRevision = state.revision;
        state.original = item;
        const index = state.items.findIndex((value) => value.id === item.id);
        if (index < 0) {
            state.items.push(item);
        } else {
            state.items[index] = item;
        }
        if (preserveDirty) {
            state.draft.id = item.id;
        } else {
            state.draft = Auto.draftFromTask(item);
            state.dirty = false;
        }
        state.active = false;
        renderList();
    }

    /** @returns {Promise<void>} */
    async function saveTask() {
        if (locked() || !state.dirty) {
            return;
        }
        const version = state.editVersion;
        const previousRevision = state.revision;
        readForm();
        let payload;
        try {
            payload = Auto.payload(state.draft, state.resources);
            delete payload.enabled;
        } catch (error) {
            page.showMessage(String(error.message || error), true);
            return;
        }
        state.saving = true;
        try {
            page.showMessage("正在自动保存…");
            const id = state.draft.id;
            const response = id
                ? await Autosave.write(`${endpoint}/${encodeURIComponent(id)}`, "PUT",
                    {...payload, revision: state.draftRevision},
                    () => Autosave.latestRevision(endpoint, state.original,
                        (current) => current.items.find((item) => item.id === id)))
                : await Autosave.write(endpoint, "POST", payload);
            const preserveDirty = state.editVersion !== version;
            applySave(response, preserveDirty);
            page.showMessage(preserveDirty ? "未保存修改" : "已自动保存");
            const detail = id ? {
                source: "auto-classify",
                action: "update",
                previousRevision,
                revision: state.revision
            } : null;
            document.dispatchEvent(detail
                ? new CustomEvent("stowling:auto-tasks-changed", {detail})
                : new Event("stowling:auto-tasks-changed"));
            document.dispatchEvent(detail
                ? new CustomEvent("stowling:tasks-changed", {detail})
                : new Event("stowling:tasks-changed"));
        } catch (error) {
            page.showMessage(String(error.message || "保存失败，请刷新重试。"), true);
            Stowling.handleError(error, "保存自动分类失败");
        } finally {
            state.saving = false;
            updateControls();
        }
    }

    /** @returns {Promise<void>} */
    async function deleteTask() {
        if (locked() || !state.draft.id) {
            return;
        }
        const prompt = "删除整个自动分类任务？若任务正在运行，请先取消并完成收尾。";
        const warning = state.dirty ? "未保存修改将被丢弃。" : "";
        if (!window.confirm(`${prompt}${warning}`)) {
            return;
        }
        state.busy = true;
        updateControls();
        try {
            const id = state.draft.id;
            const response = await Stowling.request(
                `/v1/auto-classify-tasks/${encodeURIComponent(id)}`, {
                    method: "DELETE",
                    headers: { "Content-Type": "application/json" },
                    body: JSON.stringify({ revision: state.revision })
                }
            );
            if (state.localDraftId) {
            Drafts?.remove(state.localDraftId);
            state.localDraftId = "";
        }
        state.revision = String(response.revision || "");
            state.items = state.items.filter((item) => item.id !== id);
            state.draft = Auto.newDraft();
            state.dirty = false;
            state.active = false;
            state.expanded = false;
            syncForm();
            renderList();
            Stowling.showToast("自动分类任务已删除");
        } catch (error) {
            page.showMessage(String(error.message || "操作失败，请刷新重试"), true);
            Stowling.handleError(error, "删除自动分类失败");
        } finally {
            state.busy = false;
            updateControls();
            document.dispatchEvent(new Event("stowling:auto-tasks-changed"));
        }
    }

    page.bindEntry(elements.newTask, () => state.active && state.draft.kind === "PICKUP",
        () => selectTask(null, "PICKUP"));
    page.bindEntry(elements.newClassification, () => state.active && state.draft.kind === "CLASSIFICATION",
        () => selectTask(null, "CLASSIFICATION"));
    elements.draftToggle.addEventListener("click", () => {
        if (!unavailable()) {
            state.expanded = !state.expanded;
            if (state.expanded) page.claim();
            updateControls();
        }
    });
    elements.collectHeader.addEventListener("click", () => togglePhase("collection"));
    elements.pickupHeader.addEventListener("click", () => togglePhase("pickup"));

    elements.classifyHeader.addEventListener("click", () => togglePhase("classification"));
    elements.followUpHeader.addEventListener("click", () => togglePhase("followUp"));
    elements.warehouseHeader.addEventListener("click", () => togglePhase("warehouse"));
    elements.classifyFlowHideSkipped?.addEventListener("click", () => {
        closeOpenStageDrawer();
        state.flowHideSkipped = !state.flowHideSkipped;
        updateControls();
    });
    elements.classifyStageReset?.addEventListener("click", () => resetClassifyFlowStep(state.flowStep));
    elements.classifyStagePrev?.addEventListener("click", () => {
        const keys = Array.from(flowNodeRefs.keys());
        const idx = keys.indexOf(state.flowStep);
        if (idx > 0) {
            closeOpenStageDrawer();
            state.flowStep = keys[idx - 1];
            updateControls();
        }
    });
    elements.classifyStageNext?.addEventListener("click", () => {
        const keys = Array.from(flowNodeRefs.keys());
        const idx = keys.indexOf(state.flowStep);
        if (idx >= 0 && idx < keys.length - 1) {
            closeOpenStageDrawer();
            state.flowStep = keys[idx + 1];
            updateControls();
        }
    });
    elements.followUpBody.addEventListener("invalid", () => {
        state.phase.followUp = true;
        updateControls();
    }, true);
    elements.collectBody.addEventListener("invalid", (event) => {
        state.phase.collection = true;
        if (elements.pickupBody.contains(event.target)) state.phase.pickup = true;
        updateControls();
    }, true);
    elements.classifyBody.addEventListener("invalid", () => {
        state.phase.classification = true;
        updateControls();
    }, true);
    elements.refresh.addEventListener("click", () => void loadResources());
    elements.form.addEventListener("input", (event) => {
        if (event.target === elements.point) syncRadiusHint();
        if (!state.draft.kind && event.target === elements.classifyEnabled) {
            state.phase.classification = elements.classifyEnabled.checked;
            if (elements.classifyEnabled.checked) {
                elements.collectEnabled.checked = true;
            }
        }
        if (!state.draft.kind && event.target === elements.collectEnabled) {
            state.phase.pickup = elements.collectEnabled.checked;
            if (!elements.collectEnabled.checked) {
                elements.classifyEnabled.checked = false;
                state.phase.classification = false;
            }
        }
        if (event.target === elements.followUpEnabled) {
            state.phase.followUp = false;
        }
        if (event.target === elements.warehouseEnabled) {
            state.phase.warehouse = state.draft.kind === "CLASSIFICATION"
                && elements.warehouseEnabled.checked;
        }
        readForm();
        if (event.target === elements.targets) renderClassificationOrder();
        if (event.target === elements.classifyOverflowLocations) renderOverflowOrder();
        state.editVersion += 1;
        state.dirty = true;
        if (!state.draft.id && state.active && state.localDraftId) {
            const issues = Auto.validateDraft(state.draft, state.resources);
            if (issues.length > 0) {
                const isCls = state.draft.kind === "CLASSIFICATION";
                Drafts?.save({
                    id: state.localDraftId,
                    type: isCls ? "classification" : "pickup",
                    name: isCls ? "草稿 · 新建分类" : "草稿 · 新建掉落物拾取",
                    kindLabel: isCls ? "分类" : "掉落物拾取",
                    missingText: issues[0].split("；")[0],
                    data: {...state.draft}
                });
            }
        }
        page.changed();
        updateControls();
    });
    for (const draftType of ["pickup", "classification"]) {
        Drafts?.register(draftType, {
            open(saved, options = {}) {
                if (locked()) return;
                const kind = draftType === "classification" ? "CLASSIFICATION" : "PICKUP";
                if (!page.switchDraft(state.dirty, Boolean(state.localDraftId && Drafts?.get(state.localDraftId)))) return;
                state.original = null;
                state.draftRevision = state.revision;
                state.draft = {...Auto.newDraft(kind), ...(saved.data || {}), id: "", kind};
                state.localDraftId = saved.id;
                state.active = true;
                state.expanded = true;
                state.dirty = true;
                page.claim();
                closeOpenStageDrawer();
                state.flowHideSkipped = false;
                state.flowStep = !state.draft.cacheLocationRef ? "source"
                    : !(state.draft.classificationAreas || []).length ? "targets" : "source";
                pickupFlow?.resetView(!state.draft.coordinateId ? "detect"
                    : !state.draft.cacheLocationRef ? "cache" : "detect");
                syncForm();
                renderList();
                updateControls();
                const issues = Auto.validateDraft(state.draft, state.resources);
                if (issues.length > 0) {
                    page.showMessage(issues[0].split("；")[0], Boolean(options.locateMissing));
                    if (options.locateMissing) problem(issues[0]);
                } else {
                    page.changed();
                }
            },
            discard(id) {
                if (state.localDraftId === id) {
                    state.localDraftId = "";
                    state.active = false;
                    state.expanded = false;
                    state.dirty = false;
                    state.draft = Auto.newDraft();
                    autosave.cancel();
                    updateControls();
                }
            }
        });
    }
    elements.remove.addEventListener("click", () => void deleteTask());
    document.addEventListener("stowling:task-switch-changed", ({detail}) => {
        if (state.revision === detail.previousRevision) state.revision = detail.revision;
        if (state.draftRevision === detail.previousRevision) {
            state.draftRevision = detail.revision;
        }
    }, window.Stowling?.pageEvents);
    document.addEventListener("stowling:tasks-changed", (event) => {
        const detail = event?.detail;
        if (detail?.source === "auto-classify") return;
        if (detail?.action === "update") {
            if (state.revision === detail.previousRevision) state.revision = detail.revision;
            if (state.draftRevision === detail.previousRevision) {
                state.draftRevision = detail.revision;
            }
            return;
        }
        void loadResources();
    }, window.Stowling?.pageEvents);
    document.addEventListener("stowling:refresh-task-status", ({detail}) => {
        syncClassificationRuns(detail.pending || []);
    }, window.Stowling?.pageEvents);
    document.addEventListener("stowling:task-runs-updated", ({detail}) => {
        state.recentRuns = Array.isArray(detail?.runs) ? detail.runs : [];
        updateControls();
    }, window.Stowling?.pageEvents);
    Stowling.onConnected(loadResources);
    updateControls();
    const timer = window.setInterval(updateControls, 3000);
    Stowling.onLeave?.(() => window.clearInterval(timer));
})();
