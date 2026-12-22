(() => {
    "use strict";
    const S = window.Stowling;
    const states = new WeakMap();
    let directory;
    let cachedResources = null;

    const PREFIX_PATTERN = /^(?:\[(?:坐标点|箱子坐标|容器区域|区域|分类区|仓库|文件夹)\]\s*|(?:点位|坐标|容器坐标|箱子坐标|区域|容器区域|分类区|仓库|已有仓库|储存区|文件夹)\s*·\s*)/;
    const COORD_SUFFIX_PATTERN = /\s*·\s*(-?\d+\s*,\s*-?\d+\s*,\s*-?\d+)\s*$/;
    const FOLDER_COUNT_PATTERN = /（(\d+\s*个[^）]+)）\s*$/;
    const STORAGE_LABELS = {
        NORMAL: "散装",
        BOX_MIXED: "杂盒",
        BOX_PURE: "纯盒"
    };

    /** @param {boolean} [refresh] @returns {Promise<object>} */
    function load(refresh = false) {
        if (refresh || !directory) {
            const request = S.request("/v1/coordinate-resources", {view: "picker"}).then(response => {
                cachedResources = response || null;
                return response;
            }).catch(error => {
                if (directory === request) directory = undefined;
                throw error;
            });
            directory = request;
        }
        return directory;
    }

    /** @param {object} resources @param {string[]} types @returns {Array<{value: string, label: string}>} */
    function folderOptions(resources, types = ["category-zone", "region"]) {
        const catalog = resources.catalog || {};
        const counts = new Map();
        for (const [type, items] of [["category-zone", resources.categoryZones], ["region", resources.regions],
            ["warehouse", catalog.warehouses]]) {
            if (!types.includes(type)) continue;
            for (const item of items || []) {
                const folder = catalog.placements?.[type + ":" + item.id];
                if (folder) counts.set(folder, (counts.get(folder) || 0) + 1);
            }
        }
        const noun = types.length === 1 ? "分类区" : types.length === 2 ? "选区" : "来源";
        const order = new Map((catalog.order || []).map((ref, index) => [ref, index]));
        return (catalog.folders || []).filter(folder => counts.has(folder.id)).map(folder => ({
            value: "folder:" + folder.id,
            label: `文件夹 · ${folder.name}（${counts.get(folder.id)} 个${noun}）`
        })).sort((a, b) => (order.get(a.value) ?? Infinity) - (order.get(b.value) ?? Infinity));
    }

    /** @param {object} catalog @param {string} ref @returns {string} */
    function folderLabel(catalog, ref) {
        const folderId = catalog.placements?.[ref];
        return catalog.folders?.find(folder => folder.id === folderId)?.name || "未分组";
    }

    /** @param {string} value @param {string} [fallbackType] @returns {string} */
    function resourceKind(value, fallbackType) {
        const text = String(value || "").trim();
        if (!text) return "";
        if (text.startsWith("folder:")) return "folder";
        if (text.startsWith("coordinate:")) return "point";
        if (text.startsWith("region:")) return "region";
        if (text.startsWith("category-zone:")) return "zone";
        if (text.startsWith("warehouse:")) return "region";
        if (fallbackType === "coordinate") return "point";
        if (fallbackType === "region") return "region";
        if (fallbackType === "category-zone") return "zone";
        return "";
    }

    /** @param {string} rawText @param {string} value @param {string} [fallbackType] @param {object | null} [resources]
     * @returns {{label: string, meta: string, kind: string}} */
    function describeOption(rawText, value, fallbackType, resources) {
        const kind = resourceKind(value, fallbackType);
        let text = String(rawText || "").trim();
        let meta = "";
        if (kind === "folder") {
            const countMatch = text.match(FOLDER_COUNT_PATTERN);
            if (countMatch) {
                meta = countMatch[1].replace(/\s+/g, " ");
                text = text.slice(0, countMatch.index).trim();
            }
        }
        const coordMatch = text.match(COORD_SUFFIX_PATTERN);
        if (coordMatch) {
            meta = coordMatch[1].replace(/\s*,\s*/g, ", ");
            text = text.slice(0, coordMatch.index).trim();
        }
        text = text.replace(PREFIX_PATTERN, "").trim() || String(rawText || "").trim();

        const rawId = value.includes(":") ? value.slice(value.indexOf(":") + 1) : value;
        if (!meta && resources) {
            if (kind === "point") {
                const point = (resources.coordinates || []).find(item => String(item.id) === rawId);
                if (point && Number.isFinite(Number(point.x)) && Number.isFinite(Number(point.y))
                    && Number.isFinite(Number(point.z))) {
                    meta = `${point.x}, ${point.y}, ${point.z}`;
                }
            } else if (kind === "region") {
                if (value.startsWith("warehouse:")) {
                    meta = "储存区";
                } else {
                    const region = (resources.regions || []).find(item => String(item.id) === rawId);
                    const enabled = typeof region?.storageEnabled === "boolean"
                        ? region.storageEnabled
                        : (region?.storageMode === "BOX_MIXED" || region?.storageMode === "BOX_PURE");
                    if (enabled && region?.storageMode && STORAGE_LABELS[region.storageMode]) {
                        meta = STORAGE_LABELS[region.storageMode];
                    }
                }
            }
        }
        return {label: text, meta, kind};
    }

    /** @param {HTMLOptionElement} option @param {string} [fallbackType] @param {string} folder @param {object | null} [resources]
     * @returns {void} */
    function annotateOption(option, fallbackType, folder, resources) {
        if (!option?.dataset || !option.value) return;
        const info = describeOption(option.textContent, option.value, fallbackType, resources);
        option.dataset.cleanLabel = info.label;
        if (info.kind) option.dataset.resourceType = info.kind;
        const desc = String(option.dataset.description || "").trim();
        let meta = info.meta;
        if (!meta && desc && desc !== "每次运行按坐标页最新顺序展开") {
            if (desc.includes("纯盒")) meta = "纯盒";
            else if (desc.includes("杂盒")) meta = "杂盒";
            else if (desc.includes("普通散装")) meta = "散装";
            else if (desc.includes("不可堆叠")) meta = "不可堆叠";
            else if (desc.includes("请取消选择")) meta = "已删除";
        }
        if (meta) option.dataset.resourceMeta = meta;
        if (folder) option.dataset.resourceFolder = folder;
    }

    /**
     * @param {HTMLSelectElement} select
     * @param {string} [type]
     * @param {string} [panel]
     * @param {boolean} [showCreateLink]
     * @returns {void}
     */
    function group(select, type, panel = "coordinate-points", showCreateLink = true) {
        if (!select?.parentElement) return;
        if (select.dataset) select.dataset.resourcePicker = "true";
        let state = states.get(select);
        if (!state) {
            let controls = null;
            let link = null;
            if (showCreateLink) {
                controls = S.element("span", "resource-picker-controls");
                link = S.element("a", "text-link", "去坐标页添加");
                link.target = "_blank";
                link.rel = "noopener";
                controls.append(link);
                const anchor = select.closest("label") || select;
                anchor.after(controls);
            }
            state = {controls, link, options: [], catalog: {}, resources: null};
            states.set(select, state);
        }
        state.options = Array.from(select.options, option => option.cloneNode(true));
        state.type = type;
        for (const option of select.options) {
            const folder = option.value?.startsWith("folder:") ? "整夹快捷选" : "";
            annotateOption(option, type, folder, cachedResources);
        }
        if (state.link) state.link.href = "/coordinates.html#" + panel;
        if (state.controls) {
            state.controls.hidden = state.options.some(option => option.value && !option.disabled);
        }
        const captured = state.options;
        load().then(response => {
            if (state.options !== captured || !select.isConnected) return;
            state.catalog = response.catalog || {};
            state.resources = response;
            render(select, state);
        }).catch(() => {});
    }

    /** @param {HTMLSelectElement} select @param {object} state @returns {void} */
    function render(select, state) {
        const selection = select.multiple ? Array.from(select.selectedOptions, item => item.value)
            : [select.value];
        const groups = new Map();
        const options = [];
        for (const option of state.options) {
            const value = option.value;
            if (!value) {
                options.push(option.cloneNode(true));
                continue;
            }
            if (value.startsWith("folder:")) {
                const choice = option.cloneNode(true);
                if (choice.dataset) {
                    choice.dataset.description = "每次运行按坐标页最新顺序展开";
                }
                annotateOption(choice, state.type, "整夹快捷选", state.resources);
                options.push(choice);
                continue;
            }
            const ref = state.type ? state.type + ":" + value : value;
            const name = folderLabel(state.catalog, ref);
            const choice = option.cloneNode(true);
            annotateOption(choice, state.type, name, state.resources);
            if (!groups.has(name)) {
                const groupNode = document.createElement("optgroup");
                groupNode.label = name;
                groups.set(name, groupNode);
            }
            groups.get(name).append(choice);
        }
        select.replaceChildren(...options, ...groups.values());
        for (const option of select.options) option.selected = selection.includes(option.value);
    }

    document.querySelector("#refresh-move-tasks")?.addEventListener("click", () => {
        void load(true).catch(() => {});
    });
    window.StowlingResourcePicker = Object.freeze({
        load, group, folderLabel, folderOptions, describeOption
    });
})();
