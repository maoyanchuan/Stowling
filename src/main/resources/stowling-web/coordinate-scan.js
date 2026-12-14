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
        const modeRow = helpers.setupRow || root.querySelector("#category-setup-row")
            || document.querySelector("#category-setup-row");
        const mode = modeRow.querySelector("#category-setup-mode");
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
        const tabsBar = root.querySelector("#category-scan-tabs");
        const tabButtons = Array.from(root.querySelectorAll("#category-scan-tabs [data-scan-tab]"));
        const canvasTabBadge = root.querySelector("#scan-tab-canvas-badge");
        const overallCard = root.querySelector("#category-region-overall-card");
        const setupCard = root.querySelector("#category-scan-setup-card");
        const canvasStage = root.querySelector("#category-scan-canvas-stage");
        const rulesPanel = root.querySelector("#category-scan-rules-panel");
        const rescanBtn = root.querySelector("#category-scan-rescan");
        const openCanvasBtn = root.querySelector("#category-scan-open-canvas");
        const fullscreenBtn = root.querySelector("#category-scan-fullscreen");
        const fullscreenExitBtn = root.querySelector("#category-scan-fullscreen-exit");
        const fullscreenTitle = root.querySelector("#category-scan-fullscreen-title");
        const fullscreenSaveBtn = root.querySelector("#category-scan-fullscreen-save");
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
        let scanTab = "setup";
        let fullscreen = false;
        let lastCanvasVisible = null;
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
        () => helpers.validStations(), viewPoint, stationRecommendations, applyStations, point => {
            plane = viewPoint(point).x;
            update(false);
        }, region);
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
            if (mode.value === "scan") scanTab = draft ? "canvas" : "setup";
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
            const fields = [...root.querySelectorAll('input[id^="category-overall-"]')];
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

        function displayCells() {
            const cells = new Set();
            const {markerAnchors, attachmentSlots} = effectiveDisplayMaps();
            for (const group of groups) {
                const prior = draft.templates.find(t => t.id === group.id);
                if (prior && regionKey(group.markerRegion) === regionKey(region(prior.markerArea))) {
                    for (const p of markerAnchors[group.id] || []) cells.add(pointKey(p));
                    if (attachmentSlots[group.id]) cells.add(pointKey(attachmentSlots[group.id]));
                }
            }
            for (const [id, block] of blocks) {
                if (isManualNonDisplay(id, block)) continue;
                if (block.displaySupport) cells.add(pointKey(block.displaySupport));
                if (block.displaySupport || ["direct", "checker"].includes(block.kind)) {
                    cells.add(pointKey(block.position));
                }
                // Legacy mothers can identify a single display solely by its marker area.
                if (groups.some(g => g.markerRegion && pointKey(g.markerRegion.first) ===
                        pointKey(g.markerRegion.second) && pointInRegion(block.position, g.markerRegion))) {
                    cells.add(pointKey(block.position));
                }
            }
            return cells;
        }

        function standingSurfaceRank(block) {
            if (!block.blockId.startsWith("minecraft:")) return -1;
            if (["chest", "single"].includes(block.kind)) return 2;
            if (["slab", "stairs"].includes(block.kind)) return 1;
            const name = block.blockId.slice("minecraft:".length);
            return (fullFloors.has(name)
                || /_(?:planks|log|wood|wool|concrete|terracotta|stained_glass|bricks|shulker_box)$/.test(name))
                ? 0 : -1;
        }

        function surfaceHeight(block, dx, dz) {
            if (["chest", "single"].includes(block.kind)) return 0.875;
            if (block.upper) return 1;
            if (block.kind === "slab") return 0.5;
            if (block.kind !== "stairs") return 1;
            // The player is 0.6 blocks wide. Any overlap with the high tread lifts both feet.
            const uphill = {east: dx, west: 1 - dx, south: dz, north: 1 - dz}[block.facing];
            return uphill + 0.3 > 0.5 ? 1 : 0.5;
        }

        function clearRay(eye, hit, solidOccupied) {
            const cell = eye.map(Math.floor);
            const end = hit.map(Math.floor);
            const delta = hit.map((v, i) => v - eye[i]);
            const stride = delta.map(d => 1 / Math.abs(d));
            const crossing = delta.map((d, i) => d === 0 ? Infinity :
                (cell[i] + Number(d > 0) - eye[i]) / d);
            while (cell.some((v, i) => v !== end[i])) {
                const axis = crossing.indexOf(Math.min(...crossing));
                cell[axis] += Math.sign(delta[axis]);
                crossing[axis] += stride[axis];
                if (cell.some((v, i) => v !== end[i]) && solidOccupied.has(cell.join(","))) return false;
            }
            return true;
        }

        function halfCost(eye, p, solidOccupied) {
            const origin = [p.x, p.y, p.z];
            const closest = eye.map((v, i) => Math.max(origin[i], Math.min(origin[i] + 1, v)));
            const distance = hit => hit.reduce((sum, v, i) => sum + (v - eye[i]) ** 2, 0);
            const nearest = distance(closest);
            if (nearest > 4.5 ** 2) return Infinity;
            const lo = origin.map(n => n + 0.001);
            const hi = origin.map(n => n + 0.999);
            const inner = eye.map((v, i) => Math.max(lo[i], Math.min(hi[i], v)));
            if (clearRay(eye, inner, solidOccupied)) return nearest;
            // A blocked nearest corner can still leave part of a facing surface exposed.
            let best = Infinity;
            for (let axis = 0; axis < 3; axis++) {
                if (eye[axis] >= lo[axis] && eye[axis] <= hi[axis]) continue;
                const u = (axis + 1) % 3, v = (axis + 2) % 3;
                for (const a of [0.02, 0.5, 0.98]) for (const b of [0.02, 0.5, 0.98]) {
                    const hit = [...inner];
                    hit[u] = lo[u] + a * (hi[u] - lo[u]);
                    hit[v] = lo[v] + b * (hi[v] - lo[v]);
                    const cost = distance(hit);
                    if (cost <= 4.5 ** 2 && cost < best && clearRay(eye, hit, solidOccupied)) best = cost;
                }
            }
            return best;
        }

        function reachFrom(block, dx, dz, targets, solidOccupied, bounds) {
            const {x, y, z} = block.position;
            const height = surfaceHeight(block, dx, dz);
            for (let bx = Math.floor(x + dx - 0.3); bx <= Math.floor(x + dx + 0.3); bx++) {
                for (let bz = Math.floor(z + dz - 0.3); bz <= Math.floor(z + dz + 0.3); bz++) {
                    if (!pointInRegion({x: bx, y, z: bz}, bounds)) return Infinity;
                    if (bx === x && bz === z) continue;
                    for (let by = Math.floor(y + height); by <= Math.floor(y + height + 1.8); by++) {
                        if (solidOccupied.has(`${bx},${by},${bz}`)) return Infinity;
                    }
                }
            }
            const eye = [x + dx, y + height + 1.62, z + dz];
            let worst = 0;
            for (const halves of targets) {
                const cost = Math.min(...halves.map(p => halfCost(eye, p, solidOccupied)));
                if (!Number.isFinite(cost)) return Infinity;
                worst = Math.max(worst, cost);
            }
            return worst;
        }

        function evaluateFloor(block, surfaceRank, targets, solidOccupied, bounds) {
            const costAt = (x, z) => reachFrom(block, x, z, targets, solidOccupied, bounds);
            const centerCost = costAt(0.5, 0.5);
            if (centerCost > 4.35 ** 2) return null;
            let worstCost = centerCost;
            for (const [dx, dz] of [[0.35, 0.35], [0.65, 0.35], [0.35, 0.65], [0.65, 0.65]]) {
                const cost = costAt(dx, dz);
                if (cost > 4.45 ** 2) return null;
                worstCost = Math.max(worstCost, cost);
            }
            return {tier: surfaceRank === 2 ? 1 : 0, surfaceRank, cost: worstCost,
                chestTop: surfaceRank === 2};
        }

        function stationRecommendations(replace) {
            const edited = helpers.readBindings();
            if (!edited) return {applied: 0, added: 0, extremeCount: 0, skipped: [],
                edgeNotes: new Map(), firstPosition: null,
                message: "请先补全绑定组的识别区和储存区坐标。"};
            groups = edited;
            if (!replace && groups.every(g => g.standingPlan?.points?.length)) {
                return {applied: 0, added: 0, extremeCount: 0, skipped: [],
                    edgeNotes: new Map(), firstPosition: null,
                    message: "所有绑定组都已有站位；如需全部重新生成，请点「重配全部站位」。"};
            }
            const bounds = mother(), displays = displayCells();
            const solidOccupied = new Map(), containers = [], columns = new Map();
            for (const block of blocks.values()) {
                const halves = block.partner ? [block.position, block.partner] : [block.position];
                if (block.kind !== "checker") {
                    halves.forEach(p => solidOccupied.set(pointKey(p), block));
                }
                if (["chest", "single", "barrel"].includes(block.kind)
                        || ["minecraft:hopper", "minecraft:shulker_box"].includes(block.blockId)) {
                    containers.push(halves);
                }
            }
            const walkable = [], chestTops = new Map();
            for (const block of blocks.values()) {
                const surfaceRank = standingSurfaceRank(block);
                if (surfaceRank < 0) continue;
                const cells = block.partner ? [block.position, block.partner] : [block.position];
                for (const p of cells) {
                    if (p.y + 2 > bounds.second.y) continue;
                    if ([0, 1, 2].some(dy => displays.has(pointKey({...p, y: p.y + dy})))) continue;
                    if ([1, 2].some(dy => solidOccupied.has(pointKey({...p, y: p.y + dy})))) continue;
                    const entry = {block: {...block, position: p}, surfaceRank};
                    if (surfaceRank < 2) {
                        walkable.push(entry);
                        const key = `${p.x},${p.z}`;
                        if (!columns.has(key)) columns.set(key, []);
                        columns.get(key).push(entry);
                    } else {
                        chestTops.set(pointKey(p), entry);
                    }
                }
            }
            // Only allow chest tops reachable within 2 walking steps of a real floor/stairs/slab.
            let frontier = walkable.map(e => e.block.position);
            for (let step = 0; step < 2 && frontier.length && chestTops.size; step++) {
                const nextFrontier = [];
                for (const u of frontier) {
                    for (const [dx, dz] of [[1, 0], [-1, 0], [0, 1], [0, -1]]) {
                        for (const dy of [-1, 0, 1]) {
                            const key = `${u.x + dx},${u.y + dy},${u.z + dz}`;
                            const entry = chestTops.get(key);
                            if (!entry) continue;
                            chestTops.delete(key);
                            const colKey = `${entry.block.position.x},${entry.block.position.z}`;
                            if (!columns.has(colKey)) columns.set(colKey, []);
                            columns.get(colKey).push(entry);
                            nextFrontier.push(entry.block.position);
                        }
                    }
                }
                frontier = nextFrontier;
            }
            const existing = new Set((draft.unassignedStations || []).map(p => pointKey(p.position)));
            const rows = [], candidates = new Map();
            for (const group of groups) {
                const points = group.standingPlan?.points || [];
                points.forEach(p => existing.add(pointKey(p.position)));
                if (points.length && !replace) continue;
                for (const [index, old] of (points.length ? points : [null]).entries()) {
                    const row = {groupId: group.id, name: group.name, index, old,
                        onDisplay: old && displays.has(pointKey(old.position))};
                    rows.push(row);
                    const sub = old && (old.subregionsEnabled ?? Boolean(old.storageArea || old.markerArea));
                    const storage = sub && old.storageArea ? region(old.storageArea) : group.storageRegion;
                    const markers = sub && old.markerArea ? region(old.markerArea) : group.markerRegion;
                    if (![storage, markers].every(r => r && pointInRegion(r.first, bounds)
                            && pointInRegion(r.second, bounds))) continue;
                    const bins = containers.filter(halves => halves.every(p => pointInRegion(p, storage)));
                    if (!bins.length) continue;
                    const targets = bins.concat(containers.filter(h =>
                        !bins.includes(h) && h.some(p => pointInRegion(p, markers))));
                    const first = bins[0][0], last = bins[0].at(-1);
                    for (let x = Math.min(first.x, last.x) - 5; x <= Math.max(first.x, last.x) + 5; x++) {
                        for (let z = Math.min(first.z, last.z) - 5; z <= Math.max(first.z, last.z) + 5; z++) {
                            for (const {block, surfaceRank} of columns.get(`${x},${z}`) || []) {
                                if (block.position.y < first.y - 7 || block.position.y > first.y + 3) continue;
                                const key = pointKey(block.position);
                                if (points.some((p, i) => i !== index && pointKey(p.position) === key)) continue;
                                const match = evaluateFloor(block, surfaceRank, targets, solidOccupied, bounds);
                                if (!match) continue;
                                if (!candidates.has(key)) candidates.set(key, {key, block, surfaceRank, matches: []});
                                candidates.get(key).matches.push({row, ...match});
                            }
                        }
                    }
                }
            }
            // Regular walkable floors/stairs/slabs compete together first; chest tops are fallback only.
            const assigned = new Set();
            for (const tier of [0, 1]) {
                for (;;) {
                    let best = null;
                    for (const candidate of candidates.values()) {
                        const owners = new Set();
                        const matches = candidate.matches.filter(m => {
                            if (m.tier !== tier || m.row.next || owners.has(m.row.groupId)
                                    || assigned.has(m.row.groupId + ":" + candidate.key)) return false;
                            owners.add(m.row.groupId);
                            return true;
                        });
                        if (!matches.length) continue;
                        const cost = Math.max(...matches.map(m => m.cost));
                        const p = candidate.block.position;
                        const move = matches.reduce((sum, m) => {
                            if (!m.row.old) return sum;
                            const old = m.row.old.position;
                            return sum + (p.x - old.x) ** 2 + (p.y - old.y) ** 2 + (p.z - old.z) ** 2;
                        }, 0);
                        const rank = matches.length;
                        const reuse = Number(existing.has(candidate.key));
                        const surface = candidate.surfaceRank;
                        if (!best || rank > best.rank || rank === best.rank &&
                                (move < best.move || move === best.move &&
                                (reuse > best.reuse || reuse === best.reuse &&
                                (surface < best.surface || surface === best.surface && cost < best.cost)))) {
                            best = {candidate, matches, rank, reuse, move, surface, cost};
                        }
                    }
                    if (!best) break;
                    for (const m of best.matches) {
                        Object.assign(m.row, {next: best.candidate.block.position,
                            chestTop: m.chestTop});
                        assigned.add(m.row.groupId + ":" + best.candidate.key);
                    }
                    existing.add(best.candidate.key);
                }
            }
            const changes = rows.filter(r => r.next
                && (!r.old || pointKey(r.old.position) !== pointKey(r.next)));
            const skipped = [...new Set(rows.filter(r => !r.next).map(r => r.name))];
            let removedDisplayUnassigned = 0;
            if (replace && draft.unassignedStations?.length) {
                const kept = draft.unassignedStations.filter(old => !displays.has(pointKey(old.position)));
                removedDisplayUnassigned = draft.unassignedStations.length - kept.length;
                if (removedDisplayUnassigned) draft.unassignedStations = kept;
            }
            const added = applyStations(changes);
            if (!changes.length && removedDisplayUnassigned) {
                writeGroups();
                notifyChanged();
            }
            const edgeNotes = new Map();
            for (const row of rows) {
                if (row.next && row.chestTop) {
                    edgeNotes.set(row.groupId, {name: row.name, direction: "踩在箱子顶部开箱"});
                }
            }
            const chestTopCount = changes.filter(r => r.chestTop).length;
            const totalStations = new Set([
                ...(draft.unassignedStations || []).map(p => pointKey(p.position)),
                ...groups.flatMap(g => (g.standingPlan?.points || []).map(p => pointKey(p.position)))
            ]).size;
            let message;
            if (replace) {
                if (!changes.length && !removedDisplayUnassigned) {
                    message = skipped.length
                        ? "没有可自动替换的站位。"
                        : "当前全部站位都已是推荐位置，无需调整。";
                } else {
                    const base = changes.length
                        ? `已重配 ${changes.length} 个绑定组（当前共 ${totalStations} 个站位）`
                        : `已清理 ${removedDisplayUnassigned} 个位于展示格的未关联站位`;
                    const extra = chestTopCount
                        ? `，其中 ${chestTopCount} 个组因周围无可用地板已落位在箱子顶部` : "";
                    message = `${base}${extra}。点站位可逐个核对或微调。`;
                }
            } else if (changes.length) {
                const extra = chestTopCount
                    ? `，其中 ${chestTopCount} 个组因周围无可用地板已落位在箱子顶部` : "";
                message = `已补齐 ${changes.length} 个绑定组（新增 ${added} 个站位）${extra}。点站位可逐个核对或微调。`;
            } else {
                message = "没有找到可站立的方块。";
            }
            if (skipped.length) {
                message += `以下组附近无合适站立格，请手动选点：${skipped.join("、")}。`;
            }
            const firstPosition = changes[0]?.next || rows.find(r => r.next)?.next || null;
            return {applied: changes.length, added, extremeCount: chestTopCount,
                skipped, edgeNotes, firstPosition, message};
        }

        function applyStations(rows) {
            if (!rows.length) return 0;
            // Read again: previewing or changing the displayed slice can refresh the editor.
            groups = helpers.readBindings();
            const known = new Map();
            for (const p of [...(draft.unassignedStations || []),
                ...groups.flatMap(g => g.standingPlan?.points || [])]) known.set(pointKey(p.position), p);
            const reused = new Set();
            let added = 0;
            for (const row of rows) {
                const group = groups.find(g => g.id === row.groupId);
                const key = pointKey(row.next);
                if (!known.has(key)) {
                    known.set(key, {standingId: crypto.randomUUID()});
                    added++;
                }
                const target = known.get(key);
                reused.add(target);
                const plan = group.standingPlan ||= {points: []};
                plan.enabled = true;
                plan.points[row.index] = {...(plan.points[row.index] || {subregionsEnabled: false}),
                    position: {...row.next}, standingId: target.standingId};
            }
            draft.unassignedStations = (draft.unassignedStations || []).filter(p => !reused.has(p));
            plane = viewPoint(rows[0].next).x;
            writeGroups();
            notifyChanged();
            return added;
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
            const showStorage = scanning && scanTab === "rules";
            scanStorage.hidden = !showStorage;
            scanStorage.inert = !showStorage;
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

        /** @returns {void} */
        function syncFullscreenUi() {
            if (canvasStage) canvasStage.dataset.fullscreen = String(fullscreen);
            document.body.dataset.canvasFullscreen = String(fullscreen);
            if (fullscreenBtn) {
                fullscreenBtn.setAttribute("aria-pressed", String(fullscreen));
                const label = fullscreenBtn.querySelector("span");
                if (label) label.textContent = fullscreen ? "退出全屏" : "全屏画布";
                else fullscreenBtn.textContent = fullscreen ? "退出全屏" : "全屏画布";
            }
            if (fullscreenExitBtn) fullscreenExitBtn.hidden = !fullscreen;
            if (fullscreenTitle) {
                fullscreenTitle.hidden = !fullscreen;
                fullscreenTitle.textContent = helpers.getTitle?.() || "母版画布";
            }
            if (fullscreenSaveBtn) fullscreenSaveBtn.hidden = !fullscreen;
        }

        /** @param {boolean} next @param {boolean} [autoFit] @returns {void} */
        function setFullscreen(next, autoFit = false) {
            const allowed = active && mode.value === "scan" && Boolean(draft) && scanTab === "canvas";
            const target = Boolean(next && allowed);
            if (fullscreen === target) {
                syncFullscreenUi();
                return;
            }
            fullscreen = target;
            syncFullscreenUi();
            if (fullscreen && autoFit) {
                window.requestAnimationFrame(() => canvas.fit?.());
            }
        }

        /** @param {boolean} [animate] @returns {void} */
        function update(animate = true) {
            const scanning = active && mode.value === "scan";
            if (scanning && scanTab === "canvas" && !draft) scanTab = "setup";
            const canvasVisible = scanning && Boolean(draft) && scanTab === "canvas";
            if (!canvasVisible && fullscreen) setFullscreen(false);
            if (lastCanvasVisible !== canvasVisible) {
                lastCanvasVisible = canvasVisible;
                helpers.onCanvasVisibilityChange?.(canvasVisible);
            }
            const valid = fresh();
            if (tabsBar) {
                tabsBar.hidden = !scanning;
                for (const tabBtn of tabButtons) {
                    const key = tabBtn.dataset.scanTab;
                    tabBtn.setAttribute("aria-selected", String(key === scanTab));
                    tabBtn.disabled = key === "canvas" && !draft;
                }
            }
            if (canvasTabBadge) {
                if (!scanning || !draft) {
                    canvasTabBadge.hidden = true;
                    canvasTabBadge.textContent = "";
                    delete canvasTabBadge.dataset.tone;
                } else if (!valid) {
                    canvasTabBadge.hidden = false;
                    canvasTabBadge.textContent = "已过期";
                    canvasTabBadge.dataset.tone = "stale";
                } else if (applied) {
                    canvasTabBadge.hidden = false;
                    canvasTabBadge.textContent = "已应用";
                    canvasTabBadge.dataset.tone = "applied";
                } else {
                    canvasTabBadge.hidden = false;
                    canvasTabBadge.textContent = "待确认";
                    canvasTabBadge.dataset.tone = "pending";
                }
            }
            if (overallCard) overallCard.hidden = scanning && scanTab !== "setup";
            if (setupCard) setupCard.hidden = !scanning || scanTab !== "setup";
            if (canvasStage) canvasStage.hidden = !scanning || !draft || scanTab !== "canvas";
            if (rulesPanel) rulesPanel.hidden = scanning && scanTab !== "rules";
            if (openCanvasBtn) openCanvasBtn.hidden = !scanning || !draft || scanTab !== "setup";
            syncStoragePlacement(scanning);
            const showDetails = active && (!scanning || Boolean(draft && expanded && scanTab === "rules"));
            helpers.reveal(panel, scanning && scanTab !== "rules", false);
            helpers.reveal(details, showDetails, animate);
            configuration.disabled = !showDetails;
            toggle.hidden = !scanning || !draft || scanTab !== "rules";
            toggle.setAttribute("aria-expanded", String(showDetails));
            start.disabled = pending || !currentRegion();
            start.textContent = pending ? "正在读取游戏选区…" : draft ? "重新扫描" : "开始扫描";
            if (rescanBtn) {
                rescanBtn.disabled = pending || !currentRegion();
                rescanBtn.textContent = pending ? "正在读取…" : "重新扫描";
            }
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
            const goodCount = draft?.slices?.filter(slice => !slice.reason).length || 0;
            const stageMeta = !scanning ? {stageText: "", stageTone: "", jumpToCanvas: false}
                : !draft ? {stageText: "待扫描", stageTone: "idle", jumpToCanvas: false}
                : !valid ? {stageText: "选区已变更", stageTone: "stale", jumpToCanvas: false}
                : applied ? {stageText: `已应用 · ${goodCount}/${draft.sliceCount} 片`,
                    stageTone: "applied", jumpToCanvas: false}
                : {stageText: "母版待确认", stageTone: "pending", jumpToCanvas: !pending};
            helpers.setSaveEnabled(canSave(), blocked.reason, blocked.tone, stageMeta);
            if (fullscreenSaveBtn) {
                fullscreenSaveBtn.disabled = !canSave();
                if (!canSave() && blocked.reason) fullscreenSaveBtn.title = blocked.reason;
                else fullscreenSaveBtn.removeAttribute("title");
            }
            if (fullscreenTitle) {
                fullscreenTitle.textContent = helpers.getTitle?.() || "母版画布";
            }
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
                if (!confirming) scanTab = "canvas";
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
            scanTab = active && mode.value === "scan" && Boolean(draft) ? "canvas" : "setup";
            if (fullscreen) setFullscreen(false);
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
        rescanBtn?.addEventListener("click", () => requestScan("preview"));
        openCanvasBtn?.addEventListener("click", () => {
            if (!draft) return;
            scanTab = "canvas";
            update(false);
        });
        fullscreenBtn?.addEventListener("click", () => setFullscreen(!fullscreen, !fullscreen));
        fullscreenExitBtn?.addEventListener("click", () => setFullscreen(false));
        fullscreenSaveBtn?.addEventListener("click", () => helpers.triggerSave?.());
        document.addEventListener("keydown", event => {
            if (event.key === "Escape" && fullscreen && !event.defaultPrevented) {
                event.preventDefault();
                setFullscreen(false);
            }
        }, window.Stowling?.pageEvents);
        for (const tabBtn of tabButtons) {
            tabBtn.addEventListener("click", () => {
                const nextTab = tabBtn.dataset.scanTab;
                if (!nextTab || (nextTab === "canvas" && !draft)) return;
                scanTab = nextTab;
                update(false);
            });
        }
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
            scanTab = draft ? "canvas" : "setup";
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
        root.querySelectorAll('input[id^="category-overall-"]').forEach(input => {
            input.addEventListener("input", () => { generation++; pending = false; update(false); });
        });
        // Library selection and new-resource creation invalidate outstanding reads before load().
        document.addEventListener("stowling:scan-invalidate", () => {
            generation++;
            pending = false;
        }, window.Stowling?.pageEvents);
        root.addEventListener("click", event => {
            if (!active || !draft || mode.value !== "scan") return;
            if (event.target.closest("#add-category-binding, .category-binding-remove, "
                    + "[id$='add-rule'], [id$='add-position'], .category-rule-remove")) {
                syncGroups();
                notifyChanged();
            }
        });
        return {load, snapshot, canSave, refresh: () => update(false),
            syncTitle: () => {
                if (fullscreenTitle) {
                    fullscreenTitle.textContent = helpers.getTitle?.() || "母版画布";
                }
            },
            focusApply: () => {
                if (!active || mode.value !== "scan" || !draft) return;
                scanTab = "canvas";
                update(false);
                apply.scrollIntoView?.({behavior: "smooth", block: "center"});
                apply.focus?.();
            },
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
