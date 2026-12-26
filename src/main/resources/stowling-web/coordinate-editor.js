(() => {
    "use strict";

    /** @typedef {{x: number, y: number, z: number}} CoordinateCorner */
    /** @typedef {{first: CoordinateCorner, second: CoordinateCorner}} CoordinateRegion */
    /** @typedef {{name: string, targetType: string, markerId: string,
     * position: CoordinateCorner, itemIds: string, expanded?: boolean}} CategoryItemBinding */
    /** @typedef {{id: string, name?: string, markerRegion: CoordinateRegion,
     * storageRegion: CoordinateRegion, original?: object, optionsEnabled?: boolean,
     * categoryOptions?: CategoryOptions, standingPlan?: object}} CategoryBinding */
    /** @typedef {{scopeMode: string, recognitionMode: string,
     * storageMethod: string, noCacheLocation: string, ignoreSupportBlock: boolean,
     * supportBlock: string, cacheDestination: string, expansionDirection: string,
     * expansionStep: number, bulkStacks: number, bulkPercent?: number|null,
     * arrangement?: string, refillLoose?: boolean, refillLooseFullBoxes?: boolean,
     * perItemLooseStacks?: number, ignoreMarkerPositions: boolean,
     * ignoredMarkerPositions: CoordinateCorner[], ignoreRepeatedBlocks: boolean,
     * multiItemBindingsEnabled: boolean, multiItemBindings: CategoryItemBinding[],
     * unstackableOverflowRef: string}} CategoryOptions */
    /** @typedef {{key: string, select: HTMLSelectElement, wrap: HTMLElement,
     * trigger: HTMLButtonElement, current: HTMLElement, menu: HTMLElement,
     * options: HTMLButtonElement[]}} CategorySelect */
    /** @typedef {{id: string, name: string, kind: string, folderId: string,
     * x?: number, y?: number, z?: number, radius?: number|null, dimension?: string,
     * saved?: boolean, summary?: boolean, storageEnabled?: boolean, storageMode?: string,
     * originalOptions?: CategoryOptions, originalExpansion?: object, lastCheck?: object,
     * scan?: object, setupMode?: string, supportBlockSelection?: object,
     * supportBlockAssignments?: Array<object>, region?: CoordinateRegion,
     * overallRegion?: CoordinateRegion, bindings?: CategoryBinding[],
     * categoryOptions?: CategoryOptions}} Coordinate */

    const S = window.Stowling;
    const Model = window.StowlingCoordinateEditorModel;
    const folders = [];
    const coordinates = [];
    let directory = null;
    let busy = false;
    let dirty = false;
    let projectionRequest = null;

    const state = {
        selectedId: "",
        editorKind: "point"
    };

    // Top library & folder state
    let libraryDrawerOpen = true;
    let activeFolderTab = "all"; // "all" | "ungrouped" | folder.id
    let libraryQuery = "";
    let libraryKindFilter = "all"; // "all" | "category-zone" | "region" | "point"
    let organizeMode = false;
    let checkedIds = new Set();
    let renamingFolderTabId = "";

    // Popover & drag state
    let addMenuOpen = false;
    let folderChipOpen = false;
    let zoneMoreOpen = false;
    let categoryMenuOpen = null;
    let draggedId = "";

    // Auto-save state
    let autoSaveTimer = null;
    let autoSaveInFlight = false;
    let autoSaveQueued = false;
    let saveIndicatorTimer = null;

    const reveals = new WeakMap();
    const bindingOptions = new WeakMap();
    let standingEditor = null;
    let scanEditor = null;
    let supportController = null;
    let nextStepActionType = "";

    const ARRANGEMENT_DESC = {
        none: "按空位自然存放，不额外整理前后顺序",
        "fixed-loose": "前段专留散货配额，盒子从后段起放，中间留空",
        "fixed-box": "前段专留盒子配额，散货从后段起放，中间留空",
        "compact-loose": "散货在前、盒子紧随其后，空位集中在箱尾",
        "compact-box": "盒子在前、散货紧随其后，空位集中在箱尾"
    };

    const LOOSE_3D_SVG = `<svg width="14" height="14" viewBox="0 0 16 16" fill="none" aria-hidden="true">`
        + `<polygon points="8,1.8 14,5.2 8,8.6 2,5.2" fill="var(--coord-loose-light)"/>`
        + `<polygon points="2,5.2 8,8.6 8,14.4 2,11" fill="var(--coord-loose)"/>`
        + `<polygon points="14,5.2 8,8.6 8,14.4 14,11" fill="var(--coord-loose-dark)"/>`
        + `</svg>`;

    const BOX_3D_SVG = `<svg width="14" height="14" viewBox="0 0 16 16" fill="none" aria-hidden="true">`
        + `<rect x="2.5" y="2.5" width="11" height="11" rx="2.2" fill="var(--coord-box)"/>`
        + `<path d="M2.5 5.4 C2.5 3.6 3.6 2.5 5.4 2.5 H10.6 C12.4 2.5 13.5 3.6 13.5 5.4 V7.4 H2.5 Z" fill="var(--coord-box-light)"/>`
        + `<line x1="2.5" y1="7.4" x2="13.5" y2="7.4" stroke="var(--coord-box-dark)" stroke-width="1.2"/>`
        + `<rect x="6.5" y="6.1" width="3" height="2.6" rx="0.6" fill="var(--coord-box-dark)"/>`
        + `</svg>`;

    const FOLDER_ICON_SVG = `<svg class="coord-folder-svg" aria-hidden="true" width="13" height="13" viewBox="0 0 24 24" `
        + `fill="none" stroke="currentColor" stroke-width="1.9" stroke-linecap="round" stroke-linejoin="round">`
        + `<path d="M3 7a2 2 0 0 1 2-2h4l2 2h8a2 2 0 0 1 2 2v8a2 2 0 0 1-2 2H5a2 2 0 0 1-2-2V7Z"/></svg>`;

    const nodes = {
        shell: document.querySelector(".coordinate-shell"),
        // Top library panel
        drawerToggle: document.querySelector("#library-drawer-toggle"),
        drawerBody: document.querySelector("#library-drawer-body"),
        currentDot: document.querySelector("#library-current-dot"),
        currentName: document.querySelector("#library-current-name"),
        currentMeta: document.querySelector("#library-current-meta"),
        toggleCaret: document.querySelector("#library-toggle-caret"),
        search: document.querySelector("#coordinate-search"),
        add: document.querySelector("#add-coordinate"),
        addMenu: document.querySelector("#add-coordinate-menu"),
        addOptions: Array.from(document.querySelectorAll("#add-coordinate-menu [data-add-kind]")),
        folderTabs: document.querySelector("#coordinate-folder-tabs"),
        addFolder: document.querySelector("#add-folder"),
        folderForm: document.querySelector("#folder-form"),
        folderName: document.querySelector("#folder-name"),
        cancelFolder: document.querySelector("#cancel-folder"),
        kindFilterButtons: Array.from(document.querySelectorAll("#coordinate-kind-filter [data-filter-kind]")),
        organizeToggle: document.querySelector("#library-organize-toggle"),
        organizeBar: document.querySelector("#library-organize-bar"),
        organizeMove: document.querySelector("#library-organize-move"),
        organizeFolder: document.querySelector("#library-organize-folder"),
        dragHint: document.querySelector("#library-drag-hint"),
        list: document.querySelector("#coordinate-list"),
        footer: document.querySelector("#library-footer"),

        // Editor shell & header
        editorCard: document.querySelector(".coordinate-editor"),
        empty: document.querySelector("#editor-empty"),
        content: document.querySelector("#editor-content"),
        form: document.querySelector("#coordinate-form"),
        kind: document.querySelector("#coordinate-kind"),
        categorySetupRow: document.querySelector("#category-setup-row"),
        editorKindDot: document.querySelector("#editor-kind-dot"),
        title: document.querySelector("#editor-title"),
        name: document.querySelector("#coordinate-name"),
        folderPicker: document.querySelector("#editor-folder-picker"),
        folderTrigger: document.querySelector("#editor-folder-trigger"),
        folderCurrent: document.querySelector("#editor-folder-current"),
        folderMenu: document.querySelector("#editor-folder-menu"),
        metaPill: document.querySelector("#editor-meta-pill"),
        stageBadge: document.querySelector("#editor-stage-badge"),
        saveIndicator: document.querySelector("#editor-save-indicator"),
        copyPointCoords: document.querySelector("#copy-point-coords"),
        regionReadProjection: document.querySelector("#region-read-projection"),
        duplicate: document.querySelector("#duplicate-coordinate"),
        remove: document.querySelector("#delete-coordinate"),
        overviewRefreshMarkers: document.querySelector("#overview-refresh-markers"),
        zoneMoreWrap: document.querySelector("#zone-more-wrap"),
        zoneMoreTrigger: document.querySelector("#zone-more-trigger"),
        zoneMoreMenu: document.querySelector("#zone-more-menu"),
        zoneMenuDuplicate: document.querySelector("#zone-menu-duplicate"),
        zoneMenuLogs: document.querySelector("#zone-menu-logs"),
        zoneMenuToggleMode: document.querySelector("#zone-menu-toggle-mode"),
        zoneMenuDelete: document.querySelector("#zone-menu-delete"),
        saveBtn: document.querySelector("#save-coordinate-btn"),
        noticeBar: document.querySelector("#editor-notice-bar"),
        nextStepDot: document.querySelector("#editor-next-step-dot"),
        status: document.querySelector("#editor-status"),
        jumpApply: document.querySelector("#editor-jump-apply"),

        // Point section
        pointSection: document.querySelector("#point-section"),
        x: document.querySelector("#coordinate-x"),
        y: document.querySelector("#coordinate-y"),
        z: document.querySelector("#coordinate-z"),
        radius: document.querySelector("#coordinate-radius"),
        radiusDec: document.querySelector("#radius-dec"),
        radiusInc: document.querySelector("#radius-inc"),
        pointOptions: document.querySelector("#point-options"),

        // Region section
        regionFields: document.querySelector("#region-fields"),
        region: {
            first: {
                x: document.querySelector("#region-first-x"),
                y: document.querySelector("#region-first-y"),
                z: document.querySelector("#region-first-z")
            },
            second: {
                x: document.querySelector("#region-second-x"),
                y: document.querySelector("#region-second-y"),
                z: document.querySelector("#region-second-z")
            }
        },
        regionStorageEnabled: document.querySelector("#region-storage-enabled"),
        regionStorageDesc: document.querySelector("#region-storage-desc"),
        regionStorageModeField: document.querySelector("#region-storage-mode-field"),
        regionStorageMode: document.querySelector("#region-storage-mode"),
        regionModeButtons: Array.from(document.querySelectorAll("#region-storage-mode-field [data-region-mode]")),

        // Category zone section
        categoryFields: document.querySelector("#category-zone-fields"),
        storageCards: Array.from(document.querySelectorAll("#storage-method-cards [data-storage-choice]")),
        storageBulkNote: document.querySelector("#storage-bulk-note"),
        scanStorage: document.querySelector("#category-scan-storage"),
        categoryBindings: document.querySelector("#category-bindings"),
        addCategoryBinding: document.querySelector("#add-category-binding"),
        categoryOverall: {
            first: {
                x: document.querySelector("#category-overall-first-x"),
                y: document.querySelector("#category-overall-first-y"),
                z: document.querySelector("#category-overall-first-z")
            },
            second: {
                x: document.querySelector("#category-overall-second-x"),
                y: document.querySelector("#category-overall-second-y"),
                z: document.querySelector("#category-overall-second-z")
            }
        },

        // Scan log modal
        scanLogModal: document.querySelector("#scan-log-modal"),
        scanLogModalClose: document.querySelector("#scan-log-modal-close"),
        scanLogContent: document.querySelector("#scan-log-content")
    };

    // Clone options template BEFORE StowlingCoordinateScan moves global option rows!
    const globalOptionsRoot = document.querySelector(".category-options");
    const bindingOptionsTemplate = globalOptionsRoot.cloneNode(true);
    const globalCategoryContext = createCategoryOptionsContext(globalOptionsRoot);

    /** @returns {boolean} */
    function isReadOnly() {
        return typeof S.authEnabled === "function" && S.authEnabled()
            && typeof S.canEditPage === "function" && !S.canEditPage("coordinates");
    }

    /** @param {string} kind @returns {string} */
    function kindLabel(kind) {
        return {point: "坐标点", region: "区域", "category-zone": "分类区"}[kind] || "坐标点";
    }

    /** @param {string} kind @returns {string} */
    function dotTypeForKind(kind) {
        return kind === "category-zone" ? "zone" : kind === "region" ? "region" : "point";
    }

    /** @returns {string} */
    function nextId() {
        return `coordinate-${Date.now()}-${Math.random().toString(16).slice(2)}`;
    }

    /** @param {string} value @returns {number | null} */
    function integerValue(value) {
        if (!String(value ?? "").trim()) return null;
        const parsed = Number(value);
        return Number.isInteger(parsed) && parsed >= -2147483648 && parsed <= 2147483647
            ? parsed : null;
    }

    /** @returns {CoordinateCorner} */
    function emptyCorner() {
        return {x: 0, y: 64, z: 0};
    }

    /** @returns {CoordinateRegion} */
    function emptyRegion() {
        return {first: emptyCorner(), second: emptyCorner()};
    }

    /** @returns {CategoryBinding} */
    function emptyBinding() {
        return {
            id: nextId(),
            name: "",
            markerRegion: emptyRegion(),
            storageRegion: emptyRegion()
        };
    }

    /** @returns {CategoryOptions} */
    function defaultCategoryOptions() {
        return {
            scopeMode: "single",
            recognitionMode: "auto",
            unstackableOverflowRef: "",
            storageMethod: "bulk",
            noCacheLocation: "inside-box",
            ignoreSupportBlock: false,
            supportBlock: "",
            cacheDestination: "",
            expansionDirection: "AUTO",
            expansionStep: 1,
            bulkStacks: 27,
            bulkPercent: null,
            arrangement: "none",
            refillLoose: false,
            refillLooseFullBoxes: false,
            perItemLooseStacks: 3,
            ignoreMarkerPositions: false,
            ignoredMarkerPositions: [],
            ignoreRepeatedBlocks: false,
            multiItemBindingsEnabled: false,
            multiItemBindings: []
        };
    }

    /** @returns {Coordinate | undefined} */
    function selectedCoordinate() {
        return coordinates.find(item => item.id === state.selectedId);
    }

    /** @param {string} folderId @returns {string} */
    function folderNameById(folderId) {
        if (!folderId) return "未分组";
        return folders.find(f => f.id === folderId)?.name || "未分组";
    }

    /** @param {string} ref @returns {string} */
    function folderNameForRef(ref) {
        const folderId = directory?.catalog?.placements?.[ref];
        return (directory?.catalog?.folders || []).find(f => f.id === folderId)?.name || "未分组";
    }

    /** @param {object} resource @returns {string} */
    function resourceMetaText(resource) {
        if (!resource) return "";
        if (resource.kind === "point" && Number.isFinite(Number(resource.x))
                && Number.isFinite(Number(resource.y)) && Number.isFinite(Number(resource.z))) {
            return `${resource.x}, ${resource.y}, ${resource.z}`;
        }
        if (resource.kind === "region") {
            if (!resource.storageEnabled) return "";
            return ({NORMAL: "散装", BOX_MIXED: "杂盒", BOX_PURE: "纯盒"})[resource.storageMode] || "";
        }
        return "";
    }

    /** @param {Coordinate} item @returns {boolean} */
    function hasAbnormalSlices(item) {
        if (!item || item.kind !== "category-zone") return false;
        if (Number.isInteger(item.lastCheck?.abnormalSlices) && item.lastCheck.abnormalSlices > 0) {
            return true;
        }
        if (Array.isArray(item.scan?.slices) && item.scan.slices.some(s => Boolean(s.reason))) {
            return true;
        }
        return false;
    }

    /** @param {HTMLElement} root @returns {object} */
    function createCategoryOptionsContext(root) {
        const fields = {};
        for (const key of ["scope-mode", "recognition-mode", "storage-method", "no-cache-row",
            "no-cache-location", "ignore-support", "support-expand", "support-block-row",
            "support-block", "bulk-ratio-row", "bulk-stacks", "bulk-percent", "bulk-range",
            "quota-unit", "arrangement-row", "arrangement", "arrangement-desc",
            "quota-summary", "chest-preview", "per-item-row", "per-item-stacks",
            "refill-loose-row", "refill-loose", "refill-full-row", "refill-full",
            "ignore-positions", "positions-expand", "positions-panel", "positions-list",
            "add-position", "multi-bindings", "bindings-expand", "bindings-panel",
            "rules-list", "add-rule", "ignore-repeated", "repeats-expand", "repeats-panel",
            "recognition-expand", "recognition-panel", "recognition-summary",
            "bindings-summary", "unstackable-overflow", "unstackable-overflow-row"]) {
            fields[key] = root.querySelector(`[id$="category-${key}"]`);
        }
        const selects = Array.from(root.querySelectorAll("[data-category-select]"))
            .map(wrap => ({
                key: wrap.dataset.categorySelect,
                select: wrap.querySelector("select"),
                wrap,
                trigger: wrap.querySelector(".category-select-trigger"),
                current: wrap.querySelector(".category-select-current"),
                menu: wrap.querySelector(".category-select-menu"),
                options: Array.from(wrap.querySelectorAll(".category-select-option"))
            }));
        const quotaUnitButtons = Array.from(root.querySelectorAll("[data-quota-unit]"));
        const stepperButtons = Array.from(root.querySelectorAll('[data-step-target="per-item-stacks"]'));
        return {
            root, fields, selects, quotaUnitButtons, stepperButtons,
            supportExpanded: false, positionsExpanded: false, bindingsExpanded: false,
            repeatsExpanded: false, recognitionExpanded: false, ruleSelects: []
        };
    }

    /** @param {HTMLElement} content @param {boolean} expanded
     * @param {boolean} animate @param {string} [kind] @returns {void} */
    function reveal(content, expanded, animate, kind = "panel") {
        if (!content) return;
        if (kind === "panel" && content.classList.contains("category-option-sub")) {
            content.dataset.collapsed = String(!expanded);
            let panel = content.parentElement;
            if (panel && !panel.classList.contains("category-option-reveal")) {
                panel = document.createElement("div");
                panel.className = "category-option-reveal";
                panel.hidden = content.hidden;
                content.before(panel);
                panel.append(content);
                content.hidden = false;
            }
            if (panel) content = panel;
        }
        const previous = reveals.get(content);
        if (previous?.expanded === expanded) return;
        const height = content.hidden ? 0 : content.getBoundingClientRect().height;
        const computed = previous?.animation ? window.getComputedStyle(content) : null;
        const opacity = computed?.opacity ?? (expanded ? 0 : 1);
        const offset = content.dataset.placement === "above"
            ? "translateY(4px)" : "translateY(-4px)";
        const transform = computed?.transform ?? (expanded ? offset : "none");
        previous?.animation?.cancel();
        const current = {expanded, animation: null};
        reveals.set(content, current);
        content.dataset.collapsed = String(!expanded);
        content.inert = !expanded;
        content.hidden = false;
        const reduced = window.matchMedia?.("(prefers-reduced-motion: reduce)")?.matches;
        if (!previous || !animate || reduced || !content.animate) {
            content.hidden = !expanded;
            content.style.overflow = "";
            content.style.minHeight = "";
            return;
        }
        let expandedHeight = 0;
        if (kind === "panel" && expanded) {
            content.style.minHeight = "";
            expandedHeight = content.scrollHeight;
        }
        if (kind === "panel") content.style.minHeight = "0";
        const frames = kind === "menu" ? [
            {opacity, transform},
            {opacity: expanded ? 1 : 0, transform: expanded ? "none" : offset}
        ] : [
            {height: `${height}px`, opacity},
            {height: `${expanded ? expandedHeight : 0}px`, opacity: expanded ? 1 : 0}
        ];
        if (kind === "panel") content.style.overflow = "hidden";
        const animation = content.animate(frames, {
            duration: expanded ? 180 : 140,
            easing: "ease-out"
        });
        current.animation = animation;
        animation.finished.then(() => {
            if (reveals.get(content) !== current) return;
            content.hidden = !expanded;
            content.style.overflow = "";
            content.style.minHeight = "";
            current.animation = null;
        }).catch(() => {});
    }

    /** @param {string} text @param {string} [tone] @param {boolean} [autoClear] */
    function setSaveIndicator(text, tone = "", autoClear = false) {
        if (!nodes.saveIndicator) return;
        if (saveIndicatorTimer) {
            clearTimeout(saveIndicatorTimer);
            saveIndicatorTimer = null;
        }
        nodes.saveIndicator.textContent = text;
        if (tone) nodes.saveIndicator.dataset.tone = tone;
        else delete nodes.saveIndicator.dataset.tone;
        if (autoClear && text) {
            saveIndicatorTimer = setTimeout(() => {
                if (nodes.saveIndicator.textContent === text) {
                    nodes.saveIndicator.textContent = "";
                    delete nodes.saveIndicator.dataset.tone;
                }
            }, 3200);
        }
    }

    let toastTimer = null;

    /** @param {string} message @param {string} [tone] */
    function showToast(message, tone = "error") {
        const text = String(message || "").trim();
        const region = document.querySelector("#toast-region");
        if (!text || !region) return;
        region.replaceChildren();
        const toast = document.createElement("div");
        toast.className = `toast${tone ? " " + tone : ""}`;
        toast.setAttribute("role", tone === "error" ? "alert" : "status");
        const msg = document.createElement("span");
        msg.className = "toast-message";
        msg.textContent = text;
        const closeBtn = document.createElement("button");
        closeBtn.type = "button";
        closeBtn.className = "toast-close";
        closeBtn.setAttribute("aria-label", "关闭提示");
        closeBtn.textContent = "×";
        closeBtn.addEventListener("click", () => toast.remove());
        toast.append(msg, closeBtn);
        region.append(toast);
        if (toastTimer) window.clearTimeout(toastTimer);
        toastTimer = window.setTimeout(() => {
            if (toast.isConnected) toast.remove();
            toastTimer = null;
        }, tone === "error" ? 6500 : 3200);
    }

    /** @param {HTMLElement|null} el */
    function pulseErrorHighlight(el) {
        if (!el || !el.isConnected) return;
        el.classList.remove("coord-error-highlight");
        void el.offsetWidth;
        el.classList.add("coord-error-highlight");
        window.setTimeout(() => el.classList.remove("coord-error-highlight"), 2400);
    }

    /** @param {string} message @returns {{element: HTMLElement|null, tab?: string, canvasMode?: string, expandOverall?: boolean, expandDetails?: boolean, expandAdvanced?: boolean}} */
    function inferErrorLocation(message) {
        const text = String(message || "");
        const isZone = state.editorKind === "category-zone";
        if (text.includes("名称") && !text.includes("文件夹")) return {element: nodes.name};
        if (text.includes("文件夹名称")) {
            return {element: document.querySelector("#folder-rename-input, #library-inline-folder-input")};
        }
        if (state.editorKind === "point") {
            if (text.includes("半径")) return {element: nodes.radius};
            if (text.includes("坐标")) return {element: nodes.x};
        }
        if (state.editorKind === "region") {
            if (text.includes("坐标") || text.includes("角点") || text.includes("投影")) {
                return {element: nodes.region.first.x};
            }
        }
        if (!isZone) return {element: nodes.noticeBar || nodes.status};
        if (text.includes("散货占比") || text.includes("散货比例")) {
            return {element: globalCategoryContext?.fields["bulk-stacks"] || document.querySelector("#category-bulk-ratio-row"), tab: "storage"};
        }
        if (text.includes("每种物品保留")) {
            return {element: globalCategoryContext?.fields["per-item-stacks"] || document.querySelector("#category-per-item-row"), tab: "storage"};
        }
        if (text.includes("缓存") || text.includes("不满盒")) {
            return {element: document.querySelector("#category-no-cache-row"), tab: "storage"};
        }
        if (text.includes("不可堆叠") || text.includes("不可分类")) {
            return {element: document.querySelector("#category-unstackable-overflow-row"), tab: "rules"};
        }
        if (text.includes("支撑方块")) {
            const legacy = document.querySelector("#category-support-block");
            const supportAdd = document.querySelector("#support-custom-input");
            if (text.includes("中文名") && supportAdd) return {element: supportAdd, tab: "rules"};
            if (legacy && globalCategoryContext?.fields["ignore-support"]?.checked) {
                return {element: legacy, tab: "rules", expandAdvanced: true};
            }
            return {element: document.querySelector("#support-blocks-section"), tab: "rules"};
        }
        if (text.includes("物品绑定") || text.includes("额外接收") || text.includes("识别物 ID")) {
            return {element: document.querySelector("#classification-bindings-card"), tab: "rules"};
        }
        if (text.includes("排除位置") || text.includes("排除标记") || text.includes("排除坐标")) {
            return {element: document.querySelector("#classification-positions-card"), tab: "rules"};
        }
        if (text.includes("总选区") || text.includes("投影")) {
            return {element: nodes.categoryOverall.first.x, tab: "slice", expandOverall: true};
        }
        if (text.includes("识别区") || text.includes("储存区")) {
            if (scanEditor?.getSetupMode?.() === "scan") {
                return {element: document.querySelector("#category-scan-map"), tab: "slice", canvasMode: "areas"};
            }
            return {element: document.querySelector("#category-bindings"), tab: "slice", expandDetails: true};
        }
        if (text.includes("站位") || text.includes("站立位置")) {
            if (scanEditor?.getSetupMode?.() === "scan") {
                return {element: document.querySelector("#category-scan-map"), tab: "slice", canvasMode: "stations"};
            }
            return {element: document.querySelector("#category-details"), tab: "slice", expandDetails: true};
        }
        if (text.includes("放盒")) {
            return {element: document.querySelector("#category-scan-map"), tab: "slice", canvasMode: "box"};
        }
        if (text.includes("确认当前单片") || text.includes("确认单片") || text.includes("确认母版")) {
            return {element: document.querySelector("#category-scan-apply"), tab: "slice"};
        }
        if (text.includes("扫描") || text.includes("核对") || text.includes("切片")
                || text.includes("母版") || text.includes("方块") || text.includes("容器")) {
            const res = document.querySelector("#category-scan-results");
            const target = res && res.children.length ? res : document.querySelector("#category-scan-status");
            return {element: target || document.querySelector("#category-scan-panel"), tab: "slice"};
        }
        return {element: nodes.noticeBar || nodes.status};
    }

    /** @param {HTMLElement|object|string|null} targetHint @param {string} message */
    function revealAndFocusError(targetHint, message) {
        let spec = null;
        if (targetHint instanceof HTMLElement) {
            spec = {element: targetHint};
        } else if (targetHint && typeof targetHint === "object") {
            spec = {...targetHint};
        } else {
            spec = inferErrorLocation(typeof targetHint === "string" ? targetHint : message);
        }
        let el = spec?.element || null;
        if (el instanceof HTMLElement) {
            const tabPanel = el.closest("[data-zone-panel]");
            if (tabPanel?.dataset.zonePanel) spec.tab = spec.tab || tabPanel.dataset.zonePanel;
            if (el.closest("#overall-corners-editor")) spec.expandOverall = true;
            if (el.closest("#category-details")) spec.expandDetails = true;
            if (el.closest("#classification-advanced-panel")) spec.expandAdvanced = true;
            const ruleItem = el.closest(".category-rule-item");
            if (ruleItem && ruleItem.dataset.expanded !== "true") {
                setItemBindingOpen(ruleItem, true, false);
            }
            const subPanel = el.closest(".category-option-sub[data-collapsed='true']");
            if (subPanel) {
                if (subPanel.id === "category-positions-panel") {
                    globalCategoryContext.positionsExpanded = true;
                    updateCustomRuleState(globalCategoryContext, false);
                } else if (subPanel.id === "category-bindings-panel") {
                    globalCategoryContext.bindingsExpanded = true;
                    updateCustomRuleState(globalCategoryContext, false);
                } else if (subPanel.id === "category-support-block-row") {
                    globalCategoryContext.supportExpanded = true;
                    updateCategoryOptionState(globalCategoryContext, false);
                }
            }
            const supportAddPanel = el.closest("#support-add-panel");
            if (supportAddPanel && supportAddPanel.hidden) {
                document.querySelector("#support-add-toggle")?.click();
            }
        }
        if (state.editorKind === "category-zone" && scanEditor) {
            if (spec.tab) scanEditor.setTab?.(spec.tab);
            if (spec.expandOverall) scanEditor.setOverallOpen?.(true);
            if (spec.expandDetails) scanEditor.setDetailsExpanded?.(true);
            if (spec.expandAdvanced) scanEditor.setAdvancedOpen?.(true);
            if (spec.canvasMode) scanEditor.setCanvasMode?.(spec.canvasMode);
        }
        if (!el || !el.isConnected) return;
        window.requestAnimationFrame(() => {
            if (!el.isConnected) return;
            const focusTarget = el.matches("input, textarea, select, button") && !el.disabled && !el.hidden
                ? el
                : el.querySelector("input:not([disabled]):not([hidden]):not([type='hidden']), textarea:not([disabled]):not([hidden]), select:not([disabled]):not([hidden])");
            const scrollTarget = el.hidden && el.parentElement ? el.parentElement : el;
            scrollTarget.scrollIntoView?.({behavior: "smooth", block: "center"});
            pulseErrorHighlight(scrollTarget);
            if (focusTarget && typeof focusTarget.focus === "function") {
                focusTarget.focus({preventScroll: true});
            }
        });
    }

    /** @param {string} message @param {string} [tone] @param {boolean} [scanBlocked] @param {HTMLElement|object|null} [errorTarget] */
    function setStatus(message, tone = "", scanBlocked = false, errorTarget = null) {
        const text = String(message || "").trim();
        if (nodes.status) {
            nodes.status.textContent = text;
            if (tone) nodes.status.dataset.tone = tone;
            else delete nodes.status.dataset.tone;
            if (scanBlocked) nodes.status.dataset.scanBlocked = "true";
            else delete nodes.status.dataset.scanBlocked;
        }
        if (nodes.noticeBar) {
            const showBar = Boolean(text && (tone === "error" || tone === "pending"
                || tone === "stale" || scanBlocked || !selectedCoordinate()?.saved));
            nodes.noticeBar.hidden = !showBar;
            if (tone) nodes.noticeBar.dataset.tone = tone;
            else delete nodes.noticeBar.dataset.tone;
        }
        if (text && (tone === "success" || tone === "")) {
            setSaveIndicator(text, "", true);
        } else if (text && tone === "error") {
            setSaveIndicator(text, "error", false);
            showToast(text, "error");
            revealAndFocusError(errorTarget, text);
        }
    }

    /** @param {boolean} open */
    function setAddMenuOpen(open) {
        addMenuOpen = Boolean(open) && !isReadOnly();
        if (nodes.addMenu) nodes.addMenu.hidden = !addMenuOpen;
        nodes.add?.setAttribute("aria-expanded", String(addMenuOpen));
    }

    /** @param {boolean} open */
    function setFolderChipOpen(open) {
        folderChipOpen = Boolean(open) && !isReadOnly();
        if (folderChipOpen) renderFolderChipMenu();
        if (nodes.folderMenu) nodes.folderMenu.hidden = !folderChipOpen;
        nodes.folderTrigger?.setAttribute("aria-expanded", String(folderChipOpen));
    }

    /** @param {boolean} open */
    function setZoneMoreOpen(open) {
        zoneMoreOpen = Boolean(open) && !isReadOnly();
        if (zoneMoreOpen && nodes.zoneMenuToggleMode && scanEditor) {
            nodes.zoneMenuToggleMode.textContent = scanEditor.getSetupMode() === "scan"
                ? "切换为手动配置" : "切换为扫描生成";
        }
        if (nodes.zoneMoreMenu) nodes.zoneMoreMenu.hidden = !zoneMoreOpen;
        nodes.zoneMoreTrigger?.setAttribute("aria-expanded", String(zoneMoreOpen));
    }

    function closeAllPopovers() {
        if (addMenuOpen) setAddMenuOpen(false);
        if (folderChipOpen) setFolderChipOpen(false);
        if (zoneMoreOpen) setZoneMoreOpen(false);
        if (categoryMenuOpen) setCategoryMenuOpen(categoryMenuOpen, false, false, false);
    }

    // ==================== 无浮层内嵌胶囊抽屉 & 通用自定义下拉 ====================
    /** @param {CategorySelect} control @returns {boolean} */
    function isLocationCategorySelect(control) {
        return control?.key === "unstackableOverflowRef" || control?.key === "noCacheLocation";
    }

    /** @param {CategorySelect} control @returns {void} */
    function ensureCategoryLocationDrawer(control) {
        if (control.drawer) return;
        const drawer = document.createElement("div");
        drawer.className = "coord-inline-drawer";
        drawer.hidden = true;
        drawer.inert = true;

        const drawerBar = document.createElement("div");
        drawerBar.className = "coord-drawer-bar";
        const filterStrip = document.createElement("div");
        filterStrip.className = "coord-filter-strip";
        const searchInput = document.createElement("input");
        searchInput.type = "search";
        searchInput.className = "coord-drawer-search";
        searchInput.placeholder = "筛选坐标…";
        searchInput.setAttribute("aria-label", "筛选坐标");
        searchInput.autocomplete = "off";
        searchInput.spellcheck = false;
        searchInput.dataset.supportUiOnly = "true";
        drawerBar.append(filterStrip, searchInput);

        const drawerGroups = document.createElement("div");
        drawerGroups.className = "coord-drawer-groups";
        drawerGroups.setAttribute("role", "listbox");

        const drawerFoot = document.createElement("div");
        drawerFoot.className = "coord-drawer-foot";
        const drawerStatus = document.createElement("span");
        drawerStatus.className = "coord-drawer-status";
        drawerStatus.textContent = "点选胶囊立即生效";
        const drawerClose = document.createElement("button");
        drawerClose.type = "button";
        drawerClose.className = "coord-drawer-close";
        drawerClose.textContent = "收起";
        drawerFoot.append(drawerStatus, drawerClose);
        drawer.append(drawerBar, drawerGroups, drawerFoot);

        control.drawer = drawer;
        control.drawerBar = drawerBar;
        control.filterStrip = filterStrip;
        control.searchInput = searchInput;
        control.drawerGroups = drawerGroups;
        control.drawerQuery = "";
        control.drawerType = "all";

        searchInput.addEventListener("input", event => {
            event.stopPropagation();
            control.drawerQuery = searchInput.value;
            renderCategoryLocationDrawer(control);
        });
        searchInput.addEventListener("change", event => event.stopPropagation());
        drawerClose.addEventListener("click", () => setCategoryMenuOpen(control, false, true));
        drawer.addEventListener("keydown", event => {
            if (event.key === "Escape") {
                event.preventDefault();
                setCategoryMenuOpen(control, false, true);
            }
        });
    }

    /** @param {CategorySelect} control @returns {void} */
    function renderCategoryLocationDrawer(control) {
        ensureCategoryLocationDrawer(control);
        const allOptions = Array.from(control.select.options);
        const defaultOption = allOptions.find(opt => !opt.value || opt.value === "inside-box") || null;
        const realOptions = allOptions.filter(opt => opt !== defaultOption && Boolean(opt.value));

        const presentTypes = ["point", "region"].filter(t =>
            realOptions.some(opt => opt.dataset.resourceType === t));
        if (control.drawerType !== "all" && !presentTypes.includes(control.drawerType)) {
            control.drawerType = "all";
        }

        control.filterStrip.replaceChildren();
        if (presentTypes.length > 1) {
            control.filterStrip.hidden = false;
            const addChip = (value, label, dotType) => {
                const chip = document.createElement("button");
                chip.type = "button";
                chip.className = "coord-filter-chip";
                chip.setAttribute("aria-pressed", String(control.drawerType === value));
                if (dotType) {
                    const dot = document.createElement("span");
                    dot.className = "coord-dot";
                    dot.dataset.type = dotType;
                    dot.setAttribute("aria-hidden", "true");
                    chip.append(dot);
                }
                chip.append(document.createTextNode(label));
                chip.addEventListener("click", () => {
                    control.drawerType = value;
                    renderCategoryLocationDrawer(control);
                });
                control.filterStrip.append(chip);
            };
            addChip("all", "全部", "");
            addChip("point", "坐标点", "point");
            addChip("region", "区域", "region");
        } else {
            control.filterStrip.hidden = true;
        }

        if (control.searchInput.value !== control.drawerQuery) {
            control.searchInput.value = control.drawerQuery;
        }
        control.drawerBar.hidden = realOptions.length === 0 && !control.drawerQuery;

        const query = control.drawerQuery.trim().toLowerCase();
        const sections = [];

        const makePill = (option, isDefault = false) => {
            const pill = document.createElement("button");
            pill.type = "button";
            pill.className = isDefault ? "coord-pill is-none" : "coord-pill";
            pill.setAttribute("role", "option");
            pill.setAttribute("aria-selected", String(control.select.value === option.value));
            pill.dataset.categoryValue = option.value;
            if (!isDefault && option.dataset.resourceType) {
                const dot = document.createElement("span");
                dot.className = "coord-dot";
                dot.dataset.type = option.dataset.resourceType;
                dot.setAttribute("aria-hidden", "true");
                pill.append(dot);
            }
            const nameSpan = document.createElement("span");
            nameSpan.className = "coord-pill-name";
            nameSpan.textContent = option.dataset.cleanLabel || option.textContent;
            pill.append(nameSpan);
            if (!isDefault && option.dataset.resourceMeta) {
                const metaSpan = document.createElement("span");
                metaSpan.className = "coord-pill-meta";
                metaSpan.textContent = option.dataset.resourceMeta;
                pill.append(metaSpan);
            }
            pill.addEventListener("click", () => selectCategoryOption(control, option.value));
            return pill;
        };

        if (defaultOption && !query && control.drawerType === "all") {
            const noneCloud = document.createElement("div");
            noneCloud.className = "coord-pill-cloud coord-none-cloud";
            noneCloud.append(makePill(defaultOption, true));
            sections.push(noneCloud);
        }

        const groups = new Map();
        for (const opt of realOptions) {
            const type = opt.dataset.resourceType || "";
            if (control.drawerType !== "all" && type !== control.drawerType) continue;
            const label = opt.dataset.cleanLabel || opt.textContent || "";
            const folder = opt.dataset.resourceFolder || "未分组";
            const meta = opt.dataset.resourceMeta || "";
            if (query) {
                const hay = `${label} ${folder} ${meta} ${type === "point" ? "坐标点" : "区域"}`.toLowerCase();
                if (!hay.includes(query)) continue;
            }
            if (!groups.has(folder)) groups.set(folder, []);
            groups.get(folder).push(opt);
        }

        const folderKeys = Array.from(groups.keys()).sort((a, b) => {
            if (a === "未分组") return 1;
            if (b === "未分组") return -1;
            return 0;
        });
        const showHeadings = folderKeys.length > 1 || (folderKeys.length === 1 && folderKeys[0] !== "未分组");
        for (const folder of folderKeys) {
            const groupWrap = document.createElement("div");
            groupWrap.className = "coord-pill-group";
            if (showHeadings) {
                const heading = document.createElement("div");
                heading.className = "coord-group-heading";
                heading.textContent = folder;
                groupWrap.append(heading);
            }
            const cloud = document.createElement("div");
            cloud.className = "coord-pill-cloud";
            for (const opt of groups.get(folder)) cloud.append(makePill(opt, false));
            groupWrap.append(cloud);
            sections.push(groupWrap);
        }

        if (!sections.length) {
            const empty = document.createElement("p");
            empty.className = "task-select-empty";
            empty.textContent = query ? "没有找到匹配的坐标，换个关键词试试。" : "暂无可选的坐标点或区域。";
            sections.push(empty);
        }
        control.drawerGroups.replaceChildren(...sections);
    }

    /** @param {CategorySelect} control @returns {void} */
    function syncCategorySelect(control) {
        if (!control?.select || !control.current) return;
        const selected = Array.from(control.select.selectedOptions);
        if (isLocationCategorySelect(control)) {
            const opt = selected[0];
            control.current.replaceChildren();
            const isDefault = !opt || !opt.value || opt.value === "inside-box";
            if (!isDefault && opt.dataset.resourceType) {
                const dot = document.createElement("span");
                dot.className = "coord-dot";
                dot.dataset.type = opt.dataset.resourceType;
                dot.setAttribute("aria-hidden", "true");
                control.current.append(dot);
            }
            const labelSpan = document.createElement("span");
            labelSpan.className = isDefault ? "coord-current-text is-placeholder" : "coord-current-text";
            labelSpan.textContent = opt ? (opt.dataset.cleanLabel || opt.textContent) : "";
            control.current.append(labelSpan);
            control.trigger?.classList.add("is-coord-trigger");
        } else {
            control.current.textContent = control.select.multiple
                ? selected.length > 2 ? `已选 ${selected.length} 个区域`
                    : selected.map(option => option.textContent).join("、") || "请选择识别区与储存区"
                : selected[0]?.textContent || "";
        }
        if (control.trigger) control.trigger.disabled = control.select.disabled;
        control.options.forEach(option => {
            const active = selected.some(value => value.value === option.dataset.categoryValue);
            option.setAttribute("aria-selected", String(active));
            option.tabIndex = active ? 0 : -1;
        });
        if (isLocationCategorySelect(control) && categoryMenuOpen === control) {
            renderCategoryLocationDrawer(control);
        }
    }

    /** @param {CategorySelect} control @param {boolean} open
     * @param {boolean} [focus] @param {boolean} [animate] @returns {void} */
    function setCategoryMenuOpen(control, open, focus = false, animate = true) {
        if (!control) return;
        if (open && categoryMenuOpen && categoryMenuOpen !== control) {
            setCategoryMenuOpen(categoryMenuOpen, false, false, false);
        }
        categoryMenuOpen = open ? control : categoryMenuOpen;
        const optionRow = control.wrap.closest(".category-option-row, .category-option-sub, .coord-arrangement-row");
        if (open) optionRow?.setAttribute("data-menu-open", "true");
        else optionRow?.removeAttribute("data-menu-open");

        if (isLocationCategorySelect(control)) {
            ensureCategoryLocationDrawer(control);
            if (control.menu) control.menu.hidden = true;
            if (open) {
                control.drawerQuery = "";
                control.drawerType = "all";
                const anchor = optionRow?.closest(".category-option-reveal") || optionRow;
                if (anchor && anchor.parentElement && anchor.nextElementSibling !== control.drawer) {
                    anchor.after(control.drawer);
                }
                renderCategoryLocationDrawer(control);
                control.drawer.hidden = false;
                control.drawer.inert = false;
                control.trigger?.setAttribute("aria-expanded", "true");
            } else {
                control.drawer.hidden = true;
                control.drawer.inert = true;
                control.trigger?.setAttribute("aria-expanded", "false");
            }
            if (!open && categoryMenuOpen === control) categoryMenuOpen = null;
            if (focus) {
                if (open) {
                    (control.drawer.querySelector('.coord-pill[aria-selected="true"]')
                        || control.drawer.querySelector(".coord-pill"))?.focus();
                } else {
                    control.trigger?.focus();
                }
            }
            return;
        }

        if (open && control.menu && control.trigger) {
            control.menu.hidden = false;
            const bounds = control.trigger.getBoundingClientRect();
            const height = control.menu.scrollHeight;
            const below = window.innerHeight - bounds.bottom - 12;
            control.menu.dataset.placement = below < height && bounds.top > height + 12
                ? "above" : "below";
        }
        control.trigger?.setAttribute("aria-expanded", String(open));
        if (control.menu) reveal(control.menu, open, animate, "menu");
        if (!open && categoryMenuOpen === control) categoryMenuOpen = null;
        if (!focus) return;
        if (open) {
            (control.options.find(option => option.dataset.categoryValue === control.select.value)
                || control.options[0])?.focus();
        } else {
            control.trigger?.focus();
        }
    }

    /** @param {CategorySelect} control @param {string} value @returns {void} */
    function selectCategoryOption(control, value) {
        if (!control.options.some(option => option.dataset.categoryValue === value)) return;
        control.changedValue = value;
        if (control.select.multiple) {
            const option = Array.from(control.select.options).find(opt => opt.value === value);
            if (option) option.selected = !option.selected;
        } else {
            control.select.value = value;
        }
        syncCategorySelect(control);
        control.select.dispatchEvent(new Event("change", {bubbles: true}));
        if (!control.select.multiple) setCategoryMenuOpen(control, false, true);
    }

    /** @param {CategorySelect} control @param {() => void} onChange @returns {void} */
    function bindCategorySelect(control, onChange) {
        if (!control?.trigger || !control.menu || !control.select) return;
        control.trigger.addEventListener("click", () => {
            const open = control.trigger.getAttribute("aria-expanded") === "true";
            setCategoryMenuOpen(control, !open);
        });
        control.trigger.addEventListener("keydown", event => {
            if (!["ArrowDown", "ArrowUp", "Enter", " "].includes(event.key)) return;
            event.preventDefault();
            setCategoryMenuOpen(control, true, true);
        });
        control.menu.addEventListener("click", event => {
            const option = event.target.closest("[data-category-value]");
            if (option) selectCategoryOption(control, option.dataset.categoryValue);
        });
        control.menu.addEventListener("keydown", event => {
            if (event.key === "Escape") {
                event.preventDefault();
                setCategoryMenuOpen(control, false, true);
                return;
            }
            if (event.key === "Tab") {
                setCategoryMenuOpen(control, false);
                return;
            }
            if (event.key === "Enter" || event.key === " ") {
                event.preventDefault();
                const option = /** @type {HTMLButtonElement} */ (document.activeElement);
                if (option?.dataset?.categoryValue !== undefined) {
                    selectCategoryOption(control, option.dataset.categoryValue);
                }
                return;
            }
            if (!["ArrowDown", "ArrowUp", "Home", "End"].includes(event.key)) return;
            event.preventDefault();
            let index = control.options.indexOf(document.activeElement);
            if (event.key === "Home") index = 0;
            if (event.key === "End") index = control.options.length - 1;
            if (event.key === "ArrowDown") index = (index + 1) % control.options.length;
            if (event.key === "ArrowUp") index = (index - 1 + control.options.length) % control.options.length;
            control.options[index]?.focus();
        });
        control.select.addEventListener("change", () => {
            syncCategorySelect(control);
            onChange();
        });
    }

    // ==================== 54 格暖箱金 3D 图标双箱预览 ====================
    /** @param {Object<string, HTMLElement>} fields */
    function showArrangement(fields) {
        const order = fields["arrangement"]?.value || "none";
        const byPercent = fields["quota-unit"]?.value === "percent";
        const amount = byPercent
            ? (fields["bulk-percent"]?.valueAsNumber ?? 50)
            : (fields["bulk-stacks"]?.valueAsNumber ?? 27);
        const safeAmount = Number.isFinite(amount) ? amount : (byPercent ? 50 : 27);
        const reserve = Math.min(54, Math.max(0, Math.floor(byPercent ? safeAmount * 54 / 100 : safeAmount)));
        const boxQuota = 54 - reserve;

        if (fields["bulk-range"]) {
            fields["bulk-range"].max = byPercent ? "100" : "54";
            fields["bulk-range"].value = String(Math.max(0, Math.min(byPercent ? 100 : 54, Math.round(safeAmount))));
        }
        if (fields["arrangement-desc"]) {
            fields["arrangement-desc"].textContent = ARRANGEMENT_DESC[order] || ARRANGEMENT_DESC.none;
        }
        if (fields["quota-summary"]) {
            fields["quota-summary"].innerHTML =
                `<span class="chest-preview-legend">`
                + `<span class="chest-preview-legend-item">${LOOSE_3D_SVG}<span>散货 ${reserve}</span></span>`
                + `<span class="chest-preview-legend-item">${BOX_3D_SVG}<span>盒子 ${boxQuota}</span></span>`
                + `</span>`;
        }

        const preview = fields["chest-preview"];
        if (!preview) return;
        preview.hidden = false;

        /** @type {Array<""|"loose"|"box">} */
        const slots = new Array(54).fill("");
        if (order === "none") {
            for (let i = 0; i < reserve; i++) slots[i] = "loose";
            for (let i = reserve; i < 54; i++) slots[i] = "box";
        } else {
            const boxesFirst = order.endsWith("-box");
            const looseUsed = reserve > 0 ? Math.max(1, Math.round(reserve * 0.65)) : 0;
            const boxUsed = boxQuota > 0 ? Math.max(1, Math.round(boxQuota * 0.45)) : 0;
            if (order.startsWith("fixed")) {
                if (boxesFirst) {
                    for (let i = 0; i < Math.min(boxQuota, boxUsed); i++) slots[i] = "box";
                    for (let i = 0; i < Math.min(reserve, looseUsed); i++) slots[boxQuota + i] = "loose";
                } else {
                    for (let i = 0; i < Math.min(reserve, looseUsed); i++) slots[i] = "loose";
                    for (let i = 0; i < Math.min(boxQuota, boxUsed); i++) slots[reserve + i] = "box";
                }
            } else {
                // compact
                let cursor = 0;
                const seq = boxesFirst
                    ? [["box", boxUsed], ["loose", looseUsed]]
                    : [["loose", looseUsed], ["box", boxUsed]];
                for (const [kind, count] of seq) {
                    for (let i = 0; i < count && cursor < 54; i++, cursor++) {
                        slots[cursor] = kind;
                    }
                }
            }
        }

        const upper = document.createElement("div");
        upper.className = "chest-preview-half";
        const divider = document.createElement("div");
        divider.className = "chest-preview-divider";
        const lower = document.createElement("div");
        lower.className = "chest-preview-half";

        for (let i = 0; i < 54; i++) {
            const cell = document.createElement("div");
            cell.className = "chest-preview-slot";
            if (slots[i] === "loose") {
                cell.classList.add("is-loose");
                cell.innerHTML = LOOSE_3D_SVG;
            } else if (slots[i] === "box") {
                cell.classList.add("is-box");
                cell.innerHTML = BOX_3D_SVG;
            }
            (i < 27 ? upper : lower).append(cell);
        }
        preview.replaceChildren(upper, divider, lower);
    }

    /** Sync dynamic first-visible markers so pure-box mode has NO top border above cache row */
    function syncStorageParamBorders() {
        const container = nodes.scanStorage;
        if (!container) return;
        const method = globalCategoryContext.fields["storage-method"]?.value || "bulk";
        container.dataset.empty = String(method === "bulk");
        let foundFirst = false;
        for (const child of Array.from(container.children)) {
            if (child.classList.contains("coord-inline-drawer")) continue;
            child.removeAttribute("data-first-visible");
            const inner = child.classList.contains("category-option-reveal")
                ? child.firstElementChild : child;
            inner?.removeAttribute?.("data-first-visible");
            const isHidden = child.hidden || child.dataset.collapsed === "true" || child.inert;
            if (!isHidden && !foundFirst) {
                foundFirst = true;
                child.dataset.firstVisible = "true";
                if (inner) inner.dataset.firstVisible = "true";
            }
        }
    }

    /** @param {CategoryOptions} options @param {object} [context] */
    function writeCategoryOptions(options, context = globalCategoryContext) {
        const values = {...defaultCategoryOptions(), ...options};
        values.bulkStacks = options.bulkStacks ?? 27;
        values.perItemLooseStacks = options.perItemLooseStacks ?? 3;
        context.values = values;
        populateCacheOptions(context);
        populateUnstackableOverflow(context, values.unstackableOverflowRef || "");
        const fields = context.fields;
        fields["scope-mode"].value = values.scopeMode;
        fields["recognition-mode"].value = values.recognitionMode;
        fields["unstackable-overflow"].value = values.unstackableOverflowRef || "";
        fields["storage-method"].value = values.storageMethod;
        fields["per-item-stacks"].value = String(values.perItemLooseStacks);
        fields["no-cache-location"].value = values.noCacheLocation === "specified"
            ? values.cacheDestination : "inside-box";
        fields["ignore-support"].checked = values.ignoreSupportBlock;
        fields["support-block"].value = values.supportBlock;
        fields["bulk-stacks"].value = String(values.bulkStacks);
        fields["quota-unit"].value = values.bulkPercent == null ? "slots" : "percent";
        fields["bulk-percent"].value = String(values.bulkPercent ?? 50);
        fields["arrangement"].value = values.arrangement || "none";
        fields["refill-loose"].checked = Boolean(values.refillLoose);
        fields["refill-full"].checked = Boolean(values.refillLooseFullBoxes);
        context.supportExpanded = values.ignoreSupportBlock;
        fields["ignore-positions"].checked = values.ignoreMarkerPositions;
        fields["ignore-repeated"].checked = values.ignoreRepeatedBlocks;
        fields["multi-bindings"].checked = values.multiItemBindingsEnabled;
        fields["positions-list"].replaceChildren();
        fields["rules-list"].replaceChildren();
        context.ruleSelects = [];
        values.ignoredMarkerPositions.forEach(position => appendExcludedPosition(context, position));
        values.multiItemBindings.forEach(rule => appendItemBinding(context, rule));
        context.positionsExpanded = values.ignoreMarkerPositions;
        context.bindingsExpanded = false;
        context.repeatsExpanded = false;
        context.recognitionExpanded = false;
        updateCategoryOptionState(context, false);
    }

    /** @param {object} [context] @returns {CategoryOptions} */
    function readCategoryOptions(context = globalCategoryContext) {
        const fields = context.fields;
        return {
            ...context.values,
            scopeMode: fields["scope-mode"].value,
            recognitionMode: fields["recognition-mode"].value,
            unstackableOverflowRef: fields["unstackable-overflow"].value,
            storageMethod: fields["storage-method"].value,
            perItemLooseStacks: fields["per-item-stacks"].valueAsNumber,
            noCacheLocation: fields["no-cache-location"].value === "inside-box"
                ? "inside-box" : "specified",
            cacheDestination: fields["no-cache-location"].value === "inside-box"
                ? "" : fields["no-cache-location"].value,
            ignoreSupportBlock: fields["ignore-support"].checked,
            supportBlock: fields["support-block"].value,
            ignoreMarkerPositions: fields["ignore-positions"].checked,
            ignoreRepeatedBlocks: fields["ignore-repeated"].checked,
            ignoredMarkerPositions: Array.from(fields["positions-list"].children, readRulePosition),
            multiItemBindingsEnabled: fields["multi-bindings"].checked,
            multiItemBindings: Array.from(fields["rules-list"].children, readItemBinding),
            bulkStacks: fields["bulk-stacks"].valueAsNumber,
            bulkPercent: fields["quota-unit"].value === "percent" ? fields["bulk-percent"].valueAsNumber : null,
            arrangement: fields["arrangement"].value,
            refillLoose: fields["refill-loose"].checked,
            refillLooseFullBoxes: fields["refill-full"].checked
        };
    }

    /** @param {object} [context] @param {boolean} [animate] */
    function updateCategoryOptionState(context = globalCategoryContext, animate = true) {
        const fields = context.fields;
        const perItemSelected = fields["storage-method"].value === "per-item";
        fields["per-item-stacks"].disabled = !perItemSelected || context.active === false;
        reveal(fields["per-item-row"], perItemSelected, animate);

        const mixedStorage = fields["storage-method"].value === "mixed";
        const percent = fields["quota-unit"].value === "percent";
        const off = !mixedStorage || context.active === false;
        fields["bulk-stacks"].hidden = percent;
        fields["bulk-percent"].hidden = !percent;
        fields["bulk-stacks"].disabled = off || percent;
        fields["bulk-percent"].disabled = off || !percent;
        fields["quota-unit"].disabled = fields["arrangement"].disabled = off;
        if (fields["bulk-range"]) fields["bulk-range"].disabled = off;
        context.quotaUnitButtons?.forEach(btn => {
            btn.disabled = off;
            btn.setAttribute("aria-checked", String(btn.dataset.quotaUnit === fields["quota-unit"].value));
        });
        reveal(fields["arrangement-row"], mixedStorage, animate);
        showArrangement(fields);
        reveal(fields["bulk-ratio-row"], mixedStorage, animate);

        const refillEnabled = mixedStorage && fields["refill-loose"].checked;
        fields["refill-loose"].disabled = !mixedStorage || context.active === false;
        fields["refill-full"].disabled = !refillEnabled || context.active === false;
        reveal(fields["refill-loose-row"], mixedStorage, animate);
        reveal(fields["refill-full-row"], refillEnabled, animate);

        const hasStorageLocation = ["mixed", "box"].includes(fields["storage-method"].value);
        fields["no-cache-location"].disabled = !hasStorageLocation;
        context.selects.forEach(syncCategorySelect);
        reveal(fields["no-cache-row"], hasStorageLocation, animate);

        if (context === globalCategoryContext) {
            const currentMethod = fields["storage-method"].value;
            nodes.storageCards.forEach(card => {
                card.setAttribute("aria-checked", String(card.dataset.storageChoice === currentMethod));
            });
            if (nodes.storageBulkNote) {
                nodes.storageBulkNote.hidden = currentMethod !== "bulk";
            }
            syncStorageParamBorders();
        }

        const ignoreSupport = fields["ignore-support"].checked;
        fields["support-expand"].hidden = !ignoreSupport;
        fields["support-expand"].disabled = !ignoreSupport;
        const expanded = ignoreSupport && context.supportExpanded;
        fields["support-expand"].setAttribute("aria-expanded", String(expanded));
        fields["support-expand"].setAttribute(
            "aria-label", `${expanded ? "收起" : "展开"}支撑方块设置`
        );
        reveal(fields["support-block-row"], expanded, animate);
        fields["support-block"].disabled = !ignoreSupport;
        updateCustomRuleState(context, animate);
        updateUnstackableMode(context, animate);
    }

    /** @param {object} context @param {boolean} animate */
    function updateUnstackableMode(context, animate) {
        const global = context === globalCategoryContext;
        const scanning = document.querySelector("#category-setup-mode")?.value === "scan";
        const unstackable = !scanning && globalCategoryContext.fields["recognition-mode"].value === "unstackable";
        const scopeRow = context.fields["scope-mode"].closest(".category-option-row");
        if (scopeRow) {
            scopeRow.hidden = scanning;
            scopeRow.inert = scanning;
        }
        const recognition = context.selects.find(item => item.key === "recognitionMode");
        const localRecognition = recognition?.wrap?.closest(".category-option-row");
        if (recognition) {
            if (global) {
                if (scanning && context.fields["recognition-mode"].value === "unstackable") {
                    context.fields["recognition-mode"].value = "auto";
                } else if (!scanning && context.fields["recognition-mode"].value === "auto") {
                    context.fields["recognition-mode"].value = "marker";
                }
                for (const option of recognition.menu.children) {
                    const val = option.dataset.categoryValue;
                    option.hidden = scanning ? val === "unstackable" : val === "auto";
                }
            } else {
                if (context.fields["recognition-mode"].value === "auto"
                        || context.fields["recognition-mode"].value === "unstackable") {
                    context.fields["recognition-mode"].value = "marker";
                }
                for (const option of recognition.menu.children) {
                    const val = option.dataset.categoryValue;
                    option.hidden = val === "unstackable" || val === "auto";
                }
            }
            recognition.options = Array.from(recognition.menu.children).filter(opt => !opt.hidden);
        }
        if (localRecognition) {
            const hideRecognition = !global && (scanning || unstackable);
            localRecognition.hidden = hideRecognition;
            localRecognition.inert = hideRecognition;
        }
        for (const key of ["recognition-expand", "recognition-panel"]) {
            const element = context.fields[key];
            if (!element) continue;
            if (global) {
                element.hidden = true;
                element.inert = true;
            } else if (key === "recognition-panel") {
                reveal(element, !unstackable && context.recognitionExpanded, animate);
            } else {
                element.hidden = unstackable;
                element.inert = unstackable;
            }
        }
        if (global) {
            for (const selector of ["#support-blocks-section", "#classification-positions-card",
                "#classification-bindings-card", "#classification-advanced-card"]) {
                const section = document.querySelector(selector);
                if (section) {
                    section.hidden = unstackable;
                    section.inert = unstackable;
                }
            }
        }
        const bindingsRow = context.fields["multi-bindings"].closest(".category-option-row");
        if (bindingsRow) {
            bindingsRow.hidden = unstackable;
            bindingsRow.inert = unstackable;
        }
        reveal(context.fields["bindings-panel"], !unstackable
            && context.fields["multi-bindings"].checked && context.bindingsExpanded, animate);
        context.fields["unstackable-overflow"].disabled = !global || !unstackable;
        reveal(context.fields["unstackable-overflow-row"], global && unstackable, animate);
        if (categoryMenuOpen && (categoryMenuOpen.wrap.closest("[inert]")
                || categoryMenuOpen.trigger?.disabled)) {
            setCategoryMenuOpen(categoryMenuOpen, false, false, false);
        }
        context.selects.forEach(syncCategorySelect);
    }

    /** @param {object} context @param {boolean} [silent] @returns {boolean} */
    function validateCategoryOptions(context, silent = false) {
        if (context.active === false) return true;
        const fields = context.fields;
        if (fields["storage-method"].value === "mixed") {
            const percent = fields["quota-unit"].value === "percent";
            const stacks = percent ? 0 : fields["bulk-stacks"].valueAsNumber;
            if (percent && !fields["bulk-percent"].checkValidity()) return false;
            if (!Number.isInteger(stacks) || stacks < 0 || stacks > 54) {
                if (!silent) setStatus("散货占比请填写 0 到 54 之间的整数组数。", "error", false, fields["bulk-stacks"]);
                return false;
            }
        }
        if (fields["storage-method"].value === "per-item") {
            const stacks = fields["per-item-stacks"].valueAsNumber;
            if (!Number.isInteger(stacks) || stacks < 1 || stacks > 54) {
                if (!silent) setStatus("每种物品保留散货请填写 1 到 54 之间的整数组数。", "error", false, fields["per-item-stacks"]);
                return false;
            }
        }
        return globalCategoryContext.fields["recognition-mode"].value === "unstackable"
            || validateCustomRules(context, silent);
    }

    /** @param {object} context */
    function syncCategoryOptionSummaries(context) {
        const fields = context.fields;
        const enabled = ["ignore-support", "ignore-positions", "ignore-repeated"]
            .filter(key => fields[key].checked).length;
        if (fields["recognition-summary"]) {
            fields["recognition-summary"].textContent = enabled ? `已启用 ${enabled} 项` : "未启用";
        }
        const rules = fields["rules-list"].children.length;
        if (fields["bindings-summary"]) {
            fields["bindings-summary"].textContent = fields["multi-bindings"].checked
                ? `${rules} 条规则` : (rules ? `已关闭 · ${rules} 条规则` : "未启用");
        }
    }

    /** @param {object} context @param {boolean} open @param {boolean} [animate] */
    function setRecognitionGroupOpen(context, open, animate = true) {
        context.recognitionExpanded = open;
        context.fields["recognition-expand"]?.setAttribute("aria-expanded", String(open));
        reveal(context.fields["recognition-panel"], open, animate);
    }

    /** @param {HTMLElement} host @param {string} title @param {HTMLElement} control @param {string} [help] */
    function appendRuleField(host, title, control, help = "") {
        const row = document.createElement("div");
        row.className = "category-option-row";
        const label = document.createElement("label");
        label.className = "category-option-label";
        label.htmlFor = control.id;
        label.textContent = title;
        if (help) {
            const description = document.createElement("small");
            description.textContent = help;
            label.append(description);
        }
        row.append(label, control);
        host.append(row);
        return row;
    }

    /** @param {string} raw @returns {number[]|null} */
    function parseStrictCoordinateTriple(raw) {
        const text = String(raw ?? "").trim();
        if (!text) return null;
        if (S.isSetblockCommand?.(text)) return S.parseCoordinateTriple(text);
        const cleaned = text.replace(/\b[xyz]\s*[:=：]?\s*/gi, " ").replace(/[()\[\]{}（）【】]/g, " ");
        const tokens = cleaned.split(/[\s,，;；/]+/).filter(Boolean);
        if (tokens.length !== 3) return null;
        const values = [];
        for (const token of tokens) {
            if (!/^[+-]?\d+$/.test(token)) return null;
            const parsed = Number(token);
            if (!Number.isInteger(parsed) || parsed < -2147483648 || parsed > 2147483647) return null;
            values.push(parsed);
        }
        return values;
    }

    /** @param {...HTMLInputElement} inputs */
    function bindValidatedCoordinateTriple(...inputs) {
        if (inputs.length !== 3 || inputs.some(input => !input)) return;
        if (inputs.some(input => input.dataset.validatedTriple === "true")) return;
        let lastHandledAt = 0;
        const handleRawText = (event, raw, strictReject) => {
            const trimmed = String(raw || "").trim();
            if (!trimmed || /^[+-]?\d+$/.test(trimmed)) return;
            const values = parseStrictCoordinateTriple(trimmed);
            if (!values) {
                if (strictReject || S.isSetblockCommand?.(trimmed)) {
                    event.preventDefault();
                    setStatus("粘贴坐标需要包含 3 个有效整数（X Y Z），已保留原数值。", "error");
                }
                return;
            }
            event.preventDefault();
            lastHandledAt = Date.now();
            inputs.forEach((control, index) => {
                control.value = String(values[index]);
                control.classList.remove("is-pasted");
                void control.offsetWidth;
                control.classList.add("is-pasted");
            });
            inputs.forEach(control => {
                control.dispatchEvent(new Event("input", {bubbles: true}));
                control.dispatchEvent(new Event("change", {bubbles: true}));
            });
            try {
                inputs[0].focus();
                inputs[0].select?.();
            } catch {
                // Ignore browser selection restrictions on numeric inputs.
            }
        };
        for (const input of inputs) {
            input.dataset.validatedTriple = "true";
            input.addEventListener("paste", event => {
                handleRawText(event, event.clipboardData?.getData("text") || "", true);
            });
            input.addEventListener("beforeinput", event => {
                if (Date.now() - lastHandledAt < 50) return;
                const raw = event.data ?? event.dataTransfer?.getData?.("text") ?? "";
                if (!raw || /^[+-]?\d+$/.test(raw.trim())) return;
                const fromPaste = event.inputType === "insertFromPaste"
                    || event.inputType === "insertFromDrop";
                if (fromPaste || S.isSetblockCommand?.(raw) || parseStrictCoordinateTriple(raw)) {
                    handleRawText(event, raw, fromPaste);
                }
            });
        }
    }

    async function importProjection(target) {
        if (busy || !S.isConnected()) return;
        const request = Symbol();
        projectionRequest = request;
        const current = () => request === projectionRequest && nodes.form.isConnected && !busy;
        setSaveIndicator("正在读取投影选区…");
        try {
            const area = await S.request("/v1/coordinates/litematica");
            if (!current()) return;
            const fields = target === "overall" ? nodes.categoryOverall : nodes.region;
            const point = target === "first" || target === "second";
            const corners = point ? [target] : ["first", "second"];
            const entries = corners.flatMap(key => ["x", "y", "z"].map(axis => ({
                input: (point ? nodes : fields[key])[axis],
                value: area?.[key + axis.toUpperCase()]
            })));
            if (entries.some(({value}) => !Number.isInteger(value) || value < -2147483648 || value > 2147483647)) {
                throw new Error("投影角点无效，请检查选区或手动填写。");
            }
            for (const {input, value} of entries) input.value = String(value);
            projectionRequest = null;
            entries[0].input.dispatchEvent(new Event("input", {bubbles: true}));
            entries[0].input.dispatchEvent(new Event("change", {bubbles: true}));
            updateMetaPill();
            if (target !== "overall") {
                scheduleAutoSave(0);
                setSaveIndicator("已填入投影坐标", "", true);
            } else if (nodes.status.dataset.scanBlocked !== "true") {
                setSaveIndicator("已填入总选区投影坐标", "", true);
            }
        } catch (error) {
            if (current()) setStatus(error.message || "读取投影选区失败，请手动填写。", "error");
        } finally {
            if (projectionRequest === request) projectionRequest = null;
        }
    }

    // ==================== 识别规则：排除坐标与多物品绑定 ====================
    /** @param {CoordinateCorner} position @returns {HTMLElement} */
    function createRulePosition(position) {
        const row = document.createElement("div");
        row.className = "coordinate-corner-fields";
        const controls = [];
        for (const axis of ["x", "y", "z"]) {
            const label = document.createElement("label");
            label.className = "field-label";
            label.textContent = axis.toUpperCase();
            const input = document.createElement("input");
            input.id = `${nextId()}-${axis}`;
            input.type = "number";
            input.step = "1";
            input.dataset.positionAxis = axis;
            input.value = String(position[axis] ?? "");
            label.htmlFor = input.id;
            label.append(input);
            row.append(label);
            controls.push(input);
        }
        bindValidatedCoordinateTriple(...controls);
        return row;
    }

    /** @param {HTMLElement} row @returns {CoordinateCorner} */
    function readRulePosition(row) {
        return Object.fromEntries(["x", "y", "z"].map(axis => [axis,
            row.querySelector(`[data-position-axis="${axis}"]`).valueAsNumber]));
    }

    /** @param {object} context @param {CoordinateCorner} [position] */
    function appendExcludedPosition(context, position = emptyCorner()) {
        const row = document.createElement("div");
        row.className = "category-position-entry";
        const remove = document.createElement("button");
        remove.type = "button";
        remove.className = "coord-btn coord-btn-danger coord-btn-sm";
        remove.textContent = "删除";
        remove.setAttribute("aria-label", "删除排除坐标");
        remove.addEventListener("click", () => {
            row.remove();
            dirty = true;
            scanEditor?.markChanged();
            context.fields["add-position"]?.focus();
        });
        row.append(createRulePosition(position), remove);
        context.fields["positions-list"].append(row);
    }

    /** @param {string} value @param {string[][]|null} [choices] @param {string} [label] */
    function createRuleTargetSelect(value, choices = null, label = "绑定目标") {
        const wrap = document.createElement("div");
        wrap.className = "category-select-wrap";
        wrap.dataset.categorySelect = "bindingTarget";
        const select = document.createElement("select");
        select.hidden = true;
        select.tabIndex = -1;
        select.setAttribute("aria-hidden", "true");
        select.dataset.ruleField = "targetType";
        const trigger = document.createElement("button");
        trigger.id = `${nextId()}-target`;
        trigger.type = "button";
        trigger.className = "category-select-trigger";
        trigger.setAttribute("role", "combobox");
        trigger.setAttribute("aria-haspopup", "listbox");
        trigger.setAttribute("aria-expanded", "false");
        trigger.setAttribute("aria-label", label);
        const current = document.createElement("span");
        current.className = "category-select-current";
        trigger.append(current, globalCategoryContext.selects[0].trigger
            .querySelector("svg").cloneNode(true));
        const menu = document.createElement("div");
        menu.id = `${trigger.id}-menu`;
        menu.className = "category-select-menu";
        menu.hidden = true;
        menu.inert = true;
        menu.setAttribute("role", "listbox");
        menu.setAttribute("aria-label", label);
        trigger.setAttribute("aria-controls", menu.id);
        choices ??= [
            ["marker-id", "识别物 ID", "当前范围内的同类标记共用规则"],
            ["marker-position", "标记坐标", "只绑定指定位置的一个标记"],
            ["container", "容器坐标", "直接追加到指定储存容器"]
        ];
        for (const [key, title, help] of choices) {
            select.add(new Option(title, key));
            const option = document.createElement("button");
            option.type = "button";
            option.className = "category-select-option";
            option.dataset.categoryValue = key;
            option.setAttribute("role", "option");
            option.setAttribute("aria-selected", String(key === value));
            option.tabIndex = -1;
            const text = document.createElement("span");
            text.textContent = title;
            const description = document.createElement("small");
            description.textContent = help;
            text.append(description);
            option.append(text, globalCategoryContext.selects[0].options[0]
                .querySelector("svg").cloneNode(true));
            menu.append(option);
        }
        select.value = value;
        wrap.append(select, trigger, menu);
        return {
            key: "bindingTarget", select, wrap, trigger, current, menu,
            options: Array.from(menu.children)
        };
    }

    function createStandingSelect(values, choices, changed) {
        const control = createRuleTargetSelect("", choices, "识别区与储存区（可多选）");
        control.wrap.dataset.categorySelect = "standingTarget";
        control.select.className = "category-standing-target";
        control.select.multiple = true;
        control.menu.setAttribute("aria-multiselectable", "true");
        Array.from(control.select.options).forEach(option => {
            option.selected = values.includes(option.value);
        });
        bindCategorySelect(control, () => {
            const selected = Array.from(control.select.selectedOptions, option => option.value);
            const normalized = changed(selected, control.changedValue);
            Array.from(control.select.options).forEach(option => {
                option.selected = normalized.includes(option.value);
            });
            syncCategorySelect(control);
        });
        syncCategorySelect(control);
        return {
            root: control.wrap, trigger: control.trigger,
            close: () => {
                if (categoryMenuOpen === control) {
                    setCategoryMenuOpen(control, false, false, false);
                }
            }
        };
    }

    function standingBindingChoices() {
        return Array.from(nodes.categoryBindings.children, (card, index) => ({
            id: card.dataset.bindingId,
            name: card.querySelector(".category-binding-name").value.trim() || `绑定组 ${index + 1}`
        }));
    }

    function syncItemBindingHeading(form) {
        const name = form.querySelector('[data-rule-field="name"]').value.trim() || "未命名规则";
        const ids = form.querySelector("textarea").value.trim().split(/\s+/).filter(Boolean);
        form.querySelector(".category-rule-count").textContent = `${new Set(ids).size} 项物品`;
        const action = form.dataset.collapsed === "true" ? "展开" : "收起";
        form.querySelector(".category-rule-toggle").setAttribute("aria-label", `${action}物品绑定：${name}`);
    }

    function setItemBindingOpen(form, open, animate = true) {
        form.dataset.collapsed = String(!open);
        form.querySelector(".category-rule-toggle").setAttribute("aria-expanded", String(open));
        if (!open && categoryMenuOpen && form.contains(categoryMenuOpen.wrap)) {
            setCategoryMenuOpen(categoryMenuOpen, false, false, false);
        }
        reveal(form.querySelector(".category-rule-body"), open, animate);
        syncItemBindingHeading(form);
    }

    function appendItemBinding(context, rule = {
        name: "", targetType: "marker-id", markerId: "", position: emptyCorner(), itemIds: "",
        expanded: true
    }) {
        const form = document.createElement("div");
        form.className = "category-rule-form";
        const heading = document.createElement("div");
        heading.className = "category-rule-heading";
        const toggle = document.createElement("button");
        toggle.type = "button";
        toggle.className = "category-rule-toggle";
        toggle.append(globalCategoryContext.fields["bindings-expand"].querySelector("svg").cloneNode(true));
        const body = document.createElement("div");
        body.className = "category-rule-body";
        body.id = `${nextId()}-rule-body`;
        toggle.setAttribute("aria-controls", body.id);
        const content = document.createElement("div");
        content.className = "category-rule-content";
        body.append(content);
        const name = document.createElement("input");
        name.type = "text";
        name.dataset.ruleField = "name";
        name.setAttribute("aria-label", "绑定规则名称");
        name.placeholder = "规则名称，例如：幽匿系列";
        name.value = rule.name;
        const remove = document.createElement("button");
        remove.type = "button";
        remove.className = "coord-btn coord-btn-danger coord-btn-sm category-rule-remove";
        remove.textContent = "删除规则";
        const count = document.createElement("span");
        count.className = "category-rule-count";
        heading.append(toggle, name, count);
        form.append(heading, body);
        toggle.addEventListener("click", () => {
            setItemBindingOpen(form, form.dataset.collapsed === "true");
        });
        heading.addEventListener("click", event => {
            if (!event.target.closest("input, button")) {
                setItemBindingOpen(form, form.dataset.collapsed === "true");
            }
        });
        name.addEventListener("input", () => syncItemBindingHeading(form));
        const control = createRuleTargetSelect(rule.targetType);
        const targetRow = appendRuleField(content, "绑定目标", control.wrap);
        targetRow.querySelector("label").htmlFor = control.trigger.id;
        context.ruleSelects.push(control);
        bindCategorySelect(control, () => updateCustomRuleState(context));
        const marker = document.createElement("input");
        marker.id = `${nextId()}-marker`;
        marker.type = "text";
        marker.spellcheck = false;
        marker.dataset.ruleField = "markerId";
        marker.placeholder = "例如：minecraft:sculk";
        marker.value = rule.markerId;
        appendRuleField(content, "识别物 ID", marker,
            "这些物品沿用该标记对应的储存列").dataset.ruleRow = "marker";
        const position = createRulePosition(rule.position);
        position.id = `${nextId()}-position`;
        const positionRow = appendRuleField(content, "标记坐标", position,
            "填写识别物本身的坐标，不是其支撑坐标");
        positionRow.querySelector("label").removeAttribute("for");
        position.setAttribute("role", "group");
        positionRow.querySelector("label").id = `${position.id}-label`;
        position.setAttribute("aria-labelledby", `${position.id}-label`);
        positionRow.dataset.ruleRow = "position";
        const items = document.createElement("textarea");
        items.id = `${nextId()}-items`;
        items.className = "category-support-block-input";
        items.rows = 4;
        items.spellcheck = false;
        items.dataset.ruleField = "itemIds";
        items.placeholder = "minecraft:sculk_sensor\nminecraft:sculk_catalyst";
        items.value = rule.itemIds;
        items.addEventListener("input", () => syncItemBindingHeading(form));
        appendRuleField(content, "接收的物品", items, "每行一个物品 ID，追加到目标原有分类");
        const actions = document.createElement("div");
        actions.className = "category-rule-actions";
        actions.append(remove);
        content.append(actions);
        remove.addEventListener("click", () => {
            if (categoryMenuOpen === control) setCategoryMenuOpen(control, false, false, false);
            context.ruleSelects = context.ruleSelects.filter(value => value !== control);
            form.remove();
            dirty = true;
            scanEditor?.markChanged();
            syncCategoryOptionSummaries(context);
            context.fields["add-rule"]?.focus();
        });
        context.fields["rules-list"].append(form);
        setItemBindingOpen(form, Boolean(rule.expanded), false);
    }

    function readItemBinding(form) {
        const read = key => form.querySelector(`[data-rule-field="${key}"]`).value;
        return {
            name: read("name"), targetType: read("targetType"), markerId: read("markerId"),
            position: readRulePosition(form), itemIds: read("itemIds"),
            expanded: form.dataset.collapsed === "false"
        };
    }

    function updateCustomRuleState(context, animate = true) {
        const fields = context.fields;
        for (const [key, toggle, stateKey, title] of [
            ["positions", "ignore-positions", "positionsExpanded", "排除坐标设置"],
            ["repeats", "ignore-repeated", "repeatsExpanded", "重复方块判定说明"],
            ["bindings", "multi-bindings", "bindingsExpanded", "多物品绑定设置"]
        ]) {
            const enabled = fields[toggle].checked;
            const open = enabled && context[stateKey];
            const panel = fields[`${key}-panel`];
            const expand = fields[`${key}-expand`];
            expand.hidden = !enabled;
            expand.disabled = !enabled || context.active === false;
            expand.setAttribute("aria-label", `${open ? "收起" : "展开"}${title}`);
            for (const element of [expand, fields[toggle]]) {
                element.setAttribute("aria-expanded", String(open));
            }
            if (!open && categoryMenuOpen && panel.contains(categoryMenuOpen.wrap)) {
                setCategoryMenuOpen(categoryMenuOpen, false, false, false);
            }
            panel.querySelectorAll("input, textarea, select, button").forEach(element => {
                element.disabled = !enabled || context.active === false;
            });
            reveal(panel, open, animate);
        }
        for (const control of context.ruleSelects) {
            const form = control.wrap.closest(".category-rule-form");
            const type = control.select.value;
            const markerRow = form.querySelector('[data-rule-row="marker"]');
            const positionRow = form.querySelector('[data-rule-row="position"]');
            const disabled = !fields["multi-bindings"].checked || context.active === false;
            markerRow.querySelector("input").disabled = disabled || type !== "marker-id";
            positionRow.querySelectorAll("input").forEach(input => {
                input.disabled = disabled || type === "marker-id";
            });
            positionRow.querySelector(".category-option-label").firstChild.textContent =
                type === "container" ? "容器坐标" : "标记坐标";
            positionRow.querySelector("small").textContent = type === "container"
                ? "填写当前储存区中的容器坐标" : "填写识别物本身的坐标，不是其支撑坐标";
            const showMotion = animate && form.dataset.collapsed === "false";
            reveal(markerRow, type === "marker-id", showMotion);
            reveal(positionRow, type !== "marker-id", showMotion);
            syncCategorySelect(control);
        }
        setRecognitionGroupOpen(context, context.recognitionExpanded, animate);
        syncCategoryOptionSummaries(context);
    }

    function validRulePosition(position) {
        return Object.values(position).every(value => Number.isInteger(value)
            && value >= -2147483648 && value <= 2147483647);
    }

    function validateCustomRules(context, silent = false) {
        const options = readCategoryOptions(context);
        let message = "";
        let invalidRule = null;
        const invalidPositions = options.ignoreMarkerPositions
            && (!options.ignoredMarkerPositions.length
                || !options.ignoredMarkerPositions.every(validRulePosition));
        if (invalidPositions) {
            message = "请添加排除位置，并填写完整的 X、Y、Z 整数坐标。";
        }
        if (options.multiItemBindingsEnabled) {
            if (!options.multiItemBindings.length) message = "请至少添加一条物品绑定规则。";
            const itemId = /^[a-z0-9_.-]+:[a-z0-9_./-]+$/;
            for (const [index, rule] of options.multiItemBindings.entries()) {
                const prefix = `物品绑定「${rule.name.trim() || index + 1}」：`;
                const ids = rule.itemIds.trim().split(/\s+/).filter(Boolean);
                if (!ids.length || !ids.every(id => itemId.test(id))) {
                    invalidRule = index;
                    message = prefix + "请每行填写一个完整物品 ID，例如 minecraft:sculk。";
                    break;
                }
                if (rule.targetType === "marker-id" && !itemId.test(rule.markerId.trim())) {
                    invalidRule = index;
                    message = prefix + "请填写完整的识别物 ID。";
                    break;
                }
                if (rule.targetType !== "marker-id" && !validRulePosition(rule.position)) {
                    invalidRule = index;
                    message = prefix + "请填写目标的 X、Y、Z 整数坐标。";
                    break;
                }
                if (rule.targetType === "marker-position" && options.ignoreMarkerPositions
                        && options.ignoredMarkerPositions.some(position => ["x", "y", "z"]
                            .every(axis => position[axis] === rule.position[axis]))) {
                    invalidRule = index;
                    message = prefix + "目标标记已被排除，请修改标记坐标或移除对应排除项。";
                    break;
                }
            }
        }
        if (!message) return true;
        if (!silent) {
            let errorTarget = null;
            if (invalidRule !== null) {
                context.bindingsExpanded = true;
                updateCustomRuleState(context, false);
                const ruleCard = context.fields["rules-list"].children[invalidRule];
                setItemBindingOpen(ruleCard, true, false);
                errorTarget = ruleCard;
            } else if (invalidPositions) {
                context.recognitionExpanded = true;
                context.positionsExpanded = true;
                updateCustomRuleState(context, false);
                errorTarget = context.fields["positions-list"]?.closest(".category-option-sub")
                    || document.querySelector("#classification-positions-card");
            } else if (options.multiItemBindingsEnabled && !options.multiItemBindings.length) {
                context.bindingsExpanded = true;
                updateCustomRuleState(context, false);
                errorTarget = context.fields["add-rule"]
                    || document.querySelector("#classification-bindings-card");
            }
            setStatus(message, "error", false, errorTarget);
        }
        return false;
    }

    // ==================== 绑定组卡片与站位 ====================
    function bindingDefaultOptions() {
        const options = readCategoryOptions();
        return {
            ...options,
            unstackableOverflowRef: "",
            recognitionMode: options.recognitionMode === "unstackable" ? "marker" : options.recognitionMode
        };
    }

    function createBindingOptions(binding) {
        const root = bindingOptionsTemplate.cloneNode(true);
        root.querySelector("#category-standing-settings")?.remove();
        root.querySelectorAll(".category-rule-list").forEach(list => list.replaceChildren());
        const prefix = `binding-${binding.id}-`;
        root.querySelectorAll("[id]").forEach(element => {
            element.id = prefix + element.id;
        });
        root.querySelectorAll("[for], [aria-controls], [aria-labelledby]").forEach(element => {
            for (const attribute of ["for", "aria-controls", "aria-labelledby"]) {
                const value = element.getAttribute(attribute);
                if (value) {
                    element.setAttribute(attribute,
                        value.split(/\s+/).map(id => prefix + id).join(" "));
                }
            }
        });
        root.querySelectorAll("[data-menu-open]").forEach(row => row.removeAttribute("data-menu-open"));
        root.querySelectorAll(".category-select-menu").forEach(menu => {
            menu.hidden = true;
            menu.inert = true;
        });
        root.querySelectorAll(".category-select-trigger").forEach(trigger => {
            trigger.setAttribute("aria-expanded", "false");
        });
        const context = createCategoryOptionsContext(root);
        writeCategoryOptions(binding.categoryOptions || bindingDefaultOptions(), context);
        bindCategoryOptions(context);
        return context;
    }

    function setCategoryBindingOpen(card, open) {
        card.dataset.collapsed = String(!open);
        const toggle = card.querySelector(".category-binding-toggle");
        const body = card.querySelector(".category-binding-card-body");
        toggle.setAttribute("aria-expanded", String(open));
        toggle.setAttribute("aria-label", `${open ? "收起" : "展开"}绑定组`);
        if (!open && categoryMenuOpen && card.contains(categoryMenuOpen.wrap)) {
            setCategoryMenuOpen(categoryMenuOpen, false, false, false);
        }
        reveal(body, open, true);
    }

    function appendBindingRegion(host, title, regionKind, bindingId, region) {
        const fieldset = document.createElement("fieldset");
        fieldset.className = "coordinate-region-card";
        const legend = document.createElement("legend");
        legend.textContent = title;
        const fields = document.createElement("div");
        fields.className = "coordinate-corner-fields";
        for (const [cornerKey, cornerLabel] of [["first", "1"], ["second", "2"]]) {
            for (const axis of ["x", "y", "z"]) {
                const label = document.createElement("label");
                label.className = "field-label";
                const input = document.createElement("input");
                const inputId = `binding-${bindingId}-${regionKind}-${cornerKey}-${axis}`;
                input.id = inputId;
                input.type = "number";
                input.step = "1";
                input.required = true;
                input.value = String(region[cornerKey][axis]);
                input.dataset.bindingRegion = regionKind;
                input.dataset.bindingCorner = cornerKey;
                input.dataset.bindingAxis = axis;
                label.htmlFor = inputId;
                label.append(`${axis.toUpperCase()}${cornerLabel}`, input);
                fields.append(label);
            }
        }
        fieldset.append(legend, fields);
        for (const corner of ["first", "second"]) {
            bindValidatedCoordinateTriple(...fields.querySelectorAll(`[data-binding-corner="${corner}"]`));
        }
        host.append(fieldset);
    }

    function createCategoryBindingCard(binding, index, open = false) {
        const card = document.createElement("article");
        card.className = "category-binding-card";
        card.dataset.collapsed = String(!open);
        card.dataset.bindingId = binding.id;
        card.originalBinding = binding.original;

        const summary = document.createElement("div");
        summary.className = "category-binding-summary";
        const toggle = document.createElement("button");
        toggle.className = "category-binding-toggle";
        toggle.type = "button";
        toggle.innerHTML = `<svg aria-hidden="true" width="16" height="16" viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8"><path d="m6 9 6 6 6-6"/></svg>`;
        toggle.addEventListener("click", () => {
            setCategoryBindingOpen(card, card.dataset.collapsed === "true");
        });
        summary.addEventListener("click", event => {
            if (event.target.closest("input, button")) return;
            setCategoryBindingOpen(card, card.dataset.collapsed === "true");
        });

        const name = document.createElement("input");
        name.className = "category-binding-name";
        name.type = "text";
        name.maxLength = 40;
        name.value = binding.name || `绑定组 ${index + 1}`;
        name.setAttribute("aria-label", `绑定组 ${index + 1}名称`);
        name.addEventListener("click", event => event.stopPropagation());
        name.addEventListener("keydown", event => event.stopPropagation());
        name.addEventListener("input", () => standingEditor?.refresh());

        const remove = document.createElement("button");
        remove.type = "button";
        remove.className = "coord-btn coord-btn-danger coord-btn-sm category-binding-remove";
        remove.textContent = "删除此组";
        remove.addEventListener("click", event => {
            event.preventDefault();
            event.stopPropagation();
            if (standingEditor?.references(card.dataset.bindingId)) {
                setStatus("请先在主设置的指定站立位置中，更换或删除此组的站位绑定。", "error");
                return;
            }
            card.remove();
            dirty = true;
            updateCategoryBindingCards();
            scanEditor?.markChanged();
        });

        summary.append(toggle, name);

        const body = document.createElement("div");
        body.className = "category-binding-card-body";
        body.id = `binding-${binding.id}-body`;
        toggle.setAttribute("aria-controls", body.id);

        const content = document.createElement("div");
        content.className = "category-binding-content";
        const context = createBindingOptions(binding);
        bindingOptions.set(card, context);

        const detail = document.createElement("div");
        detail.className = "category-binding-options";
        detail.id = `binding-${binding.id}-options`;
        detail.append(context.root);

        const override = document.createElement("label");
        override.className = "category-option-switch category-binding-override";
        const statusEl = document.createElement("span");
        statusEl.className = "category-binding-override-status";
        statusEl.textContent = "独立设置";
        const enabled = document.createElement("input");
        enabled.className = "category-binding-enabled";
        enabled.type = "checkbox";
        enabled.checked = Boolean(binding.optionsEnabled);
        enabled.setAttribute("role", "switch");
        enabled.setAttribute("aria-label", `启用绑定组 ${index + 1}独立设置`);
        enabled.setAttribute("aria-controls", detail.id);
        override.append(statusEl, enabled);
        override.addEventListener("click", event => event.stopPropagation());
        summary.append(override);

        context.initialized = Boolean(binding.categoryOptions);
        const updateOverride = animate => {
            if (enabled.checked && !context.initialized) {
                writeCategoryOptions(bindingDefaultOptions(), context);
                context.initialized = true;
            }
            enabled.setAttribute("aria-expanded", String(enabled.checked));
            context.active = enabled.checked;
            updateCategoryOptionState(context, false);
            if (!enabled.checked && categoryMenuOpen && context.root.contains(categoryMenuOpen.wrap)) {
                setCategoryMenuOpen(categoryMenuOpen, false, false, false);
            }
            reveal(detail, enabled.checked, animate);
        };
        enabled.addEventListener("change", () => updateOverride(true));
        updateOverride(false);

        const grid = document.createElement("div");
        grid.className = "coordinate-region-grid";
        appendBindingRegion(grid, "标识物识别区", "marker", binding.id, binding.markerRegion || emptyRegion());
        appendBindingRegion(grid, "储存区", "storage", binding.id, binding.storageRegion || emptyRegion());

        const actions = document.createElement("div");
        actions.className = "category-binding-actions";
        actions.append(remove);
        content.append(grid, detail, actions);
        body.append(content);
        card.append(summary, body);
        setCategoryBindingOpen(card, open);
        return card;
    }

    function updateCategoryBindingCards() {
        const cards = Array.from(nodes.categoryBindings.children);
        cards.forEach((card, index) => {
            card.querySelector(".category-binding-name").placeholder = `绑定组 ${index + 1}`;
            card.querySelector(".category-binding-remove").disabled = cards.length <= 1;
        });
        standingEditor?.refresh();
        updateMetaPill();
    }

    function renderCategoryBindings(bindings) {
        if (categoryMenuOpen) setCategoryMenuOpen(categoryMenuOpen, false, false, false);
        standingEditor = null;
        const values = bindings.length ? bindings : [emptyBinding()];
        nodes.categoryBindings.replaceChildren();
        values.forEach((binding, index) => {
            nodes.categoryBindings.append(createCategoryBindingCard(binding, index));
        });
        standingEditor = window.StowlingCategoryStanding.create(values, {
            groups: standingBindingChoices, createSelect: createStandingSelect, reveal,
            nextId, bindInputs: window.Stowling?.bindCoordinateInputs,
            changed: () => { dirty = true; scanEditor?.markChanged(); }
        });
        document.querySelector("#category-standing-settings")?.replaceChildren(standingEditor.root);
        updateCategoryBindingCards();
    }

    function addCategoryBinding() {
        dirty = true;
        const index = nodes.categoryBindings.children.length;
        nodes.categoryBindings.append(createCategoryBindingCard(emptyBinding(), index, true));
        updateCategoryBindingCards();
    }

    function readBindingRegion(card, regionKind) {
        const fields = {first: {}, second: {}};
        for (const corner of ["first", "second"]) {
            for (const axis of ["x", "y", "z"]) {
                fields[corner][axis] = card.querySelector(
                    `[data-binding-region="${regionKind}"][data-binding-corner="${corner}"][data-binding-axis="${axis}"]`
                );
            }
        }
        return readRegionFields(fields);
    }

    function readCategoryBindings(silent = false) {
        const cards = Array.from(nodes.categoryBindings.children);
        if (!cards.length) return null;
        if (standingEditor && !standingEditor.valid()) {
            if (!silent) setStatus("请为每个站位选择有效的识别区与储存区。", "error");
            return null;
        }
        const bindings = cards.map((card, index) => {
            const markerRegion = readBindingRegion(card, "marker");
            const storageRegion = readBindingRegion(card, "storage");
            if (!markerRegion || !storageRegion) return null;
            return {
                id: card.dataset.bindingId || nextId(),
                name: card.querySelector(".category-binding-name").value.trim() || `绑定组 ${index + 1}`,
                original: card.originalBinding,
                markerRegion,
                storageRegion,
                standingPlan: standingEditor.read(card.dataset.bindingId),
                optionsEnabled: card.querySelector(".category-binding-enabled").checked,
                categoryOptions: bindingOptions.get(card).initialized
                    ? readCategoryOptions(bindingOptions.get(card)) : null
            };
        });
        return bindings.some(binding => !binding) ? null : bindings;
    }

    function writeCornerFields(fields, corner) {
        fields.x.value = String(corner.x);
        fields.y.value = String(corner.y);
        fields.z.value = String(corner.z);
    }

    function readCornerFields(fields) {
        const values = [fields.x.value, fields.y.value, fields.z.value].map(integerValue);
        if (values.some(value => value === null)) return null;
        return {x: values[0], y: values[1], z: values[2]};
    }

    function writeRegionFields(fields, region) {
        writeCornerFields(fields.first, region.first);
        writeCornerFields(fields.second, region.second);
    }

    function readRegionFields(fields) {
        const first = readCornerFields(fields.first);
        const second = readCornerFields(fields.second);
        if (!first || !second) return null;
        return {first, second};
    }

    function setFieldGroupEnabled(group, enabled) {
        if (!group) return;
        group.hidden = !enabled;
        group.querySelectorAll("input, select, textarea, button").forEach(control => {
            control.disabled = !enabled;
        });
    }

    // ==================== 顶部位置库与文件夹面板（无闪烁拖拽 + 批量整理） ====================
    /** @param {Coordinate} item @returns {boolean} */
    function matchesLibraryFilter(item) {
        if (activeFolderTab === "ungrouped") {
            if (item.folderId) return false;
        } else if (activeFolderTab !== "all") {
            if (item.folderId !== activeFolderTab) return false;
        }
        if (libraryKindFilter !== "all" && item.kind !== libraryKindFilter) return false;
        if (!libraryQuery) return true;
        return String(item.name || "").toLowerCase().includes(libraryQuery);
    }

    function syncCurrentLocationPill() {
        const current = selectedCoordinate();
        if (!current) {
            if (nodes.currentDot) nodes.currentDot.dataset.type = "point";
            if (nodes.currentName) nodes.currentName.textContent = "尚未选择位置";
            if (nodes.currentMeta) nodes.currentMeta.textContent = "";
            return;
        }
        if (nodes.currentDot) nodes.currentDot.dataset.type = dotTypeForKind(current.kind);
        if (nodes.currentName) nodes.currentName.textContent = current.name || `未命名${kindLabel(current.kind)}`;
        if (nodes.currentMeta) {
            const folderPart = current.saved ? folderNameById(current.folderId) : "新建草稿";
            nodes.currentMeta.textContent = `${folderPart} · ${kindLabel(current.kind)}`;
        }
    }

    function syncLibraryDrawerOpen() {
        if (nodes.drawerBody) nodes.drawerBody.hidden = !libraryDrawerOpen;
        nodes.drawerToggle?.setAttribute("aria-expanded", String(libraryDrawerOpen));
        if (nodes.toggleCaret) {
            nodes.toggleCaret.textContent = libraryDrawerOpen ? "▲ 收起" : "▼ 切换位置";
        }
    }

    function clearDragVisuals() {
        draggedId = "";
        if (nodes.dragHint) nodes.dragHint.hidden = true;
        document.querySelectorAll(".coord-folder-tab.is-drop-over").forEach(el => el.classList.remove("is-drop-over"));
        document.querySelectorAll(".coordinate-item.is-dragging, .coordinate-item.is-sort-target")
            .forEach(el => el.classList.remove("is-dragging", "is-sort-target"));
    }

    function renderFolderTabs() {
        if (!nodes.folderTabs) return;
        if (activeFolderTab !== "all" && activeFolderTab !== "ungrouped"
                && !folders.some(f => f.id === activeFolderTab)) {
            activeFolderTab = "all";
        }
        nodes.folderTabs.replaceChildren();

        const makeTab = ({id, label, count, showFolderIcon, acceptDrop, targetFolderId}) => {
            const btn = document.createElement("button");
            btn.type = "button";
            btn.className = "coord-folder-tab";
            btn.setAttribute("role", "tab");
            btn.setAttribute("aria-selected", String(activeFolderTab === id));
            btn.dataset.folderTab = id;
            if (showFolderIcon) btn.innerHTML = FOLDER_ICON_SVG;
            const nameSpan = document.createElement("span");
            nameSpan.textContent = label;
            const countSpan = document.createElement("span");
            countSpan.className = "coord-folder-tab-count";
            countSpan.textContent = String(count);
            btn.append(nameSpan, countSpan);

            btn.addEventListener("click", () => {
                if (activeFolderTab === id) return;
                activeFolderTab = id;
                renamingFolderTabId = "";
                renderLibrary();
            });

            if (acceptDrop) {
                btn.addEventListener("dragover", event => {
                    if (!draggedId || organizeMode || isReadOnly()) return;
                    event.preventDefault();
                    if (event.dataTransfer) event.dataTransfer.dropEffect = "move";
                    if (!btn.classList.contains("is-drop-over")) {
                        nodes.folderTabs.querySelectorAll(".is-drop-over").forEach(el => {
                            if (el !== btn) el.classList.remove("is-drop-over");
                        });
                        btn.classList.add("is-drop-over");
                    }
                });
                btn.addEventListener("dragleave", event => {
                    if (btn.contains(event.relatedTarget)) return;
                    btn.classList.remove("is-drop-over");
                });
                btn.addEventListener("drop", event => {
                    if (!draggedId || organizeMode || isReadOnly()) return;
                    event.preventDefault();
                    const moved = coordinates.find(item => item.id === draggedId);
                    clearDragVisuals();
                    if (!moved || !moved.saved) return;
                    if (moved.folderId === targetFolderId) {
                        setSaveIndicator(`已在「${label}」中`, "", true);
                        return;
                    }
                    const idx = coordinates.indexOf(moved);
                    if (idx >= 0) {
                        coordinates.splice(idx, 1);
                        moved.folderId = targetFolderId;
                        coordinates.push(moved);
                    }
                    void persistPlacement(moved, `已移入「${label}」`);
                });
            }
            return btn;
        };

        nodes.folderTabs.append(makeTab({
            id: "all", label: "全部", count: coordinates.length,
            showFolderIcon: false, acceptDrop: false, targetFolderId: ""
        }));

        for (const folder of folders) {
            const cnt = coordinates.filter(item => item.folderId === folder.id).length;
            nodes.folderTabs.append(makeTab({
                id: folder.id, label: folder.name, count: cnt,
                showFolderIcon: true, acceptDrop: true, targetFolderId: folder.id
            }));
        }

        const ungroupedCnt = coordinates.filter(item => !item.folderId).length;
        nodes.folderTabs.append(makeTab({
            id: "ungrouped", label: "未分组", count: ungroupedCnt,
            showFolderIcon: false, acceptDrop: true, targetFolderId: ""
        }));
    }

    function renderOrganizeBar() {
        if (!nodes.organizeBar || !nodes.organizeMove || !nodes.organizeFolder) return;
        const show = organizeMode && !isReadOnly();
        nodes.organizeBar.hidden = !show;
        nodes.organizeToggle?.setAttribute("aria-pressed", String(show));
        if (nodes.organizeToggle) {
            nodes.organizeToggle.textContent = show ? "完成整理" : "整理";
            nodes.organizeToggle.classList.toggle("coord-btn-primary", show);
        }
        if (!show) return;

        // Prune stale checkedIds
        const validIds = new Set(coordinates.filter(item => item.saved).map(item => item.id));
        checkedIds = new Set([...checkedIds].filter(id => validIds.has(id)));

        nodes.organizeMove.replaceChildren();
        if (checkedIds.size === 0) {
            const hint = document.createElement("span");
            hint.className = "coord-organize-muted";
            hint.textContent = "点选下方位置格，再批量移至目标文件夹";
            nodes.organizeMove.append(hint);
        } else {
            const label = document.createElement("span");
            label.className = "coord-organize-label";
            label.textContent = `已选 ${checkedIds.size} 项 · 移至：`;
            nodes.organizeMove.append(label);
            for (const folder of folders) {
                const btn = document.createElement("button");
                btn.type = "button";
                btn.className = "coord-btn coord-btn-sm";
                btn.textContent = folder.name;
                btn.addEventListener("click", () => void batchMoveChecked(folder.id, folder.name));
                nodes.organizeMove.append(btn);
            }
            const ungroupedBtn = document.createElement("button");
            ungroupedBtn.type = "button";
            ungroupedBtn.className = "coord-btn coord-btn-sm";
            ungroupedBtn.textContent = "未分组";
            ungroupedBtn.addEventListener("click", () => void batchMoveChecked("", "未分组"));
            nodes.organizeMove.append(ungroupedBtn);

            const clearBtn = document.createElement("button");
            clearBtn.type = "button";
            clearBtn.className = "coord-btn coord-btn-ghost coord-btn-sm";
            clearBtn.textContent = "取消勾选";
            clearBtn.addEventListener("click", () => {
                checkedIds.clear();
                renderLibrary();
            });
            nodes.organizeMove.append(clearBtn);
        }

        nodes.organizeFolder.replaceChildren();
        const activeFolder = folders.find(f => f.id === activeFolderTab);
        if (activeFolder) {
            if (renamingFolderTabId === activeFolder.id) {
                const form = document.createElement("form");
                form.className = "coord-inline-folder-form";
                const input = document.createElement("input");
                input.type = "text";
                input.maxLength = 40;
                input.value = activeFolder.name;
                input.setAttribute("aria-label", "重命名当前文件夹");
                const ok = document.createElement("button");
                ok.type = "submit";
                ok.className = "coord-btn coord-btn-primary coord-btn-sm";
                ok.textContent = "保存";
                const cancel = document.createElement("button");
                cancel.type = "button";
                cancel.className = "coord-btn coord-btn-ghost coord-btn-sm";
                cancel.textContent = "取消";
                cancel.addEventListener("click", () => {
                    renamingFolderTabId = "";
                    renderOrganizeBar();
                });
                form.addEventListener("submit", event => {
                    event.preventDefault();
                    void finishRenameFolder(activeFolder, input.value);
                });
                form.append(input, ok, cancel);
                nodes.organizeFolder.append(form);
                queueMicrotask(() => {
                    input.focus();
                    input.select();
                });
            } else {
                const renameBtn = document.createElement("button");
                renameBtn.type = "button";
                renameBtn.className = "coord-btn coord-btn-sm";
                renameBtn.textContent = `重命名「${activeFolder.name}」`;
                renameBtn.addEventListener("click", () => {
                    renamingFolderTabId = activeFolder.id;
                    renderOrganizeBar();
                });
                const deleteBtn = document.createElement("button");
                deleteBtn.type = "button";
                deleteBtn.className = "coord-btn coord-btn-danger coord-btn-sm";
                deleteBtn.textContent = "删除此文件夹";
                deleteBtn.addEventListener("click", () => void deleteFolder(activeFolder));
                nodes.organizeFolder.append(renameBtn, deleteBtn);
            }
        }
    }

    function renderLibrary() {
        syncCurrentLocationPill();
        renderFolderTabs();
        renderOrganizeBar();
        nodes.kindFilterButtons.forEach(btn => {
            btn.setAttribute("aria-pressed", String(btn.dataset.filterKind === libraryKindFilter));
        });

        if (!nodes.list) return;
        nodes.list.replaceChildren();
        if (!directory && !coordinates.length) {
            if (nodes.footer) nodes.footer.hidden = true;
            return;
        }

        const visibleItems = coordinates.filter(matchesLibraryFilter);
        if (!visibleItems.length) {
            const empty = document.createElement("div");
            empty.className = "coord-grid-empty";
            empty.textContent = (libraryQuery || libraryKindFilter !== "all")
                ? "当前筛选条件下没有位置，可清空关键词或再点一次类型标签恢复全部。"
                : activeFolderTab === "all"
                    ? "还没有位置资源，点击右上角「＋ 添加位置」创建一个。"
                    : "此分组暂无位置，可直接把其他位置拖到上方文件夹标签中移入。";
            nodes.list.append(empty);
            return;
        }

        const canDrag = !organizeMode && !isReadOnly();
        for (const item of visibleItems) {
            const tile = document.createElement("button");
            tile.type = "button";
            tile.className = "coordinate-item";
            tile.dataset.coordinateId = item.id;
            tile.draggable = Boolean(canDrag && item.saved);
            tile.setAttribute("role", "option");
            const isSelected = !organizeMode && item.id === state.selectedId;
            const isChecked = organizeMode && checkedIds.has(item.id);
            tile.setAttribute("aria-selected", String(isSelected));
            if (isChecked) tile.classList.add("is-checked");

            const lead = document.createElement("span");
            lead.className = "coordinate-item-lead";
            if (organizeMode) {
                const check = document.createElement("span");
                check.className = isChecked ? "coordinate-item-check is-on" : "coordinate-item-check";
                check.textContent = isChecked ? "✓" : "";
                lead.append(check);
            }
            const dot = document.createElement("span");
            dot.className = "coord-dot";
            dot.dataset.type = dotTypeForKind(item.kind);
            dot.setAttribute("aria-hidden", "true");
            const nameSpan = document.createElement("span");
            nameSpan.className = "coordinate-item-name";
            nameSpan.textContent = item.name || `未命名${kindLabel(item.kind)}`;
            lead.append(dot, nameSpan);
            tile.append(lead);

            if (hasAbnormalSlices(item)) {
                const alertDot = document.createElement("span");
                alertDot.className = "coordinate-item-alert-dot";
                alertDot.title = "存在异常切片";
                tile.append(alertDot);
            }

            tile.addEventListener("click", () => {
                if (organizeMode) {
                    if (!item.saved) {
                        setSaveIndicator("请先保存新建草稿后再整理分组", "error", true);
                        return;
                    }
                    if (checkedIds.has(item.id)) checkedIds.delete(item.id);
                    else checkedIds.add(item.id);
                    renderLibrary();
                    return;
                }
                if (item.id === state.selectedId && !item.summary) return;
                if (!leaveEditor()) return;
                state.selectedId = item.id;
                state.editorKind = item.kind || "point";
                setStatus("");
                render();
            });

            if (canDrag) {
                tile.addEventListener("dragstart", event => {
                    if (busy || !item.saved) {
                        event.preventDefault();
                        return;
                    }
                    closeAllPopovers();
                    draggedId = item.id;
                    tile.classList.add("is-dragging");
                    if (nodes.dragHint) nodes.dragHint.hidden = false;
                    if (event.dataTransfer) {
                        event.dataTransfer.effectAllowed = "move";
                        event.dataTransfer.setData("text/plain", item.id);
                    }
                });
                tile.addEventListener("dragend", clearDragVisuals);
                tile.addEventListener("dragover", event => {
                    if (!draggedId || draggedId === item.id || !item.saved) return;
                    event.preventDefault();
                    if (event.dataTransfer) event.dataTransfer.dropEffect = "move";
                    if (!tile.classList.contains("is-sort-target")) {
                        nodes.list.querySelectorAll(".is-sort-target").forEach(el => {
                            if (el !== tile) el.classList.remove("is-sort-target");
                        });
                        tile.classList.add("is-sort-target");
                    }
                });
                tile.addEventListener("dragleave", event => {
                    if (tile.contains(event.relatedTarget)) return;
                    tile.classList.remove("is-sort-target");
                });
                tile.addEventListener("drop", event => {
                    if (!draggedId || draggedId === item.id || !item.saved) return;
                    event.preventDefault();
                    const sourceIdx = coordinates.findIndex(v => v.id === draggedId);
                    const targetIdx = coordinates.findIndex(v => v.id === item.id);
                    clearDragVisuals();
                    if (sourceIdx < 0 || targetIdx < 0 || sourceIdx === targetIdx) return;
                    const [moved] = coordinates.splice(sourceIdx, 1);
                    const insertIdx = coordinates.findIndex(v => v.id === item.id);
                    moved.folderId = item.folderId;
                    coordinates.splice(insertIdx < 0 ? coordinates.length : insertIdx, 0, moved);
                    void persistPlacement(moved, "已调整位置顺序");
                });
            }
            nodes.list.append(tile);
        }
    }

    function renderFolderChipMenu() {
        if (!nodes.folderMenu) return;
        const current = selectedCoordinate();
        const currentFolderId = current?.folderId || "";
        nodes.folderMenu.replaceChildren();

        const makeChoice = (id, label, showIcon) => {
            const btn = document.createElement("button");
            btn.type = "button";
            btn.className = "coord-popover-item";
            btn.setAttribute("role", "menuitem");
            if (currentFolderId === id) btn.classList.add("is-selected");
            if (showIcon) btn.innerHTML = FOLDER_ICON_SVG;
            const span = document.createElement("span");
            span.textContent = label;
            btn.append(span);
            btn.addEventListener("click", () => {
                setFolderChipOpen(false);
                if (!current || current.folderId === id) return;
                if (!current.saved) {
                    current.folderId = id;
                    syncFolderChipDisplay(current);
                    syncCurrentLocationPill();
                    renderLibrary();
                    return;
                }
                const idx = coordinates.indexOf(current);
                if (idx >= 0) {
                    coordinates.splice(idx, 1);
                    current.folderId = id;
                    coordinates.push(current);
                }
                syncFolderChipDisplay(current);
                void persistPlacement(current, `已移至「${label}」`);
            });
            return btn;
        };

        for (const folder of folders) {
            nodes.folderMenu.append(makeChoice(folder.id, folder.name, true));
        }
        if (folders.length) {
            const div = document.createElement("div");
            div.className = "coord-popover-divider";
            div.setAttribute("role", "separator");
            nodes.folderMenu.append(div);
        }
        nodes.folderMenu.append(makeChoice("", "未分组", false));
    }

    function syncFolderChipDisplay(coordinate) {
        if (!nodes.folderCurrent) return;
        nodes.folderCurrent.textContent = folderNameById(coordinate?.folderId || "");
    }

    function updateMetaPill() {
        if (!nodes.metaPill) return;
        const kind = state.editorKind || selectedCoordinate()?.kind || "point";
        if (kind === "region") {
            const r = readRegionFields(nodes.region);
            if (r) {
                const dx = Math.abs(r.second.x - r.first.x) + 1;
                const dy = Math.abs(r.second.y - r.first.y) + 1;
                const dz = Math.abs(r.second.z - r.first.z) + 1;
                nodes.metaPill.textContent = `${dx} × ${dy} × ${dz} 格`;
                nodes.metaPill.classList.add("mono-num");
                nodes.metaPill.hidden = false;
                return;
            }
        } else if (kind === "category-zone") {
            const modeText = scanEditor?.getSetupMode?.() === "scan" ? "扫描生成" : "手动配置";
            const count = nodes.categoryBindings?.children?.length || 0;
            nodes.metaPill.textContent = count > 0 ? `${modeText} · ${count} 组/片` : modeText;
            nodes.metaPill.classList.remove("mono-num");
            nodes.metaPill.hidden = false;
            return;
        }
        nodes.metaPill.hidden = true;
    }

    function syncHeaderActionsForKind(coordinate) {
        const kind = state.editorKind || coordinate?.kind || "point";
        nodes.form.querySelectorAll("[data-action-for]").forEach(el => {
            const allowed = String(el.dataset.actionFor || "").split(",").map(s => s.trim());
            const match = allowed.includes(kind);
            if (el === nodes.regionReadProjection) {
                el.hidden = !match || !directory?.litematicaInstalled;
            } else if (el === nodes.overviewRefreshMarkers) {
                // coordinate-scan.js manages exact visibility of overviewRefreshMarkers when kind === category-zone
                if (!match) el.hidden = true;
            } else {
                el.hidden = !match;
            }
        });
        syncSaveButtonVisibility(coordinate);
    }

    function syncSaveButtonVisibility(coordinate) {
        if (!nodes.saveBtn) return;
        const current = coordinate || selectedCoordinate();
        if (!current || isReadOnly()) {
            nodes.saveBtn.hidden = true;
            return;
        }
        if (!current.saved) {
            nodes.saveBtn.hidden = false;
            nodes.saveBtn.textContent = `保存新${kindLabel(current.kind)}`;
        } else {
            nodes.saveBtn.hidden = true;
        }
    }

    // ==================== 编辑器填充 ====================
    /** @param {boolean} enabled */
    function syncRegionStorageToggle(enabled) {
        const active = Boolean(enabled);
        if (nodes.regionStorageEnabled) {
            nodes.regionStorageEnabled.checked = active;
            nodes.regionStorageEnabled.setAttribute("aria-expanded", String(active));
        }
        if (nodes.regionStorageDesc) {
            nodes.regionStorageDesc.textContent = active
                ? "已作为储存区启用，可被归档或补给任务直接选用"
                : "关闭时仅为普通功能区（工作区、临时暂存区、空盒仓库等）";
        }
        if (nodes.regionStorageModeField) {
            nodes.regionStorageModeField.hidden = !active;
        }
        if (nodes.regionStorageMode) {
            nodes.regionStorageMode.disabled = !active;
        }
        syncRegionModeButtons();
    }

    function syncRegionModeButtons() {
        const val = nodes.regionStorageMode?.value || "NORMAL";
        nodes.regionModeButtons.forEach(btn => {
            btn.setAttribute("aria-checked", String(btn.dataset.regionMode === val));
        });
    }

    function syncInlineTitleWidth() {
        const val = nodes.name?.value || nodes.name?.placeholder || "";
        let units = 0;
        for (const ch of val) units += /[\u0000-\u00ff]/.test(ch) ? 0.62 : 1.05;
        if (nodes.name) nodes.name.style.width = `${Math.min(22, Math.max(5.5, units + 1.4)).toFixed(1)}em`;
    }

    /** @param {Coordinate} coordinate */
    function populateEditor(coordinate) {
        projectionRequest = null;
        cancelAutoSave();
        const kind = state.editorKind || coordinate.kind || "point";
        nodes.form.dataset.editorKind = kind;
        nodes.kind.value = kind;
        if (nodes.editorKindDot) nodes.editorKindDot.dataset.type = dotTypeForKind(kind);
        if (nodes.title) nodes.title.textContent = coordinate.name?.trim() || `${kindLabel(kind)}编辑`;
        nodes.name.value = coordinate.name || "";
        syncInlineTitleWidth();
        syncFolderChipDisplay(coordinate);

        if (nodes.stageBadge && kind !== "category-zone") {
            nodes.stageBadge.hidden = true;
            nodes.stageBadge.textContent = "";
        }
        if (nodes.jumpApply && kind !== "category-zone") {
            nodes.jumpApply.hidden = true;
        }

        if (kind === "category-zone") {
            const setupSelect = document.querySelector("#category-setup-mode");
            if (setupSelect) {
                setupSelect.value = coordinate.setupMode
                    || (coordinate.saved && !coordinate.scan ? "manual" : "scan");
            }
            writeRegionFields(nodes.categoryOverall, coordinate.overallRegion || emptyRegion());
            writeCategoryOptions(coordinate.categoryOptions || defaultCategoryOptions());
            renderCategoryBindings(coordinate.bindings || [emptyBinding()]);
        }

        setFieldGroupEnabled(nodes.pointSection, kind === "point");
        setFieldGroupEnabled(nodes.regionFields, kind === "region");
        setFieldGroupEnabled(nodes.categoryFields, kind === "category-zone");
        if (nodes.categorySetupRow) {
            nodes.categorySetupRow.hidden = true;
            nodes.categorySetupRow.querySelectorAll("input, select, button").forEach(control => {
                control.disabled = kind !== "category-zone";
            });
        }

        if (kind === "point") {
            nodes.x.value = String(coordinate.x ?? 0);
            nodes.y.value = String(coordinate.y ?? 64);
            nodes.z.value = String(coordinate.z ?? 0);
            nodes.radius.value = coordinate.radius == null ? "" : String(coordinate.radius);
        } else if (kind === "region") {
            writeRegionFields(nodes.region, coordinate.region || emptyRegion());
            if (nodes.regionStorageMode) {
                nodes.regionStorageMode.value = coordinate.storageMode || "NORMAL";
            }
            syncRegionStorageToggle(Boolean(coordinate.storageEnabled));
        } else {
            updateCategoryOptionState(globalCategoryContext, false);
            for (const card of nodes.categoryBindings.children) {
                updateCategoryOptionState(bindingOptions.get(card), false);
            }
        }

        syncHeaderActionsForKind(coordinate);
        updateMetaPill();
        scanEditor?.load(coordinate, kind);
        applyCoordinatePermissions();
    }

    function render() {
        renderLibrary();
        const coordinate = selectedCoordinate();
        const hasCoordinate = Boolean(coordinate);
        nodes.empty.hidden = !directory || hasCoordinate;
        nodes.content.hidden = !hasCoordinate;
        if (!coordinate) {
            document.dispatchEvent(new CustomEvent("stowling:scan-invalidate"));
            return;
        }
        if (coordinate.summary) {
            nodes.content.hidden = true;
            if (!busy) void writeAction(() => loadSelectedZone(coordinate), "分类区已读取");
            return;
        }
        if (!dirty) populateEditor(coordinate);
    }

    // ==================== 构造保存数据 & 自动保存引擎 ====================
    /** @param {boolean} silent @returns {Coordinate|null} */
    function buildCoordinateFromForm(silent = false) {
        const source = selectedCoordinate();
        if (!source) return null;
        const name = nodes.name.value.trim();
        if (!name) {
            if (!silent) setStatus("请填写名称。", "error");
            return null;
        }
        const coordinate = {...source, name, kind: state.editorKind || source.kind};
        if (coordinate.kind === "point") {
            const values = [nodes.x.value, nodes.y.value, nodes.z.value].map(integerValue);
            if (values.some(value => value === null)) {
                if (!silent) setStatus("请填写有效的整数坐标。", "error");
                return null;
            }
            [coordinate.x, coordinate.y, coordinate.z] = values;
            coordinate.radius = nodes.radius.value.trim() ? integerValue(nodes.radius.value) : null;
            if (nodes.radius.value.trim() && (coordinate.radius === null
                    || coordinate.radius < 0 || coordinate.radius > 128)) {
                if (!silent) setStatus("到达半径必须在 0 到 128 之间。", "error");
                return null;
            }
            return coordinate;
        }
        if (coordinate.kind === "region") {
            coordinate.region = readRegionFields(nodes.region);
            if (!coordinate.region) {
                if (!silent) setStatus("请填写完整的区域角点整数坐标。", "error");
                return null;
            }
            coordinate.storageEnabled = Boolean(nodes.regionStorageEnabled?.checked);
            coordinate.storageMode = nodes.regionStorageMode?.value || "NORMAL";
            return coordinate;
        }
        // category-zone:先校验表单参数（储存设置 / 识别规则），有错直接跳去展开对应子项，再校验单片应用状态
        const contexts = [globalCategoryContext, ...Array.from(
            nodes.categoryBindings.children, card => bindingOptions.get(card)
        )];
        if (!contexts.every(ctx => validateCategoryOptions(ctx, silent))) return null;
        if (scanEditor && !scanEditor.canSave()) {
            if (!silent) setStatus("请先在「单片画布」确认当前单片并应用。", "error");
            return null;
        }
        if (standingEditor && !standingEditor.valid()) {
            if (!silent) setStatus("请为每个站位选择有效的识别区与储存区。", "error");
            return null;
        }
        coordinate.overallRegion = readRegionFields(nodes.categoryOverall);
        coordinate.bindings = readCategoryBindings(silent);
        coordinate.categoryOptions = readCategoryOptions();
        if (!coordinate.overallRegion || !coordinate.bindings) {
            if (!silent) setStatus("请填写总选区、识别区和储存区的整数坐标。", "error");
            return null;
        }
        try {
            Object.assign(coordinate, scanEditor.snapshot());
        } catch (error) {
            if (!silent) setStatus(error.message, "error");
            return null;
        }
        const realSupportAssignments = supportController?.getSaveAssignments?.();
        if (Array.isArray(realSupportAssignments)) {
            coordinate.supportBlockAssignments = realSupportAssignments;
        }
        return coordinate;
    }

    function cancelAutoSave() {
        if (autoSaveTimer) {
            clearTimeout(autoSaveTimer);
            autoSaveTimer = null;
        }
        autoSaveQueued = false;
    }

    /** @param {number} [delayMs] */
    function scheduleAutoSave(delayMs = 550) {
        const current = selectedCoordinate();
        if (!current || !current.saved || isReadOnly() || !S.isConnected()) return;
        if (autoSaveTimer) {
            clearTimeout(autoSaveTimer);
            autoSaveTimer = null;
        }
        if (delayMs <= 0) {
            void runAutoSave();
            return;
        }
        setSaveIndicator("等待保存…");
        autoSaveTimer = setTimeout(() => {
            autoSaveTimer = null;
            void runAutoSave();
        }, delayMs);
    }

    /** Background debounced auto-save for already-saved resources (never steals focus!) */
    async function runAutoSave() {
        const source = selectedCoordinate();
        if (!source || !source.saved || isReadOnly() || !S.isConnected()) return;
        if (busy || autoSaveInFlight) {
            autoSaveQueued = true;
            return;
        }
        const candidate = buildCoordinateFromForm(true);
        if (!candidate) {
            if (source.kind === "category-zone" && scanEditor && !scanEditor.canSave()) {
                setSaveIndicator("需先确认单片并应用");
            }
            return;
        }
        let body;
        try {
            body = Model.payload(candidate);
        } catch (error) {
            setSaveIndicator(error.message || "待补全有效输入", "error");
            return;
        }
        const savingId = source.id;
        autoSaveInFlight = true;
        autoSaveQueued = false;
        setSaveIndicator("正在自动保存…");
        try {
            const path = Model.route(candidate) + "/" + savingId;
            const response = await send(path, "PUT", body, true);
            const live = coordinates.find(item => item.id === savingId);
            if (live) {
                Object.assign(live, candidate, {saved: true});
                if (directory) {
                    if (candidate.kind === "point" && Array.isArray(response.coordinates)) {
                        directory = {...directory, revision: response.revision, coordinates: response.coordinates};
                    } else if (candidate.kind === "region" && Array.isArray(response.regions)) {
                        directory = {...directory, revision: response.revision, regions: response.regions};
                    } else if (candidate.kind === "category-zone" && Array.isArray(response.categoryZones)) {
                        directory = {...directory, revision: response.revision, categoryZones: response.categoryZones};
                        const updated = Model.resources({
                            categoryZones: response.categoryZones.filter(z => z.id === savingId && !z.summary),
                            catalog: directory.catalog
                        })[0];
                        if (updated) Object.assign(live, updated);
                    }
                }
            }
            if (!autoSaveQueued && state.selectedId === savingId) {
                dirty = false;
                syncCurrentLocationPill();
                const tileName = nodes.list?.querySelector(
                    `.coordinate-item[data-coordinate-id="${CSS.escape(savingId)}"] .coordinate-item-name`
                );
                if (tileName && live) tileName.textContent = live.name;
                setSaveIndicator("已自动保存", "", true);
            }
        } catch (error) {
            const msg = error.code === "revision_conflict"
                ? "配置已被外部修改，请刷新页面后重试"
                : error.message || "自动保存失败";
            setStatus(msg, "error");
            if (nodes.saveBtn && state.selectedId === savingId) {
                nodes.saveBtn.hidden = false;
                nodes.saveBtn.textContent = "重试保存";
            }
        } finally {
            autoSaveInFlight = false;
            if (autoSaveQueued && state.selectedId === savingId) {
                autoSaveQueued = false;
                scheduleAutoSave(220);
            }
        }
    }

    /** Explicit save for newly created unsaved drafts (or retry after error) */
    async function saveCoordinate() {
        const source = selectedCoordinate();
        if (!source || busy) return;
        cancelAutoSave();
        const coordinate = buildCoordinateFromForm(false);
        if (!coordinate) return;
        await writeAction(async () => {
            const body = Model.payload(coordinate);
            const previous = new Set(coordinates.filter(item => item.saved).map(item => item.id));
            const path = Model.route(coordinate) + (source.saved ? "/" + source.id : "");
            const response = await send(path, source.saved ? "PUT" : "POST", body, Boolean(source.saved));
            const collection = coordinate.kind === "point" ? response.coordinates
                : coordinate.kind === "region" ? response.regions
                    : response.categoryZones;
            const id = source.saved ? source.id : collection.find(item => !previous.has(item.id))?.id;
            if (!id) throw new Error("资源已保存，请重新读取目录。");
            state.selectedId = id;
            dirty = false;
            const srcIdx = coordinates.indexOf(source);
            if (srcIdx >= 0) coordinates.splice(srcIdx, 1);
            if (!source.saved && source.folderId) {
                await send("/v1/coordinate-resources", "PUT", {
                    resourceRef: Model.ref({...coordinate, id}),
                    folderId: source.folderId,
                    beforeRef: null
                }, true);
                await loadDirectory();
                return;
            }
            const returnedFullZone = coordinate.kind === "category-zone"
                && Array.isArray(response.categoryZones)
                && response.categoryZones.some(item => item.id === id && !item.summary);
            if (returnedFullZone && directory?.catalog) {
                const drafts = coordinates.filter(item => !item.saved);
                directory = {
                    ...directory,
                    revision: response.revision || directory.revision,
                    categoryZones: response.categoryZones
                };
                coordinates.splice(0, coordinates.length, ...drafts, ...Model.resources(directory));
                render();
                return;
            }
            await loadDirectory();
        }, `${kindLabel(coordinate.kind)}已保存`);
    }

    // ==================== 新建、复制、删除、文件夹操作 ====================
    /** @param {string} kind @returns {Coordinate} */
    function newCoordinate(kind) {
        const targetFolderId = (activeFolderTab !== "all" && activeFolderTab !== "ungrouped"
            && folders.some(f => f.id === activeFolderTab)) ? activeFolderTab : "";
        const base = {
            id: nextId(),
            name: `新${kindLabel(kind)}`,
            kind,
            folderId: targetFolderId,
            saved: false
        };
        if (kind === "point") return {...base, x: 0, y: 64, z: 0, radius: 3};
        if (kind === "region") return {...base, region: emptyRegion(), storageEnabled: false, storageMode: "NORMAL"};
        return {
            ...base,
            setupMode: "scan",
            overallRegion: emptyRegion(),
            bindings: [emptyBinding()],
            categoryOptions: defaultCategoryOptions()
        };
    }

    function createDraftCoordinate(kind) {
        setAddMenuOpen(false);
        if (!leaveEditor()) return;
        organizeMode = false;
        checkedIds.clear();
        state.editorKind = kind;
        const coordinate = newCoordinate(kind);
        dirty = false;
        coordinates.unshift(coordinate);
        state.selectedId = coordinate.id;
        setStatus(`已创建${kindLabel(kind)}草稿，填好后点击右上角「保存新${kindLabel(kind)}」。`, "");
        render();
        nodes.name.focus();
        nodes.name.select();
    }

    function duplicateCoordinate() {
        setZoneMoreOpen(false);
        if (!leaveEditor()) return;
        const source = selectedCoordinate();
        if (!source) return;
        if (source.summary) {
            setStatus("请等待分类区读取详情后再复制。", "error");
            return;
        }
        const copy = {...Model.copy(source), id: nextId(), saved: false, name: `${source.name} 副本`};
        if (source.kind === "category-zone" && state.editorKind === "category-zone") {
            try {
                const snapshot = scanEditor.snapshot();
                delete snapshot.reverifyScanOnSave;
                if (source.scan || snapshot.setupMode === "scan") {
                    Object.assign(copy, snapshot, {
                        bindings: readCategoryBindings(),
                        categoryOptions: readCategoryOptions(),
                        overallRegion: readRegionFields(nodes.categoryOverall),
                        name: `${nodes.name.value.trim() || source.name} 副本`
                    });
                    const currentAssignments = supportController?.getSaveAssignments?.();
                    if (Array.isArray(currentAssignments)) {
                        copy.supportBlockAssignments = Model.copy(currentAssignments);
                    }
                }
            } catch (error) {
                setStatus(error.message, "error");
                return;
            }
        }
        dirty = false;
        coordinates.splice(coordinates.indexOf(source) + 1, 0, copy);
        state.selectedId = copy.id;
        state.editorKind = copy.kind;
        setStatus(`已复制${kindLabel(copy.kind)}，修改后点击右上角保存。`, "");
        render();
        nodes.name.focus();
        nodes.name.select();
    }

    async function deleteCoordinate() {
        setZoneMoreOpen(false);
        const coordinate = selectedCoordinate();
        if (!coordinate || busy || !window.confirm(`确认删除「${coordinate.name}」？`)) return;
        cancelAutoSave();
        if (!coordinate.saved) {
            coordinates.splice(coordinates.indexOf(coordinate), 1);
            dirty = false;
            state.selectedId = coordinates[0]?.id || "";
            state.editorKind = coordinates[0]?.kind || "point";
            render();
            return;
        }
        await writeAction(async () => {
            await send(Model.route(coordinate) + "/" + coordinate.id, "DELETE", {}, true);
            dirty = false;
            state.selectedId = "";
            await loadDirectory();
        }, `${kindLabel(coordinate.kind)}已删除`);
    }

    function leaveEditor() {
        if (busy) return false;
        const current = selectedCoordinate();
        if (current && !current.saved) {
            if (!window.confirm(`新建${kindLabel(current.kind)}「${nodes.name.value.trim() || current.name}」尚未保存，放弃草稿并继续？`)) {
                return false;
            }
            const idx = coordinates.indexOf(current);
            if (idx >= 0) coordinates.splice(idx, 1);
        } else if (dirty && current?.saved) {
            // Flush any debounced edit before switching
            if (autoSaveTimer) {
                clearTimeout(autoSaveTimer);
                autoSaveTimer = null;
                void runAutoSave();
            } else if (current.kind === "category-zone" && scanEditor && !scanEditor.canSave()) {
                if (!window.confirm("当前单片或识别规则尚未确认应用，放弃修改并切换位置？")) {
                    return false;
                }
            }
        }
        projectionRequest = null;
        dirty = false;
        supportController?.invalidateQueries?.();
        return true;
    }

    function showFolderForm() {
        if (busy || isReadOnly()) return;
        nodes.folderForm.hidden = false;
        nodes.addFolder.hidden = true;
        nodes.folderName.value = "";
        nodes.folderName.focus();
    }

    function hideFolderForm() {
        nodes.folderForm.hidden = true;
        if (!isReadOnly()) nodes.addFolder.hidden = false;
        nodes.folderName.value = "";
    }

    async function createFolder() {
        const name = nodes.folderName.value.trim();
        if (!name) return;
        await writeAction(async () => {
            await send("/v1/coordinate-folders", "POST", {name}, true);
            await loadDirectory(false);
            const created = folders.find(f => f.name === name);
            if (created) activeFolderTab = created.id;
            hideFolderForm();
            renderLibrary();
        }, `已新建文件夹「${name}」`);
    }

    async function finishRenameFolder(folder, rawName) {
        const nextName = rawName.trim();
        renamingFolderTabId = "";
        if (!nextName) {
            setStatus("文件夹名称不能为空。", "error");
            renderOrganizeBar();
            return;
        }
        if (nextName === folder.name) {
            renderOrganizeBar();
            return;
        }
        await writeAction(async () => {
            await send(`/v1/coordinate-folders/${encodeURIComponent(folder.id)}`, "PUT", {name: nextName}, true);
            await loadDirectory(false);
            syncFolderChipDisplay(selectedCoordinate());
            renderLibrary();
        }, `文件夹已重命名为「${nextName}」`);
    }

    async function deleteFolder(folder) {
        if (busy) return;
        const movedCount = coordinates.filter(v => v.folderId === folder.id).length;
        const msg = movedCount > 0
            ? `删除文件夹「${folder.name}」？其中的 ${movedCount} 个位置会安全退回未分组，不会被删除。`
            : `删除空文件夹「${folder.name}」？`;
        if (!window.confirm(msg)) return;
        await writeAction(async () => {
            await send(`/v1/coordinate-folders/${encodeURIComponent(folder.id)}`, "DELETE", {}, true);
            for (const c of coordinates) {
                if (!c.saved && c.folderId === folder.id) c.folderId = "";
            }
            if (activeFolderTab === folder.id) activeFolderTab = "all";
            renamingFolderTabId = "";
            await loadDirectory(false);
            syncFolderChipDisplay(selectedCoordinate());
            renderLibrary();
        }, movedCount > 0
            ? `已删除文件夹「${folder.name}」，${movedCount} 个位置已移回未分组`
            : `已删除文件夹「${folder.name}」`);
    }

    async function persistPlacement(moved, message = "分组已自动保存") {
        const siblings = coordinates.filter(item => item.saved && item.folderId === moved.folderId);
        const next = siblings[siblings.indexOf(moved) + 1];
        const success = await writeAction(async () => {
            await send("/v1/coordinate-resources", "PUT", {
                resourceRef: Model.ref(moved),
                folderId: moved.folderId || null,
                beforeRef: next ? Model.ref(next) : null
            }, true);
            await loadDirectory(false);
        }, message);
        if (!success && directory) {
            const drafts = coordinates.filter(item => !item.saved);
            coordinates.splice(0, coordinates.length, ...drafts, ...Model.resources(directory));
            renderLibrary();
        }
        syncFolderChipDisplay(selectedCoordinate());
    }

    async function batchMoveChecked(targetFolderId, label) {
        const items = coordinates.filter(item => item.saved && checkedIds.has(item.id));
        if (!items.length || busy) return;
        await writeAction(async () => {
            for (const item of items) {
                if (item.folderId === targetFolderId) continue;
                await send("/v1/coordinate-resources", "PUT", {
                    resourceRef: Model.ref(item),
                    folderId: targetFolderId || null,
                    beforeRef: null
                }, true);
            }
            checkedIds.clear();
            await loadDirectory(false);
            syncFolderChipDisplay(selectedCoordinate());
            renderLibrary();
        }, `已将 ${items.length} 个位置移至「${label}」`);
    }

    // ==================== 目录读取、接口同步与权限 ====================
    function populateCacheOptions(context) {
        const control = context.selects.find(item => item.key === "noCacheLocation");
        if (!control) return;
        const current = control.menu.querySelector(".category-select-option").cloneNode(true);
        const defaultOpt = new Option("当前储存箱内", "inside-box");
        defaultOpt.dataset.cleanLabel = "当前储存箱内";
        control.select.replaceChildren(defaultOpt);
        control.menu.replaceChildren(current);
        for (const resource of coordinates.filter(item => item.saved
                && ["point", "region"].includes(item.kind))) {
            const ref = Model.ref(resource);
            const optNode = new Option(resource.name, ref);
            optNode.dataset.cleanLabel = resource.name;
            optNode.dataset.resourceType = resource.kind === "point" ? "point" : "region";
            optNode.dataset.resourceFolder = folderNameForRef(ref);
            const meta = resourceMetaText(resource);
            if (meta) optNode.dataset.resourceMeta = meta;
            control.select.append(optNode);
            const option = current.cloneNode(true);
            option.dataset.categoryValue = ref;
            option.setAttribute("aria-selected", "false");
            option.tabIndex = -1;
            const text = option.querySelector("span");
            text.replaceChildren(document.createTextNode(resource.name));
            const detail = document.createElement("small");
            detail.textContent = kindLabel(resource.kind);
            text.append(detail);
            control.menu.append(option);
        }
        control.options = Array.from(control.menu.children);
    }

    function populateUnstackableOverflow(context, saved) {
        const control = context.selects.find(item => item.key === "unstackableOverflowRef");
        if (!control) return;
        const empty = control.menu.firstElementChild.cloneNode(true);
        const defaultOpt = new Option("不设置", "");
        defaultOpt.dataset.cleanLabel = "不设置";
        control.select.replaceChildren(defaultOpt);
        control.menu.replaceChildren(empty);
        const resources = coordinates.filter(item => item.saved && ["point", "region"].includes(item.kind));
        const choices = resources.map(item => [Model.ref(item), item.name, kindLabel(item.kind), item]);
        if (saved && !choices.some(item => item[0] === saved)) {
            choices.push([saved, "原溢出位置已删除，请重新选择", "失效引用", null]);
        }
        for (const [ref, name, description, resource] of choices) {
            const optNode = new Option(name, ref);
            optNode.dataset.cleanLabel = name;
            if (resource) {
                optNode.dataset.resourceType = resource.kind === "point" ? "point" : "region";
                optNode.dataset.resourceFolder = folderNameForRef(ref);
                const meta = resourceMetaText(resource);
                if (meta) optNode.dataset.resourceMeta = meta;
            } else {
                optNode.dataset.resourceMeta = "已删除";
            }
            control.select.add(optNode);
            const option = empty.cloneNode(true);
            option.dataset.categoryValue = ref;
            option.querySelector("span").replaceChildren(document.createTextNode(name));
            const help = document.createElement("small");
            help.textContent = description;
            option.querySelector("span").append(help);
            control.menu.append(option);
        }
        control.options = Array.from(control.menu.children);
    }

    async function loadSelectedZone(item) {
        const detail = await S.request("/v1/coordinate-resources", {view: "zone:" + item.id});
        if (detail.revision !== directory.revision) {
            throw new Error("坐标已经变化，请刷新后再编辑。");
        }
        const zone = detail.categoryZones.find(value => value.id === item.id);
        if (!zone) throw new Error("分类区已不存在，请刷新。");
        const index = directory.categoryZones.findIndex(value => value.id === item.id);
        directory.categoryZones[index] = zone;
        Object.assign(item, Model.resources({categoryZones: [zone], catalog: directory.catalog})[0]);
        delete item.summary;
        if (selectedCoordinate() === item) render();
    }

    async function loadDirectory(refreshEditor = true) {
        const response = await S.request("/v1/coordinate-resources", {view: "library"});
        nodes.form.querySelectorAll(".projection-actions").forEach(row => {
            row.hidden = !response.litematicaInstalled;
        });
        if (nodes.regionReadProjection && state.editorKind === "region") {
            nodes.regionReadProjection.hidden = !response.litematicaInstalled;
        }
        if (!refreshEditor && selectedCoordinate()?.kind === "category-zone") {
            if (response.revision !== directory.revision) {
                throw new Error("坐标已经变化，请刷新后再编辑。");
            }
            const zone = directory.categoryZones.find(item => item.id === state.selectedId);
            const index = response.categoryZones.findIndex(item => item.id === state.selectedId);
            if (zone && !zone.summary && index >= 0) response.categoryZones[index] = zone;
        }
        const drafts = coordinates.filter(item => !item.saved);
        directory = response;
        const order = response.catalog.order || [];
        const folderValues = response.catalog.folders.map(folder => ({...folder}));
        const rank = folder => {
            const index = order.indexOf("folder:" + folder.id);
            return index < 0 ? order.length : index;
        };
        folderValues.sort((left, right) => rank(left) - rank(right));
        folders.splice(0, folders.length, ...folderValues);
        coordinates.splice(0, coordinates.length, ...drafts, ...Model.resources(response));
        if (!selectedCoordinate()) {
            const kind = {"#coordinate-points": "point", "#regions": "region",
                "#category-zones": "category-zone"}[window.location.hash];
            const selected = coordinates.find(item => item.kind === kind) || coordinates[0];
            state.selectedId = selected?.id || "";
            state.editorKind = selected?.kind || kind || "point";
        }
        if (refreshEditor && selectedCoordinate()?.summary) await loadSelectedZone(selectedCoordinate());
        else if (refreshEditor) render();
        else renderLibrary();
    }

    async function send(path, method, body, revision = false) {
        const response = await S.request(path, {
            method, headers: {"Content-Type": "application/json"},
            body: JSON.stringify({...body, ...(revision ? {revision: directory.revision} : {})})
        });
        directory = {...directory, revision: response.revision};
        document.dispatchEvent(new CustomEvent("stowling:coordinate-directory-saved", {
            detail: {revision: response.revision}
        }));
        return response;
    }

    async function writeAction(action, message) {
        if (busy || !S.isConnected()) return false;
        closeAllPopovers();
        busy = true;
        nodes.form.inert = true;
        nodes.list.inert = true;
        nodes.folderForm.inert = true;
        if (nodes.add) nodes.add.disabled = true;
        if (nodes.addFolder) nodes.addFolder.disabled = true;
        nodes.editorCard?.setAttribute("aria-busy", "true");
        setSaveIndicator("正在同步…");
        try {
            await action();
            if (message) setSaveIndicator(message, "", true);
            if (nodes.noticeBar && nodes.status.dataset.scanBlocked !== "true") {
                nodes.noticeBar.hidden = !selectedCoordinate() || selectedCoordinate().saved;
            }
            return true;
        } catch (error) {
            const msg = error.code === "revision_conflict"
                ? "配置已被外部修改，当前修改已保留。请刷新页面后再试。"
                : error.message || "操作失败，请重试。";
            setStatus(msg, "error");
            S.handleError(error, "坐标资源操作失败");
            return false;
        } finally {
            busy = false;
            nodes.form.inert = false;
            nodes.list.inert = false;
            nodes.folderForm.inert = false;
            if (nodes.add) nodes.add.disabled = false;
            if (nodes.addFolder) nodes.addFolder.disabled = false;
            nodes.editorCard?.setAttribute("aria-busy", "false");
            applyCoordinatePermissions();
        }
    }

    function applyCoordinatePermissions() {
        const readOnly = isReadOnly();
        const existingBanner = document.querySelector("#coordinate-readonly-banner");
        if (!readOnly) {
            existingBanner?.remove();
            return;
        }
        if (!existingBanner && nodes.shell) {
            const banner = S.element(
                "p", "auth-readonly-banner",
                "当前账号仅有坐标查看权限，不可新增、修改、删除或发起扫描。"
            );
            banner.id = "coordinate-readonly-banner";
            nodes.shell.before(banner);
        }
        if (nodes.add) nodes.add.hidden = true;
        if (nodes.addFolder) nodes.addFolder.hidden = true;
        if (nodes.organizeToggle) nodes.organizeToggle.hidden = true;
        if (nodes.folderForm) nodes.folderForm.inert = true;
        if (nodes.form) nodes.form.inert = true;
    }

    // ==================== 扫描诊断日志弹窗 ====================
    function openScanLogModal() {
        setZoneMoreOpen(false);
        if (!nodes.scanLogModal) return;
        nodes.scanLogModal.hidden = false;
        if (nodes.scanLogContent) nodes.scanLogContent.hidden = false;
        scanEditor?.refreshDiagnostics?.();
        nodes.scanLogModalClose?.focus();
    }

    function closeScanLogModal() {
        if (!nodes.scanLogModal) return;
        nodes.scanLogModal.hidden = true;
    }

    // ==================== 绑定选项交互 ====================
    function bindCategoryOptions(context) {
        const fields = context.fields;
        fields["quota-unit"]?.addEventListener("change", () => {
            updateCategoryOptionState(context, false);
            if (context === globalCategoryContext) scanEditor?.markStorageChanged?.();
        });
        context.quotaUnitButtons?.forEach(btn => {
            btn.addEventListener("click", () => {
                const nextUnit = btn.dataset.quotaUnit;
                if (!nextUnit || fields["quota-unit"].value === nextUnit) return;
                fields["quota-unit"].value = nextUnit;
                if (nextUnit === "percent") {
                    const slots = fields["bulk-stacks"].valueAsNumber || 0;
                    fields["bulk-percent"].value = String(Math.min(100, Math.max(0, Math.round(slots * 100 / 54))));
                } else {
                    const pct = fields["bulk-percent"].valueAsNumber || 0;
                    fields["bulk-stacks"].value = String(Math.min(54, Math.max(0, Math.floor(pct * 54 / 100))));
                }
                fields["quota-unit"].dispatchEvent(new Event("change", {bubbles: true}));
            });
        });
        fields["bulk-range"]?.addEventListener("input", () => {
            const percent = fields["quota-unit"].value === "percent";
            const target = fields[percent ? "bulk-percent" : "bulk-stacks"];
            target.value = fields["bulk-range"].value;
            showArrangement(fields);
            if (context === globalCategoryContext) {
                scanEditor?.refreshOverviewOnly?.();
                scheduleAutoSave(450);
            }
        });
        fields["bulk-range"]?.addEventListener("change", () => {
            if (context === globalCategoryContext) scanEditor?.markStorageChanged?.();
        });
        for (const key of ["bulk-stacks", "bulk-percent", "arrangement"]) {
            fields[key]?.addEventListener("input", () => showArrangement(fields));
        }
        context.stepperButtons?.forEach(btn => {
            btn.addEventListener("click", () => {
                const input = fields["per-item-stacks"];
                if (!input || input.disabled) return;
                const delta = btn.classList.contains("stepper-dec") ? -1 : 1;
                const cur = Number.isFinite(input.valueAsNumber) ? input.valueAsNumber : 3;
                const next = Math.max(1, Math.min(54, cur + delta));
                if (next === cur) return;
                input.value = String(next);
                input.dispatchEvent(new Event("input", {bubbles: true}));
                input.dispatchEvent(new Event("change", {bubbles: true}));
            });
        });

        for (const control of context.selects) {
            bindCategorySelect(control, () => {
                if (control.key === "arrangement") {
                    showArrangement(fields);
                    if (context === globalCategoryContext) scanEditor?.markStorageChanged?.();
                    return;
                }
                if (control.key === "noCacheLocation") {
                    if (context === globalCategoryContext) scanEditor?.markStorageChanged?.();
                    return;
                }
                if ([fields["storage-method"], fields["recognition-mode"]].includes(control.select)) {
                    updateCategoryOptionState(context);
                    if (context === globalCategoryContext) {
                        for (const card of nodes.categoryBindings.children) {
                            updateCategoryOptionState(bindingOptions.get(card), false);
                        }
                    }
                }
            });
        }

        fields["recognition-expand"]?.addEventListener("click", () => {
            setRecognitionGroupOpen(context, !context.recognitionExpanded);
        });
        for (const [key, toggle, stateKey] of [
            ["positions", "ignore-positions", "positionsExpanded"],
            ["repeats", "ignore-repeated", "repeatsExpanded"],
            ["bindings", "multi-bindings", "bindingsExpanded"]
        ]) {
            fields[`${key}-expand`]?.addEventListener("click", () => {
                if (!fields[toggle].checked) return;
                context[stateKey] = !context[stateKey];
                updateCustomRuleState(context);
            });
            fields[toggle]?.addEventListener("change", () => {
                context[stateKey] = fields[toggle].checked;
                if (fields[toggle].checked) {
                    if (key === "positions" && !fields["positions-list"].children.length) {
                        appendExcludedPosition(context);
                    }
                    if (key === "bindings" && !fields["rules-list"].children.length) {
                        appendItemBinding(context);
                    }
                }
                updateCustomRuleState(context);
            });
        }
        fields["add-position"]?.addEventListener("click", () => {
            appendExcludedPosition(context);
            dirty = true;
            updateCustomRuleState(context, false);
            fields["positions-list"].lastElementChild?.querySelector("input")?.focus();
        });
        fields["add-rule"]?.addEventListener("click", () => {
            appendItemBinding(context);
            dirty = true;
            updateCustomRuleState(context, false);
            fields["rules-list"].lastElementChild?.querySelector("input")?.focus();
        });
        fields["refill-loose"]?.addEventListener("change", () => {
            updateCategoryOptionState(context);
            if (context === globalCategoryContext) scanEditor?.markStorageChanged?.();
        });
        fields["refill-full"]?.addEventListener("change", () => {
            if (context === globalCategoryContext) scanEditor?.markStorageChanged?.();
        });
        fields["support-expand"]?.addEventListener("click", () => {
            if (!fields["ignore-support"].checked) return;
            context.supportExpanded = !context.supportExpanded;
            updateCategoryOptionState(context);
        });
        fields["ignore-support"]?.addEventListener("change", () => {
            context.supportExpanded = fields["ignore-support"].checked;
            updateCategoryOptionState(context);
            if (context === globalCategoryContext) supportController?.syncFromForm?.();
        });
        fields["support-block"]?.addEventListener("input", () => {
            if (context === globalCategoryContext) supportController?.syncFromForm?.();
        });
    }

    // ==================== 支撑方块控制器（纯真实模式，已移除演示样例） ====================
    function createSupportBlocksController() {
        const Adapter = window.StowlingSupportBlockAdapter;
        const section = document.querySelector("#support-blocks-section");
        if (!section || !Adapter) {
            return {
                beginSession() {}, syncFromZone() {}, syncFromForm() {},
                applyLiveSelection() {}, invalidateQueries() {},
                getQueryData: () => ({assignments: [], supportBlockIds: []}),
                getSummary: () => null, getSaveAssignments: () => null, focusItem() {}
            };
        }
        const searchInput = section.querySelector("#support-search");
        const countEl = section.querySelector("#support-count-summary");
        const toolbarRecheckBtn = section.querySelector("#support-toolbar-recheck");
        const addToggleBtn = section.querySelector("#support-add-toggle");
        const addPanel = section.querySelector("#support-add-panel");
        const presetHost = section.querySelector("#support-preset-chips");
        const customInput = section.querySelector("#support-custom-input");
        const customAddBtn = section.querySelector("#support-custom-add");
        const addCancelBtn = section.querySelector("#support-add-cancel");
        const loadingBanner = section.querySelector("#support-loading-banner");
        const zoneProblemEl = section.querySelector("#support-zone-problem");
        const zoneProblemText = section.querySelector("#support-zone-problem-text");
        const recheckBtn = section.querySelector("#support-recheck-btn");
        const legacyNotice = section.querySelector("#support-legacy-notice");
        const listHost = section.querySelector("#support-blocks-list");

        let sessionId = 0;
        let realContext = {
            sessionId: 0, zone: null, scanDraft: null, detectedSupportIds: [],
            scanning: false, applied: false, valid: false
        };
        let draftAssignments = new Map();
        let draftTouched = false;
        let manualQueryIds = new Set();
        let legacyRemovedIds = new Set();
        let liveSelection = null;
        let liveReceived = false;
        let wasAreaStale = false;
        let queryPending = false;
        let queryError = "";
        let queryGeneration = 0;
        let realState = null;
        let searchQuery = "";
        let addOpen = false;
        let pickingItemId = "";
        let pendingCandidatePos = null;
        let pendingCandidateDim = "";
        let pendingMatchSource = "";
        let pickerCoordInput = {x: "", y: "", z: ""};
        let pickerListOpen = false;
        let pickerListFilter = "all";
        let pickerListSearch = "";
        let pickerAutoFocus = false;
        let unbindingItemId = "";
        let highlightedItemId = "";
        let feedbackMessage = "";

        function resetPickerState() {
            pickingItemId = "";
            pendingCandidatePos = null;
            pendingCandidateDim = "";
            pendingMatchSource = "";
            pickerCoordInput = {x: "", y: "", z: ""};
            pickerListOpen = false;
            pickerListFilter = "all";
            pickerListSearch = "";
            pickerAutoFocus = false;
        }

        function parsePickerAxis(raw) {
            const trimmed = String(raw ?? "").trim();
            if (!/^[+-]?\d+$/.test(trimmed)) return null;
            const parsed = Number(trimmed);
            if (!Number.isInteger(parsed) || parsed < -2147483648 || parsed > 2147483647) return null;
            return parsed;
        }

        function parseSupportCoordPaste(raw) {
            const trimmed = String(raw || "").trim();
            if (!trimmed || /^[+-]?\d+$/.test(trimmed)) return null;
            if (S.isSetblockCommand?.(trimmed)) return S.parseCoordinateTriple(trimmed);
            const tpMatch = trimmed.match(
                /\btp\s+(?:@[a-z](?:\[[^\]]*\])?\s+|(?![+-]?\d+(?:\.\d+)?\b)[A-Za-z0-9_]+\s+)?([+-]?\d+(?:\.\d+)?)\s+([+-]?\d+(?:\.\d+)?)\s+([+-]?\d+(?:\.\d+)?)\b/i
            );
            const tokens = tpMatch
                ? [tpMatch[1], tpMatch[2], tpMatch[3]]
                : trimmed.replace(/[xyzXYZ]\s*[:=：]?/g, " ")
                    .split(/[\s,，;；/\\|()（）\[\]]+/).filter(Boolean);
            if (tokens.length !== 3) return null;
            const values = [];
            for (const token of tokens) {
                if (!/^[+-]?\d+(?:\.\d+)?$/.test(token)) return null;
                const parsed = Math.floor(Number(token));
                if (!Number.isFinite(parsed) || !Number.isInteger(parsed)
                        || parsed < -2147483648 || parsed > 2147483647) return null;
                values.push(parsed);
            }
            return values;
        }

        function candidateDistance(cand, pos) {
            let best = Math.hypot(cand.position.x - pos.x, cand.position.y - pos.y, cand.position.z - pos.z);
            if (Array.isArray(cand.storagePositions)) {
                for (const sp of cand.storagePositions) {
                    const d = Math.hypot(sp.x - pos.x, sp.y - pos.y, sp.z - pos.z);
                    if (d < best) best = d;
                }
            }
            return best;
        }

        function formatDistanceLabel(dist) {
            const rounded = Math.round(dist * 10) / 10;
            if (rounded === 0) return "相邻";
            return Number.isInteger(rounded) ? `距 ${rounded} 格` : `距约 ${rounded.toFixed(1)} 格`;
        }

        function sortCandidatesForList(candidates) {
            return [...candidates].sort((a, b) => {
                const aHasSlice = Number.isInteger(a.sliceIndex) && a.sliceIndex >= 0;
                const bHasSlice = Number.isInteger(b.sliceIndex) && b.sliceIndex >= 0;
                if (aHasSlice && bHasSlice && a.sliceIndex !== b.sliceIndex) return a.sliceIndex - b.sliceIndex;
                if (aHasSlice !== bHasSlice) return aHasSlice ? -1 : 1;
                if (a.position.y !== b.position.y) return a.position.y - b.position.y;
                if (a.position.x !== b.position.x) return a.position.x - b.position.x;
                return a.position.z - b.position.z;
            });
        }

        function evaluatePickerCoords(candidates, input) {
            const rawX = String(input?.x ?? "").trim();
            const rawY = String(input?.y ?? "").trim();
            const rawZ = String(input?.z ?? "").trim();
            if (!rawX && !rawY && !rawZ) return {status: "empty"};
            const partialOk = raw => raw === "" || /^[+-]?\d*$/.test(raw);
            if (!partialOk(rawX) || !partialOk(rawY) || !partialOk(rawZ)) return {status: "invalid"};
            const x = parsePickerAxis(rawX);
            const y = parsePickerAxis(rawY);
            const z = parsePickerAxis(rawZ);
            if (x === null || y === null || z === null) {
                const fullInvalid = [rawX, rawY, rawZ].some(raw =>
                    raw !== "" && raw !== "-" && raw !== "+" && parsePickerAxis(raw) === null);
                return {status: fullInvalid ? "invalid" : "incomplete"};
            }
            const pos = {x, y, z};
            const directMatch = candidates.find(cand => Adapter.samePosition(cand.position, pos));
            if (directMatch) {
                return directMatch.available
                    ? {status: "matched", matchSource: "direct", candidate: directMatch, pos}
                    : {status: "unavailable", candidate: directMatch, pos};
            }
            const storageMatches = candidates.filter(cand =>
                Array.isArray(cand.storagePositions)
                && cand.storagePositions.some(sp => Adapter.samePosition(sp, pos)));
            if (storageMatches.length) {
                const availMatches = storageMatches.filter(cand => cand.available);
                if (availMatches.length === 1) {
                    return {status: "matched", matchSource: "storage", candidate: availMatches[0], pos};
                }
                if (availMatches.length > 1) {
                    return {status: "ambiguous-storage", candidates: sortCandidatesForList(availMatches), pos};
                }
                return {status: "unavailable", candidate: storageMatches[0], pos};
            }
            const nearest = candidates
                .filter(cand => cand.available)
                .map(cand => ({cand, dist: candidateDistance(cand, pos)}))
                .sort((a, b) => {
                    if (a.dist !== b.dist) return a.dist - b.dist;
                    const aSlice = Number.isInteger(a.cand.sliceIndex) && a.cand.sliceIndex >= 0
                        ? a.cand.sliceIndex : Number.MAX_SAFE_INTEGER;
                    const bSlice = Number.isInteger(b.cand.sliceIndex) && b.cand.sliceIndex >= 0
                        ? b.cand.sliceIndex : Number.MAX_SAFE_INTEGER;
                    return aSlice - bSlice;
                })
                .slice(0, 3);
            return {status: "not-found", pos, nearest};
        }

        const zhToId = new Map(Object.entries(Adapter.BLOCK_ZH_NAMES).map(([id, zh]) => [zh, id]));

        S.onLeave?.(() => {
            queryGeneration++;
            queryPending = false;
        });

        function blockIconSvg(kind) {
            const svgs = {
                quartz: `<svg viewBox="0 0 24 24" aria-hidden="true"><rect x="3" y="3" width="18" height="18" rx="3" fill="#f3efe6" stroke="#b6afa0" stroke-width="1.5"/><path d="M6 8h6M12 15h6" stroke="#d1cabd" stroke-width="1.5" stroke-linecap="round"/></svg>`,
                stairs: `<svg viewBox="0 0 24 24" aria-hidden="true"><path d="M12 4h8v16H4v-8h8V4Z" fill="#f3efe6" stroke="#a69e8e" stroke-width="1.5" stroke-linejoin="round"/></svg>`,
                slab: `<svg viewBox="0 0 24 24" aria-hidden="true"><rect x="3" y="12" width="18" height="9" rx="2" fill="#f3efe6" stroke="#a69e8e" stroke-width="1.5"/></svg>`,
                glass: `<svg viewBox="0 0 24 24" aria-hidden="true"><rect x="3" y="3" width="18" height="18" rx="3" fill="#dbe9f4" fill-opacity=".45" stroke="#7c98ae" stroke-width="1.5"/><path d="m7 14 7-7m-1 10 4-4" stroke="#ffffff" stroke-width="1.6" stroke-linecap="round"/></svg>`,
                wood: `<svg viewBox="0 0 24 24" aria-hidden="true"><rect x="3" y="3" width="18" height="18" rx="3" fill="#d9ad73" stroke="#996b38" stroke-width="1.5"/><path d="M3 9h18M3 15h18" stroke="#b27f44" stroke-width="1.3"/></svg>`,
                stone: `<svg viewBox="0 0 24 24" aria-hidden="true"><rect x="3" y="3" width="18" height="18" rx="3" fill="#cfd3d6" stroke="#858c92" stroke-width="1.5"/><path d="M3 11h18M11 3v8M15 11v10" stroke="#9ea5ab" stroke-width="1.3"/></svg>`,
                block: `<svg viewBox="0 0 24 24" aria-hidden="true"><rect x="3" y="3" width="18" height="18" rx="3" fill="#e6ece7" stroke="#8aa092" stroke-width="1.5"/><circle cx="12" cy="12" r="3" fill="#9db4a5"/></svg>`
            };
            return svgs[kind] || svgs.block;
        }

        function attachLiveBlockIcon(host, itemId) {
            if (typeof S.itemIcon !== "function" || !Adapter.isResourceId(itemId)) return;
            void S.itemIcon(itemId).then(source => {
                if (!source || !host.isConnected) return;
                const img = document.createElement("img");
                img.src = source;
                img.alt = "";
                img.decoding = "async";
                host.replaceChildren(img);
            }).catch(() => {});
        }

        function createDisplayItemsChips(items) {
            const wrap = document.createElement("span");
            wrap.className = "support-display-chips";
            for (const raw of items || []) {
                const chip = document.createElement("span");
                chip.className = "support-display-chip";
                const text = document.createElement("span");
                text.textContent = Adapter.displayNameForBlock(raw);
                chip.append(text);
                if (typeof S.itemIcon === "function" && Adapter.isResourceId(raw)) {
                    void S.itemIcon(raw).then(source => {
                        if (!source || !chip.isConnected) return;
                        const img = document.createElement("img");
                        img.src = source;
                        img.alt = "";
                        img.decoding = "async";
                        chip.prepend(img);
                    }).catch(() => {});
                }
                wrap.append(chip);
            }
            return wrap;
        }

        function formatDisplayItemNames(items) {
            return (items || []).map(raw => Adapter.displayNameForBlock(raw)).join("、");
        }

        function formatPos(pos) {
            return pos ? `X ${pos.x}, Y ${pos.y}, Z ${pos.z}` : "";
        }

        function candidateHeading(cand) {
            if (!cand) return "";
            if (cand.sliceIndex === -1 || !cand.columnLabel) return formatPos(cand.position);
            return cand.columnLabel;
        }

        function findMatchedCandidate(item, pos = item?.selectedPosition,
            dim = item?.selectedDimension || item?.dimension) {
            if (!pos || !Array.isArray(item?.candidates)) return null;
            return item.candidates.find(c => Adapter.sameSelection(
                c.position, c.dimension || item.zoneDimension || item.dimension,
                pos, dim || item.dimension
            )) || null;
        }

        function currentZoneDimension() {
            return String(liveSelection?.dimension || realContext.zone?.dimension
                || realContext.scanDraft?.dimension || "").trim();
        }

        function currentDraftAssignmentList() {
            return Adapter.normalizeSupportAssignments(
                Array.from(draftAssignments.values()), currentZoneDimension());
        }

        function currentExtraQueryIds() {
            const ids = new Set();
            for (const id of manualQueryIds) ids.add(id);
            for (const id of draftAssignments.keys()) ids.add(id);
            return Array.from(ids);
        }

        function isAreaStale() {
            return Boolean(realContext.scanning && realContext.scanDraft && !realContext.valid);
        }

        function clearStaleCandidatesAndPickers() {
            liveSelection = null;
            liveReceived = false;
            resetPickerState();
            unbindingItemId = "";
            feedbackMessage = "";
        }

        function rebuildRealState() {
            realState = Adapter.adaptSupportState({
                zone: realContext.zone,
                scanDraft: realContext.scanDraft,
                options: readCategoryOptions(),
                detectedIds: realContext.detectedSupportIds,
                liveSelection,
                draftAssignments: currentDraftAssignmentList(),
                manualQueryIds: Array.from(manualQueryIds),
                removedIds: Array.from(legacyRemovedIds),
                areaStale: isAreaStale()
            });
            return realState;
        }

        function setRealItemIgnored(itemId, ignored) {
            const fields = globalCategoryContext.fields;
            const currentIgnored = fields["ignore-support"].checked
                ? Adapter.parseSupportBlockIds(fields["support-block"].value) : [];
            const nextSet = new Set(currentIgnored);
            if (ignored) nextSet.add(itemId);
            else nextSet.delete(itemId);
            const nextList = Array.from(nextSet);
            fields["ignore-support"].checked = nextList.length > 0;
            fields["support-block"].value = nextList.join("\n");
            updateCategoryOptionState(globalCategoryContext, false);
            dirty = true;
            scanEditor?.markChanged?.();
        }

        function resolveBlockId(raw) {
            const cleaned = String(raw || "").trim();
            if (!cleaned) return "";
            if (zhToId.has(cleaned)) return zhToId.get(cleaned);
            if (/^[a-z0-9_.-]+:[a-z0-9_./-]+$/i.test(cleaned)) return cleaned.toLowerCase();
            if (/^[a-z0-9_./-]+$/i.test(cleaned)) return `minecraft:${cleaned.toLowerCase()}`;
            return "";
        }

        async function queryLiveSelection({userTriggered = false} = {}) {
            if (!S.isConnected()) return;
            const request = scanEditor?.buildSupportQueryRequest?.();
            if (!request) {
                if (userTriggered) {
                    setStatus("请先在「单片画布」完成总选区扫描后再核对支撑位置。", "");
                }
                return;
            }
            const reqGen = ++queryGeneration;
            const reqSession = sessionId;
            queryPending = true;
            queryError = "";
            renderSupport();
            try {
                const result = await S.request("/v1/category-zones/scan", {
                    method: "POST",
                    headers: {"Content-Type": "application/json"},
                    body: JSON.stringify(request)
                });
                if (reqGen !== queryGeneration || reqSession !== sessionId) return;
                const hasField = Boolean(
                    result && Object.prototype.hasOwnProperty.call(result, "supportBlockSelection"));
                liveSelection = hasField && result.supportBlockSelection
                    ? Model.copy(result.supportBlockSelection) : null;
                liveReceived = true;
                if (userTriggered && liveSelection?.supportSelectionAvailable && !liveSelection.problem) {
                    feedbackMessage = "已重新核对当前仓库的支撑方块候选位置。";
                }
            } catch (error) {
                if (reqGen !== queryGeneration || reqSession !== sessionId) return;
                queryError = error?.message || "核对实际候选位置失败，请重试。";
            } finally {
                if (reqGen === queryGeneration && reqSession === sessionId) {
                    queryPending = false;
                    rebuildRealState();
                    renderSupport();
                    scanEditor?.refreshOverviewOnly?.();
                }
            }
        }

        function addSupportBlock(rawInput) {
            const itemId = resolveBlockId(rawInput);
            if (!itemId) {
                setStatus("请输入有效的方块中文名或完整方块 ID（例如：石英块 或 minecraft:quartz_block）。", "error");
                return;
            }
            legacyRemovedIds.delete(itemId);
            manualQueryIds.add(itemId);
            highlightedItemId = itemId;
            searchQuery = "";
            if (searchInput) searchInput.value = "";
            if (customInput) customInput.value = "";
            addOpen = false;
            const canQueryLive = Boolean(scanEditor?.isScanningActive?.())
                && (!liveReceived || Boolean(liveSelection?.supportSelectionAvailable));
            if (canQueryLive) {
                rebuildRealState();
                renderSupport();
                void queryLiveSelection({userTriggered: false});
            } else if (isAreaStale()) {
                rebuildRealState();
                renderSupport();
            } else {
                setRealItemIgnored(itemId, true);
                rebuildRealState();
                renderSupport();
            }
        }

        function renderPresets() {
            if (!presetHost) return;
            presetHost.replaceChildren();
            const currentIds = new Set(rebuildRealState().items.map(item => item.itemId));
            for (const blockId of Adapter.COMMON_SUPPORT_PRESETS) {
                const chip = document.createElement("button");
                chip.type = "button";
                chip.className = "support-preset-chip";
                chip.disabled = currentIds.has(blockId);
                chip.textContent = Adapter.displayNameForBlock(blockId);
                chip.addEventListener("click", () => addSupportBlock(blockId));
                presetHost.append(chip);
            }
        }

        function renderPicker(item, current) {
            const box = document.createElement("div");
            box.className = "support-picker-drawer";
            const candidates = Array.isArray(item.candidates) ? item.candidates : [];
            const sortedCandidates = sortCandidatesForList(candidates);
            const oldMatched = findMatchedCandidate(item, item.selectedPosition, item.selectedDimension);
            const oldLabel = oldMatched ? candidateHeading(oldMatched)
                : (item.selectedPosition ? formatPos(item.selectedPosition) : "");

            const header = document.createElement("div");
            header.className = "support-picker-head";
            const title = document.createElement("strong");
            title.textContent = item.selectedPosition
                ? `为「${item.name}」更换储存列` : `为「${item.name}」选择实际储存列`;
            const hint = document.createElement("small");
            hint.textContent = "输入或粘贴 X / Y / Z 坐标（支持支撑方块或目标储存列坐标），仅作用于你选中的这一个实际位置。";
            header.append(title, hint);
            box.append(header);

            if (!candidates.length) {
                const empty = document.createElement("p");
                empty.className = "support-picker-empty";
                empty.textContent = "已核对现场，当前分类区未找到该材质的可用候选位置。";
                const close = document.createElement("button");
                close.type = "button";
                close.className = "coord-btn coord-btn-ghost coord-btn-sm";
                close.textContent = "关闭";
                close.addEventListener("click", () => {
                    resetPickerState();
                    renderSupport();
                });
                box.append(empty, close);
                return box;
            }

            const coordSection = document.createElement("div");
            coordSection.className = "support-picker-coord-section";
            const coordRow = document.createElement("div");
            coordRow.className = "support-picker-coord-row";
            const axisInputs = {};
            const axes = [{key: "x", label: "X"}, {key: "y", label: "Y"}, {key: "z", label: "Z"}];
            for (const axis of axes) {
                const fieldWrap = document.createElement("label");
                fieldWrap.className = "support-picker-axis-field";
                const axisTag = document.createElement("span");
                axisTag.className = "support-picker-axis-tag";
                axisTag.textContent = axis.label;
                const input = document.createElement("input");
                input.type = "text";
                input.inputMode = "numeric";
                input.autocomplete = "off";
                input.spellcheck = false;
                input.placeholder = axis.label;
                input.value = pickerCoordInput[axis.key] ?? "";
                input.dataset.pickerAxis = axis.key;
                input.dataset.supportUiOnly = "true";
                input.setAttribute("aria-label", `${item.name} 目标 ${axis.label} 坐标`);
                axisInputs[axis.key] = input;
                fieldWrap.append(axisTag, input);
                coordRow.append(fieldWrap);
            }
            const clearCoordBtn = document.createElement("button");
            clearCoordBtn.type = "button";
            clearCoordBtn.className = "coord-btn coord-btn-ghost coord-btn-sm support-picker-clear-btn";
            clearCoordBtn.textContent = "清空";
            coordRow.append(clearCoordBtn);

            const coordTip = document.createElement("small");
            coordTip.className = "support-picker-coord-tip";
            coordTip.textContent = "可直接粘贴「X Y Z」或从游戏复制的坐标，程序会自动拆分并核对。";
            coordSection.append(coordRow, coordTip);
            box.append(coordSection);

            const matchFeedback = document.createElement("div");
            matchFeedback.className = "support-picker-match-area";
            matchFeedback.hidden = true;
            box.append(matchFeedback);

            const preview = document.createElement("div");
            preview.className = "support-picker-preview";
            box.append(preview);

            const actions = document.createElement("div");
            actions.className = "support-picker-actions";
            const confirmBtn = document.createElement("button");
            confirmBtn.type = "button";
            confirmBtn.className = "coord-btn coord-btn-primary coord-btn-sm";
            confirmBtn.textContent = item.selectedPosition ? "确认更换" : "确认选位";
            const cancelBtn = document.createElement("button");
            cancelBtn.type = "button";
            cancelBtn.className = "coord-btn coord-btn-ghost coord-btn-sm";
            cancelBtn.textContent = "取消";
            cancelBtn.addEventListener("click", () => {
                resetPickerState();
                renderSupport();
            });
            actions.append(confirmBtn, cancelBtn);
            box.append(actions);

            const emptyDisplayCount = sortedCandidates.filter(c => c.available && !c.displayItems.length).length;
            const withDisplayCount = sortedCandidates.filter(c => c.available && c.displayItems.length > 0).length;

            const listSection = document.createElement("div");
            listSection.className = "support-picker-list-section";
            const listToggle = document.createElement("button");
            listToggle.type = "button";
            listToggle.className = "support-picker-list-toggle";
            listToggle.setAttribute("aria-expanded", String(pickerListOpen));
            const chevron = document.createElementNS("http://www.w3.org/2000/svg", "svg");
            chevron.setAttribute("viewBox", "0 0 24 24");
            chevron.setAttribute("width", "14");
            chevron.setAttribute("height", "14");
            chevron.setAttribute("fill", "none");
            chevron.setAttribute("stroke", "currentColor");
            chevron.setAttribute("stroke-width", "2");
            chevron.setAttribute("aria-hidden", "true");
            const chevPath = document.createElementNS("http://www.w3.org/2000/svg", "path");
            chevPath.setAttribute("d", "m9 6 6 6-6 6");
            chevron.append(chevPath);
            const toggleLabel = document.createElement("span");
            const listCountSuffix = emptyDisplayCount > 0
                ? `（共 ${sortedCandidates.length} 列 · 无展示物 ${emptyDisplayCount} 列）`
                : `（共 ${sortedCandidates.length} 列）`;
            const updateListToggleLabel = () => {
                toggleLabel.textContent = `${pickerListOpen ? "收起" : "展开"}候选列列表${listCountSuffix}`;
            };
            updateListToggleLabel();
            listToggle.append(chevron, toggleLabel);

            const listBody = document.createElement("div");
            listBody.className = "support-picker-list-body";
            listBody.hidden = !pickerListOpen;

            const listControls = document.createElement("div");
            listControls.className = "support-picker-list-controls";
            const filterGroup = document.createElement("div");
            filterGroup.className = "support-picker-filter-pills";
            filterGroup.setAttribute("role", "group");
            const filterDefs = [
                {id: "all", label: `全部 (${sortedCandidates.length})`},
                {id: "empty", label: `无展示物 (${emptyDisplayCount})`},
                {id: "with-display", label: `有展示物 (${withDisplayCount})`}
            ];
            const filterButtons = new Map();
            for (const def of filterDefs) {
                const btn = document.createElement("button");
                btn.type = "button";
                btn.className = "support-picker-filter-pill";
                btn.dataset.pickerFilter = def.id;
                btn.setAttribute("aria-pressed", String(pickerListFilter === def.id));
                btn.textContent = def.label;
                btn.addEventListener("click", () => {
                    pickerListFilter = def.id;
                    for (const [id, el] of filterButtons) {
                        el.setAttribute("aria-pressed", String(id === pickerListFilter));
                    }
                    renderCandidateStrip();
                });
                filterButtons.set(def.id, btn);
                filterGroup.append(btn);
            }
            const listSearchInput = document.createElement("input");
            listSearchInput.type = "search";
            listSearchInput.className = "support-picker-list-search";
            listSearchInput.placeholder = "按列号、坐标或展示物筛选…";
            listSearchInput.value = pickerListSearch;
            listSearchInput.dataset.supportUiOnly = "true";
            listSearchInput.addEventListener("input", () => {
                pickerListSearch = listSearchInput.value;
                renderCandidateStrip();
            });
            listSearchInput.addEventListener("keydown", event => {
                if (event.key === "Enter") event.preventDefault();
            });
            listControls.append(filterGroup, listSearchInput);

            const strip = document.createElement("div");
            strip.className = "support-column-strip";
            strip.setAttribute("role", "listbox");

            listBody.append(listControls, strip);
            listSection.append(listToggle, listBody);
            box.append(listSection);

            let pasteErrorMessage = "";

            function selectCandidate(cand, source = "tile") {
                if (!cand || !cand.available) return;
                const candDim = cand.dimension || current.dimension || item.zoneDimension || "";
                pendingCandidatePos = {...cand.position};
                pendingCandidateDim = candDim;
                pendingMatchSource = source;
                pickerCoordInput = {
                    x: String(cand.position.x), y: String(cand.position.y), z: String(cand.position.z)
                };
                axisInputs.x.value = pickerCoordInput.x;
                axisInputs.y.value = pickerCoordInput.y;
                axisInputs.z.value = pickerCoordInput.z;
                pasteErrorMessage = "";
                syncPickerView();
            }

            function applyConfirm() {
                const chosen = findMatchedCandidate(item, pendingCandidatePos, pendingCandidateDim);
                if (!chosen || !chosen.available || isAreaStale()) return;
                const chosenDim = chosen.dimension || current.dimension || item.zoneDimension || item.dimension || "";
                const chosenLabel = candidateHeading(chosen);
                draftAssignments.set(item.itemId, {
                    itemId: item.itemId,
                    dimension: chosenDim,
                    position: {x: chosen.position.x, y: chosen.position.y, z: chosen.position.z}
                });
                draftTouched = true;
                resetPickerState();
                feedbackMessage = `已设置「${item.name}」→ ${chosenLabel}（${formatPos(chosen.position)}）。请前往「单片画布」确认单片并应用。`;
                dirty = true;
                rebuildRealState();
                scanEditor?.markChanged?.();
                renderSupport();
            }

            confirmBtn.addEventListener("click", applyConfirm);

            function buildSuggestionButton(cand, extraTag = "", source = "nearest") {
                const btn = document.createElement("button");
                btn.type = "button";
                btn.className = "support-nearest-btn";
                btn.dataset.position = `${cand.position.x},${cand.position.y},${cand.position.z}`;
                const top = document.createElement("div");
                top.className = "support-nearest-top";
                const heading = document.createElement("strong");
                heading.textContent = candidateHeading(cand);
                top.append(heading);
                if (extraTag) {
                    const distTag = document.createElement("span");
                    distTag.className = "support-nearest-dist";
                    distTag.textContent = extraTag;
                    top.append(distTag);
                }
                const coord = document.createElement("span");
                coord.className = "support-nearest-coord";
                coord.textContent = formatPos(cand.position);
                const meta = document.createElement("span");
                meta.className = "support-nearest-meta";
                meta.textContent = cand.displayItems.length
                    ? `原有展示物：${formatDisplayItemNames(cand.displayItems)}` : "无展示物";
                btn.append(top, coord, meta);
                btn.addEventListener("click", () => selectCandidate(cand, source));
                return btn;
            }

            function renderCandidateStrip() {
                if (!pickerListOpen) return;
                strip.replaceChildren();
                const q = pickerListSearch.trim().toLowerCase();
                const visible = sortedCandidates.filter(cand => {
                    if (pickerListFilter === "empty" && (!cand.available || cand.displayItems.length > 0)) return false;
                    if (pickerListFilter === "with-display" && (!cand.available || cand.displayItems.length === 0)) return false;
                    if (!q) return true;
                    const haystack = [
                        candidateHeading(cand),
                        formatPos(cand.position),
                        `${cand.position.x} ${cand.position.y} ${cand.position.z}`,
                        ...(cand.storagePositions || []).map(sp => `${formatPos(sp)} ${sp.x} ${sp.y} ${sp.z}`),
                        ...cand.displayItems,
                        formatDisplayItemNames(cand.displayItems),
                        cand.displayItems.length ? "" : "无展示物"
                    ].join(" ").toLowerCase();
                    return haystack.includes(q);
                });
                if (!visible.length) {
                    const noMatch = document.createElement("p");
                    noMatch.className = "support-picker-list-empty";
                    noMatch.textContent = "没有符合筛选条件的候选列，可清空关键词或切换筛选。";
                    strip.append(noMatch);
                    return;
                }
                for (const cand of visible) {
                    const candDim = cand.dimension || current.dimension || item.zoneDimension || "";
                    const isSelected = Adapter.sameSelection(
                        pendingCandidatePos, pendingCandidateDim || candDim, cand.position, candDim);
                    const isCurrent = Boolean(item.selectedPosition) && Adapter.sameSelection(
                        item.selectedPosition, item.selectedDimension || item.dimension, cand.position, candDim);
                    const card = document.createElement("button");
                    card.type = "button";
                    card.className = "support-column-tile";
                    card.setAttribute("role", "option");
                    card.setAttribute("aria-selected", String(isSelected));
                    card.dataset.position = `${cand.position.x},${cand.position.y},${cand.position.z}`;
                    card.disabled = !cand.available;
                    if (isSelected) card.classList.add("is-selected");
                    if (isCurrent) card.classList.add("is-current");
                    if (!cand.available) card.classList.add("is-unavailable");

                    const top = document.createElement("div");
                    top.className = "support-column-tile-top";
                    const col = document.createElement("strong");
                    col.textContent = candidateHeading(cand);
                    top.append(col);
                    if (isCurrent) {
                        const tag = document.createElement("span");
                        tag.className = "support-mini-badge";
                        tag.textContent = cand.available ? "当前列" : "原列失效";
                        top.append(tag);
                    }
                    const coord = document.createElement("span");
                    coord.className = "support-column-coord";
                    coord.textContent = formatPos(cand.position);
                    const display = document.createElement("span");
                    display.className = "support-column-display";
                    if (!cand.available) {
                        display.textContent = `不可选：${cand.reason || "目标状态异常"}`;
                    } else if (cand.displayItems.length) {
                        display.append(document.createTextNode("原有展示物："),
                            createDisplayItemsChips(cand.displayItems));
                    } else {
                        const emptyTag = document.createElement("span");
                        emptyTag.className = "support-empty-display-tag";
                        emptyTag.textContent = "无展示物";
                        display.append(emptyTag);
                    }
                    card.append(top, coord, display);
                    if (Array.isArray(cand.storagePositions) && cand.storagePositions.length) {
                        const storageEl = document.createElement("span");
                        storageEl.className = "support-column-storage";
                        storageEl.textContent = `储存列：${cand.storagePositions.map(formatPos).join(" / ")}`;
                        card.append(storageEl);
                    }
                    card.addEventListener("click", () => selectCandidate(cand, "tile"));
                    strip.append(card);
                }
            }

            function syncTileSelectionState() {
                if (!pickerListOpen) return;
                for (const tile of strip.querySelectorAll(".support-column-tile")) {
                    const parts = String(tile.dataset.position || "").split(",").map(Number);
                    const isSelected = Boolean(pendingCandidatePos && parts.length === 3
                        && pendingCandidatePos.x === parts[0]
                        && pendingCandidatePos.y === parts[1]
                        && pendingCandidatePos.z === parts[2]);
                    tile.classList.toggle("is-selected", isSelected);
                    tile.setAttribute("aria-selected", String(isSelected));
                }
            }

            function syncPickerView() {
                clearCoordBtn.hidden = !(pickerCoordInput.x.trim() || pickerCoordInput.y.trim() || pickerCoordInput.z.trim());
                const evalResult = evaluatePickerCoords(candidates, pickerCoordInput);
                const chosen = findMatchedCandidate(item, pendingCandidatePos, pendingCandidateDim);

                matchFeedback.replaceChildren();
                if (pasteErrorMessage) {
                    matchFeedback.hidden = false;
                    const err = document.createElement("p");
                    err.className = "support-picker-feedback is-warning";
                    err.textContent = pasteErrorMessage;
                    matchFeedback.append(err);
                } else if (evalResult.status === "invalid") {
                    matchFeedback.hidden = false;
                    const err = document.createElement("p");
                    err.className = "support-picker-feedback is-warning";
                    err.textContent = "请输入有效的整数坐标（X、Y、Z）。";
                    matchFeedback.append(err);
                } else if (evalResult.status === "unavailable") {
                    matchFeedback.hidden = false;
                    const err = document.createElement("p");
                    err.className = "support-picker-feedback is-warning";
                    err.textContent = `该位置不可选（${candidateHeading(evalResult.candidate)}）：${evalResult.candidate.reason || "目标状态异常"}。`;
                    matchFeedback.append(err);
                } else if (evalResult.status === "ambiguous-storage") {
                    matchFeedback.hidden = false;
                    const note = document.createElement("p");
                    note.className = "support-picker-feedback";
                    note.textContent = `目标储存列 ${formatPos(evalResult.pos)} 对应多个候选支撑方块，请点选其中一个：`;
                    const grid = document.createElement("div");
                    grid.className = "support-nearest-grid";
                    for (const cand of evalResult.candidates) {
                        grid.append(buildSuggestionButton(cand, "同一储存列", "storage"));
                    }
                    matchFeedback.append(note, grid);
                } else if (evalResult.status === "not-found") {
                    matchFeedback.hidden = false;
                    const note = document.createElement("p");
                    note.className = "support-picker-feedback is-warning";
                    note.textContent = `未在当前候选列中精确找到 ${formatPos(evalResult.pos)}。`;
                    matchFeedback.append(note);
                    if (evalResult.nearest.length) {
                        const sub = document.createElement("span");
                        sub.className = "support-nearest-label";
                        sub.textContent = "离该坐标最近的可用位置（点一下即可直接填入）：";
                        const grid = document.createElement("div");
                        grid.className = "support-nearest-grid";
                        for (const entry of evalResult.nearest) {
                            grid.append(buildSuggestionButton(entry.cand, formatDistanceLabel(entry.dist), "nearest"));
                        }
                        matchFeedback.append(sub, grid);
                    }
                } else {
                    matchFeedback.hidden = true;
                }

                preview.replaceChildren();
                if (chosen && chosen.available) {
                    const chosenDim = chosen.dimension || current.dimension || item.zoneDimension || "";
                    const chosenLabel = candidateHeading(chosen);
                    const isRebind = Boolean(item.selectedPosition) && !Adapter.sameSelection(
                        item.selectedPosition, item.selectedDimension || item.dimension, chosen.position, chosenDim);
                    if (pendingMatchSource === "storage") {
                        const storageNote = document.createElement("span");
                        storageNote.className = "support-picker-match-pill";
                        storageNote.textContent = `已按目标储存列自动定位到 ${chosenLabel}（支撑方块位于 ${formatPos(chosen.position)}）`;
                        preview.append(storageNote);
                    }
                    const headline = document.createElement("strong");
                    headline.textContent = isRebind
                        ? `改绑预览：${oldLabel} → ${chosenLabel}（${formatPos(chosen.position)}）`
                        : `预览：${item.name} → ${chosenLabel}（${formatPos(chosen.position)}）`;
                    const detail = document.createElement("p");
                    const displayCopy = chosen.displayItems.length
                        ? `该列将同时接收「${formatDisplayItemNames(chosen.displayItems)}」与「${item.name}」。`
                        : `该列目前没有展示物，确认后仍会保留该列接收「${item.name}」，不会被跳过。`;
                    const rebindCopy = isRebind ? `改绑后，${oldLabel}将不再因本条规则接收「${item.name}」。` : "";
                    detail.textContent = `${displayCopy}${rebindCopy}仓库中其余作为支撑的「${item.name}」继续忽略。`;
                    preview.append(headline, detail);
                } else {
                    const prompt = document.createElement("p");
                    prompt.textContent = "在上方输入完整 X / Y / Z 坐标自动匹配，或展开下方候选列列表点选查看预览。";
                    preview.append(prompt);
                }
                confirmBtn.disabled = !chosen || !chosen.available;
                syncTileSelectionState();
            }

            function handleCoordInputChange() {
                pasteErrorMessage = "";
                pickerCoordInput = {x: axisInputs.x.value, y: axisInputs.y.value, z: axisInputs.z.value};
                const evalResult = evaluatePickerCoords(candidates, pickerCoordInput);
                if (evalResult.status === "matched" && evalResult.candidate?.available) {
                    const cand = evalResult.candidate;
                    pendingCandidatePos = {...cand.position};
                    pendingCandidateDim = cand.dimension || current.dimension || item.zoneDimension || "";
                    pendingMatchSource = evalResult.matchSource || "direct";
                } else {
                    pendingCandidatePos = null;
                    pendingCandidateDim = "";
                    pendingMatchSource = "";
                }
                syncPickerView();
            }

            let lastSupportPasteAt = 0;
            const handleSupportPaste = (event, raw) => {
                const trimmed = String(raw || "").trim();
                if (!trimmed || /^[+-]?\d+$/.test(trimmed)) return;
                const values = parseSupportCoordPaste(trimmed);
                event.preventDefault();
                lastSupportPasteAt = Date.now();
                if (!values) {
                    pasteErrorMessage = "粘贴内容无法识别为 3 个坐标数字（X Y Z），已保留原输入。";
                    syncPickerView();
                    return;
                }
                pasteErrorMessage = "";
                [axisInputs.x, axisInputs.y, axisInputs.z].forEach((control, idx) => {
                    control.value = String(values[idx]);
                });
                handleCoordInputChange();
            };
            for (const axis of axes) {
                const input = axisInputs[axis.key];
                input.addEventListener("input", handleCoordInputChange);
                input.addEventListener("paste", event => {
                    handleSupportPaste(event, event.clipboardData?.getData("text") || "");
                });
                input.addEventListener("beforeinput", event => {
                    if (Date.now() - lastSupportPasteAt < 50) return;
                    const raw = event.data ?? event.dataTransfer?.getData?.("text") ?? "";
                    if (!raw || /^[+-]?\d+$/.test(raw.trim())) return;
                    if (event.inputType === "insertFromPaste" || event.inputType === "insertFromDrop"
                            || S.isSetblockCommand?.(raw) || parseSupportCoordPaste(raw)) {
                        handleSupportPaste(event, raw);
                    }
                });
                input.addEventListener("keydown", event => {
                    if (event.key === "Enter") {
                        event.preventDefault();
                        if (!confirmBtn.disabled) applyConfirm();
                    }
                });
            }

            clearCoordBtn.addEventListener("click", () => {
                pasteErrorMessage = "";
                pickerCoordInput = {x: "", y: "", z: ""};
                axisInputs.x.value = axisInputs.y.value = axisInputs.z.value = "";
                pendingCandidatePos = null;
                pendingCandidateDim = "";
                pendingMatchSource = "";
                syncPickerView();
                axisInputs.x.focus({preventScroll: true});
            });

            listToggle.addEventListener("click", () => {
                pickerListOpen = !pickerListOpen;
                listToggle.setAttribute("aria-expanded", String(pickerListOpen));
                updateListToggleLabel();
                listBody.hidden = !pickerListOpen;
                if (pickerListOpen) renderCandidateStrip();
            });

            if (pickerListOpen) renderCandidateStrip();
            syncPickerView();
            if (pickerAutoFocus) {
                pickerAutoFocus = false;
                queueMicrotask(() => {
                    if (axisInputs.x.isConnected) axisInputs.x.focus({preventScroll: true});
                });
            }
            return box;
        }

        function renderUnbindConfirm(item) {
            const box = document.createElement("div");
            box.className = "support-unbind-confirm";
            const matched = findMatchedCandidate(item);
            const where = matched && matched.sliceIndex !== -1 && matched.columnLabel
                ? `${matched.columnLabel}（${formatPos(item.selectedPosition)}）`
                : formatPos(item.selectedPosition);
            const copyEl = document.createElement("p");
            copyEl.textContent = `确认解除「${item.name}」在 ${where} 的指定？仅移除本条指定并恢复原有忽略设置。`;
            const actions = document.createElement("div");
            actions.className = "support-picker-actions";
            const confirmBtn = document.createElement("button");
            confirmBtn.type = "button";
            confirmBtn.className = "coord-btn coord-btn-danger coord-btn-sm";
            confirmBtn.textContent = "确认解除";
            confirmBtn.addEventListener("click", () => {
                draftAssignments.delete(item.itemId);
                draftTouched = true;
                unbindingItemId = "";
                feedbackMessage = `已解除「${item.name}」的指定位置，恢复原忽略设置。`;
                dirty = true;
                rebuildRealState();
                scanEditor?.markChanged?.();
                renderSupport();
            });
            const cancelBtn = document.createElement("button");
            cancelBtn.type = "button";
            cancelBtn.className = "coord-btn coord-btn-ghost coord-btn-sm";
            cancelBtn.textContent = "取消";
            cancelBtn.addEventListener("click", () => {
                unbindingItemId = "";
                renderSupport();
            });
            actions.append(confirmBtn, cancelBtn);
            box.append(copyEl, actions);
            return box;
        }

        function renderSupport() {
            const current = rebuildRealState();
            addPanel.hidden = !addOpen;
            if (addOpen) renderPresets();

            const showToolbarRecheck = Boolean(scanEditor?.isScanningActive?.());
            if (toolbarRecheckBtn) {
                toolbarRecheckBtn.hidden = !showToolbarRecheck;
                toolbarRecheckBtn.disabled = queryPending;
                toolbarRecheckBtn.textContent = queryPending ? "核对中…" : "重新核对";
            }
            if (loadingBanner) loadingBanner.hidden = !queryPending;

            const effectiveZoneProblem = queryError || current.problem;
            if (zoneProblemEl && zoneProblemText) {
                zoneProblemEl.hidden = !effectiveZoneProblem;
                zoneProblemText.textContent = effectiveZoneProblem || "";
            }
            if (recheckBtn) {
                if (current.areaStale) {
                    recheckBtn.disabled = false;
                    recheckBtn.textContent = "去重新扫描 →";
                } else {
                    recheckBtn.disabled = queryPending;
                    recheckBtn.textContent = queryPending ? "核对中…" : "重新核对";
                }
            }
            if (legacyNotice) {
                if (current.areaStale || queryPending || queryError
                        || !realContext.scanning || !realContext.scanDraft) {
                    legacyNotice.hidden = true;
                } else {
                    legacyNotice.hidden = current.available;
                }
            }

            const query = searchQuery.trim().toLowerCase();
            const filtered = current.items.filter(item => !query
                || item.name.toLowerCase().includes(query)
                || item.itemId.toLowerCase().includes(query));
            if (countEl) {
                const assignedCount = current.items.filter(item => item.selectedPosition && !item.stale).length;
                countEl.textContent = assignedCount > 0
                    ? `${current.items.length} 种方块 · 已指定 ${assignedCount} 列`
                    : `${current.items.length} 种方块`;
            }

            listHost.replaceChildren();
            if (feedbackMessage) {
                const note = document.createElement("p");
                note.className = "support-feedback-note";
                note.textContent = feedbackMessage;
                listHost.append(note);
            }
            if (!filtered.length) {
                const empty = document.createElement("div");
                empty.className = "support-empty-state";
                empty.textContent = current.items.length
                    ? "没有匹配的支撑方块，可清除搜索词或手动添加。"
                    : "尚未检测到支撑方块；在「单片画布」完成扫描后会自动列出，也可点右上角「＋ 添加种类」手动补充。";
                listHost.append(empty);
                return;
            }

            for (const item of filtered) {
                const card = document.createElement("article");
                card.className = "support-item-card";
                card.dataset.itemId = item.itemId;
                if (item.stale || item.problem) card.dataset.state = "problem";
                else if (item.selectedPosition) card.dataset.state = "assigned";
                if (highlightedItemId === item.itemId) card.classList.add("is-highlighted");

                const row = document.createElement("div");
                row.className = "support-item-main";
                const identity = document.createElement("div");
                identity.className = "support-item-identity";
                const icon = document.createElement("span");
                icon.className = "support-item-icon";
                icon.innerHTML = blockIconSvg(item.iconKind);
                attachLiveBlockIcon(icon, item.itemId);
                const copyWrap = document.createElement("div");
                copyWrap.className = "support-item-copy";
                const titleLine = document.createElement("div");
                titleLine.className = "support-item-title-line";
                const nameEl = document.createElement("strong");
                nameEl.textContent = item.name;
                titleLine.append(nameEl);

                const ignorePill = document.createElement("span");
                ignorePill.className = "support-status-pill";
                ignorePill.dataset.tone = item.ignoreAsSupport ? "muted" : "off";
                ignorePill.textContent = item.ignoreAsSupport ? "其余忽略" : "未忽略";
                titleLine.append(ignorePill);

                const matched = findMatchedCandidate(item);
                if (item.stale || item.problem) {
                    const warnPill = document.createElement("span");
                    warnPill.className = "support-status-pill";
                    warnPill.dataset.tone = "warning";
                    warnPill.textContent = "待核对";
                    titleLine.append(warnPill);
                } else if (item.selectedPosition) {
                    const boundPill = document.createElement("span");
                    boundPill.className = "support-status-pill";
                    boundPill.dataset.tone = "assigned";
                    boundPill.textContent = matched && matched.sliceIndex !== -1 && matched.columnLabel
                        ? `已指定 · ${matched.columnLabel}` : "已指定实际位置";
                    titleLine.append(boundPill);
                }

                const metaLine = document.createElement("div");
                metaLine.className = "support-item-meta";
                if (item.problem) {
                    metaLine.classList.add("is-problem");
                    const posPrefix = item.selectedPosition ? `实际位置：${formatPos(item.selectedPosition)} · ` : "";
                    metaLine.textContent = `${posPrefix}${item.problem}`;
                } else if (item.selectedPosition) {
                    metaLine.append(document.createTextNode(`实际位置：${formatPos(item.selectedPosition)}`));
                    if (matched) {
                        if (matched.displayItems.length) {
                            metaLine.append(document.createTextNode(" · 原有展示物："),
                                createDisplayItemsChips(matched.displayItems));
                        } else {
                            metaLine.append(document.createTextNode(" · 无展示物（仍保留该列）"));
                        }
                    } else if (effectiveZoneProblem) {
                        metaLine.append(document.createTextNode(" · 选区暂未就绪，待重新核对"));
                    } else if (queryPending) {
                        metaLine.append(document.createTextNode(" · 正在核对现场候选…"));
                    }
                } else if (current.areaStale) {
                    metaLine.textContent = "总选区已变化，请前往「单片画布」重新扫描后选择位置";
                } else if (!current.available) {
                    metaLine.textContent = item.ignoreAsSupport
                        ? "当前作为支撑忽略（实际列选位暂不可用）" : "未启用忽略";
                } else if (Array.isArray(item.candidates) && item.candidates.length === 0) {
                    metaLine.textContent = "已核对现场，当前选区未找到该材质的候选储存列";
                } else if (item.candidates === null) {
                    metaLine.textContent = queryPending
                        ? "正在查询该材质的候选储存列…"
                        : "暂未读取到候选储存列，请待选区加载后重新核对";
                } else {
                    metaLine.textContent = item.ignoreAsSupport
                        ? "未指定储存列，当前作为支撑方块全部忽略" : "未指定储存列（未加入忽略清单）";
                }
                copyWrap.append(titleLine, metaLine);
                if (item.conflictNote) {
                    const conflictLine = document.createElement("div");
                    conflictLine.className = "support-item-conflict";
                    conflictLine.textContent = `已有手动去向提示：${item.conflictNote}`;
                    copyWrap.append(conflictLine);
                }
                identity.append(icon, copyWrap);

                const controls = document.createElement("div");
                controls.className = "support-item-controls";

                const ignoreToggle = document.createElement("label");
                ignoreToggle.className = "support-inline-toggle";
                const checkbox = document.createElement("input");
                checkbox.type = "checkbox";
                checkbox.checked = Boolean(item.ignoreAsSupport);
                checkbox.dataset.supportUiOnly = "true";
                checkbox.setAttribute("aria-label", `忽略支撑方块 ${item.name}`);
                checkbox.addEventListener("change", () => {
                    setRealItemIgnored(item.itemId, checkbox.checked);
                    rebuildRealState();
                    renderSupport();
                });
                const toggleText = document.createElement("span");
                toggleText.textContent = "忽略支撑";
                ignoreToggle.append(checkbox, toggleText);
                controls.append(ignoreToggle);

                if (current.areaStale) {
                    const pickBtn = document.createElement("button");
                    pickBtn.type = "button";
                    pickBtn.className = "coord-btn coord-btn-sm";
                    pickBtn.textContent = item.selectedPosition ? "重新选择位置" : "选择位置";
                    pickBtn.disabled = true;
                    controls.append(pickBtn);
                    if (item.selectedPosition) {
                        const unbindBtn = document.createElement("button");
                        unbindBtn.type = "button";
                        unbindBtn.className = "coord-btn coord-btn-danger coord-btn-sm";
                        unbindBtn.textContent = "解除";
                        unbindBtn.addEventListener("click", () => {
                            resetPickerState();
                            unbindingItemId = unbindingItemId === item.itemId ? "" : item.itemId;
                            renderSupport();
                        });
                        controls.append(unbindBtn);
                    }
                } else if (current.available) {
                    const hasCandidates = Array.isArray(item.candidates);
                    const pickBtn = document.createElement("button");
                    pickBtn.type = "button";
                    pickBtn.className = item.selectedPosition && !item.stale
                        ? "coord-btn coord-btn-sm" : "coord-btn coord-btn-primary coord-btn-sm";
                    pickBtn.textContent = item.stale ? "重新选择位置" : item.selectedPosition ? "更换" : "选择位置";
                    pickBtn.disabled = !hasCandidates;
                    pickBtn.addEventListener("click", () => {
                        unbindingItemId = "";
                        if (pickingItemId === item.itemId) {
                            resetPickerState();
                        } else {
                            resetPickerState();
                            pickingItemId = item.itemId;
                            pickerAutoFocus = true;
                            const currentValid = findMatchedCandidate(item);
                            if (currentValid && currentValid.available) {
                                pendingCandidatePos = {...currentValid.position};
                                pendingCandidateDim = currentValid.dimension || current.dimension || "";
                                pendingMatchSource = "direct";
                                pickerCoordInput = {
                                    x: String(currentValid.position.x),
                                    y: String(currentValid.position.y),
                                    z: String(currentValid.position.z)
                                };
                            }
                        }
                        renderSupport();
                    });
                    controls.append(pickBtn);
                    if (item.selectedPosition) {
                        const unbindBtn = document.createElement("button");
                        unbindBtn.type = "button";
                        unbindBtn.className = "coord-btn coord-btn-danger coord-btn-sm";
                        unbindBtn.textContent = "解除";
                        unbindBtn.addEventListener("click", () => {
                            resetPickerState();
                            unbindingItemId = unbindingItemId === item.itemId ? "" : item.itemId;
                            renderSupport();
                        });
                        controls.append(unbindBtn);
                    }
                } else if (!item.selectedPosition) {
                    const removeBtn = document.createElement("button");
                    removeBtn.type = "button";
                    removeBtn.className = "coord-btn coord-btn-danger coord-btn-sm";
                    removeBtn.textContent = "移除";
                    removeBtn.addEventListener("click", () => {
                        manualQueryIds.delete(item.itemId);
                        legacyRemovedIds.add(item.itemId);
                        setRealItemIgnored(item.itemId, false);
                        rebuildRealState();
                        renderSupport();
                    });
                    controls.append(removeBtn);
                }

                row.append(identity, controls);
                card.append(row);
                if (!current.areaStale && current.available && pickingItemId === item.itemId) {
                    card.append(renderPicker(item, current));
                }
                if ((current.available || current.areaStale)
                        && unbindingItemId === item.itemId && item.selectedPosition) {
                    card.append(renderUnbindConfirm(item));
                }
                listHost.append(card);
            }
        }

        function handleRecheckClick() {
            if (isAreaStale()) {
                scanEditor?.handleNextStepAction?.("layout-setup");
            } else {
                void queryLiveSelection({userTriggered: true});
            }
        }

        searchInput?.addEventListener("input", () => {
            searchQuery = searchInput.value;
            renderSupport();
        });
        addToggleBtn?.addEventListener("click", () => {
            addOpen = !addOpen;
            renderSupport();
            if (addOpen) customInput?.focus();
        });
        addCancelBtn?.addEventListener("click", () => {
            addOpen = false;
            renderSupport();
        });
        customAddBtn?.addEventListener("click", () => addSupportBlock(customInput?.value || ""));
        customInput?.addEventListener("keydown", event => {
            if (event.key === "Enter") {
                event.preventDefault();
                addSupportBlock(customInput.value);
            }
        });
        recheckBtn?.addEventListener("click", handleRecheckClick);
        toolbarRecheckBtn?.addEventListener("click", handleRecheckClick);

        return {
            beginSession(context) {
                queryGeneration++;
                queryPending = false;
                queryError = "";
                sessionId = context?.sessionId || (sessionId + 1);
                realContext = {
                    sessionId,
                    zone: context?.zone || null,
                    scanDraft: context?.scanDraft || null,
                    detectedSupportIds: [...(context?.detectedSupportIds || [])],
                    scanning: Boolean(context?.scanning),
                    applied: Boolean(context?.applied),
                    valid: Boolean(context?.valid)
                };
                resetPickerState();
                unbindingItemId = "";
                highlightedItemId = "";
                feedbackMessage = "";
                manualQueryIds = new Set();
                legacyRemovedIds = new Set();
                draftTouched = false;
                liveSelection = realContext.zone?.supportBlockSelection
                    ? Model.copy(realContext.zone.supportBlockSelection) : null;
                liveReceived = Boolean(liveSelection);
                wasAreaStale = isAreaStale();
                if (wasAreaStale) clearStaleCandidatesAndPickers();
                draftAssignments = new Map();
                const initialDim = realContext.zone?.dimension || realContext.scanDraft?.dimension || "";
                const initialEntries = Adapter.normalizeSupportAssignments(
                    realContext.zone?.supportBlockAssignments || [], initialDim);
                for (const entry of initialEntries) draftAssignments.set(entry.itemId, entry);
                rebuildRealState();
                renderSupport();
                if (realContext.scanning && realContext.scanDraft && realContext.valid) {
                    void queryLiveSelection({userTriggered: false});
                }
            },
            syncFromZone(context) {
                if (!context) return;
                if (context.sessionId && context.sessionId !== sessionId) {
                    this.beginSession(context);
                    return;
                }
                realContext = {
                    ...realContext,
                    zone: context.zone ?? realContext.zone,
                    scanDraft: context.scanDraft ?? null,
                    detectedSupportIds: [...(context.detectedSupportIds || [])],
                    scanning: Boolean(context.scanning),
                    applied: Boolean(context.applied),
                    valid: Boolean(context.valid)
                };
                const nextStale = isAreaStale();
                if (!realContext.scanning || !realContext.valid) {
                    queryGeneration++;
                    queryPending = false;
                }
                if (nextStale) {
                    wasAreaStale = true;
                    clearStaleCandidatesAndPickers();
                } else if (wasAreaStale) {
                    wasAreaStale = false;
                    if (realContext.scanning && realContext.scanDraft && realContext.valid && !liveSelection) {
                        rebuildRealState();
                        renderSupport();
                        void queryLiveSelection({userTriggered: false});
                        return;
                    }
                }
                rebuildRealState();
                renderSupport();
            },
            applyLiveSelection(selection, {detectedSupportIds = [], hasField = true,
                scanDraft = undefined, scanning = undefined, valid = undefined} = {}) {
                queryGeneration++;
                queryPending = false;
                queryError = "";
                if (Array.isArray(detectedSupportIds)) {
                    realContext.detectedSupportIds = [...detectedSupportIds];
                }
                if (scanDraft !== undefined) realContext.scanDraft = scanDraft;
                if (scanning !== undefined) realContext.scanning = Boolean(scanning);
                if (valid !== undefined) realContext.valid = Boolean(valid);
                if (isAreaStale()) {
                    wasAreaStale = true;
                    clearStaleCandidatesAndPickers();
                    rebuildRealState();
                    renderSupport();
                    return;
                }
                wasAreaStale = false;
                resetPickerState();
                liveSelection = hasField && selection ? Model.copy(selection) : null;
                liveReceived = true;
                rebuildRealState();
                renderSupport();
            },
            invalidateQueries({areaChanged = false} = {}) {
                queryGeneration++;
                queryPending = false;
                if (areaChanged) {
                    wasAreaStale = true;
                    clearStaleCandidatesAndPickers();
                }
            },
            syncFromForm() {
                rebuildRealState();
                renderSupport();
            },
            getQueryData() {
                return {assignments: currentDraftAssignmentList(), supportBlockIds: currentExtraQueryIds()};
            },
            getSummary() {
                const stateNow = realState || rebuildRealState();
                if (!stateNow) return null;
                const problems = stateNow.items.filter(item => Boolean(item.problem || item.stale));
                return {
                    total: stateNow.items.length,
                    assignedCount: stateNow.items.filter(item => item.selectedPosition && !item.stale).length,
                    problemCount: problems.length,
                    zoneProblem: queryError || stateNow.problem,
                    problems
                };
            },
            getSaveAssignments() {
                if (!realContext.scanning) {
                    if (Array.isArray(realContext.zone?.supportBlockAssignments)) {
                        return Adapter.normalizeSupportAssignments(
                            realContext.zone.supportBlockAssignments,
                            realContext.zone.dimension || realContext.scanDraft?.dimension || "");
                    }
                    return null;
                }
                if (liveSelection?.supportSelectionAvailable || draftTouched
                        || Array.isArray(realContext.zone?.supportBlockAssignments)) {
                    return currentDraftAssignmentList();
                }
                return null;
            },
            focusItem(itemId) {
                queryGeneration++;
                queryPending = false;
                highlightedItemId = itemId;
                renderSupport();
                listHost.querySelector(`[data-item-id="${CSS.escape(itemId)}"]`)
                    ?.scrollIntoView?.({behavior: "smooth", block: "center"});
            }
        };
    }

    // ==================== 事件绑定与启动 ====================
    bindCategoryOptions(globalCategoryContext);
    supportController = createSupportBlocksController();

    // Top library controls
    nodes.drawerToggle?.addEventListener("click", () => {
        libraryDrawerOpen = !libraryDrawerOpen;
        syncLibraryDrawerOpen();
    });
    nodes.search?.addEventListener("input", () => {
        libraryQuery = nodes.search.value.trim().toLowerCase();
        if (libraryQuery && !libraryDrawerOpen) {
            libraryDrawerOpen = true;
            syncLibraryDrawerOpen();
        }
        renderLibrary();
    });
    nodes.add?.addEventListener("click", () => setAddMenuOpen(!addMenuOpen));
    nodes.addOptions.forEach(btn => {
        btn.addEventListener("click", () => createDraftCoordinate(btn.dataset.addKind));
    });
    nodes.kindFilterButtons.forEach(btn => {
        btn.addEventListener("click", () => {
            const kind = btn.dataset.filterKind || "all";
            libraryKindFilter = libraryKindFilter === kind ? "all" : kind;
            renderLibrary();
        });
    });
    nodes.organizeToggle?.addEventListener("click", () => {
        organizeMode = !organizeMode;
        checkedIds.clear();
        renamingFolderTabId = "";
        renderLibrary();
    });
    nodes.addFolder?.addEventListener("click", showFolderForm);
    nodes.cancelFolder?.addEventListener("click", hideFolderForm);
    nodes.folderForm?.addEventListener("submit", event => {
        event.preventDefault();
        void createFolder();
    });

    // Editor header controls
    nodes.folderTrigger?.addEventListener("click", () => setFolderChipOpen(!folderChipOpen));
    nodes.zoneMoreTrigger?.addEventListener("click", () => setZoneMoreOpen(!zoneMoreOpen));
    nodes.zoneMenuDuplicate?.addEventListener("click", duplicateCoordinate);
    nodes.zoneMenuLogs?.addEventListener("click", openScanLogModal);
    nodes.zoneMenuToggleMode?.addEventListener("click", () => {
        setZoneMoreOpen(false);
        scanEditor?.toggleSetupMode?.();
        updateMetaPill();
    });
    nodes.zoneMenuDelete?.addEventListener("click", () => void deleteCoordinate());
    nodes.duplicate?.addEventListener("click", duplicateCoordinate);
    nodes.remove?.addEventListener("click", () => void deleteCoordinate());

    nodes.copyPointCoords?.addEventListener("click", async () => {
        const text = `${nodes.x.value.trim() || 0} ${nodes.y.value.trim() || 0} ${nodes.z.value.trim() || 0}`;
        try {
            await navigator.clipboard?.writeText(text);
            setSaveIndicator(`已复制 ${text}`, "", true);
        } catch (_) {
            setSaveIndicator(`坐标：${text}`, "", true);
        }
    });

    // Inline name live sync + auto-save
    nodes.name.addEventListener("input", () => {
        syncInlineTitleWidth();
        const current = selectedCoordinate();
        const text = nodes.name.value.trim() || `${kindLabel(state.editorKind)}编辑`;
        if (nodes.title) nodes.title.textContent = text;
        if (nodes.currentName) nodes.currentName.textContent = text;
        if (current) {
            const tileName = nodes.list?.querySelector(
                `.coordinate-item[data-coordinate-id="${CSS.escape(current.id)}"] .coordinate-item-name`
            );
            if (tileName) tileName.textContent = text;
        }
        scanEditor?.syncTitle?.();
        scheduleAutoSave(550);
    });

    // Point radius steppers & coordinates
    const stepRadius = delta => {
        const cur = integerValue(nodes.radius.value) ?? 0;
        const next = Math.max(0, Math.min(128, cur + delta));
        nodes.radius.value = String(next);
        dirty = true;
        scheduleAutoSave(0);
    };
    nodes.radiusDec?.addEventListener("click", () => stepRadius(-1));
    nodes.radiusInc?.addEventListener("click", () => stepRadius(1));
    for (const input of [nodes.x, nodes.y, nodes.z, nodes.radius]) {
        input?.addEventListener("input", () => scheduleAutoSave(550));
    }

    // Region corners & storage controls
    for (const corner of [nodes.region.first, nodes.region.second]) {
        for (const axis of ["x", "y", "z"]) {
            corner[axis]?.addEventListener("input", () => {
                updateMetaPill();
                scheduleAutoSave(550);
            });
        }
    }
    nodes.regionStorageEnabled?.addEventListener("change", () => {
        dirty = true;
        syncRegionStorageToggle(nodes.regionStorageEnabled.checked);
        scheduleAutoSave(0);
    });
    nodes.regionModeButtons.forEach(btn => {
        btn.addEventListener("click", () => {
            const next = btn.dataset.regionMode;
            if (!next || nodes.regionStorageMode.value === next) return;
            nodes.regionStorageMode.value = next;
            syncRegionModeButtons();
            dirty = true;
            scheduleAutoSave(0);
        });
    });

    // Category zone storage cards
    nodes.storageCards.forEach(card => {
        card.addEventListener("click", () => {
            const value = card.dataset.storageChoice;
            const control = globalCategoryContext.selects.find(item => item.key === "storageMethod");
            if (!value || !control) return;
            if (control.select.value !== value) {
                control.select.value = value;
                syncCategorySelect(control);
                updateCategoryOptionState(globalCategoryContext, true);
                for (const bindingCard of nodes.categoryBindings.children) {
                    updateCategoryOptionState(bindingOptions.get(bindingCard), false);
                }
                scanEditor?.markStorageChanged?.();
            }
        });
    });

    // Mount scan editor
    scanEditor = window.StowlingCoordinateScan.create(nodes.categoryFields, {
        setupRow: nodes.categorySetupRow,
        getTitle: () => nodes.name.value.trim() || selectedCoordinate()?.name || "单片母版画布",
        triggerSave: () => {
            const cur = selectedCoordinate();
            if (cur?.saved) void runAutoSave();
            else nodes.form.requestSubmit();
        },
        readRegion: () => readRegionFields(nodes.categoryOverall),
        readBindings: () => readCategoryBindings(false),
        readBindingsCount: () => nodes.categoryBindings.children.length,
        readGroupExceptions: () => Array.from(nodes.categoryBindings.children, (card, index) => {
            const enabled = card.querySelector(".category-binding-enabled")?.checked;
            if (!enabled) return null;
            const name = card.querySelector(".category-binding-name")?.value.trim() || `绑定组 ${index + 1}`;
            const ctx = bindingOptions.get(card);
            const opts = ctx ? readCategoryOptions(ctx) : null;
            const method = {bulk: "散货", mixed: "混合", "per-item": "自动打包", box: "纯盒"}[
                opts?.storageMethod] || "独立规则";
            return {name, summary: method};
        }).filter(Boolean),
        writeBindings: renderCategoryBindings,
        readOptions: readCategoryOptions,
        writeOptions: options => writeCategoryOptions(options),
        validStations: () => !standingEditor || standingEditor.valid(),
        emptyRegion: () => ({first: {x: null, y: null, z: null}, second: {x: null, y: null, z: null}}),
        bindMode: (row, changed) => {
            const wrap = row.querySelector("[data-category-select]");
            const control = {
                key: wrap.dataset.categorySelect || "setupMode",
                wrap,
                select: wrap.querySelector("select"),
                trigger: wrap.querySelector(".category-select-trigger"),
                current: wrap.querySelector(".category-select-current"),
                menu: wrap.querySelector(".category-select-menu"),
                options: [...wrap.querySelectorAll(".category-select-option")]
            };
            bindCategorySelect(control, changed);
            return () => syncCategorySelect(control);
        },
        changed: () => {
            dirty = true;
            updateMetaPill();
        },
        onError: (message, targetHint = null) => {
            setStatus(message, "error", false, targetHint);
        },
        onAutoSaveCandidate: ({immediate = false} = {}) => {
            scheduleAutoSave(immediate ? 0 : 450);
        },
        getSupportSummary: () => supportController?.getSummary?.() || null,
        getSupportQueryData: () => supportController?.getQueryData?.() || {assignments: [], supportBlockIds: []},
        focusSupportItem: itemId => supportController?.focusItem?.(itemId),
        onSessionStart: payload => supportController?.beginSession?.(payload),
        onStateUpdated: payload => {
            supportController?.syncFromZone?.(payload);
            updateMetaPill();
        },
        onSupportSelectionReceived: (selection, meta) => supportController?.applyLiveSelection?.(selection, meta),
        onSupportInvalidate: meta => supportController?.invalidateQueries?.(meta),
        syncOptionState: () => {
            updateCategoryOptionState(globalCategoryContext, false);
            for (const card of nodes.categoryBindings.children) {
                updateCategoryOptionState(bindingOptions.get(card), false);
            }
        },
        reveal,
        setSaveEnabled: (enabled, reason = "", tone = "", meta = {}) => {
            if (nodes.saveBtn) {
                nodes.saveBtn.disabled = !enabled;
                if (!enabled && reason) nodes.saveBtn.title = reason;
                else nodes.saveBtn.removeAttribute("title");
            }
            const nextStep = meta?.nextStep || null;
            nextStepActionType = nextStep?.actionType || "";
            if (nextStep && nextStep.text) {
                setStatus(nextStep.text, nextStep.tone || "pending", !enabled);
            } else if (!enabled && reason) {
                setStatus(reason, tone || "pending", true);
            } else if (nodes.status?.dataset.scanBlocked === "true") {
                setStatus("");
            }
            if (nodes.jumpApply) {
                const showAction = Boolean(nextStep?.actionLabel && nextStep?.actionType);
                nodes.jumpApply.hidden = !showAction;
                if (showAction) nodes.jumpApply.textContent = nextStep.actionLabel;
            }
            if (nodes.stageBadge) {
                const showStage = Boolean(meta?.stageText && meta.stageTone !== "applied");
                if (showStage) {
                    nodes.stageBadge.hidden = false;
                    nodes.stageBadge.textContent = meta.stageText;
                    nodes.stageBadge.dataset.stage = meta.stageTone || "";
                } else {
                    nodes.stageBadge.hidden = true;
                    nodes.stageBadge.textContent = "";
                    delete nodes.stageBadge.dataset.stage;
                }
            }
        }
    });

    nodes.jumpApply?.addEventListener("click", () => {
        if (nextStepActionType) scanEditor?.handleNextStepAction?.(nextStepActionType);
        else scanEditor?.focusApply?.();
    });

    // Scan log modal close handlers
    nodes.scanLogModalClose?.addEventListener("click", closeScanLogModal);
    nodes.scanLogModal?.addEventListener("click", event => {
        if (event.target === nodes.scanLogModal) closeScanLogModal();
    });

    // Global form events
    nodes.form.addEventListener("input", event => {
        if (event.target?.closest?.("[data-support-ui-only='true']")) return;
        if (projectionRequest) {
            projectionRequest = null;
            setSaveIndicator("已保留手动输入内容", "", true);
        }
        dirty = true;
    });
    nodes.form.addEventListener("change", event => {
        if (event.target?.closest?.("[data-support-ui-only='true']")) return;
        dirty = true;
    });
    nodes.form.addEventListener("submit", event => {
        event.preventDefault();
        void saveCoordinate();
    });
    nodes.addCategoryBinding?.addEventListener("click", addCategoryBinding);
    nodes.radius.required = false;

    nodes.form.querySelectorAll("[data-projection]").forEach(button => {
        button.addEventListener("click", () => void importProjection(button.dataset.projection));
    });
    bindValidatedCoordinateTriple(nodes.x, nodes.y, nodes.z);
    for (const fields of [nodes.region, nodes.categoryOverall]) {
        for (const corner of [fields.first, fields.second]) {
            bindValidatedCoordinateTriple(corner.x, corner.y, corner.z);
        }
    }

    // Outside click & Escape handling
    document.addEventListener("pointerdown", event => {
        if (addMenuOpen && !nodes.add.contains(event.target) && !nodes.addMenu.contains(event.target)) {
            setAddMenuOpen(false);
        }
        if (folderChipOpen && !nodes.folderPicker.contains(event.target)) {
            setFolderChipOpen(false);
        }
        if (zoneMoreOpen && !nodes.zoneMoreWrap.contains(event.target)) {
            setZoneMoreOpen(false);
        }
        if (categoryMenuOpen && !categoryMenuOpen.wrap.contains(event.target)
                && !categoryMenuOpen.drawer?.contains(event.target)) {
            setCategoryMenuOpen(categoryMenuOpen, false);
        }
    }, window.Stowling?.pageEvents);

    document.addEventListener("keydown", event => {
        if (event.key !== "Escape") return;
        if (nodes.scanLogModal && !nodes.scanLogModal.hidden) {
            event.preventDefault();
            closeScanLogModal();
            return;
        }
        if (addMenuOpen) { event.preventDefault(); setAddMenuOpen(false); return; }
        if (folderChipOpen) { event.preventDefault(); setFolderChipOpen(false); return; }
        if (zoneMoreOpen) { event.preventDefault(); setZoneMoreOpen(false); return; }
        if (categoryMenuOpen) { event.preventDefault(); setCategoryMenuOpen(categoryMenuOpen, false, true); }
    }, window.Stowling?.pageEvents);

    S.guard?.(() => !busy && !autoSaveInFlight && !coordinates.some(item => !item.saved));
    window.addEventListener("beforeunload", event => {
        if (!coordinates.some(item => !item.saved) && !autoSaveInFlight) return;
        event.preventDefault();
        event.returnValue = "";
    }, window.Stowling?.pageEvents);
    window.addEventListener("hashchange", () => {
        const kind = {"#coordinate-points": "point", "#regions": "region",
            "#category-zones": "category-zone"}[window.location.hash];
        const selected = coordinates.find(item => item.kind === kind);
        if (!kind || !leaveEditor()) return;
        state.selectedId = selected?.id || "";
        state.editorKind = kind;
        render();
    }, window.Stowling?.pageEvents);

    syncLibraryDrawerOpen();
    render();
    S.onConnected(async () => {
        await writeAction(loadDirectory, "坐标资源已同步");
    });
    S.mountPage("coordinates");
})();
