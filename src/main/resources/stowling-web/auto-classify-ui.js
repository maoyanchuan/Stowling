(() => {
    "use strict";

    const Stowling = window.Stowling;
    const Auto = window.StowlingAutoClassifyTaskModel;
    const Autosave = window.StowlingTaskAutosave;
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
        classifyCoordinatesSection: document.querySelector("#classify-coordinates-section"),
        classifyCoordinatesDescription: document.querySelector("#classify-coordinates-description"),
        classifySourceSlot: document.querySelector("#classify-source-slot"),
        classifyTargetsSlot: document.querySelector("#classify-targets-slot"),
        classifyEmptyWarehouse: document.querySelector("#classify-empty-box-warehouse"),
        classifyOverflowLocations: document.querySelector("#classify-overflow-locations"),
        classifyOverflowOrder: document.querySelector("#classify-overflow-order"),
        classifyUnclassifiableLocation: document.querySelector("#classify-unclassifiable-location"),
        classifyFeaturesSection: document.querySelector("#classify-features-section"),
        classifyFeaturesDescription: document.querySelector("#classify-features-description"),
        classifyPreprocessSlot: document.querySelector("#classify-preprocess-slot"),
        classifyEmptyRetainHost: document.querySelector("#classify-empty-retain-host"),
        classifyFollowUpSlot: document.querySelector("#classify-followup-slot"),
        classifyExceptionSection: document.querySelector("#classify-exception-section"),
        classifyExceptionDescription: document.querySelector("#classify-exception-description"),
        classifyYieldSlot: document.querySelector("#classify-yield-slot"),
        classifyCleanupReturnSource: document.querySelector("#classify-cleanup-return-source"),
        classifyCleanupDestinationWrap: document.querySelector("#classify-cleanup-destination-wrap"),
        classifyCleanupDestination: document.querySelector("#classify-cleanup-destination")
    };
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
    const classifyCoordinatesSettings = elements.classifyCoordinatesSection
        && typeof window.StowlingSettings?.bindDisclosure === "function"
        ? window.StowlingSettings.bindDisclosure(
            elements.classifyCoordinatesSection,
            document.querySelector("#classify-coordinates-summary"),
            document.querySelector("#classify-coordinates-options"))
        : null;
    const classifyFeaturesSettings = elements.classifyFeaturesSection
        && typeof window.StowlingSettings?.bindDisclosure === "function"
        ? window.StowlingSettings.bindDisclosure(
            elements.classifyFeaturesSection,
            document.querySelector("#classify-features-summary"),
            document.querySelector("#classify-features-options"))
        : null;
    const classifyExceptionSettings = elements.classifyExceptionSection
        && typeof window.StowlingSettings?.bindDisclosure === "function"
        ? window.StowlingSettings.bindDisclosure(
            elements.classifyExceptionSection,
            document.querySelector("#classify-exception-summary"),
            document.querySelector("#classify-exception-options"))
        : null;
    let classifyEmptyRetain = null;
    if (elements.classifyEmptyRetainHost && typeof window.StowlingSettings?.optionalSection === "function") {
        const retainToggle = document.createElement("input");
        retainToggle.id = "classify-empty-cache-retain";
        const limitInput = document.createElement("input");
        limitInput.id = "classify-empty-cache-limit";
        limitInput.type = "number";
        limitInput.min = "0";
        limitInput.max = "3456";
        limitInput.step = "1";
        limitInput.required = true;
        limitInput.value = "9";
        const limitRow = Stowling.element("label", "move-field");
        limitRow.append(Stowling.element("span", "", "缓存保留数量（个）"), limitInput);
        const limitBody = Stowling.element("div", "");
        limitBody.append(limitRow);
        const section = window.StowlingSettings.optionalSection("缓存留存空盒",
            "来源处最多保留此数量，超出归还空盒仓库。", retainToggle, limitBody);
        section.root.id = "classify-empty-retain-settings";
        const description = section.root.querySelector(".settings-option-header .settings-description");
        elements.classifyEmptyRetainHost.append(section.root);
        classifyEmptyRetain = {toggle: retainToggle, limit: limitInput, description, ...section};
    }
    const rows = new Map();
    let formHost = elements.draftBody;
    for (const content of elements.form.querySelectorAll(
        ".auto-phase-body:not(#auto-collect-body), .settings-detail")) {
        wrapSettingsContent(content);
    }
    const selectView = window.StowlingTaskSelect?.create(elements.form);
    const layoutOrigins = {
        targetsParent: elements.targets?.closest?.(".move-field")?.parentElement || null,
        preprocessParent: elements.sourceBoxPreprocessingRow?.parentElement || null,
        yieldParent: elements.yieldMode?.closest?.(".move-field")?.parentElement || null
    };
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
            [/检测间隔/, "auto-detection-interval"], [/检测点|拾取点/, "auto-detection-point"],
            [/半径/, "auto-pickup-radius"], [/倒计时|延时/, "auto-follow-up-delay"],
            [/后续任务/, "auto-follow-up-task"],
            [/中断存放位置/, "classify-cleanup-destination"],
            [/空盒保留/, classification ? "classify-empty-cache-limit" : "auto-empty-cache-limit"],
            [/空盒仓库/, classification ? "classify-empty-box-warehouse" : "auto-empty-warehouse-location"],
            [/机器人仓库/, "robot-warehouse-location"],
            [/不可分类/, classification ? "classify-unclassifiable-location" : "auto-unclassifiable-location"],
            [/总溢出|溢出/, classification ? "classify-overflow-locations" : "auto-overflow-storage-location"],
            [/物品来源|缓存位置|来源容器/, "auto-cache-location"], [/分类区|分类目标/, "auto-classification-targets"]
        ]);
        if (classification && located?.field) {
            if (elements.classifyCoordinatesSection?.contains(located.field)) {
                classifyCoordinatesSettings?.setExpanded(true);
            } else if (elements.classifyFeaturesSection?.contains(located.field)) {
                classifyFeaturesSettings?.setExpanded(true);
            } else if (elements.classifyExceptionSection?.contains(located.field)) {
                classifyExceptionSettings?.setExpanded(true);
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
            names.push(option?.textContent || "已删除的位置");
        }
        elements.classifyOverflowOrder.textContent = names.length > 1
            ? "执行顺序：" + names.join(" → ") : "";
        elements.classifyOverflowOrder.hidden = names.length < 2;
    }

    /** @param {boolean} classification @returns {void} */
    function syncSectionLayout(classification) {
        if (!elements.classifyCoordinatesSection) return;
        const sourceRow = elements.cache?.closest?.(".move-field") || null;
        const targetsRow = elements.targets?.closest?.(".move-field") || null;
        const preprocessRow = elements.sourceBoxPreprocessingRow || null;
        const followUpField = elements.followUpField || null;
        const yieldRow = elements.yieldMode?.closest?.(".move-field") || null;
        if (classification) {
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
        } else {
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
        populateSelect(elements.point, state.resources.coordinates, draft.coordinateId,
            "请选择坐标页面的检测点");
        Picker.group(elements.point, "coordinate");
        const cachePlaces = Auto.cacheLocations(state.resources);
        populateSelect(elements.cache, cachePlaces,
            draft.cacheLocationRef,
            draft.kind === "CLASSIFICATION" ? "请选择物品来源" : "请选择缓存位置");
        Picker.group(elements.cache, undefined, "coordinate-points", draft.kind !== "CLASSIFICATION");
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
                emptyBox.enabled ? (emptyBox.warehouseRef || "") : "", "不启用");
            Picker.group(elements.classifyEmptyWarehouse, undefined, "regions", false);
        }
        if (classifyEmptyRetain) {
            const emptyBox = draft.facilities?.emptyBoxWarehouse || {};
            classifyEmptyRetain.toggle.checked = emptyBox.retainInCache !== false;
            classifyEmptyRetain.limit.value = String(emptyBox.cacheLimit ?? 9);
        }
        renderOverflowLocations();
        if (elements.classifyUnclassifiableLocation) {
            populateSelect(elements.classifyUnclassifiableLocation, cachePlaces,
                draft.remainderPolicy?.unclassifiableDestinationRef || "", "不启用",
                {showStorageMode: true});
            Picker.group(elements.classifyUnclassifiableLocation, undefined, "regions", false);
        }
        if (elements.classifyCleanupReturnSource) {
            elements.classifyCleanupReturnSource.checked = draft.cleanupReturnToSource !== false;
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
        const point = state.resources.coordinates.find(item => item.id === elements.point.value);
        elements.radius.placeholder = "跟随点位（" + (point?.radius ?? 8) + " 格）";
    }

    /** @returns {void} */
    function readForm() {
        const kind = state.draft.kind;
        if (!kind && !elements.collectEnabled.checked) {
            elements.classifyEnabled.checked = false;
        }
        if (kind === "CLASSIFICATION") {
            const emptyWarehouseRef = elements.classifyEmptyWarehouse?.value || "";
            const retainChecked = classifyEmptyRetain ? classifyEmptyRetain.toggle.checked : true;
            const limitRaw = classifyEmptyRetain ? classifyEmptyRetain.limit.value : "9";
            const returnToSource = elements.classifyCleanupReturnSource
                ? elements.classifyCleanupReturnSource.checked : true;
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
        state.draft = {
            ...state.draft,
            coordinateId: elements.point.value,
            pickupRadius: elements.radius.value,
            detectionIntervalSeconds: elements.detectionInterval.value,
            cacheLocationRef: elements.cache.value,
            cachePolicy: {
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
        elements.fields.disabled = disabled || !editAllowed || editingRunning;
        elements.newTask.hidden = !editAllowed;
        elements.newClassification.hidden = !editAllowed;
        elements.newTask.disabled = disabled || !editAllowed;
        elements.newClassification.disabled = disabled || !editAllowed;
        const kind = state.draft.kind;
        const pickup = kind === "PICKUP";
        const classification = kind === "CLASSIFICATION";
        syncSectionLayout(classification);
        const stripPrefix = text => String(text || "").replace(/^(点位|区域|储存区)\s*·\s*/, "").trim();
        const selectedLabel = select => {
            if (!select || !select.value) return "";
            const chosen = select.selectedOptions?.[0]
                || Array.from(select.options || []).find(option => option.value === select.value);
            return stripPrefix(chosen?.textContent || "");
        };
        if (elements.classifyCoordinatesSection) {
            elements.classifyCoordinatesSection.hidden = !classification;
            elements.classifyCoordinatesSection.inert = !classification;
        }
        if (elements.classifyFeaturesSection) {
            elements.classifyFeaturesSection.hidden = !classification;
            elements.classifyFeaturesSection.inert = !classification;
        }
        if (elements.classifyExceptionSection) {
            elements.classifyExceptionSection.hidden = !classification;
            elements.classifyExceptionSection.inert = !classification;
        }
        if (elements.cacheOriginSlot) {
            elements.cacheOriginSlot.hidden = classification;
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
            const radiusValue = String(elements.radius.value || "").trim();
            const radiusText = radiusValue
                ? `半径 ${radiusValue} 格`
                : `半径 ${elements.radius.placeholder || "跟随点位"}`;
            const intervalValue = String(elements.detectionInterval.value || "1").trim() || "1";
            elements.pickupParamsDescription.textContent = `${radiusText} · 每 ${intervalValue} 秒检测`;
        }
        elements.yieldMode.closest(".move-field").hidden = !classification;
        document.querySelector("#pickup-queue-note").hidden = !pickup;
        if (elements.cleanupHost) {
            elements.cleanupHost.hidden = classification;
            elements.cleanupHost.inert = classification;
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
        if (classification) {
            const hasEmptyWarehouse = Boolean(elements.classifyEmptyWarehouse?.value);
            if (classifyEmptyRetain) {
                if (!hasEmptyWarehouse) {
                    classifyEmptyRetain.root.dataset.unavailable = "true";
                    classifyEmptyRetain.root.dataset.enabled = "false";
                    classifyEmptyRetain.toggle.disabled = true;
                    classifyEmptyRetain.limit.disabled = true;
                    const optButton = classifyEmptyRetain.root.querySelector(".settings-option-toggle");
                    if (optButton) {
                        optButton.disabled = true;
                        optButton.setAttribute("aria-expanded", "false");
                    }
                    const chevron = classifyEmptyRetain.root.querySelector(".settings-chevron");
                    if (chevron) chevron.hidden = true;
                    const detail = classifyEmptyRetain.root.querySelector(".settings-detail");
                    if (detail) void window.StowlingSettings.reveal(detail, false);
                    if (classifyEmptyRetain.description) {
                        classifyEmptyRetain.description.textContent = "需先在「坐标」中选择空盒仓库";
                    }
                } else {
                    delete classifyEmptyRetain.root.dataset.unavailable;
                    classifyEmptyRetain.toggle.disabled = false;
                    if (classifyEmptyRetain.description) {
                        classifyEmptyRetain.description.textContent = "来源处最多保留此数量，超出归还空盒仓库。";
                    }
                    classifyEmptyRetain.refresh();
                    classifyEmptyRetain.limit.disabled = !classifyEmptyRetain.toggle.checked;
                }
            }
            const returnToSource = elements.classifyCleanupReturnSource?.checked !== false;
            if (elements.classifyCleanupDestinationWrap) {
                void window.StowlingSettings.reveal(elements.classifyCleanupDestinationWrap, !returnToSource);
            }
            if (elements.classifyCleanupDestination) {
                elements.classifyCleanupDestination.disabled = returnToSource;
                elements.classifyCleanupDestination.required = !returnToSource;
            }
            if (elements.classifyCoordinatesDescription) {
                const coordParts = [];
                const sourceName = selectedLabel(elements.cache);
                coordParts.push(sourceName ? `来源：${sourceName}` : "未选物品来源");
                const targetCount = elements.targets?.selectedOptions?.length || 0;
                const targetNoun = elements.targets?.dataset?.selectionNoun || "分类区";
                coordParts.push(targetCount > 0 ? `${targetCount} 个${targetNoun}` : "未选目标分类区");
                if (hasEmptyWarehouse) coordParts.push("空盒仓");
                const overflowCount = elements.classifyOverflowLocations?.selectedOptions?.length || 0;
                if (overflowCount > 0) coordParts.push(`溢出 ${overflowCount} 处`);
                if (elements.classifyUnclassifiableLocation?.value) coordParts.push("不可分类");
                elements.classifyCoordinatesDescription.textContent = coordParts.join(" · ");
            }
            if (elements.classifyFeaturesDescription) {
                const featureParts = [];
                if (elements.sourceBoxPreprocessing?.checked) featureParts.push("整盒预处理");
                if (hasEmptyWarehouse && classifyEmptyRetain?.toggle?.checked) {
                    const countText = String(classifyEmptyRetain.limit?.value ?? "9").trim() || "0";
                    featureParts.push(`留存 ${countText} 个空盒`);
                }
                if (elements.followUpEnabled?.checked) {
                    featureParts.push(elements.followUp?.value
                        ? `完成后 ${elements.followUpDelay.value} 秒创建任务`
                        : "完成后创建任务");
                }
                elements.classifyFeaturesDescription.textContent = featureParts.length
                    ? featureParts.join(" · ") : "未开启额外功能";
            }
            if (elements.classifyExceptionDescription) {
                const yieldLabel = selectedLabel(elements.yieldMode) || "阶段完成中断";
                const cleanupDestName = selectedLabel(elements.classifyCleanupDestination);
                const cleanupLabel = returnToSource
                    ? "余货送回待分类区"
                    : (cleanupDestName ? `余货送往 ${cleanupDestName}` : "请选择中断存放位置");
                elements.classifyExceptionDescription.textContent = `${yieldLabel} · ${cleanupLabel}`;
            }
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
        elements.cacheLabel.textContent = classification ? "物品来源" : "缓存位置";
        elements.followUpField.hidden = !pickup && !classification;
        elements.followUpDescription.textContent = !elements.followUpEnabled.checked
            ? "不创建任务" : elements.followUp.value
                ? `任务完成 ${elements.followUpDelay.value} 秒后创建`
                : classification ? "请选择整理分类区任务" : "请选择后续任务";
        elements.collectHeader.closest(".auto-config-section").hidden = classification;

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
                || classification && phase === "classification";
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
            elements.draftTitle.textContent);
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
        if (!page.switchDraft(state.dirty)) return;
        state.original = item;
        state.draftRevision = state.revision;
        state.draft = item ? Auto.draftFromTask(item)
            : Auto.newDraft(kind);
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
        classifyCoordinatesSettings?.setExpanded(!item && state.draft.kind === "CLASSIFICATION");
        classifyFeaturesSettings?.setExpanded(false);
        classifyExceptionSettings?.setExpanded(false);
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
        page.changed();
        updateControls();
    });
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
