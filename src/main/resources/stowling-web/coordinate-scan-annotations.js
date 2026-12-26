(() => {
    "use strict";

    const titles = {marker: "识别区", storage: "储存区", station: "站位"};
    const unit = 26;

    /** @param {string} tag @param {object} attrs @returns {SVGElement} */
    function svgNode(tag, attrs) {
        const node = document.createElementNS("http://www.w3.org/2000/svg", tag);
        for (const [key, value] of Object.entries(attrs)) node.setAttribute(key, value);
        return node;
    }

    /** @param {string} tag @param {string} text @returns {HTMLElement} */
    function html(tag, text = "") {
        const node = document.createElement(tag);
        node.textContent = text;
        if (tag === "button") node.type = "button";
        return node;
    }

    /** @param {object} point @returns {string} */
    function pointKey({standingId, position: {x, y, z}}) {
        return JSON.stringify([standingId, x, y, z]);
    }

    /** @param {HTMLElement} root @param {Function} read @param {Function} write
     * @param {() => object[]} readUnassigned @param {Function} validStations
     * @param {(point: object) => object} worldPoint
     * @param {Function} recommend @param {Function} applyRecommendations @param {Function} showPlane
     * @param {Function} toRegion
     * @param {object} [boxAccess]
     * @returns {object} */
    function create(root, read, write, readUnassigned, validStations, worldPoint,
            recommend, applyRecommendations, showPlane, toRegion, boxAccess = null,
            stationAutoAccess = null) {
        const figure = root.querySelector(".classic-slice");
        const svg = figure.querySelector(".classic-board svg");
        const palette = figure.querySelector(".classic-palette");
        const side = figure.querySelector(".area-sidebar");
        const inspector = figure.querySelector(".station-inspector");
        const toolbar = figure.querySelector(".area-toolbar");
        const footer = figure.querySelector(".classic-footer");
        const bottomHost = figure.querySelector(".classic-bottom-bar") || figure;
        const modes = figure.querySelectorAll("[data-canvas-mode]");
        const layer = svgNode("g", {class: "area-layer"});
        const surface = svgNode("rect", {fill: "transparent", width: "100%", height: "100%"});
        layer.append(surface);
        const shapes = svgNode("g", {});
        layer.append(shapes);
        const status = html("p");
        status.className = "area-help";
        status.setAttribute("role", "status");
        bottomHost.append(status);
        let mode = "blocks";
        let showOthers = false;
        let placing = false;
        const target = svgNode("rect", {class: "station-target", width: unit, height: unit,
            visibility: "hidden", "pointer-events": "none"});
        layer.append(target);
        let locked = true;
        let region = null;
        let groupId = "";
        let stationKey = "";
        let focusedGroup = "";
        let stationOrder = [];
        let tool = "marker";
        let gesture = null;
        let typingName = false;
        let edgeNotes = new Map();

        /** @param {object[]} groups @returns {Map<string, object>} */
        function stations(groups) {
            const points = new Map();
            for (const group of groups) {
                for (const point of group.standingPlan?.points || []) {
                    const key = pointKey(point);
                    if (!points.has(key)) points.set(key, {point, ids: new Set()});
                    points.get(key).ids.add(group.id);
                }
            }
            for (const point of readUnassigned()) {
                points.set(pointKey(point), {point, ids: new Set()});
            }
            // Keep the editor's numbering when a point changes groups or becomes unassigned.
            const order = new Set(stationOrder.filter(key => points.has(key)));
            for (const key of points.keys()) order.add(key);
            stationOrder = [...order];
            return new Map(stationOrder.map(key => [key, points.get(key)]));
        }

        /** @param {string} label @param {Function} action @param {boolean} active
         * @returns {HTMLButtonElement} */
        function button(label, action, active = false) {
            const node = html("button", label);
            node.setAttribute("aria-pressed", String(active));
            node.disabled = locked;
            node.dataset.focusKey = label;
            node.addEventListener("click", action);
            return node;
        }

        /** @returns {object} */
        function origin() {
            return {x: Math.min(region.first.x, region.second.x),
                y: Math.max(region.first.y, region.second.y),
                z: Math.min(region.first.z, region.second.z)};
        }

        /** @param {PointerEvent} event @returns {object} */
        function location(event) {
            const pt = new DOMPoint(event.clientX, event.clientY)
                .matrixTransform(svg.getScreenCTM().inverse());
            const base = origin();
            return {x: base.x, y: base.y - Math.floor(pt.y / unit),
                z: base.z + Math.floor(pt.x / unit)};
        }

        /** @param {object} a @param {object} b @param {object|null} old @returns {object} */
        function box(a, b, old) {
            return {first: {x: old?.first.x ?? a.x, y: Math.min(a.y, b.y), z: Math.min(a.z, b.z)},
                second: {x: old?.second.x ?? b.x, y: Math.max(a.y, b.y), z: Math.max(a.z, b.z)}};
        }

        /** @param {object} group @param {string} kind @param {object} area
         * @param {boolean} highlighted @param {number} groupNumber @returns {void} */
        function drawBox(group, kind, area, highlighted, groupNumber) {
            if (!area) return;
            const base = origin();
            if (base.x < Math.min(area.first.x, area.second.x)
                    || base.x > Math.max(area.first.x, area.second.x)) return;
            const x = (Math.min(area.first.z, area.second.z) - base.z) * unit;
            const y = (base.y - Math.max(area.first.y, area.second.y)) * unit;
            const w = (Math.abs(area.second.z - area.first.z) + 1) * unit;
            const h = (Math.abs(area.second.y - area.first.y) + 1) * unit;
            const current = mode === "areas" && groupId === group.id && kind === tool;
            const g = svgNode("g", {"data-area": kind, "data-group": group.id,
                class: highlighted ? "active" : "muted"});
            const rect = svgNode("rect", {x: x + 1, y: y + 1, width: w - 2, height: h - 2, rx: 3});
            g.append(rect);
            if (highlighted) {
                const badgeText = groupNumber
                    ? groupNumber + (kind === "marker" ? "识" : "储")
                    : (kind === "marker" ? "识" : "储");
                const pillW = Math.max(15, badgeText.length * 7.5 + 4);
                const pillH = 11;
                const pillX = x + 2.5;
                const pillY = kind === "marker" ? Math.max(y + 2, y + h - pillH - 2) : y + 2;
                g.append(svgNode("rect", {
                    class: "area-badge-bg",
                    x: pillX, y: pillY, width: pillW, height: pillH, rx: 2.8,
                    "pointer-events": "none"
                }));
                const label = svgNode("text", {
                    class: "area-badge-text",
                    x: pillX + pillW / 2, y: pillY + 8.3,
                    "text-anchor": "middle", "pointer-events": "none"
                });
                label.textContent = badgeText;
                g.append(label);
            }
            if (current) {
                rect.dataset.action = "move";
                for (const [corner, cx, cy] of [["nw", x, y], ["ne", x + w, y],
                    ["sw", x, y + h], ["se", x + w, y + h]]) {
                    g.append(svgNode("rect", {class: "area-handle", "data-corner": corner,
                        x: cx - 3.5, y: cy - 3.5, width: 7, height: 7, rx: 2}));
                }
                shapes.append(g);
            } else {
                shapes.prepend(g);
            }
        }

        /** @param {object[]} groups @returns {void} */
        function draw(groups) {
            shapes.replaceChildren();
            const points = stations(groups);
            const selected = mode === "stations" ? points.get(stationKey) : null;
            for (const [i, group] of groups.entries()) {
                const highlight = mode === "stations"
                    ? selected?.ids.has(group.id) && (!focusedGroup || focusedGroup === group.id)
                    : mode === "box" ? false : group.id === groupId;
                if (!highlight && (mode === "stations" || mode === "box" || !showOthers)) continue;
                const point = mode !== "stations" ? null
                    : group.standingPlan?.points?.find(p => pointKey(p) === stationKey);
                for (const kind of ["marker", "storage"]) {
                    let area = gesture && group.id === groupId && kind === tool
                        ? gesture.result : group[kind + "Region"];
                    if (point?.[kind + "Area"] && point.subregionsEnabled !== false) area = toRegion(point[kind + "Area"]);
                    drawBox(group, kind, area, highlight, mode === "stations" ? i + 1 : 0);
                }
            }
            const base = origin();
            const boxState = boxAccess?.get?.();
            if (boxState?.enabled && boxState.position) {
                const vp = worldPoint(boxState.position);
                if (vp.x === base.x && Number.isInteger(vp.y) && Number.isInteger(vp.z)) {
                    const bx = (vp.z - base.z) * unit;
                    const by = (base.y - vp.y) * unit;
                    const cls = "box-placement-marker"
                        + (mode === "box" ? " is-active" : "")
                        + (boxState.warning ? " is-warning" : "");
                    const bg = svgNode("g", {class: cls, "data-box-marker": "true",
                        transform: `translate(${bx} ${by})`});
                    bg.append(svgNode("rect", {x: 2, y: 2, width: unit - 4, height: unit - 4, rx: 5}));
                    const text = svgNode("text", {x: unit / 2, y: unit / 2 + 4,
                        "text-anchor": "middle", "pointer-events": "none"});
                    text.textContent = "盒";
                    bg.append(text);
                    shapes.append(bg);
                }
            }
            if (mode !== "stations") return;
            let stationNumber = 0;
            for (const [key, station] of points) {
                stationNumber++;
                const p = station.point.position;
                if (p.x !== base.x || !Number.isInteger(p.y) || !Number.isInteger(p.z)) continue;
                const x = (p.z - base.z) * unit + 13;
                const y = (base.y - p.y) * unit + unit / 2;
                const picked = stationKey === key;
                const g = svgNode("g", {"data-station": key,
                    class: picked ? "active" : "available",
                    transform: `translate(${x} ${y})`});
                g.append(svgNode("circle", {class: "station-dot", r: 9.5}));
                const badge = svgNode("text", {class: "station-index", x: 0, y: 3.5,
                    "text-anchor": "middle", "pointer-events": "none"});
                badge.textContent = String(stationNumber);
                g.append(badge);
                shapes.append(g);
            }
        }

        /** @returns {void} */
        function refresh() {
            if (mode === "blocks" || !region) return;
            const groups = read();
            const points = stations(groups);
            const group = groups.find(g => g.id === groupId) || groups[0];
            groupId = group?.id || "";
            if (!points.has(stationKey)) stationKey = "";
            if (typingName && group) {
                const choice = side.querySelector(`[data-group-choice="${CSS.escape(group.id)}"]`);
                const label = choice?.querySelector(".group-label");
                if (label) label.textContent = group.name || "未命名绑定组";
                else if (choice) choice.textContent = group.name || "未命名绑定组";
                toolbar.querySelector("strong").textContent = group.name || "未命名绑定组";
                draw(groups);
                return;
            }
            const previousList = side.querySelector(".area-list");
            const scroll = previousList?.scrollTop || 0;
            const focusKey = document.activeElement?.dataset.focusKey;
            const linksScroll = (inspector || side).querySelector(".station-links")?.scrollTop || 0;
            side.replaceChildren();
            inspector?.replaceChildren();
            toolbar.replaceChildren();
            target.setAttribute("visibility", "hidden");
            bottomHost.append(status);
            if (mode === "stations") {
                renderStations(groups, points);
            } else if (mode === "box") {
                figure.dataset.hasStation = "false";
                if (inspector) inspector.hidden = true;
                renderBoxEditor();
            } else {
                figure.dataset.hasStation = "false";
                if (inspector) inspector.hidden = true;
                renderAreas(groups, group, points);
            }
            toolbar.hidden = !toolbar.childElementCount;
            const list = side.querySelector(".area-list");
            if (list) {
                list.scrollTop = scroll;
                const picked = list.querySelector('[aria-pressed="true"]');
                if (picked && (picked.offsetTop < scroll
                        || picked.offsetTop + picked.offsetHeight > scroll + list.clientHeight)) {
                    list.scrollTop = picked.offsetTop;
                }
            }
            const links = (inspector || side).querySelector(".station-links");
            if (links) links.scrollTop = linksScroll;
            if (focusKey) {
                figure.querySelector(`[data-focus-key="${CSS.escape(focusKey)}"]`)
                    ?.focus({preventScroll: true});
            }
            if (locked) status.textContent = "选区已变更，重新扫描后可标注。";
            else if (mode === "areas") {
                status.textContent = `${group?.name || ""} · 拖框绘制${titles[tool]}，拖动角点调整范围。`;
            }
            draw(groups);
        }

        /** @param {object[]} groups @param {object} group @param {Map} points @returns {void} */
        function renderAreas(groups, group, points) {
            const heading = html("strong", `绑定组（${groups.length}）`);
            const list = html("div");
            list.className = "area-list";
            const actions = html("div");
            actions.className = "area-group-actions";
            const add = button("＋ 绑定组", () => {
                const list = read();
                groupId = crypto.randomUUID();
                tool = "marker";
                list.push({id: groupId, name: "绑定组 " + (list.length + 1),
                    markerRegion: null, storageRegion: null});
                write(list);
                const name = side.querySelector(".area-group-name");
                name?.select();
            });
            side.append(heading, list, actions);
            for (const item of groups) {
                const entry = button("", () => {
                    groupId = item.id;
                    refresh();
                }, groupId === item.id);
                const dot = html("span");
                dot.className = "group-dot " + (item.markerRegion && item.storageRegion
                    ? "is-complete" : "is-incomplete");
                dot.setAttribute("aria-hidden", "true");
                const label = html("span", item.name || "未命名绑定组");
                label.className = "group-label";
                entry.append(dot, label);
                entry.dataset.focusKey = "group-" + item.id;
                entry.dataset.groupChoice = item.id;
                list.append(entry);
            }
            actions.append(add);
            const display = html("label");
            const all = html("input");
            all.type = "checkbox";
            all.checked = showOthers;
            all.dataset.focusKey = "show-others";
            // Overlay visibility is a view preference, outside the coordinate draft.
            all.addEventListener("input", event => event.stopPropagation());
            all.addEventListener("change", event => {
                event.stopPropagation();
                showOthers = all.checked;
                draw(read());
            });
            display.append(all, "显示其他组");
            const nav = html("div");
            nav.className = "area-group-nav";
            const currentIndex = groups.findIndex(g => g.id === groupId);
            const prev = button("‹", () => {
                if (groups.length < 2) return;
                groupId = groups[(currentIndex - 1 + groups.length) % groups.length].id;
                refresh();
            });
            prev.setAttribute("aria-label", "上一组");
            prev.title = "上一组";
            prev.disabled = locked || groups.length < 2;
            const next = button("›", () => {
                if (groups.length < 2) return;
                groupId = groups[(currentIndex + 1) % groups.length].id;
                refresh();
            });
            next.setAttribute("aria-label", "下一组");
            next.title = "下一组";
            next.disabled = locked || groups.length < 2;
            nav.append(prev, html("strong", group?.name || "未命名绑定组"), next);
            toolbar.append(nav);
            if (group) {
                const name = html("input");
                name.className = "area-group-name";
                name.setAttribute("aria-label", "当前绑定组名称");
                name.maxLength = 40;
                name.disabled = locked;
                name.value = group.name;
                name.addEventListener("input", () => {
                    const list = read();
                    list.find(g => g.id === groupId).name = name.value;
                    typingName = true;
                    try { write(list); } finally { typingName = false; }
                });
                name.addEventListener("keydown", e => {
                    if (e.key === "Enter") { e.preventDefault(); name.blur(); }
                });
                actions.append(name);
                const tools = html("div");
                tools.className = "area-tools";
                for (const kind of ["marker", "storage"]) {
                    const b = button(titles[kind], () => {
                        tool = kind;
                        refresh();
                    }, tool === kind);
                    b.dataset.areaTool = kind;
                    tools.append(b);
                }
                toolbar.append(tools, display);
                const remove = button("删除此组", () => {
                    const list = read().filter(g => g.id !== groupId);
                    write(list);
                });
                remove.disabled = locked || groups.length < 2
                    || Array.from(points.values()).some(s => s.ids.has(groupId));
                if (remove.disabled) remove.title = "保留至少一组，并先解除站位关联。";
                actions.append(remove);
            }
        }

        /** @param {object} point @returns {string} */
        function coordinates(point) {
            return `X ${point.x} · Y ${point.y} · Z ${point.z}`;
        }

        /** @param {object} pos @returns {boolean} */
        function inside(pos) {
            const base = origin();
            const bounds = svg.viewBox.baseVal;
            const col = pos.z - base.z;
            const row = base.y - pos.y;
            return pos.x === base.x && col >= 0 && col * unit < bounds.width
                && row >= 0 && row * unit < bounds.height;
        }

        /** @param {string} title @param {string} desc @param {Function} action
         * @returns {HTMLButtonElement} */
        function autoAction(title, desc, action) {
            const node = button(title, action);
            node.className = "station-auto-action";
            node.title = desc;
            node.setAttribute("aria-label", title);
            node.setAttribute("aria-description", desc);
            node.dataset.focusKey = "auto-" + title;
            return node;
        }

        /** @param {object[]} groups @param {Map} points @returns {void} */
        function renderStations(groups, points) {
            if (stationAutoAccess) {
                const autoState = stationAutoAccess.get?.() || {enabled: false, reach: null, pending: false};
                const autoCard = html("div");
                autoCard.className = "canvas-auto-card" + (autoState.enabled ? "" : " is-off");
                const autoTop = html("div");
                autoTop.className = "canvas-auto-card-top";
                const autoCopy = html("div");
                const autoTitle = html("strong", "按手长自动选站位");
                autoCopy.append(autoTitle);
                if (typeof autoState.reach === "number" && Number.isFinite(autoState.reach) && autoState.reach > 0) {
                    const reachPill = html("span", `手长 ${Number(autoState.reach.toFixed(2))} 格`);
                    reachPill.id = "category-scan-reach-pill";
                    reachPill.className = "coord-size-pill mono-num";
                    autoCopy.append(reachPill);
                }
                const swWrap = html("label");
                swWrap.className = "coord-switch";
                const sw = document.createElement("input");
                sw.id = "category-scan-auto-standing";
                sw.type = "checkbox";
                sw.setAttribute("role", "switch");
                sw.setAttribute("aria-label", "根据手长自动选择指定站位");
                sw.checked = Boolean(autoState.enabled);
                sw.disabled = Boolean(locked || autoState.pending);
                sw.dataset.focusKey = "station-auto-toggle";
                sw.addEventListener("change", () => {
                    stationAutoAccess.toggle?.(sw.checked);
                });
                swWrap.append(sw);
                autoTop.append(autoCopy, swWrap);
                const autoDesc = html("p", autoState.enabled
                    ? "已开启：扫描时按真实手长自动计算并合并站位，下方仍可微调。"
                    : "默认关闭；开启后扫描时自动按手长计算并合并站位。");
                autoDesc.className = "canvas-auto-card-desc";
                autoCard.append(autoTop, autoDesc);
                side.append(autoCard);
            }
            const adding = placing && !stationKey;
            const add = button(adding ? "取消添加" : "添加站位", () => {
                stationKey = "";
                focusedGroup = "";
                placing = !adding;
                refresh();
            }, adding);
            add.className = "station-add-btn";
            add.dataset.focusKey = "add-station";
            const panelHead = html("div");
            panelHead.className = "station-panel-head";
            panelHead.append(html("strong", `站位（${points.size}）`), add);
            function autoAssign(replace) {
                placing = false;
                focusedGroup = "";
                const result = recommend(replace);
                if (replace) {
                    edgeNotes = new Map(result.edgeNotes || []);
                } else if (result.edgeNotes?.size) {
                    for (const [id, note] of result.edgeNotes) edgeNotes.set(id, note);
                }
                const nextPoints = stations(read());
                if (result.firstPosition) {
                    const targetPos = worldPoint(result.firstPosition);
                    const match = [...nextPoints.entries()].find(([, s]) =>
                        samePosition(s.point.position, targetPos));
                    if (match) stationKey = match[0];
                    showPlane(result.firstPosition);
                } else {
                    refresh();
                }
                status.textContent = result.message;
            }
            const autoSection = html("div");
            autoSection.className = "station-auto-section";
            const fill = autoAction("补齐未配站位", "只给还没站位的组一键配好", () => autoAssign(false));
            const replace = autoAction("重配全部站位", "重新计算并替换全部组的站位", () => autoAssign(true));
            fill.disabled = replace.disabled = locked || !validStations();
            autoSection.append(fill, replace);
            const list = html("div");
            list.className = "area-list";
            side.append(panelHead, autoSection, list);
            let index = 0;
            for (const [key, station] of points) {
                const name = "站位 " + (++index);
                const linkedGroups = groups.filter(g => station.ids.has(g.id));
                const summaryText = linkedGroups.map(g => g.name || "未命名绑定组").join("、")
                    || "未关联绑定组";
                const b = button("", () => {
                    placing = false; focusedGroup = ""; stationKey = key;
                    showPlane(worldPoint(station.point.position));
                }, key === stationKey);
                b.className = "station-item-button";
                const head = html("span");
                head.className = "station-item-head";
                const label = html("span", name);
                label.className = "station-item-title";
                const count = html("span", linkedGroups.length ? `${linkedGroups.length} 组` : "未关联");
                count.className = "station-item-count";
                head.append(label, count);
                const summary = html("small", summaryText);
                summary.className = "station-item-groups";
                b.append(head, summary);
                b.title = `${name}：${summaryText}`;
                b.setAttribute("aria-label", name);
                b.setAttribute("aria-description", summaryText);
                b.dataset.focusKey = "station-" + key;
                list.append(b);
            }
            const chosen = points.get(stationKey);
            const linked = groups.filter(g => chosen?.ids.has(g.id));
            if (!linked.some(g => g.id === focusedGroup)) focusedGroup = "";
            figure.dataset.hasStation = String(Boolean(chosen));
            if (inspector) inspector.hidden = !chosen;
            if (chosen) {
                const number = stationOrder.indexOf(stationKey) + 1;
                const keys = [...points.keys()];
                const summaryText = `站位 ${number}${keys.length > 1 ? ` / ${keys.length}` : ""}`
                    + ` · ${linked.length ? "关联 " + linked.length + " 组" : "未关联绑定组"}`;
                if (keys.length > 1) {
                    const nav = html("div");
                    nav.className = "area-group-nav";
                    const selectByOffset = delta => {
                        const nextKey = keys[(number - 1 + delta + keys.length) % keys.length];
                        const nextStation = points.get(nextKey);
                        placing = false;
                        focusedGroup = "";
                        stationKey = nextKey;
                        showPlane(worldPoint(nextStation.point.position));
                    };
                    const prev = button("‹", () => selectByOffset(-1));
                    prev.setAttribute("aria-label", "上一个站位");
                    prev.title = "上一个站位";
                    prev.dataset.focusKey = "station-prev";
                    const next = button("›", () => selectByOffset(1));
                    next.setAttribute("aria-label", "下一个站位");
                    next.title = "下一个站位";
                    next.dataset.focusKey = "station-next";
                    nav.append(prev, html("strong", summaryText), next);
                    toolbar.append(nav);
                } else {
                    toolbar.append(html("strong", summaryText));
                }
                if (linked.length > 1) {
                    const all = button("显示全部", () => { focusedGroup = ""; refresh(); }, !focusedGroup);
                    toolbar.append(all);
                }
                for (const [i, group] of groups.entries()) {
                    if (!chosen.ids.has(group.id)) continue;
                    const label = `${i + 1} · ${group.name || "未命名绑定组"}`;
                    toolbar.append(linked.length > 1 ? button(label, () => {
                        focusedGroup = group.id; refresh();
                    }, focusedGroup === group.id) : html("span", label));
                }
                if (linked.length) {
                    const legend = html("small", "虚线「识」识别区　实线「储」储存区");
                    legend.className = "station-area-legend";
                    toolbar.append(legend);
                }
            }
            if (chosen) {
                const detailHost = inspector || side;
                const pos = chosen.point.position;
                const readout = html("output", coordinates(worldPoint(pos)));
                readout.className = "station-position";
                readout.setAttribute("aria-label", "脚下方块坐标");
                const move = button(placing ? "取消移动" : "移动站位", () => {
                    placing = !placing; refresh();
                }, placing);
                move.className = "station-move-btn";
                move.dataset.focusKey = "move-station";
                const number = stationOrder.indexOf(stationKey) + 1;
                const detailHead = html("div");
                detailHead.className = "station-inspector-head";
                detailHead.append(html("strong", `正在编辑：站位 ${number}`));
                const coordCard = html("div");
                coordCard.className = "station-coord-card";
                coordCard.append(html("span", "脚下方块坐标"), readout);
                detailHost.append(detailHead, coordCard);
                const activeEdge = linked.filter(g => (!focusedGroup || g.id === focusedGroup)
                    && edgeNotes.has(g.id));
                if (activeEdge.length) {
                    const note = html("p");
                    note.className = "station-edge-note";
                    note.textContent = "提示：本站位位于箱子顶部（周围无可用地板），请确认上方留空且未踩展示物。";
                    detailHost.append(note);
                }
                const moveBar = html("div");
                moveBar.className = "station-move-bar";
                const steps = html("div");
                steps.className = "station-steps";
                for (const [name, arrow, dy, dz] of [
                    ["上移一格", "↑", 1, 0], ["下移一格", "↓", -1, 0],
                    ["左移一格", "←", 0, -1], ["右移一格", "→", 0, 1]
                ]) {
                    const next = {...pos, y: pos.y + dy, z: pos.z + dz};
                    const step = button(arrow, () => markStation(next));
                    step.className = "station-step-btn";
                    step.setAttribute("aria-label", name);
                    step.title = name;
                    step.dataset.focusKey = name;
                    step.disabled = locked || !validStations() || !inside(next)
                        || Array.from(points.values()).some(({point}) =>
                            samePosition(point.position, next));
                    steps.append(step);
                }
                moveBar.append(move, steps);
                const linksHeader = html("div");
                linksHeader.className = "station-links-header";
                const linkActions = html("div");
                linkActions.className = "station-links-actions";
                const selectAll = button("全选", () => {
                    if (!validStations()) return;
                    const list = read();
                    for (const g of list) {
                        g.standingPlan ??= {points: []};
                        g.standingPlan.enabled = true;
                        if (!g.standingPlan.points.some(p => pointKey(p) === stationKey)) {
                            g.standingPlan.points.push({
                                standingId: chosen.point.standingId || crypto.randomUUID(),
                                position: {...chosen.point.position}, subregionsEnabled: false});
                        }
                    }
                    const unassigned = readUnassigned().filter(p => pointKey(p) !== stationKey);
                    write(list, unassigned);
                });
                selectAll.disabled = locked || !validStations() || chosen.ids.size === groups.length;
                const clearAll = button("清空", () => {
                    if (!validStations()) return;
                    const list = read();
                    for (const g of list) {
                        if (!g.standingPlan?.points) continue;
                        g.standingPlan.points = g.standingPlan.points.filter(p =>
                            pointKey(p) !== stationKey);
                        if (!g.standingPlan.points.length) g.standingPlan.enabled = false;
                    }
                    const unassigned = readUnassigned().filter(p => pointKey(p) !== stationKey);
                    unassigned.push(chosen.point);
                    write(list, unassigned);
                });
                clearAll.disabled = locked || !validStations() || chosen.ids.size === 0;
                linkActions.append(selectAll, clearAll);
                linksHeader.append(html("strong", `关联绑定组（${chosen.ids.size}）`), linkActions);
                const links = html("div");
                links.className = "station-links";
                detailHost.append(moveBar, linksHeader, links);
                for (const item of groups) {
                    const label = html("label");
                    const check = html("input");
                    check.type = "checkbox";
                    check.checked = chosen.ids.has(item.id);
                    check.disabled = locked;
                    check.addEventListener("change", () => {
                        const list = read();
                        const g = list.find(value => value.id === item.id);
                        if (!validStations()) { refresh(); return; }
                        const unassigned = readUnassigned().filter(p => pointKey(p) !== stationKey);
                        if (check.checked) {
                            g.standingPlan ??= {points: []};
                            g.standingPlan.enabled = true;
                            g.standingPlan.points.push({
                                standingId: chosen.point.standingId || crypto.randomUUID(),
                                position: {...chosen.point.position}, subregionsEnabled: false});
                        } else {
                            g.standingPlan.points = g.standingPlan.points.filter(p =>
                                pointKey(p) !== stationKey);
                            if (!g.standingPlan.points.length) g.standingPlan.enabled = false;
                            if (chosen.ids.size === 1) unassigned.push(chosen.point);
                        }
                        write(list, unassigned);
                    });
                    label.append(check, document.createTextNode(item.name));
                    check.dataset.focusKey = "link-" + item.id;
                    links.append(label);
                }
                const removeBtn = button("删除此站位", () => {
                    if (!validStations()) return;
                    const list = read();
                    for (const g of list) {
                        if (!chosen.ids.has(g.id)) continue;
                        g.standingPlan.points = g.standingPlan.points.filter(p =>
                            pointKey(p) !== stationKey);
                        if (!g.standingPlan.points.length) g.standingPlan.enabled = false;
                    }
                    const unassigned = readUnassigned().filter(p => pointKey(p) !== stationKey);
                    stationKey = "";
                    placing = false;
                    write(list, unassigned);
                });
                removeBtn.className = "danger station-delete-btn";
                const detailFooter = html("div");
                detailFooter.className = "station-inspector-footer";
                detailFooter.append(removeBtn);
                detailHost.append(detailFooter);
            }
            if (!validStations()) status.textContent = "请先在下方补全已有站位的关联组。";
            else if (placing) status.textContent = chosen
                ? `点击目标格移动站位，${chosen.ids.size} 个关联组将同步更新。Esc 取消。`
                : "点击脚下方块新增站位，之后可按需勾选绑定组。Esc 取消。";
            else status.textContent = chosen ? "使用移动站位重新选点，或沿切面微调一格。"
                : points.size ? "点图上的站位编号，查看它关联的绑定区。" : "点击添加站位，再在图中选择脚下方块。";
        }

        /** @returns {void} */
        function renderBoxEditor() {
            const state = boxAccess?.get?.() || {enabled: false, position: null, warning: "", pending: false};
            const wrap = html("div");
            wrap.className = "box-editor-panel";

            const autoCard = html("div");
            autoCard.className = "canvas-auto-card" + (state.enabled ? "" : " is-off");
            const autoTop = html("div");
            autoTop.className = "canvas-auto-card-top";
            const autoCopy = html("div");
            autoCopy.append(html("strong", "启用指定放盒坐标"));
            const sub = html("span", "随单片自动平移");
            sub.className = "canvas-auto-card-sub";
            autoCopy.append(sub);
            const swWrap = html("label");
            swWrap.className = "coord-switch";
            const sw = document.createElement("input");
            sw.id = "category-scan-box-placement";
            sw.type = "checkbox";
            sw.setAttribute("role", "switch");
            sw.setAttribute("aria-label", "指定放盒坐标");
            sw.checked = Boolean(state.enabled);
            sw.disabled = Boolean(locked || state.pending);
            sw.dataset.focusKey = "box-enable";
            sw.addEventListener("change", () => {
                boxAccess?.toggle?.(sw.checked);
            });
            swWrap.append(sw);
            autoTop.append(autoCopy, swWrap);
            const note = html("p", state.enabled
                ? "已开启：点击画布任意格即可改放盒点，也可手动输入或自动推荐。"
                : "默认关闭；开启后自动推荐一个安全放盒点并随单片平移。");
            note.className = "canvas-auto-card-desc";
            autoCard.append(autoTop, note);
            wrap.append(autoCard);

            if (!state.enabled) {
                side.append(wrap);
                status.textContent = "指定放盒坐标默认关闭；打开上方开关或直接点击画布任意格即可启用。";
                return;
            }
            if (state.warning) {
                const warn = html("p", state.warning);
                warn.id = "category-scan-box-warning";
                warn.className = "station-edge-note";
                warn.setAttribute("role", "status");
                warn.setAttribute("aria-live", "polite");
                wrap.append(warn);
            }
            const pos = state.position;
            if (pos) {
                const pillRow = html("div");
                pillRow.className = "box-coord-summary";
                pillRow.append(html("span", "当前坐标"));
                const pill = html("span", `${pos.x}, ${pos.y}, ${pos.z}`);
                pill.id = "category-scan-box-pill";
                pill.className = "coord-size-pill mono-num";
                pillRow.append(pill);
                wrap.append(pillRow);
            }
            const fields = html("div");
            fields.className = "box-coord-inputs";
            const inputs = {};
            for (const axis of ["x", "y", "z"]) {
                const label = html("label", axis.toUpperCase());
                const input = document.createElement("input");
                input.type = "number";
                input.step = "1";
                input.disabled = locked;
                input.value = pos && Number.isInteger(pos[axis]) ? String(pos[axis]) : "";
                input.setAttribute("aria-label", `放盒坐标 ${axis.toUpperCase()}`);
                input.addEventListener("change", () => {
                    const next = {
                        x: Number(inputs.x.value),
                        y: Number(inputs.y.value),
                        z: Number(inputs.z.value)
                    };
                    if (["x", "y", "z"].every(k => Number.isInteger(next[k]) && inputs[k].value.trim() !== "")) {
                        boxAccess?.set?.(next);
                    }
                });
                inputs[axis] = input;
                label.append(input);
                fields.append(label);
            }
            wrap.append(fields);
            if (pos) {
                const vp = worldPoint(pos);
                const base = origin();
                if (vp.x !== base.x) {
                    const jump = button("跳转到放盒所在切面", () => showPlane(pos));
                    jump.dataset.focusKey = "box-jump";
                    wrap.append(jump);
                } else {
                    const steps = html("div");
                    steps.className = "station-steps";
                    for (const [labelText, arrow, dy, dz] of [
                        ["上移一格", "↑", 1, 0], ["下移一格", "↓", -1, 0],
                        ["左移一格", "←", 0, -1], ["右移一格", "→", 0, 1]
                    ]) {
                        const nextView = {...vp, y: vp.y + dy, z: vp.z + dz};
                        const step = button(arrow, () => boxAccess?.set?.(worldPoint(nextView)));
                        step.className = "station-step-btn";
                        step.setAttribute("aria-label", labelText);
                        step.title = labelText;
                        step.dataset.focusKey = "box-" + labelText;
                        step.disabled = locked;
                        steps.append(step);
                    }
                    wrap.append(steps);
                }
            }
            const actions = html("div");
            actions.className = "box-editor-actions";
            const recommendBtn = button("自动推荐安全点", () => boxAccess?.recommend?.());
            recommendBtn.dataset.focusKey = "box-recommend";
            actions.append(recommendBtn);
            wrap.append(actions);
            side.append(wrap);
            status.textContent = pos
                ? `当前放盒点 ${coordinates(pos)} · 直接点击画布任意格即可移动放盒位置。`
                : "点击画布任意格手动放置，或点左侧「自动推荐安全点」。";
        }

        /** @param {object} a @param {object} b @returns {boolean} */
        function samePosition(a, b) {
            return a.x === b.x && a.y === b.y && a.z === b.z;
        }

        /** @param {object} pos @returns {void} */
        function markStation(pos) {
            if (locked || !inside(pos) || !validStations()) return;
            const groups = read();
            const points = stations(groups);
            if (Array.from(points.values()).some(({point}) => samePosition(point.position, pos))) {
                status.textContent = "该格已有站位，请选择其他格。";
                return;
            }
            placing = false;
            const unassigned = readUnassigned();
            const chosen = points.get(stationKey);
            if (chosen) {
                for (const id of chosen.ids) edgeNotes.delete(id);
                for (const group of groups) {
                    for (const p of group.standingPlan?.points || []) {
                        if (pointKey(p) === stationKey) {
                            p.position = {...pos};
                        }
                    }
                }
                if (!chosen.ids.size) {
                    unassigned.find(point => pointKey(point) === stationKey).position = pos;
                }
                const nextKey = pointKey({standingId: chosen.point.standingId, position: pos});
                stationOrder[stationOrder.indexOf(stationKey)] = nextKey;
                stationKey = nextKey;
            } else {
                const point = {standingId: crypto.randomUUID(), position: pos};
                unassigned.push(point);
                stationKey = pointKey(point);
            }
            write(groups, unassigned);
        }

        /** @param {object} end @returns {object} */
        function proposed(end) {
            const {start, old, action} = gesture;
            if (action === "move") {
                const shift = p => ({x: p.x, y: p.y + end.y - start.y, z: p.z + end.z - start.z});
                return {first: shift(old.first), second: shift(old.second)};
            }
            if (action && old) {
                const normal = box(old.first, old.second, old);
                const anchor = {z: action.endsWith("w") ? normal.second.z : normal.first.z,
                    y: action.startsWith("n") ? normal.first.y : normal.second.y};
                return box(anchor, end, old);
            }
            return box(start, end, old);
        }

        /** @returns {void} */
        function cancel() {
            if (!gesture) return;
            const id = gesture.id;
            gesture = null;
            if (layer.hasPointerCapture(id)) layer.releasePointerCapture(id);
        }

        layer.addEventListener("pointerdown", event => {
            if (locked || gesture || event.button !== 0) return;
            event.preventDefault();
            const pos = location(event);
            if (mode === "stations") {
                const key = event.target.closest("[data-station]")?.dataset.station;
                if (placing) markStation(pos);
                else if (key) { focusedGroup = ""; stationKey = key; refresh(); }
                return;
            }
            if (mode === "box") {
                if (inside(pos)) {
                    boxAccess?.set?.(worldPoint(pos));
                }
                return;
            }
            const hit = event.target.closest("[data-group]");
            if (hit && (hit.dataset.group !== groupId || hit.dataset.area !== tool)) {
                groupId = hit.dataset.group;
                tool = hit.dataset.area;
                refresh();
                return;
            }
            const group = read().find(g => g.id === groupId);
            if (!group) return;
            const old = group[tool + "Region"];
            const action = event.target.dataset.corner || event.target.dataset.action;
            gesture = {id: event.pointerId, start: pos, action, old};
            gesture.result = action ? old : box(pos, pos, old);
            layer.setPointerCapture(event.pointerId);
            draw(read());
        });
        layer.addEventListener("pointermove", event => {
            if (((mode === "stations" && placing) || mode === "box") && !locked) {
                const pos = location(event);
                const base = origin();
                target.setAttribute("x", (pos.z - base.z) * unit);
                target.setAttribute("y", (base.y - pos.y) * unit);
                target.setAttribute("visibility", "visible");
            }
            if (gesture?.id !== event.pointerId) return;
            gesture.result = proposed(location(event));
            draw(read());
        });
        layer.addEventListener("pointerup", event => {
            if (gesture?.id !== event.pointerId) return;
            const end = location(event);
            const {start, action} = gesture;
            if (action && start.y === end.y && start.z === end.z) {
                cancel();
                refresh();
                return;
            }
            const bounds = svg.viewBox.baseVal;
            const base = origin();
            const area = proposed(end);
            if (!action && tool === "storage" && end.y === start.y && end.z === start.z) {
                for (const node of svg.querySelectorAll('[data-kind="chest"]')) {
                    if (node.style.display === "none") continue;
                    const t = node.transform.baseVal.getItem(0).matrix;
                    const z = base.z + t.e / unit;
                    if (end.y === base.y - t.f / unit && [z, z + 1].includes(end.z)) {
                        area.first.z = z;
                        area.second.z = z + 1;
                        break;
                    }
                }
            }
            cancel();
            const outside = p => p.z < base.z || p.z >= base.z + bounds.width / unit
                || p.y > base.y || p.y <= base.y - bounds.height / unit;
            if (outside(area.first) || outside(area.second)) { refresh(); return; }
            const groups = read();
            groups.find(g => g.id === groupId)[tool + "Region"] = area;
            write(groups);
        });
        layer.addEventListener("pointerleave", () => target.setAttribute("visibility", "hidden"));
        root.addEventListener("keydown", event => {
            if (event.key === "Escape" && mode === "stations" && placing) {
                event.preventDefault();
                placing = false; refresh();
            }
            if (event.key === "Escape" && gesture) {
                event.preventDefault();
                cancel(); refresh();
            }
        });
        for (const type of ["pointercancel", "lostpointercapture"]) {
            layer.addEventListener(type, event => {
                if (gesture?.id === event.pointerId) { cancel(); refresh(); }
            });
        }

        /** @returns {void} */
        function syncMode() {
            const enabled = mode !== "blocks";
            figure.dataset.canvasMode = mode;
            side.hidden = status.hidden = !enabled;
            if (mode !== "stations") {
                figure.dataset.hasStation = "false";
                if (inspector) inspector.hidden = true;
            }
            toolbar.hidden = mode !== "areas";
            footer.hidden = palette.hidden = enabled;
            for (const b of modes) {
                const current = b.dataset.canvasMode === figure.dataset.canvasMode;
                b.setAttribute("aria-pressed", String(current));
            }
            if (enabled) svg.append(layer);
            else layer.remove();
            for (const n of svg.querySelectorAll("[data-piece], .classic-grid")) {
                const editable = !enabled && !locked && n.style.display !== "none";
                n.setAttribute("tabindex", editable ? "0" : "-1");
            }
            refresh();
        }
        for (const b of modes) {
            b.addEventListener("click", () => {
                cancel();
                mode = b.dataset.canvasMode;
                placing = false;
                if (mode === "stations" && region && !stationKey) {
                    stationKey = stations(read()).keys().next().value || "";
                }
                syncMode();
            });
        }

        /** @param {object|null} value @param {boolean} stale @returns {void} */
        function render(value, stale) {
            cancel();
            region = value;
            locked = !value || stale;
            syncMode();
        }

        /** @returns {void} */
        function reset() {
            cancel();
            mode = "blocks";
            placing = showOthers = false;
            groupId = stationKey = focusedGroup = "";
            stationOrder = [];
            edgeNotes = new Map();
            tool = "marker";
        }
        return {render, refresh, reset, getMode: () => mode, setMode: next => {
            if (!next || mode === next) return;
            cancel();
            mode = next;
            placing = false;
            syncMode();
        }};
    }
    window.StowlingScanAnnotations = {create};
})();
