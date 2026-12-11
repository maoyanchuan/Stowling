(() => {
    "use strict";

    const Model = window.StowlingCoordinateEditorModel;
    const copy = Model.copy;
    const fullFloors = new Set(("stone smooth_stone granite andesite diorite cobblestone "
        + "deepslate cobbled_deepslate dirt grass_block sandstone obsidian bricks quartz_block "
        + "smooth_quartz iron_block gold_block diamond_block emerald_block netherite_block "
        + "glass tinted_glass terracotta barrel shulker_box").split(" "));

    /** @param {object} point @returns {string} */
    function pointKey(point) {
        return `${point.x},${point.y},${point.z}`;
    }

    /** @param {object|null} region @returns {string} */
    function regionKey(region) {
        if (!region) return "";
        return JSON.stringify(["x", "y", "z"].map(axis => [
            Math.min(region.first[axis], region.second[axis]),
            Math.max(region.first[axis], region.second[axis])
        ]));
    }

    /** @param {object} area @returns {object} */
    function region(area) {
        return {first: {x: area.firstX, y: area.firstY, z: area.firstZ},
            second: {x: area.secondX, y: area.secondY, z: area.secondZ}};
    }

    /** @param {HTMLElement} root @param {object} helpers @returns {object} */
    function create(root, helpers) {
        const modeRow = root.querySelector("#category-setup-row");
        const mode = root.querySelector("#category-setup-mode");
        const panel = root.querySelector("#category-scan-panel");
        const status = root.querySelector("#category-scan-status");
        const start = root.querySelector("#category-scan-start");
        const apply = root.querySelector("#category-scan-apply");
        const refreshBtn = root.querySelector("#category-scan-refresh");
        const markerRefreshRow = root.querySelector("#category-scan-marker-refresh-row");
        const markerRefreshMode = root.querySelector("#category-scan-marker-refresh-mode");
        const discard = root.querySelector("#category-scan-discard");
        const toggle = root.querySelector("#category-generated-toggle");
        const details = root.querySelector("#category-details");
        const configuration = root.querySelector("#category-configuration");
        const layer = root.querySelector("#category-scan-layer");
        const results = root.querySelector("#category-scan-results");
        const scanStorage = root.querySelector("#category-scan-storage");
        const optionsRoot = root.querySelector(".category-options");
        const recognitionAnchor = optionsRoot.querySelector("#category-recognition-expand");
        const storageRows = [
            optionsRoot.querySelector('[data-category-select="storageMethod"]')
                ?.closest(".category-option-row"),
            optionsRoot.querySelector("#category-per-item-row"),
            optionsRoot.querySelector("#category-bulk-ratio-row"),
            optionsRoot.querySelector("#category-refill-loose-row"),
            optionsRoot.querySelector("#category-refill-full-row"),
            optionsRoot.querySelector("#category-no-cache-row")
        ].filter(Boolean);
        const diagnostics = window.StowlingScanDiagnostics.mount(root, helpers.reveal);
        root.querySelector("#category-configuration-content").append(
            optionsRoot, root.querySelector(".category-binding-section"));
        let draft = null;
        let groups = [];
        let baseline = null;
        let manual = null;
        let expanded = false;
        let applied = false;
        let pending = false;
        let generation = 0;
        let selectedId = "";
        let active = false;
        let plane = 0;
        let size = null;
        let blocks = new Map();
        let visible = new Set();
        let synchronizing = false;
        let scanOptions = null;
        let previousMode = "manual";
        let appliedSnapshot = null;
        let appliedFingerprint = "";
        let placedForScan = null;
        let lastConfirmEmpty = false;
        let scanOrigins = new Map();
        let showBlocksOverlay = false;
        let pendingRefreshSave = false;
        let lastRefreshSummary = null;
        let lastStationPreservation = null;
        const overlayToggle = root.querySelector(".classic-show-overlay");
        const inspectorCoord = root.querySelector(".inspector-coord");
        const inspectorBlock = root.querySelector(".inspector-block");
        const inspectorGroups = root.querySelector(".inspector-groups");
        const canvas = window.StowlingScanCanvas.create(root, changeBlocks, inspectCell);
        const annotations = window.StowlingScanAnnotations.create(root, () => {
            syncGroups();
            return groups.map(viewGroup);
        }, (values, unassigned) => {
            groups = values.map(viewGroup);
            if (unassigned) {
                draft.unassignedStations = unassigned.map(viewStation);
            }
            writeGroups();
            notifyChanged();
        }, () => (draft.unassignedStations || []).map(viewStation),
        () => helpers.validStations(), viewPoint, fillStations);
        const syncSelect = helpers.bindMode(modeRow, () => {
            generation++;
            pending = false;
            if (previousMode === "manual") {
                manual = {bindings: helpers.readBindings() || manual.bindings,
                    options: helpers.readOptions()};
            }
            if (mode.value === "manual") {
                syncGroups();
                helpers.writeBindings(copy(manual.bindings));
                helpers.writeOptions(copy(manual.options));
            } else if (draft) {
                writeGroups();
                helpers.writeOptions(copy(scanOptions || manual.options));
            }
            helpers.changed();
            previousMode = mode.value;
            update();
        });
        const syncMarkerRefreshMode = markerRefreshRow ? helpers.bindMode(markerRefreshRow, () => {
            if (!draft) return;
            draft.markerRefreshMode = markerRefreshMode.value === "before-task"
                ? "before-task" : "manual";
            helpers.changed();
            update(false);
        }) : null;

        /** @returns {object|null} */
        function currentRegion() {
            const fields = [...root.querySelectorAll('[id^="category-overall-"]')];
            if (fields.some(field => !field.value.trim() || !field.validity.valid)) return null;
            return helpers.readRegion();
        }

        /** @param {object} point @returns {object} */
        function viewPoint(point) {
            return draft?.axis === "Z" ? {...point, x: point.z, z: point.x} : {...point};
        }

        /** @param {object} station @returns {object} */
        function viewStation(station) {
            return {standingId: station.standingId, position: viewPoint(station.position)};
        }

        /** @param {object|null} value @returns {object|null} */
        function viewRegion(value) {
            return value ? {first: viewPoint(value.first), second: viewPoint(value.second)} : null;
        }

        /** @param {object} value @returns {object} */
        function viewGroup(value) {
            const result = copy(value);
            result.markerRegion = viewRegion(value.markerRegion);
            result.storageRegion = viewRegion(value.storageRegion);
            for (const point of result.standingPlan?.points || []) {
                point.position = viewPoint(point.position);
                if (draft.axis === "Z") {
                    for (const key of ["markerArea", "storageArea"]) {
                        if (!point[key]) continue;
                        for (const corner of ["first", "second"]) {
                            const x = point[key][corner + "X"];
                            point[key][corner + "X"] = point[key][corner + "Z"];
                            point[key][corner + "Z"] = x;
                        }
                    }
                }
            }
            return result;
        }

        /** @returns {object|null} */
        function mother() {
            if (!draft) return null;
            const value = region(draft.area);
            for (const axis of ["x", "y", "z"]) {
                const values = [value.first[axis], value.second[axis]];
                value.first[axis] = Math.min(...values);
                value.second[axis] = Math.max(...values);
            }
            const axis = draft.axis.toLowerCase();
            value.first[axis] += draft.templateIndex * draft.step;
            value.second[axis] = Math.min(value.second[axis], value.first[axis] + draft.step - 1);
            return value;
        }

        /** @returns {void} */
        function syncGroups() {
            if (!draft || mode.value !== "scan" || synchronizing) return;
            const fields = [...configuration.querySelectorAll('input[type="number"][required]')];
            if (fields.some(input => !input.value.trim() || !input.validity.valid)) return;
            groups = helpers.readBindings() || groups;
        }

        /** @returns {void} */
        function writeGroups() {
            synchronizing = true;
            helpers.writeBindings(groups.map(group => ({...group,
                markerRegion: group.markerRegion || helpers.emptyRegion(),
                storageRegion: group.storageRegion || helpers.emptyRegion()})));
            synchronizing = false;
        }

        /** @param {string} id @param {object} block @returns {boolean} */
        function isManualNonDisplay(id, block) {
            return block.kind !== "direct" && block.kind !== "checker"
                && scanOrigins.get(id) !== pointKey(block.position);
        }

        /** @returns {{markerAnchors: object, attachmentSlots: object}} */
        function effectiveDisplayMaps() {
            const overridden = new Set();
            for (const [id, block] of blocks) {
                if (!isManualNonDisplay(id, block)) continue;
                overridden.add(pointKey(block.position));
                if (block.partner) overridden.add(pointKey(block.partner));
            }
            const markerAnchors = {};
            const attachmentSlots = {};
            for (const [groupId, points] of Object.entries(draft?.markerAnchors || {})) {
                const kept = (points || []).filter(point => !overridden.has(pointKey(point)));
                if (kept.length) markerAnchors[groupId] = copy(kept);
            }
            for (const [groupId, slot] of Object.entries(draft?.attachmentSlots || {})) {
                if (!slot || overridden.has(pointKey(slot))) continue;
                if (markerAnchors[groupId]?.length === 1) attachmentSlots[groupId] = copy(slot);
            }
            return {markerAnchors, attachmentSlots};
        }

        /** @param {object} point @param {object|null} box @returns {boolean} */
        function pointInRegion(point, box) {
            if (!box) return false;
            return ["x", "y", "z"].every(axis => {
                const lo = Math.min(box.first[axis], box.second[axis]);
                const hi = Math.max(box.first[axis], box.second[axis]);
                return point[axis] >= lo && point[axis] <= hi;
            });
        }

        // The scan's "quartz" artwork also represents water, fences and other unknown shapes.
        // Only place a player on surfaces whose height is known from the saved block data.
        function standingSurface(block) {
            const id = block.blockId;
            if (!id.startsWith("minecraft:")) return false;
            if (block.kind === "slab") return block.upper;
            const name = id.slice("minecraft:".length);
            return fullFloors.has(name)
                || /_(?:planks|log|wood|wool|concrete|terracotta|stained_glass|bricks|shulker_box)$/.test(name);
        }

        // Walk the cells between the player's eye and a container half in crossing order.
        function reachCost(floor, target, occupied) {
            const cell = [floor.x, floor.y + 2, floor.z];
            const offset = [0.5, 0.62, 0.5];
            const end = [target.x, target.y, target.z];
            const delta = end.map((v, i) => v - cell[i] + 0.5 - offset[i]);
            const distance = delta.reduce((sum, d) => sum + d * d, 0);
            if (distance > 4.5 ** 2) return Infinity;
            const step = delta.map(Math.sign);
            const stride = delta.map(d => 1 / Math.abs(d));
            const crossing = stride.map((n, i) => n * (step[i] > 0 ? 1 - offset[i] : offset[i]));
            while (cell.some((v, i) => v !== end[i])) {
                const axis = crossing.indexOf(Math.min(...crossing));
                cell[axis] += step[axis];
                crossing[axis] += stride[axis];
                if (cell.some((v, i) => v !== end[i]) && occupied.has(cell.join(","))) {
                    return Infinity;
                }
            }
            return distance;
        }

        function* nearbyFloors(columns, halves) {
            const first = halves[0];
            const last = halves.at(-1);
            // The player must reach at least one half of this container.
            for (let x = Math.min(first.x, last.x) - 4; x <= Math.max(first.x, last.x) + 4; x++) {
                for (let z = Math.min(first.z, last.z) - 4; z <= Math.max(first.z, last.z) + 4; z++) {
                    yield* columns.get(`${x},${z}`) || [];
                }
            }
        }

        function groupReachCost(position, targets, occupied) {
            let farthest = 0;
            for (const halves of targets) {
                const nearest = Math.min(...halves.map(p => reachCost(position, p, occupied)));
                if (!Number.isFinite(nearest)) return Infinity;
                farthest = Math.max(farthest, nearest);
            }
            return farthest;
        }

        /** Fill missing group plans in world coordinates, then publish a single draft edit. */
        function fillStations() {
            const edited = helpers.readBindings();
            if (!edited) return "请先补全绑定组的识别区和储存区坐标。";
            groups = edited;
            const missing = groups.filter(g => !g.standingPlan?.points?.length);
            if (!missing.length) return "各绑定组都已有站位。";
            const bounds = mother();
            const occupied = new Map();
            const containers = [];
            for (const block of blocks.values()) {
                const halves = block.partner ? [block.position, block.partner] : [block.position];
                for (const p of halves) occupied.set(pointKey(p), block);
                if (["chest", "single", "barrel"].includes(block.kind)
                        || ["minecraft:hopper", "minecraft:shulker_box"].includes(block.blockId)) {
                    containers.push(halves);
                }
            }
            const existing = new Map();
            for (const p of [...(draft.unassignedStations || []),
                ...groups.flatMap(g => g.standingPlan?.points || [])]) {
                existing.set(pointKey(p.position), p);
            }
            const floors = new Map();
            for (const block of blocks.values()) {
                if (!standingSurface(block)) continue;
                const p = block.position;
                if (p.y + 2 > bounds.second.y || occupied.has(`${p.x},${p.y + 1},${p.z}`)
                        || occupied.has(`${p.x},${p.y + 2},${p.z}`)) continue;
                const column = `${p.x},${p.z}`;
                if (!floors.has(column)) floors.set(column, []);
                floors.get(column).push(p);
            }
            const candidates = new Map();
            for (const group of missing) {
                const {markerRegion, storageRegion} = group;
                if (![markerRegion, storageRegion].every(r => r && pointInRegion(r.first, bounds)
                        && pointInRegion(r.second, bounds))) continue;
                const storage = containers.filter(halves => halves.every(p => pointInRegion(p, storageRegion)));
                if (!storage.length) continue;
                const targets = storage.concat(containers.filter(halves =>
                    halves.some(p => pointInRegion(p, markerRegion)) && !storage.includes(halves)));
                for (const position of nearbyFloors(floors, storage[0])) {
                    const cost = groupReachCost(position, targets, occupied);
                    if (!Number.isFinite(cost)) continue;
                    const key = pointKey(position);
                    if (!candidates.has(key)) candidates.set(key, {key, position, groups: [], cost: 0});
                    const candidate = candidates.get(key);
                    candidate.groups.push(group);
                    candidate.cost = Math.max(candidate.cost, cost);
                }
            }
            const pendingGroups = new Set(missing);
            const reused = new Set();
            let added = 0;
            const ranked = [...candidates.values()].sort((a, b) => b.groups.length - a.groups.length
                || Number(existing.has(b.key)) - Number(existing.has(a.key)) || a.cost - b.cost);
            for (const candidate of ranked) {
                const needing = candidate.groups.filter(g => pendingGroups.has(g));
                if (!needing.length) continue;
                const prior = existing.get(candidate.key);
                const standingId = prior?.standingId || crypto.randomUUID();
                if (prior) reused.add(prior);
                else added++;
                if (pendingGroups.size === missing.length && plane !== viewPoint(candidate.position).x) {
                    plane = viewPoint(candidate.position).x;
                    canvas.reset();
                }
                for (const group of needing) {
                    group.standingPlan = {enabled: true, points: [{standingId,
                        position: {...candidate.position}, subregionsEnabled: false}]};
                    pendingGroups.delete(group);
                }
            }
            if (pendingGroups.size < missing.length) {
                draft.unassignedStations = (draft.unassignedStations || []).filter(p => !reused.has(p));
                writeGroups();
                notifyChanged();
            }
            const skipped = [...pendingGroups].map(g => g.name || "未命名绑定组");
            return `新增 ${added} 个站位，已关联 ${missing.length - skipped.length} 个绑定组。`
                + (skipped.length ? `请手动选点：${skipped.join("、")}。` : "");
        }

        /** @param {object|null} info @returns {void} */
        function inspectCell(info) {
            if (!inspectorCoord) return;
            const bounds = mother();
            if (!info || !bounds) {
                inspectorCoord.textContent = "悬停或点选画布查看坐标与真实方块";
                inspectorBlock.textContent = "";
                inspectorGroups.replaceChildren();
                return;
            }
            const view = viewRegion(bounds);
            const world = viewPoint({x: plane, y: view.second.y - info.y, z: view.first.z + info.x});
            inspectorCoord.textContent = `X ${world.x} · Y ${world.y} · Z ${world.z}（列 ${info.x + 1}, 行 ${info.y + 1}）`;
            const kindNames = {chest: "双箱", single: "小箱子", barrel: "木桶", slab: "半砖",
                stairs: "楼梯", checker: "附着方块", direct: "展示方块", glass: "玻璃", quartz: "方块"};
            if (info.piece) {
                const p = info.piece;
                const role = p.displayLabel || (p.kind === "slab"
                    ? (p.upper ? "上半砖" : "下半砖") : kindNames[p.kind] || p.kind);
                const idText = p.source?.blockId ? ` · ${p.source.blockId}` : "";
                inspectorBlock.textContent = `${role}${idText}`;
            } else {
                inspectorBlock.textContent = "空格";
            }
            inspectorGroups.replaceChildren();
            for (const group of groups) {
                const name = group.name || "未命名组";
                if (pointInRegion(world, group.markerRegion)) {
                    const chip = document.createElement("span");
                    chip.className = "inspector-chip is-marker";
                    chip.textContent = `识别：${name}`;
                    inspectorGroups.append(chip);
                }
                if (pointInRegion(world, group.storageRegion)) {
                    const chip = document.createElement("span");
                    chip.className = "inspector-chip is-storage";
                    chip.textContent = `储存：${name}`;
                    inspectorGroups.append(chip);
                }
            }
            const facility = (draft?.facilities || []).find(item =>
                item?.position && pointKey(item.position) === pointKey(world));
            if (facility) {
                const chip = document.createElement("span");
                chip.className = "inspector-chip is-facility";
                const ids = Array.isArray(facility.blockIds) && facility.blockIds.length
                    ? `：${facility.blockIds.join("、")}` : "";
                chip.textContent = `设施（${facility.required ? "必需" : "可选"}）${ids}`;
                inspectorGroups.append(chip);
            }
        }

        /** @param {object|null} viewed @returns {void} */
        function renderBlocksOverlay(viewed) {
            canvas.setOverlay(showBlocksOverlay && viewed ? (overlayLayer, unit) => {
                const base = {
                    x: Math.min(viewed.first.x, viewed.second.x),
                    y: Math.max(viewed.first.y, viewed.second.y),
                    z: Math.min(viewed.first.z, viewed.second.z)
                };
                for (const group of groups) {
                    const vg = viewGroup(group);
                    for (const [kind, box] of [["storage", vg.storageRegion], ["marker", vg.markerRegion]]) {
                        if (!box) continue;
                        if (base.x < Math.min(box.first.x, box.second.x)
                                || base.x > Math.max(box.first.x, box.second.x)) continue;
                        const rect = document.createElementNS("http://www.w3.org/2000/svg", "rect");
                        rect.setAttribute("class", `blocks-overlay-box is-${kind}`);
                        rect.setAttribute("x", String((Math.min(box.first.z, box.second.z) - base.z) * unit + 1));
                        rect.setAttribute("y", String((base.y - Math.max(box.first.y, box.second.y)) * unit + 1));
                        rect.setAttribute("width", String((Math.abs(box.second.z - box.first.z) + 1) * unit - 2));
                        rect.setAttribute("height", String((Math.abs(box.second.y - box.first.y) + 1) * unit - 2));
                        overlayLayer.append(rect);
                    }
                }
            } : null);
        }

        /** @returns {object} */
        function scanPayload() {
            syncGroups();
            if (!draft || groups.some(group => !group.markerRegion || !group.storageRegion)) {
                throw new Error("请为每个母版组完整绘制识别区和储存区。");
            }
            const displayMaps = effectiveDisplayMaps();
            const scanCopy = {...copy(draft), blocks: [...blocks.values()], canvasSize: size,
                markerAnchors: displayMaps.markerAnchors,
                markerRefreshMode: draft.markerRefreshMode === "before-task"
                    ? "before-task" : "manual"};
            delete scanCopy.refreshMarkersWithTemplate;
            delete scanCopy.preserveStationsOnRescan;
            if (draft.attachmentSlots) scanCopy.attachmentSlots = displayMaps.attachmentSlots;
            const value = {kind: "category-zone", name: "扫描母版", setupMode: "scan",
                scan: scanCopy,
                overallRegion: currentRegion(), bindings: groups,
                categoryOptions: helpers.readOptions()};
            const payload = Model.payload(value);
            return {area: payload.overallArea, scan: payload.scan,
                categoryOptions: payload.categoryOptions};
        }

        /** @returns {object} */
        function previousScanPayload() {
            try {
                return scanPayload().scan;
            } catch (_) {
                syncGroups();
                const fallback = copy(draft);
                fallback.templates = (fallback.templates || []).map(template => {
                    const current = groups.find(group => group.id === template.id);
                    return current
                        ? {...template, standingPlan: copy(current.standingPlan || template.standingPlan)}
                        : template;
                });
                delete fallback.refreshMarkersWithTemplate;
                delete fallback.preserveStationsOnRescan;
                fallback.markerRefreshMode = draft.markerRefreshMode === "before-task"
                    ? "before-task" : "manual";
                return fallback;
            }
        }

        /** @returns {boolean} */
        function fresh() {
            return Boolean(draft && regionKey(region(draft.area)) === regionKey(currentRegion()));
        }

        /** @returns {boolean} */
        function canSave() {
            return !active || mode.value !== "scan" || Boolean(applied && fresh() && !pending);
        }

        /** @returns {{reason: string, tone: string}} */
        function saveBlockReason() {
            if (canSave()) return {reason: "", tone: ""};
            if (pending) return {reason: "正在读取并核对游戏选区，请稍候。", tone: ""};
            if (!currentRegion()) {
                return {reason: "请先填写总选区的 6 个整数坐标，再点击下方「开始扫描」。", tone: ""};
            }
            if (!draft) {
                return {reason: "请先点击下方「开始扫描」，确认母版并应用后再保存。", tone: ""};
            }
            if (!fresh()) {
                return {reason: "总选区已改变，旧扫描已过期，请点击下方「重新扫描」并确认母版。",
                    tone: ""};
            }
            const allFailed = Boolean(draft.slices?.length)
                && draft.slices.every(slice => Boolean(slice.reason));
            if (lastConfirmEmpty || allFailed) {
                return {reason: `当前 0 / ${draft.sliceCount} 片有效，无法保存；`
                    + "请向下查看扫描面板的差异原因并校正母版。",
                tone: "error"};
            }
            return {reason: "当前母版尚未应用，请点击下方「确认母版并应用」完成核对后再保存。",
                tone: ""};
        }

        /** @param {boolean} scanning @returns {void} */
        function syncStoragePlacement(scanning) {
            if (!scanStorage) return;
            for (const row of storageRows) {
                const host = row.closest(".category-option-reveal") || row;
                if (scanning) {
                    if (host.parentElement !== scanStorage) scanStorage.append(host);
                } else if (host.parentElement !== optionsRoot) {
                    recognitionAnchor.before(host);
                }
            }
            scanStorage.hidden = !scanning;
            scanStorage.inert = !scanning;
            if (placedForScan !== scanning) {
                placedForScan = scanning;
                helpers.syncOptionState?.();
            }
        }

        /** @param {object|null|undefined} options @returns {object} */
        function normalizedRecognition(options) {
            const modeValue = options?.recognitionMode || "marker";
            const ignoreSupport = Boolean(options?.ignoreSupportBlock);
            const support = ignoreSupport
                ? String(options?.supportBlock || "").split(/[\s,，;；]+/).filter(Boolean)
                : [];
            const ignorePositions = Boolean(options?.ignoreMarkerPositions);
            const positions = ignorePositions
                ? (options?.ignoredMarkerPositions || []).map(p => [p.x, p.y, p.z])
                : [];
            const ignoreRepeated = Boolean(options?.ignoreRepeatedBlocks);
            const multiEnabled = Boolean(options?.multiItemBindingsEnabled);
            const rules = multiEnabled
                ? (options?.multiItemBindings || []).map(rule => ({
                    targetType: rule.targetType,
                    markerId: rule.targetType === "marker-id"
                        ? String(rule.markerId || "").trim() : "",
                    position: rule.targetType === "marker-id" ? null
                        : [rule.position?.x, rule.position?.y, rule.position?.z],
                    itemIds: [...new Set(String(rule.itemIds || "").trim()
                        .split(/\s+/).filter(Boolean))]
                }))
                : [];
            return {modeValue, ignoreSupport, support, ignorePositions, positions, ignoreRepeated,
                multiEnabled, rules};
        }

        /** @returns {string} */
        function verificationFingerprint() {
            if (!draft) return "";
            const globalOptions = helpers.readOptions();
            const normalizedBlocks = [...blocks.values()].map(block => ({
                position: block.position, partner: block.partner || null,
                blockId: block.blockId, kind: block.kind, facing: block.facing,
                turns: block.turns || 0, upper: Boolean(block.upper),
                displaySupport: block.displaySupport || null
            }));
            const normalizedGroups = groups.map(group => ({
                id: group.id,
                marker: regionKey(group.markerRegion),
                storage: regionKey(group.storageRegion),
                recognition: normalizedRecognition(
                    group.optionsEnabled ? (group.categoryOptions || globalOptions) : globalOptions)
            }));
            const displayMaps = effectiveDisplayMaps();
            return JSON.stringify({
                area: regionKey(currentRegion()),
                blocks: normalizedBlocks,
                groups: normalizedGroups,
                markerAnchors: displayMaps.markerAnchors,
                attachmentSlots: draft.attachmentSlots ? displayMaps.attachmentSlots : null,
                facilities: draft.facilities || []
            });
        }

        /** @param {boolean} [animate] @returns {void} */
        function update(animate = true) {
            const scanning = active && mode.value === "scan";
            syncStoragePlacement(scanning);
            const showDetails = active && (!scanning || Boolean(draft && expanded));
            helpers.reveal(panel, scanning, animate);
            helpers.reveal(details, showDetails, animate);
            configuration.disabled = !showDetails;
            toggle.hidden = !scanning || !draft;
            toggle.setAttribute("aria-expanded", String(showDetails));
            const valid = fresh();
            start.disabled = pending || !currentRegion();
            start.textContent = pending ? "正在读取游戏选区…" : draft ? "重新扫描" : "开始扫描";
            apply.disabled = pending || !valid || groups.some(group =>
                !group.markerRegion || !group.storageRegion);
            apply.textContent = applied ? "已应用当前母版" : "确认母版并应用";
            if (applied) apply.disabled = true;
            if (markerRefreshRow && markerRefreshMode) {
                const showMarkerRefresh = scanning && Boolean(draft);
                markerRefreshRow.hidden = !showMarkerRefresh;
                markerRefreshRow.inert = !showMarkerRefresh;
                markerRefreshMode.value = draft?.markerRefreshMode === "before-task"
                    ? "before-task" : "manual";
                markerRefreshMode.disabled = pending || !valid;
                syncMarkerRefreshMode?.();
            }
            if (refreshBtn) {
                const canRefresh = scanning && applied && valid;
                refreshBtn.hidden = !canRefresh;
                refreshBtn.disabled = pending || !canRefresh || groups.some(group =>
                    !group.markerRegion || !group.storageRegion);
            }
            root.querySelector(".category-scan-actions").hidden = !scanning || !draft;
            discard.disabled = pending;
            panel.setAttribute("aria-busy", String(pending));
            const bounds = mother();
            const viewed = bounds ? viewRegion(bounds) : null;
            root.dataset.scanAxis = draft?.axis || "X";
            if (viewed) {
                layer.min = String(viewed.first.x);
                layer.max = String(viewed.second.x);
                plane = Math.max(viewed.first.x, Math.min(viewed.second.x, plane));
                layer.value = String(plane);
                viewed.first.x = viewed.second.x = plane;
            }
            layer.closest("label").hidden = !scanning || !viewed
                || mother()?.first[draft.axis.toLowerCase()]
                    === mother()?.second[draft.axis.toLowerCase()];
            layer.disabled = pending || !valid;
            const positions = {};
            const displayPoints = new Set();
            const layoutCells = new Map();
            const emptyCells = new Map();
            visible = new Set();
            if (viewed) {
                const {markerAnchors, attachmentSlots} = effectiveDisplayMaps();
                for (const group of groups) {
                    const points = markerAnchors?.[group.id];
                    if (!points) continue;
                    const prior = draft.templates.find(template => template.id === group.id);
                    if (!prior || regionKey(group.markerRegion) !== regionKey(region(prior.markerArea))) {
                        continue;
                    }
                    for (const point of points) displayPoints.add(pointKey(point));
                    const item = attachmentSlots?.[group.id];
                    if (item && points.length === 1) {
                        for (const [position, icon] of [[points[0], "direct"], [item, "checker"]]) {
                            const key = pointKey(position);
                            layoutCells.set(key, icon);
                            const p = viewPoint(position);
                            if (p.x === plane) emptyCells.set(key, {icon, x: p.z - viewed.first.z,
                                y: viewed.second.y - p.y});
                        }
                    }
                }
                const supports = new Set();
                for (const block of blocks.values()) {
                    if (block.displaySupport) supports.add(pointKey(block.displaySupport));
                }
                for (const [id, block] of blocks) {
                    let p = viewPoint(block.position);
                    const partner = block.partner ? viewPoint(block.partner) : null;
                    const fromPartner = p.x !== plane && partner?.x === plane;
                    if (fromPartner) p = partner;
                    if (p.x !== plane) continue;
                    visible.add(id);
                    const key = pointKey(fromPartner ? block.partner : block.position);
                    const other = !fromPartner && partner?.x === plane && pointKey(block.partner);
                    emptyCells.delete(key);
                    emptyCells.delete(other);
                    const isDoubleChest = block.kind === "chest" || Boolean(block.partner);
                    const manualOverride = isManualNonDisplay(id, block);
                    const layoutIcon = layoutCells.get(key) || layoutCells.get(other);
                    const inSlot = displayPoints.has(key) || displayPoints.has(other);
                    const support = block.displaySupport && pointKey(block.displaySupport);
                    const attached = support && key !== support && other !== support;
                    let displayArt = null;
                    let displayLabel = null;
                    const isSupport = !isDoubleChest && !manualOverride && (layoutIcon === "direct"
                        || !layoutIcon && (supports.has(key) || supports.has(other)) && !attached);
                    if (!isDoubleChest && !manualOverride) {
                        if (layoutIcon === "checker") {
                            displayArt = "checker";
                            displayLabel = "附着方块";
                        } else if (isSupport) {
                            displayArt = "direct";
                            displayLabel = "展示方块 · 支撑方块";
                        } else if (attached || block.kind === "checker") {
                            displayArt = "checker";
                            displayLabel = "附着方块";
                        } else if (inSlot) {
                            displayArt = "direct";
                            displayLabel = "展示方块";
                        }
                    }
                    positions[id] = {kind: block.kind === "chest" && partner?.x !== p.x
                        ? "single" : block.kind,
                    x: p.z - viewed.first.z, y: viewed.second.y - p.y, turns: block.turns,
                    upper: block.upper, source: copy(block), fromPartner,
                    displayArt, displayLabel, isSupport};
                }
            }
            canvas.render(scanning ? viewed : null, positions, pending || !valid, !applied,
                size, emptyCells.values());
            renderBlocksOverlay(scanning ? viewed : null);
            annotations.render(scanning ? viewed : null, pending || !valid);
            results.replaceChildren();
            for (const slice of draft?.slices || []) {
                if (!slice.reason) continue;
                const row = document.createElement("li");
                const p = slice.origin;
                row.textContent = `第 ${slice.index + 1} 片 (${p.x}, ${p.y}, ${p.z})：${slice.reason}`;
                results.append(row);
            }
            if (!pending) {
                const good = draft?.slices?.filter(slice => !slice.reason).length || 0;
                const skippedGroups = (draft?.slices || []).reduce(
                    (sum, slice) => sum + (slice.skippedTemplateIds?.length || 0), 0
                );
                if (!currentRegion()) {
                    status.textContent = "请填写总选区的 6 个整数坐标。";
                } else if (draft && !valid) {
                    status.textContent = "总选区已改变，旧扫描已过期，请重新扫描。";
                } else if (!draft) {
                    status.textContent = "填写总选区后开始扫描。需保持游戏世界与完整选区已加载。";
                } else if (applied && lastRefreshSummary) {
                    const s = lastRefreshSummary;
                    const parts = [];
                    if (s.recoveredGroups > 0) parts.push(`恢复 ${s.recoveredGroups} 组`);
                    if (s.updatedDisplayBlocks > 0) parts.push(`更新 ${s.updatedDisplayBlocks} 个展示方块`);
                    if (s.skippedGroups > 0) parts.push(`跳过 ${s.skippedGroups} 个空展示位`);
                    const suffix = parts.length ? `（${parts.join("，")}）` : "";
                    status.textContent = `已按当前母版刷新：${s.validSlices} / ${s.totalSlices} 片有效${suffix}。请点击保存坐标。`;
                } else if (applied) {
                    status.textContent = skippedGroups > 0
                        ? `已应用：${good} / ${draft.sliceCount} 片有效`
                            + `（已跳过 ${skippedGroups} 个空展示位）。可保存。`
                        : `已应用：${good} / ${draft.sliceCount} 片有效。异常片留空，可保存。`;
                } else if (lastStationPreservation && (lastStationPreservation.skippedReason
                        || lastStationPreservation.matchedGroups > 0
                        || lastStationPreservation.preservedStations > 0
                        || lastStationPreservation.unassignedStations > 0)) {
                    const p = lastStationPreservation;
                    if (p.skippedReason) {
                        status.textContent = `重新扫描完成：${p.skippedReason}。请确认母版并应用。`;
                    } else {
                        const extra = p.unassignedStations > 0
                            ? `，另有 ${p.unassignedStations} 个站位转入未关联站位（请在「站位」中重新勾选）`
                            : "";
                        status.textContent = `重新扫描完成：已保留 ${p.matchedGroups} 个绑定组的站位`
                            + `（${p.preservedStations} 个站位点）${extra}。请确认母版并应用。`;
                    }
                } else {
                    status.textContent = "母版待确认。摆放方块校正几何，在绑定区域和站位中校正范围与脚下方块；"
                        + "确认时重新读取每片现场标记。";
                }
            }
            const blocked = saveBlockReason();
            helpers.setSaveEnabled(canSave(), blocked.reason, blocked.tone);
        }

        /** @returns {void} */
        function changed() {
            if (pending) { generation++; pending = false; }
            applied = false;
            lastConfirmEmpty = false;
            appliedFingerprint = "";
            pendingRefreshSave = false;
            lastRefreshSummary = null;
            lastStationPreservation = null;
            if (draft) draft.slices = [];
            helpers.changed();
            update(false);
        }

        /** @returns {void} */
        function notifyChanged() {
            if (applied && verificationFingerprint() === appliedFingerprint) {
                helpers.changed();
                update(false);
                return;
            }
            changed();
        }

        /** @param {object} positions @param {object|null} nextSize @returns {void} */
        function changeBlocks(positions, nextSize) {
            if (!draft) return;
            const view = viewRegion(mother());
            const next = new Map(blocks);
            for (const id of visible) if (!positions[id]) next.delete(id);
            for (const [id, piece] of Object.entries(positions)) {
                if (!piece) { next.delete(id); continue; }
                const old = piece.source || blocks.get(id);
                let p = viewPoint({x: plane, y: view.second.y - piece.y,
                    z: view.first.z + piece.x});
                const depthPair = old?.partner && viewPoint(old.partner).x
                    !== viewPoint(old.position).x;
                let partner = null;
                if (depthPair) {
                    const anchor = piece.fromPartner ? old.partner : old.position;
                    const delta = {x: p.x - anchor.x, y: p.y - anchor.y, z: p.z - anchor.z};
                    p = {x: old.position.x + delta.x, y: old.position.y + delta.y,
                        z: old.position.z + delta.z};
                    partner = {x: old.partner.x + delta.x, y: old.partner.y + delta.y,
                        z: old.partner.z + delta.z};
                } else if (piece.kind === "chest") {
                    partner = viewPoint({x: plane, y: view.second.y - piece.y,
                        z: view.first.z + piece.x + 1});
                }
                const ids = {single: "chest", chest: "chest", barrel: "barrel",
                    slab: "quartz_slab", stairs: "quartz_stairs", glass: "glass",
                    direct: "cyan_terracotta", checker: "item_frame", quartz: "quartz_block"};
                const moved = Boolean(old && (p.x !== old.position.x
                    || p.y !== old.position.y || p.z !== old.position.z));
                const wasAttached = Boolean(old?.displaySupport
                    && pointKey(old.displaySupport) !== pointKey(old.position));
                const displaySupport = moved ? null : (old?.displaySupport || null);
                const resolvedKind = depthPair ? "chest"
                    : moved && wasAttached ? "checker" : piece.kind;
                next.set(id, {position: p, partner, displaySupport,
                    blockId: old?.blockId || "minecraft:" + ids[resolvedKind],
                    kind: resolvedKind,
                    facing: resolvedKind === "stairs"
                        ? ["north", "east", "south", "west"][piece.turns || 0]
                        : old?.facing || (draft.axis === "X" ? "east" : "north"),
                    turns: piece.turns || 0, upper: Boolean(piece.upper)});
            }
            const bounds = mother();
            const occupied = new Set();
            for (const block of next.values()) {
                for (const point of [block.position, block.partner].filter(Boolean)) {
                    const key = JSON.stringify(point);
                    if (occupied.has(key) || ["x", "y", "z"].some(axis =>
                        point[axis] < bounds.first[axis] || point[axis] > bounds.second[axis])) {
                        update(false);
                        status.textContent = "方块越出母版范围或与其他方块重叠，已恢复原位置。";
                        return;
                    }
                    occupied.add(key);
                }
            }
            blocks = next;
            size = nextSize;
            notifyChanged();
        }

        /** @param {object} scan @returns {void} */
        function acceptScan(scan) {
            draft = copy(scan);
            groups = Model.scanBindings(scan);
            blocks = new Map(scan.blocks.map((block, index) => ["block-" + index, copy(block)]));
            scanOrigins = new Map(scan.blocks.map((block, index) =>
                ["block-" + index, pointKey(block.position)]));
            plane = viewRegion(mother()).first.x;
            size = scan.canvasSize || null;
            canvas.reset();
            annotations.reset();
            inspectCell(null);
            writeGroups();
        }

        /** @param {"preview"|"confirm"|"refresh"} action @returns {Promise<void>} */
        async function requestScan(action) {
            if (pending || !currentRegion()) return;
            const confirming = action === "confirm" || action === "refresh";
            const refreshing = action === "refresh";
            if (refreshing && !draft) return;
            let request;
            try {
                if (refreshing) {
                    request = {...scanPayload(), refreshMarkers: true};
                } else if (confirming) {
                    request = scanPayload();
                } else {
                    const value = currentRegion();
                    request = {area: {firstX: value.first.x, firstY: value.first.y,
                        firstZ: value.first.z, secondX: value.second.x,
                        secondY: value.second.y, secondZ: value.second.z},
                    categoryOptions: {...helpers.readOptions(), recognitionMode: "marker"}};
                    delete request.categoryOptions.expansionDirection;
                    delete request.categoryOptions.expansionStep;
                    if (draft) {
                        request.previousScan = previousScanPayload();
                    }
                }
            } catch (error) { status.textContent = error.message; return; }
            const key = regionKey(currentRegion());
            const requestId = ++generation;
            let failure = "";
            pending = true;
            lastConfirmEmpty = false;
            status.textContent = refreshing ? "正在按当前母版刷新现场展示物…"
                : confirming ? "正在按最终母版逐片核对…" : "正在读取游戏选区…";
            update(false);
            try {
                const result = await window.Stowling.request("/v1/category-zones/scan", {
                    method: "POST", headers: {"Content-Type": "application/json"},
                    body: JSON.stringify(request)
                });
                if (requestId !== generation || mode.value !== "scan"
                        || key !== regionKey(currentRegion())) return;
                acceptScan(result.scan);
                let nextOptions = copy(request.categoryOptions);
                const detectedSupports = !confirming && Array.isArray(result.detectedSupportBlockIds)
                    ? result.detectedSupportBlockIds.map(id => String(id).trim()).filter(Boolean)
                    : [];
                if (detectedSupports.length) {
                    const existing = nextOptions.ignoreSupportBlock
                        ? String(nextOptions.supportBlock || "").split(/[\s,，;；]+/).filter(Boolean)
                        : [];
                    const merged = [...new Set([...existing, ...detectedSupports])];
                    nextOptions = {...nextOptions, ignoreSupportBlock: true,
                        supportBlock: merged.join("\n")};
                }
                scanOptions = copy(nextOptions);
                helpers.writeOptions(nextOptions);
                applied = confirming && result.bindings.length > 0;
                lastConfirmEmpty = confirming && result.bindings.length === 0;
                appliedFingerprint = applied ? verificationFingerprint() : "";
                pendingRefreshSave = refreshing && applied;
                lastRefreshSummary = refreshing ? (result.refreshSummary || null) : null;
                lastStationPreservation = !confirming ? (result.stationPreservation || null) : null;
                if (applied) appliedSnapshot = {scan: copy(draft),
                    bindings: copy(groups), options: copy(nextOptions)};
                helpers.changed();
                if (confirming && !result.bindings.length) {
                    failure = "所有片均未通过核对，请根据下方差异校正母版。";
                }
            } catch (error) {
                if (requestId === generation) failure = error.message || "扫描失败，请重试。";
            } finally {
                void diagnostics.refresh();
                if (requestId === generation) {
                    pending = false;
                    update(false);
                    if (failure) status.textContent = failure;
                }
            }
        }

        /** @param {object} value @param {string} kind @returns {void} */
        function load(value, kind) {
            if (kind === "category-zone") void diagnostics.refresh();
            generation++;
            pending = false;
            selectedId = value.id;
            active = kind === "category-zone";
            baseline = copy(value);
            manual = {bindings: copy(value.bindings || []), options: helpers.readOptions()};
            draft = null;
            expanded = false;
            applied = false;
            lastConfirmEmpty = false;
            scanOptions = helpers.readOptions();
            appliedSnapshot = null;
            appliedFingerprint = "";
            placedForScan = null;
            scanOrigins = new Map();
            pendingRefreshSave = false;
            lastRefreshSummary = null;
            lastStationPreservation = null;
            inspectCell(null);
            if (active && value.scan) {
                acceptScan(value.scan);
                applied = value.scanApplied ?? Boolean(value.scan.slices?.length);
                if (applied) {
                    appliedSnapshot = {scan: copy(draft), bindings: copy(groups),
                        options: copy(scanOptions)};
                }
            }
            mode.value = value.setupMode || (value.scan ? "scan" : "manual");
            previousMode = mode.value;
            syncSelect();
            update(false);
            if (applied) appliedFingerprint = verificationFingerprint();
        }

        /** @returns {object} */
        function snapshot() {
            if (mode.value !== "scan") return {setupMode: "manual", scan: null};
            let scan = draft ? copy(draft) : null;
            if (scan) {
                scan = scanPayload().scan;
            }
            const result = {setupMode: "scan", scan, scanApplied: canSave()};
            if (pendingRefreshSave && scan) {
                result.reverifyScanOnSave = true;
            }
            return result;
        }

        start.addEventListener("click", () => requestScan("preview"));
        apply.addEventListener("click", () => requestScan("confirm"));
        refreshBtn?.addEventListener("click", () => requestScan("refresh"));
        discard.addEventListener("click", () => {
            pendingRefreshSave = false;
            lastRefreshSummary = null;
            lastStationPreservation = null;
            const restore = {...copy(baseline), ...(appliedSnapshot ? {
                scan: copy(appliedSnapshot.scan), bindings: copy(appliedSnapshot.bindings),
                categoryOptions: copy(appliedSnapshot.options), setupMode: "scan", scanApplied: true
            } : {scan: null, bindings: copy(manual.bindings),
                categoryOptions: copy(manual.options)})};
            helpers.writeBindings(restore.bindings || []);
            helpers.writeOptions(restore.categoryOptions || manual.options);
            load(restore, "category-zone");
            mode.value = "scan";
            syncSelect();
            update(false);
            start.focus();
            helpers.changed();
        });
        toggle.addEventListener("click", () => { expanded = !expanded; update(); });
        overlayToggle?.addEventListener("input", event => event.stopPropagation());
        overlayToggle?.addEventListener("change", event => {
            event.stopPropagation();
            showBlocksOverlay = overlayToggle.checked;
            const bounds = mother();
            const viewed = bounds ? viewRegion(bounds) : null;
            if (viewed) viewed.first.x = viewed.second.x = plane;
            renderBlocksOverlay(active && mode.value === "scan" ? viewed : null);
        });
        layer.addEventListener("change", () => {
            if (!layer.value || !layer.validity.valid) return;
            plane = Number(layer.value);
            canvas.reset();
            update(false);
        });
        for (const eventName of ["input", "change"]) {
            root.addEventListener(eventName, event => {
                if (synchronizing || !active || mode.value !== "scan"
                        || event.target === layer) return;
                const inStorage = Boolean(event.target.closest("#category-scan-storage"));
                const inDetails = Boolean(event.target.closest("#category-details"));
                if (!inStorage && !inDetails) return;
                if (inDetails) syncGroups();
                if (draft) scanOptions = helpers.readOptions();
                if (inStorage && !draft) {
                    helpers.changed();
                    return;
                }
                notifyChanged();
            });
        }
        root.querySelectorAll('[id^="category-overall-"]').forEach(input => {
            input.addEventListener("input", () => { generation++; pending = false; update(false); });
        });
        // Library selection and new-resource creation invalidate outstanding reads before load().
        document.addEventListener("stowling:scan-invalidate", () => {
            generation++;
            pending = false;
        });
        root.addEventListener("click", event => {
            if (!active || !draft || mode.value !== "scan") return;
            if (event.target.closest("#add-category-binding, .category-binding-remove, "
                    + "[id$='add-rule'], [id$='add-position'], .category-rule-remove")) {
                syncGroups();
                notifyChanged();
            }
        });
        return {load, snapshot, canSave, refresh: () => update(false),
            markChanged: () => {
                if (active && draft && mode.value === "scan" && !synchronizing) {
                    syncGroups();
                    notifyChanged();
                }
            },
            selectedId: () => selectedId};
    }

    window.StowlingCoordinateScan = {create, regionKey};
})();
