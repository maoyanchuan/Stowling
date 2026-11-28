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

    /** @param {object[]} groups @returns {Map<string, object>} */
    function stations(groups) {
        const result = new Map();
        for (const group of groups) {
            for (const point of group.standingPlan?.points || []) {
                const key = JSON.stringify([point.standingId, point.position]);
                if (!result.has(key)) result.set(key, {point, ids: new Set()});
                result.get(key).ids.add(group.id);
            }
        }
        return result;
    }

    /** @param {HTMLElement} root @param {Function} read @param {Function} write
     * @param {Function} validStations @returns {object} */
    function create(root, read, write, validStations) {
        const figure = root.querySelector(".classic-slice");
        const svg = figure.querySelector(".classic-board svg");
        const palette = figure.querySelector(".classic-palette");
        const side = figure.querySelector(".area-sidebar");
        const toolbar = figure.querySelector(".area-toolbar");
        const footer = figure.querySelector(".classic-footer");
        const modes = figure.querySelectorAll("[data-canvas-mode]");
        const layer = svgNode("g", {class: "area-layer"});
        const surface = svgNode("rect", {fill: "transparent", width: "100%", height: "100%"});
        layer.append(surface);
        const shapes = svgNode("g", {});
        layer.append(shapes);
        const status = html("p");
        status.className = "area-help";
        status.setAttribute("role", "status");
        figure.append(status);
        let mode = "blocks";
        let showOthers = false;
        let placing = false;
        const target = svgNode("rect", {class: "station-target", width: unit, height: unit,
            visibility: "hidden", "pointer-events": "none"});
        layer.append(target);
        let blockGridTab = "-1";
        let locked = true;
        let region = null;
        let groupId = "";
        let stationKey = "";
        let tool = "marker";
        let gesture = null;
        let typingName = false;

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
         * @param {boolean} highlighted @returns {void} */
        function drawBox(group, kind, area, highlighted) {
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
            const rect = svgNode("rect", {x: x + 1, y: y + 1, width: w - 2, height: h - 2});
            g.append(rect);
            if (highlighted && mode === "areas") {
                const label = svgNode("text", {x: x + 4, y: y + 11, "pointer-events": "none"});
                label.textContent = titles[kind];
                g.append(label);
            }
            if (current) {
                rect.dataset.action = "move";
                for (const [corner, cx, cy] of [["nw", x, y], ["ne", x + w, y],
                    ["sw", x, y + h], ["se", x + w, y + h]]) {
                    g.append(svgNode("rect", {class: "area-handle", "data-corner": corner,
                        x: cx - 3, y: cy - 3, width: 6, height: 6}));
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
            for (const group of groups) {
                const highlight = mode === "stations"
                    ? selected?.ids.has(group.id) : group.id === groupId;
                if (!highlight && (mode === "stations" || !showOthers)) continue;
                for (const kind of ["marker", "storage"]) {
                    const area = gesture && group.id === groupId && kind === tool
                        ? gesture.result : group[kind + "Region"];
                    drawBox(group, kind, area, highlight);
                }
            }
            if (mode !== "stations") return;
            const base = origin();
            for (const [key, station] of points) {
                const p = station.point.position;
                if (p.x !== base.x || !Number.isInteger(p.y) || !Number.isInteger(p.z)) continue;
                const x = (p.z - base.z) * unit + 13;
                const y = (base.y - p.y) * unit + unit / 2;
                const picked = stationKey === key;
                const g = svgNode("g", {"data-station": key,
                    class: picked ? "active" : "available",
                    transform: `translate(${x} ${y})`});
                g.append(svgNode("rect", {x: -9, y: -7, width: 18, height: 12, rx: 4}));
                g.append(svgNode("path", {d: "M-5 -4h3v5h-3zM-5 2h3v2h-3z"
                    + "M1 -5h3v5H1zM1 1h3v2H1z", fill: "white", "pointer-events": "none"}));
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
                if (choice) choice.textContent = group.name || "未命名绑定组";
                toolbar.querySelector("strong").textContent = group.name || "未命名绑定组";
                draw(groups);
                return;
            }
            const previousList = side.querySelector(".area-list");
            const scroll = previousList?.scrollTop || 0;
            const focusKey = document.activeElement?.dataset.focusKey;
            const linksScroll = side.querySelector(".station-links")?.scrollTop || 0;
            side.replaceChildren();
            toolbar.replaceChildren();
            target.setAttribute("visibility", "hidden");
            if (mode === "stations") {
                renderStations(groups, points);
            } else {
                renderAreas(groups, group, points);
            }
            const list = side.querySelector(".area-list");
            if (list) {
                list.scrollTop = scroll;
                const picked = list.querySelector('[aria-pressed="true"]');
                if (picked && (picked.offsetTop < scroll
                        || picked.offsetTop + picked.offsetHeight > scroll + list.clientHeight)) {
                    list.scrollTop = picked.offsetTop;
                }
            }
            const links = side.querySelector(".station-links");
            if (links) links.scrollTop = linksScroll;
            if (focusKey) {
                figure.querySelector(`[data-focus-key="${CSS.escape(focusKey)}"]`)
                    ?.focus({preventScroll: true});
            }
            if (locked) status.textContent = "选区已变更，重新预览后可标注。";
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
                write(list, "add", groupId);
                const name = side.querySelector(".area-group-name");
                name?.select();
            });
            side.append(heading, list, actions);
            for (const item of groups) {
                const entry = button(item.name || "未命名绑定组", () => {
                    groupId = item.id;
                    refresh();
                }, groupId === item.id);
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
            all.addEventListener("change", () => { showOthers = all.checked; draw(read()); });
            display.append(all, "显示其他组");
            toolbar.append(html("strong", group?.name || "未命名绑定组"));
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
                    try { write(list, "name", groupId); } finally { typingName = false; }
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
                    write(list, "remove", groupId);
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

        /** @param {object[]} groups @param {Map} points @returns {void} */
        function renderStations(groups, points) {
            const list = html("div");
            list.className = "area-list";
            side.append(html("strong", `站位（${points.size}）`), list);
            let index = 0;
            for (const [key] of points) {
                const b = button("站位 " + (++index), () => {
                    placing = false; stationKey = key; refresh();
                }, key === stationKey);
                list.append(b);
            }
            const adding = placing && !stationKey;
            const add = button(adding ? "取消添加" : "添加站位", () => {
                stationKey = "";
                placing = !adding;
                refresh();
            }, adding);
            add.dataset.focusKey = "add-station";
            side.append(add);
            const chosen = points.get(stationKey);
            if (chosen) {
                const pos = chosen.point.position;
                const readout = html("output", coordinates(pos));
                readout.className = "station-position";
                readout.setAttribute("aria-label", "脚下方块坐标");
                const move = button(placing ? "取消移动" : "移动站位", () => {
                    placing = !placing; refresh();
                }, placing);
                move.dataset.focusKey = "move-station";
                side.append(html("strong", "脚下方块坐标"), readout, move);
                const steps = html("div");
                steps.className = "station-steps";
                for (const [name, dy, dz] of [
                    ["上移一格", 1, 0], ["下移一格", -1, 0],
                    ["左移一格", 0, -1], ["右移一格", 0, 1]
                ]) {
                    const next = {...pos, y: pos.y + dy, z: pos.z + dz};
                    const step = button(name, () => markStation(next));
                    step.disabled = locked || !validStations() || !inside(next)
                        || Array.from(points.values()).some(({point}) =>
                            samePosition(point.position, next));
                    steps.append(step);
                }
                const links = html("div");
                links.className = "station-links";
                side.append(steps, html("strong", `关联绑定组（${chosen.ids.size}）`), links);
                for (const item of groups) {
                    const label = html("label");
                    const check = html("input");
                    check.type = "checkbox";
                    check.checked = chosen.ids.has(item.id);
                    check.disabled = locked || (check.checked && chosen.ids.size === 1);
                    check.addEventListener("change", () => {
                        const list = read();
                        const g = list.find(value => value.id === item.id);
                        if (!validStations()) { refresh(); return; }
                        if (check.checked) {
                            g.standingPlan ??= {points: []};
                            g.standingPlan.enabled = true;
                            g.standingPlan.points.push({standingId: chosen.point.standingId,
                                position: {...chosen.point.position}, subregionsEnabled: false});
                        } else {
                            g.standingPlan.points = g.standingPlan.points.filter(p =>
                                JSON.stringify([p.standingId, p.position]) !== stationKey);
                        }
                        write(list, "stations", item.id);
                    });
                    label.append(check, document.createTextNode(item.name));
                    check.dataset.focusKey = "link-" + item.id;
                    links.append(label);
                }
                side.append(button("删除此站位", () => {
                    if (!validStations()) return;
                    const list = read();
                    for (const g of list) {
                        if (!g.standingPlan) continue;
                        g.standingPlan.points = g.standingPlan.points.filter(p =>
                            JSON.stringify([p.standingId, p.position]) !== stationKey);
                    }
                    stationKey = "";
                    placing = false;
                    write(list, "stations", groupId);
                }));
            }
            const group = groups.find(item => item.id === groupId);
            if (!validStations()) status.textContent = "请先在下方补全已有站位的关联组。";
            else if (placing) status.textContent = chosen
                ? `点击目标格移动站位，${chosen.ids.size} 个关联组将同步更新。Esc 取消。`
                : `点击脚下方块新增站位，初始关联「${group?.name || ""}」。Esc 取消。`;
            else status.textContent = chosen ? "使用移动站位重新选点，或沿切面微调一格。"
                : points.size ? "点击脚印或选择列表中的站位。" : "点击添加站位，再在图中选择脚下方块。";
        }

        /** @param {object} a @param {object} b @returns {boolean} */
        function samePosition(a, b) {
            return a.x === b.x && a.y === b.y && a.z === b.z;
        }

        /** @param {object} pos @returns {void} */
        function markStation(pos) {
            if (locked || !inside(pos) || !validStations()) return;
            const groups = read();
            const g = groups.find(item => item.id === groupId);
            if (!g) return;
            const points = stations(groups);
            if (Array.from(points.values()).some(({point}) => samePosition(point.position, pos))) {
                status.textContent = "该格已有站位，请选择其他格。";
                return;
            }
            placing = false;
            if (stationKey && points.has(stationKey)) {
                const identity = points.get(stationKey).point.standingId;
                for (const group of groups) {
                    for (const p of group.standingPlan?.points || []) {
                        if (JSON.stringify([p.standingId, p.position]) === stationKey) {
                            p.position = {...pos};
                        }
                    }
                }
                stationKey = JSON.stringify([identity, pos]);
            } else {
                const id = crypto.randomUUID();
                g.standingPlan ??= {points: []};
                g.standingPlan.enabled = true;
                g.standingPlan.points.push({
                    standingId: id, position: pos, subregionsEnabled: false
                });
                stationKey = JSON.stringify([id, pos]);
            }
            write(groups, "stations", groupId);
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
                else if (key) { stationKey = key; refresh(); }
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
            if (mode === "stations" && placing && !locked) {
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
            write(groups, tool, groupId);
        });
        layer.addEventListener("pointerleave", () => target.setAttribute("visibility", "hidden"));
        root.addEventListener("keydown", event => {
            if (event.key === "Escape" && mode === "stations" && placing) {
                placing = false; refresh();
            }
            if (event.key === "Escape" && gesture) { cancel(); refresh(); }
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
            toolbar.hidden = mode !== "areas";
            footer.hidden = palette.hidden = enabled;
            for (const b of modes) {
                const current = b.dataset.canvasMode === figure.dataset.canvasMode;
                b.setAttribute("aria-pressed", String(current));
            }
            if (enabled) svg.append(layer);
            else layer.remove();
            for (const n of svg.querySelectorAll("[data-piece], .classic-grid")) {
                if (enabled) n.setAttribute("tabindex", "-1");
                else if (n.dataset.piece && n.style.display !== "none" && !locked) {
                    n.setAttribute("tabindex", "0");
                }
            }
            refresh();
        }
        for (const b of modes) {
            b.addEventListener("click", () => {
                cancel();
                if (mode === "blocks") {
                    blockGridTab = svg.querySelector(".classic-grid").getAttribute("tabindex");
                }
                mode = b.dataset.canvasMode;
                placing = false;
                syncMode();
                if (mode === "blocks" && !locked) svg.querySelector(".classic-grid")
                    .setAttribute("tabindex", blockGridTab);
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
            groupId = stationKey = "";
            tool = "marker";
        }
        return {render, refresh, reset};
    }
    window.StowlingSliceAnnotations = {create};
})();
