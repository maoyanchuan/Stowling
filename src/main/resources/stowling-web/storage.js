(() => {
    "use strict";
    const S = window.Stowling;
    const Model = globalThis.StowlingWarehouseModel;
    const PAGE_SIZE = 50;
    const area = document.querySelector("#inventory-area");
    const query = document.querySelector("#inventory-query");
    const list = document.querySelector("#inventory-list");
    const metrics = document.querySelector("#inventory-metrics");
    const message = document.querySelector("#storage-message");
    const refresh = document.querySelector("#refresh-storage-button");
    const previous = document.querySelector("#inventory-previous");
    const next = document.querySelector("#inventory-next");
    const pageLabel = document.querySelector("#inventory-page");
    let snapshot = {containers: [], areas: []};
    let partitions = new WeakMap();
    let page = 0;
    let busy = false;
    let refreshPending = false;
    let generation = 0;
    let timer = 0;
    const observer = typeof IntersectionObserver === "function"
        ? new IntersectionObserver(entries => {
            for (const {target, isIntersecting} of entries) {
                if (!isIntersecting) continue;
                observer.unobserve(target);
                target.loadIcon();
            }
        }) : null;
    S.onLeave?.(() => {
        generation++;
        observer?.disconnect();
        window.clearTimeout(timer);
    });

    function view(key = "") {
        return ["inventory", area.value || "", query.value || "", page, key].map(encodeURIComponent).join(":");
    }
    const expandedKeys = new Set();
    let syncHandle = null;
    document.addEventListener?.("visibilitychange", () => {
        if (refreshPending && document.visibilityState === "visible") void load({background: true});
    }, S.pageEvents);

    /** @param {{force?: boolean, background?: boolean}} [options] @returns {Promise<void>} */
    async function load(options = {}) {
        const force = options?.force === true;
        const background = options?.background === true;
        if (!S.isConnected()) return;
        if (background && busy) {
            refreshPending = true;
            return;
        }
        refreshPending = false;
        const id = ++generation;
        const selection = view();
        busy = true;
        if (!background) {
            refresh.disabled = true;
            message.textContent = "正在读取 Chest Tracker 记录…";
        }
        try {
            const path = force ? "/v1/warehouse-inventory?force=true" : "/v1/warehouse-inventory";
            const response = await S.request(path, {view: selection});
            if (id !== generation) return;
            snapshot = response;
            if (Array.isArray(response.rows) && selection === "inventory:::0:") {
                S.previews?.set("storage", response);
            }
            const selectedArea = area.value;
            area.replaceChildren(new Option("整个仓库", ""));
            snapshot.areas.forEach(value => area.append(new Option(value.name, value.id)));
            area.value = snapshot.areas.some(value => value.id === selectedArea) ? selectedArea : "";
            message.classList.remove("error");
            message.textContent =
                snapshot.message + " · 页面读取：" + S.formatDate(snapshot.readAt);
            render();
        } catch (error) {
            if (id !== generation) return;
            message.classList.add("error");
            message.textContent = "库存读取失败；当前列表保留上次成功读取的数据。";
            if (!background) {
                S.handleError(error, "读取库存失败");
            }
        } finally {
            if (id === generation) {
                busy = false;
                refresh.disabled = false;
                if (refreshPending && document.visibilityState !== "hidden") void load({background: true});
            }
        }
    }

    /** @returns {void} */
    function render() {
        observer?.disconnect();
        const paged = Array.isArray(snapshot.rows);
        const containers = paged ? [] : Model.containers(snapshot, {areaId: area.value});
        const rows = paged ? snapshot.rows : Model.aggregate(containers, query.value);
        const count = paged ? snapshot.count : rows.length;
        const containerCount = paged ? snapshot.containerCount : containers.length;
        if (paged) page = snapshot.page;
        metrics.replaceChildren();
        const full = snapshot.full ?? containers.reduce((sum, value) => sum + value.fullBoxes, 0);
        const partial = snapshot.partial ?? containers.reduce((sum, value) => sum + value.partialBoxes, 0);
        const empty = snapshot.empty ?? containers.reduce((sum, value) => sum + value.emptyBoxes, 0);
        for (const [label, value] of [["物品条目", count], ["已记录容器", containerCount],
                ["满盒", full], ["未满盒", partial], ["空盒", empty]]) {
            const metric = S.element("div", "metric");
            metric.append(S.element("span", "muted compact-help", label),
                S.element("strong", "", String(value)));
            metrics.append(metric);
        }
        const pages = Math.max(1, Math.ceil(count / PAGE_SIZE));
        page = Math.min(page, pages - 1);
        previous.disabled = page === 0;
        next.disabled = page === pages - 1;
        pageLabel.textContent = `第 ${page + 1} / ${pages} 页 · ${count} 条`;
        list.replaceChildren();
        if (rows.length === 0) {
            list.append(S.emptyState(snapshot.state !== "READY" ? snapshot.message
                : containerCount === 0 ? "尚无容器记录，请先在游戏中打开仓库箱子。"
                    : "当前范围或搜索条件下没有物品。"));
            return;
        }
        for (const item of paged ? rows : rows.slice(page * PAGE_SIZE, (page + 1) * PAGE_SIZE)) {
            const card = document.createElement("details");
            card.className = "warehouse-item";
            card.open = expandedKeys.has(item.key);
            const summary = document.createElement("summary");
            const heading = S.element("div", "warehouse-item-heading");
            const title = S.element("div", "warehouse-item-name");
            title.append(S.element("strong", "", item.name),
                S.element("small", "muted", item.itemId));
            heading.append(itemIcon(item), title);
            summary.append(heading, numberCell("总数量", item.total), numberCell("散装", item.loose),
                numberCell("盒子数量", item.boxCount), numberCell("存放容器", item.locationCount ?? item.locations.length));
            const locations = S.element("div", "warehouse-locations");
            let loaded = false;
            const showLocations = async () => {
                if (loaded) return;
                loaded = true;
                try {
                    let details = {locations: item.locations, areas: snapshot.areas};
                    if (paged) {
                        locations.textContent = "正在读取存放位置…";
                        details = await S.request("/v1/warehouse-inventory", {view: view(item.key)});
                        if (!card.isConnected) return;
                        locations.textContent = details.locations.length ? "" : "位置已变化，请刷新库存。";
                    }
                    renderLocations(locations, details);
                } catch {
                    loaded = false;
                    locations.textContent = "读取失败，请收起后重新展开。";
                }
            };
            card.addEventListener("toggle", () => {
                if (card.open) {
                    expandedKeys.add(item.key);
                    void showLocations();
                } else expandedKeys.delete(item.key);
            });
            if (!paged || card.open) void showLocations();
            card.append(summary, locations);
            list.append(card);
        }
    }

    function renderLocations(locations, details) {
        for (const location of details.locations) {
            const container = location.container;
            const position = container.positions[0];
            const row = S.element("div", "warehouse-location");
            if (!location.partition && !partitions.has(container)) {
                partitions.set(container, Model.partition(container, details.areas, area.value));
            }
            const partition = S.element("strong", "", location.partition ?? partitions.get(container));
            partition.title = container.name;
            row.append(partition,
                S.element("span", "", `${position.x}, ${position.y}, ${position.z}`),
                S.element("span", "", `散装 ${format(location.loose)}`),
                S.element("span", "", `盒子数量 ${format(location.boxCount)}`),
                S.element("span", "muted compact-help", "记录时间 "
                    + (container.recordedAt ? S.formatDate(container.recordedAt) : "未知")));
            locations.append(row);
        }
    }

    /** @param {{name: string, itemId: string, icon?: string}} item @returns {HTMLElement} */
    function itemIcon(item) {
        const icon = S.element("span", "warehouse-item-icon");
        const image = S.element("img");
        const initials = Array.from(item.name).slice(0, 2).join("");
        const fallback = S.element("span", "", initials);
        icon.setAttribute("aria-hidden", "true");
        image.alt = "";
        image.hidden = true;
        icon.append(image, fallback);
        icon.loadIcon = () => S.itemIcon(item.icon || item.itemId).then(source => {
            if (!source) return;
            image.src = source;
            image.hidden = false;
            fallback.hidden = true;
        });
        if (observer) observer.observe(icon);
        else void icon.loadIcon();
        return icon;
    }

    /** @param {string} label @param {number} value @returns {HTMLElement} */
    function numberCell(label, value) {
        const cell = S.element("div", "warehouse-number");
        cell.append(S.element("small", "muted compact-help", label),
            S.element("strong", "", format(value)));
        return cell;
    }

    /** @param {number} value @returns {string} */
    function format(value) {
        return Number(value).toLocaleString("zh-CN");
    }

    function changePage(value, delay = 0) {
        page = Math.max(0, value);
        if (!Array.isArray(snapshot.rows) && !busy) {
            render();
            return;
        }
        generation++;
        window.clearTimeout(timer);
        if (delay) timer = window.setTimeout(() => void load(), delay);
        else void load();
    }

    area.addEventListener("change", () => {partitions = new WeakMap(); changePage(0);});
    query.addEventListener("input", () => changePage(0, 250));
    previous.addEventListener("click", () => changePage(page - 1));
    next.addEventListener("click", () => changePage(page + 1));
    refresh.addEventListener("click", () => {
        syncHandle?.cancelPending();
        void load({force: true});
    });
    if (typeof S.watchSync === "function") {
        syncHandle = S.watchSync({
            domains: ["warehouse"],
            busyIntervalMs: 2500,
            idleIntervalMs: 8000,
            debounceMs: 2500,
            onChange: () => load({background: true})
        });
    } else {
        window.setInterval(() => {
            if (document.visibilityState === "visible") void load({background: true});
        }, 15000);
    }
    S.onConnected(() => {
        const preview = S.previews?.get("storage");
        if (preview) {
            snapshot = preview;
            message.textContent = "正在更新，暂时显示上次库存…";
            render();
        }
        return load({background: !!preview});
    });
    S.mountPage("storage");
})();
