(() => {
    "use strict";

    const S = window.Stowling;
    let nextId = 0;

    const RESOURCE_TYPE_ORDER = ["folder", "point", "region", "zone"];
    const RESOURCE_TYPE_LABELS = {
        folder: "文件夹",
        point: "坐标点",
        region: "区域",
        zone: "分类区"
    };
    const PREFIX_FALLBACK = /^(?:\[(?:坐标点|箱子坐标|容器区域|区域|分类区|仓库|文件夹)\]\s*|(?:点位|坐标|容器坐标|箱子坐标|区域|容器区域|分类区|仓库|已有仓库|储存区|文件夹)\s*·\s*)/;

    /** @param {HTMLSelectElement} select @returns {boolean} */
    function isResourcePicker(select) {
        return select?.dataset?.resourcePicker === "true";
    }

    /** @param {HTMLOptionElement} option @returns {string} */
    function cleanOptionLabel(option) {
        if (!option) return "";
        if (option.dataset?.cleanLabel) return option.dataset.cleanLabel;
        if (!option.value) return option.textContent || "";
        return String(option.textContent || "").replace(PREFIX_FALLBACK, "").trim()
            || option.textContent || "";
    }

    /** @param {HTMLOptionElement} option @returns {string} */
    function optionType(option) {
        if (!option?.value) return "";
        if (option.dataset?.resourceType) return option.dataset.resourceType;
        if (option.value.startsWith("folder:")) return "folder";
        if (option.value.startsWith("coordinate:") || option.value.startsWith("point:")) return "point";
        if (option.value.startsWith("region:") || option.value.startsWith("warehouse:")) return "region";
        if (option.value.startsWith("category-zone:")) return "zone";
        return "";
    }

    /** @param {HTMLOptionElement} option @returns {string} */
    function optionFolder(option) {
        if (!option?.value) return "";
        if (option.dataset?.resourceFolder) return option.dataset.resourceFolder;
        if (option.value.startsWith("folder:")) return "整夹快捷选";
        if (option.parentElement?.tagName === "OPTGROUP") return option.parentElement.label || "未分组";
        return "未分组";
    }

    /** @param {HTMLOptionElement} option @returns {string} */
    function optionMeta(option) {
        if (!option?.value) return "";
        if (option.dataset?.resourceMeta) return option.dataset.resourceMeta;
        const desc = String(option.dataset?.description || "").trim();
        if (!desc || desc === "每次运行按坐标页最新顺序展开") return "";
        if (desc.includes("纯盒")) return "纯盒";
        if (desc.includes("杂盒")) return "杂盒";
        if (desc.includes("普通散装")) return "散装";
        if (desc.includes("不可堆叠")) return "不可堆叠";
        if (desc.includes("请取消选择")) return "已删除";
        return "";
    }

    /** @param {HTMLSelectElement} select @param {HTMLElement} wrap @returns {HTMLElement} */
    function anchorRow(select, wrap) {
        return select.closest("[data-coord-drawer-anchor], .move-field, .craft-restock-source-row") || wrap;
    }

    /** @param {HTMLElement} root @returns {{refresh: (enabled: boolean) => void}} */
    function create(root) {
        const views = new Map();
        let active = false;
        let opened = null;

        /** @param {boolean} [focus] @returns {void} */
        function close(focus = false) {
            if (!opened) return;
            const view = opened;
            opened = null;
            view.trigger.setAttribute("aria-expanded", "false");
            view.animation?.cancel();
            view.menu.hidden = true;
            view.drawer.hidden = true;
            view.drawer.inert = true;
            view.anchor?.classList?.remove("is-coord-drawer-open");
            view.query = "";
            view.typeFilter = "all";
            if (focus) view.trigger.focus({preventScroll: true});
        }

        /** @param {object} view @returns {void} */
        function sync(view) {
            const {select, trigger, current} = view;
            const picker = isResourcePicker(select);
            select.hidden = active;
            trigger.hidden = !active;
            trigger.disabled = select.matches(":disabled");
            trigger.classList.toggle("is-coord-trigger", picker);
            trigger.setAttribute("aria-controls", picker ? view.drawer.id : view.menu.id);
            const selected = Array.from(select.selectedOptions)
                .sort((left, right) => Number(left.dataset.selectionOrder || 0)
                    - Number(right.dataset.selectionOrder || 0));
            const labels = selected.map(option => picker ? cleanOptionLabel(option) : option.textContent);
            const limit = Number(select.dataset.summaryLimit);
            const fallbackText = select.dataset.placeholder || "请选择";

            if (picker) {
                current.replaceChildren();
                const nonEmptySelected = selected.filter(opt => opt.value);
                if (!nonEmptySelected.length) {
                    const emptyText = selected[0]?.textContent || fallbackText;
                    current.append(S.element("span", "coord-current-text is-placeholder", emptyText));
                } else if (nonEmptySelected.length === 1) {
                    const opt = nonEmptySelected[0];
                    const type = optionType(opt);
                    if (type) {
                        const dot = S.element("span", "coord-dot");
                        dot.dataset.type = type;
                        dot.setAttribute("aria-hidden", "true");
                        current.append(dot);
                    }
                    current.append(S.element("span", "coord-current-text", cleanOptionLabel(opt)));
                } else {
                    const cleanNames = nonEmptySelected.map(cleanOptionLabel);
                    const summary = select.multiple && limit > 0 && cleanNames.length > limit
                        ? `已选 ${cleanNames.length} 个${select.dataset.selectionNoun || "选项"}`
                        : cleanNames.join("、");
                    current.append(S.element("span", "coord-current-text", summary));
                }
            } else {
                current.textContent = select.multiple && limit > 0 && labels.length > limit
                    ? `已选 ${labels.length} 个${select.dataset.selectionNoun || "选项"}`
                    : labels.join("、") || fallbackText;
            }
            trigger.title = labels.join(" → ") || current.textContent;
            if (opened === view && (!active || trigger.disabled
                || trigger.closest("[hidden], [inert]"))) close();
            if (opened === view) {
                if (picker) {
                    placeDrawer(view);
                    renderDrawer(view);
                } else {
                    renderOptions(view);
                }
            }
        }

        /** @param {object} view @returns {void} */
        function placeDrawer(view) {
            const row = anchorRow(view.select, view.wrap);
            if (view.anchor && view.anchor !== row) {
                view.anchor.classList.remove("is-coord-drawer-open");
            }
            view.anchor = row;
            if (row && row.parentElement && row.nextElementSibling !== view.drawer) {
                row.after(view.drawer);
            }
        }

        /** @param {object} view @returns {void} */
        function renderOptions(view) {
            const {select, menu} = view;
            const focused = menu.contains(document.activeElement)
                ? document.activeElement.dataset.index : null;
            const items = [];
            view.choices = [];
            for (const [index, option] of Array.from(select.options).entries()) {
                if (select.required && !option.value) continue;
                const button = S.element("button", "task-select-option");
                button.type = "button";
                button.setAttribute("role", "option");
                button.setAttribute("aria-selected", String(option.selected));
                button.dataset.index = String(index);
                button.disabled = option.disabled || option.parentElement.disabled === true;
                const copy = S.element("span", "task-select-copy", option.textContent);
                const group = option.parentElement.tagName === "OPTGROUP"
                    ? option.parentElement.label : "";
                const description = option.dataset.description || group
                    || select.dataset.optionDescription || "";
                if (description) copy.append(S.element("small", "", description));
                const check = S.element("span", "task-select-check");
                check.setAttribute("aria-hidden", "true");
                button.append(copy, check);
                button.addEventListener("click", () => {
                    if (select.multiple) option.selected = !option.selected;
                    else select.value = option.value;
                    select.dispatchEvent(new Event("input", {bubbles: true}));
                    select.dispatchEvent(new Event("change", {bubbles: true}));
                    sync(view);
                    if (!select.multiple) close(true);
                    else view.choices.find(item => item.dataset.index === String(index))?.focus();
                });
                items.push(button);
                if (!button.disabled) view.choices.push(button);
            }
            if (!items.length) {
                items.push(S.element("p", "task-select-empty",
                    select.dataset.emptyMessage || "暂无可选项，请先添加对应资源。"));
            }
            menu.replaceChildren(...items);
            if (focused !== null) {
                view.choices.find(item => item.dataset.index === focused)?.focus();
            }
        }

        /** @param {object} view @returns {void} */
        function renderDrawer(view) {
            const {select, drawer} = view;
            const focusedIndex = drawer.contains(document.activeElement)
                && document.activeElement.matches(".coord-pill")
                ? document.activeElement.dataset.index : null;
            const allOptions = Array.from(select.options);
            const emptyOption = !select.required ? allOptions.find(opt => !opt.value) : null;
            const realOptions = allOptions.filter(opt => Boolean(opt.value));

            const presentTypes = RESOURCE_TYPE_ORDER.filter(type =>
                realOptions.some(opt => optionType(opt) === type));
            if (view.typeFilter !== "all" && !presentTypes.includes(view.typeFilter)) {
                view.typeFilter = "all";
            }

            // Build top filter bar (preserve search input node to keep typing smooth)
            view.filterStrip.replaceChildren();
            if (presentTypes.length > 1) {
                view.filterStrip.hidden = false;
                const allBtn = S.element("button", "coord-filter-chip", "全部");
                allBtn.type = "button";
                allBtn.setAttribute("aria-pressed", String(view.typeFilter === "all"));
                allBtn.addEventListener("click", () => {
                    view.typeFilter = "all";
                    renderDrawer(view);
                });
                view.filterStrip.append(allBtn);
                for (const type of presentTypes) {
                    const chip = S.element("button", "coord-filter-chip");
                    chip.type = "button";
                    chip.setAttribute("aria-pressed", String(view.typeFilter === type));
                    const dot = S.element("span", "coord-dot");
                    dot.dataset.type = type;
                    dot.setAttribute("aria-hidden", "true");
                    chip.append(dot, document.createTextNode(RESOURCE_TYPE_LABELS[type]));
                    chip.addEventListener("click", () => {
                        view.typeFilter = type;
                        renderDrawer(view);
                    });
                    view.filterStrip.append(chip);
                }
            } else {
                view.filterStrip.hidden = true;
            }
            if (view.searchInput.value !== view.query) {
                view.searchInput.value = view.query;
            }
            view.drawerBar.hidden = realOptions.length === 0 && !view.query;

            // Compute multi-select order map
            const orderedSelected = Array.from(select.selectedOptions)
                .filter(opt => Boolean(opt.value))
                .sort((a, b) => Number(a.dataset.selectionOrder || 0)
                    - Number(b.dataset.selectionOrder || 0));
            const orderMap = new Map(orderedSelected.map((opt, idx) => [opt.value, idx + 1]));

            const query = view.query.trim().toLowerCase();
            const groups = new Map();
            view.choices = [];

            const pickOption = (option, index) => {
                if (select.multiple) option.selected = !option.selected;
                else select.value = option.value;
                select.dispatchEvent(new Event("input", {bubbles: true}));
                select.dispatchEvent(new Event("change", {bubbles: true}));
                sync(view);
                if (!select.multiple) {
                    close(true);
                } else {
                    view.choices.find(item => item.dataset.index === String(index))?.focus();
                }
            };

            const makePill = (option, index, isNone = false) => {
                const pill = S.element("button", isNone ? "coord-pill is-none" : "coord-pill");
                pill.type = "button";
                pill.setAttribute("role", "option");
                pill.setAttribute("aria-selected", String(option.selected));
                pill.dataset.index = String(index);
                pill.disabled = option.disabled || option.parentElement?.disabled === true;
                if (isNone) {
                    pill.append(S.element("span", "coord-pill-name", option.textContent || "不启用"));
                } else {
                    const type = optionType(option);
                    if (type) {
                        const dot = S.element("span", "coord-dot");
                        dot.dataset.type = type;
                        dot.setAttribute("aria-hidden", "true");
                        pill.append(dot);
                    }
                    pill.append(S.element("span", "coord-pill-name", cleanOptionLabel(option)));
                    const meta = optionMeta(option);
                    if (meta) pill.append(S.element("span", "coord-pill-meta", meta));
                    if (select.multiple && option.selected && orderMap.has(option.value)) {
                        pill.append(S.element("span", "coord-pill-order", String(orderMap.get(option.value))));
                    }
                }
                pill.addEventListener("click", () => pickOption(option, index));
                if (!pill.disabled) view.choices.push(pill);
                return pill;
            };

            const sections = [];
            if (emptyOption && !query && view.typeFilter === "all") {
                const emptyIdx = allOptions.indexOf(emptyOption);
                const noneCloud = S.element("div", "coord-pill-cloud coord-none-cloud");
                noneCloud.append(makePill(emptyOption, emptyIdx, true));
                sections.push(noneCloud);
            }

            for (const [index, option] of allOptions.entries()) {
                if (!option.value) continue;
                const type = optionType(option);
                if (view.typeFilter !== "all" && type !== view.typeFilter) continue;
                const label = cleanOptionLabel(option);
                const folder = optionFolder(option);
                const meta = optionMeta(option);
                if (query) {
                    const haystack = `${label} ${option.textContent || ""} ${folder} ${meta} ${RESOURCE_TYPE_LABELS[type] || ""}`
                        .toLowerCase();
                    if (!haystack.includes(query)) continue;
                }
                if (!groups.has(folder)) groups.set(folder, []);
                groups.get(folder).push({option, index});
            }

            const folderKeys = Array.from(groups.keys());
            folderKeys.sort((a, b) => {
                if (a === "整夹快捷选") return -1;
                if (b === "整夹快捷选") return 1;
                if (a === "未分组") return 1;
                if (b === "未分组") return -1;
                return 0;
            });

            const showGroupHeadings = folderKeys.length > 1
                || (folderKeys.length === 1 && folderKeys[0] !== "未分组");
            for (const folderName of folderKeys) {
                const groupWrap = S.element("div", "coord-pill-group");
                if (showGroupHeadings) {
                    groupWrap.append(S.element("div", "coord-group-heading", folderName));
                }
                const cloud = S.element("div", "coord-pill-cloud");
                for (const {option, index} of groups.get(folderName)) {
                    cloud.append(makePill(option, index, false));
                }
                groupWrap.append(cloud);
                sections.push(groupWrap);
            }

            if (!sections.length) {
                const emptyMsg = query
                    ? "没有找到匹配的坐标，换个关键词试试。"
                    : (select.dataset.emptyMessage || "暂无可选项，请先到坐标页配置。");
                sections.push(S.element("p", "task-select-empty", emptyMsg));
            }
            const prevScrollTop = view.drawerGroups.scrollTop || 0;
            view.drawerGroups.replaceChildren(...sections);
            if (prevScrollTop > 0) view.drawerGroups.scrollTop = prevScrollTop;

            if (select.multiple) {
                view.drawerGroups.setAttribute("aria-multiselectable", "true");
            } else {
                view.drawerGroups.removeAttribute("aria-multiselectable");
            }

            if (select.multiple && orderedSelected.length > 0) {
                view.drawerStatus.textContent = "顺序："
                    + orderedSelected.map(cleanOptionLabel).join(" → ");
            } else {
                view.drawerStatus.textContent = "点选胶囊立即生效";
            }

            if (focusedIndex !== null) {
                view.choices.find(item => item.dataset.index === focusedIndex)?.focus();
            }
        }

        /** @param {object} view @param {boolean} [focus] @returns {void} */
        function open(view, focus = false) {
            if (!active || view.trigger.disabled) return;
            close();
            opened = view;
            const picker = isResourcePicker(view.select);
            if (picker) {
                placeDrawer(view);
                view.query = "";
                view.typeFilter = "all";
                renderDrawer(view);
                view.trigger.setAttribute("aria-expanded", "true");
                view.drawer.hidden = false;
                view.drawer.inert = false;
                view.anchor?.classList?.add("is-coord-drawer-open");
                if (!window.matchMedia("(prefers-reduced-motion: reduce)").matches && view.drawer.animate) {
                    view.animation = view.drawer.animate([
                        {opacity: 0, transform: "translateY(-3px)"},
                        {opacity: 1, transform: "none"}
                    ], {duration: 150, easing: "ease-out"});
                }
                if (focus) {
                    (view.choices.find(item => item.getAttribute("aria-selected") === "true")
                        || view.choices[0])?.focus();
                }
                return;
            }
            renderOptions(view);
            const {trigger, menu, choices} = view;
            trigger.setAttribute("aria-expanded", "true");
            menu.hidden = false;
            const bounds = trigger.getBoundingClientRect();
            const width = Math.min(Math.max(bounds.width, 280), window.innerWidth - 32);
            const below = window.innerHeight - bounds.bottom - 12;
            const above = bounds.top - 12;
            menu.style.width = `${width}px`;
            const upwards = below < Math.min(menu.scrollHeight, 320) && above > below;
            menu.style.maxHeight = `${Math.max(0, Math.min(360, upwards ? above : below))}px`;
            menu.style.left = `${Math.max(16, Math.min(bounds.right - width,
                window.innerWidth - width - 16))}px`;
            menu.style.top = upwards ? "auto" : `${bounds.bottom + 6}px`;
            menu.style.bottom = upwards ? `${window.innerHeight - bounds.top + 6}px` : "auto";
            menu.dataset.placement = upwards ? "above" : "below";
            if (!window.matchMedia("(prefers-reduced-motion: reduce)").matches) {
                view.animation = menu.animate([
                    {opacity: 0, transform: `translateY(${upwards ? 2 : -2}px)`},
                    {opacity: 1, transform: "none"}
                ], {duration: 150, easing: "ease-out"});
            }
            if (focus) {
                (choices.find(item => item.getAttribute("aria-selected") === "true")
                    || choices[0])?.focus();
            }
        }

        /** @param {HTMLSelectElement} select @returns {object} */
        function mount(select) {
            const id = `task-select-${++nextId}`;
            const row = select.closest(".move-field");
            if (row?.tagName === "LABEL") {
                const replacement = document.createElement("div");
                for (const attribute of Array.from(row.attributes)) {
                    if (attribute.name !== "for") {
                        replacement.setAttribute(attribute.name, attribute.value);
                    }
                }
                replacement.append(...row.childNodes);
                row.replaceWith(replacement);
            }
            const wrap = S.element("span", "task-select-wrap");
            select.before(wrap);
            const trigger = S.element("button", "task-select-trigger");
            trigger.id = id;
            trigger.type = "button";
            trigger.setAttribute("aria-haspopup", "listbox");
            trigger.setAttribute("aria-expanded", "false");
            trigger.setAttribute("aria-controls", `${id}-menu`);
            const description = select.getAttribute("aria-describedby");
            if (description) trigger.setAttribute("aria-describedby", description);
            const label = (select.id && document.querySelector(`label[for="${select.id}"]`))
                || wrap.parentElement.querySelector("span");
            if (label) {
                label.id ||= `${id}-label`;
                select.setAttribute("aria-labelledby", label.id);
                trigger.setAttribute("aria-labelledby", `${label.id} ${id}-value`);
            } else {
                trigger.setAttribute("aria-label", select.getAttribute("aria-label") || "选择设置");
            }
            const current = S.element("span", "task-select-current");
            current.id = `${id}-value`;
            const arrow = S.element("span", "task-select-arrow");
            arrow.setAttribute("aria-hidden", "true");
            trigger.append(current, arrow);
            wrap.append(select, trigger);

            // Standard floating menu (non-coordinate selects)
            const menu = S.element("div", "task-select-menu");
            menu.id = `${id}-menu`;
            menu.hidden = true;
            menu.setAttribute("role", "listbox");
            menu.setAttribute("aria-label", label?.textContent || "设置选项");
            if (select.multiple) menu.setAttribute("aria-multiselectable", "true");
            document.body.append(menu);

            // Style F inline pill drawer (coordinate/resource selects)
            const drawer = S.element("div", "coord-inline-drawer");
            drawer.id = `${id}-drawer`;
            drawer.hidden = true;
            drawer.inert = true;
            const drawerBar = S.element("div", "coord-drawer-bar");
            const filterStrip = S.element("div", "coord-filter-strip");
            const searchInput = document.createElement("input");
            searchInput.type = "search";
            searchInput.className = "coord-drawer-search";
            searchInput.placeholder = "筛选坐标…";
            searchInput.setAttribute("aria-label", "筛选坐标");
            searchInput.autocomplete = "off";
            searchInput.spellcheck = false;
            drawerBar.append(filterStrip, searchInput);

            const drawerGroups = S.element("div", "coord-drawer-groups");
            drawerGroups.setAttribute("role", "listbox");
            drawerGroups.setAttribute("aria-label", label?.textContent || "坐标选项");

            const drawerFoot = S.element("div", "coord-drawer-foot");
            const drawerStatus = S.element("span", "coord-drawer-status", "点选胶囊立即生效");
            const drawerClose = S.element("button", "coord-drawer-close", "收起");
            drawerClose.type = "button";
            drawerFoot.append(drawerStatus, drawerClose);
            drawer.append(drawerBar, drawerGroups, drawerFoot);

            const view = {
                select, wrap, trigger, current, menu, drawer,
                drawerBar, filterStrip, searchInput, drawerGroups, drawerStatus,
                anchor: null, choices: [], query: "", typeFilter: "all"
            };

            searchInput.addEventListener("input", event => {
                event.stopPropagation();
                view.query = searchInput.value;
                renderDrawer(view);
            });
            searchInput.addEventListener("change", event => {
                event.stopPropagation();
            });
            drawerClose.addEventListener("click", () => close(true));

            const handleListKeydown = event => {
                if (event.key === "Escape") {
                    event.preventDefault();
                    close(true);
                    return;
                }
                if (event.target === searchInput) {
                    if (event.key === "ArrowDown" && view.choices.length) {
                        event.preventDefault();
                        view.choices[0].focus();
                    }
                    return;
                }
                if (event.key === "Tab" && !isResourcePicker(select)) {
                    close(true);
                    return;
                }
                if (!["ArrowDown", "ArrowUp", "ArrowLeft", "ArrowRight", "Home", "End"].includes(event.key)) {
                    return;
                }
                event.preventDefault();
                const choices = view.choices;
                if (!choices.length) return;
                let index = choices.indexOf(document.activeElement);
                if (event.key === "Home") index = 0;
                else if (event.key === "End") index = choices.length - 1;
                else if (event.key === "ArrowDown" || event.key === "ArrowRight") {
                    index = (index + 1) % choices.length;
                } else if (event.key === "ArrowUp" || event.key === "ArrowLeft") {
                    index = (index - 1 + choices.length) % choices.length;
                }
                choices[index].focus();
            };

            trigger.addEventListener("click", () => {
                if (opened === view) close();
                else open(view);
            });
            trigger.addEventListener("keydown", event => {
                if (!["ArrowDown", "ArrowUp"].includes(event.key)) return;
                event.preventDefault();
                open(view, true);
            });
            menu.addEventListener("keydown", handleListKeydown);
            drawer.addEventListener("keydown", handleListKeydown);
            select.addEventListener("change", () => sync(view));
            view.observer = new MutationObserver(() => sync(view));
            S.onLeave?.(() => {
                view.observer.disconnect();
                menu.remove();
                drawer.remove();
            });
            view.observer.observe(select, {
                childList: true, subtree: true, attributes: true,
                attributeFilter: ["disabled", "label", "selected", "data-selection-order",
                    "data-resource-picker", "data-clean-label", "data-resource-type",
                    "data-resource-folder", "data-resource-meta"]
            });
            return view;
        }

        document.addEventListener("pointerdown", event => {
            if (!opened) return;
            if (opened.menu.contains(event.target) || opened.drawer.contains(event.target)
                || opened.trigger.contains(event.target)) return;
            close();
        }, window.Stowling?.pageEvents);
        document.addEventListener("keydown", event => {
            if (opened && event.key === "Escape") {
                event.preventDefault();
                close(true);
            }
        }, window.Stowling?.pageEvents);
        document.addEventListener("scroll", event => {
            if (!opened || isResourcePicker(opened.select)) return;
            if (opened.menu.contains(event.target)) return;
            if (event.target instanceof Element
                && window.getComputedStyle(event.target).overflowY === "hidden") return;
            close(true);
        }, {...window.Stowling?.pageEvents, capture: true});
        window.addEventListener("resize", () => {
            if (opened && !isResourcePicker(opened.select)) close(true);
        }, window.Stowling?.pageEvents);

        /** @param {boolean} enabled @returns {void} */
        function refresh(enabled) {
            active = enabled;
            for (const [select, view] of views) {
                if (root.contains(select)) continue;
                if (opened === view) close();
                view.observer.disconnect();
                view.menu.remove();
                view.drawer.remove();
                views.delete(select);
            }
            for (const select of root.querySelectorAll("select")) {
                if (active && !views.has(select)) views.set(select, mount(select));
            }
            for (const view of views.values()) sync(view);
        }

        return {refresh};
    }

    window.StowlingTaskSelect = Object.freeze({create});
})();
