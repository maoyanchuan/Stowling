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
     * expansionStep: number, bulkStacks: number, ignoreMarkerPositions: boolean,
     * ignoredMarkerPositions: CoordinateCorner[], ignoreRepeatedBlocks: boolean,
     * multiItemBindingsEnabled: boolean, multiItemBindings: CategoryItemBinding[],
     * unstackableOverflowRef: string}} CategoryOptions */

    /** @typedef {{key: string, select: HTMLSelectElement, wrap: HTMLElement,
     * trigger: HTMLButtonElement, current: HTMLElement, menu: HTMLElement,
     * options: HTMLButtonElement[]}} CategorySelect */

    /** @typedef {{id: string, name: string, kind: string, folderId: string,
     * x?: number, y?: number, z?: number, radius?: number|null, dimension?: string,
     * saved?: boolean, originalOptions?: CategoryOptions,
     * originalExpansion?: object,
     * region?: CoordinateRegion, overallRegion?: CoordinateRegion,
     * bindings?: CategoryBinding[], categoryOptions?: CategoryOptions}} Coordinate */

    const S = window.Stowling;
    const Model = window.StowlingCoordinateEditorModel;
    const folders = [];
    const coordinates = [];
    let directory = null;
    let busy = false;
    let dirty = false;
    let projectionRequest = null;
    const state = {
        selectedId: coordinates[0]?.id || "",
        editorKind: coordinates[0]?.kind || "point",
        showKindPicker: false
    };
    let draggedId = "";
    let draggedItem = null;
    let dropPlaceholder = null;
    let placeholderLocation = "";
    let kindMenuOpen = false;
    let categoryMenuOpen = null;
    let renamingFolderId = "";
    let folderMenuState = null;
    let libraryQuery = "";
    let libraryKindFilter = "all";
    const reveals = new WeakMap();
    const workspace = document.querySelector("#workspace") || document.body;
    const shell = document.querySelector(".coordinate-shell");
    const nodes = {
        list: document.querySelector("#coordinate-list"),
        search: document.querySelector("#coordinate-search"),
        kindFilterButtons: Array.from(document.querySelectorAll("#coordinate-kind-filter [data-filter-kind]")),
        collapseLibrary: document.querySelector("#library-collapse-toggle"),
        wideToggle: document.querySelector("#editor-wide-toggle"),
        kindBadge: document.querySelector("#editor-kind-badge"),
        stageBadge: document.querySelector("#editor-stage-badge"),
        nextStep: document.querySelector("#editor-next-step"),
        nextStepDot: document.querySelector("#editor-next-step-dot"),
        nextStepText: document.querySelector("#editor-next-step-text"),
        jumpApply: document.querySelector("#editor-jump-apply"),
        storageCards: Array.from(document.querySelectorAll("#storage-method-cards [data-storage-choice]")),
        storageBulkNote: document.querySelector("#storage-bulk-note"),
        add: document.querySelector("#add-coordinate"),
        kind: document.querySelector("#coordinate-kind"),
        kindWrap: document.querySelector(".coordinate-kind-select"),
        kindPicker: document.querySelector("#coordinate-kind-picker"),
        kindTrigger: document.querySelector("#coordinate-kind-trigger"),
        kindCurrent: document.querySelector("#coordinate-kind-current"),
        kindMenu: document.querySelector("#coordinate-kind-menu"),
        kindOptions: Array.from(document.querySelectorAll("[data-coordinate-kind]")),
        addFolder: document.querySelector("#add-folder"),
        folderForm: document.querySelector("#folder-form"),
        folderName: document.querySelector("#folder-name"),
        cancelFolder: document.querySelector("#cancel-folder"),
        footer: document.querySelector("#library-footer"),
        empty: document.querySelector("#editor-empty"),
        content: document.querySelector("#editor-content"),
        title: document.querySelector("#editor-title"),
        subtitle: document.querySelector("#editor-subtitle"),
        pointFields: Array.from(document.querySelectorAll("[data-point-field]")),
        pointOptions: document.querySelector("#point-options"),
        regionFields: document.querySelector("#region-fields"),
        categoryFields: document.querySelector("#category-zone-fields"),
        categorySetupRow: document.querySelector("#category-setup-row"),
        categoryBindings: document.querySelector("#category-bindings"),
        addCategoryBinding: document.querySelector("#add-category-binding"),
        form: document.querySelector("#coordinate-form"),
        name: document.querySelector("#coordinate-name"),
        x: document.querySelector("#coordinate-x"),
        y: document.querySelector("#coordinate-y"),
        z: document.querySelector("#coordinate-z"),
        radius: document.querySelector("#coordinate-radius"),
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
        regionStorageModeField: document.querySelector("#region-storage-mode-field"),
        regionStorageOffHint: document.querySelector("#region-storage-off-hint"),
        regionStorageModeWrap: document.querySelector("#region-storage-mode-wrap"),
        regionStorageMode: document.querySelector("#region-storage-mode"),
        duplicate: document.querySelector("#duplicate-coordinate"),
        remove: document.querySelector("#delete-coordinate"),
        status: document.querySelector("#editor-status")
    };

    /** @typedef {{root: HTMLElement, fields: Object<string, HTMLElement>,
     * selects: CategorySelect[], supportExpanded: boolean,
     * values?: CategoryOptions, active?: boolean,
     * initialized?: boolean, positionsExpanded: boolean, bindingsExpanded: boolean,
     * repeatsExpanded: boolean, recognitionExpanded: boolean,
     * ruleSelects: CategorySelect[]}} CategoryOptionsContext */
    const bindingOptions = new WeakMap();
    let standingEditor = null;
    let scanEditor = null;
    const regionStorageModeControl = nodes.regionStorageModeWrap ? {
        key: "regionStorageMode",
        wrap: nodes.regionStorageModeWrap,
        select: nodes.regionStorageMode,
        trigger: nodes.regionStorageModeWrap.querySelector(".category-select-trigger"),
        current: nodes.regionStorageModeWrap.querySelector(".category-select-current"),
        menu: nodes.regionStorageModeWrap.querySelector(".category-select-menu"),
        options: Array.from(nodes.regionStorageModeWrap.querySelectorAll(".category-select-option"))
    } : null;
    let supportController = null;
    let nextStepActionType = "";
    const globalOptionsRoot = document.querySelector(".category-options");
    const bindingOptionsTemplate = globalOptionsRoot.cloneNode(true);
    const globalCategoryContext = createCategoryOptionsContext(globalOptionsRoot);

    /** @param {HTMLElement} root @returns {CategoryOptionsContext} */
    function createCategoryOptionsContext(root) {
        const fields = {};
        for (const key of ["scope-mode", "recognition-mode", "storage-method", "no-cache-row",
            "no-cache-location", "ignore-support", "support-expand", "support-block-row",
            "support-block", "bulk-ratio-row", "bulk-stacks", "bulk-percent",
            "quota-unit", "arrangement-row", "arrangement", "quota-summary", "chest-preview",
            "per-item-row", "per-item-stacks",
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
        return {root, fields, selects, supportExpanded: false,
            positionsExpanded: false, bindingsExpanded: false, repeatsExpanded: false,
            recognitionExpanded: false, ruleSelects: []};
    }

    /** @param {HTMLElement} content @param {boolean} expanded
     * @param {boolean} animate @param {string} [kind] @returns {void} */
    function reveal(content, expanded, animate, kind = "panel") {
        if (kind === "panel" && content.classList.contains("category-option-sub")) {
            content.dataset.collapsed = String(!expanded);
            let panel = content.parentElement;
            if (!panel.classList.contains("category-option-reveal")) {
                panel = document.createElement("div");
                panel.className = "category-option-reveal";
                panel.hidden = content.hidden;
                content.before(panel);
                panel.append(content);
                content.hidden = false;
            }
            content = panel;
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
        if (kind === "panel") {
            content.style.minHeight = "0";
        }
        const frames = kind === "menu" ? [
            {opacity, transform},
            {opacity: expanded ? 1 : 0, transform: expanded ? "none" : offset}
        ] : [
            {height: `${height}px`, opacity},
            {height: `${expanded ? expandedHeight : 0}px`, opacity: expanded ? 1 : 0}
        ];
        if (kind === "panel") content.style.overflow = "hidden";
        const animation = content.animate(frames, {
            duration: expanded ? 200 : 150,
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

    /** @param {CategorySelect} control @returns {boolean} */
    function isLocationCategorySelect(control) {
        return control?.key === "unstackableOverflowRef" || control?.key === "noCacheLocation";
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
            return ({ NORMAL: "散装", BOX_MIXED: "杂盒", BOX_PURE: "纯盒" })[resource.storageMode] || "";
        }
        return "";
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
            control.trigger.classList.add("is-coord-trigger");
        } else {
            control.current.textContent = control.select.multiple
                ? selected.length > 2 ? `已选 ${selected.length} 个区域`
                    : selected.map(option => option.textContent).join("、") || "请选择识别区与储存区"
                : selected[0]?.textContent || "";
        }
        control.trigger.disabled = control.select.disabled;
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
        if (open && categoryMenuOpen && categoryMenuOpen !== control) {
            setCategoryMenuOpen(categoryMenuOpen, false, false, false);
        }
        categoryMenuOpen = open ? control : categoryMenuOpen;
        const optionRow = control.wrap.closest(".category-option-row, .category-option-sub");
        if (open) optionRow?.setAttribute("data-menu-open", "true");
        else optionRow?.removeAttribute("data-menu-open");

        if (isLocationCategorySelect(control)) {
            ensureCategoryLocationDrawer(control);
            control.menu.hidden = true;
            if (open) {
                control.drawerQuery = "";
                control.drawerType = "all";
                if (optionRow && optionRow.parentElement && optionRow.nextElementSibling !== control.drawer) {
                    optionRow.after(control.drawer);
                }
                renderCategoryLocationDrawer(control);
                control.drawer.hidden = false;
                control.drawer.inert = false;
                control.trigger.setAttribute("aria-expanded", "true");
            } else {
                control.drawer.hidden = true;
                control.drawer.inert = true;
                control.trigger.setAttribute("aria-expanded", "false");
            }
            if (!open && categoryMenuOpen === control) categoryMenuOpen = null;
            if (focus) {
                if (open) {
                    (control.drawer.querySelector('.coord-pill[aria-selected="true"]')
                        || control.drawer.querySelector(".coord-pill"))?.focus();
                } else {
                    control.trigger.focus();
                }
            }
            return;
        }

        if (open) {
            control.menu.hidden = false;
            const bounds = control.trigger.getBoundingClientRect();
            const height = control.menu.scrollHeight;
            const below = window.innerHeight - bounds.bottom - 12;
            control.menu.dataset.placement = below < height && bounds.top > height + 12
                ? "above" : "below";
        }
        control.trigger.setAttribute("aria-expanded", String(open));
        reveal(control.menu, open, animate, "menu");
        if (!open && categoryMenuOpen === control) categoryMenuOpen = null;
        if (!focus) return;
        if (open) {
            (control.options.find(option => option.dataset.categoryValue === control.select.value)
                || control.options[0])?.focus();
        } else {
            control.trigger.focus();
        }
    }

    /** @param {CategorySelect} control @param {string} value @returns {void} */
    function selectCategoryOption(control, value) {
        if (!control.options.some(option => option.dataset.categoryValue === value)) return;
        control.changedValue = value;
        if (control.select.multiple) {
            const option = Array.from(control.select.options).find(option => option.value === value);
            option.selected = !option.selected;
        } else {
            control.select.value = value;
        }
        syncCategorySelect(control);
        control.select.dispatchEvent(new Event("change", {bubbles: true}));
        if (!control.select.multiple) setCategoryMenuOpen(control, false, true);
    }

    /** @returns {void} */
    function clearDropTargets() {
        nodes.list.querySelectorAll(".folder-drop-target").forEach(target => {
            target.classList.remove("folder-drop-target");
        });
        nodes.list.querySelectorAll(".drop-before, .drop-after").forEach(target => {
            target.classList.remove("drop-before", "drop-after");
        });
        nodes.list.querySelectorAll(".root-drop-target").forEach(target => {
            target.classList.remove("root-drop-target");
        });
    }

    /** @returns {Map<Element, number>} */
    function captureCoordinatePositions() {
        const positions = new Map();
        nodes.list.querySelectorAll(".coordinate-item:not(.dragging)").forEach(item => {
            positions.set(item, item.getBoundingClientRect().top);
        });
        return positions;
    }

    /** @param {Map<Element, number>} previous @returns {void} */
    function animateCoordinateShift(previous) {
        const reduced = window.matchMedia?.("(prefers-reduced-motion: reduce)")?.matches;
        if (reduced || !Element.prototype.animate) return;
        nodes.list.querySelectorAll(".coordinate-item:not(.dragging)").forEach(item => {
            const before = previous.get(item);
            if (before === undefined) return;
            const delta = before - item.getBoundingClientRect().top;
            if (Math.abs(delta) < 1) return;
            item.animate(
                [{transform: `translateY(${delta}px)`}, {transform: "translateY(0)"}],
                {duration: 220, easing: "cubic-bezier(0.16, 1, 0.3, 1)"}
            );
        });
    }

    /** @param {HTMLElement} host @param {HTMLElement|null} before
     * @param {string} text @param {string} location @returns {void} */
    function movePlaceholder(host, before, text, location) {
        if (!dropPlaceholder) return;
        if (placeholderLocation === location) return;
        const previous = captureCoordinatePositions();
        placeholderLocation = location;
        dropPlaceholder.textContent = text;
        if (before) before.before(dropPlaceholder);
        else host.append(dropPlaceholder);
        animateCoordinateShift(previous);
    }

    /** @param {HTMLElement} host @param {number} clientY
     * @returns {HTMLElement|null} */
    function coordinateDropTarget(host, clientY) {
        return Array.from(host.querySelectorAll(
            ":scope > .coordinate-item:not(.dragging)"
        )).find(item => clientY < item.getBoundingClientRect().top
            + item.getBoundingClientRect().height / 2) || null;
    }

    /** @param {string} folderId @param {string} [beforeId] @returns {boolean} */
    function placeDraggedCoordinate(folderId, beforeId = "") {
        const sourceIndex = coordinates.findIndex(value => value.id === draggedId);
        if (sourceIndex < 0) return false;
        const [moved] = coordinates.splice(sourceIndex, 1);
        moved.folderId = folderId;
        const targetIndex = beforeId
            ? coordinates.findIndex(value => value.id === beforeId)
            : -1;
        coordinates.splice(targetIndex < 0 ? coordinates.length : targetIndex, 0, moved);
        return true;
    }

    /** @param {string} kind @returns {string} */
    function kindLabel(kind) {
        return {
            point: "坐标点",
            region: "区域",
            "category-zone": "分类区"
        }[kind] || "坐标点";
    }

    /** @returns {CoordinateCorner} */
    function emptyCorner() {
        return {x: 0, y: 64, z: 0};
    }

    /** @returns {CoordinateRegion} */
    function emptyRegion() {
        return {first: emptyCorner(), second: emptyCorner()};
    }

    /** @param {CoordinateRegion} region @returns {CoordinateRegion} */
    function cloneRegion(region) {
        return {first: {...region.first}, second: {...region.second}};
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
            recognitionMode: "marker",
            unstackableOverflowRef: "",
            storageMethod: "bulk",
            noCacheLocation: "inside-box",
            ignoreSupportBlock: false,
            supportBlock: "",
            cacheDestination: "",
            expansionDirection: "AUTO",
            expansionStep: 1,
            bulkStacks: 27,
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

    /** @param {HTMLElement} card @param {boolean} open @returns {void} */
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

    /** @param {CategoryOptions} options @param {CategoryOptionsContext} [context]
     * @returns {void} */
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

    /** @param {CategoryOptionsContext} [context] @returns {CategoryOptions} */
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
            refillLooseFullBoxes: fields["refill-full"].checked,
        };
    }

    /** @param {CategoryOptionsContext} [context] @param {boolean} [animate] @returns {void} */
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

    /** @param {CategoryOptionsContext} context @param {boolean} animate @returns {void} */
    function updateUnstackableMode(context, animate) {
        const global = context === globalCategoryContext;
        const scanning = document.querySelector("#category-setup-mode")?.value === "scan";
        const unstackable = !scanning && globalCategoryContext.fields["recognition-mode"].value
            === "unstackable";
        const scopeRow = context.fields["scope-mode"].closest(".category-option-row");
        scopeRow.hidden = scanning;
        scopeRow.inert = scanning;
        const recognition = context.selects.find(item => item.key === "recognitionMode");
        const localRecognition = recognition.wrap.closest(".category-option-row");
        if (!global) {
            for (const option of recognition.menu.children) {
                option.hidden = option.dataset.categoryValue === "unstackable";
            }
            recognition.options = Array.from(recognition.menu.children)
                .filter(option => !option.hidden);
        }
        localRecognition.hidden = scanning || (!global && unstackable);
        localRecognition.inert = scanning || (!global && unstackable);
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
        bindingsRow.hidden = unstackable;
        bindingsRow.inert = unstackable;
        reveal(context.fields["bindings-panel"], !unstackable
            && context.fields["multi-bindings"].checked && context.bindingsExpanded, animate);
        context.fields["unstackable-overflow"].disabled = !global || !unstackable;
        reveal(context.fields["unstackable-overflow-row"], global && unstackable, animate);
        if (categoryMenuOpen && (categoryMenuOpen.wrap.closest("[inert]")
                || categoryMenuOpen.trigger.disabled)) {
            setCategoryMenuOpen(categoryMenuOpen, false, false, false);
        }
        context.selects.forEach(syncCategorySelect);
    }

    /** @param {CategoryOptionsContext} context @returns {boolean} */
    function validateCategoryOptions(context) {
        if (context.active === false) return true;
        const fields = context.fields;
        if (fields["storage-method"].value === "mixed") {
            const percent = fields["quota-unit"].value === "percent";
            const stacks = percent ? 0 : fields["bulk-stacks"].valueAsNumber;
            if (percent && !fields["bulk-percent"].checkValidity()) return false;
            if (!Number.isInteger(stacks) || stacks < 0 || stacks > 54) {
                setStatus("散货占比请填写 0 到 54 之间的整数组数。", "error");
                return false;
            }
        }
        if (fields["storage-method"].value === "per-item") {
            const stacks = fields["per-item-stacks"].valueAsNumber;
            if (!Number.isInteger(stacks) || stacks < 1 || stacks > 54) {
                setStatus("每种物品保留散货请填写 1 到 54 之间的整数组数。", "error");
                return false;
            }
        }
        return globalCategoryContext.fields["recognition-mode"].value === "unstackable"
            || validateCustomRules(context);
    }

    /** @param {CategoryOptionsContext} context @returns {void} */
    function syncCategoryOptionSummaries(context) {
        const fields = context.fields;
        const enabled = ["ignore-support", "ignore-positions", "ignore-repeated"]
            .filter(key => fields[key].checked).length;
        fields["recognition-summary"].textContent = enabled ? `已启用 ${enabled} 项` : "未启用";
        const rules = fields["rules-list"].children.length;
        fields["bindings-summary"].textContent = fields["multi-bindings"].checked
            ? `${rules} 条规则` : (rules ? `已关闭 · ${rules} 条规则` : "未启用");
    }

    /** @param {CategoryOptionsContext} context @param {boolean} open
     * @param {boolean} [animate] @returns {void} */
    function setRecognitionGroupOpen(context, open, animate = true) {
        context.recognitionExpanded = open;
        context.fields["recognition-expand"].setAttribute("aria-expanded", String(open));
        reveal(context.fields["recognition-panel"], open, animate);
    }

    /** @param {HTMLElement} host @param {string} title @param {HTMLElement} control
     * @param {string} [help] @returns {HTMLElement} */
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
        if (S.isSetblockCommand(text)) return S.parseCoordinateTriple(text);
        const cleaned = text.replace(/\b[xyz]\s*[:=：]?\s*/gi, " ").replace(/[()\[\]{}（）【】]/g, " ");
        const tokens = cleaned.split(/[\s,，;；/]+/).filter(Boolean);
        if (tokens.length !== 3) return null;
        const values = [];
        for (const token of tokens) {
            if (!/^[+-]?\d+$/.test(token)) return null;
            const parsed = Number(token);
            if (!Number.isInteger(parsed) || parsed < -2147483648 || parsed > 2147483647) {
                return null;
            }
            values.push(parsed);
        }
        return values;
    }

    async function importProjection(target) {
        if (busy || !S.isConnected()) return;
        const request = Symbol();
        projectionRequest = request;
        const current = () => request === projectionRequest && nodes.form.isConnected && !busy;
        setStatus("正在读取投影选区…");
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
            // Apply the complete bounds before notifying the layout editor of the change.
            for (const {input, value} of entries) input.value = String(value);
            projectionRequest = null;
            entries[0].input.dispatchEvent(new Event("input", {bubbles: true}));
            entries[0].input.dispatchEvent(new Event("change", {bubbles: true}));
            if (target !== "overall" || nodes.status.dataset.scanBlocked !== "true") {
                setStatus("已填入投影坐标，请核对后保存。", "success");
            }
        } catch (error) {
            if (current()) setStatus(error.message || "读取投影选区失败，请手动填写。", "error");
        } finally {
            if (projectionRequest === request) projectionRequest = null;
        }
    }

    /** @param {...HTMLInputElement} inputs @returns {void} */
    function bindValidatedCoordinateTriple(...inputs) {
        if (inputs.length !== 3 || inputs.some(input => !input)) return;
        if (inputs.some(input => input.dataset.validatedTriple === "true")) return;
        for (const input of inputs) {
            input.dataset.validatedTriple = "true";
            input.addEventListener("paste", event => {
                const raw = event.clipboardData?.getData("text") || "";
                const trimmed = raw.trim();
                if (!trimmed || /^[+-]?\d+$/.test(trimmed)) return;
                const values = parseStrictCoordinateTriple(trimmed);
                if (!values) {
                    event.preventDefault();
                    setStatus("粘贴坐标需要包含 3 个有效整数（X Y Z），已保留原数值。", "error");
                    return;
                }
                event.preventDefault();
                inputs.forEach((control, index) => {
                    control.value = String(values[index]);
                    control.classList.remove("is-pasted");
                    void control.offsetWidth;
                    control.classList.add("is-pasted");
                    control.dispatchEvent(new Event("input", {bubbles: true}));
                    control.dispatchEvent(new Event("change", {bubbles: true}));
                });
                inputs[0].focus();
                inputs[0].select?.();
            });
        }
    }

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

    /** @param {CategoryOptionsContext} context @param {CoordinateCorner} [position]
     * @returns {void} */
    function appendExcludedPosition(context, position = emptyCorner()) {
        const row = document.createElement("div");
        row.className = "category-position-entry";
        const remove = document.createElement("button");
        remove.type = "button";
        remove.className = "ghost danger";
        remove.textContent = "删除";
        remove.setAttribute("aria-label", "删除排除坐标");
        remove.addEventListener("click", () => {
            row.remove();
            dirty = true;
            scanEditor?.markChanged();
            context.fields["add-position"].focus();
        });
        row.append(createRulePosition(position), remove);
        context.fields["positions-list"].append(row);
    }

    /** @param {string} value @param {string[][]|null} [choices]
     * @param {string} [label] @returns {CategorySelect} */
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
        return {key: "bindingTarget", select, wrap, trigger, current, menu,
            options: Array.from(menu.children)};
    }

    /** @param {string[]} values @param {string[][]} choices
     * @param {(values: string[], changed: string) => string[]} changed @returns {object} */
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
        return {root: control.wrap, trigger: control.trigger,
            close: () => {
                if (categoryMenuOpen === control) {
                    setCategoryMenuOpen(control, false, false, false);
                }
            }};
    }

    /** @returns {object[]} */
    function standingBindingChoices() {
        return Array.from(nodes.categoryBindings.children, (card, index) => ({
            id: card.dataset.bindingId,
            name: card.querySelector(".category-binding-name").value.trim()
                || `绑定组 ${index + 1}`
        }));
    }

    /** @param {HTMLElement} form @returns {void} */
    function syncItemBindingHeading(form) {
        const name = form.querySelector('[data-rule-field="name"]').value.trim() || "未命名规则";
        const ids = form.querySelector("textarea").value.trim().split(/\s+/).filter(Boolean);
        form.querySelector(".category-rule-count").textContent = `${new Set(ids).size} 项物品`;
        const action = form.dataset.collapsed === "true" ? "展开" : "收起";
        form.querySelector(".category-rule-toggle").setAttribute(
            "aria-label", `${action}物品绑定：${name}`
        );
    }

    /** @param {HTMLElement} form @param {boolean} open @param {boolean} [animate]
     * @returns {void} */
    function setItemBindingOpen(form, open, animate = true) {
        form.dataset.collapsed = String(!open);
        form.querySelector(".category-rule-toggle").setAttribute("aria-expanded", String(open));
        if (!open && categoryMenuOpen && form.contains(categoryMenuOpen.wrap)) {
            setCategoryMenuOpen(categoryMenuOpen, false, false, false);
        }
        reveal(form.querySelector(".category-rule-body"), open, animate);
        syncItemBindingHeading(form);
    }

    /** @param {CategoryOptionsContext} context @param {CategoryItemBinding} [rule]
     * @returns {void} */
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
        toggle.append(globalCategoryContext.fields["bindings-expand"]
            .querySelector("svg").cloneNode(true));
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
        remove.className = "ghost danger";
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
            context.fields["add-rule"].focus();
        });
        context.fields["rules-list"].append(form);
        setItemBindingOpen(form, Boolean(rule.expanded), false);
    }

    /** @param {HTMLElement} form @returns {CategoryItemBinding} */
    function readItemBinding(form) {
        /** @param {string} key @returns {string} */
        const read = key => form.querySelector(`[data-rule-field="${key}"]`).value;
        return {name: read("name"), targetType: read("targetType"), markerId: read("markerId"),
            position: readRulePosition(form), itemIds: read("itemIds"),
            expanded: form.dataset.collapsed === "false"};
    }

    /** @param {CategoryOptionsContext} context @param {boolean} [animate] @returns {void} */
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

    /** @param {CoordinateCorner} position @returns {boolean} */
    function validRulePosition(position) {
        return Object.values(position).every(value => Number.isInteger(value)
            && value >= -2147483648 && value <= 2147483647);
    }

    /** @param {CategoryOptionsContext} context @returns {boolean} */
    function validateCustomRules(context) {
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
        if (invalidRule !== null) {
            context.bindingsExpanded = true;
            updateCustomRuleState(context, false);
            setItemBindingOpen(context.fields["rules-list"].children[invalidRule], true, false);
        } else if (invalidPositions) {
            context.recognitionExpanded = true;
            context.positionsExpanded = true;
            updateCustomRuleState(context, false);
        }
        setStatus(message, "error");
        return false;
    }

    /** @returns {CategoryOptions} */
    function bindingDefaultOptions() {
        const options = readCategoryOptions();
        return {...options, unstackableOverflowRef: "",
            recognitionMode: options.recognitionMode === "unstackable"
                ? "marker" : options.recognitionMode};
    }

    /** @param {CategoryBinding} binding @returns {CategoryOptionsContext} */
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
        root.querySelectorAll("[data-menu-open]").forEach(row => {
            row.removeAttribute("data-menu-open");
        });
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

    /** @param {HTMLElement} host @param {string} title @param {string} regionKind
     * @param {string} bindingId @param {CoordinateRegion} region @returns {void} */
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
            bindValidatedCoordinateTriple(...fields.querySelectorAll(
                `[data-binding-corner="${corner}"]`));
        }
        host.append(fieldset);
    }

    /** @param {CategoryBinding} binding @param {number} index @param {boolean} [open]
     * @returns {HTMLElement} */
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
        toggle.innerHTML = "<svg aria-hidden=\"true\" width=\"16\" height=\"16\" "
            + "viewBox=\"0 0 24 24\" fill=\"none\" stroke=\"currentColor\" "
            + "stroke-width=\"1.8\"><path d=\"m6 9 6 6 6-6\"/></svg>";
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
        name.addEventListener("click", event => {
            event.stopPropagation();
        });
        name.addEventListener("keydown", event => event.stopPropagation());
        name.addEventListener("input", () => standingEditor?.refresh());
        const remove = document.createElement("button");
        remove.type = "button";
        remove.className = "ghost danger category-binding-remove";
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
        const grid = document.createElement("div");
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
        const status = document.createElement("span");
        status.className = "category-binding-override-status";
        status.textContent = "独立设置";
        const enabled = document.createElement("input");
        enabled.className = "category-binding-enabled";
        enabled.type = "checkbox";
        enabled.checked = Boolean(binding.optionsEnabled);
        enabled.setAttribute("role", "switch");
        enabled.setAttribute("aria-label", `启用绑定组 ${index + 1}独立设置`);
        enabled.setAttribute("aria-controls", detail.id);
        override.append(status, enabled);
        override.addEventListener("click", event => event.stopPropagation());
        summary.append(override);
        context.initialized = Boolean(binding.categoryOptions);
        /** @param {boolean} animate @returns {void} */
        const updateOverride = animate => {
            if (enabled.checked && !context.initialized) {
                writeCategoryOptions(bindingDefaultOptions(), context);
                context.initialized = true;
            }
            enabled.setAttribute("aria-expanded", String(enabled.checked));
            context.active = enabled.checked;
            updateCategoryOptionState(context, false);
            if (!enabled.checked && categoryMenuOpen
                    && context.root.contains(categoryMenuOpen.wrap)) {
                setCategoryMenuOpen(categoryMenuOpen, false, false, false);
            }
            reveal(detail, enabled.checked, animate);
        };
        enabled.addEventListener("change", () => updateOverride(true));
        updateOverride(false);
        grid.className = "coordinate-region-grid";
        appendBindingRegion(
            grid,
            "标识物识别区",
            "marker",
            binding.id,
            binding.markerRegion || emptyRegion()
        );
        appendBindingRegion(
            grid,
            "储存区",
            "storage",
            binding.id,
            binding.storageRegion || emptyRegion()
        );
        const actions = document.createElement("div");
        actions.className = "category-binding-actions";
        actions.append(remove);
        content.append(grid, detail, actions);
        body.append(content);
        card.append(summary, body);
        setCategoryBindingOpen(card, open);
        return card;
    }

    /** @returns {void} */
    function updateCategoryBindingCards() {
        const cards = Array.from(nodes.categoryBindings.children);
        cards.forEach((card, index) => {
            card.querySelector(".category-binding-name").placeholder = `绑定组 ${index + 1}`;
            card.querySelector(".category-binding-remove").disabled = cards.length <= 1;
        });
        standingEditor?.refresh();
    }

    /** @param {CategoryBinding[]} bindings @returns {void} */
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
            nextId,
            bindInputs: window.Stowling?.bindCoordinateInputs,
            changed: () => { dirty = true; scanEditor?.markChanged(); }
        });
        document.querySelector("#category-standing-settings")
            .replaceChildren(standingEditor.root);
        updateCategoryBindingCards();
    }

    /** @returns {void} */
    function addCategoryBinding() {
        dirty = true;
        const index = nodes.categoryBindings.children.length;
        nodes.categoryBindings.append(createCategoryBindingCard(emptyBinding(), index, true));
        updateCategoryBindingCards();
    }

    /** @param {HTMLElement} card @param {string} regionKind
     * @returns {CoordinateRegion|null} */
    function readBindingRegion(card, regionKind) {
        const fields = {first: {}, second: {}};
        for (const corner of ["first", "second"]) {
            for (const axis of ["x", "y", "z"]) {
                fields[corner][axis] = card.querySelector(
                    `[data-binding-region="${regionKind}"]`
                        + `[data-binding-corner="${corner}"][data-binding-axis="${axis}"]`
                );
            }
        }
        return readRegionFields(fields);
    }

    /** @returns {CategoryBinding[]|null} */
    function readCategoryBindings() {
        const cards = Array.from(nodes.categoryBindings.children);
        if (!cards.length) return null;
        if (standingEditor && !standingEditor.valid()) {
            setStatus("请为每个站位选择有效的识别区与储存区。", "error");
            return null;
        }
        const bindings = cards.map((card, index) => {
            const markerRegion = readBindingRegion(card, "marker");
            const storageRegion = readBindingRegion(card, "storage");
            if (!markerRegion || !storageRegion) return null;
            return {
                id: card.dataset.bindingId || nextId(),
                name: card.querySelector(".category-binding-name").value.trim()
                    || `绑定组 ${index + 1}`,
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

    /** @param {{x: HTMLInputElement, y: HTMLInputElement, z: HTMLInputElement}}
     * fields @param {CoordinateCorner} corner @returns {void} */
    function writeCornerFields(fields, corner) {
        fields.x.value = String(corner.x);
        fields.y.value = String(corner.y);
        fields.z.value = String(corner.z);
    }

    /** @param {{x: HTMLInputElement, y: HTMLInputElement, z: HTMLInputElement}}
     * fields @returns {CoordinateCorner|null} */
    function readCornerFields(fields) {
        const values = [fields.x.value, fields.y.value, fields.z.value].map(integerValue);
        if (values.some(value => value === null)) return null;
        return {x: values[0], y: values[1], z: values[2]};
    }

    /** @param {{first: object, second: object}} fields
     * @param {CoordinateRegion} region @returns {void} */
    function writeRegionFields(fields, region) {
        writeCornerFields(fields.first, region.first);
        writeCornerFields(fields.second, region.second);
    }

    /** @param {{first: object, second: object}} fields
     * @returns {CoordinateRegion|null} */
    function readRegionFields(fields) {
        const first = readCornerFields(fields.first);
        const second = readCornerFields(fields.second);
        if (!first || !second) return null;
        return {first, second};
    }

    /** @param {HTMLElement} group @param {boolean} enabled @returns {void} */
    function setFieldGroupEnabled(group, enabled) {
        group.hidden = !enabled;
        group.querySelectorAll("input, select, textarea, button").forEach(control => {
            control.disabled = !enabled;
        });
    }

    /** @param {string} kind @returns {boolean} */
    function isCoordinateKind(kind) {
        return ["point", "region", "category-zone"].includes(kind);
    }

    /** @param {string} kind @returns {void} */
    function syncKindMenu(kind) {
        const selected = isCoordinateKind(kind) ? kind : "point";
        nodes.kind.value = selected;
        nodes.kindCurrent.textContent = kindLabel(selected);
        nodes.kindOptions.forEach(option => {
            const active = option.dataset.coordinateKind === selected;
            option.setAttribute("aria-selected", String(active));
            option.tabIndex = active ? 0 : -1;
        });
    }

    /** @param {boolean} open @param {boolean} [focus] @returns {void} */
    function setKindMenuOpen(open, focus = false) {
        kindMenuOpen = open;
        if (open) {
            nodes.kindMenu.hidden = false;
            const bounds = nodes.kindTrigger.getBoundingClientRect();
            const height = nodes.kindMenu.scrollHeight;
            const below = window.innerHeight - bounds.bottom - 12;
            nodes.kindMenu.dataset.placement = below < height && bounds.top > height + 12
                ? "above" : "below";
        }
        nodes.kindTrigger.setAttribute("aria-expanded", String(open));
        reveal(nodes.kindMenu, open, true, "menu");
        if (!focus) return;
        if (open) {
            nodes.kindOptions.find(option => option.dataset.coordinateKind === nodes.kind.value)
                ?.focus();
        } else {
            nodes.kindTrigger.focus();
        }
    }

    /** @param {string} kind @returns {void} */
    function selectCoordinateKind(kind) {
        if (!isCoordinateKind(kind)) return;
        if (busy) return;
        const coordinate = selectedCoordinate();
        if (coordinate) {
            coordinate.name = nodes.name.value;
            if (state.editorKind === "point") {
                for (const axis of ["x", "y", "z"]) {
                    coordinate[axis] = integerValue(nodes[axis].value) ?? coordinate[axis];
                }
                coordinate.radius = integerValue(nodes.radius.value);
            } else if (state.editorKind === "region") {
                coordinate.region = readRegionFields(nodes.region) || coordinate.region;
                if (nodes.regionStorageEnabled) {
                    coordinate.storageEnabled = Boolean(nodes.regionStorageEnabled.checked);
                }
                if (nodes.regionStorageMode) {
                    coordinate.storageMode = nodes.regionStorageMode.value || "NORMAL";
                }
            } else if (state.editorKind === "category-zone") {
                coordinate.overallRegion = readRegionFields(nodes.categoryOverall)
                    || coordinate.overallRegion;
                coordinate.bindings = readCategoryBindings() || coordinate.bindings;
                coordinate.categoryOptions = readCategoryOptions();
            }
        }
        dirty = false;
        state.editorKind = kind;
        syncKindMenu(kind);
        if (coordinate) {
            if (!coordinate.saved) {
                coordinate.kind = kind;
                setStatus(`已创建${kindLabel(kind)}草稿，请保存${kindLabel(kind)}。`, "success");
                renderLibrary();
            }
            populateEditor(coordinate);
        }
        setKindMenuOpen(false, true);
    }

    /** @param {Coordinate} coordinate @returns {void} */
    function populateEditor(coordinate) {
        projectionRequest = null;
        const kind = state.editorKind || coordinate.kind || "point";
        nodes.form.dataset.editorKind = kind;
        nodes.kindPicker.hidden = !state.showKindPicker;
        nodes.title.textContent = coordinate.name?.trim() || `${kindLabel(kind)}编辑`;
        if (nodes.kindBadge) {
            nodes.kindBadge.textContent = kindLabel(kind);
            nodes.kindBadge.dataset.kind = kind;
        }
        if (nodes.stageBadge && kind !== "category-zone") {
            nodes.stageBadge.hidden = true;
            nodes.stageBadge.textContent = "";
        }
        if (nodes.jumpApply && kind !== "category-zone") {
            nodes.jumpApply.hidden = true;
        }
        if (nodes.nextStep && kind !== "category-zone") {
            nodes.nextStep.hidden = true;
        }
        syncKindMenu(kind);
        nodes.subtitle.textContent = kind === coordinate.kind
            ? coordinateSummary(coordinate)
            : `正在填写新的${kindLabel(kind)}信息`;
        nodes.name.value = coordinate.name;
        nodes.pointFields.forEach(field => {
            field.hidden = kind !== "point";
            field.querySelector("input").disabled = kind !== "point";
        });
        if (kind === "category-zone") {
            writeRegionFields(nodes.categoryOverall, coordinate.overallRegion || emptyRegion());
            writeCategoryOptions(coordinate.categoryOptions || defaultCategoryOptions());
            renderCategoryBindings(coordinate.bindings || [emptyBinding()]);
        }
        setFieldGroupEnabled(nodes.pointOptions, kind === "point");
        setFieldGroupEnabled(nodes.regionFields, kind === "region");
        setFieldGroupEnabled(nodes.categoryFields, kind === "category-zone");
        if (nodes.categorySetupRow) {
            setFieldGroupEnabled(nodes.categorySetupRow, kind === "category-zone");
        }
        if (kind === "category-zone") {
            updateCategoryOptionState();
            for (const card of nodes.categoryBindings.children) {
                updateCategoryOptionState(bindingOptions.get(card), false);
            }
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
                if (regionStorageModeControl) syncCategorySelect(regionStorageModeControl);
            }
            syncRegionStorageToggle(Boolean(coordinate.storageEnabled));
        }
        nodes.form.querySelector("button[type=submit]").textContent = `保存${kindLabel(kind)}`;
        nodes.duplicate.textContent = `复制${kindLabel(kind)}`;
        nodes.remove.textContent = `删除${kindLabel(kind)}`;
        scanEditor?.load(coordinate, kind);
    }

    /** @param {Coordinate} coordinate @returns {string} */
    function coordinateSummary(coordinate) {
        const format = corner => `${corner.x}, ${corner.y}, ${corner.z}`;
        if (coordinate.kind === "region" && coordinate.region) {
            const modeLabel = !coordinate.storageEnabled
                ? ""
                : coordinate.storageMode === "BOX_MIXED"
                    ? "盒装储存 · 杂盒"
                    : coordinate.storageMode === "BOX_PURE"
                        ? "盒装储存 · 纯盒"
                        : "普通散装";
            const range = `${format(coordinate.region.first)} → ${format(coordinate.region.second)}`;
            return modeLabel ? `${modeLabel} · ${range}` : range;
        }
        if (coordinate.kind === "category-zone" && coordinate.overallRegion
                && coordinate.bindings?.length) {
            return `${coordinate.bindings.length} 组绑定 · 总选区 `
                + `${format(coordinate.overallRegion.first)} → `
                + `${format(coordinate.overallRegion.second)}`;
        }
        return `${coordinate.x ?? 0}, ${coordinate.y ?? 64}, ${coordinate.z ?? 0}`;
    }

    /** @param {string} kind @returns {Coordinate} */
    function newCoordinate(kind) {
        const coordinate = {
            id: nextId(),
            name: `新${kindLabel(kind)}`,
            kind,
            folderId: ""
        };
        if (kind === "point") {
            return {...coordinate, x: 0, y: 64, z: 0, radius: 3};
        }
        if (kind === "region") return {...coordinate, region: emptyRegion(), storageEnabled: false, storageMode: "NORMAL"};
        return {
            ...coordinate,
            setupMode: "scan",
            overallRegion: emptyRegion(),
            bindings: [emptyBinding()],
            categoryOptions: defaultCategoryOptions()
        };
    }

    /** @param {Coordinate} source @returns {Coordinate} */
    function cloneCoordinate(source) {
        return {...Model.copy(source), id: nextId(), saved: false, name: `${source.name} 副本`};
    }

    /** @param {Coordinate} coordinate @param {HTMLElement} host @returns {void} */
    function renderItem(coordinate, host) {
        const item = document.createElement("button");
        item.type = "button";
        item.className = "coordinate-item";
        item.draggable = Boolean(coordinate.saved);
        item.dataset.coordinateId = coordinate.id;
        item.setAttribute("role", "option");
        item.setAttribute("aria-selected", String(coordinate.id === state.selectedId));
        item.setAttribute("aria-current", String(coordinate.id === state.selectedId));
        const iconPath = coordinate.kind === "point"
            ? "<path d=\"M19 10c0 5-7 11-7 11S5 15 5 10a7 7 0 1 1 14 0Z\"/><circle cx=\"12\" cy=\"10\" r=\"2.3\"/>"
            : "<path d=\"m3 7 9-4 9 4-9 4-9-4Zm0 5 9 4 9-4M3 17l9 4 9-4\"/>";
        item.innerHTML = `<svg class="coordinate-item-icon" aria-hidden="true" viewBox="0 0 24 24" `
            + `fill="none" stroke="currentColor" stroke-width="1.65" stroke-linecap="round" `
            + `stroke-linejoin="round">${iconPath}</svg>`
            + `<span class="coordinate-item-copy"><strong></strong><span class="coordinate-item-meta"></span></span>`;
        item.querySelector("strong").textContent = coordinate.name;
        const meta = item.querySelector(".coordinate-item-meta");
        meta.textContent = kindLabel(coordinate.kind);
        meta.dataset.kind = coordinate.kind;
        item.addEventListener("click", () => {
            if ((coordinate.id === state.selectedId && !coordinate.summary) || !leaveEditor()) return;
            state.selectedId = coordinate.id;
            state.editorKind = coordinate.kind || "point";
            state.showKindPicker = false;
            setStatus("");
            render();
        });
        item.addEventListener("dragstart", event => {
            if (busy || !coordinate.saved) { event.preventDefault(); return; }
            closeFolderMenu(false);
            draggedId = coordinate.id;
            draggedItem = item;
            item.classList.add("dragging");
            nodes.list.classList.add("is-dragging");
            dropPlaceholder = document.createElement("div");
            dropPlaceholder.className = "coordinate-drop-placeholder";
            dropPlaceholder.textContent = "放到这里";
            item.before(dropPlaceholder);
            if (event.dataTransfer) {
                event.dataTransfer.effectAllowed = "move";
                event.dataTransfer.setData("text/plain", coordinate.id);
            }
        });
        item.addEventListener("dragend", clearDragState);
        item.addEventListener("dragover", event => {
            if (!draggedId || draggedId === coordinate.id) return;
            event.preventDefault();
            if (event.dataTransfer) event.dataTransfer.dropEffect = "move";
            clearDropTargets();
            const before = event.clientY < item.getBoundingClientRect().top
                + item.getBoundingClientRect().height / 2;
            movePlaceholder(
                host,
                before ? item : item.nextElementSibling,
                "放到这里",
                `coordinate:${coordinate.id}:${before ? "before" : "after"}`
            );
        });
        item.addEventListener("drop", event => {
            event.preventDefault();
            const sourceIndex = coordinates.findIndex(value => value.id === draggedId);
            const targetIndex = coordinates.findIndex(value => value.id === coordinate.id);
            if (sourceIndex < 0 || targetIndex < 0 || sourceIndex === targetIndex) return;
            const before = event.clientY < item.getBoundingClientRect().top
                + item.getBoundingClientRect().height / 2;
            const [moved] = coordinates.splice(sourceIndex, 1);
            let insertIndex = coordinates.findIndex(value => value.id === coordinate.id);
            if (!before) insertIndex += 1;
            moved.folderId = coordinate.folderId;
            coordinates.splice(insertIndex, 0, moved);
            clearDragState();
            void persistPlacement(moved);
        });
        host.append(item);
    }

    const folderChevronSvg = `<svg class="coordinate-folder-chevron" aria-hidden="true" width="14" height="14"
        viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.9"
        stroke-linecap="round" stroke-linejoin="round"><path d="m9 6 6 6-6 6"/></svg>`;
    const folderIconSvg = `<svg class="coordinate-folder-icon" aria-hidden="true" width="15" height="15"
        viewBox="0 0 24 24" fill="none" stroke="currentColor" stroke-width="1.8"
        stroke-linecap="round" stroke-linejoin="round">
        <path d="M4 6.5A2.5 2.5 0 0 1 6.5 4h3.6a2 2 0 0 1 1.56.75l1.08 1.35A2 2 0 0 0 14.3 6.85h3.2A2.5 2.5 0 0 1 20 9.35v8.15A2.5 2.5 0 0 1 17.5 20h-11A2.5 2.5 0 0 1 4 17.5Z"/>
    </svg>`;
    const folderMoreSvg = `<svg aria-hidden="true" width="15" height="15" viewBox="0 0 24 24"
        fill="currentColor"><circle cx="5" cy="12" r="1.75"/><circle cx="12" cy="12" r="1.75"/><circle cx="19" cy="12" r="1.75"/></svg>`;

    const folderMenu = document.createElement("div");
    folderMenu.id = "folder-context-menu";
    folderMenu.className = "coordinate-folder-menu";
    folderMenu.setAttribute("role", "menu");
    folderMenu.setAttribute("aria-label", "文件夹操作");
    folderMenu.hidden = true;
    folderMenu.innerHTML = `<button type="button" class="coordinate-folder-menu-item" role="menuitem"
            data-folder-action="rename">
            <svg aria-hidden="true" width="15" height="15" viewBox="0 0 24 24" fill="none"
                stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round">
                <path d="M12 20h9"/><path d="M16.5 3.5a2.12 2.12 0 1 1 3 3L7 19l-4 1 1-4Z"/>
            </svg>
            <span>重命名</span>
        </button>
        <div class="coordinate-folder-menu-divider" role="separator"></div>
        <button type="button" class="coordinate-folder-menu-item danger" role="menuitem"
            data-folder-action="delete">
            <svg aria-hidden="true" width="15" height="15" viewBox="0 0 24 24" fill="none"
                stroke="currentColor" stroke-width="1.8" stroke-linecap="round" stroke-linejoin="round">
                <path d="M3 6h18"/><path d="M8 6V4a1 1 0 0 1 1-1h6a1 1 0 0 1 1 1v2"/>
                <path d="M19 6v14a2 2 0 0 1-2 2H7a2 2 0 0 1-2-2V6"/>
                <path d="M10 11v6"/><path d="M14 11v6"/>
            </svg>
            <span>删除文件夹</span>
        </button>`;
    workspace.append(folderMenu);
    reveal(folderMenu, false, false, "menu");

    /** @returns {HTMLButtonElement[]} */
    function folderMenuItems() {
        return Array.from(folderMenu.querySelectorAll('[role="menuitem"]'));
    }

    /** @param {boolean} [restoreFocus] @returns {void} */
    function closeFolderMenu(restoreFocus = false) {
        if (!folderMenuState) return;
        const {row, moreButton, returnTarget} = folderMenuState;
        folderMenuState = null;
        if (row?.isConnected) delete row.dataset.menuOpen;
        if (moreButton?.isConnected) moreButton.setAttribute("aria-expanded", "false");
        reveal(folderMenu, false, true, "menu");
        if (restoreFocus && returnTarget?.isConnected) returnTarget.focus();
    }

    /** @param {object} folder @param {HTMLElement} row @param {HTMLButtonElement} moreButton
     * @param {{type: "button", element: HTMLElement} | {type: "cursor", x: number, y: number}} anchor
     * @param {boolean} [focusFirst] @returns {void} */
    function openFolderMenu(folder, row, moreButton, anchor, focusFirst = false) {
        if (busy) return;
        if (kindMenuOpen) setKindMenuOpen(false);
        if (categoryMenuOpen) setCategoryMenuOpen(categoryMenuOpen, false);
        if (folderMenuState) {
            const sameButton = anchor.type === "button"
                && folderMenuState.folderId === folder.id
                && folderMenuState.origin === "button";
            closeFolderMenu(false);
            if (sameButton) {
                if (focusFirst && moreButton.isConnected) moreButton.focus();
                return;
            }
        }
        row.dataset.menuOpen = "true";
        moreButton.setAttribute("aria-expanded", "true");
        folderMenu.dataset.origin = anchor.type;
        folderMenu.hidden = false;
        const menuWidth = folderMenu.offsetWidth || 156;
        const menuHeight = folderMenu.offsetHeight || 92;
        const margin = 12;
        let left = margin;
        let top = margin;
        let placement = "below";
        if (anchor.type === "button") {
            const rect = anchor.element.getBoundingClientRect();
            const spaceBelow = window.innerHeight - rect.bottom - margin;
            const spaceAbove = rect.top - margin;
            const upwards = spaceBelow < menuHeight + 6 && spaceAbove > spaceBelow;
            placement = upwards ? "above" : "below";
            top = upwards ? rect.top - menuHeight - 6 : rect.bottom + 6;
            left = rect.right - menuWidth;
        } else {
            const spaceBelow = window.innerHeight - anchor.y - margin;
            const spaceAbove = anchor.y - margin;
            const upwards = spaceBelow < menuHeight + 4 && spaceAbove > spaceBelow;
            placement = upwards ? "above" : "below";
            top = upwards ? anchor.y - menuHeight - 4 : anchor.y + 4;
            left = anchor.x;
        }
        left = Math.max(margin, Math.min(left, window.innerWidth - menuWidth - margin));
        top = Math.max(margin, Math.min(top, window.innerHeight - menuHeight - margin));
        const hostRect = workspace.getBoundingClientRect();
        folderMenu.dataset.placement = placement;
        folderMenu.style.left = `${Math.round(left - hostRect.left)}px`;
        folderMenu.style.top = `${Math.round(top - hostRect.top)}px`;
        folderMenuState = {
            folderId: folder.id,
            row,
            moreButton,
            origin: anchor.type,
            returnTarget: anchor.type === "button"
                ? moreButton : row.querySelector(".coordinate-folder-header") || moreButton
        };
        reveal(folderMenu, true, true, "menu");
        if (focusFirst) folderMenuItems()[0]?.focus();
    }

    /** @param {string} folderId @returns {void} */
    function startRenameFolder(folderId) {
        if (busy) return;
        closeFolderMenu(false);
        renamingFolderId = folderId;
        renderLibrary();
        const input = nodes.list.querySelector(
            `.coordinate-folder[data-folder-id="${CSS.escape(folderId)}"] .coordinate-folder-rename-input`
        );
        if (!input) return;
        input.focus();
        input.select();
    }

    /** @param {object} folder @param {string} rawName @param {boolean} explicit
     * @param {boolean} [restoreFocus] @returns {Promise<void>} */
    async function finishRenameFolder(folder, rawName, explicit, restoreFocus = false) {
        const nextName = rawName.trim();
        renamingFolderId = "";
        if (!nextName) {
            if (explicit) setStatus("文件夹名称不能为空。", "error");
            renderLibrary();
        } else if (nextName === folder.name) {
            renderLibrary();
        } else {
            const saved = await writeAction(async () => {
                await send(`/v1/coordinate-folders/${encodeURIComponent(folder.id)}`, "PUT",
                    {name: nextName}, true);
                await loadDirectory(false);
            }, `已将文件夹重命名为“${nextName}”。`);
            if (!saved) renderLibrary();
        }
        if (restoreFocus) {
            nodes.list.querySelector(
                `.coordinate-folder[data-folder-id="${CSS.escape(folder.id)}"] .coordinate-folder-header`
            )?.focus();
        }
    }

    /** @param {object} folder @param {boolean} [restoreFocus] @returns {Promise<void>} */
    async function deleteFolder(folder, restoreFocus = false) {
        if (busy) return;
        closeFolderMenu(false);
        const index = folders.findIndex(value => value.id === folder.id);
        if (index < 0) return;
        const movedCount = coordinates.filter(value => value.folderId === folder.id).length;
        const removed = await writeAction(async () => {
            await send(`/v1/coordinate-folders/${encodeURIComponent(folder.id)}`, "DELETE", {}, true);
            for (const coordinate of coordinates) {
                if (!coordinate.saved && coordinate.folderId === folder.id) coordinate.folderId = "";
            }
            if (renamingFolderId === folder.id) renamingFolderId = "";
            await loadDirectory(false);
        }, movedCount > 0
            ? `已删除文件夹“${folder.name}”，其中 ${movedCount} 个位置已移回根目录。`
            : `已删除文件夹“${folder.name}”。`);
        if (removed && restoreFocus) {
            const nextFolder = folders[index] || folders[index - 1];
            const nextHeader = nextFolder
                ? nodes.list.querySelector(
                    `.coordinate-folder[data-folder-id="${CSS.escape(nextFolder.id)}"] .coordinate-folder-header`
                )
                : null;
            (nextHeader || nodes.addFolder).focus();
        }
    }

    folderMenu.addEventListener("click", event => {
        const button = event.target.closest("[data-folder-action]");
        if (!button || !folderMenuState) return;
        const folder = folders.find(value => value.id === folderMenuState.folderId);
        if (!folder) {
            closeFolderMenu(false);
            return;
        }
        if (button.dataset.folderAction === "rename") {
            startRenameFolder(folder.id);
        } else if (button.dataset.folderAction === "delete") {
            void deleteFolder(folder, event.detail === 0);
        }
    });

    folderMenu.addEventListener("keydown", event => {
        if (!folderMenuState) return;
        if (event.key === "Escape" || event.key === "Tab") {
            if (event.key === "Escape") event.preventDefault();
            closeFolderMenu(event.key === "Escape");
            return;
        }
        const items = folderMenuItems();
        if (!items.length) return;
        if (event.key === "Enter" || event.key === " ") {
            const active = items.find(item => item === document.activeElement);
            if (active) {
                event.preventDefault();
                active.click();
            }
            return;
        }
        if (!["ArrowDown", "ArrowUp", "Home", "End"].includes(event.key)) return;
        event.preventDefault();
        let index = items.indexOf(document.activeElement);
        if (event.key === "Home") index = 0;
        else if (event.key === "End") index = items.length - 1;
        else if (event.key === "ArrowDown") index = (index + 1) % items.length;
        else if (event.key === "ArrowUp") index = (index - 1 + items.length) % items.length;
        items[index]?.focus();
    });

    /** @param {Coordinate} coordinate @returns {boolean} */
    function matchesLibraryFilter(coordinate) {
        if (libraryKindFilter !== "all" && coordinate.kind !== libraryKindFilter) return false;
        if (!libraryQuery) return true;
        return String(coordinate.name || "").toLowerCase().includes(libraryQuery);
    }

    /** @returns {boolean} */
    function isLibraryFiltered() {
        return Boolean(libraryQuery) || libraryKindFilter !== "all";
    }

    /** @param {object} folder @returns {void} */
    function renderFolder(folder) {
        const filtered = isLibraryFiltered();
        const allItems = coordinates.filter(value => value.folderId === folder.id);
        const items = filtered ? allItems.filter(matchesLibraryFilter) : allItems;
        if (filtered && !items.length) return;
        const isRenaming = renamingFolderId === folder.id;
        const collapsed = filtered ? false : Boolean(folder.collapsed);
        const section = document.createElement("section");
        section.className = "coordinate-folder";
        section.dataset.folderId = folder.id;
        section.dataset.collapsed = String(collapsed);
        section.dataset.hasActive = String(items.some(value => value.id === state.selectedId));

        const row = document.createElement("div");
        row.className = "coordinate-folder-row";
        if (isRenaming) row.dataset.renaming = "true";

        const trailing = document.createElement("div");
        trailing.className = "coordinate-folder-trailing";
        const count = document.createElement("span");
        count.className = "coordinate-folder-count";
        count.textContent = `${items.length}`;
        const more = document.createElement("button");
        more.type = "button";
        more.className = "coordinate-folder-more";
        more.setAttribute("aria-label", `文件夹“${folder.name}”更多操作`);
        more.setAttribute("aria-haspopup", "menu");
        more.setAttribute("aria-expanded", "false");
        more.title = "更多操作";
        more.innerHTML = folderMoreSvg;
        more.addEventListener("click", event => {
            event.stopPropagation();
            openFolderMenu(folder, row, more, {type: "button", element: more}, event.detail === 0);
        });
        more.addEventListener("keydown", event => {
            if (!["ArrowDown", "ArrowUp"].includes(event.key)) return;
            event.preventDefault();
            openFolderMenu(folder, row, more, {type: "button", element: more}, true);
        });
        trailing.append(count, more);

        if (isRenaming) {
            const renameWrap = document.createElement("div");
            renameWrap.className = "coordinate-folder-rename";
            renameWrap.innerHTML = `${folderChevronSvg}${folderIconSvg}`;
            const input = document.createElement("input");
            input.type = "text";
            input.className = "coordinate-folder-rename-input";
            input.maxLength = 40;
            input.value = folder.name;
            input.setAttribute("aria-label", "重命名文件夹");
            let settled = false;
            input.addEventListener("keydown", event => {
                if (event.key === "Enter") {
                    event.preventDefault();
                    settled = true;
                    void finishRenameFolder(folder, input.value, true, true);
                } else if (event.key === "Escape") {
                    event.preventDefault();
                    settled = true;
                    renamingFolderId = "";
                    renderLibrary();
                    nodes.list.querySelector(
                        `.coordinate-folder[data-folder-id="${CSS.escape(folder.id)}"] .coordinate-folder-header`
                    )?.focus();
                }
            });
            input.addEventListener("blur", () => {
                if (settled) return;
                settled = true;
                void finishRenameFolder(folder, input.value, false, false);
            });
            renameWrap.append(input);
            row.append(renameWrap, trailing);
        } else {
            const header = document.createElement("button");
            header.type = "button";
            header.className = "coordinate-folder-header";
            header.setAttribute("aria-expanded", String(!folder.collapsed));
            header.innerHTML = `${folderChevronSvg}${folderIconSvg}`;
            const title = document.createElement("strong");
            title.textContent = folder.name;
            header.append(title);
            header.addEventListener("click", () => {
                closeFolderMenu(false);
                folder.collapsed = !folder.collapsed;
                section.dataset.collapsed = String(folder.collapsed);
                header.setAttribute("aria-expanded", String(!folder.collapsed));
                children.dataset.collapsed = String(folder.collapsed);
                body.inert = folder.collapsed;
            });
            row.append(header, trailing);
        }

        row.addEventListener("contextmenu", event => {
            if (event.target.closest(".coordinate-folder-rename-input")) return;
            event.preventDefault();
            openFolderMenu(
                folder,
                row,
                more,
                {type: "cursor", x: event.clientX, y: event.clientY},
                false
            );
        });
        row.addEventListener("dragover", event => {
            if (!draggedId) return;
            event.preventDefault();
            if (event.dataTransfer) event.dataTransfer.dropEffect = "move";
            clearDropTargets();
            row.classList.add("folder-drop-target");
            if (!folder.collapsed) {
                movePlaceholder(children, null, "放到这里", `folder:${folder.id}`);
            } else {
                dropPlaceholder?.remove();
                placeholderLocation = "";
            }
        });
        row.addEventListener("drop", event => {
            if (!draggedId) return;
            event.preventDefault();
            const index = coordinates.findIndex(value => value.id === draggedId);
            if (index < 0) return;
            const [moved] = coordinates.splice(index, 1);
            moved.folderId = folder.id;
            coordinates.push(moved);
            folder.collapsed = false;
            clearDragState();
            void persistPlacement(moved);
        });

        const body = document.createElement("div");
        body.className = "coordinate-folder-body";
        body.inert = folder.collapsed;
        const clip = document.createElement("div");
        clip.className = "coordinate-folder-body-clip";
        const children = document.createElement("div");
        children.className = "coordinate-folder-children";
        children.dataset.collapsed = String(folder.collapsed);
        section.addEventListener("dragover", event => {
            if (!draggedId || event.target.closest(".coordinate-folder-row")
                    || event.target.closest(".coordinate-item")) return;
            event.preventDefault();
            if (event.dataTransfer) event.dataTransfer.dropEffect = "move";
            clearDropTargets();
            row.classList.add("folder-drop-target");
            const target = coordinateDropTarget(children, event.clientY);
            const location = target
                ? `folder:${folder.id}:before:${target.dataset.coordinateId}`
                : `folder:${folder.id}:end`;
            movePlaceholder(children, target, "放到这里", location);
        });
        section.addEventListener("drop", event => {
            if (!draggedId || event.target.closest(".coordinate-folder-row")
                    || event.target.closest(".coordinate-item")) return;
            event.preventDefault();
            const target = coordinateDropTarget(children, event.clientY);
            const beforeId = target?.dataset.coordinateId || "";
            const moved = coordinates.find(value => value.id === draggedId);
            if (!placeDraggedCoordinate(folder.id, beforeId)) return;
            folder.collapsed = false;
            clearDragState();
            void persistPlacement(moved);
        });
        items.forEach(coordinate => renderItem(coordinate, children));
        if (!items.length) {
            const empty = document.createElement("div");
            empty.className = "coordinate-folder-empty";
            empty.textContent = "空文件夹，可拖入位置";
            children.append(empty);
        }
        clip.append(children);
        body.append(clip);
        section.append(row, body);
        nodes.list.append(section);
    }

    /** @returns {Coordinate | undefined} */
    function selectedCoordinate() {
        return coordinates.find(coordinate => coordinate.id === state.selectedId);
    }

    /** @param {HTMLElement} root @returns {void} */
    function moveCoordinateToRoot(root) {
        const index = coordinates.findIndex(value => value.id === draggedId);
        if (index < 0) return;
        const [moved] = coordinates.splice(index, 1);
        moved.folderId = "";
        let beforeId = "";
        let next = dropPlaceholder?.nextElementSibling;
        while (next) {
            if (next.classList.contains("coordinate-item")
                    && next.dataset.coordinateId !== moved.id) {
                beforeId = next.dataset.coordinateId;
                break;
            }
            next = next.nextElementSibling;
        }
        const insertIndex = beforeId
            ? coordinates.findIndex(value => value.id === beforeId)
            : coordinates.length;
        coordinates.splice(insertIndex < 0 ? coordinates.length : insertIndex, 0, moved);
        clearDragState();
        void persistPlacement(moved);
    }

    /** @param {string} message @param {string} [tone] @param {boolean} [scanBlocked]
     * @returns {void} */
    function setStatus(message, tone = "", scanBlocked = false) {
        nodes.status.textContent = message;
        if (tone) nodes.status.dataset.tone = tone;
        else delete nodes.status.dataset.tone;
        if (scanBlocked) nodes.status.dataset.scanBlocked = "true";
        else delete nodes.status.dataset.scanBlocked;
    }

    /** @returns {void} */
    function clearDragState() {
        draggedItem?.classList.remove("dragging");
        dropPlaceholder?.remove();
        draggedItem = null;
        dropPlaceholder = null;
        draggedId = "";
        placeholderLocation = "";
        nodes.list.classList.remove("is-dragging");
        clearDropTargets();
    }

    /** @param {HTMLElement} root @returns {void} */
    function bindRootDrop(root) {
        root.addEventListener("dragover", event => {
            if (!draggedId || event.target.closest(".coordinate-item")
                    || event.target.closest(".coordinate-folder")) return;
            event.preventDefault();
            if (event.dataTransfer) event.dataTransfer.dropEffect = "move";
            clearDropTargets();
            root.classList.add("root-drop-target");
            const target = Array.from(root.querySelectorAll(":scope > .coordinate-item"))
                .find(item => event.clientY < item.getBoundingClientRect().top
                    + item.getBoundingClientRect().height / 2);
            const location = target
                ? `root-before:${target.dataset.coordinateId}` : "root-end";
            movePlaceholder(root, target, "放到这里", location);
        });
        root.addEventListener("drop", event => {
            if (!draggedId || event.target.closest(".coordinate-item")
                    || event.target.closest(".coordinate-folder")) return;
            event.preventDefault();
            moveCoordinateToRoot(root);
        });
    }

    /** @returns {void} */
    function renderLibrary() {
        closeFolderMenu(false);
        nodes.list.replaceChildren();
        if (!directory && !coordinates.length && !folders.length) {
            nodes.footer.textContent = "";
            return;
        }
        const filtered = isLibraryFiltered();
        folders.forEach(renderFolder);
        const root = document.createElement("div");
        root.className = "coordinate-root-list";
        bindRootDrop(root);
        const rootItems = coordinates.filter(coordinate => !coordinate.folderId
            && (!filtered || matchesLibraryFilter(coordinate)));
        rootItems.forEach(coordinate => renderItem(coordinate, root));
        if (!filtered && !root.children.length) {
            const empty = document.createElement("div");
            empty.className = "coordinate-root-empty";
            empty.textContent = "根目录暂无坐标";
            root.append(empty);
        }
        if (root.children.length || !filtered) nodes.list.append(root);
        const matched = filtered ? coordinates.filter(matchesLibraryFilter).length : coordinates.length;
        if (filtered && matched === 0) {
            const empty = document.createElement("div");
            empty.className = "coordinate-filter-empty";
            const copy = document.createElement("p");
            copy.textContent = "没有符合筛选条件的位置";
            const reset = document.createElement("button");
            reset.type = "button";
            reset.className = "ghost";
            reset.textContent = "清除筛选";
            reset.addEventListener("click", () => {
                libraryQuery = "";
                libraryKindFilter = "all";
                if (nodes.search) nodes.search.value = "";
                nodes.kindFilterButtons.forEach(btn => {
                    btn.setAttribute("aria-pressed", String(btn.dataset.filterKind === "all"));
                });
                renderLibrary();
            });
            empty.append(copy, reset);
            nodes.list.append(empty);
        }
        nodes.footer.textContent = filtered
            ? `显示 ${matched} / ${coordinates.length} 个资源 · ${folders.length} 个文件夹`
            : `${coordinates.length} 个资源 · ${folders.length} 个文件夹`;
    }

    let libraryAutoCollapsed = false;

    /** @param {boolean} collapsed @param {{auto?: boolean}} [options] @returns {void} */
    function setLibraryCollapsed(collapsed, {auto = false} = {}) {
        if (!shell) return;
        shell.dataset.libraryCollapsed = String(Boolean(collapsed));
        if (nodes.wideToggle) {
            nodes.wideToggle.setAttribute("aria-pressed", String(Boolean(collapsed)));
            const label = nodes.wideToggle.querySelector("span");
            if (label) label.textContent = collapsed ? "展开位置库" : "宽屏编辑";
            else nodes.wideToggle.textContent = collapsed ? "展开位置库" : "宽屏编辑";
        }
        if (!auto) {
            libraryAutoCollapsed = false;
            try {
                window.sessionStorage?.setItem("stowling:coordinates-library-collapsed", collapsed ? "1" : "0");
            } catch (_) {}
        }
    }

    try {
        if (window.sessionStorage?.getItem("stowling:coordinates-library-collapsed") === "1") {
            setLibraryCollapsed(true);
        }
    } catch (_) {}
    nodes.collapseLibrary?.addEventListener("click", () => setLibraryCollapsed(true));
    nodes.wideToggle?.addEventListener("click", () => {
        setLibraryCollapsed(shell?.dataset.libraryCollapsed !== "true");
    });
    nodes.search?.addEventListener("input", () => {
        libraryQuery = nodes.search.value.trim().toLowerCase();
        renderLibrary();
    });
    nodes.kindFilterButtons.forEach(btn => {
        btn.addEventListener("click", () => {
            libraryKindFilter = btn.dataset.filterKind || "all";
            nodes.kindFilterButtons.forEach(other => {
                other.setAttribute("aria-pressed", String(other === btn));
            });
            renderLibrary();
        });
    });
    nodes.name.addEventListener("input", () => {
        if (nodes.title) {
            const kind = state.editorKind || selectedCoordinate()?.kind || "point";
            nodes.title.textContent = nodes.name.value.trim() || `${kindLabel(kind)}编辑`;
        }
        scanEditor?.syncTitle?.();
    });

    /** @returns {void} */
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
            if (!busy) void writeAction(() => loadSelectedZone(coordinate), "分类区已读取。");
            return;
        }
        if (!dirty) populateEditor(coordinate);
    }

    /** @returns {string} */
    function nextId() {
        return `coordinate-${Date.now()}-${Math.random().toString(16).slice(2)}`;
    }

    /** @returns {void} */
    function addCoordinate() {
        if (!leaveEditor()) return;
        const kind = nodes.kind.value;
        state.editorKind = kind;
        state.showKindPicker = true;
        const coordinate = newCoordinate(kind);
        dirty = false;
        coordinates.unshift(coordinate);
        state.selectedId = coordinate.id;
        setStatus(`已创建${kindLabel(coordinate.kind)}草稿，请保存${kindLabel(coordinate.kind)}。`,
            "success");
        render();
        nodes.name.focus();
        nodes.name.select();
    }

    /** @returns {void} */
    function showFolderForm() {
        if (busy) return;
        nodes.folderForm.hidden = false;
        nodes.folderName.value = "";
        nodes.folderName.focus();
    }

    /** @returns {void} */
    function hideFolderForm() {
        nodes.folderForm.hidden = true;
        nodes.folderName.value = "";
    }

    /** @returns {Promise<void>} */
    async function createFolder() {
        const name = nodes.folderName.value.trim();
        if (!name) return;
        await writeAction(async () => {
            await send("/v1/coordinate-folders", "POST", {name}, true);
            await loadDirectory(false);
            hideFolderForm();
        }, "文件夹已保存。");
    }

    /** @param {string} value @returns {number | null} */
    function integerValue(value) {
        if (!String(value).trim()) return null;
        const parsed = Number(value);
        return Number.isInteger(parsed) && parsed >= -2147483648 && parsed <= 2147483647
            ? parsed : null;
    }

    /** @returns {Promise<void>} */
    async function saveCoordinate() {
        const source = selectedCoordinate();
        if (!source || busy) return;
        const coordinate = {...source, name: nodes.name.value.trim()};
        coordinate.kind = state.editorKind || source.kind;
        if (coordinate.kind === "point") {
            const values = [nodes.x.value, nodes.y.value, nodes.z.value].map(integerValue);
            if (values.some(value => value === null)) {
                setStatus("请填写有效的整数坐标。", "error");
                return;
            }
            [coordinate.x, coordinate.y, coordinate.z] = values;
            coordinate.radius = nodes.radius.value.trim() ? integerValue(nodes.radius.value) : null;
            if (coordinate.radius !== null && (coordinate.radius < 0 || coordinate.radius > 128)) {
                setStatus("半径必须在 0 到 128 之间。", "error");
                return;
            }
        } else if (coordinate.kind === "region") {
            coordinate.region = readRegionFields(nodes.region);
            if (!coordinate.region) return;
            coordinate.storageEnabled = Boolean(nodes.regionStorageEnabled?.checked);
            coordinate.storageMode = nodes.regionStorageMode?.value || "NORMAL";
        } else {
            if (scanEditor && !scanEditor.canSave()) {
                setStatus("请先确认当前总选区的母版并应用核对结果。", "error");
                return;
            }
            const contexts = [globalCategoryContext, ...Array.from(
                nodes.categoryBindings.children, card => bindingOptions.get(card)
            )];
            if (!contexts.every(validateCategoryOptions)) return;
            if (standingEditor && !standingEditor.valid()) {
                setStatus("请为每个站位选择有效的识别区与储存区。", "error");
                return;
            }
            coordinate.overallRegion = readRegionFields(nodes.categoryOverall);
            coordinate.bindings = readCategoryBindings();
            coordinate.categoryOptions = readCategoryOptions();
            if (!coordinate.overallRegion || !coordinate.bindings) {
                setStatus("请填写总选区、识别区和储存区的整数坐标。", "error");
                return;
            }
            try { Object.assign(coordinate, scanEditor.snapshot()); }
            catch (error) { setStatus(error.message, "error"); return; }
            const realSupportAssignments = supportController?.getSaveAssignments?.();
            if (Array.isArray(realSupportAssignments)) {
                coordinate.supportBlockAssignments = realSupportAssignments;
            }
        }
        await writeAction(async () => {
            const body = Model.payload(coordinate);
            const previous = new Set(coordinates.filter(item => item.saved).map(item => item.id));
            const path = Model.route(coordinate) + (source.saved ? "/" + source.id : "");
            const response = await send(path, source.saved ? "PUT" : "POST", body,
                Boolean(source.saved));
            const collection = coordinate.kind === "point" ? response.coordinates
                : coordinate.kind === "region" ? response.regions
                    : response.categoryZones;
            const id = source.saved ? source.id : collection.find(item => !previous.has(item.id))?.id;
            if (!id) throw new Error("资源已保存，请重新读取目录。");
            state.selectedId = id;
            state.showKindPicker = false;
            dirty = false;
            coordinates.splice(coordinates.indexOf(source), 1);
            if (!source.saved && source.folderId) {
                await send("/v1/coordinate-resources", "PUT", {
                    resourceRef: Model.ref({...coordinate, id}), folderId: source.folderId,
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
        }, `${kindLabel(coordinate.kind)}已保存。`);
    }

    /** @returns {void} */
    function duplicateCoordinate() {
        if (!leaveEditor()) return;
        const source = selectedCoordinate();
        if (!source) return;
        if (source.summary) {
            setStatus("请重新选择分类区，读取详情后再复制。", "error");
            return;
        }
        const copy = cloneCoordinate(source);
        if (source.kind === "category-zone" && state.editorKind === "category-zone") {
            try {
                const snapshot = scanEditor.snapshot();
                delete snapshot.reverifyScanOnSave;
                if (source.scan || snapshot.setupMode === "scan") {
                    Object.assign(copy, snapshot, {bindings: readCategoryBindings(),
                        categoryOptions: readCategoryOptions(),
                        overallRegion: readRegionFields(nodes.categoryOverall),
                        name: `${nodes.name.value.trim() || source.name} 副本`});
                    const currentAssignments = supportController?.getSaveAssignments?.();
                    if (Array.isArray(currentAssignments)) {
                        copy.supportBlockAssignments = Model.copy(currentAssignments);
                    }
                }
            } catch (error) { setStatus(error.message, "error"); return; }
        }
        dirty = false;
        coordinates.splice(coordinates.indexOf(source) + 1, 0, copy);
        state.selectedId = copy.id;
        state.editorKind = copy.kind;
        state.showKindPicker = false;
        setStatus(`已复制${kindLabel(copy.kind)}，请按需修改后保存。`, "success");
        render();
        nodes.name.focus();
        nodes.name.select();
    }

    /** @returns {Promise<void>} */
    async function deleteCoordinate() {
        const coordinate = selectedCoordinate();
        if (!coordinate || busy || !window.confirm(`删除“${coordinate.name}”？`)) return;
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
        }, `${kindLabel(coordinate.kind)}已删除。`);
    }

    /** @returns {boolean} */
    function leaveEditor() {
        if (busy) return false;
        const draft = selectedCoordinate();
        if ((dirty || draft && !draft.saved)
                && !window.confirm("当前有未保存的修改，放弃修改并继续？")) return false;
        projectionRequest = null;
        dirty = false;
        supportController?.invalidateQueries?.();
        return true;
    }

    /** @param {CategoryOptionsContext} context @returns {void} */
    function populateCacheOptions(context) {
        const control = context.selects.find(item => item.key === "noCacheLocation");
        const current = control.menu.querySelector(".category-select-option").cloneNode(true);
        const defaultOpt = new Option("当前存储位置", "inside-box");
        defaultOpt.dataset.cleanLabel = "当前存储位置";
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

    /** @param {CategoryOptionsContext} context @param {string} saved @returns {void} */
    function populateUnstackableOverflow(context, saved) {
        const control = context.selects.find(item => item.key === "unstackableOverflowRef");
        const empty = control.menu.firstElementChild.cloneNode(true);
        const defaultOpt = new Option("不设置", "");
        defaultOpt.dataset.cleanLabel = "不设置";
        control.select.replaceChildren(defaultOpt);
        control.menu.replaceChildren(empty);
        const resources = coordinates.filter(item => item.saved
            && ["point", "region"].includes(item.kind));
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

    /** @param {boolean} [refreshEditor] @returns {Promise<void>} */
    async function loadDirectory(refreshEditor = true) {
        const response = await S.request("/v1/coordinate-resources", {view: "library"});
        nodes.form.querySelectorAll(".projection-actions").forEach(row => {
            row.hidden = !response.litematicaInstalled;
        });
        // A folder edit changes placement, not the zone currently open in the form.
        if (!refreshEditor && selectedCoordinate()?.kind === "category-zone") {
            if (response.revision !== directory.revision) {
                throw new Error("坐标已经变化，请刷新后再编辑。");
            }
            const zone = directory.categoryZones.find(item => item.id === state.selectedId);
            const index = response.categoryZones.findIndex(item => item.id === state.selectedId);
            if (zone && !zone.summary && index >= 0) response.categoryZones[index] = zone;
        }
        const drafts = coordinates.filter(item => !item.saved);
        const collapsed = new Map(folders.map(folder => [folder.id, folder.collapsed]));
        directory = response;
        const order = response.catalog.order || [];
        const folderValues = response.catalog.folders.map(folder => ({...folder,
            collapsed: collapsed.get(folder.id) || false}));
        const rank = folder => {
            const index = order.indexOf("folder:" + folder.id);
            return index < 0 ? order.length : index;
        };
        folderValues.sort((left, right) => rank(left) - rank(right));
        folders.splice(0, folders.length, ...folderValues);
        coordinates.splice(0, coordinates.length, ...drafts, ...Model.resources(response));
        if (!selectedCoordinate()) {
            const kind = {"#coordinate-points": "point", "#regions": "region",
                "#category-zones": "category-zone"}[
                    window.location.hash];
            const selected = coordinates.find(item => item.kind === kind) || coordinates[0];
            state.selectedId = selected?.id || "";
            state.editorKind = selected?.kind || kind || "point";
            syncKindMenu(state.editorKind);
        }
        if (refreshEditor && selectedCoordinate()?.summary) await loadSelectedZone(selectedCoordinate());
        else if (refreshEditor) render();
        else renderLibrary();
    }

    /** @param {string} path @param {string} method @param {object} body
     * @param {boolean} [revision] @returns {Promise<object>} */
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

    /** @param {() => Promise<void>} action @param {string} message
     * @returns {Promise<boolean>} */
    async function writeAction(action, message) {
        if (busy || !S.isConnected()) return false;
        closeFolderMenu(false);
        busy = true;
        nodes.form.inert = true;
        nodes.list.inert = true;
        nodes.kindPicker.inert = true;
        nodes.folderForm.inert = true;
        nodes.add.disabled = nodes.addFolder.disabled = true;
        document.querySelector(".coordinate-editor").setAttribute("aria-busy", "true");
        setStatus("正在同步…");
        try {
            await action();
            setStatus(message, "success");
            nodes.footer.textContent = `${coordinates.length} 个资源 · ${folders.length} 个文件夹`;
            return true;
        } catch (error) {
            const message = error.code === "revision_conflict"
                ? "配置已被外部修改，当前草稿已保留。请刷新页面后再编辑保存。"
                : error.message || "操作失败，请重试。";
            setStatus(message, "error");
            nodes.footer.textContent = message;
            S.handleError(error, "坐标资源操作失败");
            return false;
        } finally {
            busy = false;
            nodes.form.inert = nodes.list.inert = nodes.folderForm.inert = false;
            nodes.kindPicker.inert = false;
            nodes.add.disabled = nodes.addFolder.disabled = false;
            document.querySelector(".coordinate-editor").setAttribute("aria-busy", "false");
            applyCoordinatePermissions();
        }
    }

    function applyCoordinatePermissions() {
        const readOnly = typeof S.authEnabled === "function" && S.authEnabled()
            && typeof S.canEditPage === "function" && !S.canEditPage("coordinates");
        const existingBanner = document.querySelector("#coordinate-readonly-banner");
        if (!readOnly) {
            existingBanner?.remove();
            return;
        }
        if (!existingBanner) {
            const shell = document.querySelector(".coordinate-shell");
            if (shell) {
                const banner = S.element(
                    "p",
                    "auth-readonly-banner",
                    "当前账号仅有坐标查看权限，不可新增、修改、删除或发起扫描。"
                );
                banner.id = "coordinate-readonly-banner";
                shell.before(banner);
            }
        }
        nodes.add.hidden = true;
        nodes.addFolder.hidden = true;
        nodes.add.disabled = true;
        nodes.addFolder.disabled = true;
        nodes.kindPicker.inert = true;
        nodes.folderForm.inert = true;
        nodes.form.inert = true;
    }

    /** @param {Coordinate} moved @returns {Promise<void>} */
    async function persistPlacement(moved) {
        const siblings = coordinates.filter(item => item.saved && item.folderId === moved.folderId);
        const next = siblings[siblings.indexOf(moved) + 1];
        const success = await writeAction(async () => {
            await send("/v1/coordinate-resources", "PUT", {
                resourceRef: Model.ref(moved), folderId: moved.folderId || null,
                beforeRef: next ? Model.ref(next) : null
            }, true);
            await loadDirectory(false);
        }, "坐标目录已保存。");
        if (!success) {
            const drafts = coordinates.filter(item => !item.saved);
            coordinates.splice(0, coordinates.length, ...drafts, ...Model.resources(directory));
            renderLibrary();
        }
    }

    nodes.form.addEventListener("input", event => {
        if (event.target?.closest?.("[data-preview-isolated='true'], [data-support-ui-only='true']")) return;
        if (projectionRequest) {
            projectionRequest = null;
            setStatus("已保留手动输入的内容。");
        }
        dirty = true;
    });
    nodes.form.addEventListener("change", event => {
        if (event.target?.closest?.("[data-preview-isolated='true'], [data-support-ui-only='true']")) return;
        dirty = true;
    });
    S.guard?.(() => !busy && !dirty && !coordinates.some(item => !item.saved));
    window.addEventListener("beforeunload", event => {
        if (!dirty && !coordinates.some(item => !item.saved)) return;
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
        syncKindMenu(kind);
        render();
    }, window.Stowling?.pageEvents);

    nodes.kindTrigger.addEventListener("click", () => setKindMenuOpen(!kindMenuOpen));
    nodes.kindTrigger.addEventListener("keydown", event => {
        if (!["ArrowDown", "ArrowUp", "Enter", " "].includes(event.key)) return;
        event.preventDefault();
        setKindMenuOpen(true, true);
    });
    for (const option of nodes.kindOptions) {
        option.addEventListener("click", () => selectCoordinateKind(option.dataset.coordinateKind));
    }
    nodes.kindMenu.addEventListener("keydown", event => {
        if (event.key === "Escape") {
            event.preventDefault();
            setKindMenuOpen(false, true);
            return;
        }
        if (event.key === "Tab") {
            setKindMenuOpen(false);
            return;
        }
        if (!["ArrowDown", "ArrowUp", "Home", "End"].includes(event.key)) return;
        event.preventDefault();
        let index = nodes.kindOptions.indexOf(document.activeElement);
        if (event.key === "Home") index = 0;
        if (event.key === "End") index = nodes.kindOptions.length - 1;
        if (event.key === "ArrowDown") index = (index + 1) % nodes.kindOptions.length;
        if (event.key === "ArrowUp") {
            index = (index - 1 + nodes.kindOptions.length) % nodes.kindOptions.length;
        }
        nodes.kindOptions[index].focus();
    });
    /** @param {CategorySelect} control @param {() => void} onChange @returns {void} */
    function bindCategorySelect(control, onChange) {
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
                selectCategoryOption(control, option.dataset.categoryValue);
                return;
            }
            if (!["ArrowDown", "ArrowUp", "Home", "End"].includes(event.key)) return;
            event.preventDefault();
            let index = control.options.indexOf(document.activeElement);
            if (event.key === "Home") index = 0;
            if (event.key === "End") index = control.options.length - 1;
            if (event.key === "ArrowDown") index = (index + 1) % control.options.length;
            if (event.key === "ArrowUp") {
                index = (index - 1 + control.options.length) % control.options.length;
            }
            control.options[index]?.focus();
        });
        control.select.addEventListener("change", () => {
            syncCategorySelect(control);
            onChange();
        });
    }

    /** @param {CategoryOptionsContext} context @returns {void} */
    function showArrangement(fields) {
        const order = fields["arrangement"].value;
        const byPercent = fields["quota-unit"].value === "percent";
        const amount = fields[byPercent ? "bulk-percent" : "bulk-stacks"].valueAsNumber;
        const reserve = Math.min(54, Math.max(0, Math.floor(byPercent ? (amount || 0) * 54 / 100 : (amount || 0))));
        const preview = fields["chest-preview"];
        preview.hidden = order === "none";
        fields["quota-summary"].textContent = `双箱 · 散货 ${reserve} 格 / 盒子 ${54 - reserve} 格`
            + (preview.hidden ? "" : " · 绿为散货，紫为盒子");
        preview.replaceChildren();
        if (preview.hidden) return;
        const boxesFirst = order.endsWith("-box");
        const first = boxesFirst ? 54 - reserve : reserve;
        const count = Math.ceil(first * 0.6);
        const start = order.startsWith("fixed") ? first : count;
        const end = start + Math.ceil((54 - first) * 0.6);
        for (let i = 0; i < 54; i++) {
            const cell = document.createElement("i");
            if (i < count || (i >= start && i < end)) {
                cell.className = (i < count) === boxesFirst ? "box" : "loose";
            }
            preview.append(cell);
        }
    }

    function bindCategoryOptions(context) {
        context.fields["quota-unit"].addEventListener("change", () => updateCategoryOptionState(context, false));
        for (const key of ["bulk-stacks", "bulk-percent", "arrangement"]) {
            context.fields[key].addEventListener("input", () => showArrangement(context.fields));
        }
        for (const control of context.selects) {
            bindCategorySelect(control, () => {
                if ([context.fields["storage-method"], context.fields["recognition-mode"]]
                        .includes(control.select)) {
                    updateCategoryOptionState(context);
                    if (context === globalCategoryContext) {
                        for (const card of nodes.categoryBindings.children) {
                            updateCategoryOptionState(bindingOptions.get(card), false);
                        }
                    }
                }
            });
        }
        const fields = context.fields;
        fields["recognition-expand"].addEventListener("click", () => {
            setRecognitionGroupOpen(context, !context.recognitionExpanded);
        });
        for (const [key, toggle, stateKey] of [
            ["positions", "ignore-positions", "positionsExpanded"],
            ["repeats", "ignore-repeated", "repeatsExpanded"],
            ["bindings", "multi-bindings", "bindingsExpanded"]
        ]) {
            fields[`${key}-expand`].addEventListener("click", () => {
                if (!fields[toggle].checked) return;
                context[stateKey] = !context[stateKey];
                updateCustomRuleState(context);
            });
            fields[toggle].addEventListener("change", () => {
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
        fields["add-position"].addEventListener("click", () => {
            appendExcludedPosition(context);
            dirty = true;
            updateCustomRuleState(context, false);
            fields["positions-list"].lastElementChild.querySelector("input").focus();
        });
        fields["add-rule"].addEventListener("click", () => {
            appendItemBinding(context);
            dirty = true;
            updateCustomRuleState(context, false);
            fields["rules-list"].lastElementChild.querySelector("input").focus();
        });
        fields["refill-loose"].addEventListener("change", () => {
            updateCategoryOptionState(context);
        });
        fields["support-expand"].addEventListener("click", () => {
            if (!fields["ignore-support"].checked) return;
            context.supportExpanded = !context.supportExpanded;
            updateCategoryOptionState(context);
        });
        fields["ignore-support"].addEventListener("change", () => {
            context.supportExpanded = fields["ignore-support"].checked;
            updateCategoryOptionState(context);
            if (context === globalCategoryContext) supportController?.syncFromForm?.();
        });
        fields["support-block"].addEventListener("input", () => {
            if (context === globalCategoryContext) supportController?.syncFromForm?.();
        });
    }

    /** @returns {object} */
    function createSupportBlocksController() {
        const Adapter = window.StowlingSupportBlockAdapter;
        const section = document.querySelector("#support-blocks-section");
        if (!section || !Adapter) {
            return {
                beginSession() {},
                syncFromZone() {},
                syncFromForm() {},
                applyLiveSelection() {},
                invalidateQueries() {},
                getQueryData: () => ({assignments: [], supportBlockIds: []}),
                getSummary: () => null,
                getSaveAssignments: () => null,
                focusItem() {}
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
        const previewToggleBtn = section.querySelector("#support-preview-toggle");
        const previewBar = section.querySelector("#support-preview-bar");
        const previewScenariosHost = section.querySelector("#support-preview-scenarios");
        const previewExitBtn = section.querySelector("#support-preview-exit");
        const loadingBanner = section.querySelector("#support-loading-banner");
        const zoneProblemEl = section.querySelector("#support-zone-problem");
        const zoneProblemText = section.querySelector("#support-zone-problem-text");
        const recheckBtn = section.querySelector("#support-recheck-btn");
        const legacyNotice = section.querySelector("#support-legacy-notice");
        const listHost = section.querySelector("#support-blocks-list");

        let previewMode = false;
        let activeScenarioId = "normal-warehouse";
        let previewStates = new Map();
        let sessionId = 0;
        let realContext = {
            sessionId: 0, zone: null, scanDraft: null, detectedSupportIds: [],
            scanning: false, applied: false, valid: false
        };
        /** @type {Map<string, {itemId: string, dimension: string, position: {x: number, y: number, z: number}}>} */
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

        /** @returns {void} */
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

        /** @param {unknown} raw @returns {number|null} */
        function parsePickerAxis(raw) {
            const trimmed = String(raw ?? "").trim();
            if (!/^[+-]?\d+$/.test(trimmed)) return null;
            const parsed = Number(trimmed);
            if (!Number.isInteger(parsed) || parsed < -2147483648 || parsed > 2147483647) return null;
            return parsed;
        }

        /** @param {string} raw @returns {number[]|null} */
        function parseSupportCoordPaste(raw) {
            const trimmed = String(raw || "").trim();
            if (!trimmed || /^[+-]?\d+$/.test(trimmed)) return null;
            if (S.isSetblockCommand(trimmed)) return S.parseCoordinateTriple(trimmed);
            const tpMatch = trimmed.match(
                /\btp\s+(?:@[a-z](?:\[[^\]]*\])?\s+|(?![+-]?\d+(?:\.\d+)?\b)[A-Za-z0-9_]+\s+)?([+-]?\d+(?:\.\d+)?)\s+([+-]?\d+(?:\.\d+)?)\s+([+-]?\d+(?:\.\d+)?)\b/i
            );
            const tokens = tpMatch
                ? [tpMatch[1], tpMatch[2], tpMatch[3]]
                : trimmed
                    .replace(/[xyzXYZ]\s*[:=：]?/g, " ")
                    .split(/[\s,，;；/\\|()（）\[\]]+/)
                    .filter(Boolean);
            if (tokens.length !== 3) return null;
            const values = [];
            for (const token of tokens) {
                if (!/^[+-]?\d+(?:\.\d+)?$/.test(token)) return null;
                const parsed = Math.floor(Number(token));
                if (!Number.isFinite(parsed) || !Number.isInteger(parsed)
                        || parsed < -2147483648 || parsed > 2147483647) {
                    return null;
                }
                values.push(parsed);
            }
            return values;
        }

        /** @param {object} cand @param {object} pos @returns {number} */
        function candidateDistance(cand, pos) {
            let best = Math.hypot(
                cand.position.x - pos.x,
                cand.position.y - pos.y,
                cand.position.z - pos.z
            );
            if (Array.isArray(cand.storagePositions)) {
                for (const sp of cand.storagePositions) {
                    const d = Math.hypot(sp.x - pos.x, sp.y - pos.y, sp.z - pos.z);
                    if (d < best) best = d;
                }
            }
            return best;
        }

        /** @param {number} dist @returns {string} */
        function formatDistanceLabel(dist) {
            const rounded = Math.round(dist * 10) / 10;
            if (rounded === 0) return "相邻";
            return Number.isInteger(rounded) ? `距 ${rounded} 格` : `距约 ${rounded.toFixed(1)} 格`;
        }

        /** @param {Array<object>} candidates @returns {Array<object>} */
        function sortCandidatesForList(candidates) {
            return [...candidates].sort((a, b) => {
                const aHasSlice = Number.isInteger(a.sliceIndex) && a.sliceIndex >= 0;
                const bHasSlice = Number.isInteger(b.sliceIndex) && b.sliceIndex >= 0;
                if (aHasSlice && bHasSlice && a.sliceIndex !== b.sliceIndex) {
                    return a.sliceIndex - b.sliceIndex;
                }
                if (aHasSlice !== bHasSlice) return aHasSlice ? -1 : 1;
                if (a.position.y !== b.position.y) return a.position.y - b.position.y;
                if (a.position.x !== b.position.x) return a.position.x - b.position.x;
                return a.position.z - b.position.z;
            });
        }

        /** @param {Array<object>} candidates @param {{x: string, y: string, z: string}} input @returns {object} */
        function evaluatePickerCoords(candidates, input) {
            const rawX = String(input?.x ?? "").trim();
            const rawY = String(input?.y ?? "").trim();
            const rawZ = String(input?.z ?? "").trim();
            if (!rawX && !rawY && !rawZ) return {status: "empty"};
            const partialOk = raw => raw === "" || /^[+-]?\d*$/.test(raw);
            if (!partialOk(rawX) || !partialOk(rawY) || !partialOk(rawZ)) {
                return {status: "invalid"};
            }
            const x = parsePickerAxis(rawX);
            const y = parsePickerAxis(rawY);
            const z = parsePickerAxis(rawZ);
            if (x === null || y === null || z === null) {
                const fullInvalid = [rawX, rawY, rawZ].some(raw =>
                    raw !== "" && raw !== "-" && raw !== "+" && parsePickerAxis(raw) === null
                );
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
                && cand.storagePositions.some(sp => Adapter.samePosition(sp, pos))
            );
            if (storageMatches.length) {
                const availMatches = storageMatches.filter(cand => cand.available);
                if (availMatches.length === 1) {
                    return {status: "matched", matchSource: "storage", candidate: availMatches[0], pos};
                }
                if (availMatches.length > 1) {
                    return {
                        status: "ambiguous-storage",
                        candidates: sortCandidatesForList(availMatches),
                        pos
                    };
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

        const zhToId = new Map(
            Object.entries(Adapter.BLOCK_ZH_NAMES).map(([id, zh]) => [zh, id])
        );

        S.onLeave?.(() => {
            queryGeneration++;
            queryPending = false;
        });

        /** @param {string} kind @returns {string} */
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

        /** @param {HTMLElement} host @param {string} itemId @returns {void} */
        function attachLiveBlockIcon(host, itemId) {
            if (previewMode || typeof S.itemIcon !== "function" || !Adapter.isResourceId(itemId)) return;
            void S.itemIcon(itemId).then(source => {
                if (!source || !host.isConnected) return;
                const img = document.createElement("img");
                img.src = source;
                img.alt = "";
                img.decoding = "async";
                host.replaceChildren(img);
            }).catch(() => {});
        }

        /** @param {string[]} items @returns {HTMLElement} */
        function createDisplayItemsChips(items) {
            const wrap = document.createElement("span");
            wrap.className = "support-display-chips";
            for (const raw of items || []) {
                const chip = document.createElement("span");
                chip.className = "support-display-chip";
                const label = Adapter.displayNameForBlock(raw);
                const text = document.createElement("span");
                text.textContent = label;
                chip.append(text);
                if (!previewMode && typeof S.itemIcon === "function" && Adapter.isResourceId(raw)) {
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

        /** @param {string[]} items @returns {string} */
        function formatDisplayItemNames(items) {
            return (items || []).map(raw => Adapter.displayNameForBlock(raw)).join("、");
        }

        /** @param {object} pos @returns {string} */
        function formatPos(pos) {
            return pos ? `X ${pos.x}, Y ${pos.y}, Z ${pos.z}` : "";
        }

        /** @param {object|null} cand @returns {string} */
        function candidateHeading(cand) {
            if (!cand) return "";
            if (cand.sliceIndex === -1 || !cand.columnLabel) return formatPos(cand.position);
            return cand.columnLabel;
        }

        /** @param {object} item @param {object|null} [pos] @param {string} [dim] @returns {object|null} */
        function findMatchedCandidate(item, pos = item?.selectedPosition,
            dim = item?.selectedDimension || item?.dimension) {
            if (!pos || !Array.isArray(item?.candidates)) return null;
            return item.candidates.find(c => Adapter.sameSelection(
                c.position,
                c.dimension || item.zoneDimension || item.dimension,
                pos,
                dim || item.dimension
            )) || null;
        }

        /** @returns {string} */
        function currentZoneDimension() {
            return String(liveSelection?.dimension || realContext.zone?.dimension
                || realContext.scanDraft?.dimension || "").trim();
        }

        /** @returns {Array<object>} */
        function currentDraftAssignmentList() {
            return Adapter.normalizeSupportAssignments(
                Array.from(draftAssignments.values()),
                currentZoneDimension()
            );
        }

        /** @returns {string[]} */
        function currentExtraQueryIds() {
            const ids = new Set();
            for (const id of manualQueryIds) ids.add(id);
            for (const id of draftAssignments.keys()) ids.add(id);
            return Array.from(ids);
        }

        /** @returns {object} */
        function ensurePreviewScenario(id) {
            if (!previewStates.has(id)) {
                const scenarios = Adapter.previewScenarios();
                const scenario = scenarios.find(s => s.id === id) || scenarios[0];
                previewStates.set(scenario.id, Adapter.adaptSupportState({previewScenario: scenario}));
            }
            return previewStates.get(id);
        }

        /** @returns {boolean} */
        function isAreaStale() {
            return Boolean(realContext.scanning && realContext.scanDraft && !realContext.valid);
        }

        /** @returns {void} */
        function clearStaleCandidatesAndPickers() {
            liveSelection = null;
            liveReceived = false;
            resetPickerState();
            unbindingItemId = "";
            feedbackMessage = "";
        }

        /** @returns {object} */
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

        /** @returns {object} */
        function activeState() {
            if (previewMode) return ensurePreviewScenario(activeScenarioId);
            return rebuildRealState();
        }

        /** @param {string} itemId @param {boolean} ignored @returns {void} */
        function setRealItemIgnored(itemId, ignored) {
            if (previewMode) return;
            const fields = globalCategoryContext.fields;
            const currentIgnored = fields["ignore-support"].checked
                ? Adapter.parseSupportBlockIds(fields["support-block"].value)
                : [];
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

        /** @param {string} raw @returns {string} */
        function resolveBlockId(raw) {
            const cleaned = String(raw || "").trim();
            if (!cleaned) return "";
            if (zhToId.has(cleaned)) return zhToId.get(cleaned);
            if (/^[a-z0-9_.-]+:[a-z0-9_./-]+$/i.test(cleaned)) return cleaned.toLowerCase();
            if (/^[a-z0-9_./-]+$/i.test(cleaned)) return `minecraft:${cleaned.toLowerCase()}`;
            return "";
        }

        /** @param {{userTriggered?: boolean}} [opts] @returns {Promise<void>} */
        async function queryLiveSelection({userTriggered = false} = {}) {
            if (previewMode || !S.isConnected()) return;
            const request = scanEditor?.buildSupportQueryRequest?.();
            if (!request) {
                if (userTriggered) {
                    setStatus("请先在「布局编辑」完成总选区扫描后再核对支撑位置。", "");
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
                if (reqGen !== queryGeneration || reqSession !== sessionId || previewMode) return;
                const hasField = Boolean(
                    result && Object.prototype.hasOwnProperty.call(result, "supportBlockSelection")
                );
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

        /** @param {string} rawInput @returns {void} */
        function addSupportBlock(rawInput) {
            const itemId = resolveBlockId(rawInput);
            if (!itemId) {
                setStatus("请输入有效的方块中文名或完整方块 ID（例如：石英块 或 minecraft:quartz_block）。", "error");
                return;
            }
            if (previewMode) {
                const current = activeState();
                const existing = current.items.find(item => item.itemId === itemId);
                if (existing) {
                    highlightedItemId = itemId;
                    searchQuery = "";
                    if (searchInput) searchInput.value = "";
                    addOpen = false;
                    renderSupport();
                    return;
                }
                current.items.push({
                    itemId,
                    name: Adapter.displayNameForBlock(itemId),
                    iconKind: Adapter.iconKindForBlock(itemId),
                    source: "manual",
                    dimension: current.dimension || "minecraft:overworld",
                    zoneDimension: current.dimension || "minecraft:overworld",
                    ignoreAsSupport: true,
                    selectedPosition: null,
                    selectedDimension: "",
                    candidates: current.available
                        ? [{sliceIndex: 15, columnLabel: "第 16 列",
                            position: {x: 116, y: 64, z: 380},
                            dimension: current.dimension || "minecraft:overworld",
                            storagePositions: [{x: 116, y: 64, z: 378}],
                            displayItems: [], available: true, reason: ""}]
                        : null,
                    problem: "",
                    conflictNote: "",
                    stale: false
                });
                highlightedItemId = itemId;
                if (customInput) customInput.value = "";
                addOpen = false;
                renderSupport();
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
                // Only queries live candidates; does NOT auto-write into categoryOptions.supportBlock.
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

        /** @returns {void} */
        function renderPreviewBar() {
            if (!previewBar || !previewScenariosHost) return;
            section.dataset.previewIsolated = String(previewMode);
            previewBar.hidden = !previewMode;
            previewToggleBtn?.setAttribute("aria-pressed", String(previewMode));
            if (!previewMode) return;
            previewScenariosHost.replaceChildren();
            for (const scenario of Adapter.previewScenarios()) {
                const btn = document.createElement("button");
                btn.type = "button";
                btn.className = "support-scenario-pill";
                btn.dataset.scenarioId = scenario.id;
                btn.setAttribute("aria-pressed", String(scenario.id === activeScenarioId));
                btn.textContent = scenario.name;
                btn.addEventListener("click", () => {
                    activeScenarioId = scenario.id;
                    resetPickerState();
                    unbindingItemId = "";
                    feedbackMessage = "";
                    renderSupport();
                });
                previewScenariosHost.append(btn);
            }
        }

        /** @returns {void} */
        function renderPresets() {
            if (!presetHost) return;
            presetHost.replaceChildren();
            const currentIds = new Set(activeState().items.map(item => item.itemId));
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

        /** @param {object} item @param {object} current @returns {HTMLElement} */
        function renderPicker(item, current) {
            const box = document.createElement("div");
            box.className = "support-picker-drawer";
            const candidates = Array.isArray(item.candidates) ? item.candidates : [];
            const sortedCandidates = sortCandidatesForList(candidates);
            const oldMatched = findMatchedCandidate(item, item.selectedPosition, item.selectedDimension);
            const oldLabel = oldMatched
                ? candidateHeading(oldMatched)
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
                close.className = "ghost";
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
            const axes = [
                {key: "x", label: "X"},
                {key: "y", label: "Y"},
                {key: "z", label: "Z"}
            ];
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
            clearCoordBtn.className = "ghost support-picker-clear-btn";
            clearCoordBtn.textContent = "清空";
            clearCoordBtn.title = "清空已填坐标";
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
            confirmBtn.className = "primary";
            confirmBtn.textContent = item.selectedPosition ? "确认更换" : "确认选位";
            const cancelBtn = document.createElement("button");
            cancelBtn.type = "button";
            cancelBtn.className = "ghost";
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
            filterGroup.setAttribute("aria-label", "按展示物筛选候选列");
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
            listSearchInput.setAttribute("aria-label", "筛选候选储存列");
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
            strip.setAttribute("aria-label", `${item.name}的实际候选列`);

            listBody.append(listControls, strip);
            listSection.append(listToggle, listBody);
            box.append(listSection);

            let pasteErrorMessage = "";

            /** @param {object} cand @param {string} source @returns {void} */
            function selectCandidate(cand, source = "tile") {
                if (!cand || !cand.available) return;
                const candDim = cand.dimension || current.dimension || item.zoneDimension || "";
                pendingCandidatePos = {...cand.position};
                pendingCandidateDim = candDim;
                pendingMatchSource = source;
                pickerCoordInput = {
                    x: String(cand.position.x),
                    y: String(cand.position.y),
                    z: String(cand.position.z)
                };
                axisInputs.x.value = pickerCoordInput.x;
                axisInputs.y.value = pickerCoordInput.y;
                axisInputs.z.value = pickerCoordInput.z;
                pasteErrorMessage = "";
                syncPickerView();
            }

            /** @returns {void} */
            function applyConfirm() {
                const chosen = findMatchedCandidate(item, pendingCandidatePos, pendingCandidateDim);
                if (!chosen || !chosen.available) return;
                if (!previewMode && isAreaStale()) return;
                const chosenDim = chosen.dimension || current.dimension || item.zoneDimension
                    || item.dimension || "";
                const chosenLabel = candidateHeading(chosen);
                if (previewMode) {
                    item.selectedPosition = {...chosen.position};
                    item.selectedDimension = chosenDim;
                    item.dimension = chosenDim || "minecraft:overworld";
                    item.problem = "";
                    item.stale = false;
                } else {
                    draftAssignments.set(item.itemId, {
                        itemId: item.itemId,
                        dimension: chosenDim,
                        position: {x: chosen.position.x, y: chosen.position.y, z: chosen.position.z}
                    });
                    draftTouched = true;
                }
                resetPickerState();
                feedbackMessage = `已设置「${item.name}」→ ${chosenLabel}（${formatPos(chosen.position)}）。`
                    + (current.previewOnly ? "（演示模式，不会提交给游戏）" : "请前往「布局编辑」确认母版并保存。");
                if (!previewMode) {
                    dirty = true;
                    rebuildRealState();
                    scanEditor?.markChanged?.();
                }
                renderSupport();
            }

            confirmBtn.addEventListener("click", applyConfirm);

            /** @param {object} cand @param {string} [extraTag] @param {string} [source] @returns {HTMLButtonElement} */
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
                if (cand.displayItems.length) {
                    meta.textContent = `原有展示物：${formatDisplayItemNames(cand.displayItems)}`;
                } else {
                    meta.textContent = "无展示物";
                }
                btn.append(top, coord, meta);
                btn.addEventListener("click", () => selectCandidate(cand, source));
                return btn;
            }

            /** @returns {void} */
            function renderCandidateStrip() {
                if (!pickerListOpen) return;
                strip.replaceChildren();
                const q = pickerListSearch.trim().toLowerCase();
                const visible = sortedCandidates.filter(cand => {
                    if (pickerListFilter === "empty" && (!cand.available || cand.displayItems.length > 0)) {
                        return false;
                    }
                    if (pickerListFilter === "with-display" && (!cand.available || cand.displayItems.length === 0)) {
                        return false;
                    }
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
                        pendingCandidatePos, pendingCandidateDim || candDim, cand.position, candDim
                    );
                    const isCurrent = Boolean(item.selectedPosition) && Adapter.sameSelection(
                        item.selectedPosition, item.selectedDimension || item.dimension,
                        cand.position, candDim
                    );
                    const card = document.createElement("button");
                    card.type = "button";
                    card.className = "support-column-tile";
                    card.setAttribute("role", "option");
                    card.setAttribute("aria-selected", String(isSelected));
                    card.dataset.position = `${cand.position.x},${cand.position.y},${cand.position.z}`;
                    if (Array.isArray(cand.storagePositions) && cand.storagePositions.length) {
                        card.dataset.storagePositions = JSON.stringify(cand.storagePositions);
                    }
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

            /** @returns {void} */
            function syncTileSelectionState() {
                if (!pickerListOpen) return;
                for (const tile of strip.querySelectorAll(".support-column-tile")) {
                    const parts = String(tile.dataset.position || "").split(",").map(Number);
                    const isSelected = Boolean(
                        pendingCandidatePos && parts.length === 3
                        && pendingCandidatePos.x === parts[0]
                        && pendingCandidatePos.y === parts[1]
                        && pendingCandidatePos.z === parts[2]
                    );
                    tile.classList.toggle("is-selected", isSelected);
                    tile.setAttribute("aria-selected", String(isSelected));
                }
            }

            /** @returns {void} */
            function syncPickerView() {
                const hasAnyInput = Boolean(
                    pickerCoordInput.x.trim() || pickerCoordInput.y.trim() || pickerCoordInput.z.trim()
                );
                clearCoordBtn.hidden = !hasAnyInput;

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
                    const label = candidateHeading(evalResult.candidate);
                    const reason = evalResult.candidate.reason || "目标状态异常";
                    err.textContent = `该位置不可选（${label}）：${reason}。请换用其他可用坐标。`;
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
                            grid.append(buildSuggestionButton(
                                entry.cand,
                                formatDistanceLabel(entry.dist),
                                "nearest"
                            ));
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
                    const isRebind = Boolean(item.selectedPosition)
                        && !Adapter.sameSelection(
                            item.selectedPosition, item.selectedDimension || item.dimension,
                            chosen.position, chosenDim
                        );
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
                    const rebindCopy = isRebind
                        ? `改绑后，${oldLabel}将不再因本条规则接收「${item.name}」。`
                        : "";
                    const storageCopy = chosen.storagePositions?.length
                        ? `目标储存列坐标：${chosen.storagePositions.map(formatPos).join(" / ")}。`
                        : "";
                    detail.textContent = `${displayCopy}${rebindCopy}${storageCopy}仓库中其余作为支撑的「${item.name}」继续忽略。`;
                    preview.append(headline, detail);
                } else {
                    const prompt = document.createElement("p");
                    prompt.textContent = "在上方输入完整 X / Y / Z 坐标自动匹配，或展开下方候选列列表点选查看预览。";
                    preview.append(prompt);
                }

                confirmBtn.disabled = !chosen || !chosen.available;
                syncTileSelectionState();
            }

            /** @returns {void} */
            function handleCoordInputChange() {
                pasteErrorMessage = "";
                pickerCoordInput = {
                    x: axisInputs.x.value,
                    y: axisInputs.y.value,
                    z: axisInputs.z.value
                };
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

            for (const axis of axes) {
                const input = axisInputs[axis.key];
                input.addEventListener("input", handleCoordInputChange);
                input.addEventListener("paste", event => {
                    const raw = event.clipboardData?.getData("text") || "";
                    const trimmed = raw.trim();
                    if (!trimmed || /^[+-]?\d+$/.test(trimmed)) return;
                    const values = parseSupportCoordPaste(trimmed);
                    event.preventDefault();
                    if (!values) {
                        pasteErrorMessage = "粘贴内容无法识别为 3 个坐标数字（X Y Z），已保留原输入。";
                        syncPickerView();
                        return;
                    }
                    pasteErrorMessage = "";
                    [axisInputs.x, axisInputs.y, axisInputs.z].forEach((control, idx) => {
                        control.value = String(values[idx]);
                        control.classList.remove("is-pasted");
                        void control.offsetWidth;
                        control.classList.add("is-pasted");
                    });
                    handleCoordInputChange();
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
                axisInputs.x.value = "";
                axisInputs.y.value = "";
                axisInputs.z.value = "";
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

        /** @param {object} item @param {object} current @returns {HTMLElement} */
        function renderUnbindConfirm(item, current) {
            const box = document.createElement("div");
            box.className = "support-unbind-confirm";
            const matched = findMatchedCandidate(item);
            const where = matched && matched.sliceIndex !== -1 && matched.columnLabel
                ? `${matched.columnLabel}（${formatPos(item.selectedPosition)}）`
                : formatPos(item.selectedPosition);
            const copyEl = document.createElement("p");
            copyEl.textContent = `确认解除「${item.name}」在 ${where} 的指定？仅移除本条指定并恢复原有忽略设置，保留原有展示物与其他手动规则。`;
            const actions = document.createElement("div");
            actions.className = "support-picker-actions";
            const confirmBtn = document.createElement("button");
            confirmBtn.type = "button";
            confirmBtn.className = "danger";
            confirmBtn.textContent = "确认解除";
            confirmBtn.addEventListener("click", () => {
                if (previewMode) {
                    item.selectedPosition = null;
                    item.selectedDimension = "";
                    item.problem = "";
                    item.stale = false;
                } else {
                    draftAssignments.delete(item.itemId);
                    draftTouched = true;
                }
                unbindingItemId = "";
                feedbackMessage = `已解除「${item.name}」的指定位置，恢复原忽略设置。`
                    + (current.previewOnly ? "（演示模式，不会提交给游戏）" : "");
                if (!previewMode) {
                    dirty = true;
                    rebuildRealState();
                    scanEditor?.markChanged?.();
                }
                renderSupport();
            });
            const cancelBtn = document.createElement("button");
            cancelBtn.type = "button";
            cancelBtn.className = "ghost";
            cancelBtn.textContent = "取消";
            cancelBtn.addEventListener("click", () => {
                unbindingItemId = "";
                renderSupport();
            });
            actions.append(confirmBtn, cancelBtn);
            box.append(copyEl, actions);
            return box;
        }

        /** @returns {void} */
        function renderSupport() {
            const current = activeState();
            renderPreviewBar();
            addPanel.hidden = !addOpen;
            if (addOpen) renderPresets();

            const showToolbarRecheck = !previewMode && Boolean(scanEditor?.isScanningActive?.());
            if (toolbarRecheckBtn) {
                toolbarRecheckBtn.hidden = !showToolbarRecheck;
                toolbarRecheckBtn.disabled = queryPending;
                toolbarRecheckBtn.textContent = queryPending ? "核对中…" : "重新核对";
            }
            if (loadingBanner) {
                loadingBanner.hidden = previewMode || !queryPending;
            }
            const effectiveZoneProblem = previewMode
                ? current.problem
                : (queryError || current.problem);
            if (zoneProblemEl && zoneProblemText) {
                zoneProblemEl.hidden = !effectiveZoneProblem;
                zoneProblemText.textContent = effectiveZoneProblem || "";
            }
            if (recheckBtn) {
                if (!previewMode && current.areaStale) {
                    recheckBtn.disabled = false;
                    recheckBtn.textContent = "去重新扫描 →";
                } else {
                    recheckBtn.disabled = !previewMode && queryPending;
                    recheckBtn.textContent = !previewMode && queryPending ? "核对中…" : "重新核对";
                }
            }
            if (legacyNotice) {
                if (previewMode) {
                    legacyNotice.hidden = current.available;
                } else if (current.areaStale || queryPending || queryError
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
                    : "尚未检测到支撑方块；完成扫描后会自动列出，也可点右上角「添加种类」或「演示样例」体验。";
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
                    const posPrefix = item.selectedPosition
                        ? `实际位置：${formatPos(item.selectedPosition)}`
                            + (item.selectedDimension && current.dimension
                                && Adapter.normalizeDimension(item.selectedDimension)
                                !== Adapter.normalizeDimension(current.dimension)
                                ? `（维度：${item.selectedDimension}）` : "")
                            + " · "
                        : "";
                    metaLine.textContent = `${posPrefix}${item.problem}`;
                } else if (item.selectedPosition) {
                    const dimSuffix = item.selectedDimension && current.dimension
                        && Adapter.normalizeDimension(item.selectedDimension)
                        !== Adapter.normalizeDimension(current.dimension)
                        ? `（维度：${item.selectedDimension}）` : "";
                    metaLine.append(document.createTextNode(
                        `实际位置：${formatPos(item.selectedPosition)}${dimSuffix}`
                    ));
                    if (matched) {
                        if (matched.displayItems.length) {
                            metaLine.append(
                                document.createTextNode(" · 原有展示物："),
                                createDisplayItemsChips(matched.displayItems)
                            );
                        } else {
                            metaLine.append(document.createTextNode(" · 无展示物（仍保留该列）"));
                        }
                    } else if (effectiveZoneProblem) {
                        metaLine.append(document.createTextNode(" · 选区暂未就绪，待重新核对"));
                    } else if (!previewMode && queryPending) {
                        metaLine.append(document.createTextNode(" · 正在核对现场候选…"));
                    }
                } else if (current.areaStale) {
                    metaLine.textContent = "总选区已变化，请前往「布局编辑」重新扫描后选择位置";
                } else if (!current.available) {
                    metaLine.textContent = item.ignoreAsSupport
                        ? "当前作为支撑忽略（实际列选位暂不可用）"
                        : "未启用忽略";
                } else if (Array.isArray(item.candidates) && item.candidates.length === 0) {
                    metaLine.textContent = "已核对现场，当前选区未找到该材质的候选储存列";
                } else if (item.candidates === null) {
                    metaLine.textContent = !previewMode && queryPending
                        ? "正在查询该材质的候选储存列…"
                        : "暂未读取到候选储存列，请待选区加载后重新核对";
                } else {
                    metaLine.textContent = item.ignoreAsSupport
                        ? "未指定储存列，当前作为支撑方块全部忽略"
                        : "未指定储存列（未加入忽略清单）";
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
                ignoreToggle.title = "作为支撑方块忽略（不影响下方已指定的单个储存列）";
                const checkbox = document.createElement("input");
                checkbox.type = "checkbox";
                checkbox.checked = Boolean(item.ignoreAsSupport);
                checkbox.dataset.supportUiOnly = "true";
                checkbox.setAttribute("aria-label", `忽略支撑方块 ${item.name}`);
                checkbox.addEventListener("change", () => {
                    if (previewMode) {
                        item.ignoreAsSupport = checkbox.checked;
                    } else {
                        setRealItemIgnored(item.itemId, checkbox.checked);
                        rebuildRealState();
                    }
                    renderSupport();
                });
                const toggleText = document.createElement("span");
                toggleText.textContent = "忽略支撑";
                ignoreToggle.append(checkbox, toggleText);
                controls.append(ignoreToggle);

                if (current.areaStale) {
                    const pickBtn = document.createElement("button");
                    pickBtn.type = "button";
                    pickBtn.className = item.selectedPosition && !item.stale ? "" : "primary";
                    pickBtn.textContent = item.selectedPosition ? "重新选择位置" : "选择位置";
                    pickBtn.disabled = true;
                    pickBtn.title = "总选区已变化，请先在「布局编辑」重新扫描并核对布局";
                    controls.append(pickBtn);
                    if (item.selectedPosition) {
                        const unbindBtn = document.createElement("button");
                        unbindBtn.type = "button";
                        unbindBtn.className = "ghost danger";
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
                    pickBtn.className = item.selectedPosition && !item.stale ? "" : "primary";
                    pickBtn.textContent = item.stale
                        ? "重新选择位置" : item.selectedPosition ? "更换" : "选择位置";
                    pickBtn.disabled = !hasCandidates;
                    if (!hasCandidates) {
                        pickBtn.title = effectiveZoneProblem || "请先等待选区加载完成";
                    }
                    pickBtn.addEventListener("click", () => {
                        unbindingItemId = "";
                        if (pickingItemId === item.itemId) {
                            resetPickerState();
                        } else {
                            resetPickerState();
                            pickingItemId = item.itemId;
                            pickerAutoFocus = true;
                            // Never auto-select the first candidate; only pre-fill current valid selection.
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
                        unbindBtn.className = "ghost danger";
                        unbindBtn.textContent = "解除";
                        unbindBtn.addEventListener("click", () => {
                            resetPickerState();
                            unbindingItemId = unbindingItemId === item.itemId ? "" : item.itemId;
                            renderSupport();
                        });
                        controls.append(unbindBtn);
                    }
                } else if (!previewMode && !item.selectedPosition) {
                    const removeBtn = document.createElement("button");
                    removeBtn.type = "button";
                    removeBtn.className = "ghost danger";
                    removeBtn.textContent = "移除";
                    removeBtn.addEventListener("click", () => {
                        manualQueryIds.delete(item.itemId);
                        legacyRemovedIds.add(item.itemId);
                        setRealItemIgnored(item.itemId, false);
                        rebuildRealState();
                        renderSupport();
                    });
                    controls.append(removeBtn);
                } else if (previewMode) {
                    const removeBtn = document.createElement("button");
                    removeBtn.type = "button";
                    removeBtn.className = "ghost danger";
                    removeBtn.textContent = "移除";
                    removeBtn.addEventListener("click", () => {
                        current.items = current.items.filter(entry => entry.itemId !== item.itemId);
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
                    card.append(renderUnbindConfirm(item, current));
                }
                listHost.append(card);
            }
        }

        function handleRecheckClick() {
            if (previewMode) {
                feedbackMessage = "演示模式：请靠近仓库待区块加载后重新核对，或切换至「正常仓库」样例查看加载后的选位。";
                renderSupport();
            } else if (isAreaStale()) {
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
        previewToggleBtn?.addEventListener("click", () => {
            queryGeneration++;
            queryPending = false;
            previewMode = !previewMode;
            resetPickerState();
            unbindingItemId = "";
            feedbackMessage = "";
            renderSupport();
        });
        previewExitBtn?.addEventListener("click", () => {
            queryGeneration++;
            queryPending = false;
            previewMode = false;
            resetPickerState();
            unbindingItemId = "";
            feedbackMessage = "";
            renderSupport();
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
                previewMode = false;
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
                if (wasAreaStale) {
                    clearStaleCandidatesAndPickers();
                }
                draftAssignments = new Map();
                const initialDim = realContext.zone?.dimension || realContext.scanDraft?.dimension || "";
                const initialEntries = Adapter.normalizeSupportAssignments(
                    realContext.zone?.supportBlockAssignments || [],
                    initialDim
                );
                for (const entry of initialEntries) {
                    draftAssignments.set(entry.itemId, entry);
                }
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
                    if (realContext.scanning && realContext.scanDraft && realContext.valid
                            && !liveSelection) {
                        rebuildRealState();
                        if (!previewMode) renderSupport();
                        void queryLiveSelection({userTriggered: false});
                        return;
                    }
                }
                rebuildRealState();
                if (!previewMode) renderSupport();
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
                    if (!previewMode) renderSupport();
                    return;
                }
                wasAreaStale = false;
                resetPickerState();
                liveSelection = hasField && selection ? Model.copy(selection) : null;
                liveReceived = true;
                // Strictly preserve draftAssignments; never write response selectedPosition back to draft.
                rebuildRealState();
                if (!previewMode) renderSupport();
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
                if (previewMode) return;
                rebuildRealState();
                renderSupport();
            },
            getQueryData() {
                return {
                    assignments: currentDraftAssignmentList(),
                    supportBlockIds: currentExtraQueryIds()
                };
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
                            realContext.zone.dimension || realContext.scanDraft?.dimension || ""
                        );
                    }
                    return null;
                }
                if (liveSelection?.supportSelectionAvailable
                        || draftTouched
                        || Array.isArray(realContext.zone?.supportBlockAssignments)) {
                    return currentDraftAssignmentList();
                }
                return null;
            },
            focusItem(itemId) {
                queryGeneration++;
                queryPending = false;
                previewMode = false;
                highlightedItemId = itemId;
                renderSupport();
                const target = listHost.querySelector(`[data-item-id="${CSS.escape(itemId)}"]`);
                target?.scrollIntoView?.({behavior: "smooth", block: "center"});
            }
        };
    }

    bindCategoryOptions(globalCategoryContext);
    /** @param {boolean} enabled @returns {void} */
    function syncRegionStorageToggle(enabled) {
        const active = Boolean(enabled);
        if (nodes.regionStorageEnabled) {
            nodes.regionStorageEnabled.checked = active;
            nodes.regionStorageEnabled.setAttribute("aria-expanded", String(active));
        }
        if (nodes.regionStorageModeField) {
            nodes.regionStorageModeField.hidden = !active;
        }
        if (nodes.regionStorageOffHint) {
            nodes.regionStorageOffHint.hidden = active;
        }
        if (nodes.regionStorageMode) {
            nodes.regionStorageMode.disabled = !active;
        }
        if (regionStorageModeControl?.trigger) {
            regionStorageModeControl.trigger.disabled = !active;
        }
        if (!active && categoryMenuOpen === regionStorageModeControl) {
            setCategoryMenuOpen(regionStorageModeControl, false);
        }
    }

    if (nodes.regionStorageEnabled) {
        nodes.regionStorageEnabled.addEventListener("change", () => {
            dirty = true;
            syncRegionStorageToggle(nodes.regionStorageEnabled.checked);
        });
    }
    if (regionStorageModeControl) {
        bindCategorySelect(regionStorageModeControl, () => {
            dirty = true;
        });
        syncCategorySelect(regionStorageModeControl);
    }
    supportController = createSupportBlocksController();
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
    scanEditor = window.StowlingCoordinateScan.create(nodes.categoryFields, {
        setupRow: nodes.categorySetupRow,
        getTitle: () => nodes.name.value.trim() || selectedCoordinate()?.name || "母版画布",
        triggerSave: () => nodes.form.requestSubmit(),
        onCanvasVisibilityChange: inCanvas => {
            if (inCanvas) {
                if (shell?.dataset.libraryCollapsed !== "true") {
                    libraryAutoCollapsed = true;
                    setLibraryCollapsed(true, {auto: true});
                }
            } else if (libraryAutoCollapsed) {
                libraryAutoCollapsed = false;
                setLibraryCollapsed(false, {auto: true});
            }
        },
        readRegion: () => readRegionFields(nodes.categoryOverall),
        readBindings: readCategoryBindings,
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
        emptyRegion: () => ({first: {x: null, y: null, z: null},
            second: {x: null, y: null, z: null}}),
        bindMode: (row, changed) => {
            const wrap = row.querySelector("[data-category-select]");
            const control = {key: wrap.dataset.categorySelect || "setupMode", wrap,
                select: wrap.querySelector("select"),
                trigger: wrap.querySelector(".category-select-trigger"),
                current: wrap.querySelector(".category-select-current"),
                menu: wrap.querySelector(".category-select-menu"),
                options: [...wrap.querySelectorAll(".category-select-option")]};
            bindCategorySelect(control, changed);
            return () => syncCategorySelect(control);
        },
        changed: () => { dirty = true; },
        getSupportSummary: () => supportController?.getSummary?.() || null,
        getSupportQueryData: () => supportController?.getQueryData?.()
            || {assignments: [], supportBlockIds: []},
        focusSupportItem: itemId => supportController?.focusItem?.(itemId),
        onSessionStart: statePayload => {
            supportController?.beginSession?.(statePayload);
        },
        onStateUpdated: statePayload => {
            supportController?.syncFromZone?.(statePayload);
        },
        onSupportSelectionReceived: (selection, meta) => {
            supportController?.applyLiveSelection?.(selection, meta);
        },
        onSupportInvalidate: meta => {
            supportController?.invalidateQueries?.(meta);
        },
        syncOptionState: () => {
            updateCategoryOptionState(globalCategoryContext, false);
            for (const card of nodes.categoryBindings.children) {
                updateCategoryOptionState(bindingOptions.get(card), false);
            }
        },
        reveal,
        setSaveEnabled: (enabled, reason = "", tone = "", meta = {}) => {
            const submit = nodes.form.querySelector("button[type=submit]");
            submit.disabled = !enabled;
            if (!enabled && reason) {
                submit.title = reason;
                setStatus(reason, tone, true);
            } else {
                submit.removeAttribute("title");
                if (nodes.status.dataset.scanBlocked === "true") setStatus("");
            }
            const nextStep = meta?.nextStep || null;
            nextStepActionType = nextStep?.actionType || "";
            if (nodes.nextStep && nodes.nextStepText) {
                if (nextStep && nextStep.text) {
                    nodes.nextStep.hidden = false;
                    nodes.nextStep.dataset.tone = nextStep.tone || "idle";
                    nodes.nextStepText.textContent = nextStep.text;
                } else {
                    nodes.nextStep.hidden = true;
                    nodes.nextStepText.textContent = "";
                }
            }
            if (nodes.jumpApply) {
                const showAction = Boolean(nextStep?.actionLabel && nextStep?.actionType);
                nodes.jumpApply.hidden = !showAction;
                if (showAction) nodes.jumpApply.textContent = nextStep.actionLabel;
            }
            if (nodes.stageBadge) {
                if (meta?.stageText) {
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
    document.addEventListener("pointerdown", event => {
        if (kindMenuOpen && !nodes.kindWrap.contains(event.target)) setKindMenuOpen(false);
        if (categoryMenuOpen && !categoryMenuOpen.wrap.contains(event.target)
                && !categoryMenuOpen.drawer?.contains(event.target)) {
            setCategoryMenuOpen(categoryMenuOpen, false);
        }
        if (folderMenuState
                && !(event.button === 2 && event.target.closest(".coordinate-folder-row"))
                && !folderMenu.contains(event.target)
                && !folderMenuState.moreButton.contains(event.target)) {
            closeFolderMenu(false);
        }
    }, window.Stowling?.pageEvents);
    document.addEventListener("keydown", event => {
        if (folderMenuState && event.key === "Escape") {
            event.preventDefault();
            closeFolderMenu(true);
            return;
        }
        if (categoryMenuOpen && event.key === "Escape") {
            event.preventDefault();
            setCategoryMenuOpen(categoryMenuOpen, false, true);
        }
    }, window.Stowling?.pageEvents);
    nodes.list.addEventListener("scroll", () => {
        if (folderMenuState) closeFolderMenu(false);
    }, {passive: true});
    window.addEventListener("resize", () => {
        if (folderMenuState) closeFolderMenu(false);
    }, window.Stowling?.pageEvents);
    nodes.add.addEventListener("click", addCoordinate);
    nodes.addCategoryBinding.addEventListener("click", addCategoryBinding);
    nodes.addFolder.addEventListener("click", () => showFolderForm());
    nodes.cancelFolder.addEventListener("click", hideFolderForm);
    nodes.folderForm.addEventListener("submit", event => {
        event.preventDefault();
        createFolder();
    });
    nodes.form.addEventListener("submit", event => {
        event.preventDefault();
        saveCoordinate();
    });
    nodes.duplicate.addEventListener("click", duplicateCoordinate);
    nodes.remove.addEventListener("click", deleteCoordinate);
    nodes.radius.required = false;
    nodes.form.querySelectorAll("[data-projection]").forEach(button => {
        button.addEventListener("click", () => importProjection(button.dataset.projection));
    });
    bindValidatedCoordinateTriple(nodes.x, nodes.y, nodes.z);
    for (const fields of [nodes.region, nodes.categoryOverall]) {
        for (const corner of [fields.first, fields.second]) {
            bindValidatedCoordinateTriple(corner.x, corner.y, corner.z);
        }
    }
    render();
    S.onConnected(async () => {
        await writeAction(loadDirectory, "坐标资源已同步。");
    });
    S.mountPage("coordinates");
})();
